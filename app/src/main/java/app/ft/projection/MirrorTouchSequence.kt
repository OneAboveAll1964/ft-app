package app.ft.projection

import kotlin.math.abs

/**
 * A short single-finger press is one complete accessibility gesture, not
 * asynchronous DOWN and UP continuations that can cancel each other.
 * The first real drag still generates DOWN/MOVE, then MOVE/UP.
 */
internal class MirrorTouchSequence {
    /** Dispatched touch command emitted to the phone-side injector (`action` is [CarTouch] or [TAP]). */
    data class Command(val action: Int, val x: Float, val y: Float, val durationMs: Long = 0)
    companion object {
        /** Synthetic action representing a complete tap gesture with a measured hold duration. */
        const val TAP = 3
        /** Minimum pointer travel in pixels required to promote a press into a drag sequence. */
        private const val THRESHOLD_PX = 10f
    }

    private var origin: Command? = null
    private var downAtMs = 0L
    private var dragging = false

    /** A pinch must commit the deferred press even if neither finger has moved yet. */
    fun beginPinch(): Command? {
        val start = origin ?: return null
        if (dragging) return null
        dragging = true
        return start
    }

    /** Clears any in-flight touch gesture state. */
    fun reset() {
        origin = null
        downAtMs = 0L
        dragging = false
    }

    /**
     * Feeds a raw [CarTouch] event and returns zero or more [Command]s ready for dispatch.
     *
     * Buffers `DOWN` until pointer movement exceeds [THRESHOLD_PX] (emitting `DOWN` + `MOVE`) or
     * until `UP` arrives (emitting a single [TAP] command).
     */
    fun accept(action: Int, x: Float, y: Float, nowMs: Long): List<Command> = when (action) {
        CarTouch.DOWN -> {
            reset()
            origin = Command(CarTouch.DOWN, x, y)
            downAtMs = nowMs
            emptyList()
        }
        CarTouch.MOVE -> {
            val start = origin
            if (start == null) emptyList()
            else if (!dragging && (abs(start.x - x) > THRESHOLD_PX || abs(start.y - y) > THRESHOLD_PX)) {
                dragging = true
                // Replay the deferred origin DOWN together with the first MOVE past the slop threshold.
                listOf(start, Command(CarTouch.MOVE, x, y))
            } else if (dragging) listOf(Command(CarTouch.MOVE, x, y)) else emptyList()
        }
        CarTouch.UP -> {
            val start = origin
            val wasDragging = dragging
            // Clamp tap duration so ultra-short taps still register and stalled presses stay bounded.
            val duration = (nowMs - downAtMs).coerceIn(60L, 1_200L)
            reset()
            if (start == null) emptyList()
            else if (wasDragging) listOf(Command(CarTouch.UP, x, y))
            else listOf(Command(TAP, x, y, duration))
        }
        else -> emptyList()
    }
}
