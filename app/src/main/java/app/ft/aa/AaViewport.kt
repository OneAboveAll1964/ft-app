package app.ft.aa

import app.ft.projection.CarTouch
import app.ft.projection.TouchFrame
import app.ft.projection.TouchStream

/** Physical screen rectangle (in host/car display pixels) occupied by the AA video viewport. */
data class AaViewport(val left: Int, val top: Int, val width: Int, val height: Int) {
    /** Returns true if physical display coordinate ([x], [y]) lies inside this viewport. */
    fun contains(x: Int, y: Int): Boolean =
        width > 0 && height > 0 && x >= left && x < left + width && y >= top && y < top + height

    /**
     * Maps a physical display coordinate ([x], [y]) into negotiated AA input space
     * `[0, targetWidth) x [0, targetHeight)`, clamping out-of-bounds drags to the edges.
     */
    fun map(x: Int, y: Int, targetWidth: Int, targetHeight: Int): Pair<Int, Int> =
        // Use Long multiplication to prevent 32-bit overflow on large pixel * target values.
        (((x - left).toLong() * targetWidth / width.coerceAtLeast(1)).toInt()
            .coerceIn(0, (targetWidth - 1).coerceAtLeast(0))) to
        (((y - top).toLong() * targetHeight / height.coerceAtLeast(1)).toInt()
            .coerceIn(0, (targetHeight - 1).coerceAtLeast(0)))
}

/** Shared holder for the currently laid-out [AaViewport] published by the UI. */
object AaTouchViewport {
    @Volatile var bounds: AaViewport? = null
}

/**
 * Freeze both physical viewport and negotiated AA input dimensions at DOWN.
 * A rotation or layout remeasurement during a drag must not remap MOVE/UP
 * into a different coordinate space. New geometry applies to the next DOWN.
 */
internal class AaTouchGestureViewport {
    private val pointers = TouchStream()

    fun route(t: CarTouch, viewport: AaViewport?, width: Int, height: Int, send: (TouchFrame) -> Unit) {
        val primary = map(when (t.action) {
            CarTouch.POINTER_DOWN, CarTouch.POINTER_UP, CarTouch.CANCEL -> CarTouch.MOVE
            else -> t.action
        }, t.x, t.y, viewport, width, height) ?: return
        val second = if (t.x2 >= 0 && t.y2 >= 0) active?.map(t.x2, t.y2, targetWidth, targetHeight) else null
        pointers.accept(t.copy(x = primary.first, y = primary.second,
            x2 = second?.first ?: -1, y2 = second?.second ?: -1), send)
        if (t.action == CarTouch.CANCEL) reset()
    }

    private var active: AaViewport? = null
    private var targetWidth = 0
    private var targetHeight = 0

    /**
     * Translates a touch event (`0`=DOWN, `1`=UP, `2`=MOVE) into AA coordinates,
     * returning null if the gesture started outside [viewport] or was cancelled.
     */
    fun map(
        action: Int, x: Int, y: Int,
        viewport: AaViewport?, width: Int, height: Int
    ): Pair<Int, Int>? {
        if (action !in 0..2) {
            reset()
            return null
        }
        if (action == 0) {
            active = null
            if (viewport == null || !viewport.contains(x, y) || width <= 0 || height <= 0)
                return null
            active = viewport.copy()
            targetWidth = width
            targetHeight = height
        }
        val captured = active ?: return null
        val mapped = captured.map(x, y, targetWidth, targetHeight)
        if (action == 1) active = null
        return mapped
    }

    /** Clears any captured in-progress gesture geometry. */
    fun reset() { active = null; pointers.reset() }
}
