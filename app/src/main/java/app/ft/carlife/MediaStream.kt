package app.ft.carlife

import app.ft.core.ProtoWriter

/**
 * Manages the CarLife media PCM audio stream (`CH_MEDIA`), lazily opening the channel on
 * the first non-empty audio chunk and closing it after a period of silence or on reset.
 */
class MediaStream(
    private val send: (serviceId: Int, payload: ByteArray) -> Unit,
    private val status: (module: Int, state: Int) -> Unit,
    private val clock: () -> Long = { System.nanoTime() / 1_000_000 },
    private val rate: () -> Int = { SOURCE_RATE }
) {
    /** Enables the legacy init-stop-init sequence needed by older head units to accept audio. */
    @Volatile var oldVehicle = true
    /** Whether the media stream is currently open on the head unit. */
    @Volatile var open = false
        private set
    @Volatile private var resetWanted = false
    @Volatile private var trackChanged = false
    private var stalled = false
    private var lastDataAt = 0L
    private var resetAt = Long.MIN_VALUE / 2
    /** Number of times this stream has been opened (diagnostic/test counter). */
    var opened = 0
        private set
    /** Sample rate announced to the head unit when the stream last opened. */
    @Volatile var rateHz = SOURCE_RATE
        private set
    private var converter = PcmRateConverter(SOURCE_RATE, SOURCE_RATE)

    /** Sends a PCM audio chunk, opening the media stream first (or applying a pending reset) if needed. */
    fun data(pcm: ByteArray) {
        if (pcm.isEmpty()) return
        if (resetWanted) applyReset()
        if (trackChanged) {
            trackChanged = false
            // A stalled socket can subsequently drain seconds of old PCM into the
            // receiver. Only bounce that stream at a track boundary, on the writer.
            if (open && stalled) {
                send(CarLifeProtocol.MEDIA_STOP, EMPTY)
                converter = PcmRateConverter(SOURCE_RATE, rateHz)
                send(CarLifeProtocol.MEDIA_INIT, init(rateHz))
            }
            stalled = false
        }
        if (!open) {
            rateHz = rate()
            converter = PcmRateConverter(SOURCE_RATE, rateHz)
            val init = init(rateHz)
            send(CarLifeProtocol.MEDIA_INIT, init)
            if (oldVehicle) {
                // Older head units sometimes ignore the first MEDIA_INIT unless bounced with STOP + INIT.
                send(CarLifeProtocol.MEDIA_STOP, EMPTY)
                send(CarLifeProtocol.MEDIA_INIT, init)
            }
            status(CarLifeProtocol.MODULE_MUSIC, 1)
            open = true
            opened++
        }
        lastDataAt = clock()
        val out = converter.convert(pcm)
        if (out.isNotEmpty()) {
            send(CarLifeProtocol.MEDIA_DATA, out)
            if (clock() - lastDataAt >= QUIET_MS) stalled = true
        }
    }

    fun trackChanged() { trackChanged = true }

    /** Closes the stream if a reset was requested or if no audio arrived for [QUIET_MS]. Returns true if closed. */
    fun idle(): Boolean {
        if (resetWanted) return applyReset()
        if (!open || clock() - lastDataAt < QUIET_MS) return false
        close()
        return true
    }

    /**
     * Marks the stream for reset when the head unit re-launches CarLife, debounced by
     * [RESET_GUARD_MS] so rapid repeated launch notifications don't thrash the stream.
     */
    fun launchedAgain() {
        val now = clock()
        val due = now - resetAt > RESET_GUARD_MS
        resetAt = now
        if (due) resetWanted = true
    }

    /** Clears local stream state after link disconnect without sending wire messages. */
    fun forget() {
        open = false
        stalled = false
        trackChanged = false
        resetWanted = false
        lastDataAt = 0L
        resetAt = Long.MIN_VALUE / 2
    }

    /** Executes a deferred reset by closing the active stream so the next chunk re-initializes it. */
    private fun applyReset(): Boolean {
        resetWanted = false
        if (!open) return false
        close()
        return true
    }

    /** Sends `MEDIA_PAUSE` and notifies the head unit that `MODULE_MUSIC` is inactive. */
    private fun close() {
        stalled = false
        send(CarLifeProtocol.MEDIA_PAUSE, EMPTY)
        status(CarLifeProtocol.MODULE_MUSIC, 0)
        open = false
    }

    companion object {
        /** Silence duration after which an idle media stream is paused. */
        const val QUIET_MS = 750L
        /** Minimum interval between consecutive [launchedAgain] resets. */
        const val RESET_GUARD_MS = 5000L
        /** Rate of the PCM handed to [data]: the audio bus mixes at 48 kHz stereo. */
        const val SOURCE_RATE = 48000
        /** Protobuf-encoded PCM stream format: [rate] Hz, 2 channels, 16-bit samples. */
        fun init(rate: Int): ByteArray = ProtoWriter().int32(1, rate).int32(2, 2).int32(3, 16).toByteArray()
        val INIT: ByteArray = init(SOURCE_RATE)
        private val EMPTY = ByteArray(0)
    }
}
