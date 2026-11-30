package app.ft.projection

import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.compose.runtime.Composable
import app.ft.FTApp
import app.ft.core.DiagLog
import app.ft.core.Sizing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Owns the virtual display, Compose [CarPresentation], [FrameGate] rate limiter, and [SurfaceEncoder]
 * pipeline for projecting FT's UI onto the car head unit, and injects incoming [CarTouch] events.
 */
class CarDisplay(
    private val context: Context,
    private val allowFormatCapabilityProbe: Boolean = false,
    private val framePrefixBytes: Int = 0
) {
    private val tag = "Display"
    private val main = Handler(Looper.getMainLooper())
    private var encoder: SurfaceEncoder? = null
    private var sessionEpoch = 0L
    private var retriedCandidateIndex: Int? = null
    private var codecRecovering = false
    private var gate: FrameGate? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: CarPresentation? = null
    private var downTime = 0L
    private var fingers = 0
    private var firstId = 0
    private var second: Pair<Float, Float>? = null
    private var lastX = Float.NaN
    private var lastY = Float.NaN
    private val moveLock = Any()
    private var pendingMove: CarTouch? = null
    private val flushMove = Runnable {
        val t = synchronized(moveLock) { pendingMove.also { pendingMove = null } }
        if (t != null) deliver(t)
    }
    @Volatile private var frameIntervalMs = 33L
    private var requestedFrameRate = 30
    private var frameRateCap = 0
    private val ticker = object : Runnable {
        override fun run() {
            val p = presentation ?: return
            p.window?.decorView?.invalidate()
            main.postDelayed(this, frameIntervalMs)
        }
    }
    private val watch = DrawWatch(context)
    private val _active = MutableStateFlow(false)
    val active: StateFlow<Boolean> = _active
    var onVideoChanged: ((VideoPlan?) -> Unit)? = null
    private var video: VideoPlan? = null
    var width = 0; private set
    var height = 0; private set
    var streamWidth = 0; private set
    var streamHeight = 0; private set

    /**
     * Starts virtual-display projection according to [plan], wiring [SurfaceEncoder], an optional
     * [FrameGate] rate-pacer/letterboxer, [VirtualDisplay], and [CarPresentation] for [content].
     */
    @Synchronized
    fun start(
        plan: VideoPlan,
        onConfig: (ByteArray) -> Unit,
        onFrame: (ByteArray, Boolean) -> Unit,
        onTimedFrame: ((ByteArray, Boolean, Long) -> Unit)? = null,
        onFailure: ((Throwable) -> Unit)? = null,
        codecAttempt: Int = 0,
        alignedStreamLimit: Pair<Int, Int>? = null,
        content: @Composable () -> Unit
    ) {
        stop()
        // Capture current epoch so async codec failure callbacks from a stopped session are ignored.
        val epoch = sessionEpoch
        // An encoder may die only after the first real EGL frame was submitted.
        // Retry a bounded compatible AVC candidate without tearing down RTSP or audio.
        val codecFailure: (Throwable) -> Unit = { error ->
            main.post {
                synchronized(this@CarDisplay) {
                    if (epoch != sessionEpoch) return@synchronized
                    val failed = encoder
                    val currentIndex = failed?.selectedCandidateIndex ?: -1
                    val retrySameCandidate = error is MediaCodec.CodecException && failed != null &&
                        currentIndex in 0 until failed.candidateCount &&
                        failed.hasProducedOutput && retriedCandidateIndex != currentIndex
                    val next = if (retrySameCandidate) currentIndex else currentIndex + 1
                    val canRetry = error is MediaCodec.CodecException && failed != null &&
                        (retrySameCandidate || next in 1 until failed.candidateCount)
                    if (canRetry && failed != null) {
                        if (retrySameCandidate) retriedCandidateIndex = currentIndex
                        val retryPlan = video ?: plan
                        val action = if (retrySameCandidate) "same codec candidate after output flowed" else "next codec candidate"
                        DiagLog.w(tag, "H.264 encoder failed asynchronously, retrying $action | candidate=${next + 1}/${failed.candidateCount} format=${retryPlan.streamWidth}x${retryPlan.streamHeight}@${retryPlan.fps}")
                        runCatching {
                            codecRecovering = true
                            try {
                                // Preserve a rate reduced by the car or thermal protection.
                                start(retryPlan.copy(fps = requestedFrameRate), onConfig, onFrame, onTimedFrame, onFailure, next, content = content)
                            } finally {
                                codecRecovering = false
                            }
                        }.onFailure { retryError ->
                            stop()
                            DiagLog.e(tag, "Failed to rebind virtual display on H.264 codec retry", retryError)
                            onFailure?.invoke(retryError)
                        }
                    } else {
                        DiagLog.e(tag, "H.264 encoder failed with no remaining codec candidates | candidate=${currentIndex + 1} total=${failed?.candidateCount ?: 0}", error)
                        onFailure?.invoke(error)
                    }
                }
            }
        }
        requestedFrameRate = plan.fps.coerceIn(1, 60)
        val fps = VideoPlans.withinCap(requestedFrameRate, frameRateCap)
        val savePower = FTApp.instance.prefs.encoderSavePower
        width = plan.contentWidth
        height = plan.contentHeight
        streamWidth = plan.streamWidth
        streamHeight = plan.streamHeight
        frameIntervalMs = (1000L / fps.coerceIn(1, 120)).coerceAtLeast(8L)
        fun startEncoder(gated: Boolean, sizeLimit: Pair<Int, Int>? = null): SurfaceEncoder = SurfaceEncoder(
            streamWidth, streamHeight, fps, plan.bitrate, plan.qpFloor, onConfig, onFrame,
            gated = gated, onTimedFrame = onTimedFrame, savePower = savePower,
            constantBitrate = plan.constantBitrate, onFailure = codecFailure,
            startCandidateIndex = codecAttempt, allowFormatCapabilityProbe = allowFormatCapabilityProbe,
            allowVbrFallback = plan.allowVbrFallback, alignedStreamLimit = sizeLimit, framePrefixBytes = framePrefixBytes
        ).also {
            encoder = it
            it.start()
        }
        val enc = startEncoder(gated = true, sizeLimit = alignedStreamLimit)
        streamWidth = enc.width
        streamHeight = enc.height
        val preserveAspect = plan.preserveAspect || streamWidth != plan.streamWidth || streamHeight != plan.streamHeight
        val g = FrameGate(width, height, streamWidth, streamHeight, enc.surface ?: throw IllegalStateException("no encoder surface"), preserveAspect = preserveAspect, onFailure = codecFailure)
        val surface = if (g.start(fps)) {
            gate = g
            g.input ?: throw IllegalStateException("no frame gate surface")
        } else {
            enc.stop()
            if (preserveAspect) throw IllegalStateException("Aspect-preserving frame gate required")
            width = streamWidth
            height = streamHeight
            DiagLog.w(tag, "Frame gate unavailable, rendering directly at stream size (car may stretch image) | stream=${streamWidth}x$streamHeight")
            startEncoder(gated = false).surface ?: throw IllegalStateException("no encoder surface")
        }
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val density = Sizing.carDpi(height)
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        val vd = dm.createVirtualDisplay("FT", width, height, density, surface, flags)
        virtualDisplay = vd
        video = plan.copy(streamWidth = streamWidth, streamHeight = streamHeight, fps = fps, preserveAspect = preserveAspect)
        onVideoChanged?.invoke(video)
        DiagLog.i(tag, "Created virtual car display | size=${width}x${height} stream=${streamWidth}x${streamHeight} dpi=$density displayId=${vd.display.displayId}")
        main.post {
            synchronized(this@CarDisplay) {
                if (virtualDisplay !== vd) return@synchronized
                var p: CarPresentation? = null
                try {
                    p = CarPresentation(context, vd.display, content)
                    p.show()
                    presentation = p
                    _active.value = true
                    watch.start()
                    if (gate == null) {
                        main.postDelayed(ticker, frameIntervalMs)
                        DiagLog.i(tag, "Car presentation shown with timer redraw | intervalMs=$frameIntervalMs fps=${1000L / frameIntervalMs}")
                    } else {
                        DiagLog.i(tag, "Car presentation shown with frame gate pacing | maxFps=${1000L / frameIntervalMs} intervalMs=$frameIntervalMs")
                    }
                } catch (t: Throwable) {
                    if (presentation !== p) runCatching { p?.destroy() }
                    stop()
                    DiagLog.e(tag, "Failed to show car presentation on virtual display", t)
                    onFailure?.invoke(t)
                }
            }
        }
    }

    /** Requests an immediate IDR keyframe from the video encoder and nudges [FrameGate] to redraw. */
    fun requestKeyframe(): Boolean {
        val asked = encoder?.requestKeyframe() ?: false
        gate?.redraw()
        return asked
    }

    /** Temporarily keeps [FrameGate] awake at full frame rate after user interaction. */
    fun wake() {
        gate?.wake(WAKE_MS)
    }

    /** Sets the target projection frame rate (clamped to `1..60`), subject to any active [setFrameRateCap]. */
    @Synchronized
    fun setFrameRate(fps: Int) {
        requestedFrameRate = fps.coerceIn(1, 60)
        applyFrameRate()
    }

    // A temporary projection cap must not overwrite the car/thermal rate to restore.
    // Keep it across encoder restarts; the projection owner clears it on hiding AA.
    /** Applies (or clears with `0`) a temporary upper cap on the effective frame rate. */
    @Synchronized
    fun setFrameRateCap(fps: Int) {
        frameRateCap = if (fps > 0) fps.coerceIn(1, 60) else 0
        applyFrameRate()
    }

    @Synchronized
    fun setBitrate(bitrate: Int) {
        encoder?.setBitrate(bitrate)
        video = video?.copy(bitrate = bitrate)
    }

    private fun applyFrameRate() {
        val f = VideoPlans.withinCap(requestedFrameRate, frameRateCap)
        val interval = (1000L / f).coerceAtLeast(8L)
        if (interval == frameIntervalMs) return
        frameIntervalMs = interval
        encoder?.setOperatingRate(f)
        video = video?.copy(fps = f)
        onVideoChanged?.invoke(video)
        val g = gate
        if (g != null) {
            g.setRate(f)
            DiagLog.i(tag, "Updated car display frame rate cap | fps=$f intervalMs=$interval mode=frame-gate")
        } else {
            DiagLog.i(tag, "Updated car display redraw rate | fps=$f intervalMs=$interval mode=timer")
        }
    }

    /**
     * Converts encoded stream coordinates ([x], [y]) into virtual-display content coordinates,
     * accounting for either aspect-preserving letterboxing or uniform stretching.
     */
    fun toContent(x: Int, y: Int): Pair<Int, Int> {
        val sw = streamWidth.coerceAtLeast(1)
        val sh = streamHeight.coerceAtLeast(1)
        if (sw == width && sh == height) return x to y
        if (video?.preserveAspect == true) {
            val scale = minOf(sw.toDouble() / width, sh.toDouble() / height)
            val visibleW = width * scale
            val visibleH = height * scale
            val left = (sw - visibleW) / 2.0
            val top = (sh - visibleH) / 2.0
            return ((x - left) / scale).toInt().coerceIn(0, width - 1) to
                ((y - top) / scale).toInt().coerceIn(0, height - 1)
        }
        return (x.toLong() * width / sw).toInt() to (y.toLong() * height / sh).toInt()
    }

    /**
     * Queues a [CarTouch] event for dispatch on the main thread, coalescing consecutive [CarTouch.MOVE]
     * events so the UI is not flooded while still flushing any pending move before finger release.
     */
    fun dispatchTouch(t: CarTouch) {
        if (t.action == CarTouch.MOVE) {
            val first = synchronized(moveLock) {
                val none = pendingMove == null
                pendingMove = t
                none
            }
            if (first) main.post(flushMove)
            return
        }
        val finalMove = synchronized(moveLock) { pendingMove.also { pendingMove = null } }
        main.removeCallbacks(flushMove)
        main.post {
            // A fast finger release may arrive before the coalesced MOVE runs.
            // Do not discard that MOVE: sliders and swipes need it before UP.
            if (t.action == CarTouch.UP || t.action == CarTouch.POINTER_UP) {
                finalMove?.let { deliver(it) }
            }
            deliver(t)
        }
    }

    private fun deliver(t: CarTouch) {
        val v = presentation?.window?.decorView ?: return
        val now = SystemClock.uptimeMillis()
        when (t.action) {
            CarTouch.DOWN -> {
                downTime = now
                fingers = 1
                firstId = 0
                second = null
            }
            CarTouch.POINTER_DOWN -> if (fingers == 1) {
                fingers = 2
                second = (if (t.x2 >= 0) t.x2 else t.x).toFloat() to (if (t.y2 >= 0) t.y2 else t.y).toFloat()
            } else return
            else -> if (downTime == 0L) {
                downTime = now
                fingers = 1
            }
        }
        if (t.x2 >= 0 && t.y2 >= 0 && fingers == 2 && t.action == CarTouch.MOVE) second = t.x2.toFloat() to t.y2.toFloat()
        val ev = if (fingers == 2) {
            val s2 = second ?: (t.x.toFloat() to t.y.toFloat())
            val action = when (t.action) {
                CarTouch.POINTER_DOWN -> MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                CarTouch.POINTER_UP -> MotionEvent.ACTION_POINTER_UP or (t.index.coerceIn(0, 1) shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                CarTouch.UP -> MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
                else -> MotionEvent.ACTION_MOVE
            }
            twoFingers(now, action, t.x.toFloat(), t.y.toFloat(), s2.first, s2.second)
        } else {
            val action = when (t.action) {
                CarTouch.DOWN -> MotionEvent.ACTION_DOWN
                CarTouch.UP -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val x = t.x.toFloat()
            val y = t.y.toFloat()
            // Some head units jump directly to UP at the release point without a trailing MOVE.
            if (action == MotionEvent.ACTION_UP && (x != lastX || y != lastY)) {
                val move = oneFinger(now, MotionEvent.ACTION_MOVE, firstId, x, y)
                v.dispatchTouchEvent(move)
                move.recycle()
            }
            lastX = x
            lastY = y
            oneFinger(now, action, firstId, x, y)
        }
        v.dispatchTouchEvent(ev)
        ev.recycle()
        when (t.action) {
            CarTouch.POINTER_UP -> {
                // If pointer 0 lifted first, promote pointer 1's ID for the remaining single-finger stream.
                if (t.index == 0) firstId = 1
                fingers = 1
                second = null
            }
            CarTouch.UP -> if (fingers == 2) {
                // If the HU sends a single UP while two fingers are tracked, emit final ACTION_UP after POINTER_UP.
                fingers = 1
                second = null
                val up = oneFinger(now, MotionEvent.ACTION_UP, firstId, t.x.toFloat(), t.y.toFloat())
                v.dispatchTouchEvent(up)
                up.recycle()
                downTime = 0L
            } else {
                downTime = 0L
            }
            else -> Unit
        }
    }

    private fun oneFinger(now: Long, action: Int, id: Int, x: Float, y: Float): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply { this.id = id; toolType = MotionEvent.TOOL_TYPE_FINGER })
        val coords = arrayOf(MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f })
        return MotionEvent.obtain(downTime, now, action, 1, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }

    private fun twoFingers(now: Long, action: Int, x: Float, y: Float, x2: Float, y2: Float): MotionEvent {
        val props = arrayOf(
            MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_FINGER },
            MotionEvent.PointerProperties().apply { id = 1; toolType = MotionEvent.TOOL_TYPE_FINGER }
        )
        val coords = arrayOf(
            MotionEvent.PointerCoords().apply { this.x = x; this.y = y; pressure = 1f; size = 1f },
            MotionEvent.PointerCoords().apply { this.x = x2; this.y = y2; pressure = 1f; size = 1f }
        )
        return MotionEvent.obtain(downTime, now, action, 2, props, coords, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
    }

    /** Tears down the presentation, virtual display, frame gate, and encoder, invalidating pending callbacks. */
    @Synchronized
    fun stop() {
        sessionEpoch++
        if (!codecRecovering) retriedCandidateIndex = null
        video = null
        onVideoChanged?.invoke(null)
        watch.stop()
        main.removeCallbacks(ticker)
        main.removeCallbacks(flushMove)
        synchronized(moveLock) { pendingMove = null }
        downTime = 0L
        fingers = 0
        val p = presentation
        presentation = null
        val vd = virtualDisplay
        virtualDisplay = null
        // Presentation lifecycle and display release must stay ordered on Main.
        // Holding the same monitor during show prevents stop from losing its owner.
        if (p != null || vd != null) main.post {
            runCatching { p?.destroy() }
            runCatching { vd?.release() }
        }
        _active.value = false
        runCatching { gate?.stop() }
        gate = null
        runCatching { encoder?.stop() }
        encoder = null
    }

    companion object {
        private const val WAKE_MS = 2_500L
    }
}
