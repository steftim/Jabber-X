package jabberx.core

import org.drinkless.tdlib.TdApi

/**
 * Форматування XEP-0393: розмітка їде прямо в тексті, тож клієнт без підтримки покаже звичайний текст із зірочками.
 *
 * Знаки розмітки приховуються, тому, на відміну від стандарту, кінцевий знак мусить стояти не перед літерою чи
 * цифрою: інакше `_назва_змінної` втратила б підкреслення.
 */
internal object Styling {
  private const val FENCE = "```"
  private const val MARKS = "*_~`"
  private const val MAX_DEPTH = 8

  private fun typeOf(mark: Char): TdApi.TextEntityType = when (mark) {
    '*' -> TdApi.TextEntityTypeBold()
    '_' -> TdApi.TextEntityTypeItalic()
    '~' -> TdApi.TextEntityTypeStrikethrough()
    else -> TdApi.TextEntityTypeCode()
  }

  private fun markOf(type: TdApi.TextEntityType): Char? = when (type) {
    is TdApi.TextEntityTypeBold -> '*'
    is TdApi.TextEntityTypeItalic -> '_'
    is TdApi.TextEntityTypeStrikethrough -> '~'
    is TdApi.TextEntityTypeCode -> '`'
    else -> null
  }

  private fun isCode(type: TdApi.TextEntityType) =
    type is TdApi.TextEntityTypeCode || type is TdApi.TextEntityTypePre || type is TdApi.TextEntityTypePreCode

  /** [isPlain]: відправник заборонив тлумачити розмітку; посилання шукаються однаково. */
  fun decode(body: String, isPlain: Boolean = false): TdApi.FormattedText {
    val out = StringBuilder()
    val found = ArrayList<TdApi.TextEntity>()
    if (isPlain) out.append(body) else blocks(body.split('\n'), out, found, false)
    val text = out.toString()
    for (link in Markup.findEntities(text)) {
      val end = link.offset + link.length
      val isAllowed = found.none {
        val last = it.offset + it.length
        val overlaps = link.offset < last && end > it.offset
        overlaps && (isCode(it.type) || !(it.offset <= link.offset && last >= end || it.offset >= link.offset && last <= end))
      }
      if (isAllowed) found.add(link)
    }
    found.sortWith(compareBy({ it.offset }, { -it.length }))
    return TdApi.FormattedText(text, found.toTypedArray())
  }

  private fun blocks(lines: List<String>, out: StringBuilder, found: MutableList<TdApi.TextEntity>, inQuote: Boolean) {
    var i = 0
    while (i < lines.size) {
      if (i > 0) out.append('\n')
      val line = lines[i]
      val start = out.length
      if (line.startsWith(FENCE)) {
        val end = (i + 1 until lines.size).firstOrNull { lines[it].trimEnd() == FENCE } ?: lines.size
        val code = lines.subList(i + 1, end).joinToString("\n")
        if (code.isNotEmpty()) {
          out.append(code)
          val language = line.substring(FENCE.length).trim()
          found.add(TdApi.TextEntity(start, code.length, if (language.isEmpty()) TdApi.TextEntityTypePre() else TdApi.TextEntityTypePreCode(language)))
          i = end + 1
          continue
        }
      }
      if (line.startsWith('>') && !inQuote) {
        val end = (i until lines.size).firstOrNull { !lines[it].startsWith('>') } ?: lines.size
        blocks(lines.subList(i, end).map(::unquote), out, found, true)
        if (out.length > start) found.add(TdApi.TextEntity(start, out.length - start, TdApi.TextEntityTypeBlockQuote()))
        i = end
        continue
      }
      spans(line, out, found, 0)
      i++
    }
  }

  fun unquote(line: String) = line.removePrefix(">").removePrefix(" ")

  private fun spans(line: String, out: StringBuilder, found: MutableList<TdApi.TextEntity>, depth: Int) {
    var i = 0
    // Знаки, пари яким далі в рядку вже точно немає: без цього довгий рядок зі зірочок розбирався б дуже довго
    val single = HashSet<Char>()
    while (i < line.length) {
      val c = line[i]
      if (c in MARKS && c !in single && depth < MAX_DEPTH && (i == 0 || line[i - 1].isWhitespace()) && i + 1 < line.length && !line[i + 1].isWhitespace() && line[i + 1] != c) {
        val end = (i + 2 until line.length).firstOrNull { line[it] == c && !line[it - 1].isWhitespace() && (it + 1 == line.length || !line[it + 1].isLetterOrDigit()) }
        if (end == null) single.add(c) else {
          val start = out.length
          val content = line.substring(i + 1, end)
          if (c == '`') out.append(content) else spans(content, out, found, depth + 1)
          found.add(TdApi.TextEntity(start, out.length - start, typeOf(c)))
          i = end + 1
          continue
        }
      }
      out.append(c)
      i++
    }
  }

  private class Mark(val position: Int, val text: String, val isClosing: Boolean, val length: Int, val order: Int)

  /** Чого XEP-0393 не вміє (підкреслення, прихований текст, виділення всередині слова), стає звичайним текстом. */
  fun encode(source: TdApi.FormattedText): String {
    val text: String = source.text
    val marks = ArrayList<Mark>()
    val used = ArrayList<Triple<Int, Int, Char>>()
    val all = source.entities.orEmpty().sortedWith(compareBy({ it.offset }, { -it.length }))
      .filter { it.length > 0 && it.offset >= 0 && it.offset + it.length <= text.length }
    val blocks = all.filter { it.type is TdApi.TextEntityTypePre || it.type is TdApi.TextEntityTypePreCode }
    fun add(start: Int, end: Int, open: String, close: String) {
      marks.add(Mark(start, open, false, end - start, marks.size))
      marks.add(Mark(end, close, true, end - start, marks.size))
    }
    for (e in all) {
      val start = e.offset
      val end = start + e.length
      val type = e.type
      val crossesBlock = blocks.any { it !== e && start < it.offset + it.length && end > it.offset }
      when {
        e in blocks -> add(start, end,
          (if (start > 0 && text[start - 1] != '\n') "\n" else "") + FENCE + (type as? TdApi.TextEntityTypePreCode)?.language.orEmpty() + "\n",
          (if (text[end - 1] == '\n') "" else "\n") + FENCE + if (end < text.length && text[end] != '\n') "\n" else "")
        crossesBlock -> {}
        type is TdApi.TextEntityTypeBlockQuote || type is TdApi.TextEntityTypeExpandableBlockQuote -> {
          for (i in start until end) if (i == start || text[i - 1] == '\n') {
            marks.add(Mark(i, if (i == 0 || text[i - 1] == '\n') "> " else "\n> ", false, Int.MAX_VALUE, marks.size))
          }
          if (end < text.length && text[end] != '\n' && text[end - 1] != '\n') marks.add(Mark(end, "\n", true, Int.MAX_VALUE, marks.size))
        }
        type is TdApi.TextEntityTypeTextUrl -> if (text.substring(start, end) != type.url) add(start, end, "", " (${type.url})")
        else -> {
          val mark = markOf(type) ?: continue
          var from = start
          while (from < end) {
            val line = text.indexOf('\n', from).let { if (it == -1 || it > end) end else it }
            var a = from
            var b = line
            while (a < b && text[a].isWhitespace()) a++
            while (b > a && text[b - 1].isWhitespace()) b--
            val isWhole = a < b && (a == 0 || text[a - 1].isWhitespace()) && (b == text.length || !text[b].isLetterOrDigit())
            val fits = used.none { (x, y, other) -> a < y && b > x && (other == '`' || other == mark || !(x <= a && b <= y)) }
            if (isWhole && fits && text.indexOf(mark, a).let { it == -1 || it >= b }) {
              used.add(Triple(a, b, mark))
              add(a, b, mark.toString(), mark.toString())
            }
            from = line + 1
          }
        }
      }
    }
    // В одній позиції: спершу закриття (внутрішні раніше), потім відкриття (зовнішні раніше)
    marks.sortWith { a, b ->
      when {
        a.position != b.position -> a.position.compareTo(b.position)
        a.isClosing != b.isClosing -> if (a.isClosing) -1 else 1
        a.length != b.length -> if (a.isClosing) a.length.compareTo(b.length) else b.length.compareTo(a.length)
        else -> if (a.isClosing) b.order.compareTo(a.order) else a.order.compareTo(b.order)
      }
    }
    val out = StringBuilder()
    var last = 0
    for (mark in marks) {
      out.append(text, last, mark.position).append(mark.text)
      last = mark.position
    }
    return out.append(text, last, text.length).toString()
  }
}
