package tgx.voip

import android.content.Context
import android.media.MediaRecorder
import android.view.ViewGroup
import org.drinkless.tdlib.TdApi
import org.json.JSONException
import org.json.JSONObject
import org.thunderdog.challegram.Log
import org.thunderdog.challegram.telegram.Tdlib
import org.thunderdog.challegram.tool.UI
import org.thunderdog.challegram.voip.CallConfiguration
import org.thunderdog.challegram.voip.CallOptions
import org.thunderdog.challegram.voip.ConnectionStateListener
import org.thunderdog.challegram.voip.NetworkStats
import org.thunderdog.challegram.voip.VoIPInstance
import org.thunderdog.challegram.voip.annotation.CallNetworkType
import org.thunderdog.challegram.voip.annotation.CallState
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnection.PeerConnectionState
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStatsReport
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit

/**
 * The media of a call over WebRTC. The core negotiates it with the other side: they exchange JSON
 * as the signaling data of TDLib, {"type": "offer" | "answer", "sdp"}, {"type": "candidate", "mid", "line"},
 * and only from here {"type": "ready"} and {"type": "connected"}.
 */
class WebRtcCall(
  private val context: Context,
  tdlib: Tdlib,
  call: TdApi.Call,
  configuration: CallConfiguration,
  options: CallOptions,
  listener: ConnectionStateListener
) : VoIPInstance(tdlib, call, configuration, options, listener) {
  private val settings = JSONObject(configuration.state.customParameters)
  private val isInitiator = settings.getBoolean("isInitiator")
  /** Everything about the connection happens here, in order. */
  private val thread = Executors.newSingleThreadScheduledExecutor { Thread(it, "WebRtcCall") }

  private var audioModule: JavaAudioDeviceModule? = null
  private var factory: PeerConnectionFactory? = null
  private var connection: PeerConnection? = null
  private var audioSource: AudioSource? = null
  private var audioTrack: AudioTrack? = null
  private val video = if (settings.optBoolean("isVideo")) CallVideo(context) else null

  private var hasRemote = false
  private val remoteCandidates = ArrayList<IceCandidate>()
  /** Addresses found before the description they belong to is sent. */
  private val localCandidates = ArrayList<IceCandidate>()
  private var isDescribing = false
  private var wasConnected = false
  private var isConnected = false
  private var isOver = false
  /** Counts disconnections, to tell whether the one that started a timeout is still there. */
  private var breaks = 0
  private val log = StringBuilder()
  @Volatile private var stats = Stats(0, 0)

  private class Stats(val sent: Long, val received: Long)

  private fun run(what: String, block: () -> Unit) {
    try {
      thread.execute {
        if (!isOver) try {
          block()
        } catch (t: Throwable) {
          Log.e(Log.TAG_VOIP, "WebRTC: %s", t, what)
          note("$what: $t")
          fail()
        }
      }
    } catch (_: RejectedExecutionException) { }
  }

  private fun note(text: String) {
    Log.v(Log.TAG_VOIP, "#%d: %s", call.id, text)
    synchronized(log) { if (log.length < 20_000) log.append(text).append('\n') }
  }

  private fun send(type: String, vararg more: Pair<String, String>) {
    val message = JSONObject().put("type", type)
    more.forEach { (name, value) -> message.put(name, value) }
    handleEmittedSignalingData(message.toString().toByteArray())
  }

  private fun notifyState(@CallState state: Int) = UI.post { handleStateChange(state) }

  private fun fail() {
    if (!isOver) notifyState(CallState.FAILED)
  }

  override fun initializeAndConnect() = run("start") {
    val audio = JavaAudioDeviceModule.builder(context)
      .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
      .setUseHardwareAcousticEchoCanceler(!configuration.enableAcousticEchoCanceler && JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
      .setUseHardwareNoiseSuppressor(!configuration.enableNoiseSuppressor && JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
      .createAudioDeviceModule()
    audioModule = audio
    val factory = PeerConnectionFactory.builder().setAudioDeviceModule(audio).apply {
      if (video != null) {
        setVideoEncoderFactory(DefaultVideoEncoderFactory(video.egl.eglBaseContext, true, true))
        setVideoDecoderFactory(DefaultVideoDecoderFactory(video.egl.eglBaseContext))
      }
    }.createPeerConnectionFactory()
    this.factory = factory
    val connection = factory.createPeerConnection(rtcConfiguration(), observer) ?: throw IllegalStateException("no connection")
    this.connection = connection
    val source = factory.createAudioSource(MediaConstraints()).also { audioSource = it }
    audioTrack = factory.createAudioTrack("audio", source).also {
      it.setEnabled(!options.isMicDisabled)
      connection.addTrack(it, listOf(STREAM))
    }
    if (video != null) connection.addTrack(video.createTrack(factory), listOf(STREAM))
    send("ready")
    if (isInitiator) offer(false)
    thread.scheduleWithFixedDelay({ run("stats") { this.connection?.getStats(::onStats) } }, 2, 2, TimeUnit.SECONDS)
  }

  private fun rtcConfiguration(): PeerConnection.RTCConfiguration {
    val servers = settings.getJSONArray("servers").let { list -> (0 until list.length()).map(list::getJSONObject) }.map {
      PeerConnection.IceServer.builder(it.getString("url")).setUsername(it.optString("username")).setPassword(it.optString("password")).createIceServer()
    }
    return PeerConnection.RTCConfiguration(servers).apply {
      sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
      // Jingle passes only the addresses of UDP
      tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.DISABLED
      // Dino gives audio and video a connection each
      bundlePolicy = PeerConnection.BundlePolicy.BALANCED
      rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
      // A change of the network finds new addresses by itself
      continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
      enableImplicitRollback = true
    }
  }

  // Descriptions

  private fun offer(isRestart: Boolean) {
    isDescribing = true
    val constraints = MediaConstraints()
    if (isRestart) constraints.mandatory.add(MediaConstraints.KeyValuePair("IceRestart", "true"))
    connection!!.createOffer(described("offer"), constraints)
  }

  private fun answer() {
    isDescribing = true
    connection!!.createAnswer(described("answer"), MediaConstraints())
  }

  private abstract inner class Observer(private val what: String) : SdpObserver {
    override fun onCreateSuccess(sdp: SessionDescription) { }
    override fun onSetSuccess() { }
    override fun onCreateFailure(error: String?) = failed(error)
    override fun onSetFailure(error: String?) = failed(error)
    private fun failed(error: String?) = run(what) { throw IllegalStateException(error) }
  }

  private fun described(type: String) = object : Observer("create $type") {
    override fun onCreateSuccess(sdp: SessionDescription) = run("set $type") {
      connection!!.setLocalDescription(object : Observer("set $type") {
        override fun onSetSuccess() = run("send $type") {
          send(type, "sdp" to sdp.description)
          isDescribing = false
          localCandidates.forEach(::send)
          localCandidates.clear()
        }
      }, sdp)
    }
  }

  private fun send(c: IceCandidate) = send("candidate", "mid" to c.sdpMid.orEmpty(), "line" to c.sdp)

  override fun handleIncomingSignalingData(buffer: ByteArray) = run("receive") {
    val message = try { JSONObject(String(buffer)) } catch (_: JSONException) { return@run }
    when (val type = message.optString("type")) {
      "offer", "answer" -> {
        note("received $type")
        hasRemote = false
        val kind = if (type == "offer") SessionDescription.Type.OFFER else SessionDescription.Type.ANSWER
        connection!!.setRemoteDescription(object : Observer("set remote $type") {
          override fun onSetSuccess() = run("use $type") {
            hasRemote = true
            if (type == "offer") answer()
            remoteCandidates.forEach { connection!!.addIceCandidate(it) }
            remoteCandidates.clear()
          }
        }, SessionDescription(kind, message.getString("sdp")))
      }
      "candidate" -> {
        val candidate = IceCandidate(message.optString("mid"), 0, message.getString("line"))
        if (hasRemote) connection!!.addIceCandidate(candidate) else remoteCandidates.add(candidate)
      }
    }
  }

  // Connection

  private val observer = object : PeerConnection.Observer {
    override fun onIceCandidate(candidate: IceCandidate) = run("candidate") {
      if (isDescribing) localCandidates.add(candidate) else send(candidate)
    }
    override fun onConnectionChange(state: PeerConnectionState) = run("state") { onState(state) }
    override fun onSignalingChange(state: PeerConnection.SignalingState) { }
    override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) { }
    override fun onIceConnectionReceivingChange(isReceiving: Boolean) { }
    override fun onIceGatheringChange(state: PeerConnection.IceGatheringState) { }
    override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>) { }
    override fun onAddStream(stream: MediaStream) { }
    override fun onRemoveStream(stream: MediaStream) { }
    override fun onDataChannel(channel: DataChannel) { }
    override fun onRenegotiationNeeded() { }
    override fun onAddTrack(receiver: RtpReceiver, streams: Array<MediaStream>) {
      val track = receiver.track()
      if (track?.kind() == MediaStreamTrack.VIDEO_TRACK_KIND) video?.setRemoteTrack(track as VideoTrack)
    }
  }

  private fun onState(state: PeerConnectionState) {
    note("connection is $state")
    when (state) {
      PeerConnectionState.CONNECTED -> {
        isConnected = true
        if (!wasConnected) {
          wasConnected = true
          send("connected")
        }
        notifyState(CallState.ESTABLISHED)
      }
      PeerConnectionState.DISCONNECTED -> lost()
      PeerConnectionState.FAILED -> if (wasConnected) {
        lost()
        // Another network needs a new way to the other side
        offer(true)
      } else fail()
      else -> { }
    }
  }

  private fun lost() {
    if (!isConnected) return
    isConnected = false
    val number = ++breaks
    notifyState(CallState.RECONNECTING)
    UI.post { handleSignalBarsChange(0) }
    thread.schedule({ run("timeout") { if (!isConnected && breaks == number) fail() } }, RECONNECT_SECONDS, TimeUnit.SECONDS)
  }

  private fun onStats(report: RTCStatsReport) {
    val all = report.statsMap.values
    val id = all.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId")
    val pair = report.statsMap[id]?.members ?: return
    fun number(name: String) = (pair[name] as? Number)?.toDouble() ?: 0.0
    stats = Stats(number("bytesSent").toLong(), number("bytesReceived").toLong())
    all.forEach {
      if (it.type == "inbound-rtp" || it.type == "media-source") note(SEEN_STATS.mapNotNull { name -> it.members[name]?.let { value -> "$name $value" } }.joinToString(", ", it.type + ": "))
    }
    val delay = number("currentRoundTripTime")
    run("bars") { if (isConnected) UI.post { handleSignalBarsChange(if (delay < .2) 4 else if (delay < .4) 3 else if (delay < .8) 2 else 1) } }
  }

  // VoIPInstance

  override fun handleMicDisabled(isDisabled: Boolean) = run("microphone") { audioTrack?.setEnabled(!isDisabled) }
  override fun showVideo(remote: ViewGroup?, own: ViewGroup?) { video?.show(remote, own) }
  override fun setCameraEnabled(isEnabled: Boolean) { video?.setCameraEnabled(isEnabled) }
  override fun switchCamera() { video?.switchCamera() }
  override fun handleAudioOutputGainControlEnabled(isEnabled: Boolean) { }
  override fun handleEchoCancellationStrengthChange(strength: Int) { }
  override fun handleNetworkTypeChange(@CallNetworkType type: Int) { }
  override fun collectDebugLog(): CharSequence = synchronized(log) { log.toString() }
  override fun getConnectionId() = 0L
  override fun getLibraryName() = "WebRTC"
  override fun getLibraryVersion() = "150"

  override fun getNetworkStats(out: NetworkStats) {
    val now = stats
    val isWifi = options.networkType == CallNetworkType.WIFI || options.networkType == CallNetworkType.ETHERNET
    out.bytesSentWifi = if (isWifi) now.sent else 0
    out.bytesRecvdWifi = if (isWifi) now.received else 0
    out.bytesSentMobile = if (isWifi) 0 else now.sent
    out.bytesRecvdMobile = if (isWifi) 0 else now.received
  }

  override fun performDestroy() {
    video?.close()
    try {
      thread.execute {
        isOver = true
        connection?.dispose()
        audioTrack?.dispose()
        audioSource?.dispose()
        video?.dispose()
        factory?.dispose()
        audioModule?.release()
        connection = null
      }
    } catch (_: RejectedExecutionException) { }
    thread.shutdown()
  }

  private companion object {
    const val STREAM = "my-media-stream"
    const val RECONNECT_SECONDS = 30L
    val SEEN_STATS = arrayOf("kind", "audioLevel", "packetsReceived", "packetsLost", "bytesReceived", "framesReceived", "framesDecoded", "keyFramesDecoded", "pliCount", "framesPerSecond", "frameWidth", "frameHeight", "decoderImplementation")
  }
}
