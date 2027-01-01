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

  @Test fun delayIsTakenOnlyFromServers() {
    fun delay(from: String, room: String = "") = delayOf(parse("<message xmlns='jabber:client' from='a@example.org/x'><body>x</body>" +
      "<delay xmlns='urn:xmpp:delay' $from stamp='2021-01-01T00:00:00Z'/></message>"), "me@example.com", room)
    val time = 1609459200000L
    assertEquals(time, delay("from='example.com'")); assertEquals(time, delay("from='me@example.com/phone'"))
    assertEquals(time, delay("from='r@rooms.example.org/nick'", "r@rooms.example.org"))
    for (from in listOf("", "from='a@example.org/x'", "from='example.org'", "from='other@rooms.example.org'")) assertNull(from, delay(from, "r@rooms.example.org"))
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

  @Test fun recordsOfOtherClientsAreVoice() {
    fun file(name: String, mime: String, size: Int, length: Long) = parse("<message xmlns='jabber:client' type='chat'><body>https://example.org/f</body><file-sharing xmlns='urn:xmpp:sfs:0'>" +
      "<file xmlns='urn:xmpp:file:metadata:0'><name>$name</name><media-type>$mime</media-type><size>$size</size><length>$length</length></file>" +
      "<sources><url-data xmlns='http://jabber.org/protocol/url-data' target='https://example.org/f'/></sources></file-sharing></message>").let { Attachments.read(it, it.body)!! }
    // monocles 2.3.2: назва за вмістом, тривалість помножена на тисячу
    val note = file("zb2rhXJYXktstm29xhsR9BsWLBF1Ckshg7uxvFLKU12yc1cCT.m4a", "audio/mp4", 53180, 14251000)
    assertEquals(14251L, note.millis); assertEquals(Media.Kind.VOICE, Media.kindOf(note.mime, note.name))
    assertEquals(14000L, file("voice-message.opus", "audio/ogg", 30000, 14000).millis)
    assertEquals(7200000L, file("book.opus", "audio/ogg", 20000000, 7200000).millis)
    for (name in listOf("0b2f4a1e-7f0d-7788-a956-d6296b1eab9e.m4a", "20270101_022014.m4a", "2027-01-01-02-20-14-123.m4a")) assertEquals(name, Media.Kind.VOICE, Media.kindOf("audio/mp4", name))
    for (name in listOf("Пісня.m4a", "01 - Artist.m4a", "file")) assertEquals(name, Media.Kind.AUDIO, Media.kindOf("audio/mp4", name))
    assertEquals(listOf("file-sharing", "x"), Attachments.write(note).map { it.elementName })
    assertEquals(Media.Kind.AUDIO, Media.kindOf("audio/mpeg", "20270101_022014.mp3"))
  }
}
