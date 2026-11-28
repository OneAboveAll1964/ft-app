package app.ft.aa

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** All events, including timer callbacks, run inside the session's dispatch gate. */
internal class AaVideoRecovery(
    private val scope: CoroutineScope,
    private val dispatch: (() -> Unit) -> Unit,
    private val now: () -> Long,
    private val drawnFrames: () -> Long,
    private val onResult: (String) -> Unit,
    private val sendFocus: (AaVideoFocus, Int) -> Boolean
) {
    private var timer: Job? = null
    private var attempts = 0
    private var lastActivity = 0L
    private var firstFrameAt: Long? = null
    // Sample the fresh-picture request (attempt 0), then each return to PROJECTED.
    private var drawnAtStart: Long? = null
    private var received = 0L
    var temporaryNative = false
        private set

    fun decoderFailed() {
        firstFrameAt = null
        if (timer != null || attempts != 0) return
        startObservation()
        lastActivity = now()
        schedule(QUIET_MS, ::checkSilence)
    }

    fun frameReceived() {
        if ((timer == null && attempts == 0) || temporaryNative) return
        received++
        val time = now()
        val since = firstFrameAt?.takeIf { time - lastActivity < QUIET_MS } ?: time
        firstFrameAt = since
        lastActivity = time
        // A buffered frame can arrive after the phone encoder has already died.
        if (time - since >= QUIET_MS) reset("input_resumed")
    }

    fun streamStopped() {
        // The phone may stop its stream in response to our temporary NATIVE indication.
        if (attempts == 0) reset("stream_stopped")
    }

    private fun startObservation() {
        drawnAtStart = drawnFrames()
        received = 0
    }

    private fun report(outcome: String) {
        val start = drawnAtStart ?: return
        drawnAtStart = null
        val drawn = drawnFrames() - start
        val result = when {
            outcome != "input_resumed" -> outcome
            drawn > 0 -> "frames_rendered"
            else -> "input_only"
        }
        onResult("codec-stall result=$result attempt=$attempts received=$received drawn=$drawn")
    }

    fun reset(outcome: String) {
        report(outcome)
        timer?.cancel()
        timer = null
        temporaryNative = false
        attempts = 0
        firstFrameAt = null
    }

    private fun checkSilence() {
        val remaining = QUIET_MS - (now() - lastActivity)
        if (remaining > 0) {
            schedule(remaining, ::checkSilence)
            return
        }
        if (attempts == MAX_ATTEMPTS) {
            // Keep the budget spent until sustained frames or a session/focus reset.
            report("attempts_exhausted")
            return
        }
        attempts++
        if (!sendFocus(AaVideoFocus.NATIVE, attempts)) {
            reset("focus_send_failed")
            return
        }
        temporaryNative = true
        firstFrameAt = null
        schedule(NATIVE_MS) {
            temporaryNative = false
            if (!sendFocus(AaVideoFocus.PROJECTED, attempts)) {
                reset("focus_send_failed")
            } else {
                startObservation()
                lastActivity = now()
                schedule(QUIET_MS, ::checkSilence)
            }
        }
    }

    private fun schedule(wait: Long, action: () -> Unit) {
        timer = scope.launch {
            delay(wait)
            dispatch {
                if (isActive) {
                    timer = null
                    action()
                }
            }
        }
    }

    private companion object {
        const val QUIET_MS = 2_000L
        const val NATIVE_MS = 400L
        const val MAX_ATTEMPTS = 2
    }
}
