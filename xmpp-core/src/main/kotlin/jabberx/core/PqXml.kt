package jabberx.core

import android.util.Base64
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.packet.XmlElement

/** Формат PQ-OMEMO2 на дроті: «Proto-XEP: OMEMO-PQXDH» від monocles, версія 0.0.16. */
internal object PqXml {
  const val NS = "urn:monocles:omemo-pq:1"
  const val DEVICES = "$NS:devices"
  /** Один вузол на всі пристрої: номер запису є номером пристрою. */
  const val BUNDLES = "$NS:bundles"
  const val FALLBACK = "This message is PQ OMEMO2 encrypted."
  private const val EME = "urn:xmpp:eme:0"
  private const val ALGORITHM = "ML-DSA-87"
  private const val MAX_DEVICES = 128
  private const val PQ_KEY = 2592
  private const val PQ_SIGNATURE = 4627
  private const val SIGNATURE = 64
  private const val KEM_KEY = 1569

  private fun bytes(text: String?): ByteArray? = try {
    text?.let { Base64.decode(it.trim(), Base64.DEFAULT) }
  } catch (_: IllegalArgumentException) {
    null
  }
  private fun text(bytes: ByteArray) = Base64.encodeToString(bytes, Base64.NO_WRAP)
  private fun StandardExtensionElement.bytes(name: String) = bytes(getFirstElement(name, NS)?.text)
  private fun StandardExtensionElement.id(name: String = "id") = getAttributeValue(name)?.toIntOrNull()?.takeIf { it > 0 }

  fun isIn(m: Message) = m.getExtensionElement("encrypted", NS) != null

  /** Адреси в ключах лишаються такими, як написано: саме їх підписав відправник. */
  fun read(m: Message): Sealed? {
    val e = m.getExtensionElement("encrypted", NS) as? StandardExtensionElement ?: return null
    val header = e.getFirstElement("header", NS) ?: return null
    val keys = header.getElements("keys", NS).orEmpty().flatMap { block ->
      val jid = block.getAttributeValue("jid")?.substringBefore('/') ?: return@flatMap emptyList()
      block.getElements("key", NS).orEmpty().mapNotNull { k ->
        Sealed.Key(k.getAttributeValue("rid")?.toIntOrNull() ?: return@mapNotNull null, k.getAttributeValue("kex") == "true", bytes(k.text ?: return@mapNotNull null) ?: return@mapNotNull null, jid)
      }
    }
    val auth = header.getFirstElement("pq-auth", NS)?.let(::auth)
    return Sealed(header.id("sid") ?: return null, keys, ByteArray(0), e.bytes("payload"), Sealed.Pq(e.bytes("commit"), auth))
  }

  private fun auth(e: StandardExtensionElement): Sealed.Auth? {
    if (e.getFirstElement("pq-ik", NS)?.getAttributeValue("type").let { it != null && it != ALGORITHM }) return null
    val auth = Sealed.Auth(e.bytes("pq-ik") ?: return null, e.bytes("pq-sig") ?: return null, e.bytes("ik-sig") ?: return null)
    return auth.takeIf { it.key.size == PQ_KEY && it.signature.size == PQ_SIGNATURE && it.identitySignature.size == SIGNATURE }
  }

  private fun element(name: String) = StandardExtensionElement.builder(name, NS)

  fun write(s: Sealed): XmlElement {
    val header = element("header").addAttribute("sid", s.device.toString())
    s.pq!!.auth?.let { a ->
      header.addElement(element("pq-auth")
        .addElement(element("pq-ik").addAttribute("type", ALGORITHM).setText(text(a.key)).build())
        .addElement(element("pq-sig").setText(text(a.signature)).build())
        .addElement(element("ik-sig").setText(text(a.identitySignature)).build()).build())
    }
    for ((jid, keys) in s.keys.groupBy { it.jid }) {
      val block = element("keys").addAttribute("jid", jid)
      for (k in keys) {
        val key = element("key").addAttribute("rid", k.device.toString())
        if (k.isPreKey) key.addAttribute("kex", "true")
        block.addElement(key.setText(text(k.data)).build())
      }
      header.addElement(block.build())
    }
    val all = element("encrypted").addElement(header.build())
    s.payload?.let { all.addElement(element("payload").setText(text(it)).build()) }
    s.pq.commit?.let { all.addElement(element("commit").setText(text(it)).build()) }
    return all.build()
  }

  fun method(): XmlElement = StandardExtensionElement.builder("encryption", EME).addAttribute("name", "PQ-OMEMO2").addAttribute("namespace", NS).build()

  fun devices(list: StandardExtensionElement?): List<Int> = list?.getElements("device", NS).orEmpty().mapNotNull { it.id() }.distinct().take(MAX_DEVICES)
  fun devices(ids: List<Int>) = "<devices xmlns='$NS'>${ids.joinToString("") { "<device id='$it'/>" }}</devices>"

  // Ключі кривої передаються без першого байта, який лише позначає її тип
  private const val CURVE: Byte = 5
  private fun curve(b: ByteArray?) = b?.takeIf { it.size == 32 }?.let { byteArrayOf(CURVE) + it }
  private fun bare(b: ByteArray) = b.copyOfRange(1, b.size)

  /** null, якщо бракує хоч чогось: без постквантової частини сеанс не починають. */
  fun bundle(b: StandardExtensionElement?): Bundle? {
    fun type(name: String, expected: String) = b!!.getFirstElement(name, NS)?.getAttributeValue("type").let { it == null || it == expected }
    if (b == null || !type("pq-ik", ALGORITHM) || !type("kem-spk", KEM)) return null
    val signed = b.getFirstElement("spk", NS) ?: return null
    val last = b.getFirstElement("kem-spk", NS) ?: return null
    val pre = b.getFirstElement("prekeys", NS)?.getElements("pk", NS).orEmpty().mapNotNull { k -> (k.id() ?: return@mapNotNull null) to (curve(bytes(k.text)) ?: return@mapNotNull null) }.toMap()
    // Підпис охоплює їх усі, тож зіпсований ключ псує весь набір
    val kem = b.getFirstElement("kem-prekeys", NS)?.getElements("kem-pk", NS).orEmpty().map { k ->
      if (k.getAttributeValue("type").let { it != null && it != KEM }) return null
      Bundle.KemKey(k.id() ?: return null, bytes(k.text)?.takeIf { it.size == KEM_KEY } ?: return null, bytes(k.getAttributeValue("sig")) ?: return null)
    }
    return Bundle(signed.id() ?: return null, curve(bytes(signed.text)) ?: return null, b.bytes("spks") ?: return null, curve(b.bytes("ik")) ?: return null, pre,
      Bundle.Pq(Bundle.KemKey(last.id() ?: return null, bytes(last.text)?.takeIf { it.size == KEM_KEY } ?: return null, b.bytes("kem-spks") ?: return null), kem,
        b.bytes("pq-ik")?.takeIf { it.size == PQ_KEY } ?: return null, b.bytes("pq-sig")?.takeIf { it.size == PQ_SIGNATURE } ?: return null, b.bytes("ik-sig")?.takeIf { it.size == SIGNATURE } ?: return null))
  }

  fun bundle(b: Bundle): String {
    val pq = b.pq!!
    return "<bundle xmlns='$NS' rev='4'><spk id='${b.signedId}'>${text(bare(b.signedKey))}</spk><spks>${text(b.signature)}</spks><ik>${text(bare(b.identity))}</ik><prekeys>" +
      b.preKeys.entries.joinToString("") { "<pk id='${it.key}'>${text(bare(it.value))}</pk>" } + "</prekeys>" +
      "<kem-spk id='${pq.last.id}'>${text(pq.last.key)}</kem-spk><kem-spks>${text(pq.last.signature)}</kem-spks><kem-prekeys>" +
      pq.keys.joinToString("") { "<kem-pk id='${it.id}' sig='${text(it.signature)}'>${text(it.key)}</kem-pk>" } + "</kem-prekeys>" +
      "<pq-ik type='$ALGORITHM'>${text(pq.identity)}</pq-ik><pq-sig>${text(pq.signature)}</pq-sig><ik-sig>${text(pq.identitySignature)}</ik-sig></bundle>"
  }

  private const val KEM = "ML-KEM-1024"
}
