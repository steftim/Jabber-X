package jabberx.core

import org.jxmpp.jid.EntityBareJid
import org.jxmpp.jid.impl.JidCreate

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
  fun isValid(text: String) = normalize(text) != null

  fun local(jid: String) = jid.substringBefore('@')
}
