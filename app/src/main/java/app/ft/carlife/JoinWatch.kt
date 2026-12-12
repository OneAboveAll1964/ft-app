package app.ft.carlife

/**
 * Pure timing and retry policy for Wi-Fi Direct group join attempts in [CarFinder].
 */
object JoinWatch {
    const val STALL_MS = 5_000L
    const val DEFAULT_TIMEOUT_SECONDS = 5
    const val MIN_TIMEOUT_SECONDS = 1
    const val MAX_TIMEOUT_SECONDS = 600
    val TIMEOUT_SECONDS = listOf(5, 15, 30, 60)
    const val DEFAULT_POLL_SECONDS = 3
    val POLL_RANGE = 1..60
    val POLL_SECONDS = listOf(1, 3, 5, 10)
    fun pollSeconds(value: Int): Int = value.takeIf { it in POLL_RANGE } ?: DEFAULT_POLL_SECONDS

    const val GIVE_UP_MS = 15_000L
    const val GROUP_DETAILS_MS = 5_000L
    const val RENEW_EVERY = 3
    const val DISCOVER_EVERY_MS = 5_000L

    /** Decision returned by [next] for an in-progress join attempt. */
    enum class Next { WAIT, RETRY }

    /** Clamps a user-configured timeout to `[MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS]`, defaulting to [DEFAULT_TIMEOUT_SECONDS]. */
    fun timeoutSeconds(value: Int): Int = value.takeIf { it in MIN_TIMEOUT_SECONDS..MAX_TIMEOUT_SECONDS } ?: DEFAULT_TIMEOUT_SECONDS

    /**
     * Decides whether to keep waiting or retry joining based on elapsed time [waitedMs],
     * whether the peer or local P2P interface is already up, and the configured [timeoutMs].
     */
    fun next(waitedMs: Long, carConnected: Boolean, groupInterfaceUp: Boolean, timeoutMs: Long = STALL_MS): Next = when {
        waitedMs < timeoutMs -> Next.WAIT
        waitedMs >= maxOf(GIVE_UP_MS, timeoutMs) -> Next.RETRY
        carConnected || groupInterfaceUp -> Next.WAIT
        else -> Next.RETRY
    }

    /** Returns `true` every [RENEW_EVERY] consecutive failures so the P2P `WifiP2pManager.Channel` is recreated. */
    fun renewChannel(failures: Int): Boolean = failures > 0 && failures % RENEW_EVERY == 0

    /** Returns the backoff delay before the next join attempt, lengthening after [RENEW_EVERY] failures. */
    fun retryDelayMs(failures: Int): Long = when {
        failures < RENEW_EVERY -> 2_500L
        else -> STALL_MS
    }

}
