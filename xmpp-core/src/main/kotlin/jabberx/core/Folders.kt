package jabberx.core

import org.drinkless.tdlib.TdApi
import org.json.JSONArray
import org.json.JSONObject

/**
 * Папки чатів. Живуть лише на цьому пристрої, у базі облікового запису: у XMPP немає поширеного способу їх синхронізувати.
 * Частина [Account], викликається в [CoreThread].
 */
internal class Folders(private val a: Account) {
  private val store get() = a.store
  /** У порядку показу. */
  private val folders = LinkedHashMap<Int, TdApi.ChatFolder>()
  /** Перед якою папкою стоїть список усіх чатів. */
  private var mainPosition = 0
  /** Що вже знає інтерфейс: про вибулі з папки чати треба повідомити окремо. */
  private val members = HashMap<Int, HashSet<Long>>()

  val ids get() = folders.keys.toList()

  /** Папки мають з'явитися раніше за чати, які в них лежать. */
  fun announce() {
    folders.clear()
    members.clear()
    for ((id, data) in store.folders()) folders[id] = fromJson(JSONObject(data))
    mainPosition = store.option(MAIN)?.toIntOrNull() ?: 0
    emitFolders()
  }

  private fun emitFolders() = a.emit(TdApi.UpdateChatFolders(folders.map { (id, f) -> info(id, f) }.toTypedArray(), mainPosition.coerceIn(0, folders.size), false))
  private fun info(id: Int, f: TdApi.ChatFolder) = TdApi.ChatFolderInfo(id, f.name, f.icon ?: TdApi.ChatFolderIcon(defaultIcon(f)), f.colorId, false, false)

  // Склад

  private fun contains(f: TdApi.ChatFolder, c: ChatRow, peer: PeerRow): Boolean = when {
    !c.listed -> false
    c.id in f.pinnedChatIds || c.id in f.includedChatIds -> true
    c.id in f.excludedChatIds -> false
    f.excludeMuted && a.isMuted(c) -> false
    f.excludeRead && c.unread == 0 && !c.markedUnread -> false
    peer.isChannel -> f.includeChannels
    peer.isRoom -> f.includeGroups
    peer.inRoster || peer.id == a.me.id -> f.includeContacts
    else -> f.includeNonContacts
  }

  private fun position(id: Int, f: TdApi.ChatFolder, c: ChatRow, order: Long): TdApi.ChatPosition {
    val place = f.pinnedChatIds.indexOf(c.id)
    return TdApi.ChatPosition(TdApi.ChatListFolder(id), if (place == -1) order else Account.PINNED_ORDER + f.pinnedChatIds.size - place, place != -1, null)
  }

  /** Місця чату в папках; [order]: його місце серед незакріплених. */
  fun positions(c: ChatRow, peer: PeerRow, order: Long): List<TdApi.ChatPosition> = folders.mapNotNull { (id, f) ->
    val known = members.getOrPut(id) { HashSet() }
    if (contains(f, c, peer)) { known += c.id; position(id, f, c, order) }
    else if (known.remove(c.id)) gone(id)
    else null
  }

  private fun gone(id: Int) = TdApi.ChatPosition(TdApi.ChatListFolder(id), 0, false, null)

  /** Після будь-якої зміни, від якої залежить склад папок: прочитання, вимкнення звуку, нових контактів. */
  fun refresh(chats: List<ChatRow>) {
    if (folders.isEmpty()) return
    val peers = store.peers().associateBy { it.id }
    for ((id, f) in folders) {
      val known = members.getOrPut(id) { HashSet() }
      val now = chats.filter { contains(f, it, peers[it.id]!!) }
      val ids = now.mapTo(HashSet()) { it.id }
      for (c in now) if (known.add(c.id) && a.isKnownChat(c.id)) move(c.id, id, position(id, f, c, a.orderOf(c)))
      for (chatId in known - ids) { known -= chatId; if (a.isKnownChat(chatId)) move(chatId, id, null) }
      a.emitCounters(TdApi.ChatListFolder(id), now)
    }
  }

  private fun move(chatId: Long, folder: Int, position: TdApi.ChatPosition?) {
    val list = TdApi.ChatListFolder(folder)
    a.emit(if (position != null) TdApi.UpdateChatAddedToList(chatId, list) else TdApi.UpdateChatRemovedFromList(chatId, list))
    a.emit(TdApi.UpdateChatPosition(chatId, position ?: gone(folder)))
  }

  fun chatIds(id: Int): List<Long> {
    val f = folders[id] ?: return emptyList()
    return store.chats().filter { contains(f, it, store.peer(it.id)!!) }.sortedByDescending { position(id, f, it, a.orderOf(it)).order }.map { it.id }
  }

  /** Місце закріплених могло змінитися й тоді, коли склад той самий. */
  private fun emitPositions(id: Int) {
    val f = folders[id] ?: return
    for (chatId in members[id].orEmpty()) store.chat(chatId)?.let { a.emit(TdApi.UpdateChatPosition(chatId, position(id, f, it, a.orderOf(it)))) }
  }

  // Запити

  fun get(id: Int): TdApi.Object = folders[id]?.let { fromJson(toJson(it)) } ?: notFound

  fun create(f: TdApi.ChatFolder): TdApi.Object {
    val clean = clean(f) ?: return invalid
    if (folders.size >= COUNT_MAX) return TdApi.Error(400, "Too many folders")
    val id = store.addFolder(folders.size, toJson(clean).toString())
    folders[id] = clean
    emitFolders()
    a.updateCounters()
    return info(id, clean)
  }

  fun edit(id: Int, f: TdApi.ChatFolder): TdApi.Object {
    if (id !in folders) return notFound
    val clean = clean(f) ?: return invalid
    folders[id] = clean
    store.setFolder(id, toJson(clean).toString())
    emitFolders()
    a.updateCounters()
    emitPositions(id)
    return info(id, clean)
  }

  fun delete(id: Int): TdApi.Object {
    if (folders.remove(id) == null) return notFound
    store.deleteFolder(id)
    for (chatId in members.remove(id).orEmpty()) move(chatId, id, null)
    emitFolders()
    return TdApi.Ok()
  }

  fun reorder(ids: IntArray, main: Int): TdApi.Object {
    if (ids.toSet() != folders.keys || ids.size != folders.size) return TdApi.Error(400, "Wrong folder list")
    val old = LinkedHashMap(folders)
    folders.clear()
    ids.forEachIndexed { place, id -> folders[id] = old[id]!!; store.setFolderPlace(id, place) }
    mainPosition = main.coerceIn(0, ids.size)
    store.setOption(MAIN, mainPosition.toString())
    emitFolders()
    return TdApi.Ok()
  }

  fun add(id: Int, chatId: Long): TdApi.Object {
    val f = folders[id] ?: return notFound
    if (chatId in f.pinnedChatIds || chatId in f.includedChatIds) return TdApi.Ok()
    return change(id) { it.includedChatIds += chatId; it.excludedChatIds -= chatId }
  }

  fun setPinned(id: Int, chatId: Long, isPinned: Boolean): TdApi.Object {
    val f = folders[id] ?: return notFound
    if (chatId in f.pinnedChatIds == isPinned) return TdApi.Ok()
    // Відкріплений чат має лишитися в папці
    return change(id) {
      if (isPinned) { it.pinnedChatIds = longArrayOf(chatId) + it.pinnedChatIds; it.includedChatIds -= chatId }
      else { it.pinnedChatIds -= chatId; it.includedChatIds = longArrayOf(chatId) + it.includedChatIds }
    }
  }

  fun setPinned(id: Int, chatIds: LongArray): TdApi.Object {
    val f = folders[id] ?: return notFound
    val unpinned = f.pinnedChatIds.filter { it !in chatIds }.toLongArray()
    return change(id) { it.pinnedChatIds = chatIds; it.includedChatIds = unpinned + it.includedChatIds.filter { c -> c !in chatIds } }
  }

  private fun change(id: Int, how: (TdApi.ChatFolder) -> Unit): TdApi.Object {
    val f = fromJson(toJson(folders[id]!!)).also(how)
    return edit(id, f).let { if (it is TdApi.Error) it else TdApi.Ok() }
  }

  fun listsToAdd(chatId: Long) = TdApi.ChatLists(folders.filterValues { chatId !in it.pinnedChatIds && chatId !in it.includedChatIds }.keys.map { TdApi.ChatListFolder(it) }.toTypedArray())

  /** Готові папки, яких людина ще не має. */
  fun recommended(): TdApi.RecommendedChatFolders {
    fun folder(name: String, describe: String, how: TdApi.ChatFolder.() -> Unit) =
      TdApi.RecommendedChatFolder(empty(CoreTexts.show(name)).apply(how).also { it.icon = TdApi.ChatFolderIcon(defaultIcon(it)) }, CoreTexts.show(describe))
    val all = listOf(
      folder("Unread", "New messages from all chats.") { includeContacts = true; includeNonContacts = true; includeGroups = true; includeChannels = true; excludeRead = true },
      folder("Personal", "Only messages from people.") { includeContacts = true; includeNonContacts = true },
      folder("Groups", "Only messages from groups.") { includeGroups = true },
      folder("Channels", "Only messages from channels.") { includeChannels = true },
    )
    return TdApi.RecommendedChatFolders(all.filter { r -> folders.values.none { filters(it) == filters(r.folder) } }.toTypedArray())
  }

  private fun clean(f: TdApi.ChatFolder): TdApi.ChatFolder? {
    val name = f.name?.text?.text.orEmpty().trim()
    if (name.isEmpty()) return null
    fun known(ids: LongArray) = ids.distinct().filter { store.chat(it) != null }.toLongArray()
    return fromJson(toJson(f)).also {
      it.name = nameOf(name)
      it.pinnedChatIds = known(f.pinnedChatIds)
      it.includedChatIds = known(f.includedChatIds).filter { c -> c !in it.pinnedChatIds }.toLongArray()
      it.excludedChatIds = known(f.excludedChatIds).filter { c -> c !in it.pinnedChatIds && c !in it.includedChatIds }.toLongArray()
    }
  }

  companion object {
    const val COUNT_MAX = 50
    const val CHATS_MAX = 500
    private const val MAIN = "folders_main"
    private val notFound = TdApi.Error(404, "Not Found")
    private val invalid = TdApi.Error(400, "The folder needs a name")

    private operator fun LongArray.minus(id: Long) = filter { it != id }.toLongArray()
    private fun nameOf(text: String) = TdApi.ChatFolderName(TdApi.FormattedText(text, emptyArray()), false)
    private fun empty(name: String) = TdApi.ChatFolder(nameOf(name), null, -1, false, LongArray(0), LongArray(0), LongArray(0), false, false, false, false, false, false, false, false)
    private fun filters(f: TdApi.ChatFolder) = listOf(f.excludeMuted, f.excludeRead, f.includeContacts, f.includeNonContacts, f.includeGroups, f.includeChannels)

    /** Значок папки, для якої людина нічого не вибрала. */
    fun defaultIcon(f: TdApi.ChatFolder): String {
      val people = f.includeContacts || f.includeNonContacts
      return when {
        f.pinnedChatIds.isNotEmpty() || f.includedChatIds.isNotEmpty() || f.excludedChatIds.isNotEmpty() -> "Custom"
        people && f.includeGroups -> if (f.excludeRead) "Unread" else if (f.excludeMuted) "Unmuted" else "Custom"
        people -> "Private"
        f.includeChannels && !f.includeGroups -> "Channels"
        f.includeGroups -> "Groups"
        else -> "Custom"
      }
    }

    private fun toJson(f: TdApi.ChatFolder) = JSONObject().apply {
      put("name", f.name?.text?.text.orEmpty()); put("icon", f.icon?.name.orEmpty()); put("color", f.colorId)
      put("pinned", JSONArray(f.pinnedChatIds.toList())); put("included", JSONArray(f.includedChatIds.toList())); put("excluded", JSONArray(f.excludedChatIds.toList()))
      put("noMuted", f.excludeMuted); put("noRead", f.excludeRead)
      put("contacts", f.includeContacts); put("strangers", f.includeNonContacts); put("groups", f.includeGroups); put("channels", f.includeChannels)
    }

    private fun fromJson(o: JSONObject): TdApi.ChatFolder {
      fun ids(name: String) = o.getJSONArray(name).let { l -> LongArray(l.length()) { l.getLong(it) } }
      return empty(o.getString("name")).apply {
        icon = o.getString("icon").ifEmpty { null }?.let { TdApi.ChatFolderIcon(it) }
        colorId = o.getInt("color")
        pinnedChatIds = ids("pinned"); includedChatIds = ids("included"); excludedChatIds = ids("excluded")
        excludeMuted = o.getBoolean("noMuted"); excludeRead = o.getBoolean("noRead")
        includeContacts = o.getBoolean("contacts"); includeNonContacts = o.getBoolean("strangers"); includeGroups = o.getBoolean("groups")
        includeChannels = o.optBoolean("channels")
      }
    }
  }
}
