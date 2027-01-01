package jabberx.core

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.net.URLDecoder

/** Файл у станзі: посилання (XEP-0066) і, якщо відомо, опис (XEP-0447, XEP-0446). */
class Attachment(
  val url: String, val name: String, val mime: String, val size: Long = 0,
  val width: Int = 0, val height: Int = 0, val millis: Long = 0,
)

/** Чим є вкладення повідомлення. Сам файл описано в [FileRow]. */
data class Media(
  val kind: Kind, val file: Int, val width: Int = 0, val height: Int = 0, val seconds: Int = 0,
  val waveform: String = "", val title: String = "", val performer: String = "", val thumbnail: Int = 0,
) {
  enum class Kind { PHOTO, VIDEO, ANIMATION, VOICE, AUDIO, FILE }

  fun toJson() = JSONObject().apply {
    put("kind", kind.name); put("file", file); put("w", width); put("h", height); put("s", seconds)
    put("wave", waveform); put("title", title); put("performer", performer); put("thumb", thumbnail)
  }.toString()

  val waveformBytes: ByteArray get() = if (waveform.isEmpty()) ByteArray(0) else Base64.decode(waveform, Base64.NO_WRAP)

  companion object {
    fun fromJson(text: String): Media? = if (text.isEmpty()) null else JSONObject(text).run {
      Media(Kind.valueOf(getString("kind")), getInt("file"), getInt("w"), getInt("h"), getInt("s"),
        getString("wave"), getString("title"), getString("performer"), getInt("thumb"))
    }

    // Записувач Conversations і monocles пише m4a, а назву дає за вмістом, номером чи часом. Музика зветься інакше
    private val RECORDED = setOf("audio/mp4", "audio/x-m4a", "audio/aac", "audio/amr", "audio/3gpp", "audio/webm")
    private val GENERATED = Regex("[0-9a-f]{8}-[0-9a-f-]{27}|[0-9a-f]{32,}|(zb2rh|qm|bafk)[0-9a-z]{40,}|[0-9_-]{8,}([_-][0-9a-z]{1,4})?")

    /** У XMPP немає ознаки «голосове», тож її дають формат запису або назва, яку ставлять інші клієнти. */
    fun kindOf(mime: String, name: String): Kind {
      val lower = name.lowercase()
      return when {
        mime == "image/gif" -> Kind.ANIMATION
        mime == "image/jpeg" || mime == "image/png" || mime == "image/webp" || mime == "image/heic" || mime == "image/avif" -> Kind.PHOTO
        mime.startsWith("video/") -> Kind.VIDEO
        mime.startsWith("audio/") -> when {
          mime == "audio/ogg" || mime == "audio/opus" || lower.startsWith("voice") || lower.startsWith("recording") -> Kind.VOICE
          mime in RECORDED && GENERATED.matches(lower.substringBeforeLast('.')) -> Kind.VOICE
          else -> Kind.AUDIO
        }
        else -> Kind.FILE
      }
    }

    fun nameOf(url: String): String = try {
      URLDecoder.decode(URI(url).rawPath.orEmpty().substringAfterLast('/').replace("+", "%2B"), "UTF-8")
    } catch (_: Exception) {
      ""
    }.let(SyncFunctions::cleanFileName).ifEmpty { "file" }
  }
}

/** Те, чого не повідомив відправник: розміри, тривалість, кадр для відео. Читає готовий файл, блокує. */
class Probe(val width: Int, val height: Int, val seconds: Int, val title: String, val performer: String, val frame: File?, val isSilent: Boolean = false) {
  companion object {
    private const val FRAME_SIZE = 320

    /** [frame]: куди записати кадр відео; null, якщо він не потрібен. */
    fun read(file: File, kind: Media.Kind, frame: File?): Probe? = try {
      when (kind) {
        Media.Kind.PHOTO -> image(file)
        Media.Kind.ANIMATION -> image(file) ?: video(file, frame)
        Media.Kind.VIDEO -> video(file, frame)
        Media.Kind.VOICE, Media.Kind.AUDIO -> audio(file)
        Media.Kind.FILE -> null
      }
    } catch (_: Exception) {
      null // пошкоджений або невідомий формат: файл лишається просто файлом
    }

    private fun image(file: File): Probe? {
      val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(file.path, o)
      if (o.outWidth <= 0 || o.outHeight <= 0) return null
      val turned = ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0) in ExifInterface.ORIENTATION_TRANSPOSE..ExifInterface.ORIENTATION_ROTATE_270
      return if (turned) Probe(o.outHeight, o.outWidth, 0, "", "", null) else Probe(o.outWidth, o.outHeight, 0, "", "", null)
    }

    private inline fun <T> retrieve(file: File, block: (MediaMetadataRetriever) -> T): T {
      val r = MediaMetadataRetriever()
      try {
        r.setDataSource(file.path)
        return block(r)
      } finally {
        r.release()
      }
    }

    private fun MediaMetadataRetriever.int(key: Int) = extractMetadata(key)?.toLongOrNull()?.toInt() ?: 0
    private fun MediaMetadataRetriever.seconds() = (int(MediaMetadataRetriever.METADATA_KEY_DURATION) + 500) / 1000

    private fun audio(file: File) = retrieve(file) {
      Probe(0, 0, it.seconds(), it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE).orEmpty(),
        it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST).orEmpty(), null)
    }

    private fun video(file: File, frame: File?) = retrieve(file) { r ->
      val w = r.int(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
      val h = r.int(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
      val turned = r.int(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION) % 180 != 0
      val saved = if (frame == null) null else r.getFrameAtTime(0)?.let { b ->
        val scale = minOf(1f, FRAME_SIZE.toFloat() / maxOf(b.width, b.height))
        val small = Bitmap.createScaledBitmap(b, maxOf(1, (b.width * scale).toInt()), maxOf(1, (b.height * scale).toInt()), true)
        frame.outputStream().use { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }
        frame
      }
      Probe(if (turned) h else w, if (turned) w else h, r.seconds(), "", "", saved, r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO) == null)
    }
  }
}
