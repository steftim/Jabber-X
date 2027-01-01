package jabberx.core

import android.util.Log
import org.drinkless.tdlib.TdApi
import java.security.SecureRandom

/**
 * Кімнати XMPP у вигляді звичайних груп Telegram. Частина [Account], викликається в [CoreThread].
 *
 * Кімната пам'ятає нас лише доти, доки триває з'єднання, тому після кожного входу до неї треба приєднатися знову.
 * Список кімнат зберігається в закладках на сервері, спільних для всіх пристроїв.
 */
internal class Groups(private val a: Account) {
  private val store get() = a.store
  private val transport get() = a.transport

  /** Те, що відомо лише впродовж з'єднання. */
  private class Live {
    var isJoined = false
    var isJoining = false
    var nick = ""
    var canSpeak = true
    /** Кімната дозволяє прибирати чужі повідомлення. */
    var hasModeration = false
    /** Властивості кімнати отримано після останнього з'єднання. */
    var hasInfo = false
    /** Запит про властивості завершено, хоч би й невдало. */
    var isAsked = false
    var hasMembers = false
    var isPrivate = false
    /** Пропущеного немає: нові повідомлення продовжують відому частину архіву. */
    var isCaughtUp = false
    var attempts = 0
    var reported = ""
    val occupants = LinkedHashMap<String, Occupant>()
    val members = HashMap<String, Rank>()
    /** Кому повідомити, чи вдалося приєднатися; порожній рядок означає успіх. */
    val waiting = ArrayList<(String) -> Unit>()
    /** Назва й запрошені для кімнати, яку ми створюємо. */
    var creation: Creation? = null
  }

  private class Creation(val title: String, val invited: List<PeerRow>)

  private val live = HashMap<Long, Live>()
  private fun live(id: Long) = live.getOrPut(id, ::Live)

  /** Відомо, хто і на яких умовах читає кімнату. */
  fun isDescribed(id: Long) = live[id]?.let { it.isAsked && it.hasMembers } == true

  /** Адреси всіх, крім нас, хто може читати кімнату; null, якщо вона відкрита або приховує їх. */
  fun readers(id: Long): List<String>? {
    val l = live[id] ?: return null
    if (!l.isPrivate || l.members.isEmpty() || l.occupants.values.any { it.jid.isEmpty() }) return null
    return (l.members.filterValues { it < Rank.NONE }.keys + l.occupants.values.map { it.jid } - a.me.jid).sorted()
  }

  fun nickIn(id: Long) = live[id]?.nick?.ifEmpty { null }
  fun isJoined(id: Long) = live[id]?.isJoined == true
  private fun jid(id: Long) = store.peer(id)!!.jid
  private fun idOf(room: String) = store.peer(room)?.takeIf { it.isRoom }?.id

  // Опис для інтерфейсу

  private val allRights = TdApi.ChatPermissions(true, true, true, true, true, true, true, false, false, true, false, false, false, false, false, false)
  private val noRights = TdApi.ChatPermissions()

  fun permissions(id: Long) = if (live[id]?.canSpeak == false) noRights else allRights

  private fun status(rank: Rank): TdApi.ChatMemberStatus = when (rank) {
    Rank.OWNER -> TdApi.ChatMemberStatusCreator(false, true)
    Rank.ADMIN -> TdApi.ChatMemberStatusAdministrator(true, TdApi.ChatAdministratorRights().apply {
      canManageChat = true; canChangeInfo = true; canInviteUsers = true; canRestrictMembers = true
    })
    Rank.OUTCAST -> TdApi.ChatMemberStatusBanned(0)
    else -> TdApi.ChatMemberStatusMember(0)
  }

  private fun myStatus(r: RoomRow) = when {
    !r.wanted -> if (r.affiliation == Rank.OUTCAST) TdApi.ChatMemberStatusBanned(0) else TdApi.ChatMemberStatusLeft()
    live[r.id]?.canSpeak == false -> TdApi.ChatMemberStatusRestricted(true, 0, noRights)
    else -> status(r.affiliation)
  }

  private class Member(val peer: PeerRow, val rank: Rank)

  /** Записані учасники разом із тими, хто просто присутній. */
  private fun members(id: Long): List<Member> {
    val l = live[id] ?: return emptyList()
    val found = LinkedHashMap<Long, Member>()
    for ((jid, rank) in l.members) if (rank < Rank.NONE) a.peerFor(jid).let { found[it.id] = Member(it, rank) }
    for (o in l.occupants.values) {
      val peer = if (o.nick == l.nick) a.me else occupantPeer(id, o)
      if (peer.id !in found) found[peer.id] = Member(peer, o.rank)
    }
    return found.values.sortedBy { it.rank }
  }

  fun group(id: Long): TdApi.BasicGroup {
    val r = store.room(id)!!
    val l = live[id]
    val present = l?.occupants?.values.orEmpty().count { it.jid.isEmpty() || it.jid !in l!!.members }
    return TdApi.BasicGroup(-id, maxOf(1, l?.members.orEmpty().size + present), myStatus(r), r.wanted, 0)
  }

  fun announce(id: Long) = a.emit(TdApi.UpdateBasicGroup(group(id)))

  fun fullInfo(id: Long): TdApi.BasicGroupFullInfo {
    val members = members(id)
    return TdApi.BasicGroupFullInfo().apply {
      photo = store.peer(id)?.let(a::chatPhoto)
      description = store.room(id)!!.description
      creatorUserId = members.firstOrNull { it.rank == Rank.OWNER }?.peer?.id ?: 0
      this.members = members.map(::member).toTypedArray()
      botCommands = emptyArray()
    }
  }

  private fun member(m: Member) = TdApi.ChatMember(TdApi.MessageSenderUser(m.peer.id), "", 0, 0, status(m.rank))

  private fun membersChanged(id: Long) {
    announce(id)
    a.showEncryption(id)
    a.emit(TdApi.UpdateBasicGroupFullInfo(-id, fullInfo(id)))
    a.emit(TdApi.UpdateChatOnlineMemberCount(id, live[id]?.occupants?.size ?: 0))
  }

  // Автори

  private fun occupantPeer(room: Long, o: Occupant) = personFor(room, o.nick, o.jid)

  private fun personFor(room: Long, nick: String, author: String): PeerRow {
    val p = findPerson(room, nick, author)
    val o = live[room]?.occupants?.get(nick)?.takeIf { it.jid == author } ?: return p
    return if (showAvatar(room, o, p)) store.peer(p.id)!! else p
  }

  /** Фото учасника, оголошене в кімнаті. Контакти оголошують його нам самі, і воно точніше. */
  private fun showAvatar(room: Long, o: Occupant, p: PeerRow): Boolean {
    val hash = o.avatar ?: return false
    if (p.inRoster || p.id == a.me.id) return false
    a.onAvatar(p.jid, if (hash.isEmpty()) "" else "vcard:${o.jid.ifEmpty { "${jid(room)}/${o.nick}" }}:$hash", true)
    return true
  }

  private fun findPerson(room: Long, nick: String, author: String): PeerRow {
    if (author.isNotEmpty()) {
      val p = a.peerFor(author)
      // Чужу кімнату не питають, як звати людину з контактів
      if (!p.inRoster && p.nick != nick && nick.isNotEmpty()) {
        store.setNick(p.id, nick)
        return store.peer(p.id)!!.also(a::announceUser)
      }
      return p
    }
    val jid = "${jid(room)}/$nick"
    store.peer(jid)?.let { return it }
    val p = store.ensurePeer(jid, Store.OCCUPANT)
    store.setNick(p.id, nick)
    return store.peer(p.id)!!.also(a::announceUser)
  }

  /** Автор повідомлення кімнати; власні повідомлення впізнаються за адресою або ніком. */
  fun author(room: Long, m: ChatMessage): PeerRow {
    val l = live[room]
    val known = m.author.ifEmpty { l?.occupants?.get(m.nick)?.jid.orEmpty() }
    val mine = if (known.isNotEmpty()) known == a.me.jid else m.nick == (l?.nick?.ifEmpty { null } ?: store.room(room)!!.nick)
    return if (mine) a.me else personFor(room, m.nick, known)
  }

  fun canSpeak(id: Long) = live[id]?.canSpeak != false
  fun canModerate(id: Long) = live[id]?.let { it.isJoined && it.hasModeration } == true && store.room(id)!!.affiliation <= Rank.ADMIN

  /** Адреса учасника всередині кімнати; невідомий нік замінює ім'я. */
  fun addressOf(room: Long, userId: Long): String {
    val l = live[room]
    val peer = store.peer(userId) ?: return jid(room)
    if (peer.kind == Store.OCCUPANT) return peer.jid
    val nick = if (userId == a.me.id) l?.nick.orEmpty().ifEmpty { store.room(room)!!.nick }
      else l?.occupants?.values?.firstOrNull { it.jid == peer.jid }?.nick ?: peer.nick.ifEmpty { Address.local(peer.jid) }
    return "${jid(room)}/$nick"
  }

  // Приєднання

  fun connected(resumed: Boolean) {
    if (resumed) return checkAll()
    live.values.forEach { it.isJoined = false; it.isJoining = false; it.isCaughtUp = false; it.hasInfo = false; it.attempts = 0; it.occupants.clear() }
    store.rooms().filter { it.wanted }.forEach { join(it.id) }
  }

  fun disconnected() {
    live.values.forEach { l ->
      l.isJoining = false
      l.waiting.toList().also { l.waiting.clear() }.forEach { it("Connection lost") }
    }
  }

  /** Кімната на іншому сервері могла перезапуститися й забути про нас, а нам ніхто про це не скаже. */
  fun checkAll() {
    for (r in store.rooms()) {
      val l = live(r.id)
      if (!r.wanted) continue
      if (!l.isJoined) join(r.id) else transport?.checkRoom(jid(r.id), l.nick, a.later { inside ->
        if (!inside && l.isJoined) { l.isJoined = false; join(r.id) }
      })
    }
  }

  private fun join(id: Long) {
    val l = live(id)
    val r = store.room(id) ?: return
    if (l.isJoined || l.isJoining || !a.isConnected) return
    l.isJoining = true
    l.isCaughtUp = false
    l.isAsked = false
    l.hasMembers = false
    l.occupants.clear()
    if (l.nick.isEmpty()) l.nick = r.nick
    if (l.creation != null) return enter(id)
    transport?.roomInfo(jid(id), a.later { info ->
      if (!l.isJoining) return@later
      if (info != null) applyInfo(id, info)
      l.isAsked = info != null
      enter(id)
    })
  }

  private fun enter(id: Long) {
    val r = store.room(id)!!
    val last = store.lastMessage(id)
    // Без архіву єдина можливість дізнатися пропущене: історія, яку кімната надсилає під час входу
    transport?.joinRoom(jid(id), live(id).nick, r.password, if (r.hasArchive || last == null) 0 else (last.id shr 20) + 1)
  }

  private fun applyInfo(id: Long, info: RoomInfo) {
    live(id).hasInfo = true
    live(id).hasModeration = info.canModerate
    live(id).isPrivate = info.isMembersOnly && info.showsAddresses
    Log.i(TAG, "Кімната ${jid(id)}: архів ${info.hasArchive}, модерація ${info.canModerate}, наш ранг ${store.room(id)!!.affiliation}")
    store.setRoomHasArchive(id, info.hasArchive)
    rename(id, info.name)
    if (info.description.isNotEmpty() && store.room(id)!!.description.isEmpty()) store.setRoomDescription(id, info.description)
  }

  private fun rename(id: Long, name: String) {
    if (name.isBlank() || store.peer(id)!!.name == name) return
    store.setName(id, name)
    if (a.isKnownChat(id)) a.emit(TdApi.UpdateChatTitle(id, name))
  }

  fun onJoined(room: String, nick: String, created: Boolean) {
    val id = idOf(room) ?: return
    val l = live(id)
    val creation = l.creation
    l.creation = null
    if (creation != null && created) {
      // Інші не зможуть увійти, доки ми не підтвердимо налаштування
      transport?.configureRoom(room, mapOf(
        "muc#roomconfig_roomname" to creation.title, "muc#roomconfig_persistentroom" to "1", "muc#roomconfig_membersonly" to "1",
        "muc#roomconfig_publicroom" to "0", "muc#roomconfig_whois" to "anyone", "muc#roomconfig_enablearchiving" to "1", "mam" to "1",
      ), a.later { error ->
        if (error != null) {
          transport?.leaveRoom(room, nick)
          return@later leave(id, error)
        }
        transport?.roomInfo(room, a.later { info ->
          if (info != null) applyInfo(id, info)
          l.isAsked = true
          a.addService(id, "You created the group")
          entered(id, nick)
          creation.invited.forEach { add(id, it) {} }
        })
      })
    } else {
      // Кімнати вже не було, і сервер створив порожню. Стандартних налаштувань досить, щоб нею користуватися
      if (created) transport?.configureRoom(room, emptyMap()) {}
      entered(id, nick)
      // До входу кімнати не було або сервер не відповів
      if (!l.isAsked) transport?.roomInfo(room, a.later { info ->
        if (info != null) applyInfo(id, info)
        l.isAsked = true
        a.showEncryption(id)
        a.flushPending()
      })
    }
  }

  private fun entered(id: Long, nick: String) {
    val l = live(id)
    val r = store.room(id)!!
    l.isJoining = false
    l.isJoined = true
    l.attempts = 0
    l.reported = ""
    l.nick = nick
    if (nick != r.nick) store.setRoomNick(id, nick)
    l.occupants[nick]?.let { store.setRoomAffiliation(id, it.rank); l.canSpeak = it.canSpeak }
    membersChanged(id)
    a.emit(TdApi.UpdateChatPermissions(id, permissions(id)))
    if (!r.bookmarked) saveBookmark(id)
    loadMembers(id)
    if (r.hasArchive) synchronize(id) else {
      l.isCaughtUp = true
      show(id)
    }
    a.flushPending()
    l.waiting.toList().also { l.waiting.clear() }.forEach { it("") }
  }

  /** Чат з'являється в списку, коли його історію вже завантажено; порожній отримує перший рядок. */
  private fun show(id: Long) = if (store.lastMessage(id) == null) a.addService(id, "You joined the group") else a.setListed(id)

  private fun loadMembers(id: Long) {
    transport?.roomMembers(jid(id), a.later { members ->
      val l = live(id)
      l.members.clear()
      l.members.putAll(members)
      l.hasMembers = true
      membersChanged(id)
      a.flushPending()
    })
  }

  fun onLeft(room: String, exit: RoomExit, reason: String) {
    val id = idOf(room) ?: return
    val l = live(id)
    l.isJoined = false
    l.isJoining = false
    l.occupants.clear()
    if (store.room(id)?.wanted != true) return
    when (exit) {
      RoomExit.LOST -> retry(id)
      RoomExit.CONFLICT -> if (l.attempts++ < 5) { l.nick += "_"; join(id) } else refuse(id, "The nickname is taken")
      RoomExit.DENIED -> refuse(id, reason.ifEmpty { "The group does not let you in" })
      RoomExit.KICKED -> leave(id, "You were removed from the group" + if (reason.isEmpty()) "" else ": $reason")
      RoomExit.DESTROYED -> leave(id, "The group was deleted" + if (reason.isEmpty()) "" else ": $reason")
    }
  }

  private fun retry(id: Long) {
    val l = live(id)
    CoreThread.postDelayed({ if (!a.isClosed && store.room(id)?.wanted == true) join(id) }, minOf(600.0, 10.0 * (1 shl minOf(l.attempts++, 6))))
  }

  /** Не пустили. Якщо людина щойно просилася, вона отримає помилку, а чату не з'явиться. */
  private fun refuse(id: Long, error: String) {
    val l = live(id)
    val waiting = l.waiting.toList()
    l.waiting.clear()
    if (waiting.isNotEmpty() || l.creation != null) {
      l.creation = null
      store.setRoomWanted(id, false)
      announce(id)
    } else if (l.reported != error) {
      l.reported = error
      a.addService(id, "Can’t join the group: $error")
    }
    waiting.forEach { it(error) }
  }

  /** Ми більше не учасник: чат з історією лишається, писати в нього не можна. */
  private fun leave(id: Long, message: String?) {
    val l = live(id)
    l.isJoined = false
    l.isJoining = false
    l.occupants.clear()
    l.members.clear()
    store.setRoomWanted(id, false)
    if (store.room(id)!!.bookmarked) removeBookmark(id)
    a.failPending(id, "You are not in the group")
    if (message != null) a.addService(id, message)
    membersChanged(id)
    l.waiting.toList().also { l.waiting.clear() }.forEach { it(message ?: "Left") }
  }

  // Події кімнати

  fun onOccupant(room: String, o: Occupant) {
    val id = idOf(room) ?: return
    val l = live(id)
    val isMe = o.nick == l.nick
    val old = l.occupants.put(o.nick, o)
    // Рядок для кожного учасника великої кімнати зайвий: решта отримає фото разом із першим повідомленням
    store.peer(o.jid.ifEmpty { "$room/${o.nick}" })?.let { p ->
      // Нік могла зайняти інша людина
      if (o.avatar == null && old == null && p.kind == Store.OCCUPANT) a.onAvatar(p.jid, "", true) else showAvatar(id, o, p)
    }
    if (!l.isJoined) return // до приєднання їх надходить багато поспіль
    if (isMe) {
      store.setRoomAffiliation(id, o.rank)
      if (o.canSpeak != l.canSpeak) {
        l.canSpeak = o.canSpeak
        a.emit(TdApi.UpdateChatPermissions(id, permissions(id)))
      }
    }
    if (o.jid.isNotEmpty()) if (o.rank < Rank.NONE) l.members[o.jid] = o.rank else l.members.remove(o.jid)
    if (old == null || old.rank != o.rank || isMe) membersChanged(id)
  }

  fun onOccupantLeft(room: String, nick: String) {
    val id = idOf(room) ?: return
    val l = live(id)
    if (l.occupants.remove(nick) != null && l.isJoined) membersChanged(id)
  }

  fun onSubject(room: String, subject: String) {
    val id = idOf(room) ?: return
    if (store.room(id)!!.description == subject) return
    store.setRoomDescription(id, subject)
    if (live(id).isJoined) a.emit(TdApi.UpdateBasicGroupFullInfo(-id, fullInfo(id)))
  }

  fun onInvitation(room: String, from: String, reason: String, password: String) {
    val inviter = a.peerFor(from.ifEmpty { return })
    if (inviter.isRoom || idOf(room)?.let { store.room(it)!!.wanted } == true) return
    if (!inviter.inRoster) {
      // Незнайомець не повинен мати змоги додати до кімнати без згоди
      val text = "$from invites you to the group $room." + (if (reason.isEmpty()) "" else "\n$reason") + "\nTo join, add this address."
      return a.addIncomingText(from, text)
    }
    val id = register(room, "", password)
    a.addService(id, "${a.displayName(inviter)} added you to the group", notify = true)
    join(id)
  }

  /** Створює запис кімнати й чат, але ще не приєднується. */
  private fun want(id: Long) {
    // Недороблений вихід скасовано: після входу закладка збережеться знову
    if (!store.room(id)!!.wanted) store.setRoomBookmarked(id, false)
    store.setRoomWanted(id, true)
  }

  private fun register(room: String, name: String, password: String = "", nick: String = ""): Long {
    val peer = store.ensurePeer(room, Store.ROOM)
    store.createRoom(peer.id, nick.ifEmpty { Address.local(a.me.jid) })
    if (password.isNotEmpty()) store.setRoomPassword(peer.id, password)
    if (name.isNotEmpty() && peer.name.isEmpty()) store.setName(peer.id, name)
    want(peer.id)
    a.ensureChat(peer.id)
    announce(peer.id)
    return peer.id
  }

  // Закладки

  private fun saveBookmark(id: Long) {
    val r = store.room(id)!!
    val p = store.peer(id)!!
    transport?.saveBookmark(Bookmark(p.jid, p.name, r.nick, r.password, true), a.later { error ->
      if (error == null) store.setRoomBookmarked(id, true)
    })
  }

  /** Закладка кімнати, з якої вийшли, лишається позначеною, доки сервер не підтвердить, що її прибрано. */
  private fun removeBookmark(id: Long) = transport?.removeBookmark(jid(id), a.later { error ->
    if (error == null && store.room(id)?.wanted == false) store.setRoomBookmarked(id, false)
  })

  fun onBookmarks(list: List<Bookmark>, isAll: Boolean) {
    for (b in list) {
      val id = idOf(b.room)
      val isWanted = id != null && store.room(id)!!.wanted
      if (!isWanted && id != null && store.room(id)!!.bookmarked) {
        // Вихід ще не дійшов до сервера: це не запрошення повернутися
        if (b.autojoin) removeBookmark(id) else store.setRoomBookmarked(id, false)
      } else if (b.autojoin && !isWanted) {
        val added = register(b.room, b.name, b.password, b.nick)
        store.setRoomBookmarked(added, true)
        join(added)
      } else if (b.autojoin) {
        store.setRoomBookmarked(id!!, true)
      } else if (isWanted && store.room(id!!)!!.bookmarked) {
        leaveQuietly(id)
      }
    }
    if (isAll) {
      val present = list.map { it.room }.toSet()
      store.rooms().filter { !it.wanted && it.bookmarked && jid(it.id) !in present }.forEach { store.setRoomBookmarked(it.id, false) }
      // Зникла, поки нас не було: вийшли на іншому пристрої
      store.rooms().filter { it.wanted && it.bookmarked && jid(it.id) !in present }.forEach { leaveQuietly(it.id) }
    }
  }

  fun onBookmarkRemoved(room: String) {
    val id = idOf(room) ?: return
    val r = store.room(id)!!
    if (!r.bookmarked) return
    if (r.wanted) leaveQuietly(id) else store.setRoomBookmarked(id, false)
  }

  private fun leaveQuietly(id: Long) {
    if (isJoined(id)) transport?.leaveRoom(jid(id), live(id).nick)
    leave(id, "You left the group on another device")
  }

  // Повідомлення та архів

  fun onMessage(m: ChatMessage) {
    val id = idOf(m.peer) ?: return
    if (store.room(id)?.wanted != true) return
    a.ingest(listOf(m), Account.Origin.LIVE)
    if (live(id).isCaughtUp && m.archiveId.isNotEmpty()) store.setRoomArchive(id, m.archiveId)
  }

  private fun synchronize(id: Long) {
    val last = store.room(id)!!.archiveLast
    if (last.isEmpty()) loadRecent(id) else catchUp(id, last, HashMap<Long, Long>().apply { store.newestArchived(id)?.let { put(id, it) } })
  }

  private fun loadRecent(id: Long) = a.queryArchive(before = "", room = jid(id)) { page, _ ->
    if (page == null) return@queryArchive show(id)
    a.ingestOlder(page.messages, id)
    show(id)
    if (page.last.isNotEmpty()) store.setRoomArchive(id, page.last)
    if (page.first.isNotEmpty()) store.setArchiveFirst(id, page.first)
    if (page.complete || page.first.isEmpty()) store.setArchiveDone(id)
    live(id).isCaughtUp = true
  }

  private fun catchUp(id: Long, after: String, neighbors: MutableMap<Long, Long>) {
    a.queryArchive(after = after, room = jid(id)) { page, failure ->
      if (page != null) {
        a.ingest(page.messages, Account.Origin.MISSED, neighbors)
        if (page.last.isNotEmpty()) store.setRoomArchive(id, page.last)
        if (page.complete || page.last.isEmpty()) live(id).isCaughtUp = true else catchUp(id, page.last, neighbors)
      } else if (failure == ArchiveFailure.EXPIRED) {
        loadRecent(id)
      }
    }
  }

  // Дії користувача

  /** Приєднується до кімнати за адресою; [done] отримує текст помилки або порожній рядок. */
  fun open(room: String, info: RoomInfo, done: (String) -> Unit) {
    val id = register(room, info.name)
    if (isJoined(id)) return done("")
    live(id).waiting.add(done)
    join(id)
  }

  fun rejoin(id: Long, done: (String) -> Unit) {
    if (isJoined(id)) return done("")
    want(id)
    announce(id)
    live(id).waiting.add(done)
    join(id)
  }

  fun create(title: String, userIds: LongArray, done: (Long, String) -> Unit) {
    if (!a.isConnected) return done(0, "No connection")
    transport?.roomService(a.later { service ->
      if (service == null) return@later done(0, "The server does not support groups")
      val random = SecureRandom()
      val name = String(CharArray(16) { "abcdefghijkmnpqrstuvwxyz23456789"[random.nextInt(32)] })
      val id = register("$name@$service", title)
      val l = live(id)
      l.creation = Creation(title, userIds.toList().mapNotNull(store::peer))
      l.waiting.add { error -> done(id, error) }
      join(id)
    })
  }

  fun add(id: Long, peer: PeerRow, done: (String?) -> Unit) {
    if (peer.kind != Store.PERSON) return done("The address of this person is hidden")
    val room = jid(id)
    transport?.setRank(room, peer.jid, Rank.MEMBER, a.later { error ->
      // У відкритій кімнаті запросити може кожен, навіть якщо записати учасником не дозволено
      transport?.invite(room, peer.jid, store.room(id)!!.password)
      if (error == null) { live(id).members[peer.jid] = Rank.MEMBER; membersChanged(id) }
      done(null)
    })
  }

  fun setStatus(id: Long, memberId: Long, status: TdApi.ChatMemberStatus, done: (String?) -> Unit) {
    if (memberId == a.me.id) {
      // Творець виходить, лишаючись творцем
      if (status is TdApi.ChatMemberStatusLeft || (status as? TdApi.ChatMemberStatusCreator)?.isMember == false) quit(id)
      return done(null)
    }
    val rank = when (status) {
      is TdApi.ChatMemberStatusCreator -> Rank.OWNER
      is TdApi.ChatMemberStatusAdministrator -> Rank.ADMIN
      is TdApi.ChatMemberStatusMember -> Rank.MEMBER
      is TdApi.ChatMemberStatusBanned -> Rank.OUTCAST
      is TdApi.ChatMemberStatusLeft -> Rank.NONE
      else -> return done("Not supported")
    }
    val l = live(id)
    val peer = store.peer(memberId) ?: return done("Not found")
    val nicks = l.occupants.values.filter { if (peer.kind == Store.OCCUPANT) it.nick == peer.nick else it.jid == peer.jid }.map { it.nick }
    val room = jid(id)
    val finish = a.later<String?> { error -> if (error == null) loadMembers(id); done(error) }
    if (peer.kind == Store.OCCUPANT) {
      if (rank < Rank.NONE || nicks.isEmpty()) return finish("The address of this person is hidden")
      return transport?.kick(room, nicks.first(), finish) ?: Unit
    }
    transport?.setRank(room, peer.jid, rank, a.later { error ->
      if (error != null || rank != Rank.NONE || nicks.isEmpty()) return@later finish(error)
      // Закрита кімната виганяє сама, і тоді друга вимога нічого не означає
      transport?.kick(room, nicks.first()) { finish(null) }
    })
  }

  fun quit(id: Long) {
    if (store.room(id)?.wanted != true) return
    if (isJoined(id)) transport?.leaveRoom(jid(id), live(id).nick)
    leave(id, null)
  }

  fun destroy(id: Long, done: (String?) -> Unit) = transport?.destroyRoom(jid(id), a.later { error ->
    if (error == null) leave(id, null)
    done(error)
  }) ?: Unit

  fun setTitle(id: Long, title: String, done: (String?) -> Unit) =
    transport?.configureRoom(jid(id), mapOf("muc#roomconfig_roomname" to title), a.later { error ->
      if (error == null) { rename(id, title); saveBookmark(id) }
      done(error)
    }) ?: Unit

  fun setDescription(id: Long, text: String) { transport?.setSubject(jid(id), text) }

  fun member(id: Long, userId: Long): TdApi.ChatMember? {
    if (userId == a.me.id) return TdApi.ChatMember(TdApi.MessageSenderUser(userId), "", 0, 0, myStatus(store.room(id)!!))
    return members(id).firstOrNull { it.peer.id == userId }?.let(::member)
  }

  /**
   * Усі номери однієї людини. Архів кімнати приховує адреси, тому ті самі слова з архіву
   * записані за псевдонімом у кімнаті, а почуті наживо за справжньою адресою.
   */
  fun sameAs(id: Long, userId: Long): List<Long> {
    val p = store.peer(userId) ?: return listOf(userId)
    val present = live[id]?.occupants?.values.orEmpty()
    val others = if (p.kind == Store.OCCUPANT) {
      listOfNotNull(present.firstOrNull { it.jid.isNotEmpty() && "${jid(id)}/${it.nick}" == p.jid }?.let { store.peer(it.jid) })
    } else {
      (present.filter { it.jid == p.jid }.map { it.nick } + p.nick).filter { it.isNotEmpty() }.distinct().mapNotNull { store.peer("${jid(id)}/$it") }
    }
    return (listOf(userId) + others.map { it.id }).distinct()
  }

  /** Ті, хто писав у кімнаті, але зараз відсутній і не записаний. */
  private fun absent(id: Long, present: List<Member>): List<Member> {
    val known = present.flatMapTo(HashSet()) { sameAs(id, it.peer.id) }
    val found = ArrayList<Member>()
    for (author in store.authors(id)) {
      if (author in known) continue
      known += sameAs(id, author)
      store.peer(author)?.let { found += Member(it, Rank.NONE) }
    }
    return found
  }

  fun search(id: Long, query: String, filter: TdApi.ChatMembersFilter?, limit: Int): TdApi.ChatMembers {
    if (filter is TdApi.ChatMembersFilterContacts) {
      // Так питає лише вибір автора під час пошуку повідомлень
      val present = members(id)
      val authors = (present + absent(id, present)).filter { a.matches(it.peer, query) }
      return TdApi.ChatMembers(authors.size, authors.take(limit).map(::member).toTypedArray())
    }
    val found = members(id).filter {
      (filter !is TdApi.ChatMembersFilterAdministrators || it.rank < Rank.MEMBER) && a.matches(it.peer, query)
    }
    return TdApi.ChatMembers(found.size, found.take(limit).map(::member).toTypedArray())
  }

  fun administrators(id: Long) = TdApi.ChatAdministrators(members(id).filter { it.rank < Rank.MEMBER }
    .map { TdApi.ChatAdministrator(it.peer.id, "", it.rank == Rank.OWNER, it.rank == Rank.ADMIN) }.toTypedArray())
}
