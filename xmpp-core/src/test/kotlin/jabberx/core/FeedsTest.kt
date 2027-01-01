package jabberx.core

import org.jivesoftware.smack.android.AndroidSmackInitializer
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.util.PacketParserUtils
import org.jivesoftware.smackx.pubsub.AffiliationsExtension
import org.jivesoftware.smackx.pubsub.EventElement
import org.jivesoftware.smackx.pubsub.ItemsExtension
import org.jivesoftware.smackx.pubsub.PayloadItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.jxmpp.JxmppContext
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Адреси й записи стрічок новин; станзи проходять крізь справжній розбір Smack. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class FeedsTest {
  @Before fun start() { AndroidSmackInitializer.initialize(RuntimeEnvironment.getApplication()); Annotations.register() }

  private fun item(payload: String, attributes: String = ""): PayloadItem<*> {
    val m = PacketParserUtils.parseMessage(PacketParserUtils.getParserFor("<message xmlns='jabber:client' from='pubsub.example.org' to='a@example.org'>" +
      "<event xmlns='http://jabber.org/protocol/pubsub#event'><items node='news'><item id='1' $attributes>$payload</item></items></event></message>"), XmlEnvironment.EMPTY, JxmppContext.getDefaultContext())
    return ((m.getExtensionElement("event", "http://jabber.org/protocol/pubsub#event") as EventElement).event as ItemsExtension).items.single() as PayloadItem<*>
  }

  private fun read(inner: String, publisher: String = "") = Atom.read("1", item("<entry xmlns='${Atom.NAMESPACE}'>$inner</entry>").payload.toXML(XmlEnvironment.EMPTY).toString(), publisher)!!

  @Test fun addresses() {
    assertEquals("xmpp:pubsub.example.org?;node=news", Address.feed("xmpp:PubSub.example.org?pubsub;action=subscribe;node=news;item=5"))
    assertEquals("xmpp:bob@example.org?;node=urn:xmpp:microblog:0", Address.feed(" xmpp:bob@example.org?;node=urn%3Axmpp%3Amicroblog%3A0"))
    assertNull(Address.feed("xmpp:room@rooms.example.org?join")); assertNull(Address.feed("bob@example.org"))
    assertEquals("bob", Address.nameOf("xmpp:bob@example.org?;node=urn:xmpp:microblog:0")); assertEquals("news", Address.nameOf("xmpp:pubsub.example.org?;node=news"))
    val odd = Address.feed("pubsub.example.org", "a/b c;d&+ї")
    assertEquals(odd, Address.feed(odd)); assertEquals("a/b c;d&+ї", Address.node(odd)); assertEquals("pubsub.example.org", Address.service(odd))
    assertEquals("x;y", Address.itemOf(Address.item(odd, "x;y"))); assertEquals(odd, Address.feed(Address.item(odd, "x;y")))
  }

  @Test fun postSurvivesTheWay() {
    val file = Attachment("https://files.example.org/a.jpg", "a.jpg", "image/jpeg", 5)
    val p = Post("1", "Перший & рядок", "другий\n\n<третій>", 1_700_000_000_000, 1_700_000_005_000, "Аліса", "alice@example.org", listOf(file), repliesTo = "0")
    val back = Atom.read("1", item(Atom.write(p, "xmpp:pubsub.example.org?;node=news")).payload.toXML(XmlEnvironment.EMPTY).toString())!!
    assertEquals(p.copy(files = emptyList()), back.copy(atomId = "", files = emptyList())); assertEquals(listOf(file.url, file.name, file.mime, file.size), back.files.single().let { listOf(it.url, it.name, it.mime, it.size) }); assertEquals("Перший & рядок\nдругий\n\n<третій>", back.body)
    assertEquals("", p.copy(title = "a.jpg", text = "").body)
    assertEquals("один" to "", Atom.split(" один ")); assertEquals("один" to "\nдва", Atom.split("один\n\nдва"))
  }

  @Test fun foreignPosts() {
    val p = read("<title type='xhtml'><div xmlns='http://www.w3.org/1999/xhtml'><p>Кафе <strong>Napoli</strong></p></div></title><published>2008-05-08T18:30:02Z</published>" +
      "<content type='html'>&lt;p&gt;Текст &amp;amp; &lt;a href=&quot;https://example.org/x&quot;&gt;ще&lt;/a&gt;&lt;/p&gt;&lt;script&gt;зло&lt;/script&gt;&lt;br/&gt;кінець</content>" +
      "<link rel='alternate' href='https://example.org/post'/><link rel='alternate' href='xmpp:pubsub.example.org?;node=news;item=1'/><author><name>Ромео</name><uri>xmpp:romeo@example.org</uri></author>")
    assertEquals("Кафе Napoli\nТекст & ще (https://example.org/x)\n\nкінець\nhttps://example.org/post", p.body)
    assertEquals(1_210_271_402_000, p.published); assertEquals("Ромео" to "romeo@example.org", p.name to p.jid); org.junit.Assert.assertFalse(p.isVerifiedAuthor)
    // Автора, якого вигадав допис, замінює той, кого назвав сервер
    val forged = read("<title>т</title><author><name>Ромео</name><uri>xmpp:romeo@example.org</uri></author>", "eve@example.org")
    assertEquals("eve" to "eve@example.org", forged.name to forged.jid); org.junit.Assert.assertTrue(forged.isVerifiedAuthor)
    assertNull(Atom.read("1", "<x xmlns='urn:other'/>"))
    // Лінійний розбір HTML без ReDoS (SEC-18)
    val evil = "<script>".repeat(10_000) + "<a href=\"https://example.org/1\">".repeat(5_000) + "кінець"
    val started = System.nanoTime()
    Atom.plain(evil)
    org.junit.Assert.assertTrue((System.nanoTime() - started) < 1_000_000_000L)
  }

  @Test fun unknownAffiliationIsHarmless() {
    val iq = PacketParserUtils.parseStanza(PacketParserUtils.getParserFor("<iq xmlns='jabber:client' type='result' id='1'><pubsub xmlns='http://jabber.org/protocol/pubsub'>" +
      "<affiliations><affiliation node='a' affiliation='publish-only'/><affiliation node='b' affiliation='odd'/><affiliation jid='example.org' affiliation='owner'/></affiliations></pubsub></iq>"), XmlEnvironment.EMPTY, JxmppContext.getDefaultContext())
    assertEquals(listOf("publisher", "none", "owner"), iq.extensions.filterIsInstance<AffiliationsExtension>().single().affiliations.map { it.affiliation.name })
  }
}
