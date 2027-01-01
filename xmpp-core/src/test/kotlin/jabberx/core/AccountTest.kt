package jabberx.core

import org.drinkless.tdlib.TdApi
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Сценарії облікового запису на справжньому SQLite з підставним з'єднанням. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AccountTest {
  /** Архів сервера спільний для всіх з'єднань тесту. */
  private val archive = CopyOnWriteArrayList<ChatMessage>()
  private var oldest = 0
  /** Сервер не прибирає закладок. */
  @Volatile private var keepsBookmarks = false
  @Volatile private var isArchiveSilent = false

  private inner class FakeTransport(val credentials: Credentials, val listener: TransportListener) : Transport {
    val delivered = CopyOnWriteArrayList<String>()
    val displayed = CopyOnWriteArrayList<String>()
    val queries = CopyOnWriteArrayList<ArchiveQuery>()
    /** Сервер не відповідає на запити архіву. */
    @Volatile var isSilent = isArchiveSilent
    override fun sendDelivered(to: String, stanzaId: String) { delivered.add(stanzaId) }
    override fun sendDisplayed(to: String, stanzaId: String, isRoom: Boolean) { displayed.add(stanzaId) }
    val forgotten = CopyOnWriteArrayList<String>()
    override fun forgetArchive(queryId: String) { forgotten.add(queryId) }
    override fun queryArchive(query: ArchiveQuery) {
      queries.add(query)
      if (isSilent) return
      val all = archive.drop(oldest).filter { it.isRoom == (query.room != null) && (query.room == null || it.peer == query.room) && (query.with == null || it.peer == query.with) && it.millis >= query.startMillis }
      val anchor = query.after ?: query.before?.ifEmpty { null }
      if (anchor != null && archive.drop(oldest).none { it.archiveId == anchor }) {
        return listener.onArchiveFailed(query.id, ArchiveFailure.EXPIRED)
      }
      val number = anchor?.toInt()
      val side = all.filter { m -> number == null || (if (query.after != null) m.archiveId.toInt() > number else m.archiveId.toInt() < number) }
      val page = if (query.before != null) side.takeLast(query.limit) else side.take(query.limit)
      listener.onArchivePage(query.id, ArchivePage(page, page.firstOrNull()?.archiveId.orEmpty(), page.lastOrNull()?.archiveId.orEmpty(), page.size == side.size))
    }
    val sent = CopyOnWriteArrayList<Triple<String, String, String>>()
    val approved = CopyOnWriteArrayList<String>()
    val added = CopyOnWriteArrayList<String>()
    override fun resetGuard() { isProtected = true }
    private var password = credentials.password
    override fun usePassword(password: String) { this.password = password }
    override fun changePassword(password: String, done: (String?, Boolean) -> Unit) = when (password) {
      "refused!" -> done("policy-violation", false)
      "lost-new" -> { serverPassword = password; done(null, true) }
      "lost-old" -> done(null, true)
      else -> { serverPassword = password; this.password = password; done(null, false) }
    }
    override fun connect() = when {
      !isProtected -> listener.onOffline(ConnectFailure.Unprotected)
      credentials.password == "bound" && credentials.guard.rule == Guard.Rule.NEW -> listener.onOffline(ConnectFailure.BindingRefused)
      password != serverPassword -> listener.onOffline(ConnectFailure.BadCredentials)
      credentials.certificate != "good" -> listener.onOffline(ConnectFailure.UntrustedCertificate("good"))
      else -> listener.onOnline(false)
    }
    val attachments = CopyOnWriteArrayList<Attachment?>()
    val sealed = CopyOnWriteArrayList<Outgoing>()
    /** Дії над старими повідомленнями. */
    val actions = CopyOnWriteArrayList<Outgoing>()
    val replies = CopyOnWriteArrayList<Reply?>()
    val moderated = CopyOnWriteArrayList<String>()
    override fun sendMessage(message: Outgoing) {
      if (message.replaces.isNotEmpty() || message.retracts.isNotEmpty() || message.reactsTo.isNotEmpty()) { actions.add(message); return }
      message.sealed?.let { sealed.add(message); if (it.payload == null) return }
      sent.add(Triple(message.to, message.stanzaId, message.body)); attachments.add(message.attachment); replies.add(message.reply)
    }
    override fun moderate(room: String, id: String, done: (String?) -> Unit) { moderated.add(id); done(null) }
    /** Скільки наступних запитів лишити без відповіді. */
    var silent = 0
    override fun requestSlot(name: String, size: Long, mime: String, done: (Slot?, String) -> Unit) =
      if (silent > 0) { silent--; done(null, "") } else if (size > 1000) done(null, "too large") else done(Slot("put:$name", "https://files.example.org/$size/$name", emptyMap()), "")
    val joins = CopyOnWriteArrayList<String>()
    val left = CopyOnWriteArrayList<String>()
    val bookmarked = CopyOnWriteArrayList<Bookmark>()
    val unbookmarked = CopyOnWriteArrayList<String>()
    val configured = CopyOnWriteArrayList<Map<String, String>>()
    val invited = CopyOnWriteArrayList<String>()
    val ranks = CopyOnWriteArrayList<Pair<String, Rank>>()
    /** Скільки наступних запитів про кімнату лишити без відповіді. */
    var unknownRooms = 0
    val asked = CopyOnWriteArrayList<String>()
    override fun publicRooms(server: String, done: (List<PublicRoom>?) -> Unit) {
      asked.add(server)
      done(listOf(PublicRoom(ROOM, "Кімната"), PublicRoom("cats@rooms.example.org", "Про котів"), PublicRoom("xmpp:pubsub.example.org?;node=cats", "Котячі вісті")))
    }
    override fun createFeed(title: String, description: String, done: (String?, String) -> Unit) = done("xmpp:pubsub.example.org?;node=mine", "")
    override fun roomInfo(room: String, done: (RoomInfo?) -> Unit) =
      if (Address.isFeed(room)) done(if ("absent" in room) null else RoomInfo(if ("mine" in room) "Вісті" else "Стрічка", "Опис", true, false, false, true, false, true, 12)) else done(if (unknownRooms-- > 0) null else if ("@rooms." in room) RoomInfo("Кімната", "", true, "private" in room, false, true, "private" in room, isModerated(room), 7) else null)
    private fun isModerated(room: String) = Address.isFeed(room) || "channel" in room || "moderated" in room
    /** Ким ми є в каналах. */
    var channelRank = Rank.NONE
    override fun roomService(done: (String?) -> Unit) = done("rooms.example.org")
    override fun joinRoom(room: String, nick: String, password: String, sinceMillis: Long) {
      joins.add("$room/$nick")
      when {
        room == heldRoom -> {}
        "closed" in room -> listener.onRoomLeft(room, RoomExit.DENIED, "members only")
        "busy" in room && nick == "alice" -> listener.onRoomLeft(room, RoomExit.CONFLICT, "")
        else -> {
          listener.onOccupant(room, Occupant("bob", "bob@example.org", Rank.OWNER, true))
          if ("private" !in room) listener.onOccupant(room, Occupant("хтось", "", Rank.NONE, true))
          val isNew = "@rooms." in room && room.substringBefore('@').removePrefix("channel-").length == 16
          val rank = if (isNew && "channel" in room) Rank.OWNER else if (isModerated(room)) channelRank else Rank.MEMBER
          listener.onOccupant(room, Occupant(nick, "alice@example.org", rank, rank < Rank.NONE))
          listener.onRoomJoined(room, nick, isNew)
        }
      }
    }
    override fun leaveRoom(room: String, nick: String) { left.add(room) }
    var isInside = true
    override fun checkRoom(room: String, nick: String, done: (Boolean) -> Unit) = done(isInside)
    override fun configureRoom(room: String, values: Map<String, String>, done: (String?) -> Unit) { configured.add(values); done(null) }
    override fun setSubject(room: String, subject: String) = listener.onRoomSubject(room, subject)
    override fun roomMembers(room: String, done: (Map<String, Rank>) -> Unit) = done(mapOf("bob@example.org" to Rank.OWNER, "alice@example.org" to Rank.MEMBER))
    override fun setRank(room: String, jid: String, rank: Rank, done: (String?) -> Unit) { ranks.add(jid to rank); done(null) }
    override fun kick(room: String, nick: String, done: (String?) -> Unit) = done(null)
    override fun destroyRoom(room: String, done: (String?) -> Unit) = done(null)
    override fun invite(room: String, jid: String, password: String) { invited.add(jid) }
    override fun saveBookmark(bookmark: Bookmark, done: (String?) -> Unit) { bookmarked.add(bookmark); done(null) }
    override fun removeBookmark(room: String, done: (String?) -> Unit) { unbookmarked.add(room); done(if (keepsBookmarks) "remote-server-timeout" else null) }
    override fun fetchAvatar(key: String, done: (ByteArray?) -> Unit) = done(if (key.endsWith(":private")) null else key.toByteArray())
    override fun publishAvatar(image: ByteArray?, width: Int, height: Int, isOpen: Boolean?, done: (String?) -> Unit) = done(null)
    @Volatile var isAvatarOpen: Boolean? = null
    override fun setAvatarOpen(isOpen: Boolean, done: (String?) -> Unit) { isAvatarOpen = isOpen; done(null) }
    override fun fetchDevices(scheme: Scheme, jid: String, done: (DeviceList?) -> Unit) {
      if (jid in Pep.silent) done(null) else if (jid in Pep.closed) done(DeviceList(emptyList(), true)) else done(DeviceList(Pep.devices(scheme)[jid].orEmpty()))
    }
    override fun fetchBundle(scheme: Scheme, jid: String, device: Int, done: (Bundle?) -> Unit) = done(Pep.bundles(scheme)[jid to device])
    override fun publishDevices(scheme: Scheme, devices: List<Int>, done: (String?) -> Unit) { Pep.devices(scheme)[ME] = devices; done(null) }
    override fun publishBundle(scheme: Scheme, device: Int, bundle: Bundle, done: (String?) -> Unit) { Pep.bundles(scheme)[ME to device] = bundle; done(null) }
    override fun removeBundle(scheme: Scheme, device: Int) { Pep.bundles(scheme).remove(ME to device) }
    override fun publishRoomAvatar(room: String, image: ByteArray?, done: (String?) -> Unit) = done(null)
    override fun addContact(jid: String, name: String) { added.add(jid) }
    override fun removeContact(jid: String) {}
    override fun setBlocked(jid: String, blocked: Boolean, done: (String?) -> Unit) = done(if ("refused" in jid) "The server doesn’t support blocking" else null)
    override fun approveSubscription(jid: String) { approved.add(jid) }
    override fun setActive(active: Boolean) {}
    @Volatile var signature: String? = null
    val introduced = CopyOnWriteArrayList<String>()
    override fun setSigned(signed: String?) { signature = signed }
    override fun introduce(room: String, nick: String) { introduced.add("$room/$nick") }
    val pushes = CopyOnWriteArrayList<String>()
    override fun enablePush(node: String, done: (String, String) -> Unit) { pushes.add("+$node"); if (node == "bad") done("", "no gateway") else done("push.example.org", "") }
    override fun disablePush(service: String, node: String) { pushes.add("-$node@$service") }
    /** Домовленості про дзвінки: дія, номер і кому. */
    val signals = CopyOnWriteArrayList<Triple<String, String, String>>()
    @Volatile var ownDevice: Int? = null
    override fun sendCall(to: String, action: String, sid: String, media: List<String>, device: Int?, reason: String) { signals.add(Triple(action, sid, to)); if (device != null) ownDevice = device }
    val jingles = CopyOnWriteArrayList<Triple<String, String, String>>()
    override fun sendJingle(to: String, action: String, sid: String, inner: String, done: (String?) -> Unit) { jingles.add(Triple(action, inner, to)); done(null) }
    override fun iceServers(done: (List<IceServer>) -> Unit) = done(listOf(IceServer("stun:example.org:3478", "", "")))
    override fun ping() {}
    override fun drop() {}
    @Volatile var isClosed = false
    override fun close() { isClosed = true }
  }

  /** Опубліковані на сервері ключі, спільні для всіх з'єднань тесту. */
  private object Pep {
    val devices = java.util.concurrent.ConcurrentHashMap<String, List<Int>>()
    val bundles = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, Bundle>()
    val pqDevices = java.util.concurrent.ConcurrentHashMap<String, List<Int>>()
    val pqBundles = java.util.concurrent.ConcurrentHashMap<Pair<String, Int>, Bundle>()
    fun devices(s: Scheme) = if (s == Scheme.PQ) pqDevices else devices
    fun bundles(s: Scheme) = if (s == Scheme.PQ) pqBundles else bundles
    /** Чиї сервери не відповідають. */
    val silent: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Чиї сервери відмовляються показати пристрої. */
    val closed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
  }

  /** Файловий сервер: адреса завантаження повертає те, що вивантажили. */
  private object FakeWeb : Web {
    val files = java.util.concurrent.ConcurrentHashMap<String, ByteArray>()
    val downloads = CopyOnWriteArrayList<String>()
    /** Скільки наступних передавань обірвати. */
    @Volatile var broken = 0
    override fun put(slot: Slot, file: File, mime: String, progress: (Long, Long) -> Unit) {
      if (broken > 0) { broken--; throw java.io.IOException("reset") }
      progress(0, file.length()); files[slot.getUrl] = file.readBytes()
    }
    override fun size(url: String) = files[url]?.size?.toLong() ?: 0L
    override fun get(url: String, file: File, progress: (Long, Long) -> Unit) {
      downloads.add(url)
      progress(0, 0); file.writeBytes(files[url] ?: throw HttpException(404))
    }
  }

  // Перше відкриття SQLite в Robolectric на холодному диску триває понад 5 с
  private val WAIT_SECONDS = 30L

  private object PlainVault : PasswordVault {
    override fun encrypt(password: String) = password.toByteArray()
    override fun decrypt(data: ByteArray) = String(data)
  }

  private lateinit var directory: File
  private lateinit var session: Session
  private val updates = CopyOnWriteArrayList<TdApi.Object>()
  private val transports = CopyOnWriteArrayList<FakeTransport>()
  private val transport get() = transports.last()

  @Before fun setUp() {
    directory = File.createTempFile("jabberx", "").apply { delete(); mkdirs() }
    Core.vault = PlainVault
    Pep.devices.clear(); Pep.bundles.clear(); Pep.pqDevices.clear(); Pep.pqBundles.clear(); Pep.silent.clear(); Pep.closed.clear()
    FakeWeb.files.clear(); FakeWeb.downloads.clear(); FakeWeb.broken = 0
    Core.webFactory = Web.Factory { _, _ -> FakeWeb }
    Core.transportFactory = Transport.Factory { c, l -> FakeTransport(c, l).also(transports::add) }
    open()
  }

  @After fun tearDown() {
    request(TdApi.Close())
    directory.deleteRecursively()
  }

  /** Чи погоджується людина з кожним новим ключем. */
  @Volatile private var trustsNewKeys = true

  /** Змушує базу відмовляти в додаванні рядків, як повний диск. */
  private fun breakTable(name: String, isBroken: Boolean) =
    android.database.sqlite.SQLiteDatabase.openDatabase(File(directory, "jabberx.db").path, null, android.database.sqlite.SQLiteDatabase.OPEN_READWRITE).use {
      it.execSQL(if (isBroken) "CREATE TRIGGER broken BEFORE INSERT ON $name BEGIN SELECT RAISE(ABORT, 'broken'); END" else "DROP TRIGGER broken")
    }

  /** [before]: запити, що приходять раніше за параметри. */
  /** Кімната, яка ще не відповіла на вхід. */
  private var heldRoom = ""

  private fun open(vararg before: TdApi.Function<*>) {
    updates.clear()
    session = Session { u ->
      updates.add(u)
      if (trustsNewKeys && u is UpdateNewKeys) CoreThread.post { u.keys.forEach { k -> session.handle(SetKeyTrust(k.jid, k.device, k.mode, KeyTrust.TRUSTED)) {} } }
    }
    CoreThread.post(session::start)
    before.forEach(::request)
    request(TdApi.SetTdlibParameters().apply { databaseDirectory = directory.path })
    settle()
  }

  /** Чекає, поки ядро обробить усе надіслане, разом із породженими завданнями. */
  private fun settle() = repeat(30) {
    val done = CountDownLatch(1)
    CoreThread.post { done.countDown() }
    assertTrue(done.await(WAIT_SECONDS, TimeUnit.SECONDS))
  }

  private fun request(q: TdApi.Function<*>): TdApi.Object {
    var result: TdApi.Object? = null
    val done = CountDownLatch(1)
    CoreThread.post { session.handle(q) { result = it; done.countDown() } }
    assertTrue("Немає відповіді на ${q.javaClass.simpleName}", done.await(WAIT_SECONDS, TimeUnit.SECONDS))
    settle()
    return result!!
  }

  /** Передавання файлів ідуть у власних потоках. */
  private fun eventually(what: String, check: () -> Boolean) {
    val end = System.currentTimeMillis() + WAIT_SECONDS * 1000
    while (!check()) { assertTrue("Не дочекалися: $what", System.currentTimeMillis() < end); Thread.sleep(20); settle() }
  }

  private inline fun <reified T> seen() = updates.filterIsInstance<T>()
  /** Без шифрування: більшість перевірок стосується не його, а ключів у співрозмовників там немає. */
  @Volatile private var isProtected = true
  @Volatile private var serverPassword = "secret"
  private fun signIn(password: String = "secret", certificate: String = "good") =
    signInEncrypted(password, certificate).also { request(SetEncryptByDefault(false)) }
  private fun signInEncrypted(password: String = "secret", certificate: String = "good") =
    request(SignIn("Alice@Example.org", password, "", 0, certificate))

  private fun receive(from: String, id: String, text: String, time: Long = System.currentTimeMillis()) {
    transport.listener.onMessage(ChatMessage(from, false, id, "", text, time, delayed = time < System.currentTimeMillis() - 1000))
    settle()
  }

  private fun history(chatId: Long, from: Long = 0, offset: Int = 0, limit: Int = 50) =
    (request(TdApi.GetChatHistory(chatId, from, offset, limit, false)) as TdApi.Messages).messages.mapNotNull { (it.content as? TdApi.MessageText)?.text?.text }

  private fun send(chatId: Long, text: String) =
    request(TdApi.SendMessage().apply { this.chatId = chatId; inputMessageContent = TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true) }) as TdApi.Message

  /** Додає станзу в архів сервера; [live]: також доставляє її під'єднаному клієнтові. */
  private fun archived(peer: String, text: String, outgoing: Boolean = false, id: String = "s$text", time: Long = clock(), live: Boolean = false, delivered: String = "", displayed: String = "") {
    val number = (archive.size + 1).toString()
    val m = ChatMessage(peer, outgoing, id, number, text, time, true, !outgoing && text.isNotEmpty(), text.isNotEmpty(), delivered, displayed)
    archive.add(m)
    if (live) { transport.listener.onMessage(ChatMessage(peer, outgoing, id, number, text, time, false, m.wantsReceipt, m.markable, delivered, displayed)); settle() }
  }

  private var tick = 0L
  private fun clock() = System.currentTimeMillis() - 10_000_000 + 1000 * tick++

  private fun reconnect() {
    transport.listener.onOffline(null); settle()
    transport.listener.onOnline(false); settle()
  }
  private fun chat(jid: String) = (request(OpenJid(jid, "", false)) as TdApi.Chat)
  private fun roster(vararg jids: String) { transport.listener.onRoster(jids.map { RosterItem(it, "", true) }); settle() }

  // Шифрування

  private val ME = "alice@example.org"

  /** Пристрій співрозмовника з власною базою та опублікованими ключами. */
  private inner class Device(val jid: String, name: String = jid) {
    val store = Store(File(directory, "peer-$name.db"))
    val keys = OmemoKeys(store)
    fun publish(alone: Boolean = false) = apply {
      keys.refill()
      Pep.bundles[jid to keys.device] = keys.bundle()
      Pep.devices[jid] = (if (alone) emptyList() else Pep.devices[jid].orEmpty()) + keys.device
    }
    fun read(o: Outgoing, from: String = ME) = keys.open(from, o.sealed!!).let { (it as? Opened.Text)?.text ?: it.javaClass.simpleName }
    /** Шифрує для всіх пристроїв alice; [text] null: службове. */
    fun seal(text: String?): Sealed {
      val to = Pep.devices[ME].orEmpty().map { ME to it }
      to.filter { !keys.hasSession(it.first, it.second) }.forEach { keys.start(it.first, it.second, Pep.bundles[it]!!) }
      return keys.seal(text?.toByteArray(), to)
    }
    fun send(text: String?, id: String = "e${tick++}", number: String = "", replaces: String = "", peer: String = jid, sealed: Sealed = seal(text), millis: Long = System.currentTimeMillis(), outgoing: Boolean = false) =
      ChatMessage(peer, outgoing, id, number, "", millis, isRoom = "@rooms." in peer, nick = if ("@rooms." in peer) jid.substringBefore('@') else "",
        author = if ("@rooms." in peer) jid else "", replaces = replaces, sealed = sealed)
  }

  /** Те саме з PQ-OMEMO2: увесь вміст лежить у конверті. */
  private inner class PqDevice(val jid: String, name: String = jid) {
    init { assertTrue(PqNative.isAvailable) }
    val store = Store(File(directory, "pq-$name.db"))
    val keys = PqKeys(store, jid)
    fun publish() = apply {
      keys.refill()
      Pep.pqBundles[jid to keys.device] = keys.bundle()
      Pep.pqDevices[jid] = Pep.pqDevices[jid].orEmpty() + keys.device
    }
    fun open(o: Outgoing, from: String = ME, address: String = o.to) = keys.open(from, address, o.sealed!!, System.currentTimeMillis())
    fun read(o: Outgoing, address: String = o.to) = open(o, address = address).let { (it as? Opened.Text)?.message?.body ?: it.javaClass.simpleName }
    fun send(o: Outgoing?, id: String = "p${tick++}", number: String = "", peer: String = jid, outgoing: Boolean = false, markable: Boolean = o?.isMark == false, millis: Long = System.currentTimeMillis()): ChatMessage {
      val isRoom = "@rooms." in peer
      val to = Pep.pqDevices[ME].orEmpty().map { ME to it }
      to.filter { !keys.hasSession(it.first, it.second) }.forEach { keys.start(it.first, it.second, Pep.pqBundles[it]!!) }
      return ChatMessage(peer, outgoing, id, number, "", millis, wantsReceipt = markable && number.isEmpty(), markable = markable, isRoom = isRoom,
        nick = if (isRoom) jid.substringBefore('@') else "", author = if (isRoom) jid else "", sealed = keys.seal(o, if (isRoom || outgoing) peer else ME, to))
    }
    fun say(text: String, id: String = "p${tick++}", number: String = "", replaces: String = "", peer: String = jid) =
      send(Outgoing(ME, id, "@rooms." in peer, text, replaces = replaces), id, number, peer)
  }
  private fun usePq(chatId: Long) = request(SetChatEncryption(chatId, ChatEncryption.POST_QUANTUM))
  private fun lastOf(o: Outgoing?) = o!!.sealed!!.scheme

  @Test fun lostProtectionNeedsConsent() {
    // Про посередника йдеться лише після другої відмови з тим самим паролем
    assertEquals(401, (signInEncrypted("bound") as TdApi.Error).code); assertEquals(SignIn.ERROR_BINDING, (signInEncrypted("bound") as TdApi.Error).code)
    signIn(); transport.listener.onGuard(Guard(true, Guard.Rule.REQUIRED), "SCRAM-SHA-256-PLUS"); settle()
    val s = request(GetXmppSettings()) as XmppSettings; assertEquals("SCRAM-SHA-256-PLUS", s.signInMethod); assertTrue(s.isSignInProtected); assertFalse(s.isProtectionLost)
    request(TdApi.Close()); isProtected = false; open()
    assertEquals(Guard(true, Guard.Rule.REQUIRED), transport.credentials.guard)
    assertTrue((request(GetXmppSettings()) as XmppSettings).isProtectionLost); assertTrue(seen<TdApi.UpdateServiceNotification>().isNotEmpty())
    request(AllowUnprotectedSignIn()); assertFalse((request(GetXmppSettings()) as XmppSettings).isProtectionLost)
  }

  @Test fun passwordSurvivesLostAnswer() {
    fun change(from: String, to: String) = request(ChangePassword(from, to))
    fun isOnline() = seen<TdApi.UpdateConnectionState>().last().state is TdApi.ConnectionStateReady
    fun restart(): Boolean { request(TdApi.Close()); open(); settle(); return isOnline() }
    signIn(); assertTrue(change("wrong", "new-password") is TdApi.Error); assertTrue(change("secret", "refused!") is TdApi.Error); assertTrue(restart())
    assertTrue(change("secret", "new-password") is TdApi.Ok); assertTrue(restart()); assertTrue(change("secret", "other") is TdApi.Error)
    // Відповідь загубилася: пароль на сервері або новий, або старий
    assertTrue(change("new-password", "lost-new") is TdApi.Error); assertTrue(restart()); assertTrue(change("lost-new", "lost-old") is TdApi.Error); assertTrue(restart())
    assertTrue(change("lost-new", "secret") is TdApi.Ok)
    // Змінили з іншого пристрою: жоден не підходить
    serverPassword = "elsewhere"; assertFalse(restart()); assertTrue(seen<TdApi.UpdateServiceNotification>().isNotEmpty())
  }

  @Test fun oldQuotesBecomeReplies() {
    signIn(); roster(BOB); val c = chat(BOB)
    fun top() = rows(c.id).first()
    fun target(m: TdApi.Message) = (m.replyTo as? TdApi.MessageReplyToMessage)?.messageId
    fun text(m: TdApi.Message) = (m.content as TdApi.MessageText).text.text
    receive(BOB, "1", "Котра година?\nСкажіть"); receive(BOB, "2", "> Котра година?\n> Скажіть\nПівдень")
    assertEquals("Південь", text(top())); assertEquals(rows(c.id).last().id, target(top()))
    // Відповідь на відповідь, виправлення з тією самою цитатою і та сама станза вдруге
    val second = top().id; receive(BOB, "3", "> > Котра година?\n> Південь\nДякую"); assertEquals("Дякую", text(top())); assertEquals(second, target(top()))
    act(action(body = "> Південь\nЩиро дякую", replaces = "3", id = "4")); assertEquals("Щиро дякую", text(top()))
    receive(BOB, "2", "> Котра година?\n> Скажіть\nПівдень"); assertEquals(3, rows(c.id).size)
    // Сама лише цитата, невідомий текст і просто знак «більше» лишаються, як є
    for (t in listOf("> Дякую", "> Такого не було\nні", "a > b")) { receive(BOB, "x$t", t); assertNull(top().replyTo) }
  }

  @Test fun quotesInHistoryFindTheirMessages() {
    val n = 120
    for (i in 1..n) archived(BOB, if (i % 2 == 0) "> питання ${i - 1}\nвідповідь $i" else "питання $i", outgoing = i % 2 == 0)
    signIn(); roster(BOB); val c = chat(BOB); var from = 0L
    repeat(12) { val page = request(TdApi.GetChatHistory(c.id, from, 0, 20, false)) as TdApi.Messages; from = page.messages.lastOrNull()?.id ?: from }
    request(TdApi.Close()); open()
    val all = ArrayList<TdApi.Message>(); from = 0
    while (true) { val page = (request(TdApi.GetChatHistory(c.id, from, 0, 50, false)) as TdApi.Messages).messages; if (page.isEmpty()) break; all += page; from = page.last().id }
    assertEquals(n, all.size); val byId = all.associateBy { it.id }; fun text(m: TdApi.Message) = (m.content as TdApi.MessageText).text.text
    for (m in all.filter { it.isOutgoing }) assertEquals(text(m).replace("відповідь ", "").toInt() - 1, text(byId[(m.replyTo as TdApi.MessageReplyToMessage).messageId]!!).replace("питання ", "").toInt())
  }

  @Test fun noteStaysWithPerson() {
    signIn(); roster(BOB); val c = chat(BOB); fun note() = (request(TdApi.GetUserFullInfo(c.id)) as TdApi.UserFullInfo).note?.text
    request(TdApi.SetUserNote(c.id, TdApi.FormattedText(" сусід ", emptyArray()))); assertEquals("сусід", note()); assertEquals("сусід", seen<TdApi.UpdateUserFullInfo>().last().userFullInfo.note!!.text)
    request(TdApi.Close()); open(); assertEquals("сусід", note())
    request(TdApi.SetUserNote(c.id, TdApi.FormattedText("", emptyArray()))); assertNull(note())
  }

  @Test fun deletedAndEditedCanBeKept() {
    signIn(); roster(BOB); val c = chat(BOB); fun kept(message: Long = 0) = (request(GetKeptMessages(c.id, message)) as KeptMessages).messages.map { it.text to it.isDeleted }
    receive(BOB, "1", "до ввімкнення"); act(action(retracts = "1", id = "r1")); assertEquals(0, kept().size)
    request(SetKeepMessages(true)); receive(BOB, "2", "перша"); val id = rows(c.id).first().id
    act(action(body = "друга", replaces = "2", id = "e1")); act(action(body = "третя", replaces = "2", id = "e2"))
    assertEquals(listOf("друга" to false, "перша" to false), kept(id))
    act(action(retracts = "2", id = "r2")); assertEquals(listOf("третя" to true, "друга" to false, "перша" to false), kept())
    assertTrue(rows(c.id).isEmpty())
    // Те, що людина видалила сама, зникає назавжди
    receive(BOB, "3", "моє рішення"); request(TdApi.DeleteMessages(c.id, longArrayOf(rows(c.id).first().id), false)); assertEquals(3, kept().size)
    request(ForgetKeptMessages((request(GetKeptMessages(0, 0)) as KeptMessages).messages[0].id)); assertEquals(2, kept().size)
    request(SetKeepMessages(false)); assertEquals(0, kept().size)
  }

  @Test fun copiesFollowSchedule() {
    signIn(); fun schedule() = request(GetBackupSchedule()) as BackupSchedule
    val file = File(directory, "scheduled.ceb")
    assertEquals(0, schedule().days); assertTrue(request(SaveScheduledBackup(file.path)) is TdApi.Error)
    assertTrue(request(SetBackupSchedule(7, "content://folder", "")) is TdApi.Error); assertEquals(0, schedule().days)
    request(SetBackupSchedule(7, "content://folder", "довгий пароль"))
    request(TdApi.Close()); open(); assertEquals("content://folder", schedule().folder)
    assertTrue(request(SaveScheduledBackup(file.path)) is BackupResult); Backup.open(file, "довгий пароль", ME)
    request(SetBackupResult("", arrayOf("a"))); assertTrue(schedule().savedDate > 0)
    // Невдача не забуває про попередні копії, а інша тека забуває
    request(SetBackupResult("немає теки", arrayOf("a"))); schedule().let { assertEquals("немає теки", it.error); assertTrue(it.savedDate > 0); assertEquals(1, it.copies.size) }
    request(SetBackupSchedule(1, "", "")); schedule().let { assertEquals(1, it.days); assertEquals("", it.error); assertEquals(1, it.copies.size) }
    request(SetBackupSchedule(1, "content://other", "")); assertEquals(0, schedule().copies.size)
    request(SetBackupSchedule(0, "", "")); assertTrue(request(SaveScheduledBackup(file.path)) is TdApi.Error)
  }

  @Test fun uploadLimitIsKept() {
    signIn(); transport.listener.onUploadLimit(1000); settle()
    fun last() = (updates.filterIsInstance<TdApi.UpdateOption>().last { it.name == "upload_size_max" }.value as TdApi.OptionValueInteger).value
    assertEquals(1000L - SealedFile.TAG, last())
    request(TdApi.Close()); updates.clear(); open(); assertEquals(1000L - SealedFile.TAG, last())
    transport.listener.onUploadLimit(0); settle(); assertEquals(0L, last())
  }

  @Test fun blockedListLivesOnServer() {
    signIn(); roster(BOB); val c = chat(BOB); val sender = TdApi.MessageSenderUser(c.id)
    fun isBlocked(id: Long = c.id) = (request(TdApi.GetChat(id)) as TdApi.Chat).blockList is TdApi.BlockListMain
    fun list() = (request(TdApi.GetBlockedMessageSenders(TdApi.BlockListMain(), 0, 20)) as TdApi.MessageSenders).senders.map { ((request(TdApi.GetUserFullInfo((it as TdApi.MessageSenderUser).userId)) as TdApi.UserFullInfo).bio!!.text) }
    assertFalse(isBlocked()); assertEquals(emptyList<String>(), list())
    assertTrue(request(TdApi.SetMessageSenderBlockList(sender, TdApi.BlockListMain())) is TdApi.Ok)
    assertTrue(isBlocked()); assertEquals(listOf(BOB), list()); assertTrue(seen<TdApi.UpdateChatBlockList>().last().blockList is TdApi.BlockListMain)
    // Інший пристрій зняв блокування й заблокував цілий сервер
    transport.listener.onBlocked(setOf("spam.example")); settle()
    assertFalse(isBlocked()); assertNull(seen<TdApi.UpdateChatBlockList>().last().blockList); assertEquals(listOf("spam.example"), list())
    val spammer = chat("anyone@spam.example"); assertTrue(isBlocked(spammer.id))
    assertTrue(request(TdApi.SetMessageSenderBlockList(TdApi.MessageSenderUser(spammer.id), null)) is TdApi.Error)
    val refused = chat("refused@example.org"); assertTrue(request(TdApi.SetMessageSenderBlockList(TdApi.MessageSenderUser(refused.id), TdApi.BlockListMain())) is TdApi.Error); assertFalse(isBlocked(refused.id))
    // Без зв'язку список лишається відомим
    request(TdApi.Close()); open(); assertTrue(isBlocked(spammer.id))
  }

  @Test fun postQuantumChatHidesEverything() {
    val bob = PqDevice(BOB).publish(); Device(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB); usePq(c.id)
    assertEquals(100, Pep.pqBundles[ME to Pep.pqDevices[ME]!!.single()]!!.preKeys.size)
    val m = send(c.id, "привіт")
    val o = transport.sealed.single()
    assertEquals(Scheme.PQ, lastOf(o)); assertNotNull(o.sealed!!.pq!!.auth); assertEquals("привіт", bob.read(o)); assertTrue(isEncrypted(c.id))
    transport.listener.onAccepted(o.stanzaId); settle()
    // Відповідь, реакція й позначки їдуть усередині конверта
    act(bob.say("і тобі", id = "b1"))
    assertEquals(listOf("і тобі", "привіт"), history(c.id)); assertTrue(rows(c.id).first().isEncrypted)
    val receipt = transport.sealed.map { bob.open(it) }.filterIsInstance<Opened.Text>().single { it.message!!.extensions.any { e -> e.elementName == "received" } }
    assertNull(receipt.message!!.body); assertTrue(transport.delivered.isEmpty())
    act(bob.send(Outgoing(ME, "b2", false, reactsTo = o.stanzaId, reactions = listOf("👍"))))
    assertEquals(listOf(Triple("👍", 1, false)), reactionsOf(rows(c.id).last()))
    act(bob.send(Outgoing(ME, "b3", false, displayedId = o.stanzaId)))
    assertEquals(m.date, rows(c.id).last().date); assertEquals(rows(c.id).last().id, (request(TdApi.GetChat(c.id)) as TdApi.Chat).lastReadOutboxMessageId)
    // Наші реакція, прочитання і видалення теж
    val mine = rows(c.id).first(); transport.sealed.clear()
    request(TdApi.AddMessageReaction(c.id, mine.id, TdApi.ReactionTypeEmoji("🔥"), false, false))
    val reaction = transport.actions.single(); assertEquals(Scheme.PQ, lastOf(reaction))
    assertTrue((bob.open(reaction) as Opened.Text).message!!.extensions.any { it.elementName == "reactions" })
    request(TdApi.OpenChat(c.id)); request(TdApi.ViewMessages(c.id, longArrayOf(mine.id), null, true))
    assertTrue(transport.displayed.isEmpty()); assertTrue(transport.sealed.map { bob.open(it) }.filterIsInstance<Opened.Text>().any { it.message!!.extensions.any { e -> e.elementName == "displayed" } })
    request(TdApi.DeleteMessages(c.id, longArrayOf(rows(c.id).last().id), true))
    assertEquals(Scheme.PQ, lastOf(transport.actions.last()))
    assertTrue((bob.open(transport.actions.last()) as Opened.Text).message!!.extensions.any { it.elementName == "retract" })
  }

  @Test fun editsAreConfirmed() {
    signIn(); roster(BOB); val c = chat(BOB)
    act(action(body = "привіт", id = "a")); act(action(body = "вітаю", replaces = "a", id = "b").copy(wantsReceipt = true))
    assertEquals("вітаю", history(c.id).single()); assertEquals(listOf("b"), transport.delivered)
    act(action(body = "добридень", replaces = "a", id = "c").copy(wantsReceipt = true, outgoing = true)); assertEquals(listOf("b"), transport.delivered)
  }

  @Test fun postQuantumMessagesAreChangedOnlyByTheirKey() {
    val bob = PqDevice(BOB).publish(); val other = PqDevice(BOB, "bob2").publish(); signInEncrypted(); roster(BOB); val c = chat(BOB); usePq(c.id)
    act(bob.say("перше", id = "a"))
    // Сервер або інший пристрій не змінить, не прибере й не позначить
    act(action(retracts = "a")); act(action(reactsTo = "a", reactions = listOf("👎"))); act(other.send(Outgoing(ME, "x", false, retracts = "a")))
    assertEquals(listOf("перше"), history(c.id)); assertTrue(reactionsOf(rows(c.id).single()).isEmpty())
    act(action(body = "підміна", replaces = "a")); act(other.say("теж підміна", replaces = "a"))
    assertEquals(listOf("теж підміна", "підміна", "перше"), history(c.id)); assertFalse(rows(c.id)[1].isEncrypted)
    act(bob.say("виправлене", replaces = "a")); assertEquals("виправлене", history(c.id).last())
    send(c.id, "моє"); val o = transport.sealed.last { !it.sealed!!.isService && !it.isMark }; transport.listener.onAccepted(o.stanzaId); settle()
    transport.listener.onMessage(ChatMessage(BOB, false, "m", "", "", System.currentTimeMillis(), displayedId = o.stanzaId)); settle()
    assertEquals(0, (request(TdApi.GetChat(c.id)) as TdApi.Chat).lastReadOutboxMessageId)
    // Виправлення з архіву приходить раніше за саме повідомлення
    act(bob.send(Outgoing(ME, "r", false, retracts = "a"))); assertEquals(listOf("моє", "теж підміна", "підміна"), history(c.id))
  }

  @Test fun postQuantumNeverFallsBack() {
    Device(BOB).publish(); signInEncrypted(); val c = chat(BOB); usePq(c.id)
    send(c.id, "секрет"); assertTrue(lastError(), "post-quantum" in lastError()); assertEquals(0, transport.sent.size)
    // Звичайне шифрування лишається, доки людина не вибере іншого, а відповідь захищеним автоматично вмикає лише новий чат
    val dave = PqDevice("dave@example.org").publish(); act(dave.say("квант")); val d = chat("dave@example.org")
    assertEquals(ChatEncryption.POST_QUANTUM, encryption(d.id).mode); assertEquals("квант", history(d.id).single())
    send(d.id, "відповідь"); assertEquals("відповідь", dave.read(transport.sealed.last()))
    Pep.pqDevices.remove("dave@example.org"); reconnect(); val before = transport.sent.size
    send(d.id, "ще"); assertEquals(before, transport.sent.size)
    request(SetChatEncryption(d.id, ChatEncryption.OFF)); send(d.id, "відкрито"); assertEquals("відкрито", transport.sent.last().third)
  }

  @Test fun postQuantumKeysWaitForConsent() {
    trustsNewKeys = false
    val bob = PqDevice(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB); usePq(c.id)
    send(c.id, "зачекай"); assertEquals(0, transport.sent.size)
    val key = seen<UpdateNewKeys>().last().keys.single()
    assertEquals(ChatEncryption.POST_QUANTUM, key.mode); assertEquals(bob.keys.ownFingerprint, key.fingerprint); assertEquals(128, key.fingerprint.length)
    request(SetKeyTrust(BOB, key.device, ChatEncryption.POST_QUANTUM, KeyTrust.TRUSTED)); assertEquals("зачекай", bob.read(transport.sealed.last()))
    // Підмінений постквантовий ключ при тому самому звичайному не приймається
    val e = encryption(c.id); assertEquals(ChatEncryption.POST_QUANTUM, e.mode); assertEquals(listOf(false, true), e.keys.map { it.isOwn }); assertTrue(e.hasPostQuantum)
    assertEquals(2, encryption(0).keys.size)
  }

  @Test fun postQuantumRoomAndFiles() {
    val bob = PqDevice(BOB).publish(); signInEncrypted(); roster(BOB)
    val room = chat("private@rooms.example.org")
    usePq(room.id); send(room.id, "усім")
    val o = transport.sealed.last(); assertEquals("усім", bob.read(o, "private@rooms.example.org"))
    // Те саме, видане за особисте, не відкривається
    assertEquals("Unreadable", PqDevice(BOB, "copy").publish().let { copy -> reconnect(); send(room.id, "ще"); copy.read(transport.sealed.last(), BOB) })
    act(bob.say("з кімнати", id = "q", number = "9", peer = "private@rooms.example.org")); assertEquals("з кімнати", history(room.id).first())
    // Назва й вид файлу відомі лише отримувачеві
    val c = chat(BOB); usePq(c.id); sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("звіт.txt").path))); eventually("файл") { transport.sealed.lastOrNull()?.attachment != null }
    val message = (bob.open(transport.sealed.last()) as Opened.Text).message!!
    val a = Attachments.read(message, message.body, true)!!
    assertEquals("звіт.txt", a.name); assertFalse('.' in Media.nameOf(a.url.substringBefore('#')))
    act(bob.send(Outgoing(ME, "f", false, a.url, a)))
    assertEquals("звіт.txt", (rows(c.id).first().content as TdApi.MessageDocument).document.fileName)
  }

  private fun encryption(chatId: Long) = request(GetChatEncryption(chatId)) as ChatEncryption
  private fun isEncrypted(chatId: Long) = seen<UpdateChatEncryption>().lastOrNull { it.chatId == chatId }?.isEncrypted == true
  private fun lastError() = seen<TdApi.UpdateMessageSendFailed>().last().error.message

  @Test fun pushReplacesOwnConnectionOnlyWhenServerAgrees() {
    val states = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
    val field = Core::class.java.getDeclaredField("listener").apply { isAccessible = true }
    CoreThread.post { field.set(Core, Core.AccountsListener { a, b -> states.add(a to b) }) }
    try {
      signInEncrypted(); assertEquals(true to false, states.last()); assertTrue(transport.pushes.isEmpty())
      Core.setPush("one"); settle(); assertEquals(true to true, states.last()); assertTrue(Core.isPushReady)
      // Нова адреса витісняє стару; відмова шлюзу повертає власне з'єднання
      Core.setPush("bad"); settle()
      assertEquals(listOf("+one", "-one@push.example.org", "+bad"), transport.pushes.toList())
      assertEquals(true to false, states.last()); assertEquals("no gateway", Core.pushProblem)
      Core.setPush("two"); settle(); assertEquals(true to true, states.last()); assertEquals("", Core.pushProblem)
      // Нова сесія підтверджує підписку, відновлена ні
      transport.pushes.clear(); transport.listener.onOnline(true); settle(); assertTrue(transport.pushes.isEmpty())
      reconnect(); assertEquals(listOf("+two"), transport.pushes.toList())
      Core.setPush(""); settle(); assertEquals("-two@push.example.org", transport.pushes.last()); assertEquals(true to false, states.last())
    } finally {
      Core.setPush(""); CoreThread.post { field.set(Core, null) }; settle()
    }
  }

  @Test fun conversationIsEncryptedBothWays() {
    val bob = Device(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB)
    assertEquals(1, Pep.devices[ME]!!.size); assertEquals(100, Pep.bundles[ME to Pep.devices[ME]!!.single()]!!.preKeys.size)
    // Замок видно ще до першого повідомлення
    assertTrue(isEncrypted(c.id))
    val m = send(c.id, "привіт")
    val o = transport.sealed.single()
    assertEquals(m.id, rows(c.id).single().id)
    assertEquals("привіт", bob.read(o)); assertTrue(o.sealed!!.keys.single().isPreKey); assertTrue(isEncrypted(c.id))
    act(bob.send("і тобі"))
    assertEquals(listOf("і тобі", "привіт"), history(c.id))
    send(c.id, "далі")
    assertFalse(transport.sealed.last().sealed!!.keys.single().isPreKey)
    assertEquals("далі", bob.read(transport.sealed.last()))
    assertEquals("Duplicate", bob.read(transport.sealed.last()))
    // Виправлення теж не розкривають тексту
    transport.listener.onAccepted(transport.sent.last().second); settle()
    request(TdApi.EditMessageText(c.id, rows(c.id).first().id, null, textInput("інакше")))
    assertEquals("інакше", bob.read(transport.actions.single()))
    act(bob.send("і вам", replaces = "e0"))
  }

  @Test fun nothingIsSentPlainUntilThePersonAgrees() {
    signInEncrypted(); val c = chat("carol@example.org")
    assertEquals(ChatEncryption.OMEMO, encryption(c.id).mode)
    send(c.id, "раз"); send(c.id, "два"); assertEquals(0, transport.sent.size); assertTrue(lastError(), "can’t read encrypted" in lastError())
    assertEquals(2, seen<UpdateCannotEncrypt>().count { it.chatId == c.id })
    // Ключі з'явилися, хоча сервер про це не сповістив
    val carol = Device("carol@example.org").publish(); send(c.id, "три"); assertEquals("три", carol.read(transport.sealed.single()))
    // Інша людина ключів так і не має: згода надсилає затримане по одному разу
    val d = chat("dave@example.org"); send(d.id, "а"); send(d.id, "б"); assertEquals(1, transport.sent.size)
    assertEquals(2, (request(SendUnencrypted(d.id)) as TdApi.Messages).messages.size); assertEquals(listOf("а", "б"), transport.sent.drop(1).map { it.third }); assertEquals(listOf("б", "а"), history(d.id))
    assertEquals(ChatEncryption.OFF, encryption(d.id).mode); assertFalse(isEncrypted(d.id))
    request(SendUnencrypted(d.id)); assertEquals(3, transport.sent.size)
  }

  @Test fun modeDoesNotDependOnConnectionOrKeys() {
    trustsNewKeys = false
    Device(BOB).publish(); signInEncrypted(); val c = chat(BOB); val d = chat("dave@example.org")
    encryption(c.id).let { assertEquals(ChatEncryption.OMEMO, it.mode); assertTrue(it.problem, "confirmation" in it.problem); assertEquals(KeyTrust.UNDECIDED, it.keys.first().trust) }
    transport.listener.onOffline(null); settle()
    for (id in listOf(c.id, d.id)) encryption(id).let { assertEquals(ChatEncryption.OMEMO, it.mode); assertTrue(it.problem.isNotEmpty()) }
    // Чат із собою шифрувати немає для кого
    transport.listener.onOnline(false); settle(); assertEquals(ChatEncryption.OFF, encryption(chat(ME).id).mode)
    request(SetEncryptByDefault(false)); assertEquals(ChatEncryption.OFF, encryption(d.id).mode); assertFalse(isEncrypted(d.id))
    request(SetEncryptByDefault(true)); assertTrue(isEncrypted(d.id))
  }

  @Test fun openingChatAsksAboutKeysAtOnce() {
    trustsNewKeys = false
    val bob = Device(BOB).publish(); signInEncrypted(); val c = chat(BOB)
    fun questions() = seen<UpdateNewKeys>()
    assertTrue(questions().isEmpty())
    request(TdApi.OpenChat(c.id)); val q = questions().single(); assertFalse(q.isSending); assertEquals(bob.keys.device, q.keys.single().device)
    // Відкладене не повторюється щоразу, але надіслати без відповіді не можна
    request(TdApi.CloseChat(c.id)); request(TdApi.OpenChat(c.id)); assertEquals(1, questions().size)
    send(c.id, "раз"); assertEquals(0, transport.sent.size); assertEquals(2, questions().size)
    request(SetKeyTrust(BOB, bob.keys.device, ChatEncryption.OMEMO, KeyTrust.TRUSTED)); assertEquals("раз", bob.read(transport.sealed.single()))
    // Новий пристрій під час розмови
    val new = Device(BOB, "новий").publish(); transport.listener.onDevices(Scheme.OMEMO, BOB, Pep.devices[BOB]!!); settle()
    assertEquals(3, questions().size); assertEquals(new.keys.device, questions().last().keys.single().device)
    // Відкрите без зв'язку питає, щойно зв'язок з'явиться
    val dave = Device("dave@example.org").publish(); val d = chat("dave@example.org")
    transport.listener.onOffline(null); settle(); request(TdApi.OpenChat(d.id)); assertEquals(3, questions().size)
    transport.listener.onOnline(false); settle(); assertEquals(dave.keys.device, questions().last().keys.single().device)
  }

  @Test fun refusedDeviceListIsNotAnEmptyOne() {
    val bob = Device(BOB).publish(); signInEncrypted(); val c = chat(BOB); send(c.id, "раз")
    Pep.closed += BOB; reconnect(); send(c.id, "два"); assertEquals("два", bob.read(transport.sealed.last()))
    Pep.closed += "dave@example.org"; val d = chat("dave@example.org"); send(d.id, "обережно")
    assertEquals(2, transport.sent.size); assertTrue(lastError(), "does not let you see" in lastError())
    val dave = Device("dave@example.org").publish(); Pep.closed.clear(); send(d.id, "тепер"); assertEquals("тепер", dave.read(transport.sealed.last()))
  }

  @Test fun plainWhenTurnedOff() {
    signInEncrypted()
    val bob = Device(BOB).publish(); val b = chat(BOB)
    request(SetChatEncryption(b.id, ChatEncryption.OFF)); send(b.id, "теж"); assertEquals(0, transport.sealed.size)
    // Вимкнене людиною не вмикається саме, навіть якщо їй пишуть зашифровано
    act(bob.send("шифр")); send(b.id, "досі відкрито"); assertEquals(0, transport.sealed.size)
    assertEquals(listOf("досі відкрито", "шифр", "теж"), history(b.id))
    request(SetEncryptByDefault(false)); Device("dave@example.org").publish()
    send(chat("dave@example.org").id, "за замовчуванням вимкнено"); assertEquals(0, transport.sealed.size)
    assertFalse((request(GetXmppSettings()) as XmppSettings).encryptByDefault)
    request(SetChatEncryption(chat("dave@example.org").id, ChatEncryption.OMEMO)); send(chat("dave@example.org").id, "увімкнено тут"); assertEquals(1, transport.sealed.size)
  }

  @Test fun encryptedChatNeverFallsBackToPlain() {
    Device(BOB).publish(); signInEncrypted(); val c = chat(BOB); send(c.id, "перше"); assertEquals(1, transport.sent.size)
    Pep.devices.remove(BOB); reconnect(); transport.listener.onAccepted(transport.sent.first().second); settle()
    val before = transport.sent.size
    send(c.id, "друге")
    assertEquals(before, transport.sent.size); assertTrue(lastError(), "can’t read encrypted" in lastError())
    assertTrue(rows(c.id).first().sendingState is TdApi.MessageSendingStateFailed)
    request(SetChatEncryption(c.id, ChatEncryption.OFF)); send(c.id, "третє"); assertEquals("третє", transport.sent.last().third)
  }

  @Test fun silentServerIsNotTakenForLackOfKeys() {
    Pep.silent += BOB; signInEncrypted(); val c = chat(BOB)
    send(c.id, "обережно")
    assertEquals(0, transport.sent.size); assertTrue(lastError(), "does not respond" in lastError())
    // Ключі, відомі раніше, придатні й без відповіді
    Pep.silent.clear(); val bob = Device(BOB).publish(); send(c.id, "є ключі"); reconnect(); Pep.silent += BOB; reconnect()
    send(c.id, "без відповіді"); assertEquals("без відповіді", bob.read(transport.sealed.last()))
  }

  @Test fun orderIsKeptWhileKeysAreLoading() {
    signInEncrypted(); val c = chat(BOB); val bob = Device(BOB).publish()
    transport.listener.onOffline(null); settle()
    send(c.id, "1"); send(c.id, "2"); send(c.id, "3")
    transport.listener.onOnline(false); settle()
    assertEquals(listOf("1", "2", "3"), transport.sealed.map(bob::read))
  }

  @Test fun ownDevicesReadAndWrite() {
    val bob = Device(BOB).publish(); val laptop = Device(ME, "laptop").publish(); signInEncrypted(); val c = chat(BOB)
    assertEquals(2, Pep.devices[ME]!!.size)
    send(c.id, "з телефона")
    assertEquals("з телефона", laptop.read(transport.sealed.last())); assertEquals("з телефона", bob.read(transport.sealed.last()))
    act(laptop.send("з ноутбука", peer = BOB, outgoing = true))
    assertEquals(listOf("з ноутбука", "з телефона"), history(c.id)); assertTrue(rows(c.id).first().isOutgoing)
    // Інший клієнт переписав список без нас
    Pep.devices[ME] = listOf(laptop.keys.device); transport.listener.onDevices(Scheme.OMEMO, ME, Pep.devices[ME]!!); settle()
    assertEquals(2, Pep.devices[ME]!!.size)
    request(RemoveOwnKey(laptop.keys.device, ChatEncryption.OMEMO)); assertEquals(1, Pep.devices[ME]!!.size); assertFalse(Pep.bundles.containsKey(ME to laptop.keys.device))
  }

  @Test fun archiveDoesNotDecryptTwice() {
    val bob = Device(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB)
    val live = bob.send("наживо", id = "x", number = "1"); act(live); archive.add(live.copy(delayed = true))
    val missed = bob.send("пропущене", id = "y", number = "2", millis = System.currentTimeMillis() + 1); archive.add(missed.copy(delayed = true))
    archive.add(bob.send("пропущене виправлене", id = "z", number = "3", replaces = "y", millis = System.currentTimeMillis() + 2).copy(delayed = true))
    // Службові не показуються
    archive.add(bob.send(null, number = "4", millis = System.currentTimeMillis() + 3).copy(delayed = true))
    repeat(3) { reconnect() }
    assertEquals(listOf("пропущене виправлене", "наживо"), history(c.id))
    // Використаний одноразовий ключ замінено, а сеанс підтверджено
    val own = Pep.devices[ME]!!.single(); assertEquals(100, Pep.bundles[ME to own]!!.preKeys.size)
    assertTrue(transports.flatMap { it.sealed }.any { it.sealed!!.payload == null })
  }

  @Test fun unreadableMessagesAreMarkedAndSessionHeals() {
    val bob = Device(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB); act(bob.send("працює"))
    val stranger = Device(BOB, "інший")
    act(ChatMessage(BOB, false, "n", "", "", System.currentTimeMillis(), sealed = stranger.keys.seal("не нам".toByteArray(), emptyList())))
    assertEquals(Omemo.UNREADABLE, history(c.id).first())
    // База співрозмовника відновилася зі старої копії: для нас його ключі безглузді
    val s = bob.seal("x"); val broken = Sealed(s.device, s.keys.map { Sealed.Key(it.device, false, it.data.copyOf(it.data.size - 1)) }, s.iv, s.payload)
    val before = transport.sealed.size
    act(ChatMessage(BOB, false, "b", "", "", System.currentTimeMillis(), sealed = broken))
    act(ChatMessage(BOB, false, "b2", "", "", System.currentTimeMillis(), sealed = broken))
    val repair = transport.sealed.drop(before).single()
    assertNull(repair.sealed!!.payload); assertEquals("Empty", bob.read(repair))
    act(bob.send("знову працює")); assertEquals("знову працює", history(c.id).first())
  }

  @Test fun newKeysAreConfirmedBeforeSending() {
    trustsNewKeys = false
    val bob = Device(BOB).publish(); signInEncrypted(); val c = chat(BOB)
    fun questions() = seen<UpdateNewKeys>()
    send(c.id, "раз"); assertTrue(transport.sent.isEmpty()); assertTrue(transport.sealed.isEmpty())
    val q = questions().single(); assertTrue(q.isSending); assertEquals(c.id, q.chatId)
    assertEquals(DeviceRow.fingerprintOf(bob.keys.publicKey), q.keys.single().fingerprint); assertEquals(KeyTrust.UNDECIDED, q.keys.single().trust)
    transport.listener.onDevices(Scheme.OMEMO, BOB, Pep.devices[BOB]!!); settle(); assertEquals(1, questions().size)
    // Ще одне повідомлення і повернення до чату питають знову
    send(c.id, "два"); assertEquals(2, questions().size)
    request(TdApi.OpenChat(c.id)); assertEquals(3, questions().size)
    request(SetKeyTrust(BOB, bob.keys.device, ChatEncryption.OMEMO, KeyTrust.TRUSTED))
    assertEquals(listOf("раз", "два"), transport.sealed.map(bob::read)); assertEquals(3, questions().size)
    // Ключ незнайомого пристрою: повідомлення видно, запит з'являється, але нічого не затримано
    val new = Device(BOB, "новий").publish(); transport.listener.onDevices(Scheme.OMEMO, BOB, Pep.devices[BOB]!!); settle()
    act(new.send("я з нового")); assertEquals("я з нового", history(c.id).first())
    assertEquals(4, questions().size); assertFalse(questions().last().isSending)
    act(new.send("ще")); assertEquals(4, questions().size)
    // Відмова не надсилає нічого й не вимикає шифрування
    val before = transport.sent.size
    send(c.id, "три"); assertEquals(5, questions().size); assertTrue(questions().last().isSending)
    request(SkipNewKeys(c.id)); assertEquals(before, transport.sent.size); assertTrue(lastError(), "not been confirmed" in lastError())
    send(c.id, "чотири"); assertEquals(6, questions().size)
    request(SetKeyTrust(BOB, new.keys.device, ChatEncryption.OMEMO, KeyTrust.DISTRUSTED))
    assertEquals("чотири", bob.read(transport.sealed.last())); assertEquals("Unreadable", new.read(transport.sealed.last()))
    // Про ще один пристрій питає одразу, а вимкнене шифрування вже ні про що
    Device(BOB, "третій").publish(); transport.listener.onDevices(Scheme.OMEMO, BOB, Pep.devices[BOB]!!); settle()
    request(SetChatEncryption(c.id, ChatEncryption.OFF)); send(c.id, "відкрито"); assertEquals("відкрито", transport.sent.last().third); assertEquals(7, questions().size)
  }

  @Test fun verificationRequiresConfirmingNewKeys() {
    val bob = Device(BOB).publish(); signInEncrypted(); val c = chat(BOB); send(c.id, "раз")
    trustsNewKeys = false
    val key = encryption(c.id).keys.single { it.jid == BOB }
    assertEquals(DeviceRow.fingerprintOf(bob.keys.publicKey), key.fingerprint); assertEquals(KeyTrust.TRUSTED, key.trust)
    request(SetKeyTrust(BOB, key.device, ChatEncryption.OMEMO, KeyTrust.VERIFIED))
    val new = Device(BOB, "новий").publish(); transport.listener.onDevices(Scheme.OMEMO, BOB, Pep.devices[BOB]!!); settle()
    val sealed = transport.sealed.size; send(c.id, "два"); assertEquals(sealed, transport.sealed.size)
    request(SetKeyTrust(BOB, new.keys.device, ChatEncryption.OMEMO, KeyTrust.TRUSTED)); assertEquals("два", bob.read(transport.sealed.last())); send(c.id, "три"); assertEquals("три", new.read(transport.sealed.last()))
    request(SetKeyTrust(BOB, new.keys.device, ChatEncryption.OMEMO, KeyTrust.DISTRUSTED)); send(c.id, "чотири"); assertEquals("Unreadable", new.read(transport.sealed.last()))
    act(new.send("підступ")); assertEquals(Omemo.DISTRUSTED, history(c.id).first())
    // Лишився самий новий ключ: без згоди не пишемо
    val third = Device(BOB, "третій").publish(alone = true); transport.listener.onDevices(Scheme.OMEMO, BOB, listOf(third.keys.device)); settle()
    val before = transport.sent.size; send(c.id, "п’ять"); assertEquals(before, transport.sent.size); assertTrue(seen<UpdateNewKeys>().last().isSending)
  }

  @Test fun privateRoomIsEncryptedForEveryMember() {
    val room = "private@rooms.example.org"; val bob = Device(BOB).publish(); signInEncrypted(); val c = chat(room)
    send(c.id, "усім"); val o = transport.sealed.last { it.isRoom }
    assertEquals("усім", bob.read(o))
    // Відлуння кімнати не створює копії
    act(ChatMessage(room, false, o.stanzaId, "77", "", System.currentTimeMillis(), isRoom = true, nick = "alice", author = ME, sealed = o.sealed))
    act(bob.send("і я", peer = room))
    assertEquals(listOf("і я", "усім"), history(c.id).take(2))
    // Новий учасник без ключів: ні йому, ні відкрито
    transport.listener.onOccupant(room, Occupant("carol", "carol@example.org", Rank.MEMBER, true)); settle()
    val before = transport.sent.size; send(c.id, "далі"); assertEquals(before, transport.sent.size); assertTrue(lastError(), "can’t read encrypted" in lastError())
    // Відкрита кімната лишається відкритою
    val open = chat(ROOM); send(open.id, "публічно"); assertEquals("публічно", transport.sent.last().third); assertFalse(transport.sealed.any { it.to == ROOM })
    assertTrue(encryption(open.id).problem.isNotEmpty()); assertEquals(ChatEncryption.OFF, encryption(open.id).mode)
    assertTrue(isEncrypted(c.id)); assertFalse(isEncrypted(open.id))
  }

  @Test fun filesAreEncryptedBothWays() {
    val bob = Device(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB)
    sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("звіт.txt").path)))
    eventually("надсилання") { transport.sealed.size == 1 }
    val link = SealedFile.parse(bob.read(transport.sealed.single()))!!
    assertFalse("звіт" in link.url); val stored = FakeWeb.files[link.url]!!
    val a = File(directory, "a").apply { writeBytes(stored) }; val b = File(directory, "b"); link.open(a, b)
    assertArrayEquals(sourceFile("звіт.txt").readBytes(), b.readBytes()); assertFalse(stored.contentEquals(b.readBytes()))
    // Той самий файл у відкритий чат: інша копія, без ключа в посиланні
    val open = chat("carol@example.org"); request(SetChatEncryption(open.id, ChatEncryption.OFF))
    sendFile(open.id, document(TdApi.InputFileId((rows(c.id).first().content as TdApi.MessageDocument).document.document.id)))
    eventually("відкрита копія") { transport.sent.size == 2 }
    assertTrue(transport.sent.last().third, transport.sent.last().third.startsWith("https://"))
    // Отриманий
    val f = SealedFile.create().at("https://files.example.org/z/photo.jpg"); b.writeText("вміст"); f.seal(b, a); FakeWeb.files[f.url] = a.readBytes()
    act(bob.send(f.link))
    val photo = (seen<TdApi.UpdateNewMessage>().last().message.content as TdApi.MessagePhoto).photo.sizes.last().photo
    request(TdApi.DownloadFile(photo.id, 1, 0, 0, false))
    eventually("завантаження") { (request(TdApi.GetFile(photo.id)) as TdApi.File).local.isDownloadingCompleted }
    assertEquals("вміст", File((request(TdApi.GetFile(photo.id)) as TdApi.File).local.path).readText())
  }

  @Test fun avatarVisibilityIsRemembered() {
    signIn(); assertFalse((request(GetXmppSettings()) as XmppSettings).isAvatarOpen)
    request(SetAvatarOpen(true)); assertEquals(true, transport.isAvatarOpen); assertTrue((request(GetXmppSettings()) as XmppSettings).isAvatarOpen)
  }

  // Відповіді, виправлення, реакції, видалення

  private val BOB = "bob@example.org"
  // OpenPGP

  /** Співрозмовник з іншою програмою: ключ існує лише в нього. */
  private inner class PgpPerson(val jid: String) {
    val key = PgpCrypto.generate(jid)
    val fingerprint = PgpCrypto.fingerprint(key)
    val public = PgpCrypto.publicText(key)
    /** Ключ нашого облікового запису так, як його отримала б ця людина. */
    fun mine() = PgpCrypto.certificates((request(ExportPgpKey("")) as TdApi.Text).text.toByteArray()).single()
    fun open(o: Outgoing) = PgpCrypto.openText(String(o.sealed!!.payload!!), key, listOf(mine()))
    fun read(o: Outgoing): String { assertEquals(Scheme.PGP, o.sealed!!.scheme); return open(o).let { assertEquals(PgpCrypto.Signature.GOOD, it.signature); String(it.data) } }
    fun send(text: String, id: String = "g${tick++}", replaces: String = "", by: org.bouncycastle.openpgp.api.OpenPGPKey = key, peer: String = jid) =
      ChatMessage(peer, false, id, "", "", System.currentTimeMillis(), replaces = replaces, isRoom = "@rooms." in peer, nick = if ("@rooms." in peer) jid.substringBefore('@') else "",
        author = if ("@rooms." in peer) jid else "", sealed = Sealed(0, emptyList(), ByteArray(0), PgpCrypto.sealText(text, listOf(mine()), by).toByteArray(), isPgp = true))
  }
  private fun usePgp(chatId: Long) = request(SetChatEncryption(chatId, ChatEncryption.OPENPGP))
  private fun trust(p: PgpPerson, trust: KeyTrust) = assertTrue(request(SetKeyTrust(p.jid, p.fingerprint.take(8).toLong(16).toInt() and Int.MAX_VALUE, ChatEncryption.OPENPGP, trust)) is TdApi.Ok)

  @Test fun openPgpChatWaitsForEveryKeyToBeConfirmed() {
    trustsNewKeys = false
    val bob = PgpPerson(BOB); signInEncrypted(); roster(BOB); val c = chat(BOB)
    assertNull(transport.signature); assertTrue(request(ExportPgpKey("")) is TdApi.Error)
    // Без власного ключа нічого не йде, але людину питають, що робити
    usePgp(c.id); send(c.id, "рано"); assertTrue(transport.sent.isEmpty()); assertTrue("no OpenPGP key" in lastError()); assertEquals(1, seen<UpdateCannotEncrypt>().size)
    assertTrue(request(CreatePgpKey()) is TdApi.Ok); assertTrue(request(CreatePgpKey()) is TdApi.Error)
    assertEquals(PgpCrypto.Signature.GOOD, PgpCrypto.signer(transport.signature!!, "", listOf(bob.mine()))!!.second)
    // Номер ключа з присутності допомагає зрозуміти, якого саме ключа бракує
    transport.listener.onSigned(BOB, PgpCrypto.sign("тут", bob.key), "тут"); settle()
    send(c.id, "ще рано"); assertTrue(lastError(), bob.fingerprint.takeLast(16).uppercase().chunked(4).joinToString(" ") in lastError())
    // Власний ключ надсилається й тоді, коли шифрувати ще нема для кого
    request(SendPgpKey(c.id)).let { assertTrue(it.toString(), it is TdApi.Messages) }; assertEquals(PgpCrypto.fingerprint(bob.mine()), Pgp.keyIn(transport.sent.single().third))
    // Ключ прийшов повідомленням: видно відбиток, а не стіну літер, і довіри ще немає
    request(TdApi.OpenChat(c.id)); receive(BOB, "k", bob.public)
    assertTrue(history(c.id).first(), bob.fingerprint.uppercase().chunked(4).joinToString(" ") in history(c.id).first())
    assertEquals(bob.fingerprint, seen<UpdateNewKeys>().last().keys.single().fingerprint); assertEquals(ChatEncryption.OPENPGP, seen<UpdateNewKeys>().last().keys.single().mode)
    send(c.id, "привіт"); assertTrue(transport.sealed.isEmpty()); assertTrue(seen<UpdateNewKeys>().last().isSending)
    trust(bob, KeyTrust.TRUSTED); assertEquals("привіт", bob.read(transport.sealed.single())); assertTrue(rows(c.id).first().isEncrypted)
    assertEquals("", encryption(c.id).problem)
    // Повторно надісланий ключ довіри не скидає, а новий знову питає
    receive(BOB, "k2", bob.public); send(c.id, "два"); assertEquals("два", bob.read(transport.sealed.last()))
    val other = PgpPerson(BOB); receive(BOB, "k3", other.public); val count = transport.sealed.size
    send(c.id, "три"); assertEquals(count, transport.sealed.size)
    trust(other, KeyTrust.DISTRUSTED); assertEquals("три", bob.read(transport.sealed.last())); assertThrows(Exception::class.java) { other.read(transport.sealed.last()) }
    // Людина перейшла на ключ, якого в нас немає
    transport.listener.onSigned(BOB, PgpCrypto.sign("", PgpPerson(BOB).key), ""); settle(); assertTrue("another OpenPGP key" in encryption(c.id).problem)
  }

  @Test fun openPgpMessagesAreReadAndProtected() {
    val bob = PgpPerson(BOB); val eve = PgpPerson("eve@example.org"); signInEncrypted(); roster(BOB); val c = chat(BOB)
    val early = ChatMessage(BOB, false, "e0", "", "", System.currentTimeMillis(), sealed = Sealed(0, emptyList(), ByteArray(0), "x".toByteArray(), isPgp = true))
    act(early); assertEquals(Pgp.NO_KEY, history(c.id).first())
    request(CreatePgpKey()); request(AddPgpKey(c.id, bob.public.toByteArray()))
    act(bob.send("вітаю", "b1")); assertEquals("вітаю", history(c.id).first()); assertTrue(rows(c.id).first().isEncrypted)
    // Отримане через OpenPGP саме нічого не перемикає
    assertEquals(ChatEncryption.OMEMO, encryption(c.id).mode)
    act(bob.send("вітаю всіх", replaces = "b1")); assertEquals("вітаю всіх", history(c.id).first())
    // Підписане не можна виправити ні відкрито, ні чужим ключем, ні без підпису
    act(action(replaces = "b1", body = "підробка")); assertEquals("вітаю всіх", history(c.id)[1])
    act(eve.send("підробка 2", replaces = "b1", peer = BOB)); assertEquals("вітаю всіх", history(c.id).last { "вітаю" in it })
    // Файл усередині повідомлення
    val f = SealedFile.create().at("https://files.example.org/z/photo.jpg"); act(bob.send(f.link)); assertTrue(rows(c.id).first().content is TdApi.MessagePhoto)
    act(bob.send("для іншого").let { it.copy(sealed = Sealed(0, emptyList(), ByteArray(0), PgpCrypto.sealText("ні", listOf(eve.key.toCertificate()), bob.key).toByteArray(), isPgp = true)) })
    assertEquals(Omemo.UNREADABLE, history(c.id).first())
    trust(bob, KeyTrust.DISTRUSTED); act(bob.send("недовірене")); assertEquals(Pgp.DISTRUSTED, history(c.id).first())
    // Чужі ключі: сміття й приватна адреса кімнати
    assertTrue(request(AddPgpKey(c.id, "дурниця".toByteArray())) is TdApi.Error); assertTrue(request(AddPgpKey(chat(ROOM).id, bob.public.toByteArray())) is TdApi.Error)
  }

  @Test fun openPgpDoesNotEditOmemo() {
    val device = Device(BOB).publish(); val bob = PgpPerson(BOB); signInEncrypted(); roster(BOB); val c = chat(BOB); request(CreatePgpKey())
    act(device.send("справжнє", "o1")); assertEquals("справжнє", history(c.id).first())
    val fake = ChatMessage(BOB, false, "x1", "", "", System.currentTimeMillis(), replaces = "o1",
      sealed = Sealed(0, emptyList(), ByteArray(0), PgpCrypto.sealText("підробка", listOf(bob.mine()), bob.key).toByteArray(), isPgp = true))
    act(fake); assertTrue("справжнє" in history(c.id))
    // Виправлення, яке випередило саме повідомлення
    act(fake.copy(stanzaId = "x2", replaces = "o2")); act(device.send("друге", "o2")); assertTrue("друге" in history(c.id))
    act(device.send("виправлене", replaces = "o1")); assertTrue("виправлене" in history(c.id)); assertFalse("справжнє" in history(c.id))
  }

  @Test fun brokenOmemoDoesNotStopTheArchive() {
    val bob = Device(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB)
    val s = bob.seal("x"); val broken = bob.send(null, sealed = Sealed(s.device, s.keys, ByteArray(0), s.payload))
    transport.listener.onMessage(broken); settle(); assertEquals(Omemo.UNREADABLE, history(c.id).first())
    act(bob.send("далі")); assertEquals("далі", history(c.id).first())
    fun read(sid: String, rid: String) = OmemoXml.read(JingleTest.parse("<encrypted xmlns='${OmemoXml.NS}'><header sid='$sid'><key rid='$rid'>AAAA</key><iv>AAAAAAAAAAAAAAAA</iv></header></encrypted>"))
    assertNull(read("0", "1")); assertNull(read("-5", "1")); assertTrue(read("1", "-1")!!.keys.isEmpty())
  }

  @Test fun openPgpKeyMovesBetweenDevices() {
    val bob = PgpPerson(BOB); signInEncrypted(); val c = chat(BOB); request(CreatePgpKey()); val mine = PgpCrypto.fingerprint(bob.mine())
    val text = (request(ExportPgpKey("пароль")) as TdApi.Text).text; assertTrue("PRIVATE KEY" in text)
    request(DeletePgpKey()); assertNull(transport.signature); assertTrue(encryption(0).keys.none { it.mode == ChatEncryption.OPENPGP })
    assertEquals(ImportPgpKey.ERROR_PASSPHRASE, (request(ImportPgpKey(text.toByteArray(), "")) as TdApi.Error).code)
    assertEquals(400, (request(ImportPgpKey(bob.public.toByteArray(), "")) as TdApi.Error).code)
    assertTrue(request(ImportPgpKey(text.toByteArray(), "пароль")) is TdApi.Ok); assertEquals(mine, encryption(0).keys.single { it.mode == ChatEncryption.OPENPGP }.fingerprint)
    // Ключі й вибір переживають перезапуск
    request(AddPgpKey(c.id, bob.public.toByteArray())); usePgp(c.id); send(c.id, "до"); assertEquals("до", bob.read(transport.sealed.last()))
    request(TdApi.Close()); open()
    assertNotNull(transport.signature); send(c.id, "після"); assertEquals("після", bob.read(transport.sealed.last())); assertEquals(mine, bob.open(transport.sealed.last()).signer)
  }

  @Test fun openPgpRoomNeedsTheKeyOfEveryMember() {
    val room = "private@rooms.example.org"; val bob = PgpPerson(BOB); signInEncrypted(); request(CreatePgpKey()); val c = chat(room); usePgp(c.id)
    // Номер ключа в кімнаті видно лише там, де ввімкнено OpenPGP
    assertEquals(listOf("$room/alice"), transport.introduced.distinct())
    send(c.id, "рано"); assertTrue("don’t have the OpenPGP key" in lastError())
    request(AddPgpKey(chat(BOB).id, bob.public.toByteArray())); send(c.id, "усім"); assertEquals("усім", bob.read(transport.sealed.last { it.isRoom }))
    act(bob.send("і я", peer = room)); assertEquals("і я", history(c.id).first())
    transport.listener.onOccupant(room, Occupant("carol", "carol@example.org", Rank.MEMBER, true)); settle()
    val count = transport.sealed.size; send(c.id, "далі"); assertEquals(count, transport.sealed.size); assertTrue("carol" in lastError())
    val open = chat(ROOM); usePgp(open.id); send(open.id, "публічно"); assertTrue("open to anyone" in lastError()); assertTrue(transport.introduced.none { it.startsWith(ROOM) })
  }

  @Test fun openPgpFilesAndKeyFilesAreRead() {
    val bob = PgpPerson(BOB); signInEncrypted(); roster(BOB); val c = chat(BOB); request(CreatePgpKey())
    fun load(name: String, data: ByteArray): TdApi.Message {
      val url = "https://files.example.org/x/$name"; FakeWeb.files[url] = data; receiveFile(BOB, url, "application/octet-stream", name)
      return seen<TdApi.UpdateNewMessage>().last().message
    }
    fun loaded(f: TdApi.File): File {
      request(TdApi.DownloadFile(f.id, 1, 0, 0, false)); eventually("завантаження") { (request(TdApi.GetFile(f.id)) as TdApi.File).local.isDownloadingCompleted }
      return File((request(TdApi.GetFile(f.id)) as TdApi.File).local.path)
    }
    // Так файли надсилає monocles: посилання відкрите, вміст зашифровано
    val photo = (load("кіт.jpg.pgp", PgpCrypto.seal("кіт".toByteArray(), listOf(bob.mine()), bob.key)).content as TdApi.MessagePhoto).photo.sizes.last().photo
    assertEquals("кіт", loaded(photo).readText())
    // Не нам: файл лишається як є
    val foreign = PgpCrypto.seal("ні".toByteArray(), listOf(bob.key.toCertificate()), bob.key)
    assertArrayEquals(foreign, loaded((load("чуже.txt.pgp", foreign).content as TdApi.MessageDocument).document.document).readBytes())
    loaded((load("bob.asc", bob.public.toByteArray()).content as TdApi.MessageDocument).document.document)
    usePgp(c.id); send(c.id, "маю ключ"); assertEquals("маю ключ", bob.read(transport.sealed.last()))
    // Наш файл: ключ до нього їде всередині зашифрованого повідомлення
    val count = transport.sealed.size; sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("звіт.txt").path))); eventually("надсилання") { transport.sealed.size > count }
    val link = SealedFile.parse(bob.read(transport.sealed.last()))!!; assertFalse("звіт" in link.url)
    val sealed = File(directory, "a").apply { writeBytes(FakeWeb.files[link.url]!!) }; val opened = File(directory, "b"); link.open(sealed, opened)
    assertArrayEquals(sourceFile("звіт.txt").readBytes(), opened.readBytes()); assertTrue(transport.sent.none { it.third.startsWith("http") })
  }

  private fun act(m: ChatMessage) { transport.listener.onMessage(m); settle() }
  private fun action(peer: String = BOB, outgoing: Boolean = false, id: String = "act${tick++}", body: String = "", number: String = "", millis: Long = System.currentTimeMillis(),
    replaces: String = "", retracts: String = "", reactsTo: String = "", reactions: List<String> = emptyList(), nick: String = "", moderated: Boolean = false, occupant: String = "", reply: Reply? = null) =
    ChatMessage(peer, outgoing, id, number, body, millis, number.isNotEmpty(), isRoom = "@rooms." in peer, nick = nick, replaces = replaces, retracts = retracts,
      isModerated = moderated, reactsTo = reactsTo, reactions = reactions, occupant = occupant, reply = reply)
  private fun rows(chatId: Long) = (request(TdApi.GetChatHistory(chatId, 0, 0, 50, false)) as TdApi.Messages).messages.toList()
  private fun textOf(m: TdApi.Message) = (m.content as TdApi.MessageText).text.text
  private fun reactionsOf(m: TdApi.Message) = m.interactionInfo?.reactions?.reactions.orEmpty().map { Triple((it.type as TdApi.ReactionTypeEmoji).emoji, it.totalCount, it.isChosen) }
  private fun sentByMe(chatId: Long, text: String): TdApi.Message {
    send(chatId, text); transport.listener.onAccepted(transport.sent.last().second); settle()
    return rows(chatId).first()
  }
  private fun textInput(text: String, vararg e: TdApi.TextEntity) = TdApi.InputMessageText(TdApi.FormattedText(text, arrayOf(*e)), null, true)
  private fun properties(m: TdApi.Message) = request(TdApi.GetMessageProperties(m.chatId, m.id)) as TdApi.MessageProperties

  @Test fun incomingEditKeepsPlaceAndCounts() {
    signIn(); receive(BOB, "a", "перше"); receive(BOB, "b", "друге"); val c = chat(BOB); updates.clear()
    act(action(body = "*перше* виправлене", replaces = "a", id = "a2"))
    assertEquals(listOf("друге", "перше виправлене"), history(c.id))
    val m = rows(c.id).last()
    assertTrue(m.editDate > 0)
    assertTrue((m.content as TdApi.MessageText).text.entities.single().type is TdApi.TextEntityTypeBold)
    assertEquals(1, seen<TdApi.UpdateMessageEdited>().size)
    assertEquals(0, seen<TdApi.UpdateNewMessage>().size)
    assertEquals(2, chat(BOB).unreadCount)
    // Дехто далі посилається на номер виправлення
    act(action(body = "третій варіант", replaces = "a2")); act(action(reactsTo = "a2", reactions = listOf("👍")))
    assertEquals("третій варіант", textOf(rows(c.id).last()))
    assertEquals(listOf(Triple("👍", 1, false)), reactionsOf(rows(c.id).last()))
  }

  @Test fun nobodyChangesForeignMessages() {
    signIn(); val c = chat(BOB); val mine = sentByMe(c.id, "моє"); val id = transport.sent.last().second
    act(action(body = "підробка", replaces = id)); act(action(retracts = id))
    assertEquals(listOf("підробка", "моє"), history(c.id))
    assertEquals("моє", textOf(request(TdApi.GetMessage(c.id, mine.id)) as TdApi.Message))
    val room = chat(ROOM)
    inRoom(ROOM, "bob", "від боба", id = "x", author = BOB)
    act(action(ROOM, nick = "хтось", body = "зло", replaces = "x")); act(action(ROOM, nick = "хтось", retracts = "x")); act(action(ROOM, nick = "хтось", retracts = "x", moderated = true))
    assertTrue("від боба" in history(room.id))
  }

  @Test fun nickTakeoverCannotEdit() {
    signIn(); val c = chat(ROOM)
    act(action(ROOM, nick = "хтось", body = "справжнє", id = "x", occupant = "one"))
    act(action(ROOM, nick = "хтось", body = "зло", replaces = "x", occupant = "two"))
    assertTrue("справжнє" in history(c.id))
    act(action(ROOM, nick = "новий нік", body = "виправлене", replaces = "x", occupant = "one"))
    assertTrue("виправлене" in history(c.id)); assertFalse("справжнє" in history(c.id))
  }

  @Test fun ownEditWaitsForConnection() {
    signIn(); val c = chat(BOB); val m = sentByMe(c.id, "помилка"); val id = transport.sent.last().second
    transport.listener.onOffline(null); settle()
    assertTrue(properties(m).canBeEdited)
    val e = request(TdApi.EditMessageText(c.id, m.id, null, textInput("добре", TdApi.TextEntity(0, 5, TdApi.TextEntityTypeBold())))) as TdApi.Message
    assertEquals("добре", textOf(e)); assertTrue(e.editDate > 0)
    request(TdApi.EditMessageText(c.id, m.id, null, textInput("ще краще")))
    assertEquals(0, transport.actions.size)
    transport.listener.onOnline(false); settle()
    val sent = transport.actions.single()
    assertEquals(listOf(id, "ще краще"), listOf(sent.replaces, sent.body))
    transport.listener.onAccepted(sent.stanzaId); settle()
    reconnect(); assertEquals(1, transport.actions.size)
    // Доставлено виправлення: отже, і саме повідомлення
    transport.listener.onMessage(ChatMessage(BOB, false, "", "", "", clock(), displayedId = sent.stanzaId)); settle()
    assertEquals(m.id, chat(BOB).lastReadOutboxMessageId)
  }

  @Test fun editedMessageIsNotDuplicatedByArchive() {
    signIn(); val c = chat(BOB); val m = sentByMe(c.id, "було"); val id = transport.sent.last().second
    request(TdApi.EditMessageText(c.id, m.id, null, textInput("стало")))
    transport.listener.onAccepted(transport.actions.single().stanzaId); settle()
    archived(BOB, "було", outgoing = true, id = id, time = System.currentTimeMillis())
    archive.add(action(outgoing = true, id = transport.actions.single().stanzaId, body = "стало", number = "2", replaces = id))
    reconnect()
    assertEquals(listOf("стало"), history(c.id))
  }

  @Test fun rejectedChangesAreRolledBack() {
    signIn(); val c = chat(BOB); val m = sentByMe(c.id, "було")
    request(TdApi.EditMessageText(c.id, m.id, null, textInput("стало")))
    request(TdApi.AddMessageReaction(c.id, m.id, TdApi.ReactionTypeEmoji("👍"), false, true))
    transport.actions.forEach { transport.listener.onRejected(it.stanzaId, "ні") }; settle()
    assertEquals("було", textOf(rows(c.id).single())); assertEquals(0, reactionsOf(rows(c.id).single()).size)
  }

  @Test fun archiveAppliesChangesReadBackwards() {
    archived(BOB, "перше", id = "a"); archived(BOB, "друге", id = "b"); archived(BOB, "третє", id = "c")
    archive.add(action(id = "e1", body = "проміжне", number = "4", millis = clock(), replaces = "a"))
    archive.add(action(id = "e2", body = "остаточне", number = "5", millis = clock(), replaces = "a"))
    archive.add(action(number = "6", millis = clock(), retracts = "b"))
    archive.add(action(number = "7", millis = clock(), reactsTo = "c", reactions = listOf("🔥")))
    archive.add(action(number = "8", millis = clock(), reactsTo = "c", reactions = listOf("👍", "🎉")))
    signIn(); settle(); val c = chat(BOB)
    assertEquals(listOf("третє", "остаточне"), history(c.id))
    assertEquals(listOf("👍", "🎉"), reactionsOf(rows(c.id).first()).map { it.first })
    reconnect()
    assertEquals(listOf("третє", "остаточне"), history(c.id))
  }

  @Test fun missedPageNotifiesOnlyAboutWhatRemains() {
    archived(BOB, "0"); signIn(); settle(); val c = chat(BOB)
    transport.listener.onOffline(null); settle(); updates.clear()
    archived(BOB, "передумав", id = "x"); archived(BOB, "чернетка", id = "y")
    archive.add(action(number = "4", retracts = "x")); archive.add(action(number = "5", body = "готове", replaces = "y"))
    transport.listener.onOnline(false); settle()
    assertEquals(listOf("готове"), seen<TdApi.UpdateNewMessage>().map { textOf(it.message) })
    assertEquals(1, seen<TdApi.UpdateNotificationGroup>().sumOf { it.addedNotifications.size })
    assertEquals(listOf("готове", "0"), history(c.id))
  }

  @Test fun reactionsOfBothSides() {
    signIn(); receive(BOB, "a", "новина"); val c = chat(BOB); val m = rows(c.id).single(); updates.clear()
    act(action(reactsTo = "a", reactions = listOf("❤️")))
    request(TdApi.AddMessageReaction(c.id, m.id, TdApi.ReactionTypeEmoji("❤"), false, true))
    request(TdApi.AddMessageReaction(c.id, m.id, TdApi.ReactionTypeEmoji("🔥"), false, true))
    assertEquals(setOf(Triple("❤️", 2, true), Triple("🔥", 1, true)), reactionsOf(rows(c.id).single()).toSet())
    assertEquals(listOf("❤️", "🔥"), transport.actions.last().reactions); assertEquals("a", transport.actions.last().reactsTo)
    request(TdApi.RemoveMessageReaction(c.id, m.id, TdApi.ReactionTypeEmoji("❤")))
    act(action(reactsTo = "a"))
    assertEquals(listOf(Triple("🔥", 1, true)), reactionsOf(rows(c.id).single()))
    assertEquals(1, (request(TdApi.GetMessageAddedReactions(c.id, m.id, null, "", 10)) as TdApi.AddedReactions).totalCount)
    assertEquals(0, seen<TdApi.UpdateNewMessage>().size)
    assertTrue((request(TdApi.GetMessageAvailableReactions(c.id, m.id, 8)) as TdApi.AvailableReactions).topReactions.isNotEmpty())
  }

  @Test fun roomRecreatedByJoiningIsAskedAgain() {
    signIn(); transport.unknownRooms = 1
    transport.listener.onBookmarks(listOf(Bookmark("new@rooms.example.org", "Нова", "alice", "", true)), false); settle()
    transport.listener.onOccupant("new@rooms.example.org", Occupant("alice", "alice@example.org", Rank.OWNER, true)); settle()
    act(action("new@rooms.example.org", nick = "bob", body = "спам", id = "x", number = "901"))
    assertTrue(properties(rows(chat("new@rooms.example.org").id).first()).canBeDeletedForAllUsers)
  }

  private val CHANNEL = "channel-news@rooms.example.org"
  private fun channelOf(chatId: Long) = request(TdApi.GetSupergroup((request(TdApi.GetChat(chatId)) as TdApi.Chat).type.let { (it as TdApi.ChatTypeSupergroup).supergroupId })) as TdApi.Supergroup
  private fun title(chatId: Long) = (rows(chatId).first().content as TdApi.MessageCustomServiceAction).text

  @Test fun channelIsReadOnlyAndOpen() {
    signInEncrypted(); val c = chat(CHANNEL); val g = channelOf(c.id)
    assertTrue(c.id < -1_000_000_000_000L); assertTrue(g.isChannel && g.status is TdApi.ChatMemberStatusMember)
    assertEquals(7, g.memberCount)
    // Інтерфейс відповідає запитом на кожне оновлення, тож без змін оновлень бути не повинно
    request(TdApi.GetSupergroupFullInfo(g.id)); val updates = seen<TdApi.UpdateSupergroupFullInfo>().size
    assertTrue(updates > 0); request(TdApi.GetSupergroupFullInfo(g.id)); assertEquals(updates, seen<TdApi.UpdateSupergroupFullInfo>().size)
    act(action(CHANNEL, nick = "bob", body = "новина", id = "n", number = "901"))
    val m = rows(c.id).first()
    assertTrue(m.isChannelPost); assertEquals(c.id, (m.senderId as TdApi.MessageSenderChat).chatId); assertEquals("", m.authorSignature)
    assertEquals(0, (request(TdApi.GetMessageAvailableReactions(c.id, m.id, 8)) as TdApi.AvailableReactions).topReactions.size)
    // Імена вмикає сама людина, і вони з'являються й на давньому
    request(TdApi.ToggleSupergroupSignMessages(g.id, true, false))
    assertTrue(channelOf(c.id).signMessages); assertEquals("bob", rows(c.id).first().authorSignature)
    // Сповіщення каналу закриваються так само, як інші
    assertEquals(1, seen<TdApi.UpdateNotificationGroup>().last { it.chatId == c.id }.addedNotifications.size)
    val n = seen<TdApi.UpdateNotificationGroup>().last { it.chatId == c.id }; request(TdApi.RemoveNotificationGroup(n.notificationGroupId, Int.MAX_VALUE))
    assertEquals(1, seen<TdApi.UpdateNotificationGroup>().last { it.chatId == c.id }.removedNotificationIds.size)
    request(TdApi.Close()); open(); assertEquals(c.id, chat(CHANNEL).id)
  }

  @Test fun feedIsChannelWithFiles() {
    signInEncrypted()
    assertTrue(request(OpenJid("xmpp:pubsub.example.org?;node=absent", "", false)) is TdApi.Error)
    val feed = "xmpp:pubsub.example.org?;node=news%2Fall"
    val c = request(OpenJid("xmpp:PubSub.example.org?pubsub;action=subscribe;node=news/all", "", false)) as TdApi.Chat
    assertEquals(feed, transport.joins.last().substringBeforeLast('/')); assertEquals("Стрічка", c.title); assertEquals(12, channelOf(c.id).memberCount)
    val info = request(TdApi.GetSupergroupFullInfo(channelOf(c.id).id)) as TdApi.SupergroupFullInfo
    assertEquals("Опис", info.description); assertEquals(feed, info.inviteLink!!.inviteLink)
    // Тезко в чужій стрічці не стає нами
    fun post(id: String, body: String, nick: String = "alice") = act(ChatMessage(feed, false, id, id, body, System.currentTimeMillis(), isRoom = true, nick = nick))
    post(Address.part("77", 1), "https://files.example.org/a.jpg"); post("77", "новина")
    assertEquals(listOf(false, false), rows(c.id).take(2).map { it.isOutgoing })
    act(ChatMessage(feed, false, "", "", "", System.currentTimeMillis(), isRoom = true, retracts = "77", isModerated = true))
    assertTrue(rows(c.id).none { it.content is TdApi.MessagePhoto || (it.content as? TdApi.MessageText)?.text?.text == "новина" })
    // Кімнати й стрічки мають окремі списки: повний список одних не стосується інших
    transport.listener.onBookmarks(emptyList(), true, false); settle()
    assertTrue(channelOf(c.id).status is TdApi.ChatMemberStatusMember)
  }

  @Test fun feedIsCreated() {
    signInEncrypted()
    transport.channelRank = Rank.OWNER
    val c = request(CreateChannel("Вісті", "Про все", false, true)) as TdApi.Chat
    assertEquals("Вісті", c.title); assertEquals("You created the channel", title(c.id)); assertTrue(channelOf(c.id).status is TdApi.ChatMemberStatusCreator)
    sentByMe(c.id, "перша"); assertEquals("xmpp:pubsub.example.org?;node=mine", transport.sent.last().first)
    val carol = chat("carol@example.org").id
    request(TdApi.AddChatMember(c.id, carol, 0)); assertTrue(transport.invited.isEmpty())
    assertEquals("xmpp:pubsub.example.org?;node=mine", textOf(rows(carol).first()))
    val rights = TdApi.ChatAdministratorRights().apply { canPostMessages = true; canInviteUsers = true }
    assertTrue(request(TdApi.SetChatMemberStatus(c.id, TdApi.MessageSenderUser(carol), TdApi.ChatMemberStatusAdministrator(true, rights))) is TdApi.Error)
  }

  @Test fun channelIsCreatedForAuthorsOnly() {
    signInEncrypted()
    val c = request(CreateChannel("Новини", "Про все", false)) as TdApi.Chat
    val form = transport.configured.first()
    assertEquals(listOf("1", "0", "0", "moderators"), listOf("moderatedroom", "membersonly", "publicroom", "whois").map { form["muc#roomconfig_$it"] })
    assertEquals("You created the channel", title(c.id)); assertTrue(channelOf(c.id).status is TdApi.ChatMemberStatusCreator)
    val info = request(TdApi.GetSupergroupFullInfo(channelOf(c.id).id)) as TdApi.SupergroupFullInfo
    assertEquals("Про все", info.description); assertTrue(info.inviteLink!!.inviteLink.startsWith("xmpp:channel-") && info.inviteLink!!.inviteLink.endsWith("?join"))
    sentByMe(c.id, "перша"); assertNull(transport.sealed.firstOrNull()); assertEquals("перша", transport.sent.last().third)
    val carol = chat("carol@example.org").id
    val rights = TdApi.ChatAdministratorRights().apply { canPostMessages = true }
    request(TdApi.SetChatMemberStatus(c.id, TdApi.MessageSenderUser(carol), TdApi.ChatMemberStatusAdministrator(true, rights)))
    assertEquals("carol@example.org" to Rank.MEMBER, transport.ranks.last()); assertEquals("carol@example.org", transport.invited.last())
    assertTrue((request(TdApi.GetChatMember(c.id, TdApi.MessageSenderUser(chat("dave@example.org").id))) as TdApi.ChatMember).status is TdApi.ChatMemberStatusLeft)
    val dave = chat("dave@example.org").id; val before = transport.ranks.size
    request(TdApi.AddChatMember(c.id, dave, 0)); assertEquals(before, transport.ranks.size); assertEquals("dave@example.org", transport.invited.last())
    rights.canInviteUsers = true
    request(TdApi.SetChatMemberStatus(c.id, TdApi.MessageSenderUser(carol), TdApi.ChatMemberStatusAdministrator(true, rights)))
    assertEquals(Rank.ADMIN, transport.ranks.last().second)
    request(TdApi.SetChatMemberStatus(c.id, TdApi.MessageSenderUser(carol), TdApi.ChatMemberStatusMember(0)))
    assertEquals(Rank.NONE, transport.ranks.last().second)
  }

  @Test fun foreignChannelIsRecognizedInside() {
    signIn()
    val c = chat("moderated@rooms.example.org")
    assertTrue(c.type is TdApi.ChatTypeSupergroup); assertEquals("You joined the channel", title(c.id))
    assertEquals(c.id, chat("moderated@rooms.example.org").id)
    // Керована кімната, де голос має кожен, лишається групою
    transport.channelRank = Rank.MEMBER
    assertTrue(chat("moderated2@rooms.example.org").type is TdApi.ChatTypeBasicGroup)
    // Автор каналу, створеного в JabberX, бачить канал
    val own = chat("channel-two@rooms.example.org")
    assertTrue((channelOf(own.id).status as TdApi.ChatMemberStatusAdministrator).rights.canPostMessages)
    request(TdApi.LeaveChat(c.id)); assertTrue(channelOf(c.id).status is TdApi.ChatMemberStatusLeft)
    request(TdApi.JoinChat(c.id)); assertTrue(channelOf(c.id).status is TdApi.ChatMemberStatusAdministrator)
  }

  @Test fun strangerReactionCreatesNothing() {
    signIn(); updates.clear()
    act(action("mallory@example.org", reactsTo = "a", reactions = listOf("👍"))); act(action("mallory@example.org", retracts = "a"))
    assertEquals(0, seen<TdApi.UpdateNewChat>().size)
  }

  @Test fun reactionHasPicture() {
    signIn()
    val r = request(TdApi.GetEmojiReaction("👍")) as TdApi.EmojiReaction
    assertTrue(File(r.staticIcon.thumbnail!!.file.local.path).length() > 0)
    assertEquals(r.staticIcon.sticker.id, (request(TdApi.GetEmojiReaction("👍")) as TdApi.EmojiReaction).staticIcon.sticker.id)
    assertTrue(request(TdApi.GetEmojiReaction("../../x")) is TdApi.Error)
  }

  @Test fun replyRefersAndSurvivesRestart() {
    signIn(); receive(BOB, "a", "питання"); val c = chat(BOB); val q = rows(c.id).single()
    assertTrue(properties(q).canBeReplied)
    request(TdApi.SendMessage().apply { chatId = c.id; replyTo = TdApi.InputMessageReplyToMessage(q.id, null, 0, ""); inputMessageContent = textInput("відповідь") })
    val r = transport.replies.single()!!
    assertEquals(listOf("a", BOB, "питання", "відповідь"), listOf(r.id, r.to, r.quote, transport.sent.single().third))
    val m = rows(c.id).first()
    assertEquals(q.id, (m.replyTo as TdApi.MessageReplyToMessage).messageId)
    assertEquals(q.id, (request(TdApi.GetRepliedMessage(c.id, m.id)) as TdApi.Message).id)
    // Відповідь на те, чого немає на пристрої, показує цитату
    act(action(body = "так", reply = Reply("невідоме", "alice@example.org", "давнє")))
    assertEquals("давнє", (rows(c.id).first().replyTo as TdApi.MessageReplyToMessage).quote!!.text.text)
    request(TdApi.Close()); open()
    assertEquals(q.id, (rows(c.id).first { it.isOutgoing }.replyTo as TdApi.MessageReplyToMessage).messageId)
  }

  @Test fun retractingForEveryone() {
    signIn(); receive(BOB, "a", "чуже"); val c = chat(BOB); val mine = sentByMe(c.id, "моє"); val id = transport.sent.last().second
    val foreign = rows(c.id).last()
    assertTrue(properties(mine).canBeDeletedForAllUsers); assertFalse(properties(foreign).canBeDeletedForAllUsers)
    request(TdApi.DeleteMessages(c.id, longArrayOf(mine.id, foreign.id), true))
    assertEquals(listOf(id), transport.actions.map { it.retracts })
    assertEquals(emptyList<String>(), history(c.id))
  }

  @Test fun incomingRetractionRemovesNotification() {
    signIn(); receive(BOB, "a", "секрет"); val c = chat(BOB); updates.clear()
    act(action(retracts = "a"))
    assertEquals(emptyList<String>(), history(c.id))
    assertEquals(1, seen<TdApi.UpdateNotificationGroup>().sumOf { it.removedNotificationIds.size })
    assertEquals(0, chat(BOB).unreadCount)
  }

  @Test fun roomUsesItsOwnNumbersAndModeration() {
    signIn(); val c = chat(ROOM)
    act(action(ROOM, nick = "bob", body = "спам", id = "x", number = "901"))
    val m = rows(c.id).first { textOf(it) == "спам" }
    request(TdApi.AddMessageReaction(c.id, m.id, TdApi.ReactionTypeEmoji("👎"), false, true))
    assertEquals("901", transport.actions.single().reactsTo)
    assertFalse("Звичайний учасник", properties(m).canBeDeletedForAllUsers)
    transport.listener.onOccupant(ROOM, Occupant("alice", "alice@example.org", Rank.ADMIN, true)); settle()
    assertTrue(properties(m).canBeDeletedForAllUsers)
    request(TdApi.DeleteMessages(c.id, longArrayOf(m.id), true))
    assertEquals(listOf("901"), transport.moderated)
    assertTrue("Зникає, коли оголосить кімната", "спам" in history(c.id))
    act(action(ROOM, retracts = "901", moderated = true))
    assertFalse("спам" in history(c.id))
  }

  // Файли

  private fun sourceFile(name: String, size: Int = 10) = File(directory, name).apply { writeBytes(ByteArray(size) { 7 }) }
  private fun sendFile(chatId: Long, content: TdApi.InputMessageContent) =
    request(TdApi.SendMessage().apply { this.chatId = chatId; inputMessageContent = content }) as TdApi.Message
  private fun document(file: TdApi.InputFile, caption: String = "") =
    TdApi.InputMessageDocument(TdApi.InputDocument(file, null, false), TdApi.FormattedText(caption, emptyArray()))

  @Test fun documentIsUploadedThenSentWithCaption() {
    signIn(); val c = chat("bob@example.org")
    val m = sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("звіт.pdf").path), "підпис"))
    assertTrue((m.content as TdApi.MessageDocument).document.document.remote.isUploadingActive)
    eventually("надсилання") { transport.sent.size == 2 }
    assertEquals(setOf("https://files.example.org/10/звіт.pdf", "підпис"), transport.sent.map { it.third }.toSet())
    val a = transport.attachments.filterNotNull().single()
    assertEquals("application/pdf", a.mime); assertEquals(10L, a.size)
    transport.sent.forEach { transport.listener.onAccepted(it.second) }; settle()
    val done = seen<TdApi.UpdateMessageSendSucceeded>().map { it.message.content }.filterIsInstance<TdApi.MessageDocument>().single()
    assertTrue(done.document.document.remote.isUploadingCompleted)
    assertEquals("звіт.pdf", done.document.fileName)
    assertTrue("Чужий файл не видаляється", File(directory, "звіт.pdf").exists())
  }

  private fun savedGifs() = (request(TdApi.GetSavedAnimations()) as TdApi.Animations).animations.toList()
  private fun gif(id: Int) = TdApi.InputMessageAnimation(TdApi.InputAnimation(TdApi.InputFileId(id), null, null, 0, 40, 30), null, false, false)

  @Test fun gifIsSavedOnTheDeviceAndSentAgain() {
    signIn(); val c = chat("bob@example.org")
    assertEquals(0, savedGifs().size)
    fun sendGif(name: String, fill: Byte): TdApi.MessageAnimation = sendFile(c.id, TdApi.InputMessageAnimation(
      TdApi.InputAnimation(TdApi.InputFileLocal(File(directory, name).apply { writeBytes(ByteArray(10) { fill }) }.path), null, null, 0, 40, 30), null, false, false)).content as TdApi.MessageAnimation
    val first = sendGif("a.gif", 1); val second = sendGif("b.gif", 2); val same = sendGif("c.gif", 1)
    eventually("надсилання") { transport.sent.size == 3 }
    for (m in listOf(first, second, same)) assertTrue(request(TdApi.AddSavedAnimation(TdApi.InputFileId(m.animation.animation.id))) is TdApi.Ok)
    val saved = savedGifs()
    assertEquals("Однакові не повторюються, останній перший", listOf("a.gif", "b.gif"), saved.map { it.fileName })
    assertEquals(saved.map { it.animation.id }, seen<TdApi.UpdateSavedAnimations>().last().animationIds.toList())
    assertEquals(40, saved[0].width); assertEquals("image/gif", saved[0].mimeType)
    // Не залежить ані від повідомлення, ані від початкового файлу
    request(TdApi.DeleteChatHistory(c.id, false, false)); File(directory, "a.gif").delete()
    request(TdApi.Close()); open(); settle()
    assertEquals(saved.map { it.animation.id }, savedGifs().map { it.animation.id })
    // Кожне надсилання вивантажує свій файл
    val before = transport.sent.size
    val sent = List(2) { sendFile(c.id, gif(saved[0].animation.id)).content as TdApi.MessageAnimation }
    assertEquals(3, (sent.map { it.animation.animation.id } + saved[0].animation.id).toSet().size)
    eventually("надсилання") { transport.sent.size == before + 2 }
    val path = saved[0].animation.local.path
    assertTrue(request(TdApi.RemoveSavedAnimation(TdApi.InputFileId(saved[0].animation.id))) is TdApi.Ok)
    assertEquals(listOf("b.gif"), savedGifs().map { it.fileName }); assertFalse(File(path).exists())
    assertTrue("Надіслане лишається", File(sent[0].animation.animation.local.path.ifEmpty { (request(TdApi.GetFile(sent[0].animation.animation.id)) as TdApi.File).local.path }).isFile)
    assertTrue(request(TdApi.RemoveSavedAnimation(TdApi.InputFileId(saved[0].animation.id))) is TdApi.Error)
  }

  @Test fun onlyGifsOnTheDeviceAreSaved() {
    signIn(); roster(BOB)
    receiveFile(BOB, "https://files.example.org/x/a.gif", "image/gif")
    val far = (seen<TdApi.UpdateNewMessage>().last().message.content as TdApi.MessageAnimation).animation.animation.id
    assertEquals("Download the GIF first", (request(TdApi.AddSavedAnimation(TdApi.InputFileId(far))) as TdApi.Error).message)
    val other = sendFile(chat(BOB).id, document(TdApi.InputFileLocal(sourceFile("a.txt").path))).content as TdApi.MessageDocument
    assertEquals("The file is not a GIF", (request(TdApi.AddSavedAnimation(TdApi.InputFileId(other.document.document.id))) as TdApi.Error).message)
    assertEquals(0, savedGifs().size)
  }

  @Test fun gifSentAsFilePlays() {
    signIn(); val c = chat(BOB)
    assertTrue(sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("a.gif").path))).content is TdApi.MessageAnimation)
    assertTrue(Gifs.isGif(true, 5, 1000)); assertFalse(Gifs.isGif(false, 5, 1000)); assertFalse(Gifs.isGif(true, 60, 1000)); assertFalse(Gifs.isGif(true, 5, 50L shl 20))
  }

  @Test fun generatedPhotoWaitsForInterface() {
    signIn(); val c = chat("bob@example.org")
    val m = sendFile(c.id, TdApi.InputMessagePhoto().apply { photo = TdApi.InputPhoto().apply { photo = TdApi.InputFileGenerated("/x/a.png", "photo0,,,1", 0); width = 40; height = 30 } })
    assertEquals(40, (m.content as TdApi.MessagePhoto).photo.sizes.single().width)
    assertEquals(0, transport.sent.size)
    val g = seen<TdApi.UpdateFileGenerationStart>().single()
    File(g.destinationPath).writeBytes(ByteArray(20) { 1 })
    request(TdApi.FinishFileGeneration(g.generationId, null))
    eventually("надсилання") { transport.sent.size == 1 }
    assertEquals(40, transport.attachments.single()!!.width)
  }

  @Test fun failedGenerationAndRefusalFailTheMessage() {
    signIn(); val c = chat("bob@example.org")
    sendFile(c.id, document(TdApi.InputFileGenerated("a.txt", "content://x", 0)))
    request(TdApi.FinishFileGeneration(seen<TdApi.UpdateFileGenerationStart>().single().generationId, TdApi.Error(1, "зламалося")))
    assertEquals("зламалося", seen<TdApi.UpdateMessageSendFailed>().single().error.message)
    sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("big.bin", 2000).path)))
    assertEquals("too large", seen<TdApi.UpdateMessageSendFailed>().last().error.message)
    assertEquals(0, transport.sent.size)
  }

  @Test fun uploadSurvivesOfflineAndRestart() {
    signIn(); val c = chat("bob@example.org")
    transport.listener.onOffline(null); settle()
    sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("a.txt").path)))
    request(TdApi.Close()); open()
    eventually("надсилання") { transport.sent.size == 1 }
    assertEquals("https://files.example.org/10/a.txt", transport.sent.single().third)
  }

  @Test fun brokenUploadIsRetried() {
    signIn(); val c = chat("bob@example.org")
    FakeWeb.broken = 1
    sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("a.txt").path)))
    eventually("надсилання") { transport.sent.size == 1 }
    assertEquals(0, seen<TdApi.UpdateMessageSendFailed>().size)
  }

  @Test fun slotWithoutAnswerIsNotAFailure() {
    signIn(); val c = chat("bob@example.org")
    // З'єднання вже мертве, але ще не помічене: відповіді не буде, а потім з'ясується, що ми не в мережі
    transport.silent = 1
    sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("a.txt").path)))
    transport.listener.onOffline(null); settle()
    transport.listener.onOnline(true)
    eventually("надсилання") { transport.sent.size == 1 }
    assertEquals(0, seen<TdApi.UpdateMessageSendFailed>().size)
  }

  @Test fun failureIsShownInChatList() {
    signIn(); val c = chat("bob@example.org")
    sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("big.bin", 2000).path)))
    assertTrue(seen<TdApi.UpdateChatLastMessage>().last().lastMessage!!.sendingState is TdApi.MessageSendingStateFailed)
  }

  private fun receiveFile(from: String, url: String, mime: String, id: String = "f1") {
    transport.listener.onMessage(ChatMessage(from, false, id, "", url, System.currentTimeMillis(), attachment = Attachment(url, Media.nameOf(url), mime, 5)))
    settle()
  }

  @Test fun incomingFileIsDownloadedOnRequest() {
    signIn(); roster("bob@example.org")
    val url = "https://files.example.org/x/%D0%BA%D1%96%D1%82.pdf"
    FakeWeb.files[url] = "кіт".toByteArray()
    receiveFile("bob@example.org", url, "application/pdf")
    val d = (seen<TdApi.UpdateNewMessage>().last().message.content as TdApi.MessageDocument).document
    assertEquals("кіт.pdf", d.fileName)
    assertEquals(0, FakeWeb.downloads.size)
    assertTrue((request(TdApi.DownloadFile(d.document.id, 1, 0, 0, false)) as TdApi.File).local.isDownloadingActive)
    eventually("завантаження") { (request(TdApi.GetFile(d.document.id)) as TdApi.File).local.isDownloadingCompleted }
    assertEquals("кіт", File((request(TdApi.GetFile(d.document.id)) as TdApi.File).local.path).readText())
    val c = chat("bob@example.org")
    assertEquals(1, (request(TdApi.SearchChatMessages(c.id, null, "", null, 0, 0, 20, TdApi.SearchMessagesFilterDocument())) as TdApi.FoundChatMessages).messages.size)
    val path = File((request(TdApi.GetFile(d.document.id)) as TdApi.File).local.path)
    request(TdApi.DeleteMessages(c.id, longArrayOf(c.lastMessage!!.id), false))
    assertFalse(path.exists())
  }

  @Test fun downloadsAreListed() {
    signIn(); roster(BOB)
    fun receive(name: String, mime: String): Int {
      val url = "https://files.example.org/x/$name"; FakeWeb.files[url] = name.toByteArray(); receiveFile(BOB, url, mime)
      val content = seen<TdApi.UpdateNewMessage>().last().message.content
      return when (content) { is TdApi.MessageDocument -> content.document.document.id; is TdApi.MessagePhoto -> content.photo.sizes.last().photo.id; else -> error("$content") }
    }
    fun list(active: Boolean = false, completed: Boolean = false) = request(TdApi.SearchFileDownloads("", active, completed, "", 100)) as TdApi.FoundFileDownloads
    val report = receive("report.pdf", "application/pdf"); val photo = receive("cat.jpg", "image/jpeg"); val lost = receive("lost.zip", "application/zip")
    FakeWeb.files.remove("https://files.example.org/x/lost.zip")
    assertEquals(0, list().files.size)
    for (id in listOf(report, photo, lost)) request(TdApi.DownloadFile(id, 1, 0, 0, false))
    eventually("завершення") { list(completed = true).files.size == 1 && list(active = true).files.singleOrNull()?.isPaused == true }
    assertEquals(setOf(report, lost), list().files.map { it.fileId }.toSet())
    assertEquals(report, seen<TdApi.UpdateFileDownload>().single { it.completeDate != 0 }.fileId)
    request(TdApi.Close()); open(); assertEquals(2, list().files.size)
    val path = File((request(TdApi.GetFile(report)) as TdApi.File).local.path)
    request(TdApi.RemoveFileFromDownloads(report, false)); assertTrue(path.exists()); assertEquals(lost, list().files.single().fileId)
    request(TdApi.RemoveAllFilesFromDownloads(false, false, false)); assertEquals(0, list().files.size)
  }

  @Test fun storageIsCountedAndCleaned() {
    signIn(); roster("bob@example.org")
    fun receive(name: String, mime: String): TdApi.File {
      val url = "https://files.example.org/x/$name"; FakeWeb.files[url] = name.toByteArray(); receiveFile("bob@example.org", url, mime)
      val id = when (val m = seen<TdApi.UpdateNewMessage>().last().message.content) { is TdApi.MessagePhoto -> m.photo.sizes.last().photo.id; else -> (m as TdApi.MessageDocument).document.document.id }
      request(TdApi.DownloadFile(id, 1, 0, 0, false))
      eventually("завантаження") { (request(TdApi.GetFile(id)) as TdApi.File).local.isDownloadingCompleted }
      return request(TdApi.GetFile(id)) as TdApi.File
    }
    val photo = receive("1.jpg", "image/jpeg"); val paper = receive("22.pdf", "application/pdf"); val c = chat("bob@example.org")
    val all = request(TdApi.GetStorageStatistics(0)) as TdApi.StorageStatistics
    assertEquals(11, all.size); assertEquals(c.id, all.byChat.single().chatId); assertEquals(2, all.byChat.single().byFileType.size)
    val fast = request(TdApi.GetStorageStatisticsFast()) as TdApi.StorageStatisticsFast
    assertEquals(11, fast.filesSize); assertEquals(2, fast.fileCount); assertTrue(fast.databaseSize > 0)
    fun clean(types: Array<TdApi.FileType>, chats: LongArray, except: LongArray) = request(TdApi.OptimizeStorage(0, 0, 0, 0, types, chats, except, false, 0)) as TdApi.StorageStatistics
    assertEquals(2, clean(emptyArray(), longArrayOf(), longArrayOf(c.id)).count)
    assertEquals(1, clean(arrayOf(TdApi.FileTypePhoto()), longArrayOf(c.id), longArrayOf()).count)
    assertFalse(File(photo.local.path).exists()); assertTrue(File(paper.local.path).exists())
    assertEquals(0, clean(emptyArray(), longArrayOf(), longArrayOf()).count); assertFalse(File(paper.local.path).exists())
    // Файл можна завантажити знову
    assertTrue((request(TdApi.GetFile(photo.id)) as TdApi.File).local.canBeDownloaded)
    request(TdApi.DownloadFile(photo.id, 1, 0, 0, false))
    eventually("повторне завантаження") { (request(TdApi.GetFile(photo.id)) as TdApi.File).local.isDownloadingCompleted }
  }

  @Test fun filesOfStrangersAreDownloadedOnlyOnRequest() {
    val bob = Device(BOB).publish(); signInEncrypted()
    val plain = File(directory, "p").apply { writeText("вміст") }; val sealed = File(directory, "s")
    fun photo(name: String): Int {
      val f = SealedFile.create().at("https://files.example.org/z/$name"); f.seal(plain, sealed); FakeWeb.files[f.url] = sealed.readBytes()
      act(bob.send(f.link))
      return (seen<TdApi.UpdateNewMessage>().last().message.content as TdApi.MessagePhoto).photo.sizes.last().photo.id
    }
    fun file(id: Int) = request(TdApi.GetFile(id)) as TdApi.File
    val first = photo("first.jpg")
    // Список чатів, сповіщення, вкладка медіа
    for (priority in listOf(1, 15, 31)) assertFalse((request(TdApi.DownloadFile(first, priority, 0, 0, false)) as TdApi.File).local.isDownloadingActive)
    send(chat(BOB).id, "привіт"); settle()
    assertFalse((request(TdApi.DownloadFile(first, 15, 0, 0, false)) as TdApi.File).local.isDownloadingActive)
    assertEquals(0, FakeWeb.downloads.size)
    request(TdApi.DownloadFile(first, 16, 0, 0, false)); eventually("завантаження") { file(first).local.isDownloadingCompleted }
    val second = photo("second.jpg"); roster(BOB)
    request(TdApi.DownloadFile(second, 15, 0, 0, false)); eventually("від контакту") { file(second).local.isDownloadingCompleted }
  }

  // Аватари

  @Test fun avatarAppearsOnceAndIsFetchedOnRequest() {
    signIn(); roster("bob@example.org")
    val c = chat("bob@example.org")
    transport.listener.onAvatar("bob@example.org", "pep:bob@example.org:abc", false)
    transport.listener.onAvatar("bob@example.org", "vcard:bob@example.org:abc", true)
    transport.listener.onAvatar("bob@example.org", "", true); settle()
    val photo = seen<TdApi.UpdateChatPhoto>().single { it.chatId == c.id }.photo!!
    request(TdApi.DownloadFile(photo.small.id, 1, 0, 0, false))
    eventually("аватар") { (request(TdApi.GetFile(photo.small.id)) as TdApi.File).local.isDownloadingCompleted }
    transport.listener.onAvatar("bob@example.org", "", false); settle()
    assertNull(seen<TdApi.UpdateChatPhoto>().last().photo)
  }

  @Test fun occupantsShowPhotosAnnouncedInTheRoom() {
    signIn(); chat(ROOM)
    fun photo(id: Long) = (request(TdApi.GetUser(id)) as TdApi.User).profilePhoto
    fun enter(nick: String, jid: String, avatar: String?) { transport.listener.onOccupant(ROOM, Occupant(nick, jid, Rank.MEMBER, true, avatar)); settle() }
    fun sender() = (seen<TdApi.UpdateNewMessage>().last().message.senderId as TdApi.MessageSenderUser).userId
    // Фото оголошено до першого повідомлення
    enter("carol", "carol@example.org", "abc")
    inRoom(ROOM, "carol", "від Керол", author = "carol@example.org")
    val carol = sender(); assertNotNull(photo(carol))
    // Адресу приховано, а повідомлення вже є
    inRoom(ROOM, "хтось", "від когось")
    val hidden = sender(); assertNull(photo(hidden))
    enter("хтось", "", "def")
    val file = photo(hidden)!!.small.id
    request(TdApi.DownloadFile(file, 1, 0, 0, false))
    eventually("аватар") { (request(TdApi.GetFile(file)) as TdApi.File).local.isDownloadingCompleted }
    val path = (request(TdApi.GetFile(file)) as TdApi.File).local.path
    assertEquals("vcard:$ROOM/хтось:def", File(path).readText())
    // Присутність без згадки про фото нічого не міняє, а нік, який зайняла інша людина, фото втрачає
    enter("хтось", "", null); assertNotNull(photo(hidden))
    transport.listener.onOccupantLeft(ROOM, "хтось"); enter("хтось", "", null); assertNull(photo(hidden))
    enter("carol", "carol@example.org", ""); assertNull(photo(carol))
    // Фото, якого сервер не віддає, поступається літері й не запитується знову
    enter("хтось", "", "private"); request(TdApi.DownloadFile(photo(hidden)!!.small.id, 1, 0, 0, false)); settle()
    assertNull(photo(hidden)); enter("хтось", "", "private"); assertNull(photo(hidden))
    // Контакт, який не показує нам статусу, фото напряму не надсилає
    transport.listener.onRoster(listOf(RosterItem("dora@example.org", "", false))); settle()
    enter("dora", "dora@example.org", "ghi"); inRoom(ROOM, "dora", "від Дори", author = "dora@example.org")
    assertNotNull(photo(sender()))
    // Контакт оголошує фото сам
    roster("bob@example.org"); transport.listener.onAvatar("bob@example.org", "pep:bob@example.org:own", false)
    enter("bob", "bob@example.org", "other"); inRoom(ROOM, "bob", "від боба", author = "bob@example.org")
    val f = photo(sender())!!.small.id
    request(TdApi.DownloadFile(f, 1, 0, 0, false))
    eventually("аватар") { (request(TdApi.GetFile(f)) as TdApi.File).local.isDownloadingCompleted }
    assertEquals("pep:bob@example.org:own", File((request(TdApi.GetFile(f)) as TdApi.File).local.path).readText())
  }

  // Групи

  private val ROOM = "team@rooms.example.org"
  private fun inRoom(room: String, nick: String, text: String, id: String = "r$text", author: String = "", live: Boolean = true, time: Long = clock()) {
    val number = (archive.size + 1).toString()
    archive.add(ChatMessage(room, false, id, number, text, time, true, isRoom = true, nick = nick, author = author))
    if (live) { transport.listener.onMessage(ChatMessage(room, false, id, number, text, System.currentTimeMillis(), isRoom = true, nick = nick, author = author)); settle() }
  }

  private fun databases() = directory.walk().filter { it.name.endsWith(".db") }.toList()

  @Test fun searchFindsPublicRooms() {
    signIn()
    fun find(query: String) = (request(TdApi.SearchPublicChats(query, null)) as TdApi.Chats).chatIds.map { request(TdApi.GetChat(it)) as TdApi.Chat }
    assertEquals(0, find("к").size)
    val found = find("кот")
    assertEquals(listOf("Про котів", "Котячі вісті"), found.map { it.title })
    assertEquals(listOf("Кімната"), find("team@").map { it.title })
    assertEquals(3, find("other.example.org").size)
    assertEquals("Той самий сервер питають раз", listOf("", "other.example.org"), transport.asked.toList())
    // Знайдене не з'являється у списку чатів, доки людина не приєднається
    assertTrue(found.all { c -> c.positions.all { it.order == 0L } })
    val (group, feed) = found
    assertTrue((request(TdApi.GetBasicGroup((group.type as TdApi.ChatTypeBasicGroup).basicGroupId)) as TdApi.BasicGroup).status is TdApi.ChatMemberStatusLeft)
    assertTrue((feed.type as TdApi.ChatTypeSupergroup).isChannel)
    assertEquals(0, transport.joins.size)
    request(TdApi.JoinChat(group.id))
    assertEquals(listOf("cats@rooms.example.org/alice"), transport.joins.toList())
    assertEquals(listOf("Котячі вісті"), find("кот").map { it.title })
    // Непотрібне зникає після перезапуску
    val store = Store(databases().single { it.name == "jabberx.db" })
    store.forgetFound()
    assertNull(store.peer("xmpp:pubsub.example.org?;node=cats")); assertNotNull(store.room(group.id))
    store.close()
  }

  // Дзвінки

  private val PHONE = "$BOB/phone"
  private fun signal(action: String, sid: String, vararg media: String, device: Int? = null, from: String = PHONE, outgoing: Boolean = false, millis: Long = System.currentTimeMillis()) {
    transport.listener.onMessage(ChatMessage(if (action == "accept") ME else from.substringBefore('/'), outgoing, "$action$sid", "", "", millis, delayed = millis < System.currentTimeMillis() - 1000, wantsReceipt = action == "propose",
      call = CallSignal(action, sid, from, media.toList(), device)))
    settle()
  }
  private fun jingle(action: String, sid: String, inner: String = "", from: String = PHONE, reason: String = ""): String? {
    var answer: String? = "none"
    transport.listener.onJingle(JingleRequest(from, action, sid, reason, JingleTest.parse("<jingle xmlns='${Jingle.NS}'>$inner</jingle>"))) { answer = it }
    settle()
    return answer
  }
  private fun engine(id: Int, type: String, vararg more: Pair<String, String>) =
    request(TdApi.SendCallSignalingData(id, org.json.JSONObject(mapOf("type" to type) + more).toString().toByteArray()))
  private fun toEngine() = seen<TdApi.UpdateNewCallSignalingData>().map { org.json.JSONObject(String(it.data)) }
  private fun callState() = seen<TdApi.UpdateCall>().last().call.state
  private fun calls(chatId: Long) = (request(TdApi.GetChatHistory(chatId, 0, 0, 50, false)) as TdApi.Messages).messages.mapNotNull { m -> (m.content as? TdApi.MessageCall)?.let { m to it } }
  private fun reasons(chatId: Long) = calls(chatId).map { (m, c) -> (if (m.isOutgoing) ">" else "<") + c.discardReason.javaClass.simpleName.removePrefix("CallDiscardReason") }

  @Test fun outgoingCall() {
    signIn(); roster(BOB); val c = chat(BOB)
    assertTrue((request(TdApi.GetUserFullInfo(c.id)) as TdApi.UserFullInfo).canBeCalled)
    val id = (request(TdApi.CreateCall(c.id, null, false)) as TdApi.CallId).id
    val (action, sid, to) = transport.signals.single()
    assertEquals("propose" to BOB, action to to)
    assertTrue(request(TdApi.CreateCall(c.id, null, false)) is TdApi.Error)
    signal("ringing", sid); assertTrue((callState() as TdApi.CallStatePending).isReceived)
    // Чужий відповісти за співрозмовника не може
    signal("proceed", sid, from = "eve@example.org/x"); assertTrue(callState() is TdApi.CallStatePending)
    signal("proceed", sid)
    val ready = callState() as TdApi.CallStateReady
    assertEquals(listOf(Calls.ENGINE), ready.protocol.libraryVersions.toList()); assertTrue(ready.customParameters, "stun:example.org:3478" in ready.customParameters.replace("\\", ""))
    engine(id, "ready"); engine(id, "offer", "sdp" to JingleTest.OFFER)
    engine(id, "candidate", "mid" to "0", "line" to JingleTest.CANDIDATE)
    assertEquals(listOf("session-initiate" to PHONE, "transport-info" to PHONE), transport.jingles.map { it.first to it.third })
    assertEquals(Calls.UNKNOWN, jingle("session-accept", sid, from = "$BOB/other"))
    assertNull(jingle("session-accept", sid, Jingle.contents(JingleTest.ANSWER, false)))
    assertEquals("answer", toEngine().single().getString("type"))
    engine(id, "connected"); request(TdApi.DiscardCall(id, false, "", 5, false, 0))
    assertTrue("<success/>" in transport.jingles.last().second); assertEquals("finish", transport.signals.last().first)
    assertTrue(callState() is TdApi.CallStateDiscarded); assertEquals(listOf(">HungUp"), reasons(c.id))
    assertEquals(1, (request(TdApi.SearchCallMessages("", 50, false)) as TdApi.FoundMessages).messages.size)
    assertEquals(0, (request(TdApi.SearchCallMessages("", 50, true)) as TdApi.FoundMessages).messages.size)
  }

  @Test fun incomingCall() {
    signIn(); roster(BOB); val c = chat(BOB)
    signal("propose", "s1", "audio"); signal("propose", "s1", "audio")
    assertEquals(listOf("ringing" to PHONE), transport.signals.map { it.first to it.third })
    val call = seen<TdApi.UpdateCall>().last().call; assertFalse(call.isOutgoing)
    // Інший дзвінок тим часом дістає відмову
    signal("propose", "s2", "audio", from = "$BOB/laptop"); assertEquals("reject", transport.signals.last().first)
    assertEquals(Calls.UNKNOWN, jingle("session-initiate", "s1", Jingle.contents(JingleTest.OFFER, true)))
    request(TdApi.AcceptCall(call.id, null)); assertEquals(listOf("accept" to ME, "proceed" to PHONE), transport.signals.takeLast(2).map { it.first to it.third })
    assertNull(jingle("session-initiate", "s1", Jingle.contents(JingleTest.OFFER, true)))
    assertTrue(callState() is TdApi.CallStateReady); assertEquals(0, toEngine().size)
    engine(call.id, "ready"); assertEquals("offer", toEngine().single().getString("type"))
    jingle("transport-info", "s1", Jingle.candidate("0", JingleTest.CANDIDATE, "abcd", "password")!!); assertEquals("candidate", toEngine().last().getString("type"))
    engine(call.id, "answer", "sdp" to JingleTest.ANSWER); assertEquals("session-accept", transport.jingles.single().first)
    engine(call.id, "connected")
    // Нові ключі без адрес: співрозмовник змінив мережу
    jingle("transport-info", "s1", Jingle.restart(JingleTest.OFFER.replace("abcd", "efgh")))
    assertEquals("offer", toEngine().last().getString("type")); assertTrue("a=ice-ufrag:efgh" in toEngine().last().getString("sdp"))
    jingle("session-terminate", "s1", reason = "success"); assertEquals(listOf("<HungUp", "<Missed"), reasons(c.id))
  }

  @Test fun missedAndForeignCalls() {
    signIn(); roster(BOB); val c = chat(BOB)
    signal("propose", "a", "audio"); signal("retract", "a"); assertEquals(listOf("<Missed"), reasons(c.id))
    assertEquals(1, (request(TdApi.GetChat(c.id)) as TdApi.Chat).unreadCount); assertTrue(seen<TdApi.UpdateNotificationGroup>().isNotEmpty())
    // Відповіли на іншому своєму пристрої
    signal("propose", "b", "audio"); signal("accept", "b", from = "$ME/desk", outgoing = true); assertEquals("<HungUp", reasons(c.id).first()); assertTrue(callState() is TdApi.CallStateDiscarded)
    // Подзвонили звідти самі
    signal("propose", "d", "audio", from = BOB, outgoing = true); assertEquals(">Missed", reasons(c.id).first())
    signal("proceed", "d"); assertEquals(">HungUp", reasons(c.id).first())
    // Незнайомець не дзвонить і не дізнається, що ми в мережі
    val before = transport.signals.size; signal("propose", "e", "audio", from = "eve@example.org/x")
    assertEquals(before, transport.signals.size); assertEquals(listOf("<Missed"), reasons(chat("eve@example.org").id))
    // Давня пропозиція з накопиченого: дзвонити запізно
    signal("propose", "f", "audio", millis = System.currentTimeMillis() - 600_000); assertTrue(callState() is TdApi.CallStateDiscarded); assertEquals(5, reasons(c.id).size + 1)
    assertTrue(request(TdApi.SetChatDraftMessage(c.id, null, null)) is TdApi.Ok)
  }

  @Test fun simultaneousCallsBecomeOne() {
    signIn(); roster(BOB); val c = chat(BOB)
    request(TdApi.CreateCall(c.id, null, false)); val mine = transport.signals.single().second
    signal("propose", "0$mine".take(36), "audio")
    val lost = mine > "0$mine".take(36)
    assertEquals(if (lost) listOf("propose", "retract", "ringing", "accept", "proceed") else listOf("propose"), transport.signals.map { it.first })
    signal("propose", "zzz", "audio"); assertFalse(transport.signals.any { it.second == "zzz" && it.first == "ringing" })
  }

  @Test fun callKeyIsSealed() {
    val bob = Device(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB)
    send(c.id, "привіт"); assertEquals("привіт", bob.read(transport.sealed.last()))
    // Дзвонимо ми: відбиток бачить лише пристрій, якому довіряють
    val id = (request(TdApi.CreateCall(c.id, null, false)) as TdApi.CallId).id; val sid = transport.signals.last().second
    signal("proceed", sid, device = bob.keys.device); engine(id, "ready"); engine(id, "offer", "sdp" to JingleTest.OFFER)
    val sent = JingleTest.parse("<jingle xmlns='${Jingle.NS}'>${transport.jingles.single().second}</jingle>")
    assertTrue(Jingle.isSealed(sent)); assertFalse(JingleTest.PRINT in transport.jingles.single().second)
    fun open(e: org.jivesoftware.smack.packet.StandardExtensionElement) = (bob.keys.open(ME, OmemoXml.read(e.getFirstElement("encrypted", OmemoXml.NS))!!) as Opened.Text).text
    assertTrue(JingleTest.PRINT in Jingle.sdp(sent, true, null, ::open))
    // Відкриту відповідь міг підставити сервер
    jingle("session-accept", sid, Jingle.contents(JingleTest.ANSWER, false))
    assertTrue("security-error" in transport.jingles.last().second); assertEquals(listOf(">Disconnected"), reasons(c.id))
    // Дзвонять нам
    signal("propose", "in", "audio"); val call = seen<TdApi.UpdateCall>().last().call; request(TdApi.AcceptCall(call.id, null)); val mine = transport.ownDevice!!
    fun seal(print: String) = OmemoXml.write(bob.keys.seal(print.toByteArray(), listOf(ME to mine))).toXML("").toString()
    jingle("session-initiate", "in", Jingle.contents(JingleTest.OFFER, true, ::seal)); engine(call.id, "ready")
    assertTrue(JingleTest.PRINT in toEngine().last { it.getString("type") == "offer" }.getString("sdp")); assertEquals(listOf("🔒"), (callState() as TdApi.CallStateReady).emojis.toList())
    engine(call.id, "answer", "sdp" to JingleTest.ANSWER); assertTrue(Jingle.isSealed(JingleTest.parse("<jingle xmlns='${Jingle.NS}'>${transport.jingles.last().second}</jingle>")))
  }

  @Test fun readMarksOfGroups() {
    val room = "private@rooms.example.org"
    signIn()
    val id = chat(room).id
    send(id, "перше")
    send(id, "друге")
    val (one, two) = transport.sent.map { it.second }
    transport.listener.onAccepted(one); transport.listener.onAccepted(two); settle()
    fun messages(id: Long) = (request(TdApi.GetChatHistory(id, 0, 0, 50, false)) as TdApi.Messages).messages.filter { it.content is TdApi.MessageText }
    fun mark(of: String, nick: String, author: String) {
      transport.listener.onMessage(ChatMessage(room, false, "m$nick$of", "", "", System.currentTimeMillis(), displayedId = of, isRoom = true, nick = nick, author = author)); settle()
    }
    fun readers(text: String) = (request(TdApi.GetMessageViewers(id, messages(id).first { textOf(it) == text }.id)) as TdApi.MessageViewers).viewers.size
    assertEquals(0, readers("перше"))
    mark(one, "bob", "bob@example.org")
    assertEquals(listOf(1, 0), listOf(readers("перше"), readers("друге")))
    mark(two, "bob", "bob@example.org"); mark(two, "eve", "eve@example.org")
    assertEquals(listOf(2, 2), listOf(readers("перше"), readers("друге")))
    assertEquals(seen<TdApi.UpdateChatReadOutbox>().last().lastReadOutboxMessageId, messages(id).maxOf { it.id })
    // Наше прочитання: номер дає кімната, а не відправник
    inRoom(room, "bob", "відповідь", author = "bob@example.org")
    assertEquals(emptyList<String>(), transport.displayed.toList())
    request(TdApi.ViewMessages(id, longArrayOf(messages(id).maxOf { it.id }), null, true))
    assertEquals(listOf(archive.last().archiveId), transport.displayed.toList())
    // На іншому нашому пристрої
    inRoom(room, "bob", "ще", author = "bob@example.org")
    mark(archive.last().archiveId, "alice", "alice@example.org")
    assertEquals(0, (request(TdApi.GetChat(id)) as TdApi.Chat).unreadCount)
    assertEquals(1, transport.displayed.size)
    // У відкритій групі про прочитане не повідомляють
    val open = chat(ROOM).id
    inRoom(ROOM, "bob", "усім")
    request(TdApi.ViewMessages(open, longArrayOf(messages(open).maxOf { it.id }), null, true))
    assertEquals(1, transport.displayed.size)
  }

  @Test fun joiningShowsGroupWithHistoryAndMembers() {
    inRoom(ROOM, "bob", "давнє", live = false)
    signIn()
    val c = chat(ROOM)
    assertTrue(c.id < 0 && c.type is TdApi.ChatTypeBasicGroup)
    assertEquals("Кімната", c.title)
    assertEquals(listOf("$ROOM/alice"), transport.joins)
    assertEquals(ROOM, transport.bookmarked.last().room)
    assertEquals(listOf("давнє"), history(c.id))
    assertEquals(0, chat(ROOM).unreadCount)
    val info = request(TdApi.GetBasicGroupFullInfo(-c.id)) as TdApi.BasicGroupFullInfo
    assertEquals(3, info.members.size)
    // Інтерфейс має знати групу раніше за чат, а учасника раніше за його повідомлення
    val first = updates.indexOfFirst { it is TdApi.UpdateBasicGroup && it.basicGroup.id == -c.id }
    assertTrue(first in 0 until updates.indexOfFirst { it is TdApi.UpdateNewChat && it.chat.id == c.id })
  }

  @Test fun roomMessagesKnowTheirAuthors() {
    signIn(); val c = chat(ROOM)
    inRoom(ROOM, "bob", "від боба"); inRoom(ROOM, "хтось", "від когось")
    val m = seen<TdApi.UpdateNewMessage>().map { it.message }.filter { it.content is TdApi.MessageText }
    val bob = chat("bob@example.org").id
    assertEquals(bob, (m[0].senderId as TdApi.MessageSenderUser).userId)
    val hidden = (m[1].senderId as TdApi.MessageSenderUser).userId
    assertEquals("хтось", (request(TdApi.GetUser(hidden)) as TdApi.User).firstName)
    assertEquals(2, chat(ROOM).unreadCount)
    assertEquals(c.id, seen<TdApi.UpdateNotificationGroup>().last().chatId)
    val g = seen<TdApi.UpdateNotificationGroup>().last()
    request(TdApi.RemoveNotificationGroup(g.notificationGroupId, Int.MAX_VALUE))
    assertEquals(c.id, seen<TdApi.UpdateNotificationGroup>().last().chatId)
    assertEquals(2, seen<TdApi.UpdateNotificationGroup>().last().removedNotificationIds.size)
  }

  @Test fun ownRoomMessageIsNotDuplicatedByItsEcho() {
    signIn(); val c = chat(ROOM)
    send(c.id, "привіт")
    val id = transport.sent.single().second
    inRoom(ROOM, "alice", "привіт", id = id)
    assertEquals(listOf("привіт"), history(c.id))
    assertNull(chat(ROOM).lastMessage!!.sendingState)
    // З іншого пристрою
    inRoom(ROOM, "alice", "ще", author = "alice@example.org")
    assertTrue(chat(ROOM).lastMessage!!.isOutgoing)
    assertEquals(0, chat(ROOM).unreadCount)
  }

  @Test fun missedRoomMessagesNotifyAfterReconnect() {
    signIn(); val c = chat(ROOM)
    inRoom(ROOM, "bob", "1")
    transport.listener.onOffline(null); settle()
    for (i in 2..150) inRoom(ROOM, "bob", "$i", live = false)
    transport.listener.onOnline(false); settle()
    assertEquals(2, transport.joins.size)
    assertEquals(150, chat(ROOM).unreadCount)
    assertEquals(listOf("150", "149"), history(c.id, limit = 2))
    // Загальний архів при цьому не змішується з архівом кімнати
    assertTrue(transport.queries.any { it.room == ROOM } && transport.queries.any { it.room == null })
  }

  @Test fun roomThatForgotUsIsRejoined() {
    signIn(); chat(ROOM)
    transport.isInside = false
    transport.listener.onOnline(true); settle()
    assertEquals(2, transport.joins.size)
  }

  @Test fun closedRoomRefusesAndLeavesNoChat() {
    signIn()
    val e = request(OpenJid("closed@rooms.example.org", "", false)) as TdApi.Error
    assertEquals("members only", e.message)
    assertEquals(0, (request(TdApi.GetChats(TdApi.ChatListMain(), 10)) as TdApi.Chats).chatIds.size)
    assertEquals(0, transport.bookmarked.size)
  }

  @Test fun takenNicknameGetsSuffix() {
    signIn(); chat("busy@rooms.example.org")
    assertEquals("busy@rooms.example.org/alice_", transport.joins.last())
  }

  @Test fun creatingGroupConfiguresAndInvites() {
    signIn(); roster("bob@example.org")
    val bob = chat("bob@example.org").id
    val created = request(TdApi.CreateNewBasicGroupChat(longArrayOf(bob), "Друзі", 0)) as TdApi.CreatedBasicGroupChat
    assertEquals("Друзі", transport.configured.first()["muc#roomconfig_roomname"])
    assertEquals(listOf("bob@example.org"), transport.invited)
    assertEquals(listOf("bob@example.org" to Rank.MEMBER), transport.ranks)
    assertTrue((request(TdApi.GetChat(created.chatId)) as TdApi.Chat).positions.single().order > 0)
  }

  @Test fun invitationFromContactJoinsButFromStrangerOnlyTells() {
    signIn(); roster("bob@example.org")
    transport.listener.onInvitation(ROOM, "bob@example.org", "", ""); settle()
    assertEquals(1, transport.joins.size)
    assertTrue(seen<TdApi.UpdateNotificationGroup>().isNotEmpty())
    transport.listener.onInvitation("spam@rooms.example.org", "mallory@example.org", "", ""); settle()
    assertEquals(1, transport.joins.size)
    assertTrue((chat("mallory@example.org").lastMessage!!.content as TdApi.MessageText).text.text.contains("spam@rooms"))
  }

  @Test fun invitationThroughRoomIsShownButDoesNotJoin() {
    signIn(); roster(BOB); val room = "new@rooms.example.org"
    fun invite(from: String = BOB) { transport.listener.onInvitation(room, from, "заходь", "пароль", isDirect = false); settle() }
    invite(); invite()
    val c = request(TdApi.GetChat(seen<TdApi.UpdateNewChat>().last().chat.id)) as TdApi.Chat
    assertEquals("new", c.title)
    assertEquals(0, transport.joins.size)
    assertTrue(c.positions.single().order > 0)
    assertEquals("The server of this chat says that $BOB invites you here: заходь", (c.lastMessage!!.content as TdApi.MessageCustomServiceAction).text)
    assertEquals("Повтор", 1, (request(TdApi.GetChatHistory(c.id, 0, 0, 50, false)) as TdApi.Messages).messages.size)
    assertTrue(seen<TdApi.UpdateNotificationGroup>().isNotEmpty())
    invite("$room/боб")
    assertEquals("Інше ім'я нічого не додає", 1, (request(TdApi.GetChatHistory(c.id, 0, 0, 50, false)) as TdApi.Messages).messages.size)
    request(TdApi.JoinChat(c.id)); settle()
    assertEquals(1, transport.joins.size)
    invite("mallory@example.org")
    assertEquals(1, transport.joins.size)
    assertNull("Підроблене ім'я не створює чату", updates.filterIsInstance<TdApi.UpdateNewChat>().find { it.chat.title == "mallory" })
  }

  @Test fun floodOfInvitationsIsLimited() {
    signIn(); roster(BOB); settle()
    val before = seen<TdApi.UpdateNewChat>().size
    repeat(60) { transport.listener.onInvitation("r$it@rooms.example.org", "$it@example.org", "я".repeat(5000), "", isDirect = false) }; settle()
    val chats = seen<TdApi.UpdateNewChat>().drop(before); assertEquals(Groups.MAX_INVITATIONS, chats.size)
    val text = ((request(TdApi.GetChat(chats.first().chat.id)) as TdApi.Chat).lastMessage!!.content as TdApi.MessageCustomServiceAction).text
    assertTrue(text.length < 400)
  }

  @Test fun roomDoesNotRenameAPersonWeTalkTo() {
    signIn(); chat(ROOM); val eve = "eve@example.org"
    fun nick(name: String) { transport.listener.onMessage(ChatMessage(ROOM, false, name, name, name, 1000L + name.length, true, isRoom = true, nick = name, author = eve)); settle() }
    nick("єва"); assertEquals("єва", chat(eve).title); nick("єва2"); assertEquals("єва2", chat(eve).title)
    receive(eve, "m1", "привіт"); nick("підробка"); assertEquals("єва2", chat(eve).title)
  }

  @Test fun authorOfOldMessageIsNotWhoeverHasTheNickNow() {
    signIn(); val room = chat(ROOM).id
    fun author(id: String, time: Long?) = ChatMessage(ROOM, false, id, id, id, time ?: System.currentTimeMillis(), time != null, isRoom = true, nick = "bob", author = "carol@example.org").let { m ->
      transport.listener.onMessage(m); settle()
      val found = (request(TdApi.GetChatHistory(room, 0, 0, 50, false)) as TdApi.Messages).messages.first { (it.content as? TdApi.MessageText)?.text?.text == id }
      (request(TdApi.GetUserFullInfo((found.senderId as TdApi.MessageSenderUser).userId)) as TdApi.UserFullInfo).bio!!.text
    }
    assertEquals("carol@example.org", author("старе", 1000))
    // У живому повідомленні автора називає присутність, а не відправник
    assertEquals("bob@example.org", author("нове", null))
  }

  @Test fun leavingAndBookmarksFromOtherDevices() {
    signIn(); val c = chat(ROOM)
    request(TdApi.LeaveChat(c.id))
    assertEquals(listOf(ROOM), transport.left)
    assertEquals(listOf(ROOM), transport.unbookmarked)
    assertTrue(request(TdApi.SendMessage().apply { chatId = c.id; inputMessageContent = TdApi.InputMessageText(TdApi.FormattedText("а", emptyArray()), null, true) }) is TdApi.Error)
    transport.listener.onBookmarks(listOf(Bookmark("new@rooms.example.org", "Нова", "alice", "", true)), false); settle()
    assertEquals("new@rooms.example.org/alice", transport.joins.last())
    transport.listener.onBookmarkRemoved("new@rooms.example.org"); settle()
    assertEquals("new@rooms.example.org", transport.left.last())
  }

  @Test fun creatorCanLeave() {
    signIn(); val c = chat(ROOM)
    val me = (request(TdApi.GetMe()) as TdApi.User).id
    request(TdApi.SetChatMemberStatus(c.id, TdApi.MessageSenderUser(me), TdApi.ChatMemberStatusCreator(false, false)))
    assertEquals(listOf(ROOM), transport.left)
    assertEquals(listOf(ROOM), transport.unbookmarked)
  }

  @Test fun emptyRoomHasFirstLine() {
    signIn()
    transport.listener.onBookmarks(listOf(Bookmark("new@rooms.example.org", "Нова", "alice", "", true)), false); settle()
    val c = chat("new@rooms.example.org")
    assertEquals("You joined the group", (c.lastMessage!!.content as TdApi.MessageCustomServiceAction).text)
    assertTrue(c.positions.single().order > 0)
    assertEquals(0, c.unreadCount)
  }

  /** Застосунок відкрили раніше, ніж ядро отримало параметри. */
  private fun folder(name: String, how: TdApi.ChatFolder.() -> Unit) = TdApi.ChatFolder(TdApi.ChatFolderName(TdApi.FormattedText(name, emptyArray()), false), null, -1, false,
    LongArray(0), LongArray(0), LongArray(0), false, false, false, false, false, false, false, false).apply(how)
  private fun chatsIn(id: Int) = (request(TdApi.GetChats(TdApi.ChatListFolder(id), 100)) as TdApi.Chats).chatIds.toList()
  /** Склад папки, який інтерфейс збирає з оновлень. */
  private fun shownIn(id: Int): Set<Long> {
    val result = HashMap<Long, Long>()
    fun put(chatId: Long, list: Array<TdApi.ChatPosition>) = list.forEach { p -> if ((p.list as? TdApi.ChatListFolder)?.chatFolderId == id) result[chatId] = p.order }
    for (u in updates) when (u) {
      is TdApi.UpdateNewChat -> put(u.chat.id, u.chat.positions)
      is TdApi.UpdateChatPosition -> put(u.chatId, arrayOf(u.position))
      is TdApi.UpdateChatLastMessage -> put(u.chatId, u.positions)
      is TdApi.UpdateChatDraftMessage -> put(u.chatId, u.positions)
    }
    return result.filterValues { it != 0L }.keys
  }

  @Test fun bookkeepingIsNotRefused() {
    signIn(); receive(BOB, "1", "а"); val b = chat(BOB).id
    assertTrue(request(TdApi.OpenMessageContent(b, rows(b).first().id)) is TdApi.Ok)
  }

  @Test fun foldersKeepTheirChats() {
    signIn(); roster(BOB); receive(BOB, "1", "а"); receive("carol@example.org", "2", "б"); receive("dave@example.org", "3", "в"); val room = chat(ROOM).id
    val b = chat(BOB).id; val c = chat("carol@example.org").id; val d = chat("dave@example.org").id
    val people = (request(TdApi.CreateChatFolder(folder("Люди") { includeContacts = true; includedChatIds = longArrayOf(c, 12345) })) as TdApi.ChatFolderInfo).id
    val groups = (request(TdApi.CreateChatFolder(folder("Групи") { includeGroups = true })) as TdApi.ChatFolderInfo).id
    val unread = (request(TdApi.CreateChatFolder(folder("Нові") { includeContacts = true; includeNonContacts = true; excludeRead = true; excludedChatIds = longArrayOf(d) })) as TdApi.ChatFolderInfo).id
    assertTrue(request(TdApi.CreateChatFolder(folder(" ") { includeGroups = true })) is TdApi.Error)
    fun check(id: Int, vararg expected: Long) { assertEquals(expected.toList(), chatsIn(id)); assertEquals(expected.toSet(), shownIn(id)) }
    check(people, c, b); check(groups, room); check(unread, c, b)
    fun counter(id: Int) = seen<TdApi.UpdateUnreadChatCount>().last { (it.chatList as? TdApi.ChatListFolder)?.chatFolderId == id }
    assertEquals(2, counter(unread).unreadCount); assertEquals(2, counter(people).totalCount)
    // Прочитане зникає, непрочитане повертається; порядок задає останнє повідомлення
    request(TdApi.ViewMessages(b, longArrayOf(rows(b).first().id), null, true)); check(unread, c); assertEquals(1, counter(unread).unreadCount)
    receive(BOB, "4", "ще"); check(unread, b, c); check(people, b, c)
    // Закріплення в папці не зачіпає головного списку й лишає чат у папці
    request(TdApi.ToggleChatIsPinned(TdApi.ChatListFolder(people), c, true)); check(people, c, b)
    assertFalse((request(TdApi.GetChat(c)) as TdApi.Chat).positions.first { it.list is TdApi.ChatListMain }.isPinned)
    request(TdApi.ToggleChatIsPinned(TdApi.ChatListFolder(people), c, false)); check(people, b, c)
    // Незнайомець став контактом, контакт перестав ним бути
    roster("dave@example.org"); check(people, d, c)
    request(TdApi.AddChatToList(room, TdApi.ChatListFolder(people))); assertEquals(setOf(room, c, d), shownIn(people))
    request(TdApi.ReadChatList(TdApi.ChatListFolder(people))); check(unread, b)
    // Усе переживає перезапуск, а вилучена папка порожніє
    request(TdApi.ReorderChatFolders(intArrayOf(unread, people, groups), 1)); request(TdApi.Close()); open()
    val list = seen<TdApi.UpdateChatFolders>().last(); assertEquals(listOf("Нові", "Люди", "Групи"), list.chatFolders.map { it.name.text.text }); assertEquals(1, list.mainChatListPosition)
    assertEquals(setOf(room, c, d), shownIn(people)); assertEquals("Groups", list.chatFolders.last().icon.name)
    request(TdApi.DeleteChatFolder(people, null)); assertEquals(emptySet<Long>(), shownIn(people)); assertEquals(2, seen<TdApi.UpdateChatFolders>().last().chatFolders.size)
    assertTrue(request(TdApi.GetChatFolder(people)) is TdApi.Error)
    assertEquals(listOf("Unread", "Personal", "Channels"), (request(TdApi.GetRecommendedChatFolders()) as TdApi.RecommendedChatFolders).chatFolders.map { it.folder.name.text.text })
  }

  @Test fun connectsWhenOnlineComesFirst() {
    signIn(); request(TdApi.Close())
    val count = transports.size
    open(TdApi.SetOption("online", TdApi.OptionValueBoolean(true)))
    assertEquals(count + 1, transports.size)
    assertTrue(seen<TdApi.UpdateConnectionState>().last().state is TdApi.ConnectionStateReady)
    receive(BOB, "a", "привіт"); send(chat(BOB).id, "так")
    assertEquals("так", transport.sent.single().third)
  }

  @Test fun roomSurvivesRestart() {
    signIn(); val c = chat(ROOM)
    inRoom(ROOM, "bob", "раз")
    request(TdApi.Close()); open()
    assertEquals(listOf("$ROOM/alice"), transport.joins)
    assertEquals(listOf("раз"), history(c.id))
    // Кімната з тим самим номером не стає контактом
    assertTrue(seen<TdApi.UpdateUser>().none { it.user.id < 0 })
  }

  @Test fun openGroupShowsItsFirstHistory() {
    signIn()
    val chat = (request(TdApi.SearchPublicChats("про кот", null)) as TdApi.Chats).chatIds.single()
    request(TdApi.OpenChat(chat))
    val room = "cats@rooms.example.org"
    archive.add(ChatMessage(room, false, "h1", "1", "старе", clock(), true, isRoom = true, nick = "bob"))
    request(TdApi.JoinChat(chat)); settle()
    assertEquals(listOf("старе"), seen<TdApi.UpdateNewMessage>().map { it.message }.filter { it.chatId == chat }.mapNotNull { (it.content as? TdApi.MessageText)?.text?.text })
  }

  @Test fun messageBeforeJoiningIsTakenFromArchive() {
    signIn(); val c = chat(ROOM); inRoom(ROOM, "bob", "раз")
    heldRoom = ROOM; request(TdApi.Close()); open()
    // Сервер досилає непідтверджене ще до входу в кімнату, коли невідомо, хто його автор
    inRoom(ROOM, "bob", "раннє"); assertEquals(listOf("раз"), history(c.id))
    heldRoom = ""; transport.listener.onOffline(null); transport.listener.onOnline(false); settle()
    assertEquals(listOf("раннє", "раз"), history(c.id)); assertEquals(2, chat(ROOM).unreadCount)
  }

  @Test fun firstLoginLoadsRecentSilently() {
    for (i in 1..250) archived(if (i % 2 == 0) "bob@example.org" else "carol@example.org", "$i")
    signIn(); settle()
    val bob = chat("bob@example.org")
    assertEquals("250", (bob.lastMessage!!.content as TdApi.MessageText).text.text)
    assertEquals(0, bob.unreadCount)
    assertEquals(0, seen<TdApi.UpdateNotificationGroup>().size)
    assertEquals(0, seen<TdApi.UpdateNewMessage>().size)
    assertEquals(125, (request(TdApi.GetChatHistory(bob.id, 0, 0, 1, false)) as TdApi.Messages).totalCount)
    assertEquals(0, transport.delivered.size)
    assertEquals(0, transport.displayed.size)
  }

  @Test fun missedMessagesArriveInOrderWithNotification() {
    signIn(); roster("bob@example.org")
    archived("bob@example.org", "a", live = true)
    transport.listener.onOffline(null); settle()
    for (i in 1..230) archived("bob@example.org", "$i")
    updates.clear()
    transport.listener.onOnline(false); settle()
    val c = chat("bob@example.org")
    assertEquals(231, c.unreadCount)
    assertEquals(listOf("230", "229", "228"), history(c.id, limit = 3))
    assertEquals(230, seen<TdApi.UpdateNewMessage>().size)
    assertEquals(231, seen<TdApi.UpdateNotificationGroup>().last().totalCount)
    assertEquals(231, transport.delivered.size)
    // Друге з'єднання нічого не додає
    updates.clear(); reconnect()
    assertEquals(0, seen<TdApi.UpdateNewMessage>().size)
    assertEquals(231, transport.delivered.size)
  }

  @Test fun readElsewhereDoesNotNotify() {
    signIn(); roster("bob@example.org")
    archived("bob@example.org", "a", live = true)
    transport.listener.onOffline(null); settle()
    archived("bob@example.org", "b")
    archived("bob@example.org", "", outgoing = true, id = "mark", displayed = "sb")
    updates.clear()
    transport.listener.onOnline(false); settle()
    assertEquals(0, chat("bob@example.org").unreadCount)
    assertTrue(seen<TdApi.UpdateNotificationGroup>().all { it.addedNotifications.isEmpty() })
    assertEquals(0, transport.displayed.size)
  }

  @Test fun otherDeviceMessages() {
    signIn()
    archived("bob@example.org", "питання", live = true)
    archived("bob@example.org", "відповідь з ноутбука", outgoing = true, live = true)
    val c = chat("bob@example.org")
    assertTrue(c.lastMessage!!.isOutgoing)
    assertEquals(0, c.unreadCount)
  }

  @Test fun orderSurvivesCoarseServerClock() {
    // Усі в ту саму секунду, і годинник сервера відстає від місцевого
    val second = System.currentTimeMillis() / 1000 * 1000 - 60_000
    for (i in 1..1200) archived("bob@example.org", "$i", time = second)
    signIn(); settle()
    val c = chat("bob@example.org")
    fun all(): List<String> {
      val result = ArrayList<String>(); var from = 0L
      while (true) {
        val page = (request(TdApi.GetChatHistory(c.id, from, 0, 100, false)) as TdApi.Messages).messages
        if (page.isEmpty()) return result
        result += page.map { (it.content as TdApi.MessageText).text.text }
        from = page.last().id
      }
    }
    assertEquals((1200 downTo 1).map { "$it" }, all())
    archived("bob@example.org", "1201", live = true, time = System.currentTimeMillis())
    transport.listener.onOffline(null); settle()
    for (i in 1202..1450) archived("bob@example.org", "$i", time = second + 1000)
    transport.listener.onOnline(false); settle()
    assertEquals((1450 downTo 1).map { "$it" }, all())
    assertEquals(250, chat("bob@example.org").unreadCount)
  }

  @Test fun olderHistoryLoadsOnScroll() {
    for (i in 1..1500) archived("bob@example.org", "$i")
    signIn(); settle()
    val c = chat("bob@example.org")
    val first = (request(TdApi.GetChatHistory(c.id, 0, 0, 100, false)) as TdApi.Messages)
    assertEquals(1000, first.totalCount)
    var from = 0L; val all = ArrayList<String>()
    while (true) {
      val page = (request(TdApi.GetChatHistory(c.id, from, 0, 100, false)) as TdApi.Messages).messages
      if (page.isEmpty()) break
      all += page.map { (it.content as TdApi.MessageText).text.text }
      from = page.last().id
    }
    assertEquals((1500 downTo 1).map { "$it" }, all)
    assertEquals(0, chat("bob@example.org").unreadCount)
    val asked = transport.queries.size
    request(TdApi.GetChatHistory(c.id, from, 0, 100, false))
    assertEquals("Повністю завантажений архів більше не запитується", asked, transport.queries.size)
  }

  @Test fun deletedDoesNotReturn() {
    for (i in 1..5) archived("bob@example.org", "$i")
    signIn(); settle()
    val c = chat("bob@example.org")
    // Номер в архіві для власного повідомлення стає відомим лише під час наступної синхронізації
    send(c.id, "зайве")
    val id = transport.sent.single().second
    transport.listener.onAccepted(id); settle()
    archived("bob@example.org", "зайве", outgoing = true, id = id, time = System.currentTimeMillis())
    archived("bob@example.org", "6", time = System.currentTimeMillis())
    request(TdApi.DeleteMessages(c.id, longArrayOf(chat("bob@example.org").lastMessage!!.id), false))
    reconnect()
    assertEquals(listOf("6", "5", "4", "3", "2", "1"), history(c.id))
    request(TdApi.DeleteChatHistory(c.id, false, false))
    assertEquals(emptyList<String>(), history(c.id))
    reconnect()
    assertEquals(emptyList<String>(), history(c.id))
  }

  @Test fun expiredAnchorFallsBackToTime() {
    for (i in 1..5) archived("bob@example.org", "$i")
    signIn(); settle()
    transport.listener.onOffline(null); settle()
    oldest = 5
    archived("carol@example.org", "давнє", time = System.currentTimeMillis() - 1_000_000)
    archived("bob@example.org", "6", time = System.currentTimeMillis())
    transport.listener.onOnline(false); settle()
    assertEquals(0, chat("carol@example.org").unreadCount)
    val c = chat("bob@example.org")
    assertEquals(listOf("6", "5", "4", "3", "2", "1"), history(c.id))
    assertEquals(1, c.unreadCount)
  }

  @Test fun deliveryAndReadMarks() {
    signIn(); roster("bob@example.org")
    val c = chat("bob@example.org")
    val sent = send(c.id, "раз")
    val id = transport.sent.single().second
    // Чужа позначка нічого не змінює
    archived("carol@example.org", "", id = "x", live = true, displayed = id)
    assertEquals(0, seen<UpdateMessageDelivered>().size)
    // Позначка випередила підтвердження сервера
    archived("bob@example.org", "", id = "r1", live = true, delivered = id)
    val ok = seen<TdApi.UpdateMessageSendSucceeded>().single()
    assertEquals(sent.id, ok.oldMessageId)
    assertEquals(ok.message.id, seen<UpdateMessageDelivered>().single().messageId)
    assertTrue(chat("bob@example.org").lastMessage!!.isDelivered)
    assertEquals(0, seen<TdApi.UpdateChatReadOutbox>().size)
    archived("bob@example.org", "", id = "r2", live = true, displayed = id)
    assertEquals(ok.message.id, seen<TdApi.UpdateChatReadOutbox>().single().lastReadOutboxMessageId)
  }

  @Test fun readingIsReportedOnceAndAfterReconnect() {
    signIn(); roster("bob@example.org")
    archived("bob@example.org", "a", live = true)
    archived("bob@example.org", "b", live = true)
    val c = chat("bob@example.org")
    assertEquals(0, transport.displayed.size)
    transport.listener.onOffline(null); settle()
    request(TdApi.OpenChat(c.id))
    request(TdApi.ViewMessages(c.id, longArrayOf(c.lastMessage!!.id), TdApi.MessageSourceChatHistory(), true))
    assertEquals(0, transport.displayed.size)
    transport.listener.onOnline(false); settle()
    assertEquals(listOf("sb"), transport.displayed.toList())
    reconnect()
    assertEquals(1, transport.displayed.size)
  }

  @Test fun strangersLearnNothing() {
    signIn()
    archived("eve@example.org", "a", live = true)
    val c = chat("eve@example.org")
    request(TdApi.ViewMessages(c.id, longArrayOf(c.lastMessage!!.id), TdApi.MessageSourceChatHistory(), true))
    assertEquals(0, transport.delivered.size)
    assertEquals(0, transport.displayed.size)
  }

  @Test fun acceptedBeforeKillIsNotSentTwice() {
    signIn()
    val c = chat("bob@example.org")
    send(c.id, "раз")
    val id = transport.sent.single().second
    archived("bob@example.org", "раз", outgoing = true, id = id, time = System.currentTimeMillis())
    request(TdApi.Close()); open(); settle()
    transport.listener.onOnline(false); settle()
    assertEquals(0, transport.sent.size)
    val m = (request(TdApi.GetChatHistory(c.id, 0, 0, 10, false)) as TdApi.Messages).messages.single()
    assertNull(m.sendingState)
  }

  @Test fun silentArchiveDoesNotBlockHistory() {
    signIn()
    val c = chat("bob@example.org")
    transport.isSilent = true
    var reply: TdApi.Object? = null
    CoreThread.post { session.handle(TdApi.GetChatHistory(c.id, 0, 0, 10, false)) { reply = it } }; settle()
    assertNull(reply)
    transport.listener.onOffline(null); settle()
    assertEquals(0, (reply as TdApi.Messages).messages.size)
  }

  @Test fun loginErrors() {
    assertEquals(401, (signIn(password = "wrong") as TdApi.Error).code)
    val certificate = signIn(certificate = "") as TdApi.Error
    assertEquals(SignIn.ERROR_CERTIFICATE, certificate.code)
    assertEquals("good", certificate.message)
    assertEquals(400, (request(SignIn("not an address", "secret", "", 0, "")) as TdApi.Error).code)
    assertTrue(signIn() is TdApi.Ok)
    assertTrue(seen<TdApi.UpdateAuthorizationState>().last().authorizationState is TdApi.AuthorizationStateReady)
    assertEquals("alice@example.org", transport.credentials.jid)
  }

  @Test fun incomingMessageAndReading() {
    signIn()
    receive("bob@example.org", "m1", "привіт")
    val chat = seen<TdApi.UpdateNewChat>().last().chat
    receive("bob@example.org", "m1", "привіт") // повтор тієї ж станзи
    assertEquals(listOf("привіт"), history(chat.id))
    assertEquals(1, seen<TdApi.UpdateUnreadMessageCount>().last().unreadCount)
    val added = seen<TdApi.UpdateNotificationGroup>().last()
    assertEquals(chat.id, added.chatId)
    assertEquals(1, added.addedNotifications.size)
    assertNotEquals(0L, added.notificationSoundId)

    val message = seen<TdApi.UpdateNewMessage>().last().message
    request(TdApi.ViewMessages(chat.id, longArrayOf(message.id), null, false))
    assertEquals("Незакритий чат не читається", 1, seen<TdApi.UpdateUnreadMessageCount>().last().unreadCount)
    request(TdApi.OpenChat(chat.id))
    request(TdApi.ViewMessages(chat.id, longArrayOf(message.id), null, false))
    assertEquals(0, seen<TdApi.UpdateUnreadMessageCount>().last().unreadCount)
    assertArrayEquals(intArrayOf(added.addedNotifications[0].id), seen<TdApi.UpdateNotificationGroup>().last().removedNotificationIds)
  }

  @Test fun mutedChatStaysSilent() {
    signIn()
    receive("bob@example.org", "m1", "1")
    val chat = seen<TdApi.UpdateNewChat>().last().chat
    val settings = chat.notificationSettings.apply { useDefaultMuteFor = false; muteFor = 3600 }
    request(TdApi.SetChatNotificationSettings(chat.id, settings))
    val before = seen<TdApi.UpdateNotificationGroup>().size
    receive("bob@example.org", "m2", "2")
    assertEquals(before, seen<TdApi.UpdateNotificationGroup>().size)
    assertEquals(0, seen<TdApi.UpdateUnreadMessageCount>().last().unreadUnmutedCount)
  }

  @Test fun sendingWaitsForServer() {
    signIn()
    val chat = request(OpenJid("bob@example.org", "", false)) as TdApi.Chat
    val sent = send(chat.id, "раз")
    assertTrue(sent.sendingState is TdApi.MessageSendingStatePending)
    assertEquals("bob@example.org", transport.sent.single().first)
    transport.listener.onAccepted(transport.sent.single().second); settle()
    val ok = seen<TdApi.UpdateMessageSendSucceeded>().single()
    assertEquals(sent.id, ok.oldMessageId)
    assertNull(ok.message.sendingState)
    assertEquals(ok.message.id, seen<TdApi.UpdateChatLastMessage>().last().lastMessage!!.id)
  }

  @Test fun offlineMessagesAreSentAfterReconnect() {
    signIn()
    val chat = request(OpenJid("bob@example.org", "", false)) as TdApi.Chat
    transport.listener.onOffline(null); settle()
    send(chat.id, "раз"); send(chat.id, "два")
    assertEquals(0, transport.sent.size)
    transport.listener.onOnline(false); settle()
    assertEquals(listOf("раз", "два"), transport.sent.map { it.third })
    // Повторне з'єднання не дублює те, що вже в черзі Smack
    transport.listener.onOnline(true); settle()
    assertEquals(2, transport.sent.size)
    // А станза, яка до черги не потрапила, надсилається знову
    transport.listener.onNotSent(transport.sent[1].second)
    transport.listener.onOnline(true); settle()
    assertEquals(listOf("раз", "два", "два"), transport.sent.map { it.third })
  }

  @Test fun rejectedMessageCanBeResent() {
    signIn()
    val chat = request(OpenJid("nobody@example.org", "", false)) as TdApi.Chat
    val sent = send(chat.id, "агов")
    transport.listener.onRejected(transport.sent.single().second, "service-unavailable"); settle()
    assertEquals("service-unavailable", seen<TdApi.UpdateMessageSendFailed>().single().error.message)
    request(TdApi.ResendMessages(chat.id, longArrayOf(sent.id), null, 0))
    assertEquals(2, transport.sent.size)
    assertEquals(listOf("агов"), history(chat.id))
  }

  @Test fun historyPaging() {
    signIn()
    val start = System.currentTimeMillis() - 100_000
    for (i in 1..10) receive("bob@example.org", "m$i", "$i", start + i * 1000)
    val chat = seen<TdApi.UpdateNewChat>().last().chat.id
    val ids = (request(TdApi.GetChatHistory(chat, 0, 0, 50, false)) as TdApi.Messages).messages.associate { (it.content as TdApi.MessageText).text.text to it.id }
    assertEquals(listOf("10", "9", "8"), history(chat, limit = 3))
    assertEquals(listOf("4", "3", "2"), history(chat, ids["5"]!!, 0, 3))
    assertEquals(listOf("5", "4", "3"), history(chat, ids["5"]!!, -1, 3))
    assertEquals(listOf("7", "6", "5", "4", "3"), history(chat, ids["5"]!!, -3, 5))
    val found = request(TdApi.SearchChatMessages(chat, null, "10", null, 0, 0, 20, null)) as TdApi.FoundChatMessages
    assertEquals(1, found.messages.size)
  }

  @Test fun searchInAllChatsIgnoresCase() {
    signIn()
    val time = System.currentTimeMillis() - 100_000
    receive("bob@example.org", "a", "Привіт, Боб", time)
    receive("carol@example.org", "b", "ще раз ПРИВІТ", time) // той самий час в іншому чаті
    receive("bob@example.org", "c", "інше", time + 1000)
    receive("carol@example.org", "d", "привіт", time + 2000)
    fun texts(m: Array<TdApi.Message>) = m.map { (it.content as TdApi.MessageText).text.text }
    val found = ArrayList<String>()
    var offset = ""
    do {
      val page = request(TdApi.SearchMessages(TdApi.ChatListMain(), "привіт", offset, 1, null, null, 0, 0)) as TdApi.FoundMessages
      found += texts(page.messages)
      offset = page.nextOffset
    } while (offset.isNotEmpty())
    assertEquals("привіт", found.first())
    assertEquals(setOf("Привіт, Боб", "ще раз ПРИВІТ", "привіт"), found.toSet())
    assertEquals(3, found.size)

    val bob = seen<TdApi.UpdateNewChat>().first { it.chat.title.startsWith("bob") }.chat.id
    val inChat = request(TdApi.SearchChatMessages(bob, null, "ПРИВІТ", null, 0, 0, 20, null)) as TdApi.FoundChatMessages
    assertEquals(listOf("Привіт, Боб"), texts(inChat.messages))
  }

  @Test fun lateMessageIsNotLostBehindReadMark() {
    signIn()
    val chat = request(OpenJid("bob@example.org", "", false)) as TdApi.Chat
    send(chat.id, "моє")
    receive("bob@example.org", "old", "написано раніше", System.currentTimeMillis() - 60_000)
    assertEquals(listOf("написано раніше", "моє"), history(chat.id))
    assertEquals(1, seen<TdApi.UpdateUnreadMessageCount>().last().unreadCount)
    assertTrue(seen<TdApi.UpdateNewMessage>().last().message.date <= System.currentTimeMillis() / 1000 - 59)
  }

  @Test fun rosterAndSubscription() {
    signIn()
    repeat(2) { transport.listener.onSubscriptionRequest("eve@example.org") }; settle()
    assertEquals(1, seen<TdApi.UpdateNewMessage>().size)
    val eve = seen<TdApi.UpdateNewChat>().last().chat
    assertTrue(eve.actionBar is TdApi.ChatActionBarReportAddBlock)
    assertEquals("Без згоди користувача дозвіл не дається", 0, transport.approved.size)
    request(TdApi.AddContact(eve.id, TdApi.ImportedContact("", "Eve", "", null), false))
    assertEquals(listOf("eve@example.org"), transport.approved.toList())
    assertEquals(listOf("eve@example.org"), transport.added.toList())
    transport.listener.onRoster(listOf(RosterItem("eve@example.org", "Eve", true), RosterItem("bob@example.org", "", true))); settle()
    assertEquals(2, (request(TdApi.GetContacts()) as TdApi.Users).totalCount)
    transport.listener.onRoster(listOf(RosterItem("bob@example.org", "Боб", true))); settle()
    assertEquals(1, (request(TdApi.GetContacts()) as TdApi.Users).totalCount)
    assertTrue(seen<TdApi.UpdateChatActionBar>().last().actionBar is TdApi.ChatActionBarReportAddBlock)
  }

  @Test fun everythingSurvivesRestart() {
    signIn()
    receive("bob@example.org", "m1", "до перезапуску")
    val chat = seen<TdApi.UpdateNewChat>().last().chat.id
    val pending = OpenJid("carol@example.org", "", false).let { request(it) as TdApi.Chat }
    transport.listener.onOffline(null); settle()
    send(pending.id, "у черзі")
    request(TdApi.Close())
    open()
    assertTrue(seen<TdApi.UpdateAuthorizationState>().last().authorizationState is TdApi.AuthorizationStateReady)
    assertEquals(listOf("до перезапуску"), history(chat))
    assertEquals(chat, seen<TdApi.UpdateActiveNotifications>().single().groups.single().chatId)
    assertEquals(listOf("у черзі"), transport.sent.map { it.third })
    // Інтерфейс має отримати користувача раніше за чат із ним
    for ((i, u) in updates.withIndex()) if (u is TdApi.UpdateNewChat) {
      assertTrue(updates.take(i).any { it is TdApi.UpdateUser && it.user.id == u.chat.id })
    }
  }

  @Test fun replyFromNotificationKeepsDraft() {
    signIn(); val c = chat(BOB)
    fun draft() = (request(TdApi.GetChat(c.id)) as TdApi.Chat).draftMessage?.let { ((it.content as TdApi.DraftMessageContentText).text).text }
    request(TdApi.SetChatDraftMessage(c.id, null, TdApi.DraftMessage(null, 0, TdApi.DraftMessageContentText(TdApi.FormattedText("чернетка", emptyArray()), null), 0, null)))
    transport.listener.onOffline(null); settle()
    request(TdApi.SendMessage().apply { chatId = c.id; inputMessageContent = TdApi.InputMessageText(TdApi.FormattedText("зі сповіщення", emptyArray()), null, false) })
    assertEquals("чернетка", draft())
    request(TdApi.Close()); open()
    assertEquals("чернетка", draft())
    send(c.id, "з поля вводу")
    assertNull(draft())
  }

  @Test fun previewChoiceOfChatIsRemembered() {
    signIn(); receive(BOB, "m1", "1")
    val c = chat(BOB)
    request(TdApi.SetChatNotificationSettings(c.id, c.notificationSettings.apply { useDefaultShowPreview = false; showPreview = false }))
    receive(BOB, "m2", "таємниця")
    fun shown() = (seen<TdApi.UpdateNotificationGroup>().last { it.chatId == c.id }.addedNotifications.last().type as TdApi.NotificationTypeNewMessage).showPreview
    assertFalse(shown())
    request(TdApi.Close()); open()
    val kept = chat(BOB).notificationSettings
    assertFalse(kept.useDefaultShowPreview); assertFalse(kept.showPreview)
    request(TdApi.SetChatNotificationSettings(c.id, kept.apply { useDefaultShowPreview = true }))
    receive(BOB, "m3", "3")
    assertTrue(shown())
  }

  @Test fun unsavedAccountCanSignInAgain() {
    Core.vault = object : PasswordVault {
      override fun encrypt(password: String): ByteArray = throw java.security.GeneralSecurityException("no key")
      override fun decrypt(data: ByteArray) = ""
    }
    assertEquals(500, (signIn() as TdApi.Error).code)
    assertTrue(transport.isClosed)
    Core.vault = PlainVault
    breakTable("account", true)
    assertEquals(500, (signIn() as TdApi.Error).code)
    assertTrue(transport.isClosed)
    breakTable("account", false)
    assertTrue(signIn() is TdApi.Ok)
    assertFalse(transport.isClosed)
  }

  @Test fun firstHistoryIsLoadedAgainIfItWasNotSaved() {
    for (i in 1..250) archived(BOB, "$i")
    isArchiveSilent = true; signIn()
    // Нове повідомлення не означає, що історію вже завантажено
    receive(BOB, "live", "нове")
    breakTable("messages", true)
    transport.isSilent = false; reconnect()
    breakTable("messages", false)
    isArchiveSilent = false
    request(TdApi.Close()); open()
    val c = chat(BOB)
    assertEquals(251, (request(TdApi.GetChatHistory(c.id, 0, 0, 1, false)) as TdApi.Messages).totalCount)
    assertEquals(listOf("нове", "250", "249"), history(c.id, limit = 3))
  }

  @Test fun fileCanBeAReply() {
    signIn(); receive(BOB, "a", "питання"); val c = chat(BOB); val q = rows(c.id).single()
    val to = TdApi.InputMessageReplyToMessage(q.id, null, 0, "")
    val m = request(TdApi.SendMessage().apply { chatId = c.id; replyTo = to; inputMessageContent = document(TdApi.InputFileLocal(sourceFile("a.pdf").path), "підпис") }) as TdApi.Message
    assertEquals(q.id, (m.replyTo as TdApi.MessageReplyToMessage).messageId)
    eventually("надсилання") { transport.sent.size == 2 }
    assertEquals("a", transport.replies[transport.attachments.indexOfFirst { it != null }]!!.id)
    assertNull("Підпис уже не відповідь", transport.replies[transport.attachments.indexOfFirst { it == null }])
    val album = request(TdApi.SendMessageAlbum().apply { chatId = c.id; replyTo = to; inputMessageContents = Array(2) { document(TdApi.InputFileLocal(sourceFile("$it.pdf").path)) } }) as TdApi.Messages
    assertEquals(listOf(true, false), album.messages.map { it.replyTo != null })
  }

  @Test fun searchInGroupByAuthor() {
    signIn(); val c = chat(ROOM)
    inRoom(ROOM, "bob", "привіт від боба", author = BOB); inRoom(ROOM, "carol", "привіт від керол", author = "carol@example.org")
    send(c.id, "привіт від мене")
    fun found(sender: TdApi.MessageSender?) = (request(TdApi.SearchChatMessages(c.id, null, "привіт", sender, 0, 0, 20, null)) as TdApi.FoundChatMessages).messages.map(::textOf)
    assertEquals(3, found(null).size)
    val bob = rows(c.id).first { textOf(it) == "привіт від боба" }.senderId
    assertEquals(listOf("привіт від боба"), found(bob))
    assertEquals(listOf("привіт від мене"), found(TdApi.MessageSenderUser((request(TdApi.GetMe()) as TdApi.User).id)))
    assertEquals(emptyList<String>(), found(TdApi.MessageSenderUser(1)))
  }

  @Test fun searchJoinsLiveAndArchivedWordsOfOnePerson() {
    signIn(); val c = chat(ROOM)
    inRoom(ROOM, "carol", "з архіву"); inRoom(ROOM, "dave", "давно пішов")
    transport.listener.onOccupant(ROOM, Occupant("carol", "carol@example.org", Rank.MEMBER, true)); settle()
    inRoom(ROOM, "carol", "наживо", author = "carol@example.org")
    fun found(sender: TdApi.MessageSender?) = (request(TdApi.SearchChatMessages(c.id, null, "", sender, 0, 0, 20, null)) as TdApi.FoundChatMessages).messages.map(::textOf)
    for (text in listOf("з архіву", "наживо")) assertEquals(listOf("наживо", "з архіву"), found(rows(c.id).first { textOf(it) == text }.senderId))
    val people = (request(TdApi.SearchChatMembers(c.id, "", 30, TdApi.ChatMembersFilterContacts())) as TdApi.ChatMembers).members.map { it.memberId }
    val dave = rows(c.id).first { textOf(it) == "давно пішов" }.senderId as TdApi.MessageSenderUser
    assertEquals(1, people.count { (it as TdApi.MessageSenderUser).userId == dave.userId })
    assertEquals(listOf("давно пішов"), found(dave))
    assertEquals("carol двічі", people.size, people.map { found(it) }.filter { it.isNotEmpty() }.toSet().size + people.count { found(it).isEmpty() })
    val mentioned = (request(TdApi.SearchChatMembers(c.id, "", 30, null)) as TdApi.ChatMembers).members
    assertTrue(mentioned.none { (it.memberId as TdApi.MessageSenderUser).userId == dave.userId })
  }

  @Test fun linksAreFound() {
    signIn(); val c = chat(BOB)
    receive(BOB, "a", "дивись https://example.org/a"); receive(BOB, "b", "о 12:30. Домовились"); receive(BOB, "c", "сайт example.com тут")
    send(c.id, "моє https://example.org/b")
    fun found(query: String, from: Long, limit: Int, sender: TdApi.MessageSender? = null) =
      request(TdApi.SearchChatMessages(c.id, null, query, sender, from, 0, limit, TdApi.SearchMessagesFilterUrl())) as TdApi.FoundChatMessages
    val first = found("", 0, 2)
    assertEquals(3, first.totalCount); assertEquals(2, first.messages.size)
    assertEquals(listOf("дивись https://example.org/a"), found("", first.nextFromMessageId, 2).messages.map(::textOf))
    assertEquals(listOf("сайт example.com тут"), found("САЙТ", 0, 20).messages.map(::textOf))
    assertEquals(2, found("", 0, 20, TdApi.MessageSenderUser(c.id)).messages.size)
    assertEquals(3, (request(TdApi.GetChatMessageCount(c.id, null, TdApi.SearchMessagesFilterUrl(), false)) as TdApi.Count).count)
  }

  @Test fun searchKnowsHowMuchIsFound() {
    signIn(); val c = chat(BOB)
    for (i in 1..45) receive(BOB, "m$i", if (i % 9 == 0) "інше $i" else "слово $i")
    var from = 0L
    val sizes = ArrayList<Int>()
    do {
      val page = request(TdApi.SearchChatMessages(c.id, null, "СЛОВО", null, from, 0, 20, null)) as TdApi.FoundChatMessages
      assertEquals(40, page.totalCount)
      sizes += page.messages.size; from = page.nextFromMessageId
    } while (from != 0L)
    assertEquals(40, sizes.sum())
  }

  @Test fun leavingIsNotUndoneByOldBookmark() {
    signIn(); val c = chat(ROOM)
    val saved = listOf(Bookmark(ROOM, "", "alice", "", true))
    keepsBookmarks = true
    request(TdApi.LeaveChat(c.id))
    val joins = transport.joins.size
    transport.listener.onBookmarks(saved, true); settle()
    assertEquals(joins, transport.joins.size)
    request(TdApi.Close()); open()
    keepsBookmarks = false
    transport.listener.onBookmarks(saved, true); settle()
    assertEquals(0, transport.joins.size)
    assertEquals(listOf(ROOM), transport.unbookmarked)
    // Прибрано; тепер така закладка означає, що людина повернулася з іншого пристрою
    transport.listener.onBookmarks(saved, false); settle()
    assertEquals(1, transport.joins.size)
  }

  @Test fun returningAfterUnfinishedLeavingSavesBookmark() {
    signIn(); val c = chat(ROOM)
    keepsBookmarks = true
    request(TdApi.LeaveChat(c.id))
    val saved = transport.bookmarked.size
    assertEquals(c.id, chat(ROOM).id)
    assertEquals(saved + 1, transport.bookmarked.size)
    transport.listener.onBookmarks(listOf(Bookmark(ROOM, "", "alice", "", true)), true); settle()
    assertEquals(1, transport.unbookmarked.size)
  }

  @Test fun unsavedAvatarCanBeRequestedAgain() {
    signIn(); roster(BOB); val c = chat(BOB)
    transport.listener.onAvatar(BOB, "pep:$BOB:abc", false); settle()
    val id = seen<TdApi.UpdateChatPhoto>().single { it.chatId == c.id }.photo!!.small.id
    fun file() = (request(TdApi.GetFile(id)) as TdApi.File).local
    val media = File(directory, "media").apply { deleteRecursively(); writeText("") }
    request(TdApi.DownloadFile(id, 1, 0, 0, false)); settle()
    assertFalse(file().isDownloadingActive); assertFalse(file().isDownloadingCompleted)
    media.delete()
    request(TdApi.DownloadFile(id, 1, 0, 0, false))
    eventually("аватар") { file().isDownloadingCompleted }
  }

  @Test fun unansweredArchiveQueryIsForgotten() {
    signIn(); val c = chat(BOB)
    transport.isSilent = true
    Account.archiveSeconds = 0.1
    try {
      request(TdApi.GetChatHistory(c.id, 0, 0, 10, false))
    } finally { Account.archiveSeconds = 30.0 }
    assertEquals(transport.queries.last().id, transport.forgotten.single())
  }

  @Test fun bigTablesAreReadByIndex() {
    val store = Store(File(directory, "plan.db"))
    val search = store.plan("SELECT * FROM messages WHERE (id<5 OR (id=5 AND chat_id<5)) AND date>=0 ORDER BY id DESC, chat_id DESC")
    assertTrue("$search", search.any { "messages_time" in it } && search.none { "TEMP B-TREE" in it })
    val path = store.plan("SELECT 1 FROM files WHERE path='x' AND id<>1")
    assertTrue("$path", path.any { "files_path" in it })
    store.close()
  }

  @Test fun filesAreFoundByName() {
    signIn(); val c = chat(BOB)
    sendFile(c.id, document(TdApi.InputFileLocal(sourceFile("Звіт.pdf").path)))
    val found = request(TdApi.SearchMessages(TdApi.ChatListMain(), "звіт", "", 10, null, null, 0, 0)) as TdApi.FoundMessages
    assertEquals(1, found.messages.size)
  }

  @Test fun contactsAreOfferedOnceAndListed() {
    signIn(); receive(BOB, "m", "привіт")
    val carol = "carol@example.org"
    fun order(jid: String) = chat(jid).positions.firstOrNull { it.list is TdApi.ChatListMain }?.order ?: 0L
    roster(BOB, carol)
    assertEquals(1, seen<UpdateContactsFound>().single().count)
    assertEquals(0L, order(carol))
    request(SetShowContacts(true))
    assertTrue(order(carol) in 1 until order(BOB))
    // Новий контакт з'являється сам, а прибраний людиною не повертається
    request(TdApi.DeleteChatHistory(chat(carol).id, true, false))
    roster(BOB, carol, "dave@example.org")
    assertEquals(0L, order(carol)); assertTrue(order("dave@example.org") > 0)
    request(TdApi.Close()); open(); roster(BOB, carol, "dave@example.org")
    assertEquals(0, seen<UpdateContactsFound>().size)
    assertTrue(order("dave@example.org") > 0)
    // Доданий самою людиною теж
    val erin = chat("erin@example.org").id
    request(TdApi.AddContact(erin, TdApi.ImportedContact("", "Ерін", "", TdApi.FormattedText("", emptyArray())), false))
    assertTrue(order("erin@example.org") > 0)
    request(SetShowContacts(false))
    assertEquals(0L, order("dave@example.org")); assertTrue(order(BOB) > 0)
    assertFalse((request(GetXmppSettings()) as XmppSettings).showsContacts)
  }

  /** Копія у вигляді, який створює monocles: числа й порожні значення не взяті в лапки, ключ виведено давнім способом. */
  private fun oldBackup(d: Device, owner: String, password: String, messages: List<Map<String, Any?>>): File {
    val rows = org.json.JSONArray()
    fun add(table: String, vararg v: Pair<String, Any?>) { rows.put(org.json.JSONObject().put("table", table).put("values", org.json.JSONObject().also { o -> v.forEach { (k, x) -> o.put(k, x ?: org.json.JSONObject.NULL) } })) }
    val copy = d.keys.copy()
    fun text(b: ByteArray) = android.util.Base64.encodeToString(b, android.util.Base64.DEFAULT)
    add("accounts", "uuid" to "acc", "username" to "alice", "keys" to "{\"axolotl_reg_id\":\"${copy.device}\"}")
    add("conversations", "uuid" to "cb", "contactJid" to BOB, "mode" to 0); add("conversations", "uuid" to "cr", "contactJid" to "lost@rooms.example.org", "mode" to 1)
    messages.forEach { m -> add("messages", *(mapOf("conversationUuid" to "cb", "type" to 0, "encryption" to 5, "status" to 0, "errorMsg" to null) + m).toList().toTypedArray()) }
    copy.preKeys.forEach { (id, r) -> add("prekeys", "id" to id, "key" to text(r)) }; copy.signed.forEach { (id, r) -> add("signed_prekeys", "id" to id, "key" to text(r)) }
    copy.sessions.forEach { add("sessions", "name" to it.jid, "device_id" to it.device, "key" to text(it.record)) }
    add("identities", "name" to ME, "ownkey" to 1, "key" to text(copy.identity)); add("identities", "name" to BOB, "ownkey" to 0, "key" to text(byteArrayOf(5)))
    val iv = ByteArray(12) { 1 }; val salt = ByteArray(16) { 2 }
    val key = javax.crypto.SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(javax.crypto.spec.PBEKeySpec(password.toCharArray(), salt, 1024, 128)).encoded
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply { init(1, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv)) }
    val zipped = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write(rows.toString().toByteArray()) } }.toByteArray()
    return File(directory, "copy.ceb").apply { java.io.DataOutputStream(outputStream()).use { it.writeInt(2); it.writeUTF("monocles chat"); it.writeUTF(owner); it.writeLong(System.currentTimeMillis()); it.write(iv); it.write(salt); it.write(cipher.doFinal(zipped)) } }
  }
  private fun put(m: ChatMessage) = archive.add(m.copy(delayed = true))

  @Test fun identityFromBackupIsNotKeptInTheOpen() {
    val plain = Core.vault
    Core.vault = object : PasswordVault {
      override fun encrypt(password: String) = password.reversed().toByteArray()
      override fun decrypt(data: ByteArray) = String(data).reversed()
    }
    try {
      val store = Store(File(directory, "old-keys.db")); val raw = android.database.sqlite.SQLiteDatabase.openDatabase(File(directory, "old-keys.db").path, null, 0); val secret = ByteArray(40) { (it + 1).toByte() }; val kind = Store.OldKind.IDENTITY
      fun saved() = raw.rawQuery("SELECT record FROM omemo_old WHERE kind=0", null).use { it.moveToFirst(); it.getBlob(0) }
      // Запис попередньої версії шифрується під час першого читання
      raw.execSQL("INSERT INTO omemo_old VALUES(7,0,'',0,?)", arrayOf<Any>(secret))
      assertArrayEquals(secret, store.oldRecords().single().data); assertArrayEquals(secret, saved())
      assertArrayEquals(secret, store.oldKey(7, kind, "", 0)); assertFalse(saved().contentEquals(secret))
      assertArrayEquals(secret, store.oldKey(7, kind, "", 0)); assertArrayEquals(secret, store.oldRecords().single().data)
      raw.close()
    } finally { Core.vault = plain }
  }

  @Test fun backupOpensWhatOtherClientReceived() {
    val old = Device(ME, "old").publish(); val bob = Device(BOB).publish()
    // Усе це надіслано ще до входу в JabberX, лише старому пристрою
    val first = bob.send("давнє", "a", "1", millis = clock()); old.keys.open(BOB, first.sealed!!)
    put(first); archive.add(0, ChatMessage(BOB, false, "g", "0", "", first.millis - 20000, true, sealed = Sealed(0, emptyList(), ByteArray(0), "x".toByteArray(), isPgp = true)))
    val file = oldBackup(old, ME, "пароль", listOf(
      mapOf("uuid" to "u1", "remoteMsgId" to "a", "serverMsgId" to "1", "timeSent" to first.millis, "body" to "давнє"),
      mapOf("uuid" to "u2", "status" to 8, "encryption" to 0, "serverMsgId" to null, "timeSent" to first.millis - 5000, "body" to "моє відкрите"),
      mapOf("uuid" to "u3", "type" to 2, "remoteMsgId" to "f", "timeSent" to first.millis - 9000, "body" to "https://files.example.org/x/a.pdf|77|0|0|0"),
      mapOf("uuid" to "u4", "encryption" to 7, "timeSent" to first.millis, "body" to "зіпсоване"), mapOf("uuid" to "u6", "encryption" to 3, "remoteMsgId" to "g", "timeSent" to first.millis - 20000, "body" to "з OpenPGP"), mapOf("uuid" to "u5", "conversationUuid" to "cr", "counterpart" to "lost@rooms.example.org/x", "timeSent" to first.millis, "body" to "група")))
    put(bob.send("після копії 1", "b", "2", millis = clock())); put(bob.send("після копії 2", "c", "3", millis = clock()))
    signInEncrypted(); roster(BOB); val c = chat(BOB)
    fun texts() = rows(c.id).map { (it.content as? TdApi.MessageText)?.text?.text ?: it.content.javaClass.simpleName }
    assertEquals(listOf(Omemo.UNREADABLE, Pgp.NO_KEY), texts().distinct())
    assertEquals(ImportBackup.ERROR_PASSPHRASE, (request(ImportBackup(file.path, "не той")) as TdApi.Error).code)
    val result = request(ImportBackup(file.path, "пароль")) as BackupResult
    assertTrue(result.hasKeys); assertEquals(1, result.missingGroups); assertEquals(4, result.messages)
    eventually("нові повідомлення відкрито") { texts().first() == "після копії 2" }
    assertEquals(listOf("після копії 2", "після копії 1", "давнє", "моє відкрите", "MessageDocument", "з OpenPGP"), texts())
    assertTrue(rows(c.id)[3].isOutgoing)
    // Вдруге нічого не подвоюється, а відкрите лишається відкритим
    assertEquals(0, (request(ImportBackup(file.path, "пароль")) as BackupResult).messages); assertEquals(6, texts().size)
    // Досі пише лише старому пристрою
    transport.listener.onMessage(bob.keys.let { bob.send("щойно", "d", "4", sealed = it.seal("щойно".toByteArray(), listOf(ME to old.keys.device))) }); settle()
    assertEquals("щойно", texts().first())
    // Старий пристрій і далі сам собі господар: від його імені нічого не публікується
    assertEquals("щойно ще", old.keys.open(BOB, bob.keys.seal("щойно ще".toByteArray(), listOf(ME to old.keys.device))).let { (it as Opened.Text).text })
  }

  /** Перекладає записи, зроблені нашою копією, у назви monocles. */
  private fun monoclesRows(d: PqDevice) = d.keys.copy().mapNotNull { r ->
    fun row(table: String, vararg v: Pair<String, Any?>) = table to (v.toMap() + ("account" to "a") + ("key" to Backup.encode(r.data)))
    when (r.kind) {
      Store.OldKind.PQ_IDENTITY -> row("identities", "name" to "$ME\u0000omemo2-own", "ownkey" to 1)
      Store.OldKind.PQ_PRE -> row("omemo2_prekeys", "id" to r.id); Store.OldKind.PQ_SIGNED -> row("omemo2_signed_prekeys", "id" to r.id)
      Store.OldKind.PQ_KEM -> row("kyber_prekeys", "id" to r.id); Store.OldKind.PQ_SESSION -> row("omemo2_sessions", "name" to r.name, "device_id" to r.id)
      else -> null
    }
  }

  @Test fun backupBringsAttachments() {
    val file = File(directory, "files.ceb")
    val bytes = ByteArray(5000) { it.toByte() }
    Backup.save(file, ME, "пароль", false) { write ->
      write("conversations", mapOf("uuid" to "c", "contactJid" to BOB, "mode" to 0))
      for (n in 1..3) write("messages", mapOf("conversationUuid" to "c", "uuid" to "u$n", "type" to 1, "status" to 0, "encryption" to 0, "timeSent" to clock(), "oob" to 1,
        "remoteMsgId" to "f$n", "body" to "https://files.example.org/$n.bin|5000", "relativeFilePath" to "\${FILES}/$n.bin"))
      fun part(n: Int, number: Int, from: Int, to: Int) = write("files", mapOf("path" to "\${FILES}/$n.bin", "sequence" to number, "content" to Backup.encode(bytes.copyOfRange(from, to))))
      part(1, 0, 0, 4000); part(1, 1, 4000, 5000)
      // Обірваний, зайвий і неповний
      part(2, 0, 0, 4000); write("files", mapOf("path" to "\${FILES}/2.bin", "truncated" to true))
      part(9, 0, 0, 100); part(3, 1, 0, 100)
    }
    signIn(); roster(BOB)
    val result = request(ImportBackup(file.path, "пароль")) as BackupResult
    assertEquals(listOf(3, 1), listOf(result.messages, result.files))
    val found = (request(TdApi.GetChatHistory(chat(BOB).id, 0, 0, 50, false)) as TdApi.Messages).messages.map { (it.content as TdApi.MessageDocument).document }.associateBy { it.fileName }
    val saved = found.getValue("1.bin").document.local
    assertTrue(saved.isDownloadingCompleted); assertArrayEquals(bytes, File(saved.path).readBytes())
    for (n in 2..3) assertFalse(found.getValue("$n.bin").document.local.isDownloadingCompleted)
    assertEquals(0, File(saved.path).parentFile!!.listFiles()!!.count { it.name.endsWith(".part") })
    (request(ImportBackup(file.path, "пароль")) as BackupResult).let { assertEquals(listOf(0, 0), listOf(it.messages, it.files)) }
  }

  /** Надіслане самим monocles: тіло порожнє, посилання з ключем лише у fileParams, а вміст файлу йде перед повідомленням. */
  @Test fun backupBringsSentAttachments() {
    val file = File(directory, "sent.ceb"); val path = "\${FILES}/media/a.jpg"
    val url = "aesgcm://files.example.org/a.jpg#" + "ab".repeat(44)
    Backup.save(file, ME, "пароль", false) { write ->
      write("files", mapOf("path" to path, "sequence" to 0, "content" to Backup.encode(ByteArray(900))))
      write("conversations", mapOf("uuid" to "c", "contactJid" to BOB, "mode" to 0))
      write("messages", mapOf("conversationUuid" to "c", "uuid" to "u", "type" to 1, "status" to 7, "encryption" to 5, "timeSent" to clock(), "oob" to 0,
        "fileParams" to "$url|900|120|80", "relativeFilePath" to path))
      // Ще не вивантажене: посилання немає
      write("messages", mapOf("conversationUuid" to "c", "uuid" to "v", "type" to 1, "status" to 7, "encryption" to 5, "timeSent" to clock(), "fileParams" to "900|120|80", "relativeFilePath" to "b"))
    }
    signIn(); roster(BOB)
    assertEquals(listOf(1, 1), (request(ImportBackup(file.path, "пароль")) as BackupResult).let { listOf(it.messages, it.files) })
    val m = (request(TdApi.GetChatHistory(chat(BOB).id, 0, 0, 50, false)) as TdApi.Messages).messages.single(); assertTrue(m.isOutgoing)
    val size = (m.content as TdApi.MessagePhoto).photo.sizes.last()
    assertEquals(listOf(120, 80), listOf(size.width, size.height)); assertTrue(size.photo.local.isDownloadingCompleted)
  }

  @Test fun monoclesBackupBringsPostQuantumKeys() {
    val old = PqDevice(ME, "old").publish(); val classic = Device(ME, "classic"); classic.keys.refill(); val bob = PqDevice(BOB).publish()
    // Перше monocles встиг прочитати, решту надіслано після копії
    val first = bob.say("давнє", "a", "1").copy(millis = clock()); old.keys.open(BOB, ME, first.sealed!!, first.millis)
    val file = File(directory, "m.ceb"); val copy = classic.keys.copy()
    Backup.save(file, ME, "пароль", false) { write ->
      write("accounts", mapOf("uuid" to "a", "username" to "alice", "keys" to "{\"axolotl_reg_id\":\"${old.keys.device}\"}"))
      write("conversations", mapOf("uuid" to "c", "contactJid" to BOB, "mode" to 0))
      write("messages", mapOf("uuid" to "u", "conversationUuid" to "c", "type" to 0, "encryption" to 8, "status" to 0, "remoteMsgId" to "a", "serverMsgId" to "1", "timeSent" to first.millis, "body" to "давнє"))
      write("identities", mapOf("name" to ME, "ownkey" to 1, "key" to Backup.encode(copy.identity)))
      monoclesRows(old).forEach { (table, row) -> write(table, row) }
    }
    put(first); put(bob.say("після копії", "b", "2").copy(millis = clock()))
    // Особистість звичайного OMEMO не сплутано з постквантовою
    assertArrayEquals(copy.identity, Backup.open(file, "пароль", ME).contents.keys!!.identity)
    signInEncrypted(); roster(BOB); val c = chat(BOB)
    assertTrue((request(ImportBackup(file.path, "пароль")) as BackupResult).hasKeys)
    eventually("відкрито ключами з копії") { history(c.id).firstOrNull() == "після копії" }
    assertEquals(listOf("після копії", "давнє"), history(c.id).filter { it != Omemo.UNREADABLE })
  }

  @Test fun recoveryKeyOpensBackup() {
    // Ключ і файл за тим самим правилом, що й у monocles: HKDF-SHA256 із сіллю файлу й адресою
    val secret = ByteArray(32) { (it * 7).toByte() }; val salt = ByteArray(16) { 3 }; val iv = ByteArray(12) { 4 }
    fun mac(k: ByteArray, d: ByteArray) = javax.crypto.Mac.getInstance("HmacSHA256").apply { init(javax.crypto.spec.SecretKeySpec(k, "HmacSHA256")) }.doFinal(d)
    val key = mac(mac(salt, secret), "monocles-backup-v5\u0000$ME".toByteArray() + 1)
    val zipped = java.io.ByteArrayOutputStream().also { o -> java.util.zip.GZIPOutputStream(o).use { it.write("[]".toByteArray()) } }.toByteArray()
    val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply { init(1, javax.crypto.spec.SecretKeySpec(key, "AES"), javax.crypto.spec.GCMParameterSpec(128, iv)) }
    val file = File(directory, "r.ceb")
    java.io.DataOutputStream(file.outputStream()).use { it.writeInt(5); it.writeUTF("monocles"); it.writeUTF(ME); it.writeLong(1); it.write(iv); it.write(salt); it.writeByte(1); it.write(cipher.doFinal(zipped)) }
    val text = PgpCrypto.hex(secret)
    assertNull(Backup.open(file, text.chunked(4).joinToString(" ").uppercase(), ME).contents.keys)
    for (wrong in listOf("пароль", text.drop(1), "0$text".take(64))) try { Backup.open(file, wrong, ME); fail() } catch (_: Backup.WrongPassphrase) { }
  }

  @Test fun fullCopyKeepsEveryKey() {
    val bob = PqDevice(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB); usePq(c.id)
    request(CreatePgpKey()); val fingerprint = encryption(0).keys.first { it.mode == ChatEncryption.OPENPGP }.fingerprint
    transport.listener.onMessage(bob.say("постквантове", "a", "1")); settle()
    val full = File(directory, "full.ceb"); val plain = File(directory, "plain.ceb")
    request(ExportBackup(full.path, "довгий пароль")); request(ExportBackup(plain.path, "довгий пароль", true))
    // Для Conversations: давніший формат без невідомих йому таблиць
    assertEquals(2, Backup.header(plain).version); assertEquals(4, Backup.header(full).version)
    Backup.open(plain, "довгий пароль", ME).contents.let { assertNotNull(it.keys); assertTrue(it.records.isEmpty()); assertNull(it.pgp) }
    // Новий вхід: те, що надійшло після копії старому пристрою, відкривають ключі з неї
    val late = bob.say("пізніше", "b", "2")
    request(TdApi.LogOut()); settle(); open(); put(late)
    signInEncrypted(); roster(BOB); val d = chat(BOB)
    val result = request(ImportBackup(full.path, "довгий пароль")) as BackupResult
    assertTrue(result.hasKeys)
    eventually("відкрито") { history(d.id).firstOrNull() == "пізніше" }
    assertTrue("постквантове" in history(d.id))
    assertEquals(fingerprint, encryption(0).keys.first { it.mode == ChatEncryption.OPENPGP }.fingerprint)
  }

  @Test fun foreignOrDamagedBackupIsRefused() {
    val old = Device(ME, "old"); signIn(); old.keys.refill()
    assertEquals(400, (request(ImportBackup(oldBackup(old, BOB, "p", emptyList()).path, "p")) as TdApi.Error).code)
    val file = oldBackup(old, ME, "p", emptyList()); val bytes = file.readBytes()
    file.writeBytes(bytes.also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() })
    assertEquals(400, (request(ImportBackup(file.path, "p")) as TdApi.Error).code)
    file.writeText("це не копія"); assertEquals(400, (request(ImportBackup(file.path, "p")) as TdApi.Error).code)
  }

  @Test fun ownBackupRestoresHistoryAfterNewSignIn() {
    val bob = Device(BOB).publish(); signInEncrypted(); roster(BOB)
    transport.listener.onMessage(bob.send("таємне", "a", "1", millis = clock())); settle()
    val out = File(directory, "own.ceb")
    val saved = request(ExportBackup(out.path, "довгий пароль")) as BackupResult
    assertTrue(saved.hasKeys); assertTrue(saved.messages >= 1)
    val opened = Backup.open(out, "довгий пароль", ME); val list = ArrayList<ChatMessage>()
    opened.messages { row -> Backup.message(row, opened.contents.chats)?.let(list::add) }
    val m = list.single { it.body == "таємне" }
    assertEquals(Omemo.ON, m.encryption); assertEquals("a", m.stanzaId); assertEquals("1", m.archiveId); assertFalse(m.outgoing)
    val keys = opened.contents.keys!!
    assertTrue(keys.sessions.any { it.jid == BOB && it.device == bob.keys.device }); assertTrue(keys.preKeys.isNotEmpty())
    // Копією користується вже інший пристрій: новий вхід має власні ключі
    val later = bob.send("після виходу", "b", "2", millis = clock())
    val fresh = Store(File(directory, "fresh.db")); fresh.setOldKeys(keys.records())
    assertEquals("після виходу", (OldKeys(fresh, keys.device).open(BOB, ME, later.sealed!!, later.millis) as Opened.Text).text)
    try { Backup.open(out, "інший", ME); fail() } catch (_: Backup.WrongPassphrase) { }
  }

  @Test fun coreSpeaksTheLanguageOfTheInterface() {
    fun language(id: String) = request(TdApi.SetOption("language_pack_id", TdApi.OptionValueString(id)))
    try {
      signIn(); transport.listener.onBookmarks(listOf(Bookmark("new@rooms.example.org", "Нова", "alice", "", true)), false); settle(); val room = chat("new@rooms.example.org").id
      language("uk")
      assertEquals("Ви приєдналися до групи", (seen<TdApi.UpdateChatLastMessage>().last { it.chatId == room }.lastMessage!!.content as TdApi.MessageCustomServiceAction).text)
      assertEquals("Хибна адреса", (request(OpenJid("не адреса", "", false)) as TdApi.Error).message)
      // Мова відома ще до відкриття бази, а оновлення чату раніше за сам чат зупиняє застосунок
      request(TdApi.Close()); open(TdApi.SetOption("language_pack_id", TdApi.OptionValueString("uk")))
      val first = updates.indexOfFirst { it is TdApi.UpdateNewChat && it.chat.id == room }
      assertTrue(first >= 0 && updates.take(first).none { it is TdApi.UpdateChatLastMessage && it.chatId == room })
      language("en")
      assertEquals("Invalid address", (request(OpenJid("не адреса", "", false)) as TdApi.Error).message)
    } finally { CoreTexts.use("") }
  }

  @Test fun securityAuditRegressions() {
    // SEC-01 & SEC-12: опосередковане запрошення MUC не приєднує і не підміняє чати; пряме на адресу контакту не псує чат
    signIn(); roster(BOB)
    receive(BOB, "m0", "привіт")
    val bobId = chat(BOB).id
    transport.listener.onInvitation("evil@rooms.example.org", BOB, "пастка", "", isDirect = false); settle()
    assertEquals(0, transport.joins.size)
    transport.listener.onInvitation("evil@rooms.example.org", ME, "підробка", "", isDirect = false); settle()
    assertEquals(0, transport.joins.size)
    transport.listener.onInvitation(BOB, BOB, "", "", isDirect = true); settle()
    assertEquals(0, transport.joins.size)
    assertEquals(bobId, chat(BOB).id)
    assertEquals(listOf("привіт"), history(bobId))

    // SEC-02: файл від незнайомця в кімнаті не завантажується автоматично
    val room = chat(ROOM).id
    var headCalls = 0
    Core.webFactory = Web.Factory { _, _ ->
      object : Web {
        override fun put(slot: Slot, file: java.io.File, mime: String, progress: (Long, Long) -> Unit) {}
        override fun get(url: String, file: java.io.File, progress: (Long, Long) -> Unit) { file.writeBytes(byteArrayOf(1, 2, 3)) }
        override fun size(url: String): Long { headCalls++; return 123 }
      }
    }
    transport.listener.onMessage(ChatMessage(ROOM, false, "f1", "a1", "https://evil.example.org/t.jpg", System.currentTimeMillis(), isRoom = true, nick = "незнайомець",
      attachment = Attachment("https://evil.example.org/t.jpg", "t.jpg", "image/jpeg", 0)))
    settle()
    assertEquals(0, headCalls)
    val fileMsg = (request(TdApi.GetChatHistory(room, 0, 0, 10, false)) as TdApi.Messages).messages.first { it.content is TdApi.MessagePhoto }
    val fid = (fileMsg.content as TdApi.MessagePhoto).photo.sizes.last().photo.id
    val auto = request(TdApi.DownloadFile(fid, 1, 0, 0, false)) as TdApi.File
    assertFalse(auto.local.isDownloadingCompleted)
    assertFalse(auto.local.isDownloadingActive)

    // SEC-07: клієнтський stanza_id у кімнаті не перекриває серверний archive_id
    inRoom(ROOM, "bob", "оригінал", id = "c1")
    val srvId = archive.last().archiveId
    inRoom(ROOM, "mallory", "підставне", id = srvId)
    val db = Store(databases().single { it.name == "jabberx.db" })
    try {
      assertEquals("оригінал", db.byRef(room, srvId).first().text)
    } finally { db.close() }

    // SEC-16: Describe приховує облікові дані TURN і тексти повідомлень
    val callReady = TdApi.CallStateReady(TdApi.CallProtocol(true, false, 0, 0, emptyArray()), emptyArray(), "{}", ByteArray(0), emptyArray(), true, false, "{\"password\":\"topsecret\"}")
    assertFalse("topsecret" in Describe.describe(callReady))
    val msgText = TdApi.FormattedText("приватне повідомлення", emptyArray())
    assertFalse("приватне" in Describe.describe(msgText))
  }

  @Test fun encryptedMessageRefusesPlainEditAndIdentityOverwrite() {
    // SEC-09 + SEC-03 + SEC-04: відкритий <replace> не перезаписує OMEMO; перевірений ключ не перезаписується; дзвінок із різних пристроїв відхиляється
    val bob = Device(BOB).publish(); signInEncrypted(); roster(BOB); val c = chat(BOB)
    send(c.id, "старт"); assertEquals("старт", bob.read(transport.sealed.last()))
    act(bob.send("таємний текст", id = "enc1"))
    assertEquals("таємний текст", history(c.id).first())
    // Відкрите виправлення не повинне затерти зашифроване повідомлення (SEC-09)
    act(action(body = "підміна сервером", replaces = "enc1", id = "plain1"))
    assertTrue(history(c.id).any { it == "таємний текст" })

    // Підміна особистості на перевіреному пристрої відхиляється (SEC-03)
    request(SetKeyTrust(BOB, bob.keys.device, ChatEncryption.OMEMO, KeyTrust.VERIFIED))
    val imposter = Device(BOB, "imposter")
    val fakeKey = imposter.seal("підробка")
    val spoofed = Sealed(bob.keys.device, fakeKey.keys, fakeKey.iv, fakeKey.payload)
    act(ChatMessage(BOB, false, "spoof1", "", "", System.currentTimeMillis(), sealed = spoofed))
    assertFalse("підробка" in history(c.id))

    // SEC-04: відеодзвінок із різними пристроями OMEMO у потоках audio й video відхиляється
    val bob2 = Device(BOB, "other").publish()
    val mine = Pep.devices[ME]!!.single()
    bob2.keys.start(ME, mine, Pep.bundles[ME to mine]!!)
    signal("propose", "v1", "audio", "video"); val call = seen<TdApi.UpdateCall>().last().call
    request(TdApi.AcceptCall(call.id, null))
    var stream = 0
    fun mixedSeal(print: String): String {
      val dev = if (stream++ == 0) bob2 else bob
      return OmemoXml.write(dev.keys.seal(print.toByteArray(), listOf(ME to mine))).toXML("").toString()
    }
    jingle("session-initiate", "v1", Jingle.contents(JingleTest.OFFER, true, ::mixedSeal))
    assertTrue("security-error" in transport.jingles.last().second)
  }

  @Test fun logOutErasesEverything() {
    signIn()
    receive("bob@example.org", "m1", "таємниця")
    request(TdApi.LogOut())
    assertEquals(emptyList<String>(), directory.list()!!.toList())
    open()
    assertTrue(seen<TdApi.UpdateAuthorizationState>().last().authorizationState is TdApi.AuthorizationStateWaitPhoneNumber)
  }
}
