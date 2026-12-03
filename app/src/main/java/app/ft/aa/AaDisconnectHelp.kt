package app.ft.aa

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Controls when the UI should offer post-disconnect troubleshooting help.
 *
 * Shows the prompt at most once per active session, and only after an established stream drops
 * unexpectedly due to a socket read/write error rather than a graceful remote `BYEBYE`.
 */
internal class AaDisconnectHelp {
    private val _pending = MutableStateFlow(false)
    /** `true` while the disconnect-help banner/dialog should be displayed to the user. */
    val pending: StateFlow<Boolean> = _pending
    private var active = false
    private var offered = false

    /** Marks a new AA session active and resets one-shot prompt suppression. */
    @Synchronized fun start() {
        active = true
        offered = false
        _pending.value = false
    }

    /** Deactivates disconnect-help tracking and clears any pending prompt. */
    @Synchronized fun stop() {
        active = false
        _pending.value = false
    }

    /**
     * Evaluates a session close event and surfaces help if an enabled, already-streaming session
     * ended abruptly on a socket I/O error.
     */
    @Synchronized fun closed(hasStreamed: Boolean, reason: String, enabled: Boolean, remoteBye: Boolean = false) {
        if (!active || offered || !enabled || !hasStreamed || remoteBye) return
        if (!reason.startsWith("read ") && !reason.startsWith("write ")) return
        offered = true
        _pending.value = true
    }

    /** Dismisses the prompt without allowing it to re-trigger during the same [start] lifecycle. */
    @Synchronized fun dismiss() {
        _pending.value = false
    }
}
