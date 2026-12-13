package app.ft.projection

/**
 * Transport-agnostic touch event received from a car head unit, supporting up to two simultaneous pointers.
 *
 * @property action One of [DOWN], [UP], [MOVE], [POINTER_DOWN], or [POINTER_UP].
 * @property x Primary pointer X coordinate in display pixels.
 * @property y Primary pointer Y coordinate in display pixels.
 * @property x2 Secondary pointer X coordinate, or `-1` when absent.
 * @property y2 Secondary pointer Y coordinate, or `-1` when absent.
 * @property index Pointer index associated with [POINTER_DOWN] or [POINTER_UP].
 */
data class CarTouch(val action: Int, val x: Int, val y: Int, val x2: Int = -1, val y2: Int = -1, val index: Int = 0) {
    internal fun mapped(transform: (Int, Int) -> Pair<Float, Float>): CarTouch {
        val a = transform(x, y)
        val b = if (x2 >= 0 && y2 >= 0) transform(x2, y2) else null
        return copy(x = a.first.toInt(), y = a.second.toInt(),
            x2 = b?.first?.toInt() ?: -1, y2 = b?.second?.toInt() ?: -1)
    }

    companion object {
        const val DOWN = 0
        const val UP = 1
        const val MOVE = 2
        const val CANCEL = 3
        const val POINTER_DOWN = 5
        const val POINTER_UP = 6
    }
}
