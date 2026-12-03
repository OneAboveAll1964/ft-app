package app.ft.carlife

/**
 * State machine controlling CarLife H.264 video stream transmission (`CH_VIDEO`).
 *
 * Buffers the latest encoded GOP while [Mode.HELD] so playback can begin immediately when
 * the head unit starts video, emits heartbeats while [Mode.PAUSED], and gates [Mode.RESUMING]
 * on a fresh keyframe to avoid decoder corruption.
 */
class VideoFeed(
    private val sendFrame: (ByteArray) -> Unit,
    private val sendEmpty: (heartbeat: Boolean) -> Unit,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val framePrefixBytes: Int = 0
) {
    /** Lifecycle states for the CarLife video stream. */
    enum class Mode { OFF, HELD, STARTING, LIVE, PAUSED, RESUMING }

    private class Out(val frame: ByteArray?, val heartbeat: Boolean)

    private val lock = Any()
    /** Current video transmission state. */
    @Volatile var mode = Mode.OFF
        private set
    private var config = ByteArray(0)
    private var configSent = false
    private val held = ArrayList<ByteArray>()
    private var heldBytes = 0L
    private var dropped = 0
    /** Timestamp (ms) of the most recent frame or empty/heartbeat packet emission. */
    @Volatile var lastSentAt = 0L
        private set
    /** Number of frames dropped during the last [Mode.RESUMING] -> [Mode.LIVE] transition. */
    @Volatile var resumedAfter = 0
        private set
    private var resumedAt = 0L
    private var keyAskedAt = 0L

    /** Transitions to [Mode.HELD] and clears any prior codec config and buffered frames. */
    fun open() = synchronized(lock) {
        mode = Mode.HELD
        config = ByteArray(0)
        configSent = false
        dropped = 0
        clearHeld()
    }

    /** Transitions to [Mode.OFF] and releases all cached codec config and buffered frames. */
    fun close() = synchronized(lock) {
        mode = Mode.OFF
        config = ByteArray(0)
        configSent = false
        clearHeld()
    }

    /** Forces codec config (SPS/PPS) to be prepended again on the next emitted keyframe. */
    fun resendConfig() = synchronized(lock) { configSent = false }

    /** Updates the cached H.264 codec config bytes (SPS/PPS), marking them unsent if changed. */
    fun config(bytes: ByteArray) = synchronized(lock) {
        if (!bytes.contentEquals(config)) {
            config = bytes
            configSent = false
        }
    }

    /** Advances from [Mode.HELD] to [Mode.STARTING], or from [Mode.PAUSED] to [Mode.RESUMING]. */
    fun start(): Mode = synchronized(lock) {
        when (mode) {
            Mode.HELD -> {
                mode = Mode.STARTING
                dropped = 0
            }
            Mode.PAUSED -> {
                mode = Mode.RESUMING
                dropped = 0
                resumedAt = clock()
                keyAskedAt = resumedAt
            }
            else -> Unit
        }
        mode
    }

    /** Suspends active video output, transitioning active states to [Mode.PAUSED]. */
    fun pause(): Mode = synchronized(lock) {
        if (mode == Mode.STARTING || mode == Mode.LIVE || mode == Mode.RESUMING) mode = Mode.PAUSED
        mode
    }

    /**
     * Returns true at most once every [FORCE_KEY_MS] while [Mode.RESUMING] so the encoder
     * can be asked for a keyframe if none has arrived naturally.
     */
    fun needsKey(): Boolean = synchronized(lock) {
        val now = clock()
        val due = mode == Mode.RESUMING && now - keyAskedAt >= FORCE_KEY_MS
        if (due) keyAskedAt = now
        due
    }

    /** Feeds an encoded video [frame] (with [key] indicating IDR/keyframe) through the state machine. */
    fun frame(frame: ByteArray, key: Boolean) {
        val out = synchronized(lock) { decide(frame, key) }
        out.forEach(::emit)
    }

    /** Emits a keep-alive empty/heartbeat packet if nothing has been sent for [gapMs]. */
    fun idle(gapMs: Long): Boolean {
        val m = mode
        if (m == Mode.OFF || m == Mode.HELD) return false
        if (clock() - lastSentAt < gapMs) return false
        emit(Out(null, heartbeat = m != Mode.STARTING))
        return true
    }

    /** Computes output packets and state transitions for an incoming frame under [lock]. */
    private fun decide(frame: ByteArray, key: Boolean): List<Out> = when (mode) {
        Mode.OFF -> emptyList()
        Mode.HELD -> {
            hold(frame, key)
            emptyList()
        }
        Mode.STARTING -> {
            hold(frame, key)
            if (held.isEmpty()) {
                listOf(Out(null, heartbeat = false))
            } else {
                // Flush the held GOP (starting with the cached keyframe) and enter LIVE mode.
                val out = ArrayList<Out>(held.size)
                held.forEachIndexed { i, f -> out += Out(payload(f, i == 0), false) }
                clearHeld()
                mode = Mode.LIVE
                out
            }
        }
        Mode.LIVE -> listOf(Out(payload(frame, key), false))
        Mode.PAUSED -> listOf(Out(null, heartbeat = true))
        Mode.RESUMING -> {
            // Wait until enough frames/time pass and a keyframe arrives so the HU decoder starts cleanly.
            if (key && (dropped > RESUME_DROPS || clock() - resumedAt >= RESUME_WAIT_MS)) {
                resumedAfter = dropped
                mode = Mode.LIVE
                listOf(Out(payload(frame, true), false))
            } else {
                dropped++
                if (dropped % 3 == 0) listOf(Out(null, heartbeat = true)) else emptyList()
            }
        }
    }

    /** Prepends codec [config] once on the first emitted keyframe after open/reset/config change. */
    private fun payload(frame: ByteArray, key: Boolean): ByteArray {
        if (!key || configSent || config.isEmpty()) return frame
        configSent = true
        val combined = ByteArray(frame.size + config.size)
        config.copyInto(combined, framePrefixBytes)
        frame.copyInto(combined, framePrefixBytes + config.size, startIndex = framePrefixBytes)
        return combined
    }

    /** Buffers the current GOP starting at the latest keyframe, dropping if memory bounds are exceeded. */
    private fun hold(frame: ByteArray, key: Boolean) {
        if (key) clearHeld()
        if (held.isEmpty() && !key) return
        held += frame
        heldBytes += frame.size - framePrefixBytes
        if (held.size > MAX_HELD || heldBytes > MAX_HELD_BYTES) clearHeld()
    }

    private fun clearHeld() {
        held.clear()
        heldBytes = 0
    }

    private fun emit(o: Out) {
        lastSentAt = clock()
        if (o.frame != null) sendFrame(o.frame) else sendEmpty(o.heartbeat)
    }

    companion object {
        /** Minimum frames skipped in [Mode.RESUMING] before accepting a keyframe (unless [RESUME_WAIT_MS] elapses). */
        const val RESUME_DROPS = 10
        /** Minimum time spent in [Mode.RESUMING] before accepting an early keyframe. */
        const val RESUME_WAIT_MS = 1_000L
        /** Throttle interval between keyframe requests to the encoder during [Mode.RESUMING]. */
        const val FORCE_KEY_MS = 2_500L
        private const val MAX_HELD = 90
        private const val MAX_HELD_BYTES = 6L * 1024 * 1024
    }
}
