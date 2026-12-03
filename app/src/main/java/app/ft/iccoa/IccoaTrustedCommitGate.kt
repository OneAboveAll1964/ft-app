package app.ft.iccoa

/**
 * Persist the OEM car public key only when both cryptographic authentication
 * confirmation has been sent AND an encrypted frame from the physical CONTROL
 * lane has passed session-key authentication. A transmitted AuthConfirm alone is not evidence of car acceptance.
 */
internal class IccoaTrustedCommitGate {
    private var confirmSent = false
    private var controlReady = false
    private var committed = false

    /** Records AuthConfirm transmission; returns true once both preconditions are met. */
    @Synchronized fun onConfirmSent(): Boolean {
        confirmSent = true
        return takeIfReady()
    }

    /** Records an authenticated CONTROL frame; returns true once both preconditions are met. */
    @Synchronized fun onAuthenticatedControl(): Boolean {
        controlReady = true
        return takeIfReady()
    }

    /** Prevents any subsequent signal from committing trust for this attempt. */
    @Synchronized fun cancel() {
        committed = true
    }

    /** Latches and returns true at most once when both conditions have arrived. */
    private fun takeIfReady(): Boolean {
        if (committed || !confirmSent || !controlReady) return false
        committed = true
        return true
    }
}
