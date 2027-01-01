package jabberx.core

import android.util.Base64
import android.util.Log
import org.jivesoftware.smack.packet.Message
import org.jivesoftware.smackx.chat_markers.element.ChatMarkersElements
import org.jivesoftware.smackx.receipts.DeliveryReceipt
import java.util.UUID

/**
 * OMEMO: для кого шифрувати, що робити з непрочитним.
 *
 * Кожен вид має власний екземпляр з окремими ключами, сеансами й номером пристрою.
 */
internal class Omemo(a: Account, private val scheme: Scheme) : Encryption(a) {
  private val table get() = if (isPq) store.pq else store.omemo
  private val isPq = scheme == Scheme.PQ
  val keys: KeyRing by lazy { if (isPq) PqKeys(store, me) else OmemoKeys(store) }
  /** Автора засвідчує лише PQ-OMEMO2. */
  val publicKey get() = keys.publicKey
  override val signer get() = if (isPq) keys.publicKey.joinToString("") { "%02x".format(it) } else ""
  private val isAvailable get() = !isPq || PqNative.isAvailable

  /** Чиї списки пристроїв отримано в цьому з'єднанні. */
  private val known = HashSet<String>()
  private val asked = HashSet<Any>()
  /** Чиї сервери не дозволили подивитися на пристрої. */
  private val refused = HashSet<String>()
  /** Скільки разів поспіль сервер людини не відповів. */
  private val misses = HashMap<String, Int>()
  /** Пристрої, ключів яких немає або вони пошкоджені. */
  private val unusable = HashSet<Pair<String, Int>>()
  private val healed = HashSet<Pair<String, Int>>()
  /** Кому відповісти, щоб відправник перестав додавати до повідомлень дані для початку сеансу. */
  private val toConfirm = LinkedHashSet<Pair<String, Int>>()
  /** Ключі храповика, на які вже відповіли. */
  private val beaten = HashSet<String>()
  private var isPublished = false
  private var announced = 0

  // Власні ключі

  fun connected() {
    if (!isAvailable) return
    for (set in listOf(known, asked, refused, unusable, healed)) set.clear()
    misses.clear()
    isPublished = false
    announced = 0
    askOwn()
  }

  private fun askOwn() {
    transport?.fetchDevices(scheme, me, a.later { list ->
      if (!a.isConnected || isPublished) return@later
      if (list == null) {
        CoreThread.postDelayed({ if (a.isConnected && !isPublished) askOwn() }, 30.0)
        return@later
      }
      known += me
      setDevices(me, list.ids)
      // Набір PQ-OMEMO2 важить близько 80 КБ, тож цілим звіряється не частіше разу на добу
      val checked = store.option(CHECKED)?.toLongOrNull() ?: 0L
      if (isPq && keys.device in list.ids && !keys.hasUsed() && System.currentTimeMillis() - checked in 0..DAY) return@later announce()
      transport?.fetchBundle(scheme, me, keys.device, a.later { old ->
        keys.refill()
        val new = keys.bundle()
        val isSame = old != null && old.signedId == new.signedId && old.identity.contentEquals(new.identity) && old.preKeys.keys == new.preKeys.keys &&
          old.pq?.last?.id == new.pq?.last?.id && old.pq?.keys?.map { it.id }?.toSet() == new.pq?.keys?.map { it.id }?.toSet()
        // Спершу ключі, потім номер: інакше хтось побачить пристрій без ключів
        if (isSame) announce() else publish(new) { announce() }
      })
    })
  }

  private fun publish(b: Bundle, then: () -> Unit) {
    transport?.publishBundle(scheme, keys.device, b, a.later { error ->
      if (error == null) { if (isPq) store.setOption(CHECKED, System.currentTimeMillis().toString()); then() } else Log.w(TAG, "$scheme: ключі не опубліковано: $error")
    })
  }

  private fun ownDevices() = table.devices(me).filter { it.isActive }.map { it.device }

  private fun announce() {
    isPublished = true
    val list = ownDevices()
    // Два клієнти могли б нескінченно виправляти список один за одним
    if (keys.device in list || announced++ >= 5) return
    transport?.publishDevices(scheme, list + keys.device, a.later { error ->
      if (error != null) Log.w(TAG, "$scheme: пристрій не оголошено: $error")
      else setDevices(me, list + keys.device)
    })
  }

  fun onDevices(jid: String, list: List<Int>) {
    known += jid
    refused -= jid
    misses.remove(jid)
    setDevices(jid, list)
    if (jid == me && isPublished) announce()
    a.flushPending()
  }

  private fun setDevices(jid: String, list: List<Int>) = store.transaction {
    val old = table.devices(jid).associateBy { it.device }
    val now = System.currentTimeMillis()
    for (id in list) {
      val d = old[id]
      if (d == null) table.setDevice(DeviceRow(jid, id, null, KeyTrust.UNDECIDED, true, now))
      else if (!d.isActive) table.setDevice(DeviceRow(jid, id, d.identity, d.trust, true, now))
    }
    for (d in old.values) if (d.isActive && d.device !in list) table.setDevice(DeviceRow(jid, d.device, d.identity, d.trust, false, d.seen))
  }

  /** Прибирає власний пристрій, яким більше не користуються. */
  fun removeOwn(device: Int, done: (String?) -> Unit) {
    val rest = ownDevices() - device
    transport?.publishDevices(scheme, rest, a.later { error ->
      if (error == null) {
        setDevices(me, rest)
        transport?.removeBundle(scheme, device)
      }
      done(error)
    }) ?: done("No connection")
  }

  // Надсилання

  override fun retry(peer: PeerRow) {
    val people = if (peer.isRoom) a.groups.readers(peer.id).orEmpty() else listOf(peer.jid)
    for (jid in people) {
      if (jid in refused || table.devices(jid).none { it.isActive }) known -= jid
      unusable.removeAll { it.first == jid }
    }
  }

  override fun plan(peer: PeerRow, isRequired: Boolean): Plan {
    if (isNeverEncrypted(peer)) return Plan.Plain
    if (!isAvailable) return Plan.Fail("Post-quantum encryption does not work on this device.")
    val people = if (!peer.isRoom) listOf(peer.jid) else {
      if (!a.groups.isDescribed(peer.id)) return Plan.Wait
      a.groups.readers(peer.id) ?: return if (isRequired) Plan.Fail("This group is open to anyone or hides addresses, so messages in it can’t be encrypted. You can turn encryption off for this chat.") else Plan.Plain
    }

    for (jid in people + me) if (jid !in known) {
      val count = misses[jid] ?: 0
      // Раніше отриманий список теж годиться: без відповіді новішого немає звідки взяти
      if (count > 0 && (jid == me || table.devices(jid).any { it.isActive })) continue
      if (count >= 3) {
        misses.remove(jid)
        return Plan.Fail("The server of ${nameOf(jid)} does not respond, so it is unknown whether the message can be encrypted. Try again later.")
      }
      askDevices(jid)
    }
    if ((people + me).any { it in asked }) return Plan.Wait

    val devices = people.associateWith { jid -> table.devices(jid).filter { it.isActive } }
    devices.entries.firstOrNull { it.value.isEmpty() }?.let { (jid, _) ->
      return Plan.Fail(
        if (jid in refused) "The server of ${nameOf(jid)} does not let you see their encryption keys. They may be visible to contacts only."
        else if (isPq) "${nameOf(jid)} can’t read messages with post-quantum encryption. You can choose another encryption for this chat."
        else "${nameOf(jid)} can’t read encrypted messages. You can turn encryption off for this chat.", true)
    }
    val all = devices.values.flatten() + table.devices(me).filter { it.isActive && it.device != keys.device }
    for (d in all) {
      val id = d.jid to d.device
      if (d.trust != KeyTrust.DISTRUSTED && !keys.hasSession(d.jid, d.device) && id !in unusable) askBundle(id)
    }
    if (all.any { (it.jid to it.device) in asked }) return Plan.Wait
    all.filter(::isNew).ifEmpty { null }?.let { new -> return Plan.Ask(new.map(::keyOf)) }

    fun canRead(d: DeviceRow) = d.isUsable && keys.hasSession(d.jid, d.device)
    for ((jid, list) in devices) if (list.none(::canRead)) {
      // Наступна спроба питатиме знову
      unusable.removeAll { it.first == jid }
      return if (list.any { it.trust == KeyTrust.DISTRUSTED }) Plan.Fail("You don’t trust any device of ${nameOf(jid)}.")
      else Plan.Fail("The encryption keys of ${nameOf(jid)} are not available. Try again or turn encryption off for this chat.", true)
    }
    return Plan.Encrypt(scheme, all.filter(::canRead).map { it.jid to it.device })
  }

  private fun isNew(d: DeviceRow) = d.identity != null && d.trust == KeyTrust.UNDECIDED
  private fun keyOf(d: DeviceRow) = EncryptionKey(d.jid, nameOf(d.jid), d.device, keys.fingerprint(d), d.trust, false, d.jid == me, scheme.mode)

  override fun undecided(peer: PeerRow): List<EncryptionKey> {
    if (isNeverEncrypted(peer) || !isAvailable) return emptyList()
    val people = if (peer.isRoom) a.groups.readers(peer.id) ?: return emptyList() else listOf(peer.jid)
    return (people + me).flatMap { table.devices(it) }.filter { it.isActive && isNew(it) }.map(::keyOf)
  }

  private fun askDevices(jid: String) {
    if (!asked.add(jid)) return
    transport?.fetchDevices(scheme, jid, a.later { list ->
      if (!asked.remove(jid) || !a.isConnected) return@later
      if (list != null && !list.isRefused) return@later onDevices(jid, list.ids)
      // Раніше отримані пристрої лишаються: відмова не означає, що їх більше немає
      if (list != null) { known += jid; refused += jid } else misses[jid] = (misses[jid] ?: 0) + 1
      a.flushPending()
    })
  }

  private fun askBundle(id: Pair<String, Int>) {
    if (!asked.add(id)) return
    transport?.fetchBundle(scheme, id.first, id.second, a.later { b ->
      if (!asked.remove(id) || !a.isConnected) return@later
      if (!begin(id, b)) unusable += id
      a.flushPending()
    })
  }

  private fun begin(id: Pair<String, Int>, b: Bundle?): Boolean = try {
    if (b != null) store.transaction { keys.start(id.first, id.second, b) }
    b != null
  } catch (e: Exception) {
    Log.w(TAG, "$scheme: ключі ${id.first}/${id.second}: ${e.message}")
    false
  }

  override fun seal(o: Outgoing, plan: Plan): Outgoing =
    if (plan !is Plan.Encrypt) o else o.copy(sealed = store.transaction { keys.seal(o, o.to, plan.to) })

  /** Позначка доставки чи прочитання; false, якщо зашифрувати її зараз не вийде. */
  fun sendMark(o: Outgoing, peer: PeerRow): Boolean {
    val plan = plan(peer, true) as? Plan.Encrypt ?: return false
    transport?.sendMessage(seal(o, plan))
    return true
  }

  override fun describe(peer: PeerRow?, done: (ChatEncryption) -> Unit) = describe(peer, 20, done)

  /** Чекає на ключі, але недовго. */
  private fun describe(peer: PeerRow?, attempts: Int, done: (ChatEncryption) -> Unit) {
    if (peer != null && attempts == 20) retry(peer)
    val plan = if (peer == null) Plan.Plain else if (!isAvailable) plan(peer, true) else if (!a.isConnected) Plan.Fail("No connection") else plan(peer, true)
    if (plan is Plan.Wait && attempts > 0) return CoreThread.postDelayed({ if (!a.isClosed) describe(peer, attempts - 1, done) }, 0.4)
    val people = if (peer == null || isNeverEncrypted(peer)) emptyList() else if (peer.isRoom) a.groups.readers(peer.id).orEmpty() else listOf(peer.jid)
    if (!isAvailable) return done(ChatEncryption(OFF, if (peer == null) "" else (plan as Plan.Fail).reason, emptyArray(), false))
    val own = EncryptionKey(me, a.displayName(a.me), keys.device, keys.ownFingerprint, KeyTrust.VERIFIED, true, true, scheme.mode)
    val others = (people + me).flatMap { jid -> table.devices(jid) }.filter { it.isActive && !(it.jid == me && it.device == keys.device) }.map(::keyOf)
    val mode = peer?.let { store.chat(it.id)?.let(a::effectiveMode) } ?: OFF
    val problem = when (plan) {
      is Plan.Fail -> plan.reason
      Plan.Wait -> "The server does not respond."
      Plan.Plain -> if (peer == null) "" else if (peer.id == a.me.id) "Messages to yourself are not encrypted." else "Encryption is not available in this chat."
      is Plan.Ask -> "New keys need your confirmation before a message can be sent."
      is Plan.Encrypt -> ""
    }
    done(ChatEncryption(mode, problem, (others + own).toTypedArray(), PqNative.isAvailable))
  }

  override fun setTrust(jid: String, device: Int, trust: KeyTrust): Boolean {
    val d = table.device(jid, device) ?: return false
    if (d.identity == null && trust != KeyTrust.DISTRUSTED) return false
    table.setDevice(DeviceRow(jid, device, d.identity, trust, d.isActive, d.seen))
    a.flushPending()
    return true
  }

  // Ключі з резервних копій

  private var old: Map<Int, OldRing>? = null
  private fun old() = old ?: (if (!isAvailable) emptyMap() else store.oldDevices(isPq).associateWith { if (isPq) OldPqKeys(store, it, keys as PqKeys) else OldKeys(store, it) }).also { old = it }
  /** Відкрите старими ключами, доки повідомлення не збережено. */
  private val revealed = HashMap<String, Opened.Text>()
  private fun idOf(s: Sealed) = Base64.encodeToString(s.pq?.commit ?: s.iv, Base64.NO_WRAP) + s.device
  private fun Sealed.isForUs() = keys.any { it.device == this@Omemo.keys.device && (!isPq || Address.normalize(it.jid) == me) }

  /** Запам'ятовує ключі інших пристроїв; false, якщо таких немає. */
  fun addOld(list: List<Backup.Record>): Boolean {
    val kind = if (isPq) Store.OldKind.PQ_IDENTITY else Store.OldKind.IDENTITY
    val devices = list.filter { it.kind == kind && it.device != keys.device }.map { it.device }.toSet()
    if (devices.isEmpty() || !isAvailable) return false
    store.transaction {
      store.setOldKeys(list.filter { it.kind.isPq == isPq && it.device in devices })
      // Пошкоджена особистість кине виняток уже тут
      old = null
      old()
    }
    return true
  }

  /** Відкриває призначене лише старим пристроям, від давніх до нових: інакше сеанс випередив би сам себе. */
  fun reveal(list: List<ChatMessage>) {
    revealed.clear()
    val old = old()
    if (old.isEmpty()) return
    for (m in list) {
      val s = m.sealed ?: continue
      if (s.scheme != scheme || s.payload == null || s.isForUs()) continue
      val ring = s.keys.firstNotNullOfOrNull { old[it.device] } ?: continue
      val (_, jid, outgoing) = senderOf(m) ?: continue
      val result = ring.open(jid ?: continue, if (outgoing || m.isRoom) m.peer else me, s, m.millis)
      if (result is Opened.Text) revealed[idOf(s)] = result
      else if (result is Opened.Unreadable) Log.w(TAG, "$scheme: ключі копії не відкрили повідомлення від $jid/${s.device}: ${result.reason}")
    }
  }

  override fun isRevealed(m: ChatMessage) = m.sealed != null && idOf(m.sealed) in revealed

  // Отримання

  override fun open(m: ChatMessage, peer: PeerRow?, jid: String?, outgoing: Boolean, isHistory: Boolean): ChatMessage? {
    val s = m.sealed!!
    if (!isAvailable) return if (m.isShown) m.copy(body = UNREADABLE) else null
    // Те, що надіслав цей пристрій, він не може відкрити сам
    if (outgoing && s.device == keys.device) return null
    val address = if (outgoing || m.isRoom) m.peer else me
    val result = if (jid == null) Opened.Unreadable(false, "hidden address") else revealed.remove(idOf(s)) ?: keys.open(jid, address, s, m.millis)
    if (jid != null) {
      val id = jid to s.device
      val isAcquainted = outgoing || m.isRoom || peer?.inRoster == true
      // Незнайомець не повинен дізнаватися, що ми в мережі
      if (isAcquainted && result !is Opened.Unreadable && s.keys.any { it.device == keys.device && it.isPreKey }) toConfirm += id
      if (isAcquainted && !isHistory && result is Opened.Unreadable && result.isBroken) heal(id)
      val ratchet = (result as? Opened.Text)?.ratchet
      if (isAcquainted && ratchet != null && table.device(jid, s.device)?.isUsable == true && beaten.add(ratchet.joinToString())) toConfirm += id
    }
    return when (result) {
      Opened.Empty, Opened.Duplicate -> null
      is Opened.Unreadable -> {
        Log.w(TAG, "$scheme: не розшифровано від $jid/${s.device}: ${result.reason}")
        if (m.isShown) m.copy(body = UNREADABLE) else null
      }
      is Opened.Text -> {
        val opened = if (result.message == null) opened(m, result.text) else opened(m, result.message, result.signer)
        if (table.device(jid!!, s.device)?.trust == KeyTrust.DISTRUSTED) return if (opened.isAction || opened.body.isEmpty()) null else m.copy(body = DISTRUSTED)
        opened
      }
    }
  }

  /** Чи варто згадувати про повідомлення, якого не вийшло відкрити. Вміст PQ-OMEMO2 може бути й самою позначкою прочитання. */
  private val ChatMessage.isShown get() = replaces.isEmpty() && sealed!!.payload != null && (!isPq || isRoom || markable || wantsReceipt)

  private fun opened(m: ChatMessage, inner: Message, signer: String): ChatMessage {
    val extra = Annotations.read(inner)
    val file = Attachments.read(inner, extra.body, true)
    return m.copy(body = file?.url ?: extra.body, attachment = file, reply = extra.reply, replaces = extra.replaces, retracts = extra.retracts,
      reactsTo = extra.reactsTo, reactions = extra.reactions, isPlain = extra.isPlain, signer = signer,
      deliveredId = DeliveryReceipt.from(inner)?.id ?: ChatMarkersElements.ReceivedExtension.from(inner)?.id.orEmpty(),
      displayedId = ChatMarkersElements.DisplayedExtension.from(inner)?.id.orEmpty())
  }

  // Дзвінки: відбиток ключа розмови, зашифрований для одного пристрою

  val device: Int? get() = if (isAvailable && isPublished) keys.device else null
  fun isTrusted(jid: String, device: Int) = table.device(jid, device)?.isUsable == true

  /** [done] отримує true, якщо пристрою довіряють і для нього можна шифрувати. */
  fun prepareCall(jid: String, device: Int, done: (Boolean) -> Unit) {
    if (!isAvailable) return done(false)
    if (keys.hasSession(jid, device)) return done(isTrusted(jid, device))
    transport?.fetchBundle(scheme, jid, device, a.later { b -> begin(jid to device, b); done(keys.hasSession(jid, device) && isTrusted(jid, device)) }) ?: done(false)
  }

  fun sealCall(jid: String, device: Int, text: String): Sealed? =
    if (keys.hasSession(jid, device)) store.transaction { (keys as OmemoKeys).seal(text.toByteArray(), listOf(jid to device)) } else null

  /** null: відкрити не вдалося або пристрою не довіряють. */
  fun openCall(jid: String, s: Sealed): String? {
    val result = store.transaction { (keys as OmemoKeys).open(jid, s) }
    if (result !is Opened.Text) { Log.w(TAG, "Дзвінок: ключ від $jid/${s.device} не відкрито"); return null }
    if (s.keys.any { it.device == keys.device && it.isPreKey }) { toConfirm += jid to s.device; settle() }
    return if (table.device(jid, s.device)?.trust == KeyTrust.DISTRUSTED) null else result.text
  }

  /** Починає сеанс наново і повідомляє про це відправника: його наступні повідомлення вже відкриються. */
  private fun heal(id: Pair<String, Int>) {
    if (!healed.add(id)) return
    transport?.fetchBundle(scheme, id.first, id.second, a.later { b ->
      // Не дозволяємо серверові підмінити вже відомий ключ особистості через авто-відновлення сеансу (SEC-03)
      val old = table.device(id.first, id.second)?.identity
      if (b != null && (old == null || old.contentEquals(b.identity)) && begin(id, b)) confirm(id)
    })
  }

  private fun confirm(id: Pair<String, Int>) {
    if (table.device(id.first, id.second)?.trust == KeyTrust.DISTRUSTED || !keys.hasSession(id.first, id.second)) return
    val s = store.transaction { keys.seal(null, id.first, listOf(id)) }
    transport?.sendMessage(Outgoing(id.first, UUID.randomUUID().toString(), false, sealed = s))
  }

  /** Використані одноразові ключі більше не знадобляться. */
  override fun settle() {
    toConfirm.toList().also { toConfirm.clear() }.forEach(::confirm)
    if (!isPublished || !keys.hasUsed()) return
    keys.dropUsed()
    keys.refill()
    publish(keys.bundle()) {}
  }

  companion object {
    const val AUTO = -1
    const val OFF = 0
    const val ON = 1
    /** PQ-OMEMO2. */
    const val PQ = 2
    /** OpenPGP (XEP-0027). Вмикає його лише сама людина. */
    const val PGP = 3
    private const val CHECKED = "pq_checked"
    private const val DAY = 24L * 3600 * 1000
    const val UNREADABLE = "🔒 This message is encrypted and can’t be read on this device."
    const val DISTRUSTED = "🔒 This message came from a device you don’t trust."
  }
}
