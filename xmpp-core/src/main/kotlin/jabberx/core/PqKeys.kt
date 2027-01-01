package jabberx.core

import android.util.Base64
import java.io.IOException
import java.nio.ByteBuffer
import java.security.GeneralSecurityException
import java.security.SecureRandom
import kotlin.math.abs

/** Те, чим відкривають повідомлення: ключі цього пристрою або взяті з резервної копії. */
internal interface PqRing {
  val identity: ByteArray
  val device: Int
  fun session(jid: String, device: Int): ByteArray?
  fun setSession(jid: String, device: Int, record: ByteArray)
  /** KEM означає обидва види ключів ML-KEM. */
  fun key(id: Int, kind: Store.PqKind): ByteArray?
  /** Одноразовий ключ більше не потрібен. */
  fun use(id: Int)
  /** Ключ особистості пристрою співрозмовника; порожній, якщо невідомий, але сеансу й так можна вірити. */
  fun peer(jid: String, device: Int): ByteArray?
  fun remember(jid: String, device: Int, identity: ByteArray)
}

/** Ключі та сеанси PQ-OMEMO2. Від звичайного OMEMO повністю відокремлені: інший номер пристрою, інші таблиці. Викликається в [CoreThread]. */
internal class PqKeys(private val store: Store, private val me: String) : KeyRing, PqRing {
  private val table = store.pq
  override val identity: ByteArray
  private val pqIdentity: ByteArray
  private val pqPublic: ByteArray
  override val publicKey: ByteArray
  override val device: Int
  private val random = SecureRandom()

  init {
    fun sealSecret(bytes: ByteArray) = VAULT_PREFIX + Base64.encodeToString(Core.vault.encrypt(Base64.encodeToString(bytes, Base64.NO_WRAP)), Base64.NO_WRAP)
    fun saved(name: String): ByteArray? {
      val v = store.option(name) ?: return null
      if (v.startsWith(VAULT_PREFIX)) return Base64.decode(Core.vault.decrypt(Base64.decode(v.removePrefix(VAULT_PREFIX), Base64.NO_WRAP)), Base64.NO_WRAP)
      val raw = Base64.decode(v, Base64.NO_WRAP)
      if (name in SECRET_NAMES) store.setOption(name, sealSecret(raw))
      return raw
    }
    val old = NAMES.map(::saved)
    val all = if (old.all { it != null }) old.map { it!! } else PqNative.identity().toList()
    identity = all[0]; publicKey = all[1]; pqIdentity = all[2]; pqPublic = all[3]
    device = if (old[0] != null) store.option(DEVICE)!!.toInt() else 1 + random.nextInt(Int.MAX_VALUE - 1)
    if (old[0] == null) store.transaction {
      NAMES.zip(all).forEach { (name, bytes) -> store.setOption(name, if (name in SECRET_NAMES) sealSecret(bytes) else Base64.encodeToString(bytes, Base64.NO_WRAP)) }
      store.setOption(DEVICE, device.toString())
    }
  }

  override val ownFingerprint get() = PqPayload.fingerprint(publicKey, pqPublic)
  /** Без закріпленого постквантового ключа звіряти нічого. */
  override fun fingerprint(d: DeviceRow) = d.identity?.let { id -> store.pin(d.jid, id)?.let { PqPayload.fingerprint(id, it) } }.orEmpty()

  // Опубліковане

  override fun refill(now: Long) = store.transaction {
    var next = store.option(NEXT)?.toIntOrNull() ?: 1
    fun id() = next.also { next = if (next >= MAX_ID) 1 else next + 1 }
    fun add(kind: Store.PqKind, count: Int, make: (Int) -> Array<ByteArray>) = repeat(count) {
      val id = id()
      val made = make(id)
      store.addPqKey(PqKeyRow(kind, id, made[0], made[1], made.getOrElse(2) { ByteArray(0) }, now))
    }
    add(Store.PqKind.PRE, PRE_KEYS - store.pqKeys(Store.PqKind.PRE).size) { PqNative.preKey(it) }
    add(Store.PqKind.KEM, KEM_KEYS - store.pqKeys(Store.PqKind.KEM).size) { PqNative.kemKey(identity, it, now) }
    fun rotate(kind: Store.PqKind, make: (Int) -> Array<ByteArray>) {
      if (store.pqKeys(kind).firstOrNull().let { it == null || now - it.millis > ROTATE_MILLIS }) add(kind, 1, make)
    }
    rotate(Store.PqKind.SIGNED) { PqNative.signedKey(identity, it, now) }
    rotate(Store.PqKind.LAST) { PqNative.kemKey(identity, it, now) }
    // Старі ще потрібні повідомленням, які досі в дорозі
    store.dropOldPqKeys(now - KEEP_MILLIS)
    store.setOption(NEXT, next.toString())
  }

  override fun bundle(): Bundle {
    val signed = store.pqKeys(Store.PqKind.SIGNED).first()
    val last = store.pqKeys(Store.PqKind.LAST).first()
    val kem = store.pqKeys(Store.PqKind.KEM)
    val (first, second) = PqNative.signBundle(identity, pqIdentity, signed.id, signed.key, last.id, last.key, kem.map { it.id }.toIntArray(), kem.map { it.key }.toTypedArray())
    return Bundle(signed.id, signed.key, signed.signature, publicKey, store.pqKeys(Store.PqKind.PRE).associate { it.id to it.key },
      Bundle.Pq(kemOf(last), kem.map(::kemOf), pqPublic, first, second))
  }
  private fun kemOf(k: PqKeyRow) = Bundle.KemKey(k.id, k.key, k.signature)

  override fun hasUsed() = store.usedPqKeys() > 0
  override fun dropUsed() = store.dropUsedPqKeys()

  // Сеанси

  override fun hasSession(jid: String, device: Int) = table.session(jid, device) != null

  /** Запам'ятовує постквантовий ключ особистості; false, якщо раніше був інший. */
  private fun pin(jid: String, identity: ByteArray, pq: ByteArray): Boolean {
    val old = store.pin(jid, identity)
    if (old == null) store.setPin(jid, identity, pq)
    return old == null || old.contentEquals(pq)
  }

  override fun start(jid: String, device: Int, b: Bundle) {
    val pq = requireNotNull(b.pq) { "no post-quantum keys" }
    require(b.preKeys.isNotEmpty()) { "no one-time keys" }
    val pre = b.preKeys.keys.toList().let { it[random.nextInt(it.size)] }
    val chosen = if (pq.keys.isEmpty()) -1 else random.nextInt(pq.keys.size)
    val (session) = PqNative.start(identity, me, this.device, jid, device, table.session(jid, device),
      arrayOf(b.identity, b.signedKey, b.signature, b.preKeys.getValue(pre), pq.last.key, pq.last.signature, pq.identity, pq.signature, pq.identitySignature),
      b.signedId, pre, pq.last.id, chosen, pq.keys.map { it.id }.toIntArray(), pq.keys.map { it.key }.toTypedArray(), pq.keys.map { it.signature }.toTypedArray())
    check(pin(jid, b.identity, pq.identity)) { "post-quantum identity changed" }
    table.remember(jid, device, b.identity)
    table.setSession(jid, device, session)
  }

  /** Порожній вміст теж загортається в конверт: повідомлення без нього інші клієнти відкидають. */
  override fun seal(o: Outgoing?, address: String, to: List<Pair<String, Int>>): Sealed {
    val key = ByteArray(PqPayload.KEY).also(random::nextBytes)
    val binding = PqPayload.binding(me, address, device)
    val payload = PqPayload.seal(key, binding, Envelope.write(o?.let(Annotations::content).orEmpty(), me, address, System.currentTimeMillis()))
    val keys = to.map { (jid, id) ->
      val (message, session, isFirst) = PqNative.encrypt(identity, me, device, jid, id, checkNotNull(table.session(jid, id)) { "no session" }, key)
      table.setSession(jid, id, session)
      Sealed.Key(id, isFirst[0].toInt() == 1, message, jid)
    }
    val first = keys.filter { it.isPreKey }
    val auth = if (first.isEmpty()) null else {
      val (pq, own) = PqNative.signStart(identity, pqIdentity, me, device, first.map { it.jid }.toTypedArray(), first.map { it.device }.toIntArray(), first.map { it.data }.toTypedArray())
      Sealed.Auth(pqPublic, pq, own)
    }
    return Sealed(device, keys, ByteArray(0), payload, Sealed.Pq(PqPayload.commit(key, binding), auth))
  }

  private fun number(b: ByteArray) = if (b.isEmpty()) null else ByteBuffer.wrap(b).int

  /** Без винятків: викликається всередині ширшої транзакції. У базі щось змінюється лише після успіху. */
  override fun open(jid: String, address: String, s: Sealed, millis: Long) = open(this, jid, address, s, millis)

  override fun session(jid: String, device: Int) = table.session(jid, device)
  override fun setSession(jid: String, device: Int, record: ByteArray) { table.setSession(jid, device, record) }
  override fun key(id: Int, kind: Store.PqKind) = if (kind == Store.PqKind.KEM) store.pqKey(id, kind, Store.PqKind.LAST) else store.pqKey(id, kind)
  override fun use(id: Int) { store.usePqKey(id) }
  override fun peer(jid: String, device: Int) = table.device(jid, device)?.identity
  override fun remember(jid: String, device: Int, identity: ByteArray) { table.remember(jid, device, identity) }
  /** Копія для [Backup]. */
  fun copy() = store.pqRecords(device) + Backup.Record(device, Store.OldKind.PQ_IDENTITY, "", 0, identity)

  fun open(ring: PqRing, jid: String, address: String, s: Sealed, millis: Long): Opened {
    val mine = s.keys.filter { it.device == ring.device && Address.normalize(it.jid) == me }.take(MAX_ATTEMPTS)
    val payload = s.payload
    if (mine.isEmpty()) return if (payload == null) Opened.Empty else Opened.Unreadable(false, "not for this device")
    val first = mine.filter { it.isPreKey }.mapNotNull { k -> try { k to PqNative.inspect(k.data) } catch (_: IllegalStateException) { null } }.toMap()
    // Підпис і стабільність ключа перевіряються до розшифрування; у базу нічого не пишемо до перевірки конверта (SEC-03)
    val startKey = if (first.isNotEmpty()) {
      val identity = first.values.first()[0]
      val old = table.device(jid, s.device)
      if (old?.identity != null && old.isUsable && !old.identity.contentEquals(identity)) return Opened.Unreadable(false, "identity changed")
      checkStart(jid, s, first.values)?.let { return Opened.Unreadable(false, it) }
      identity to s.pq!!.auth!!.key
    } else null

    var failure = "no usable key"
    for (key in mine) {
      val info = first[key]
      if (key.isPreKey && info == null) continue
      val result = try {
        PqNative.decrypt(ring.identity, me, ring.device, jid, s.device, ring.session(jid, s.device), key.data, key.isPreKey,
          info?.let { number(it[1]) }?.let { ring.key(it, Store.PqKind.PRE) }, info?.let { ring.key(number(it[2])!!, Store.PqKind.SIGNED) },
          info?.let { ring.key(number(it[3])!!, Store.PqKind.KEM) })
      } catch (e: IllegalStateException) {
        failure = e.message.orEmpty()
        if (failure.startsWith("duplicate")) return Opened.Duplicate
        continue
      }
      val (secret, session, isNew, counter, ratchet) = result
      val identity = info?.get(0) ?: ring.peer(jid, s.device) ?: return Opened.Unreadable(true, "unknown identity")
      val envelope = if (payload == null) null else {
        val opened = try {
          Envelope.read(PqPayload.open(secret, PqPayload.binding(jid, address, s.device), payload, s.pq!!.commit))
        } catch (e: GeneralSecurityException) {
          return Opened.Unreadable(false, "${e.javaClass.simpleName}: ${e.message}")
        } catch (e: IOException) {
          return Opened.Unreadable(false, "envelope: ${e.message}")
        }
        if (Address.normalize(opened.from) != jid || Address.normalize(opened.to) != address) return Opened.Unreadable(false, "envelope for someone else")
        if (opened.millis - System.currentTimeMillis() > SKEW_MILLIS || abs(opened.millis - millis) > SKEW_MILLIS) return Opened.Unreadable(false, "sent at another time")
        opened
      }
      if (info != null) {
        if (isNew[0].toInt() == 1) {
          // Довготривалий ключ не стирається, тож повтор того самого початку впізнаємо самі
          if (!store.addPqStart(number(info[3])!!, number(info[2])!!, info[4])) return Opened.Duplicate
          number(info[1])?.let(ring::use)
          ring.use(number(info[3])!!)
        }
        if (startKey != null && !pin(jid, startKey.first, startKey.second)) return Opened.Unreadable(false, "post-quantum identity changed")
        ring.remember(jid, s.device, info[0])
      }
      ring.setSession(jid, s.device, session)
      if (envelope == null) return Opened.Empty
      return Opened.Text("", envelope.message, identity.joinToString("") { "%02x".format(it) }, if (number(counter)!! >= HEARTBEAT) ratchet else null)
    }
    return Opened.Unreadable(true, failure)
  }

  /** Повертає причину відмови; базу не змінює. */
  private fun checkStart(jid: String, s: Sealed, info: Collection<Array<ByteArray>>): String? {
    val identity = info.first()[0]
    if (info.any { !it[0].contentEquals(identity) }) return "different identities"
    val auth = s.pq!!.auth ?: return "the start of the session is not signed"
    val all = s.keys.filter { it.isPreKey }
    val isValid = try {
      PqNative.checkStart(jid, s.device, identity, auth.key, auth.signature, auth.identitySignature, all.map { it.jid }.toTypedArray(), all.map { it.device }.toIntArray(), all.map { it.data }.toTypedArray())
    } catch (_: IllegalStateException) {
      false
    }
    val pinned = store.pin(jid, identity)
    return if (!isValid) "bad signature of the session start" else if (pinned != null && !pinned.contentEquals(auth.key)) "post-quantum identity changed" else null
  }

  private companion object {
    const val DEVICE = "pq_device"
    const val NEXT = "pq_next"
    const val VAULT_PREFIX = "v1:"
    val NAMES = listOf("pq_identity", "pq_identity_public", "pq_dsa", "pq_dsa_public")
    val SECRET_NAMES = setOf("pq_identity", "pq_dsa")
    const val PRE_KEYS = 100
    /** Кожен важить понад 2 КБ, а набір завантажують цілим. */
    const val KEM_KEYS = 32
    const val MAX_ID = 0xffffff - 1
    const val MAX_ATTEMPTS = 8
    const val HEARTBEAT = 53
    const val DAY = 24L * 3600 * 1000
    const val ROTATE_MILLIS = 30 * DAY
    const val KEEP_MILLIS = 90 * DAY
    const val SKEW_MILLIS = 7 * DAY
  }
}
