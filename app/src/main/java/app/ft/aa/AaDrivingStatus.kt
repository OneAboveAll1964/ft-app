package app.ft.aa

import app.ft.core.CarProtocol
import app.ft.core.VehicleLocation

/**
 * Computes Android Auto driving-status restriction flags from live vehicle speed.
 *
 * Keeps the last speed-derived state when telemetry is temporarily missing or stale so brief
 * sensor gaps do not flicker restrictions off mid-drive.
 */
internal class AaDrivingStatus {
    // Last status inferred from a fresh speed reading; preserved across stale/absent updates.
    private var statusFromSpeed = UNRESTRICTED

    /**
     * Updates the cached speed state from [vehicle] if a fresh sample for [protocol] is present,
     * and returns the AA driving-status bitmask (or [UNRESTRICTED] if [restrictionsEnabled] is false).
     */
    fun update(protocol: CarProtocol, vehicle: VehicleLocation?, nowMs: Long, restrictionsEnabled: Boolean): Int {
        statusFromSpeed = fromSpeed(protocol, vehicle, nowMs) ?: statusFromSpeed
        return if (restrictionsEnabled) statusFromSpeed else UNRESTRICTED
    }

    private fun fromSpeed(protocol: CarProtocol, vehicle: VehicleLocation?, nowMs: Long): Int? {
        val source = when (protocol) {
            CarProtocol.CARLIFE -> "BAIDU"
            CarProtocol.ICCOA -> "ICCOA"
        }
        if (vehicle?.source != source) return null
        val speed = vehicle.drivingSpeed?.takeIf { it.fresh(nowMs) } ?: return null
        return if (speed.raw > 0L) MOVING else UNRESTRICTED
    }

    private companion object {
        const val UNRESTRICTED = 0
        // AA DrivingStatus bitmask flags applied when the vehicle is in motion.
        const val NO_VIDEO = 1
        const val NO_KEYBOARD = 2
        const val NO_CONFIG = 8
        const val LIMIT_MESSAGE_LENGTH = 16
        const val MOVING = NO_VIDEO or NO_KEYBOARD or NO_CONFIG or LIMIT_MESSAGE_LENGTH
    }
}
