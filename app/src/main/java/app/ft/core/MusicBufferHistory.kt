package app.ft.core

/** One timestamp per recommended size keeps the seven-day history bounded even with frequent reconnects. */
internal object MusicBufferHistory {
    const val WEEK_MS = 7L * 24 * 60 * 60 * 1000
    val aboveMaximum = Prefs.AUDIO_BUFFER_SECONDS.last() + 1

    fun sizeForPeak(peakMs: Long): Int =
        Prefs.AUDIO_BUFFER_SECONDS.firstOrNull { it * 1000L >= peakMs + peakMs / 4 } ?: aboveMaximum

    private fun recent(history: String, now: Long): Map<Int, Long> =
        history.split(',').mapNotNull { entry ->
            val size = entry.substringBefore(':').toIntOrNull()
            val time = entry.substringAfter(':', "").toLongOrNull()
            if (size == null || time == null || (size !in Prefs.AUDIO_BUFFER_SECONDS && size != aboveMaximum) ||
                time !in (now - WEEK_MS + 1)..now) null else size to time
        }.toMap()

    fun record(history: String, peakMs: Long, now: Long): String =
        (recent(history, now) + (sizeForPeak(peakMs) to now)).entries.joinToString(",") { "${it.key}:${it.value}" }

    fun recommendation(history: String, now: Long): Int? = recent(history, now).keys.maxOrNull()
}

/** Tracks the queue that would have been needed through each continuous period of congestion. */
internal class MusicBufferPeak {
    private var lostBytes = 0L
    private var peakBytes = 0L

    @Synchronized
    fun observe(queuedBeforeTrim: Int, dropped: Int, chunkSize: Int) {
        if (queuedBeforeTrim <= chunkSize) lostBytes = 0L
        peakBytes = maxOf(peakBytes, lostBytes + queuedBeforeTrim)
        lostBytes += dropped
    }

    @Synchronized
    fun discontinuity() { lostBytes = 0L }

    @Synchronized
    fun finish(): Long {
        val peak = peakBytes
        peakBytes = 0L
        lostBytes = 0L
        return peak
    }
}
