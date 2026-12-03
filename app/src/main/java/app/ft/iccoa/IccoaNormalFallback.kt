package app.ft.iccoa

/** One Quick rejection authorizes one fresh discovery for a manual Normal PIN. */
internal class IccoaNormalFallback {
    private var target: IccoaPeer? = null
    private var startedAtMs = 0L

    /** Whether a single-use Quick-to-Normal fallback discovery is currently armed. */
    val active: Boolean get() = target != null

    /**
     * Arms fallback discovery for [peer] starting at [nowElapsedMs], replacing any prior target.
     * Returns `false` if [peer] lacks a valid address.
     */
    fun begin(peer: IccoaPeer?, nowElapsedMs: Long): Boolean {
        cancel()
        if (peer == null || peer.address.isBlank()) return false
        target = peer
        startedAtMs = nowElapsedMs
        return true
    }

    /**
     * Selects a matching remembered candidate seen strictly after [begin] was called, and
     * consumes the armed fallback state once a match is returned.
     */
    fun select(peers: List<IccoaPeer>, scanComplete: Boolean, nowElapsedMs: Long): IccoaPeer? {
        val previous = target ?: return null
        // Never reuse the advertisement captured before Quick authentication.
        val freshScan = peers.filter { it.lastSeenElapsedMs > startedAtMs }
        val selected = IccoaReceiverCandidate.selectRemembered(freshScan,
            previous.address, previous.name, previous.receiverToken, scanComplete, nowElapsedMs)
        // Consume the single-use authorization as soon as a fresh candidate is chosen.
        if (selected != null) cancel()
        return selected
    }

    /** Clears any pending fallback target and timestamp. */
    fun cancel() {
        target = null
        startedAtMs = 0L
    }
}

/** A user-started Quick-to-Normal retry must not depend on auto-connect. */
internal object IccoaNormalFallbackAdmission {
    /**
     * Returns `true` when ICCOA discovery/connect is permitted to proceed either via
     * auto-connect or an active user-initiated Quick-to-Normal fallback.
     */
    fun allows(autoConnectEnabled: Boolean, pendingNormalFallback: Boolean,
               protocolIsIccoa: Boolean, serviceRunning: Boolean): Boolean =
        protocolIsIccoa && serviceRunning && (autoConnectEnabled || pendingNormalFallback)
}
