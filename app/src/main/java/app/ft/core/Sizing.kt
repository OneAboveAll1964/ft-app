package app.ft.core

import android.content.Context
import android.content.res.Configuration
import android.util.DisplayMetrics
import kotlin.math.roundToInt

/** Computes normalized display densities so UI scales consistently across phone and car screens. */
object Sizing {
    /** Reference short-side logical width (dp) used for the phone UI. */
    const val PHONE_WIDTH_DP = 384
    /** Reference logical height (dp) used for the car virtual display. */
    const val CAR_HEIGHT_DP = 480

    /**
     * Builds a [Configuration] whose `densityDpi` maps the phone's shorter screen edge
     * to [PHONE_WIDTH_DP] with a fixed `fontScale` of `1f`.
     */
    fun phone(base: Context): Configuration {
        val m = base.resources.displayMetrics
        val short = minOf(m.widthPixels, m.heightPixels)
        return Configuration().apply {
            fontScale = 1f
            if (short > 0) densityDpi = (short.toFloat() * DisplayMetrics.DENSITY_DEFAULT / PHONE_WIDTH_DP).roundToInt()
        }
    }

    /** Calculates a virtual display DPI for a car stream of [heightPx], clamped to 120..640 DPI. */
    fun carDpi(heightPx: Int): Int =
        (heightPx.toFloat() * DisplayMetrics.DENSITY_DEFAULT / CAR_HEIGHT_DP).roundToInt().coerceIn(120, 640)
}
