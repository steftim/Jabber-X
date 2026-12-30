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

  private inner class FakeTransport(val credentials: Credentials, val listener: TransportListener) : Transport {
    val delivered = CopyOnWriteArrayList<String>()
    val displayed = CopyOnWriteArrayList<String>()
    val queries = CopyOnWriteArrayList<ArchiveQuery>()
    /** Сервер не відповідає на запити архіву. */
    var isSilent = false
    override fun sendDelivered(to: String, stanzaId: String) { delivered.add(stanzaId) }
    override fun sendDisplayed(to: String, stanzaId: String) { displayed.add(stanzaId) }
    override fun queryArchive(query: ArchiveQuery) {
      queries.add(query)
      if (isSilent) return
      val all = archive.drop(oldest).filter { (query.with == null || it.peer == query.with) && it.millis >= query.startMillis }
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
    override fun connect() = when {
      credentials.password != "secret" -> listener.onOffline(ConnectFailure.BadCredentials)
      credentials.certificate != "good" -> listener.onOffline(ConnectFailure.UntrustedCertificate("good"))
      else -> listener.onOnline(false)
    }
    override fun sendMessage(to: String, stanzaId: String, body: String) { sent.add(Triple(to, stanzaId, body)) }
    override fun addContact(jid: String, name: String) { added.add(jid) }
    override fun removeContact(jid: String) {}
    override fun approveSubscription(jid: String) { approved.add(jid) }
    override fun setActive(active: Boolean) {}
    override fun ping() {}
    override fun drop() {}
    override fun close() {}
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
    Core.transportFactory = Transport.Factory { c, l -> FakeTransport(c, l).also(transports::add) }
    open()
  }

  @After fun tearDown() {
    request(TdApi.Close())
    directory.deleteRecursively()
  }

  private fun open() {
    updates.clear()
    session = Session(updates::add)
    CoreThread.post(session::start)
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

  private inline fun <reified T> seen() = updates.filterIsInstance<T>()
  private fun signIn(password: String = "secret", certificate: String = "good") =
    request(SignIn("Alice@Example.org", password, "", 0, certificate))

  private fun receive(from: String, id: String, text: String, time: Long = System.currentTimeMillis()) {
    transport.listener.onMessage(ChatMessage(from, false, id, "", text, time, delayed = time < System.currentTimeMillis() - 1000))
    settle()
  }

  private fun history(chatId: Long, from: Long = 0, offset: Int = 0, limit: Int = 50) =
    (request(TdApi.GetChatHistory(chatId, from, offset, limit, false)) as TdApi.Messages).messages.map { (it.content as TdApi.MessageText).text.text }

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
    assertTrue(eve.actionBar is TdApi.ChatActionBarAddContact)
    assertEquals("Без згоди користувача дозвіл не дається", 0, transport.approved.size)
    request(TdApi.AddContact(eve.id, TdApi.ImportedContact("", "Eve", "", null), false))
    assertEquals(listOf("eve@example.org"), transport.approved.toList())
    assertEquals(listOf("eve@example.org"), transport.added.toList())
    transport.listener.onRoster(listOf(RosterItem("eve@example.org", "Eve", true), RosterItem("bob@example.org", "", true))); settle()
    assertEquals(2, (request(TdApi.GetContacts()) as TdApi.Users).totalCount)
    transport.listener.onRoster(listOf(RosterItem("bob@example.org", "Боб", true))); settle()
    assertEquals(1, (request(TdApi.GetContacts()) as TdApi.Users).totalCount)
    assertTrue(seen<TdApi.UpdateChatActionBar>().last().actionBar is TdApi.ChatActionBarAddContact)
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

  @Test fun logOutErasesEverything() {
    signIn()
    receive("bob@example.org", "m1", "таємниця")
    request(TdApi.LogOut())
    assertEquals(emptyList<String>(), directory.list()!!.toList())
    open()
    assertTrue(seen<TdApi.UpdateAuthorizationState>().last().authorizationState is TdApi.AuthorizationStateWaitPhoneNumber)
  }
}
