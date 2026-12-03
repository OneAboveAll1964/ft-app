package app.ft.aa

import app.ft.core.Pcm16Diagnostics

/** Serializes the two PCM producers and rejects callbacks from a previous voice request. */
internal class AaMicrophoneInput(
    private val send: (ByteArray) -> Unit,
    private val selectCar: () -> Unit,
    private val log: (String) -> Unit
) {
    private var generation = 0L
    private var wanted = false
    private var carSelected = false
    private var phonePackets = 0L
    private var carPackets = 0L
    private var phoneBytes = 0L
    private var carBytes = 0L
    private val diagnostics = Pcm16Diagnostics({ log("microphone $it") })

    /** True while AA wants mic audio and the car's microphone has not taken over this request. */
    @get:Synchronized val phoneAllowed: Boolean get() = wanted && !carSelected

    /** Starts a new voice capture request (if not already open) and returns its generation token. */
    @Synchronized fun open(): Long {
        if (!wanted) {
            generation++
            wanted = true
            carSelected = false
            phonePackets = 0
            carPackets = 0
            phoneBytes = 0
            carBytes = 0
            diagnostics.reset()
        }
        return generation
    }

    /** Forwards phone-mic PCM only if [token] matches the current open request and car mic is inactive. */
    @Synchronized fun phone(token: Long, pcm: ByteArray) {
        if (!wanted || token != generation || carSelected || !valid(pcm)) return
        phonePackets++
        phoneBytes += pcm.size
        forward(pcm)
    }

    /**
     * Forwards car-mic PCM for the active request. On the first car packet, latches [carSelected]
     * and calls [selectCar] so phone-mic capture is permanently suppressed for this request.
     */
    @Synchronized fun car(pcm: ByteArray) {
        if (!wanted || !valid(pcm)) return
        if (!carSelected) {
            carSelected = true
            log("using the car's microphone for Android Auto; phone PCM disabled")
            selectCar()
        }
        carPackets++
        carBytes += pcm.size
        forward(pcm)
    }

    // 16-bit PCM samples require an even, non-empty byte count.
    private fun valid(pcm: ByteArray) = pcm.isNotEmpty() && pcm.size % 2 == 0

    private fun forward(pcm: ByteArray) {
        diagnostics.record(pcm)
        send(pcm)
    }

    /** Ends the active voice capture request and logs packet/byte/timing diagnostics. */
    @Synchronized fun close() {
        if (!wanted) return
        wanted = false
        val timing = diagnostics.finish()
        log("microphone send attempts: phonePackets=$phonePackets phoneBytes=$phoneBytes carPackets=$carPackets carBytes=$carBytes peak=${diagnostics.peak} $timing")
    }
}
