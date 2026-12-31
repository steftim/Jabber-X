package jabberx.core

import org.jivesoftware.smack.android.AndroidSmackInitializer
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.parsing.StandardExtensionElementProvider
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
import java.io.File
import java.io.IOException
import kotlin.random.Random

/** Формат станз і файлів OMEMO крізь справжній розбір Smack. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class OmemoXmlTest {
  @Before fun start() { AndroidSmackInitializer.initialize(RuntimeEnvironment.getApplication()); Annotations.register() }

  private fun again(o: Outgoing): Pair<Message, String> {
    val m = StanzaBuilder.buildMessage(o.stanzaId).to(JidCreate.from(o.to)).ofType(Message.Type.chat)
    Annotations.write(m, o)
    val xml = m.build().toXML().toString()
    return PacketParserUtils.parseMessage(PacketParserUtils.getParserFor(xml.replaceFirst("<message ", "<message xmlns='jabber:client' ")), XmlEnvironment.EMPTY, JxmppContext.getDefaultContext()) to xml
  }

  @Test fun messageSurvivesTheWire() {
    val s = Sealed(7, listOf(Sealed.Key(8, true, byteArrayOf(1, 2)), Sealed.Key(9, false, byteArrayOf(3))), ByteArray(12) { 4 }, byteArrayOf(5, 6))
    val (m, xml) = again(Outgoing("b@example.org", "x", false, "таємний текст", reply = Reply("r", "b@example.org", "цитата"), sealed = s))
    assertFalse("таємний" in xml); assertFalse("цитата" in xml)
    val r = OmemoXml.read(m)!!
    assertEquals(listOf(7, 8, 9), listOf(r.device) + r.keys.map { it.device })
    assertEquals(listOf(true, false), r.keys.map { it.isPreKey })
    assertArrayEquals(s.keys[0].data, r.keys[0].data); assertArrayEquals(s.iv, r.iv); assertArrayEquals(s.payload, r.payload)
    val extra = Annotations.read(m)
    assertEquals("r", extra.reply!!.id)
    assertEquals("таємний текст" to "цитата", Annotations.split("> цитата\nтаємний текст", extra.quoteRange!!))
    val (empty, _) = again(Outgoing("b@example.org", "x", false, sealed = Sealed(7, s.keys, s.iv, null)))
    assertNull(empty.body); assertNull(OmemoXml.read(empty)!!.payload)
  }

  @Test fun bundleSurvivesTheWire() {
    fun tree(xml: String) = StandardExtensionElementProvider.INSTANCE.parse(PacketParserUtils.getParserFor(xml), null, JxmppContext.getDefaultContext())
    val b = Bundle(3, ByteArray(33) { 1 }, ByteArray(64) { 2 }, ByteArray(33) { 5 }, mapOf(1 to ByteArray(33) { 3 }, 2 to ByteArray(33) { 4 }))
    val r = OmemoXml.bundle(tree(OmemoXml.bundle(b)))!!
    assertEquals(3, r.signedId); assertEquals(setOf(1, 2), r.preKeys.keys)
    assertArrayEquals(b.signedKey, r.signedKey); assertArrayEquals(b.signature, r.signature); assertArrayEquals(b.identity, r.identity)
    assertEquals(listOf(5, 6), OmemoXml.devices(tree(OmemoXml.devices(listOf(5, 6, 5)))))
    assertNull(OmemoXml.bundle(tree("<bundle xmlns='${OmemoXml.NS}'/>")))
  }

  @Test fun filesAreSealedAndChecked() {
    val dir = File.createTempFile("sealed", "").apply { delete(); mkdirs() }
    val (from, sealed, opened) = listOf("a", "b", "c").map { File(dir, it) }
    for (size in listOf(1, 16, 65536, 300_001)) {
      val bytes = Random(size).nextBytes(size)
      from.writeBytes(bytes)
      val f = SealedFile.create().at("https://files.example.org/x/a.jpg")
      f.seal(from, sealed)
      assertEquals(size + 16L, sealed.length())
      val again = SealedFile.parse(f.link)!!
      assertEquals("https://files.example.org/x/a.jpg", again.url)
      again.open(sealed, opened)
      assertArrayEquals(bytes, opened.readBytes())
      sealed.writeBytes(sealed.readBytes().also { it[0] = (it[0] + 1).toByte() })
      try { again.open(sealed, opened); fail("Пошкоджене прийнято") } catch (_: IOException) { }
    }
    assertNull(SealedFile.parse("aesgcm://files.example.org/x#1234")); assertNull(SealedFile.parse("https://files.example.org/x"))
    dir.deleteRecursively()
  }
}
