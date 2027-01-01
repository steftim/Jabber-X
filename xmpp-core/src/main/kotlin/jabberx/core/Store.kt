package jabberx.core

import org.drinkless.tdlib.TdApi
import android.util.Base64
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
  val isChannel get() = Store.isChannel(id)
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
  /** Шифрування: 1 увімкнено, 0 вимкнено користувачем, -1 ще не вирішено. */
  val encryption: Int,
  /** Чи показувати текст у сповіщеннях; власний вибір діє, коли [useDefaultPreview] вимкнено. */
  val useDefaultPreview: Boolean, val showPreview: Boolean,
)

class KeptRow(val id: Int, val chatId: Long, val messageId: Long, val sender: String, val text: String, val file: Int, val isDeleted: Boolean, val date: Int)

class MessageRow(
  val chatId: Long, val id: Long, val stanzaId: String, val outgoing: Boolean, val state: Int, val date: Int,
  val text: String, val error: String, val notificationId: Int,
  val archiveId: String, val delivered: Boolean, val markable: Boolean,
  /** Автор у кімнаті; 0 в особистому чаті. */
  val sender: Long,
  val media: Media?,
  /** Не повідомлення людини, а подія, яку показує сам застосунок. */
  val service: Boolean,
  /** Час останнього виправлення або 0. */
  val editMillis: Long = 0,
  /** На яке повідомлення це відповідь; саме воно може бути й не завантаженим. */
  val replyId: String = "", val replyTo: String = "", val quote: String = "",
  val occupant: String = "",
  val isPlain: Boolean = false,
  /** Чим зашифровано: Omemo.OFF, ON або PQ. */
  val encryption: Int = 0,
  /** Ключ особистості, яким підписано повідомлення PQ-OMEMO2: змінити його може лише власник того самого ключа. */
  val signer: String = "",
) {
  val isEncrypted get() = encryption != 0
}

/** Власний ключ PQ-OMEMO2: [record] таємний, решту опубліковано. */
class PqKeyRow(val kind: Store.PqKind, val id: Int, val record: ByteArray, val key: ByteArray, val signature: ByteArray, val millis: Long)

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
    if (version < 4) inTransaction {
      for (c in listOf("edited INTEGER NOT NULL DEFAULT 0", "reply_id TEXT NOT NULL DEFAULT ''", "reply_to TEXT NOT NULL DEFAULT ''",
        "quote TEXT NOT NULL DEFAULT ''", "occupant TEXT NOT NULL DEFAULT ''", "plain INTEGER NOT NULL DEFAULT 0")) execSQL("ALTER TABLE messages ADD COLUMN $c")
      // Реакції посилаються на номер зі станзи, тож можуть з'явитися раніше за саме повідомлення
      execSQL("CREATE TABLE reactions(chat_id INTEGER NOT NULL, target TEXT NOT NULL, sender INTEGER NOT NULL, emojis TEXT NOT NULL, millis INTEGER NOT NULL, PRIMARY KEY(chat_id, target, sender)) WITHOUT ROWID")
      // Виправлення має власний номер, і деякі клієнти далі посилаються на нього
      execSQL("CREATE TABLE aliases(chat_id INTEGER NOT NULL, alias TEXT NOT NULL, stanza_id TEXT NOT NULL, PRIMARY KEY(chat_id, alias)) WITHOUT ROWID")
      execSQL("CREATE INDEX aliases_stanza ON aliases(chat_id, stanza_id)")
      execSQL("CREATE TABLE waiting(chat_id INTEGER NOT NULL, target TEXT NOT NULL, retraction INTEGER NOT NULL, outgoing INTEGER NOT NULL, sender INTEGER NOT NULL, occupant TEXT NOT NULL, moderated INTEGER NOT NULL, millis INTEGER NOT NULL, text TEXT NOT NULL, media TEXT NOT NULL, plain INTEGER NOT NULL, aliases TEXT NOT NULL, PRIMARY KEY(chat_id, target, millis, sender, retraction)) WITHOUT ROWID")
      execSQL("CREATE TABLE outbox(chat_id INTEGER NOT NULL, kind TEXT NOT NULL, target TEXT NOT NULL, stanza_id TEXT NOT NULL, value TEXT NOT NULL, before TEXT NOT NULL, PRIMARY KEY(chat_id, kind, target))")
      version = 4
    }
    if (version < 5) inTransaction {
      // -1: вирішує загальне налаштування й підтримка в співрозмовника
      execSQL("ALTER TABLE chats ADD COLUMN encryption INTEGER NOT NULL DEFAULT -1")
      execSQL("CREATE TABLE omemo_prekeys(id INTEGER PRIMARY KEY, record BLOB NOT NULL, used INTEGER NOT NULL DEFAULT 0)")
      execSQL("CREATE TABLE omemo_signed(id INTEGER PRIMARY KEY, record BLOB NOT NULL, millis INTEGER NOT NULL)")
      execSQL("CREATE TABLE omemo_sessions(jid TEXT NOT NULL, device INTEGER NOT NULL, record BLOB NOT NULL, PRIMARY KEY(jid, device)) WITHOUT ROWID")
      execSQL("CREATE TABLE omemo_devices(jid TEXT NOT NULL, device INTEGER NOT NULL, identity BLOB, trust INTEGER NOT NULL DEFAULT 0, active INTEGER NOT NULL DEFAULT 1, seen INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(jid, device)) WITHOUT ROWID")
      version = 5
    }
    if (version < 6) inTransaction {
      // encryption: 1 означає OMEMO, 2 означає PQ-OMEMO2
      execSQL("ALTER TABLE messages ADD COLUMN signer TEXT NOT NULL DEFAULT ''")
      execSQL("ALTER TABLE waiting ADD COLUMN encryption INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE waiting ADD COLUMN signer TEXT NOT NULL DEFAULT ''")
      execSQL("ALTER TABLE reactions ADD COLUMN encryption INTEGER NOT NULL DEFAULT 0")
      execSQL("ALTER TABLE outbox ADD COLUMN encryption INTEGER NOT NULL DEFAULT 0")
      execSQL("CREATE TABLE pq_keys(id INTEGER PRIMARY KEY, kind TEXT NOT NULL, record BLOB NOT NULL, public BLOB NOT NULL, signature BLOB NOT NULL, millis INTEGER NOT NULL, used INTEGER NOT NULL DEFAULT 0)")
      execSQL("CREATE TABLE pq_sessions(jid TEXT NOT NULL, device INTEGER NOT NULL, record BLOB NOT NULL, PRIMARY KEY(jid, device)) WITHOUT ROWID")
      execSQL("CREATE TABLE pq_devices(jid TEXT NOT NULL, device INTEGER NOT NULL, identity BLOB, trust INTEGER NOT NULL DEFAULT 0, active INTEGER NOT NULL DEFAULT 1, seen INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(jid, device)) WITHOUT ROWID")
      // Постквантовий ключ, побачений разом із цим ключем особистості вперше, іншим уже не стане
      execSQL("CREATE TABLE pq_pins(jid TEXT NOT NULL, identity TEXT NOT NULL, key BLOB NOT NULL, PRIMARY KEY(jid, identity))")
      execSQL("CREATE TABLE pq_starts(kem INTEGER NOT NULL, signed INTEGER NOT NULL, base TEXT NOT NULL, PRIMARY KEY(kem, signed, base)) WITHOUT ROWID")
      version = 6
    }
    if (version < 7) inTransaction {
      execSQL("CREATE TABLE folders(id INTEGER PRIMARY KEY AUTOINCREMENT, place INTEGER NOT NULL, data TEXT NOT NULL)")
      version = 7
    }
    if (version < 8) inTransaction {
      // Закритий ключ OpenPGP лежить зашифрованим ключем пристрою, як і пароль
      execSQL("CREATE TABLE pgp_secret(one INTEGER PRIMARY KEY CHECK(one=1), record BLOB NOT NULL)")
      execSQL("CREATE TABLE pgp_keys(jid TEXT NOT NULL, device INTEGER NOT NULL, fingerprint TEXT NOT NULL, record BLOB NOT NULL, trust INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(jid, device)) WITHOUT ROWID")
      version = 8
    }
    if (version < 9) inTransaction {
      for (c in listOf("default_preview", "preview")) execSQL("ALTER TABLE chats ADD COLUMN $c INTEGER NOT NULL DEFAULT 1")
      version = 9
    }
    if (version < 10) inTransaction {
      // Пошук у всіх чатах іде від нових до старих, а очищення сховища шукає сусідні записи з тим самим файлом
      execSQL("CREATE INDEX messages_time ON messages(id, chat_id)")
      execSQL("CREATE INDEX files_path ON files(path)")
      version = 10
    }
    if (version < 11) inTransaction {
      // Ключі інших власних пристроїв, перенесені з резервних копій
      execSQL("CREATE TABLE omemo_old(device INTEGER NOT NULL, kind INTEGER NOT NULL, name TEXT NOT NULL, id INTEGER NOT NULL, record BLOB NOT NULL, PRIMARY KEY(device, kind, name, id)) WITHOUT ROWID")
      version = 11
    }
    if (version < 12) inTransaction {
      // До якого повідомлення дочитав кожен учасник групи
      execSQL("CREATE TABLE readers(chat_id INTEGER NOT NULL, sender INTEGER NOT NULL, upto INTEGER NOT NULL, millis INTEGER NOT NULL, PRIMARY KEY(chat_id, sender, upto)) WITHOUT ROWID")
      version = 12
    }
    if (version < 13) inTransaction {
      // Список веде сервер; копія потрібна, поки зв'язку немає
      execSQL("CREATE TABLE blocked(jid TEXT PRIMARY KEY) WITHOUT ROWID")
      version = 13
    }
    if (version < 14) inTransaction {
      // Копії видаленого й виправленого співрозмовниками, якщо людина їх увімкнула
      execSQL("CREATE TABLE kept(id INTEGER PRIMARY KEY AUTOINCREMENT, chat_id INTEGER NOT NULL, message_id INTEGER NOT NULL, sender TEXT NOT NULL, text TEXT NOT NULL, file INTEGER NOT NULL, deleted INTEGER NOT NULL, date INTEGER NOT NULL)")
      execSQL("CREATE INDEX kept_chat ON kept(chat_id, message_id)")
      version = 14
    }
    if (version < 15) inTransaction {
      execSQL("CREATE TABLE downloads(file INTEGER PRIMARY KEY, added INTEGER NOT NULL, completed INTEGER NOT NULL)")
      version = 15
    }
    if (version < 16) inTransaction {
      execSQL("CREATE TABLE gifs(file INTEGER PRIMARY KEY, width INTEGER NOT NULL, height INTEGER NOT NULL, seconds INTEGER NOT NULL, place INTEGER NOT NULL)")
      version = 16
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

  /** Як SQLite виконає запит; для тестів. */
  internal fun plan(sql: String) = list("EXPLAIN QUERY PLAN $sql") { it.getString(3) }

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

  // Папки чатів

  fun folders() = list("SELECT id, data FROM folders ORDER BY place, id") { it.getInt(0) to it.getString(1) }
  fun addFolder(place: Int, data: String) = db.insertOrThrow("folders", null, ContentValues().apply { put("place", place); put("data", data) }).toInt()
  fun setFolder(id: Int, data: String) = run("UPDATE folders SET data=? WHERE id=?", data, id)
  fun setFolderPlace(id: Int, place: Int) = run("UPDATE folders SET place=? WHERE id=?", place, id)
  fun deleteFolder(id: Int) = run("DELETE FROM folders WHERE id=?", id)

  // Співрозмовники

  private fun peerOf(c: Cursor) = PeerRow(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) != 0, c.getInt(4) != 0, c.getInt(5) != 0, c.getInt(6), c.getInt(7), c.getString(8), c.getString(9))

  fun peers() = list("SELECT $PEER FROM peers ORDER BY id", map = ::peerOf)
  fun peer(id: Long) = one("SELECT $PEER FROM peers WHERE id=?", id, map = ::peerOf)
  fun peer(jid: String) = one("SELECT $PEER FROM peers WHERE jid=?", jid, map = ::peerOf)

  /** Номер для адреси; створюється один раз і більше не змінюється. */
  fun ensurePeer(jid: String, kind: Int = PERSON, isChannel: Boolean = false): PeerRow {
    peer(jid)?.let {
      if (kind != ROOM || it.isRoom) return it
      // Адресу вважали людиною, доки сервер не повідомив, що це кімната
      release(it.id)
    }
    val last = one("SELECT MAX(CASE WHEN id>0 THEN id WHEN id<$CHANNELS THEN ${PEOPLE + CHANNELS}-id ELSE $PEOPLE-id END) FROM peers") { if (it.isNull(0)) 0L else it.getLong(0) } ?: 0L
    val next = if (last == 0L) firstPeerId(jid) else last + 1
    val id = if (isChannel) PEOPLE + CHANNELS - next else if (kind == ROOM) PEOPLE - next else next
    run("INSERT INTO peers(id,jid,kind) VALUES(?,?,?)", id, jid, kind)
    return peer(id)!!
  }

  /** Адреса отримає новий номер: вид чату визначається номером, а він не змінюється. */
  fun release(id: Long) {
    run("UPDATE peers SET jid=jid||' ' WHERE id=?", id)
    run("UPDATE chats SET listed=0 WHERE id=?", id)
  }

  fun setName(id: Long, name: String) = run("UPDATE peers SET name=? WHERE id=?", name, id)
  fun setNick(id: Long, nick: String) = run("UPDATE peers SET nick=? WHERE id=?", nick, id)
  fun setAvatar(id: Long, avatar: String) = run("UPDATE peers SET avatar=? WHERE id=?", avatar, id)

  fun blocked() = list("SELECT jid FROM blocked ORDER BY jid") { it.getString(0) }
  fun setBlocked(jids: Set<String>) = transaction {
    run("DELETE FROM blocked")
    for (jid in jids) run("INSERT INTO blocked VALUES(?)", jid)
  }

  // Кімнати

  private fun roomOf(c: Cursor) = RoomRow(c.getLong(0), c.getString(1), c.getString(2), c.getInt(3) != 0, c.getInt(4) != 0,
    Rank.valueOf(c.getString(5)), c.getString(6), c.getString(7), c.getInt(8) != 0)

  fun rooms() = list("SELECT $ROOM_COLUMNS FROM rooms", map = ::roomOf)
  fun room(id: Long) = one("SELECT $ROOM_COLUMNS FROM rooms WHERE id=?", id, map = ::roomOf)
  fun createRoom(id: Long, nick: String) = run("INSERT OR IGNORE INTO rooms(id,nick) VALUES(?,?)", id, nick)
  /** Знайдені на сервері кімнати, до яких так і не приєдналися. */
  fun forgetFound() = transaction {
    val ids = list("SELECT r.id FROM rooms r LEFT JOIN chats c ON c.id=r.id WHERE r.wanted=0 AND r.bookmarked=0 AND IFNULL(c.listed,0)=0 AND NOT EXISTS(SELECT 1 FROM messages m WHERE m.chat_id=r.id)") { it.getLong(0) }
    for (id in ids) for (table in listOf("rooms", "chats", "peers")) run("DELETE FROM $table WHERE id=?", id)
  }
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
  fun fileByPath(path: String) = one("SELECT id,url,path,size,name,mime FROM files WHERE path=?", path, map = ::fileOf)
  fun isPathShared(id: Int, path: String) = one("SELECT 1 FROM files WHERE path=? AND id<>?", path, id) { 1 } != null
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
  fun size() = file.length() + File(file.path + "-wal").length()
  /** Файли на пристрої, які можна завантажити знову; власник: чат першого повідомлення з файлом. */
  fun storedFiles() = list("SELECT f.id,f.url,f.path,f.size,coalesce(m.chat_id,0),coalesce(m.kind,'') FROM files f LEFT JOIN messages m ON m.file=f.id WHERE f.path<>'' AND f.url<>'' GROUP BY f.id") {
    StoredFile(it.getInt(0), it.getString(1), it.getString(2), it.getLong(3), it.getLong(4), it.getString(5))
  }
  // Список завантажень

  fun downloads() = list("SELECT file,added,completed FROM downloads ORDER BY max(added,completed) DESC, file DESC") { DownloadRow(it.getInt(0), it.getInt(1), it.getInt(2)) }
  fun download(id: Int) = one("SELECT file,added,completed FROM downloads WHERE file=?", id) { DownloadRow(it.getInt(0), it.getInt(1), it.getInt(2)) }
  fun setDownload(d: DownloadRow) = run("INSERT OR REPLACE INTO downloads(file,added,completed) VALUES(?,?,?)", d.file, d.added, d.completed)
  fun removeDownload(id: Int) = run("DELETE FROM downloads WHERE file=?", id)

  // Збережені GIF, найновіші першими
  fun gifs() = list("SELECT file,width,height,seconds FROM gifs ORDER BY place DESC") { GifRow(it.getInt(0), it.getInt(1), it.getInt(2), it.getInt(3)) }
  fun gif(file: Int) = one("SELECT file,width,height,seconds FROM gifs WHERE file=?", file) { GifRow(it.getInt(0), it.getInt(1), it.getInt(2), it.getInt(3)) }
  fun addGif(g: GifRow) = run("INSERT INTO gifs(file,width,height,seconds,place) VALUES(?,?,?,?,(SELECT coalesce(max(place),0)+1 FROM gifs))", g.file, g.width, g.height, g.seconds)
  fun touchGif(file: Int) = run("UPDATE gifs SET place=(SELECT max(place)+1 FROM gifs) WHERE file=?", file)
  fun removeGif(file: Int) = run("DELETE FROM gifs WHERE file=?", file)

  fun messagesWithFile(id: Int) = list("SELECT $MESSAGE FROM messages WHERE file=?", id, map = ::messageOf)

  fun setRoster(id: Long, name: String, inRoster: Boolean, subscribed: Boolean) =
    run("UPDATE peers SET name=?, in_roster=?, subscribed=? WHERE id=?", name, inRoster.int, subscribed.int, id)

  fun setAsksSubscription(id: Long, asks: Boolean) = run("UPDATE peers SET asks=? WHERE id=?", asks.int, id)
  fun setLastSeen(id: Long, time: Int) = run("UPDATE peers SET last_seen=? WHERE id=?", time, id)

  // Чати

  private fun chatOf(c: Cursor) = ChatRow(
    c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3), c.getInt(4) != 0, c.getInt(5), c.getString(6), c.getInt(7),
    c.getInt(8) != 0, c.getLong(9), c.getInt(10) != 0, c.getLong(11), c.getString(12), c.getInt(13) != 0, c.getLong(14), c.getInt(15),
    c.getInt(16) != 0, c.getInt(17) != 0,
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
  fun setEncryption(id: Long, mode: Int) = run("UPDATE chats SET encryption=? WHERE id=?", mode, id)
  fun setMarkedUnread(id: Long, marked: Boolean) = run("UPDATE chats SET marked=? WHERE id=?", marked.int, id)
  fun setPinned(id: Long, pinned: Int) = run("UPDATE chats SET pinned=? WHERE id=?", pinned, id)
  fun setDraft(id: Long, text: String, date: Int) = run("UPDATE chats SET draft=?, draft_date=? WHERE id=?", text, date, id)
  fun setPreview(id: Long, useDefault: Boolean, show: Boolean) = run("UPDATE chats SET default_preview=?, preview=? WHERE id=?", useDefault.int, show.int, id)
  fun setMute(id: Long, useDefault: Boolean, until: Long) = run("UPDATE chats SET default_mute=?, mute_until=? WHERE id=?", useDefault.int, until, id)

  // Повідомлення

  private fun messageOf(c: Cursor) = MessageRow(
    c.getLong(0), c.getLong(1), c.getString(2), c.getInt(3) != 0, c.getInt(4), c.getInt(5), c.getString(6), c.getString(7), c.getInt(8),
    c.getString(9), c.getInt(10) != 0, c.getInt(11) != 0,
    c.getLong(12), Media.fromJson(c.getString(13)), c.getInt(14) != 0,
    c.getLong(15), c.getString(16), c.getString(17), c.getString(18), c.getString(19), c.getInt(20) != 0, c.getInt(21), c.getString(22),
  )

  /** Додає повідомлення і повертає його; номер підбирається вільний, від часу [millis] уперед або, з [backwards], назад. */
  fun addMessage(chatId: Long, millis: Long, stanzaId: String, outgoing: Boolean, state: Int, text: String, notificationId: Int = 0, date: Int = (millis / 1000).toInt(), archiveId: String = "", markable: Boolean = false, backwards: Boolean = false, sender: Long = 0, media: Media? = null, service: Boolean = false, reply: Reply? = null, occupant: String = "", isPlain: Boolean = false, encryption: Int = 0, signer: String = ""): MessageRow {
    var time = millis
    while (one("SELECT 1 FROM messages WHERE chat_id=? AND id BETWEEN ? AND ?", chatId, time shl 20, (time shl 20) + 1) { 1 } != null) time += if (backwards) -1 else 1
    val id = (time shl 20) or (if (state == PENDING) 1L else 0L)
    db.insertOrThrow("messages", null, ContentValues().apply {
      put("chat_id", chatId); put("id", id); put("stanza_id", stanzaId); put("outgoing", outgoing.int); put("state", state)
      put("date", date); put("text", text); put("notification_id", notificationId)
      put("archive_id", archiveId); put("markable", markable.int); put("sender", sender); put("service", service.int)
      put("kind", media?.kind?.name.orEmpty()); put("file", media?.file ?: 0); put("media", media?.toJson().orEmpty())
      put("reply_id", reply?.id.orEmpty()); put("reply_to", reply?.to.orEmpty()); put("quote", reply?.quote.orEmpty())
      put("occupant", occupant); put("plain", isPlain.int); put("encryption", encryption); put("signer", signer)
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
    return one("SELECT $MESSAGE FROM messages WHERE stanza_id=? AND chat_id=? AND outgoing=? AND (text=? OR edited<>0 OR ?)", m.stanzaId, chatId, outgoing.int, m.body, (m.sealed != null || m.imported != null || Quotes.split(m.body) != null).int, map = ::messageOf)
  }

  fun isDeleted(chatId: Long, m: ChatMessage) =
    (m.archiveId.isNotEmpty() && one("SELECT 1 FROM deleted WHERE chat_id=? AND archive_id=?", chatId, m.archiveId) { 1 } != null) ||
      (m.stanzaId.isNotEmpty() && one("SELECT 1 FROM deleted WHERE chat_id=? AND stanza_id=? AND (archive_id='' OR ?='')", chatId, m.stanzaId, m.archiveId) { 1 } != null)

  fun setArchiveId(m: MessageRow, archiveId: String) = run("UPDATE messages SET archive_id=? WHERE chat_id=? AND id=?", archiveId, m.chatId, m.id)
  fun setEncrypted(m: MessageRow, encryption: Int, signer: String = "") = run("UPDATE messages SET encryption=?, signer=? WHERE chat_id=? AND id=?", encryption, signer, m.chatId, m.id)
  /** Замінює напис про нерозшифроване повідомлення його справжнім вмістом. */
  fun reveal(m: MessageRow, text: String, media: Media?, encryption: Int) {
    run("UPDATE messages SET text=?, encryption=? WHERE chat_id=? AND id=?", text, encryption, m.chatId, m.id)
    if (media != null) setMedia(m, media)
  }
  /** Не пов'язані з жодним повідомленням цитати, від [from] і новіші. */
  fun quotations(chatId: Long, from: Long) = list("SELECT $MESSAGE FROM messages WHERE chat_id=? AND id>=? AND text LIKE '>%' AND reply_id='' AND plain=0 AND kind='' AND service=0 ORDER BY id LIMIT 200", chatId, from, map = ::messageOf)
  fun messagesBefore(chatId: Long, id: Long, limit: Int) = list("SELECT $MESSAGE FROM messages WHERE chat_id=? AND id<? AND service=0 ORDER BY id DESC LIMIT ?", chatId, id, limit, map = ::messageOf)
  fun setReply(m: MessageRow, text: String, reply: Reply) =
    run("UPDATE messages SET text=?, reply_id=?, reply_to=?, quote=? WHERE chat_id=? AND id=?", text, reply.id, reply.to, reply.quote, m.chatId, m.id)
  fun setText(m: MessageRow, text: String) = run("UPDATE messages SET text=? WHERE chat_id=? AND id=?", text, m.chatId, m.id)
  fun setMedia(m: MessageRow, media: Media) =
    run("UPDATE messages SET kind=?, file=?, media=? WHERE chat_id=? AND id=?", media.kind.name, media.file, media.toJson(), m.chatId, m.id)
  fun mediaMessages(chatId: Long) = list("SELECT $MESSAGE FROM messages WHERE chat_id=? AND kind<>''", chatId, map = ::messageOf)
  fun setDelivered(m: MessageRow) = run("UPDATE messages SET delivered=1 WHERE chat_id=? AND id=?", m.chatId, m.id)
  /** Запис про дзвінок. */
  fun call(sid: String) = one("SELECT $MESSAGE FROM messages WHERE stanza_id=? AND service=1", sid, map = ::messageOf)
  fun calls(after: Pair<Long, Long>?, onlyMissed: Boolean, limit: Int) = list("SELECT $MESSAGE FROM messages WHERE service=1 AND stanza_id<>'' AND text LIKE ?${if (onlyMissed) " AND outgoing=0" else ""} AND (id<? OR id=? AND chat_id<?) ORDER BY id DESC, chat_id DESC LIMIT ?",
    if (onlyMissed) "call:%:missed:%" else "call:%", after?.first ?: Long.MAX_VALUE, after?.first ?: Long.MAX_VALUE, after?.second ?: 0L, limit, map = ::messageOf)
  fun byStanza(chatId: Long, outgoing: Boolean, stanzaId: String) = byRef(chatId, stanzaId).firstOrNull { it.outgoing == outgoing }

  // Зв'язки між повідомленнями

  /** Повідомлення, на які посилається цей номер, нові спершу. У кімнатах номер сервера (archive_id) має пріоритет над клієнтським (SEC-07). */
  fun byRef(chatId: Long, id: String): List<MessageRow> {
    if (id.isEmpty()) return emptyList()
    fun find(id: String): List<MessageRow> {
      if (chatId < 0) {
        val byArchive = list("SELECT $MESSAGE FROM messages WHERE archive_id=? AND archive_id<>'' AND chat_id=? ORDER BY id DESC", id, chatId, map = ::messageOf)
        if (byArchive.isNotEmpty()) return byArchive
        return list("SELECT $MESSAGE FROM messages WHERE stanza_id=? AND chat_id=? ORDER BY id DESC", id, chatId, map = ::messageOf)
      }
      return list("SELECT $MESSAGE FROM messages WHERE id IN (SELECT id FROM messages WHERE stanza_id=? AND chat_id=? UNION SELECT id FROM messages WHERE archive_id=? AND archive_id<>'' AND chat_id=?) AND chat_id=? ORDER BY id DESC",
        id, chatId, id, chatId, chatId, map = ::messageOf)
    }
    return find(id).ifEmpty { one("SELECT stanza_id FROM aliases WHERE chat_id=? AND alias=?", chatId, id) { it.getString(0) }?.let(::find).orEmpty() }
  }
  fun addAlias(chatId: Long, alias: String, stanzaId: String) {
    if (stanzaId.isNotEmpty() && alias != stanzaId) run("INSERT OR IGNORE INTO aliases VALUES(?,?,?)", chatId, alias, stanzaId)
  }
  fun isAlias(chatId: Long, vararg ids: String) =
    ids.any { it.isNotEmpty() && one("SELECT 1 FROM aliases WHERE chat_id=? AND alias=?", chatId, it) { 1 } != null }
  fun setEdited(m: MessageRow, text: String, media: Media?, isPlain: Boolean, millis: Long) =
    run("UPDATE messages SET text=?, kind=?, file=?, media=?, plain=?, edited=MAX(edited,?) WHERE chat_id=? AND id=?",
      text, media?.kind?.name.orEmpty(), media?.file ?: 0, media?.toJson().orEmpty(), isPlain.int, millis, m.chatId, m.id)
  fun isDeletedRef(chatId: Long, id: String) = one("SELECT 1 FROM deleted WHERE chat_id=? AND (stanza_id=? OR archive_id=?)", chatId, id, id) { 1 } != null

  private fun reactionOf(c: Cursor) = ReactionRow(c.getString(0), c.getLong(1), c.getString(2).split('\n').filter { it.isNotEmpty() }, c.getLong(3), c.getInt(4))
  fun reaction(chatId: Long, target: String, sender: Long) =
    one("SELECT target,sender,emojis,millis,encryption FROM reactions WHERE chat_id=? AND target=? AND sender=?", chatId, target, sender, map = ::reactionOf)
  fun setReaction(chatId: Long, target: String, sender: Long, emojis: List<String>, millis: Long, encryption: Int = 0) =
    run("INSERT OR REPLACE INTO reactions VALUES(?,?,?,?,?,?)", chatId, target, sender, emojis.joinToString("\n"), millis, encryption)
  fun reactions(m: MessageRow) = if (m.chatId < 0 && m.archiveId.isNotEmpty()) {
    list("SELECT target,sender,emojis,millis,encryption FROM reactions WHERE chat_id=? AND target<>'' AND (target=? OR target IN (SELECT alias FROM aliases WHERE chat_id=? AND stanza_id=?))",
      m.chatId, m.archiveId, m.chatId, m.stanzaId, map = ::reactionOf)
  } else {
    list("SELECT target,sender,emojis,millis,encryption FROM reactions WHERE chat_id=? AND target<>'' AND (target IN (?,?) OR target IN (SELECT alias FROM aliases WHERE chat_id=? AND stanza_id=?))",
      m.chatId, m.stanzaId, m.archiveId, m.chatId, m.stanzaId, map = ::reactionOf)
  }

  fun addWaiting(w: WaitingRow) = run("INSERT OR REPLACE INTO waiting VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)", w.chatId, w.target, w.isRetraction.int, w.outgoing.int, w.sender,
    w.occupant, w.isModerated.int, w.millis, w.text, w.media?.toJson().orEmpty(), w.isPlain.int, w.aliases.joinToString("\n"), w.encryption, w.signer)
  /** Віддає і прибирає все, що чекало на це повідомлення. */
  fun takeWaiting(m: MessageRow): List<WaitingRow> {
    val first = if (m.chatId < 0 && m.archiveId.isNotEmpty()) m.archiveId else m.stanzaId
    val second = if (m.chatId < 0 && m.archiveId.isNotEmpty()) m.archiveId else m.archiveId
    val found = list("SELECT chat_id,target,retraction,outgoing,sender,occupant,moderated,millis,text,media,plain,aliases,encryption,signer FROM waiting WHERE chat_id=? AND target<>'' AND target IN (?,?)", m.chatId, first, second) { c ->
      WaitingRow(c.getLong(0), c.getString(1), c.getInt(2) != 0, c.getInt(3) != 0, c.getLong(4), c.getString(5), c.getInt(6) != 0, c.getLong(7),
        c.getString(8), Media.fromJson(c.getString(9)), c.getInt(10) != 0, c.getString(11).split('\n').filter { it.isNotEmpty() }, c.getInt(12), c.getString(13))
    }
    if (found.isNotEmpty()) run("DELETE FROM waiting WHERE chat_id=? AND target IN (?,?)", m.chatId, first, second)
    return found
  }

  private fun outboxOf(c: Cursor) = OutboxRow(c.getLong(0), OutboxRow.Kind.valueOf(c.getString(1)), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getInt(6))
  fun outbox() = list("SELECT chat_id,kind,target,stanza_id,value,before,encryption FROM outbox ORDER BY rowid", map = ::outboxOf)
  fun outbox(chatId: Long, kind: OutboxRow.Kind, target: String) =
    one("SELECT chat_id,kind,target,stanza_id,value,before,encryption FROM outbox WHERE chat_id=? AND kind=? AND target=?", chatId, kind, target, map = ::outboxOf)
  fun outbox(stanzaId: String) = one("SELECT chat_id,kind,target,stanza_id,value,before,encryption FROM outbox WHERE stanza_id=?", stanzaId, map = ::outboxOf)
  fun setOutbox(o: OutboxRow) = run("INSERT OR REPLACE INTO outbox VALUES(?,?,?,?,?,?,?)", o.chatId, o.kind.name, o.target, o.stanzaId, o.value, o.before, o.encryption)
  fun removeOutbox(stanzaId: String) = run("DELETE FROM outbox WHERE stanza_id=?", stanzaId)
  fun forgetOutbox(chatId: Long, targets: List<String>) = targets.forEach { run("DELETE FROM outbox WHERE chat_id=? AND target=?", chatId, it) }
  fun clearOutbox(chatId: Long) = run("DELETE FROM outbox WHERE chat_id=?", chatId)
  fun firstUnread(chatId: Long) =
    one("SELECT m.id FROM messages m JOIN chats c ON c.id=m.chat_id WHERE m.chat_id=? AND m.outgoing=0 AND m.id>c.read_in ORDER BY m.id LIMIT 1", chatId) { it.getLong(0) }
  /** Останнє прочитане повідомлення, про яке співрозмовник просив повідомити. */
  fun lastMarkable(chatId: Long, after: Long, upTo: Long) =
    one("SELECT $MESSAGE FROM messages WHERE chat_id=? AND id>? AND id<=? AND outgoing=0 AND markable=1 AND stanza_id<>'' ORDER BY id DESC LIMIT 1", chatId, after, upTo, map = ::messageOf)
  /** Останнє прочитане чуже повідомлення групи: на нього вказує позначка. */
  fun lastNumbered(chatId: Long, after: Long, upTo: Long) =
    one("SELECT $MESSAGE FROM messages WHERE chat_id=? AND id>? AND id<=? AND outgoing=0 AND service=0 AND (archive_id<>'' OR stanza_id<>'') ORDER BY id DESC LIMIT 1", chatId, after, upTo, map = ::messageOf)
  fun addReader(chatId: Long, sender: Long, upTo: Long, millis: Long) = run("INSERT OR IGNORE INTO readers VALUES(?,?,?,?)", chatId, sender, upTo, millis)
  /** Хто прочитав повідомлення і коли: час першої позначки, що сягнула його. */
  fun readers(chatId: Long, messageId: Long) =
    list("SELECT sender,MIN(upto),millis FROM readers WHERE chat_id=? AND upto>=? GROUP BY sender ORDER BY millis DESC", chatId, messageId) { it.getLong(0) to it.getLong(2) }
  fun oldestMessage(chatId: Long) = one("SELECT MIN(id) FROM messages WHERE chat_id=?", chatId) { it.getLong(0) } ?: 0L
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

  /** [ids]: номери людини в групі, 0 у особистому чаті або якщо автор невідомий. */
  class Author(val isMe: Boolean, val ids: List<Long>)

  /** Усі, чиї повідомлення збережено в групі, крім нас. */
  fun authors(chatId: Long) = list("SELECT DISTINCT sender FROM messages WHERE chat_id=? AND outgoing=0 AND service=0 AND sender<>0", chatId) { it.getLong(0) }

  private fun only(kinds: List<Media.Kind>, author: Author?) =
    (if (kinds.isEmpty()) "" else " AND kind IN (${kinds.joinToString { "'$it'" }})") +
      (if (author == null) "" else if (author.isMe) " AND outgoing=1" else " AND outgoing=0 AND sender IN (${author.ids.joinToString()})")

  /** Нові спершу. Без [offset] саме повідомлення [from] не входить; -1 додає його, менші значення додають новіші. */
  fun history(chatId: Long, from: Long, offset: Int, limit: Int, query: String = "", kinds: List<Media.Kind> = emptyList(), author: Author? = null): List<MessageRow> {
    val only = only(kinds, author)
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

  fun count(chatId: Long, query: String, kinds: List<Media.Kind>, author: Author?): Int {
    val where = "chat_id=?${only(kinds, author)}"
    if (query.isEmpty()) return one("SELECT COUNT(*) FROM messages WHERE $where", chatId) { it.getInt(0) } ?: 0
    var count = 0
    scan(where, query, chatId) { count++; true }
    return count
  }

  /** Порівнює текст у Kotlin: SQLite без ICU не зводить регістр кирилиці. */
  private fun scan(where: String, query: String, vararg args: Any, take: (MessageRow) -> Boolean) =
    db.rawQuery("SELECT $MESSAGE,(SELECT name FROM files WHERE files.id=messages.file) FROM messages WHERE $where", args.map { it.toString() }.toTypedArray()).use { c ->
      while (c.moveToNext()) {
        val row = messageOf(c)
        val text = if (row.media != null) c.getString(c.columnCount - 1).orEmpty() else if (row.service) row.text else Styling.decode(row.text, row.isPlain).text
        if (text.contains(query, ignoreCase = true) && !take(row)) break
      }
    }

  /** Повідомлення з посиланнями, нові спершу. */
  fun links(chatId: Long, from: Long, offset: Int, limit: Int, query: String, author: Author?): List<MessageRow> {
    val start = if (from <= 0) Long.MAX_VALUE else from
    val newer = if (offset >= 0) emptyList() else findLinks("id>=?", "id", query, author, 0, -offset, chatId, start).asReversed()
    return (newer + findLinks("id<?", "id DESC", query, author, maxOf(offset, 0), limit - newer.size, chatId, start)).take(limit)
  }

  fun countLinks(chatId: Long, query: String, author: Author?) = findLinks("id<?", "id DESC", query, author, 0, Int.MAX_VALUE, chatId, Long.MAX_VALUE).size

  private fun findLinks(range: String, order: String, query: String, author: Author?, skip: Int, limit: Int, chatId: Long, from: Long): List<MessageRow> {
    if (limit <= 0) return emptyList()
    val found = ArrayList<MessageRow>()
    var left = skip
    // Без крапки чи двокрапки посилання не буває, решту перевіряє розбір тексту
    db.rawQuery("SELECT $MESSAGE FROM messages WHERE chat_id=? AND $range AND kind='' AND service=0 AND (text LIKE '%.%' OR text LIKE '%:%')${only(emptyList(), author)} ORDER BY $order",
      arrayOf(chatId.toString(), from.toString())).use { c ->
      while (found.size < limit && c.moveToNext()) {
        val row = messageOf(c)
        val text = Styling.decode(row.text, row.isPlain)
        if (text.entities.none { it.type is TdApi.TextEntityTypeUrl || it.type is TdApi.TextEntityTypeTextUrl }) continue
        if (text.text.contains(query, ignoreCase = true) && left-- <= 0) found += row
      }
    }
    return found
  }

  private fun find(where: String, query: String, skip: Int, limit: Int, vararg args: Any): List<MessageRow> {
    if (limit <= 0) return emptyList()
    if (query.isEmpty()) return list("SELECT $MESSAGE FROM messages WHERE $where LIMIT ? OFFSET ?", *args, limit, skip, map = ::messageOf)
    val found = ArrayList<MessageRow>()
    var left = skip
    scan(where, query, *args) {
      if (left-- <= 0) found += it
      found.size < limit
    }
    return found
  }

  fun countMedia(chatId: Long, kinds: List<Media.Kind>) =
    one("SELECT COUNT(*) FROM messages WHERE chat_id=? AND kind IN (${kinds.joinToString { "'$it'" }})", chatId) { it.getInt(0) } ?: 0
  /** Час найдавнішого повідомлення з таким текстом. */
  fun firstWithText(text: String) = one("SELECT id FROM messages WHERE text=? ORDER BY id LIMIT 1", text) { it.getLong(0) shr 20 }
  fun countMessages() = one("SELECT COUNT(*) FROM messages") { it.getInt(0) }!!
  fun messagesAfter(chatId: Long, id: Long, limit: Int) = list("SELECT $MESSAGE FROM messages WHERE chat_id=? AND id>? ORDER BY id LIMIT ?", chatId, id, limit, map = ::messageOf)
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

  private fun deleteLinks(chatId: Long, ids: String, vararg args: Any) {
    if (chatId < 0) {
      run("DELETE FROM reactions WHERE chat_id=? AND target<>'' AND (target IN (SELECT CASE WHEN archive_id<>'' THEN archive_id ELSE stanza_id END $ids) OR target IN (SELECT alias FROM aliases WHERE chat_id=? AND stanza_id IN (SELECT stanza_id $ids)))", chatId, *args, chatId, *args)
    } else {
      run("DELETE FROM reactions WHERE chat_id=? AND target<>'' AND (target IN (SELECT stanza_id $ids) OR target IN (SELECT archive_id $ids) OR target IN (SELECT alias FROM aliases WHERE chat_id=? AND stanza_id IN (SELECT stanza_id $ids)))", chatId, *args, *args, chatId, *args)
    }
    run("DELETE FROM aliases WHERE chat_id=? AND stanza_id IN (SELECT stanza_id $ids)", chatId, *args)
  }

  fun keep(m: MessageRow, sender: String, isDeleted: Boolean, date: Int) =
    run("INSERT INTO kept(chat_id,message_id,sender,text,file,deleted,date) VALUES(?,?,?,?,?,?,?)", m.chatId, m.id, sender, m.text, m.media?.file ?: 0, isDeleted.int, date)
  fun kept(chatId: Long, messageId: Long) = list("SELECT id,chat_id,message_id,sender,text,file,deleted,date FROM kept WHERE ($chatId=0 OR chat_id=$chatId) AND ($messageId=0 OR message_id=$messageId) ORDER BY id DESC LIMIT 1000") {
    KeptRow(it.getInt(0), it.getLong(1), it.getLong(2), it.getString(3), it.getString(4), it.getInt(5), it.getInt(6) != 0, it.getInt(7))
  }
  fun isFileKept(file: Int) = one("SELECT 1 FROM kept WHERE file=?", file) { 1 } != null
  /** Стирає копії й віддає їхні файли. Нуль: усі чати, усі копії. */
  fun forgetKept(chatId: Long, id: Int): List<Int> {
    val which = "($chatId=0 OR chat_id=$chatId) AND ($id=0 OR id=$id)"
    val files = list("SELECT DISTINCT file FROM kept WHERE file<>0 AND $which") { it.getInt(0) }
    run("DELETE FROM kept WHERE $which")
    return files
  }

  fun deleteMessage(chatId: Long, id: Long) {
    deleteLinks(chatId, "FROM messages WHERE chat_id=? AND id=?", chatId, id)
    run("INSERT OR IGNORE INTO deleted SELECT chat_id,stanza_id,archive_id FROM messages WHERE chat_id=? AND id=? AND (stanza_id<>'' OR archive_id<>'')", chatId, id)
    run("DELETE FROM messages WHERE chat_id=? AND id=?", chatId, id)
  }
  fun clearHistory(chatId: Long): LongArray {
    val ids = list("SELECT id FROM messages WHERE chat_id=?", chatId) { it.getLong(0) }.toLongArray()
    run("UPDATE chats SET cleared=MAX(cleared,?), archive_done=1 WHERE id=?", (ids.maxOrNull() ?: 0L) shr 20, chatId)
    for (table in listOf("messages", "reactions", "aliases", "waiting", "readers")) run("DELETE FROM $table WHERE chat_id=?", chatId)
    return ids
  }

  // OMEMO

  private fun blob(sql: String, vararg args: Any) = one(sql, *args) { it.getBlob(0) }
  fun preKeys() = list("SELECT id,record FROM omemo_prekeys WHERE used=0 ORDER BY id") { it.getInt(0) to it.getBlob(1) }
  fun preKey(id: Int) = blob("SELECT record FROM omemo_prekeys WHERE id=?", id)
  fun addPreKey(id: Int, record: ByteArray) = run("INSERT OR REPLACE INTO omemo_prekeys(id,record) VALUES(?,?)", id, record)
  fun usePreKey(id: Int) = run("UPDATE omemo_prekeys SET used=1 WHERE id=?", id)
  fun usedPreKeys() = one("SELECT COUNT(*) FROM omemo_prekeys WHERE used=1") { it.getInt(0) }!!
  fun dropUsedPreKeys() = run("DELETE FROM omemo_prekeys WHERE used=1")
  /** Нові спершу. */
  fun signedKeys() = list("SELECT id,record,millis FROM omemo_signed ORDER BY millis DESC, id DESC") { Triple(it.getInt(0), it.getBlob(1), it.getLong(2)) }
  fun addSignedKey(id: Int, record: ByteArray, millis: Long) = run("INSERT OR REPLACE INTO omemo_signed VALUES(?,?,?)", id, record, millis)
  fun removeSignedKey(id: Int) = run("DELETE FROM omemo_signed WHERE id=?", id)

  /** Порядок змінювати не можна: у базі лежать номери. PQ_PEER: відкритий ключ пристрою співрозмовника. */
  enum class OldKind { IDENTITY, PRE, SIGNED, SESSION, PQ_IDENTITY, PQ_PRE, PQ_SIGNED, PQ_KEM, PQ_SESSION, PQ_PEER;
    val isPq get() = this >= PQ_IDENTITY
    val isIdentity get() = this == IDENTITY || this == PQ_IDENTITY
  }
  fun oldDevices(isPq: Boolean) = list("SELECT device FROM omemo_old WHERE kind=?", (if (isPq) OldKind.PQ_IDENTITY else OldKind.IDENTITY).ordinal) { it.getInt(0) }
  fun oldKey(device: Int, kind: OldKind, name: String, id: Int): ByteArray? {
    val saved = blob("SELECT record FROM omemo_old WHERE device=? AND kind=? AND name=? AND id=?", device, kind.ordinal, name, id) ?: return null
    // До SEC-28 особистість лежала відкрито
    if (kind.isIdentity && !isSealed(saved)) setOldKey(device, kind, name, id, saved)
    return unsealed(kind, saved)
  }
  fun setOldKey(device: Int, kind: OldKind, name: String, id: Int, record: ByteArray) = run("INSERT OR REPLACE INTO omemo_old VALUES(?,?,?,?,?)", device, kind.ordinal, name, id,
    if (kind.isIdentity) SEALED + Core.vault.encrypt(Base64.encodeToString(record, Base64.NO_WRAP)) else record)
  private fun isSealed(record: ByteArray) = record.size > SEALED.size && record.copyOf(SEALED.size).contentEquals(SEALED)
  private fun unsealed(kind: OldKind, record: ByteArray) =
    if (kind.isIdentity && isSealed(record)) Base64.decode(Core.vault.decrypt(record.copyOfRange(SEALED.size, record.size)), Base64.NO_WRAP) else record
  internal fun oldRecords() = list("SELECT device,kind,name,id,record FROM omemo_old") { OldKind.entries[it.getInt(1)].let { kind -> Backup.Record(it.getInt(0), kind, it.getString(2), it.getInt(3), unsealed(kind, it.getBlob(4))) } }
  /** Замінює все, що було від цих пристроїв. */
  internal fun setOldKeys(list: List<Backup.Record>) = transaction {
    for ((device, isPq) in list.map { it.device to it.kind.isPq }.distinct())
      run("DELETE FROM omemo_old WHERE device=? AND kind${if (isPq) ">=" else "<"}?", device, OldKind.PQ_IDENTITY.ordinal)
    for (r in list) setOldKey(r.device, r.kind, r.name, r.id, r.data)
  }
  /** Ключі PQ-OMEMO2 цього пристрою, крім самої особистості. */
  internal fun pqRecords(device: Int) =
    list("SELECT id,kind,record FROM pq_keys WHERE used=0") { Backup.Record(device, when (PqKind.valueOf(it.getString(1))) { PqKind.PRE -> OldKind.PQ_PRE; PqKind.SIGNED -> OldKind.PQ_SIGNED; else -> OldKind.PQ_KEM }, "", it.getInt(0), it.getBlob(2)) } +
      list("SELECT jid,device,record FROM pq_sessions") { Backup.Record(device, OldKind.PQ_SESSION, it.getString(0), it.getInt(1), it.getBlob(2)) } +
      list("SELECT jid,device,identity FROM pq_devices WHERE identity IS NOT NULL") { Backup.Record(device, OldKind.PQ_PEER, it.getString(0), it.getInt(1), it.getBlob(2)) }
  internal fun omemoSessions() = list("SELECT jid,device,record FROM omemo_sessions") { Backup.Session(it.getString(0), it.getInt(1), it.getBlob(2)) }

  /** Сеанси й пристрої одного виду шифрування. */
  inner class Peers internal constructor(private val prefix: String) {
    private val columns = "jid,device,identity,trust,active,seen"
    fun session(jid: String, device: Int) = blob("SELECT record FROM ${prefix}_sessions WHERE jid=? AND device=?", jid, device)
    fun setSession(jid: String, device: Int, record: ByteArray) = run("INSERT OR REPLACE INTO ${prefix}_sessions VALUES(?,?,?)", jid, device, record)
    fun removeSession(jid: String, device: Int) = run("DELETE FROM ${prefix}_sessions WHERE jid=? AND device=?", jid, device)
    private fun deviceOf(c: Cursor) = DeviceRow(c.getString(0), c.getInt(1), if (c.isNull(2)) null else c.getBlob(2), KeyTrust.entries[c.getInt(3)], c.getInt(4) != 0, c.getLong(5))
    fun devices(jid: String) = list("SELECT $columns FROM ${prefix}_devices WHERE jid=? ORDER BY seen DESC, device", jid, map = ::deviceOf)
    fun allDevices() = list("SELECT $columns FROM ${prefix}_devices", map = ::deviceOf)
    fun device(jid: String, device: Int) = one("SELECT $columns FROM ${prefix}_devices WHERE jid=? AND device=?", jid, device, map = ::deviceOf)
    fun setDevice(d: DeviceRow) = db.insertWithOnConflict("${prefix}_devices", null, ContentValues().apply {
      put("jid", d.jid); put("device", d.device); put("identity", d.identity); put("trust", d.trust.ordinal); put("active", d.isActive.int); put("seen", d.seen)
    }, SQLiteDatabase.CONFLICT_REPLACE)

    /** Запам'ятовує ключ особистості. Кожен новий чекає на згоду людини. Повертає, чи замінено попередній. */
    fun remember(jid: String, device: Int, identity: ByteArray): Boolean {
      val old = device(jid, device)
      if (old?.identity != null && old.identity.contentEquals(identity)) return false
      val trust = if (old?.trust == KeyTrust.DISTRUSTED) KeyTrust.DISTRUSTED else KeyTrust.UNDECIDED
      setDevice(DeviceRow(jid, device, identity, trust, old?.isActive ?: true, System.currentTimeMillis()))
      return old?.identity != null
    }
  }
  val omemo = Peers("omemo")
  val pq = Peers("pq")

  // OpenPGP

  fun pgpSecret() = blob("SELECT record FROM pgp_secret")
  fun hasPgpSecret() = pgpSecret() != null
  fun setPgpSecret(record: ByteArray?) = if (record == null) run("DELETE FROM pgp_secret") else run("INSERT OR REPLACE INTO pgp_secret VALUES(1,?)", record)
  fun pgpKeys(jid: String) = list("SELECT jid,device,fingerprint,record,trust FROM pgp_keys WHERE jid=? ORDER BY device", jid) {
    PgpKeyRow(it.getString(0), it.getInt(1), it.getString(2), it.getBlob(3), KeyTrust.entries[it.getInt(4)])
  }
  fun setPgpKey(k: PgpKeyRow) = run("INSERT OR REPLACE INTO pgp_keys VALUES(?,?,?,?,?)", k.jid, k.device, k.fingerprint, k.data, k.trust.ordinal)
  fun deletePgpKey(jid: String, device: Int) = run("DELETE FROM pgp_keys WHERE jid=? AND device=?", jid, device)

  // PQ-OMEMO2

  enum class PqKind {
    /** Одноразовий ключ кривої. */
    PRE,
    /** Підписаний ключ кривої, змінюється щомісяця. */
    SIGNED,
    /** Одноразовий ключ ML-KEM. */
    KEM,
    /** Ключ ML-KEM на випадок, коли одноразові скінчилися; змінюється разом із SIGNED. */
    LAST,
  }

  fun addPqKey(k: PqKeyRow) = run("INSERT OR REPLACE INTO pq_keys(id,kind,record,public,signature,millis) VALUES(?,?,?,?,?,?)", k.id, k.kind.name, k.record, k.key, k.signature, k.millis)
  /** Невикористані, нові спершу. */
  fun pqKeys(kind: PqKind) = list("SELECT id,record,public,signature,millis FROM pq_keys WHERE kind=? AND used=0 ORDER BY millis DESC, id DESC", kind.name) {
    PqKeyRow(kind, it.getInt(0), it.getBlob(1), it.getBlob(2), it.getBlob(3), it.getLong(4))
  }
  fun pqKey(id: Int, vararg kinds: PqKind) = blob("SELECT record FROM pq_keys WHERE id=? AND kind IN (${kinds.joinToString { "'${it.name}'" }})", id)
  /** Позначає одноразовий ключ; довготривалі лишаються. */
  fun usePqKey(id: Int) = run("UPDATE pq_keys SET used=1 WHERE id=? AND kind IN ('PRE','KEM')", id)
  fun usedPqKeys() = one("SELECT COUNT(*) FROM pq_keys WHERE used=1") { it.getInt(0) }!!
  fun dropUsedPqKeys() = run("DELETE FROM pq_keys WHERE used=1")
  /** Прибирає давно замінені довготривалі ключі. Попередній лишається завжди: на нього можуть чекати ще не прочитані повідомлення. */
  fun dropOldPqKeys(before: Long) = listOf(PqKind.SIGNED, PqKind.LAST).forEach { kind -> pqKeys(kind).drop(2).filter { it.millis < before }.forEach { run("DELETE FROM pq_keys WHERE id=?", it.id) } }

  private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
  fun pin(jid: String, identity: ByteArray) = blob("SELECT key FROM pq_pins WHERE jid=? AND identity=?", jid, hex(identity))
  fun setPin(jid: String, identity: ByteArray, key: ByteArray) = run("INSERT INTO pq_pins VALUES(?,?,?)", jid, hex(identity), key)
  /** false: із цих самих ключів сеанс уже починали. */
  fun addPqStart(kem: Int, signed: Int, base: ByteArray): Boolean {
    if (one("SELECT 1 FROM pq_starts WHERE kem=? AND signed=? AND base=?", kem, signed, hex(base)) { 1 } != null) return false
    run("INSERT INTO pq_starts VALUES(?,?,?)", kem, signed, hex(base))
    return true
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
    /** Початок запису, зашифрованого ключем із Keystore. */
    private val SEALED = "v1:".toByteArray()
    const val DONE = 0
    const val PENDING = 1
    const val FAILED = 2

    const val PERSON = 0
    const val ROOM = 1
    /** Учасник кімнати, справжньої адреси якого вона не показує. */
    const val OCCUPANT = 2

    /** Номери людей лежать вище за цю межу, а кімнати мають від'ємні: так інтерфейс розрізняє особисті чати й групи. */
    const val PEOPLE = 1L shl 39
    /** Номери каналів менші за це число, як того чекає інтерфейс. */
    const val CHANNELS = -1_000_000_000_000L
    fun isChannel(id: Long) = id < CHANNELS
    /** Порядковий номер, однаковий для людей, груп і каналів. */
    fun number(id: Long) = if (id > 0) id else if (isChannel(id)) PEOPLE + CHANNELS - id else PEOPLE - id

    private const val PEER = "id,jid,name,in_roster,subscribed,asks,last_seen,kind,nick,avatar"
    private const val ROOM_COLUMNS = "id,nick,password,wanted,bookmarked,affiliation,description,archive_last,has_archive"
    private const val CHAT = "id,read_in,read_out,(SELECT COUNT(*) FROM messages m WHERE m.chat_id=chats.id AND m.outgoing=0 AND m.id>chats.read_in),marked,pinned,draft,draft_date,default_mute,mute_until,listed,read_sent,archive_first,archive_done,cleared,encryption,default_preview,preview"
    private const val MESSAGE = "chat_id,id,stanza_id,outgoing,state,date,text,error,notification_id,archive_id,delivered,markable,sender,media,service,edited,reply_id,reply_to,quote,occupant,plain,encryption,signer"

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
