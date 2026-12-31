package jabberx.core

import android.util.Xml
import org.drinkless.tdlib.TdApi
import org.json.JSONException
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Мови інтерфейсу. Вбудовані переклади лежать у ресурсах `languages/`, створені людиною — у каталозі поруч
 * із базою. Мова спільна для всіх облікових записів. Рядок, якого немає в перекладі, застосунок бере англійський.
 */
object Languages {
  private class Pack(val info: TdApi.LanguagePackInfo, val strings: LinkedHashMap<String, TdApi.LanguagePackStringValue>)

  private const val BASE = "en"
  private val ID = Regex("[A-Za-z0-9-]{1,64}")
  private val FORMS = listOf("zero", "one", "two", "few", "many", "other")
  private val lock = Any()
  private val packs = HashMap<String, Pack>()
  private var directory: File? = null

  /** @param path шлях, який застосунок дає для мовної бази; поруч із ним створюється каталог */
  fun open(path: String): Unit = synchronized(lock) {
    val next = File("$path.packs")
    if (next == directory) return
    directory = next
    packs.keys.retainAll { it in BUILT_IN }
  }

  private val BUILT_IN = linkedMapOf(
    BASE to arrayOf("English", "English"),
    "uk" to arrayOf("Ukrainian", "Українська"),
  )

  /** Мова системи, якщо для неї є вбудований переклад */
  fun suggested(): String? = java.util.Locale.getDefault().language.takeIf { it != BASE && it in BUILT_IN }

  fun string(path: String, id: String, key: String): TdApi.Object = synchronized(lock) {
    if (path.isNotEmpty()) open(path)
    pack(id)?.strings?.get(key) ?: notFound
  }

  /** @return null, якщо запит не про мови */
  fun handle(q: TdApi.Function<*>): TdApi.Object? = when (q) {
    is TdApi.GetLocalizationTargetInfo -> all(q.onlyLocal)
    is TdApi.GetLanguagePackInfo -> synchronized(lock) { pack(q.languagePackId)?.let(::info) } ?: notFound
    is TdApi.GetLanguagePackStrings -> strings(q.languagePackId, q.keys)
    // Перекладів на сервері немає: усі відомі мови вже на пристрої
    is TdApi.SynchronizeLanguagePack -> if (synchronized(lock) { pack(q.languagePackId) } != null) TdApi.Ok() else notFound
    is TdApi.AddCustomServerLanguagePack -> notFound
    is TdApi.SetCustomLanguagePack -> custom(q.info?.id) {
      val strings = LinkedHashMap<String, TdApi.LanguagePackStringValue>()
      q.strings.forEach { if (it.value != null && it.value !is TdApi.LanguagePackStringValueDeleted) strings[it.key] = it.value }
      Pack(q.info, strings)
    }
    is TdApi.EditCustomLanguagePackInfo -> custom(q.info?.id) { old -> old?.let { Pack(q.info, it.strings) } }
    is TdApi.SetCustomLanguagePackString -> custom(q.languagePackId) { old ->
      old?.also { p ->
        val s = q.newString
        if (s.value == null || s.value is TdApi.LanguagePackStringValueDeleted) p.strings.remove(s.key) else p.strings[s.key] = s.value
      }
    }
    is TdApi.DeleteLanguagePack -> synchronized(lock) {
      if (!isCustom(q.languagePackId) || pack(q.languagePackId) == null) return notFound
      packs.remove(q.languagePackId)
      if (file(q.languagePackId)?.delete() == true) TdApi.Ok() else TdApi.Error(500, "Can't delete the language")
    }
    else -> null
  }

  private val notFound get() = TdApi.Error(404, "Not Found")

  private fun isCustom(id: String?) = id != null && ID.matches(id) && id.startsWith("X")

  private fun file(id: String) = directory?.let { File(it, "$id.json") }

  private fun all(onlyLocal: Boolean): TdApi.Object = synchronized(lock) {
    val custom = directory?.list().orEmpty().filter { it.endsWith(".json") }.sorted().mapNotNull { pack(it.removeSuffix(".json")) }
    val list = if (onlyLocal) custom else custom + BUILT_IN.keys.mapNotNull(::pack)
    TdApi.LocalizationTargetInfo(list.map(::info).toTypedArray())
  }

  private fun strings(id: String, keys: Array<String>?): TdApi.Object = synchronized(lock) {
    val pack = pack(id) ?: return notFound
    val list = if (keys.isNullOrEmpty()) pack.strings.map { TdApi.LanguagePackString(it.key, it.value) }
    else keys.map { TdApi.LanguagePackString(it, pack.strings[it] ?: TdApi.LanguagePackStringValueDeleted()) }
    TdApi.LanguagePackStrings(list.toTypedArray())
  }

  private inline fun custom(id: String?, change: (Pack?) -> Pack?): TdApi.Object = synchronized(lock) {
    if (!isCustom(id)) return TdApi.Error(400, "Invalid language identifier")
    val next = change(pack(id!!)) ?: return notFound
    val target = file(id) ?: return TdApi.Error(500, "No language directory")
    try {
      target.parentFile!!.mkdirs()
      // Обрив запису не має зіпсувати переклад, над яким людина працювала
      val part = File(target.path + ".part")
      part.writeText(write(next))
      if (!part.renameTo(target)) return TdApi.Error(500, "Can't save the language")
    } catch (e: IOException) {
      packs.remove(id)
      return TdApi.Error(500, "Can't save the language: ${e.message}")
    }
    packs[id] = next
    TdApi.Ok()
  }

  private fun pack(id: String): Pack? {
    packs[id]?.let { return it }
    val pack = if (id in BUILT_IN) builtIn(id) else if (isCustom(id)) file(id)?.takeIf(File::isFile)?.let { read(id, it) } else null
    if (pack != null) packs[id] = pack
    return pack
  }

  private fun builtIn(id: String): Pack {
    val (name, native) = BUILT_IN.getValue(id)
    val strings = Languages::class.java.getResourceAsStream("/languages/$id.xml")?.use(::parse) ?: LinkedHashMap()
    return Pack(TdApi.LanguagePackInfo(id, null, name, native, id, true, false, false, false, 0, 0, 0, ""), strings)
  }

  private fun info(p: Pack): TdApi.LanguagePackInfo = p.info.let {
    val n = p.strings.size
    TdApi.LanguagePackInfo(it.id, it.baseLanguagePackId, it.name, it.nativeName, it.pluralCode, it.isOfficial, it.isRtl, it.isBeta,
      isCustom(it.id), n, n, if (isCustom(it.id)) n else 0, "")
  }

  /** Той самий формат, у якому застосунок експортує й імпортує переклади: форми множини мають закінчення _one, _few… */
  internal fun parse(input: InputStream): LinkedHashMap<String, TdApi.LanguagePackStringValue> {
    val result = LinkedHashMap<String, TdApi.LanguagePackStringValue>()
    val parser = Xml.newPullParser().apply { setInput(input, "UTF-8") }
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
      if (parser.eventType != XmlPullParser.START_TAG || parser.name != "string") continue
      val name = parser.getAttributeValue(null, "name")
      val text = unescape(parser.nextText())
      val form = name.substringAfterLast('_', "")
      if (form !in FORMS) {
        result[name] = TdApi.LanguagePackStringValueOrdinary(text)
        continue
      }
      val key = name.dropLast(form.length + 1)
      val value = result[key] as? TdApi.LanguagePackStringValuePluralized
        ?: TdApi.LanguagePackStringValuePluralized("", "", "", "", "", "").also { result[key] = it }
      setForm(value, form, text)
    }
    return result
  }

  private fun setForm(v: TdApi.LanguagePackStringValuePluralized, form: String, text: String) = when (form) {
    "zero" -> v.zeroValue = text
    "one" -> v.oneValue = text
    "two" -> v.twoValue = text
    "few" -> v.fewValue = text
    "many" -> v.manyValue = text
    else -> v.otherValue = text
  }

  private fun unescape(raw: String): String {
    // Лапки в ресурсах Android зберігають пробіли на краях
    val s = if (raw.length > 1 && raw.startsWith('"') && raw.endsWith('"') && !raw.endsWith("\\\"")) raw.substring(1, raw.length - 1) else raw
    if ('\\' !in s) return s
    val b = StringBuilder(s.length)
    var i = 0
    while (i < s.length) {
      val c = s[i++]
      if (c != '\\' || i == s.length) { b.append(c); continue }
      when (val e = s[i++]) {
        'n' -> b.append('\n')
        't' -> b.append('\t')
        else -> b.append(e)
      }
    }
    return b.toString()
  }

  private fun write(p: Pack): String = JSONObject().apply {
    p.info.let {
      put("base", it.baseLanguagePackId ?: "").put("name", it.name ?: "").put("native", it.nativeName ?: "")
      put("plural", it.pluralCode ?: "").put("rtl", it.isRtl)
    }
    put("strings", JSONObject().also { o ->
      p.strings.forEach { (key, v) ->
        when (v) {
          is TdApi.LanguagePackStringValueOrdinary -> o.put(key, v.value)
          is TdApi.LanguagePackStringValuePluralized -> o.put(key, JSONObject()
            .put("zero", v.zeroValue ?: "").put("one", v.oneValue ?: "").put("two", v.twoValue ?: "")
            .put("few", v.fewValue ?: "").put("many", v.manyValue ?: "").put("other", v.otherValue ?: ""))
        }
      }
    })
  }.toString()

  private fun read(id: String, file: File): Pack? = try {
    val o = JSONObject(file.readText())
    val strings = LinkedHashMap<String, TdApi.LanguagePackStringValue>()
    val all = o.getJSONObject("strings")
    for (key in all.keys()) strings[key] = all.get(key).let { v ->
      if (v !is JSONObject) TdApi.LanguagePackStringValueOrdinary(v.toString())
      else TdApi.LanguagePackStringValuePluralized("", "", "", "", "", "").also { p -> FORMS.forEach { setForm(p, it, v.optString(it)) } }
    }
    Pack(TdApi.LanguagePackInfo(id, o.getString("base").ifEmpty { null }, o.getString("name"), o.getString("native"), o.getString("plural"),
      false, o.getBoolean("rtl"), false, true, 0, 0, 0, ""), strings)
  } catch (_: JSONException) {
    null
  } catch (_: IOException) {
    null
  }
}
