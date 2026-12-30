package jabberx.core

import android.util.Log
import org.drinkless.tdlib.TdApi
import java.util.UUID

/**
 * Обліковий запис після входу: контакти, чати, повідомлення, сповіщення.
 * Перекладає події XMPP і вміст [Store] на оновлення TdApi. Усі методи викликаються в [CoreThread].
 *
 * Інтерфейс зберігає отримані об'єкти і змінює їх, тому кожен раз створюється новий.
 */
class Account(
  private val store: Store,
  private val row: AccountRow,
  private val emit: (TdApi.Update) -> Unit,
  private val onConnection: (TdApi.ConnectionState) -> Unit,
) : TransportListener {
  private val me = store.ensurePeer(row.jid)
  val myId: Long get() = me.id

  private val onlinePeers = HashSet<Long>()
  private val knownUsers = HashSet<Long>()
  private val knownChats = HashSet<Long>()
  private val openChats = HashSet<Long>()
  private var isAppOnline = false

  private var transport: Transport? = null
  private var isConnected = false
  private var isConnecting = false
  private var hasNetwork = true
  private var isClosed = false
  private var attempt = 0
  private var timer = 0
  private var reportedProblem: String? = null
  /** Станзи, які вже має Smack: він сам повторить їх після розриву. */
  private val handed = HashSet<String>()

  private var groupSizeMax = 7
  private var notificationsEnabled = true

  // Запуск

  /** Перед AuthorizationStateReady: інтерфейс має знати власного користувача. */
  fun announceSelf() {
    emit(TdApi.UpdateOption("my_id", TdApi.OptionValueInteger(me.id)))
    announceUser(me)
  }

  /** Після AuthorizationStateReady: контакти, чати, лічильники і невиконані сповіщення. */
  fun announceData() {
    for (scope in SCOPES) emit(TdApi.UpdateScopeNotificationSettings(scope, scopeSettings(scope)))
    emit(TdApi.UpdateChatFolders(emptyArray(), 0, false))
    store.peers().forEach(::announceUser)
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
    if (ready == null) connect() else onOnline(false)
  }

  fun close() {
    if (isClosed) return
    isClosed = true
    timer++
    Core.unregister(this)
    transport?.close()
  }

  // З'єднання

  private fun credentials(a: AccountRow) =
    Credentials(a.jid, Core.vault.decrypt(a.password), a.host, a.port, a.certificate, a.resource)

  private fun connect() {
    if (isClosed || isConnected || isConnecting || !hasNetwork) return
    timer++
    isConnecting = true
    publishConnection()
    transport?.connect()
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

  fun checkConnection() {
    if (isConnected) transport?.ping() else { attempt = 0; connect() }
  }

  override fun onOnline(resumed: Boolean) {
    isConnected = true
    isConnecting = false
    attempt = 0
    reportedProblem = null
    publishConnection()
    transport?.setActive(isAppOnline)
    if (!resumed) onlinePeers.toList().forEach { setOnline(it, false) }
    flushPending()
  }

  override fun onOffline(failure: ConnectFailure?) {
    isConnected = false
    isConnecting = false
    publishConnection()
    when (failure) {
      is ConnectFailure.BadCredentials -> {
        report("password", "The server rejected the password for ${row.jid}. Log out and log in again with the new password.")
        reconnectLater(300.0)
      }
      is ConnectFailure.UntrustedCertificate -> {
        report(failure.sha256, "The certificate of ${row.jid.substringAfter('@')} has changed and is not trusted, so the app stays offline. New fingerprint (SHA-256):\n${failure.sha256}")
        reconnectLater(300.0)
      }
      else -> reconnectLater()
    }
  }

  private fun report(key: String, text: String) {
    if (reportedProblem == key) return
    reportedProblem = key
    emit(TdApi.UpdateServiceNotification("XMPP", TdApi.MessageText(plain(text), null, null)))
  }

  // Контакти

  private fun displayName(p: PeerRow) = p.name.ifEmpty { Address.local(p.jid) }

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
    isContact = p.inRoster
    isMutualContact = p.inRoster && p.subscribed
    haveAccess = true
    type = TdApi.UserTypeRegular()
    languageCode = ""
  }

  private fun announceUser(p: PeerRow) {
    knownUsers.add(p.id)
    emit(TdApi.UpdateUser(user(p)))
  }

  private fun peerFor(jid: String): PeerRow {
    val peer = store.ensurePeer(jid)
    if (peer.id !in knownUsers) announceUser(peer)
    return peer
  }

  private fun setOnline(id: Long, online: Boolean) {
    if (id == me.id || !(if (online) onlinePeers.add(id) else onlinePeers.remove(id))) return
    val now = (System.currentTimeMillis() / 1000).toInt()
    if (!online) store.setLastSeen(id, now)
    emit(TdApi.UpdateUserStatus(id, if (online) TdApi.UserStatusOnline(now + ONLINE_SECONDS) else TdApi.UserStatusOffline(now)))
  }

  override fun onPresence(jid: String, online: Boolean) {
    store.peer(jid)?.let { setOnline(it.id, online) }
  }

  override fun onRoster(items: List<RosterItem>) = store.transaction {
    val present = HashSet<String>()
    for (item in items) {
      present.add(item.jid)
      val old = store.ensurePeer(item.jid)
      if (old.id !in knownUsers || !old.inRoster || old.name != item.name || old.subscribed != item.subscribed) {
        store.setRoster(old.id, item.name, true, item.subscribed)
        onPeerChanged(old)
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
  }

  private fun onPeerChanged(old: PeerRow) {
    val peer = store.peer(old.id)!!
    announceUser(peer)
    if (peer.id in knownChats) {
      if (displayName(peer) != displayName(old)) emit(TdApi.UpdateChatTitle(peer.id, displayName(peer)))
      if (peer.inRoster != old.inRoster) emit(TdApi.UpdateChatActionBar(peer.id, actionBar(peer)))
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
      receive(peer, "", "$jid asks to add you to contacts. Tap “Add contact” above to accept.", System.currentTimeMillis())
    }
  }

  private fun approve(peer: PeerRow) {
    transport?.approveSubscription(peer.jid)
    store.setAsksSubscription(peer.id, false)
  }

  private fun addContact(peer: PeerRow, name: String) {
    store.setRoster(peer.id, name, true, peer.subscribed)
    onPeerChanged(peer)
    transport?.addContact(peer.jid, name)
    if (peer.asksSubscription) approve(peer)
  }

  // Чати

  private fun actionBar(p: PeerRow) = if (p.inRoster || p.id == me.id) null else TdApi.ChatActionBarAddContact()

  private fun position(c: ChatRow, last: MessageRow? = store.lastMessage(c.id)): TdApi.ChatPosition {
    val order = when {
      !c.listed -> 0L
      c.pinned > 0 -> PINNED_ORDER + c.pinned
      else -> maxOf(last?.id ?: 0L, c.draftDate * 1000L shl 20, 1L)
    }
    return TdApi.ChatPosition(TdApi.ChatListMain(), order, c.pinned > 0, null)
  }

  private fun chat(c: ChatRow): TdApi.Chat {
    val peer = store.peer(c.id)!!
    val last = store.lastMessage(c.id)
    return TdApi.Chat().apply {
      id = c.id
      type = TdApi.ChatTypePrivate(c.id)
      title = displayName(peer)
      accentColorId = (c.id % 7).toInt()
      profileAccentColorId = -1
      permissions = TdApi.ChatPermissions().apply {
        canSendBasicMessages = true
        canAddLinkPreviews = true
      }
      lastMessage = last?.let(::message)
      positions = arrayOf(position(c, last))
      chatLists = if (c.listed) arrayOf(TdApi.ChatListMain()) else emptyArray()
      isMarkedAsUnread = c.markedUnread
      canBeDeletedOnlyForSelf = true
      unreadCount = c.unread
      lastReadInboxMessageId = c.readInbox
      lastReadOutboxMessageId = c.readOutbox
      notificationSettings = chatSettings(c)
      availableReactions = TdApi.ChatAvailableReactionsSome(emptyArray(), 0)
      videoChat = TdApi.VideoChat(0, false, null)
      actionBar = actionBar(peer)
      draftMessage = draft(c)
      clientData = ""
    }
  }

  private fun announceChat(id: Long) {
    if (knownChats.add(id)) emit(TdApi.UpdateNewChat(chat(store.chat(id)!!)))
  }

  private fun ensureChat(id: Long) {
    if (id in knownChats) return
    store.peer(id)?.let { if (id !in knownUsers) announceUser(it) }
    store.createChat(id)
    announceChat(id)
  }

  private fun emitPosition(id: Long) = emit(TdApi.UpdateChatPosition(id, position(store.chat(id)!!)))

  private fun emitLastMessage(id: Long) {
    val last = store.lastMessage(id)
    emit(TdApi.UpdateChatLastMessage(id, last?.let(::message), arrayOf(position(store.chat(id)!!, last))))
  }

  private fun draft(c: ChatRow) = if (c.draft.isEmpty()) null else
    TdApi.DraftMessage(null, c.draftDate, TdApi.DraftMessageContentText(plain(c.draft), null), 0, null)

  private fun setDraft(id: Long, text: String) {
    if (store.chat(id)!!.draft == text) return
    store.setDraft(id, text, if (text.isEmpty()) 0 else (System.currentTimeMillis() / 1000).toInt())
    val c = store.chat(id)!!
    emit(TdApi.UpdateChatDraftMessage(id, draft(c), arrayOf(position(c))))
  }

  private fun updateCounters() {
    val listed = store.chats().filter { it.listed }
    val unread = listed.filter { it.unread > 0 }
    val marked = listed.filter { it.unread == 0 && it.markedUnread }
    val main = TdApi.ChatListMain()
    emit(TdApi.UpdateUnreadMessageCount(main, unread.sumOf { it.unread }, unread.filterNot(::isMuted).sumOf { it.unread }))
    emit(TdApi.UpdateUnreadChatCount(main, listed.size, unread.size + marked.size, (unread + marked).count { !isMuted(it) }, marked.size, marked.count { !isMuted(it) }))
  }

  // Повідомлення

  private fun plain(text: String) = TdApi.FormattedText(text, emptyArray())

  private fun message(m: MessageRow) = TdApi.Message().apply {
    id = m.id
    chatId = m.chatId
    senderId = TdApi.MessageSenderUser(if (m.outgoing) me.id else m.chatId)
    isOutgoing = m.outgoing
    sendingState = when (m.state) {
      Store.PENDING -> TdApi.MessageSendingStatePending(0)
      Store.FAILED -> TdApi.MessageSendingStateFailed(TdApi.Error(400, m.error), true, false, false, false, 0, 0.0)
      else -> null
    }
    canBeSaved = true
    date = m.date
    unreadReactions = emptyArray()
    senderTag = ""
    authorSignature = ""
    summaryLanguageCode = ""
    content = TdApi.MessageText(TdApi.FormattedText(m.text, Markup.findEntities(m.text)), null, null)
  }

  private fun messages(rows: List<MessageRow>, total: Int = rows.size) =
    TdApi.Messages(total, rows.map(::message).toTypedArray())

  private fun send(chatId: Long, text: String): TdApi.Message {
    ensureChat(chatId)
    val m = store.addMessage(chatId, nextTime(chatId), UUID.randomUUID().toString(), true, Store.PENDING, text)
    store.setListed(chatId, true)
    emit(TdApi.UpdateNewMessage(message(m)))
    setDraft(chatId, "")
    emitLastMessage(chatId)
    readInbox(chatId, m.id)
    flushPending()
    return message(m)
  }

  /** Час нового повідомлення: пізніше за все прочитане, навіть якщо годинник відстає. */
  private fun nextTime(chatId: Long, wanted: Long = System.currentTimeMillis()): Long {
    val last = maxOf(store.chat(chatId)!!.readInbox, store.lastMessage(chatId)?.id ?: 0L)
    return maxOf(wanted, (last shr 20) + 1)
  }

  private fun flushPending() {
    if (!isConnected) return
    for (m in store.pending()) {
      if (handed.add(m.stanzaId)) transport?.sendMessage(store.peer(m.chatId)!!.jid, m.stanzaId, m.text)
    }
  }

  override fun onMessage(from: String, stanzaId: String, body: String, millis: Long) {
    val peer = peerFor(from)
    // Нотатка собі повертається з сервера тією ж станзою
    if (peer.id == me.id && stanzaId.isNotEmpty() && store.outgoing(stanzaId) != null) return
    if (stanzaId.isNotEmpty() && store.hasIncoming(peer.id, stanzaId)) return
    receive(peer, stanzaId, body, millis)
  }

  private fun receive(peer: PeerRow, stanzaId: String, body: String, millis: Long) {
    ensureChat(peer.id)
    val now = System.currentTimeMillis()
    val sent = minOf(millis, now)
    val outgoing = peer.id == me.id
    val chat = store.chat(peer.id)!!
    val isSeen = outgoing || (peer.id in openChats && isAppOnline)
    val notify = notificationsEnabled && !isSeen && !isMuted(chat)
    val m = store.transaction {
      store.setListed(peer.id, true)
      store.addMessage(peer.id, nextTime(peer.id, sent), stanzaId, outgoing, Store.DONE, body,
        if (notify) store.nextNotificationId() else 0, (sent / 1000).toInt())
    }
    emit(TdApi.UpdateNewMessage(message(m)))
    emitLastMessage(peer.id)
    val updated = store.chat(peer.id)!!
    emit(TdApi.UpdateChatReadInbox(peer.id, updated.readInbox, updated.unread))
    updateCounters()
    if (notify) notifyAbout(m)
  }

  override fun onAccepted(stanzaId: String) {
    handed.remove(stanzaId)
    val m = store.outgoing(stanzaId) ?: return
    if (m.state != Store.PENDING) return
    val isLast = store.lastMessage(m.chatId)?.id == m.id
    emit(TdApi.UpdateMessageSendSucceeded(message(store.markSent(m)), m.id))
    if (isLast) emitLastMessage(m.chatId)
  }

  override fun onRejected(stanzaId: String, error: String) {
    handed.remove(stanzaId)
    val m = store.outgoing(stanzaId) ?: return
    val failed = store.markFailed(m, error)
    emit(TdApi.UpdateMessageSendFailed(message(failed), m.id, TdApi.Error(400, error)))
    if (store.lastMessage(m.chatId)?.id == m.id) emitLastMessage(m.chatId)
  }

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
    val lastRead = store.notified(chatId).filter { it.id <= upTo }.maxOfOrNull { it.notificationId } ?: return
    clearNotifications(chatId, lastRead)
  }

  private fun deleteMessages(chatId: Long, ids: LongArray) {
    val removed = store.notified(chatId).filter { it.id in ids }.map { it.notificationId }.toIntArray()
    store.transaction { ids.forEach { store.deleteMessage(chatId, it) } }
    afterDeletion(chatId, ids, removed)
  }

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
    useDefaultShowPreview = true
    showPreview = true
    useDefaultMuteStories = true
    useDefaultStorySound = true
    storySoundId = DEFAULT_SOUND
    useDefaultShowStoryPoster = true
    useDefaultDisablePinnedMessageNotifications = true
    useDefaultDisableMentionNotifications = true
  }

  private fun isMuted(c: ChatRow) =
    if (c.useDefaultMute) scopeSettings(PRIVATE_SCOPE).muteFor > 0 else muteFor(c.muteUntil) > 0

  private fun groupId(chatId: Long) = (chatId and 0xfffff).toInt()
  private fun chatOfGroup(groupId: Int) = (me.id and 0xfffffL.inv()) or groupId.toLong()

  private fun notification(m: MessageRow) = TdApi.Notification(
    m.notificationId, m.date, false, TdApi.NotificationTypeNewMessage(message(m), scopeSettings(PRIVATE_SCOPE).showPreview)
  )

  private fun notificationGroup(chatId: Long): TdApi.NotificationGroup {
    val all = store.notified(chatId)
    return TdApi.NotificationGroup(groupId(chatId), TdApi.NotificationGroupTypeMessages(), chatId, all.size, all.takeLast(groupSizeMax).map(::notification).toTypedArray())
  }

  private fun notifyAbout(m: MessageRow) {
    val all = store.notified(m.chatId)
    // Група показує обмежену кількість: найстаріше витісняється
    val pushedOut = if (all.size > groupSizeMax) intArrayOf(all[all.size - groupSizeMax - 1].notificationId) else IntArray(0)
    emitGroup(m.chatId, arrayOf(notification(m)), pushedOut, all.size)
  }

  private fun emitGroup(chatId: Long, added: Array<TdApi.Notification>, removed: IntArray, total: Int = store.notified(chatId).size) =
    emit(TdApi.UpdateNotificationGroup(groupId(chatId), TdApi.NotificationGroupTypeMessages(), chatId, chatId,
      scopeSettings(PRIVATE_SCOPE).soundId, total, added, removed))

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
      "notification_group_size_max" -> (value as? TdApi.OptionValueInteger)?.let { groupSizeMax = maxOf(1, it.value.toInt()) }
      "notification_group_count_max" -> (value as? TdApi.OptionValueInteger)?.let { notificationsEnabled = it.value > 0 }
    }
  }

  // Запити

  private val notFound = TdApi.Error(404, "Not Found")
  private fun invalid(text: String) = TdApi.Error(400, text)

  /** Повертає null, якщо запит невідомий. */
  fun handle(q: TdApi.Function<*>): TdApi.Object? = when (q) {
    is OpenJid -> openJid(q)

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
    is TdApi.RemoveContacts -> {
      q.userIds.toList().mapNotNull(store::peer).forEach { transport?.removeContact(it.jid) }
      TdApi.Ok()
    }

    is TdApi.LoadChats -> notFound // усі чати вже надіслано оновленнями
    is TdApi.GetChats -> if (q.chatList is TdApi.ChatListMain) chats(orderedChats(), q.limit) else TdApi.Chats(0, LongArray(0))
    is TdApi.GetChat -> store.chat(q.chatId)?.let(::chat) ?: notFound
    is TdApi.CreatePrivateChat -> if (store.peer(q.userId) == null) notFound else {
      ensureChat(q.userId)
      chat(store.chat(q.userId)!!)
    }
    is TdApi.SearchChats -> chats(searchChats(q.query.orEmpty()), q.limit)
    is TdApi.SearchChatsOnServer, is TdApi.SearchPublicChats -> TdApi.Chats(0, LongArray(0))
    is TdApi.OpenChat -> { openChats.add(q.chatId); TdApi.Ok() }
    is TdApi.CloseChat -> { openChats.remove(q.chatId); TdApi.Ok() }
    is TdApi.ToggleChatIsPinned -> withChat(q.chatId) {
      store.setPinned(it.id, if (q.isPinned) store.chats().maxOf { c -> c.pinned } + 1 else 0)
      emitPosition(it.id)
    }
    is TdApi.SetPinnedChats -> {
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
      store.chats().forEach { c -> store.lastMessage(c.id)?.let { readInbox(c.id, it.id) } }
      TdApi.Ok()
    }
    is TdApi.SetChatDraftMessage -> withChat(q.chatId) {
      setDraft(it.id, (q.draftMessage?.content as? TdApi.DraftMessageContentText)?.text?.text.orEmpty())
    }
    is TdApi.DeleteChatHistory -> withChat(q.chatId) {
      val notifications = store.notified(it.id).map { m -> m.notificationId }.toIntArray()
      val ids = store.clearHistory(it.id)
      if (q.removeFromChatList) { store.setListed(it.id, false); store.setPinned(it.id, 0) }
      afterDeletion(it.id, ids, notifications)
    }

    is TdApi.GetChatHistory -> messages(store.history(q.chatId, q.fromMessageId, q.offset, q.limit.coerceIn(1, 100)), store.countMessages(q.chatId))
    is TdApi.SearchChatMessages -> search(q)
    is TdApi.SearchMessages -> searchAll(q)
    is TdApi.GetMessage -> store.message(q.chatId, q.messageId)?.let(::message) ?: notFound
    is TdApi.GetMessageLocally -> store.message(q.chatId, q.messageId)?.let(::message) ?: notFound
    is TdApi.GetMessages -> TdApi.Messages(q.messageIds.size, q.messageIds.map { store.message(q.chatId, it)?.let(::message) }.toTypedArray())
    is TdApi.GetMessageProperties -> store.message(q.chatId, q.messageId)?.let {
      TdApi.MessageProperties().apply {
        canBeCopied = true
        canBeDeletedOnlyForSelf = true
        canBeSaved = true
        customEmojiIds = LongArray(0)
      }
    } ?: notFound
    is TdApi.SendMessage -> {
      val text = (q.inputMessageContent as? TdApi.InputMessageText)?.text?.text?.trim()
      when {
        store.peer(q.chatId) == null -> notFound
        text == null -> invalid("Only text messages are supported yet")
        text.isEmpty() -> invalid("Message text is empty")
        else -> send(q.chatId, text)
      }
    }
    is TdApi.ResendMessages -> {
      val failed = q.messageIds.toList().mapNotNull { store.message(q.chatId, it) }.filter { it.state == Store.FAILED }
      if (failed.isNotEmpty()) deleteMessages(q.chatId, failed.map { it.id }.toLongArray())
      TdApi.Messages(failed.size, failed.map { send(q.chatId, it.text) }.toTypedArray())
    }
    is TdApi.DeleteMessages -> withChat(q.chatId) { deleteMessages(it.id, q.messageIds) }
    is TdApi.ViewMessages -> withChat(q.chatId) {
      val isPreview = q.source is TdApi.MessageSourceHistoryPreview
      if (q.messageIds.isNotEmpty() && (q.forceRead || (it.id in openChats && !isPreview))) readInbox(it.id, q.messageIds.max())
    }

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
    is TdApi.GetChatMessageCount -> TdApi.Count(if (q.filter is TdApi.SearchMessagesFilterEmpty) store.countMessages(q.chatId) else 0)
    is TdApi.GetTopChats, is TdApi.SearchRecentlyFoundChats -> TdApi.Chats(0, LongArray(0))
    is TdApi.SearchCallMessages -> TdApi.FoundMessages(0, emptyArray(), "")
    is TdApi.GetChatSponsoredMessages -> TdApi.SponsoredMessages(emptyArray(), 0)
    is TdApi.GetChatScheduledMessages -> TdApi.Messages(0, emptyArray())
    is TdApi.GetChatPinnedMessage -> notFound
    else -> null
  }

  private inline fun withChat(id: Long, action: (ChatRow) -> Unit): TdApi.Object {
    val c = store.chat(id) ?: return notFound
    action(c)
    return TdApi.Ok()
  }

  private fun openJid(q: OpenJid): TdApi.Object {
    val jid = Address.normalize(q.jid) ?: return invalid("Invalid address")
    val peer = peerFor(jid)
    if (q.addToContacts && peer.id != me.id) addContact(peer, q.name.trim())
    ensureChat(peer.id)
    return chat(store.chat(peer.id)!!)
  }

  private fun fullInfo(p: PeerRow) = TdApi.UserFullInfo().apply {
    bio = plain(p.jid)
    giftSettings = TdApi.GiftSettings(false, TdApi.AcceptedGiftTypes(false, false, false, false, false))
  }

  private fun matches(p: PeerRow, query: String) =
    query.isBlank() || p.jid.contains(query.trim(), true) || displayName(p).contains(query.trim(), true)

  private fun contacts(query: String) =
    store.peers().filter { it.inRoster && matches(it, query) }.sortedBy { displayName(it).lowercase() }

  private fun users(list: List<PeerRow>, limit: Int = Int.MAX_VALUE) =
    TdApi.Users(list.size, list.take(limit).map { it.id }.toLongArray())

  private fun orderedChats() = store.chats().filter { it.listed }.sortedByDescending { position(it).order }.map { it.id }

  private fun searchChats(query: String) = orderedChats().filter { matches(store.peer(it)!!, query) }

  private fun chats(ids: List<Long>, limit: Int) = TdApi.Chats(ids.size, ids.take(limit).toLongArray())

  private fun search(q: TdApi.SearchChatMessages): TdApi.Object {
    val isTextSearch = q.filter == null || q.filter is TdApi.SearchMessagesFilterEmpty
    // Файлів, фото та закріплених повідомлень ще немає
    if (!isTextSearch) return TdApi.FoundChatMessages(0, emptyArray(), 0)
    val limit = q.limit.coerceIn(1, 100)
    val rows = store.history(q.chatId, q.fromMessageId, q.offset, limit, q.query.orEmpty())
    return TdApi.FoundChatMessages(rows.size, rows.map(::message).toTypedArray(), if (rows.size < limit) 0 else rows.last().id)
  }

  private fun searchAll(q: TdApi.SearchMessages): TdApi.Object {
    val query = q.query.orEmpty().trim()
    val isTextSearch = q.filter == null || q.filter is TdApi.SearchMessagesFilterEmpty
    val hasPrivateChats = q.chatTypeFilter == null || q.chatTypeFilter is TdApi.SearchMessagesChatTypeFilterPrivate
    if (query.isEmpty() || !isTextSearch || !hasPrivateChats || q.chatList is TdApi.ChatListArchive) {
      return TdApi.FoundMessages(0, emptyArray(), "")
    }
    val after = q.offset?.split(':')?.mapNotNull(String::toLongOrNull)?.takeIf { it.size == 2 }?.let { it[0] to it[1] }
    val limit = q.limit.coerceIn(1, 100)
    val rows = store.searchAll(query, after, q.minDate, q.maxDate, limit)
    val isLast = rows.size < limit
    return TdApi.FoundMessages(if (isLast && after == null) rows.size else -1, rows.map(::message).toTypedArray(), if (isLast) "" else rows.last().let { "${it.id}:${it.chatId}" })
  }

  companion object {
    private const val ONLINE_SECONDS = 7 * 24 * 3600
    private const val PINNED_ORDER = 1L shl 62
    /** У TDLib -1 означає звук застосунку, а 0 вимикає звук. */
    private const val DEFAULT_SOUND = -1L
    private val PRIVATE_SCOPE = TdApi.NotificationSettingsScopePrivateChats()
    private val SCOPES = arrayOf(PRIVATE_SCOPE, TdApi.NotificationSettingsScopeGroupChats(), TdApi.NotificationSettingsScopeChannelChats())
  }
}
