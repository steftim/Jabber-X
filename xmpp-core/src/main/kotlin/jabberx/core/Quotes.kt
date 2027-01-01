package jabberx.core

/** Відповіді клієнтів, які не знають XEP-0461: чужий текст рядками з «>», а під ним свій. Ідея з Homin (Blackflexxy, GPL-3.0). */
internal object Quotes {
  /** Серед скількох попередніх повідомлень шукати процитоване. */
  const val DEPTH = 300

  /** Цитата на початку тексту й решта; null, якщо немає однієї з них. */
  fun split(text: String): Pair<String, String>? {
    val lines = text.split('\n')
    val count = lines.indexOfFirst { !it.startsWith('>') }
    if (count <= 0) return null
    val rest = lines.drop(count).joinToString("\n").trim()
    // Цитата в цитаті належить ще давнішій відповіді
    val quote = lines.take(count).map(Styling::unquote).dropWhile { it.startsWith('>') }.joinToString("\n").trim()
    return if (rest.isEmpty() || quote.isEmpty()) null else quote to rest
  }

  private fun plain(text: String) = text.lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString("\n")

  /** Чи процитовано саме [text]. Довгий текст деякі клієнти обривають трикрапкою. */
  fun isOf(quote: String, text: String): Boolean {
    val wanted = plain(quote)
    return listOfNotNull(text, split(text)?.second).any { candidate ->
      val known = plain(candidate)
      known.isNotEmpty() && (known == wanted || wanted.endsWith('…') && wanted.length > 20 && known.startsWith(wanted.dropLast(1).trimEnd()))
    }
  }
}
