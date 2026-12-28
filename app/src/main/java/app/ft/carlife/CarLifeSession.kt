package app.ft.carlife

import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import app.ft.core.DiagLog
import app.ft.core.Prefs
import app.ft.core.ProtoReader
import app.ft.core.ProtoWriter
import app.ft.core.VehicleTelemetry
import app.ft.projection.AvcLevel
import app.ft.projection.VideoPlan
import app.ft.projection.VideoPlans
import app.ft.projection.VideoProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

typealias CarTouch = app.ft.projection.CarTouch

/**
 * Manages a single Baidu CarLife protocol session over an abstract [CarLifeLink] transport.
 *
 * Handles protocol version matching, optional RSA/AES content encryption, video negotiation
 * and keep-alive heartbeats, PCM media/TTS streaming, touch/hard-key input dispatch, and
 * Android Auto navigation/song-info relays.
 */
class CarLifeSession(
    private val context: Context,
    private val link: CarLifeLink,
    private val prefs: Prefs,
    private val scope: CoroutineScope
) {
    /** Lifecycle states exposed to the UI and foreground service. */
    sealed class State {
        /** No active link. */
        data object Idle : State()
        /** Transport connected and/or protocol version matched, awaiting video negotiation. */
        data class Linked(val via: String) : State()
        /** Video dimensions and initial frame rate negotiated, stream not actively projecting (or paused). */
        data class Negotiated(val via: String, val width: Int, val height: Int, val fps: Int, val streamWidth: Int = width, val streamHeight: Int = height) : State()
        /** Active video projection is running toward the head unit. */
        data class Projecting(val via: String, val width: Int, val height: Int, val fps: Int, val streamWidth: Int = width, val streamHeight: Int = height) : State()
    }

    private val tag = "CarLife"
    private val _state = MutableStateFlow<State>(State.Idle)
    /** Observable session state transitions. */
    val state: StateFlow<State> = _state

    /** Invoked when the head unit negotiates video dimensions, frame rate, and encoder settings. */
    var onVideoConfig: ((VideoPlan) -> Unit)? = null
    /** Invoked when the session closes and the video encoder should stop. */
    var onStopVideo: (() -> Unit)? = null
    /** Invoked when the frame rate is updated by head-unit request or automatic ramp-up. */
    var onFrameRate: ((fps: Int) -> Unit)? = null
    /** Invoked when the head unit or resume watchdog requires an immediate IDR/key frame. */
    var onNeedKeyframe: (() -> Unit)? = null
    /** Invoked when projection resumes from pause or background. */
    var onVideoBack: (() -> Unit)? = null
    /** Invoked whenever the head unit displays or brings CarLife projection to the foreground. */
    var onProjectionShown: (() -> Unit)? = null
    /** Invoked when the car reports a gear position change. */
    var onGear: ((gear: Int) -> Unit)? = null
    /** Invoked for translated touch events from the car display. */
    var onTouch: ((CarTouch) -> Unit)? = null
    /** Invoked for steering-wheel / head-unit hardware key codes (or synthesized VR key 84). */
    var onHardKey: ((keyCode: Int) -> Unit)? = null
    /** Invoked with raw microphone audio packets streamed from the car on `CH_VR`. */
    var onVoiceAudio: ((ByteArray) -> Unit)? = null
    /** Invoked when the underlying link disconnects or fails, with a human-readable reason. */
    var onClosed: ((reason: String) -> Unit)? = null
    /** Invoked when the head unit sends `CMD_PAUSE_MEDIA`. */
    var onPauseMedia: (() -> Unit)? = null
    /** Invoked when the head unit toggles playback via `CMD_MODULE_CONTROL` for `MODULE_MUSIC`. */
    var onMusicControl: ((play: Boolean) -> Unit)? = null
    /** Invoked after media metadata (`CMD_MEDIA_INFO`) is sent to the head unit. */
    var onSongInfo: (() -> Unit)? = null
    private var voicePackets = 0L
    private var voiceEmptyPackets = 0L
    private var voiceBytes = 0L
    private var gear = -1
    private var musicAskAt = 0L
    private var musicStartSeen = false
    private var musicEndSeen = false
    private var oddTouchAt = 0L

    @Volatile var width = 1280; private set
    @Volatile var height = 720; private set
    @Volatile var streamWidth = 1280; private set
    @Volatile var streamHeight = 720; private set
    @Volatile var fps = VideoPlans.START_FPS; private set
    @Volatile private var plainCards = false
    @Volatile private var desayVideo = false
    @Volatile private var levelFps = LEVEL_FPS
    @Volatile private var levelBitrate = 0
    @Volatile private var levelNoted = false
    @Volatile var fullRateStart = false
    @Volatile private var carAskedRate = false
    @Volatile private var streamStartedAt = 0L
    @Volatile var projecting = false; private set
    private var videoTimer: Job? = null
    private var navWatchdog: Job? = null
    private var encryptProbe: Job? = null
    private var screenWatch: BroadcastReceiver? = null
    private val crypto = CarLifeCrypto()
    @Volatile private var matched = false
    @Volatile internal var voiceOutput: CarLifeVoice? = null
        private set
    @Volatile private var initSeen = false
    @Volatile private var videoReady = false
    private var videoRequest: Triple<Int, Int, Int>? = null
    @Volatile private var songInfoAllowed = true
    @Volatile private var newVehicle = false
    private var frames = 0L
    private var carGpsPackets = 0L
    private var carSpeedPackets = 0L
    private var videoProfile: VideoProfile? = null
    var queuedAudioMs: (() -> Int)? = null
    var onVideoBitrate: ((Int) -> Unit)? = null
    private var reducedBitrate = false
    private var healthySince: Long? = null
    private var profileSince: Long? = null
    private var savedProfile: VideoProfile? = null
    private var videoProfileGeneration = 0
    private val feed = VideoFeed(::videoPacket, ::videoEmpty, framePrefixBytes = CarLifeProtocol.HEAD_STREAM)
    private val media = MediaStream(::mediaPacket, ::moduleUpdate, rate = { prefs.carMusicRate })
    private var lastAaArt: ByteArray? = null
    private var lastAaCover: ByteArray? = null
    private val aaMusic: AaMusicRelay = AaMusicRelay(
        dispatch = { task -> Dispatchers.IO.asExecutor().execute { task() } },
        sendInfo = { track ->
            val art = track.art
            val cover = if (art != null && art.contentEquals(lastAaArt)) lastAaCover else SongArtwork.jpeg(art)
            lastAaArt = art
            lastAaCover = cover
            if (matched && musicInfoEnabled && aaMusic.allows(track)) {
                if (cmd(CarLifeProtocol.CMD_MEDIA_INFO, AaMusicRelay.payload(track, cover), quiet = true)) onSongInfo?.invoke()
                DiagLog.i(tag, "Sent Android Auto song metadata to head unit | coverBytes=${cover?.size ?: 0}")
            }
        },
        sendPosition = { ms -> if (matched && musicInfoEnabled) cmd(CarLifeProtocol.CMD_MEDIA_PROGRESS_BAR,
            ProtoWriter().int32(1, ms).toByteArray(), quiet = true) },
        onError = { DiagLog.w(tag, "Failed to send Android Auto song metadata to head unit | ${errorSummary(it)}") }
    )
    private val navigation = NavigationRelay(
        { action, info, total ->
            if (action != 2) {
                val actionLabel = navActionName(action)
                DiagLog.i(tag, "Sent instrument cluster navigation $actionLabel to head unit | action=$action($actionLabel) turn=${NavigationRelay.turnCode(info.maneuver, plainCards)} maneuver=${info.maneuver} road=${if (info.road.isBlank()) "none" else "named"} plain=$plainCards")
            }
            if (matched) cmd(CarLifeProtocol.CMD_NAVI_NEXT_TURN_INFO,
                NavigationRelay.payload(action, info, total, NavigationIcons.png(info.maneuver, info.exit), newVehicle, plainCards), quiet = true)
        },
        { active -> moduleUpdate(CarLifeProtocol.MODULE_NAVI, if (active) 1 else 0) },
        dispatch = { task -> Dispatchers.IO.asExecutor().execute { task() } },
        enabled = prefs.aaClusterNavigation,
        onError = { DiagLog.w(tag, "Failed to send instrument cluster navigation update to head unit | ${errorSummary(it)}") }
    )

    /** Updates the instrument-cluster turn-by-turn navigation relay from Android Auto. */
    fun sendNavigation(info: app.ft.core.NavigationInfo) = navigation.update(info)
    /** Re-applies the user's instrument-cluster navigation preference at runtime. */
    fun refreshNavigationPreference() = navigation.enable(prefs.aaClusterNavigation)
    /** Updates the head-unit now-playing relay from Android Auto media metadata. */
    fun sendAaMusic(info: app.ft.core.MusicInfo) = aaMusic.update(info)
    private val musicInfoEnabled: Boolean get() = prefs.carSongInfo && songInfoAllowed
    /** Re-applies the effective song-info preference (user setting gated by [allowSongInfo]). */
    fun refreshMusicPreference() = aaMusic.enable(musicInfoEnabled)
    /** Temporarily enables or suppresses outbound song metadata (e.g. during conflicting states). */
    fun allowSongInfo(allowed: Boolean) {
        songInfoAllowed = allowed
        refreshMusicPreference()
    }

    /** Starts the navigation watchdog and connects the underlying [CarLifeLink]. */
    fun start() {
        refreshMusicPreference()
        startNavWatchdog()
        DiagLog.i(tag, "Starting CarLife session and waiting for head unit link | transport=${link.name}")
        link.start(scope, ::onMessage, { DiagLog.i(tag, it) }, ::linked, ::closed)
    }

    /** Stops the link, resets all session state, and returns [state] to [State.Idle]. */
    fun stop() {
        link.stop()
        reset()
        _state.value = State.Idle
    }

    private fun reset() {
        voiceOutput = null
        clearStreamHealth()
        projecting = false
        gear = -1
        carGpsPackets = 0L
        carSpeedPackets = 0L
        videoTimer?.cancel()
        videoTimer = null
        navWatchdog?.cancel()
        navWatchdog = null
        encryptProbe?.cancel()
        crypto.reset()
        matched = false
        carMicOn = false
        initSeen = false
        videoReady = false
        videoRequest = null
        carAskedRate = false
        streamStartedAt = 0L
        feed.close()
        media.forget()
        navigation.reset()
        plainCards = false
        desayVideo = false
        levelNoted = false
        VehicleTelemetry.clear("BAIDU")
        aaMusic.close()
        unwatchScreen()
    }

    /** Feeds codec configuration bytes (e.g. SPS/PPS) into the outbound video stream state machine. */
    fun videoConfig(config: ByteArray) = feed.config(levelled(config, 0))

    /** Feeds an encoded video access unit into the outbound video stream. */
    fun videoFrame(frame: ByteArray, key: Boolean) {
        val packet = ByteArray(CarLifeProtocol.HEAD_STREAM + frame.size)
        frame.copyInto(packet, CarLifeProtocol.HEAD_STREAM)
        videoFrameWithHeaderSpace(packet, key)
    }

    /** Takes ownership of an encoded frame with HEAD_STREAM bytes reserved before its payload. */
    internal fun videoFrameWithHeaderSpace(packet: ByteArray, key: Boolean) =
        feed.frame(if (key) levelled(packet, CarLifeProtocol.HEAD_STREAM) else packet, key)

    private fun levelled(data: ByteArray, offset: Int): ByteArray {
        if (!desayVideo) return data
        val level = AvcLevel.needed(streamWidth, streamHeight, levelFps, levelBitrate)
        val fitted = AvcLevel.fit(data, level, offset)
        if (fitted !== data && !levelNoted) {
            levelNoted = true
            DiagLog.i(tag, "Lowered the H.264 level in the video stream to what the picture needs; Desay head units mishandle a higher one | level=$level stream=${streamWidth}x$streamHeight fps=$levelFps bitrateKbps=${levelBitrate / 1000}")
        }
        return fitted
    }

    /** Current state of the outbound video feed (off, starting, running, paused, resuming). */
    val videoMode: VideoFeed.Mode get() = feed.mode

    private fun videoClock() = (System.currentTimeMillis() / 1000).toInt()

    private fun videoPacket(frame: ByteArray) {
        frames++
        if (frames <= 3 || frames % 300 == 0L) DiagLog.d(tag, "Sent video frame to head unit | frame=$frames bytes=${frame.size - CarLifeProtocol.HEAD_STREAM} encrypted=${crypto.active}")
        val packet = crypto.encryptOut(frame, CarLifeProtocol.HEAD_STREAM)
        CarLifeFraming.putStreamHeader(packet, CarLifeProtocol.VIDEO_DATA, videoClock())
        link.send(CarLifeProtocol.CH_VIDEO, packet)
    }

    private fun videoEmpty(heartbeat: Boolean) {
        val id = if (heartbeat) CarLifeProtocol.VIDEO_HEARTBEAT else CarLifeProtocol.VIDEO_DATA
        link.send(CarLifeProtocol.CH_VIDEO, CarLifeFraming.stream(id, ByteArray(0), videoClock()))
    }

    /** Queues decoded PCM media audio toward the head unit once protocol matching has completed. */
    fun sendAudio(pcm: ByteArray) {
        if (matched) media.data(pcm)
    }

    /** Drives media channel idle timeout/close when no audio has been sent recently. */
    fun mediaIdle(): Boolean = media.idle()

    fun trackChanged() = media.trackChanged()

    /** Whether the CarLife media audio channel is currently open on the head unit. */
    val musicOpen: Boolean get() = media.open
    /** Sample rate the car's music stream was opened at. */
    val musicRate: Int get() = media.rateHz

    private fun mediaPacket(serviceId: Int, payload: ByteArray) {
        val body = if (serviceId == CarLifeProtocol.MEDIA_DATA) crypto.encryptOut(payload) else payload
        if (serviceId != CarLifeProtocol.MEDIA_DATA) DiagLog.d(tag, "Sent media channel control packet to head unit | service=${CarLifeProtocol.name(serviceId)} bytes=${payload.size}")
        link.send(CarLifeProtocol.CH_MEDIA, CarLifeFraming.stream(serviceId, body))
    }

    /**
     * Creates a [CarLifeVoice] bound to the current session and (for Wi-Fi) command-socket
     * generation so stale TTS packets from a previous reconnect cannot leak onto a new socket.
     */
    private fun openVoiceOutput() {
        val wifi = link as? WifiChannelLink
        val generation = wifi?.commandGeneration
        lateinit var output: CarLifeVoice
        val current = { voiceOutput === output && matched && link.connected &&
            (wifi == null || wifi.commandGeneration == generation) }
        output = CarLifeVoice(
            now = android.os.SystemClock::elapsedRealtime,
            current = current,
            navigation = { on -> navigation.voiceAndWait(on, current) },
            send = { id, payload ->
                if (current()) {
                    val body = if (id == CarLifeProtocol.TTS_DATA) crypto.encryptOut(payload) else payload
                    val packet = CarLifeFraming.stream(id, body)
                    if (wifi != null) wifi.sendForCommand(generation!!, CarLifeProtocol.CH_TTS, packet)
                    else link.send(CarLifeProtocol.CH_TTS, packet)
                }
            },
            wireless = wifi != null
        )
        voiceOutput = output
    }

    @Volatile private var carMicOn = false

    /** Starts or stops microphone capture on the head unit (`CH_VR`) and updates its mic/VR indicators. */
    fun carMicrophone(on: Boolean) {
        if (!matched || on == carMicOn) return
        carMicOn = on
        if (on) {
            moduleUpdate(CarLifeProtocol.MODULE_MIC, 1)
            cmd(CarLifeProtocol.CMD_MIC_RECORD_RECOG_START)
            DiagLog.i(tag, "Requested head unit to start microphone recording")
        } else {
            cmd(CarLifeProtocol.CMD_MIC_RECORD_END)
            moduleUpdate(CarLifeProtocol.MODULE_VR, 0)
            moduleUpdate(CarLifeProtocol.MODULE_MIC, 0)
            DiagLog.i(tag, "Requested head unit to stop microphone recording and clear voice indicator")
        }
    }

    /** Asks the head unit to bring CarLife projection back to the foreground. */
    fun requestForeground(): Boolean = matched && cmd(CarLifeProtocol.CMD_REQUEST_GO_TO_FOREGROUND)

    /** Notifies the head unit of a deliberate mobile-device disconnect before tearing down the link. */
    fun goodbye() {
        if (matched) cmd(CarLifeProtocol.CMD_MD_MANUAL_DISCONNECT)
    }

    private fun moduleUpdate(module: Int, state: Int) {
        if (!matched) return
        cmd(CarLifeProtocol.CMD_MODULE_STATUS, ProtoWriter().int32(1, 1).message(2, ProtoWriter().int32(1, module).int32(2, state)).toByteArray())
    }

    private fun cmd(serviceId: Int, payload: ByteArray = ByteArray(0), quiet: Boolean = false): Boolean {
        val inner = CarLifeFraming.cmd(serviceId, crypto.encryptOut(payload))
        if (!quiet) DiagLog.tx(tag, CarLifeProtocol.name(serviceId), inner)
        return link.send(CarLifeProtocol.CH_CMD, inner)
    }

    /** Sends active song metadata and optional cover art to the head unit's media widget. */
    fun sendSong(title: String, artist: String, album: String, art: ByteArray?, durationMs: Long, count: Int, id: String) {
        if (!musicInfoEnabled) return
        if (!projecting && _state.value !is State.Negotiated) return
        if (cmd(CarLifeProtocol.CMD_MEDIA_INFO, songPayload(title, artist, album, art, durationMs, count, id), quiet = true)) onSongInfo?.invoke()
        DiagLog.i(tag, "Sent active song metadata to head unit | title='$title'${if (artist.isNotBlank()) " artist='$artist'" else ""} coverBytes=${art?.size ?: 0} durationMs=$durationMs")
    }

    /** Asks the head unit to switch back to its native home screen while keeping the session alive. */
    fun goToCarHome(): Boolean {
        if (!matched || !cmd(CarLifeProtocol.CMD_GO_TO_DESKTOP)) return false
        DiagLog.i(tag, "Requested head unit to return to native home screen while keeping CarLife connected")
        return true
    }

    /** Updates the playback progress bar position (in milliseconds) on the head unit. */
    fun sendSongPosition(ms: Long) {
        if (!projecting || !musicInfoEnabled) return
        cmd(CarLifeProtocol.CMD_MEDIA_PROGRESS_BAR, ProtoWriter().int32(1, ms.coerceIn(0, Int.MAX_VALUE.toLong()).toInt()).toByteArray(), quiet = true)
    }

    companion object {
        /** Encodes a `CMD_MEDIA_INFO` protobuf payload for the CarLife head unit. */
        fun songPayload(title: String, artist: String, album: String, art: ByteArray?, durationMs: Long, count: Int, id: String): ByteArray =
            ProtoWriter()
                .string(1, "FT")
                .string(2, title)
                .string(3, artist)
                .string(4, album)
                .bytes(5, art ?: ByteArray(0))
                .int32(6, durationMs.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
                .int32(7, count)
                .string(8, id)
                .int32(9, 0)
                .toByteArray()

        /** Encodes width, height, and fps for `CMD_VIDEO_ENCODER_INIT_DONE`. */
        fun encoderInfo(width: Int, height: Int, fps: Int): ByteArray =
            ProtoWriter().int32(1, width).int32(2, height).int32(3, fps).toByteArray()

        /** Replies to `CMD_CARLIFE_DATA_SUBSCRIBE`, advertising support only for music and navigation. */
        fun subscribeDone(payload: ByteArray): ByteArray {
            val modules = ProtoReader(payload).messages(2).map { it.int(1, 0) }
            val w = ProtoWriter().int32(1, modules.size)
            for (id in modules) w.message(2, ProtoWriter().int32(1, id).bool(2, id == SUBSCRIBE_MUSIC || id == SUBSCRIBE_NAVIGATION))
            return w.toByteArray()
        }

        private const val SUBSCRIBE_MUSIC = 2
        private const val SUBSCRIBE_NAVIGATION = 0
        private const val DOUBLE_TAP_GAP_MS = 60L
        private const val LONG_PRESS_MS = 800L
        private const val VIDEO_POLL_MS = 50L
        private const val QUIET_FRAMES = 6
        private const val HEARTBEAT_CAP_MS = 900L
        private const val LEVEL_FPS = 30
    }

    private fun linked() {
        DiagLog.i(tag, "Head unit transport connected; awaiting protocol handshake | transport=${link.name}")
        if (_state.value == State.Idle) _state.value = State.Linked(link.name)
    }

    private fun closed(reason: String) {
        DiagLog.w(tag, "CarLife session closed; resetting session and stopping video | transport=${link.name} reason=\"$reason\"")
        guardClusterNavigation()
        reset()
        onStopVideo?.invoke()
        _state.value = State.Idle
        onClosed?.invoke(reason)
    }

    private fun guardClusterNavigation() {
        val before = prefs.aaClusterNavigationDrops
        val drops = ClusterNavigationGuard.drops(before, navigation.showingSince, navigation.usedOnLink, System.currentTimeMillis())
        if (drops >= ClusterNavigationGuard.LIMIT) {
            prefs.aaClusterNavigation = false
            prefs.aaClusterNavigationDrops = 0
            DiagLog.w(tag, "Turned off instrument cluster directions for this car; its CarLife dropped the link soon after showing them again | drops=$drops")
        } else if (drops != before) {
            prefs.aaClusterNavigationDrops = drops
            if (drops > before) DiagLog.w(tag, "Head unit dropped the link soon after showing instrument cluster directions | drops=$drops limit=${ClusterNavigationGuard.LIMIT}")
        }
    }

    /** Dispatches an inbound framed message from [channel], decrypting command/control payloads when active. */
    private fun onMessage(channel: Int, head: ByteArray, body: ByteArray) {
        when (channel) {
            CarLifeProtocol.CH_CMD -> {
                val c = CarLifeFraming.parseCmd(head, body)
                handleCmd(c.copy(payload = crypto.decryptIn(c.payload)))
            }
            CarLifeProtocol.CH_CTRL -> {
                val c = CarLifeFraming.parseCmd(head, body)
                handleCtrl(c.copy(payload = crypto.decryptIn(c.payload)))
            }
            CarLifeProtocol.CH_VIDEO -> {
                val s = CarLifeFraming.parseStream(head, body)
                DiagLog.d(tag, "Received inbound packet on video channel | service=${CarLifeProtocol.name(s.serviceId)} bytes=${s.payload.size}")
            }
            CarLifeProtocol.CH_VR -> {
                val s = CarLifeFraming.parseStream(head, body)
                if (s.payload.isNotEmpty()) {
                    voicePackets++
                    voiceBytes += s.payload.size
                    if (voicePackets == 1L || voicePackets % 50L == 0L) {
                        DiagLog.i(tag, "Receiving car microphone audio stream | packets=$voicePackets totalBytes=$voiceBytes service=${CarLifeProtocol.name(s.serviceId)}")
                    }
                    onVoiceAudio?.invoke(s.payload)
                } else {
                    voiceEmptyPackets++
                    if (voiceEmptyPackets == 1L || voiceEmptyPackets % 50L == 0L) {
                        DiagLog.i(tag, "Received empty packet on car voice channel | emptyPackets=$voiceEmptyPackets service=${CarLifeProtocol.name(s.serviceId)}")
                    }
                }
            }
            else -> {
                val sid = CarLifeFraming.serviceId(channel, head)
                DiagLog.i(tag, "Received packet on unhandled channel; ignoring | channel=$channel(${CarLifeProtocol.channelName(channel)}) service=${CarLifeProtocol.name(sid)} bytes=${body.size}")
            }
        }
    }

    private fun handleCmd(c: CarLifeFraming.Cmd) {
        if (c.serviceId !in setOf(CarLifeProtocol.CMD_HU_GEAR_INFO, CarLifeProtocol.CMD_MODULE_CONTROL,
                CarLifeProtocol.CMD_CAR_GPS, CarLifeProtocol.CMD_CAR_VELOCITY)) {
            // Keep routing metadata when report export removes RX payload lines.
            DiagLog.d(tag, "Received CarLife command from head unit | service=${CarLifeProtocol.name(c.serviceId)} bytes=${c.payload.size}")
            DiagLog.rx(tag, CarLifeProtocol.name(c.serviceId), c.payload)
        }
        when (c.serviceId) {
            CarLifeProtocol.CMD_HU_PROTOCOL_VERSION -> onProtocolVersion(ProtoReader(c.payload))
            CarLifeProtocol.CMD_HU_INFO -> {
                val r = ProtoReader(c.payload)
                val fields = r.fields.keys.joinToString(" ") { k -> "$k=${r.string(k) ?: r.int(k)}" }
                DiagLog.i(tag, if (fields.isEmpty()) "Received head unit info" else "Received head unit info | $fields")
                plainCards = ClusterNavigationGuard.plainCards(r.string(13), r.string(2), r.string(7))
                if (plainCards) DiagLog.i(tag, "Sending this head unit plain turn directions; its CarLife closes on the usual depart card | manufacturer=${r.string(13)} board=${r.string(2)}")
                desayVideo = AvcLevel.wantedBy(r.string(13), r.string(4))
            }
            CarLifeProtocol.CMD_HU_FEATURE_CONFIG_RESPONSE -> {
                val r = ProtoReader(c.payload)
                val features = r.messages(2).associate { m -> (m.string(1) ?: "") to m.int(2) }
                val featurePairs = features.entries.joinToString(" ") { "${it.key}=${it.value}" }
                DiagLog.i(tag, if (featurePairs.isEmpty()) "Received head unit feature config" else "Received head unit feature config | $featurePairs")
                when (features["CONTENT_ENCRYPTION"]) {
                    1 -> {
                        DiagLog.i(tag, "Head unit requires content encryption; requesting RSA public key")
                        startEncryption()
                    }
                    0 -> {
                        encryptProbe?.cancel()
                        DiagLog.i(tag, "Head unit has content encryption disabled; continuing in plaintext")
                    }
                    null -> if (features.isNotEmpty()) {
                        encryptProbe?.cancel()
                        DiagLog.i(tag, "Head unit did not ask for content encryption; continuing in plaintext")
                    }
                    else -> Unit
                }
            }
            CarLifeProtocol.CMD_HU_RSA_PUBLIC_KEY_RESPONSE -> {
                if (crypto.active) return
                val pub = ProtoReader(c.payload).string(1) ?: ""
                val request = crypto.aesKeyRequest(pub)
                if (request == null) {
                    DiagLog.e(tag, "Head unit RSA public key is unusable; staying in plaintext | keyChars=${pub.length}")
                } else {
                    crypto.armIncoming()
                    if (cmd(CarLifeProtocol.CMD_MD_AES_KEY_SEND_REQUEST, ProtoWriter().string(1, request).toByteArray())) {
                        DiagLog.i(tag, "Sent RSA-wrapped AES session key to head unit")
                    } else {
                        crypto.reset()
                    }
                }
            }
            CarLifeProtocol.CMD_HU_AES_REC_RESPONSE -> {
                if (crypto.enableOutgoing()) {
                    cmd(CarLifeProtocol.CMD_MD_ENCRYPT_READY)
                    DiagLog.i(tag, "Head unit confirmed AES key; content encryption is now active")
                } else {
                    DiagLog.w(tag, "Ignored unexpected AES acknowledgement because no session key is pending")
                }
            }
            CarLifeProtocol.CMD_HU_BT_PAIR_INFO -> {
                val r = ProtoReader(c.payload)
                DiagLog.i(tag, "Received head unit Bluetooth pair info; sending mobile device pair info | status=${r.int(7, -1)} addr=${r.string(1) ?: "none"} name=${r.string(6) ?: "none"}")
                cmd(CarLifeProtocol.CMD_MD_BT_PAIR_INFO, btPairInfo(1))
            }
            CarLifeProtocol.CMD_VIDEO_ENCODER_INIT -> onVideoInit(ProtoReader(c.payload))
            CarLifeProtocol.CMD_VIDEO_ENCODER_START -> {
                val mode = feed.start()
                projecting = true
                aaMusic.ready(true)
                if (streamStartedAt == 0L) streamStartedAt = android.os.SystemClock.elapsedRealtime()
                frames = 0
                _state.value = State.Projecting(link.name, width, height, fps, streamWidth, streamHeight)
                startVideoTimer()
                if (mode == VideoFeed.Mode.RESUMING) onVideoBack?.invoke()
                DiagLog.i(tag, when (mode) {
                    VideoFeed.Mode.STARTING -> "Started video projection to head unit | mode=$mode size=${streamWidth}x$streamHeight fps=$fps"
                    VideoFeed.Mode.RESUMING -> "Resumed video projection to head unit; sending next keyframe | mode=$mode size=${streamWidth}x$streamHeight fps=$fps"
                    else -> "Head unit sent video start while projection was already running | mode=$mode size=${streamWidth}x$streamHeight fps=$fps"
                })
                onProjectionShown?.invoke()
            }
            CarLifeProtocol.CMD_VIDEO_ENCODER_PAUSE -> {
                feed.pause()
                projecting = false
                synchronized(this) { healthySince = null; profileSince = null }
                _state.value = State.Negotiated(link.name, width, height, fps, streamWidth, streamHeight)
                DiagLog.i(tag, "Head unit paused video projection; keeping encoder ready")
            }
            CarLifeProtocol.CMD_VIDEO_ENCODER_RESET -> {
                DiagLog.i(tag, "Head unit requested video reset; resending codec config and keyframe")
                feed.resendConfig()
                onNeedKeyframe?.invoke()
            }
            CarLifeProtocol.CMD_VIDEO_ENCODER_FRAME_RATE_CHANGE -> {
                val asked = ProtoReader(c.payload).int(1, -1)
                val f = VideoPlans.rateChange(asked, prefs.videoFps, prefs.videoMinFps, fps)
                if (f == null) {
                    DiagLog.i(tag, "Ignored unsupported frame rate request from head unit (only 3..30 fps supported) | requestedFps=$asked currentFps=$fps")
                    return
                }
                carAskedRate = true
                if (asked < VideoPlans.LOWEST_PACE && f == fps) {
                    DiagLog.i(tag, "Head unit requested low frame rate; keeping current pace (floor is ${VideoPlans.LOWEST_PACE} fps) | requestedFps=$asked appliedFps=$f currentFps=$fps")
                } else {
                    DiagLog.i(tag, "Head unit requested frame rate change${if (f != fps) "; updating encoder fps" else "; keeping current fps"} | requestedFps=$asked appliedFps=$f currentFps=$fps")
                }
                applyRate(f)
                cmd(CarLifeProtocol.CMD_VIDEO_ENCODER_FRAME_RATE_CHANGE_DONE, ProtoWriter().int32(1, asked).toByteArray())
            }
            CarLifeProtocol.CMD_STATISTIC_INFO -> {
                val r = ProtoReader(c.payload)
                val stats = r.fields.keys.joinToString(" ") { k -> "$k=${r.string(k) ?: r.int(k)}" }
                DiagLog.i(tag, if (stats.isEmpty()) "Received head unit statistics; requesting feature config" else "Received head unit statistics; requesting feature config | $stats")
                if (!newVehicle) cmd(CarLifeProtocol.CMD_MD_AUTHEN_RESULT, ProtoWriter().bool(1, true).toByteArray())
                // Ask the HU whether CONTENT_ENCRYPTION is required before video negotiation.
                cmd(CarLifeProtocol.CMD_MD_FEATURE_CONFIG_REQUEST)
            }
            CarLifeProtocol.CMD_HU_AUTHEN_REQUEST -> {
                val random = ProtoReader(c.payload).string(1) ?: ""
                val answer = if (CarLifeAuth.isV2(random)) {
                    CarLifeAuth.answer(random, Build.BRAND.orEmpty(), Build.MODEL.orEmpty(), Build.VERSION.SDK_INT.toString())
                } else null
                if (answer != null) DiagLog.i(tag, "Head unit sent CarLife 2.0 authentication challenge; answering with its verify code | random='$random' answer=$answer")
                else DiagLog.w(tag, "Head unit sent authentication challenge; replying best-effort | random='$random'")
                cmd(CarLifeProtocol.CMD_MD_AUTHEN_RESPONSE, ProtoWriter().string(1, answer ?: random).toByteArray())
            }
            CarLifeProtocol.CMD_HU_AUTHEN_RESULT -> {
                val passed = ProtoReader(c.payload).bool(1)
                DiagLog.i(tag, "Received head unit authentication result | passed=$passed")
                if (passed && newVehicle) {
                    cmd(CarLifeProtocol.CMD_MD_AUTHEN_RESULT, ProtoWriter().bool(1, true).toByteArray())
                    DiagLog.i(tag, "Sent the phone's authentication result to head unit | passed=true")
                }
            }
            CarLifeProtocol.CMD_GO_TO_FOREGROUND -> {
                val mode = feed.start()
                if (mode == VideoFeed.Mode.OFF) {
                    DiagLog.i(tag, "Ignored foreground request from head unit because video encoder is not initialized yet")
                    return
                }
                projecting = true
                aaMusic.ready(true)
                if (streamStartedAt == 0L) streamStartedAt = android.os.SystemClock.elapsedRealtime()
                _state.value = State.Projecting(link.name, width, height, fps, streamWidth, streamHeight)
                startVideoTimer()
                if (mode == VideoFeed.Mode.RESUMING) onVideoBack?.invoke()
                onNeedKeyframe?.invoke()
                cmd(CarLifeProtocol.CMD_FOREGROUND)
                DiagLog.i(tag, "Head unit brought CarLife to foreground; resumed projection | mode=$mode size=${streamWidth}x$streamHeight fps=$fps")
                onProjectionShown?.invoke()
            }
            CarLifeProtocol.CMD_LAUNCH_MODE_NORMAL -> {
                media.launchedAgain()
            }
            CarLifeProtocol.CMD_LAUNCH_MODE_PHONE,
            CarLifeProtocol.CMD_LAUNCH_MODE_MAP,
            CarLifeProtocol.CMD_LAUNCH_MODE_MUSIC -> Unit
            CarLifeProtocol.CMD_PAUSE_MEDIA -> {
                DiagLog.i(tag, "Head unit requested media playback pause")
                onPauseMedia?.invoke()
            }
            CarLifeProtocol.CMD_MODULE_CONTROL -> onModuleControl(ProtoReader(c.payload), c.payload)
            CarLifeProtocol.CMD_CARLIFE_DATA_SUBSCRIBE -> {
                val reply = subscribeDone(c.payload)
                cmd(CarLifeProtocol.CMD_CARLIFE_DATA_SUBSCRIBE_DONE, reply)
                val requested = ProtoReader(c.payload).messages(2).map { it.int(1, 0) }
                val decoded = requested.joinToString(",") { "$it(${subscribeDataName(it)})" }.ifEmpty { "none" }
                DiagLog.i(tag, "Head unit requested phone data subscription; offering navigation and song info | requested=$decoded")
            }
            CarLifeProtocol.CMD_CARLIFE_DATA_SUBSCRIBE_START, CarLifeProtocol.CMD_CARLIFE_DATA_SUBSCRIBE_STOP -> {
                val on = c.serviceId == CarLifeProtocol.CMD_CARLIFE_DATA_SUBSCRIBE_START
                if (ProtoReader(c.payload).messages(2).any { it.int(1, -1) == SUBSCRIBE_MUSIC }) {
                    aaMusic.subscribe(on)
                    DiagLog.i(tag, "Head unit ${if (on) "started" else "stopped"} song info subscription | module=$SUBSCRIBE_MUSIC(music) subscribed=$on")
                }
                if (ProtoReader(c.payload).messages(2).any { it.int(1, -1) == SUBSCRIBE_NAVIGATION }) {
                    navigation.subscribe(on)
                    DiagLog.i(tag, "Head unit ${if (on) "started" else "stopped"} instrument cluster navigation subscription | module=$SUBSCRIBE_NAVIGATION(navigation) subscribed=$on")
                }
            }
            CarLifeProtocol.CMD_HU_GEAR_INFO -> {
                val g = ProtoReader(c.payload).int(1, -1)
                if (g != gear) {
                    gear = g
                    DiagLog.d(tag, "Head unit reported gear change | gear=$g(${gearName(g)})")
                    onGear?.invoke(g)
                }
            }
            CarLifeProtocol.CMD_VEHICLE_FOREGROUND -> {
                DiagLog.i(tag, "Head unit switched CarLife to foreground${if (feed.mode == VideoFeed.Mode.PAUSED) "; resuming paused projection" else ""}")
                if (feed.mode == VideoFeed.Mode.PAUSED) {
                    val mode = feed.start()
                    projecting = true
                    aaMusic.ready(true)
                    _state.value = State.Projecting(link.name, width, height, fps, streamWidth, streamHeight)
                    startVideoTimer()
                    if (mode == VideoFeed.Mode.RESUMING) onVideoBack?.invoke()
                    onNeedKeyframe?.invoke()
                }
                onProjectionShown?.invoke()
            }
            CarLifeProtocol.CMD_VEHICLE_BACKGROUND -> DiagLog.i(tag, "Head unit moved CarLife to background")
            CarLifeProtocol.CMD_CAR_VELOCITY -> {
                val ok = CarLifeCarSensors.onSpeed(c.payload)
                carSpeedPackets++
                // Log on the first 3 packets and powers of two to verify flow without flooding logs.
                if (carSpeedPackets <= 3L || carSpeedPackets and (carSpeedPackets - 1L) == 0L)
                    DiagLog.d(tag, "Received Baidu vehicle speed telemetry | frames=$carSpeedPackets bytes=${c.payload.size} parsed=$ok")
            }
            CarLifeProtocol.CMD_CAR_GPS -> {
                val ok = CarLifeCarSensors.onGps(c.payload)
                carGpsPackets++
                if (carGpsPackets <= 3L || carGpsPackets and (carGpsPackets - 1L) == 0L)
                    DiagLog.d(tag, "Received Baidu vehicle GPS telemetry | frames=$carGpsPackets bytes=${c.payload.size} parsed=$ok")
            }
            CarLifeProtocol.CMD_CAR_GYROSCOPE, CarLifeProtocol.CMD_CAR_ACCELERATION,
            CarLifeProtocol.CMD_CAR_OIL, CarLifeProtocol.CMD_ERROR_CODE, CarLifeProtocol.CMD_BT_HFP_INDICATION,
            CarLifeProtocol.CMD_BT_HFP_CONNECTION, CarLifeProtocol.CMD_BT_HFP_RESPONSE, CarLifeProtocol.CMD_BT_HFP_STATUS_RESPONSE,
            CarLifeProtocol.CMD_BT_START_IDENTIFY_REQ, CarLifeProtocol.CMD_VIDEO_ENCODER_JPEG -> Unit
            else -> DiagLog.w(tag, "Received unhandled command from head unit; ignoring | service=${CarLifeProtocol.name(c.serviceId)} bytes=${c.payload.size}")
        }
    }

    /** Completes protocol version matching and sends initial screen, device info, and module status. */
    private fun onProtocolVersion(r: ProtoReader) {
        val major = r.int(1)
        val minor = r.int(2)
        if (matched) {
            DiagLog.i(tag, "Head unit repeated protocol version after match; ignoring | version=$major.$minor")
            return
        }
        newVehicle = VideoPlans.newVehicle(major, minor)
        media.forget()
        media.oldVehicle = !newVehicle
        DiagLog.i(tag, "Matched CarLife protocol version with head unit | version=$major.$minor newVehicle=$newVehicle")
        cmd(CarLifeProtocol.CMD_PROTOCOL_VERSION_MATCH_STATUS, ProtoWriter().int32(1, 1).toByteArray())
        matched = true
        openVoiceOutput()
        initSeen = false
        carAskedRate = false
        streamStartedAt = 0L
        musicStartSeen = false
        musicEndSeen = false
        if (_state.value == State.Idle) _state.value = State.Linked(link.name)
        cmd(CarLifeProtocol.CMD_FOREGROUND)
        screenState()
        cmd(CarLifeProtocol.CMD_MD_INFO, deviceInfo())
        scope.launch {
            delay(500)
            if (matched) cmd(CarLifeProtocol.CMD_MODULE_STATUS, moduleStatus())
        }
        armEncryptProbe()
    }

    /** Negotiates the video plan (restoring any saved profile for this vehicle/settings) and configures the encoder. */
    private fun onVideoInit(r: ProtoReader) {
        initSeen = true
        encryptProbe?.cancel()
        val carW = r.int(1, 0)
        val carH = r.int(2, 0)
        val asked = r.int(3, 0)
        val request = Triple(carW, carH, asked)
        if (videoReady && videoRequest == request) {
            DiagLog.i(tag, "Head unit repeated matching video init; keeping current encoder config | carScreen=${carW}x$carH stream=${streamWidth}x$streamHeight fps=$fps")
            cmd(CarLifeProtocol.CMD_VIDEO_ENCODER_INIT_DONE, encoderInfo(streamWidth, streamHeight, fps))
            return
        }
        videoReady = false
        videoTimer?.cancel()
        videoTimer = null
        projecting = false
        aaMusic.ready(false)
        carAskedRate = false
        streamStartedAt = 0L
        val candidate = VideoPlans.plan(
            carW, carH, asked, newVehicle,
            prefs.videoSize, prefs.videoWidth, prefs.videoHeight,
            prefs.videoFps, prefs.videoMinFps, prefs.videoBitrate, prefs.videoQpFloor,
            if (fullRateStart) VideoPlans.UNASKED_FPS else VideoPlans.START_FPS
        )
        clearStreamHealth()
        val generation = prefs.videoProfileGeneration
        val settingsKey = prefs.videoSettingsKey
        val carKey = "${prefs.carBtAddress}:${link.name}:$newVehicle"
        val restored = prefs.savedVideoProfile?.resume(candidate, settingsKey, carKey, asked)
        val plan = restored ?: candidate
        if (restored != null) carAskedRate = true
        width = plan.contentWidth
        height = plan.contentHeight
        streamWidth = plan.streamWidth
        streamHeight = plan.streamHeight
        fps = plan.fps
        levelFps = maxOf(plan.fps, asked, LEVEL_FPS)
        levelBitrate = plan.bitrate
        DiagLog.i(tag, "Negotiated video stream configuration | carScreen=${carW}x$carH stream=${streamWidth}x$streamHeight content=${width}x$height fps=$fps bitrateKbps=${plan.bitrate / 1000} requestedFps=$asked restored=${restored != null}")
        feed.open()
        onVideoConfig?.invoke(plan)
        videoRequest = request
        videoReady = true
        if (onVideoConfig != null) {
            synchronized(this) {
                videoProfileGeneration = generation
                videoProfile = VideoProfile(plan, settingsKey, carKey,
                    prefs.videoSize != VideoPlans.SIZE_CUSTOM, prefs.videoFps == 0)
            }
        }
        // Echo the HU's requested fps in INIT_DONE while starting actual capture at plan.fps.
        cmd(CarLifeProtocol.CMD_VIDEO_ENCODER_INIT_DONE, encoderInfo(streamWidth, streamHeight, asked))
        cmd(CarLifeProtocol.CMD_FOREGROUND)
        _state.value = State.Negotiated(link.name, width, height, fps, streamWidth, streamHeight)
    }

    /** Handles head-unit module requests (voice assistant trigger and music play/pause toggles). */
    private fun onModuleControl(r: ProtoReader, raw: ByteArray) {
        val module = r.int(1, -1)
        val status = r.int(2, -1)
        val moduleLabel = moduleName(module)
        val statusLabel = moduleStatusName(module, status)
        val now = System.currentTimeMillis()
        val loud = now - musicAskAt > 4000
        if (loud) {
            musicAskAt = now
            DiagLog.rx(tag, CarLifeProtocol.name(CarLifeProtocol.CMD_MODULE_CONTROL), raw)
        }
        if (module == CarLifeProtocol.MODULE_VR && status == 1) {
            DiagLog.i(tag, "Head unit requested voice assistant via MODULE_VR; triggering voice key | module=$module($moduleLabel) status=$status($statusLabel)")
            onHardKey?.invoke(84)
            return
        }
        if (module != CarLifeProtocol.MODULE_MUSIC || (status != 0 && status != 1)) {
            if (loud || module != CarLifeProtocol.MODULE_MUSIC) {
                DiagLog.i(tag, "Received head unit module control; no action needed | module=$module($moduleLabel) status=$status($statusLabel)")
            }
            return
        }
        // Head units emit initial MODULE_MUSIC status=1/0 during session setup; ignore the first pair
        // so FT does not spuriously toggle playback right after connecting.
        if (status == 1 && !musicStartSeen) {
            musicStartSeen = true
            if (loud) DiagLog.i(tag, "Ignored initial head unit music control during setup | module=$module($moduleLabel) status=$status($statusLabel)")
            return
        }
        if (status == 0 && !musicEndSeen) {
            musicEndSeen = true
            if (loud) DiagLog.i(tag, "Ignored initial head unit music control during setup | module=$module($moduleLabel) status=$status($statusLabel)")
            return
        }
        if (loud) {
            DiagLog.i(tag, "Head unit requested music ${if (status == 1) "playback" else "pause"} | module=$module($moduleLabel) status=$status($statusLabel)")
        }
        onMusicControl?.invoke(status == 1)
    }

    /** Translates `CH_CTRL` touch actions, synthesized tap/long-press gestures, and hardware keys. */
    private fun handleCtrl(c: CarLifeFraming.Cmd) {
        when (c.serviceId) {
            CarLifeProtocol.TOUCH_ACTION -> {
                val r = ProtoReader(c.payload)
                val raw = r.int(1, -1)
                val x = r.int(2, -1)
                val y = r.int(3, -1)
                val px = r.int(4, 0)
                val py = r.int(5, 0)
                if (raw < 0 || x < 0 || y < 0) return
                // Low byte carries the Android MotionEvent action; bits 8..15 carry pointer index.
                val action = raw and 0xFF
                val index = (raw shr 8) and 0xFF
                val second = px != 0 || py != 0
                when (action) {
                    CarTouch.DOWN, CarTouch.UP, CarTouch.MOVE, CarTouch.CANCEL ->
                        touch(CarTouch(action, x, y, if (second) px else -1, if (second) py else -1))
                    CarTouch.POINTER_DOWN -> touch(CarTouch(action, x, y, if (second) px else -1, if (second) py else -1, 1))
                    CarTouch.POINTER_UP -> touch(CarTouch(action, x, y, if (second) px else -1, if (second) py else -1, index))
                    else -> oddTouch("touch action $raw")
                }
            }
            CarLifeProtocol.TOUCH_DOWN -> point(c.payload) { x, y -> touch(CarTouch(CarTouch.DOWN, x, y)) }
            CarLifeProtocol.TOUCH_UP -> point(c.payload) { x, y -> touch(CarTouch(CarTouch.UP, x, y)) }
            CarLifeProtocol.TOUCH_MOVE -> point(c.payload) { x, y -> touch(CarTouch(CarTouch.MOVE, x, y)) }
            CarLifeProtocol.TOUCH_SINGLE_CLICK -> point(c.payload) { x, y ->
                touch(CarTouch(CarTouch.DOWN, x, y))
                touch(CarTouch(CarTouch.UP, x, y))
            }
            CarLifeProtocol.TOUCH_DOUBLE_CLICK -> point(c.payload) { x, y ->
                touch(CarTouch(CarTouch.DOWN, x, y))
                touch(CarTouch(CarTouch.UP, x, y))
                scope.launch {
                    delay(DOUBLE_TAP_GAP_MS)
                    touch(CarTouch(CarTouch.DOWN, x, y))
                    touch(CarTouch(CarTouch.UP, x, y))
                }
            }
            CarLifeProtocol.TOUCH_LONG_PRESS -> point(c.payload) { x, y ->
                touch(CarTouch(CarTouch.DOWN, x, y))
                scope.launch {
                    delay(LONG_PRESS_MS)
                    touch(CarTouch(CarTouch.UP, x, y))
                }
            }
            CarLifeProtocol.TOUCH_POINTER_DOWN -> point(c.payload) { x, y -> touch(CarTouch(CarTouch.POINTER_DOWN, x, y, -1, -1, 1)) }
            CarLifeProtocol.TOUCH_POINTER_UP -> point(c.payload) { x, y -> touch(CarTouch(CarTouch.POINTER_UP, x, y, -1, -1, 0)) }
            CarLifeProtocol.TOUCH_OTHERPOINTER_UP -> point(c.payload) { x, y -> touch(CarTouch(CarTouch.POINTER_UP, x, y, -1, -1, 1)) }
            CarLifeProtocol.TOUCH_UI_ACTION_BEGIN -> Unit
            CarLifeProtocol.CAR_HARD_KEY_CODE -> {
                val r2 = ProtoReader(c.payload)
                val key = r2.int(1, -1)
                DiagLog.i(tag, "Received steering wheel / hardware key from head unit | key=$key(${hardKeyName(key)}) payload=${c.payload.joinToString("") { b -> "%02X".format(b) }}")
                when (key) {
                    CarLifeProtocol.KEYCODE_VR_START -> onHardKey?.invoke(84)
                    CarLifeProtocol.KEYCODE_VR_STOP -> Unit // Release must not toggle the assistant again.
                    else -> if (key >= 0) onHardKey?.invoke(key)
                }
            }
            else -> {
                DiagLog.d(tag, "Received unhandled control channel message | service=${CarLifeProtocol.name(c.serviceId)} bytes=${c.payload.size}")
                DiagLog.rx(tag, "ctrl ${CarLifeProtocol.name(c.serviceId)}", c.payload)
            }
        }
    }

    private inline fun point(payload: ByteArray, use: (Int, Int) -> Unit) {
        val r = ProtoReader(payload)
        val x = r.int(1, -1)
        val y = r.int(2, -1)
        if (x >= 0 && y >= 0) use(x, y)
    }

    private fun touch(t: CarTouch) {
        onTouch?.invoke(t)
    }

    private fun oddTouch(what: String) {
        val now = System.currentTimeMillis()
        if (now - oddTouchAt < 10_000) return
        oddTouchAt = now
        DiagLog.i(tag, "Ignored unrecognized touch input from head unit | detail=\"$what\"")
    }

    /** Polls the video feed for idle heartbeats, missing resume keyframes, and unasked frame-rate ramp-up. */
    private fun startVideoTimer() {
        if (videoTimer?.isActive == true) return
        videoTimer = scope.launch(Dispatchers.IO) {
            queuedAudioMs?.let { backlog ->
                launch {
                    while (isActive) {
                        delay(100L)
                        checkStreamHealth(android.os.SystemClock.elapsedRealtime(), backlog())
                    }
                }
            }
            while (isActive) {
                delay(VIDEO_POLL_MS)
                feed.idle((QUIET_FRAMES * 1000L / fps.coerceIn(1, 60)).coerceAtMost(HEARTBEAT_CAP_MS))
                if (feed.needsKey()) {
                    DiagLog.i(tag, "No keyframe arrived after projection resume; requesting keyframe from encoder")
                    onNeedKeyframe?.invoke()
                }
                unaskedRate()
            }
        }
    }

    @Synchronized
    private fun clearStreamHealth() {
        videoProfile = null
        savedProfile = null
        reducedBitrate = false
        healthySince = null
        profileSince = null
    }

    @Synchronized
    internal fun checkStreamHealth(now: Long, queuedMs: Int) {
        val profile = videoProfile ?: return
        if (!projecting || queuedMs > 80) {
            healthySince = null
            profileSince = null
            if (projecting && queuedMs >= 200 && !reducedBitrate && link.name == "WiFi") {
                reducedBitrate = true
                val target = (profile.plan.bitrate / 3).coerceAtLeast(1)
                onVideoBitrate?.invoke(target)
                DiagLog.i(tag, "Reduced video bitrate for queued audio | queuedMs=$queuedMs bitrate=$target")
            }
            return
        }
        if (reducedBitrate) {
            val since = healthySince ?: now.also { healthySince = it }
            if (now - since < 20_000L) return
            reducedBitrate = false
            onVideoBitrate?.invoke(profile.plan.bitrate)
            DiagLog.i(tag, "Restored video bitrate after audio queue drained | bitrate=${profile.plan.bitrate}")
        }
        val since = profileSince ?: now.also { profileSince = it }
        if (now - since >= 20_000L && profile != savedProfile) {
            prefs.saveVideoProfile(profile, videoProfileGeneration)
            savedProfile = profile
        }
    }

    private fun startNavWatchdog() {
        if (navWatchdog?.isActive == true) return
        navWatchdog = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(1000L)
                navigation.checkStale()
            }
        }
    }

    /** Steps up from the conservative startup frame rate once [VideoPlans.UNASKED_AFTER_MS] elapses without a HU rate request. */
    private fun unaskedRate() {
        if (carAskedRate || !projecting || streamStartedAt == 0L) return
        if (android.os.SystemClock.elapsedRealtime() - streamStartedAt < VideoPlans.UNASKED_AFTER_MS) return
        carAskedRate = true
        val f = VideoPlans.unaskedRate(prefs.videoFps, prefs.videoMinFps, fps) ?: return
        DiagLog.i(tag, "Head unit did not request a frame rate; ramping encoder up | fromFps=$fps toFps=$f")
        applyRate(f)
    }

    private fun applyRate(f: Int) {
        if (f == fps) return
        fps = f
        onFrameRate?.invoke(f)
        synchronized(this) {
            videoProfile = videoProfile?.let { it.copy(plan = it.plan.copy(fps = f)) }
            profileSince = null
        }
        when (val st = _state.value) {
            is State.Projecting -> _state.value = st.copy(fps = f)
            is State.Negotiated -> _state.value = st.copy(fps = f)
            else -> Unit
        }
    }

    private fun screenState() {
        val pm = context.getSystemService(PowerManager::class.java)
        if (pm?.isInteractive == true) cmd(CarLifeProtocol.CMD_SCREEN_ON)
        watchScreen()
    }

    private fun watchScreen() {
        if (screenWatch != null) return
        val r = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (!matched) return
                when (i.action) {
                    Intent.ACTION_SCREEN_ON -> cmd(CarLifeProtocol.CMD_SCREEN_ON)
                    Intent.ACTION_USER_PRESENT -> {
                        DiagLog.i(tag, "Phone screen unlocked; notifying head unit")
                        cmd(CarLifeProtocol.CMD_SCREEN_USERPRESENT)
                    }
                    Intent.ACTION_SCREEN_OFF -> DiagLog.i(tag, "Phone screen turned off")
                }
            }
        }
        val f = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(r, f, Context.RECEIVER_NOT_EXPORTED) else context.registerReceiver(r, f)
            screenWatch = r
        }.onFailure { DiagLog.w(tag, "Could not register phone screen state receiver | ${errorSummary(it)}") }
    }

    private fun unwatchScreen() {
        val r = screenWatch ?: return
        screenWatch = null
        runCatching { context.unregisterReceiver(r) }
    }

    private fun startEncryption() {
        if (crypto.started) return
        crypto.started = true
        encryptProbe?.cancel()
        cmd(CarLifeProtocol.CMD_MD_RSA_PUBLIC_KEY_REQUEST)
    }

    /**
     * Some head units require content encryption without sending feature config or video init first.
     * Proactively requests the HU's RSA key if video init has not arrived within 2.5 seconds of match.
     */
    private fun armEncryptProbe() {
        encryptProbe?.cancel()
        encryptProbe = scope.launch {
            delay(2500)
            if (matched && !initSeen && !crypto.started) {
                DiagLog.w(tag, "Head unit did not send VIDEO_ENCODER_INIT after protocol match; probing content encryption")
                startEncryption()
            }
        }
    }

    private fun btPairInfo(status: Int): ByteArray {
        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        @android.annotation.SuppressLint("MissingPermission")
        val address = try {
            if (context.checkSelfPermission("android.permission.LOCAL_MAC_ADDRESS") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                adapter?.address.orEmpty()
            } else {
                ""
            }
        } catch (_: SecurityException) {
            ""
        }
        val name = try {
            adapter?.name.orEmpty()
        } catch (_: SecurityException) {
            ""
        }.ifBlank { prefs.carName }
        return ProtoWriter()
            .string(1, address)
            .string(2, "")
            .string(5, "00001101-0000-1000-8000-00805F9B34FB")
            .string(6, name)
            .int32(7, status)
            .toByteArray()
    }

    private fun deviceInfo(): ByteArray {
        val abis = Build.SUPPORTED_ABIS
        val abi1 = abis.getOrNull(0) ?: "arm64-v8a"
        val abi2 = abis.getOrNull(1) ?: abi1
        val cid = runCatching { Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull() ?: "ft"
        return ProtoWriter()
            .string(1, "Android")
            .string(2, Build.BOARD)
            .string(3, Build.BOOTLOADER)
            .string(4, Build.BRAND)
            .string(5, abi1)
            .string(6, abi2)
            .string(7, Build.DEVICE)
            .string(8, Build.DISPLAY)
            .string(9, Build.FINGERPRINT)
            .string(10, Build.HARDWARE)
            .string(11, Build.HOST)
            .string(12, cid)
            .string(13, Build.MANUFACTURER)
            .string(14, Build.MODEL)
            .string(15, Build.PRODUCT)
            .string(16, "unknown")
            .string(17, Build.VERSION.CODENAME)
            .string(18, Build.VERSION.INCREMENTAL)
            .string(19, Build.VERSION.RELEASE)
            .string(20, Build.VERSION.SDK_INT.toString())
            .int32(21, Build.VERSION.SDK_INT)
            .string(22, prefs.carName)
            .toByteArray()
    }

    private fun moduleStatus(): ByteArray {
        val modules = listOf(
            CarLifeProtocol.MODULE_PHONE to 0,
            CarLifeProtocol.MODULE_NAVI to if (navigation.active) 1 else 0,
            CarLifeProtocol.MODULE_MUSIC to if (media.open) 1 else 0,
            CarLifeProtocol.MODULE_VR to 0,
            CarLifeProtocol.MODULE_MIC to 0
        )
        val w = ProtoWriter().int32(1, modules.size)
        for ((id, st) in modules) w.message(2, ProtoWriter().int32(1, id).int32(2, st))
        return w.toByteArray()
    }

    private fun errorSummary(t: Throwable): String =
        "error=${t.javaClass.simpleName} message=${t.message ?: "none"}"

    private fun navActionName(action: Int): String = when (action) {
        1 -> "start"
        2 -> "update"
        3 -> "stop"
        else -> "unknown"
    }

    private fun subscribeDataName(id: Int): String = when (id) {
        SUBSCRIBE_NAVIGATION -> "navigation"
        SUBSCRIBE_MUSIC -> "music"
        else -> "unknown"
    }

    private fun gearName(gear: Int): String = when (gear) {
        1 -> "neutral"
        2 -> "park"
        3 -> "drive"
        4 -> "low"
        5 -> "reverse"
        else -> "unknown"
    }

    private fun moduleName(module: Int): String = when (module) {
        CarLifeProtocol.MODULE_PHONE -> "PHONE"
        CarLifeProtocol.MODULE_NAVI -> "NAVI"
        CarLifeProtocol.MODULE_MUSIC -> "MUSIC"
        CarLifeProtocol.MODULE_VR -> "VR"
        CarLifeProtocol.MODULE_MIC -> "MIC"
        else -> "unknown"
    }

    private fun moduleStatusName(module: Int, status: Int): String = when {
        module == CarLifeProtocol.MODULE_MUSIC && status == 1 -> "play"
        module == CarLifeProtocol.MODULE_MUSIC && status == 0 -> "pause"
        status == 1 -> "on"
        status == 0 -> "off"
        else -> "unknown"
    }

    private fun hardKeyName(code: Int): String = when (code) {
        3 -> "home"
        4 -> "back"
        14, 79, 85 -> "play/pause"
        15, 88 -> "prev"
        16, 87 -> "next"
        CarLifeProtocol.KEYCODE_VR_START -> "voice start"
        CarLifeProtocol.KEYCODE_VR_STOP -> "voice stop"
        84, 219, 231 -> "voice"
        126 -> "play"
        127 -> "pause"
        else -> "unknown"
    }
}
