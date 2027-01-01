package jabberx.core

import org.json.JSONArray
import org.json.JSONException
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Випуск застосунку на GitHub. [page]: сторінка з описом змін. */
class Release(val version: String, val page: String, val url: String, val size: Long, val sha256: String)

/**
 * Оновлення з релізів GitHub, без магазинів і сервісів Google. Методи блокують і кидають [IOException].
 * Підпис APK перевіряє сама система: з іншим ключем вона оновлення не встановить.
 * [suffix]: закінчення назви файлу для цієї збірки, наприклад «-arm64-v8a.apk».
 */
class Releases(private val address: String, private val suffix: String, private val directory: File, private val web: Source) {
  constructor(address: String, suffix: String, directory: File) : this(address, suffix, directory, HttpsWeb(""))

  interface Source {
    fun text(url: String, limit: Int): String
    /** Куди перенаправляє адреса, або null, якщо файл саме тут. */
    fun redirect(url: String): String?
    fun get(url: String, file: File, progress: (Long, Long) -> Unit)
  }

  fun interface Progress { fun onProgress(done: Long, total: Long) }

  /** Найновіший випуск, новіший за [current], або null. */
  @Throws(IOException::class)
  fun newer(current: String): Release? = try {
    newest(web.text("$address?per_page=20", LIST_MAX), suffix)
  } catch (_: JSONException) {
    throw IOException("The list of releases can’t be read")
  }?.takeIf { compare(it.version, current) > 0 }

  fun file(r: Release) = File(directory, "JabberX-${r.version}.apk")
  private fun part(r: Release) = File(directory, "JabberX-${r.version}.part")

  fun isReady(r: Release) = file(r).let { it.length() == r.size && digest(it) == r.sha256 }
  fun downloaded(r: Release) = part(r).length()
  /** Завантажене минулого разу: про нього варто нагадати, не чекаючи на чергову перевірку. */
  fun hasFiles() = !directory.list().isNullOrEmpty()

  /** Прибирає все, крім файлів випуску [r]. */
  fun clean(r: Release?) { directory.listFiles()?.forEach { if (r == null || it != file(r) && it != part(r)) it.delete() } }

  /** Продовжує перерване завантаження. */
  @Throws(IOException::class)
  fun download(r: Release, progress: Progress) {
    if (isReady(r)) return
    directory.mkdirs()
    val part = part(r)
    var attempt = 0
    while (part.length() != r.size) {
      try {
        web.get(resolve(r.url), part) { done, _ ->
          if (done > r.size) throw TooLarge()
          progress.onProgress(done, r.size)
        }
        if (part.length() != r.size) { part.delete(); throw IOException("The size of the update is wrong") }
      } catch (e: TooLarge) {
        part.delete()
        throw e
      } catch (e: IOException) {
        if (++attempt >= ATTEMPTS) throw e
        Thread.sleep(PAUSE * attempt)
      }
    }
    if (digest(part) != r.sha256) { part.delete(); throw IOException("The update is damaged") }
    if (!part.renameTo(file(r))) throw IOException("The file can’t be saved")
  }

  private class TooLarge : IOException("The update is larger than promised")

  private fun resolve(url: String): String {
    var at = url
    repeat(REDIRECTS) { at = web.redirect(at) ?: return at }
    throw IOException("Too many redirects")
  }

  companion object {
    private const val LIST_MAX = 2 shl 20
    private const val REDIRECTS = 5
    private const val ATTEMPTS = 4
    private const val PAUSE = 2000L
    private val TAG = Regex("v(\\d{1,4})\\.(\\d{1,4})\\.(\\d{1,4})")
    private val PAGE = Regex("https://github\\.com/([\\w.-]+/[\\w.-]+)/releases")
    private val SHA = Regex("sha256:[0-9a-f]{64}")

    /** Адреса списку випусків за сторінкою, звідки завантажують застосунок; null, якщо вона не на GitHub. */
    @JvmStatic fun addressOf(page: String): String? = PAGE.matchEntire(page)?.let { "https://api.github.com/repos/${it.groupValues[1]}/releases" }

    private fun parts(version: String) = TAG.matchEntire("v$version")?.groupValues?.drop(1)?.map(String::toInt)

    internal fun compare(a: String, b: String): Int {
      val x = parts(a) ?: return 0
      val y = parts(b) ?: return 0
      return x.indices.map { x[it].compareTo(y[it]) }.firstOrNull { it != 0 } ?: 0
    }

    internal fun newest(json: String, suffix: String): Release? {
      val all = JSONArray(json)
      return (0 until all.length()).map(all::getJSONObject).mapNotNull { r ->
        val tag = r.optString("tag_name")
        if (r.optBoolean("draft") || !TAG.matches(tag)) return@mapNotNull null
        val files = r.getJSONArray("assets")
        // «arm64» і «lollipop» різняться лише закінченням, тож назва порівнюється повністю
        val name = "JabberX-${tag.drop(1)}$suffix"
        val f = (0 until files.length()).map(files::getJSONObject).firstOrNull { it.optString("name") == name && it.optString("state", "uploaded") == "uploaded" }
        val sha = f?.optString("digest").orEmpty()
        if (f == null || !SHA.matches(sha) || f.getLong("size") <= 0) return@mapNotNull null
        Release(tag.drop(1), r.getString("html_url"), f.getString("browser_download_url"), f.getLong("size"), sha.removePrefix("sha256:"))
      }.maxWithOrNull { a, b -> compare(a.version, b.version) }
    }

    private fun digest(file: File): String {
      if (!file.isFile) return ""
      val sha = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) { val n = input.read(buffer); if (n < 0) break; sha.update(buffer, 0, n) }
      }
      return sha.digest().joinToString("") { "%02x".format(it) }
    }
  }
}
