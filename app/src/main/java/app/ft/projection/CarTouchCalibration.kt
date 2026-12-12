package app.ft.projection

import android.content.Context
import app.ft.core.DiagLog
import app.ft.core.CarProfiles
import app.ft.iccoa.IccoaVehicleStores
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.roundToInt

/** Raw UIBC point in the FT virtual-display coordinate system. */
internal data class TouchPoint(val x: Double, val y: Double)

/**
 * Inverts the bilinear quadrilateral formed by four measured HU touches:
 * upper-left, upper-right, lower-left, lower-right. Unlike separate X/Y
 * gains, this handles a small shear and unequal horizontal/vertical scaling.
 */
internal class TouchQuad private constructor(
    private val topLeft: TouchPoint,
    private val topRight: TouchPoint,
    private val bottomLeft: TouchPoint,
    private val bottomRight: TouchPoint
) {
    /**
     * Maps a raw head-unit coordinate ([x], [y]) back into virtual-display pixel coordinates
     * by inverting the bilinear quad via Newton-Raphson iteration.
     */
    fun map(x: Int, y: Int, width: Int, height: Int): Pair<Int, Int> {
        val bX = topRight.x - topLeft.x
        val bY = topRight.y - topLeft.y
        val cX = bottomLeft.x - topLeft.x
        val cY = bottomLeft.y - topLeft.y
        val dX = topLeft.x - topRight.x - bottomLeft.x + bottomRight.x
        val dY = topLeft.y - topRight.y - bottomLeft.y + bottomRight.y
        var u = 0.5
        var v = 0.5
        // Solve F(u, v) = (x, y) on the unit square [0, 1]^2 spanning the four calibration targets.
        repeat(14) {
            val eX = topLeft.x + bX * u + cX * v + dX * u * v - x
            val eY = topLeft.y + bY * u + cY * v + dY * u * v - y
            val j11 = bX + dX * v
            val j12 = cX + dX * u
            val j21 = bY + dY * v
            val j22 = cY + dY * u
            val determinant = j11 * j22 - j12 * j21
            if (!determinant.isFinite() || abs(determinant) < 1e-5) return x to y
            val stepU = (eX * j22 - eY * j12) / determinant
            val stepV = (eY * j11 - eX * j21) / determinant
            u -= stepU
            v -= stepV
            if (!u.isFinite() || !v.isFinite() || abs(u) > 5 || abs(v) > 5) return x to y
        }
        // Calibration targets are placed at 15% inset from each edge (spanning 0.15..0.85).
        val outX = ((0.15 + 0.70 * u) * width).roundToInt().coerceIn(0, (width - 1).coerceAtLeast(0))
        val outY = ((0.15 + 0.70 * v) * height).roundToInt().coerceIn(0, (height - 1).coerceAtLeast(0))
        return outX to outY
    }

    val samples: List<TouchPoint> get() = listOf(topLeft, topRight, bottomLeft, bottomRight)

    /** Serializes the four corner points into a comma-separated preference string. */
    fun serialize(): String = samples.joinToString(",") { "${it.x},${it.y}" }

    companion object {
        /** Validates 4 calibration taps (TL, TR, BL, BR) and constructs a [TouchQuad], or `null` if degenerate. */
        fun fromSamples(points: List<TouchPoint>, width: Int, height: Int): TouchQuad? {
            if (points.size != 4 || width < 200 || height < 150) return null
            if (points.any { !it.x.isFinite() || !it.y.isFinite() ||
                    it.x !in 0.0..width.toDouble() || it.y !in 0.0..height.toDouble() }) return null
            val (tl, tr, bl, br) = points
            val minSpanX = width * 0.25
            val minSpanY = height * 0.25
            if (tr.x - tl.x < minSpanX || br.x - bl.x < minSpanX ||
                bl.y - tl.y < minSpanY || br.y - tr.y < minSpanY) return null
            // The bilinear Jacobian determinant is affine, so checking the four corners rules out a fold.
            fun determinant(left: TouchPoint, right: TouchPoint, top: TouchPoint, bottom: TouchPoint) =
                (right.x - left.x) * (bottom.y - top.y) - (right.y - left.y) * (bottom.x - top.x)
            if (determinant(tl, tr, tl, bl) <= 0 ||
                determinant(tl, tr, tr, br) <= 0 ||
                determinant(bl, br, tl, bl) <= 0 ||
                determinant(bl, br, tr, br) <= 0) return null
            val model = TouchQuad(tl, tr, bl, br)
            val cx = (tl.x + tr.x + bl.x + br.x) / 4
            val cy = (tl.y + tr.y + bl.y + br.y) / 4
            val bx = (tr.x + br.x - tl.x - bl.x) / 2
            val by = (tr.y + br.y - tl.y - bl.y) / 2
            val dx = (bl.x + br.x - tl.x - tr.x) / 2
            val dy = (bl.y + br.y - tl.y - tr.y) / 2
            if (bx * dy - by * dx < width * height * 0.06) return null
            val center = model.map(cx.roundToInt(), cy.roundToInt(), width, height)
            if (abs(center.first - width / 2) > width / 10 ||
                abs(center.second - height / 2) > height / 10) return null
            return model
        }

        fun deserialize(text: String, width: Int, height: Int): TouchQuad? {
            val items = text.split(",")
            if (items.size != 8) return null
            val values = items.map { it.toDoubleOrNull() ?: return null }
            return fromSamples(values.chunked(2).map { TouchPoint(it[0], it[1]) }, width, height)
        }
    }
}

/** FT157 X-only profile stays valid until four new points have been recorded. */
internal data class TouchScale(val gain: Double, val offsetPx: Double) {
    fun map(x: Int, width: Int): Int =
        (x * gain + offsetPx).roundToInt().coerceIn(0, (width - 1).coerceAtLeast(0))

    companion object {
        fun fromTwoTargets(width: Int, measuredLeft: Int, measuredRight: Int): TouchScale? {
            if (width < 200 || measuredRight - measuredLeft < width / 4) return null
            val wantedLeft = width * 0.20
            val wantedRight = width * 0.80
            val gain = (wantedRight - wantedLeft) / (measuredRight - measuredLeft).toDouble()
            if (!gain.isFinite() || gain !in 0.60..1.80) return null
            val offset = wantedLeft - measuredLeft * gain
            if (!offset.isFinite() || abs(offset) > width * 0.35) return null
            return TouchScale(gain, offset)
        }
    }
}

/** Progress state for the 4-point HU touch calibration wizard (`step == 0` when inactive). */
internal data class TouchCalibrationState(
    val step: Int = 0,
    val width: Int = 0,
    val height: Int = 0,
    val profileId: String? = null,
    val retry: Boolean = false,
    val completed: Boolean = false,
)

/** FT/phone-mirror HU calibration, independent of Android Auto's touch protocol. */
internal object CarTouchCalibration {
    private val _state = MutableStateFlow(TouchCalibrationState())
    val state: StateFlow<TouchCalibrationState> = _state
    private val _savedRevision = MutableStateFlow(0)
    val savedRevision: StateFlow<Int> = _savedRevision
    private val quadKey = Regex("""(\d+)x(\d+)_quad4""")
    private val points = mutableListOf<TouchPoint>()
    private var swallowUntilUp = false

    private fun store(context: Context, vehicleProfileId: String) =
        context.getSharedPreferences(IccoaVehicleStores.name("ft-iccoa-touch", vehicleProfileId), Context.MODE_PRIVATE)

    fun saved(context: Context, vehicleProfileId: String): List<SavedTouchCalibration> =
        store(context, vehicleProfileId).all.mapNotNull { (key, value) ->
            val match = quadKey.matchEntire(key) ?: return@mapNotNull null
            val width = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
            val height = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
            val quad = TouchQuad.deserialize(value as? String ?: return@mapNotNull null, width, height)
                ?: return@mapNotNull null
            SavedTouchCalibration(width, height, quad)
        }.sortedWith(compareBy(SavedTouchCalibration::width, SavedTouchCalibration::height))

    fun save(context: Context, vehicleProfileId: String, calibrations: List<SavedTouchCalibration>) {
        val editor = store(context, vehicleProfileId).edit()
        calibrations.forEach { (width, height, quad) ->
            editor.putString("${width}x${height}_quad4", quad.serialize())
        }
        editor.apply()
        _savedRevision.value++
    }

    /** Starts a 4-point touch calibration session for a virtual display of [width] x [height]. */
    fun begin(width: Int, height: Int, vehicleProfileId: String) {
        if (width < 200 || height < 150) return
        points.clear()
        swallowUntilUp = false
        _state.value = TouchCalibrationState(step = 1, width = width, height = height, profileId = vehicleProfileId)
    }

    /** Cancels an active calibration sequence without altering persisted calibration data. */
    fun cancel() {
        points.clear()
        _state.value = TouchCalibrationState()
    }

    /** Clears saved touch calibration (both 4-point quad and legacy X-only gain/offset) for [width] x [height]. */
    fun reset(context: Context, width: Int, height: Int, vehicleProfileId: String = CarProfiles.selectedId(context)) {
        cancel()
        val key = "${width}x${height}"
        store(context, vehicleProfileId).edit()
            .remove("${key}_quad4").remove("${key}_gain").remove("${key}_offset").apply()
        _savedRevision.value++
        DiagLog.i("ICCOA", "Cleared saved FT touch calibration | resolution=$key")
    }

    /** Receive uncorrected incoming touches; preserve whole DOWN..UP gesture. */
    fun consume(context: Context, action: Int, x: Int, y: Int, vehicleProfileId: String = CarProfiles.selectedId(context)): Boolean {
        val c = _state.value
        if (c.step !in 1..4) {
            if (!swallowUntilUp) return false
            if (action == CarTouch.DOWN) {
                swallowUntilUp = false
                return false
            }
            if (action == CarTouch.UP) swallowUntilUp = false
            return true
        }
        if (c.profileId != vehicleProfileId) {
            cancel()
            return false
        }
        if (action != CarTouch.DOWN) {
            if (action == CarTouch.UP) swallowUntilUp = false
            return true
        }
        // Swallow the rest of this gesture (MOVE/UP) so calibration taps do not click underlying UI.
        swallowUntilUp = true
        points.add(TouchPoint(x.toDouble(), y.toDouble()))
        if (points.size < 4) {
            _state.value = c.copy(step = points.size + 1)
            return true
        }
        val model = TouchQuad.fromSamples(points, c.width, c.height)
        if (model == null) {
            DiagLog.w("ICCOA", "Four-point touch calibration geometry was invalid, restarting from point 1 | resolution=${c.width}x${c.height}")
            points.clear()
            _state.value = c.copy(step = 1, retry = true)
        } else {
            val key = "${c.width}x${c.height}"
            save(context, vehicleProfileId, listOf(SavedTouchCalibration(c.width, c.height, model)))
            DiagLog.i("ICCOA", "Saved four-point X/Y touch calibration | resolution=$key")
            points.clear()
            _state.value = c.copy(step = 0, retry = false, completed = true)
        }
        return true
    }

    /** Applies saved 4-point quad (or legacy X-only) touch calibration to ([x], [y]), or returns it unchanged. */
    fun correct(context: Context, x: Int, y: Int, width: Int, height: Int,
                vehicleProfileId: String = CarProfiles.selectedId(context)): Pair<Int, Int> {
        val prefs = store(context, vehicleProfileId)
        val key = "${width}x${height}"
        val saved = prefs.getString("${key}_quad4", null)
        if (saved != null) {
            TouchQuad.deserialize(saved, width, height)?.let { return it.map(x, y, width, height) }
        }
        val gain = prefs.getFloat("${key}_gain", 1f).toDouble()
        val offset = prefs.getFloat("${key}_offset", 0f).toDouble()
        if (!gain.isFinite() || gain !in 0.60..1.80 || !offset.isFinite() ||
            abs(offset) > width * 0.35) return x to y
        return TouchScale(gain, offset).map(x, width) to y
    }
}
