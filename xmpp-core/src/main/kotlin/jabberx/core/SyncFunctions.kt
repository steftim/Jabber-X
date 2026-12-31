package jabberx.core

import android.util.Log
import android.webkit.MimeTypeMap
import org.drinkless.tdlib.TdApi
import org.json.JSONException
import java.util.concurrent.ConcurrentHashMap

/** Запити, які не залежать від облікового запису й можуть виконуватися в будь-якому потоці. */
object SyncFunctions {
  @Volatile private var verbosity = 1
  private val tagVerbosity = ConcurrentHashMap<String, Int>()
  @Volatile private var logStream: TdApi.LogStream = TdApi.LogStreamEmpty()

  @JvmStatic
  fun execute(query: TdApi.Function<*>): TdApi.Object =
    executeOrNull(query) ?: TdApi.Error(400, "Can't execute synchronously: ${query.javaClass.simpleName}")

  /** @return null, якщо запит не належить до синхронних */
  fun executeOrNull(query: TdApi.Function<*>): TdApi.Object? = when (query) {
    is TdApi.AddLogMessage -> {
      if (query.verbosityLevel <= verbosity) Log.println(if (query.verbosityLevel <= 1) Log.ERROR else Log.INFO, TAG, query.text)
      TdApi.Ok()
    }
    is TdApi.SetLogVerbosityLevel -> TdApi.Ok().also { verbosity = query.newVerbosityLevel }
    is TdApi.GetLogVerbosityLevel -> TdApi.LogVerbosityLevel(verbosity)
    is TdApi.SetLogTagVerbosityLevel -> TdApi.Ok().also { tagVerbosity[query.tag] = query.newVerbosityLevel }
    is TdApi.GetLogTagVerbosityLevel -> TdApi.LogVerbosityLevel(tagVerbosity[query.tag] ?: verbosity)
    is TdApi.GetLogTags -> TdApi.LogTags(emptyArray())
    is TdApi.SetLogStream -> TdApi.Ok().also { logStream = query.logStream }
    is TdApi.GetLogStream -> logStream

    is TdApi.GetTextEntities -> TdApi.TextEntities(Markup.findEntities(query.text))
    is TdApi.ParseMarkdown -> Markup.parseMarkdown(query.text)
    is TdApi.GetMarkdownText -> Markup.toMarkdown(query.text)
    is TdApi.ParseTextEntities ->
      if (query.parseMode is TdApi.TextParseModeMarkdown) Markup.parseMarkdown(TdApi.FormattedText(query.text, emptyArray()))
      else TdApi.Error(400, "HTML is not supported")

    is TdApi.GetJsonValue -> try {
      Json.parse(query.json)
    } catch (e: JSONException) {
      TdApi.Error(400, "Can't parse JSON: ${e.message}")
    }
    is TdApi.GetJsonString -> TdApi.Text(Json.stringify(query.jsonValue))

    is TdApi.GetFileMimeType -> TdApi.Text(mimeType(query.fileName))
    is TdApi.GetFileExtension -> TdApi.Text(extension(query.mimeType))
    is TdApi.CleanFileName -> TdApi.Text(cleanFileName(query.fileName))
    is TdApi.GetChatFolderDefaultIconName -> TdApi.ChatFolderIcon(Folders.defaultIcon(query.folder))
    is TdApi.GetCountryFlagEmoji -> TdApi.Text(countryFlag(query.countryCode))

    is TdApi.GetOption -> when (query.name) {
      "version" -> TdApi.OptionValueString(Session.VERSION)
      "commit_hash" -> TdApi.OptionValueString(Session.COMMIT)
      else -> null
    }
    // Мовні пакети Telegram не використовуються: рядки беруться з ресурсів застосунку
    is TdApi.GetLanguagePackString -> TdApi.Error(404, "Not Found")
    is TdApi.GetPushReceiverId -> TdApi.Error(404, "Push is not used")
    else -> null
  }

  private val MIME = mapOf(
    "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "webp" to "image/webp", "gif" to "image/gif",
    "mp4" to "video/mp4", "webm" to "video/webm", "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "ogg" to "audio/ogg",
    "oga" to "audio/ogg", "opus" to "audio/ogg", "txt" to "text/plain", "pdf" to "application/pdf", "zip" to "application/zip",
    "apk" to "application/vnd.android.package-archive", "json" to "application/json"
  )

  fun mimeType(fileName: String): String {
    val extension = fileName.substringAfterLast('.', "").lowercase()
    return MIME[extension] ?: MimeTypeMap.getSingleton()?.getMimeTypeFromExtension(extension) ?: ""
  }

  private fun extension(mimeType: String): String {
    val type = mimeType.substringBefore(';').trim().lowercase()
    return MIME.entries.firstOrNull { it.value == type }?.key
      ?: MimeTypeMap.getSingleton()?.getExtensionFromMimeType(type) ?: ""
  }

  fun cleanFileName(name: String): String =
    name.replace(Regex("[\\p{Cntrl}/\\\\:*?\"<>|]+"), " ").replace(Regex("\\s+"), " ").trim(' ', '.').take(120)

  private fun countryFlag(code: String): String {
    val upper = code.uppercase()
    if (upper.length != 2 || upper.any { it !in 'A'..'Z' }) return ""
    return upper.map { String(Character.toChars(0x1F1E6 + (it - 'A'))) }.joinToString("")
  }
}
