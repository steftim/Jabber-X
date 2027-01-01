package jabberx.core

import org.jivesoftware.smack.util.PacketParserUtils
import org.jivesoftware.smack.util.StringUtils
import org.jivesoftware.smack.xml.XmlPullParser
import org.jxmpp.util.XmppDateTime
import java.util.Date

/** Допис стрічки (XEP-0472). [id]: номер запису на сервері. */
internal data class Post(
  val id: String, val title: String, val text: String, val published: Long, val updated: Long,
  val name: String = "", val jid: String = "", val files: List<Attachment> = emptyList(), val links: List<String> = emptyList(),
  /** Номер самого запису Atom; у чужих дописів він будь-який. */
  val atomId: String = "", val repliesTo: String = "",
  /** Автора засвідчив сам сервер PubSub атрибутом publisher (SEC-11). */
  val isVerifiedAuthor: Boolean = false,
) {
  /** Заголовок обов'язковий і в дописі без заголовка: тоді це його перший рядок або назва файлу. */
  val body: String get() {
    val isNameOfFile = text.isEmpty() && files.any { it.name == title || it.url == title }
    val parts = when {
      isNameOfFile -> emptyList()
      text.isEmpty() || text.startsWith(title) -> listOf(text.ifEmpty { title })
      else -> listOf(title, text)
    }.filter { it.isNotEmpty() }
    val said = parts.joinToString("\n")
    return (listOf(said) + links.filter { it !in said }).filter { it.isNotEmpty() }.joinToString("\n")
  }
}

/** Записи Atom (RFC 4287), якими обмінюються стрічки. */
internal object Atom {
  const val NAMESPACE = "http://www.w3.org/2005/Atom"
  private const val THREADS = "http://purl.org/syndication/thread/1.0"

  fun write(p: Post, address: String): String = buildString {
    fun tag(name: String, value: String, attributes: String = "") { append("<$name$attributes>").append(esc(value)).append("</$name>") }
    append("<entry xmlns='$NAMESPACE'>")
    tag("title", p.title, " type='text'")
    tag("id", p.atomId.ifEmpty { "urn:uuid:${p.id}" })
    tag("published", XmppDateTime.formatXEP0082Date(Date(p.published)))
    tag("updated", XmppDateTime.formatXEP0082Date(Date(p.updated)))
    append("<author>"); tag("name", p.name); tag("uri", "xmpp:${p.jid}"); append("</author>")
    if (p.text.isNotEmpty()) tag("content", p.text, " type='text'")
    append("<link rel='alternate' href='${esc(Address.item(address, p.id))}'/>")
    for (f in p.files) append("<link rel='enclosure' href='${esc(f.url)}' type='${esc(f.mime)}' title='${esc(f.name)}'${if (f.size > 0) " length='${f.size}'" else ""}/>")
    if (p.repliesTo.isNotEmpty()) Address.item(address, p.repliesTo).let { append("<in-reply-to xmlns='$THREADS' ref='${esc(it)}' href='${esc(it)}'/>") }
    append("</entry>")
  }

  /** Ділить написане на заголовок і решту. */
  fun split(text: String): Pair<String, String> = text.trim().let { it.substringBefore('\n').trim() to it.substringAfter('\n', "").trimEnd() }

  /** null: це не допис. */
  fun read(id: String, xml: String, publisher: String = ""): Post? = try {
    val p = PacketParserUtils.getParserFor(xml)
    if (p.name != "entry" || p.namespace != NAMESPACE) null else entry(id, p, publisher)
  } catch (e: Exception) {
    android.util.Log.w(TAG, "Допис $id: ${e.message}")
    null
  }

  private class Text(val type: String, val value: String)

  private fun entry(id: String, p: XmlPullParser, publisher: String): Post {
    val titles = ArrayList<Text>()
    val contents = ArrayList<Text>()
    val summaries = ArrayList<Text>()
    val files = ArrayList<Attachment>()
    val links = ArrayList<String>()
    var published = 0L
    var updated = 0L
    var name = ""
    var uri = ""
    var atomId = ""
    var repliesTo = ""
    val depth = p.depth
    while (true) {
      val event = p.next()
      if (event == XmlPullParser.Event.END_ELEMENT && p.depth == depth || event == XmlPullParser.Event.END_DOCUMENT) break
      if (event != XmlPullParser.Event.START_ELEMENT || p.depth != depth + 1) continue
      if (p.namespace == THREADS && p.name == "in-reply-to") {
        p.getAttributeValue("href")?.let(Address::itemOf)?.let { repliesTo = it }
        skip(p)
      } else if (p.namespace != NAMESPACE) skip(p) else when (p.name) {
        "title" -> titles += text(p)
        "content" -> contents += text(p)
        "summary" -> summaries += text(p)
        "id" -> atomId = text(p).value
        "published" -> published = time(text(p).value)
        "updated" -> updated = time(text(p).value)
        "author" -> {
          val inner = p.depth
          while (true) {
            val e = p.next()
            if (e == XmlPullParser.Event.END_ELEMENT && p.depth == inner) break
            if (e == XmlPullParser.Event.START_ELEMENT) when (p.name) {
              "name" -> name = text(p).value
              "uri" -> uri = text(p).value
              else -> skip(p)
            }
          }
        }
        "link" -> {
          val url = p.getAttributeValue("href").orEmpty()
          val isWeb = url.startsWith("https://", true) || url.startsWith("http://", true)
          when (p.getAttributeValue("rel") ?: "alternate") {
            "enclosure" -> if (url.startsWith("https://", true) && files.size < MAX_FILES) {
              val file = SyncFunctions.cleanFileName(p.getAttributeValue("title").orEmpty()).ifEmpty { Media.nameOf(url) }
              val mime = p.getAttributeValue("type")?.lowercase()?.ifEmpty { null } ?: SyncFunctions.mimeType(file)
              files += Attachment(url, file, mime, p.getAttributeValue("length")?.toLongOrNull()?.coerceAtLeast(0) ?: 0)
            } else if (isWeb) links += url
            "alternate", "related" -> if (isWeb && links.size < MAX_FILES) links += url
          }
          skip(p)
        }
        else -> skip(p)
      }
    }
    fun best(list: List<Text>) = (list.firstOrNull { it.type == "text" && it.value.isNotEmpty() } ?: list.firstOrNull { it.value.isNotEmpty() })?.value.orEmpty()
    val said = Address.normalize(uri).orEmpty()
    // Автором може назватися хто завгодно, а того, хто опублікував, називає сервер
    val jid = publisher.ifEmpty { said }
    return Post(id, best(titles), best(contents).ifEmpty { best(summaries) }, if (published > 0) published else updated, updated,
      if (publisher.isNotEmpty() && said.isNotEmpty() && said != publisher) Address.local(publisher) else name.ifEmpty { Address.local(jid) },
      jid, files, links.distinct(), atomId, repliesTo, publisher.isNotEmpty())
  }

  private fun skip(p: XmlPullParser) { val depth = p.depth; while (!(p.next() == XmlPullParser.Event.END_ELEMENT && p.depth == depth)) Unit }

  /** Вміст елемента разом із вкладеним: XHTML перетворюється на звичайний текст. */
  private fun text(p: XmlPullParser): Text {
    val type = p.getAttributeValue("type") ?: "text"
    val depth = p.depth
    val out = StringBuilder()
    val isNested = type == "xhtml" || '/' in type && type != "text/plain"
    while (true) {
      val event = p.next()
      if (event == XmlPullParser.Event.END_ELEMENT && p.depth == depth) break
      when (event) {
        XmlPullParser.Event.TEXT_CHARACTERS -> out.append(if (isNested) esc(p.text) else p.text)
        XmlPullParser.Event.START_ELEMENT -> out.append("<${p.name}").append(p.getAttributeValue("href")?.let { " href=\"${esc(it)}\"" }.orEmpty()).append('>')
        XmlPullParser.Event.END_ELEMENT -> out.append("</${p.name}>")
        else -> {}
      }
    }
    return if (type == "text" || type == "text/plain") Text("text", out.toString().trim()) else Text("html", plain(out.toString()))
  }

  private val spaces = Regex("[ \\t\\r\\n]+")
  private val blockTags = setOf("br", "/p", "/div", "/li", "/h1", "/h2", "/h3", "/h4", "/h5", "/h6", "/tr", "/blockquote", "/pre")
  private val hrefAttr = Regex("(?i)\\bhref\\s*=\\s*(?:\"([^\"]*)\"|'([^']*)')")
  private val entities = Regex("&(#x?[0-9a-fA-F]+|[a-zA-Z]+);")
  private val names = mapOf("lt" to "<", "gt" to ">", "amp" to "&", "quot" to "\"", "apos" to "'", "nbsp" to " ", "mdash" to "—", "ndash" to "–",
    "laquo" to "«", "raquo" to "»", "hellip" to "…", "rsquo" to "’", "lsquo" to "‘", "ldquo" to "“", "rdquo" to "”", "copy" to "©")

  /** Лінійний розбір HTML без регексів із квадратичним відкатом (SEC-18). */
  fun plain(html: String): String {
    val s = html.take(MAX_TEXT).replace(spaces, " ")
    val out = StringBuilder(s.length)
    var i = 0
    var linkUrl: String? = null
    var linkStart = 0
    while (i < s.length) {
      if (s.startsWith("<!--", i)) {
        val end = s.indexOf("-->", i + 4)
        i = if (end < 0) s.length else end + 3
        continue
      }
      if (s[i] != '<') {
        out.append(s[i++])
        continue
      }
      val end = s.indexOf('>', i + 1)
      if (end < 0) break
      val raw = s.substring(i + 1, end).trim()
      i = end + 1
      val name = raw.takeWhile { !it.isWhitespace() && it != '/' || it == '/' && raw.startsWith('/') }.let {
        if (it.startsWith('/')) "/" + raw.drop(1).takeWhile { c -> !c.isWhitespace() && c != '/' } else raw.takeWhile { c -> !c.isWhitespace() && c != '/' }
      }.lowercase()
      when {
        name == "script" || name == "style" -> {
          val close = s.indexOf("</$name", i, ignoreCase = true)
          if (close < 0) { i = s.length; break }
          val closeEnd = s.indexOf('>', close + name.length + 2)
          i = if (closeEnd < 0) s.length else closeEnd + 1
        }
        name == "a" && linkUrl == null -> {
          val m = hrefAttr.find(raw)
          if (m != null) {
            linkUrl = m.groupValues[1].ifEmpty { m.groupValues[2] }
            linkStart = out.length
          }
        }
        name == "/a" && linkUrl != null -> {
          val shown = out.substring(linkStart).trim()
          val url = linkUrl
          linkUrl = null
          out.setLength(linkStart)
          out.append(if (!url.startsWith("http", true) || decode(shown) == decode(url)) shown else "$shown ($url)")
        }
        name in blockTags -> out.append('\n')
      }
    }
    return decode(out.toString()).lines().joinToString("\n") { it.trim() }.replace(Regex("\n{3,}"), "\n\n").trim()
  }

  private fun decode(s: String) = entities.replace(s) { m ->
    val name = m.groupValues[1]
    val code = when {
      name.startsWith("#x", true) -> name.drop(2).toIntOrNull(16)
      name.startsWith("#") -> name.drop(1).toIntOrNull()
      else -> return@replace names[name] ?: m.value
    }
    if (code != null && code >= 32 && Character.isValidCodePoint(code) && code !in 0xD800..0xDFFF) String(Character.toChars(code)) else ""
  }

  private fun time(text: String) = try { XmppDateTime.parseXEP0082Date(text.trim()).time } catch (_: Exception) { 0L }
  private fun esc(text: String) = StringUtils.escapeForXml(text).toString()

  private const val MAX_FILES = 10
  private const val MAX_TEXT = 200_000
}
