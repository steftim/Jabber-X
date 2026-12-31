package jabberx.core

import android.util.Log
import java.util.UUID

/**
 * Рішення щодо шифрування: коли, для кого, що робити з непрочитним. Частина [Account], викликається в [CoreThread].
 *
 * Головне правило: чат, у якому шифрування вже було, ніколи сам не повертається до відкритого тексту.
 */
internal class Omemo(private val a: Account) {
  private val store get() = a.store
  private val transport get() = a.transport
  private val me get() = a.me.jid
  val keys by lazy { OmemoKeys(store) }

  /** Чиї списки пристроїв отримано в цьому з'єднанні. */
  private val known = HashSet<String>()
  private val asked = HashSet<Any>()
  /** Скільки разів поспіль сервер людини не відповів. */
  private val misses = HashMap<String, Int>()
  /** Пристрої, ключів яких немає або вони пошкоджені. */
  private val unusable = HashSet<Pair<String, Int>>()
  private val healed = HashSet<Pair<String, Int>>()
  /** Кому відповісти, щоб відправник перестав додавати до повідомлень дані для початку сеансу. */
  private val toConfirm = LinkedHashSet<Pair<String, Int>>()
  private var isPublished = false
  private var announced = 0

  var isDefault: Boolean
    get() = store.option(ENABLED) != "false"
    set(value) = store.setOption(ENABLED, value.toString())

  // Власні ключі

  fun connected() {
    for (set in listOf(known, asked, unusable, healed)) set.clear()
    misses.clear()
    isPublished = false
    announced = 0
    askOwn()
  }

  private fun askOwn() {
    transport?.fetchDevices(me, a.later { list ->
      if (!a.isConnected || isPublished) return@later
      if (list == null) {
        CoreThread.postDelayed({ if (a.isConnected && !isPublished) askOwn() }, 30.0)
        return@later
      }
      known += me
      setDevices(me, list)
      transport?.fetchBundle(me, keys.device, a.later { old ->
        keys.refill()
        val new = keys.bundle()
        val isSame = old != null && old.signedId == new.signedId && old.identity.contentEquals(new.identity) && old.preKeys.keys == new.preKeys.keys
        // Спершу ключі, потім номер: інакше хтось побачить пристрій без ключів
        if (isSame) announce() else publish(new) { announce() }
      })
    })
  }

  private fun publish(b: Bundle, then: () -> Unit) {
    transport?.publishBundle(keys.device, b, a.later { error ->
      if (error == null) then() else Log.w(TAG, "OMEMO: ключі не опубліковано: $error")
    })
  }

  private fun ownDevices() = store.devices(me).filter { it.isActive }.map { it.device }

  private fun announce() {
    isPublished = true
    val list = ownDevices()
    // Два клієнти могли б нескінченно виправляти список один за одним
    if (keys.device in list || announced++ >= 5) return
    transport?.publishDevices(list + keys.device, a.later { error ->
      if (error != null) Log.w(TAG, "OMEMO: пристрій не оголошено: $error")
      else setDevices(me, list + keys.device)
    })
  }

  fun onDevices(jid: String, list: List<Int>) {
    known += jid
    misses.remove(jid)
    setDevices(jid, list)
    if (jid == me && isPublished) announce()
    a.flushPending()
  }

  private fun setDevices(jid: String, list: List<Int>) = store.transaction {
    val old = store.devices(jid).associateBy { it.device }
    val now = System.currentTimeMillis()
    for (id in list) {
      val d = old[id]
      if (d == null) store.setDevice(DeviceRow(jid, id, null, KeyTrust.UNDECIDED, true, now))
      else if (!d.isActive) store.setDevice(DeviceRow(jid, id, d.identity, d.trust, true, now))
    }
    for (d in old.values) if (d.isActive && d.device !in list) store.setDevice(DeviceRow(jid, d.device, d.identity, d.trust, false, d.seen))
  }

  /** Прибирає власний пристрій, яким більше не користуються. */
  fun removeOwn(device: Int, done: (String?) -> Unit) {
    val rest = ownDevices() - device
    transport?.publishDevices(rest, a.later { error ->
      if (error == null) {
        setDevices(me, rest)
        transport?.removeBundle(device)
      }
      done(error)
    }) ?: done("No connection")
  }

  // Надсилання

  sealed interface Plan {
    object Plain : Plan
    /** Ключі ще завантажуються; після відповіді черга переглядається знову. */
    object Wait : Plan
    class Encrypt(val to: List<Pair<String, Int>>) : Plan
    /** Повідомлення чекає, доки людина вирішить, чи довіряти новим ключам. */
    class Ask(val keys: List<EncryptionKey>) : Plan
    class Fail(val reason: String) : Plan
  }

  fun plan(peer: PeerRow, mode: Int = store.chat(peer.id)!!.encryption): Plan {
    if (peer.id == a.me.id || peer.kind == Store.OCCUPANT || mode == OFF || mode == AUTO && !isDefault) return Plan.Plain
    val isRequired = mode == ON
    val people = if (!peer.isRoom) listOf(peer.jid) else {
      if (!a.groups.isDescribed(peer.id)) return Plan.Wait
      a.groups.readers(peer.id) ?: return if (isRequired) Plan.Fail("This group is open to anyone or hides addresses, so messages in it can’t be encrypted. You can turn encryption off for this chat.") else Plan.Plain
    }
    if (people.isEmpty() && !isRequired) return Plan.Plain

    for (jid in people + me) if (jid !in known) {
      val count = misses[jid] ?: 0
      // Раніше отриманий список теж годиться: без відповіді новішого немає звідки взяти
      if (count > 0 && (jid == me || store.devices(jid).any { it.isActive })) continue
      if (count >= 3) {
        misses.remove(jid)
        return Plan.Fail("The server of ${nameOf(jid)} does not respond, so it is unknown whether the message can be encrypted. Try again later.")
      }
      askDevices(jid)
    }
    if ((people + me).any { it in asked }) return Plan.Wait

    val devices = people.associateWith { jid -> store.devices(jid).filter { it.isActive } }
    devices.entries.firstOrNull { it.value.isEmpty() }?.let { (jid, _) ->
      return if (isRequired) Plan.Fail("${nameOf(jid)} can’t read encrypted messages. You can turn encryption off for this chat.") else Plan.Plain
    }
    val all = devices.values.flatten() + store.devices(me).filter { it.isActive && it.device != keys.device }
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
      return Plan.Fail(when {
        list.any { it.trust == KeyTrust.DISTRUSTED } -> "You don’t trust any device of ${nameOf(jid)}."
        else -> "The encryption keys of ${nameOf(jid)} are not available. Try again or turn encryption off for this chat."
      })
    }
    return Plan.Encrypt(all.filter(::canRead).map { it.jid to it.device })
  }

  private fun isNew(d: DeviceRow) = d.identity != null && d.trust == KeyTrust.UNDECIDED
  private fun keyOf(d: DeviceRow) = EncryptionKey(d.jid, nameOf(d.jid), d.device, d.fingerprint, d.trust, false, d.jid == me)

  /** Уже відомі ключі учасників чату, про які людину ще не питали. */
  fun undecided(peer: PeerRow): List<EncryptionKey> {
    if (peer.id == a.me.id || peer.kind == Store.OCCUPANT || store.chat(peer.id)?.encryption == OFF) return emptyList()
    val people = if (peer.isRoom) a.groups.readers(peer.id) ?: return emptyList() else listOf(peer.jid)
    return (people + me).flatMap { store.devices(it) }.filter { it.isActive && isNew(it) }.map(::keyOf)
  }

  private fun nameOf(jid: String) = store.peer(jid)?.let(a::displayName) ?: jid

  private fun askDevices(jid: String) {
    if (!asked.add(jid)) return
    transport?.fetchDevices(jid, a.later { list ->
      if (!asked.remove(jid) || !a.isConnected) return@later
      if (list != null) return@later onDevices(jid, list)
      misses[jid] = (misses[jid] ?: 0) + 1
      a.flushPending()
    })
  }

  private fun askBundle(id: Pair<String, Int>) {
    if (!asked.add(id)) return
    transport?.fetchBundle(id.first, id.second, a.later { b ->
      if (!asked.remove(id) || !a.isConnected) return@later
      if (!begin(id, b)) unusable += id
      a.flushPending()
    })
  }

  private fun begin(id: Pair<String, Int>, b: Bundle?): Boolean = try {
    if (b != null) store.transaction { keys.start(id.first, id.second, b) }
    b != null
  } catch (e: Exception) {
    Log.w(TAG, "OMEMO: ключі ${id.first}/${id.second}: ${e.message}")
    false
  }

  fun seal(o: Outgoing, plan: Plan): Outgoing =
    if (plan !is Plan.Encrypt) o else o.copy(sealed = store.transaction { keys.seal(Annotations.text(o).toByteArray(), plan.to) })

  /** Для екрана налаштувань: чекає на ключі, але недовго. */
  fun describe(peer: PeerRow?, attempts: Int = 20, done: (ChatEncryption) -> Unit) {
    val plan = if (peer == null) Plan.Plain else if (!a.isConnected) Plan.Fail("No connection") else plan(peer, ON)
    if (plan is Plan.Wait && attempts > 0) return CoreThread.postDelayed({ if (!a.isClosed) describe(peer, attempts - 1, done) }, 0.4)
    val people = if (peer == null || peer.id == a.me.id || peer.kind == Store.OCCUPANT) emptyList() else if (peer.isRoom) a.groups.readers(peer.id).orEmpty() else listOf(peer.jid)
    val own = EncryptionKey(me, a.displayName(a.me), keys.device, DeviceRow.fingerprintOf(keys.publicKey), KeyTrust.VERIFIED, true, true)
    val others = (people + me).flatMap { jid -> store.devices(jid) }.filter { it.isActive && !(it.jid == me && it.device == keys.device) }.map(::keyOf)
    val mode = peer?.let { store.chat(it.id)?.encryption } ?: AUTO
    val problem = when (plan) {
      is Plan.Fail -> plan.reason
      Plan.Wait -> "The server does not respond."
      Plan.Plain -> if (peer == null) "" else if (peer.id == a.me.id) "Messages to yourself are not encrypted." else "Encryption is not available in this chat."
      is Plan.Ask -> "New keys need your confirmation before a message can be sent."
      is Plan.Encrypt -> ""
    }
    done(ChatEncryption(if (mode == AUTO) isDefault && (problem.isEmpty() || plan is Plan.Ask) else mode == ON, problem, (others + own).toTypedArray()))
  }

  fun setTrust(jid: String, device: Int, trust: KeyTrust): Boolean {
    val d = store.device(jid, device) ?: return false
    if (d.identity == null && trust != KeyTrust.DISTRUSTED) return false
    store.setDevice(DeviceRow(jid, device, d.identity, trust, d.isActive, d.seen))
    a.flushPending()
    return true
  }

  // Отримання

  /** Розшифровує повідомлення; null: показувати нічого. Уже відоме повертається з будь-яким текстом. */
  fun open(m: ChatMessage, isHistory: Boolean): ChatMessage? {
    val s = m.sealed!!
    val peer = store.peer(m.peer)
    if (m.isRoom && peer?.isRoom != true) return null
    val author = if (m.isRoom && m.nick.isNotEmpty()) a.authorOf(peer!!.id, m) else null
    if (m.isRoom && author == null) return null
    val outgoing = m.outgoing || peer?.id == a.me.id || author?.id == a.me.id
    if (peer != null) {
      if (store.same(peer.id, outgoing, m) != null) return if (m.replaces.isEmpty()) m.copy(body = UNREADABLE) else null
      if (m.replaces.isNotEmpty() && store.isAlias(peer.id, m.stanzaId, m.archiveId)) return null
    }
    // Те, що надіслав цей пристрій, він не може відкрити сам
    if (outgoing && s.device == keys.device) return null
    val jid = when {
      outgoing -> me
      author != null -> author.jid.takeIf { author.kind == Store.PERSON }
      else -> m.peer.takeIf { '/' !in it }
    }
    val result = if (jid == null) OmemoKeys.Opened.Unreadable(false, "hidden address") else keys.open(jid, s)
    if (jid != null) {
      val id = jid to s.device
      val isAcquainted = outgoing || m.isRoom || peer?.inRoster == true
      // Незнайомець не повинен дізнаватися, що ми в мережі
      if (isAcquainted && result !is OmemoKeys.Opened.Unreadable && s.keys.any { it.device == keys.device && it.isPreKey }) toConfirm += id
      if (isAcquainted && !isHistory && result is OmemoKeys.Opened.Unreadable && result.isBroken) heal(id)
    }
    return when (result) {
      OmemoKeys.Opened.Empty, OmemoKeys.Opened.Duplicate -> null
      is OmemoKeys.Opened.Unreadable -> {
        Log.w(TAG, "OMEMO: не розшифровано від $jid/${s.device}: ${result.reason}")
        if (s.payload == null || m.replaces.isNotEmpty()) null else m.copy(body = UNREADABLE)
      }
      is OmemoKeys.Opened.Text -> {
        if (store.device(jid!!, s.device)?.trust == KeyTrust.DISTRUSTED) return if (m.replaces.isEmpty()) m.copy(body = DISTRUSTED) else null
        if (peer != null && !isHistory && isDefault && store.chat(peer.id)?.encryption == AUTO) a.setEncryption(peer.id, ON)
        val (body, quote) = if (m.reply == null || m.quoteRange == null) result.text to "" else Annotations.split(result.text, m.quoteRange)
        val file = SealedFile.parse(body.trim())
        m.copy(body = if (file != null) body.trim() else body, reply = m.reply?.copy(quote = quote), attachment = file?.attachment())
      }
    }
  }

  /** Починає сеанс наново і повідомляє про це відправника: його наступні повідомлення вже відкриються. */
  private fun heal(id: Pair<String, Int>) {
    if (!healed.add(id)) return
    transport?.fetchBundle(id.first, id.second, a.later { b -> if (begin(id, b)) confirm(id) })
  }

  private fun confirm(id: Pair<String, Int>) {
    if (store.device(id.first, id.second)?.trust == KeyTrust.DISTRUSTED || !keys.hasSession(id.first, id.second)) return
    val s = store.transaction { keys.seal(null, listOf(id)) }
    transport?.sendMessage(Outgoing(id.first, UUID.randomUUID().toString(), false, sealed = s))
  }

  /** Усе пропущене прочитано: використані одноразові ключі більше не знадобляться. */
  fun settle() {
    toConfirm.toList().also { toConfirm.clear() }.forEach(::confirm)
    if (!isPublished || store.usedPreKeys() == 0) return
    store.dropUsedPreKeys()
    keys.refill()
    publish(keys.bundle()) {}
  }

  companion object {
    const val AUTO = -1
    const val OFF = 0
    const val ON = 1
    private const val ENABLED = "omemo"
    const val UNREADABLE = "🔒 This message is encrypted and can’t be read on this device."
    const val DISTRUSTED = "🔒 This message came from a device you don’t trust."
  }
}
