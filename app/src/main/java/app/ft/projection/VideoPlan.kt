package app.ft.projection

/**
 * Resolved video projection parameters separating virtual display geometry ([contentWidth]x[contentHeight])
 * from encoded H.264 stream geometry ([streamWidth]x[streamHeight]) and rate-control settings.
 */
data class VideoPlan(
    val contentWidth: Int,
    val contentHeight: Int,
    val streamWidth: Int,
    val streamHeight: Int,
    val fps: Int,
    val bitrate: Int,
    val qpFloor: Int = 0,
    val constantBitrate: Boolean = false,
    val preserveAspect: Boolean = false,
    val allowVbrFallback: Boolean = false
)

/**
 * Computes stream resolution, frame rate, bitrate, thermal throttling caps, and SoC-specific
 * MediaCodec parameters for Baidu CarLife/projection head units.
 */
object VideoPlans {
    const val SIZE_BAIDU = 0
    const val SIZE_CAR = 1
    const val SIZE_CUSTOM = 2
    const val START_FPS = 20
    const val DEFAULT_BITRATE = 3_000_000
    const val LOWEST_PACE = 15
    const val UNASKED_FPS = 30
    const val UNASKED_AFTER_MS = 8_000L

    /** Builds a clamped [VideoPlan] from head-unit dimensions, user overrides, and protocol hints. */
    fun plan(
        carWidth: Int,
        carHeight: Int,
        askedFps: Int,
        newVehicle: Boolean,
        sizeMode: Int,
        customWidth: Int,
        customHeight: Int,
        forcedFps: Int,
        floorFps: Int,
        bitrate: Int,
        qpFloor: Int = 0,
        unaskedStart: Int = START_FPS
    ): VideoPlan {
        val cw = even(if (carWidth > 0) carWidth else 1280).coerceIn(320, 4096)
        val ch = even(if (carHeight > 0) carHeight else 720).coerceIn(240, 2160)
        val (sw, sh) = when {
            sizeMode == SIZE_CAR -> cw to ch
            sizeMode == SIZE_CUSTOM && customWidth > 0 && customHeight > 0 ->
                even(customWidth).coerceIn(320, 4096) to even(customHeight).coerceIn(240, 2160)
            else -> baiduSize(cw, ch, newVehicle)
        }
        return VideoPlan(cw, ch, sw, sh, startFps(askedFps, forcedFps, floorFps, unaskedStart),
            (if (bitrate > 0) bitrate else baiduBitrate(sw)).coerceIn(300_000, 40_000_000), qpFloor.coerceIn(0, 51))
    }

    /** Picks standard Baidu CarLife stream dimensions, using ultrawide presets when `aspect >= 2.3`. */
    fun baiduSize(carWidth: Int, carHeight: Int, newVehicle: Boolean): Pair<Int, Int> {
        val wide = newVehicle && carHeight > 0 && carWidth.toFloat() / carHeight >= 2.3f
        return when {
            carWidth < 800 -> 768 to 432
            carWidth < 1024 -> if (wide) 1024 to 384 else 848 to 480
            carWidth < 1280 -> if (wide) 1024 to 384 else 1024 to 576
            carWidth < 1920 -> if (wide) 1280 to 480 else 1280 to 720
            newVehicle -> if (wide) 1920 to 720 else 1920 to 1080
            else -> 1280 to 720
        }
    }

    /** Returns the default target bitrate (bps) scaled to the selected [streamWidth] tier. */
    fun baiduBitrate(streamWidth: Int): Int = when {
        streamWidth <= 768 -> 1_150_000
        streamWidth <= 848 -> 1_280_000
        streamWidth <= 1024 -> 1_920_000
        streamWidth <= 1280 -> 2_560_000
        else -> 3_840_000
    }

    /** Computes the initial FPS honoring [forced] override, head-unit [asked] rate, and [floor]. */
    fun startFps(asked: Int, forced: Int, floor: Int, unaskedStart: Int = START_FPS): Int {
        if (forced > 0) return forced.coerceIn(1, 60)
        // Treat values <= 2 as "unspecified" by the head unit.
        val base = if (asked > 2) asked else unaskedStart
        return maxOf(base, floor).coerceIn(1, 60)
    }

    /**
     * Evaluates a runtime FPS update requested by the head unit, returning the new FPS or `null`
     * if [asked] is out of the negotiable `3..30` range.
     */
    fun rateChange(asked: Int, forced: Int, floor: Int, current: Int): Int? {
        if (asked !in 3..30) return null
        if (forced > 0) return forced.coerceIn(1, 60)
        if (asked < LOWEST_PACE) return maxOf(current, floor).coerceIn(1, 60)
        return maxOf(asked, floor).coerceIn(1, 60)
    }

    /** Maps Android thermal status to an FPS ceiling (`0` means no thermal cap). */
    fun thermalCap(status: Int): Int = when {
        status >= android.os.PowerManager.THERMAL_STATUS_CRITICAL -> 20
        status >= android.os.PowerManager.THERMAL_STATUS_SEVERE -> 24
        else -> 0
    }

    /** Clamps [fps] to [cap] when [cap] is positive. */
    fun withinCap(fps: Int, cap: Int): Int = if (cap > 0) minOf(fps, cap) else fps

    /** Returns an upgraded FPS ([UNASKED_FPS]) when the head unit never asked for a rate, or `null` if unnecessary. */
    fun unaskedRate(forced: Int, floor: Int, current: Int): Int? {
        if (forced > 0) return null
        val f = maxOf(UNASKED_FPS, floor).coerceIn(1, 60)
        return if (f > current) f else null
    }

    /** Identifies newer CarLife protocol vehicles (v4.x or v3.2) that support 1080p/ultrawide streams. */
    fun newVehicle(major: Int, minor: Int): Boolean = major == 4 || (major == 3 && minor == 2)

    /**
     * Returns vendor/SoC-specific [android.media.MediaFormat] integer keys to bound QP and latency
     * across MediaTek, Qualcomm, and Exynos encoders.
     */
    fun encoderKeys(hardware: String, socModel: String, sdk: Int, brand: String, board: String, qpFloor: Int = 0): Map<String, Int> {
        val out = LinkedHashMap<String, Int>()
        val hw = hardware.uppercase()
        val soc = socModel.uppercase()
        when (hw) {
            "MTK" -> {
                if (soc != "MT6985" && soc != "MT6983") {
                    if (sdk >= 31) out["video-qp-p-max"] = 37
                    else if (sdk == 30 && brand.equals("vivo", true)) out["vendor.vivo-mtk-omx.qp-max"] = 37
                }
                if (sdk >= 31) {
                    out["video-qp-p-max"] = 16
                    out["video-qp-i-min"] = 16
                }
                if (sdk == 30 || sdk == 29) out["isWfdVideo"] = 1
            }
            "QCOM" -> when (soc) {
                "SM8850" -> {
                    out["color-standard"] = 2
                    out["priority"] = 2
                    out["video-qp-i-max"] = 32
                    out["video-qp-i-min"] = 22
                    out["video-qp-p-min"] = 22
                    out["vendor.qti-ext-enc-low-latency.enable"] = 1
                }
                "SDM870", "SM8350", "SM8450", "SM8475", "SM8550" -> Unit
                else -> {
                    if (sdk >= 31) out["video-qp-p-max"] = 40
                    else if (sdk == 30) out["vendor.qti-ext-enc-qp-range.qp-p-max"] = 40
                }
            }
            "SAMSUNG" -> {
                if (sdk >= 31) out["video-qp-p-max"] = 36
                else if (sdk == 30) out["vendor.sec-ext-enc-qp-range.P-maxQP"] = 36
            }
        }
        if (board == "s5e9815") {
            out["vendor.sec-ext-enc-qp-range.I-minQP"] = 23
            out["vendor.sec-ext-enc-qp-range.P-minQP"] = 14
        }
        if (hardware.lowercase().startsWith("mt")) {
            out["video-qp-max"] = 35
            out["video-qp-min"] = 16
        }
        if (qpFloor > 0 && sdk >= 31) {
            if ("video-qp-i-min" !in out) out["video-qp-i-min"] = qpFloor
            val pMax = out["video-qp-p-max"]
            if ("video-qp-p-min" !in out && (pMax == null || pMax >= qpFloor)) out["video-qp-p-min"] = qpFloor
        }
        return out
    }

    private fun even(v: Int) = v - (v and 1)
}
