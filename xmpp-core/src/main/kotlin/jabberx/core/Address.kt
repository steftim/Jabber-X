package jabberx.core

import org.jxmpp.jid.EntityBareJid
import org.jxmpp.jid.impl.JidCreate
import java.net.URLDecoder
import java.net.URLEncoder

/** Перевірка й нормалізація адрес. */
object Address {
  /** Повертає нормалізовану адресу user@domain або null. */
  @JvmStatic
  fun normalize(text: String): String? {
    val trimmed = text.trim().removePrefix("xmpp:").substringBefore('?')
    if ('@' !in trimmed || trimmed.any { it.isWhitespace() }) return null
    return try {
      val jid: EntityBareJid = JidCreate.entityBareFrom(trimmed)
      if (jid.domain.toString().isEmpty()) null else jid.toString()
    } catch (_: Exception) {
      null
    }
  }

  @JvmStatic
  fun isValid(text: String) = normalize(text) != null || feed(text) != null

  // Стрічки новин: замість кімнати адресою є вузол служби, записаний посиланням xmpp:служба?;node=назва

  fun isFeed(jid: String) = jid.startsWith("xmpp:")

  /** Повертає нормалізовану адресу стрічки або null. */
  fun feed(text: String): String? {
    if (!text.trim().startsWith("xmpp:", true)) return null
    val node = parameter(text, "node")?.takeIf { it.length <= 1000 } ?: return null
    return try {
      feed(JidCreate.bareFrom(decode(text.trim().drop(5).substringBefore('?'))).toString(), node)
    } catch (_: Exception) {
      null
    }
  }

  fun feed(service: String, node: String) = "xmpp:${service.removePrefix("xmpp:")}?;node=${encode(node)}"
  fun service(feed: String) = feed.removePrefix("xmpp:").substringBefore('?')
  fun node(feed: String) = parameter(feed, "node").orEmpty()
  /** Назва, коли сервер її не каже: блог на адресі людини зветься її ім'ям. */
  fun nameOf(feed: String) = service(feed).let { if ('@' in it) local(it) else node(feed) }
  /** Посилання на окремий допис. */
  fun item(feed: String, id: String) = "$feed;item=${encode(id)}"
  fun itemOf(link: String) = if (link.startsWith("xmpp:", true)) parameter(link, "item") else null

  // Файли одного допису показуються окремими повідомленнями
  fun part(item: String, number: Int) = "$item${Rooms.SEPARATOR}$number"
  fun whole(id: String) = id.substringBefore(Rooms.SEPARATOR)

  private fun parameter(link: String, name: String) =
    link.trim().substringAfter('?', "").split(';', '&').firstOrNull { it.startsWith("$name=") }?.let { decode(it.substringAfter('=')) }?.ifEmpty { null }

  private fun encode(text: String) = URLEncoder.encode(text, "UTF-8").replace("+", "%20").replace("%3A", ":")
  private fun decode(text: String) = try { URLDecoder.decode(text.replace("+", "%2B"), "UTF-8") } catch (_: IllegalArgumentException) { text }

  fun local(jid: String) = jid.substringBefore('@')
}
