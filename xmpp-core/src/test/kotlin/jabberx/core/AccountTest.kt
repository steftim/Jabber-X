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
  private class FakeTransport(val credentials: Credentials, val listener: TransportListener) : Transport {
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
  private fun settle() = repeat(3) {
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
    transport.listener.onMessage(from, id, text, time)
    settle()
  }

  private fun history(chatId: Long, from: Long = 0, offset: Int = 0, limit: Int = 50) =
    (request(TdApi.GetChatHistory(chatId, from, offset, limit, false)) as TdApi.Messages).messages.map { (it.content as TdApi.MessageText).text.text }

  private fun send(chatId: Long, text: String) =
    request(TdApi.SendMessage().apply { this.chatId = chatId; inputMessageContent = TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true) }) as TdApi.Message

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
