package jabberx.core

import org.drinkless.tdlib.TdApi
import org.junit.Assert.*
import org.junit.Test

class StylingTest {
  private fun show(t: TdApi.FormattedText) = t.text + t.entities.joinToString("") { "|${it.type.javaClass.simpleName.removePrefix("TextEntityType")}:${t.text.substring(it.offset, it.offset + it.length)}" }
  private fun decode(body: String) = show(Styling.decode(body))
  private fun entity(text: String, part: String, type: TdApi.TextEntityType) = TdApi.TextEntity(text.indexOf(part), part.length, type)
  private fun encode(text: String, vararg e: Pair<String, TdApi.TextEntityType>) =
    Styling.encode(TdApi.FormattedText(text, e.map { entity(text, it.first, it.second) }.toTypedArray()))

  @Test fun spans() {
    assertEquals("a жирний b|Bold:жирний", decode("a *жирний* b"))
    assertEquals("ab c|Bold:ab c|Italic:c", decode("*ab _c_*"))
    assertEquals("x, y|Strikethrough:x|Code:y", decode("~x~, `y`"))
    assertEquals("*a*|Code:*a*", decode("`*a*`"))
  }

  @Test fun ordinaryTextIsUntouched() {
    for (t in listOf("2*3*4", "_назва_змінної", "* a * b", "**", "*a", "a_b_c", "``", "*", "")) assertEquals(t, decode(t))
  }

  @Test fun blocks() {
    assertEquals("a\nfun *x*\nb|PreCode:fun *x*", decode("a\n```kotlin\nfun *x*\n```\nb"))
    assertEquals("одне\nдва\nвідповідь|BlockQuote:одне\nдва", decode("> одне\n>два\nвідповідь"))
    assertEquals("```", decode("```"))
  }

  @Test fun linksInsideStyles() {
    assertEquals("дивись example.org|Bold:дивись example.org|Url:example.org", decode("*дивись example.org*"))
    assertEquals("example.org|Code:example.org", decode("`example.org`"))
  }

  @Test fun plainKeepsMarks() = assertEquals("*a*", show(Styling.decode("*a*", true)))

  @Test fun encoding() {
    assertEquals("a *b c* d", encode("a b c d", "b c " to TdApi.TextEntityTypeBold()))
    assertEquals("*_a_ b*", encode("a b", "a b" to TdApi.TextEntityTypeBold(), "a" to TdApi.TextEntityTypeItalic()))
    assertEquals("*a*\n*b*", encode("a\nb", "a\nb" to TdApi.TextEntityTypeBold()))
    assertEquals("сайт (https://x.org) є", encode("сайт є", "сайт" to TdApi.TextEntityTypeTextUrl("https://x.org")))
    assertEquals("a\n```\nx\n```\nb", encode("a\nx\nb", "x" to TdApi.TextEntityTypePre()))
    assertEquals("> a\n> b\nc", encode("a\nb\nc", "a\nb" to TdApi.TextEntityTypeBlockQuote()))
    // Усередині слова розмітку не впізнали б, і людина побачила б зайві знаки
    assertEquals("слово", encode("слово", "лов" to TdApi.TextEntityTypeBold()))
  }

  @Test fun roundTrip() {
    for (t in listOf("*a* _b_ ~c~ `d`", "> *a*\nb", "```\nx\n```", "*a _b_*\n> c")) assertEquals(t, Styling.encode(Styling.decode(t)))
  }

  @Test(timeout = 5000) fun hostileTextIsFast() { decode(" *a".repeat(30000)); decode("*_~".repeat(30000)); decode(" *a _b ~c".repeat(8000)) }
}
