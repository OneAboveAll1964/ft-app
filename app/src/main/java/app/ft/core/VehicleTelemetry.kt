package app.ft.core

import app.ft.FTApp

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Timestamped raw vehicle speed sample from either CarLife or ICCOA GearInfo.
 *
 * @property raw Protocol-specific raw speed integer.
 * @property receivedAtMs Wall-clock time (`System.currentTimeMillis`) when received.
 */
data class VehicleSpeedSample(val raw: Long, val receivedAtMs: Long) {
    /** Returns `true` if the sample is within the 3-second freshness window at [nowMs]. */
    fun fresh(nowMs: Long) = nowMs - receivedAtMs in 0L..3_000L
}

/** Shared, protocol-neutral vehicle sensors for FT widgets and later AA location forwarding.
 * No coordinate datum, speed multiplier or heading unit is guessed.
 */
data class VehicleLocation(
    val source: String,
    val receivedAtMs: Long,
    val positionAtMs: Long = receivedAtMs,
    val latitude: Double? = null,
    val longitude: Double? = null,
    val rawLatitude: Long? = null,
    val rawLongitude: Long? = null,
    val speedRaw: Long? = null,
    // OEM GearInfo and OEM GPS speed are different raw units; never conflate them.
    val gearSpeedRaw: Long? = null,
    val gearRaw: Long? = null,
    val gearAtMs: Long = 0L,
    val headingRaw: Long? = null,
    val speedKmh: Float? = null,
    val headingDegrees: Float? = null,
    val satellitesUsed: Long? = null,
    val satellitesVisible: Long? = null,
    val deviceTimestampRaw: Long? = null,
    val coordinatesUnit: String = "UNKNOWN",
    val speedUnit: String = "UNKNOWN",
    val headingUnit: String = "UNKNOWN",
    val drivingSpeed: VehicleSpeedSample? = null
) {
    /** Returns `true` if any telemetry on this snapshot was received within the last 3 seconds. */
    fun fresh(nowMs: Long = System.currentTimeMillis()) =
        nowMs >= receivedAtMs && nowMs - receivedAtMs <= 3_000L

    /** Returns `true` if GPS coordinates on this snapshot are non-zero-timestamped and <= 3 seconds old. */
    fun positionFresh(nowMs: Long = System.currentTimeMillis()) =
        positionAtMs > 0L && nowMs >= positionAtMs && nowMs - positionAtMs <= 3_000L

    /** Finite, in-range latitude (`-90..90`) suitable for UI display. */
    val displayLatitude: Double? get() = latitude?.takeIf { it.isFinite() && it in -90.0..90.0 }

    /** Finite, in-range longitude (`-180..180`) suitable for UI display. */
    val displayLongitude: Double? get() = longitude?.takeIf { it.isFinite() && it in -180.0..180.0 }
}

/**
 * Both Baidu CarLife and ICCOA publish here. All consumers observe one stable state.
 *
 * All mutating methods are `@Synchronized` so concurrent protocol reader threads cannot
 * interleave partial updates or race against [logSampler].
 */
object VehicleTelemetry {
    private val _current = MutableStateFlow<VehicleLocation?>(null)

    /** Latest combined telemetry snapshot for the active car protocol, or `null` when disconnected. */
    val current: StateFlow<VehicleLocation?> = _current
    private val logSampler = VehicleLogSampler()

    /**
     * 10s routine samples, temporary 1Hz bursts after source/fix changes or a telemetry gap.
     * Does not throttle real-time position delivery.
     */
    private fun note(sample: VehicleLocation) {
        val now = sample.receivedAtMs
        val hasFix = sample.positionFresh(now) &&
            ((sample.displayLatitude != null && sample.displayLongitude != null) ||
             (sample.rawLatitude != null && sample.rawLongitude != null))
        val decision = logSampler.accept(sample.source, now, hasFix) ?: return
        runCatching {
            DiagLog.i("VehicleGPS", VehicleCoordinateLog.format(
                sample, decision, FTApp.instance.prefs.vehicleCoordinateLogging
            ))
        }
    }

    /**
     * Publishes a full [VehicleLocation] GPS update from `"ICCOA"` or `"BAIDU"`.
     *
     * Preserves fresh gear/speed fields from the previous snapshot of the same source so
     * interleaved GPS and speed/gear messages do not overwrite each other.
     */
    @Synchronized fun publish(location: VehicleLocation) {
        require(location.source == "ICCOA" || location.source == "BAIDU")
        val previous = _current.value?.takeIf {
            it.source == location.source && it.fresh(location.receivedAtMs)
        }
        // Keep separate speed and gear samples with their original timestamps when GPS arrives.
        val preserved = if (previous != null) location.copy(
            gearSpeedRaw = previous.gearSpeedRaw,
            gearRaw = previous.gearRaw,
            gearAtMs = previous.gearAtMs,
            drivingSpeed = previous.drivingSpeed
        ) else location
        _current.value = preserved
        note(preserved)
    }

    /**
     * Updates Baidu CarLife speed telemetry while preserving a fresh Baidu GPS fix if present.
     * Ignores out-of-range speed values outside `0..100_000`.
     */
    @Synchronized fun updateBaiduSpeed(rawSpeed: Long, deviceTimestamp: Long? = null) {
        if (rawSpeed < 0L || rawSpeed > 100_000L) return
        val now = System.currentTimeMillis()
        val old = _current.value?.takeIf { it.source == "BAIDU" && it.fresh(now) }
        _current.value = (old ?: VehicleLocation("BAIDU", now, positionAtMs = 0L)).copy(
            receivedAtMs = now, speedRaw = rawSpeed,
            drivingSpeed = VehicleSpeedSample(rawSpeed, now),
            deviceTimestampRaw = deviceTimestamp ?: old?.deviceTimestampRaw
        )
        _current.value?.let(::note)
    }

    /**
     * Updates ICCOA GearInfo speed and optional gear state (`0..4`).
     * Ignores out-of-range speed or gear values.
     */
    @Synchronized fun updateIccoaSpeed(rawSpeed: Long, gearRaw: Long? = null) {
        if (rawSpeed < 0L || rawSpeed > 100_000L || (gearRaw != null && gearRaw !in 0L..4L)) return
        val now = System.currentTimeMillis()
        // Keep the last GPS fix even after a long GearInfo gap. Its positionAtMs
        // remains unchanged: stale data is display-only and never eligible for AA.
        val old = _current.value?.takeIf { it.source == "ICCOA" }
        _current.value = (old ?: VehicleLocation("ICCOA", now, positionAtMs = 0L)).copy(
            receivedAtMs = now,
            gearSpeedRaw = rawSpeed,
            drivingSpeed = VehicleSpeedSample(rawSpeed, now),
            gearRaw = gearRaw ?: old?.gearRaw,
            gearAtMs = if (gearRaw != null) now else old?.gearAtMs ?: 0L,
            // Keep unknown GPS raw speed distinct from the received GearInfo integer.
            speedRaw = old?.speedRaw
        )
        _current.value?.let(::note)
    }

    /** Clears telemetry and resets log sampling only if [source] is the currently active provider. */
    @Synchronized fun clear(source: String) {
        if (_current.value?.source == source) {
            _current.value = null
            runCatching { DiagLog.i("VehicleGPS", "Vehicle telemetry source disconnected; clearing state and resetting sampler | reason=SOURCE_DISCONNECTED protocol=$source") }
            logSampler.reset()
        }
    }
}
