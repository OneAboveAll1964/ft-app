package app.ft.core

import org.junit.Assert.*
import org.junit.Test

class MusicBufferHistoryTest {
    @Test fun recommendationIncludesTwentyFivePercentHeadroomAndCapsAtAboveMaximum() {
        assertEquals(3, MusicBufferHistory.sizeForPeak(2_400))
        assertEquals(6, MusicBufferHistory.sizeForPeak(2_401))
        assertEquals(60, MusicBufferHistory.sizeForPeak(48_000))
        assertEquals(MusicBufferHistory.aboveMaximum, MusicBufferHistory.sizeForPeak(48_001))
    }

    @Test fun historyKeepsMaximumOnlyForSevenDays() {
        val now = MusicBufferHistory.WEEK_MS + 1_000
        var history = MusicBufferHistory.record("", 10_000, now)
        history = MusicBufferHistory.record(history, 2_000, now + 1)
        assertEquals(20, MusicBufferHistory.recommendation(history, now + 1))
        assertEquals(3, MusicBufferHistory.recommendation(history, now + MusicBufferHistory.WEEK_MS))
        assertNull(MusicBufferHistory.recommendation(history, now + MusicBufferHistory.WEEK_MS + 1))
    }

    @Test fun lostBytesAccumulateUntilQueueDrainsOrDiscontinuity() {
        val peak = MusicBufferPeak()
        peak.observe(1_000, 200, 100)
        peak.observe(1_100, 300, 100)
        peak.observe(1_000, 0, 100)
        assertEquals(1_500L, peak.finish())
        assertEquals(0L, peak.finish())

        peak.observe(1_000, 800, 100)
        peak.observe(100, 0, 100)
        peak.observe(900, 0, 100)
        assertEquals(1_000L, peak.finish())

        peak.observe(1_000, 800, 100)
        peak.discontinuity()
        peak.observe(900, 0, 100)
        assertEquals(1_000L, peak.finish())
    }
}
