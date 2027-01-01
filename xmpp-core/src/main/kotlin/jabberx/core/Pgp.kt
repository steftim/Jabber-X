package jabberx.core

import android.util.Base64
import android.util.Log
import org.bouncycastle.openpgp.api.OpenPGPCertificate
import org.bouncycastle.openpgp.api.OpenPGPKey

/** Чужий відкритий ключ. [device]: коротке число, яким ключ позначається в запитах. */
class PgpKeyRow(val jid: String, val device: Int, val fingerprint: String, val data: ByteArray, val trust: KeyTrust)

/**
 * OpenPGP за XEP-0027. Один ключ на обліковий запис, спільний для всіх пристроїв людини.
 *
 * Самих відкритих ключів XEP-0027 не передає, лише номер у підписі присутності. Тому ключ співрозмовника надходить
 * повідомленням чи файлом у чаті або його додає сама людина, і кожен новий чекає на її згоду.
 */
internal class Pgp(a: Account) : Encryption(a) {
  private class Contact(val row: PgpKeyRow, val key: OpenPGPCertificate)

  @Volatile private var loaded = false
  @Volatile private var secret: OpenPGPKey? = null
  /** Власний ключ; null, якщо його немає. */
  val own: OpenPGPKey? get() {
    if (!loaded) {
      secret = try {
        store.pgpSecret()?.let { PgpCrypto.key(Base64.decode(Core.vault.decrypt(it), Base64.NO_WRAP)) }
      } catch (e: Exception) {
        Log.e(TAG, "OpenPGP: власний ключ не прочитано", e)
        null
      }
      loaded = true
    }
    return secret
  }
  override val signer get() = own?.let(PgpCrypto::fingerprint).orEmpty()

  private val contacts = HashMap<String, List<Contact>>()
  /** Номери ключів, про які люди повідомили своєю присутністю. Підпис справжній, лише якщо ключ уже відомий. */
  private val announced = HashMap<String, String>()

  // Власний ключ

  fun create() = setOwn(PgpCrypto.generate(me))
  fun import(data: ByteArray, passphrase: String) = setOwn(PgpCrypto.importKey(data, passphrase))

  private fun setOwn(key: OpenPGPKey) {
    // Замінити ключ можна, лише свідомо видаливши старий: без нього не прочитати надіслане раніше
    require(own == null && !store.hasPgpSecret()) { "Delete the current key first" }
    store.setPgpSecret(Core.vault.encrypt(Base64.encodeToString(key.pgpSecretKeyRing.encoded, Base64.NO_WRAP)))
    secret = key
    introduce()
    a.flushPending()
  }

  /** Ключ із резервної копії; власного не замінює. */
  fun restore(data: ByteArray) = (own == null && !store.hasPgpSecret()).also { if (it) setOwn(PgpCrypto.importKey(data, "")) }

  fun delete() {
    store.setPgpSecret(null)
    loaded = true
    secret = null
    introduce()
    a.flushPending()
  }

  private var signature: Pair<OpenPGPKey, String>? = null

  /** Повідомляє контактам номер нашого ключа. */
  fun introduce() {
    val key = own
    val signed = if (key == null) null else signature?.takeIf { it.first === key }?.second ?: PgpCrypto.sign("", key).also { signature = key to it }
    transport?.setSigned(signed)
    for (c in store.chats()) if (c.id < 0) introduce(c.id)
  }

  /** У кімнаті номер ключа видно всім учасникам, тож він оголошується лише там, де ввімкнено OpenPGP і адреси й так відомі. */
  fun introduce(chatId: Long) {
    if (chatId >= 0 || own == null || store.chat(chatId)?.encryption != Omemo.PGP || !a.groups.isJoined(chatId) || a.groups.readers(chatId) == null) return
    a.groups.nickIn(chatId)?.let { transport?.introduce(store.peer(chatId)!!.jid, it) }
  }

  // Ключі співрозмовників

  private fun keysOf(jid: String) = contacts.getOrPut(jid) {
    store.pgpKeys(jid).mapNotNull { row -> try { Contact(row, PgpCrypto.certificate(row.data)) } catch (_: Exception) { null } }
  }

  /** Запам'ятовує відкриті ключі з [data]. Повертає, скільки з них придатні для цієї людини. */
  fun learn(jid: String, data: ByteArray): Int {
    if (jid == me || data.size > MAX_SIZE) return 0
    var count = 0
    for (key in PgpCrypto.certificates(data).take(MAX_KEYS)) {
      val fingerprint = PgpCrypto.fingerprint(key)
      if (fingerprint == signer) continue
      val device = fingerprint.take(8).toLong(16).toInt() and Int.MAX_VALUE
      val known = keysOf(jid)
      val old = known.firstOrNull { it.row.device == device }
      if (old != null && old.row.fingerprint != fingerprint) continue
      if (old == null && !PgpCrypto.isUsable(key)) continue
      if (old == null && known.size >= MAX_KEYS) {
        val victim = known.firstOrNull { it.row.trust == KeyTrust.UNDECIDED } ?: continue
        store.deletePgpKey(jid, victim.row.device)
      }
      // Новий строк дії чи відкликання того самого ключа окремої згоди не потребує
      val merged = try { if (old == null) key else PgpCrypto.join(old.key, key) } catch (_: Exception) { continue }
      store.setPgpKey(PgpKeyRow(jid, device, fingerprint, merged.encoded, old?.row?.trust ?: KeyTrust.UNDECIDED))
      contacts.remove(jid)
      count++
    }
    if (count > 0) a.flushPending()
    return count
  }

  fun onSigned(jid: String, signed: String, status: String) {
    if (jid == me) return
    val (id, signature) = PgpCrypto.signer(signed, status, keysOf(jid).map { it.key }) ?: return
    if (signature != PgpCrypto.Signature.BAD) announced[jid] = id
  }

  private fun entry(c: Contact) = EncryptionKey(c.row.jid, nameOf(c.row.jid), c.row.device, c.row.fingerprint, c.row.trust, false, false, Omemo.PGP)

  override fun setTrust(jid: String, device: Int, trust: KeyTrust): Boolean {
    val row = store.pgpKeys(jid).firstOrNull { it.device == device } ?: return false
    store.setPgpKey(PgpKeyRow(row.jid, row.device, row.fingerprint, row.data, trust))
    contacts.remove(jid)
    a.flushPending()
    return true
  }

  // Надсилання

  /** Номер групами по чотири, як його показують інші програми. */
  private fun announcedBy(jid: String) = announced[jid]?.uppercase()?.chunked(4)?.joinToString(" ")

  override fun plan(peer: PeerRow, isRequired: Boolean): Plan {
    if (isNeverEncrypted(peer)) return Plan.Plain
    if (own == null) return Plan.Fail("You have no OpenPGP key yet. Create or import one in the encryption settings.", true)
    if (peer.isRoom && !a.groups.isDescribed(peer.id)) return Plan.Wait
    val people = readers(peer) ?: return Plan.Fail("This group is open to anyone or hides addresses, so messages in it can’t be encrypted. You can turn encryption off for this chat.")
    val to = ArrayList<Contact>()
    val new = ArrayList<Contact>()
    for (jid in people) {
      val usable = keysOf(jid).filter { PgpCrypto.isUsable(it.key) }
      if (usable.isEmpty()) {
        val id = announcedBy(jid)
        return Plan.Fail("You don’t have the OpenPGP key of ${nameOf(jid)}${if (id == null) "" else " ($id)"}. Ask them to send it to this chat, or add it in the encryption settings.", true)
      }
      if (usable.all { it.row.trust == KeyTrust.DISTRUSTED }) return Plan.Fail("You don’t trust any OpenPGP key of ${nameOf(jid)}.")
      new += usable.filter { it.row.trust == KeyTrust.UNDECIDED }
      to += usable.filter { it.row.trust == KeyTrust.TRUSTED || it.row.trust == KeyTrust.VERIFIED }
    }
    if (new.isNotEmpty()) return Plan.Ask(new.map(::entry))
    return Plan.Encrypt(Scheme.PGP, to.map { it.row.jid to it.row.device })
  }

  override fun undecided(peer: PeerRow) = if (isNeverEncrypted(peer)) emptyList() else
    readers(peer).orEmpty().flatMap(::keysOf).filter { it.row.trust == KeyTrust.UNDECIDED && PgpCrypto.isUsable(it.key) }.map(::entry)

  override fun seal(o: Outgoing, plan: Plan): Outgoing {
    if (plan !is Plan.Encrypt) return o
    val to = plan.to.map { (jid, device) -> keysOf(jid).first { it.row.device == device }.key }
    val text = PgpCrypto.sealText(Annotations.text(o), to, own!!)
    return o.copy(sealed = Sealed(0, emptyList(), ByteArray(0), text.toByteArray(), isPgp = true))
  }

  override fun describe(peer: PeerRow?, done: (ChatEncryption) -> Unit) {
    val mine = own?.let { arrayOf(EncryptionKey(me, a.displayName(a.me), 0, PgpCrypto.fingerprint(it), KeyTrust.VERIFIED, true, true, Omemo.PGP)) } ?: emptyArray()
    if (peer == null) return done(ChatEncryption(Omemo.OFF, "", mine, PqNative.isAvailable))
    val others = if (isNeverEncrypted(peer)) emptyList() else readers(peer).orEmpty().flatMap(::keysOf)
    val problem = when (val plan = plan(peer, true)) {
      is Plan.Fail -> plan.reason
      Plan.Wait -> "The server does not respond."
      Plan.Plain -> if (peer.id == a.me.id) "Messages to yourself are not encrypted." else "Encryption is not available in this chat."
      is Plan.Ask -> "New keys need your confirmation before a message can be sent."
      is Plan.Encrypt -> readers(peer).orEmpty().firstNotNullOfOrNull { jid ->
        // Можливо, людина перейшла на новий ключ, а старого вже не має
        announcedBy(jid)?.takeIf { _ -> keysOf(jid).none { c -> c.key.allKeyIdentifiers.any { "%016x".format(it.keyId) == announced[jid] } } }
          ?.let { "${nameOf(jid)} now uses another OpenPGP key ($it) and may be unable to read your messages. Ask them to send it to this chat." }
      }.orEmpty()
    }
    done(ChatEncryption(a.effectiveMode(store.chat(peer.id)!!), problem, others.map(::entry).toTypedArray() + mine, PqNative.isAvailable))
  }

  // Отримання

  /** Ключ могли додати вже після повідомлення. */
  override fun isRevealed(m: ChatMessage) = own != null

  override fun open(m: ChatMessage, peer: PeerRow?, jid: String?, outgoing: Boolean, isHistory: Boolean): ChatMessage? {
    fun problem(text: String) = if (m.replaces.isEmpty()) m.copy(body = text) else null
    val key = own ?: return problem(NO_KEY)
    val known = if (outgoing) listOf(key.toCertificate()) else if (jid == null) emptyList() else keysOf(jid).map { it.key }
    val opened = try {
      PgpCrypto.openText(String(m.sealed!!.payload!!), key, known, if (isHistory) 0L else m.millis)
    } catch (e: Exception) {
      Log.w(TAG, "OpenPGP: не розшифровано від $jid: ${e.javaClass.simpleName}: ${e.message}")
      return problem(Omemo.UNREADABLE)
    }
    if (opened.signature == PgpCrypto.Signature.BAD) return problem(BAD_SIGNATURE)
    if (!outgoing && jid != null) {
      val peerKeys = keysOf(jid)
      if (opened.signature == PgpCrypto.Signature.GOOD && peerKeys.any { it.row.fingerprint == opened.signer && it.row.trust == KeyTrust.DISTRUSTED }) return problem(DISTRUSTED)
      // Якщо всі ключі співрозмовника відхилено, непідписаним повідомленням цей захист не обійти (SEC-05)
      if (opened.signature != PgpCrypto.Signature.GOOD && peerKeys.isNotEmpty() && peerKeys.all { it.row.trust == KeyTrust.DISTRUSTED }) return problem(DISTRUSTED)
    }
    // monocles повідомлень не підписує: зашифровано справді нам, але хто це зробив, невідомо
    return opened(m, String(opened.data), if (opened.signature == PgpCrypto.Signature.GOOD) opened.signer else "")
  }

  companion object {
    private const val MAX_KEYS = 10
    private const val MAX_SIZE = 1024 * 1024
    const val NO_KEY = "🔒 This message is encrypted with OpenPGP, and there is no key for it on this device."
    const val BAD_SIGNATURE = "🔒 This message has a wrong OpenPGP signature, so it was not written by this person."
    const val DISTRUSTED = "🔒 This message is signed with an OpenPGP key you don’t trust."
    /** Тексти, які замінюють невідкрите повідомлення. */
    val PROBLEMS = setOf(Omemo.UNREADABLE, Omemo.DISTRUSTED, NO_KEY, BAD_SIGNATURE, DISTRUSTED)
    private const val BEGIN = "-----BEGIN PGP PUBLIC KEY BLOCK-----"
    private const val END = "-----END PGP PUBLIC KEY BLOCK-----"

    fun hasKey(text: String) = BEGIN in text
    /** Чи є текст самим лише відкритим ключем; повертає його відбиток. */
    fun keyIn(text: String): String? = text.trim().takeIf { it.startsWith(BEGIN) && it.indexOf(END) == it.length - END.length }
      ?.let { PgpCrypto.certificates(it.toByteArray()).singleOrNull() }?.let(PgpCrypto::fingerprint)
  }
}
