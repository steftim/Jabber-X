package tgx.voip

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import androidx.core.content.ContextCompat
import org.thunderdog.challegram.Log
import org.webrtc.Camera1Enumerator
import org.webrtc.Camera2Enumerator
import org.webrtc.CameraEnumerator
import org.webrtc.CameraVideoCapturer
import org.webrtc.EglBase
import org.webrtc.PeerConnectionFactory
import org.webrtc.RendererCommon.ScalingType
import org.webrtc.SurfaceTextureHelper
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import org.webrtc.VideoSource
import org.webrtc.VideoTrack

/**
 * The pictures of a video call: the camera, and the views of both sides. Everything happens on the
 * main thread, except for [createTrack], [setRemoteTrack] and [dispose]: the engine calls them on its own.
 */
internal class CallVideo(private val context: Context) {
  val egl: EglBase = EglBase.create()
  private val ui = Handler(Looper.getMainLooper())
  private val cameras: CameraEnumerator = if (Camera2Enumerator.isSupported(context)) Camera2Enumerator(context) else Camera1Enumerator(true)

  @Volatile private var source: VideoSource? = null
  private var track: VideoTrack? = null
  private var helper: SurfaceTextureHelper? = null
  private var capturer: CameraVideoCapturer? = null

  private var remoteRoot: ViewGroup? = null
  private var ownRoot: ViewGroup? = null
  private var remoteView: SurfaceViewRenderer? = null
  private var ownView: SurfaceViewRenderer? = null
  private var isCameraEnabled = true
  private var isFront = true
  private var isClosed = false

  /** A picture goes to whichever view is there now. */
  private class Target : VideoSink {
    @Volatile var view: VideoSink? = null
    @Volatile var lastFrame = 0L
    override fun onFrame(frame: VideoFrame) {
      lastFrame = SystemClock.elapsedRealtime()
      view?.onFrame(frame)
    }
  }
  private val own = Target()
  private val remote = Target()

  fun createTrack(factory: PeerConnectionFactory): VideoTrack {
    val source = factory.createVideoSource(false)
    return factory.createVideoTrack("video", source).also {
      it.addSink(own)
      track = it
      this.source = source
      ui.post(::update)
    }
  }

  fun setRemoteTrack(track: VideoTrack) = track.addSink(remote)

  fun show(remote: ViewGroup?, own: ViewGroup?) {
    if (isClosed || remoteRoot === remote && ownRoot === own) {
      if (!isClosed) update()
      return
    }
    hide()
    remoteRoot = remote
    ownRoot = own
    update()
  }

  fun setCameraEnabled(isEnabled: Boolean) {
    isCameraEnabled = isEnabled
    update()
  }

  fun switchCamera() {
    val names = cameras.deviceNames
    if (names.none { cameras.isFrontFacing(it) != isFront }) return
    isFront = !isFront
    stopCamera()
    update()
  }

  private fun createView(root: ViewGroup, isOwn: Boolean) = SurfaceViewRenderer(root.context).also {
    // The own picture lies over the other one
    if (isOwn) it.setZOrderMediaOverlay(true)
    it.init(egl.eglBaseContext, null)
    it.setEnableHardwareScaler(true)
    if (isOwn) it.setScalingType(ScalingType.SCALE_ASPECT_FILL)
    else it.setScalingType(ScalingType.SCALE_ASPECT_FILL, ScalingType.SCALE_ASPECT_FIT)
    // Only a view free to choose its size keeps the whole picture
    val size = if (isOwn) MATCH_PARENT else WRAP_CONTENT
    root.addView(it, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
    if (!isOwn) root.setBackgroundColor(Color.BLACK)
  }

  private val tick = Runnable { update() }

  /** Brings the camera and the views in line with what is wanted now. Called again every second while the call is on the screen. */
  private fun update() {
    ui.removeCallbacks(tick)
    if (isClosed) return
    val ownRoot = ownRoot
    val isCapturing = ownRoot != null && isCameraEnabled && startCamera()
    if (!isCapturing) stopCamera()
    if (isCapturing && ownView == null) ownView = createView(ownRoot!!, true).also { own.view = it }
    if (!isCapturing) ownView?.let { remove(own, it); ownView = null }
    ownView?.setMirror(isFront)

    val root = remoteRoot
    val isSeen = root != null && remote.lastFrame != 0L && SystemClock.elapsedRealtime() - remote.lastFrame < STALE_MS
    if (isSeen && remoteView == null) remoteView = createView(root!!, false).also { remote.view = it }
    if (!isSeen) remoteView?.let { remove(remote, it); remoteView = null }
    if (root != null) ui.postDelayed(tick, if (remoteView == null) 200 else 1000)
  }

  private fun remove(target: Target, view: SurfaceViewRenderer) {
    target.view = null
    if (target === remote) (view.parent as? ViewGroup)?.background = null
    (view.parent as? ViewGroup)?.removeView(view)
    view.release()
  }

  private fun hide() {
    stopCamera()
    ownView?.let { remove(own, it) }
    remoteView?.let { remove(remote, it) }
    ownView = null
    remoteView = null
  }

  private fun startCamera(): Boolean {
    if (capturer != null) return true
    val source = source ?: return false
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return false
    return try {
      val names = cameras.deviceNames
      val name = names.firstOrNull { cameras.isFrontFacing(it) == isFront } ?: names.firstOrNull() ?: return false
      isFront = cameras.isFrontFacing(name)
      val helper = helper ?: SurfaceTextureHelper.create("CallCamera", egl.eglBaseContext).also { helper = it }
      cameras.createCapturer(name, null).let {
        it.initialize(helper, context, source.capturerObserver)
        it.startCapture(WIDTH, HEIGHT, FPS)
        capturer = it
      }
      true
    } catch (t: Throwable) {
      Log.e(Log.TAG_VOIP, "Cannot use the camera", t)
      false
    }
  }

  private fun stopCamera() {
    val capturer = capturer ?: return
    this.capturer = null
    try {
      capturer.stopCapture()
    } catch (_: InterruptedException) { }
    capturer.dispose()
  }

  /** Releases what belongs to the main thread. The engine calls [dispose] after that. */
  fun close() {
    val close = Runnable {
      hide()
      isClosed = true
      ui.removeCallbacks(tick)
      helper?.dispose()
      helper = null
    }
    if (Looper.myLooper() == Looper.getMainLooper()) close.run() else {
      val done = java.util.concurrent.CountDownLatch(1)
      ui.post { try { close.run() } finally { done.countDown() } }
      done.await(3, java.util.concurrent.TimeUnit.SECONDS)
    }
  }

  fun dispose() {
    track?.dispose()
    source?.dispose()
    egl.release()
  }

  private companion object {
    const val WIDTH = 1280
    const val HEIGHT = 720
    const val FPS = 30
    /** Without new frames for this long, the other side has turned its camera off. */
    const val STALE_MS = 3000L
  }
}
