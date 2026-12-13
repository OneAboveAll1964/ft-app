package app.ft

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.ft.projection.CarTouch
import app.ft.projection.TouchFrame
import app.ft.projection.TouchStream
import android.view.accessibility.AccessibilityEvent
import app.ft.core.DiagLog

/**
 * Accessibility service that injects touch gestures forwarded from the car head unit
 * onto the phone display (or a specified virtual display) and exposes global navigation actions.
 */
class FTTouchService : AccessibilityService() {
    companion object {
        /** Currently bound service instance, or `null` when the accessibility service is off. */
        @Volatile var instance: FTTouchService? = null
            private set
        /** Whether the accessibility touch injector is currently active. */
        val enabled: Boolean get() = instance != null
        private val _connected = kotlinx.coroutines.flow.MutableStateFlow(false)
        /** Observable connection state for UI and service readiness checks. */
        val connected: kotlinx.coroutines.flow.StateFlow<Boolean> = _connected
        // Short segment duration used when chaining continued Accessibility gestures.
        private const val SEGMENT_MS = 32L
    }

    private val main = Handler(Looper.getMainLooper())
    private val stream = TouchStream()
    private val pending = ArrayDeque<TouchFrame>()
    private data class Stroke(val x: Float, val y: Float, val segment: GestureDescription.StrokeDescription)
    private val strokes = mutableMapOf<Int, Stroke>()
    private var target = 0
    private var generation = 0
    private var sending = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        _connected.value = true
        DiagLog.i("Touch", "Accessibility touch injector connected")
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        gone()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        gone()
        super.onDestroy()
    }

    private fun gone() {
        if (instance !== this) return
        resetInjection()
        instance = null
        _connected.value = false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    private fun resetInjection() {
        generation++
        sending = false
        pending.clear()
        strokes.clear()
        stream.reset()
    }

    /** Serialize continuations, retaining only the latest MOVE between pointer transitions. */
    fun inject(t: CarTouch, displayId: Int = 0) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { if (instance === this) inject(t, displayId) }
            return
        }
        if (t.action == CarTouch.DOWN) {
            resetInjection()
            target = displayId
        }
        if (target != displayId) return
        stream.accept(t) { frame ->
            if (frame.touch.action == CarTouch.MOVE && pending.lastOrNull()?.touch?.action == CarTouch.MOVE)
                pending.removeLast()
            pending.addLast(frame)
        }
        if (!sending) dispatchNext()
    }

    private fun dispatchNext() {
        val frame = pending.removeFirstOrNull() ?: return
        val t = frame.touch
        val token = generation
        val ok = runCatching {
            val builder = GestureDescription.Builder()
            if (target > 0 && Build.VERSION.SDK_INT >= 30) builder.setDisplayId(target)
            fun add(id: Int, index: Int, x: Float, y: Float) {
                val previous = strokes[id]
                val path = Path().apply {
                    moveTo(previous?.x ?: x, previous?.y ?: y)
                    lineTo(x, y)
                }
                val keep = t.action != CarTouch.UP && t.action != CarTouch.CANCEL &&
                    !(t.action == CarTouch.POINTER_UP && t.index == index)
                val segment = previous?.segment?.continueStroke(path, 0L, SEGMENT_MS, keep)
                    ?: GestureDescription.StrokeDescription(path, 0L, SEGMENT_MS, keep)
                if (keep) strokes[id] = Stroke(x, y, segment) else strokes.remove(id)
                builder.addStroke(segment)
            }
            add(frame.firstId, 0, t.x.toFloat(), t.y.toFloat())
            if (t.x2 >= 0) add(frame.secondId, 1, t.x2.toFloat(), t.y2.toFloat())
            sending = true
            dispatchGesture(builder.build(), object : GestureResultCallback() {
                override fun onCompleted(gesture: GestureDescription) {
                    if (token != generation) return
                    sending = false
                    dispatchNext()
                }
                override fun onCancelled(gesture: GestureDescription) {
                    if (token == generation) resetInjection()
                }
            }, main)
        }.getOrDefault(false)
        if (!ok) {
            DiagLog.w("Touch", "Gesture rejected | action=${t.action} display=$target")
            resetInjection()
        }
    }

    private var atomicTapAccepted = 0L
    private var atomicTapCompleted = 0L
    private var atomicTapCancelled = 0L
    private var atomicTapRejected = 0L

    private fun logAtomicTapSummary(reason: String) {
        // No x/y, package, activity or other user input is collected.
        DiagLog.i("MirrorTouch", "Mirrored touch tap $reason | requests=$atomicTapAccepted completed=$atomicTapCompleted cancelled=$atomicTapCancelled rejected=$atomicTapRejected")
    }

    /** A single, completed Accessibility gesture for a mirrored stationary touch. */
    fun tap(x: Float, y: Float, durationMs: Long = 50L) {
        resetInjection()
        // Clamp below 60ms up to 60ms so Android's gesture dispatcher registers a valid tap/long-press.
        val duration = durationMs.coerceIn(60L, 1_200L)
        val path = Path().apply { moveTo(x, y); lineTo(x, y) }
        val result = runCatching {
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0L, duration)).build()
            dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) {
                    atomicTapCompleted++
                    // Log the first 3 taps and then every power-of-two count to avoid log spam.
                    if (atomicTapCompleted <= 3L ||
                        ((atomicTapCompleted and (atomicTapCompleted - 1L)) == 0L))
                        logAtomicTapSummary("completed")
                }
                override fun onCancelled(gestureDescription: GestureDescription) {
                    atomicTapCancelled++
                    logAtomicTapSummary("cancelled")
                }
            }, null)
        }
        if (result.getOrDefault(false)) atomicTapAccepted++
        else {
            atomicTapRejected++
            logAtomicTapSummary("rejected")
        }
    }

    /** Triggers the system Back action on the phone. */
    fun back() = performGlobalAction(GLOBAL_ACTION_BACK)
    /** Triggers the system Home action on the phone. */
    fun home() = performGlobalAction(GLOBAL_ACTION_HOME)
    /** Opens the system Recents overview on the phone. */
    fun recents() = performGlobalAction(GLOBAL_ACTION_RECENTS)
    /** Expands the system notification shade on the phone. */
    fun notifications() = performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
}
