package jabberx.core

import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.packet.StanzaBuilder
import org.jivesoftware.smack.packet.XmlEnvironment
import org.jivesoftware.smack.parsing.StandardExtensionElementProvider
import org.jivesoftware.smack.util.PacketParserUtils
import org.jivesoftware.smackx.chat_markers.element.ChatMarkersElements
import org.jivesoftware.smackx.receipts.DeliveryReceipt
import org.jxmpp.JxmppContext
import org.jxmpp.util.XmppDateTime
import java.io.IOException
import java.security.SecureRandom
import java.util.Date

/** Конверт XEP-0420: усе, що не потрібно знати серверові, лежить тут і шифрується разом. */
internal class Envelope(val message: Message, val from: String, val to: String, val millis: Long) {
  companion object {
    const val NS = "urn:xmpp:sce:1"
    private const val LETTERS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
    private val random = SecureRandom()

    /**
     * Решту зсередини конверта відкидаємо: позначкам сервера, номерам станз і учасників там не місце,
     * інакше відправник видавав би їх за справжні.
     */
    private val ALLOWED = setOf(
      "reply" to Annotations.REPLY, "fallback" to Annotations.FALLBACK, "replace" to Annotations.REPLACE, "retract" to Annotations.RETRACT,
      "reactions" to Annotations.REACTIONS, "unstyled" to Annotations.STYLING, "file-sharing" to Attachments.SFS, "x" to Attachments.OOB,
      "received" to DeliveryReceipt.NAMESPACE, "received" to ChatMarkersElements.NAMESPACE, "displayed" to ChatMarkersElements.NAMESPACE,
    )

    /** Довжина разом із доповненням: спостерігач бачить лише один із небагатьох розмірів. */
    fun paddedSize(size: Int): Int {
      val x = size + 1
      val e = 31 - Integer.numberOfLeadingZeros(x)
      val mask = if (x < 2) 0 else (1 shl (e - (32 - Integer.numberOfLeadingZeros(e)))) - 1
      val padded = (x + mask) and mask.inv()
      return (padded + 255) / 256 * 256
    }

    fun esc(text: String) = buildString(text.length) {
      for (c in text) when (c) {
        '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '\'' -> append("&apos;"); '"' -> append("&quot;")
        // Решту керівних знаків XML 1.0 не дозволяє
        else -> if (c >= ' ' || c == '\n' || c == '\t') append(c)
      }
    }

    fun write(content: String, from: String, to: String, millis: Long): ByteArray {
      // Секунди без дробу: так вимагає формат
      val stamp = XmppDateTime.formatXEP0082Date(Date(millis / 1000 * 1000)).replace(Regex("\\.\\d+"), "").replace("+00:00", "Z")
      val head = "<envelope xmlns='$NS'><content>$content</content><time stamp='$stamp'/><from jid='${esc(from)}'/><to jid='${esc(to)}'/><rpad>"
      val tail = "</rpad></envelope>"
      val size = head.toByteArray().size + tail.length
      val padding = StringBuilder(paddedSize(size) - size)
      repeat(padding.capacity()) { padding.append(LETTERS[random.nextInt(LETTERS.length)]) }
      return (head + padding + tail).toByteArray()
    }

    /** IOException, якщо конверт пошкоджено або в ньому бракує обов'язкового. */
    fun read(bytes: ByteArray): Envelope = try {
      val all = parse(String(bytes))
      if (all.elementName != "envelope" || all.namespace != NS) throw IOException("not an envelope")
      fun need(name: String, attribute: String) = all.getFirstElement(name, NS)?.getAttributeValue(attribute) ?: throw IOException("no $name")
      val content = all.getFirstElement("content", NS) ?: throw IOException("no content")
      Envelope(messageOf(content.elements.orEmpty()), need("from", "jid"), need("to", "jid"), XmppDateTime.parseDate(need("time", "stamp")).time)
    } catch (e: IOException) {
      throw e
    } catch (e: Exception) {
      throw IOException(e)
    } catch (e: StackOverflowError) {
      throw IOException(e)
    }

    private fun parse(xml: String): StandardExtensionElement =
      StandardExtensionElementProvider.INSTANCE.parse(PacketParserUtils.getParserFor(xml), null, JxmppContext.getDefaultContext())

    private fun messageOf(content: List<StandardExtensionElement>): Message {
      val m = StanzaBuilder.buildMessage()
      for (e in content) {
        val name = e.elementName
        // Елемент без власного простору імен успадковує простір конверта
        if (name == "body" && (e.namespace == "jabber:client" || e.namespace == NS)) m.setBody(e.text.orEmpty())
        else if (name to e.namespace in ALLOWED) {
          m.addExtension(PacketParserUtils.parseExtensionElement(name, e.namespace, PacketParserUtils.getParserFor(e.toXML(XmlEnvironment.EMPTY).toString()), XmlEnvironment.EMPTY, JxmppContext.getDefaultContext()))
        }
      }
      return m.build()
    }
  }
}
