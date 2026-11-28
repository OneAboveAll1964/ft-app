package app.ft.aa

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Video projection focus modes defined by the Android Auto protocol. */
enum class AaVideoFocus(val mode: Int) {
    PROJECTED(AaProtocol.VIDEO_FOCUS_PROJECTED),
    NATIVE(AaProtocol.VIDEO_FOCUS_NATIVE);

    companion object {
        /** Maps a raw protocol [mode] integer to [AaVideoFocus], or null if unrecognized. */
        fun fromMode(mode: Int): AaVideoFocus? = entries.firstOrNull { it.mode == mode }
    }
}

/** User intent outlives a transport session; StateFlow needs no owner/session lock ordering. */
class AaVideoFocusOwner {
    private val mutable = MutableStateFlow(AaVideoFocus.PROJECTED)
    val state: StateFlow<AaVideoFocus> = mutable

    /** Records the latest desired [focus] state across session restarts. */
    fun select(focus: AaVideoFocus) { mutable.value = focus }
}

/** All calls run inside AaSessionLifecycle.dispatch, including local UI requests. */
internal class AaVideoFocusControl(
    private val available: () -> Boolean,
    private val indicate: (AaVideoFocus, Boolean) -> Boolean,
    private val owner: AaVideoFocusOwner = AaVideoFocusOwner()
) {
    val state: StateFlow<AaVideoFocus> = owner.state

    /**
     * Sends a video focus indication to the AA phone when transport is [available],
     * persisting [focus] in [owner] only if the indication succeeded.
     */
    fun request(focus: AaVideoFocus, unrequested: Boolean): Boolean {
        if (!sendIndication(focus, unrequested)) return false
        owner.select(focus)
        return true
    }

    /** Handles a focus change requested by the Android Auto phone via protocol [mode]. */
    fun phoneRequest(mode: Int): Boolean {
        val focus = AaVideoFocus.fromMode(mode) ?: return false
        return request(focus, false)
    }

    /** Acknowledges setup or stream start using the focus currently indicated to the phone. */
    fun acknowledge(focus: AaVideoFocus = state.value): Boolean = sendIndication(focus, false)

    /** Sends a protocol indication without changing the desired projection mode. */
    fun sendIndication(focus: AaVideoFocus, unrequested: Boolean): Boolean =
        available() && indicate(focus, unrequested)

    // This is a redraw request, not a command to leave FT and reopen Android Auto.
    /** Asks the phone for a fresh keyframe when currently projecting, using `unrequested = true`. */
    fun freshPicture(): Boolean = state.value == AaVideoFocus.PROJECTED &&
        sendIndication(AaVideoFocus.PROJECTED, true)
}
