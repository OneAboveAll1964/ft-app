package app.ft.iccoa

import app.ft.core.ProtoWriter

/** Main-thread state. An unavailable control lane retains only the latest desired state. */
internal class IccoaAudioPlayerState {
    private var playing: Boolean? = null
    private var queuedPlaying: Boolean? = null

    /** `true` when [playing] has been set and differs from the last state sent to the car. */
    val pending: Boolean get() = playing != null && playing != queuedPlaying

    /** Records that audio playback should be active. */
    fun play() { playing = true }

    /** Records that audio playback should pause, ignoring pauses before any playback started. */
    fun pause() { if (playing != null) playing = false }

    /** Clears both desired and queued playback states (e.g. on disconnect). */
    fun reset() { playing = null; queuedPlaying = null }

    /** Returns the state accepted by the sender, not a receiver acknowledgement. */
    fun flush(send: (ByteArray) -> Boolean): Int? {
        if (!pending) return null
        val desired = playing!!
        // ICCOA audio control states: 0 = initial start, 2 = pause, 3 = resume after prior state.
        val state = if (!desired) 2 else if (queuedPlaying == null) 0 else 3
        // Protobuf fields: 1=stream/codec type (16), 2=player state, 3=sample rate, 4=channels, 5=sample bytes, 6=MIME.
        val body = ProtoWriter().int32(1, 16).int32(2, state).int32(3, 48000)
            .int32(4, 2).int32(5, 2).string(6, "audio/mp4a-latm").toByteArray()
        if (!send(body)) return null
        queuedPlaying = desired
        return state
    }
}
