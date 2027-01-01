package jabberx.core

import android.util.Base64
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.generators.HKDFBytesGenerator
import org.bouncycastle.crypto.io.CipherInputStream
import org.bouncycastle.crypto.io.CipherOutputStream
import org.bouncycastle.crypto.modes.GCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.HKDFParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipException
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

/**
 * Резервна копія Conversations і monocles (`.ceb`): рядки їхньої бази в JSON, стиснуті й зашифровані паролем.
 *
 * Ключ кожного повідомлення OMEMO існує, доки його не прочитають, тому сама лише копія ключів прочитаного вже не
 * відкриє. Воно лежить у копії готовим текстом, а ключі потрібні для того, що надійшло після неї.
 */
internal object Backup {
  class WrongPassphrase : IOException("Wrong passphrase")
  /** Копію зроблено для іншого облікового запису. */
  class ForeignAccount(jid: String) : IOException("This backup belongs to $jid")

  class Header(val version: Int, val jid: String, val millis: Long, val iv: ByteArray, val salt: ByteArray)
  class Session(val jid: String, val device: Int, val record: ByteArray)
  /** Ключі пристрою, з якого зроблено копію. */
  class Keys(val device: Int, val identity: ByteArray, val preKeys: Map<Int, ByteArray>, val signed: Map<Int, ByteArray>, val sessions: List<Session>) {
    fun records() = preKeys.map { Record(device, Store.OldKind.PRE, "", it.key, it.value) } + signed.map { Record(device, Store.OldKind.SIGNED, "", it.key, it.value) } +
      sessions.map { Record(device, Store.OldKind.SESSION, it.jid, it.device, it.record) } + Record(device, Store.OldKind.IDENTITY, "", 0, identity)
  }
  /** Окремий запис ключів: PQ-OMEMO2 або пристрою, ключі якого раніше перенесено сюди. */
  class Record(val device: Int, val kind: Store.OldKind, val name: String, val id: Int, val data: ByteArray)
  /** Усе, крім самих повідомлень. */
  class Contents(val header: Header, val keys: Keys?, /** Адреси чатів та чи є вони групами. */ val chats: Map<String, Pair<String, Boolean>>,
    val records: List<Record> = emptyList(), /** Закритий ключ OpenPGP. */ val pgp: ByteArray? = null,
    /** Відхилені ключі співрозмовників (jid, identity). */ val distrusted: List<Pair<String, ByteArray>> = emptyList(),
    /** Закріплені постквантові ключі співрозмовників (jid, identity, pqKey). */ val pqPins: List<Triple<String, ByteArray, ByteArray>> = emptyList())

  /** Таблиці, яких інші клієнти не мають. monocles їх пропускає, Conversations через них відкидає всю копію. */
  const val KEYS = "jabberx_keys"
  const val PGP = "jabberx_pgp"
  /** Розмір, ширина, висота й тривалість файлу; так само лише для нас. */
  const val FILE = "jabberx_file"
  private val KNOWN = setOf("accounts", "conversations", "messages", "prekeys", "signed_prekeys", "sessions", "identities")
  private const val RECOVERY_KEY = 1

  private const val LEGACY = 2
  private const val ARGON = 4
  private const val RECOVERY = 5
  private const val APP = "JabberX"
  /** Стільки тексту понад розмір самого файлу; вкладення не стискаються, тож великій копії з ними межа не заважає. */
  private const val MAX_DECOMPRESSED = 512L * 1024 * 1024

  private class BoundedInputStream(input: InputStream, private val limit: Long) : FilterInputStream(input) {
    private var read = 0L
    override fun read(): Int {
      val b = super.read()
      if (b >= 0 && ++read > limit) throw IOException("The backup is too large")
      return b
    }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
      val n = super.read(b, off, len)
      if (n > 0) {
        read += n
        if (read > limit) throw IOException("The backup is too large")
      }
      return n
    }
  }

  fun header(file: File) = DataInputStream(file.inputStream().buffered()).use(::header)

  private fun header(input: DataInputStream): Header {
    val version = input.readInt()
    if (version !in LEGACY..RECOVERY) throw IOException("This is not a backup, or its version is not supported")
    input.readUTF()
    val jid = input.readUTF()
    return Header(version, jid, input.readLong(), ByteArray(12).also(input::readFully), ByteArray(16).also(input::readFully)).also {
      if (version == RECOVERY && input.readUnsignedByte() != RECOVERY_KEY) throw IOException("This backup is protected in an unknown way")
    }
  }

  /** Ключ відновлення monocles: 64 шістнадцяткові цифри; пропуски, дефіси й регістр не важать. */
  private fun recoveryKey(text: String): ByteArray {
    val digits = text.filterNot { it.isWhitespace() || it == '-' }.map { Character.digit(it, 16) }
    if (digits.size != 64 || digits.any { it < 0 }) throw WrongPassphrase()
    return ByteArray(32) { (digits[2 * it] shl 4 or digits[2 * it + 1]).toByte() }
  }

  private fun key(version: Int, passphrase: String, salt: ByteArray, jid: String): ByteArray {
    if (version == RECOVERY) return ByteArray(32).also {
      HKDFBytesGenerator(SHA256Digest()).apply { init(HKDFParameters(recoveryKey(passphrase), salt, "monocles-backup-v5\u0000$jid".toByteArray())) }.generateBytes(it, 0, it.size)
    }
    // До версії 4 ключ виводили інакше
    if (version < ARGON) return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1").generateSecret(PBEKeySpec(passphrase.toCharArray(), salt, 1024, 128)).encoded
    val generator = Argon2BytesGenerator()
    generator.init(Argon2Parameters.Builder(Argon2Parameters.ARGON2_id).withVersion(Argon2Parameters.ARGON2_VERSION_13)
      .withIterations(3).withMemoryAsKB(65536).withParallelism(4).withSalt(salt).build())
    return ByteArray(32).also { generator.generateBytes(passphrase.toCharArray(), it) }
  }

  private fun cipher(encrypts: Boolean, key: ByteArray, iv: ByteArray) =
    GCMBlockCipher.newInstance(AESEngine.newInstance()).apply { init(encrypts, AEADParameters(KeyParameter(key), 128, iv)) }

  /** Відкрита копія: приватна копія файлу вже повністю перевірена GCM до останнього байта (SEC-13). */
  class Opened(private val file: File, private val key: ByteArray, val contents: Contents) : java.io.Closeable {
    /** Повідомлення в тому порядку, в якому вони записані. */
    fun messages(each: (Map<String, String?>) -> Unit) = rows(file, key) { table, row -> if (table == "messages") each(row) }

    /**
     * Вкладення частинами: шлях, яким файл названо в повідомленні, номер частини та її вміст; null: решти файлу немає.
     * monocles пише їх перед повідомленнями, тому читати їх треба окремо, коли повідомлення вже відомі.
     */
    fun attachments(each: (String, Int, ByteArray?) -> Unit) = rows(file, key) { table, row ->
      if (table == "files") row["path"]?.let { each(it, row["sequence"]?.toIntOrNull() ?: 0, row["content"]?.let { text -> Base64.decode(text, Base64.DEFAULT) }) }
    }

    override fun close() { file.delete() }
  }

  private fun hexToBytes(hex: String): ByteArray? {
    if (hex.length % 2 != 0 || hex.isEmpty()) return null
    return try { ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() } } catch (_: NumberFormatException) { null }
  }

  fun open(file: File, passphrase: String, own: String): Opened {
    // Чужий або завеликий не той файл відкидається ще до копіювання (SEC-28)
    header(file).let { if (!it.jid.equals(own, true)) throw ForeignAccount(it.jid) }
    // Копіюємо у тимчасовий приватний файл, щоб уникнути підміни між проходами (TOCTOU, SEC-13)
    val snapshot = File.createTempFile("jabberx-backup-", ".ceb")
    try {
      file.inputStream().use { input -> snapshot.outputStream().use { input.copyTo(it) } }
      val header = header(snapshot)
      if (!header.jid.equals(own, true)) throw ForeignAccount(header.jid)
      val key = key(header.version, passphrase, header.salt, header.jid)
      val chats = HashMap<String, Pair<String, Boolean>>()
      val preKeys = HashMap<Int, ByteArray>()
      val signed = HashMap<Int, ByteArray>()
      val sessions = ArrayList<Session>()
      val records = ArrayList<Record>()
      val distrusted = ArrayList<Pair<String, ByteArray>>()
      val pqPins = ArrayList<Triple<String, ByteArray, ByteArray>>()
      var pgp: ByteArray? = null
      var identity: ByteArray? = null
      var device = 0
      var innerAccount: String? = null
      rows(snapshot, key) { table, row ->
        fun blob() = Base64.decode(row.getValue("key"), Base64.DEFAULT)
        fun post(kind: Store.OldKind, name: String = "", column: String = "id") { records += Record(device, kind, name, if (column.isEmpty()) 0 else row.getValue(column)!!.toInt(), blob()) }
        when (table) {
          "accounts" -> {
            device = row["keys"]?.let { JSONObject(it).optString("axolotl_reg_id") }?.toIntOrNull() ?: 0
            val user = row["username"].orEmpty(); val server = row["server"].orEmpty()
            if (user.isNotEmpty() && server.isNotEmpty()) innerAccount = "$user@$server"
          }
          "conversations" -> row["contactJid"]?.let { chats[row.getValue("uuid")!!] = it to (row["mode"] == "1") }
          "prekeys" -> preKeys[row.getValue("id")!!.toInt()] = blob()
          "signed_prekeys" -> signed[row.getValue("id")!!.toInt()] = blob()
          "sessions" -> sessions += Session(row.getValue("name")!!, row.getValue("device_id")!!.toInt(), blob())
          // monocles має два власні ключі: назва другого, для PQ-OMEMO2, містить нульовий символ
          "identities" -> if (row["ownkey"] == "1") {
            if ('\u0000' in row["name"].orEmpty()) post(Store.OldKind.PQ_IDENTITY, column = "") else identity = blob()
          } else if (row["trust"] in setOf("UNTRUSTED", "COMPROMISED", "2", "3")) {
            val jid = row["name"].orEmpty().substringBefore('/')
            val idBytes = row["key"]?.let { Base64.decode(it, Base64.DEFAULT) }
            if (jid.isNotEmpty() && idBytes != null) distrusted += jid to idBytes
          }
          "omemo2_pq_identities" -> {
            val jid = row["name"].orEmpty().substringBefore('/')
            val idBytes = row["fingerprint"]?.let(::hexToBytes)
            val pqKey = row["pq_key"]?.let { Base64.decode(it, Base64.DEFAULT) }
            if (jid.isNotEmpty() && idBytes != null && pqKey != null) pqPins += Triple(jid, idBytes, pqKey)
          }
          "omemo2_prekeys" -> post(Store.OldKind.PQ_PRE)
          "omemo2_signed_prekeys" -> post(Store.OldKind.PQ_SIGNED)
          "kyber_prekeys" -> post(Store.OldKind.PQ_KEM)
          "omemo2_sessions" -> post(Store.OldKind.PQ_SESSION, row.getValue("name")!!, "device_id")
          KEYS -> Store.OldKind.entries.firstOrNull { it.name == row["kind"] }?.let { records += Record(row.getValue("device")!!.toInt(), it, row["name"].orEmpty(), row.getValue("id")!!.toInt(), blob()) }
          PGP -> pgp = blob()
        }
      }
      if (innerAccount != null && !innerAccount!!.equals(own, true)) throw ForeignAccount(innerAccount!!)
      return Opened(snapshot, key, Contents(header, identity?.takeIf { device > 0 }?.let { Keys(device, it, preKeys, signed, sessions) }, chats, records.filter { it.device > 0 }, pgp, distrusted, pqPins))
    } catch (e: Throwable) {
      snapshot.delete()
      throw e
    }
  }

  /** Читає файл до кінця: лише тоді відомо, що його не змінювали. */
  private fun rows(file: File, key: ByteArray, each: (String, Map<String, String?>) -> Unit) {
    val input = DataInputStream(file.inputStream().buffered())
    input.use {
      val header = header(input)
      try {
        val opened = CipherInputStream(input, cipher(false, key, header.iv))
        // Без правильного ключа не вийде й перших байтів стиснутого потоку
        val unzipped = BoundedInputStream(try { GZIPInputStream(opened) } catch (_: ZipException) { throw WrongPassphrase() } catch (_: EOFException) { throw WrongPassphrase() }, MAX_DECOMPRESSED + 2 * file.length())
        val json = JsonReader(unzipped.bufferedReader())
        json.beginArray()
        while (json.hasNext()) {
          var table = ""
          val row = HashMap<String, String?>()
          json.beginObject()
          while (json.hasNext()) when (json.nextName()) {
            "table" -> table = json.nextString()
            "values" -> {
              json.beginObject()
              while (json.hasNext()) {
                val name = json.nextName()
                when (json.peek()) {
                  JsonToken.NULL -> { json.nextNull(); row[name] = null }
                  JsonToken.STRING, JsonToken.NUMBER -> row[name] = json.nextString()
                  else -> json.skipValue()
                }
              }
              json.endObject()
            }
            else -> json.skipValue()
          }
          json.endObject()
          each(table, row)
        }
        json.endArray()
        val rest = ByteArray(8192)
        while (opened.read(rest) != -1) { /* мітка справжності лежить наприкінці */ }
      } catch (e: IOException) {
        throw e as? WrongPassphrase ?: IOException("The backup is damaged", e)
      }
    }
  }

  /**
   * [write] отримує назву таблиці та рядок. [isForConversations]: давніший формат без нічого зайвого, інших
   * Conversations не читає. Його ключ виведено слабше, тому звичайна копія новіша.
   */
  fun save(file: File, jid: String, passphrase: String, isForConversations: Boolean, write: ((String, Map<String, Any?>) -> Unit) -> Unit) {
    val version = if (isForConversations) LEGACY else ARGON
    val random = SecureRandom()
    val iv = ByteArray(12).also(random::nextBytes)
    val salt = ByteArray(16).also(random::nextBytes)
    file.outputStream().buffered().use { out ->
      DataOutputStream(out).apply {
        writeInt(version); writeUTF(APP); writeUTF(jid); writeLong(System.currentTimeMillis()); write(iv); write(salt); flush()
      }
      JsonWriter(GZIPOutputStream(CipherOutputStream(out, cipher(true, key(version, passphrase, salt, jid), iv))).bufferedWriter()).use { json ->
        json.beginArray()
        write { table, row ->
          if (isForConversations && table !in KNOWN) return@write
          json.beginObject().name("table").value(table).name("values").beginObject()
          for ((name, value) in row) if (!isForConversations || name != FILE) json.name(name).value(value?.toString())
          json.endObject().endObject()
        }
        json.endArray()
      }
    }
  }

  fun encode(data: ByteArray): String = Base64.encodeToString(data, Base64.NO_WRAP)

  // Повідомлення

  private val LINK = Regex("^(https?|aesgcm)://\\S+$", RegexOption.IGNORE_CASE)

  /** null, якщо переносити нічого: дзвінки, приватні репліки в групах, ненадіслане, нерозшифроване. */
  fun message(row: Map<String, String?>, chats: Map<String, Pair<String, Boolean>>): ChatMessage? {
    val (address, isRoom) = chats[row["conversationUuid"]] ?: return null
    val isMine = when (row["status"]) { "0" -> false; "2", "7", "8" -> true; else -> return null }
    val type = row["type"]?.toIntOrNull() ?: 0
    if (type !in 0..2 || row["deleted"] == "1") return null
    val mode = when (row["encryption"]?.toIntOrNull() ?: 0) { 0 -> Omemo.OFF; 3 -> Omemo.PGP; 5 -> Omemo.ON; 8 -> Omemo.PQ; else -> return null }
    val body = row["body"].orEmpty()
    // Після посилання йдуть розмір і тривалість: url|size|width|height|seconds
    // monocles тримає те саме в окремому полі, а в надісланих ним файлів посилання є лише там
    val parts = (row[FILE]?.let { "${body.trim()}|$it" } ?: row["fileParams"]?.takeIf { type != 0 && LINK.matches(it.substringBefore('|')) } ?: body.trim()).split('|')
    val link = parts[0].takeIf { (type != 0 || row["oob"] == "1" || SealedFile.isLink(it)) && LINK.matches(it) && (!SealedFile.isLink(it) || SealedFile.parse(it) != null) }
    if (link == null && (type != 0 || body.isBlank())) return null
    val file = link?.let {
      val name = Media.nameOf(it.substringBefore('#'))
      fun number(i: Int) = parts.getOrNull(i)?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
      Attachment(it, name, SyncFunctions.mimeType(if ('.' in name) name else row["relativeFilePath"]?.substringAfterLast('/') ?: name), number(1), number(2).toInt(), number(3).toInt(), number(4) * 1000)
    }
    val id = row["remoteMsgId"]?.ifEmpty { null } ?: if (isMine) row["uuid"].orEmpty() else ""
    val from = row["counterpart"].orEmpty()
    return ChatMessage(address.substringBefore('/'), isMine, id, row["serverMsgId"].orEmpty(), link ?: body,
      row["timeSent"]?.toLongOrNull()?.takeIf { it > 0 } ?: return null, delayed = true, isRoom = isRoom,
      nick = if (isRoom && !isMine) from.substringAfter('/', "").ifEmpty { return null } else "",
      author = if (isRoom && !isMine) row["trueCounterpart"].orEmpty().substringBefore('/') else "",
      attachment = file, imported = mode)
  }
}
