package app.ft.carlife

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

class PcmRateConverterTest {
    private fun stereo(frames: Int, from: Int = 0, hz: Double = 1000.0, rate: Int = 48000): ByteArray {
        val out = ByteArray(frames * 4)
        for (i in 0 until frames) {
            val v = (sin(2 * PI * hz * (from + i) / rate) * 12000).roundToInt()
            for (c in 0..1) {
                out[i * 4 + c * 2] = v.toByte()
                out[i * 4 + c * 2 + 1] = (v shr 8).toByte()
            }
        }
        return out
    }

    private fun samples(pcm: ByteArray) = IntArray(pcm.size / 4) {
        ((pcm[it * 4 + 1].toInt() shl 8) or (pcm[it * 4].toInt() and 0xFF)).toShort().toInt()
    }

    @Test fun sameRatePassesAudioThrough() {
        val pcm = stereo(480)
        assertSame(pcm, PcmRateConverter(48000, 48000).convert(pcm))
    }

    @Test fun everyRateKeepsTimeAcrossOddChunks() {
        for (rate in listOf(44100, 32000, 24000, 22050, 16000)) {
            val converter = PcmRateConverter(48000, rate)
            var inFrames = 0
            var outFrames = 0
            for (chunk in listOf(441, 960, 7, 1, 1024, 333, 4800, 2)) {
                outFrames += converter.convert(stereo(chunk, inFrames)).size / 4
                inFrames += chunk
            }
            val expected = (inFrames - 1).toLong() * rate / 48000 + 1
            assertTrue("rate $rate gave $outFrames for $expected", abs(outFrames - expected) <= 1)
        }
    }

    @Test fun chunkedOutputMatchesOneLongChunk() {
        val whole = PcmRateConverter(48000, 44100).convert(stereo(9600))
        val split = PcmRateConverter(48000, 44100)
        val parts = ArrayList<Byte>()
        var at = 0
        for (chunk in listOf(1000, 37, 4000, 1, 4562)) {
            parts += split.convert(stereo(chunk, at)).toList()
            at += chunk
        }
        assertArrayEquals(whole, parts.toByteArray())
    }

    @Test fun toneKeepsItsPitch() {
        val out = samples(PcmRateConverter(48000, 44100).convert(stereo(48000)))
        var crossings = 0
        for (i in 1 until out.size) if ((out[i - 1] < 0) != (out[i] < 0)) crossings++
        assertTrue("crossings=$crossings", crossings in 1995..2005)
    }

    @Test fun loudAudioDoesNotWrapAround() {
        val pcm = ByteArray(4000) { if (it % 2 == 1) 0x7F else 0xFF.toByte() }
        for (rate in listOf(44100, 16000)) {
            assertTrue(samples(PcmRateConverter(48000, rate).convert(pcm)).all { it > 0 })
        }
    }

    @Test fun emptyChunkGivesNothing() {
        assertEquals(0, PcmRateConverter(48000, 44100).convert(ByteArray(0)).size)
    }
}
