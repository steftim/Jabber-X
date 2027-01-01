package jabberx.core

import org.drinkless.tdlib.TdApi
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import javax.xml.parsers.DocumentBuilderFactory
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class LanguagesTest {
  @get:Rule val folder = TemporaryFolder()
  private val path get() = File(folder.root, "langpack").path

  @Before fun open() = Languages.open(path)

  private fun list(local: Boolean) = (Languages.handle(TdApi.GetLocalizationTargetInfo(local)) as TdApi.LocalizationTargetInfo).languagePacks.map { it.id }
  private fun text(id: String, key: String) = (Languages.string(path, id, key) as? TdApi.LanguagePackStringValueOrdinary)?.value
  private fun word(key: String, value: String) = TdApi.LanguagePackString(key, TdApi.LanguagePackStringValueOrdinary(value))
  private fun info(id: String) = TdApi.LanguagePackInfo(id, null, "Test", "Тест", "uk", false, false, false, true, 0, 0, 0, "")

  @Test fun builtInLanguagesAreListed() {
    assertEquals(listOf("en", "uk"), list(false))
    assertEquals(emptyList<String>(), list(true))
    assertEquals("Налаштування", text("uk", "Settings"))
    assertNull(text("en", "Settings"))
    assertNull(text("../uk", "Settings"))
    assertTrue(Languages.handle(TdApi.SynchronizeLanguagePack("uk")) is TdApi.Ok)
    assertTrue(Languages.handle(TdApi.DeleteLanguagePack("uk")) is TdApi.Error)
  }

  @Test fun customLanguageSurvivesRestart() {
    val id = "XukX-android-x-local"
    val many = TdApi.LanguagePackStringValuePluralized("", "%1\$s кіт", "", "%1\$s коти", "%1\$s котів", "%1\$s кота")
    assertTrue(Languages.handle(TdApi.SetCustomLanguagePack(info(id), arrayOf(word("A", "а\n\"б\""), TdApi.LanguagePackString("Cats", many)))) is TdApi.Ok)
    assertTrue(Languages.handle(TdApi.SetCustomLanguagePackString(id, word("B", "в"))) is TdApi.Ok)
    Languages.open(File(folder.root, "other").path)
    assertNull(text2(id))
    Languages.open(path)
    assertEquals(listOf(id), list(true))
    assertEquals("а\n\"б\"", text(id, "A")); assertEquals("в", text(id, "B"))
    assertEquals("%1\$s котів", (Languages.string(path, id, "Cats") as TdApi.LanguagePackStringValuePluralized).manyValue)
    Languages.handle(TdApi.SetCustomLanguagePackString(id, TdApi.LanguagePackString("B", TdApi.LanguagePackStringValueDeleted())))
    assertNull(text(id, "B"))
    assertTrue(Languages.handle(TdApi.DeleteLanguagePack(id)) is TdApi.Ok)
    assertEquals(emptyList<String>(), list(true))
    assertTrue(Languages.handle(TdApi.SetCustomLanguagePack(info("../X"), emptyArray())) is TdApi.Error)
  }
  private fun text2(id: String) = Languages.handle(TdApi.GetLanguagePackInfo(id)) as? TdApi.LanguagePackInfo

  /** Змінений у коді напис без цієї перевірки мовчки втратив би переклад */
  @Test fun coreTextsAreTranslated() {
    val code = File("src/main/kotlin/jabberx/core").walk().filter { it.extension == "kt" }.joinToString("\n") { it.readText() }
    for ((from, to) in CoreTexts.read("uk")) {
      from.split("%s").map { it.removeSuffix(": ") }.filter { it.length > 2 }.forEach { assertTrue("Немає в коді: $it", it in code) }
      assertEquals(from, from.split("%s").size, to.split("%s").size)
    }
    try {
      CoreTexts.use("uk")
      assertEquals("Ви не довіряєте жодному пристрою Боб.", CoreTexts.show("You don’t trust any device of Боб."))
      assertEquals("Не вдалося приєднатися до групи: Псевдонім зайнято", CoreTexts.show("Can’t join the group: The nickname is taken"))
      assertEquals("Щось інше", CoreTexts.show("Щось інше"))
      CoreTexts.use("../uk"); assertEquals("No connection", CoreTexts.show("No connection"))
    } finally { CoreTexts.use("") }
  }

  /** Хибний заповнювач у перекладі ламає рядок на екрані, тож звіряємо з англійськими */
  @Test fun translationKeepsPlaceholders() {
    val source = File("../app/src/main/res/values/strings.xml")
    val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(source).getElementsByTagName("string")
    val english = (0 until nodes.length).associate { nodes.item(it).let { n -> n.attributes.getNamedItem("name").nodeValue to n.textContent } }
    val holder = Regex("%(\\d+\\$)?[sd]|%%")
    fun of(s: String) = holder.findAll(s).map { it.value }.toSet()
    val bad = ArrayList<String>()
    Languages.parse(javaClass.getResourceAsStream("/languages/uk.xml")!!).forEach { (key, v) ->
      when (v) {
        is TdApi.LanguagePackStringValueOrdinary -> if (english[key] == null || of(english[key]!!) != of(v.value)) bad += key
        is TdApi.LanguagePackStringValuePluralized -> {
          val e = english[key + "_other"]
          if (e == null || listOf(v.oneValue, v.fewValue, v.manyValue, v.otherValue).any { it.isEmpty() || !of(e).containsAll(of(it)) }) bad += key
        }
      }
    }
    assertEquals(emptyList<String>(), bad)
  }
}
