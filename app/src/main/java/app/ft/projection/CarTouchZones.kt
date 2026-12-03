package app.ft.projection

import android.graphics.Rect
import java.util.concurrent.ConcurrentHashMap

/** Thread-safe registry of rectangular touch hit-test zones on the projected car screen. */
object CarTouchZones {
    private val zones = ConcurrentHashMap<String, Rect>()

    /** Registers or replaces a named touch zone [rect] under [key]. */
    fun put(key: String, rect: Rect) {
        zones[key] = rect
    }

    /** Removes the touch zone registered under [key]. */
    fun remove(key: String) {
        zones.remove(key)
    }

    /** Returns `true` if ([x], [y]) falls inside any currently registered touch zone. */
    fun hit(x: Int, y: Int): Boolean = zones.values.any { it.contains(x, y) }
}
