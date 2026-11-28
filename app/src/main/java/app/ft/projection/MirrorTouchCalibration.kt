package app.ft.projection

import android.content.Context
import app.ft.core.DiagLog
import app.ft.core.CarProfiles
import app.ft.iccoa.IccoaVehicleStores
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.roundToInt

/** Measured content rectangle on the HU, not guessed from the phone resolution. */
internal data class MirrorTouchBounds(
    val left: Int, val top: Int, val right: Int, val bottom: Int,
    val frameWidth: Int, val frameHeight: Int
) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val portrait: Boolean get() = frameHeight > frameWidth
    /** Checks that the bounds are non-trivial and still match [frame]'s dimensions. */
    fun validFor(frame: MirrorFrame): Boolean =
        width > 100 && height > 100 && frame.width == frameWidth &&
            frame.height == frameHeight && frame.width > 0 && frame.height > 0
    /** Returns `true` if head-unit pixel ([x], [y]) lies within the mirrored video rectangle. */
    fun inside(x: Int, y: Int) = x >= left && x < right && y >= top && y < bottom
    /** Converts head-unit pixel ([x], [y]) into `[0, 999]` normalized coordinates within this rectangle. */
    fun normalized(x: Int, y: Int): Pair<Int, Int> =
        ((x - left).toDouble() * 1000 / width).roundToInt().coerceIn(0, 999) to
            ((y - top).toDouble() * 1000 / height).roundToInt().coerceIn(0, 999)
}

/** Holds the most recently rendered mirrored phone viewport bounds on the car display. */
internal object MirrorTouchViewport {
    @Volatile var bounds: MirrorTouchBounds? = null
        private set
    fun update(left: Int, top: Int, right: Int, bottom: Int, frameWidth: Int, frameHeight: Int) {
        bounds = MirrorTouchBounds(left, top, right, bottom, frameWidth, frameHeight)
    }
    /** Returns the active bounds only if they match [frame]'s dimensions. */
    fun current(frame: MirrorFrame): MirrorTouchBounds? = bounds?.takeIf { it.validFor(frame) }
    fun clear() { bounds = null }
}

/** UI progress state for the 4-point mirror touch calibration wizard (`step == 0` when idle). */
internal data class MirrorCalibrationState(val step: Int = 0, val portrait: Boolean = true)

/**
 * Mirror-specific calibration is deliberately separate from the full-width FT UI.
 * Values are normalized to the visible phone-image rectangle, so rotating/resizing
 * the phone cannot apply landscape pixel dimensions to a portrait viewport.
 * Also keeps independent per-orientation profiles on the same Toyota HU.
 */
internal object MirrorTouchCalibration {
    private const val UNIT = 1000
    private const val PREFS = "ft-iccoa-touch"
    private val _state = MutableStateFlow(MirrorCalibrationState())
    val state: StateFlow<MirrorCalibrationState> = _state
    private val taps = mutableListOf<TouchPoint>()
    private var swallowUp = false

    /** Starts a 4-point calibration sequence for the current mirror orientation in [bounds]. */
    fun begin(bounds: MirrorTouchBounds) {
        taps.clear()
        swallowUp = false
        _state.value = MirrorCalibrationState(step = 1, portrait = bounds.portrait)
    }

    /** Aborts any in-progress mirror calibration and clears collected taps. */
    fun cancel() {
        taps.clear()
        _state.value = MirrorCalibrationState()
    }

    private fun key(bounds: MirrorTouchBounds, carWidth: Int, carHeight: Int): String =
        "${carWidth}x${carHeight}_mirror_${if (bounds.portrait) "portrait" else "landscape"}_quad4"

    /** Deletes saved mirror touch calibration for the current resolution and orientation. */
    fun reset(context: Context, bounds: MirrorTouchBounds, carWidth: Int, carHeight: Int,
              vehicleProfileId: String = CarProfiles.selectedId(context)) {
        cancel()
        context.getSharedPreferences(IccoaVehicleStores.name(PREFS, vehicleProfileId), Context.MODE_PRIVATE)
            .edit().remove(key(bounds, carWidth, carHeight)).apply()
        DiagLog.i("ICCOA", "Mirror touch calibration reset | orientation=${if (bounds.portrait) "portrait" else "landscape"} display=${carWidth}x$carHeight")
    }

    /**
     * Intercepts raw touch events during mirror calibration, recording normalized taps on [CarTouch.DOWN]
     * and swallowing trailing MOVE/UP events of the same gesture. Returns `true` if consumed.
     */
    fun consume(context: Context, action: Int, x: Int, y: Int, bounds: MirrorTouchBounds,
                carWidth: Int, carHeight: Int, vehicleProfileId: String = CarProfiles.selectedId(context)): Boolean {
        val st = _state.value
        if (st.step !in 1..4) {
            if (!swallowUp) return false
            if (action == CarTouch.UP) swallowUp = false
            return true
        }
        // Abort if the phone rotated mid-calibration so taps from different orientations are never mixed.
        if (st.portrait != bounds.portrait) {
            cancel()
            DiagLog.w("ICCOA", "Phone orientation changed during mirror touch calibration; cancelling so user can restart | wasPortrait=${st.portrait} nowPortrait=${bounds.portrait}")
            return true
        }
        if (action != CarTouch.DOWN) {
            if (action == CarTouch.UP) swallowUp = false
            return true
        }
        swallowUp = true
        val (nx, ny) = bounds.normalized(x, y)
        taps.add(TouchPoint(nx.toDouble(), ny.toDouble()))
        if (taps.size < 4) {
            _state.value = st.copy(step = taps.size + 1)
            return true
        }
        val quad = TouchQuad.fromSamples(taps, UNIT, UNIT)
        if (quad == null) {
            taps.clear()
            _state.value = st.copy(step = 1)
            DiagLog.w("ICCOA", "Mirror 4-point touch calibration geometry rejected; resetting to step 1 | orientation=${if (bounds.portrait) "portrait" else "landscape"}")
        } else {
            context.getSharedPreferences(IccoaVehicleStores.name(PREFS, vehicleProfileId), Context.MODE_PRIVATE).edit()
                .putString(key(bounds, carWidth, carHeight), quad.serialize()).apply()
            DiagLog.i("ICCOA", "Mirror 4-point touch calibration saved | orientation=${if (bounds.portrait) "portrait" else "landscape"} display=${carWidth}x$carHeight")
            cancel()
        }
        return true
    }

    /** Maps a raw head-unit touch ([x], [y]) into calibrated `[0, 999]` normalized mirror coordinates. */
    fun map(context: Context, bounds: MirrorTouchBounds, x: Int, y: Int,
            carWidth: Int, carHeight: Int, vehicleProfileId: String = CarProfiles.selectedId(context)): Pair<Int, Int> {
        val normalized = bounds.normalized(x, y)
        val saved = context.getSharedPreferences(IccoaVehicleStores.name(PREFS, vehicleProfileId), Context.MODE_PRIVATE)
            .getString(key(bounds, carWidth, carHeight), null) ?: return normalized
        return TouchQuad.deserialize(saved, UNIT, UNIT)?.map(normalized.first, normalized.second, UNIT, UNIT)
            ?: normalized
    }
}
