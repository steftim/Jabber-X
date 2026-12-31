package jabberx.core

import org.drinkless.tdlib.TdApi
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Не перевірка, а живий співрозмовник для ручних випробувань: те саме ядро зі справжнім з'єднанням.
 * Запускає його docker/xmpp/pq.sh; у звичайному прогоні пропускається.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LivePeer {
  private lateinit var session: Session
  private val out = System.getProperty("jabberx.peer.log")?.let(::File)
  private fun log(text: String) { out?.appendText("$text\n") }

  private fun ask(q: TdApi.Function<*>): TdApi.Object {
    val answers = LinkedBlockingQueue<TdApi.Object>()
    CoreThread.post { session.handle(q) { answers.add(it) } }
    return answers.poll(40, TimeUnit.SECONDS) ?: TdApi.Error(0, "no answer to ${q.javaClass.simpleName}")
  }

  @Test fun talk() {
    val a = System.getProperty("jabberx.peer").orEmpty().split('|')
    assumeTrue(a.size == 5)
    val (me, password, peer, seconds, text) = a
    // Поза Android бібліотека не знає, де шукати DNS
    val host = java.net.InetAddress.getAllByName("jabberx.test").first { it is java.net.Inet4Address }.hostAddress!!
    Core.vault = object : PasswordVault { override fun encrypt(password: String) = password.toByteArray(); override fun decrypt(data: ByteArray) = String(data) }
    session = Session { u ->
      when (u) {
        is UpdateNewKeys -> CoreThread.post { u.keys.forEach { k -> log("KEY ${k.jid} ${k.device} pq=${k.isPostQuantum} ${k.fingerprint}"); session.handle(SetKeyTrust(k.jid, k.device, k.isPostQuantum, KeyTrust.TRUSTED)) {} } }
        is TdApi.UpdateNewMessage -> log("MESSAGE ${if (u.message.isOutgoing) "->" else "<-"} encrypted=${u.message.isEncrypted} ${(u.message.content as? TdApi.MessageText)?.text?.text ?: u.message.content.javaClass.simpleName}")
        is TdApi.UpdateMessageInteractionInfo -> log("REACTIONS ${u.interactionInfo?.reactions?.reactions.orEmpty().joinToString { (it.type as TdApi.ReactionTypeEmoji).emoji }}")
        is TdApi.UpdateChatReadOutbox -> log("READ"); is UpdateMessageDelivered -> log("DELIVERED")
        is TdApi.UpdateMessageContent -> log("EDITED ${(u.newContent as? TdApi.MessageText)?.text?.text}")
        is TdApi.UpdateDeleteMessages -> if (u.isPermanent) log("DELETED ${u.messageIds.size}")
        is TdApi.UpdateMessageSendFailed -> log("FAILED ${u.error.message}")
        is TdApi.UpdateMessageSendSucceeded -> log("SENT")
      }
    }
    CoreThread.post(session::start)
    ask(TdApi.SetTdlibParameters().apply { databaseDirectory = System.getProperty("jabberx.peer.data") })
    val first = ask(SignIn(me, password, host, 5222, "")) as? TdApi.Error
    first?.let { log("${it.code} ${it.message}") }
    val certificate = first?.takeIf { it.code == SignIn.ERROR_CERTIFICATE }?.message
    if (certificate != null) log("SIGN IN ${ask(SignIn(me, password, host, 5222, certificate)).javaClass.simpleName}")
    val chat = ask(OpenJid(peer, "", true)) as TdApi.Chat
    ask(TdApi.OpenChat(chat.id)); log("MODE ${ask(SetChatEncryption(chat.id, ChatEncryption.POST_QUANTUM)).javaClass.simpleName}")
    if (text.isNotEmpty()) ask(TdApi.SendMessage().apply { chatId = chat.id; inputMessageContent = TdApi.InputMessageText(TdApi.FormattedText(text, emptyArray()), null, true) })
    Thread.sleep(seconds.toLong() * 1000)
    (ask(GetChatEncryption(chat.id)) as? ChatEncryption)?.let { e -> log("STATE mode=${e.mode} ${e.problem} " + e.keys.joinToString { "${it.jid}/${it.device}:${it.trust}" }) }
    ask(TdApi.Close())
  }
}
