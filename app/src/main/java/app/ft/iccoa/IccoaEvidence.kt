package app.ft.iccoa

/** Observations only: an advertised UUID or name does not establish protocol compatibility. */
object IccoaEvidence {
    // Receiver APK analysis, unconfirmed on Toyota:
    // https://github.com/PiggyBackBayonet/MiAuto/blob/main/docs/APK_ANALYSIS_ZHL-v1.5.3.md
    /** ICCOA GATT/service UUID reported in third-party receiver APK analyses. */
    const val REPORTED_SERVICE = "2abcc850-9935-4f8a-ba84-123456789100"

    /** 16-bit base-expanded BLE service UUID advertised by ICCOA/Carlink receivers. */
    const val ADVERTISED_SERVICE = "0000fcfb-0000-1000-8000-00805f9b34fb"

    // A receiver-stable observation in real XA60 BLE serviceData, with the
    // 00000001 frame changing while the 00000002 frame stays constant over
    // multiple randomized BLE addresses. This is only a discovery hint; it
    // is NEVER an authenticated identity or substitute for pinned OEM ECDSA.
    /** BLE service data UUID carrying the 16-byte receiver token hint. */
    const val RECEIVER_TOKEN_SERVICE_DATA = "00000002-0000-1000-8000-00805f9b34fb"

    /**
     * Formats a 16-byte non-zero receiver token payload as lowercase hex, or returns `""`
     * when the payload is absent, malformed, or all zeroes.
     */
    fun receiverToken(data: ByteArray?): String {
        if (data == null || data.size != 16 || data.all { it == 0.toByte() }) return ""
        val digits = "0123456789abcdef"
        return buildString(data.size * 2) {
            for (b in data) {
                val value = b.toInt() and 255
                append(digits[value ushr 4])
                append(digits[value and 15])
            }
        }
    }

    /**
     * Returns `true` if the advertised BLE [services] or device [name] match known ICCOA/Carlink
     * discovery heuristics.
     */
    fun hint(name: String?, services: Collection<String>): Boolean =
        services.any { it.equals(REPORTED_SERVICE, ignoreCase = true) || it.equals(ADVERTISED_SERVICE, ignoreCase = true) } ||
            name?.let { it.contains("iccoa", ignoreCase = true) || it.contains("carlink", ignoreCase = true) } == true
}

/** Keep a bounded set of distinct advertisement payloads, including changes from the same device. */
internal class AdvertisementSamples(private val perDevice: Int = 8, private val maxDevices: Int = 128) {
    private val samples = LinkedHashMap<String, MutableSet<String>>()

    /**
     * Records [payload] for [address] if neither the tracked device cap nor the per-device
     * sample cap has been reached. Returns `true` when [payload] is newly recorded.
     */
    fun record(address: String, payload: String): Boolean {
        val seen = samples[address] ?: run {
            // Stop tracking new addresses once the global diagnostic cap is full.
            if (samples.size >= maxDevices) return false
            linkedSetOf<String>().also { samples[address] = it }
        }
        if (seen.size >= perDevice) return false
        return seen.add(payload)
    }
}
