package app.ft.aa

/**
 * Tracks and arbitrates Android Auto audio focus state across phone requests and active calls.
 */
internal class AaAudioFocus {
    private var granted = AaProtocol.AUDIO_FOCUS_LOSS
    private var inCall = false
    // Remembers if permanent media focus should be restored once an active call ends.
    private var restoreMedia = false

    /**
     * Handles an AA `AUDIO_FOCUS_REQUEST` [type] and returns the resulting `AUDIO_FOCUS_*` state.
     */
    fun request(type: Int): Int {
        val state = when (type) {
            AaProtocol.AUDIO_REQUEST_GAIN -> AaProtocol.AUDIO_FOCUS_GAIN
            AaProtocol.AUDIO_REQUEST_GAIN_TRANSIENT,
            AaProtocol.AUDIO_REQUEST_GAIN_TRANSIENT_MAY_DUCK -> AaProtocol.AUDIO_FOCUS_GAIN_TRANSIENT
            else -> AaProtocol.AUDIO_FOCUS_LOSS
        }
        if (inCall && state != AaProtocol.AUDIO_FOCUS_LOSS) {
            // Defer media focus requests during an active call and restore them afterward.
            if (state == AaProtocol.AUDIO_FOCUS_GAIN) restoreMedia = true
            return AaProtocol.AUDIO_FOCUS_LOSS_TRANSIENT
        }
        restoreMedia = false
        // Preserve permanent media focus across transient prompts/ducking requests.
        if (granted != AaProtocol.AUDIO_FOCUS_GAIN || state != AaProtocol.AUDIO_FOCUS_GAIN_TRANSIENT) {
            granted = state
        }
        return state
    }

    /**
     * Updates call-active state and returns an `AUDIO_FOCUS_*` notification to send to the phone,
     * or `null` if no focus change notification is needed.
     */
    fun updateCall(active: Boolean): Int? {
        if (inCall == active) return null
        inCall = active
        if (active) {
            if (granted == AaProtocol.AUDIO_FOCUS_LOSS) return null
            restoreMedia = granted == AaProtocol.AUDIO_FOCUS_GAIN
            granted = AaProtocol.AUDIO_FOCUS_LOSS
            return AaProtocol.AUDIO_FOCUS_LOSS_TRANSIENT
        }
        if (!restoreMedia) return null
        restoreMedia = false
        granted = AaProtocol.AUDIO_FOCUS_GAIN
        return granted
    }

    /**
     * Releases permanent media focus if currently granted or pending post-call restoration,
     * returning `AUDIO_FOCUS_LOSS` or `null` if no media focus was held.
     */
    fun revokeMedia(): Int? {
        if (granted != AaProtocol.AUDIO_FOCUS_GAIN && !restoreMedia) return null
        return request(AaProtocol.AUDIO_REQUEST_RELEASE)
    }
}
