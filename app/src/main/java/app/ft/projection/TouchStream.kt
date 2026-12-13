package app.ft.projection

/** Android pointer IDs survive a lift even when the remaining point moves to slot zero. */
internal data class TouchFrame(val touch: CarTouch, val firstId: Int) {
    val secondId get() = 1 - firstId
}

internal class TouchStream {
    private var active = false
    private var first = 0
    private var second: Pair<Int, Int>? = null

    fun reset() {
        active = false
        first = 0
        second = null
    }

    fun accept(t: CarTouch, emit: (TouchFrame) -> Unit) {
        if (t.action == CarTouch.DOWN) {
            reset()
            active = true
            emit(TouchFrame(CarTouch(CarTouch.DOWN, t.x, t.y), first))
            return
        }
        if (!active) return
        val pair = t.x2 >= 0 && t.y2 >= 0
        // Some receivers signal a second contact without sending its location.
        // Wait for real coordinates instead of creating a pinch with zero initial span.
        if (second == null && pair && (t.action == CarTouch.POINTER_DOWN || t.action == CarTouch.MOVE)) {
            second = t.x2 to t.y2
            emit(TouchFrame(t.copy(action = CarTouch.POINTER_DOWN, index = 1), first))
            return
        }
        if (t.action == CarTouch.POINTER_DOWN) return
        if (second != null && pair) second = t.x2 to t.y2
        val both = second?.let { t.copy(x2 = it.first, y2 = it.second) }
        when (t.action) {
            CarTouch.MOVE -> emit(TouchFrame(both ?: t, first))
            CarTouch.POINTER_UP -> if (both != null) {
                val index = t.index.coerceIn(0, 1)
                emit(TouchFrame(both.copy(index = index), first))
                if (index == 0) first = 1 - first
                second = null
            }
            CarTouch.UP, CarTouch.CANCEL -> {
                if (both != null && t.action == CarTouch.UP)
                    emit(TouchFrame(both.copy(action = CarTouch.POINTER_UP, index = 1), first))
                emit(TouchFrame(if (both != null && t.action == CarTouch.CANCEL) both
                    else CarTouch(t.action, t.x, t.y), first))
                reset()
            }
        }
    }
}
