package jabberx.core

import org.drinkless.tdlib.TdApi

/** [completed] — коли файл завантажено, 0 — ще ні. */
class DownloadRow(val file: Int, val added: Int, val completed: Int)

/**
 * Список завантажень: документи, музика й відео з повідомлень. Фото й голосові сюди не потрапляють,
 * бо завантажуються десятками, щойно відкрито чат. Думка вести його поза сервером — з Homin (Blackflexxy, GPL-3.0).
 */
class Downloads(private val store: Store, private val files: Files, private val emit: (TdApi.Update) -> Unit, private val describe: (MessageRow) -> TdApi.Message) {
  private val paused = HashMap<Int, Boolean>()

  private fun now() = (System.currentTimeMillis() / 1000).toInt()
  private fun message(id: Int) = store.messagesWithFile(id).lastOrNull { it.media?.kind in KINDS }

  private fun counts(all: List<DownloadRow> = store.downloads()): TdApi.DownloadedFileCounts {
    val (completed, others) = all.partition { it.completed != 0 }
    val running = others.count { files.isDownloading(it.file) }
    return TdApi.DownloadedFileCounts(running, others.size - running, completed.size)
  }

  private fun describe(d: DownloadRow, m: MessageRow) = TdApi.FileDownload(d.file, describe(m), d.added, d.completed, d.completed == 0 && !files.isDownloading(d.file))

  /** Файл почав завантажуватися. Той, що вже є в списку, стає першим лише тоді, коли його завантажують удруге. */
  fun onStarted(id: Int) {
    val old = store.download(id)
    if (old != null && old.completed == 0) return onChanged(id)
    val m = message(id) ?: return
    if (old != null) remove(id)
    val row = DownloadRow(id, now(), 0)
    store.setDownload(row)
    paused[id] = false
    emit(TdApi.UpdateFileAddedToDownloads(describe(row, m), counts()))
    store.downloads().drop(MAX).forEach { remove(it.file) }
  }

  fun onChanged(id: Int) {
    val d = store.download(id) ?: return
    val isLoaded = files.isOnDevice(id)
    if (d.completed != 0) { if (!isLoaded) remove(id); return }
    if (isLoaded) {
      val done = DownloadRow(id, d.added, now())
      store.setDownload(done)
      paused.remove(id)
      emit(TdApi.UpdateFileDownload(id, done.completed, false, counts()))
    } else {
      val isPaused = !files.isDownloading(id)
      if (paused.put(id, isPaused) != isPaused) emit(TdApi.UpdateFileDownload(id, 0, isPaused, counts()))
    }
  }

  private fun remove(id: Int) {
    store.removeDownload(id)
    paused.remove(id)
    emit(TdApi.UpdateFileRemovedFromDownloads(id, counts()))
  }

  fun search(q: TdApi.SearchFileDownloads): TdApi.FoundFileDownloads {
    val found = ArrayList<TdApi.FileDownload>()
    for (d in store.downloads()) {
      // Повідомлення могли видалити, а файл — прибрати поза застосунком
      val m = message(d.file)
      if (m == null || d.completed != 0 && !files.isOnDevice(d.file)) { store.removeDownload(d.file); continue }
      if (if (d.completed != 0) q.onlyActive else q.onlyCompleted) continue
      if (store.file(d.file)!!.name.contains(q.query.orEmpty().trim(), true)) found += describe(d, m)
    }
    return TdApi.FoundFileDownloads(counts(), found.toTypedArray(), "")
  }

  fun remove(id: Int, withFile: Boolean): Boolean {
    if (store.download(id) == null) return false
    files.cancelDownload(id)
    remove(id)
    if (withFile) files.delete(id)
    return true
  }

  fun removeAll(q: TdApi.RemoveAllFilesFromDownloads) {
    for (d in store.downloads()) if (if (d.completed != 0) !q.onlyActive else !q.onlyCompleted) remove(d.file, q.deleteFromCache)
  }

  private companion object {
    val KINDS = setOf(Media.Kind.FILE, Media.Kind.AUDIO, Media.Kind.VIDEO)
    const val MAX = 200
  }
}
