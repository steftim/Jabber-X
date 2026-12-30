package jabberx.core

import android.content.ContentValues
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import java.io.File
import java.util.zip.CRC32

class AccountRow(
  val jid: String, val password: ByteArray, val host: String, val port: Int, val certificate: String, val resource: String,
)

class PeerRow(
  val id: Long, val jid: String, val name: String, val inRoster: Boolean, val subscribed: Boolean,
  /** Співрозмовник просить підписку на нашу присутність. */
  val asksSubscription: Boolean,
  val lastSeen: Int,
  val kind: Int,
  /** Ім'я, яким людина називає себе сама. Своя назва контакту важливіша. */
  val nick: String,
  /** Ключ аватара для [Files.AVATAR] або порожньо. */
  val avatar: String,
) {
  val isRoom get() = kind == Store.ROOM
}

class RoomRow(
  val id: Long, val nick: String, val password: String,
  /** Користувач є учасником: до кімнати треба приєднуватися після кожного входу. */
  val wanted: Boolean,
  val bookmarked: Boolean, val affiliation: Rank, val description: String,
  /** Останнє повідомлення архіву кімнати, до якого все вже в базі. */
  val archiveLast: String,
  val hasArchive: Boolean,
)

class ChatRow(
  val id: Long, val readInbox: Long, val readOutbox: Long, val unread: Int, val markedUnread: Boolean, val pinned: Int,
  val draft: String, val draftDate: Int, val useDefaultMute: Boolean, val muteUntil: Long, val listed: Boolean,
  /** До якого повідомлення співрозмовника вже сповіщено про прочитання. */
  val readSent: Long,
  /** Найстаріше завантажене з архіву; усе новіше за нього вже в базі. */
  val archiveFirst: String,
  /** Старішого в архіві немає або воно не потрібне. */
  val archiveDone: Boolean,
  /** Час останнього повідомлення, видаленого разом з історією. */
  val cleared: Long,
)

class MessageRow(
  val chatId: Long, val id: Long, val stanzaId: String, val outgoing: Boolean, val state: Int, val date: Int,
  val text: String, val error: String, val notificationId: Int,
  val archiveId: String, val delivered: Boolean, val markable: Boolean,
  /** Автор у кімнаті; 0 в особистому чаті. */
  val sender: Long,
  val media: Media?,
  /** Не повідомлення людини, а подія, яку показує сам застосунок. */
  val service: Boolean,
)

/**
 * База одного облікового запису. Викликається лише в CoreThread.
 *
 * Номер повідомлення: час у мілісекундах, зсунутий на 20 біт. Він зростає з часом, тож старі повідомлення з архіву
 * стають на своє місце. Молодший біт 1 позначає повідомлення, яке сервер ще не прийняв.
 */
class Store(private val file: File) {
  private val db: SQLiteDatabase = SQLiteDatabase.openOrCreateDatabase(file, null).apply {
    enableWriteAheadLogging()
    if (version < 1) inTransaction {
      execSQL("CREATE TABLE account(one INTEGER PRIMARY KEY CHECK(one=1), jid TEXT NOT NULL, password BLOB NOT NULL, host TEXT NOT NULL, port INTEGER NOT NULL, certificate TEXT NOT NULL, resource TEXT NOT NULL)")
      execSQL("CREATE TABLE peers(id INTEGER PRIMARY KEY, jid TEXT NOT NULL UNIQUE, name TEXT NOT NULL DEFAULT '', in_roster INTEGER NOT NULL DEFAULT 0, subscribed INTEGER NOT NULL DEFAULT 0, asks INTEGER NOT NULL DEFAULT 0, last_seen INTEGER NOT NULL DEFAULT 0)")
      execSQL("CREATE TABLE chats(id INTEGER PRIMARY KEY REFERENCES peers(id), read_in INTEGER NOT NULL DEFAULT 0, read_out INTEGER NOT NULL DEFAULT 0, marked INTEGER NOT NULL DEFAULT 0, pinned INTEGER NOT NULL DEFAULT 0, draft TEXT NOT NULL DEFAULT '', draft_date INTEGER NOT NULL DEFAULT 0, default_mute INTEGER NOT NULL DEFAULT 1, mute_until INTEGER NOT NULL DEFAULT 0, listed INTEGER NOT NULL DEFAULT 0)")
      // encryption і device потрібні для OMEMO: 0 означає відкритий текст
      execSQL("CREATE TABLE messages(chat_id INTEGER NOT NULL, id INTEGER NOT NULL, stanza_id TEXT NOT NULL, outgoing INTEGER NOT NULL, state INTEGER NOT NULL, date INTEGER NOT NULL, text TEXT NOT NULL, error TEXT NOT NULL DEFAULT '', notification_id INTEGER NOT NULL DEFAULT 0, encryption INTEGER NOT NULL DEFAULT 0, device INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(chat_id, id)) WITHOUT ROWID")
      execSQL("CREATE INDEX messages_stanza ON messages(stanza_id)")
      execSQL("CREATE INDEX messages_pending ON messages(id) WHERE state=$PENDING")
      execSQL("CREATE INDEX messages_notified ON messages(notification_id) WHERE notification_id<>0")
      execSQL("CREATE TABLE options(name TEXT PRIMARY KEY, value TEXT NOT NULL)")
      version = 1
    }
    if (version < 2) inTransaction {
      execSQL("ALTER TABLE messages ADD COLUMN archive_id TEXT NOT NULL DEFAULT ''")
      execSQL("ALTER TABLE messages ADD COLUMN delivered INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE messages ADD COLUMN markable INTEGER NOT NULL DEFAULT 0")
      execSQL("CREATE INDEX messages_archive ON messages(archive_id) WHERE archive_id<>''")
      execSQL("ALTER TABLE chats ADD COLUMN read_sent INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE chats ADD COLUMN archive_first TEXT NOT NULL DEFAULT ''")
      execSQL("ALTER TABLE chats ADD COLUMN archive_done INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE chats ADD COLUMN cleared INTEGER NOT NULL DEFAULT 0")
      execSQL("UPDATE chats SET read_sent=read_in")
      // Видалені на пристрої повідомлення лишаються в архіві сервера і не повинні повертатися
      execSQL("CREATE TABLE deleted(chat_id INTEGER NOT NULL, stanza_id TEXT NOT NULL, archive_id TEXT NOT NULL, PRIMARY KEY(chat_id, stanza_id, archive_id)) WITHOUT ROWID")
      version = 2
    }
    if (version < 3) inTransaction {
      execSQL("ALTER TABLE peers ADD COLUMN kind INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE peers ADD COLUMN nick TEXT NOT NULL DEFAULT ''")
      execSQL("ALTER TABLE peers ADD COLUMN avatar TEXT NOT NULL DEFAULT ''")
      execSQL("CREATE TABLE rooms(id INTEGER PRIMARY KEY REFERENCES peers(id), nick TEXT NOT NULL, password TEXT NOT NULL DEFAULT '', wanted INTEGER NOT NULL DEFAULT 1, bookmarked INTEGER NOT NULL DEFAULT 0, affiliation TEXT NOT NULL DEFAULT 'NONE', description TEXT NOT NULL DEFAULT '', archive_last TEXT NOT NULL DEFAULT '', has_archive INTEGER NOT NULL DEFAULT 0)")
      execSQL("CREATE TABLE files(id INTEGER PRIMARY KEY AUTOINCREMENT, url TEXT NOT NULL, path TEXT NOT NULL, size INTEGER NOT NULL, name TEXT NOT NULL, mime TEXT NOT NULL)")
      execSQL("CREATE INDEX files_url ON files(url) WHERE url<>''")
      execSQL("ALTER TABLE messages ADD COLUMN sender INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE messages ADD COLUMN service INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE messages ADD COLUMN kind TEXT NOT NULL DEFAULT ''")
      execSQL("ALTER TABLE messages ADD COLUMN file INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE messages ADD COLUMN media TEXT NOT NULL DEFAULT ''")
      execSQL("CREATE INDEX messages_kind ON messages(chat_id, kind, id) WHERE kind<>''")
      execSQL("CREATE INDEX messages_file ON messages(file) WHERE file<>0")
      version = 3
    }
  }

  private inline fun <T> SQLiteDatabase.inTransaction(block: () -> T): T {
    beginTransaction()
    try {
      return block().also { setTransactionSuccessful() }
    } finally {
      endTransaction()
    }
  }

  fun <T> transaction(block: () -> T): T = db.inTransaction(block)

  fun close() = db.close()

  fun delete() {
    db.close()
    SQLiteDatabase.deleteDatabase(file)
  }

  private fun <T> list(sql: String, vararg args: Any, map: (Cursor) -> T): List<T> =
    db.rawQuery(sql, args.map { it.toString() }.toTypedArray()).use { c ->
      ArrayList<T>(c.count).apply { while (c.moveToNext()) add(map(c)) }
    }

  private fun <T> one(sql: String, vararg args: Any, map: (Cursor) -> T): T? = list(sql, *args, map = map).firstOrNull()
  private fun run(sql: String, vararg args: Any) = db.execSQL(sql, args)

  // Обліковий запис

  fun account() = one("SELECT jid,password,host,port,certificate,resource FROM account") {
    AccountRow(it.getString(0), it.getBlob(1), it.getString(2), it.getInt(3), it.getString(4), it.getString(5))
  }

  fun saveAccount(a: AccountRow) {
    db.insertWithOnConflict("account", null, ContentValues().apply {
      put("one", 1); put("jid", a.jid); put("password", a.password); put("host", a.host); put("port", a.port)
      put("certificate", a.certificate); put("resource", a.resource)
    }, SQLiteDatabase.CONFLICT_REPLACE)
  }

  fun option(name: String) = one("SELECT value FROM options WHERE name=?", name) { it.getString(0) }
  fun setOption(name: String, value: String) = run("INSERT OR REPLACE INTO options VALUES(?,?)", name, value)

  // Співрозмовники

  private fun peerOf(c: Cursor) = PeerRow(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) != 0, c.getInt(4) != 0, c.getInt(5) != 0, c.getInt(6), c.getInt(7), c.getString(8), c.getString(9))

  fun peers() = list("SELECT $PEER FROM peers ORDER BY id", map = ::peerOf)
  fun peer(id: Long) = one("SELECT $PEER FROM peers WHERE id=?", id, map = ::peerOf)
  fun peer(jid: String) = one("SELECT $PEER FROM peers WHERE jid=?", jid, map = ::peerOf)

  /** Номер для адреси; створюється один раз і більше не змінюється. */
  fun ensurePeer(jid: String, kind: Int = PERSON): PeerRow {
    peer(jid)?.let {
      if (kind != ROOM || it.isRoom) return it
      // Адресу вважали людиною, доки сервер не повідомив, що це кімната
      run("UPDATE peers SET jid=jid||' ' WHERE id=?", it.id)
      run("UPDATE chats SET listed=0 WHERE id=?", it.id)
    }
    val last = one("SELECT MAX(CASE WHEN id>0 THEN id ELSE $PEOPLE-id END) FROM peers") { if (it.isNull(0)) 0L else it.getLong(0) } ?: 0L
    val next = if (last == 0L) firstPeerId(jid) else last + 1
    val id = if (kind == ROOM) PEOPLE - next else next
    run("INSERT INTO peers(id,jid,kind) VALUES(?,?,?)", id, jid, kind)
    return peer(id)!!
  }

  fun setName(id: Long, name: String) = run("UPDATE peers SET name=? WHERE id=?", name, id)
  fun setNick(id: Long, nick: String) = run("UPDATE peers SET nick=? WHERE id=?", nick, id)
  fun setAvatar(id: Long, avatar: String) = run("UPDATE peers SET avatar=? WHERE id=?", avatar, id)

  // Кімнати

  private fun roomOf(c: Cursor) = RoomRow(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) != 0, c.getInt(4) != 0,
    Rank.valueOf(c.getString(5)), c.getString(6), c.getString(7), c.getInt(8) != 0)

  fun rooms() = list("SELECT $ROOM_COLUMNS FROM rooms", map = ::roomOf)
  fun room(id: Long) = one("SELECT $ROOM_COLUMNS FROM rooms WHERE id=?", id, map = ::roomOf)
  fun createRoom(id: Long, nick: String) = run("INSERT OR IGNORE INTO rooms(id,nick) VALUES(?,?)", id, nick)
  fun setRoomNick(id: Long, nick: String) = run("UPDATE rooms SET nick=? WHERE id=?", nick, id)
  fun setRoomPassword(id: Long, password: String) = run("UPDATE rooms SET password=? WHERE id=?", password, id)
  fun setRoomWanted(id: Long, wanted: Boolean) = run("UPDATE rooms SET wanted=? WHERE id=?", wanted.int, id)
  fun setRoomBookmarked(id: Long, bookmarked: Boolean) = run("UPDATE rooms SET bookmarked=? WHERE id=?", bookmarked.int, id)
  fun setRoomAffiliation(id: Long, rank: Rank) = run("UPDATE rooms SET affiliation=? WHERE id=?", rank.name, id)
  fun setRoomDescription(id: Long, text: String) = run("UPDATE rooms SET description=? WHERE id=?", text, id)
  fun setRoomArchive(id: Long, last: String) = run("UPDATE rooms SET archive_last=? WHERE id=?", last, id)
  fun setRoomHasArchive(id: Long, has: Boolean) = run("UPDATE rooms SET has_archive=? WHERE id=?", has.int, id)

  // Файли

  private fun fileOf(c: Cursor) = FileRow(c.getInt(0), c.getString(1), c.getString(2), c.getLong(3), c.getString(4), c.getString(5))
  fun file(id: Int) = one("SELECT id,url,path,size,name,mime FROM files WHERE id=?", id, map = ::fileOf)
  fun fileByUrl(url: String) = one("SELECT id,url,path,size,name,mime FROM files WHERE url=? AND url<>''", url, map = ::fileOf)
  fun addFile(url: String, path: String, size: Long, name: String, mime: String): FileRow {
    val id = db.insertOrThrow("files", null, ContentValues().apply {
      put("url", url); put("path", path); put("size", size); put("name", name); put("mime", mime)
    })
    return file(id.toInt())!!
  }
  fun setFilePath(id: Int, path: String, size: Long) = run("UPDATE files SET path=?, size=? WHERE id=?", path, size, id)
  fun setFileUrl(id: Int, url: String) = run("UPDATE files SET url=? WHERE id=?", url, id)
  fun setFileType(id: Int, name: String, mime: String) = run("UPDATE files SET name=?, mime=? WHERE id=?", name, mime, id)
  fun deleteFile(id: Int) = run("DELETE FROM files WHERE id=?", id)
  fun messagesWithFile(id: Int) = list("SELECT $MESSAGE FROM messages WHERE file=?", id, map = ::messageOf)

  fun setRoster(id: Long, name: String, inRoster: Boolean, subscribed: Boolean) =
    run("UPDATE peers SET name=?, in_roster=?, subscribed=? WHERE id=?", name, inRoster.int, subscribed.int, id)

  fun setAsksSubscription(id: Long, asks: Boolean) = run("UPDATE peers SET asks=? WHERE id=?", asks.int, id)
  fun setLastSeen(id: Long, time: Int) = run("UPDATE peers SET last_seen=? WHERE id=?", time, id)

  // Чати

  private fun chatOf(c: Cursor) = ChatRow(
    c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3), c.getInt(4) != 0, c.getInt(5), c.getString(6), c.getInt(7),
    c.getInt(8) != 0, c.getLong(9), c.getInt(10) != 0, c.getLong(11), c.getString(12), c.getInt(13) != 0, c.getLong(14),
  )

  fun chats() = list("SELECT $CHAT FROM chats", map = ::chatOf)
  fun chat(id: Long) = one("SELECT $CHAT FROM chats WHERE id=?", id, map = ::chatOf)
  fun createChat(id: Long) = run("INSERT OR IGNORE INTO chats(id) VALUES(?)", id)
  fun setListed(id: Long, listed: Boolean) = run("UPDATE chats SET listed=? WHERE id=?", listed.int, id)
  fun setReadInbox(id: Long, messageId: Long) = run("UPDATE chats SET read_in=MAX(read_in,?), marked=0 WHERE id=?", messageId, id)
  /** Для історії з архіву: не знімає ручну позначку «непрочитане» і нічого не повідомляє співрозмовникові. */
  fun setReadSilently(id: Long, messageId: Long) = run("UPDATE chats SET read_in=MAX(read_in,?), read_sent=MAX(read_sent,?) WHERE id=?", messageId, messageId, id)
  fun setReadSent(id: Long, messageId: Long) = run("UPDATE chats SET read_sent=MAX(read_sent,?) WHERE id=?", messageId, id)
  fun setReadOutbox(id: Long, messageId: Long) = run("UPDATE chats SET read_out=MAX(read_out,?) WHERE id=?", messageId, id)
  fun setArchiveFirst(id: Long, archiveId: String) = run("UPDATE chats SET archive_first=? WHERE id=?", archiveId, id)
  fun setArchiveDone(id: Long) = run("UPDATE chats SET archive_done=1 WHERE id=?", id)
  fun setMarkedUnread(id: Long, marked: Boolean) = run("UPDATE chats SET marked=? WHERE id=?", marked.int, id)
  fun setPinned(id: Long, pinned: Int) = run("UPDATE chats SET pinned=? WHERE id=?", pinned, id)
  fun setDraft(id: Long, text: String, date: Int) = run("UPDATE chats SET draft=?, draft_date=? WHERE id=?", text, date, id)
  fun setMute(id: Long, useDefault: Boolean, until: Long) = run("UPDATE chats SET default_mute=?, mute_until=? WHERE id=?", useDefault.int, until, id)

  // Повідомлення

  private fun messageOf(c: Cursor) = MessageRow(
    c.getLong(0), c.getLong(1), c.getString(2), c.getInt(3) != 0, c.getInt(4), c.getInt(5), c.getString(6), c.getString(7), c.getInt(8),
    c.getString(9), c.getInt(10) != 0, c.getInt(11) != 0,
    c.getLong(12), Media.fromJson(c.getString(13)), c.getInt(14) != 0,
  )

  /** Додає повідомлення і повертає його; номер підбирається вільний, від часу [millis] уперед або, з [backwards], назад. */
  fun addMessage(chatId: Long, millis: Long, stanzaId: String, outgoing: Boolean, state: Int, text: String, notificationId: Int = 0, date: Int = (millis / 1000).toInt(), archiveId: String = "", markable: Boolean = false, backwards: Boolean = false, sender: Long = 0, media: Media? = null, service: Boolean = false): MessageRow {
    var time = millis
    while (one("SELECT 1 FROM messages WHERE chat_id=? AND id BETWEEN ? AND ?", chatId, time shl 20, (time shl 20) + 1) { 1 } != null) time += if (backwards) -1 else 1
    val id = (time shl 20) or (if (state == PENDING) 1L else 0L)
    db.insertOrThrow("messages", null, ContentValues().apply {
      put("chat_id", chatId); put("id", id); put("stanza_id", stanzaId); put("outgoing", outgoing.int); put("state", state)
      put("date", date); put("text", text); put("notification_id", notificationId)
      put("archive_id", archiveId); put("markable", markable.int); put("sender", sender); put("service", service.int)
      put("kind", media?.kind?.name.orEmpty()); put("file", media?.file ?: 0); put("media", media?.toJson().orEmpty())
    })
    return message(chatId, id)!!
  }

  fun message(chatId: Long, id: Long) = one("SELECT $MESSAGE FROM messages WHERE chat_id=? AND id=?", chatId, id, map = ::messageOf)

  /** Те саме повідомлення, отримане іншим шляхом. Деякі клієнти повторюють stanzaId, тому порівнюється і текст. */
  fun same(chatId: Long, outgoing: Boolean, m: ChatMessage): MessageRow? {
    if (m.archiveId.isNotEmpty()) {
      one("SELECT $MESSAGE FROM messages WHERE archive_id=? AND archive_id<>'' AND chat_id=?", m.archiveId, chatId, map = ::messageOf)?.let { return it }
    }
    if (m.stanzaId.isEmpty()) return null
    return one("SELECT $MESSAGE FROM messages WHERE stanza_id=? AND chat_id=? AND outgoing=? AND text=?", m.stanzaId, chatId, outgoing.int, m.body, map = ::messageOf)
  }

  fun isDeleted(chatId: Long, m: ChatMessage) =
    (m.archiveId.isNotEmpty() && one("SELECT 1 FROM deleted WHERE chat_id=? AND archive_id=?", chatId, m.archiveId) { 1 } != null) ||
      (m.stanzaId.isNotEmpty() && one("SELECT 1 FROM deleted WHERE chat_id=? AND stanza_id=? AND (archive_id='' OR ?='')", chatId, m.stanzaId, m.archiveId) { 1 } != null)

  fun setArchiveId(m: MessageRow, archiveId: String) = run("UPDATE messages SET archive_id=? WHERE chat_id=? AND id=?", archiveId, m.chatId, m.id)
  fun setText(m: MessageRow, text: String) = run("UPDATE messages SET text=? WHERE chat_id=? AND id=?", text, m.chatId, m.id)
  fun setMedia(m: MessageRow, media: Media) =
    run("UPDATE messages SET kind=?, file=?, media=? WHERE chat_id=? AND id=?", media.kind.name, media.file, media.toJson(), m.chatId, m.id)
  fun mediaMessages(chatId: Long) = list("SELECT $MESSAGE FROM messages WHERE chat_id=? AND kind<>''", chatId, map = ::messageOf)
  fun setDelivered(m: MessageRow) = run("UPDATE messages SET delivered=1 WHERE chat_id=? AND id=?", m.chatId, m.id)
  fun byStanza(chatId: Long, outgoing: Boolean, stanzaId: String) =
    one("SELECT $MESSAGE FROM messages WHERE stanza_id=? AND chat_id=? AND outgoing=? ORDER BY id DESC", stanzaId, chatId, outgoing.int, map = ::messageOf)
  fun firstUnread(chatId: Long) =
    one("SELECT m.id FROM messages m JOIN chats c ON c.id=m.chat_id WHERE m.chat_id=? AND m.outgoing=0 AND m.id>c.read_in ORDER BY m.id LIMIT 1", chatId) { it.getLong(0) }
  /** Останнє прочитане повідомлення, про яке співрозмовник просив повідомити. */
  fun lastMarkable(chatId: Long, after: Long, upTo: Long) =
    one("SELECT $MESSAGE FROM messages WHERE chat_id=? AND id>? AND id<=? AND outgoing=0 AND markable=1 AND stanza_id<>'' ORDER BY id DESC LIMIT 1", chatId, after, upTo, map = ::messageOf)
  /** Найстаріше в чаті повідомлення, місце якого в архіві відоме. */
  fun oldestArchived(chatId: Long) = one("SELECT id FROM messages WHERE chat_id=? AND archive_id<>'' ORDER BY id LIMIT 1", chatId) { it.getLong(0) }
  fun newestArchived(chatId: Long) = one("SELECT id FROM messages WHERE chat_id=? AND archive_id<>'' ORDER BY id DESC LIMIT 1", chatId) { it.getLong(0) }
  /** Найновіші такі повідомлення для кожного чату. */
  fun newestArchived() = list("SELECT chat_id,MAX(id) FROM messages WHERE archive_id<>'' AND chat_id>0 GROUP BY chat_id") { it.getLong(0) to it.getLong(1) }.toMap()
  /** Час найновішого повідомлення, яке точно бачив сервер. */
  fun newestMillis() = one("SELECT MAX(id) FROM messages WHERE state=$DONE AND service=0 AND chat_id>0") { if (it.isNull(0)) 0L else it.getLong(0) shr 20 } ?: 0L
  fun outgoing(stanzaId: String) = one("SELECT $MESSAGE FROM messages WHERE stanza_id=? AND outgoing=1", stanzaId, map = ::messageOf)
  fun pending() = list("SELECT $MESSAGE FROM messages WHERE state=$PENDING ORDER BY id", map = ::messageOf)
  fun lastMessage(chatId: Long) = one("SELECT $MESSAGE FROM messages WHERE chat_id=? ORDER BY id DESC LIMIT 1", chatId, map = ::messageOf)

  /** Нові спершу. Без [offset] саме повідомлення [from] не входить; -1 додає його, менші значення додають новіші. */
  fun history(chatId: Long, from: Long, offset: Int, limit: Int, query: String = "", kinds: List<Media.Kind> = emptyList()): List<MessageRow> {
    val only = if (kinds.isEmpty()) "" else " AND kind IN (${kinds.joinToString { "'$it'" }})"
    val start = if (from <= 0) Long.MAX_VALUE else from
    val newer = if (offset >= 0) emptyList() else
      find("chat_id=? AND id>=?$only ORDER BY id", query, 0, -offset, chatId, start).asReversed()
    // Зайві найновіші відкидаються, щоб сторінка починалась точно на |offset| вище від from
    val older = find("chat_id=? AND id<?$only ORDER BY id DESC", query, maxOf(offset, 0), limit - newer.size, chatId, start)
    return (newer + older).take(limit)
  }

  /** Пошук у всіх чатах, нові спершу; продовжується після повідомлення [after]. */
  fun searchAll(query: String, after: Pair<Long, Long>?, minDate: Int, maxDate: Int, limit: Int): List<MessageRow> {
    val (id, chatId) = after ?: (Long.MAX_VALUE to Long.MAX_VALUE)
    return find(
      "(id<? OR (id=? AND chat_id<?)) AND date>=? AND date<=? ORDER BY id DESC, chat_id DESC",
      query, 0, limit, id, id, chatId, minDate, if (maxDate > 0) maxDate else Int.MAX_VALUE
    )
  }

  /** Порівнює текст у Kotlin: SQLite без ICU не зводить регістр кирилиці. */
  private fun find(where: String, query: String, skip: Int, limit: Int, vararg args: Any): List<MessageRow> {
    if (limit <= 0) return emptyList()
    if (query.isEmpty()) return list("SELECT $MESSAGE FROM messages WHERE $where LIMIT ? OFFSET ?", *args, limit, skip, map = ::messageOf)
    val found = ArrayList<MessageRow>()
    var left = skip
    db.rawQuery("SELECT $MESSAGE FROM messages WHERE $where", args.map { it.toString() }.toTypedArray()).use { c ->
      while (found.size < limit && c.moveToNext()) {
        val row = messageOf(c)
        val text = if (row.media != null) file(row.media.file)?.name.orEmpty() else row.text
        if (text.contains(query, ignoreCase = true) && left-- <= 0) found += row
      }
    }
    return found
  }

  fun countMedia(chatId: Long, kinds: List<Media.Kind>) =
    one("SELECT COUNT(*) FROM messages WHERE chat_id=? AND kind IN (${kinds.joinToString { "'$it'" }})", chatId) { it.getInt(0) } ?: 0
  fun countMessages(chatId: Long) = one("SELECT COUNT(*) FROM messages WHERE chat_id=?", chatId) { it.getInt(0) } ?: 0

  /** Сервер прийняв повідомлення: молодший біт номера знімається. */
  fun markSent(m: MessageRow): MessageRow {
    val id = m.id and 1L.inv()
    run("UPDATE messages SET state=$DONE, error='', id=? WHERE chat_id=? AND id=?", id, m.chatId, m.id)
    return message(m.chatId, id)!!
  }

  fun markFailed(m: MessageRow, error: String): MessageRow {
    run("UPDATE messages SET state=$FAILED, error=? WHERE chat_id=? AND id=?", error, m.chatId, m.id)
    return message(m.chatId, m.id)!!
  }

  fun deleteMessage(chatId: Long, id: Long) {
    run("INSERT OR IGNORE INTO deleted SELECT chat_id,stanza_id,archive_id FROM messages WHERE chat_id=? AND id=? AND (stanza_id<>'' OR archive_id<>'')", chatId, id)
    run("DELETE FROM messages WHERE chat_id=? AND id=?", chatId, id)
  }
  fun clearHistory(chatId: Long): LongArray {
    val ids = list("SELECT id FROM messages WHERE chat_id=?", chatId) { it.getLong(0) }.toLongArray()
    run("UPDATE chats SET cleared=MAX(cleared,?), archive_done=1 WHERE id=?", (ids.maxOrNull() ?: 0L) shr 20, chatId)
    run("DELETE FROM messages WHERE chat_id=?", chatId)
    return ids
  }

  // Сповіщення: номер групи збігається з порядковим номером чату, тож переживає перезапуск

  fun nextNotificationId(): Int {
    val next = (option("notification_id")?.toIntOrNull() ?: 0) + 1
    setOption("notification_id", next.toString())
    return next
  }

  fun notified(chatId: Long) = list("SELECT $MESSAGE FROM messages WHERE chat_id=? AND notification_id<>0 ORDER BY notification_id", chatId, map = ::messageOf)
  fun notifiedChats() = list("SELECT DISTINCT chat_id FROM messages WHERE notification_id<>0") { it.getLong(0) }

  /** Прибирає сповіщення до [upTo] включно і повертає номери прибраних. */
  fun clearNotifications(chatId: Long, upTo: Int): IntArray {
    val ids = list("SELECT notification_id FROM messages WHERE chat_id=? AND notification_id BETWEEN 1 AND ? ORDER BY 1", chatId, upTo) { it.getInt(0) }
    if (ids.isNotEmpty()) run("UPDATE messages SET notification_id=0 WHERE chat_id=? AND notification_id BETWEEN 1 AND ?", chatId, upTo)
    return ids.toIntArray()
  }

  fun clearNotification(chatId: Long, notificationId: Int) =
    run("UPDATE messages SET notification_id=0 WHERE chat_id=? AND notification_id=?", chatId, notificationId)

  companion object {
    const val DONE = 0
    const val PENDING = 1
    const val FAILED = 2

    const val PERSON = 0
    const val ROOM = 1
    /** Учасник кімнати, справжньої адреси якого вона не показує. */
    const val OCCUPANT = 2

    /** Номери людей лежать вище за цю межу, а кімнати мають від'ємні: так інтерфейс розрізняє особисті чати й групи. */
    const val PEOPLE = 1L shl 39

    private const val PEER = "id,jid,name,in_roster,subscribed,asks,last_seen,kind,nick,avatar"
    private const val ROOM_COLUMNS = "id,nick,password,wanted,bookmarked,affiliation,description,archive_last,has_archive"
    private const val CHAT = "id,read_in,read_out,(SELECT COUNT(*) FROM messages m WHERE m.chat_id=chats.id AND m.outgoing=0 AND m.id>chats.read_in),marked,pinned,draft,draft_date,default_mute,mute_until,listed,read_sent,archive_first,archive_done,cleared"
    private const val MESSAGE = "chat_id,id,stanza_id,outgoing,state,date,text,error,notification_id,archive_id,delivered,markable,sender,media,service"

    private val Boolean.int get() = if (this) 1 else 0

    /**
     * Перший номер у базі належить власній адресі. Він залежить від неї, щоб кілька облікових записів не мали
     * однакових номерів, і лежить вище за всі справжні номери Telegram, частина яких вшита в інтерфейс.
     */
    fun firstPeerId(jid: String): Long {
      val hash = CRC32().apply { update(jid.toByteArray()) }.value and 0x7ffff
      return PEOPLE or (hash shl 20) or 1L
    }
  }
}
