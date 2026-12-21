package app.ft.projection

internal object AvcLevel {
    private class Limit(val level: Int, val macroblocksPerSecond: Long, val frameMacroblocks: Int, val kbps: Int)

    private val limits = listOf(
        Limit(10, 1_485, 99, 64), Limit(11, 3_000, 396, 192), Limit(12, 6_000, 396, 384), Limit(13, 11_880, 396, 768),
        Limit(20, 11_880, 396, 2_000), Limit(21, 19_800, 792, 4_000), Limit(22, 20_250, 1_620, 4_000), Limit(30, 40_500, 1_620, 10_000),
        Limit(31, 108_000, 3_600, 14_000), Limit(32, 216_000, 5_120, 20_000), Limit(40, 245_760, 8_192, 20_000), Limit(41, 245_760, 8_192, 50_000),
        Limit(42, 522_240, 8_704, 50_000), Limit(50, 589_824, 22_080, 135_000), Limit(51, 983_040, 36_864, 240_000), Limit(52, 2_073_600, 36_864, 240_000)
    )

    private const val HIGHEST_KEPT = 41
    private const val BASELINE = 66
    private const val SPS = 7

    fun needed(width: Int, height: Int, fps: Int, bitrate: Int): Int {
        val frame = ((width + 15) / 16) * ((height + 15) / 16)
        val rate = frame.toLong() * fps.coerceAtLeast(1)
        return limits.firstOrNull {
            it.frameMacroblocks >= frame && it.macroblocksPerSecond >= rate && it.kbps.toLong() * 1000 >= bitrate
        }?.level ?: limits.last().level
    }

    fun wantedBy(manufacturer: String?, brand: String?): Boolean =
        listOf(manufacturer, brand).any { it.equals("DesaySV", ignoreCase = true) }

    fun fit(data: ByteArray, level: Int, offset: Int = 0): ByteArray {
        var out = data
        var i = offset
        while (i + 3 < data.size) {
            if (data[i].toInt() != 0 || data[i + 1].toInt() != 0) {
                i++
                continue
            }
            val start = when {
                data[i + 2].toInt() == 1 -> i + 3
                data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 -> i + 4
                else -> {
                    i++
                    continue
                }
            }
            if (start >= data.size) break
            val type = data[start].toInt() and 31
            if (type in 1..5) break
            if (type == SPS && start + 3 < data.size) {
                val profile = data[start + 1].toInt() and 255
                val old = data[start + 3].toInt() and 255
                if (old > HIGHEST_KEPT && level in 10 until old) {
                    if (out === data) out = data.copyOf()
                    if (profile == BASELINE) out[start + 2] = (data[start + 2].toInt() or 0x80).toByte()
                    out[start + 3] = level.toByte()
                }
            }
            i = start
        }
        return out
    }
}
