package jabberx.core

import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.Presence
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.packet.XmlElement

/** OpenPGP у станзах за XEP-0027: так його передають monocles, Gajim, Psi та Dino. */
internal object PgpXml {
  private const val ENCRYPTED = "jabber:x:encrypted"
  private const val SIGNED = "jabber:x:signed"
  const val FALLBACK = "I sent you a PGP encrypted message but your client doesn’t seem to support that."

  private fun x(namespace: String, text: String): XmlElement = StandardExtensionElement.builder("x", namespace).setText(text).build()

  fun read(m: Message): Sealed? = (m.getExtensionElement("x", ENCRYPTED) as? StandardExtensionElement)?.text?.trim()?.ifEmpty { null }
    ?.let { Sealed(0, emptyList(), ByteArray(0), it.toByteArray(), isPgp = true) }

  fun write(s: Sealed) = x(ENCRYPTED, String(s.payload!!))
  fun method(): XmlElement = StandardExtensionElement.builder("encryption", "urn:xmpp:eme:0").addAttribute("name", "OpenPGP").addAttribute("namespace", ENCRYPTED).build()

  fun signed(signature: String) = x(SIGNED, signature)
  fun signed(p: Presence): String? = (p.getExtensionElement("x", SIGNED) as? StandardExtensionElement)?.text?.trim()?.ifEmpty { null }
}
