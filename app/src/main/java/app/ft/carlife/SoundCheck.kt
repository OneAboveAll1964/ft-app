package app.ft.carlife

/**
 * Detects when phone media playback appears to be blocked or captured as silence
 * (for example, due to audio routing or DRM restrictions) during CarLife audio capture.
 */
object SoundCheck {
    /** Minimum duration of continuous silence required before flagging playback as blocked. */
    const val QUIET_MS = 8_000L

    /**
     * Returns true when external phone media is playing (and neither FT, Android Auto, nor a phone
     * call owns the audio), yet capture has been running silently for at least [QUIET_MS].
     */
    fun blocked(captureRunningMs: Long, msSinceLoud: Long, phonePlaying: Boolean, ftPlaying: Boolean, androidAuto: Boolean, inCall: Boolean): Boolean =
        phonePlaying && !ftPlaying && !androidAuto && !inCall &&
            captureRunningMs >= QUIET_MS && msSinceLoud >= QUIET_MS
}
