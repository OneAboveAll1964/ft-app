package app.ft.core

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Offline solar sunrise/sunset calculator used to infer local day/night state.
 *
 * Uses a compact low-precision solar position approximation (mean anomaly, equation of centre,
 * ecliptic longitude, and solar declination) so night-mode decisions work without network access.
 */
object SunTimes {
    /**
     * Sunrise and sunset times for a single local calendar day.
     *
     * @property sunrise Minutes since local midnight (`0..1439`), or `0` on polar days/nights.
     * @property sunset Minutes since local midnight (`0..1439`), `0` for polar night, or `1440` for polar day.
     * @property polar `true` when the sun stays continuously above or below the horizon.
     */
    data class Day(val sunrise: Int, val sunset: Int, val polar: Boolean = false)

    /** Default sunrise (07:00) in minutes since midnight when coordinates are unavailable. */
    const val FALLBACK_SUNRISE = 7 * 60

    /** Default sunset (19:00) in minutes since midnight when coordinates are unavailable. */
    const val FALLBACK_SUNSET = 19 * 60

    private const val D2R = Math.PI / 180.0
    private const val R2D = 180.0 / Math.PI

    /**
     * Returns `true` if [millis] falls during night at [position] in [zone].
     *
     * Falls back to [FALLBACK_SUNRISE]..[FALLBACK_SUNSET] when [position] is null or invalid.
     */
    fun nightAt(
        position: Pair<Double, Double>?,
        millis: Long = System.currentTimeMillis(),
        zone: TimeZone = TimeZone.getDefault()
    ): Boolean {
        val local = Calendar.getInstance(zone).apply { timeInMillis = millis }
        val minute = local.get(Calendar.HOUR_OF_DAY) * 60 + local.get(Calendar.MINUTE)
        val day = position?.let { (latitude, longitude) -> of(latitude, longitude, millis, zone) }
        return night(minute, day)
    }

    /**
     * Computes sunrise and sunset for [latitude], [longitude], and timestamp [millis] in [zone].
     *
     * Returns `null` if coordinates are outside valid WGS-84 bounds.
     */
    fun of(latitude: Double, longitude: Double, millis: Long, zone: TimeZone): Day? {
        if (latitude < -90.0 || latitude > 90.0 || longitude < -180.0 || longitude > 180.0) return null
        // Convert Unix epoch millis to Julian Day (2440587.5 = 1970-01-01T00:00:00Z).
        val julian = millis / 86_400_000.0 + 2440587.5
        // Days since J2000.0 (2451545.0), rounded to the local solar cycle; subtract west/add east longitude.
        val since = floor(julian - 2451545.0 + 0.0008 + 0.5)
        val mean = since - longitude / 360.0
        val anomaly = (357.5291 + 0.98560028 * mean) % 360.0
        val anomalyRad = anomaly * D2R
        // Equation of centre and ecliptic longitude of the sun.
        val centre = 1.9148 * sin(anomalyRad) + 0.0200 * sin(2 * anomalyRad) + 0.0003 * sin(3 * anomalyRad)
        val ecliptic = (anomaly + centre + 180.0 + 102.9372) % 360.0
        val eclipticRad = ecliptic * D2R
        val transit = 2451545.0 + mean + 0.0053 * sin(anomalyRad) - 0.0069 * sin(2 * eclipticRad)
        // Earth's axial tilt is ~23.44 deg.
        val sinDeclination = sin(eclipticRad) * sin(23.44 * D2R)
        val declination = asin(sinDeclination)
        val latRad = latitude * D2R
        // Solar depression of -0.833 deg accounts for atmospheric refraction and the sun's apparent radius.
        val hourCos = (sin(-0.833 * D2R) - sin(latRad) * sinDeclination) / (cos(latRad) * cos(declination))
        // Cosine outside [-1, 1] indicates polar night (> 1) or polar day (< -1).
        if (hourCos > 1.0) return Day(0, 0, polar = true)
        if (hourCos < -1.0) return Day(0, 24 * 60, polar = true)
        val hour = acos(hourCos) * R2D
        return Day(minutesOf(transit - hour / 360.0, zone), minutesOf(transit + hour / 360.0, zone))
    }

    /** Evaluates whether [minuteOfDay] (`0..1439`) is considered nighttime for [day]. */
    fun night(minuteOfDay: Int, day: Day?): Boolean {
        if (day == null) return minuteOfDay < FALLBACK_SUNRISE || minuteOfDay >= FALLBACK_SUNSET
        if (day.polar) return day.sunrise == day.sunset
        if (day.sunrise == day.sunset) return false
        return minuteOfDay < day.sunrise || minuteOfDay >= day.sunset
    }

    /** Converts a fractional Julian Day back into minutes since midnight in [zone]. */
    private fun minutesOf(julian: Double, zone: TimeZone): Int {
        val millis = ((julian - 2440587.5) * 86_400_000.0).toLong()
        val calendar = Calendar.getInstance(zone).apply { timeInMillis = millis }
        return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
    }
}
