package jabberx.core

import org.jivesoftware.smack.android.AndroidSmackInitializer
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.util.PacketParserUtils
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.jxmpp.JxmppContext
import org.jxmpp.jid.impl.JidCreate
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Приклади зі стандартів проходять крізь справжній розбір Smack. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class AnnotationsTest {
  @Before fun start() { AndroidSmackInitializer.initialize(RuntimeEnvironment.getApplication()); Annotations.register() }

  private fun parse(xml: String): Message = PacketParserUtils.parseMessage(PacketParserUtils.getParserFor(xml), XmlEnvironment.EMPTY, JxmppContext.getDefaultContext())
  private fun read(inner: String) = Annotations.read(parse("<message xmlns='jabber:client' type='chat' from='a@example.org/x' id='m'>$inner</message>"))
  private fun again(o: Outgoing): Annotations.Parsed {
    val m = StanzaBuilder.buildMessage(o.stanzaId).to(JidCreate.from(o.to)).ofType(Message.Type.chat)
    Annotations.write(m, o)
    return Annotations.read(parse(m.build().toXML().toString().replaceFirst("<message ", "<message xmlns='jabber:client' ")))
  }

  @Test fun replyWithFallback() {
    // Межі рахуються в символах, а не в UTF-16: 🎉 займає один
    val p = read("<body>&gt; Привіт 🎉\nІ тобі</body><reply xmlns='urn:xmpp:reply:0' to='b@example.org' id='77'/>" +
      "<fallback xmlns='urn:xmpp:fallback:0' for='urn:xmpp:reply:0'><body start='0' end='11'/></fallback>")
    assertEquals("І тобі", p.body)
    assertEquals(listOf("77", "b@example.org", "Привіт 🎉"), p.reply!!.let { listOf(it.id, it.to, it.quote) })
  }

  @Test fun wrongRangeIsHarmless() {
    val p = read("<body>текст</body><reply xmlns='urn:xmpp:reply:0' id='7'/><fallback xmlns='urn:xmpp:fallback:0' for='urn:xmpp:reply:0'><body start='-5' end='999'/></fallback>")
    assertEquals("", p.body)
  }

  @Test fun correction() = assertEquals("bad1", read("<body>x</body><replace xmlns='urn:xmpp:message-correct:0' id='bad1'/>").replaces)

  @Test fun reactions() {
    val p = read("<reactions xmlns='urn:xmpp:reactions:0' id='7'><reaction>👋</reaction><reaction>🐢</reaction><reaction>👋</reaction><reaction>купи</reaction><reaction>1️⃣</reaction></reactions>")
    assertEquals("7", p.reactsTo)
    assertEquals(listOf("👋", "🐢", "1️⃣"), p.reactions)
  }

  @Test fun retractions() {
    assertEquals("1", read("<retract xmlns='urn:xmpp:message-retract:1' id='1'/><body>text</body>").retracts)
    assertEquals("2", read("<apply-to xmlns='urn:xmpp:fasten:0' id='2'><retract xmlns='urn:xmpp:message-retract:0'/></apply-to>").retracts)
    val old = read("<apply-to xmlns='urn:xmpp:fasten:0' id='3'><moderated xmlns='urn:xmpp:message-moderate:0' by='r@x/n'><retract xmlns='urn:xmpp:message-retract:0'/></moderated></apply-to>")
    assertTrue(old.retracts == "3" && old.isModerated)
    val new = read("<retract xmlns='urn:xmpp:message-retract:1' id='4'><moderated xmlns='urn:xmpp:message-moderate:1'/></retract><occupant-id xmlns='urn:xmpp:occupant-id:0' id='o'/>")
    assertTrue(new.retracts == "4" && new.isModerated && new.occupant == "o")
  }

  @Test fun writtenIsReadBack() {
    val p = again(Outgoing("b@example.org", "n", false, "так & ні", reply = Reply("7", "b@example.org", "рядок 🎉\nдругий"), replaces = "old"))
    assertEquals(listOf("так & ні", "7", "b@example.org", "рядок 🎉\nдругий", "old"), listOf(p.body, p.reply!!.id, p.reply!!.to, p.reply!!.quote, p.replaces))
    assertEquals(listOf("👍", "🎉"), again(Outgoing("b@example.org", "n", false, reactsTo = "7", reactions = listOf("👍", "🎉"))).reactions)
    assertEquals("7", again(Outgoing("b@example.org", "n", false, retracts = "7")).retracts)
  }
}
