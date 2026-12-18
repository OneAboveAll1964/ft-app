package app.ft.carlife

import kotlin.math.PI
import kotlin.math.exp

/** Converts 16-bit stereo PCM from [inRate] to [outRate], carrying position and filter state across chunks. */
class PcmRateConverter(private val inRate: Int, private val outRate: Int) {
    private val smooth = outRate.toLong() * 10 < inRate.toLong() * 9
    private val alpha = if (smooth) 1.0 - exp(-2.0 * PI * 0.45 * outRate / inRate) else 1.0
    private val low = DoubleArray(4)
    private var position = 0L
    private var lastLeft = 0
    private var lastRight = 0

    fun convert(pcm: ByteArray): ByteArray {
        if (inRate == outRate) return pcm
        val frames = pcm.size / 4
        if (frames == 0) return EMPTY
        val left = IntArray(frames)
        val right = IntArray(frames)
        for (i in 0 until frames) {
            left[i] = filtered(sample(pcm, i * 4), 0)
            right[i] = filtered(sample(pcm, i * 4 + 2), 2)
        }
        val last = (frames - 1).toLong() * outRate
        val count = if (position > last) 0 else ((last - position) / inRate + 1).toInt()
        val out = ByteArray(count * 4)
        var o = 0
        while (position <= last) {
            val index = Math.floorDiv(position, outRate.toLong()).toInt()
            val frac = (position - index.toLong() * outRate).toInt()
            put(out, o, mix(left, lastLeft, index, frac))
            put(out, o + 2, mix(right, lastRight, index, frac))
            o += 4
            position += inRate
        }
        position -= frames.toLong() * outRate
        lastLeft = left[frames - 1]
        lastRight = right[frames - 1]
        return out
    }

    private fun mix(channel: IntArray, previous: Int, index: Int, frac: Int): Int {
        val a = if (index < 0) previous else channel[index]
        if (frac == 0) return a
        val b = channel[index + 1]
        return ((a.toLong() * (outRate - frac) + b.toLong() * frac) / outRate).toInt()
    }

    private fun filtered(value: Int, state: Int): Int {
        if (!smooth) return value
        low[state] += alpha * (value - low[state])
        low[state + 1] += alpha * (low[state] - low[state + 1])
        return Math.round(low[state + 1]).toInt().coerceIn(-32768, 32767)
    }

    private fun sample(pcm: ByteArray, at: Int): Int =
        ((pcm[at + 1].toInt() shl 8) or (pcm[at].toInt() and 0xFF)).toShort().toInt()

    private fun put(out: ByteArray, at: Int, value: Int) {
        out[at] = value.toByte()
        out[at + 1] = (value shr 8).toByte()
    }

    private companion object {
        val EMPTY = ByteArray(0)
    }
}
