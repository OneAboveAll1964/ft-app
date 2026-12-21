package app.ft.projection

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AvcLevelTest {
    private val exynos = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x00, 0x34, 0x7a, 0x11)
    private val pps = byteArrayOf(0, 0, 1, 0x68, 0x4e, 0x38, 0x01)
    private val slice = byteArrayOf(0, 0, 0, 1, 0x65, 0x11, 0x22)

    @Test fun levelFollowsTheFrameSizeRateAndBitrate() {
        assertEquals(40, AvcLevel.needed(1920, 720, 30, 5_000_000))
        assertEquals(40, AvcLevel.needed(1920, 1080, 30, 3_840_000))
        assertEquals(42, AvcLevel.needed(1920, 1080, 60, 5_000_000))
        assertEquals(31, AvcLevel.needed(1280, 720, 30, 3_840_000))
        assertEquals(30, AvcLevel.needed(640, 480, 30, 2_000_000))
        assertEquals(51, AvcLevel.needed(3840, 2160, 30, 20_000_000))
        assertEquals(41, AvcLevel.needed(1920, 720, 30, 25_000_000))
        assertEquals(32, AvcLevel.needed(1280, 720, 30, 16_000_000))
        assertEquals(41, AvcLevel.needed(1920, 720, 30, 40_000_000))
    }

    @Test fun anOverstatedLevelIsLoweredAndMarkedBaseline() {
        val fixed = AvcLevel.fit(exynos + pps, 40)
        assertArrayEquals(byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x80.toByte(), 40, 0x7a, 0x11) + pps, fixed)
        assertEquals(0x34.toByte(), exynos[7])
    }

    @Test fun otherProfilesKeepTheirConstraintFlags() {
        val high = byteArrayOf(0, 0, 1, 0x67, 0x64, 0x00, 0x33, 0x2c)
        assertArrayEquals(byteArrayOf(0, 0, 1, 0x67, 0x64, 0x00, 40, 0x2c), AvcLevel.fit(high, 40))
    }

    @Test fun aFittingLevelIsLeftAlone() {
        val qti = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0x80.toByte(), 0x28, 0x7a)
        assertSame(qti, AvcLevel.fit(qti, 40))
        assertSame(exynos, AvcLevel.fit(exynos, 52))
    }

    @Test fun onlyParameterSetsBeforeThePictureAreRead() {
        val late = slice + exynos
        assertSame(late, AvcLevel.fit(late, 40))
        val framed = ByteArray(12) + exynos + slice
        val fixed = AvcLevel.fit(framed, 40, offset = 12)
        assertEquals(40.toByte(), fixed[12 + 7])
        assertEquals(0x80.toByte(), fixed[12 + 6])
    }

    @Test fun onlyDesayHeadUnitsAskForIt() {
        assertTrue(AvcLevel.wantedBy("DesaySV", null))
        assertTrue(AvcLevel.wantedBy(null, "desaysv"))
        assertFalse(AvcLevel.wantedBy("autochips", "autochips"))
        assertFalse(AvcLevel.wantedBy(null, null))
    }
}
