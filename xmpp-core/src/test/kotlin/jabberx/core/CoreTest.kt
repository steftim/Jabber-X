package jabberx.core

import org.drinkless.tdlib.Client
import org.drinkless.tdlib.TdApi
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class CoreTest {
  private fun md(text: String) = Client.execute(TdApi.ParseMarkdown(TdApi.FormattedText(text, emptyArray())))
  private fun show(t: TdApi.FormattedText) =
    t.text + t.entities.joinToString("") { " <${it.type.javaClass.simpleName.removePrefix("TextEntityType")}:${t.text.substring(it.offset, it.offset + it.length)}>" }

  @Test fun markdownBasics() {
    assertEquals("привіт світ <Bold:світ>", show(md("привіт **світ**")))
    assertEquals("a b c d <Italic:a> <Strikethrough:b> <Spoiler:c> <Code:d>", show(md("__a__ ~~b~~ ||c|| `d`")))
    assertEquals("x y <TextUrl:x>", show(md("[x](example.com) y")))
    assertEquals("val a = 1 <PreCode:val a = 1>", show(md("```kotlin\nval a = 1```")))
  }

  @Test fun markdownEdgeCases() {
    assertEquals("a b c <Bold:a b c> <Italic:b>", show(md("**a __b__ c**")))
    assertEquals("**x** <Code:**x**>", show(md("`**x**`")))
    assertEquals("** не закрито", show(md("** не закрито")))
    assertEquals("****", show(md("****")))
    // Часткове перетинання не створює пошкоджених сутностей
    for (e in md("**a __b** c__").entities) assertTrue(e.length > 0)
  }

  @Test fun markdownKeepsExistingEntities() {
    val source = TdApi.FormattedText("**a** tail", arrayOf(TdApi.TextEntity(6, 4, TdApi.TextEntityTypeUnderline())))
    assertEquals("a tail <Bold:a> <Underline:tail>", show(Client.execute(TdApi.ParseMarkdown(source))))
  }

  @Test fun markdownRoundTrip() {
    for (text in listOf("**a** b", "**a __b__ c**", "`код` та [x](https://e.com/)", "```kotlin\nval a```", "😀 **жирний** 😀")) {
      assertEquals(text, Client.execute(TdApi.GetMarkdownText(md(text))).text)
    }
  }

  private fun found(text: String) =
    Client.execute(TdApi.GetTextEntities(text)).entities.map { it.type.javaClass.simpleName.removePrefix("TextEntityType") + ":" + text.substring(it.offset, it.offset + it.length) }

  @Test fun entities() {
    assertEquals(listOf("Url:https://xmpp.org/a_(b)"), found("див. (https://xmpp.org/a_(b))."))
    assertEquals(listOf("Url:example.org"), found("сервер example.org, ок"))
    assertEquals(listOf("EmailAddress:alice@jabberx.test", "Hashtag:#новини"), found("alice@jabberx.test #новини #123"))
    assertEquals(listOf("Url:xmpp:room@conference.a.org?join"), found("xmpp:room@conference.a.org?join"))
    assertEquals(emptyList<String>(), found("файл main.kt версія 1.2.3 о 10:30"))
  }

  @Test fun json() {
    val text = "{\"a\":[1,2.5,true,null,\"\\\"й\"],\"b\":{}}"
    assertEquals(text, Client.execute(TdApi.GetJsonString(Client.execute(TdApi.GetJsonValue(text)))).text)
    assertThrows(Client.ExecutionException::class.java) { Client.execute(TdApi.GetJsonValue("{")) }
  }

  @Test fun misc() {
    assertEquals("🇺🇦", Client.execute(TdApi.GetCountryFlagEmoji("ua")).text)
    assertEquals("image/jpeg", Client.execute(TdApi.GetFileMimeType("a.b.JPG")).text)
    assertEquals("jpg", Client.execute(TdApi.GetFileExtension("image/jpeg")).text)
    val shown = TdApi.CheckAuthenticationPassword("hunter2").toString()
    assertFalse(shown, shown.contains("hunter2"))
  }

  @Test fun lifecycle() {
    val updates = LinkedBlockingQueue<TdApi.Object>()
    val client = Client.create({ updates.add(it) }, null, null)
    fun nextState(): TdApi.AuthorizationState {
      while (true) {
        val u = updates.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("немає оновлення")
        if (u is TdApi.UpdateAuthorizationState) return u.authorizationState
      }
    }
    fun ask(q: TdApi.Function<*>): TdApi.Object {
      val r = LinkedBlockingQueue<TdApi.Object>()
      client.send(q) { r.add(it) }
      return r.poll(5, TimeUnit.SECONDS) ?: throw AssertionError("немає відповіді на $q")
    }
    val dir = File(System.getProperty("java.io.tmpdir"), "jabberx-test-${System.nanoTime()}")
    try {
      assertTrue(nextState() is TdApi.AuthorizationStateWaitTdlibParameters)
      val p = TdApi.SetTdlibParameters().apply { databaseDirectory = dir.path }
      assertTrue(ask(p) is TdApi.Ok)
      assertTrue(nextState() is TdApi.AuthorizationStateWaitPhoneNumber)
      assertEquals(400, (ask(p) as TdApi.Error).code)
      assertEquals(501, (ask(TdApi.GetMe()) as TdApi.Error).code)
      ask(TdApi.SetOption("x", TdApi.OptionValueInteger(5)))
      assertEquals(5L, (ask(TdApi.GetOption("x")) as TdApi.OptionValueInteger).value)
      val started = System.nanoTime()
      ask(TdApi.SetAlarm(0.3))
      assertTrue(System.nanoTime() - started >= 290_000_000L)
      assertTrue(ask(TdApi.Close()) is TdApi.Ok)
      assertTrue(nextState() is TdApi.AuthorizationStateClosing)
      assertTrue(nextState() is TdApi.AuthorizationStateClosed)
      assertEquals(500, (ask(TdApi.GetMe()) as TdApi.Error).code)
    } finally {
      dir.deleteRecursively()
    }
  }
}
