package jabberx.core

import android.util.Log
import org.drinkless.tdlib.TdApi
import org.jivesoftware.smack.packet.StandardExtensionElement
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Повідомлення, яким домовляються про дзвінок ще до з'єднання (XEP-0353). */
class CallSignal(
  /** propose, ringing, proceed, accept, reject, retract або finish. */
  val action: String, val sid: String,
  /** Повна адреса пристрою, який це надіслав. */
  val from: String,
  /** audio, video. */
  val media: List<String> = emptyList(),
  /** Пристрій OMEMO, для якого можна зашифрувати відбиток ключа дзвінка. */
  val device: Int? = null,
  /** Надіслав саме цей пристрій. */
  val isSelf: Boolean = false,
) {
  companion object {
    fun read(e: StandardExtensionElement, from: String, isSelf: Boolean): CallSignal? {
      val media = e.getElements("description", Jingle.RTP).orEmpty().mapNotNull { it.getAttributeValue("media")?.lowercase() }
      return CallSignal(e.elementName, e.getAttributeValue("id")?.ifEmpty { null } ?: return null, from, media,
        e.getFirstElement("device", Jingle.SEALED_DTLS)?.getAttributeValue("id")?.toIntOrNull(), isSelf)
    }
  }
}

/** Запит сеансу Jingle. */
class JingleRequest(val from: String, val action: String, val sid: String, val reason: String, val jingle: StandardExtensionElement)

/** Служба, через яку шукають шлях між пристроями (XEP-0215). */
class IceServer(val url: String, val username: String, val password: String)

/**
 * Дзвінки. Тут лише домовленості: звук передає застосунок, з яким ядро обмінюється описами SDP
 * через [TdApi.SendCallSignalingData] та [TdApi.UpdateNewCallSignalingData] у вигляді JSON.
 */
internal class Calls(private val a: Account) {
  private val store get() = a.store
  private val transport get() = a.transport

  private class Call(val id: Int, val sid: String, val peer: PeerRow, val isOutgoing: Boolean, val isVideo: Boolean) {
    var state: TdApi.CallState = TdApi.CallStatePending(!isOutgoing, !isOutgoing)
    /** Пристрій співрозмовника, з яким іде розмова. */
    var with = ""
    var isAnswered = false
    /** Дзвінок без попередньої домовленості: сеанс уже відкрито, лишилося відповісти. */
    var request: JingleRequest? = null
    var hasSession = false
    /** Співрозмовник підтвердив, що знає про сеанс: можна передавати адреси. */
    var isAnnounced = false
    var isAccepted = false
    val candidates = ArrayList<Pair<String, String>>()
    var localSdp = ""
    var remoteSdp = ""
    var remoteSetup = ""
    var isRestarting = false
    var device: Int? = null
    var isSealed = false
    var isVerified = false
    var servers: List<IceServer>? = null
    var onServers: (() -> Unit)? = null
    var hasEngine = false
    val toEngine = ArrayList<JSONObject>()
    var connectedAt = 0L
    val seconds get() = if (connectedAt == 0L) 0 else ((System.nanoTime() - connectedAt) / 1_000_000_000L).toInt()
    val isPending get() = state is TdApi.CallStatePending
  }

  private var current: Call? = null
  private var number = (System.currentTimeMillis() / 1000 % 1_000_000).toInt() * 100
  /** Чим закінчилися дзвінки, пропозицій яких ще не бачили: архів читають від нового до старого. */
  private val outcomes = object : LinkedHashMap<String, String>() {
    override fun removeEldestEntry(eldest: Map.Entry<String, String>) = size > 200
  }

  // Запити застосунку

  fun create(q: TdApi.CreateCall): TdApi.Object {
    val peer = store.peer(q.userId)?.takeIf { it.kind == Store.PERSON && it.id != a.me.id } ?: return TdApi.Error(404, "Not Found")
    if (!a.isConnected) return TdApi.Error(400, "No connection")
    if (current != null) return TdApi.Error(400, "Another call is active")
    val call = Call(++number, UUID.randomUUID().toString(), peer, true, q.isVideo)
    start(call)
    transport?.sendCall(peer.jid, "propose", call.sid, media(call), null, "")
    change(call, TdApi.CallStatePending(true, false))
    later(call, RINGING) { if (it.isPending) { signal(it, "retract"); finish(it, MISSED) } }
    return TdApi.CallId(call.id)
  }

  fun accept(id: Int): TdApi.Object {
    val call = current?.takeIf { it.id == id && !it.isOutgoing && it.isPending } ?: return TdApi.Error(400, "The call is over")
    call.isAnswered = true
    change(call, TdApi.CallStateExchangingKeys())
    call.request?.let { takeOffer(call, it); return TdApi.Ok() }
    // Решта наших пристроїв перестане дзвонити
    transport?.sendCall(a.me.jid, "accept", call.sid, emptyList(), null, "")
    transport?.sendCall(call.with, "proceed", call.sid, emptyList(), a.omemo.device, "")
    later(call, CONNECTING) { if (!it.hasSession) { signal(it, "reject"); finish(it, DISCONNECTED) } }
    return TdApi.Ok()
  }

  fun discard(q: TdApi.DiscardCall): TdApi.Object {
    val call = current?.takeIf { it.id == q.callId } ?: return TdApi.Ok()
    val isConnected = call.connectedAt != 0L
    if (call.hasSession || call.request != null) {
      terminate(call, if (q.isDisconnected) "connectivity-error" else if (isConnected) "success" else if (call.isOutgoing) "cancel" else "decline")
    } else signal(call, if (call.isOutgoing) "retract" else "reject")
    finish(call, if (q.isDisconnected) DISCONNECTED else if (isConnected) HUNG_UP else if (call.isOutgoing) MISSED else DECLINED)
    return TdApi.Ok()
  }

  /** Повідомлення від частини, яка передає звук. */
  fun onEngine(id: Int, data: ByteArray): TdApi.Object {
    val call = current?.takeIf { it.id == id } ?: return TdApi.Ok()
    val m = try { JSONObject(String(data)) } catch (_: org.json.JSONException) { return TdApi.Error(400, "Bad data") }
    when (m.optString("type")) {
      "ready" -> { call.hasEngine = true; call.toEngine.toList().also { call.toEngine.clear() }.forEach { emit(call, it) } }
      "offer" -> if (call.hasSession) restart(call, m.getString("sdp")) else initiate(call, m.getString("sdp"))
      "answer" -> if (call.isAccepted) call.localSdp = m.getString("sdp") else answer(call, m.getString("sdp"))
      "candidate" -> { call.candidates += m.getString("mid") to m.getString("line"); sendCandidates(call) }
      "connected" -> if (call.connectedAt == 0L) call.connectedAt = System.nanoTime()
    }
    return TdApi.Ok()
  }

  fun close() { current?.let { finish(it, DISCONNECTED) } }

  // Домовленість

  private fun media(call: Call) = if (call.isVideo) listOf("audio", "video") else listOf("audio")
  private fun signal(call: Call, action: String, reason: String = "") = transport?.sendCall(call.with.ifEmpty { call.peer.jid }, action, call.sid, emptyList(), null, reason)

  private fun start(call: Call) {
    current = call
    change(call, call.state)
    transport?.iceServers(a.later { list ->
      if (current !== call || call.servers != null) return@later
      call.servers = list
      call.onServers?.invoke()
    })
  }

  private fun change(call: Call, state: TdApi.CallState) {
    call.state = state
    a.emit(TdApi.UpdateCall(TdApi.Call(call.id, call.id.toLong(), call.peer.id, call.isOutgoing, call.isVideo, state)))
  }

  private fun later(call: Call, seconds: Double, block: (Call) -> Unit) = CoreThread.postDelayed({ if (current === call) block(call) }, seconds)

  /** Дзвінок закінчено: [reason] бачить людина в чаті. */
  private fun finish(call: Call, reason: String) {
    if (current !== call) return
    current = null
    change(call, TdApi.CallStateDiscarded(reasonOf(reason), false, false, false))
    a.recordCall(call.peer, call.sid, call.isOutgoing, text(call.isVideo, reason, call.seconds), System.currentTimeMillis(), Account.Origin.LIVE)
  }

  /** Пропозиція дійшла хоча б до одного пристрою. */
  fun onReceipt(stanzaId: String) { current?.takeIf { stanzaId == PROPOSE_ID + it.sid }?.let(::received) }
  private fun received(call: Call) { if (call.isOutgoing && call.isPending) change(call, TdApi.CallStatePending(true, true)) }
  fun onRejected(stanzaId: String) { current?.takeIf { stanzaId == PROPOSE_ID + it.sid && it.isPending }?.let { finish(it, DISCONNECTED) } }

  fun ingest(list: List<ChatMessage>, origin: Account.Origin) {
    val ended = list.mapNotNullTo(HashSet()) { m -> m.call!!.takeIf { it.action in ENDINGS }?.sid }
    for (m in list) {
      val s = m.call!!
      val isOld = origin == Account.Origin.HISTORY || m.delayed && System.currentTimeMillis() - m.millis > FRESH
      if (isOld || s.action == "propose" && s.sid in ended) archive(m, origin) else live(m)
    }
  }

  private fun live(m: ChatMessage) {
    val s = m.call!!
    val call = current?.takeIf { it.sid == s.sid }
    if (m.outgoing) {
      if (s.isSelf) return
      // Людина відповіла або відмовилася на іншому своєму пристрої
      if (call != null && !call.isOutgoing && call.isPending) when (s.action) {
        "accept", "proceed" -> return finish(call, HUNG_UP)
        "reject" -> return finish(call, DECLINED)
      }
      if (call == null) archive(m, Account.Origin.LIVE)
      return
    }
    if (s.action == "propose") return propose(m)
    if (call == null || call.peer.jid != m.peer) return archive(m, Account.Origin.LIVE)
    when (s.action) {
      "ringing" -> received(call)
      "proceed" -> if (call.isOutgoing && call.isPending && call.with.isEmpty()) {
        call.with = s.from
        call.device = s.device
        change(call, TdApi.CallStateExchangingKeys())
        getReady(call)
        later(call, CONNECTING) { if (!it.isAccepted) { if (it.hasSession) terminate(it, "timeout") else signal(it, "retract"); finish(it, DISCONNECTED) } }
      }
      "reject" -> if (call.isOutgoing && !call.hasSession) finish(call, DECLINED)
      "retract" -> if (!call.isOutgoing && !call.hasSession) finish(call, MISSED)
      "finish" -> if (s.from == call.with) finish(call, if (call.connectedAt != 0L) HUNG_UP else DISCONNECTED)
    }
  }

  private fun propose(m: ChatMessage) {
    val s = m.call!!
    if ("audio" !in s.media || current?.sid == s.sid || store.call(s.sid) != null) return
    val peer = a.peerFor(m.peer)
    val isVideo = "video" in s.media
    // Незнайомець не повинен ні турбувати, ні дізнаватися, що ми в мережі
    if (!peer.inRoster) return archive(m, Account.Origin.LIVE)
    val other = current
    var answersAtOnce = false
    if (other != null) {
      if (other.isOutgoing && other.isPending && other.peer.id == peer.id) {
        // Подзвонили одне одному водночас: лишається дзвінок із меншим номером
        if (other.sid < s.sid) return
        signal(other, "retract")
        current = null
        change(other, TdApi.CallStateDiscarded(TdApi.CallDiscardReasonEmpty(), false, false, false))
        answersAtOnce = true
      } else {
        transport?.sendCall(s.from, "reject", s.sid, emptyList(), null, "busy")
        return archive(m, Account.Origin.LIVE)
      }
    }
    val call = Call(++number, s.sid, peer, false, isVideo)
    call.with = s.from
    if (m.wantsReceipt && m.stanzaId.isNotEmpty()) transport?.sendDelivered(peer.jid, m.stanzaId)
    signal(call, "ringing")
    ring(call)
    if (answersAtOnce) accept(call.id)
  }

  private fun ring(call: Call) {
    start(call)
    later(call, RINGING) { if (it.isPending) { if (it.request != null) terminate(it, "timeout"); finish(it, MISSED) } }
  }

  // Минулі дзвінки й ті, що відбулися на інших пристроях

  private fun archive(m: ChatMessage, origin: Account.Origin) {
    val s = m.call!!
    if (s.action == "propose") {
      if ("audio" !in s.media || s.sid == current?.sid) return
      a.recordCall(a.peerFor(m.peer), s.sid, m.outgoing, text("video" in s.media, outcomes[s.sid] ?: MISSED, 0), m.millis, origin)
      return
    }
    val outcome = when (s.action) { "proceed", "accept" -> HUNG_UP; "reject" -> DECLINED; else -> return }
    if (outcomes[s.sid] == HUNG_UP) return
    outcomes[s.sid] = outcome
    val row = store.call(s.sid) ?: return
    val peer = store.peer(row.chatId)!!
    if (m.peer != peer.jid && m.peer != a.me.jid || reasonIn(row.text) == HUNG_UP) return
    a.recordCall(peer, s.sid, row.outgoing, text(isVideo(row.text), outcome, 0), m.millis, origin)
  }

  // Сеанс

  private fun getReady(call: Call) {
    val go = {
      val settings = JSONObject().put("isInitiator", call.isOutgoing).put("isVideo", call.isVideo)
        .put("servers", JSONArray(call.servers!!.map { JSONObject().put("url", it.url).put("username", it.username).put("password", it.password) }))
      change(call, ready(call, settings.toString()))
    }
    if (call.servers != null) go() else {
      call.onServers = go
      later(call, 5.0) { if (it.servers == null) { it.servers = emptyList(); go() } }
    }
  }

  private fun ready(call: Call, settings: String) = TdApi.CallStateReady(TdApi.CallProtocol(true, false, 0, 0, arrayOf(ENGINE)), emptyArray(), "{}", ByteArray(0),
    if (call.isVerified) arrayOf("🔒") else emptyArray(), true, false, settings)

  /** Розмову перевірено: відбиток її ключа підписав пристрій, якому людина довіряє. */
  private fun verify(call: Call) {
    val isVerified = call.isSealed && call.device?.let { a.omemo.isTrusted(call.peer.jid, it) } == true
    if (isVerified == call.isVerified) return
    call.isVerified = isVerified
    (call.state as? TdApi.CallStateReady)?.let { change(call, ready(call, it.customParameters)) }
  }

  private fun emit(call: Call, m: JSONObject) {
    if (call.hasEngine) a.emit(TdApi.UpdateNewCallSignalingData(call.id, m.toString().toByteArray())) else call.toEngine += m
  }

  private fun sealer(call: Call): (String) -> String? = { print ->
    val device = call.device
    (if (device == null || !call.isSealed) null else a.omemo.sealCall(call.peer.jid, device, print)?.let { OmemoXml.write(it).toXML("").toString() })
  }

  private fun opener(call: Call): (StandardExtensionElement) -> String = { element ->
    val sealed = element.getFirstElement("encrypted", OmemoXml.NS)?.let(OmemoXml::read) ?: throw Jingle.Malformed("no key")
    // Усі потоки дзвінка й відповідь на <proceed> мають бути від того самого пристрою (SEC-04)
    if (call.device != null && call.device != sealed.device) throw SecurityException("the key of the call came from another device")
    call.device = sealed.device
    a.omemo.openCall(call.peer.jid, sealed) ?: throw SecurityException("the key of the call can’t be read")
  }

  private fun initiate(call: Call, sdp: String) {
    if (!call.isOutgoing || call.localSdp.isNotEmpty()) return
    call.localSdp = sdp
    val send = {
      call.hasSession = true
      try {
        request(call, "session-initiate", Jingle.contents(sdp, true, sealer(call))) { error ->
          if (error != null) { Log.w(TAG, "Дзвінок: $error"); finish(call, DISCONNECTED) } else { call.isAnnounced = true; sendCandidates(call) }
        }
      } catch (e: RuntimeException) {
        fail(call, e)
      }
    }
    val device = call.device ?: return send()
    a.omemo.prepareCall(call.peer.jid, device) { canSeal ->
      if (current !== call) return@prepareCall
      call.isSealed = canSeal
      send()
    }
  }

  private fun answer(call: Call, sdp: String) {
    if (call.isOutgoing || !call.hasSession) return
    call.isAccepted = true
    call.localSdp = sdp
    try {
      request(call, "session-accept", Jingle.contents(sdp, false, sealer(call))) { error ->
        if (error != null) finish(call, DISCONNECTED) else { call.isAnnounced = true; sendCandidates(call) }
      }
    } catch (e: RuntimeException) {
      fail(call, e)
    }
  }

  /** З'єднання зникло, наприклад після зміни мережі: шукаємо новий шлях. */
  private fun restart(call: Call, sdp: String) {
    if (!call.isAccepted) return
    call.localSdp = sdp
    call.isRestarting = true
    // Нові адреси до відповіді на це співрозмовник не зрозуміє
    call.isAnnounced = false
    request(call, "transport-info", Jingle.restart(sdp)) { error ->
      call.isAnnounced = true
      if (error == null) sendCandidates(call) else call.isRestarting = false
    }
  }

  private fun sendCandidates(call: Call) {
    if (!call.isAnnounced) return
    val (ufrag, password) = Jingle.credentials(call.localSdp)
    call.candidates.toList().also { call.candidates.clear() }.forEach { (name, line) ->
      Jingle.candidate(name, line, ufrag, password)?.let { request(call, "transport-info", it) {} }
    }
  }

  private fun request(call: Call, action: String, inner: String, done: (String?) -> Unit = {}) {
    transport?.sendJingle(call.with, action, call.sid, inner, a.later { error -> if (current === call) done(error) })
  }

  private fun terminate(call: Call, reason: String) {
    transport?.sendJingle(call.with, "session-terminate", call.sid, "<reason><$reason/></reason>") {}
    if (call.request == null) signal(call, "finish", reason)
  }

  private fun fail(call: Call, e: Exception) {
    Log.w(TAG, "Дзвінок: ${e.message}")
    terminate(call, if (e is SecurityException) "security-error" else "failed-application")
    finish(call, DISCONNECTED)
  }

  /** [reply]: null означає згоду, інакше вид помилки. */
  fun onJingle(r: JingleRequest, reply: (String?) -> Unit) {
    val call = current?.takeIf { it.sid == r.sid && it.with == r.from }
    if (r.action == "session-initiate") return onInitiate(call, r, reply)
    if (call == null || !call.hasSession && call.request == null) return reply(UNKNOWN)
    if (r.action == "transport-info") return onTransport(call, r, reply)
    reply(null)
    when (r.action) {
      "session-accept" -> if (call.isOutgoing && !call.isAccepted) {
        call.isAccepted = true
        take(call, r, "answer")
      }
      "session-terminate" -> finish(call, when {
        call.connectedAt != 0L -> if (r.reason == "connectivity-error" || r.reason == "connectivity-timeout") DISCONNECTED else HUNG_UP
        r.reason == "decline" || r.reason == "busy" -> DECLINED
        !call.isOutgoing && call.isPending -> MISSED
        else -> DISCONNECTED
      })
      // Увімкнути відео посеред розмови не можна
      "content-add" -> request(call, "content-reject", r.jingle.elements.filter { it.elementName == "content" }.joinToString("") {
        "<content creator='${Jingle.esc(it.getAttributeValue("creator") ?: "initiator")}' name='${Jingle.esc(it.getAttributeValue("name").orEmpty())}'/>"
      })
    }
  }

  private fun onInitiate(call: Call?, r: JingleRequest, reply: (String?) -> Unit) {
    if (call != null) {
      if (call.isOutgoing || !call.isAnswered || call.hasSession) return reply(UNKNOWN)
      reply(null)
      return takeOffer(call, r)
    }
    // Клієнти без попередньої домовленості відкривають сеанс одразу
    val peer = store.peer(r.from.substringBefore('/'))?.takeIf { it.inRoster && it.kind == Store.PERSON }
    val media = Jingle.media(r.jingle)
    if (peer == null || "audio" !in media) return reply(UNKNOWN)
    reply(null)
    val new = Call(++number, r.sid, peer, false, "video" in media)
    new.with = r.from
    if (current != null) {
      transport?.sendJingle(r.from, "session-terminate", r.sid, "<reason><busy/></reason>") {}
      a.recordCall(peer, r.sid, false, text(new.isVideo, MISSED, 0), System.currentTimeMillis(), Account.Origin.LIVE)
      return
    }
    new.request = r
    request(new, "session-info", "<ringing xmlns='urn:xmpp:jingle:apps:rtp:info:1'/>")
    ring(new)
  }

  private fun takeOffer(call: Call, r: JingleRequest) {
    call.hasSession = true
    call.isSealed = Jingle.isSealed(r.jingle)
    if (take(call, r, "offer")) getReady(call)
    later(call, CONNECTING) { if (it.connectedAt == 0L && !it.isAccepted) { terminate(it, "timeout"); finish(it, DISCONNECTED) } }
  }

  /** Передає опис співрозмовника далі; false, якщо розмову довелося припинити. */
  private fun take(call: Call, r: JingleRequest, type: String): Boolean {
    try {
      // Відкритий відбиток у відповідь на зашифрований міг підставити сервер
      if (call.isSealed && !Jingle.isSealed(r.jingle)) throw SecurityException("the answer is not verified")
      call.remoteSdp = Jingle.sdp(r.jingle, type == "offer", if (type == "answer") Jingle.names(call.localSdp) else null, opener(call))
    } catch (e: RuntimeException) {
      fail(call, e)
      return false
    }
    call.remoteSetup = Jingle.setup(call.remoteSdp)
    emit(call, JSONObject().put("type", type).put("sdp", call.remoteSdp))
    passCandidates(call, r)
    verify(call)
    return true
  }

  private fun passCandidates(call: Call, r: JingleRequest) =
    Jingle.candidates(r.jingle).forEach { emit(call, JSONObject().put("type", "candidate").put("mid", it.name).put("line", it.line)) }

  private fun onTransport(call: Call, r: JingleRequest, reply: (String?) -> Unit) {
    val credentials = Jingle.credentials(r.jingle)
    val isNew = call.remoteSdp.isNotEmpty() && call.isAccepted && credentials != null && credentials != Jingle.credentials(call.remoteSdp)
    if (isNew) {
      val isOffer = Jingle.candidates(r.jingle).isEmpty()
      // Обидва почали водночас: поступається той, кому дзвонили
      if (isOffer && call.isRestarting && call.isOutgoing) return reply(TIE)
      try {
        // Після початку розмови ролі в рукостисканні вже не змінюються; сам напрямок описує сторона, яка прийняла дзвінок
        val setup = if (isOffer) "actpass" else if (call.isOutgoing) call.remoteSetup else if (Jingle.setup(call.localSdp) == "passive") "active" else "passive"
        call.remoteSdp = Jingle.withCredentials(call.remoteSdp, credentials!!, setup)
      } catch (_: Jingle.Malformed) {
        return reply(null)
      }
      call.isRestarting = false
      emit(call, JSONObject().put("type", if (isOffer) "offer" else "answer").put("sdp", call.remoteSdp))
    }
    reply(null)
    passCandidates(call, r)
  }

  companion object {
    const val PROPOSE_ID = "jm-propose-"
    const val UNKNOWN = "unknown-session"
    const val TIE = "tie-break"
    /** Назва, за якою застосунок впізнає свою частину. */
    const val ENGINE = "webrtc"
    private val ENDINGS = setOf("proceed", "accept", "reject", "retract", "finish")
    private const val RINGING = 60.0
    private const val CONNECTING = 30.0
    /** Пропозиція, давніша за це, вже не актуальна. */
    private const val FRESH = 50_000L

    // Як дзвінок записано в чаті

    private const val PREFIX = "call:"
    const val MISSED = "missed"
    const val DECLINED = "declined"
    const val HUNG_UP = "ended"
    private const val DISCONNECTED = "lost"
    fun text(isVideo: Boolean, reason: String, seconds: Int) = "$PREFIX${if (isVideo) "video" else "audio"}:$reason:$seconds"
    fun isCall(m: MessageRow) = m.service && m.text.startsWith(PREFIX)
    fun isVideo(text: String) = text.split(':').getOrNull(1) == "video"
    fun reasonIn(text: String) = text.split(':').getOrNull(2).orEmpty()
    fun content(m: MessageRow) = TdApi.MessageCall(m.id, isVideo(m.text), reasonOf(reasonIn(m.text)), m.text.substringAfterLast(':').toIntOrNull() ?: 0)
    private fun reasonOf(reason: String): TdApi.CallDiscardReason = when (reason) {
      MISSED -> TdApi.CallDiscardReasonMissed()
      DECLINED -> TdApi.CallDiscardReasonDeclined()
      DISCONNECTED -> TdApi.CallDiscardReasonDisconnected()
      else -> TdApi.CallDiscardReasonHungUp()
    }
  }
}
