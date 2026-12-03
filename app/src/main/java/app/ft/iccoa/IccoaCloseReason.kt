package app.ft.iccoa

/** The owner decides whether to rediscover, request a fresh PIN, or stop. */
enum class IccoaCloseReason {
    /** Protocol or authentication failure that should not be retried automatically. */
    FAILED,
    /** Transient socket or I/O failure on the transport link. */
    TRANSPORT_FAILURE,
    /** Car rejected quick-auth credentials; fall back to full PIN pairing. */
    NORMAL_REQUIRED
}

/** Maps ICCOA channel and authentication errors into actionable [IccoaCloseReason] outcomes. */
internal object IccoaFailurePolicy {
    /** Classifies post-handshake channel errors as transport-level or fatal. */
    fun channel(error: Throwable): IccoaCloseReason =
        if (error is java.io.IOException) IccoaCloseReason.TRANSPORT_FAILURE else IccoaCloseReason.FAILED

    /**
     * Classifies errors during [stage] of authentication.
     * Quick-auth rejections with result codes 1 or 2 signal that normal PIN pairing is required;
     * socket errors before auth payload exchange stay retryable transport failures.
     */
    fun authentication(stage: String, quick: Boolean, error: Throwable): IccoaCloseReason {
        if (quick && error is IccoaHandshakeException &&
            error.reason == IccoaHandshakeException.Reason.RESPONSE_RESULT &&
            error.result in listOf(1L, 2L)) return IccoaCloseReason.NORMAL_REQUIRED
        // Once a request might have reached the car, require owner action instead of replaying auth.
        return if (stage == "tcp-bind" || stage == "tcp-connect") channel(error)
        else IccoaCloseReason.FAILED
    }
}
