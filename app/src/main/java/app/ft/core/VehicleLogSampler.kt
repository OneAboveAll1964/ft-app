package app.ft.core

/**
 * Rate limiter for diagnostic vehicle telemetry only.
 * Never throttles the live Baidu/ICCOA sensor feed or FT's widgets.
 *
 * @param normalIntervalMs Routine logging cadence during steady-state telemetry.
 * @param eventIntervalMs Elevated logging cadence while inside an event burst window.
 * @param eventWindowMs Duration of the elevated 1 Hz logging window after a state transition.
 * @param streamGapMs Gap between frames that triggers a `STREAM_RESUMED` transition event.
 */
internal class VehicleLogSampler(
    private val normalIntervalMs: Long = 10_000L,
    private val eventIntervalMs: Long = 1_000L,
    private val eventWindowMs: Long = 20_000L,
    private val streamGapMs: Long = 3_000L
) {
    /**
     * Result of evaluating a telemetry frame for diagnostic logging.
     *
     * @property reason Transition tag (e.g. `FIX_REACQUIRED`, `SOURCE_SWITCH`) or `PERIODIC`.
     * @property fast `true` when sampling at [eventIntervalMs], `false` at [normalIntervalMs].
     */
    data class Decision(val reason: String, val fast: Boolean)

    private var previousSource: String? = null
    private var previousHasFix: Boolean? = null
    private var previousFrameMs: Long? = null
    private var lastOutputMs: Long? = null
    private var fastUntilMs = Long.MIN_VALUE
    private var pendingEvent: String? = null

    /**
     * Evaluates whether a sample from [source] at [nowMs] with fix status [hasFix] should be logged.
     *
     * Returns a [Decision] when a diagnostic log line should be emitted, or `null` when throttled
     * or when [nowMs] is negative.
     */
    fun accept(source: String, nowMs: Long, hasFix: Boolean): Decision? {
        if (nowMs < 0L) return null
        val reason = when {
            previousFrameMs != null && nowMs < previousFrameMs!! -> "CLOCK_RESET"
            previousSource != null && previousSource != source -> "SOURCE_SWITCH"
            previousFrameMs != null && nowMs - previousFrameMs!! > streamGapMs -> "STREAM_RESUMED"
            previousHasFix == true && !hasFix -> "FIX_LOST"
            previousHasFix == false && hasFix -> "FIX_REACQUIRED"
            else -> null
        }
        previousSource = source
        previousHasFix = hasFix
        previousFrameMs = nowMs
        if (reason != null) {
            fastUntilMs = nowMs + eventWindowMs
            pendingEvent = reason
        }

        val fast = nowMs <= fastUntilMs
        val interval = if (fast) eventIntervalMs else normalIntervalMs
        val output = lastOutputMs
        // Hard rate cap, including rapid back-to-back GPS events. Keep pending event
        // reason until the next permitted report sample. Also emit immediately if clock moved backward.
        if (output == null || nowMs < output || nowMs - output >= interval) {
            lastOutputMs = nowMs
            val event = pendingEvent ?: "PERIODIC"
            pendingEvent = null
            return Decision(event, fast)
        }
        return null
    }

    /** Clears all sampling history so the next frame starts a fresh baseline. */
    fun reset() {
        previousSource = null
        previousHasFix = null
        previousFrameMs = null
        lastOutputMs = null
        fastUntilMs = Long.MIN_VALUE
        pendingEvent = null
    }
}
