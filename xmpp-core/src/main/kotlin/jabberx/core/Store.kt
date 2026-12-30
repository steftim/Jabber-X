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

  private fun peerOf(c: Cursor) = PeerRow(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) != 0, c.getInt(4) != 0, c.getInt(5) != 0, c.getInt(6))

  fun peers() = list("SELECT $PEER FROM peers ORDER BY id", map = ::peerOf)
  fun peer(id: Long) = one("SELECT $PEER FROM peers WHERE id=?", id, map = ::peerOf)
  fun peer(jid: String) = one("SELECT $PEER FROM peers WHERE jid=?", jid, map = ::peerOf)

  /** Номер для адреси; створюється один раз і більше не змінюється. */
  fun ensurePeer(jid: String): PeerRow {
    peer(jid)?.let { return it }
    val last = one("SELECT MAX(id) FROM peers") { if (it.isNull(0)) 0L else it.getLong(0) } ?: 0L
    val id = if (last == 0L) firstPeerId(jid) else last + 1
    run("INSERT INTO peers(id,jid) VALUES(?,?)", id, jid)
    return peer(id)!!
  }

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
  )

  /** Додає повідомлення і повертає його; номер підбирається вільний, від часу [millis] уперед або, з [backwards], назад. */
  fun addMessage(chatId: Long, millis: Long, stanzaId: String, outgoing: Boolean, state: Int, text: String, notificationId: Int = 0, date: Int = (millis / 1000).toInt(), archiveId: String = "", markable: Boolean = false, backwards: Boolean = false): MessageRow {
    var time = millis
    while (one("SELECT 1 FROM messages WHERE chat_id=? AND id BETWEEN ? AND ?", chatId, time shl 20, (time shl 20) + 1) { 1 } != null) time += if (backwards) -1 else 1
    val id = (time shl 20) or (if (state == PENDING) 1L else 0L)
    db.insertOrThrow("messages", null, ContentValues().apply {
      put("chat_id", chatId); put("id", id); put("stanza_id", stanzaId); put("outgoing", outgoing.int); put("state", state)
      put("date", date); put("text", text); put("notification_id", notificationId)
      put("archive_id", archiveId); put("markable", markable.int)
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
  /** Найновіші такі повідомлення для кожного чату. */
  fun newestArchived() = list("SELECT chat_id,MAX(id) FROM messages WHERE archive_id<>'' GROUP BY chat_id") { it.getLong(0) to it.getLong(1) }.toMap()
  /** Час найновішого повідомлення, яке точно бачив сервер. */
  fun newestMillis() = one("SELECT MAX(id) FROM messages WHERE state=$DONE") { if (it.isNull(0)) 0L else it.getLong(0) shr 20 } ?: 0L
  fun outgoing(stanzaId: String) = one("SELECT $MESSAGE FROM messages WHERE stanza_id=? AND outgoing=1", stanzaId, map = ::messageOf)
  fun pending() = list("SELECT $MESSAGE FROM messages WHERE state=$PENDING ORDER BY id", map = ::messageOf)
  fun lastMessage(chatId: Long) = one("SELECT $MESSAGE FROM messages WHERE chat_id=? ORDER BY id DESC LIMIT 1", chatId, map = ::messageOf)

  /** Нові спершу. Без [offset] саме повідомлення [from] не входить; -1 додає його, менші значення додають новіші. */
  fun history(chatId: Long, from: Long, offset: Int, limit: Int, query: String = ""): List<MessageRow> {
    val start = if (from <= 0) Long.MAX_VALUE else from
    val newer = if (offset >= 0) emptyList() else
      find("chat_id=? AND id>=? ORDER BY id", query, 0, -offset, chatId, start).asReversed()
    // Зайві найновіші відкидаються, щоб сторінка починалась точно на |offset| вище від from
    val older = find("chat_id=? AND id<? ORDER BY id DESC", query, maxOf(offset, 0), limit - newer.size, chatId, start)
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
        if (row.text.contains(query, ignoreCase = true) && left-- <= 0) found += row
      }
    }
    return found
  }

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

    private const val PEER = "id,jid,name,in_roster,subscribed,asks,last_seen"
    private const val CHAT = "id,read_in,read_out,(SELECT COUNT(*) FROM messages m WHERE m.chat_id=chats.id AND m.outgoing=0 AND m.id>chats.read_in),marked,pinned,draft,draft_date,default_mute,mute_until,listed,read_sent,archive_first,archive_done,cleared"
    private const val MESSAGE = "chat_id,id,stanza_id,outgoing,state,date,text,error,notification_id,archive_id,delivered,markable"

    private val Boolean.int get() = if (this) 1 else 0

    /**
     * Перший номер у базі належить власній адресі. Він залежить від неї, щоб кілька облікових записів не мали
     * однакових номерів, і лежить вище за всі справжні номери Telegram, частина яких вшита в інтерфейс.
     */
    fun firstPeerId(jid: String): Long {
      val hash = CRC32().apply { update(jid.toByteArray()) }.value and 0x7ffff
      return (1L shl 39) or (hash shl 20) or 1L
    }
  }
}
