package jabberx.core

import android.util.Base64
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.packet.XmlElement

/** Формат OMEMO, яким користуються Conversations, monocles, Dino й Gajim (XEP-0384 версії 0.3). */
internal object OmemoXml {
  const val NS = "eu.siacs.conversations.axolotl"
  const val DEVICES = "$NS.devicelist"
  const val BUNDLES = "$NS.bundles:"
  private const val EME = "urn:xmpp:eme:0"
  /** Для клієнтів, які не вміють розшифрувати. */
  const val FALLBACK = "I sent you an OMEMO encrypted message but your client doesn’t seem to support that."

  private fun bytes(text: String?): ByteArray? = try {
    text?.let { Base64.decode(it, Base64.DEFAULT) }
  } catch (_: IllegalArgumentException) {
    null
  }
  private fun text(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)

  fun read(m: Message): Sealed? {
    return read(m.getExtensionElement("encrypted", NS) as? StandardExtensionElement ?: return null)
  }

  fun read(e: StandardExtensionElement): Sealed? {
    val header = e.getFirstElement("header", NS) ?: return null
    val device = header.getAttributeValue("sid")?.toIntOrNull()?.takeIf { it > 0 } ?: return null
    val iv = bytes(header.getFirstElement("iv", NS)?.text) ?: return null
    val keys = header.getElements("key", NS).orEmpty().mapNotNull { k ->
      val id = k.getAttributeValue("rid")?.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
      Sealed.Key(id, k.getAttributeValue("prekey").let { it == "true" || it == "1" }, bytes(k.text) ?: return@mapNotNull null)
    }
    return Sealed(device, keys, iv, bytes(e.getFirstElement("payload", NS)?.text))
  }

  private fun element(name: String) = StandardExtensionElement.builder(name, NS)

  fun write(s: Sealed): XmlElement {
    val header = element("header").addAttribute("sid", s.device.toString())
    for (k in s.keys) {
      val key = element("key").addAttribute("rid", k.device.toString())
      if (k.isPreKey) key.addAttribute("prekey", "true")
      header.addElement(key.setText(text(k.data)).build())
    }
    header.addElement(element("iv").setText(text(s.iv)).build())
    val all = element("encrypted").addElement(header.build())
    s.payload?.let { all.addElement(element("payload").setText(text(it)).build()) }
    return all.build()
  }

  fun method(): XmlElement = StandardExtensionElement.builder("encryption", EME).addAttribute("name", "OMEMO").addAttribute("namespace", NS).build()

  fun devices(list: StandardExtensionElement?): List<Int> =
    list?.getElements("device", NS).orEmpty().mapNotNull { it.getAttributeValue("id")?.toIntOrNull()?.takeIf { id -> id > 0 } }.distinct().take(MAX_DEVICES)

  fun devices(ids: List<Int>) = "<list xmlns='$NS'>${ids.joinToString("") { "<device id='$it'/>" }}</list>"

  fun bundle(b: StandardExtensionElement?): Bundle? {
    val signed = b?.getFirstElement("signedPreKeyPublic", NS) ?: return null
    val keys = b.getFirstElement("prekeys", NS)?.getElements("preKeyPublic", NS).orEmpty().mapNotNull { k ->
      (k.getAttributeValue("preKeyId")?.toIntOrNull() ?: return@mapNotNull null) to (bytes(k.text) ?: return@mapNotNull null)
    }.toMap()
    return Bundle(signed.getAttributeValue("signedPreKeyId")?.toIntOrNull() ?: return null, bytes(signed.text) ?: return null,
      bytes(b.getFirstElement("signedPreKeySignature", NS)?.text) ?: return null, bytes(b.getFirstElement("identityKey", NS)?.text) ?: return null, keys)
  }

  fun bundle(b: Bundle) = "<bundle xmlns='$NS'><signedPreKeyPublic signedPreKeyId='${b.signedId}'>${text(b.signedKey)}</signedPreKeyPublic>" +
    "<signedPreKeySignature>${text(b.signature)}</signedPreKeySignature><identityKey>${text(b.identity)}</identityKey><prekeys>" +
    b.preKeys.entries.joinToString("") { "<preKeyPublic preKeyId='${it.key}'>${text(it.value)}</preKeyPublic>" } + "</prekeys></bundle>"

  private const val MAX_DEVICES = 50
}
