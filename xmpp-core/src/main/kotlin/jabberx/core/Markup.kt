package jabberx.core

import org.drinkless.tdlib.TdApi

/** Markdown у стилі Telegram і пошук посилань у тексті. Зсуви рахуються в UTF-16, як і в TdApi. */
internal object Markup {
  private class Span(var start: Int, var end: Int, val type: TdApi.TextEntityType)

  private class Draft(text: String, entities: Array<TdApi.TextEntity>?) {
    val text = StringBuilder(text)
    val spans = entities.orEmpty().mapTo(ArrayList()) { Span(it.offset, it.offset + it.length, it.type) }

    fun delete(from: Int, length: Int) {
      text.delete(from, from + length)
      for (span in spans) {
        span.start = shift(span.start, from, length)
        span.end = shift(span.end, from, length)
      }
    }

    private fun shift(position: Int, from: Int, length: Int) =
      if (position <= from) position else maxOf(from, position - length)

    fun isCode(position: Int) = spans.any { isCode(it.type) && position >= it.start && position < it.end }

    /** Сутності можуть вкладатися, але не перетинатися частково. */
    fun canAdd(start: Int, end: Int) = spans.none {
      (it.start < start && it.end > start && it.end < end) || (it.start in (start + 1) until end && it.end > end)
    }

    fun build() = TdApi.FormattedText(
      text.toString(),
      spans.filter { it.end > it.start }
        .sortedWith(compareBy({ it.start }, { -it.end }))
        .map { TdApi.TextEntity(it.start, it.end - it.start, it.type) }
        .toTypedArray()
    )
  }

  private fun isCode(type: TdApi.TextEntityType) =
    type is TdApi.TextEntityTypeCode || type is TdApi.TextEntityTypePre || type is TdApi.TextEntityTypePreCode

  private val PRE = Regex("```(?:([\\w+#.-]+)\\n)?([\\s\\S]+?)```")
  private val CODE = Regex("`([^`\\n]+)`")
  private val LINK = Regex("\\[([^\\[\\]]+)]\\(([^()\\s]+)\\)")

  fun parseMarkdown(source: TdApi.FormattedText): TdApi.FormattedText {
    val draft = Draft(source.text, source.entities)
    replace(draft, PRE, 2) { match ->
      val language = match.groups[1]?.value
      if (language.isNullOrEmpty()) TdApi.TextEntityTypePre() else TdApi.TextEntityTypePreCode(language)
    }
    replace(draft, CODE, 1) { TdApi.TextEntityTypeCode() }
    replace(draft, LINK, 1) { match ->
      normalizeUrl(match.groupValues[2])?.let { TdApi.TextEntityTypeTextUrl(it) }
    }
    pairs(draft, "**") { TdApi.TextEntityTypeBold() }
    pairs(draft, "__") { TdApi.TextEntityTypeItalic() }
    pairs(draft, "~~") { TdApi.TextEntityTypeStrikethrough() }
    pairs(draft, "||") { TdApi.TextEntityTypeSpoiler() }
    return draft.build()
  }

  private fun replace(draft: Draft, regex: Regex, group: Int, type: (MatchResult) -> TdApi.TextEntityType?) {
    var from = 0
    while (from <= draft.text.length) {
      val match = regex.find(draft.text, from) ?: return
      val content = match.groups[group]!!.range
      val end = match.range.last + 1
      val entity = if (draft.isCode(match.range.first) || !draft.canAdd(match.range.first, end)) null else type(match)
      if (entity == null) {
        from = match.range.first + 1
        continue
      }
      draft.delete(content.last + 1, end - content.last - 1)
      draft.delete(match.range.first, content.first - match.range.first)
      val length = content.last - content.first + 1
      draft.spans.add(Span(match.range.first, match.range.first + length, entity))
      from = match.range.first + length
    }
  }

  private fun pairs(draft: Draft, marker: String, type: () -> TdApi.TextEntityType) {
    var from = 0
    while (true) {
      val start = find(draft, marker, from)
      if (start < 0) return
      val end = find(draft, marker, start + marker.length + 1)
      if (end < 0) return
      if (draft.text.substring(start + marker.length, end).isBlank() || !draft.canAdd(start, end + marker.length)) {
        from = start + marker.length
        continue
      }
      draft.delete(end, marker.length)
      draft.delete(start, marker.length)
      draft.spans.add(Span(start, end - marker.length, type()))
      from = end - marker.length
    }
  }

  private fun find(draft: Draft, marker: String, from: Int): Int {
    var index = draft.text.indexOf(marker, from)
    while (index >= 0 && draft.isCode(index)) index = draft.text.indexOf(marker, index + 1)
    return index
  }

  fun toMarkdown(source: TdApi.FormattedText): TdApi.FormattedText {
    class Mark(val position: Int, val text: String, val isClosing: Boolean, val length: Int, val order: Int)

    val marks = ArrayList<Mark>()
    val other = ArrayList<TdApi.TextEntity>()
    source.entities.orEmpty().forEachIndexed { order, entity ->
      val type = entity.type
      val (open, close) = when (type) {
        is TdApi.TextEntityTypeBold -> "**" to "**"
        is TdApi.TextEntityTypeItalic -> "__" to "__"
        is TdApi.TextEntityTypeStrikethrough -> "~~" to "~~"
        is TdApi.TextEntityTypeSpoiler -> "||" to "||"
        is TdApi.TextEntityTypeCode -> "`" to "`"
        is TdApi.TextEntityTypePre -> "```" to "```"
        is TdApi.TextEntityTypePreCode -> "```${type.language}\n" to "```"
        is TdApi.TextEntityTypeTextUrl -> "[" to "](${type.url})"
        else -> {
          other.add(entity)
          return@forEachIndexed
        }
      }
      marks.add(Mark(entity.offset, open, false, entity.length, order))
      marks.add(Mark(entity.offset + entity.length, close, true, entity.length, order))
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
      out.append(source.text, last, mark.position).append(mark.text)
      last = mark.position
    }
    out.append(source.text, last, source.text.length)
    fun move(position: Int, isEnd: Boolean) =
      position + marks.filter { it.position < position || (it.position == position && !isEnd) }.sumOf { it.text.length }
    return TdApi.FormattedText(out.toString(), other.map {
      val start = move(it.offset, false)
      TdApi.TextEntity(start, move(it.offset + it.length, true) - start, it.type)
    }.toTypedArray())
  }

  private const val HOST = "(?:[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]*[\\p{L}\\p{N}])?\\.)+"
  private const val TLD = "(?:com|org|net|info|biz|dev|app|io|me|im|co|ua|укр|eu|uk|us|de|pl|fr|es|it|cz|ch|at|nl|be|se|no|fi|lt|lv|ee|ca|au|jp|in|br|tv|gg|xyz|online|site|cloud|tech|edu|gov)"
  private val URL = Regex(
    "(?<![\\p{L}\\p{N}@._/-])(?:(?:https?|ftp|xmpp|geo)(?:://|:(?=[^\\s/]))[^\\s<>\"«»]+|$HOST$TLD(?![\\p{L}\\p{N}@-])(?::\\d{1,5})?(?:[/?#][^\\s<>\"«»]*)?)",
    RegexOption.IGNORE_CASE
  )
  private val EMAIL = Regex("(?<![\\p{L}\\p{N}._%+-])[\\p{L}\\p{N}._%+-]+@$HOST\\p{L}{2,}(?![\\p{L}\\p{N}-])")
  private val HASHTAG = Regex("(?<![\\p{L}\\p{N}_#&/])#(?=[\\p{N}_]*\\p{L})[\\p{L}\\p{N}_]{1,256}")

  fun findEntities(text: String): Array<TdApi.TextEntity> {
    val result = ArrayList<TdApi.TextEntity>()
    fun add(start: Int, end: Int, type: TdApi.TextEntityType) {
      if (end > start && result.none { start < it.offset + it.length && end > it.offset }) {
        result.add(TdApi.TextEntity(start, end - start, type))
      }
    }
    for (match in URL.findAll(text)) add(match.range.first, trimUrl(text, match.range.first, match.range.last + 1), TdApi.TextEntityTypeUrl())
    for (match in EMAIL.findAll(text)) add(match.range.first, match.range.last + 1, TdApi.TextEntityTypeEmailAddress())
    for (match in HASHTAG.findAll(text)) add(match.range.first, match.range.last + 1, TdApi.TextEntityTypeHashtag())
    result.sortBy { it.offset }
    return result.toTypedArray()
  }

  /** Розділові знаки та непарна дужка наприкінці речення не належать посиланню. */
  private fun trimUrl(text: String, start: Int, end: Int): Int {
    var last = end
    while (last > start) {
      val c = text[last - 1]
      val extraBracket = c == ')' && text.substring(start, last).let { url -> url.count { it == ')' } > url.count { it == '(' } }
      if (c in ".,;:!?'…" || extraBracket) last-- else break
    }
    return last
  }

  private fun normalizeUrl(url: String): String? = when {
    Regex("^[a-zA-Z][a-zA-Z0-9+.-]*:.+").matches(url) -> url
    url.contains('.') -> "https://$url"
    else -> null
  }
}
