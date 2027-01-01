package jabberx.core

import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.IOException
import java.security.MessageDigest

class GifRow(val file: Int, val width: Int, val height: Int, val seconds: Int)

/**
 * GIF, які людина зберегла на панелі. Лежать лише на пристрої окремими копіями, тож не зникають
 * ані з повідомленням, ані з очищенням сховища, ані з файлом на чужому сервері.
 */
class Gifs(private val store: Store, private val files: Files, private val directory: File, private val emit: (TdApi.Update) -> Unit, private val isOpen: () -> Boolean) {
  fun all() = TdApi.Animations(store.gifs().mapNotNull { g ->
    val row = store.file(g.file)?.takeIf { File(it.path).isFile } ?: return@mapNotNull null
    TdApi.Animation(g.seconds, g.width, g.height, row.name, row.mime, false, null, null, files.file(row.id)!!)
  }.toTypedArray())

  private fun changed() = emit(TdApi.UpdateSavedAnimations(store.gifs().map { it.file }.toIntArray()))

  /** Порожній текст у [done] означає успіх. Збережений раніше GIF стає першим. */
  fun add(id: Int, done: (String) -> Unit) {
    if (store.gif(id) != null) { store.touchGif(id); changed(); return done("") }
    val row = store.file(id) ?: return done("The file does not exist")
    if (row.mime != GIF && !row.mime.startsWith("video/")) return done("The file is not a GIF")
    if (row.path.isEmpty() || !File(row.path).isFile) return done("Download the GIF first")
    val media = store.messagesWithFile(id).firstNotNullOfOrNull { it.media }
    files.work {
      var probe: Probe? = null
      val copy = try {
        val source = File(row.path)
        if (media == null || media.width <= 0 || media.height <= 0) probe = Probe.read(source, Media.Kind.ANIMATION, null)
        // Назва за вмістом: той самий GIF з різних чатів зберігається один раз
        File(directory.apply { mkdirs() }, digest(source) + if (row.mime == GIF) ".gif" else ".mp4").also { if (!it.isFile) copy(source, it) }
      } catch (_: IOException) {
        null
      }
      CoreThread.post {
        if (!isOpen()) return@post
        if (copy == null) return@post done("The file can’t be saved")
        val saved = store.fileByPath(copy.path) ?: files.local(copy.path, row.name, row.mime)
        if (store.gif(saved.id) == null) store.addGif(GifRow(saved.id, probe?.width ?: media?.width ?: 0, probe?.height ?: media?.height ?: 0, probe?.seconds ?: media?.seconds ?: 0))
        else store.touchGif(saved.id)
        changed()
        done("")
      }
    }
  }

  fun remove(id: Int): Boolean {
    if (store.gif(id) == null) return false
    store.removeGif(id)
    store.file(id)?.let { File(it.path).delete() }
    store.deleteFile(id)
    changed()
    return true
  }

  /**
   * Файл для нового повідомлення. Щоразу інший, бо посилання на сервері з часом перестає діяти,
   * а однакове в різних чатах виказувало б, що їх веде та сама людина. null, якщо немає місця.
   */
  fun toSend(row: FileRow): FileRow? = if (store.gif(row.id) == null) row else files.copyOf(row)

  companion object {
    const val GIF = "image/gif"
    private const val SECONDS_MAX = 30
    private const val SIZE_MAX = 10L shl 20

    /** Інші програми й сам Telegram надсилають GIF коротким відео без звуку. */
    fun isGif(isSilent: Boolean, seconds: Int, size: Long) = isSilent && seconds < SECONDS_MAX && size < SIZE_MAX

    private fun digest(file: File): String {
      val sha = MessageDigest.getInstance("SHA-256")
      file.inputStream().use { input ->
        val buffer = ByteArray(1 shl 16)
        while (true) { val n = input.read(buffer); if (n < 0) break; sha.update(buffer, 0, n) }
      }
      return sha.digest().joinToString("") { "%02x".format(it) }
    }

    /** Недописана копія не лишається. */
    fun copy(from: File, to: File) {
      val part = File(to.path + ".part")
      try {
        from.copyTo(part, true)
        if (!part.renameTo(to)) throw IOException("The file can’t be saved")
      } finally {
        part.delete()
      }
    }
  }
}
