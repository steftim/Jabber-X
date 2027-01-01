package jabberx.core

import android.util.Log
import org.drinkless.tdlib.TdApi
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

class FileRow(
  val id: Int,
  /** Адреса, за якою файл доступний іншим; порожня, доки його не вивантажено. */
  val url: String,
  /** Готовий файл на пристрої або порожньо. */
  val path: String,
  val size: Long, val name: String, val mime: String,
)

class StoredFile(val id: Int, val url: String, val path: String, val size: Long, val chatId: Long, val kind: String)

/**
 * Файли облікового запису: створення інтерфейсом, вивантаження, завантаження. Викликається в [CoreThread],
 * самі передавання йдуть у власних потоках.
 */
class Files(
  private val store: Store,
  private val directory: File,
  private val emit: (TdApi.Update) -> Unit,
  private val web: Web,
  private val owner: Owner,
) {
  interface Owner {
    /** Порожній текст помилки означає тимчасовий збій. */
    fun requestSlot(name: String, size: Long, mime: String, done: (Slot?, String) -> Unit)
    /** Аватари передаються самим XMPP, а не через HTTP. */
    fun fetchAvatar(key: String, done: (ByteArray?) -> Unit)
    /** Файл повністю на пристрої. */
    fun onFileReady(file: FileRow)
    fun onUploaded(file: FileRow)
    /** Завантаження почалося, зупинилося, завершилося, або файл прибрано. */
    fun onDownloadChanged(fileId: Int, isStarted: Boolean)
    fun onUploadFailed(fileId: Int, error: String)
    val isOnline: Boolean
    /** Відкриває файл OpenPGP; null, якщо власного ключа немає. Виконується поза потоком ядра. */
    fun pgpOpener(): ((from: File, to: File) -> Unit)?
  }

  /** Що відбувається з файлом зараз. */
  private class Work {
    var generation = 0L
    var target = ""
    var isDownloading = false
    var isUploading = false
    var wantsUpload = false
    /** Вивантаження почнеться, щойно стане відомо, чи шифрувати. */
    var isExpected = false
    /** Вивантажується зашифрованим. */
    var isSealed = false
    var isNameless = false
    var done = 0L
    var total = 0L
    var attempt = 0
    @Volatile var cancelled = false
    val isIdle get() = generation == 0L && !isDownloading && !isUploading && !wantsUpload && !isExpected
  }

  private class Cancelled : IOException()

  private val pool = Executors.newFixedThreadPool(4) { Thread(it, "jabberx-files").apply { isDaemon = true } }
  private val active = HashMap<Int, Work>()
  private val generations = HashMap<Long, Int>()
  private var lastGeneration = 0L
  private var isClosed = false

  // Опис для інтерфейсу

  fun file(id: Int): TdApi.File? = store.file(id)?.let(::describe)

  private fun describe(f: FileRow): TdApi.File {
    val w = active[f.id]
    val isReady = f.path.isNotEmpty()
    val size = if (f.size > 0) f.size else 0L
    val expected = maxOf(size, w?.total ?: 0L)
    val isUploading = w != null && (w.isUploading || w.wantsUpload || w.isExpected)
    val have = if (isReady) size else if (w != null && !w.isUploading) w.done else 0L
    return TdApi.File(
      f.id, size, expected,
      TdApi.LocalFile(if (isReady) f.path else "", f.url.isNotEmpty(), false, w?.isDownloading == true, isReady, 0, have, have),
      TdApi.RemoteFile(f.id.toString(), "file${f.id}", isUploading, f.url.isNotEmpty() && !isUploading, if (w?.isUploading == true) w.done else 0L),
    )
  }

  private fun publish(id: Int) { file(id)?.let { emit(TdApi.UpdateFile(it)) } }

  private fun finishIfIdle(id: Int) { if (active[id]?.isIdle == true) active.remove(id) }

  // Поява файлів

  /** Файл, який прислали або який опублікував сервер. */
  fun remote(url: String, name: String, mime: String, size: Long): FileRow =
    store.fileByUrl(url) ?: store.addFile(url, "", size, name, mime)

  /** Готовий файл, створений ядром. */
  fun local(path: String, name: String, mime: String): FileRow = store.addFile("", path, File(path).length(), name, mime)

  /** Ще один такий самий файл, якого на сервері немає; null, якщо на диску немає місця. */
  fun copyOf(f: FileRow): FileRow? {
    val row = store.addFile("", "", f.size, f.name, f.mime)
    try {
      Gifs.copy(File(f.path), target(row))
    } catch (e: IOException) {
      Log.w(TAG, "Копія файлу: ${e.message}")
      store.deleteFile(row.id)
      return null
    }
    store.setFilePath(row.id, target(row).path, f.size)
    return store.file(row.id)
  }

  /** Файл, вибраний в інтерфейсі; null, якщо його немає. */
  fun input(input: TdApi.InputFile?, name: String = ""): FileRow? = when (input) {
    is TdApi.InputFileId -> store.file(input.id)
    is TdApi.InputFileRemote -> input.id.toIntOrNull()?.let(store::file)
    is TdApi.InputFileLocal -> File(input.path).takeIf { it.isFile && it.length() > 0 }?.let {
      val title = SyncFunctions.cleanFileName(name.ifEmpty { it.name }).ifEmpty { "file" }
      store.addFile("", it.path, it.length(), title, SyncFunctions.mimeType(title))
    }
    is TdApi.InputFileGenerated -> generate(input, name)
    else -> null
  }

  private fun generate(input: TdApi.InputFileGenerated, wanted: String): FileRow {
    val conversion = input.conversion.orEmpty()
    val original = SyncFunctions.cleanFileName(wanted.ifEmpty { input.originalPath.orEmpty().substringAfterLast('/') })
    val name = when {
      // «.ogg» Conversations і monocles не вважають звуком
      conversion.startsWith("voice") -> "voice-message.opus"
      conversion.startsWith("round") || conversion.startsWith("video") -> "video.mp4"
      conversion.startsWith("photo") || conversion.startsWith("avatar") -> "photo.jpg"
      conversion.contains("thumb") -> "thumbnail.jpg"
      conversion.startsWith("gif") -> "animation.mp4"
      else -> original.ifEmpty { "file" }
    }
    val row = store.addFile("", "", 0, name, SyncFunctions.mimeType(name))
    val w = active.getOrPut(row.id, ::Work)
    w.generation = ++lastGeneration
    w.total = input.expectedSize
    w.target = target(row).path
    generations[w.generation] = row.id
    emit(TdApi.UpdateFileGenerationStart(w.generation, input.originalPath.orEmpty(), w.target, conversion))
    return row
  }

  private fun target(f: FileRow) = File(directory.apply { mkdirs() }, "${f.id}-${f.name}")
  fun frameFile(id: Int) = File(directory.apply { mkdirs() }, "$id-frame.jpg")

  fun onGenerationProgress(generation: Long, expected: Long, done: Long) {
    val id = generations[generation] ?: return
    active[id]?.let { it.total = expected; it.done = done }
    publish(id)
  }

  fun onGenerationFinished(generation: Long, error: TdApi.Error?) {
    val id = generations.remove(generation) ?: return
    val w = active[id] ?: return
    val result = File(w.target)
    w.generation = 0
    w.done = 0
    if (error != null || !result.isFile || result.length() == 0L) {
      result.delete()
      active.remove(id)
      publish(id)
      owner.onUploadFailed(id, error?.message?.ifEmpty { null } ?: "The file could not be prepared")
      return
    }
    retype(id, result)
    complete(id, result)
    if (w.wantsUpload) startUpload(id, w) else finishIfIdle(id)
    publish(id)
  }

  /** Стиснене фото буває також PNG чи WebP: це видно лише з готового файлу. */
  private fun retype(id: Int, file: File) {
    val f = store.file(id)!!
    if (!f.mime.startsWith("image/")) return
    val head = ByteArray(12).also { b -> file.inputStream().use { it.read(b) } }
    val type = when {
      head[0] == 0x89.toByte() && head[1] == 'P'.code.toByte() -> "png"
      String(head, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "webp"
      else -> return
    }
    store.setFileType(id, f.name.substringBeforeLast('.') + "." + type, "image/$type")
  }

  private fun complete(id: Int, file: File) {
    store.setFilePath(id, file.path, file.length())
    owner.onFileReady(store.file(id)!!)
  }

  /** Куди записати вміст, власник якого з'ясується пізніше. */
  fun temporary() = File(directory.apply { mkdirs() }, "${UUID.randomUUID()}.part")

  /** Вміст файлу, який уже не треба завантажувати. false, якщо такого файлу немає в чатах або він уже на пристрої. */
  fun restore(url: String, content: File): Boolean {
    val f = store.fileByUrl(url)
    if (f == null || f.id in active || f.path.isNotEmpty() && File(f.path).isFile || !content.renameTo(target(f))) { content.delete(); return false }
    complete(f.id, target(f))
    publish(f.id)
    return true
  }

  // Вивантаження

  /** Показує файл як такий, що надсилається, доки завантажуються ключі. */
  fun expectUpload(id: Int) {
    if (store.file(id)?.url != "") return
    val w = active.getOrPut(id, ::Work)
    if (w.isExpected || w.wantsUpload || w.isUploading) return
    w.isExpected = true
    publish(id)
  }

  /** [isNameless]: назву й вид файлу передано окремо, тож серверові не видно навіть розширення. Готує файл до надсилання; результат приходить в [Owner.onUploaded] або [Owner.onUploadFailed]. */
  fun upload(id: Int, isSealed: Boolean = false, isNameless: Boolean = false) {
    val f = store.file(id) ?: return owner.onUploadFailed(id, "The file does not exist")
    if (f.url.isNotEmpty()) return owner.onUploaded(f)
    val w = active.getOrPut(id, ::Work)
    if (w.wantsUpload || w.isUploading) return
    w.isExpected = false
    w.wantsUpload = true
    w.isSealed = isSealed
    w.isNameless = isNameless
    w.attempt = 0
    if (w.generation != 0L) return publish(id)
    // Після перезапуску застосунку створювати файл уже нікому
    if (f.path.isEmpty() || !File(f.path).isFile) {
      active.remove(id)
      return owner.onUploadFailed(id, "The file no longer exists")
    }
    startUpload(id, w)
    publish(id)
  }

  private fun startUpload(id: Int, w: Work) {
    val f = store.file(id) ?: return
    w.wantsUpload = false
    w.isUploading = true
    w.done = 0
    w.total = f.size
    val sealed = if (w.isSealed) SealedFile.create() else null
    // Сервер не повинен дізнатися ні назви, ні виду зашифрованого файлу
    val name = if (sealed == null) f.name else UUID.randomUUID().toString() + if (w.isNameless) "" else f.name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
    val mime = if (sealed == null) f.mime.ifEmpty { DEFAULT_MIME } else DEFAULT_MIME
    owner.requestSlot(name, if (sealed == null) f.size else f.size + SealedFile.TAG, mime) { slot, error ->
      if (active[id] !== w || w.cancelled) return@requestSlot
      if (slot == null) return@requestSlot if (error.isEmpty()) retryUpload(id, w, "The server did not respond") else uploadFailed(id, w, error)
      work {
        val copy = File(directory.apply { mkdirs() }, "$id-${System.nanoTime()}.sealed")
        val result = try {
          sealed?.seal(File(f.path), copy) { if (w.cancelled) throw Cancelled() }
          web.put(slot, if (sealed == null) File(f.path) else copy, mime, reporter(id, w))
          null
        } catch (e: IOException) {
          e
        } finally {
          copy.delete()
        }
        CoreThread.post {
          when {
            active[id] !== w || isClosed || w.cancelled -> {}
            result == null -> {
              active.remove(id)
              store.setFileUrl(id, sealed?.at(slot.getUrl)?.link ?: slot.getUrl)
              publish(id)
              owner.onUploaded(store.file(id)!!)
            }
            result !is HttpException -> retryUpload(id, w, result.message ?: "Upload failed")
            else -> uploadFailed(id, w, result.message ?: "Upload failed")
          }
        }
      }
    }
  }

  /** Мережа могла зникнути раніше, ніж це помітило з'єднання XMPP. */
  private fun retryUpload(id: Int, w: Work, error: String) {
    if (!owner.isOnline || w.attempt++ >= ATTEMPTS) return uploadFailed(id, w, error)
    CoreThread.postDelayed({ if (active[id] === w && !isClosed) startUpload(id, w) }, 5.0 * w.attempt)
  }

  private fun uploadFailed(id: Int, w: Work, error: String) {
    if (active[id] === w) active.remove(id)
    publish(id)
    // Без зв'язку повідомлення лишається в черзі й спробує ще раз після з'єднання
    if (owner.isOnline) owner.onUploadFailed(id, error)
  }

  /** Повідомлення з файлом видалено до надсилання. */
  fun cancelUpload(id: Int) {
    val w = active[id] ?: return
    if (!w.isUploading && !w.wantsUpload && !w.isExpected) return
    stop(id, w)
    publish(id)
  }

  private fun stop(id: Int, w: Work) {
    w.cancelled = true
    active.remove(id)
    if (w.generation != 0L) {
      generations.remove(w.generation)
      emit(TdApi.UpdateFileGenerationStop(w.generation))
      File(w.target).delete()
    }
  }

  // Завантаження

  fun isDownloading(id: Int) = active[id]?.isDownloading == true
  fun isOnDevice(id: Int) = store.file(id)?.path.let { !it.isNullOrEmpty() && File(it).isFile }

  fun download(id: Int): TdApi.File? {
    val f = store.file(id) ?: return null
    // Файл могли видалити поза застосунком
    if (f.path.isNotEmpty() && !File(f.path).isFile && f.url.isNotEmpty()) store.setFilePath(id, "", f.size)
    else if (f.path.isNotEmpty() || f.url.isEmpty()) return describe(f)
    val w = active.getOrPut(id, ::Work)
    if (!w.isDownloading) {
      w.isDownloading = true
      w.total = f.size
      if (f.url.startsWith(AVATAR)) {
        owner.fetchAvatar(f.url.removePrefix(AVATAR)) { bytes ->
          if (active[id] === w) {
            downloadFinished(id, w, bytes?.let { save(f, it) })
          }
        }
      } else {
        startDownload(f, w)
      }
      publish(id)
      if (isDownloading(id)) owner.onDownloadChanged(id, true)
    }
    return file(id)
  }

  /** null, якщо на диску немає місця; недописаний файл не лишається. */
  private fun save(f: FileRow, bytes: ByteArray): File? {
    val part = File(target(f).path + ".part")
    return try {
      part.writeBytes(bytes)
      target(f).takeIf(part::renameTo)
    } catch (e: IOException) {
      Log.w(TAG, "Файл не збережено: ${e.message}")
      null
    } finally {
      part.delete()
    }
  }

  private fun startDownload(f: FileRow, w: Work) {
    // monocles надсилає такі файли простим посиланням, не загортаючи в зашифроване повідомлення
    val pgp = if (isPgp(f.url)) owner.pgpOpener() else null
    work { load(f, w, pgp) }
  }

  private fun load(f: FileRow, w: Work, pgp: ((File, File) -> Unit)?) {
    val part = File(target(f).path + ".part")
    val sealed = SealedFile.parse(f.url)
    val error = try {
      web.get(sealed?.url ?: f.url, part, reporter(f.id, w))
      if (sealed != null) {
        val opened = File(target(f).path + ".opened")
        try {
          sealed.open(part, opened) { if (w.cancelled) throw Cancelled() }
          if (!opened.renameTo(part)) throw IOException("The file can’t be saved")
        } catch (e: IOException) {
          // Пошкоджене завантаження продовжувати немає сенсу
          opened.delete()
          if (e !is Cancelled) part.delete()
          throw e
        }
      } else if (pgp != null) {
        val opened = File(target(f).path + ".opened")
        try {
          pgp(part, opened)
          if (!opened.renameTo(part)) throw IOException("The file can’t be saved")
        } catch (e: Exception) {
          // Не для нашого ключа або зовсім не OpenPGP: лишається таким, яким прийшов
          Log.w(TAG, "Файл OpenPGP: ${e.javaClass.simpleName}: ${e.message}")
          opened.delete()
        }
      }
      null
    } catch (e: IOException) {
      if (e !is Cancelled) Log.w(TAG, "Завантаження файлу: ${e.javaClass.simpleName}: ${e.message}")
      e
    }
    CoreThread.post {
      when {
        active[f.id] !== w || isClosed -> {}
        error == null -> downloadFinished(f.id, w, target(f).takeIf(part::renameTo))
        error !is HttpException && w.attempt++ < ATTEMPTS ->
          CoreThread.postDelayed({ if (active[f.id] === w && !isClosed) startDownload(f, w) }, 3.0 * w.attempt)
        else -> downloadFinished(f.id, w, null)
      }
    }
  }

  private fun downloadFinished(id: Int, w: Work, file: File?) {
    w.isDownloading = false
    active.remove(id)
    if (file != null) complete(id, file)
    publish(id)
    owner.onDownloadChanged(id, false)
  }

  fun cancelDownload(id: Int) {
    val w = active[id]?.takeIf { it.isDownloading } ?: return
    w.cancelled = true
    active.remove(id)
    publish(id)
    owner.onDownloadChanged(id, false)
  }

  /** Більшість клієнтів надсилає саме лише посилання, а людина має бачити розмір до завантаження. */
  fun measure(id: Int, done: () -> Unit) {
    val f = store.file(id) ?: return
    if (f.size > 0 || f.url.isEmpty() || f.path.isNotEmpty()) return
    work {
      val size = try { SealedFile.parse(f.url)?.let { web.size(it.url) - SealedFile.TAG } ?: web.size(f.url) } catch (_: IOException) { 0L }
      CoreThread.post {
        if (isClosed || size <= 0 || store.file(id)?.path != "") return@post
        store.setFilePath(id, "", size)
        publish(id)
        done()
      }
    }
  }

  /** Прибирає файл із пристрою; якщо він є на сервері, його можна завантажити знову. */
  fun delete(id: Int) {
    active[id]?.let { stop(id, it) }
    val f = store.file(id) ?: return
    // Чужі файли, вибрані користувачем, не чіпаємо
    if (f.path.isNotEmpty() && File(f.path).parentFile == directory && !store.isPathShared(id, f.path)) File(f.path).delete()
    if (f.url.isEmpty()) store.deleteFile(id) else { store.setFilePath(id, "", f.size); publish(id) }
    owner.onDownloadChanged(id, false)
  }

  // Сховище

  /** Файл, який вибрала сама людина, або той, що саме передається, сховищу не належить. */
  private fun cached() = store.storedFiles().filter { File(it.path).parentFile == directory && it.id !in active }

  private fun typeOf(f: StoredFile): TdApi.FileType = when {
    f.url.startsWith(AVATAR) -> TdApi.FileTypeProfilePhoto()
    f.kind == Media.Kind.PHOTO.name -> TdApi.FileTypePhoto()
    f.kind == Media.Kind.VIDEO.name -> TdApi.FileTypeVideo()
    f.kind == Media.Kind.ANIMATION.name -> TdApi.FileTypeAnimation()
    f.kind == Media.Kind.VOICE.name -> TdApi.FileTypeVoiceNote()
    f.kind == Media.Kind.AUDIO.name -> TdApi.FileTypeAudio()
    else -> TdApi.FileTypeDocument()
  }

  private fun statistics(all: List<StoredFile>) = TdApi.StorageStatistics(all.sumOf { it.size }, all.size, all.groupBy { it.chatId }.map { (chatId, files) ->
    TdApi.StorageStatisticsByChat(chatId, files.sumOf { it.size }, files.size, files.groupBy { typeOf(it).constructor }.values.map { same ->
      TdApi.StorageStatisticsByFileType(typeOf(same.first()), same.sumOf { it.size }, same.size)
    }.toTypedArray())
  }.sortedByDescending { it.size }.toTypedArray())

  fun statistics() = statistics(cached())
  fun total() = cached().let { it.sumOf(StoredFile::size) to it.size }

  /** Прибирає вибрані файли з пристрою; повідомлення лишаються, файли можна завантажити знову. */
  fun clean(types: Array<TdApi.FileType>?, chatIds: LongArray?, except: LongArray?): TdApi.StorageStatistics {
    val chosen = cached().filter { f ->
      (types.isNullOrEmpty() || types.any { it.constructor == typeOf(f).constructor }) &&
        (chatIds == null || chatIds.isEmpty() || f.chatId in chatIds) && (except == null || f.chatId !in except)
    }
    chosen.forEach { delete(it.id) }
    return statistics(chosen)
  }

  private fun reporter(id: Int, w: Work): (Long, Long) -> Unit {
    var last = 0L
    return { done, total ->
      if (w.cancelled) throw Cancelled()
      val now = System.currentTimeMillis()
      if (now - last >= 150) {
        last = now
        CoreThread.post {
          if (active[id] === w) {
            w.done = done
            if (total > 0) w.total = total
            publish(id)
          }
        }
      }
    }
  }

  /** Виконує [block] поза потоком ядра. */
  fun work(block: () -> Unit) {
    try {
      pool.execute {
        try {
          block()
        } catch (e: Exception) {
          Log.e(TAG, "Помилка обробки файлу", e)
        }
      }
    } catch (_: RejectedExecutionException) { }
  }

  fun close() {
    isClosed = true
    active.values.forEach { it.cancelled = true }
    active.clear()
    pool.shutdown()
  }

  companion object {
    const val AVATAR = "avatar:"
    fun isPgp(url: String) = !SealedFile.isLink(url) && url.substringBefore('?').endsWith(".pgp", true)
    private const val DEFAULT_MIME = "application/octet-stream"
    private const val ATTEMPTS = 3
  }
}
