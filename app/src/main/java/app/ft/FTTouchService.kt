package app.ft

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.os.SystemClock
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

    private var stroke: GestureDescription.StrokeDescription? = null
    private var target = 0
    private var downAt = 0L
    private var lastX = 0f
    private var lastY = 0f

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
        instance = null
        _connected.value = false
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    /**
     * Dispatches a streaming pointer event (`0` = down, `2` = move, anything else = up/cancel)
     * as chained [GestureDescription.StrokeDescription] segments on [displayId].
     */
    fun inject(action: Int, x: Float, y: Float, displayId: Int = 0) {
        target = displayId
        when (action) {
            0 -> {
                // Start a continued stroke (willContinue = true) so subsequent MOVE/UP events chain seamlessly.
                lastX = x
                lastY = y
                downAt = SystemClock.uptimeMillis()
                val p = Path().apply { moveTo(x, y); lineTo(x, y) }
                stroke = GestureDescription.StrokeDescription(p, 0L, SEGMENT_MS, true).also { dispatch(it) }
            }
            2 -> {
                val previous = stroke ?: return
                if (lastX == x && lastY == y) return
                val p = Path().apply { moveTo(lastX, lastY); lineTo(x, y) }
                lastX = x
                lastY = y
                stroke = runCatching { previous.continueStroke(p, 0L, SEGMENT_MS, true) }
                    .getOrNull()?.also { dispatch(it) }
            }
            else -> {
                // End the active stroke (willContinue = false), or synthesize a single-point up if down was lost.
                val previous = stroke
                val p = Path().apply { moveTo(lastX, lastY); lineTo(x, y) }
                val last = if (previous != null) {
                    runCatching { previous.continueStroke(p, 0L, SEGMENT_MS, false) }.getOrNull()
                } else {
                    GestureDescription.StrokeDescription(Path().apply { moveTo(x, y); lineTo(x, y) }, 0L, SEGMENT_MS, false)
                }
                stroke = null
                lastX = x
                lastY = y
                last?.let { dispatch(it) }
            }
        }
    }

    private fun dispatch(s: GestureDescription.StrokeDescription) {
        val ok = runCatching {
            val b = GestureDescription.Builder().addStroke(s)
            if (target > 0 && Build.VERSION.SDK_INT >= 30) b.setDisplayId(target)
            dispatchGesture(b.build(), null, null)
        }.getOrDefault(false)
        // Clear the active stroke if dispatch fails so subsequent moves don't chain onto a rejected stroke.
        if (!ok) stroke = null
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
