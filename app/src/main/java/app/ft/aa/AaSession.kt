package app.ft.aa

import android.content.Context
import android.content.SharedPreferences
import android.media.AudioManager
import app.ft.core.Bytes
import app.ft.core.CarAudioBus
import app.ft.core.CarInfo
import app.ft.core.CarProtocol
import app.ft.core.DiagLog
import app.ft.core.Prefs
import app.ft.core.ProtoReader
import app.ft.core.SunTimes
import app.ft.core.VehicleTelemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.InputStream
import java.io.OutputStream
import java.net.ProtocolException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

// Off-main executor used when UI/main callers invoke send() so socket writes never block Main.
private val OFF_MAIN = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "ft-aa-main-sends").apply { isDaemon = true } }

/**
 * Manages a single Android Auto (AA) protocol session over [input]/[output] streams, acting as
 * the head-unit peer for the phone's Android Auto projection service.
 *
 * Handles version negotiation, TLS handshake via [AaCrypto], service discovery, channel open/close,
 * H.264 video decoding ([AaVideoDecoder]), PCM audio sinks, microphone capture, touch/key input,
 * and car sensors (driving status, night mode, ICCOA GPS).
 */
class AaSession(
    context: Context,
    private val input: InputStream,
    private val output: OutputStream,
    private val prefs: Prefs,
    private val scope: CoroutineScope,
    private val decoder: AaVideoDecoder,
    private val focusOwner: AaVideoFocusOwner = AaVideoFocusOwner(),
    private val onClosed: (String) -> Unit
) {
    /** Protocol progression for an [AaSession] from initial TCP connect through active video streaming. */
    enum class Phase { CONNECTED, VERSIONED, HANDSHAKING, AUTHENTICATED, DISCOVERED, STREAMING }

    private val tag = "AA"
    private val diagnosticId = nextDiagnosticId.incrementAndGet()
    private val diagnosticSince = android.os.SystemClock.elapsedRealtime()
    private val traffic = ConcurrentHashMap<Int, AtomicLong>()
    private val appContext = context.applicationContext
    private val audioManager = context.getSystemService(AudioManager::class.java)
    private val audioFocus = AaAudioFocus()
    private var audioFocusJob: Job? = null
    private val lastPacket = ConcurrentHashMap<Int, Long>()
    private var focusWatch: Job? = null
    private var startupWatch: Job? = null
    private val crypto = AaCrypto(context)
    private val assembler = AaFraming.Assembler { crypto.decrypt(it) }
    // Serializes frame encryption + socket writes so TLS sequence/state stays ordered.
    private val outLock = Any()
    private var job: Job? = null
    private var nightModeJob: Job? = null
    private var drivingStatusJob: Job? = null
    private val drivingStatus = AaDrivingStatus()
    private var sentDrivingStatus: Int? = null
    private var carGpsJob: Job? = null
    @Volatile private var carGpsSubscribed = false
    private val lifecycle = AaSessionLifecycle(
        interrupt = {
            runCatching { input.close() }
            runCatching { output.close() }
            job?.cancel()
        },
        cleanup = { reason ->
            startupWatch?.cancel()
            focusWatch?.cancel()
            videoStallWatch?.cancel()
            decoder.onCodecError = null
            assembler.clear()
            projectionLog("CLOSED reason=$reason")
            stopSensors()
            audioFocusJob?.cancel()
            microphoneInput.close()
            runCatching { mic.stop() }
            if (micWanted) {
                micWanted = false
                runCatching { AaHeadUnitService.onCarMicWanted?.invoke(false) }
            }
            runCatching { CarAudioBus.end(AaProtocol.CH_SPEECH_AUDIO) }
            runCatching { CarAudioBus.end(AaProtocol.CH_SYSTEM_AUDIO) }
            runCatching { synchronized(navigation) { AaHeadUnitService.onNavigation?.invoke(navigation.reset()) } }
            synchronized(music) { AaHeadUnitService.publishMusic(music.reset()) }
            try { decoder.reset() } finally { onClosed(reason) }
        }
    )
    private var videoSession = 0
    private val audioSessions = HashMap<Int, Int>()
    private val audioMeasured = HashSet<Int>()
    private var mediaFrames = 0L
    private var videoStallWatch: Job? = null
    private var videoStallRecoveries = 0
    private var videoStallResumeFrom = -1L
    private var userRequestedNative = false
    private val _phase = MutableStateFlow(Phase.CONNECTED)
    /** Current AA protocol handshake/streaming phase. */
    val phase: StateFlow<Phase> = _phase
    /** Display geometry/layout negotiated during service discovery. */
    @Volatile var displayConfig: AaDisplayConfig? = null
        private set
    /** True once at least one `AV_START_INDICATION` has been received on the video channel. */
    @Volatile var hasStreamed = false
        private set
    /** True if the phone explicitly ended the session with `BYEBYE_REQUEST`. */
    @Volatile var remoteBye = false
        private set
    private val _deviceName = MutableStateFlow("")
    /** Device name reported by the phone in `SERVICE_DISCOVERY_REQUEST`. */
    val deviceName: StateFlow<String> = _deviceName
    private val openChannels = ConcurrentHashMap.newKeySet<Int>()
    private val focusControl = AaVideoFocusControl(
        available = { lifecycle.running && _phase.value >= Phase.DISCOVERED && AaProtocol.CH_VIDEO in openChannels },
        indicate = { focus, unrequested ->
            sendEnc(AaProtocol.CH_VIDEO, AaProtocol.VIDEO_FOCUS_INDICATION,
                AaMessages.videoFocusIndication(focus.mode, unrequested))
            projectionLog("TX VIDEO_FOCUS_INDICATION mode=${focus.mode}(${focus.name.lowercase()}) unrequested=$unrequested")
            lifecycle.running
        },
        owner = focusOwner
    )
    /** Current video projection focus (projected onto the car vs native). */
    val videoFocus: StateFlow<AaVideoFocus> = focusControl.state
    private val navigation = AaNavigation()
    private val music = AaMusic()
    private val mic = AaMicrophone { }
    private val microphoneInput = AaMicrophoneInput(::sendMicrophone, { mic.stopAsync() }, { DiagLog.i(tag, it) })
    private var microphoneGeneration = 0L
    @Volatile private var micWanted = false
    @Volatile private var carMicAt = 0L

    /**
     * Begins the session I/O loop: starts a 15-second startup watchdog, sends `VERSION_REQUEST`,
     * and reads/dispatches AA frames until closed or an error occurs.
     */
    fun start() {
        if (!lifecycle.start()) return
        startupWatch = scope.launch(Dispatchers.IO) {
            delay(15_000)
            if (_phase.value < Phase.DISCOVERED) close("Android Auto startup timed out")
        }
        job = scope.launch(Dispatchers.IO) {
            var reason = "reader stopped"
            try {
                sendPlain(AaProtocol.CH_CONTROL, AaProtocol.VERSION_REQUEST, AaMessages.versionRequest(), false)
                DiagLog.i(tag, "Sent Android Auto protocol version request; waiting for phone response | version=${AaProtocol.PROTOCOL_MAJOR}.${AaProtocol.PROTOCOL_MINOR}")
                while (isActive && lifecycle.running) {
                    val frame = AaFraming.readFrame(input)
                    lifecycle.dispatch {
                        // Enforce plaintext-before-TLS and ciphertext-after-TLS invariants before reassembly.
                        if (_phase.value < Phase.AUTHENTICATED) {
                            if (frame.encrypted || frame.channel != AaProtocol.CH_CONTROL) {
                                throw ProtocolException("unexpected AA frame before TLS")
                            }
                        } else if (!frame.encrypted) {
                            throw ProtocolException("unencrypted AA frame after TLS")
                        }
                        assembler.feed(frame)?.let { dispatch(it) }
                    }
                }
            } catch (t: Throwable) {
                reason = "read ${t.javaClass.simpleName}: ${t.message}"
                if (lifecycle.running) DiagLog.w(tag, "Android Auto socket reader stopped; closing session | reason=$reason")
            } finally {
                close(reason)
            }
        }
    }

    /** Closes the session with [reason], interrupting I/O and invoking cleanup once. */
    fun close(reason: String) {
        lifecycle.close(reason)
    }

    private fun sendPlain(channel: Int, id: Int, body: ByteArray, control: Boolean) = send(channel, id, body, false, control)
    private fun sendEnc(channel: Int, id: Int, body: ByteArray, control: Boolean = false) = send(channel, id, body, true, control)

    private fun send(channel: Int, id: Int, body: ByteArray, encrypted: Boolean, control: Boolean) {
        if (!lifecycle.running) return
        // Socket writes must never run on Main (e.g. from touch/UI callbacks); bounce to OFF_MAIN.
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            OFF_MAIN.execute { send(channel, id, body, encrypted, control) }
            return
        }
        val payload = ByteArray(2 + body.size)
        Bytes.putU16(id, payload, 0)
        System.arraycopy(body, 0, payload, 2, body.size)
        val failure = synchronized(outLock) {
            if (!lifecycle.running) return
            try {
                val frames = AaFraming.encode(channel, payload, encrypted, control) { if (encrypted) crypto.encrypt(it) else it }
                frames.forEach { output.write(it) }
                output.flush()
                null
            } catch (t: Throwable) {
                t
            }
        }
        if (failure != null) {
            if (lifecycle.running) DiagLog.e(tag, "Failed writing Android Auto frame; closing session | channel=${AaProtocol.channelName(channel)} msgId=0x${Integer.toHexString(id)}", failure)
            close("write ${failure.javaClass.simpleName}: ${failure.message}")
        }
    }

    /** Routes a reassembled AA message after validating it against the current phase and open channels. */
    private fun dispatch(m: AaFraming.Message) {
        val id = m.id
        if (!acceptsMessage(_phase.value, m, openChannels)) {
            throw ProtocolException("unexpected AA message 0x${id.toString(16)} on channel ${m.channel} in ${_phase.value}")
        }
        val body = m.body
        if (!m.control && (m.channel == AaProtocol.CH_NAVIGATION ||
                ((m.channel == AaProtocol.CH_VIDEO || m.channel == AaProtocol.CH_MEDIA_AUDIO ||
                    m.channel == AaProtocol.CH_SPEECH_AUDIO || m.channel == AaProtocol.CH_SYSTEM_AUDIO) &&
                    (id == AaProtocol.AV_MEDIA_INDICATION || id == AaProtocol.AV_MEDIA_WITH_TIMESTAMP)))) {
            traffic.computeIfAbsent(m.channel) { AtomicLong() }.incrementAndGet()
            lastPacket[m.channel] = android.os.SystemClock.elapsedRealtime()
        }
        if (m.channel == AaProtocol.CH_CONTROL || m.control) {
            handleControl(m.channel, id, body)
            return
        }
        when (m.channel) {
            AaProtocol.CH_VIDEO -> handleVideo(id, body)
            AaProtocol.CH_INPUT -> handleInput(id, body)
            AaProtocol.CH_SENSOR -> handleSensor(id, body)
            AaProtocol.CH_MEDIA_AUDIO, AaProtocol.CH_SPEECH_AUDIO, AaProtocol.CH_SYSTEM_AUDIO -> handleAudioSink(m.channel, id, body)
            AaProtocol.CH_AV_INPUT -> handleAvInput(id, body)
            AaProtocol.CH_MEDIA_STATUS -> synchronized(music) {
                if (lifecycle.running) music.accept(id, body)?.let { AaHeadUnitService.publishMusic(it) }
            }
            AaProtocol.CH_NAVIGATION -> synchronized(navigation) {
                if (lifecycle.running) navigation.accept(id, body)?.let {
                    AaHeadUnitService.onNavigation?.invoke(it)
                }
            }
            else -> DiagLog.d(tag, "Ignored message on unhandled Android Auto channel | channel=${AaProtocol.channelName(m.channel)} msgId=0x${Integer.toHexString(id)} bytes=${body.size}")
        }
    }

    private fun handleControl(channel: Int, id: Int, body: ByteArray) {
        if (id != AaProtocol.PING_REQUEST && id != AaProtocol.SSL_HANDSHAKE) DiagLog.rx(tag, "${AaProtocol.channelName(channel)} ${AaProtocol.controlName(id)}", body)
        when (id) {
            AaProtocol.VERSION_RESPONSE -> {
                val v = AaMessages.parseVersionResponse(body)
                val statusLabel = if (v.status == AaProtocol.STATUS_OK) "ok" else "incompatible"
                DiagLog.i(tag, "Received phone protocol version; starting TLS handshake | version=${v.major}.${v.minor} status=${v.status}($statusLabel)")
                _phase.value = Phase.VERSIONED
                val hello = crypto.handshakeStep(null)
                if (hello.isNotEmpty()) sendPlain(AaProtocol.CH_CONTROL, AaProtocol.SSL_HANDSHAKE, hello, false)
                _phase.value = Phase.HANDSHAKING
            }
            AaProtocol.SSL_HANDSHAKE -> {
                val out = crypto.handshakeStep(body)
                if (out.isNotEmpty()) sendPlain(AaProtocol.CH_CONTROL, AaProtocol.SSL_HANDSHAKE, out, false)
                if (crypto.handshakeDone) {
                    sendPlain(AaProtocol.CH_CONTROL, AaProtocol.AUTH_COMPLETE, AaMessages.authComplete(), false)
                    _phase.value = Phase.AUTHENTICATED
                    DiagLog.i(tag, "TLS handshake completed and authentication acknowledged; waiting for service discovery")
                }
            }
            AaProtocol.SERVICE_DISCOVERY_REQUEST -> {
                _deviceName.value = AaMessages.deviceName(body)
                DiagLog.i(tag, "Received Android Auto service discovery request from phone | device='${_deviceName.value}'")
                val display = AaDisplayConfig(prefs.aaWidth, prefs.aaHeight, prefs.aaDensity, prefs.aaControlsLeft)
                displayConfig = display
                DiagLog.i(tag, "Advertising head-unit display capabilities in service discovery response | size=${display.width}x${display.height} fps=${prefs.aaFps} requestedDensity=${display.density} effectiveDpi=${display.effectiveDpi} controlsLeft=${display.controlsLeft}")
                sendEnc(
                    AaProtocol.CH_CONTROL, AaProtocol.SERVICE_DISCOVERY_RESPONSE,
                    AaMessages.serviceDiscoveryResponse(display.width, display.height, prefs.aaFps, display.density,
                        true, prefs.carName, display.controlsLeft, prefs.carProtocol == CarProtocol.ICCOA)
                )
                _phase.value = Phase.DISCOVERED
                startupWatch?.cancel()
                if (prefs.carProtocol == CarProtocol.ICCOA) {
                    DiagLog.i(tag, "Advertised ICCOA car GPS sensor to Android Auto; waiting for phone to subscribe")
                    scope.launch(Dispatchers.IO) {
                        delay(12_000L)
                        if (lifecycle.running && !carGpsSubscribed)
                            DiagLog.w(tag, "Android Auto did not subscribe to car GPS within 12s; phone will use its own GNSS | waitedMs=12000")
                    }
                }
            }
            AaProtocol.CHANNEL_OPEN_REQUEST -> {
                val sid = AaMessages.channelOpenServiceId(body)
                if (sid != -1 && sid != channel) throw ProtocolException("AA service id does not match the opening channel")
                openChannels += channel
                DiagLog.i(tag, "Opened Android Auto logical channel | channel=${AaProtocol.channelName(channel)} serviceId=$sid")
                sendEnc(channel, AaProtocol.CHANNEL_OPEN_RESPONSE, AaMessages.channelOpenResponse(), true)
                if (channel == AaProtocol.CH_NAVIGATION) {
                    sendEnc(channel, AaProtocol.NAV_START, ByteArray(0))
                    DiagLog.i(tag, "Requested instrument-cluster turn-by-turn navigation updates | channel=${AaProtocol.channelName(channel)}")
                }
            }
            AaProtocol.PING_REQUEST -> sendEnc(AaProtocol.CH_CONTROL, AaProtocol.PING_RESPONSE, AaMessages.pingResponse(AaMessages.pingTimestamp(body)))
            AaProtocol.PING_RESPONSE -> Unit
            AaProtocol.AUDIO_FOCUS_REQUEST -> {
                val req = AaMessages.audioFocusRequestType(body)
                projectionLog("RX AUDIO_FOCUS_REQUEST req=$req(${audioRequestName(req)})")
                updatePhoneCallFocus()
                sendAudioFocus(audioFocus.request(req), unrequested = false)
                watchPhoneCallFocus()
            }
            AaProtocol.NAV_FOCUS_REQUEST -> sendEnc(AaProtocol.CH_CONTROL, AaProtocol.NAV_FOCUS_NOTIFICATION, AaMessages.navFocusNotification(AaProtocol.NAV_FOCUS_PROJECTED))
            AaProtocol.BYEBYE_REQUEST -> {
                remoteBye = true
                val reason = AaMessages.byeByeReason(body)
                projectionLog("RX BYEBYE_REQUEST reason=$reason")
                DiagLog.i(tag, "Phone requested Android Auto disconnect (bye-bye); closing session | reason=$reason")
                sendEnc(AaProtocol.CH_CONTROL, AaProtocol.BYEBYE_RESPONSE, AaMessages.byeByeResponse())
                close("bye-bye")
            }
            AaProtocol.CHANNEL_CLOSE_NOTIFICATION -> {
                openChannels -= channel
                projectionLog("RX CHANNEL_CLOSE ${AaProtocol.channelName(channel)}")
                if (channel == AaProtocol.CH_VIDEO && _phase.value == Phase.STREAMING) stopVideo()
                if (audioSessions.containsKey(channel)) stopAudioSink(channel)
                if (channel == AaProtocol.CH_SENSOR) stopSensors()
                if (channel == AaProtocol.CH_NAVIGATION) synchronized(navigation) {
                    AaHeadUnitService.onNavigation?.invoke(navigation.reset())
                }
                if (channel == AaProtocol.CH_MEDIA_STATUS) synchronized(music) {
                    AaHeadUnitService.publishMusic(music.reset())
                }
                DiagLog.i(tag, "Closed Android Auto logical channel | channel=${AaProtocol.channelName(channel)}")
            }
            AaProtocol.VOICE_SESSION_NOTIFICATION -> Unit
            else -> DiagLog.w(tag, "Received unhandled Android Auto control message | channel=${AaProtocol.channelName(channel)} msg=${AaProtocol.controlName(id)} msgId=0x${Integer.toHexString(id)}")
        }
    }

    companion object {
        private val nextDiagnosticId = AtomicLong()
        private const val VIDEO_STALL_CHECK_MS = 2_000L
        private const val VIDEO_FOCUS_BOUNCE_MS = 400L
        private const val MAX_VIDEO_STALL_RECOVERIES = 2

        /**
         * Validates that [message] is permitted in [phase] and on [openChannels] (enforcing
         * handshake ordering, encryption requirement, and channel-open state).
         */
        internal fun acceptsMessage(phase: Phase, message: AaFraming.Message, openChannels: Set<Int>): Boolean {
            val channel = message.channel
            val id = message.id
            if (id < 0) return false
            if (phase < Phase.AUTHENTICATED) {
                if (message.encrypted || channel != AaProtocol.CH_CONTROL) return false
                return (phase == Phase.CONNECTED && id == AaProtocol.VERSION_RESPONSE) ||
                    (phase == Phase.HANDSHAKING && id == AaProtocol.SSL_HANDSHAKE)
            }
            if (!message.encrypted) return false
            if (channel == AaProtocol.CH_CONTROL) {
                return when (id) {
                    AaProtocol.VERSION_REQUEST, AaProtocol.VERSION_RESPONSE, AaProtocol.SSL_HANDSHAKE,
                    AaProtocol.AUTH_COMPLETE, AaProtocol.CHANNEL_OPEN_REQUEST, AaProtocol.CHANNEL_CLOSE_NOTIFICATION -> false
                    AaProtocol.SERVICE_DISCOVERY_REQUEST -> phase == Phase.AUTHENTICATED
                    else -> true
                }
            }
            if (phase < Phase.DISCOVERED) return false
            if (message.control && id == AaProtocol.CHANNEL_OPEN_REQUEST) {
                return channel in AaProtocol.CH_INPUT..AaProtocol.CH_NAVIGATION && channel != AaProtocol.CH_BLUETOOTH
            }
            if (channel !in openChannels) return false
            return !message.control || id == AaProtocol.CHANNEL_CLOSE_NOTIFICATION ||
                id == AaProtocol.VOICE_SESSION_NOTIFICATION
        }
    }

    /** Asks Android Auto for an unrequested video-focus refresh (keyframe) after surface recovery. */
    fun askForAFreshPicture() {
        lifecycle.dispatch {
            projectionLog("fresh picture accepted=${focusControl.freshPicture()}")
        }
    }

    /** Queue socket work off the UI thread. False means there is no reusable video channel. */
    fun requestVideoFocus(projected: Boolean, source: String): Boolean {
        if (!lifecycle.running || _phase.value < Phase.DISCOVERED || AaProtocol.CH_VIDEO !in openChannels) return false
        scope.launch(Dispatchers.IO) {
            lifecycle.dispatch {
                userRequestedNative = !projected
                val focus = if (projected) AaVideoFocus.PROJECTED else AaVideoFocus.NATIVE
                val accepted = focusControl.request(focus, true)
                observeProjection("local source=$source target=$focus accepted=$accepted")
            }
        }
        return true
    }

    private fun projectionLog(event: String) {
        val now = android.os.SystemClock.elapsedRealtime()
        val packets = listOf(AaProtocol.CH_VIDEO, AaProtocol.CH_MEDIA_AUDIO, AaProtocol.CH_SPEECH_AUDIO,
            AaProtocol.CH_SYSTEM_AUDIO, AaProtocol.CH_NAVIGATION).joinToString(" ") { channel ->
            val age = lastPacket[channel]?.let { now - it }
            "${AaProtocol.channelName(channel)}=${traffic[channel]?.get() ?: 0}/last:${age ?: "none"}ms"
        }
        DiagLog.i("AaFocus", "Projection focus event: $event | session=$diagnosticId elapsedMs=${now - diagnosticSince} phase=${_phase.value} " +
            "focus=${videoFocus.value} channels=${openChannels.sorted()} $packets ${decoder.diagnosticState()}")
    }

    private fun audioRequestName(type: Int): String = when (type) {
        AaProtocol.AUDIO_REQUEST_GAIN -> "gain"
        AaProtocol.AUDIO_REQUEST_GAIN_TRANSIENT -> "gain_transient"
        AaProtocol.AUDIO_REQUEST_GAIN_TRANSIENT_MAY_DUCK -> "gain_transient_duck"
        AaProtocol.AUDIO_REQUEST_RELEASE -> "release"
        else -> "unknown"
    }

    private fun audioFocusName(state: Int): String = when (state) {
        AaProtocol.AUDIO_FOCUS_GAIN -> "gain"
        AaProtocol.AUDIO_FOCUS_GAIN_TRANSIENT -> "gain_transient"
        AaProtocol.AUDIO_FOCUS_LOSS -> "loss"
        AaProtocol.AUDIO_FOCUS_LOSS_TRANSIENT -> "loss_transient"
        else -> "unknown"
    }

    private fun sensorName(type: Int): String = when (type) {
        AaProtocol.SENSOR_LOCATION -> "location"
        AaProtocol.SENSOR_NIGHT_MODE -> "night_mode"
        AaProtocol.SENSOR_DRIVING_STATUS -> "driving_status"
        else -> "unknown"
    }

    private fun observeProjection(event: String) {
        projectionLog(event)
        focusWatch?.cancel()
        focusWatch = scope.launch(Dispatchers.IO) {
            for (wait in listOf(1_000L, 4_000L, 10_000L)) {
                delay(wait)
                if (!lifecycle.running) return@launch
                projectionLog("follow-up $event")
            }
        }
    }

    /** Routes incoming AA video channel setup, stream start/stop, codec config, frames, and focus requests. */
    private fun handleVideo(id: Int, body: ByteArray) {
        when (id) {
            AaProtocol.AV_SETUP_REQUEST -> {
                DiagLog.i(tag, "Configured Android Auto video channel; awaiting stream start | codecConfigIndex=${AaMessages.setupConfigIndex(body)}")
                sendEnc(AaProtocol.CH_VIDEO, AaProtocol.AV_SETUP_RESPONSE, AaMessages.avSetupResponse())
                focusControl.acknowledge()
            }
            AaProtocol.AV_START_INDICATION -> {
                hasStreamed = true
                videoSession = AaMessages.startSession(body)
                mediaFrames = 0
                videoStallWatch?.cancel()
                videoStallWatch = null
                videoStallRecoveries = 0
                videoStallResumeFrom = -1L
                userRequestedNative = false
                decoder.askForAFreshPicture = { scope.launch { askForAFreshPicture() } }
                decoder.onCodecError = { onDecoderCodecError() }
                _phase.value = Phase.STREAMING
                DiagLog.i(tag, "Android Auto video stream started | videoSession=$videoSession")
                projectionLog("RX video AV_START session=$videoSession")
                focusControl.acknowledge()
            }
            AaProtocol.AV_STOP_INDICATION -> {
                DiagLog.i(tag, "Android Auto video stream stopped; returning to discovered state")
                stopVideo()
                projectionLog("RX video AV_STOP")
            }
            AaProtocol.AV_MEDIA_INDICATION -> {
                DiagLog.i(tag, "Received H.264 video codec config (SPS/PPS) | bytes=${body.size}")
                decoder.onConfig(body)
                sendEnc(AaProtocol.CH_VIDEO, AaProtocol.AV_MEDIA_ACK, AaMessages.mediaAck(videoSession))
            }
            AaProtocol.AV_MEDIA_WITH_TIMESTAMP -> {
                if (_phase.value != Phase.STREAMING) return
                if (body.size > 8) {
                    // First 8 bytes carry the presentation timestamp (microseconds) before the H.264 NAL payload.
                    val ts = Bytes.u64(body, 0)
                    mediaFrames++
                    if (videoStallResumeFrom >= 0L && mediaFrames > videoStallResumeFrom) {
                        videoStallResumeFrom = -1L
                        videoStallRecoveries = 0
                        videoStallWatch?.cancel()
                        videoStallWatch = null
                    }
                    if (mediaFrames <= 3 || mediaFrames % 300 == 0L) DiagLog.d(tag, "Received H.264 video frame from phone | frame=$mediaFrames bytes=${body.size - 8} drawn=${decoder.frames.value}")
                    decoder.onFrame(body, ts, offset = 8)
                }
                sendEnc(AaProtocol.CH_VIDEO, AaProtocol.AV_MEDIA_ACK, AaMessages.mediaAck(videoSession))
            }
            AaProtocol.VIDEO_FOCUS_REQUEST -> {
                val mode = AaMessages.videoFocusRequestMode(body)
                val modeName = AaVideoFocus.fromMode(mode)?.name?.lowercase() ?: "unknown"
                val request = ProtoReader(body)
                projectionLog("RX VIDEO_FOCUS_REQUEST mode=$mode($modeName) display=${request.int(1, -1)} reason=${request.int(3, -1)}")
                val accepted = focusControl.phoneRequest(mode)
                if (accepted) {
                    if (mode == AaProtocol.VIDEO_FOCUS_NATIVE) userRequestedNative = true
                    else if (mode == AaProtocol.VIDEO_FOCUS_PROJECTED) userRequestedNative = false
                }
                observeProjection("phone focus mode=$mode($modeName) accepted=$accepted")
            }
            else -> DiagLog.w(tag, "Received unhandled Android Auto video message | msg=${AaProtocol.avName(id)} msgId=0x${Integer.toHexString(id)}")
        }
    }

    private fun onDecoderCodecError() {
        scope.launch(Dispatchers.IO) {
            lifecycle.dispatch {
                if (!lifecycle.running || _phase.value != Phase.STREAMING || AaProtocol.CH_VIDEO !in openChannels) return@dispatch
                if (videoFocus.value != AaVideoFocus.PROJECTED) return@dispatch
                projectionLog("codec error fresh picture accepted=${focusControl.freshPicture()}")
                if (videoStallRecoveries >= MAX_VIDEO_STALL_RECOVERIES) return@dispatch
                val baseline = mediaFrames
                videoStallWatch?.cancel()
                videoStallWatch = scope.launch(Dispatchers.IO) {
                    delay(VIDEO_STALL_CHECK_MS)
                    var bounced = false
                    lifecycle.dispatch {
                        if (!lifecycle.running || _phase.value != Phase.STREAMING || AaProtocol.CH_VIDEO !in openChannels) return@dispatch
                        if (mediaFrames != baseline || userRequestedNative || videoFocus.value != AaVideoFocus.PROJECTED) return@dispatch
                        if (videoStallRecoveries >= MAX_VIDEO_STALL_RECOVERIES) return@dispatch
                        videoStallRecoveries++
                        videoStallResumeFrom = baseline
                        DiagLog.w(tag, "Android Auto video stalled after decoder error; toggling video focus to wake phone encoder | attempt=$videoStallRecoveries frames=$mediaFrames")
                        bounced = focusControl.request(AaVideoFocus.NATIVE, unrequested = true)
                        if (bounced) observeProjection("codec-stall focus=NATIVE attempt=$videoStallRecoveries")
                    }
                    if (!bounced) return@launch
                    delay(VIDEO_FOCUS_BOUNCE_MS)
                    lifecycle.dispatch {
                        if (!lifecycle.running || AaProtocol.CH_VIDEO !in openChannels) return@dispatch
                        if (userRequestedNative || videoFocus.value != AaVideoFocus.NATIVE) return@dispatch
                        val restored = focusControl.request(AaVideoFocus.PROJECTED, unrequested = true)
                        if (restored) observeProjection("codec-stall focus=PROJECTED attempt=$videoStallRecoveries")
                    }
                }
            }
        }
    }

    private fun stopVideo() {
        videoStallWatch?.cancel()
        videoStallWatch = null
        decoder.onCodecError = null
        decoder.stop()
        _phase.value = Phase.DISCOVERED
    }

    private fun handleInput(id: Int, body: ByteArray) {
        when (id) {
            AaProtocol.BINDING_REQUEST -> {
                DiagLog.i(tag, "Acknowledged Android Auto touch/key input binding request")
                sendEnc(AaProtocol.CH_INPUT, AaProtocol.BINDING_RESPONSE, AaMessages.bindingResponse())
            }
            else -> DiagLog.d(tag, "Ignored unhandled Android Auto input message | msgId=0x${Integer.toHexString(id)} bytes=${body.size}")
        }
    }

    private fun sendAudioFocus(state: Int, unrequested: Boolean) {
        sendEnc(AaProtocol.CH_CONTROL, AaProtocol.AUDIO_FOCUS_NOTIFICATION,
            AaMessages.audioFocusNotification(state, unrequested))
        projectionLog("TX AUDIO_FOCUS_NOTIFICATION state=$state(${audioFocusName(state)}) unrequested=$unrequested")
    }

    private fun updatePhoneCallFocus() {
        val mode = audioManager?.mode ?: return
        val inCall = mode == AudioManager.MODE_RINGTONE || mode == AudioManager.MODE_IN_CALL
        audioFocus.updateCall(inCall)?.let { sendAudioFocus(it, unrequested = true) }
    }

    // Polls AudioManager.mode so AA loses/regains audio focus transiently during cellular calls.
    private fun watchPhoneCallFocus() {
        if (audioManager == null || audioFocusJob?.isActive == true) return
        audioFocusJob = scope.launch(Dispatchers.IO) {
            while (isActive && lifecycle.running) {
                delay(500L)
                lifecycle.dispatch { updatePhoneCallFocus() }
            }
        }
    }

    /** Revokes AA media audio focus when CarLife needs the car audio channel back. */
    internal fun pauseMediaForCar() {
        if (prefs.carProtocol != CarProtocol.CARLIFE) return
        scope.launch(Dispatchers.IO) {
            lifecycle.dispatch {
                audioFocus.revokeMedia()?.let { sendAudioFocus(it, unrequested = true) }
            }
        }
    }

    private fun handleSensor(id: Int, body: ByteArray) {
        when (id) {
            AaProtocol.SENSOR_START_REQUEST -> {
                val type = AaMessages.sensorRequestType(body)
                sendEnc(AaProtocol.CH_SENSOR, AaProtocol.SENSOR_START_RESPONSE, AaMessages.sensorStartResponse())
                when (type) {
                    AaProtocol.SENSOR_DRIVING_STATUS -> startDrivingStatus()
                    AaProtocol.SENSOR_NIGHT_MODE -> startNightMode()
                    AaProtocol.SENSOR_LOCATION -> {
                        if (prefs.carProtocol == CarProtocol.ICCOA)
                            startCarGps(ProtoReader(body).long(2, 1_000L))
                        else sendEnc(AaProtocol.CH_SENSOR, AaProtocol.SENSOR_ERROR,
                            AaCarGps.sensorError(3))
                    }
                    else -> Unit
                }
                DiagLog.i(tag, "Handled Android Auto sensor subscription request | type=$type(${sensorName(type)}) protocol=${prefs.carProtocol}")
            }
            else -> DiagLog.d(tag, "Ignored unhandled Android Auto sensor message | msgId=0x${Integer.toHexString(id)} bytes=${body.size}")
        }
    }

    private fun stopSensors() {
        nightModeJob?.cancel()
        nightModeJob = null
        drivingStatusJob?.cancel()
        drivingStatusJob = null
        carGpsSubscribed = false
        carGpsJob?.cancel()
        carGpsJob = null
    }

    private fun sendDrivingStatus(protocol: CarProtocol) {
        val status = drivingStatus.update(protocol, VehicleTelemetry.current.value, System.currentTimeMillis(), prefs.aaDrivingRestrictions)
        if (status == sentDrivingStatus) return
        sentDrivingStatus = status
        sendEnc(AaProtocol.CH_SENSOR, AaProtocol.SENSOR_EVENT_INDICATION, AaMessages.sensorDrivingStatus(status))
        val statusLabel = if (status == 0) "unrestricted" else "restricted"
        DiagLog.i(tag, "Sent driving status update to Android Auto | flags=$status($statusLabel) protocol=$protocol")
    }

    private fun startDrivingStatus() {
        val protocol = prefs.carProtocol
        sentDrivingStatus = null
        sendDrivingStatus(protocol)
        if (drivingStatusJob?.isActive == true) return
        drivingStatusJob = scope.launch(Dispatchers.IO) {
            val preferenceChanges = callbackFlow {
                val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
                    if (key == null || key == Prefs.AA_DRIVING_RESTRICTIONS) trySend(Unit)
                }
                prefs.registerListener(listener)
                trySend(Unit)
                awaitClose { prefs.unregisterListener(listener) }
            }.conflate()
            combine(VehicleTelemetry.current, preferenceChanges) { _, _ -> Unit }.collect {
                lifecycle.dispatch {
                    if (isActive && AaProtocol.CH_SENSOR in openChannels) sendDrivingStatus(protocol)
                }
            }
        }
    }

    private fun startNightMode() {
        nightModeJob?.cancel()
        nightModeJob = scope.launch(Dispatchers.IO) {
            var lastNight: Boolean? = null
            while (isActive && lifecycle.running) {
                val night = SunTimes.nightAt(CarInfo.lastKnownPosition(appContext))
                if (night != lastNight) lifecycle.dispatch {
                    if (isActive && AaProtocol.CH_SENSOR in openChannels) {
                        sendEnc(AaProtocol.CH_SENSOR, AaProtocol.SENSOR_EVENT_INDICATION, AaMessages.sensorNightMode(night))
                        DiagLog.i(tag, "Sent night-mode state to Android Auto | night=$night mode=${if (night) "dark" else "day"}")
                        lastNight = night
                    }
                }
                delay(60_000L)
            }
        }
    }

    /**
     * Feed Android Auto only new, still-current ICCOA fixes. If the source disappears,
     * send a transient SensorError so the phone can revert to its local GNSS.
     */
    private fun startCarGps(requestedMs: Long) {
        carGpsJob?.cancel()
        carGpsSubscribed = true
        val interval = requestedMs.coerceIn(100L, 1_000L)
        carGpsJob = scope.launch(Dispatchers.IO) {
            val gpsGate = AaGpsGate()
            var lastPositionAt = Long.MIN_VALUE
            var lastSeenAt = System.currentTimeMillis()
            var unavailable = false
            var sent = 0L
            while (isActive && lifecycle.running && carGpsSubscribed) {
                lifecycle.dispatch {
                    if (!isActive || AaProtocol.CH_SENSOR !in openChannels) return@dispatch
                    val now = System.currentTimeMillis()
                    val car = VehicleTelemetry.current.value
                    val packet = gpsGate.accept(car, now)
                    if (packet != null && car != null && car.positionAtMs != lastPositionAt) {
                        if (unavailable) {
                            sendEnc(AaProtocol.CH_SENSOR, AaProtocol.SENSOR_ERROR, AaCarGps.sensorError(1))
                            DiagLog.i(tag, "Car GPS feed recovered; resumed forwarding fixes to Android Auto | source=ICCOA")
                        }
                        unavailable = false
                        lastPositionAt = car.positionAtMs
                        lastSeenAt = now
                        sendEnc(AaProtocol.CH_SENSOR, AaProtocol.SENSOR_EVENT_INDICATION, packet)
                        sent++
                        if (sent == 1L || sent % 100L == 0L)
                            DiagLog.i(tag, "Forwarded car GPS fix to Android Auto | fixesSent=$sent source=ICCOA")
                    } else if (!unavailable && now - lastSeenAt >= 3_500L) {
                        unavailable = true
                        sendEnc(AaProtocol.CH_SENSOR, AaProtocol.SENSOR_ERROR, AaCarGps.sensorError(2))
                        DiagLog.w(tag, "Car GPS feed stale or unavailable for 3.5s; asked Android Auto to fall back to phone GNSS | error=2(transient_unavailable)")
                    }
                }
                delay(interval)
            }
        }
        DiagLog.i(tag, "Android Auto subscribed to ICCOA car GPS feed | intervalMs=$interval datumNote=physical_check_required")
    }

    /** Handles setup, start/stop, and PCM audio packets for media, speech, and system audio channels. */
    private fun handleAudioSink(channel: Int, id: Int, body: ByteArray) {
        when (id) {
            AaProtocol.AV_SETUP_REQUEST -> sendEnc(channel, AaProtocol.AV_SETUP_RESPONSE, AaMessages.avSetupResponse())
            AaProtocol.AV_START_INDICATION -> {
                audioSessions[channel] = AaMessages.startSession(body)
                audioMeasured -= channel
                CarAudioBus.begin(channel)
                projectionLog("RX ${AaProtocol.channelName(channel)} AV_START")
                DiagLog.i(tag, "Android Auto audio stream started | channel=${AaProtocol.channelName(channel)} audioSession=${audioSessions[channel]}")
            }
            AaProtocol.AV_STOP_INDICATION -> {
                stopAudioSink(channel)
                projectionLog("RX ${AaProtocol.channelName(channel)} AV_STOP")
                DiagLog.i(tag, "Android Auto audio stream stopped | channel=${AaProtocol.channelName(channel)}")
            }
            AaProtocol.AV_MEDIA_WITH_TIMESTAMP, AaProtocol.AV_MEDIA_INDICATION -> {
                val session = audioSessions[channel] ?: return
                // AV_MEDIA_WITH_TIMESTAMP prefixes an 8-byte presentation timestamp before raw PCM.
                val offset = if (id == AaProtocol.AV_MEDIA_WITH_TIMESTAMP) 8 else 0
                if (body.size < offset) return
                val pcm = if (offset == 0) body else body.copyOfRange(offset, body.size)
                sendEnc(channel, AaProtocol.AV_MEDIA_ACK, AaMessages.mediaAck(session))
                if (pcm.isNotEmpty()) {
                    val rate = if (channel == AaProtocol.CH_MEDIA_AUDIO) 48000 else 16000
                    val ch = if (channel == AaProtocol.CH_MEDIA_AUDIO) 2 else 1
                    if (audioMeasured.add(channel)) {
                        DiagLog.i(tag, "Measured Android Auto audio stream packet format | channel=${AaProtocol.channelName(channel)} bytes=${pcm.size} frameMs=${pcm.size * 1000 / (rate * ch * 2)} rateHz=$rate channels=$ch")
                    }
                    CarAudioBus.play(channel, pcm, rate, ch)
                }
            }
            else -> Unit
        }
    }

    private fun stopAudioSink(channel: Int) {
        audioSessions.remove(channel)
        CarAudioBus.end(channel)
    }

    private fun startMicrophone() {
        if (mic.active || !microphoneInput.phoneAllowed) return
        if (!AaHeadUnitService.micReady) {
            DiagLog.w(tag, "Android Auto requested microphone, but FT started in background so Android blocked mic access; open FT in foreground and restart AA")
        }
        // Prefer the car's own mic stream if car PCM arrived within the last 2 seconds.
        if (System.nanoTime() - carMicAt < 2_000_000_000L) {
            DiagLog.i(tag, "Using car microphone stream for Android Auto instead of phone mic")
            return
        }
        val token = microphoneGeneration
        if (!mic.start { pcm -> lifecycle.dispatch { microphoneInput.phone(token, pcm) } })
            DiagLog.w(tag, "Android Auto requested microphone, but phone AudioRecord could not be opened")
    }

    /** Forwards PCM voice audio captured from the car's microphone into AA's AV input stream. */
    fun feedCarMicrophone(pcm: ByteArray) {
        carMicAt = System.nanoTime()
        lifecycle.dispatch { microphoneInput.car(pcm) }
    }

    private fun sendMicrophone(pcm: ByteArray) {
        if (!lifecycle.running) return
        val payload = ByteArray(8 + pcm.size)
        Bytes.putU64(System.nanoTime() / 1000L, payload, 0)
        System.arraycopy(pcm, 0, payload, 8, pcm.size)
        sendEnc(AaProtocol.CH_AV_INPUT, AaProtocol.AV_MEDIA_WITH_TIMESTAMP, payload)
    }

    private fun handleAvInput(id: Int, body: ByteArray) {
        when (id) {
            AaProtocol.AV_SETUP_REQUEST -> sendEnc(AaProtocol.CH_AV_INPUT, AaProtocol.AV_SETUP_RESPONSE, AaMessages.avSetupResponse())
            AaProtocol.AV_INPUT_OPEN_REQUEST -> {
                val wanted = AaMessages.avInputOpenWanted(body)
                sendEnc(AaProtocol.CH_AV_INPUT, AaProtocol.AV_INPUT_OPEN_RESPONSE, AaMessages.avInputOpenResponse(if (wanted) 0 else AaMessages.avInputOpenSession(body)))
                if (wanted != micWanted) DiagLog.i(tag, if (wanted) "Android Auto opened voice microphone input" else "Android Auto closed voice microphone input")
                micWanted = wanted
                if (wanted) microphoneGeneration = microphoneInput.open() else microphoneInput.close()
                runCatching { AaHeadUnitService.onCarMicWanted?.invoke(wanted) }
                if (wanted) startMicrophone() else mic.stop()
            }
            AaProtocol.AV_MEDIA_ACK -> Unit
            else -> Unit
        }
    }

    /** Translates a CarLife-mapped touch event (`0`=down, `1`=up, else=move) into AA input coordinates. */
    fun sendTouch(x: Int, y: Int, action: Int) {
        if (_phase.value < Phase.DISCOVERED || AaProtocol.CH_INPUT !in openChannels) return
        val aaAction = when (action) {
            0 -> AaProtocol.POINTER_DOWN
            1 -> AaProtocol.POINTER_UP
            else -> AaProtocol.POINTER_MOVED
        }
        sendEnc(AaProtocol.CH_INPUT, AaProtocol.INPUT_EVENT_INDICATION, AaMessages.inputTouch(System.nanoTime(), x, y, aaAction))
    }

    /** Sends a key down+up pair for Android [keycode] on the AA input channel. */
    fun sendKey(keycode: Int) {
        if (_phase.value < Phase.DISCOVERED || AaProtocol.CH_INPUT !in openChannels) return
        sendEnc(AaProtocol.CH_INPUT, AaProtocol.INPUT_EVENT_INDICATION, AaMessages.inputKey(System.nanoTime(), keycode, true))
        sendEnc(AaProtocol.CH_INPUT, AaProtocol.INPUT_EVENT_INDICATION, AaMessages.inputKey(System.nanoTime(), keycode, false))
    }
}
