package app.ft.projection

import app.ft.core.DiagLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.hypot
import kotlin.math.roundToInt

internal object TouchProbe {
    data class Sample(
        val touch: CarTouch? = null, val width: Int = 1, val height: Int = 1,
        val distance: Int? = null, val sawSecond: Boolean = false,
        val pairs: Int = 0, val spread: Int = 0, val gestures: Int = 0
    )
    private val current = MutableStateFlow<Sample?>(null)
    val state = current.asStateFlow()
    private var low = Int.MAX_VALUE
    private var high = 0
    private var drain = false

    @Synchronized fun start() {
        if (CarTouchCalibration.state.value.step != 0) return
        current.value = Sample()
        DiagLog.i("Touch", "Multitouch test started | via=${CarControls.state.value.via}")
    }

    @Synchronized fun stop() {
        val s = current.value ?: return
        current.value = null
        DiagLog.i("Touch", "Multitouch test finished | gestures=${s.gestures} second=${s.sawSecond} " +
            "pairSamples=${s.pairs} maxSpanChangePx=${s.spread}")
    }

    @Synchronized fun consume(t: CarTouch, width: Int, height: Int): Boolean {
        if (t.action == CarTouch.DOWN) drain = false
        val s = current.value ?: return drain
        drain = true
        val down = t.action == CarTouch.DOWN
        if (down || t.action == CarTouch.POINTER_DOWN) {
            low = Int.MAX_VALUE
            high = 0
        }
        val point = when (t.action) {
            CarTouch.UP, CarTouch.CANCEL -> null
            CarTouch.POINTER_UP -> if (t.index == 0 && t.x2 >= 0) CarTouch(CarTouch.MOVE, t.x2, t.y2)
                else CarTouch(CarTouch.MOVE, t.x, t.y)
            else -> t
        }
        val distance = if (point != null && point.x2 >= 0 && point.y2 >= 0)
            hypot(point.x.toDouble() - point.x2, point.y.toDouble() - point.y2).roundToInt() else null
        if (distance != null) {
            low = minOf(low, distance)
            high = maxOf(high, distance)
        }
        current.value = Sample(point, width.coerceAtLeast(1), height.coerceAtLeast(1), distance,
            s.sawSecond || t.action == CarTouch.POINTER_DOWN || distance != null,
            s.pairs + if (distance != null) 1 else 0, maxOf(s.spread, high - low),
            s.gestures + if (down) 1 else 0)
        return true
    }
}
