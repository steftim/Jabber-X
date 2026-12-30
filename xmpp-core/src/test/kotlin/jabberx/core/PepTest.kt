package jabberx.core

import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.util.PacketParserUtils
import org.jivesoftware.smackx.pubsub.EventElement
import org.jivesoftware.smackx.pubsub.ItemsExtension
import org.jivesoftware.smackx.pubsub.PayloadItem
import org.junit.Assert.assertEquals
import org.jxmpp.JxmppContext
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.jivesoftware.smack.android.AndroidSmackInitializer

/** Станзи проходять крізь справжній розбір Smack: підставний транспорт його помилок не помітить. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class PepTest {
  @Before fun start() = AndroidSmackInitializer.initialize(RuntimeEnvironment.getApplication())

  private fun item(node: String, id: String, payload: String): PayloadItem<*> {
    val m = PacketParserUtils.parseMessage(PacketParserUtils.getParserFor("<message xmlns='jabber:client' from='a@example.org' to='a@example.org/x'>" +
      "<event xmlns='http://jabber.org/protocol/pubsub#event'><items node='$node'><item id='$id'>$payload</item></items></event></message>"), XmlEnvironment.EMPTY, JxmppContext.getDefaultContext())
    val event = m.getExtensionElement("event", "http://jabber.org/protocol/pubsub#event") as EventElement
    return (event.event as ItemsExtension).items.single() as PayloadItem<*>
  }

  @Test fun bookmark() = assertEquals(
    Bookmark("team@rooms.example.org", "Наші & ваші", "alice", "таємно", true),
    Rooms.bookmark(item(Rooms.BOOKMARKS, "team@rooms.example.org", "<conference xmlns='${Rooms.BOOKMARKS}' name='Наші &amp; ваші' autojoin='true'>" +
      "<nick>alice</nick><password>таємно</password><extensions><x xmlns='urn:other'/></extensions></conference>")))

  @Test fun avatarMetadata() = assertEquals("abc", Rooms.tree(item(Rooms.METADATA, "abc",
    "<metadata xmlns='${Rooms.METADATA}'><info bytes='5' id='abc' type='image/png'/></metadata>"))!!.getElements("info", Rooms.METADATA).single().getAttributeValue("id"))

  @Test fun avatarData() = assertEquals("QUJD", Rooms.tree(item(Rooms.DATA, "abc", "<data xmlns='${Rooms.DATA}'>QUJD</data>"))!!.text)
}
