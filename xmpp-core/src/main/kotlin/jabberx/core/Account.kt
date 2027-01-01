package jabberx.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.Log
import org.drinkless.tdlib.TdApi
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

/**
 * Обліковий запис після входу: контакти, чати, повідомлення, сповіщення.
 * Перекладає події XMPP і вміст [Store] на оновлення TdApi. Усі методи викликаються в [CoreThread].
 *
 * Інтерфейс зберігає отримані об'єкти і змінює їх, тому кожен раз створюється новий.
 */
class Account(
  internal val store: Store,
  private val row: AccountRow,
  private val directory: File,
  internal val emit: (TdApi.Update) -> Unit,
  private val onConnection: (TdApi.ConnectionState) -> Unit,
) : TransportListener, Files.Owner {
  init { store.forgetFound() }
  internal val me = store.ensurePeer(row.jid)
  val myId: Long get() = me.id

  private val onlinePeers = HashSet<Long>()
  private val knownUsers = HashSet<Long>()
  private val knownChats = HashSet<Long>()
  internal val openChats = HashSet<Long>()
  private var isAppOnline = false

  internal var transport: Transport? = null
    private set
  internal var isConnected = false
    private set
  private var isConnecting = false
  private var hasNetwork = true
  internal var isClosed = false
    private set
  private var attempt = 0
  private var timer = 0
  private var reportedProblem: String? = null
  /** Станзи, які вже має Smack: він сам повторить їх після розриву. */
  private val handed = HashSet<String>()

  /** Відповіді архіву, на які чекаємо. */
  private val queries = LinkedHashMap<String, (ArchivePage?, ArchiveFailure?) -> Unit>()
  private var syncId = 0
  /** Спроба отримати пропущене завершена, можна надсилати й довантажувати старе. */
  private var isSynced = false
  /** Пропущеного точно немає, тож кожне нове повідомлення продовжує відому частину архіву. */
  private var isCaughtUp = false
  private var hasArchive = true
  private val afterSync = ArrayList<() -> Unit>()
  private val loading = HashMap<Long, ArrayList<() -> Unit>>()

  private val files = Files(store, directory, emit, Core.webFactory.create(row.certificate, setOf(row.jid.substringAfter('@'), row.host).filter { it.isNotEmpty() }.toSet()), this)
  private val downloads = Downloads(store, files, emit) { message(it) }
  private val gifs = Gifs(store, files, File(directory, "gifs"), emit) { !isClosed }
  internal val groups = Groups(this)
  private val folders = Folders(this)
  internal val omemo = Omemo(this, Scheme.OMEMO)
  internal val pq = Omemo(this, Scheme.PQ)
  internal val pgp = Pgp(this)
  private fun stack(mode: Int) = when (mode) { Omemo.PQ -> pq; Omemo.PGP -> pgp; else -> omemo }
  /** Чи шифрувати чати, для яких людина нічого не вибрала. */
  internal var encryptsByDefault: Boolean
    get() = store.option(ENCRYPT) != "false"
    set(value) = store.setOption(ENCRYPT, value.toString())
  private val push = Push(store, { transport.takeIf { isConnected } }, Core::pushChanged)
  internal val isPushReady get() = push.isReady
  internal val pushProblem get() = push.problem
  private val changes = Changes(this)
  internal val calls = Calls(this)
  /** Хто чекає, доки інтерфейс підготує файл; null: не вдалося. */
  private val waitingFiles = HashMap<Int, (FileRow?) -> Unit>()

  private var groupSizeMax = 7
  private var notificationsEnabled = true

  // Запуск

  /** Обгортка для відповідей транспорту: переносить їх у [CoreThread]. */
  internal fun <T, E> later2(block: (T, E) -> Unit): (T, E) -> Unit = { a, b -> CoreThread.post { if (!isClosed) block(a, b) } }
  internal fun <T> later(block: (T) -> Unit): (T) -> Unit = { value -> CoreThread.post { if (!isClosed) block(value) } }

  /** Перед AuthorizationStateReady: інтерфейс має знати власного користувача. */
  fun announceSelf() {
    emit(TdApi.UpdateOption("my_id", TdApi.OptionValueInteger(me.id)))
    emit(TdApi.UpdateOption("my_address", TdApi.OptionValueString(me.jid)))
    store.option(UPLOAD_LIMIT)?.toLongOrNull()?.let { emit(TdApi.UpdateOption("upload_size_max", TdApi.OptionValueInteger(it))) }
    showKeeping()
    announceUser(me)
  }

  /** Після AuthorizationStateReady: контакти, чати, лічильники і невиконані сповіщення. */
  fun announceData() {
    for (scope in SCOPES) emit(TdApi.UpdateScopeNotificationSettings(scope, scopeSettings(scope)))
    emit(TdApi.UpdateActiveEmojiReactions(Emojis.active.toTypedArray()))
    emit(TdApi.UpdateDefaultReactionType(TdApi.ReactionTypeEmoji(Emojis.DEFAULT)))
    emit(TdApi.UpdateOption("chat_folder_count_max", TdApi.OptionValueInteger(Folders.COUNT_MAX.toLong())))
    emit(TdApi.UpdateOption("chat_folder_chosen_chat_count_max", TdApi.OptionValueInteger(Folders.CHATS_MAX.toLong())))
    folders.announce()
    store.peers().filterNot { it.isRoom }.forEach(::announceUser)
    store.chats().forEach { announceChat(it.id) }
    updateCounters()
    val groups = if (notificationsEnabled) store.notifiedChats().map(::notificationGroup) else emptyList()
    emit(TdApi.UpdateActiveNotifications(groups.toTypedArray()))
    emit(TdApi.UpdateHavePendingNotifications(false, false))
    Core.register(this)
  }

  /** [ready]: транспорт, через який щойно виконано вхід. */
  fun start(ready: Transport?, relay: EventRelay) {
    transport = ready ?: Core.transportFactory.create(credentials(row), relay)
    relay.attach(this)
    pgp.introduce()
    if (ready == null) connect() else onOnline(false)
  }

  fun close() {
    if (isClosed) return
    calls.close()
    isClosed = true
    timer++
    syncId++
    Core.unregister(this)
    transport?.close()
    files.close()
    groups.disconnected()
    failQueries()
    afterSync.toList().also { afterSync.clear() }.forEach { it() }
  }

  // З'єднання

  private fun credentials(a: AccountRow) =
    Credentials(a.jid, Core.vault.decrypt(a.password), a.host, a.port, a.certificate, a.resource, Guard.parse(store.option(GUARD)))

  private fun connect() {
    if (isClosed || isConnected || isConnecting || !hasNetwork) return
    // Опції застосовуються ще до start(), який сам і почне з'єднання
    val ready = transport ?: return
    timer++
    isConnecting = true
    publishConnection()
    ready.connect()
  }

  private fun reconnectLater(minDelay: Double = 0.0) {
    if (isClosed || !hasNetwork) return
    val delay = maxOf(minDelay, minOf(300.0, (1 shl minOf(attempt, 9)).toDouble())) * (0.8 + Math.random() * 0.4)
    attempt++
    val id = ++timer
    CoreThread.postDelayed({ if (id == timer) connect() }, delay)
  }

  private fun publishConnection() = onConnection(
    when {
      !hasNetwork -> TdApi.ConnectionStateWaitingForNetwork()
      isConnected -> TdApi.ConnectionStateReady()
      else -> TdApi.ConnectionStateConnecting()
    }
  )

  fun setNetwork(available: Boolean) {
    hasNetwork = available
    attempt = 0
    // Навіть зміна Wi-Fi на мобільну мережу робить старий сокет мертвим
    if (isConnected) transport?.ping()
    publishConnection()
    if (available) connect()
  }

  internal fun syncPush(isNew: Boolean) = push.sync(isNew)

  fun checkConnection() {
    if (isConnected) { transport?.ping(); groups.checkAll() } else { attempt = 0; connect() }
  }

  override fun onOnline(resumed: Boolean) {
    isConnected = true
    isConnecting = false
    attempt = 0
    reportedProblem = null
    // Вхід відбувся, тож збережений пароль правильний, а другий більше не потрібен
    if (nextPassword != null) nextPassword = null
    triedNext = false
    publishConnection()
    transport?.setActive(isAppOnline)
    if (!resumed) refusedAvatars.clear()
    if (!resumed) { omemo.connected(); pq.connected() }
    syncPush(!resumed)
    if (!resumed) onlinePeers.toList().forEach { setOnline(it, false) }
    // Відновлений потік сам доносить пропущене, новий його не має
    if (!resumed || !isSynced) startSync() else {
      flushPending()
      store.chats().forEach(::sendRead)
    }
    groups.connected(resumed)
  }

  override fun onOffline(failure: ConnectFailure?) {
    isConnected = false
    isConnecting = false
    syncId++
    failQueries()
    groups.disconnected()
    // Без зв'язку історія віддається з того, що є
    afterSync.toList().also { afterSync.clear() }.forEach { it() }
    publishConnection()
    when (failure) {
      is ConnectFailure.BadCredentials if (nextPassword != null && !triedNext) -> {
        // Відповідь на зміну пароля загубилася: діє один із двох
        triedNext = true
        swapPasswords()
        CoreThread.post { connect() }
      }
      is ConnectFailure.BadCredentials -> {
        if (triedNext) { swapPasswords(); triedNext = false }
        report("password", "The server rejected the password for ${row.jid}. Log out and log in again with the new password.")
        reconnectLater(300.0)
      }
      is ConnectFailure.Unprotected -> {
        report("guard", "The server of ${row.jid} no longer protects the sign-in the way it did before. Somebody may be intercepting the connection, so the app stays offline. If the settings of the server were changed on purpose, allow it in “Privacy and Security”.")
        reconnectLater(300.0)
      }
      is ConnectFailure.UntrustedCertificate -> {
        report(failure.sha256, "The certificate of ${row.jid.substringAfter('@')} has changed and is not trusted, so the app stays offline. New fingerprint (SHA-256):\n${failure.sha256}")
        reconnectLater(300.0)
      }
      else -> reconnectLater()
    }
  }

  /** Новий пароль, про який сервер ще не відповів. */
  private var nextPassword: String?
    get() = store.option(NEXT_PASSWORD)?.ifEmpty { null }?.let(::unseal)
    set(value) = store.setOption(NEXT_PASSWORD, value?.let(::seal).orEmpty())
  private fun seal(password: String) = Base64.encodeToString(Core.vault.encrypt(password), Base64.NO_WRAP)
  private fun unseal(option: String) = Core.vault.decrypt(Base64.decode(option, Base64.NO_WRAP))
  private var triedNext = false

  private fun savePassword(password: String) {
    val a = store.account()!!
    store.saveAccount(AccountRow(a.jid, Core.vault.encrypt(password), a.host, a.port, a.certificate, a.resource))
    transport?.usePassword(password)
  }

  private fun swapPasswords() {
    val next = nextPassword ?: return
    nextPassword = Core.vault.decrypt(store.account()!!.password)
    savePassword(next)
  }

  private fun changePassword(q: ChangePassword, reply: (TdApi.Object) -> Unit) {
    when {
      q.current != Core.vault.decrypt(store.account()!!.password) -> return reply(invalid("Wrong current password"))
      q.new.isEmpty() || q.new == q.current -> return reply(invalid("The new password must differ from the current one"))
      !isConnected -> return reply(invalid("No connection"))
    }
    // Обидва зберігаються, доки невідомо, який діє: так обліковий запис не загубиться за жодного збігу
    nextPassword = q.new
    transport!!.changePassword(q.new, later2 { error, isUnknown ->
      if (isUnknown) {
        transport?.drop()
        return@later2 reply(invalid("The server didn’t answer. The app will find out which password is right when it connects again."))
      }
      if (error == null) savePassword(q.new)
      nextPassword = null
      reply(if (error == null) TdApi.Ok() else invalid(error))
    })
  }

  override fun onUploadLimit(bytes: Long) {
    // Зашифрований файл трохи більший за початковий
    val limit = if (bytes > 0) maxOf(1L, bytes - SealedFile.TAG) else 0L
    store.setOption(UPLOAD_LIMIT, limit.toString())
    emit(TdApi.UpdateOption("upload_size_max", TdApi.OptionValueInteger(limit)))
  }

  override fun onGuard(guard: Guard, method: String) {
    store.setOption(GUARD, guard.toString())
    store.setOption(SIGN_IN_METHOD, method)
  }

  private fun report(key: String, text: String) {
    if (reportedProblem == key) return
    reportedProblem = key
    emit(TdApi.UpdateServiceNotification("XMPP", TdApi.MessageText(plain(text), null, null)))
  }

  // Контакти

  internal fun displayName(p: PeerRow) = p.name.ifEmpty { p.nick }.ifEmpty { Address.local(p.jid) }

  private fun user(p: PeerRow) = TdApi.User().apply {
    id = p.id
    firstName = displayName(p)
    lastName = ""
    phoneNumber = ""
    status = when {
      p.id == me.id || p.id in onlinePeers -> TdApi.UserStatusOnline((System.currentTimeMillis() / 1000).toInt() + ONLINE_SECONDS)
      p.lastSeen > 0 -> TdApi.UserStatusOffline(p.lastSeen)
      else -> TdApi.UserStatusEmpty()
    }
    accentColorId = (p.id % 7).toInt()
    profileAccentColorId = -1
    profilePhoto = avatarFile(p)?.let { TdApi.ProfilePhoto(it.id.toLong(), it, files.file(it.id), null, false, false) }
    isContact = p.inRoster
    isMutualContact = p.inRoster && p.subscribed
    haveAccess = true
    type = TdApi.UserTypeRegular()
    languageCode = ""
  }

  // Аватари: файл з'являється, коли інтерфейс захоче його показати

  private fun avatarFile(p: PeerRow): TdApi.File? =
    if (p.avatar.isEmpty()) null else files.file(files.remote(Files.AVATAR + p.avatar, "avatar.jpg", "image/jpeg", 0).id)

  private fun photoInfo(p: PeerRow) = avatarFile(p)?.let { TdApi.ChatPhotoInfo(it, files.file(it.id), null, false, false) }

  internal fun chatPhoto(p: PeerRow) = avatarFile(p)?.let {
    TdApi.ChatPhoto(it.id.toLong(), 0, null, arrayOf(TdApi.PhotoSize("a", it, AVATAR_SIZE, AVATAR_SIZE, IntArray(0))), null, null, null)
  }

  /** Фото, які сервер оголосив, але не віддав: власник міг відкрити їх лише контактам. До наступного з'єднання їх не питаємо. */
  private val refusedAvatars = HashSet<String>()

  override fun onAvatar(jid: String, key: String, isVCard: Boolean) {
    if (key in refusedAvatars) return
    val p = store.peer(jid) ?: return
    // Той самий знімок часто оголошують двома способами
    if (p.avatar == key || (key.isNotEmpty() && p.avatar.substringAfterLast(':') == key.substringAfterLast(':'))) return
    // Порожній vCard не означає, що людина прибрала аватар, опублікований новим способом
    if (key.isEmpty() && isVCard && p.avatar.startsWith("pep:")) return
    store.setAvatar(p.id, key)
    val now = store.peer(p.id)!!
    if (!p.isRoom) {
      announceUser(now)
      emit(TdApi.UpdateUserFullInfo(p.id, fullInfo(now)))
    }
    if (p.id in knownChats) emit(TdApi.UpdateChatPhoto(p.id, photoInfo(now)))
  }

  internal fun announceUser(p: PeerRow) {
    knownUsers.add(p.id)
    emit(TdApi.UpdateUser(user(p)))
  }

  internal fun peerFor(jid: String): PeerRow {
    val peer = store.ensurePeer(jid)
    if (peer.id !in knownUsers) announceUser(peer)
    return peer
  }

  private fun setOnline(id: Long, online: Boolean) {
    if (id == me.id || id < 0 || !(if (online) onlinePeers.add(id) else onlinePeers.remove(id))) return
    val now = (System.currentTimeMillis() / 1000).toInt()
    if (!online) store.setLastSeen(id, now)
    emit(TdApi.UpdateUserStatus(id, if (online) TdApi.UserStatusOnline(now + ONLINE_SECONDS) else TdApi.UserStatusOffline(now)))
  }

  override fun onPresence(jid: String, online: Boolean) {
    store.peer(jid)?.let { setOnline(it.id, online) }
  }

  override fun onSigned(jid: String, signed: String, status: String) = pgp.onSigned(jid, signed, status)

  // Контакти без повідомлень у списку чатів: порожньо, доки людина не вирішила

  private var hasRoster = false
  private val showsContacts get() = store.option(SHOW_CONTACTS)?.toBoolean()

  private fun unlisted() = store.peers().filter { it.inRoster && it.kind == Store.PERSON && it.id != me.id && store.chat(it.id)?.listed != true }

  private fun list(contacts: List<PeerRow>) = contacts.forEach { ensureChat(it.id); store.setListed(it.id, true); emitPosition(it.id) }

  private fun showContacts(isEnabled: Boolean) {
    store.transaction {
      store.setOption(SHOW_CONTACTS, isEnabled.toString())
      if (isEnabled) list(unlisted())
      // Порожні чати зникають, а розпочаті й закріплені лишаються
      else store.chats().filter { it.listed && it.id > 0 && it.pinned == 0 && it.draft.isEmpty() && store.peer(it.id)!!.inRoster && store.lastMessage(it.id) == null }
        .forEach { store.setListed(it.id, false); emitPosition(it.id) }
    }
    updateCounters()
  }

  /** Лише коли історію вже отримано: інакше чатів здавалося б менше, ніж є. */
  private fun offerContacts() {
    if (!hasRoster || !isSynced || showsContacts != null) return
    unlisted().size.takeIf { it > 0 }?.let { emit(UpdateContactsFound(it)) }
  }

  override fun onRoster(items: List<RosterItem>) {
    saveRoster(items)
    hasRoster = true
    offerContacts()
  }

  private fun saveRoster(items: List<RosterItem>) = store.transaction {
    val added = ArrayList<Long>()
    val present = HashSet<String>()
    for (item in items) {
      present.add(item.jid)
      val old = store.ensurePeer(item.jid)
      if (old.id !in knownUsers || !old.inRoster || old.name != item.name || old.subscribed != item.subscribed) {
        store.setRoster(old.id, item.name, true, item.subscribed)
        onPeerChanged(old)
        if (!old.inRoster) added += old.id
      }
      // Ми самі просили підписку в цього контакту, тож і його запит приймаємо
      if (old.asksSubscription) approve(old)
    }
    for (peer in store.peers()) {
      if (peer.inRoster && peer.jid !in present) {
        store.setRoster(peer.id, peer.name, false, false)
        onPeerChanged(peer)
      }
    }
    if (showsContacts == true && added.isNotEmpty()) list(unlisted().filter { it.id in added })
    if (folders.ids.isNotEmpty() || showsContacts == true && added.isNotEmpty()) updateCounters()
  }

  private fun onPeerChanged(old: PeerRow) {
    val peer = store.peer(old.id)!!
    announceUser(peer)
    if (peer.id in knownChats) {
      if (displayName(peer) != displayName(old)) emit(TdApi.UpdateChatTitle(peer.id, displayName(peer)))
      if (peer.inRoster != old.inRoster) {
        emit(TdApi.UpdateChatActionBar(peer.id, actionBar(peer)))
      }
    }
  }

  override fun onSubscriptionRequest(jid: String) {
    val peer = peerFor(jid)
    if (peer.inRoster) {
      approve(peer)
    } else if (!peer.asksSubscription) {
      // Сервер повторює запит при кожному вході, а показати його досить один раз
      store.setAsksSubscription(peer.id, true)
      // У чаті є кнопка "Додати контакт": вона і дає дозвіл
      val text = "$jid asks to add you to contacts. Tap “Add contact” above to accept."
      ingest(listOf(ChatMessage(jid, false, "", "", text, System.currentTimeMillis())), Origin.LIVE)
    }
  }

  private fun approve(peer: PeerRow) {
    transport?.approveSubscription(peer.jid)
    store.setAsksSubscription(peer.id, false)
  }

  /** Заблоковані адреси; домен блокує всіх на ньому. */
  private var blocked: Set<String> = store.blocked().toSet()

  internal fun isBlocked(p: PeerRow) = !p.isRoom && isBlocked(p.jid)
  internal fun isBlocked(jid: String) = jid in blocked || jid.substringBefore('/').substringAfter('@') in blocked

  private fun blockList(p: PeerRow) = if (isBlocked(p)) TdApi.BlockListMain() else null

  override fun onBlocked(jids: Set<String>) {
    if (jids == blocked) return
    val people = store.peers().filterNot { it.isRoom }
    val before = people.filter(::isBlocked).mapTo(HashSet()) { it.id }
    store.setBlocked(jids)
    blocked = jids
    for (p in people) if (isBlocked(p) != p.id in before) {
      if (p.id in knownUsers) emit(TdApi.UpdateUserFullInfo(p.id, fullInfo(p)))
      if (p.id in knownChats) {
        emit(TdApi.UpdateChatBlockList(p.id, blockList(p)))
        emit(TdApi.UpdateChatActionBar(p.id, actionBar(p)))
      }
    }
  }

  private fun setBlocked(q: TdApi.SetMessageSenderBlockList, reply: (TdApi.Object) -> Unit) {
    val peer = (q.senderId as? TdApi.MessageSenderUser)?.let { store.peer(it.userId) }
    val block = q.blockList is TdApi.BlockListMain
    val domain = peer?.jid.orEmpty().substringBefore('/').substringAfter('@')
    when {
      peer == null || peer.id == me.id -> reply(invalid("Not supported"))
      !isConnected -> reply(invalid("No connection"))
      !block && peer.jid != domain && domain in blocked -> reply(invalid("Everyone from $domain is blocked"))
      isBlocked(peer) == block -> reply(TdApi.Ok())
      else -> transport!!.setBlocked(peer.jid, block, later { error ->
        // Сервер повідомить і сам, але не завжди раніше, ніж інтерфейс спитає
        if (error == null) onBlocked(if (block) blocked + peer.jid else blocked - peer.jid)
        reply(if (error == null) TdApi.Ok() else invalid(error))
      })
    }
  }

  private fun addContact(peer: PeerRow, name: String) {
    store.setRoster(peer.id, name, true, peer.subscribed)
    onPeerChanged(peer)
    if (showsContacts == true && !peer.inRoster) list(listOf(store.peer(peer.id)!!))
    if (folders.ids.isNotEmpty() || showsContacts == true) updateCounters()
    transport?.addContact(peer.jid, name)
    if (peer.asksSubscription) approve(peer)
  }

  // Чати

  private fun actionBar(p: PeerRow) = if (p.inRoster || p.id == me.id || p.kind != Store.PERSON || isBlocked(p)) null else TdApi.ChatActionBarReportAddBlock(false, null)

  private fun position(c: ChatRow, last: MessageRow? = store.lastMessage(c.id)): TdApi.ChatPosition {
    val order = when {
      !c.listed -> 0L
      c.pinned > 0 -> PINNED_ORDER + c.pinned
      else -> orderOf(c, last)
    }
    return TdApi.ChatPosition(TdApi.ChatListMain(), order, c.pinned > 0, null)
  }

  /** Місце чату серед незакріплених. */
  internal fun orderOf(c: ChatRow, last: MessageRow? = store.lastMessage(c.id)) = maxOf(last?.id ?: 0L, c.draftDate * 1000L shl 20, 1L)

  /** Місця чату в усіх списках. */
  private fun positions(c: ChatRow, last: MessageRow? = store.lastMessage(c.id)) =
    (listOf(position(c, last)) + folders.positions(c, store.peer(c.id)!!, orderOf(c, last))).toTypedArray()

  private fun chat(c: ChatRow): TdApi.Chat {
    val peer = store.peer(c.id)!!
    val last = store.lastMessage(c.id)
    return TdApi.Chat().apply {
      id = c.id
      type = if (peer.isChannel) TdApi.ChatTypeSupergroup(Store.CHANNELS - c.id, true) else if (peer.isRoom) TdApi.ChatTypeBasicGroup(-c.id) else TdApi.ChatTypePrivate(c.id)
      photo = photoInfo(peer)
      title = displayName(peer)
      accentColorId = Math.floorMod(c.id, 7L).toInt()
      profileAccentColorId = -1
      permissions = groups.permissions(c.id)
      lastMessage = last?.let(::message)
      positions = positions(c, last)
      chatLists = positions.filter { it.order != 0L }.map { it.list }.toTypedArray()
      isMarkedAsUnread = c.markedUnread
      canBeDeletedOnlyForSelf = true
      unreadCount = c.unread
      lastReadInboxMessageId = c.readInbox
      lastReadOutboxMessageId = c.readOutbox
      notificationSettings = chatSettings(c)
      availableReactions = TdApi.ChatAvailableReactionsAll(Emojis.active.size)
      videoChat = TdApi.VideoChat(0, false, null)
      actionBar = actionBar(peer)
      blockList = blockList(peer)
      draftMessage = draft(c)
      clientData = ""
    }
  }

  internal fun isKnownChat(id: Long) = id in knownChats

  internal fun setListed(id: Long) {
    if (store.chat(id)!!.listed) return
    store.setListed(id, true)
    emitPosition(id)
    updateCounters()
  }

  private fun announceChat(id: Long) {
    if (id in knownChats) return
    if (id < 0) groups.announce(id)
    if (!knownChats.add(id)) return
    val c = store.chat(id)!!
    emit(TdApi.UpdateNewChat(chat(c)))
    showEncryption(id)
  }

  internal fun ensureChat(id: Long) {
    if (id in knownChats) return
    store.peer(id)?.let { if (id !in knownUsers && !it.isRoom) announceUser(it) }
    store.createChat(id)
    announceChat(id)
  }

  private fun emitPosition(id: Long) = positions(store.chat(id)!!).forEach { emit(TdApi.UpdateChatPosition(id, it)) }

  internal fun emitLastMessage(id: Long) {
    val last = store.lastMessage(id)
    emit(TdApi.UpdateChatLastMessage(id, last?.let(::message), positions(store.chat(id)!!, last)))
  }

  private fun draft(c: ChatRow) = if (c.draft.isEmpty()) null else
    TdApi.DraftMessage(null, c.draftDate, TdApi.DraftMessageContentText(plain(c.draft), null), 0, null)

  private fun setDraft(id: Long, text: String) {
    if (store.chat(id)!!.draft == text) return
    store.setDraft(id, text, if (text.isEmpty()) 0 else (System.currentTimeMillis() / 1000).toInt())
    val c = store.chat(id)!!
    emit(TdApi.UpdateChatDraftMessage(id, draft(c), positions(c)))
  }

  internal fun updateCounters() {
    val listed = store.chats().filter { it.listed }
    emitCounters(TdApi.ChatListMain(), listed)
    folders.refresh(listed)
  }

  internal fun emitCounters(list: TdApi.ChatList, listed: List<ChatRow>) {
    val unread = listed.filter { it.unread > 0 }
    val marked = listed.filter { it.unread == 0 && it.markedUnread }
    emit(TdApi.UpdateUnreadMessageCount(list, unread.sumOf { it.unread }, unread.filterNot(::isMuted).sumOf { it.unread }))
    emit(TdApi.UpdateUnreadChatCount(list, listed.size, unread.size + marked.size, (unread + marked).count { !isMuted(it) }, marked.size, marked.count { !isMuted(it) }))
  }

  // Повідомлення

  private fun plain(text: String) = TdApi.FormattedText(text, emptyArray())

  internal fun message(m: MessageRow) = TdApi.Message().apply {
    id = m.id
    chatId = m.chatId
    isChannelPost = Store.isChannel(m.chatId)
    senderId = when {
      isChannelPost -> TdApi.MessageSenderChat(m.chatId)
      m.outgoing -> TdApi.MessageSenderUser(me.id)
      m.sender != 0L -> TdApi.MessageSenderUser(m.sender)
      m.chatId < 0 -> TdApi.MessageSenderChat(m.chatId)
      else -> TdApi.MessageSenderUser(m.chatId)
    }
    isOutgoing = m.outgoing
    sendingState = when (m.state) {
      Store.PENDING -> TdApi.MessageSendingStatePending(0)
      Store.FAILED -> TdApi.MessageSendingStateFailed(TdApi.Error(400, CoreTexts.show(m.error)), true, false, false, false, 0, 0.0)
      else -> null
    }
    canBeSaved = true
    date = m.date
    unreadReactions = emptyArray()
    senderTag = ""
    authorSignature = if (isChannelPost && !m.service && groups.showsAuthors(m.chatId)) groups.nameOf(m) else ""
    summaryLanguageCode = ""
    isDelivered = m.delivered
    isEncrypted = m.isEncrypted
    editDate = (m.editMillis / 1000).toInt()
    interactionInfo = changes.interaction(m)
    replyTo = changes.replyTo(m)
    content = content(m)
  }

  /** Чи не повинен файл завантажуватися без прохання людини: це відкрило б нашу IP-адресу серверові, який вибрав незнайомець. */
  private fun isFileOfStranger(id: Int): Boolean {
    val rows = store.messagesWithFile(id)
    return rows.isNotEmpty() && rows.all { m ->
      when {
        m.outgoing || m.chatId == me.id -> false
        m.chatId > 0 -> store.peer(m.chatId)?.inRoster != true
        else -> {
          val sender = if (m.sender == 0L) null else store.peer(m.sender)
          sender == null || sender.id != me.id && (sender.kind != Store.PERSON || !sender.inRoster)
        }
      }
    }
  }

  internal fun content(m: MessageRow): TdApi.MessageContent {
    if (Calls.isCall(m)) return Calls.content(m)
    if (m.service) return TdApi.MessageCustomServiceAction(CoreTexts.show(m.text))
    if (m.text in Pgp.PROBLEMS) return TdApi.MessageText(plain(CoreTexts.show(m.text)), null, null)
    val media = m.media
    val f = media?.let { files.file(it.file) }
    if (media == null) Pgp.keyIn(m.text)?.let { return TdApi.MessageText(plain("🔑 OpenPGP key\n" + it.uppercase().chunked(4).joinToString(" ")), null, null) }
    if (media == null || f == null) return TdApi.MessageText(Styling.decode(m.text, m.isPlain), null, null)
    val row = store.file(media.file)!!
    val none = plain("")
    // Нульовий розмір ламає розмітку, а справжній стане відомий після завантаження
    val w = if (media.width > 0) media.width else 1280
    val h = if (media.height > 0) media.height else 960
    val thumbnail = if (media.thumbnail == 0) null else files.file(media.thumbnail)?.let {
      val scale = 320f / maxOf(w, h)
      TdApi.Thumbnail(TdApi.ThumbnailFormatJpeg(), maxOf(1, (w * scale).toInt()), maxOf(1, (h * scale).toInt()), it)
    }
    return when (media.kind) {
      Media.Kind.PHOTO -> TdApi.MessagePhoto(TdApi.Photo(false, null, arrayOf(TdApi.PhotoSize("x", f, w, h, IntArray(0)))), null, none, false, false, false)
      Media.Kind.VIDEO -> TdApi.MessageVideo(TdApi.Video(media.seconds, w, h, row.name, row.mime, false, false, null, thumbnail, f), emptyArray(), emptyArray(), null, 0, none, false, false, false)
      Media.Kind.ANIMATION -> TdApi.MessageAnimation(TdApi.Animation(media.seconds, w, h, row.name, row.mime, false, null, thumbnail, f), none, false, false, false)
      Media.Kind.VOICE -> TdApi.MessageVoiceNote(TdApi.VoiceNote(media.seconds, media.waveformBytes, row.mime, null, f), none, false)
      Media.Kind.AUDIO -> TdApi.MessageAudio(TdApi.Audio(media.seconds, media.title, media.performer, row.name, row.mime, null, null, emptyArray(), f), none)
      Media.Kind.FILE -> TdApi.MessageDocument(TdApi.Document(row.name, row.mime, null, null, f), none)
    }
  }

  private fun messages(rows: List<MessageRow>, total: Int = rows.size) =
    TdApi.Messages(total, rows.map(::message).toTypedArray())

  /** [clearDraft]: текст узято з поля вводу; відповідь зі сповіщення чернетки не чіпає. */
  internal fun sendText(chatId: Long, text: String) { send(chatId, text); flushPending() }

  private fun send(chatId: Long, text: String, media: Media? = null, reply: Reply? = null, clearDraft: Boolean = false): TdApi.Message {
    ensureChat(chatId)
    val m = store.addMessage(chatId, nextTime(chatId), UUID.randomUUID().toString(), true, Store.PENDING, text, media = media, reply = reply)
    store.setListed(chatId, true)
    if (clearDraft) setDraft(chatId, "")
    // Спершу запит на файл: тоді повідомлення з'являється вже зі станом «надсилається»
    flushPending()
    val now = store.message(chatId, m.id) ?: store.outgoing(m.stanzaId)!!
    emit(TdApi.UpdateNewMessage(message(now)))
    emitLastMessage(chatId)
    readInbox(chatId, now.id)
    return message(now)
  }

  /** null, якщо такий вміст не підтримується або файлу немає. */
  private fun send(chatId: Long, content: TdApi.InputMessageContent?, reply: Reply? = null): TdApi.Message? {
    if (content is TdApi.InputMessageText) return Styling.encode(content.text).trim().ifEmpty { null }?.let { send(chatId, it, reply = reply, clearDraft = content.clearDraft) }
    val caption: TdApi.FormattedText?
    val media: Media
    when (content) {
      is TdApi.InputMessagePhoto -> {
        val f = files.input(content.photo.photo) ?: return null
        media = Media(Media.Kind.PHOTO, f.id, content.photo.width, content.photo.height)
        caption = content.caption
      }
      is TdApi.InputMessageVideo -> {
        val v = content.video
        val f = files.input(v.video) ?: return null
        media = Media(Media.Kind.VIDEO, f.id, v.width, v.height, v.duration)
        caption = content.caption
      }
      is TdApi.InputMessageVideoNote -> {
        val f = files.input(content.videoNote.videoNote) ?: return null
        media = Media(Media.Kind.VIDEO, f.id, content.videoNote.length, content.videoNote.length, content.videoNote.duration)
        caption = null
      }
      is TdApi.InputMessageAnimation -> {
        val v = content.animation
        val f = files.input(v.animation)?.let(gifs::toSend) ?: return null
        media = Media(Media.Kind.ANIMATION, f.id, v.width, v.height, v.duration)
        caption = content.caption
      }
      is TdApi.InputMessageVoiceNote -> {
        val v = content.voiceNote
        val f = files.input(v.voiceNote) ?: return null
        media = Media(Media.Kind.VOICE, f.id, seconds = v.duration, waveform = v.waveform?.let { Base64.encodeToString(it, Base64.NO_WRAP) }.orEmpty())
        caption = content.caption
      }
      is TdApi.InputMessageAudio -> {
        val v = content.audio
        val f = files.input(v.audio) ?: return null
        media = Media(Media.Kind.AUDIO, f.id, seconds = v.duration, title = v.title.orEmpty(), performer = v.performer.orEmpty())
        caption = content.caption
      }
      is TdApi.InputMessageDocument -> {
        val f = files.input(content.document.document) ?: return null
        // Вибраний як файл GIF усе одно грає: інакше в нас він виглядав би не так, як у співрозмовника
        media = Media(if (f.mime == Gifs.GIF && !content.document.disableContentTypeDetection) Media.Kind.ANIMATION else Media.Kind.FILE, f.id)
        caption = content.caption
      }
      else -> return null
    }
    val sent = send(chatId, store.file(media.file)?.url.orEmpty(), media, reply)
    store.file(media.file)?.takeIf { it.path.isNotEmpty() }?.let { examine(it) }
    // У XMPP файл із підписом інші клієнти показали б як голе посилання, тому підпис іде окремим повідомленням
    caption?.text?.trim()?.ifEmpty { null }?.let { send(chatId, it) }
    return sent
  }

  // Файли

  override fun requestSlot(name: String, size: Long, mime: String, done: (Slot?, String) -> Unit) {
    transport?.requestSlot(name, size, mime) { slot, error -> CoreThread.post { if (!isClosed) done(slot, error) } }
  }

  override fun fetchAvatar(key: String, done: (ByteArray?) -> Unit) {
    val t = transport ?: return done(null)
    t.fetchAvatar(key, later { bytes ->
      done(bytes)
      if (bytes == null && isOnline) {
        // Без фото інтерфейс малює літеру, а з недоступним файлом лишив би порожнє коло
        store.peer(key.substringAfter(':').substringBeforeLast(':'))?.takeIf { it.avatar == key }?.let { onAvatar(it.jid, "", false) }
        refusedAvatars += key
      }
    })
  }

  override val isOnline get() = isConnected

  override fun pgpOpener(): ((File, File) -> Unit)? = pgp.own?.let { key ->
    { from, to -> from.inputStream().buffered().use { input -> to.outputStream().buffered().use { PgpCrypto.open(input, it, key, emptyList(), MAX_PGP_FILE) } } }
  }

  override fun onUploaded(file: FileRow) {
    for (m in store.messagesWithFile(file.id)) if (m.state == Store.PENDING) store.setText(m, file.url)
    flushPending()
  }

  override fun onUploadFailed(fileId: Int, error: String) {
    waitingFiles.remove(fileId)?.invoke(null)
    store.messagesWithFile(fileId).filter { it.state == Store.PENDING }.forEach { onRejected(it.stanzaId, error) }
  }

  override fun onDownloadChanged(fileId: Int, isStarted: Boolean) = if (isStarted) downloads.onStarted(fileId) else downloads.onChanged(fileId)

  override fun onFileReady(file: FileRow) {
    waitingFiles.remove(file.id)?.invoke(file)
    examine(file)
    // Ключ співрозмовника міг прийти й файлом: так його надсилають інші програми
    if (file.size in 1..MAX_KEY_FILE && file.name.substringAfterLast('.').lowercase() in KEY_FILES)
      store.messagesWithFile(file.id).firstOrNull { !it.outgoing }?.let { m -> learnKey(m, try { File(file.path).readBytes() } catch (_: java.io.IOException) { return@let }) }
  }

  /** Відкритий ключ від автора повідомлення. Довіряти йому чи ні, вирішує людина. */
  private fun learnKey(m: MessageRow, data: ByteArray) {
    val author = store.peer(if (m.chatId < 0) m.sender else m.chatId)?.takeIf { it.kind == Store.PERSON } ?: return
    if (pgp.learn(author.jid, data) > 0) askAboutKeys(m.chatId, false)
  }

  /** Дізнається з самого файлу те, чого не повідомив відправник, і оновлює повідомлення. */
  private fun examine(file: FileRow) {
    val rows = store.messagesWithFile(file.id)
    val media = rows.firstOrNull()?.media ?: return
    val isKnown = when (media.kind) {
      Media.Kind.PHOTO, Media.Kind.ANIMATION -> media.width > 0 && media.height > 0
      Media.Kind.VIDEO -> media.thumbnail != 0
      Media.Kind.VOICE, Media.Kind.AUDIO -> media.seconds > 0
      Media.Kind.FILE -> true
    }
    if (isKnown) return
    val frame = files.frameFile(file.id)
    files.work {
      val probe = Probe.read(File(file.path), media.kind, frame) ?: return@work
      CoreThread.post {
        if (isClosed) return@post
        val isGif = media.kind == Media.Kind.VIDEO && Gifs.isGif(probe.isSilent, probe.seconds, file.size)
        if (isGif) downloads.remove(file.id, false)
        val thumbnail = probe.frame?.let { files.local(it.path, it.name, "image/jpeg").id } ?: media.thumbnail
        for (old in store.messagesWithFile(file.id)) {
          val m = old.media ?: continue
          store.setMedia(old, m.copy(
            kind = if (isGif) Media.Kind.ANIMATION else m.kind,
            width = if (probe.width > 0) probe.width else m.width, height = if (probe.height > 0) probe.height else m.height,
            seconds = if (probe.seconds > 0) probe.seconds else m.seconds, thumbnail = thumbnail,
            title = m.title.ifEmpty { probe.title }, performer = m.performer.ifEmpty { probe.performer },
          ))
          emit(TdApi.UpdateMessageContent(old.chatId, old.id, content(store.message(old.chatId, old.id)!!)))
        }
      }
    }
  }

  /** Знімок для аватара: квадратний і малий, бо подорожує всередині станзи, а сервери обмежують її розмір. */
  private fun prepareAvatar(input: TdApi.InputFile?, done: (ByteArray?) -> Unit) {
    val f = files.input(input) ?: return done(null)
    val shrink = { ready: FileRow? ->
      if (ready == null) done(null) else files.work {
        val bytes = BitmapFactory.decodeFile(ready.path)?.let { source ->
          val side = minOf(source.width, source.height)
          val square = Bitmap.createBitmap(source, (source.width - side) / 2, (source.height - side) / 2, side, side)
          val small = Bitmap.createScaledBitmap(square, AVATAR_SIZE, AVATAR_SIZE, true)
          generateSequence(85) { it - 15 }.takeWhile { it > 0 }
            .map { quality -> ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray() }
            .firstOrNull { it.size <= AVATAR_BYTES }
        }
        CoreThread.post { if (!isClosed) { files.delete(ready.id); done(bytes) } }
      }
    }
    if (f.path.isNotEmpty()) shrink(f) else waitingFiles[f.id] = shrink
  }

  // Події, про які повідомляє сам застосунок

  internal fun addService(chatId: Long, text: String, notify: Boolean = false) {
    ensureChat(chatId)
    val isNew = notify && notificationsEnabled && !isMuted(store.chat(chatId)!!)
    val m = store.addMessage(chatId, nextTime(chatId), "", false, Store.DONE, text, if (isNew) store.nextNotificationId() else 0, service = true)
    store.setListed(chatId, true)
    if (!notify) store.setReadSilently(chatId, m.id)
    emit(TdApi.UpdateNewMessage(message(m)))
    emitLastMessage(chatId)
    updateCounters()
    if (isNew) notifyAbout(chatId, listOf(m))
  }

  /** Додає запис про дзвінок або змінює відомий. */
  internal fun recordCall(peer: PeerRow, sid: String, outgoing: Boolean, text: String, millis: Long, origin: Origin) {
    val isHistory = origin == Origin.HISTORY
    val isMissed = !outgoing && Calls.reasonIn(text) == Calls.MISSED
    store.call(sid)?.let { known ->
      if (known.chatId != peer.id || known.text == text) return
      store.setText(known, text)
      emit(TdApi.UpdateMessageContent(known.chatId, known.id, content(store.message(known.chatId, known.id)!!)))
      if (store.lastMessage(known.chatId)?.id == known.id) emitLastMessage(known.chatId)
      if (known.notificationId != 0 && !isMissed) { store.clearNotification(known.chatId, known.notificationId); emitGroup(known.chatId, emptyArray(), intArrayOf(known.notificationId)) }
      return
    }
    ensureChat(peer.id)
    val chat = store.chat(peer.id)!!
    if (isHistory && (millis <= chat.cleared || store.isDeleted(peer.id, ChatMessage(peer.jid, outgoing, sid, "", "", millis)))) return
    val isSeen = !isMissed || isHistory || peer.id in openChats && isAppOnline
    val isNew = !isSeen && notificationsEnabled && !isMuted(chat)
    val time = if (isHistory) minOf(millis, System.currentTimeMillis()) else if (origin == Origin.LIVE) nextTime(peer.id) else maxOf(millis, if (isMissed) (chat.readInbox shr 20) + 1 else 0L)
    val limit = store.firstUnread(peer.id)?.minus(1) ?: Long.MAX_VALUE
    val oldLast = store.lastMessage(peer.id)?.id
    val m = store.addMessage(peer.id, time, sid, outgoing, Store.DONE, text, if (isNew) store.nextNotificationId() else 0, service = true, backwards = isHistory)
    store.setListed(peer.id, true)
    if (!isMissed || isHistory) store.setReadSilently(peer.id, minOf(m.id, limit))
    if (!isHistory) emit(TdApi.UpdateNewMessage(message(m)))
    if (store.lastMessage(peer.id)?.id != oldLast) emitLastMessage(peer.id)
    store.chat(peer.id)!!.let { emit(TdApi.UpdateChatReadInbox(it.id, it.readInbox, it.unread)) }
    updateCounters()
    if (isNew) notifyAbout(peer.id, listOf(m))
  }

  internal fun addIncomingText(jid: String, text: String) =
    ingest(listOf(ChatMessage(jid, false, "", "", text, System.currentTimeMillis())), Origin.LIVE)

  internal fun failPending(chatId: Long, error: String) {
    store.clearOutbox(chatId)
    store.pending().filter { it.chatId == chatId }.forEach { onRejected(it.stanzaId, error) }
  }

  /** Час нового повідомлення: пізніше за все прочитане, навіть якщо годинник відстає. */
  private fun nextTime(chatId: Long, wanted: Long = System.currentTimeMillis()): Long {
    val last = maxOf(store.chat(chatId)!!.readInbox, store.lastMessage(chatId)?.id ?: 0L)
    return maxOf(wanted, (last shr 20) + 1)
  }

  internal fun flushPending() {
    // До синхронізації невідомо, чи сервер не прийняв їх ще до розриву
    if (!isConnected || !isSynced) return
    val plans = HashMap<Pair<Long, Int>, Encryption.Plan>()
    val undecided = HashMap<Long, List<EncryptionKey>>()
    val failed = HashMap<Long, Encryption.Plan.Fail>()
    fun planOf(peer: PeerRow) = store.chat(peer.id)!!.encryption.let { mode ->
      plans.getOrPut(peer.id to mode) {
        if (mode == Omemo.OFF || mode == Omemo.AUTO && !encryptsByDefault) Encryption.Plan.Plain else stack(mode).plan(peer, mode != Omemo.AUTO)
      }
    }
    /** Відмова оформлюється окремо: повідомлення могло ще не з'явитися в інтерфейсі. */
    fun refuse(stanzaId: String, reason: String) = CoreThread.post {
      if (!isClosed && (store.outbox(stanzaId) != null || store.outgoing(stanzaId)?.state == Store.PENDING)) onRejected(stanzaId, reason)
    }
    for (m in store.pending()) {
      if (m.stanzaId in handed) continue
      val peer = store.peer(m.chatId)!!
      if (peer.isRoom && !groups.isJoined(peer.id)) continue
      // Власний відкритий ключ не таємниця, і без нього співрозмовник не зможе надіслати свій
      val plan = planOf(peer).let { if (it !is Encryption.Plan.Encrypt && m.media == null && store.chat(peer.id)!!.encryption == Omemo.PGP && Pgp.keyIn(m.text) == pgp.signer) Encryption.Plan.Plain else it }
      if (plan is Encryption.Plan.Wait) { m.media?.let { files.expectUpload(it.file) }; continue }
      if (plan is Encryption.Plan.Fail) {
        m.media?.let { files.cancelUpload(it.file) }
        refuse(m.stanzaId, plan.reason)
        failed[m.chatId] = plan
        if (plan.isUnreadable) unencrypted.getOrPut(m.chatId) { LinkedHashSet() } += m.stanzaId
        continue
      }
      if (plan is Encryption.Plan.Ask) { m.media?.let { files.expectUpload(it.file) }; undecided[m.chatId] = plan.keys; continue }
      val isSealed = plan is Encryption.Plan.Encrypt
      val file = m.media?.let { store.file(it.file) }
      if (m.media != null) {
        val isPq = plan is Encryption.Plan.Encrypt && plan.scheme == Scheme.PQ
        if (file == null || file.url.isEmpty()) { files.upload(m.media.file, isSealed, isPq); continue }
        val hasPath = file.path.isNotEmpty() && File(file.path).isFile
        // Звичайний OMEMO передає саме посилання, і без розширення отримувач не дізнався б, що це за файл
        val isNameless = isSealed && !isPq && hasPath && '.' in file.name && '.' !in Media.nameOf(file.url.substringBefore('#'))
        if (SealedFile.isLink(file.url) != isSealed || isNameless) {
          if (hasPath) {
            // Той самий файл уже на сервері в іншому вигляді: вивантажується окремо
            val copy = files.local(file.path, file.name, file.mime)
            store.setMedia(m, m.media.copy(file = copy.id))
            emit(TdApi.UpdateMessageContent(m.chatId, m.id, content(store.message(m.chatId, m.id)!!)))
            files.upload(copy.id, isSealed, isPq)
            continue
          } else {
            // Посилання не відповідає режиму шифрування чату: спершу завантажити файл, щоб вивантажити його належно (SEC-09)
            refuse(m.stanzaId, if (!isSealed) "Download the file first: it is encrypted, and this chat is not" else "Download the file first to send it encrypted")
            continue
          }
        }
        if (m.text != file.url) store.setText(m, file.url)
      }
      handed.add(m.stanzaId)
      val attachment = file?.let { Attachment(it.url, it.name, it.mime, it.size, m.media.width, m.media.height, m.media.seconds * 1000L) }
      send(Outgoing(peer.jid, m.stanzaId, peer.isRoom, attachment?.url ?: m.text, attachment, changes.replyOf(m), wantsMarks = peer.isRoom && groups.sharesReads(peer.id)), plan, m)
    }
    for (o in store.outbox()) {
      if (o.stanzaId in handed) continue
      val peer = store.peer(o.chatId)!!
      if (peer.isRoom && !groups.isJoined(peer.id)) continue
      // Реакції й видалення у звичайному OMEMO передаються відкрито, а в PQ-OMEMO2 ні
      val plan = when {
        o.encryption == Omemo.PQ -> plans.getOrPut(peer.id to Omemo.PQ) { pq.plan(peer, true) }
        o.kind == OutboxRow.Kind.EDIT || store.chat(peer.id)!!.encryption == Omemo.PQ -> planOf(peer)
        else -> Encryption.Plan.Plain
      }
      if (plan is Encryption.Plan.Wait) continue
      if (plan is Encryption.Plan.Ask) { undecided[o.chatId] = plan.keys; continue }
      if (plan is Encryption.Plan.Fail) { refuse(o.stanzaId, plan.reason); continue }
      handed.add(o.stanzaId)
      send(changes.toSend(o, peer), plan, if (o.kind == OutboxRow.Kind.EDIT) store.byRef(o.chatId, o.target).firstOrNull { it.outgoing } else null)
    }
    // Те, що ще завантажується, поточного питання не скасовує
    waitingForTrust.keys.retainAll { id -> id in undecided || plans.any { it.key.first == id && it.value is Encryption.Plan.Wait } }
    for ((chatId, keys) in undecided) {
      val question = waitingChanges(chatId) to keys.map { it.jid to it.fingerprint }
      if (waitingForTrust.put(chatId, question) != question) askTrust(chatId, keys, true)
    }
    for ((chatId, plan) in failed) CoreThread.post {
      if (isClosed) return@post
      stack(store.chat(chatId)?.encryption ?: return@post).retry(store.peer(chatId) ?: return@post)
      if (plan.isUnreadable) emit(UpdateCannotEncrypt(chatId, plan.reason))
    }
    checkOpenKeys()
    unsentReads.toList().forEach { id -> store.chat(id)?.let(::sendRead) }
  }

  /** Повідомлення, що чекають на рішення про нові ключі, разом із самими ключами: про те саме двічі не питаємо. */
  private val waitingForTrust = HashMap<Long, Any>()
  private val askedKeys = HashSet<Pair<String, String>>()

  private fun waitingChanges(chatId: Long) =
    store.pending().filter { it.chatId == chatId && it.stanzaId !in handed }.map { it.stanzaId } +
      store.outbox().filter { it.chatId == chatId && it.stanzaId !in handed && (it.kind == OutboxRow.Kind.EDIT || it.encryption == Omemo.PQ || store.chat(chatId)!!.encryption == Omemo.PQ) }.map { it.stanzaId }

  private fun askTrust(chatId: Long, keys: List<EncryptionKey>, isSending: Boolean) {
    keys.forEach { askedKeys += it.jid to it.fingerprint }
    emit(UpdateNewKeys(chatId, keys.toTypedArray(), isSending))
  }

  /** Повідомлення, які не вийшло зашифрувати, бо в співрозмовника немає ключів. */
  private val unencrypted = HashMap<Long, LinkedHashSet<String>>()

  private fun sendUnencrypted(chatId: Long): List<TdApi.Message?> {
    setEncryption(chatId, Omemo.OFF)
    val rows = unencrypted.remove(chatId).orEmpty().mapNotNull(store::outgoing).filter { it.chatId == chatId && it.state == Store.FAILED }
    return resend(chatId, rows).also { flushPending() }
  }

  private fun resend(chatId: Long, rows: List<MessageRow>): List<TdApi.Message?> {
    // Нові спершу: інакше видалення старого прибрало б і файл
    val sent = rows.map { send(chatId, it.text, it.media, changes.replyOf(it)) }
    if (rows.isNotEmpty()) deleteMessages(chatId, rows.map { it.id }.toLongArray())
    return sent
  }

  /** Відкриті чати, ключі яких ще завантажуються. true: чат щойно відкрито. */
  private val loadingKeys = HashMap<Long, Boolean>()

  /** Людину питають про нові ключі одразу, як вона відкрила чат, а не після першого повідомлення. */
  private fun loadKeys(chatId: Long) {
    val peer = store.peer(chatId) ?: return
    val c = store.chat(chatId) ?: return
    if (chatId !in openChats || effectiveMode(c) == Omemo.OFF) return
    stack(c.encryption).retry(peer)
    loadingKeys[chatId] = true
    checkOpenKeys()
    // Без зв'язку можна спитати лише про вже відомі
    if (chatId in loadingKeys) askAboutKeys(chatId, true)
  }

  private fun checkOpenKeys() {
    if (!isConnected || !isSynced) return
    for ((id, isOpening) in loadingKeys.toList()) {
      val c = store.chat(id)
      if (c == null || id !in openChats || effectiveMode(c) == Omemo.OFF) { loadingKeys -= id; continue }
      val peer = store.peer(id)!!
      if (peer.isRoom && !groups.isJoined(id)) continue
      if (stack(c.encryption).plan(peer, false) is Encryption.Plan.Wait) continue
      loadingKeys -= id
      askAboutKeys(id, isOpening)
    }
  }

  /** Питає про ключі відкритого чату, навіть якщо людина ще нічого не пише. */
  private fun askAboutKeys(chatId: Long, isOpening: Boolean) {
    if (chatId !in openChats) return
    val mode = effectiveMode(store.chat(chatId) ?: return)
    if (mode == Omemo.OFF) return
    val keys = stack(mode).undecided(store.peer(chatId) ?: return)
    if (keys.isEmpty()) return
    val isSending = chatId in waitingForTrust
    if (isSending && isOpening || keys.any { (it.jid to it.fingerprint) !in askedKeys }) askTrust(chatId, keys, isSending)
  }

  private fun skipNewKeys(chatId: Long) {
    if (waitingForTrust.remove(chatId) == null) return
    waitingChanges(chatId).forEach { onRejected(it, "The new encryption key has not been confirmed.") }
  }

  private fun send(o: Outgoing, plan: Encryption.Plan, m: MessageRow?) {
    val mode = (plan as? Encryption.Plan.Encrypt)?.scheme?.mode ?: Omemo.OFF
    val stack = stack(mode)
    val ready = try { stack.seal(o, plan) } catch (e: Exception) {
      Log.e("jabberx", "Не зашифровано", e)
      CoreThread.post { if (!isClosed) onRejected(o.stanzaId, "The message could not be encrypted") }
      return
    }
    if (m != null) store.setEncrypted(m, mode, if (mode == Omemo.OFF) "" else stack.signer)
    if (m != null && mode != Omemo.OFF && store.chat(m.chatId)!!.encryption == Omemo.AUTO) setEncryption(m.chatId, mode)
    transport?.sendMessage(ready)
  }

  internal fun setEncryption(chatId: Long, mode: Int) {
    if (store.chat(chatId)?.encryption == mode) return
    store.setEncryption(chatId, mode)
    showEncryption(chatId)
  }

  /** Чим шифруватимуться нові повідомлення, коли людина для цього чату нічого не вибирала. */
  internal fun effectiveMode(c: ChatRow) = when {
    c.encryption != Omemo.AUTO -> c.encryption
    !encryptsByDefault || omemo.isPossible(store.peer(c.id)!!) == false -> Omemo.OFF
    else -> Omemo.ON
  }

  private val shownEncryption = HashMap<Long, Int>()
  /** Замок у заголовку чату. */
  internal fun showEncryption(chatId: Long) {
    if (chatId !in knownChats) return
    val c = store.chat(chatId) ?: return
    // Поки про кімнату нічого не відомо, замок був би обіцянкою
    if (c.encryption == Omemo.AUTO && encryptsByDefault && omemo.isPossible(store.peer(chatId)!!) == null) return
    val mode = effectiveMode(c)
    if ((shownEncryption.put(chatId, mode) ?: Omemo.OFF) != mode) emit(UpdateChatEncryption(chatId, mode))
  }

  override fun onDevices(scheme: Scheme, jid: String, devices: List<Int>) {
    for (id in openChats) loadingKeys.putIfAbsent(id, false)
    (if (scheme == Scheme.PQ) pq else omemo).onDevices(jid, devices)
  }

  override fun onMessage(message: ChatMessage) {
    if (message.isRoom) return groups.onMessage(message)
    ingest(listOf(message), Origin.LIVE)
    if (isCaughtUp && message.archiveId.isNotEmpty()) rememberArchive(message.archiveId)
  }

  internal enum class Origin {
    /** Щойно надійшло через з'єднання. */
    LIVE,
    /** Пропущене, поки не було зв'язку: про нього треба сповістити. */
    MISSED,
    /** Стара історія: стає на своє місце мовчки. */
    HISTORY,
  }

  /**
   * Зберігає повідомлення одного джерела, від старих до нових, і один раз оновлює зачеплені чати.
   *
   * Час в архіві буває з точністю до секунди, а годинник сервера не збігається з місцевим, тому порядок задає
   * сусіднє повідомлення архіву: [neighbors] містить номер відомого сусіда для чату. Історія додається від нових
   * до старих, кожне перед сусідом; пропущене від старих до нових, кожне після сусіда.
   */
  internal fun ingest(list: List<ChatMessage>, origin: Origin, neighbors: MutableMap<Long, Long> = HashMap()) {
    val isHistory = origin == Origin.HISTORY
    val fresh = ArrayList<MessageRow>()
    val oldLast = HashMap<Long, Long?>()
    val firstUnread = HashMap<Long, Long?>()
    val batch = Changes.Batch()
    val marks = ArrayList<ChatMessage>()
    val keys = ArrayList<MessageRow>()
    receipts.clear()
    revealed.clear()
    store.transaction {
      omemo.reveal(list)
      pq.reveal(list)
      for (raw in if (isHistory) list.asReversed() else list) {
        if (raw.call != null) continue
        val m = if (raw.sealed == null) raw else stack(raw.sealed.scheme.mode).open(raw, isHistory) ?: continue
        if (m.deliveredId.isNotEmpty() || m.displayedId.isNotEmpty()) marks += m
        if (m.isAction && changes.apply(m, origin, batch)) {
          // Conversations чекає підтвердження й на виправлення
          if (!isHistory && !m.outgoing && !m.isRoom) store.peer(m.peer)?.let { confirm(it, m) }
          // Прибране ще до показу зникає мовчки
          for ((chatId, id) in batch.removed.toList()) if (fresh.removeAll { it.chatId == chatId && it.id == id }) {
            batch.removed -= chatId to id
            val file = store.message(chatId, id)?.media?.file
            store.deleteMessage(chatId, id)
            dropFiles(listOfNotNull(file))
          }
          continue
        }
        if (m.body.isEmpty()) continue
        val peer = if (m.isRoom) store.peer(m.peer)?.takeIf { it.isRoom } ?: continue else peerFor(m.peer)
        // Особисту станзу з адреси самої кімнати нема куди віднести
        if (peer.isRoom != m.isRoom) continue
        ensureChat(peer.id)
        if (peer.id !in oldLast) {
          oldLast[peer.id] = store.lastMessage(peer.id)?.id
          firstUnread[peer.id] = store.firstUnread(peer.id)
        }
        val row = insert(peer, m, origin, neighbors) ?: continue
        fresh += row
        if (!row.outgoing && Pgp.hasKey(m.body)) keys += row
        // Відповідати слабше, ніж написали нам, не можна навіть незнайомцеві
        if (!isHistory && m.sealed != null && !m.sealed.isPgp && encryptsByDefault && m.body !in Pgp.PROBLEMS && store.chat(peer.id)?.encryption == Omemo.AUTO) setEncryption(peer.id, m.encryption)
        if (row.outgoing && !isHistory) readInbox(peer.id, row.id)
      }
      for ((chatId, rows) in fresh.groupBy { it.chatId }) changes.linkQuotes(chatId, rows, isHistory)
      if (isHistory) for ((chatId, rows) in fresh.groupBy { it.chatId }) {
        // Історія не стає непрочитаною, але й не робить прочитаним те, що надійшло раніше за неї
        val limit = firstUnread[chatId]?.minus(1) ?: Long.MAX_VALUE
        store.setReadSilently(chatId, minOf(rows.maxOf { it.id }, limit))
      }
    }
    fresh.replaceAll { store.message(it.chatId, it.id)!! }
    for ((chatId, id) in revealed) {
      emit(TdApi.UpdateMessageContent(chatId, id, content(store.message(chatId, id)!!)))
      if (store.lastMessage(chatId)?.id == id) emitLastMessage(chatId)
    }
    if (!isHistory) fresh.forEach { emit(TdApi.UpdateNewMessage(message(it))) }
    for (chatId in fresh.map { it.chatId }.distinct()) {
      if (store.lastMessage(chatId)?.id != oldLast[chatId]) emitLastMessage(chatId)
      val c = store.chat(chatId)!!
      emit(TdApi.UpdateChatReadInbox(chatId, c.readInbox, c.unread))
    }
    // Позначки часто надходять на тій самій сторінці, що й повідомлення, тому сповіщення показуються після них
    (if (isHistory) marks.asReversed() else marks).forEach { applyMarks(it, isHistory) }
    receipts.toList().also { receipts.clear() }.forEach { (peer, id) -> pq.sendMark(Outgoing(peer.jid, UUID.randomUUID().toString(), false, deliveredId = id), peer) }
    val new = fresh.mapTo(HashSet()) { it.chatId to it.id }
    batch.removed.distinct().forEach { (chatId, id) -> store.message(chatId, id)?.let { keep(it, true, System.currentTimeMillis()) } }
    batch.removed.groupBy({ it.first }, { it.second }).forEach { (chatId, ids) -> deleteMessages(chatId, ids.toLongArray()) }
    batch.edited.filter { it !in new }.forEach { (chatId, id) -> changes.emitEdited(chatId, id) }
    batch.reacted.filter { it !in new }.forEach { (chatId, id) -> changes.emitReactions(chatId, id) }
    if (isSynced && isConnected) for (scheme in list.mapNotNull { it.sealed?.scheme }.distinct()) stack(scheme.mode).settle()
    keys.forEach { learnKey(it, it.text.toByteArray()) }
    list.filter { it.call != null }.ifEmpty { null }?.let { calls.ingest(it, origin) }
    if (origin == Origin.LIVE) fresh.filter { it.isEncrypted }.map { it.chatId }.distinct().forEach { askAboutKeys(it, false) }
    if (fresh.isEmpty()) return
    updateCounters()
    // Лише для нового: стара історія не повинна породжувати сотні запитів
    if (!isHistory) fresh.filter { it.media != null && !it.outgoing && !isFileOfStranger(it.media.file) }.forEach { m ->
      files.measure(m.media!!.file) {
        store.message(m.chatId, m.id)?.let { emit(TdApi.UpdateMessageContent(it.chatId, it.id, content(it))) }
      }
    }
    fresh.filter { it.notificationId != 0 }.groupBy { it.chatId }.forEach { (chatId, rows) -> notifyAbout(chatId, rows) }
  }

  /** Повідомлення, вміст яких з'ясувався аж тепер. */
  private val revealed = ArrayList<Pair<Long, Long>>()

  private fun confirm(peer: PeerRow, m: ChatMessage) {
    if (!m.wantsReceipt || !peer.inRoster || m.stanzaId.isEmpty()) return
    // Зашифрована станза не повинна залежати від долі цієї транзакції
    if (m.encryption == Omemo.PQ) receipts += peer to m.stanzaId else transport?.sendDelivered(peer.jid, m.stanzaId)
  }

  private fun insert(peer: PeerRow, m: ChatMessage, origin: Origin, neighbors: MutableMap<Long, Long>): MessageRow? {
    val isHistory = origin == Origin.HISTORY
    val neighbor = neighbors[peer.id]
    val author = if (m.isRoom && m.nick.isNotEmpty()) groups.author(peer.id, m) else null
    val outgoing = m.outgoing || peer.id == me.id || author?.id == me.id
    store.same(peer.id, outgoing, m)?.let { known ->
      if (known.archiveId.isEmpty() && m.archiveId.isNotEmpty()) store.setArchiveId(known, m.archiveId)
      // В архіві воно лише тому, що сервер його прийняв
      if (outgoing && known.state == Store.PENDING) onAccepted(known.stanzaId)
      neighbors[peer.id] = if (neighbor == null || isHistory) known.id else maxOf(neighbor, known.id)
      if ((known.text == Omemo.UNREADABLE || known.text == Pgp.NO_KEY) && m.body !in Pgp.PROBLEMS) {
        store.reveal(known, m.body, m.attachment?.let(::mediaOf), m.encryption)
        revealed += known.chatId to known.id
      }
      return null
    }
    val chat = store.chat(peer.id)!!
    if (m.delayed && (store.isDeleted(peer.id, m) || m.millis <= chat.cleared)) return null
    val sent = minOf(m.millis, System.currentTimeMillis())
    val time = when {
      origin == Origin.LIVE && !m.delayed -> nextTime(peer.id, sent)
      isHistory -> if (neighbor == null) sent else minOf(sent, (neighbor shr 20) - 1)
      else -> maxOf(
        sent,
        if (neighbor == null) 0L else (neighbor shr 20) + 1,
        // Інакше пропущене повідомлення сховалося б за позначкою прочитання
        if (outgoing) 0L else (chat.readInbox shr 20) + 1,
      )
    }
    val isSeen = outgoing || isHistory || (peer.id in openChats && isAppOnline)
    val notify = notificationsEnabled && !isSeen && !isMuted(chat)
    store.setListed(peer.id, true)
    if (!outgoing && !isHistory) confirm(peer, m)
    val added = store.addMessage(peer.id, time, m.stanzaId, outgoing, Store.DONE, m.body,
      if (notify) store.nextNotificationId() else 0, (sent / 1000).toInt(), m.archiveId, m.markable, isHistory,
      sender = if (outgoing) 0 else author?.id ?: 0, media = m.attachment?.let(::mediaOf),
      reply = m.reply, occupant = m.occupant, isPlain = m.isPlain, encryption = m.encryption, signer = m.signer)
    neighbors[peer.id] = added.id
    return changes.settle(added)
  }

  // Потрібне для [Changes]

  internal fun authorOf(room: Long, m: ChatMessage) = groups.author(room, m)
  internal fun canWrite(chatId: Long) = chatId > 0 || store.room(chatId)!!.wanted && groups.canSpeak(chatId)
  internal fun isModerator(room: Long) = groups.canModerate(room)

  /** Адреса автора, якою її бачить співрозмовник. */
  internal fun addressOf(m: MessageRow) = when {
    m.chatId < 0 -> groups.addressOf(m.chatId, if (m.outgoing) me.id else m.sender)
    m.outgoing -> me.jid
    else -> store.peer(m.chatId)!!.jid
  }

  internal fun mediaOf(a: Attachment): Media {
    // Файл OpenPGP показується тим, чим стане після відкриття
    val inner = a.name.takeIf { Files.isPgp(a.url) && pgp.own != null && it.endsWith(".pgp", true) }?.dropLast(4)?.ifEmpty { null }
    val name = inner ?: a.name
    val mime = inner?.let(SyncFunctions::mimeType) ?: a.mime
    val file = files.remote(a.url, name, mime, a.size)
    return Media(Media.kindOf(mime, name), file.id, a.width, a.height, ((a.millis + 500) / 1000).toInt())
  }

  // Позначки доставки й прочитання

  private fun applyMarks(m: ChatMessage, isHistory: Boolean) {
    if (m.isRoom) return applyRoomMark(m, isHistory)
    if (m.deliveredId.isEmpty() && m.displayedId.isEmpty()) return
    val chatId = store.peer(m.peer)?.id ?: return
    if (!m.outgoing && !isHistory && m.deliveredId.startsWith(Calls.PROPOSE_ID)) return calls.onReceipt(m.deliveredId)
    if (store.chat(chatId) == null) return
    if (m.outgoing) {
      if (m.displayedId.isEmpty()) return
      // Прочитано на іншому нашому пристрої; співрозмовник уже про це знає
      val row = store.byStanza(chatId, false, m.displayedId) ?: return
      if (isForged(row, m)) return
      store.setReadSent(chatId, row.id)
      readInbox(chatId, row.id)
      return
    }
    if (listOf(m.deliveredId, m.displayedId).any { id -> store.byStanza(chatId, true, id)?.let { isForged(it, m) } == true }) return
    if (m.deliveredId.isNotEmpty()) markDelivered(chatId, m.deliveredId)
    if (m.displayedId.isNotEmpty()) {
      val row = markDelivered(chatId, m.displayedId)
      when {
        row != null -> readOutbox(chatId, row.id)
        // Саме повідомлення на старішій сторінці, ще не завантаженій
        isHistory -> readOutbox(chatId, m.millis shl 20)
      }
    }
  }

  private fun applyRoomMark(m: ChatMessage, isHistory: Boolean) {
    val room = store.peer(m.peer)?.takeIf { it.isRoom } ?: return
    if (m.displayedId.isEmpty() || m.nick.isEmpty() || store.chat(room.id) == null) return
    val row = store.byRef(room.id, m.displayedId).firstOrNull()
    if (row != null && isForged(row, m)) return
    // Самого повідомлення ще не завантажено, але прочитане закінчується не пізніше за початок завантаженого
    val upTo = row?.id ?: if (isHistory) store.oldestMessage(room.id) - 1 else return
    if (upTo <= 0) return
    val reader = groups.author(room.id, m)
    if (reader.id == me.id) {
      // Прочитано на іншому нашому пристрої
      store.setReadSent(room.id, upTo)
      return readInbox(room.id, upTo)
    }
    store.addReader(room.id, reader.id, upTo, m.millis)
    readOutbox(room.id, upTo)
  }

  /** Відкриту позначку про повідомлення PQ-OMEMO2 міг вигадати й сервер. */
  private fun isForged(row: MessageRow, mark: ChatMessage) = row.encryption == Omemo.PQ && mark.encryption != Omemo.PQ
  /** Кому підтвердити доставку захищених повідомлень після запису сторінки. */
  private val receipts = ArrayList<Pair<PeerRow, String>>()
  /** Чати, де прочитане ще не вийшло зашифрувати. */
  private val unsentReads = HashSet<Long>()

  private fun markDelivered(chatId: Long, stanzaId: String): MessageRow? {
    var row = store.byStanza(chatId, true, stanzaId) ?: return null
    // Відповідь співрозмовника може випередити підтвердження сервера
    if (row.state == Store.PENDING) {
      onAccepted(stanzaId)
      row = store.byStanza(chatId, true, stanzaId) ?: return null
    }
    if (!row.delivered) {
      store.setDelivered(row)
      emit(UpdateMessageDelivered(chatId, row.id))
      if (store.lastMessage(chatId)?.id == row.id) emitLastMessage(chatId)
    }
    return row
  }

  private fun readOutbox(chatId: Long, upTo: Long) {
    if (upTo <= store.chat(chatId)!!.readOutbox) return
    store.setReadOutbox(chatId, upTo)
    emit(TdApi.UpdateChatReadOutbox(chatId, upTo))
  }

  /** Повідомляє співрозмовникові, що прочитано. Без зв'язку це відкладається до з'єднання. */
  internal fun sendRead(c: ChatRow) {
    if (!isConnected || c.readInbox <= c.readSent) return
    if (c.id < 0) return sendReadToRoom(c)
    val row = store.lastMarkable(c.id, c.readSent, c.readInbox)
    val peer = store.peer(c.id)!!
    unsentReads.remove(c.id)
    if (row != null && peer.inRoster) {
      if (row.encryption != Omemo.PQ) transport?.sendDisplayed(peer.jid, row.stanzaId)
      else if (!pq.sendMark(Outgoing(peer.jid, UUID.randomUUID().toString(), false, displayedId = row.stanzaId), peer)) { unsentReads += c.id; return }
    }
    store.setReadSent(c.id, c.readInbox)
  }

  /** Лише там, де учасники й так бачать адреси одне одного. */
  private fun sendReadToRoom(c: ChatRow) {
    if (!groups.sharesReads(c.id)) return
    val row = store.lastNumbered(c.id, c.readSent, c.readInbox)
    val peer = store.peer(c.id)!!
    unsentReads.remove(c.id)
    if (row != null) {
      val id = row.archiveId.ifEmpty { row.stanzaId }
      if (row.encryption != Omemo.PQ) transport?.sendDisplayed(peer.jid, id, true)
      else if (!pq.sendMark(Outgoing(peer.jid, UUID.randomUUID().toString(), true, displayedId = id), peer)) { unsentReads += c.id; return }
    }
    store.setReadSent(c.id, c.readInbox)
  }

  // Архів сервера (XEP-0313)

  internal fun queryArchive(room: String? = null, with: String? = null, after: String? = null, before: String? = null, startMillis: Long = 0, limit: Int = PAGE, done: (ArchivePage?, ArchiveFailure?) -> Unit) {
    val id = "archive-" + UUID.randomUUID()
    queries[id] = done
    transport?.queryArchive(ArchiveQuery(id, with, after, before, startMillis, limit, room))
    CoreThread.postDelayed({
      if (id in queries) {
        transport?.forgetArchive(id)
        onArchiveFailed(id, ArchiveFailure.NO_ANSWER)
        if (isConnected) transport?.ping()
      }
    }, archiveSeconds)
  }

  override fun onArchivePage(queryId: String, page: ArchivePage) {
    queries.remove(queryId)?.invoke(page, null)
  }

  override fun onArchiveFailed(queryId: String, failure: ArchiveFailure) {
    queries.remove(queryId)?.invoke(null, failure)
  }

  private fun failQueries() {
    val waiting = queries.values.toList()
    queries.clear()
    waiting.forEach { it(null, ArchiveFailure.NO_ANSWER) }
  }

  /** Усе до [archiveId] включно вже в базі. */
  private fun rememberArchive(archiveId: String) {
    store.setOption(ARCHIVE_LAST, archiveId)
    store.setOption(ARCHIVE_TIME, System.currentTimeMillis().toString())
  }

  private fun startSync() {
    isSynced = false
    isCaughtUp = false
    val id = ++syncId
    if (store.option(ARCHIVE_TIME) == null && (store.newestMillis() == 0L || store.option(BACKFILL_PAGES) != null)) {
      store.setOption(BACKFILL_PAGES, FIRST_PAGES.toString())
      loadRecent(id, "")
    } else {
      val last = store.option(ARCHIVE_LAST)?.ifEmpty { null }
      // Усе після останнього номера новіше за все, що вже отримано з архіву
      catchUp(id, last, neighbors = if (last == null) HashMap() else store.newestArchived().toMutableMap())
    }
  }

  /** Від останнього відомого повідомлення вперед, поки архів не закінчиться. */
  private fun catchUp(id: Int, after: String?, historyBefore: Long = 0, neighbors: MutableMap<Long, Long> = HashMap()) {
    // Без номера відлік іде від часу; запас на розбіжність годинників, повтори відсіюються
    val known = if (after != null) 0L else store.option(ARCHIVE_TIME)?.toLongOrNull() ?: store.newestMillis()
    // Невідоме, але давніше за попередню синхронізацію: історія, а не нові повідомлення
    val border = if (after != null) historyBefore else known - CLOCK_ERROR
    queryArchive(after = after, startMillis = maxOf(known - CLOCK_MARGIN, 0L)) { page, failure ->
      if (id != syncId) return@queryArchive
      when {
        page != null -> {
          val (old, new) = page.messages.partition { it.millis < border }
          if (old.isNotEmpty()) ingest(old, Origin.HISTORY)
          ingest(new, Origin.MISSED, neighbors)
          startArchiveOfChats(page.messages)
          if (page.last.isNotEmpty()) rememberArchive(page.last)
          if (page.complete || page.last.isEmpty()) {
            isCaughtUp = true
            val before = store.option(BACKFILL_BEFORE).orEmpty()
            if (before.isEmpty()) finishSync() else loadRecent(id, before)
          } else catchUp(id, page.last, border, neighbors)
        }
        failure == ArchiveFailure.EXPIRED && after != null -> catchUp(id, null)
        else -> finishSync(failure)
      }
    }
  }

  /** Після першого входу: найновіші повідомлення всіх чатів, від нових сторінок до старих. */
  private fun loadRecent(id: Int, before: String) {
    queryArchive(before = before) { page, failure ->
      if (id != syncId) return@queryArchive
      if (page == null) {
        if (failure == ArchiveFailure.EXPIRED) store.setOption(BACKFILL_BEFORE, "")
        return@queryArchive finishSync(failure)
      }
      ingestOlder(page.messages)
      // Лише після збереження: інакше після збою посередині сторінка не завантажилась би вже ніколи
      if (before.isEmpty()) {
        rememberArchive(page.last)
        isCaughtUp = true
      }
      page.messages.groupBy { it.peer }.forEach { (jid, list) ->
        store.peer(jid)?.let { store.setArchiveFirst(it.id, list.first().archiveId) }
      }
      val left = (store.option(BACKFILL_PAGES)?.toIntOrNull() ?: 0) - 1
      val isLast = page.complete || page.first.isEmpty() || left <= 0
      store.transaction {
        store.setOption(BACKFILL_PAGES, left.toString())
        store.setOption(BACKFILL_BEFORE, if (isLast) "" else page.first)
      }
      if (isLast) finishSync() else loadRecent(id, page.first)
    }
  }

  /** Сторінка, старіша за все відоме з архіву. */
  internal fun ingestOlder(messages: List<ChatMessage>, room: Long? = null) {
    val neighbors = HashMap<Long, Long>()
    for (jid in messages.map { it.peer }.distinct()) {
      val id = room ?: store.peer(jid)?.id ?: continue
      store.oldestArchived(id)?.let { neighbors[id] = it }
    }
    ingest(messages, Origin.HISTORY, neighbors)
  }

  /** Для чатів, про архів яких ще нічого не відомо: старіше за це повідомлення довантажується під час гортання. */
  private fun startArchiveOfChats(messages: List<ChatMessage>) {
    for (m in messages) {
      val c = store.peer(m.peer)?.let { store.chat(it.id) } ?: continue
      if (c.archiveFirst.isEmpty() && m.archiveId.isNotEmpty()) store.setArchiveFirst(c.id, m.archiveId)
    }
  }

  private fun finishSync(failure: ArchiveFailure? = null) {
    hasArchive = failure != ArchiveFailure.REFUSED
    isSynced = true
    if (isConnected) { omemo.settle(); pq.settle() }
    flushPending()
    store.chats().forEach(::sendRead)
    val waiting = afterSync.toList()
    afterSync.clear()
    waiting.forEach { it() }
    offerContacts()
    readAgain()
  }

  // Резервна копія

  private fun importBackup(q: ImportBackup, reply: (TdApi.Object) -> Unit) = files.work {
    val result = try {
      Backup.open(File(q.path), q.passphrase, me.jid).use { backup ->
        val contents = backup.contents
        // Групу додає закладка або сама людина; сама лише історія не привід до неї приєднуватися
        val missing = inCore { contents.chats.values.filter { (jid, isRoom) -> isRoom && store.peer(jid.substringBefore('/'))?.isRoom != true } }
        var count = 0
        val batch = ArrayList<ChatMessage>()
        fun flush() {
          if (batch.isEmpty()) return
          val page = batch.sortedBy { it.millis }
          batch.clear()
          count += inCore {
            val before = store.countMessages()
            ingest(page, Origin.HISTORY)
            store.countMessages() - before + revealed.size
          }
        }
        val restored = RestoredFiles()
        try {
          backup.messages { row ->
            Backup.message(row, contents.chats)?.let { m ->
              batch += m
              row["relativeFilePath"]?.let { if (m.attachment != null) restored.urls[it] = m.attachment.url }
            }
            if (batch.size >= 500) flush()
          }
          flush()
          if (restored.urls.isNotEmpty()) backup.attachments(restored::add)
          restored.finish()
        } finally {
          restored.drop()
        }
        val hasKeys = inCore {
          for ((jid, id, pqKey) in contents.pqPins) if (store.pin(jid, id) == null) store.setPin(jid, id, pqKey)
          for ((jid, id) in contents.distrusted) for (table in listOf(store.omemo, store.pq)) {
            table.devices(jid).filter { it.identity != null && it.identity.contentEquals(id) && it.trust != KeyTrust.VERIFIED }
              .forEach { table.setDevice(DeviceRow(it.jid, it.device, it.identity, KeyTrust.DISTRUSTED, it.isActive, it.seen)) }
          }
          val records = contents.records + contents.keys?.records().orEmpty()
          // Кожен вид ключів додається окремо
          val added = listOf(omemo, pq).map { it.addOld(records) }.any { it }
          val isPgpAdded = contents.pgp?.let(pgp::restore) == true
          // В архіві лежить зашифрованим те, що надійшло після копії, і те, чого старий пристрій не встиг отримати до неї
          if (added) readAgain(minOf(contents.header.millis, store.firstWithText(Omemo.UNREADABLE) ?: Long.MAX_VALUE))
          if (isPgpAdded) store.firstWithText(Pgp.NO_KEY)?.let(::readAgain)
          added || isPgpAdded
        }
        BackupResult(count, hasKeys, missing.size, restored.count)
      }
    } catch (e: Throwable) {
      Log.w(TAG, "Копію не прочитано: ${e.javaClass.simpleName}: ${e.message}")
      if (e is Backup.WrongPassphrase) TdApi.Error(ImportBackup.ERROR_PASSPHRASE, "Wrong passphrase") else invalid(e.message ?: "The backup can’t be read")
    }
    CoreThread.post { reply(result) }
  }

  /** Складає вкладення з копії з частин, які йдуть підряд. */
  private inner class RestoredFiles {
    /** Яким шляхом файл названо в повідомленні, і його адреса. */
    val urls = HashMap<String, String>()
    var count = 0
    private var path = ""
    private var next = 0
    private var part: File? = null

    fun add(path: String, number: Int, bytes: ByteArray?) {
      if (path != this.path) { finish(); this.path = path; next = 0 }
      // Файл без повідомлення нам ні до чого, а без якоїсь частини він зіпсований
      if (path !in urls || next < 0) return
      if (bytes == null || number != next++) { next = -1; return drop() }
      val file = part ?: files.temporary().also { part = it }
      try {
        java.io.FileOutputStream(file, true).use { it.write(bytes) }
      } catch (e: java.io.IOException) {
        Log.w(TAG, "Вкладення з копії: ${e.message}")
        next = -1
        drop()
      }
    }

    fun finish() {
      val file = part ?: return
      part = null
      if (inCore { files.restore(urls.getValue(path), file) }) count++
    }

    fun drop() { part?.delete(); part = null }
  }

  private fun backupSchedule() = JSONObject(store.option(BACKUP_SCHEDULE) ?: "{}").let { s ->
    val copies = s.optJSONArray("copies")
    BackupSchedule(s.optInt("days"), s.optString("folder"), s.optInt("saved"), s.optString("error"), Array(copies?.length() ?: 0) { copies!!.getString(it) })
  }

  private fun saveSchedule(s: BackupSchedule) = store.setOption(BACKUP_SCHEDULE,
    JSONObject().put("days", s.days).put("folder", s.folder).put("saved", s.savedDate).put("error", s.error).put("copies", org.json.JSONArray(s.copies.toList())).toString())

  private fun setBackupSchedule(q: SetBackupSchedule): TdApi.Object {
    val old = backupSchedule()
    if (q.days <= 0) {
      saveSchedule(BackupSchedule(0, "", 0, "", emptyArray()))
      store.setOption(BACKUP_PASSWORD, "")
      return TdApi.Ok()
    }
    if (q.folder.isEmpty() && old.folder.isEmpty() || q.passphrase.isEmpty() && store.option(BACKUP_PASSWORD).isNullOrEmpty()) return invalid("No folder or password")
    if (q.passphrase.isNotEmpty()) store.setOption(BACKUP_PASSWORD, seal(q.passphrase))
    val isMoved = q.folder.isNotEmpty() && q.folder != old.folder
    // Копії в попередній теці вже не наші: прибирати їх там не буде нікому
    saveSchedule(BackupSchedule(q.days, q.folder.ifEmpty { old.folder }, old.savedDate, "", if (isMoved) emptyArray() else old.copies))
    return TdApi.Ok()
  }

  private fun setBackupResult(q: SetBackupResult): TdApi.Object {
    val old = backupSchedule()
    if (old.days == 0) return TdApi.Ok()
    saveSchedule(BackupSchedule(old.days, old.folder, if (q.error.isEmpty()) (System.currentTimeMillis() / 1000).toInt() else old.savedDate, q.error, q.copies))
    // Без копії можна лишитися непомітно, тому про першу ж невдачу треба сказати
    if (q.error.isNotEmpty() && old.error.isEmpty()) report("backup", CoreTexts.show("The scheduled copy of messages and keys wasn’t saved. Check the chosen folder in the settings."))
    if (q.error.isEmpty() && reportedProblem == "backup") reportedProblem = null
    return TdApi.Ok()
  }

  private fun exportBackup(q: ExportBackup, reply: (TdApi.Object) -> Unit) {
    val keys = store.transaction { OmemoKeys(store).copy() }
    val records = store.transaction { store.oldRecords() + if (PqNative.isAvailable) PqKeys(store, me.jid).copy() else emptyList() }
    val devices = store.omemo.allDevices().filter { it.identity != null }
    val pqDevices = if (q.isForConversations) emptyList() else store.pq.allDevices().filter { it.identity != null }
    fun DeviceRow.hex() = PgpCrypto.hex(identity!!)
    // Який саме пристрій це надіслав, не збережено. Позначити повідомлення довіреним чесно, лише якщо людина довіряє їм усім
    val trusted = devices.groupBy { it.jid }.filterValues { list -> list.all { it.isUsable } }.mapValues { (_, list) -> list.maxBy { it.seen }.hex() } +
      (me.jid to PgpCrypto.hex(omemo.publicKey))
    val secret = pgp.own?.pgpSecretKeyRing?.encoded
    // Копії кількох облікових записів можуть опинитися в одній базі
    fun unique(name: String) = UUID.nameUUIDFromBytes("${me.jid}/$name".toByteArray()).toString()
    val account = unique("")
    val chats = store.chats().map { store.peer(it.id)!! }.filter { it.kind != Store.OCCUPANT && !Address.isFeed(it.jid) }
    files.work {
      var count = 0
      val result = try {
        Backup.save(File(q.path), me.jid, q.passphrase, q.isForConversations) { write ->
          write("accounts", mapOf("uuid" to account, "username" to Address.local(me.jid), "server" to me.jid.substringAfter('@'),
            // За збігом із паролем копії інші клієнти перевіряють, чи вона справжня
            "password" to q.passphrase, "options" to 0, "keys" to JSONObject().put("axolotl_reg_id", keys.device.toString())))
          for (peer in chats) {
            val uuid = unique("c${peer.id}")
            val first = inCore { store.messagesAfter(peer.id, 0, 1) }.firstOrNull() ?: continue
            write("conversations", mapOf("uuid" to uuid, "accountUuid" to account, "contactJid" to peer.jid, "created" to (first.id shr 20), "status" to 0, "mode" to if (peer.isRoom) 1 else 0, "attributes" to "{}"))
            var last = 0L
            while (true) {
              val page = inCore { store.messagesAfter(peer.id, last, 500).map { it to backupRow(peer, it, uuid, unique("m${peer.id}-${it.id}"), q.isForConversations, trusted) } }
              last = page.lastOrNull()?.first?.id ?: break
              for ((_, row) in page) if (row != null) { write("messages", row); count++ }
            }
          }
          for ((id, record) in keys.preKeys) write("prekeys", mapOf("account" to account, "id" to id, "key" to Backup.encode(record)))
          for ((id, record) in keys.signed) write("signed_prekeys", mapOf("account" to account, "id" to id, "key" to Backup.encode(record)))
          for (s in keys.sessions) write("sessions", mapOf("account" to account, "name" to s.jid, "device_id" to s.device, "key" to Backup.encode(s.record)))
          write("identities", mapOf("account" to account, "name" to me.jid, "ownkey" to 1, "fingerprint" to PgpCrypto.hex(omemo.publicKey), "trust" to "VERIFIED", "active" to 1, "key" to Backup.encode(keys.identity)))
          // Без них інший клієнт довірився б і тим ключам, які людина відхилила
          for (d in devices + pqDevices) write("identities", mapOf("account" to account, "name" to d.jid, "ownkey" to 0, "fingerprint" to d.hex(),
            "trust" to when (d.trust) { KeyTrust.UNDECIDED -> "UNDECIDED"; KeyTrust.TRUSTED -> "TRUSTED"; KeyTrust.VERIFIED -> "VERIFIED"; KeyTrust.DISTRUSTED -> "UNTRUSTED" },
            "active" to if (d.isActive) 1 else 0, "last_activation" to d.seen, "key" to Backup.encode(d.identity!!)))
          for (d in pqDevices) inCore { store.pin(d.jid, d.identity!!) }?.let { write("omemo2_pq_identities", mapOf("account" to account, "name" to d.jid, "fingerprint" to d.hex(), "pq_key" to Backup.encode(it))) }
          for (k in records) write(Backup.KEYS, mapOf("device" to k.device, "kind" to k.kind.name, "name" to k.name, "id" to k.id, "key" to Backup.encode(k.data)))
          if (secret != null) write(Backup.PGP, mapOf("key" to Backup.encode(secret)))
        }
        BackupResult(count, true, 0)
      } catch (e: Throwable) {
        Log.w(TAG, "Копію не записано: ${e.javaClass.simpleName}: ${e.message}")
        File(q.path).delete()
        invalid(e.message ?: "The backup can’t be saved")
      }
      CoreThread.post { reply(result) }
    }
  }

  /** null для того, що нікому не потрібне: ненадісланого, службового, непрочитного. */
  private fun backupRow(peer: PeerRow, m: MessageRow, chat: String, uuid: String, isForConversations: Boolean, trusted: Map<String, String>): Map<String, Any?>? {
    if (m.service || m.state != Store.DONE || m.text in Pgp.PROBLEMS) return null
    val file = m.media?.let { store.file(it.file) }
    if (m.media != null && file?.url.isNullOrEmpty()) return null
    val author = if (peer.isRoom && !m.outgoing) store.peer(m.sender) ?: return null else null
    return mapOf("uuid" to uuid, "conversationUuid" to chat, "timeSent" to (m.id shr 20),
      "counterpart" to if (author == null) peer.jid else if (author.kind == Store.OCCUPANT) author.jid else "${peer.jid}/${author.nick.ifEmpty { Address.local(author.jid) }}",
      "trueCounterpart" to author?.jid?.takeIf { author.kind == Store.PERSON },
      "body" to if (file == null) m.text else file.url, Backup.FILE to file?.let { "${it.size}|${m.media!!.width}|${m.media.height}|${m.media.seconds}" }, "oob" to if (file == null) 0 else 1,
      "encryption" to when (m.encryption) { Omemo.OFF -> 0; Omemo.PGP -> 3; Omemo.PQ -> if (isForConversations) 5 else 8; else -> 5 }, "status" to if (m.outgoing) 2 else 0,
      "axolotl_fingerprint" to if (m.encryption == Omemo.ON || m.encryption == Omemo.PQ && isForConversations) trusted[if (m.outgoing) me.jid else author?.jid ?: peer.jid] else m.signer.ifEmpty { null },
      "type" to 0, "read" to 1, "edited" to "[]", "readByMarkers" to "[]", "remoteMsgId" to m.stanzaId, "serverMsgId" to m.archiveId)
  }

  /** Виконує [block] у потоці ядра й чекає на нього. */
  private fun <T> inCore(block: () -> T): T {
    val task = FutureTask { if (isClosed) throw IOException("The account is closed"); block() }
    CoreThread.post(task)
    try { return task.get() } catch (e: ExecutionException) { throw e.cause as? Exception ?: e }
  }

  private var isReadingAgain = false

  private fun readAgain(since: Long) {
    val old = store.option(READ_AGAIN)?.toLongOrNull() ?: Long.MAX_VALUE
    store.setOption(READ_AGAIN, minOf(old, since - CLOCK_ERROR).toString())
    if (isSynced) readAgain()
  }

  /** Переглядає архів від часу резервної копії, від давніх до нових: ключі з неї могли відкрити раніше непрочитне. */
  private fun readAgain() {
    val since = store.option(READ_AGAIN)?.toLongOrNull() ?: return
    if (isReadingAgain || !isConnected) return
    isReadingAgain = true
    val rooms = store.rooms().filter { it.wanted && it.hasArchive }.map { store.peer(it.id)!!.jid }.filterNot(Address::isFeed)
    var isComplete = true
    fun read(sources: List<String?>, after: String?) {
      val room = sources.firstOrNull()
      if (sources.isEmpty()) {
        isReadingAgain = false
        if (isComplete) store.setOption(READ_AGAIN, "")
        return
      }
      queryArchive(room = room, after = after, startMillis = maxOf(since, 0L)) { page, failure ->
        // Відмову отримано назавжди, а після розриву спроба повториться
        if (page == null) { if (failure == ArchiveFailure.NO_ANSWER) { isComplete = false; isReadingAgain = false } else read(sources.drop(1), null); return@queryArchive }
        ingest(page.messages, Origin.HISTORY)
        if (page.complete || page.last.isEmpty()) read(sources.drop(1), null) else read(sources, page.last)
      }
    }
    read(listOf<String?>(null) + rooms, null)
  }

  /** Історія чату; коли місцева закінчилася, відповідь чекає на сторінку з архіву. */
  fun history(q: TdApi.GetChatHistory, reply: (TdApi.Object) -> Unit) {
    fun local() = store.history(q.chatId, q.fromMessageId, q.offset, q.limit.coerceIn(1, 100))
    val rows = local()
    if (rows.isNotEmpty() || q.onlyLocal || !canLoadOlder(q.chatId)) {
      return reply(messages(rows, store.countMessages(q.chatId)))
    }
    loadOlder(q.chatId, 0, { local().isNotEmpty() }) {
      reply(if (isClosed) TdApi.Error(500, "Closed") else messages(local(), store.countMessages(q.chatId)))
    }
  }

  internal fun canLoadOlder(chatId: Long) = isConnected && store.chat(chatId)?.archiveDone == false &&
    if (chatId < 0) groups.isJoined(chatId) && store.room(chatId)!!.hasArchive else hasArchive

  private fun loadOlder(chatId: Long, depth: Int, isEnough: () -> Boolean, done: () -> Unit) {
    if (isClosed || isEnough() || depth >= MAX_DEPTH || !canLoadOlder(chatId)) return done()
    // Поки пропущене не отримано, межа між новим і старим невідома
    if (!isSynced) { afterSync.add { loadOlder(chatId, depth, isEnough, done) }; return }
    val again = { loadOlder(chatId, depth + 1, isEnough, done) }
    loading[chatId]?.let { it.add(again); return }
    loading[chatId] = arrayListOf(again)
    val first = store.chat(chatId)!!.archiveFirst
    val jid = store.peer(chatId)!!.jid
    queryArchive(room = jid.takeIf { chatId < 0 }, with = jid.takeIf { chatId > 0 }, before = first) { page, failure ->
      val waiting = loading.remove(chatId).orEmpty()
      if (isClosed) return@queryArchive waiting.forEach { it() }
      if (page != null) {
        ingestOlder(page.messages, chatId.takeIf { it < 0 })
        if (page.first.isNotEmpty()) store.setArchiveFirst(chatId, page.first)
        if (page.complete || page.first.isEmpty()) store.setArchiveDone(chatId)
        waiting.forEach { it() }
      } else {
        // Архів чистять від найстаріших: якщо немає цього, немає і старіших
        if (failure == ArchiveFailure.EXPIRED) store.setArchiveDone(chatId)
        done()
        waiting.filter { it !== again }.forEach { it() }
      }
    }
  }

  override fun onAccepted(stanzaId: String) {
    handed.remove(stanzaId)
    store.removeOutbox(stanzaId)
    val m = store.outgoing(stanzaId) ?: return
    if (m.state != Store.PENDING) return
    val isLast = store.lastMessage(m.chatId)?.id == m.id
    emit(TdApi.UpdateMessageSendSucceeded(message(store.markSent(m)), m.id))
    if (isLast) emitLastMessage(m.chatId)
  }

  override fun onRejected(stanzaId: String, error: String) {
    handed.remove(stanzaId)
    if (stanzaId.startsWith(Calls.PROPOSE_ID)) return calls.onRejected(stanzaId)
    store.outbox(stanzaId)?.let { return changes.onRejected(it) }
    val m = store.outgoing(stanzaId) ?: return
    val failed = store.markFailed(m, error)
    // 406 інтерфейс показувати не мусить: у відкритому чаті про це ж питає [UpdateCannotEncrypt]
    val isAsked = m.chatId in openChats && unencrypted[m.chatId]?.contains(m.stanzaId) == true
    emit(TdApi.UpdateMessageSendFailed(message(failed), m.id, TdApi.Error(if (isAsked) 406 else 400, error)))
    if (store.lastMessage(m.chatId)?.id == m.id) emitLastMessage(m.chatId)
  }

  override fun onRoomJoined(room: String, nick: String, created: Boolean) = groups.onJoined(room, nick, created)
  override fun onRoomLeft(room: String, exit: RoomExit, reason: String) = groups.onLeft(room, exit, reason)
  override fun onOccupant(room: String, occupant: Occupant) = groups.onOccupant(room, occupant)
  override fun onOccupantLeft(room: String, nick: String) = groups.onOccupantLeft(room, nick)
  override fun onRoomSubject(room: String, subject: String) = groups.onSubject(room, subject)
  override fun onInvitation(room: String, from: String, reason: String, password: String, isDirect: Boolean) = groups.onInvitation(room, from, reason, password, isDirect)
  override fun onBookmarks(bookmarks: List<Bookmark>, isAll: Boolean, areFeeds: Boolean) = groups.onBookmarks(bookmarks, isAll, areFeeds)
  override fun onBookmarkRemoved(room: String) = groups.onBookmarkRemoved(room)

  override fun onJingle(request: JingleRequest, reply: (String?) -> Unit) = calls.onJingle(request, reply)

  override fun onNotSent(stanzaId: String) {
    handed.remove(stanzaId)
  }

  private fun readInbox(chatId: Long, upTo: Long) {
    val old = store.chat(chatId) ?: return
    if (upTo <= old.readInbox) return
    store.setReadInbox(chatId, upTo)
    val now = store.chat(chatId)!!
    if (now.unread != old.unread || now.markedUnread != old.markedUnread) {
      emit(TdApi.UpdateChatReadInbox(chatId, now.readInbox, now.unread))
      updateCounters()
    }
    sendRead(now)
    val lastRead = store.notified(chatId).filter { it.id <= upTo }.maxOfOrNull { it.notificationId } ?: return
    clearNotifications(chatId, lastRead)
  }

  private fun deleteMessages(chatId: Long, ids: LongArray) {
    val removed = store.notified(chatId).filter { it.id in ids }.map { it.notificationId }.toIntArray()
    val media = ids.toList().mapNotNull { store.message(chatId, it)?.media?.file }.distinct()
    store.transaction { ids.forEach { store.deleteMessage(chatId, it) } }
    dropFiles(media)
    afterDeletion(chatId, ids, removed)
  }

  /** Прибирає з пристрою файли, на які більше не посилається жодне повідомлення. */
  private fun dropFiles(ids: List<Int>) = ids.filter { store.messagesWithFile(it).isEmpty() && !store.isFileKept(it) }.forEach(files::delete)

  // Копії видаленого й виправленого

  private var keepsMessages: Boolean
    get() = store.option(KEEP_MESSAGES) == "true"
    set(value) = store.setOption(KEEP_MESSAGES, value.toString())

  /** Лише чуже: власне людина видаляє й виправляє сама. */
  internal fun keep(m: MessageRow, isDeleted: Boolean, millis: Long) {
    if (!keepsMessages || m.outgoing || m.service || m.text in Pgp.PROBLEMS) return
    store.keep(m, if (m.chatId < 0) groups.nameOf(m) else displayName(store.peer(m.chatId)!!), isDeleted, (millis / 1000).toInt())
  }

  private fun kept(q: GetKeptMessages) = KeptMessages(store.kept(q.chatId, q.messageId).map { k ->
    val f = if (k.file == 0) null else store.file(k.file)
    KeptMessage(k.id, k.chatId, k.messageId, store.peer(k.chatId)?.let(::displayName).orEmpty(), k.sender, f?.name?.ifEmpty { null } ?: k.text, f?.path.orEmpty(), f?.mime.orEmpty(), k.isDeleted, k.date)
  }.toTypedArray())

  private fun showKeeping() = emit(TdApi.UpdateOption("keeps_messages", TdApi.OptionValueBoolean(keepsMessages)))

  private fun afterDeletion(chatId: Long, ids: LongArray, notifications: IntArray) {
    if (ids.isNotEmpty()) emit(TdApi.UpdateDeleteMessages(chatId, ids, true, false))
    if (notifications.isNotEmpty()) emitGroup(chatId, emptyArray(), notifications)
    emitLastMessage(chatId)
    val c = store.chat(chatId)!!
    emit(TdApi.UpdateChatReadInbox(chatId, c.readInbox, c.unread))
    updateCounters()
  }

  // Сповіщення

  private fun nowSeconds() = System.currentTimeMillis() / 1000
  private fun muteFor(until: Long) = (until - nowSeconds()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
  private fun muteUntil(seconds: Int) = if (seconds > 0) nowSeconds() + seconds else 0L

  private fun scopeSettings(scope: TdApi.NotificationSettingsScope) = TdApi.ScopeNotificationSettings().apply {
    val key = scope.javaClass.simpleName
    muteFor = muteFor(store.option("$key.mute")?.toLongOrNull() ?: 0L)
    showPreview = store.option("$key.preview") != "false"
    soundId = store.option("$key.sound")?.toLongOrNull() ?: DEFAULT_SOUND
    useDefaultMuteStories = true
    storySoundId = DEFAULT_SOUND
  }

  private fun chatSettings(c: ChatRow) = TdApi.ChatNotificationSettings().apply {
    useDefaultMuteFor = c.useDefaultMute
    muteFor = muteFor(c.muteUntil)
    useDefaultSound = true
    soundId = DEFAULT_SOUND
    useDefaultShowPreview = c.useDefaultPreview
    showPreview = c.showPreview
    useDefaultMuteStories = true
    useDefaultStorySound = true
    storySoundId = DEFAULT_SOUND
    useDefaultShowStoryPoster = true
    useDefaultDisablePinnedMessageNotifications = true
    useDefaultDisableMentionNotifications = true
  }

  private fun scopeOf(chatId: Long) = if (Store.isChannel(chatId)) CHANNEL_SCOPE else if (chatId < 0) GROUP_SCOPE else PRIVATE_SCOPE

  internal fun isMuted(c: ChatRow) =
    if (c.useDefaultMute) scopeSettings(scopeOf(c.id)).muteFor > 0 else muteFor(c.muteUntil) > 0

  private fun showsPreview(chatId: Long) =
    store.chat(chatId)?.takeIf { !it.useDefaultPreview }?.showPreview ?: scopeSettings(scopeOf(chatId)).showPreview

  private fun groupId(chatId: Long) = (Store.number(chatId) and 0xfffff).toInt()
  private fun chatOfGroup(groupId: Int): Long {
    val person = (me.id and 0xfffffL.inv()) or groupId.toLong()
    val room = Store.PEOPLE - person
    return if (store.peer(person) != null) person else if (store.peer(room) != null) room else room + Store.CHANNELS
  }

  private fun notification(m: MessageRow) = TdApi.Notification(
    m.notificationId, m.date, false, TdApi.NotificationTypeNewMessage(message(m), showsPreview(m.chatId))
  )

  internal fun updateNotification(m: MessageRow) {
    if (m.notificationId != 0) emit(TdApi.UpdateNotification(groupId(m.chatId), notification(m)))
  }

  private fun notificationGroup(chatId: Long): TdApi.NotificationGroup {
    val all = store.notified(chatId)
    return TdApi.NotificationGroup(groupId(chatId), TdApi.NotificationGroupTypeMessages(), chatId, all.size, all.takeLast(groupSizeMax).map(::notification).toTypedArray())
  }

  private fun notifyAbout(chatId: Long, rows: List<MessageRow>) {
    val all = store.notified(chatId)
    val new = rows.map { it.notificationId }.toSet()
    val shown = all.takeLast(groupSizeMax)
    // Прочитане на іншому пристрої вже прибрано з бази
    val added = shown.filter { it.notificationId in new }
    if (added.isEmpty()) return
    // Група показує обмежену кількість: найстаріші витісняються
    val pushedOut = all.dropLast(groupSizeMax).takeLast(added.size).filter { it.notificationId !in new }
    emitGroup(chatId, added.map(::notification).toTypedArray(), pushedOut.map { it.notificationId }.toIntArray(), all.size)
  }

  private fun emitGroup(chatId: Long, added: Array<TdApi.Notification>, removed: IntArray, total: Int = store.notified(chatId).size) =
    emit(TdApi.UpdateNotificationGroup(groupId(chatId), TdApi.NotificationGroupTypeMessages(), chatId, chatId,
      scopeSettings(scopeOf(chatId)).soundId, total, added, removed))

  private fun clearNotifications(chatId: Long, upTo: Int) {
    val removed = store.clearNotifications(chatId, upTo)
    if (removed.isNotEmpty()) emitGroup(chatId, emptyArray(), removed)
  }

  fun onOption(name: String, value: TdApi.OptionValue?) {
    when (name) {
      "online" -> {
        isAppOnline = (value as? TdApi.OptionValueBoolean)?.value == true
        if (isConnected) transport?.setActive(isAppOnline)
        // Користувач відкрив застосунок: чекати на таймер немає сенсу
        if (isAppOnline && !isConnected) { attempt = 0; connect() }
      }
      // Рядки списку чатів («Фото», дати, написи ядра) застосунок складає один раз, тож мусить отримати повідомлення наново
      Session.LANGUAGE -> store.chats().filter { it.listed && it.id in knownChats }.forEach { emitLastMessage(it.id) }
      "notification_group_size_max" -> (value as? TdApi.OptionValueInteger)?.let { groupSizeMax = maxOf(1, it.value.toInt()) }
      "notification_group_count_max" -> (value as? TdApi.OptionValueInteger)?.let { notificationsEnabled = it.value > 0 }
    }
  }

  // Запити

  /** Запити, відповідь на які потребує сервера. false: запит не з таких. */
  fun handleLater(q: TdApi.Function<*>, reply: (TdApi.Object) -> Unit): Boolean {
    val done = { error: String? -> reply(if (error.isNullOrEmpty()) TdApi.Ok() else invalid(error)) }
    fun room(id: Long): Long? {
      if (store.room(id) == null) reply(notFound) else if (!isConnected) reply(invalid("No connection")) else return id
      return null
    }
    when (q) {
      is TdApi.GetChatHistory -> history(q, reply)
      is ChangePassword -> changePassword(q, reply)
      is TdApi.AddSavedAnimation -> files.input(q.animation)?.let { gifs.add(it.id, done) } ?: reply(notFound)
      is TdApi.SetMessageSenderBlockList -> setBlocked(q, reply)
      is OpenJid -> openJid(q, reply)
      is TdApi.SearchPublicChats -> groups.search(q.query.orEmpty()) { ids -> reply(TdApi.Chats(ids.size, ids.toLongArray())) }
      is TdApi.CreateNewBasicGroupChat -> groups.create(q.title.trim(), q.userIds) { id, error ->
        reply(if (error.isEmpty()) TdApi.CreatedBasicGroupChat(id, TdApi.FailedToAddMembers(emptyArray())) else invalid(error))
      }
      is CreateChannel -> groups.createChannel(q) { id, error -> reply(if (error.isEmpty()) chat(store.chat(id)!!) else invalid(error)) }
      is TdApi.JoinChat -> groups.rejoin(room(q.chatId) ?: return true) { error -> reply(if (error.isEmpty()) TdApi.ChatJoinResultSuccess(q.chatId) else invalid(error)) }
      // Так інтерфейс повертається до групи, з якої вийшли
      is TdApi.AddChatMember -> if (q.userId == me.id) groups.rejoin(room(q.chatId) ?: return true) { error ->
        reply(if (error.isEmpty()) TdApi.FailedToAddMembers(emptyArray()) else invalid(error))
      } else addMembers(room(q.chatId) ?: return true, longArrayOf(q.userId), reply)
      is TdApi.AddChatMembers -> addMembers(room(q.chatId) ?: return true, q.userIds, reply)
      is TdApi.SetChatMemberStatus -> groups.setStatus(room(q.chatId) ?: return true, (q.memberId as? TdApi.MessageSenderUser)?.userId ?: 0, q.status, done)
      is TdApi.DeleteChat -> groups.destroy(room(q.chatId) ?: return true) { error ->
        if (error == null) handle(TdApi.DeleteChatHistory(q.chatId, true, true))
        done(error)
      }
      is GetChatEncryption -> {
        val peer = if (q.chatId == 0L) null else store.peer(q.chatId)?.takeIf { store.chat(it.id) != null } ?: return true.also { reply(notFound) }
        val mode = peer?.let { store.chat(it.id)!!.encryption }
        if (peer != null) stack(mode!!).describe(peer, reply)
        // Без чату: власні пристрої й ключі всіх видів
        else omemo.describe(null) { a -> pq.describe(null) { b -> pgp.describe(null) { c -> reply(ChatEncryption(a.mode, a.problem, a.keys + b.keys + c.keys, a.hasPostQuantum)) } } }
      }
      is RemoveOwnKey -> if (isConnected) (if (q.mode == Omemo.PQ) pq else omemo).removeOwn(q.device, done) else reply(invalid("No connection"))
      is SetAvatarOpen -> if (!isConnected) reply(invalid("No connection")) else transport?.setAvatarOpen(q.isOpen, later { error ->
        if (error == null) store.setOption(AVATAR_OPEN, q.isOpen.toString())
        done(error)
      })
      is ImportBackup -> importBackup(q, reply)
      is ExportBackup -> exportBackup(q, reply)
      is SaveScheduledBackup -> store.option(BACKUP_PASSWORD)?.ifEmpty { null }?.let { exportBackup(ExportBackup(q.path, unseal(it)), reply) } ?: reply(invalid("Scheduled copies are turned off"))
      is TdApi.GetEmojiReaction -> emojiReaction(q.emoji.orEmpty(), reply)
      is TdApi.DeleteMessages -> {
        val others = if (q.revoke) changes.toModerate(q.chatId, q.messageIds) else emptyList()
        if (others.isEmpty()) return false
        val id = room(q.chatId) ?: return true
        val rest = q.messageIds.toList() - others.map { it.id }.toSet()
        if (rest.isNotEmpty()) handle(TdApi.DeleteMessages(id, rest.toLongArray(), true))
        var left = others.size
        var problem: String? = null
        for (m in others) transport?.moderate(store.peer(id)!!.jid, m.archiveId, later { error ->
          problem = error ?: problem
          if (--left == 0) done(problem)
        })
      }
      is TdApi.SetChatTitle -> groups.setTitle(room(q.chatId) ?: return true, q.title.trim(), done)
      is TdApi.SetProfilePhoto -> prepareAvatar((q.photo as? TdApi.InputChatPhotoStatic)?.photo) { image ->
        if (image == null) reply(invalid("The photo can’t be used")) else publishAvatar(image, done)
      }
      is TdApi.DeleteProfilePhoto -> publishAvatar(null, done)
      is TdApi.SetChatPhoto -> {
        val jid = store.peer(room(q.chatId) ?: return true)!!.jid
        if (q.photo == null) transport?.publishRoomAvatar(jid, null, later(done))
        else prepareAvatar((q.photo as? TdApi.InputChatPhotoStatic)?.photo) { image ->
          if (image == null) reply(invalid("The photo can’t be used")) else transport?.publishRoomAvatar(jid, image, later(done))
        }
      }
      else -> return false
    }
    return true
  }

  private fun publishAvatar(image: ByteArray?, done: (String?) -> Unit) {
    if (!isConnected) return done("No connection")
    transport?.publishAvatar(image, AVATAR_SIZE, AVATAR_SIZE, store.option(AVATAR_OPEN)?.toBoolean(), later(done))
  }

  private fun addMembers(id: Long, users: LongArray, reply: (TdApi.Object) -> Unit) {
    val peers = users.toList().mapNotNull(store::peer)
    var left = peers.size
    if (left == 0) return reply(notFound)
    for (p in peers) groups.add(id, p) { if (--left == 0) reply(TdApi.FailedToAddMembers(emptyArray())) }
  }

  private inline fun withMessage(chatId: Long, id: Long, block: (MessageRow) -> TdApi.Object) = store.message(chatId, id)?.let(block) ?: notFound

  private fun react(chatId: Long, id: Long, change: (List<String>) -> List<String>) = withMessage(chatId, id) {
    if (canWrite(chatId) && changes.react(it, change)) TdApi.Ok() else invalid("You can’t react to this message")
  }

  private fun emojiReaction(emoji: String, reply: (TdApi.Object) -> Unit) {
    if (!Annotations.isReaction(emoji)) return reply(notFound)
    val name = Emojis.points(emoji).joinToString("-") { it.toString(16) } + ".png"
    val file = File(File(directory, "emoji"), name)
    val answer = {
      val row = store.fileByPath(file.path) ?: files.local(file.path, name, "image/png")
      fun sticker(): TdApi.Sticker {
        val f = files.file(row.id)!!
        return TdApi.Sticker(row.id.toLong(), 0, Emojis.SIZE, Emojis.SIZE, emoji, TdApi.StickerFormatWebp(), TdApi.StickerFullTypeRegular(),
          TdApi.Thumbnail(TdApi.ThumbnailFormatPng(), Emojis.SIZE, Emojis.SIZE, f), f)
      }
      // Анімацій немає: замість них те саме нерухоме зображення або нічого
      reply(TdApi.EmojiReaction(emoji, emoji, emoji in Emojis.active, sticker(), sticker(), sticker(), sticker(), null, null, null))
    }
    if (file.exists()) answer() else files.work {
      try { Emojis.draw(emoji, file) } catch (e: Exception) { Log.w("jabberx", "Реакція: ${e.message}") }
      CoreThread.post { if (!isClosed && file.exists()) answer() else reply(notFound) }
    }
  }

  private val notFound = TdApi.Error(404, "Not Found")
  private fun invalid(text: String) = TdApi.Error(400, text)
  private inline fun pgpRequest(block: () -> TdApi.Object): TdApi.Object = try {
    block()
  } catch (_: PgpCrypto.WrongPassphrase) {
    TdApi.Error(ImportPgpKey.ERROR_PASSPHRASE, "Wrong passphrase")
  } catch (e: IllegalArgumentException) {
    invalid(e.message ?: "The key can’t be used")
  } catch (e: Exception) {
    Log.w("jabberx", "OpenPGP", e)
    invalid("The key can’t be used")
  }

  /** Повертає null, якщо запит невідомий. */
  fun handle(q: TdApi.Function<*>): TdApi.Object? = when (q) {
    is TdApi.GetMe -> user(me)
    is TdApi.GetUser -> store.peer(q.userId)?.let(::user) ?: notFound
    is TdApi.GetUserFullInfo -> store.peer(q.userId)?.let {
      // Інтерфейс бере ці дані з оновлення, а не з відповіді
      emit(TdApi.UpdateUserFullInfo(it.id, fullInfo(it)))
      fullInfo(it)
    } ?: notFound
    is TdApi.GetContacts -> users(contacts(""))
    is TdApi.SearchContacts -> users(contacts(q.query.orEmpty()), q.limit)
    is TdApi.AddContact -> store.peer(q.userId)?.let {
      addContact(it, "${q.contact.firstName} ${q.contact.lastName}".trim())
      TdApi.Ok()
    } ?: notFound
    is TdApi.GetBlockedMessageSenders -> (if (q.blockList is TdApi.BlockListMain) store.blocked() else emptyList()).let { all ->
      TdApi.MessageSenders(all.size, all.drop(q.offset).take(q.limit.coerceIn(0, 100)).map { TdApi.MessageSenderUser(peerFor(it).id) }.toTypedArray())
    }
    is TdApi.RemoveContacts -> {
      q.userIds.toList().mapNotNull(store::peer).forEach { transport?.removeContact(it.jid) }
      TdApi.Ok()
    }

    // Наліпок ще немає; на помилку панель смайлів показала б повідомлення
    is TdApi.GetStorageStatistics -> files.statistics()
    is TdApi.GetStorageStatisticsFast -> files.total().let { (size, count) -> TdApi.StorageStatisticsFast(size, count, store.size(), 0, 0) }
    // Інтерфейс лише прибирає все вибране; межі за віком і розміром не підтримуються
    is TdApi.OptimizeStorage -> if (q.size != 0L || q.count != 0) invalid("Not supported") else files.clean(q.fileTypes, q.chatIds, q.excludeChatIds).let { if (q.returnDeletedFileStatistics) it else files.statistics() }
    is TdApi.GetInstalledBackgrounds -> TdApi.Backgrounds(emptyArray())
    is TdApi.GetInstalledStickerSets -> TdApi.StickerSets(0, emptyArray())
    is TdApi.GetTrendingStickerSets -> TdApi.TrendingStickerSets(0, emptyArray(), false)
    is TdApi.GetFavoriteStickers, is TdApi.GetRecentStickers -> TdApi.Stickers(emptyArray())
    is TdApi.GetSavedAnimations -> gifs.all()
    is TdApi.RemoveSavedAnimation -> if (files.input(q.animation)?.let { gifs.remove(it.id) } == true) TdApi.Ok() else notFound
    is TdApi.GetEmojiCategories -> TdApi.EmojiCategories(emptyArray())
    is TdApi.GetFile -> files.file(q.fileId) ?: notFound
    is TdApi.GetRemoteFile -> q.remoteFileId.toIntOrNull()?.let(files::file) ?: notFound
    is TdApi.DownloadFile -> (if (q.priority !in ON_REQUEST && isFileOfStranger(q.fileId)) files.file(q.fileId) else files.download(q.fileId)) ?: notFound
    is TdApi.CancelDownloadFile -> { files.cancelDownload(q.fileId); TdApi.Ok() }
    is TdApi.SearchFileDownloads -> downloads.search(q)
    is TdApi.RemoveFileFromDownloads -> if (downloads.remove(q.fileId, q.deleteFromCache)) TdApi.Ok() else notFound
    is TdApi.RemoveAllFilesFromDownloads -> { downloads.removeAll(q); TdApi.Ok() }
    is TdApi.DeleteFile -> { files.delete(q.fileId); TdApi.Ok() }
    // Вивантажувати ще не надіслане зарано: досить, щоб інтерфейс міг створити файл
    is TdApi.PreliminaryUploadFile -> files.input(q.file)?.let { files.file(it.id) } ?: invalid("The file can’t be read")
    is TdApi.CancelPreliminaryUploadFile -> { files.cancelUpload(q.fileId); TdApi.Ok() }
    is TdApi.SetFileGenerationProgress -> { files.onGenerationProgress(q.generationId, q.expectedSize, q.localPrefixSize); TdApi.Ok() }
    is TdApi.FinishFileGeneration -> { files.onGenerationFinished(q.generationId, q.error); TdApi.Ok() }
    is TdApi.GetUserProfilePhotos -> store.peer(q.userId)?.let(::chatPhoto).let { TdApi.ChatPhotos(if (it == null) 0 else 1, if (it == null || q.offset > 0) emptyArray() else arrayOf(it)) }

    is TdApi.GetBasicGroup -> if (store.room(-q.basicGroupId) != null) groups.group(-q.basicGroupId) else notFound
    is TdApi.GetBasicGroupFullInfo -> if (store.room(-q.basicGroupId) == null) notFound else {
      emit(TdApi.UpdateBasicGroupFullInfo(q.basicGroupId, groups.fullInfo(-q.basicGroupId)))
      groups.fullInfo(-q.basicGroupId)
    }
    is TdApi.CreateBasicGroupChat -> store.chat(-q.basicGroupId)?.let(::chat) ?: notFound
    is TdApi.GetSupergroup -> withChannel(q.supergroupId, groups::channel)
    is TdApi.GetSupergroupFullInfo -> withChannel(q.supergroupId, groups::requestedInfo)
    is TdApi.GetSupergroupMembers -> withChannel(q.supergroupId) { groups.channelMembers(it, q.filter, q.offset, q.limit.coerceIn(1, 200)) }
    is TdApi.CreateSupergroupChat -> store.chat(Store.CHANNELS - q.supergroupId)?.let(::chat) ?: notFound
    // Імена авторів видно всім, хто їх собі ввімкнув: кімната надсилає їх завжди
    is TdApi.ToggleSupergroupSignMessages -> withChannel(q.supergroupId) { groups.setShowsAuthors(it, q.signMessages); TdApi.Ok() }
    is TdApi.GetChatMember -> if (store.room(q.chatId) == null) notFound else (q.memberId as? TdApi.MessageSenderUser)?.let { groups.member(q.chatId, it.userId) } ?: notFound
    is TdApi.SearchChatMembers -> if (store.room(q.chatId) == null) notFound else groups.search(q.chatId, q.query.orEmpty(), q.filter, q.limit.coerceIn(1, 200))
    is TdApi.GetChatAdministrators -> if (store.room(q.chatId) == null) notFound else groups.administrators(q.chatId)
    is TdApi.LeaveChat -> { groups.quit(q.chatId); TdApi.Ok() }
    is TdApi.SetChatDescription -> { if (store.room(q.chatId) != null) groups.setDescription(q.chatId, q.description.orEmpty()); TdApi.Ok() }

    is TdApi.LoadChats -> notFound // усі чати вже надіслано оновленнями
    is TdApi.GetChats -> chats(chatsOf(q.chatList), q.limit)
    is TdApi.CreateChatFolder -> folders.create(q.folder)
    is TdApi.EditChatFolder -> folders.edit(q.chatFolderId, q.folder)
    is TdApi.DeleteChatFolder -> folders.delete(q.chatFolderId)
    is TdApi.ReorderChatFolders -> folders.reorder(q.chatFolderIds, q.mainChatListPosition)
    is TdApi.GetChatFolder -> folders.get(q.chatFolderId)
    is TdApi.GetRecommendedChatFolders -> folders.recommended()
    is TdApi.GetChatListsToAddChat -> folders.listsToAdd(q.chatId)
    is TdApi.AddChatToList -> if (store.chat(q.chatId) == null) notFound else (q.chatList as? TdApi.ChatListFolder)?.let { folders.add(it.chatFolderId, q.chatId) } ?: invalid("Not supported")
    // Папками ні з ким не діляться
    is TdApi.GetChatFolderInviteLinks -> TdApi.ChatFolderInviteLinks(emptyArray())
    is TdApi.GetChatFolderChatsToLeave, is TdApi.GetChatFolderNewChats -> TdApi.Chats(0, LongArray(0))
    is TdApi.GetChat -> store.chat(q.chatId)?.let(::chat) ?: notFound
    is TdApi.CreatePrivateChat -> if (store.peer(q.userId) == null) notFound else {
      ensureChat(q.userId)
      chat(store.chat(q.userId)!!)
    }
    is TdApi.SearchChats -> chats(searchChats(q.query.orEmpty()), q.limit)
    is TdApi.SearchChatsOnServer -> TdApi.Chats(0, LongArray(0))
    // Облік Telegram, за яким тут нічого не стоїть: відмова показала б людині хибне «не підтримується»
    is TdApi.OpenMessageContent, is TdApi.AddRecentlyFoundChat, is TdApi.RemoveRecentlyFoundChat, is TdApi.ClearRecentlyFoundChats, is TdApi.RemoveTopChat,
    is TdApi.ReadAllChatMentions, is TdApi.ReadAllChatReactions, is TdApi.HideSuggestedAction, is TdApi.AddNetworkStatistics, is TdApi.RemoveChatActionBar -> TdApi.Ok()
    is TdApi.OpenChat -> { openChats.add(q.chatId); CoreThread.post { if (!isClosed) { loadKeys(q.chatId); if (q.chatId < 0) groups.preview(q.chatId) } }; TdApi.Ok() }
    is SendUnencrypted -> if (store.chat(q.chatId) == null) notFound else sendUnencrypted(q.chatId).let { TdApi.Messages(it.size, it.toTypedArray()) }
    is SkipNewKeys -> { skipNewKeys(q.chatId); TdApi.Ok() }
    is TdApi.CloseChat -> { openChats.remove(q.chatId); TdApi.Ok() }
    is TdApi.ToggleChatIsPinned -> if (q.chatList is TdApi.ChatListFolder) folders.setPinned((q.chatList as TdApi.ChatListFolder).chatFolderId, q.chatId, q.isPinned) else withChat(q.chatId) {
      store.setPinned(it.id, if (q.isPinned) store.chats().maxOf { c -> c.pinned } + 1 else 0)
      emitPosition(it.id)
    }
    is TdApi.SetPinnedChats -> if (q.chatList is TdApi.ChatListFolder) folders.setPinned((q.chatList as TdApi.ChatListFolder).chatFolderId, q.chatIds) else {
      for (c in store.chats()) {
        val place = q.chatIds.indexOf(c.id).let { if (it == -1) 0 else q.chatIds.size - it }
        if (place != c.pinned) { store.setPinned(c.id, place); emitPosition(c.id) }
      }
      TdApi.Ok()
    }
    is TdApi.ToggleChatIsMarkedAsUnread -> withChat(q.chatId) {
      store.setMarkedUnread(it.id, q.isMarkedAsUnread)
      emit(TdApi.UpdateChatIsMarkedAsUnread(it.id, q.isMarkedAsUnread))
      updateCounters()
    }
    is TdApi.ReadChatList -> {
      chatsOf(q.chatList).forEach { id -> store.lastMessage(id)?.let { readInbox(id, it.id) } }
      TdApi.Ok()
    }
    is TdApi.SetChatDraftMessage -> withChat(q.chatId) {
      setDraft(it.id, (q.draftMessage?.content as? TdApi.DraftMessageContentText)?.text?.text.orEmpty())
    }
    is TdApi.DeleteChatHistory -> withChat(q.chatId) {
      val notifications = store.notified(it.id).map { m -> m.notificationId }.toIntArray()
      val media = store.mediaMessages(it.id).mapNotNull { m -> m.media?.file }.distinct()
      val ids = store.clearHistory(it.id)
      dropFiles(media + store.forgetKept(it.id, 0))
      if (q.removeFromChatList) { store.setListed(it.id, false); store.setPinned(it.id, 0) }
      afterDeletion(it.id, ids, notifications)
    }

    is TdApi.SearchChatMessages -> search(q)
    is TdApi.SearchMessages -> searchAll(q)
    is TdApi.GetMessage -> store.message(q.chatId, q.messageId)?.let(::message) ?: notFound
    is TdApi.GetMessageLocally -> store.message(q.chatId, q.messageId)?.let(::message) ?: notFound
    is TdApi.GetMessages -> TdApi.Messages(q.messageIds.size, q.messageIds.map { store.message(q.chatId, it)?.let(::message) }.toTypedArray())
    is TdApi.GetMessageProperties -> store.message(q.chatId, q.messageId)?.let(changes::properties) ?: notFound
    is TdApi.GetMessageViewers -> store.message(q.chatId, q.messageId)?.takeIf { it.chatId < 0 }?.let(groups::viewers) ?: notFound
    is TdApi.GetRepliedMessage -> store.message(q.chatId, q.messageId)?.let(changes::repliedTo)?.let(::message) ?: notFound
    is TdApi.EditMessageText -> withMessage(q.chatId, q.messageId) { m ->
      if (changes.edit(m, q.inputMessageContent)) message(store.message(m.chatId, m.id)!!) else invalid("This message can’t be edited")
    }
    is TdApi.GetMessageAvailableReactions -> withMessage(q.chatId, q.messageId) { changes.available(it) }
    is TdApi.GetMessageAddedReactions -> withMessage(q.chatId, q.messageId) { changes.added(it, q.reactionType, q.offset.orEmpty(), q.limit) }
    is TdApi.AddMessageReaction -> react(q.chatId, q.messageId) { it + listOfNotNull((q.reactionType as? TdApi.ReactionTypeEmoji)?.emoji?.let(Emojis::full)) }
    is TdApi.RemoveMessageReaction -> react(q.chatId, q.messageId) { it - Emojis.full((q.reactionType as? TdApi.ReactionTypeEmoji)?.emoji.orEmpty()) }
    is TdApi.SetMessageReactions -> react(q.chatId, q.messageId) { q.reactionTypes.filterIsInstance<TdApi.ReactionTypeEmoji>().map { it.emoji } }
    is TdApi.SendMessage -> when {
      store.peer(q.chatId) == null -> notFound
      store.room(q.chatId)?.wanted == false -> invalid(if (Store.isChannel(q.chatId)) "You are not in the channel" else "You are not in the group")
      else -> send(q.chatId, q.inputMessageContent, changes.makeReply(q.chatId, q.replyTo)) ?: invalid("This message can’t be sent")
    }
    is TdApi.SendMessageAlbum -> when {
      store.peer(q.chatId) == null -> notFound
      store.room(q.chatId)?.wanted == false -> invalid(if (Store.isChannel(q.chatId)) "You are not in the channel" else "You are not in the group")
      else -> changes.makeReply(q.chatId, q.replyTo).let { reply -> q.inputMessageContents.mapIndexed { i, c -> send(q.chatId, c, reply.takeIf { i == 0 }) } }.let { TdApi.Messages(it.size, it.toTypedArray()) }
    }
    is TdApi.ResendMessages -> {
      val failed = q.messageIds.toList().mapNotNull { store.message(q.chatId, it) }.filter { it.state == Store.FAILED }
      val sent = resend(q.chatId, failed)
      TdApi.Messages(sent.size, sent.toTypedArray())
    }
    is TdApi.DeleteMessages -> withChat(q.chatId) {
      if (q.revoke) q.messageIds.toList().mapNotNull { id -> store.message(it.id, id) }.forEach(changes::retract)
      deleteMessages(it.id, q.messageIds)
    }
    is TdApi.ViewMessages -> withChat(q.chatId) {
      val isPreview = q.source is TdApi.MessageSourceHistoryPreview
      if (q.messageIds.isNotEmpty() && (q.forceRead || (it.id in openChats && !isPreview))) readInbox(it.id, q.messageIds.max())
    }

    is SetChatEncryption -> withChat(q.chatId) {
      setEncryption(it.id, q.mode.coerceIn(Omemo.OFF, Omemo.PGP))
      pgp.introduce(it.id)
      flushPending()
      TdApi.Ok()
    }
    is SetKeyTrust -> if (stack(q.mode).setTrust(q.jid, q.device, q.trust)) TdApi.Ok() else notFound
    is CreatePgpKey -> pgpRequest { pgp.create(); TdApi.Ok() }
    is ImportPgpKey -> pgpRequest { pgp.import(q.data, q.passphrase); store.firstWithText(Pgp.NO_KEY)?.let(::readAgain); TdApi.Ok() }
    is ExportPgpKey -> pgp.own?.let { key -> pgpRequest { TdApi.Text(if (q.passphrase.isEmpty()) PgpCrypto.publicText(key) else PgpCrypto.exportKey(key, q.passphrase)) } } ?: notFound
    is DeletePgpKey -> { pgp.delete(); TdApi.Ok() }
    is AddPgpKey -> {
      val peer = store.peer(q.chatId)
      if (peer == null || store.chat(q.chatId) == null) notFound
      else if (peer.kind != Store.PERSON || peer.id == me.id) invalid("Open the chat with the owner of the key to add it")
      else if (pgp.learn(peer.jid, q.data) == 0) invalid("There is no OpenPGP public key here that can be used for encryption")
      else { askAboutKeys(q.chatId, false); TdApi.Ok() }
    }
    is SendPgpKey -> {
      val key = pgp.own
      if (store.chat(q.chatId) == null) notFound
      else if (key == null) invalid("You have no OpenPGP key yet")
      else TdApi.Messages(1, arrayOf(send(q.chatId, PgpCrypto.publicText(key).trim())))
    }
    is GetXmppSettings -> XmppSettings(encryptsByDefault, store.option(AVATAR_OPEN) == "true", showsContacts == true, store.option(SIGN_IN_METHOD).orEmpty(), Guard.parse(store.option(GUARD)).let { it.isScram || it.rule == Guard.Rule.REQUIRED }, reportedProblem == "guard", keepsMessages)
    is AllowUnprotectedSignIn -> { transport?.resetGuard(); store.setOption(GUARD, Guard(rule = Guard.Rule.TRY).toString()); attempt = 0; connect(); TdApi.Ok() }
    is SetKeepMessages -> {
      keepsMessages = q.isEnabled
      if (!q.isEnabled) dropFiles(store.forgetKept(0, 0))
      showKeeping(); TdApi.Ok()
    }
    // Сервер місця для нотаток не має, тож вони лише на цьому пристрої
    is TdApi.SetUserNote -> store.peer(q.userId)?.let { p ->
      store.setOption(NOTE + p.id, q.note?.text.orEmpty().trim())
      emit(TdApi.UpdateUserFullInfo(p.id, fullInfo(p))); TdApi.Ok()
    } ?: notFound
    is GetKeptMessages -> kept(q)
    is ForgetKeptMessages -> { if (q.id != 0) dropFiles(store.forgetKept(0, q.id)); TdApi.Ok() }
    is GetBackupSchedule -> backupSchedule()
    is SetBackupSchedule -> setBackupSchedule(q)
    is SetBackupResult -> setBackupResult(q)
    is SetShowContacts -> { showContacts(q.isEnabled); TdApi.Ok() }
    is SetEncryptByDefault -> { encryptsByDefault = q.isEnabled; knownChats.toList().forEach(::showEncryption); flushPending(); TdApi.Ok() }
    is TdApi.GetScopeNotificationSettings -> scopeSettings(q.scope)
    is TdApi.SetScopeNotificationSettings -> {
      val key = q.scope.javaClass.simpleName
      store.setOption("$key.mute", muteUntil(q.notificationSettings.muteFor).toString())
      store.setOption("$key.preview", q.notificationSettings.showPreview.toString())
      store.setOption("$key.sound", q.notificationSettings.soundId.toString())
      emit(TdApi.UpdateScopeNotificationSettings(q.scope, scopeSettings(q.scope)))
      updateCounters()
      TdApi.Ok()
    }
    is TdApi.SetChatNotificationSettings -> withChat(q.chatId) {
      store.setMute(it.id, q.notificationSettings.useDefaultMuteFor, muteUntil(q.notificationSettings.muteFor))
      store.setPreview(it.id, q.notificationSettings.useDefaultShowPreview, q.notificationSettings.showPreview)
      emit(TdApi.UpdateChatNotificationSettings(it.id, chatSettings(store.chat(it.id)!!)))
      updateCounters()
    }
    is TdApi.RemoveNotification -> {
      val chatId = chatOfGroup(q.notificationGroupId)
      store.clearNotification(chatId, q.notificationId)
      emitGroup(chatId, emptyArray(), intArrayOf(q.notificationId))
      TdApi.Ok()
    }
    is TdApi.RemoveNotificationGroup -> {
      clearNotifications(chatOfGroup(q.notificationGroupId), q.maxNotificationId)
      TdApi.Ok()
    }

    // У XMPP цього немає, але інтерфейс питає для кожного чату
    is TdApi.SendChatAction -> TdApi.Ok()
    is TdApi.GetChatMessageCount -> TdApi.Count(if (q.filter is TdApi.SearchMessagesFilterEmpty) store.countMessages(q.chatId) else if (q.filter is TdApi.SearchMessagesFilterUrl) store.countLinks(q.chatId, "", null) else kindsOf(q.filter)?.let { store.countMedia(q.chatId, it) } ?: 0)
    is TdApi.GetTopChats, is TdApi.SearchRecentlyFoundChats -> TdApi.Chats(0, LongArray(0))
    is TdApi.SearchCallMessages -> {
      val rows = store.calls(offsetOf(q.offset), q.onlyMissed, q.limit.coerceIn(1, 100))
      TdApi.FoundMessages(-1, rows.map(::message).toTypedArray(), if (rows.size < q.limit.coerceIn(1, 100)) "" else rows.last().let { "${it.id}:${it.chatId}" })
    }
    is TdApi.CreateCall -> calls.create(q)
    is TdApi.AcceptCall -> calls.accept(q.callId)
    is TdApi.DiscardCall -> calls.discard(q)
    is TdApi.SendCallSignalingData -> calls.onEngine(q.callId, q.data)
    is TdApi.GetChatSponsoredMessages -> TdApi.SponsoredMessages(emptyArray(), 0)
    is TdApi.GetChatScheduledMessages -> TdApi.Messages(0, emptyArray())
    is TdApi.GetChatPinnedMessage -> notFound
    else -> null
  }

  private inline fun withChannel(supergroupId: Long, action: (Long) -> TdApi.Object) =
    (Store.CHANNELS - supergroupId).let { if (store.room(it) == null) notFound else action(it) }

  private inline fun withChat(id: Long, action: (ChatRow) -> Unit): TdApi.Object {
    val c = store.chat(id) ?: return notFound
    action(c)
    return TdApi.Ok()
  }

  private fun openJid(q: OpenJid, reply: (TdApi.Object) -> Unit) {
    val feed = Address.feed(q.jid)
    val jid = feed ?: Address.normalize(q.jid) ?: return reply(invalid("Invalid address"))
    val known = store.peer(jid)
    val answer = { error: String -> reply(if (error.isEmpty()) chat(store.chat(store.peer(jid)!!.id)!!) else invalid(error)) }
    if (known?.isRoom == true) return groups.rejoin(known.id, answer)
    if (feed != null) return if (!isConnected) reply(invalid("No connection")) else transport?.roomInfo(feed, later { info ->
      if (info != null) groups.open(feed, info, answer) else reply(invalid("There is no such channel"))
    }) ?: Unit
    if (!isConnected || jid == me.jid || known != null && (known.inRoster || known.id in knownChats)) return openPerson(jid, q, reply)
    // Людину від кімнати за самою адресою не відрізнити
    transport?.roomInfo(jid, later { info -> if (info != null) groups.open(jid, info, answer) else openPerson(jid, q, reply) })
  }

  private fun openPerson(jid: String, q: OpenJid, reply: (TdApi.Object) -> Unit) {
    val peer = peerFor(jid)
    if (q.addToContacts && peer.id != me.id) addContact(peer, q.name.trim())
    ensureChat(peer.id)
    reply(chat(store.chat(peer.id)!!))
  }

  private fun fullInfo(p: PeerRow) = TdApi.UserFullInfo().apply {
    bio = plain(p.jid)
    store.option(NOTE + p.id)?.ifEmpty { null }?.let { note = plain(it) }
    blockList = blockList(p)
    canBeCalled = p.inRoster && p.kind == Store.PERSON && p.id != me.id
    photo = chatPhoto(p)
    giftSettings = TdApi.GiftSettings(false, TdApi.AcceptedGiftTypes(false, false, false, false, false))
  }

  internal fun matches(p: PeerRow, query: String) =
    query.isBlank() || p.jid.contains(query.trim(), true) || displayName(p).contains(query.trim(), true)

  private fun contacts(query: String) =
    store.peers().filter { it.inRoster && matches(it, query) }.sortedBy { displayName(it).lowercase() }

  private fun users(list: List<PeerRow>, limit: Int = Int.MAX_VALUE) =
    TdApi.Users(list.size, list.take(limit).map { it.id }.toLongArray())

  private fun chatsOf(list: TdApi.ChatList?) = when (list) {
    is TdApi.ChatListFolder -> folders.chatIds(list.chatFolderId)
    is TdApi.ChatListArchive -> emptyList()
    else -> orderedChats()
  }

  private fun orderedChats() = store.chats().filter { it.listed }.sortedByDescending { position(it).order }.map { it.id }

  private fun searchChats(query: String) = orderedChats().filter { matches(store.peer(it)!!, query) }

  private fun chats(ids: List<Long>, limit: Int) = TdApi.Chats(ids.size, ids.take(limit).toLongArray())

  /** Останній пошук у чаті та скільки всього він знаходить: наступні сторінки не рахують заново. */
  private var counted: Pair<List<Any?>, Int>? = null

  private fun search(q: TdApi.SearchChatMessages): TdApi.Object {
    val isTextSearch = q.filter == null || q.filter is TdApi.SearchMessagesFilterEmpty
    val isLinks = q.filter is TdApi.SearchMessagesFilterUrl
    val kinds = if (isTextSearch || isLinks) emptyList() else kindsOf(q.filter)
    // Наприклад, закріплених повідомлень ще немає
    if (kinds == null) return TdApi.FoundChatMessages(0, emptyArray(), 0)
    val limit = q.limit.coerceIn(1, 100)
    val from = q.senderId?.let { authorIn(q.chatId, it) ?: return TdApi.FoundChatMessages(0, emptyArray(), 0) }
    val query = q.query.orEmpty()
    val rows = if (isLinks) store.links(q.chatId, q.fromMessageId, q.offset, limit, query, from) else store.history(q.chatId, q.fromMessageId, q.offset, limit, query, kinds, from)
    // Інтерфейс гортає далі, лише поки знає, що знайдено більше, ніж показано
    val key = listOf(q.chatId, query, isLinks, kinds, from?.isMe, from?.ids)
    if (q.fromMessageId == 0L || key != counted?.first) {
      counted = key to if (q.fromMessageId == 0L && q.offset == 0 && rows.size < limit) rows.size
        else if (isLinks) store.countLinks(q.chatId, query, from) else store.count(q.chatId, query, kinds, from)
    }
    return TdApi.FoundChatMessages(counted!!.second, rows.map(::message).toTypedArray(), if (rows.size < limit) 0 else rows.last().id)
  }

  /** null: ця людина нічого не могла написати в цьому чаті. */
  private fun authorIn(chatId: Long, sender: TdApi.MessageSender): Store.Author? = when {
    sender is TdApi.MessageSenderUser && sender.userId == me.id -> Store.Author(true, emptyList())
    sender is TdApi.MessageSenderUser && chatId < 0 -> Store.Author(false, groups.sameAs(chatId, sender.userId))
    sender is TdApi.MessageSenderUser && sender.userId == chatId -> Store.Author(false, listOf(0))
    sender is TdApi.MessageSenderChat && chatId < 0 && sender.chatId == chatId -> Store.Author(false, listOf(0))
    else -> null
  }

  /** null: такого вмісту в нас не буває. */
  private fun kindsOf(filter: TdApi.SearchMessagesFilter?): List<Media.Kind>? = when (filter) {
    is TdApi.SearchMessagesFilterPhoto -> listOf(Media.Kind.PHOTO)
    is TdApi.SearchMessagesFilterVideo -> listOf(Media.Kind.VIDEO)
    is TdApi.SearchMessagesFilterPhotoAndVideo -> listOf(Media.Kind.PHOTO, Media.Kind.VIDEO)
    is TdApi.SearchMessagesFilterAnimation -> listOf(Media.Kind.ANIMATION)
    is TdApi.SearchMessagesFilterAudio -> listOf(Media.Kind.AUDIO)
    is TdApi.SearchMessagesFilterDocument -> listOf(Media.Kind.FILE)
    is TdApi.SearchMessagesFilterVoiceNote, is TdApi.SearchMessagesFilterVoiceAndVideoNote -> listOf(Media.Kind.VOICE)
    else -> null
  }

  private fun offsetOf(offset: String?) = offset?.split(':')?.mapNotNull(String::toLongOrNull)?.takeIf { it.size == 2 }?.let { it[0] to it[1] }

  private fun searchAll(q: TdApi.SearchMessages): TdApi.Object {
    val query = q.query.orEmpty().trim()
    val isTextSearch = q.filter == null || q.filter is TdApi.SearchMessagesFilterEmpty
    val hasPrivateChats = q.chatTypeFilter == null || q.chatTypeFilter is TdApi.SearchMessagesChatTypeFilterPrivate
    if (query.isEmpty() || !isTextSearch || !hasPrivateChats || q.chatList is TdApi.ChatListArchive) {
      return TdApi.FoundMessages(0, emptyArray(), "")
    }
    val after = offsetOf(q.offset)
    val limit = q.limit.coerceIn(1, 100)
    val rows = store.searchAll(query, after, q.minDate, q.maxDate, limit)
    val isLast = rows.size < limit
    return TdApi.FoundMessages(if (isLast && after == null) rows.size else -1, rows.map(::message).toTypedArray(), if (isLast) "" else rows.last().let { "${it.id}:${it.chatId}" })
  }

  companion object {
    private const val PAGE = 100
    /** Скільки чекати на відповідь архіву; тести не чекають так довго. */
    @Volatile internal var archiveSeconds = 30.0
    /** Скільки сторінок архіву завантажити після першого входу. Решта довантажується під час гортання. */
    private const val FIRST_PAGES = 10
    /** Скільки сторінок поспіль може складатися з уже відомого або самих позначок. */
    private const val MAX_DEPTH = 20
    private const val CLOCK_MARGIN = 3_600_000L
    private const val CLOCK_ERROR = 300_000L
    private const val ENCRYPT = "omemo"
    private const val MAX_KEY_FILE = 1024L * 1024
    private const val MAX_PGP_FILE = 256L * 1024 * 1024
    private val KEY_FILES = setOf("asc", "gpg", "pgp", "key")
    private const val READ_AGAIN = "read_again"
    private const val SHOW_CONTACTS = "show_contacts"
    private const val AVATAR_OPEN = "avatar_open"
    private const val GUARD = "guard"
    private const val UPLOAD_LIMIT = "upload_limit"
    /** Пріоритети завантажень, які почала сама людина: PRIORITY_USER_REQUEST_DOWNLOAD…PRIORITY_STREAMING_HLS_PLAYLIST в TdlibFilesManager. */
    private val ON_REQUEST = 16..25
    private const val NOTE = "note:"
    private const val KEEP_MESSAGES = "keep_messages"
    private const val BACKUP_SCHEDULE = "backup_schedule"
    private const val BACKUP_PASSWORD = "backup_password"
    private const val NEXT_PASSWORD = "next_password"
    private const val SIGN_IN_METHOD = "sign_in_method"
    private const val ARCHIVE_LAST = "archive_last"
    private const val ARCHIVE_TIME = "archive_time"
    private const val BACKFILL_BEFORE = "backfill_before"
    private const val BACKFILL_PAGES = "backfill_pages"
    private const val ONLINE_SECONDS = 7 * 24 * 3600
    internal const val PINNED_ORDER = 1L shl 62
    /** У TDLib -1 означає звук застосунку, а 0 вимикає звук. */
    private const val DEFAULT_SOUND = -1L
    private val PRIVATE_SCOPE = TdApi.NotificationSettingsScopePrivateChats()
    private val GROUP_SCOPE = TdApi.NotificationSettingsScopeGroupChats()
    /** Більше не дозволяє типове обмеження станзи: знімок ще кодується в base64. */
    private const val AVATAR_BYTES = 70_000
    private const val AVATAR_SIZE = 480
    private val CHANNEL_SCOPE = TdApi.NotificationSettingsScopeChannelChats()
    private val SCOPES = arrayOf(PRIVATE_SCOPE, GROUP_SCOPE, CHANNEL_SCOPE)
  }
}
