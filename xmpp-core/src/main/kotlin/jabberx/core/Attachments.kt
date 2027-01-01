package jabberx.core

import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.packet.XmlElement

/** Файл описують двома способами: простим посиланням, рівним тексту (XEP-0066), або докладно (XEP-0447). */
internal object Attachments {
  const val SFS = "urn:xmpp:sfs:0"
  const val OOB = "jabber:x:oob"
  private const val FILE = "urn:xmpp:file:metadata:0"
  private const val URL_DATA = "http://jabber.org/protocol/url-data"

  /** [isSealed]: опис прийшов усередині зашифрованого конверта, і посилання мусить містити ключ. */
  fun read(message: Message, body: String, isSealed: Boolean = false): Attachment? {
    val sharing = message.getExtensionElement("file-sharing", SFS) as? StandardExtensionElement
    val url = sharing?.getFirstElement("sources", SFS)?.getElements("url-data", URL_DATA)?.firstNotNullOfOrNull { it.getAttributeValue("target") }
      ?: (message.getExtensionElement("x", OOB) as? StandardExtensionElement)?.getFirstElement("url", OOB)?.text?.trim()?.takeIf { it == body.trim() }
      ?: (if (isSealed) body.trim() else return null)
    if (if (isSealed) SealedFile.parse(url) == null else !url.startsWith("https://", true)) return null
    val file = sharing?.getFirstElement("file", FILE)
    fun text(name: String) = file?.getFirstElement(name, FILE)?.text?.trim().orEmpty()
    val name = SyncFunctions.cleanFileName(text("name")).ifEmpty { Media.nameOf(url.substringBefore('#')) }
    val size = text("size").toLongOrNull()?.coerceAtLeast(0) ?: 0L
    val length = text("length").toLongOrNull()?.coerceAtLeast(0) ?: 0L
    // monocles надсилає тривалість звуку помноженою на тисячу; запису на кілька байтів за секунду не буває
    val millis = if (size > 0 && length / 1000 > size / 60) length / 1000 else length
    return Attachment(url, name, text("media-type").lowercase().ifEmpty { SyncFunctions.mimeType(name) }, size,
      text("width").toIntOrNull() ?: 0, text("height").toIntOrNull() ?: 0, millis)
  }

  /** Просте посилання читають усі клієнти, а докладний опис лише нові. */
  fun write(a: Attachment): List<XmlElement> {
    fun child(name: String, value: Any) = StandardExtensionElement.builder(name, FILE).setText(value.toString()).build()
    val file = StandardExtensionElement.builder("file", FILE)
      .addElement(child("media-type", a.mime)).addElement(child("name", a.name)).addElement(child("size", a.size))
    if (a.width > 0 && a.height > 0) file.addElement(child("width", a.width)).addElement(child("height", a.height))
    if (a.millis > 0) file.addElement(child("length", a.millis))
    val source = StandardExtensionElement.builder("url-data", URL_DATA).addAttribute("target", a.url).build()
    return listOf(
      StandardExtensionElement.builder("file-sharing", SFS).addAttribute("disposition", "inline").addElement(file.build())
        .addElement(StandardExtensionElement.builder("sources", SFS).addElement(source).build()).build(),
      // Саме другим: monocles бере перший опис і до назви та виду файлу після простого посилання вже не доходить
      StandardExtensionElement.builder("x", OOB).addElement("url", a.url).build(),
    )
  }
}
