package jabberx.core

import org.drinkless.tdlib.TdApi

/**
 * Тексти самого ядра мовою інтерфейсу: події груп, причини відмов, помилки. У базі й у коді вони англійські,
 * а перекладаються лише дорогою до застосунку, тож зміна мови діє й на давні записи. Невідомий текст лишається таким, як є.
 */
internal object CoreTexts {
  private class Template(val pattern: Regex, val text: String)

  private val exact = HashMap<String, String>()
  private val templates = ArrayList<Template>()

  @Volatile private var language = ""

  /** Рядок файла: «англійською|перекладом»; `%s` заступає змінну частину. */
  internal fun read(language: String): List<Pair<String, String>> =
    CoreTexts::class.java.getResourceAsStream("/languages/core-$language.txt")?.use { it.reader().readLines() }.orEmpty()
      .filter(String::isNotEmpty).map { it.substringBefore('|') to it.substringAfter('|') }

  @Synchronized fun use(language: String) {
    if (this.language == language) return
    this.language = language
    exact.clear(); templates.clear()
    if (!language.all { it in 'a'..'z' }) return
    for ((from, to) in read(language)) {
      if ("%s" !in from) exact[from] = to
      else templates += Template(Regex(from.split("%s").joinToString("(.+?)", "^", "$") { Regex.escape(it) }, RegexOption.DOT_MATCHES_ALL), to)
    }
    // Точніший шаблон важливіший за загальний
    templates.sortByDescending { it.pattern.pattern.length }
  }

  @Synchronized fun show(text: String): String {
    exact[text]?.let { return it }
    for (t in templates) {
      val values = t.pattern.matchEntire(text)?.groupValues?.drop(1) ?: continue
      val parts = t.text.split("%s")
      return parts.indices.joinToString("") { i -> parts[i] + if (i < parts.size - 1) exact[values[i]] ?: values[i] else "" }
    }
    return text
  }

  fun show(o: TdApi.Object): TdApi.Object = when (o) {
    is TdApi.Error -> TdApi.Error(o.code, show(o.message.orEmpty()))
    is UpdateCannotEncrypt -> UpdateCannotEncrypt(o.chatId, show(o.reason))
    is ChatEncryption -> ChatEncryption(o.mode, show(o.problem), o.keys, o.hasPostQuantum)
    is TdApi.UpdateServiceNotification -> o.also { u -> (u.content as? TdApi.MessageText)?.text?.let { it.text = show(it.text) } }
    else -> o
  }
}
