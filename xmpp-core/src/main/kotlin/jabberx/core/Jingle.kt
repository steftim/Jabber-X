package jabberx.core

import org.jivesoftware.smack.packet.StandardExtensionElement
import org.jivesoftware.smack.util.StringUtils

/** Переклад між описом SDP, яким користується WebRTC, та Jingle (XEP-0166, 0167, 0176, 0293, 0294, 0320, 0338, 0339). */
internal object Jingle {
  const val NS = "urn:xmpp:jingle:1"
  const val MESSAGE = "urn:xmpp:jingle-message:0"
  const val RTP = "urn:xmpp:jingle:apps:rtp:1"
  const val ICE = "urn:xmpp:jingle:transports:ice-udp:1"
  const val DTLS = "urn:xmpp:jingle:apps:dtls:0"
  /** Відбиток ключа дзвінка, зашифрований OMEMO: так роблять Conversations, monocles і Dino. */
  const val SEALED_DTLS = "http://gultsch.de/xmpp/drafts/omemo/dlts-srtp-verification"
  private const val GROUPING = "urn:xmpp:jingle:apps:grouping:0"
  private const val FEEDBACK = "urn:xmpp:jingle:apps:rtp:rtcp-fb:0"
  private const val EXTENSIONS = "urn:xmpp:jingle:apps:rtp:rtp-hdrext:0"
  private const val SOURCES = "urn:xmpp:jingle:apps:rtp:ssma:0"
  private const val ICE_OPTION = "http://gultsch.de/xmpp/drafts/jingle/transports/ice-udp/option"
  val FEATURES = listOf(NS, MESSAGE, RTP, "urn:xmpp:jingle:apps:rtp:audio", "urn:xmpp:jingle:apps:rtp:video", ICE, DTLS, GROUPING, SEALED_DTLS)

  /** Опис, який не вдалося зрозуміти. */
  class Malformed(message: String) : IllegalArgumentException(message)

  fun esc(text: String) = StringUtils.escapeForXml(text).toString()

  private class Section(val line: String) {
    val attributes = ArrayList<Pair<String, String>>()
    fun all(name: String) = attributes.filter { it.first == name }.map { it.second }
    fun first(name: String) = attributes.firstOrNull { it.first == name }?.second
  }

  /** Перша частина належить усьому сеансу, далі по одній на кожен потік. */
  private fun parse(sdp: String): List<Section> {
    val sections = arrayListOf(Section(""))
    for (line in sdp.split("\r\n", "\n")) when {
      line.startsWith("m=") -> sections += Section(line.drop(2))
      line.startsWith("a=") -> sections.last().attributes += line.drop(2).let { it.substringBefore(':') to it.substringAfter(':', "") }
    }
    return sections
  }

  /** Назви потоків у тому порядку, якого має дотримуватися й відповідь. */
  fun names(sdp: String) = parse(sdp).drop(1).map { it.first("mid").orEmpty() to it.line.substringBefore(' ') }

  /** Вміст елемента jingle. [seal] загортає відбиток ключа або повертає null, якщо шифрувати його немає для кого. */
  fun contents(sdp: String, isInitiator: Boolean, seal: (String) -> String? = { null }): String {
    val all = parse(sdp)
    val session = all.first()
    val out = StringBuilder()
    for (s in all.drop(1)) {
      val parts = s.line.split(' ')
      if (parts.getOrNull(1) == "0") continue
      out.append("<content creator='initiator' name='${esc(s.first("mid").orEmpty())}' senders='${senders(s, isInitiator)}'>")
      out.append(description(s, parts[0], parts.drop(3))).append(transport(session, s, seal)).append("</content>")
    }
    for (g in session.all("group")) {
      val names = g.split(' ')
      out.append("<group xmlns='$GROUPING' semantics='${esc(names[0])}'>").append(names.drop(1).joinToString("") { "<content name='${esc(it)}'/>" }).append("</group>")
    }
    return out.toString()
  }

  private fun senders(s: Section, isInitiator: Boolean) = when {
    s.first("sendonly") != null -> if (isInitiator) "initiator" else "responder"
    s.first("recvonly") != null -> if (isInitiator) "responder" else "initiator"
    s.first("inactive") != null -> "none"
    else -> "both"
  }

  private fun description(s: Section, media: String, formats: List<String>): String {
    fun feedback(id: String) = s.all("rtcp-fb").filter { it.substringBefore(' ') == id }.joinToString("") { f ->
      val (type, more) = f.substringAfter(' ').let { it.substringBefore(' ') to it.substringAfter(' ', "") }
      if (type == "trr-int") "<rtcp-fb-trr-int xmlns='$FEEDBACK' value='${esc(more)}'/>"
      else "<rtcp-fb xmlns='$FEEDBACK' type='${esc(type)}'${if (more.isEmpty()) "" else " subtype='${esc(more)}'"}/>"
    }
    val out = StringBuilder("<description xmlns='$RTP' media='${esc(media)}'>")
    for (id in formats) {
      val (name, clock, channels) = (s.all("rtpmap").firstOrNull { it.startsWith("$id ") } ?: continue).substringAfter(' ').split('/').let { Triple(it[0], it.getOrElse(1) { "" }, it.getOrNull(2)) }
      out.append("<payload-type id='${esc(id)}' name='${esc(name)}' clockrate='${esc(clock)}'${if (channels == null) "" else " channels='${esc(channels)}'"}>")
      for (p in s.all("fmtp").filter { it.startsWith("$id ") }.flatMap { it.substringAfter(' ').split(';') }.map { it.trim() }.filter { it.isNotEmpty() })
        out.append("<parameter name='${esc(if ('=' in p) p.substringBefore('=') else "")}' value='${esc(p.substringAfter('='))}'/>")
      out.append(feedback(id)).append("</payload-type>")
    }
    out.append(feedback("*"))
    for (e in s.all("extmap")) out.append("<rtp-hdrext xmlns='$EXTENSIONS' id='${esc(e.substringBefore(' ').substringBefore('/'))}' uri='${esc(e.substringAfter(' ').substringBefore(' '))}'/>")
    if (s.first("extmap-allow-mixed") != null) out.append("<extmap-allow-mixed xmlns='$EXTENSIONS'/>")
    for (g in s.all("ssrc-group")) g.split(' ').let { p ->
      out.append("<ssrc-group xmlns='$SOURCES' semantics='${esc(p[0])}'>").append(p.drop(1).joinToString("") { "<source ssrc='${esc(it)}'/>" }).append("</ssrc-group>")
    }
    for ((id, list) in s.all("ssrc").groupBy { it.substringBefore(' ') }) {
      out.append("<source xmlns='$SOURCES' ssrc='${esc(id)}'>")
      for (p in list) p.substringAfter(' ').let { out.append("<parameter name='${esc(it.substringBefore(':'))}' value='${esc(it.substringAfter(':', ""))}'/>") }
      out.append("</source>")
    }
    if (s.first("rtcp-mux") != null) out.append("<rtcp-mux/>")
    return out.append("</description>").toString()
  }

  private fun transport(session: Section, s: Section, seal: (String) -> String?): String {
    fun value(name: String) = s.first(name) ?: session.first(name)
    val out = StringBuilder("<transport xmlns='$ICE' ufrag='${esc(value("ice-ufrag").orEmpty())}' pwd='${esc(value("ice-pwd").orEmpty())}'>")
    for (o in value("ice-options").orEmpty().split(' ')) if (o == "trickle" || o == "renomination") out.append("<$o xmlns='$ICE_OPTION'/>")
    value("fingerprint")?.let { f ->
      val (hash, print) = f.substringBefore(' ') to f.substringAfter(' ')
      val about = "hash='${esc(hash)}' setup='${esc(value("setup") ?: "actpass")}'"
      val sealed = seal(print)
      out.append(if (sealed == null) "<fingerprint xmlns='$DTLS' $about>${esc(print)}</fingerprint>" else "<fingerprint xmlns='$SEALED_DTLS' $about>$sealed</fingerprint>")
    }
    s.all("candidate").mapNotNull { candidate("candidate:$it") }.forEach { out.append(it) }
    return out.append("</transport>").toString()
  }

  private fun candidate(line: String): String? {
    val p = line.removePrefix("candidate:").split(' ')
    if (p.size < 8 || !p[2].equals("udp", true)) return null
    val more = p.drop(6).chunked(2).filter { it.size == 2 }.associate { (k, v) -> k to v }
    fun attribute(name: String, value: String?) = if (value == null) "" else " $name='${esc(value)}'"
    return "<candidate component='${esc(p[1])}' foundation='${esc(p[0])}' generation='${esc(more["generation"] ?: "0")}' id='${java.util.UUID.randomUUID()}' ip='${esc(p[4])}' port='${esc(p[5])}' priority='${esc(p[3])}' protocol='udp' type='${esc(more["typ"] ?: "host")}'" +
      attribute("rel-addr", more["raddr"]) + attribute("rel-port", more["rport"]) + "/>"
  }

  /** Вміст transport-info з однією адресою, на якій нас можна дістатися; null, якщо передати її цим способом не можна. */
  fun candidate(name: String, line: String, ufrag: String, password: String) = candidate(line)?.let {
    "<content creator='initiator' name='${esc(name)}'><transport xmlns='$ICE' ufrag='${esc(ufrag)}' pwd='${esc(password)}'>$it</transport></content>"
  }

  /** Вміст transport-info, яким з'єднання шукають наново: лише нові ключі, без жодної адреси. */
  fun restart(sdp: String): String {
    val (ufrag, password) = credentials(sdp)
    return names(sdp).joinToString("") { (name, _) ->
      "<content creator='initiator' name='${esc(name)}'><transport xmlns='$ICE' ufrag='${esc(ufrag)}' pwd='${esc(password)}'><trickle xmlns='$ICE_OPTION'/></transport></content>"
    }
  }

  fun setup(sdp: String) = parse(sdp).firstNotNullOfOrNull { it.first("setup") }.orEmpty()

  fun credentials(sdp: String) = parse(sdp).let { all ->
    fun find(name: String) = all.firstNotNullOfOrNull { it.first(name) }.orEmpty()
    find("ice-ufrag") to find("ice-pwd")
  }

  // Jingle → SDP

  private fun StandardExtensionElement.attribute(name: String): String? = getAttributeValue(name)
  /** Усе, що потрапить у рядок SDP, прийшло ззовні: перенос рядка дозволив би дописати туди що завгодно. */
  private fun word(text: String?, what: String): String {
    if (text.isNullOrEmpty() || text.any { it.isWhitespace() || it.isISOControl() }) throw Malformed("bad $what")
    return text
  }
  private fun line(text: String?): String = text.orEmpty().trim().also { t -> if (t.any { it.isISOControl() }) throw Malformed("bad value") }

  private fun contentsOf(jingle: StandardExtensionElement) = jingle.elements.filter { it.elementName == "content" }
  private fun StandardExtensionElement.child(name: String, namespace: String) = elements.firstOrNull { it.elementName == name && it.namespace == namespace }

  /** Якого виду потоки пропонує [jingle]. */
  fun media(jingle: StandardExtensionElement) = contentsOf(jingle).mapNotNull { it.child("description", RTP)?.attribute("media") }

  /** Чи зашифровано відбитки ключів усіх потоків. */
  fun isSealed(jingle: StandardExtensionElement) = contentsOf(jingle).let { all -> all.isNotEmpty() && all.all { it.child("transport", ICE)?.child("fingerprint", SEALED_DTLS) != null } }

  /**
   * Опис співрозмовника. [order]: потоки, які запропонували ми; відповідь має перелічити їх усі в тому самому порядку.
   * [open] відкриває зашифрований відбиток ключа.
   */
  fun sdp(jingle: StandardExtensionElement, isFromInitiator: Boolean, order: List<Pair<String, String>>? = null, open: (StandardExtensionElement) -> String): String {
    val contents = contentsOf(jingle).associateBy { word(it.attribute("name"), "name") }
    if (contents.isEmpty()) throw Malformed("no contents")
    val out = StringBuilder("v=0\r\no=- 8770656990916039506 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\n")
    for (g in jingle.elements.filter { it.elementName == "group" && it.namespace == GROUPING })
      out.append("a=group:").append((listOf(word(g.attribute("semantics"), "group")) + g.elements.map { word(it.attribute("name"), "group") }).joinToString(" ")).append("\r\n")
    out.append("a=msid-semantic: WMS my-media-stream\r\n")
    val isGrouped = jingle.child("group", GROUPING) != null
    for ((name, kind) in order ?: contents.keys.map { it to "" }) {
      val c = contents[name]
      if (c == null) out.append("m=$kind 0 UDP/TLS/RTP/SAVPF 0\r\nc=IN IP4 0.0.0.0\r\na=inactive\r\na=mid:$name\r\n")
      else media(out, name, c, isFromInitiator, isGrouped, open)
    }
    return out.toString()
  }

  private fun media(out: StringBuilder, name: String, c: StandardExtensionElement, isFromInitiator: Boolean, isGrouped: Boolean, open: (StandardExtensionElement) -> String) {
    val d = c.child("description", RTP) ?: throw Malformed("no description")
    val lines = ArrayList<String>()
    fun feedback(id: String, from: StandardExtensionElement) {
      for (f in from.elements) if (f.namespace == FEEDBACK) {
        if (f.elementName == "rtcp-fb-trr-int") lines += "rtcp-fb:$id trr-int ${word(f.attribute("value"), "feedback")}"
        else lines += "rtcp-fb:$id ${word(f.attribute("type"), "feedback")}" + f.attribute("subtype").let { if (it.isNullOrEmpty()) "" else " " + line(it) }
      }
    }
    val formats = d.elements.filter { it.elementName == "payload-type" }.map { p ->
      val id = word(p.attribute("id"), "payload").also { it.toIntOrNull() ?: throw Malformed("bad payload") }
      val channels = p.attribute("channels")?.toIntOrNull() ?: 1
      lines += "rtpmap:$id ${word(p.attribute("name"), "payload")}/${word(p.attribute("clockrate"), "payload")}" + if (channels > 1) "/$channels" else ""
      val parameters = p.elements.filter { it.elementName == "parameter" }.map { line(it.attribute("name")).let { n -> if (n.isEmpty()) "" else "$n=" } + line(it.attribute("value")) }
      if (parameters.isNotEmpty()) lines += "fmtp:$id ${parameters.joinToString(";")}"
      feedback(id, p)
      id
    }
    if (formats.isEmpty()) throw Malformed("no payloads")
    feedback("*", d)
    for (e in d.elements) when (e.elementName) {
      "rtp-hdrext" -> lines += "extmap:${word(e.attribute("id"), "extension")} ${word(e.attribute("uri"), "extension")}"
      "extmap-allow-mixed" -> lines += "extmap-allow-mixed"
      "ssrc-group" -> lines += "ssrc-group:${word(e.attribute("semantics"), "group")} ${e.elements.joinToString(" ") { word(it.attribute("ssrc"), "source") }}"
      "source" -> for (p in e.elements) lines += "ssrc:${word(e.attribute("ssrc"), "source")} ${word(p.attribute("name"), "source")}" + p.attribute("value").let { if (it.isNullOrEmpty()) "" else ":" + line(it) }
    }
    val t = c.child("transport", ICE) ?: throw Malformed("no transport")
    lines += "ice-ufrag:${word(t.attribute("ufrag"), "ufrag")}"
    lines += "ice-pwd:${word(t.attribute("pwd"), "pwd")}"
    val options = t.elements.filter { it.namespace == ICE_OPTION }.map { it.elementName }
    lines += "ice-options:" + options.ifEmpty { listOf("trickle") }.joinToString(" ")
    val f = (t.child("fingerprint", SEALED_DTLS) ?: t.child("fingerprint", DTLS)) ?: throw Malformed("the call is not encrypted")
    lines += "fingerprint:${word(f.attribute("hash"), "fingerprint")} ${word((if (f.namespace == SEALED_DTLS) open(f) else f.text)?.trim(), "fingerprint")}"
    lines += "setup:${word(f.attribute("setup") ?: "actpass", "setup").lowercase()}"
    lines += when (c.attribute("senders")) {
      "initiator" -> if (isFromInitiator) "sendonly" else "recvonly"
      "responder" -> if (isFromInitiator) "recvonly" else "sendonly"
      "none" -> "inactive"
      else -> "sendrecv"
    }
    lines += "mid:$name"
    if (isGrouped || d.elements.any { it.elementName == "rtcp-mux" }) lines += "rtcp-mux"
    lines += "rtcp:9 IN IP4 0.0.0.0"
    out.append("m=${word(d.attribute("media"), "media").lowercase()} 9 UDP/TLS/RTP/SAVPF ${formats.joinToString(" ")}\r\nc=IN IP4 0.0.0.0\r\n")
    lines.forEach { out.append("a=").append(it).append("\r\n") }
  }

  class Candidate(val name: String, val line: String)

  /** Адреси співрозмовника з будь-якого повідомлення сеансу. */
  fun candidates(jingle: StandardExtensionElement): List<Candidate> = contentsOf(jingle).flatMap { c ->
    val t = c.child("transport", ICE) ?: return@flatMap emptyList()
    t.elements.filter { it.elementName == "candidate" && it.attribute("protocol").equals("udp", true) }.mapNotNull { e ->
      try {
        fun part(name: String) = word(e.attribute(name), name)
        val more = listOf("typ" to (e.attribute("type") ?: "host"), "raddr" to e.attribute("rel-addr"), "rport" to e.attribute("rel-port"), "generation" to e.attribute("generation"), "ufrag" to t.attribute("ufrag"))
          .filter { !it.second.isNullOrEmpty() }.joinToString(" ") { (k, v) -> "$k ${word(v, k)}" }
        Candidate(c.attribute("name").orEmpty(), "candidate:${part("foundation")} ${part("component")} udp ${part("priority")} ${part("ip")} ${part("port")} $more")
      } catch (_: Malformed) {
        null
      }
    }
  }

  /** Нові ключі з'єднання з transport-info: ними співрозмовник просить шукати шлях наново. */
  fun credentials(jingle: StandardExtensionElement): Pair<String, String>? {
    val t = contentsOf(jingle).firstNotNullOfOrNull { it.child("transport", ICE) } ?: return null
    return (t.attribute("ufrag") ?: return null) to (t.attribute("pwd") ?: return null)
  }

  /** Той самий опис із новими ключами з'єднання. */
  fun withCredentials(sdp: String, credentials: Pair<String, String>, setup: String) = sdp.split("\r\n").joinToString("\r\n") {
    when {
      it.startsWith("a=ice-ufrag:") -> "a=ice-ufrag:" + word(credentials.first, "ufrag")
      it.startsWith("a=ice-pwd:") -> "a=ice-pwd:" + word(credentials.second, "pwd")
      it.startsWith("a=setup:") -> "a=setup:$setup"
      else -> it
    }
  }
}
