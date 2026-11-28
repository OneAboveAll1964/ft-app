package app.ft.core

/**
 * User-selected voice assistant target for steering-wheel / head-unit voice button presses.
 *
 * @property stored Integer persisted in preferences.
 */
enum class VoiceAssistant(val stored: Int) {
    /** Route to Android Auto when visible, otherwise the phone's default voice assistant. */
    DEFAULT(0),
    /** Always launch Yandex Alice on the phone. */
    ALICE(1);

    companion object {
        /** Maps a persisted integer back to [VoiceAssistant], defaulting unknown values to [DEFAULT]. */
        fun fromStored(value: Int) = entries.firstOrNull { it.stored == value } ?: DEFAULT
    }
}

/**
 * Debounces and dispatches vehicle voice-button triggers.
 *
 * One press can arrive as both a hard key and a CarLife VR request.
 */
internal class VoiceButton(
    private val selected: () -> VoiceAssistant,
    private val aaVisible: () -> Boolean,
    private val sendAa: () -> Unit,
    private val openPhone: (VoiceAssistant) -> Unit,
    private val now: () -> Long
) {
    private var lastPress: Long? = null

    /**
     * Handles a voice button event, ignoring duplicates within 500 ms.
     *
     * Routes to [sendAa] only when [VoiceAssistant.DEFAULT] is chosen and Android Auto is visible;
     * otherwise delegates to [openPhone].
     */
    @Synchronized fun press() {
        val time = now()
        // Non-negative range check avoids suppressing presses if the clock steps backward.
        if (lastPress?.let { time - it in 0 until 500 } == true) return
        lastPress = time
        val assistant = selected()
        if (assistant == VoiceAssistant.DEFAULT && aaVisible()) sendAa()
        else openPhone(assistant)
    }
}
