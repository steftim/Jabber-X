package jabberx.core

import android.util.Log
import org.drinkless.tdlib.TdApi
import java.security.SecureRandom

/**
 * Кімнати XMPP у вигляді звичайних груп Telegram, а ті, де пишуть лише автори, у вигляді каналів. Частина [Account], викликається в [CoreThread].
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
    var isModerated = false
    var present = 0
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

  private class Creation(val title: String, val invited: List<PeerRow>, val description: String = "", val isListed: Boolean = false)

  private val live = HashMap<Long, Live>()
  /** Коли з'явилися останні запрошення через сервери кімнат. */
  private val invitedAt = ArrayList<Long>()
  private fun live(id: Long) = live.getOrPut(id, ::Live)

  /** Відомо, хто і на яких умовах читає кімнату. */
  fun isDescribed(id: Long) = live[id]?.let { it.isAsked && it.hasMembers } == true

  /** Адреси всіх, крім нас, хто може читати кімнату; null, якщо вона відкрита або приховує їх. */
  fun readers(id: Long): List<String>? {
    val l = live[id] ?: return null
    if (!l.isPrivate || l.members.isEmpty() || l.occupants.values.any { it.jid.isEmpty() }) return null
    return (l.members.filterValues { it < Rank.NONE }.keys + l.occupants.values.map { it.jid } - a.me.jid).sorted()
  }

  /** Учасники знають одне одного, тож повідомляють, що прочитали. */
  fun sharesReads(id: Long) = live[id]?.let { it.isJoined && it.isPrivate } == true && !isFeed(id)

  /** Хто, крім нас, прочитав повідомлення. */
  fun viewers(m: MessageRow) = TdApi.MessageViewers(store.readers(m.chatId, m.id).filter { (id, _) -> id != m.sender && store.peer(id) != null }
    .map { (id, millis) -> TdApi.MessageViewer(id, (millis / 1000).toInt()) }.toTypedArray())

  fun nickIn(id: Long) = live[id]?.nick?.ifEmpty { null }
  fun isJoined(id: Long) = live[id]?.isJoined == true
  private fun jid(id: Long) = store.peer(id)!!.jid
  private fun idOf(room: String) = store.peer(room)?.takeIf { it.isRoom }?.id

  // Опис для інтерфейсу

  private val allRights = TdApi.ChatPermissions(true, true, true, true, true, true, true, false, false, true, false, false, false, false, false, false)
  private val noRights = TdApi.ChatPermissions()

  private fun isChannel(id: Long) = Store.isChannel(id)
  /** Інтерфейс знає канал за цим номером. */
  private fun supergroup(id: Long) = Store.CHANNELS - id

  private fun say(id: Long, group: String, channel: String) = if (isChannel(id)) channel else group

  fun permissions(id: Long) = if (live[id]?.canSpeak == false) noRights else allRights

  private fun status(rank: Rank): TdApi.ChatMemberStatus = when (rank) {
    Rank.OWNER -> TdApi.ChatMemberStatusCreator(false, true)
    Rank.ADMIN -> TdApi.ChatMemberStatusAdministrator(true, TdApi.ChatAdministratorRights().apply {
      canManageChat = true; canChangeInfo = true; canInviteUsers = true; canRestrictMembers = true
    })
    Rank.OUTCAST -> TdApi.ChatMemberStatusBanned(0)
    else -> TdApi.ChatMemberStatusMember(0)
  }

  /** У каналі пише лише той, кого записано учасником; читачі в кімнаті не записані ніде. */
  private fun channelStatus(id: Long, rank: Rank): TdApi.ChatMemberStatus {
    val mine = store.room(id)!!.affiliation
    return when (rank) {
      Rank.OWNER -> TdApi.ChatMemberStatusCreator(false, true)
      Rank.ADMIN -> TdApi.ChatMemberStatusAdministrator(mine == Rank.OWNER, TdApi.ChatAdministratorRights().apply {
        canManageChat = true; canChangeInfo = true; canPostMessages = true; canInviteUsers = true; canRestrictMembers = true; canPromoteMembers = true
        canDeleteMessages = live[id]?.hasModeration == true
      })
      Rank.MEMBER -> TdApi.ChatMemberStatusAdministrator(mine <= Rank.ADMIN, TdApi.ChatAdministratorRights().apply { canManageChat = true; canPostMessages = true })
      Rank.OUTCAST -> TdApi.ChatMemberStatusBanned(0)
      Rank.NONE -> TdApi.ChatMemberStatusMember(0)
    }
  }

  private fun myStatus(r: RoomRow) = when {
    !r.wanted -> if (r.affiliation == Rank.OUTCAST) TdApi.ChatMemberStatusBanned(0) else TdApi.ChatMemberStatusLeft()
    isChannel(r.id) -> channelStatus(r.id, live[r.id].let { l -> if (l?.isJoined != true || r.affiliation < Rank.MEMBER) r.affiliation else if (l.canSpeak) Rank.MEMBER else Rank.NONE })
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
    val written = l?.members.orEmpty().filterValues { it < Rank.NONE }
    val present = l?.occupants?.values.orEmpty().count { it.jid.isEmpty() || it.jid !in written }
    return TdApi.BasicGroup(-id, if (!r.wanted) l?.present ?: 0 else maxOf(1, written.size + present), myStatus(r), r.wanted, 0)
  }

  fun channel(id: Long): TdApi.Supergroup {
    val r = store.room(id)!!
    return TdApi.Supergroup().apply {
      this.id = supergroup(id)
      status = myStatus(r)
      memberCount = countReaders(id)
      isChannel = true
      signMessages = showsAuthors(id)
    }
  }

  /** Читачів, яких немає в мережі, не знає й сам сервер. */
  private fun countReaders(id: Long) = live[id]?.let { l -> if (isFeed(id)) l.present else maxOf(l.present, members(id).count { it.rank != Rank.OUTCAST }) } ?: 0

  fun showsAuthors(id: Long) = store.option("authors:$id") == "true"
  fun setShowsAuthors(id: Long, shows: Boolean) { store.setOption("authors:$id", shows.toString()); announce(id) }

  fun announce(id: Long) = a.emit(if (isChannel(id)) TdApi.UpdateSupergroup(channel(id)) else TdApi.UpdateBasicGroup(group(id)))

  private fun announceInfo(id: Long) {
    if (isChannel(id)) requestedInfo(id) else a.emit(TdApi.UpdateBasicGroupFullInfo(-id, fullInfo(id)))
  }

  /** Що інтерфейс уже знає про канал. На кожне оновлення він питає знову, тож сповіщаємо лише про справжні зміни. */
  private val told = HashMap<Long, List<Any?>>()

  fun requestedInfo(id: Long) = channelInfo(id).also {
    val now = listOf(store.peer(id)?.avatar, it.description, it.memberCount, it.administratorCount, it.bannedCount, it.canGetMembers)
    if (told.put(id, now) != now) a.emit(TdApi.UpdateSupergroupFullInfo(supergroup(id), it))
  }

  fun channelInfo(id: Long) = TdApi.SupergroupFullInfo().apply {
    val l = live[id]
    photo = store.peer(id)?.let(a::chatPhoto)
    description = store.room(id)!!.description
    memberCount = countReaders(id)
    administratorCount = l?.members.orEmpty().values.count { it < Rank.NONE }
    bannedCount = l?.members.orEmpty().values.count { it == Rank.OUTCAST }
    canGetMembers = store.room(id)!!.let { it.wanted && it.affiliation <= Rank.ADMIN }
    isAllHistoryAvailable = true
    outgoingPaidMessageStarCount = 0
    botCommands = emptyArray()
    inviteLink = link(id)
  }

  private fun link(id: Long) = TdApi.ChatInviteLink().apply {
    inviteLink = jid(id).let { if (Address.isFeed(it)) it else "xmpp:$it?join" }; name = ""; isPrimary = true
    creatorUserId = a.me.id
  }

  fun channelMembers(id: Long, filter: TdApi.SupergroupMembersFilter?, offset: Int, limit: Int): TdApi.ChatMembers {
    val query = (filter as? TdApi.SupergroupMembersFilterSearch)?.query ?: (filter as? TdApi.SupergroupMembersFilterContacts)?.query ?: (filter as? TdApi.SupergroupMembersFilterBanned)?.query
    val found = if (filter is TdApi.SupergroupMembersFilterBanned) live[id]?.members.orEmpty().filterValues { it == Rank.OUTCAST }.map { Member(a.peerFor(it.key), it.value) } else members(id).filter {
      when (filter) {
        is TdApi.SupergroupMembersFilterAdministrators -> it.rank < Rank.NONE
        is TdApi.SupergroupMembersFilterContacts -> it.peer.inRoster
        is TdApi.SupergroupMembersFilterRestricted, is TdApi.SupergroupMembersFilterBots -> false
        else -> true
      }
    }
    val matching = found.filter { query.isNullOrBlank() || a.matches(it.peer, query) }
    return TdApi.ChatMembers(matching.size, matching.drop(maxOf(0, offset)).take(limit).map { member(id, it) }.toTypedArray())
  }

  fun fullInfo(id: Long): TdApi.BasicGroupFullInfo {
    val members = members(id)
    return TdApi.BasicGroupFullInfo().apply {
      photo = store.peer(id)?.let(a::chatPhoto)
      description = store.room(id)!!.description
      creatorUserId = members.firstOrNull { it.rank == Rank.OWNER }?.peer?.id ?: 0
      this.members = members.map { member(id, it) }.toTypedArray()
      botCommands = emptyArray()
      inviteLink = link(id)
    }
  }

  private fun member(id: Long, m: Member) = TdApi.ChatMember(TdApi.MessageSenderUser(m.peer.id), "", 0, 0, if (isChannel(id)) channelStatus(id, m.rank) else status(m.rank))

  private fun membersChanged(id: Long) {
    announce(id)
    a.showEncryption(id)
    announceInfo(id)
    a.emit(TdApi.UpdateChatOnlineMemberCount(id, live[id]?.occupants?.size ?: 0))
  }

  // Автори

  private fun occupantPeer(room: Long, o: Occupant) = personFor(room, o.nick, o.jid)

  private fun personFor(room: Long, nick: String, author: String): PeerRow {
    val p = findPerson(room, nick, author)
    val o = live[room]?.occupants?.get(nick)?.takeIf { it.jid == author } ?: return p
    return if (showAvatar(room, o, p)) store.peer(p.id)!! else p
  }

  /** Фото учасника, оголошене в кімнаті. Контакти, які показують нам свій статус, оголошують його самі, і воно точніше. */
  private fun showAvatar(room: Long, o: Occupant, p: PeerRow): Boolean {
    val hash = o.avatar ?: return false
    if (p.inRoster && p.subscribed || p.id == a.me.id) return false
    a.onAvatar(p.jid, if (hash.isEmpty()) "" else "vcard:${o.jid.ifEmpty { "${jid(room)}/${o.nick}" }}:$hash", true)
    return true
  }

  private fun findPerson(room: Long, nick: String, author: String): PeerRow {
    if (author.isNotEmpty()) {
      val p = a.peerFor(author)
      // Чужу кімнату не питають, як звати людину з контактів або ту, з якою вже є розмова (SEC-29)
      if (!p.inRoster && p.nick != nick && nick.isNotEmpty() && (p.nick.isEmpty() || store.lastMessage(p.id) == null)) {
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

  /**
   * Автор повідомлення кімнати. Для живого повідомлення присутність має пріоритет над полем у станзі (SEC-11),
   * а для давнього навпаки: відтоді нік могла зайняти інша людина.
   */
  fun author(room: Long, m: ChatMessage): PeerRow {
    val l = live[room]
    // Імена в стрічці може вказати хто завгодно
    val known = if (isFeed(room)) m.author else l?.occupants?.get(m.nick)?.jid.orEmpty().let { if (m.delayed) m.author.ifEmpty { it } else it.ifEmpty { m.author } }
    val mine = if (known.isNotEmpty() || isFeed(room)) known == a.me.jid else m.nick == (l?.nick?.ifEmpty { null } ?: store.room(room)!!.nick)
    return if (mine) a.me else personFor(room, m.nick, known)
  }

  /** Підпис під повідомленням каналу. */
  fun nameOf(m: MessageRow) = if (m.outgoing) nickIn(m.chatId) ?: store.room(m.chatId)!!.nick else store.peer(m.sender)?.let(a::displayName).orEmpty()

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
    live(id).isModerated = info.isModerated
    live(id).present = info.occupants
    Log.i(TAG, "Кімната ${jid(id)}: архів ${info.hasArchive}, модерація ${info.canModerate}, наш ранг ${store.room(id)!!.affiliation}")
    store.setRoomHasArchive(id, info.hasArchive)
    store.chat(id)?.let(a::sendRead)
    rename(id, info.name)
    if (info.description.isNotEmpty() && (isFeed(id) || store.room(id)!!.description.isEmpty())) store.setRoomDescription(id, info.description)
  }

  private fun rename(id: Long, name: String) {
    if (name.isBlank() || store.peer(id)!!.name == name) return
    store.setName(id, name)
    if (a.isKnownChat(id)) a.emit(TdApi.UpdateChatTitle(id, name))
  }

  fun onJoined(room: String, nick: String, created: Boolean) {
    val id = recast(idOf(room) ?: return, nick)
    val l = live(id)
    val creation = l.creation
    l.creation = null
    if (creation != null && created) {
      // Інші не зможуть увійти, доки ми не підтвердимо налаштування
      transport?.configureRoom(room, mapOf(
        "muc#roomconfig_roomname" to creation.title, "muc#roomconfig_persistentroom" to "1", "muc#roomconfig_enablearchiving" to "1", "mam" to "1",
      ) + if (isChannel(id)) mapOf(
        // Закрита кімната дала б читачам право писати, тому непублічний канал захищає лише випадкова адреса
        "muc#roomconfig_moderatedroom" to "1", "members_by_default" to "0", "muc#roomconfig_membersonly" to "0", "muc#roomconfig_publicroom" to if (creation.isListed) "1" else "0",
        "muc#roomconfig_whois" to "moderators", "allow_voice_requests" to "0", "muc#roomconfig_changesubject" to "0",
        // Читачі не бачать одне одного
        "muc#roomconfig_presencebroadcast" to "moderator${Rooms.SEPARATOR}participant",
      ) else mapOf("muc#roomconfig_membersonly" to "1", "muc#roomconfig_publicroom" to "0", "muc#roomconfig_whois" to "anyone"), a.later { error ->
        if (error != null) {
          transport?.leaveRoom(room, nick)
          return@later leave(id, error)
        }
        transport?.roomInfo(room, a.later { info ->
          if (info != null) applyInfo(id, info)
          l.isAsked = true
          a.addService(id, say(id, "You created the group", "You created the channel"))
          if (creation.description.isNotEmpty()) setDescription(id, creation.description)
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
  private fun show(id: Long) = if (store.lastMessage(id) == null) a.addService(id, say(id, "You joined the group", "You joined the channel")) else a.setListed(id)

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
      RoomExit.DENIED -> refuse(id, reason.ifEmpty { say(id, "The group does not let you in", "The channel does not let you in") })
      RoomExit.KICKED -> leave(id, say(id, "You were removed from the group", "You were removed from the channel") + if (reason.isEmpty()) "" else ": $reason")
      RoomExit.DESTROYED -> leave(id, say(id, "The group was deleted", "The channel was deleted") + if (reason.isEmpty()) "" else ": $reason")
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
      a.addService(id, say(id, "Can’t join the group", "Can’t join the channel") + ": $error")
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
    a.failPending(id, say(id, "You are not in the group", "You are not in the channel"))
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
    if (live(id).isJoined) announceInfo(id)
  }

  fun onInvitation(room: String, from: String, reason: String, password: String, isDirect: Boolean = true) {
    val target = Address.normalize(room) ?: return
    if (target == a.me.jid) return
    // Запрошення не повинне затирати наявний особистий чат чи власний запис (SEC-12)
    if (store.peer(target)?.let { !it.isRoom && (it.inRoster || store.lastMessage(it.id) != null || it.id == a.me.id) } == true) return
    if (!isDirect) return offer(target, from, reason.take(MAX_REASON), password)
    val inviter = a.peerFor(from.ifEmpty { return })
    if (inviter.isRoom || a.isBlocked(inviter) || idOf(target)?.let { store.room(it)!!.wanted } == true) return
    if (!inviter.inRoster) {
      // Незнайомець не повинен мати змоги додати до кімнати без згоди
      val text = "$from invites you to the ${if (isChannelAddress(target)) "channel" else "group"} $target." + (if (reason.isEmpty()) "" else "\n${reason.take(MAX_REASON)}") + "\nTo join, add this address."
      return a.addIncomingText(from, text)
    }
    val id = register(target, "", password)
    a.addService(id, "${a.displayName(inviter)} " + say(id, "added you to the group", "added you to the channel"), notify = true)
    join(id)
  }

  /**
   * Опосередковане запрошення XEP-0045: справжній у ньому лише сервер кімнати, а ім'я того, хто запросив, може бути підроблене (SEC-01).
   * Тому воно з'являється в чаті самої кімнати, а приєднується людина сама.
   */
  private fun offer(room: String, from: String, reason: String, password: String) {
    val who = if (from == room) "" else from.removePrefix("$room/")
    if (a.isBlocked(room) || from.isNotEmpty() && a.isBlocked(from) || idOf(room)?.let { store.room(it)!!.wanted } == true) return
    // Одного запрошення досить: текст і ім'я можна міняти без кінця (SEC-27)
    val last = idOf(room)?.let(store::lastMessage)
    if (last != null && last.service && INVITATIONS.any(last.text::startsWith)) return
    val now = System.currentTimeMillis()
    invitedAt.removeAll { now - it !in 0..INVITATIONS_MILLIS }
    if (invitedAt.size >= MAX_INVITATIONS) return
    invitedAt += now
    val id = place(PublicRoom(room, ""))
    val text = (if (who.isEmpty()) INVITATIONS[0] else "${INVITATIONS[1]}$who invites you here") + (if (reason.isEmpty()) "" else ": $reason")
    if (password.isNotEmpty()) store.setRoomPassword(id, password)
    a.addService(id, text, notify = invitedAt.size <= LOUD_INVITATIONS)
  }

  /** Створює запис кімнати й чат, але ще не приєднується. */
  private fun want(id: Long) {
    // Недороблений вихід скасовано: після входу закладка збережеться знову
    if (!store.room(id)!!.wanted) store.setRoomBookmarked(id, false)
    store.setRoomWanted(id, true)
  }

  /** Так починаються адреси каналів, створених у JabberX: з чужою кімнатою все з'ясується аж після входу. */
  private fun isChannelAddress(room: String) = room.startsWith("channel-") || Address.isFeed(room)
  private fun isFeed(id: Long) = Address.isFeed(jid(id))

  /**
   * Канал від групи сервер не відрізняє, і видно це лише зсередини: кімната керована, а права писати нам не дали.
   * Самої керованості замало, бо ejabberd вмикає її всім кімнатам, даючи голос кожному.
   */
  private fun recast(id: Long, nick: String): Long {
    val l = live(id)
    val me = l.occupants[nick] ?: return id
    if (l.creation != null || !l.isAsked || store.lastMessage(id) != null) return id
    val shouldBeChannel = l.isModerated && (isChannelAddress(jid(id)) || me.rank == Rank.NONE && !me.canSpeak)
    if (shouldBeChannel == isChannel(id)) return id
    val p = store.peer(id)!!
    val r = store.room(id)!!
    store.setRoomWanted(id, false)
    store.release(id)
    val new = store.ensurePeer(p.jid, Store.ROOM, shouldBeChannel).id
    store.createRoom(new, r.nick)
    store.setName(new, p.name)
    store.setAvatar(new, p.avatar)
    store.setRoomPassword(new, r.password)
    store.setRoomHasArchive(new, r.hasArchive)
    store.setRoomDescription(new, r.description)
    store.setRoomBookmarked(new, r.bookmarked)
    store.setRoomBookmarked(id, false)
    store.setRoomWanted(new, true)
    live.remove(id)
    live[new] = l
    a.ensureChat(new)
    return new
  }

  private fun register(room: String, name: String, password: String = "", nick: String = "", isChannel: Boolean = isChannelAddress(room)): Long {
    val peer = store.ensurePeer(room, Store.ROOM, isChannel)
    store.createRoom(peer.id, nick.ifEmpty { Address.local(a.me.jid) })
    if (password.isNotEmpty()) store.setRoomPassword(peer.id, password)
    if (name.isNotEmpty() && peer.name.isEmpty()) store.setName(peer.id, name)
    want(peer.id)
    a.ensureChat(peer.id)
    announce(peer.id)
    return peer.id
  }

  // Пошук на сервері

  private class Found(val at: Long, val rooms: List<PublicRoom>)
  private val found = HashMap<String, Found>()

  /** Відкриті кімнати й стрічки, назва або адреса яких містить [text]; якщо це адреса сервера, то всі, що є на ньому. */
  fun search(text: String, done: (List<Long>) -> Unit) {
    val query = text.trim().removePrefix("@")
    val server = if (SERVER.matches(query)) query.lowercase() else ""
    if (query.length < 2 || !a.isConnected) return done(emptyList())
    fun answer(rooms: List<PublicRoom>) = done(rooms.filter { server.isNotEmpty() || it.name.contains(query, true) || it.room.contains(query, true) }
      .filter { r -> idOf(r.room)?.let { store.room(it)!!.wanted } != true }.take(FOUND).map(::place))
    found[server]?.takeIf { System.currentTimeMillis() - it.at < 5 * 60_000 }?.let { return answer(it.rooms) }
    transport?.publicRooms(server, a.later { rooms ->
      if (rooms != null) found[server] = Found(System.currentTimeMillis(), rooms)
      answer(rooms.orEmpty())
    })
  }

  /** Робить знайдену кімнату чатом, до якого ще не приєдналися; у списку чатів його немає. */
  private fun place(r: PublicRoom): Long {
    idOf(r.room)?.let { a.ensureChat(it); return it }
    val peer = store.ensurePeer(r.room, Store.ROOM, isChannelAddress(r.room))
    store.createRoom(peer.id, Address.local(a.me.jid))
    store.setRoomWanted(peer.id, false)
    store.setName(peer.id, r.name.ifEmpty { if (Address.isFeed(r.room)) Address.nameOf(r.room) else Address.local(r.room) })
    a.ensureChat(peer.id)
    announce(peer.id)
    return peer.id
  }

  /** Опис і кількість людей для кімнати, яку розглядають перед тим, як приєднатися. */
  fun preview(id: Long) {
    if (store.room(id)?.wanted != false || live(id).hasInfo) return
    transport?.roomInfo(jid(id), a.later { info ->
      if (info == null || store.room(id)?.wanted != false) return@later
      applyInfo(id, info)
      announce(id)
      announceInfo(id)
    })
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

  fun onBookmarks(list: List<Bookmark>, isAll: Boolean, areFeeds: Boolean) {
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
      val rooms = store.rooms().filter { isFeed(it.id) == areFeeds }
      rooms.filter { !it.wanted && it.bookmarked && jid(it.id) !in present }.forEach { store.setRoomBookmarked(it.id, false) }
      // Зникла, поки нас не було: вийшли на іншому пристрої
      rooms.filter { it.wanted && it.bookmarked && jid(it.id) !in present }.forEach { leaveQuietly(it.id) }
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
    leave(id, say(id, "You left the group on another device", "You left the channel on another device"))
  }

  // Повідомлення та архів

  fun onMessage(m: ChatMessage) {
    val id = idOf(m.peer) ?: return
    val room = store.room(id)?.takeIf { it.wanted } ?: return
    // ejabberd досилає непідтверджене ще до входу в кімнату. Хто автор, тоді невідомо, тож і не розшифрувати; архів віддасть це повністю
    if (!isJoined(id) && room.hasArchive && m.archiveId.isNotEmpty()) return
    a.ingest(listOf(m), Account.Origin.LIVE)
    if (live(id).isCaughtUp && m.archiveId.isNotEmpty()) store.setRoomArchive(id, m.archiveId)
  }

  private fun synchronize(id: Long) {
    val last = store.room(id)!!.archiveLast
    if (last.isEmpty()) loadRecent(id) else catchUp(id, last, HashMap<Long, Long>().apply { store.newestArchived(id)?.let { put(id, it) } })
  }

  private fun loadRecent(id: Long) = a.queryArchive(before = "", room = jid(id)) { page, _ ->
    if (page == null) return@queryArchive show(id)
    val wasEmpty = store.countMessages(id) == 0
    a.ingestOlder(page.messages, id)
    // Порожній чат уже відкрито, і сам застосунок історії вдруге не попросить
    if (wasEmpty && id in a.openChats) store.history(id, 0, 0, 100).reversed().forEach { a.emit(TdApi.UpdateNewMessage(a.message(it))) }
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
    val id = register(room, info.name.ifEmpty { if (Address.isFeed(room)) Address.nameOf(room) else "" }, isChannel = info.isModerated && isChannelAddress(room))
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

  fun create(title: String, userIds: LongArray, done: (Long, String) -> Unit) =
    create(Creation(title, userIds.toList().mapNotNull(store::peer)), "", done)

  fun createChannel(q: CreateChannel, done: (Long, String) -> Unit) = if (q.isFeed) createFeed(q.title.trim(), q.description.trim(), done) else
    create(Creation(q.title.trim(), emptyList(), q.description.trim(), q.isListed), "channel-", done)

  private fun createFeed(title: String, description: String, done: (Long, String) -> Unit) {
    if (!a.isConnected) return done(0, "No connection")
    transport?.createFeed(title, description, a.later2 { feed, error ->
      if (feed == null) return@later2 done(0, error)
      val id = register(feed, title)
      store.setRoomDescription(id, description)
      a.addService(id, "You created the channel")
      live(id).waiting.add { done(id, it) }
      join(id)
    })
  }

  private fun create(creation: Creation, prefix: String, done: (Long, String) -> Unit) {
    if (!a.isConnected) return done(0, "No connection")
    transport?.roomService(a.later { service ->
      if (service == null) return@later done(0, "The server does not support groups")
      val random = SecureRandom()
      val name = String(CharArray(16) { "abcdefghijkmnpqrstuvwxyz23456789"[random.nextInt(32)] })
      val id = register("$prefix$name@$service", creation.title)
      val l = live(id)
      l.creation = creation
      l.waiting.add { error -> done(id, error) }
      join(id)
    })
  }

  fun add(id: Long, peer: PeerRow, done: (String?) -> Unit) {
    if (peer.kind != Store.PERSON) return done("The address of this person is hidden")
    val room = jid(id)
    if (isFeed(id)) {
      a.sendText(peer.id, room)
      return done(null)
    }
    if (isChannel(id)) {
      // Записаний учасником отримав би право писати
      transport?.invite(room, peer.jid, store.room(id)!!.password)
      return done(null)
    }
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
      // Автор каналу лише пише; кожне інше право вже робить його керівником
      is TdApi.ChatMemberStatusAdministrator -> if (isChannel(id) && !status.rights.let { it.canChangeInfo || it.canInviteUsers || it.canRestrictMembers || it.canPromoteMembers || it.canDeleteMessages }) Rank.MEMBER else Rank.ADMIN
      is TdApi.ChatMemberStatusMember -> if (isChannel(id)) Rank.NONE else Rank.MEMBER
      is TdApi.ChatMemberStatusBanned -> Rank.OUTCAST
      is TdApi.ChatMemberStatusLeft -> Rank.NONE
      else -> return done("Not supported")
    }
    if (isFeed(id) && rank == Rank.ADMIN) return done("Only the owner can manage this channel")
    val l = live(id)
    val peer = store.peer(memberId) ?: return done("Not found")
    val nicks = l.occupants.values.filter { if (peer.kind == Store.OCCUPANT) it.nick == peer.nick else it.jid == peer.jid }.map { it.nick }
    val room = jid(id)
    val finish = a.later<String?> { error ->
      // Призначений автором міг про канал ще й не чути
      if (error == null && isChannel(id) && rank < Rank.NONE && nicks.isEmpty() && live(id).members[peer.jid].let { it == null || it >= Rank.NONE }) add(id, peer) {}
      if (error == null) loadMembers(id)
      done(error)
    }
    if (peer.kind == Store.OCCUPANT) {
      if (rank < Rank.NONE || nicks.isEmpty()) return finish("The address of this person is hidden")
      return transport?.kick(room, nicks.first(), finish) ?: Unit
    }
    transport?.setRank(room, peer.jid, rank, a.later { error ->
      if (error != null || status !is TdApi.ChatMemberStatusLeft || nicks.isEmpty()) return@later finish(error)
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
    val person = store.peer(userId) ?: return null
    // Того, кого немає, інтерфейс теж питає: перед запрошенням, призначенням чи блокуванням
    return member(id, members(id).firstOrNull { it.peer.id == userId } ?: if (live[id]?.members?.get(person.jid) == Rank.OUTCAST) Member(person, Rank.OUTCAST)
      else return TdApi.ChatMember(TdApi.MessageSenderUser(userId), "", 0, 0, TdApi.ChatMemberStatusLeft()))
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
      return TdApi.ChatMembers(authors.size, authors.take(limit).map { member(id, it) }.toTypedArray())
    }
    val found = members(id).filter {
      (filter !is TdApi.ChatMembersFilterAdministrators || isLeading(id, it)) && a.matches(it.peer, query)
    }
    return TdApi.ChatMembers(found.size, found.take(limit).map { member(id, it) }.toTypedArray())
  }

  private fun isLeading(id: Long, m: Member) = m.rank < if (isChannel(id)) Rank.NONE else Rank.MEMBER

  fun administrators(id: Long) = TdApi.ChatAdministrators(members(id).filter { isLeading(id, it) }
    .map { TdApi.ChatAdministrator(it.peer.id, "", it.rank == Rank.OWNER, it.rank == Rank.ADMIN) }.toTypedArray())

  internal companion object {
    private const val MAX_REASON = 200
    private const val INVITATIONS_MILLIS = 3600_000L
    /** Стільки нових чатів за годину можуть створити запрошення від серверів кімнат і стільки з них сповіщають. */
    const val MAX_INVITATIONS = 20
    private const val LOUD_INVITATIONS = 5
    private val INVITATIONS = listOf("You are invited here", "The server of this chat says that ")
    private val SERVER = Regex("[\\p{L}\\p{N}-]+(\\.[\\p{L}\\p{N}-]+)+")
    /** Більше знайденого людина все одно уточнить. */
    private const val FOUND = 30
  }
}
