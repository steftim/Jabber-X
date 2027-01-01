package jabberx.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Місце, яке сервер виділив для файлу (XEP-0363). */
class Slot(val putUrl: String, val getUrl: String, val headers: Map<String, String>)

/** Передавання файлів. Методи блокують; [progress] отримує «передано» і «усього» та може перервати передавання винятком. */
interface Web {
  fun put(slot: Slot, file: File, mime: String, progress: (Long, Long) -> Unit)
  /** Продовжує [file], якщо він уже частково завантажений і сервер це дозволяє. */
  fun get(url: String, file: File, progress: (Long, Long) -> Unit)

  /** Розмір файлу або 0, якщо сервер його не повідомляє. */
  fun size(url: String): Long

  fun interface Factory {
    fun create(certificate: String, pinnedHosts: Set<String>): Web
  }
}

/** Сервер відповів відмовою: повторювати той самий запит немає сенсу. */
class HttpException(val code: Int) : IOException("HTTP $code")

class HttpsWeb(certificate: String, pinnedHosts: Set<String> = emptySet()) : Web, Releases.Source {
  private val trust = Trust(certificate, pinnedHosts)

  private inline fun <T> open(address: String, block: (HttpsURLConnection) -> T): T {
    val url = URL(address)
    val c = url.openConnection() as? HttpsURLConnection ?: throw IOException("Only https is supported")
    try {
      c.instanceFollowRedirects = false
      c.sslSocketFactory = trust.socketFactory(url.host)
      c.hostnameVerifier = trust.hostnameVerifier
      c.connectTimeout = 20_000
      c.readTimeout = 60_000
      c.setRequestProperty("User-Agent", "jabberX")
      // Стиснена відповідь ховає справжній розмір
      c.setRequestProperty("Accept-Encoding", "identity")
      return block(c)
    } finally {
      c.disconnect()
    }
  }

  private fun copy(from: InputStream, to: OutputStream, start: Long, total: Long, progress: (Long, Long) -> Unit, limit: Long = Long.MAX_VALUE): Long {
    val buffer = ByteArray(64 * 1024)
    var done = start
    while (true) {
      progress(done, total)
      val n = from.read(buffer)
      if (n < 0) return done
      if (done + n > limit) throw IOException("The file is too large")
      progress(done, total) // скасоване завантаження не повинне дописувати у файл, який уже продовжує нове
      to.write(buffer, 0, n)
      done += n
    }
  }

  // getContentLengthLong() з'явився лише в Android 7, а getContentLength() не вміщує файлів понад 2 ГБ
  private fun lengthOf(c: HttpsURLConnection) = c.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L

  override fun size(url: String): Long = open(url) { c ->
    c.requestMethod = "HEAD"
    if (c.responseCode in 200..299) maxOf(0L, lengthOf(c)) else 0L
  }

  override fun text(url: String, limit: Int): String = open(url) { c ->
    if (c.responseCode !in 200..299) throw HttpException(c.responseCode)
    val out = ByteArrayOutputStream()
    c.inputStream.use { copy(it, out, 0, 0, { _, _ -> }, limit.toLong()) }
    out.toString("UTF-8")
  }

  override fun redirect(url: String): String? = open(url) { c ->
    c.requestMethod = "HEAD"
    if (c.responseCode !in 300..399) return@open null
    URL(URL(url), c.getHeaderField("Location") ?: throw HttpException(c.responseCode)).toString()
  }

  override fun put(slot: Slot, file: File, mime: String, progress: (Long, Long) -> Unit) = open(slot.putUrl) { c ->
    c.requestMethod = "PUT"
    c.doOutput = true
    c.setFixedLengthStreamingMode(file.length())
    c.setRequestProperty("Content-Type", mime)
    slot.headers.forEach(c::setRequestProperty)
    file.inputStream().use { input -> c.outputStream.use { copy(input, it, 0, file.length(), progress) } }
    if (c.responseCode !in 200..299) throw HttpException(c.responseCode)
  }

  override fun get(url: String, file: File, progress: (Long, Long) -> Unit) = open(url) { c ->
    val have = file.length()
    if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
    val code = c.responseCode
    if (have > 0 && code == 416) {
      file.delete()
      throw IOException("The partial file is out of date")
    }
    if (code !in 200..299) throw HttpException(code)
    val start = if (code == 206) have else 0L
    val length = lengthOf(c)
    val total = if (length >= 0) start + length else 0L
    val done = c.inputStream.use { input -> FileOutputStream(file, start > 0).use { copy(input, it, start, total, progress, MAX_DOWNLOAD) } }
    if (total > 0 && done != total) throw IOException("Connection closed at $done of $total")
  }

  private companion object {
    const val MAX_DOWNLOAD = 512L * 1024 * 1024
  }
}
