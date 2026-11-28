package app.ft.iccoa

import android.content.Context
import app.ft.core.Prefs

/** Pairing and touch calibration belong to vehicles; the phone's ICCOA client identity stays global. */
object IccoaVehicleStores {
    /**
     * Resolves the SharedPreferences store name for [base] scoped to [vehicleProfileId].
     * Legacy profiles keep the unprefixed [base] name; UUID profiles append `-$vehicleProfileId`.
     */
    internal fun name(base: String, vehicleProfileId: String): String {
        require(vehicleProfileId == Prefs.LEGACY_ID || runCatching {
            java.util.UUID.fromString(vehicleProfileId).toString() == vehicleProfileId
        }.getOrDefault(false))
        return if (vehicleProfileId == Prefs.LEGACY_ID) base else "$base-$vehicleProfileId"
    }

    /** Clears all vehicle-scoped pairing, reconnect, and touch calibration preferences for [vehicleProfileId]. */
    fun clear(context: Context, vehicleProfileId: String) {
        listOf("iccoa-remembered-car", "iccoa-trusted-quick-v1", "iccoa-trusted-reconnect-v1", "ft-iccoa-touch")
            .forEach { base -> context.getSharedPreferences(name(base, vehicleProfileId), Context.MODE_PRIVATE)
                .edit().clear().apply() }
    }
}
