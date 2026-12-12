package app.ft.carlife
import app.ft.media.Track
import app.ft.media.MediaLibrary
import android.annotation.SuppressLint

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.view.WindowManager
import app.ft.R
import app.ft.FTApp
import app.ft.core.CarCallRoute
import app.ft.core.MusicBufferHistory
import app.ft.core.MusicBufferPeak
import app.ft.core.Prefs
import app.ft.core.CarConnection
import app.ft.core.ServiceLaunches
import app.ft.FTTouchService
import app.ft.MainActivity
import app.ft.ShareActivity
import app.ft.aa.AaKeep
import app.ft.aa.AaInstaller
import app.ft.aa.AaTouchViewport
import app.ft.aa.AaTouchGestureViewport
import app.ft.aa.AaHeadUnitService
import app.ft.aa.AaSession
import app.ft.aa.AaVideoFocus
import app.ft.core.CarAssistantPanel
import app.ft.core.CarVoiceAssistant
import app.ft.core.CarAudioBus
import app.ft.core.CarBluetoothReconnect
import app.ft.core.DiagLog
import app.ft.core.CarProtocol
import app.ft.supercast.SuperCast
import app.ft.core.DiagSnapshot
import app.ft.core.Root
import app.ft.core.RootPrep
import app.ft.media.CarPlayer
import app.ft.projection.CarDisplay
import app.ft.projection.AudioCapture
import app.ft.projection.CarTouchZones
import app.ft.projection.MirrorSink
import app.ft.projection.PhoneMirror
import app.ft.projection.VideoPlan
import app.ft.projection.VideoPlans
import app.ft.ui.car.CarScreen
import app.ft.ui.theme.CarTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import app.ft.aa.AaConnectionPreparation
import app.ft.core.ConnectionPreparation
import app.ft.core.Lang
import kotlinx.coroutines.flow.drop

/**
 * Immutable snapshot of [CarLifeService]'s connection, projection, audio, and UI state.
 */
data class CarState(
    val aaPreparation: AaConnectionPreparation.Status? = null,
    val running: Boolean = false,
    val direct: Boolean = false,
    val link: String = "",
    val session: CarLifeSession.State = CarLifeSession.State.Idle,
    val video: VideoPlan? = null,
    val listening: Boolean = false,
    val aaOverlay: Boolean = false,
    val mirroring: Boolean = false,
    val mirrorPackage: String = "",
    val ip: String? = null,
    val btCar: String? = null,
    val carWifi: String? = null,
    val wifiDirect: Boolean = false,
    val carWifiRecoveryNeeded: Boolean = false,
    val joinTimedOutSeconds: Int = 0,
    val beacon: Boolean = false,
    val step: String = "",
    val refused: Int = 0,
    val waitingForShare: Boolean = false,
    val shareForSound: Boolean = false,
    val notice: Int = 0,
    val usb: Boolean = false,
    val blocked: Int = 0,
    val hotspotClients: List<String>? = null,
    val localHotspot: CarLifeHotspotStatus = CarLifeHotspotStatus.IDLE
) {
    // Only evidence from this connection attempt counts; saved identity and HFP do not.
    val carFound: Boolean
        get() = !btCar.isNullOrBlank() || !carWifi.isNullOrBlank() ||
            wifiDirect || session !is CarLifeSession.State.Idle

    /** Updates the status [step] only if no stronger car connection evidence is already present. */
    fun withBluetoothStep(text: String): CarState =
        if (carFound) this else copy(step = text)

    /** Records or clears the active Bluetooth caller [name] and updates the status step while idle. */
    fun withBluetoothCar(name: String?): CarState = copy(
        btCar = name,
        carWifi = if (name != null) null else carWifi,
        step = if (name != null && !wifiDirect && session is CarLifeSession.State.Idle)
            "'$name' called over bluetooth" else step
    )

    // Closing SPP alone is normal during P2P setup. Expire its WiFi announcement
    // only when the wireless attempt ends. Live BT/group/session evidence remains.
    fun withWirelessAttemptEnded(): CarState {
        val current = copy(carWifi = null)
        return if (!current.carFound) current.copy(step = "Waiting for the car to call over bluetooth") else current
    }

    /** Transitions [session] and [link] and derives the corresponding user-facing [step]. */
    fun withSessionState(state: CarLifeSession.State, via: String): CarState = copy(
        link = via,
        session = state,
        carWifiRecoveryNeeded = carWifiRecoveryNeeded && state is CarLifeSession.State.Idle,
        refused = if (state !is CarLifeSession.State.Idle) 0 else refused,
        step = when (state) {
            is CarLifeSession.State.Linked -> "CarLife connected via $via"
            is CarLifeSession.State.Negotiated -> "CarLife video configured via $via"
            is CarLifeSession.State.Projecting -> "CarLife projecting via $via"
            CarLifeSession.State.Idle -> if (session is CarLifeSession.State.Idle) step else when {
                wifiDirect -> "WiFi Direct connected"
                !btCar.isNullOrBlank() || !carWifi.isNullOrBlank() -> "Joining the car WiFi Direct"
                else -> "Waiting for the car to call over bluetooth"
            }
        }
    )
}

/**
 * Foreground service hosting the CarLife protocol lifecycle across Wi-Fi Direct + Bluetooth,
 * Hotspot, and USB AOA transports.
 *
 * Bridges CarLife's video/audio/input channels with FT's car UI ([CarDisplay]), phone mirroring
 * ([PhoneMirror]), local media playback ([CarPlayer]), voice assistant, gear-shift actions, and
 * embedded Android Auto projection ([AaHeadUnitService]).
 */
class CarLifeService : Service() {
    companion object {
        const val ACTION_WIFI = "app.ft.carlife.WIFI"
        const val ACTION_AUTO = "app.ft.carlife.AUTO"
        private const val EXTRA_HOTSPOT_PROFILE = "app.ft.carlife.HOTSPOT_PROFILE"
        const val ACTION_STOP = "app.ft.carlife.STOP"
        const val ACTION_AUDIO = "app.ft.carlife.AUDIO"
        const val ACTION_SHARE_DECLINED = "app.ft.carlife.SHARE_DECLINED"
        const val ACTION_USB = "app.ft.carlife.USB"
        private const val USB_PERMISSION = "app.ft.carlife.USB_PERMISSION"
        private val AA_KEYS = setOf(3, 4, 19, 20, 21, 22, 23, 84, 85, 86, 87, 88, 126, 127)
        private val MEDIA_KEYS = setOf(85, 87, 88, 126, 127)
        private const val CHANNEL = "ft_carlife"
        private const val NOTIFICATION_ID = 41
        private const val VOICE_START = 0
        private const val VOICE_DATA = 1
        private const val VOICE_END = 2
        private const val VOICE_BACKLOG_BYTES = 64_000L
        private const val SOUND_BYTES_PER_SECOND = 192_000
        private const val CATCH_UP_AFTER = SOUND_BYTES_PER_SECOND * 15 / 100
        private const val QUIET_LEVEL = 300
        private const val SOUND_REPORT_MS = 10_000L
        private const val GOODBYE_WAIT_MS = 300L
        private const val USB_QUICK_END_MS = 5_000L
        private const val USB_QUIET_MS = 10_000L
        private const val TEST_CABLE_PORT = 7300
        private const val SOUND_DRAIN_MS = 2_000L
        private const val BESIDE_SLOP = 24f
        private const val GEAR_SETTLE_MS = 1_500L
        private const val GEAR_HOLD_MS = 700L
        private const val GEAR_RETURN_RETRY_MS = 1_000L
        private const val GEAR_RETURN_ATTEMPTS = 3
        private const val GEAR_LOOK_MS = 1_500L
        private const val GEAR_VOLUME_HOLD_MS = 4_000L

        private val _state = MutableStateFlow(CarState())
        /** Observable snapshot of CarLife connection and projection state. */
        val state: StateFlow<CarState> = _state
        private val _screenKeys = MutableSharedFlow<Int>(extraBufferCapacity = 8)
        /** Hard keys routed to FT's Compose car UI (`CarScreen`). */
        val screenKeys: SharedFlow<Int> = _screenKeys
        private val _openView = MutableSharedFlow<String>(extraBufferCapacity = 4)
        /** Navigation target emitted when `openOnConnect` points to an internal FT screen. */
        val openView: SharedFlow<String> = _openView
        @Volatile private var instance: CarLifeService? = null
        private val launches = ServiceLaunches()
        /** True while the service is running or has an in-flight `startForegroundService` launch. */
        val isBusy: Boolean get() = instance != null || launches.hasPending

        internal fun refreshBluetoothReconnect() {
            instance?.bluetoothReconnect?.refresh()
        }

        fun startWifi(context: Context) = startAuto(context)

        /** Starts [CarLifeService] if the CarLife protocol and auto-connect are enabled. */
        fun startAuto(context: Context, startLocalHotspot: Boolean = false) {
            val prefs = FTApp.instance.prefs
            if (prefs.carProtocol != CarProtocol.CARLIFE) return
            if (!prefs.autoConnect) {
                DiagLog.i("CarLife", "Auto-connect is switched off, skipping CarLife service startup")
                return
            }
            send(context, ACTION_AUTO, foreground = true, hotspotProfile = prefs.profileId.takeIf { startLocalHotspot })
        }

        /** Enables auto-connect and starts CarLife discovery/listening. */
        fun switchOn(context: Context) {
            FTApp.instance.prefs.autoConnect = true
            startAuto(context)
        }

        /** Disables auto-connect and stops both CarLife and Android Auto head unit services. */
        fun switchOff(context: Context) {
            FTApp.instance.prefs.autoConnect = false
            DiagLog.i("CarLife", "Auto-connect switched off, stopping CarLife and Android Auto services")
            stop(context)
            AaHeadUnitService.stop(context)
        }

        /** Requests graceful teardown of the running [CarLifeService], if busy. */
        fun stop(context: Context) {
            if (!isBusy) return
            send(context, ACTION_STOP, foreground = false)
        }

        /** Hands an attached Android Open Accessory [accessory] to [CarLifeService] for USB projection. */
        fun useUsb(context: Context, accessory: android.hardware.usb.UsbAccessory) {
            if (FTApp.instance.prefs.carProtocol != CarProtocol.CARLIFE) return
            val intent = Intent(context, CarLifeService::class.java).setAction(ACTION_USB).putExtra(android.hardware.usb.UsbManager.EXTRA_ACCESSORY, accessory)
            launches.dispatch(intent)
            runCatching { context.startForegroundService(intent) }
                .onFailure {
                    launches.finished()
                    DiagLog.w("CarLife", "Android blocked starting CarLife service in background for USB accessory; open FT to connect | error=${it.javaClass.simpleName} message=${it.message ?: "none"}")
                }
        }

        private fun send(context: Context, action: String, foreground: Boolean, hotspotProfile: String? = null) {
            val intent = Intent(context, CarLifeService::class.java).setAction(action)
            if (hotspotProfile != null) intent.putExtra(EXTRA_HOTSPOT_PROFILE, hotspotProfile)
            launches.dispatch(intent)
            runCatching { if (foreground) context.startForegroundService(intent) else context.startService(intent) }
                .onFailure {
                    launches.finished()
                    DiagLog.w("CarLife", "Android blocked starting CarLife service in background; open FT to connect | action=$action foreground=$foreground error=${it.javaClass.simpleName} message=${it.message ?: "none"}")
                }
        }

        fun soundSoon() {
            instance?.let { svc -> svc.scope.launch { svc.soundSoon() } }
        }

        fun startAudio(context: Context) {
            if (FTApp.instance.prefs.carProtocol != CarProtocol.CARLIFE) return
            if (instance == null) return
            send(context, ACTION_AUDIO, foreground = true)
        }

        fun shareDeclined(context: Context, quiet: Boolean = false) {
            if (instance == null) return
            context.startService(Intent(context, CarLifeService::class.java).setAction(ACTION_SHARE_DECLINED).putExtra("quiet", quiet))
        }

        fun cancelShareWait() = instance?.let { svc ->
            svc.pendingLaunch = null
            if (_state.value.shareForSound) {
                svc.soundDeclined = true
                DiagLog.i("CarLife", "Screen share wait cancelled; audio remains on the phone for this drive")
            }
            _state.update { it.copy(waitingForShare = false, shareForSound = false) }
        }

        fun btSend(hex: String) = instance?.sendBluetooth(hex)
        fun btEcho(on: Boolean) = instance?.echoBluetooth(on)
        fun tryAgain() = instance?.retry()
        fun startAa() = instance?.startAndroidAuto()
        fun startAaWireless() = instance?.triggerAaWireless()
        fun volumeUp() = instance?.volume(true)
        fun volumeDown() = instance?.volume(false)
        fun navBack() = phoneKey("back") { it.back() }
        fun navHome() = phoneKey("home") { it.home() }
        fun navRecents() = phoneKey("recent apps") { it.recents() }
        fun navNotifications() = phoneKey("notifications") { it.notifications() }
        fun rotatePhone() = instance?.rotate()
        fun showPhone() = instance?.phoneScreen()
        fun launchApp(pkg: String) = instance?.launch(pkg)
        fun stopMirror() = instance?.mirrorStop()
        fun goToCarHome() = instance?.carHome()
        fun goHome() = instance?.home()

        private fun phoneKey(name: String, action: (FTTouchService) -> Boolean) {
            val svc = FTTouchService.instance
            if (svc == null) {
                DiagLog.w("CarLife", "Cannot perform phone navigation action because accessibility service is disabled | action=$name")
                return
            }
            if (action(svc)) DiagLog.i("CarLife", "Sent phone navigation action | action=$name")
            else DiagLog.w("CarLife", "Phone rejected navigation action | action=$name")
        }
    }

    private val tag = "CarLife"
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val preparationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preparation = ConnectionPreparation(preparationScope) {
        AaConnectionPreparation.prepare(this@CarLifeService, prefs, this) { status ->
            _state.update { it.copy(aaPreparation = status) }
        }
    }
    private var aaStartJob: Job? = null
    private lateinit var carDisplay: CarDisplay
    private val mirror = PhoneMirror()
    @Volatile private var session: CarLifeSession? = null
    private var sessionLink: CarLifeLink? = null
    @Volatile private var wifiCommandGroup: Pair<CarFinder, Long>? = null
    private val navigationPreferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "carAudioBufferSeconds" || key == null) maxQueuedSound = SOUND_BYTES_PER_SECOND * prefs.carAudioBufferSeconds
        if (key == "aaClusterNavigation" || key == null) scope.launch { session?.refreshNavigationPreference() }
        if (key == "carSongInfo" || key == null) scope.launch {
            songInfoSuspended = false
            songInfoAt = 0L
            session?.allowSongInfo(true)
        }
    }
    private var wifiLink: WifiChannelLink? = null
    private var usbLink: AccessoryLink? = null
    @Volatile private var usbAccessory: android.hardware.usb.UsbAccessory? = null
    private var usbAsk: android.content.BroadcastReceiver? = null
    private var testCable: Job? = null
    private var languageWatch: Job? = null
    @Volatile private var testCableServer: java.net.ServerSocket? = null
    private var finder: CarFinder? = null
    private var stateJob: Job? = null
    private var musicJob: Job? = null
    @Volatile private var mirrorJob: Job? = null
    private var ipJob: Job? = null
    private val startupWatch = CarLifeStartupWatch()
    private val peerWatch = WirelessPeerWatch()
    private var startupRetry: Job? = null
    private var aaWatch: Job? = null
    @Volatile private var mode = -1
    private var callWatch: Any? = null
    private var callPoll: Job? = null
    @Volatile private var lastAudioMode: Int? = null
    private var callRoute: CarCallRoute? = null
    private var callRouteDispatcher: kotlinx.coroutines.CoroutineDispatcher? = null
    private var resumePhoneAudio: Pair<MediaProjection, Long>? = null
    @Volatile private var callRecovery: Any? = null
    private var callRecoveryJob: Job? = null
    private var p2pWatch: Job? = null
    @Volatile private var note: () -> String = { Lang.str(R.string.app_name) }
    private var wakeLock: PowerManager.WakeLock? = null
    private var wheelPending: Job? = null
    private var wheelKey = -1

    private val WHEEL_AGAIN_MS = 300L
    private var wheelAt = 0L
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null
    @Volatile private var projection: MediaProjection? = null
    private val projectionLock = Any()
    private val audio = AudioCapture { pcm -> CarAudioBus.write(CarAudioBus.LANE_PHONE, pcm) }
    private val soundQueue = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "ft-car-sound").apply { isDaemon = true }
    }
    private val launchTicket = java.util.concurrent.atomic.AtomicInteger(0)
    private val outbound = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
    @Volatile private var maxQueuedSound = SOUND_BYTES_PER_SECOND * Prefs.DEFAULT_AUDIO_BUFFER_SECONDS
    private val musicBufferPeak = MusicBufferPeak()
    private val queuedBytes = java.util.concurrent.atomic.AtomicInteger(0)
    private val skippedBytes = java.util.concurrent.atomic.AtomicLong(0)
    private val caughtUpBytes = java.util.concurrent.atomic.AtomicLong(0)
    @Volatile private var writer: Thread? = null
    private val carAudio: (ByteArray) -> Unit = { pcm ->
        startWriter()
        if (queuedBytes.get() > CATCH_UP_AFTER && quiet(pcm)) {
            caughtUpBytes.addAndGet(pcm.size.toLong())
        } else {
            outbound.offer(pcm)
            var queued = queuedBytes.addAndGet(pcm.size)
            val beforeTrim = queued
            var dropped = 0
            while (queued > maxQueuedSound) {
                val old = outbound.poll() ?: break
                queued = queuedBytes.addAndGet(-old.size)
                skippedBytes.addAndGet(old.size.toLong())
                dropped += old.size
            }
            if (session?.musicOpen == true || session?.projecting == true) {
                musicBufferPeak.observe(beforeTrim, dropped, pcm.size)
            }
        }
    }

    private fun quiet(pcm: ByteArray): Boolean {
        var i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            if (v > QUIET_LEVEL || v < -QUIET_LEVEL) return false
            i += 2
        }
        return true
    }

    @Volatile private var thermalCap = 0
    private val heatListener = PowerManager.OnThermalStatusChangedListener { status -> onHeat(status) }

    private fun watchHeat() {
        val pm = getSystemService(PowerManager::class.java) ?: return
        runCatching { pm.addThermalStatusListener(mainExecutor, heatListener) }
        onHeat(pm.currentThermalStatus)
    }

    private fun onHeat(status: Int) {
        val cap = VideoPlans.thermalCap(status)
        if (cap == thermalCap) return
        thermalCap = cap
        DiagLog.i(
            tag,
            if (cap > 0) "Phone thermal status rose, capping projection frame rate to cool down | status=$status(${thermalStatusName(status)}) maxFps=$cap"
            else "Phone thermal status returned to normal, restoring full projection frame rate | status=$status(${thermalStatusName(status)})"
        )
        session?.let { s -> if (s.projecting) carDisplay.setFrameRate(VideoPlans.withinCap(s.fps, cap)) }
    }

    private fun thermalStatusName(status: Int): String = when (status) {
        0 -> "none"
        1 -> "light"
        2 -> "moderate"
        3 -> "severe"
        4 -> "critical"
        5 -> "emergency"
        6 -> "shutdown"
        else -> "unknown"
    }

    @Synchronized
    private fun finishMusicBufferHistory() {
        val peak = musicBufferPeak.finish()
        if (peak > 0) {
            val peakMs = peak * 1000 / SOUND_BYTES_PER_SECOND
            prefs.musicBufferHistory = MusicBufferHistory.record(prefs.musicBufferHistory, peakMs, System.currentTimeMillis())
        }
    }

    private fun catchUp(reason: String) {
        musicBufferPeak.discontinuity()
        var dropped = 0L
        while (true) {
            val old = outbound.poll() ?: break
            queuedBytes.addAndGet(-old.size)
            dropped += old.size
        }
        if (dropped >= SOUND_BYTES_PER_SECOND / 50) {
            DiagLog.i(tag, "Flushed stale queued car audio to catch up | droppedMs=${dropped * 1000L / SOUND_BYTES_PER_SECOND} reason='$reason'")
        }
    }

    // High-priority daemon thread draining PCM chunks from CarAudioBus into the CarLife media channel.
    private fun startWriter() {
        if (writer?.isAlive == true) return
        writer = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            var windowAt = android.os.SystemClock.elapsedRealtime()
            var mostQueued = 0
            var slowestWrite = 0L
            var reportedSkip = 0L
            var reportedCatchUp = 0L
            while (!Thread.currentThread().isInterrupted) {
                mostQueued = maxOf(mostQueued, queuedBytes.get())
                val pcm = try {
                    outbound.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (pcm != null) queuedBytes.addAndGet(-pcm.size)
                val s = session ?: continue
                if (pcm == null) {
                    if (s.mediaIdle()) DiagLog.i(tag, "Car audio stream became idle, notified head unit that media paused")
                    continue
                }
                val first = !s.musicOpen
                val writeAt = System.nanoTime()
                s.sendAudio(pcm)
                slowestWrite = maxOf(slowestWrite, (System.nanoTime() - writeAt) / 1_000_000)
                if (first && s.musicOpen) DiagLog.i(tag, "Car audio stream started, notified head unit that media is playing")
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - windowAt >= SOUND_REPORT_MS) {
                    val skipped = skippedBytes.get()
                    val caughtUp = caughtUpBytes.get()
                    val queuedMs = mostQueued * 1000L / SOUND_BYTES_PER_SECOND
                    val caughtUpMs = (caughtUp - reportedCatchUp) * 1000L / SOUND_BYTES_PER_SECOND
                    val droppedMs = (skipped - reportedSkip) * 1000L / SOUND_BYTES_PER_SECOND
                    val extras = buildString {
                        if (caughtUpMs > 0) append(" caughtUpSilenceMs=$caughtUpMs")
                        if (droppedMs > 0) append(" droppedSlowHeadUnitMs=$droppedMs")
                    }
                    DiagLog.i(tag, "Car audio output stats for last 10s | maxQueueMs=$queuedMs slowestWriteMs=$slowestWrite$extras")
                    reportedSkip = skipped
                    reportedCatchUp = caughtUp
                    windowAt = now
                    mostQueued = 0
                    slowestWrite = 0L
                }
            }
        }.apply { isDaemon = true; priority = Thread.MAX_PRIORITY; name = "ft-car-audio-out"; start() }
    }

    private class VoiceCmd(val kind: Int, val rate: Int = 0, val channels: Int = 0,
                         val pcm: ByteArray? = null, val output: CarLifeVoice? = null)
    private val voiceQueued = java.util.concurrent.atomic.AtomicLong(0)
    private val voiceOut = java.util.concurrent.LinkedBlockingQueue<VoiceCmd>()
    @Volatile private var voiceWriter: Thread? = null
    private val carVoice = object : CarAudioBus.Voice {
        override fun begin(rate: Int, channels: Int) = queueVoice(VoiceCmd(VOICE_START, rate, channels))
        override fun data(pcm: ByteArray) {
            if (voiceQueued.get() >= VOICE_BACKLOG_BYTES) return
            voiceQueued.addAndGet(pcm.size.toLong())
            queueVoice(VoiceCmd(VOICE_DATA, pcm = pcm))
        }
        override fun end() = queueVoice(VoiceCmd(VOICE_END))
    }

    private fun queueVoice(c: VoiceCmd) {
        startVoiceWriter()
        voiceOut.offer(VoiceCmd(c.kind, c.rate, c.channels, c.pcm, session?.voiceOutput))
    }

    // High-priority daemon thread draining TTS/voice-prompt commands to the CarLife VR/TTS channel.
    @Synchronized
    private fun startVoiceWriter() {
        if (voiceWriter?.isAlive == true) return
        voiceWriter = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                while (true) {
                    val c = voiceOut.poll(100, java.util.concurrent.TimeUnit.MILLISECONDS)
                    session?.voiceOutput?.tick()
                    if (c == null) {
                        CarAudioBus.tick()
                        continue
                    }
                    c.pcm?.let { voiceQueued.addAndGet(-it.size.toLong()) }
                    val output = c.output ?: continue
                    when (c.kind) {
                        VOICE_START -> {
                            output.begin(c.rate, c.channels)
                            DiagLog.i(tag, "Started voice prompt playback on car voice channel | rateHz=${c.rate} channels=${c.channels}")
                        }
                        VOICE_DATA -> c.pcm?.let { output.data(it) }
                        else -> {
                            output.end()
                            DiagLog.i(tag, "Finished voice prompt playback on car voice channel")
                        }
                    }
                }
            } catch (_: InterruptedException) {
            }
        }.apply { isDaemon = true; priority = Thread.MAX_PRIORITY; name = "ft-car-voice-out"; start() }
    }
    @Volatile private var aaAutoLaunched = false
    @Volatile private var autoOpened = false
    @Volatile private var quietShareFailed = false
    @Volatile private var quietShareAt = 0L
    @Volatile private var resumedMedia = false
    private var aaReturn: Job? = null
    private data class PendingLaunch(val intent: Intent, val pkg: String, val phone: Boolean, val ticket: Int)
    @Volatile private var pendingLaunch: PendingLaunch? = null
    @Volatile private var soundDeclined = false
    @Volatile private var blockedSoundNoticed = false
    @Volatile private var songInfoAt = 0L
    @Volatile private var songInfoSuspended = false
    @Volatile private var mediaReady = false
    @Volatile private var touchFt = false
    @Volatile private var touchBeside = false
    @Volatile private var carPaused = false
    private var soundWatch: Job? = null
    private var progressJob: Job? = null
    @Volatile private var turnWatch: android.hardware.display.DisplayManager.DisplayListener? = null
    private var savedRotation: Pair<Int, Int>? = null
    private var turnJob: Job? = null
    private var rotateJob: Job? = null
    private var lastSongPositionAt = 0L
    private val phoneVolume by lazy {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        PhoneVolume(getSharedPreferences(PhoneVolume.STORE, Context.MODE_PRIVATE),
            { am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) },
            { am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, it, 0) },
            { am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC) },
            { DiagLog.w(tag, "Failed to restore phone media volume | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") })
    }
    private val savedVolume get() = phoneVolume.saved
    private val app get() = application as FTApp
    private lateinit var prefs: Prefs
    private val voiceAssistant by lazy {
        CarVoiceAssistant(this, { prefs }, { _state.value.aaOverlay }, showAlice = {
            if (carDisplay.active.value) CarAssistantPanel.toggle(this)
        }) { AaHeadUnitService.current?.sendKey(84) }
    }
    private val beacon by lazy { CarBeacon(scope, { beaconTargets() }, { carGroupOwner() }, { helloForCar() }) }
    private val hotspotClients by lazy {
        HotspotClients(scope, { NetUtil.hotspotAddresses(this) }, { mode == 0 && wifiLink?.connected != true }) { list -> onHotspotClients(list) }
    }
    private val localHotspot = CarLifeHotspot(this) { status ->
        _state.update { it.copy(localHotspot = status) }
    }
    private var manualHotspotProfile: String? = null
    private var selectedLocalHotspot: Boolean? = null
    private var hotspotSwitch: Job? = null
    private val hotspotSwitchLock = Mutex()
    private val busyPorts: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val discovery by lazy { CarDiscovery(scope) { from -> sameWay(from) } }
    @Volatile private var p2pIface: String? = null
    @Volatile private var carP2pIp: String? = null
    private val bt by lazy { CarBluetooth(this, prefs, scope) }
    @Volatile private var wirelessBluetoothGeneration = 0L
    private val btAudio by lazy { CarBtAudio(this) }
    private var bluetoothReconnect: CarBluetoothReconnect? = null
    private fun step(text: String) {
        DiagLog.i(tag, text)
        _state.update { it.copy(step = text) }
    }

    private val wireless by lazy {
        CarWirelessSetup(
            send = { bytes -> bt.send(bytes, wirelessBluetoothGeneration) },
            onCarWifiName = { name -> queueWirelessName(name) },
            progress = { text ->
                if (wifiLink?.connected == true) DiagLog.i(tag, text) else step(text)
            },
            commandConnected = { wifiLink?.connected == true },
            onIpRequestWithoutAddress = { queueWirelessIpRequest() }
        )
    }

    internal fun queueWirelessName(name: String) {
        val generation = wirelessBluetoothGeneration
        val exchange = wireless.exchange
        val network = wireless.carWifiNetwork
        val f = finder
        scope.launch(Dispatchers.Main) {
            if (mode == 1 && finder === f && bt.connectionGeneration == generation &&
                wireless.exchange == exchange) onCarRaisedWifiDirect(name, network)
        }
    }

    internal fun queueWirelessIpRequest() {
        val generation = wirelessBluetoothGeneration
        val exchange = wireless.exchange
        val f = finder ?: return
        scope.launch(Dispatchers.Main) {
            if (mode != 1 || finder !== f || bt.connectionGeneration != generation ||
                wireless.exchange != exchange || !wireless.waitingForAddress || wifiLink?.connected == true) return@launch
            // A request can race group admission or DHCP. Record the approved
            // local state without claiming that the head unit has a stale group.
            DiagLog.w(
                tag,
                "Car requested phone IP address before local Wi-Fi Direct address was ready, rechecking existing group | " +
                    "bluetoothGen=$generation exchange=$exchange approvedGroup=${f.joined} " +
                    "localAddressReady=${_state.value.wifiDirect} peerInSight=${wireless.carWifiName?.let { f.inSight(it) } ?: false} " +
                    "preparingRetry=${f.preparingRetry}"
            )
            f.checkExisting()
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = app.prefs
        instance = this
        CarConnection.lifecycleChanged()
        phoneVolume.restore()
        prefs.registerListener(navigationPreferenceListener)
        maxQueuedSound = SOUND_BYTES_PER_SECOND * prefs.carAudioBufferSeconds
        CarAudioBus.mixTogether = true
        CarAudioBus.guidance = prefs.guidanceMode
        CarAudioBus.voice = carVoice
        CarAudioBus.sink = carAudio
        watchCalls()
        CarPlayer.onTrack = { t ->
            catchUp("a new song")
            if (!t.video) scope.launch { tellCarTheSong(t) }
        }
        CarPlayer.onBreak = { reason -> catchUp(reason) }
        CarAudioBus.onBreak = { reason -> catchUp(reason) }
        watchHeat()
        MirrorSink.onGone = { surface -> if (mirror.isShowing(surface)) mirror.hide() }
        watchCarBluetoothAudio()
        bluetoothReconnect = CarBluetoothReconnect(this, prefs,
            projectionAudio = ::projectionCarriesMusic,
            retainSuppressedA2dp = { prefs.soundOverBluetooth }
        ).also { it.start() }
        scope.launch(Dispatchers.Main.immediate) {
            combine(_state, AaHeadUnitService.state, AaHeadUnitService.busy) { car, aa, busy ->
                val linked = car.session !is CarLifeSession.State.Idle
                val hotspotCallsActive = mode == 0 &&
                    (car.session is CarLifeSession.State.Negotiated || car.session is CarLifeSession.State.Projecting)
                Triple(linked, busy || aa.connected || aa.listening, hotspotCallsActive)
            }.distinctUntilChanged().collect { (_, _, hotspotCallsActive) ->
                bluetoothReconnect?.setHotspotCallsActive(hotspotCallsActive)
            }
        }
        watchUsb()
        progressJob = scope.launch {
            CarPlayer.state.collect { st -> songPosition(st) }
        }
        carDisplay = CarDisplay(this, framePrefixBytes = CarLifeProtocol.HEAD_STREAM)
        carDisplay.onVideoChanged = { plan -> _state.update { it.copy(video = plan) } }
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, Lang.str(R.string.channel_projection), NotificationManager.IMPORTANCE_LOW))
        languageWatch = scope.launch {
            Lang.current.drop(1).collect {
                runCatching {
                    getSystemService(NotificationManager::class.java)
                        .createNotificationChannel(NotificationChannel(CHANNEL, Lang.str(R.string.channel_projection), NotificationManager.IMPORTANCE_LOW))
                }
                if (_state.value.running) updateNotification(note)
            }
        }
    }

    /**
     * Dispatches service lifecycle intents: `ACTION_STOP` (graceful goodbye + teardown),
     * `ACTION_AUDIO` (start MediaProjection audio capture and any pending app launch),
     * `ACTION_SHARE_DECLINED` (handle quiet-share fallback or user denial),
     * `ACTION_USB` (attach USB accessory), and `ACTION_AUTO`/`ACTION_WIFI` (start transport).
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        launches.received(intent)
        // Late USB, audio and autostart intents must not override the selected backend.
        if (intent?.action != ACTION_STOP && prefs.carProtocol != CarProtocol.CARLIFE) {
            teardown()
            stopSelf()
            return START_NOT_STICKY
        }
        if ((intent == null || intent.action == ACTION_AUTO) && !prefs.autoConnect) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_STOP -> {
                session?.let { s -> Thread { runCatching { s.goodbye() } }.apply { start(); join(GOODBYE_WAIT_MS) } }
                teardown()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_AUDIO -> {
                foreground(note, projection = true, microphone = canRecord())
                val pending = pendingLaunch
                pendingLaunch = null
                if (pending == null) _state.update { it.copy(waitingForShare = false, shareForSound = false) }
                soundLater {
                    audio.stop()
                    startAudioToCar()
                    if (pending != null) {
                        launchIntent(pending.intent, pending.pkg, pending.phone, pending.ticket)
                        if (pendingLaunch == null) _state.update { it.copy(waitingForShare = false, shareForSound = false) }
                    }
                }
            }
            ACTION_SHARE_DECLINED -> {
                if (intent.getBooleanExtra("quiet", false)) {
                    quietShareFailed = true
                    DiagLog.i(tag, "Silent screen sharing unavailable on this device, falling back to interactive prompt")
                    val pending = pendingLaunch
                    if (pending != null && pending.ticket == launchTicket.get()) {
                        val pkg = pending.pkg
                        _state.update { it.copy(mirroring = false, mirrorPackage = pkg, waitingForShare = true, shareForSound = false) }
                        askForScreenShare()
                    } else {
                        _state.update { it.copy(waitingForShare = false, shareForSound = false) }
                    }
                    return START_STICKY
                }
                pendingLaunch = null
                val wasForSound = _state.value.shareForSound
                if (wasForSound) soundDeclined = true
                _state.update { it.copy(waitingForShare = false, shareForSound = false, mirrorPackage = "") }
                DiagLog.i(tag, "Screen sharing permission was declined by user | shareForSound=$wasForSound")
            }
            ACTION_USB -> {
                val acc: android.hardware.usb.UsbAccessory? = if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_ACCESSORY, android.hardware.usb.UsbAccessory::class.java)
                    else @Suppress("DEPRECATION") intent.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_ACCESSORY)
                if (acc != null) {
                    logEnvironment()
                    useUsb(acc)
                } else {
                    DiagLog.w(tag, "USB launch intent did not include an accessory extra, falling back to configured transport | mode=$mode(${modeName(mode)})")
                    foreground(note)
                    if (mode == -1) startChosenWay()
                }
            }
            ACTION_AUTO, ACTION_WIFI, null -> {
                intent?.getStringExtra(EXTRA_HOTSPOT_PROFILE)?.let { manualHotspotProfile = it }
                if (intent == null) DiagLog.i(tag, "Android restarted CarLife service with null intent, resuming car discovery")
                logEnvironment()
                startChosenWay()
            }
        }
        return START_STICKY
    }

    private fun logEnvironment() {
        scope.launch {
            RootPrep.grants(this@CarLifeService)
            val now = android.os.SystemClock.elapsedRealtime()
            if (envLoggedAt < 0 || now - envLoggedAt > 60_000) {
                envLoggedAt = now
                val activeLinkMode = if (mode == 2) 2 else prefs.linkMode
                DiagLog.i("Env", "Starting CarLife environment snapshot | linkMode=$activeLinkMode(${wayName(activeLinkMode)})")
                DiagSnapshot.connectionStart(this@CarLifeService).forEach { DiagLog.i("Env", it) }
            }
        }
    }

    private fun wayName(way: Int) = when (way) {
        1 -> "Wi-Fi + BT"
        2 -> "USB"
        else -> "Hotspot"
    }

    private fun modeName(m: Int) = when (m) {
        -1 -> "none"
        0 -> "Hotspot"
        1 -> "Wi-Fi + BT"
        2 -> "USB"
        else -> "unknown"
    }

    // Runs optional AA preflight preparation before opening the chosen CarLife transport.
    private fun startChosenWay() {
        preparationScope.launch {
            foreground(note)
            preparation.run(prefs.aaPrepareBeforeConnect) { startChosenWayReady() }
        }
    }

    private fun startChosenWayReady() {
        if (prefs.linkMode != 0 || !useLocalHotspot() || manualHotspotProfile != prefs.profileId) {
            manualHotspotProfile = null
        }
        listenForTestCable()
        if (mode == 2 && usbLink != null) {
            foreground(note)
            DiagLog.i(tag, "Car is already connected via USB cable, keeping active USB link | mode=$mode(${modeName(mode)})")
            return
        }
        // Prefer an already-attached CarLife USB accessory over wireless modes.
        if (cableFirst()) return
        val wanted = when (prefs.linkMode) {
            1 -> 1
            2 -> 2
            else -> 0
        }
        if (mode != -1 && mode != wanted) {
            DiagLog.i(tag, "Switching CarLife transport after closing previous link | from=$mode(${modeName(mode)}) to=$wanted(${wayName(wanted)})")
            stopLink()
        }
        if (wanted == 2) {
            mode = 2
            foreground(waitingNote())
            _state.update { it.copy(direct = false, usb = true) }
            step("Plug the phone into the car's USB and open CarLife on the car")
            return
        }
        val fresh = mode != wanted || wifiLink == null
        mode = wanted
        foreground(if (fresh) waitingNote() else note)
        _state.update { it.copy(direct = wanted == 1, usb = false) }
        startWifiLink()
        if (fresh) {
            if (wanted == 1) startDirect() else startHotspot()
        }
        if (wanted == 0) applyHotspotSource()
    }

    private fun cableCarLife(): android.hardware.usb.UsbAccessory? {
        val um = getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager ?: return null
        return runCatching { um.accessoryList?.firstOrNull { UsbCar.isCarLife(it) } }.getOrNull()
    }

    private fun cableFirst(): Boolean {
        if (android.os.SystemClock.elapsedRealtime() < usbQuietUntil) return false
        val acc = cableCarLife() ?: return false
        val um = getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        if (um.hasPermission(acc)) {
            useUsb(acc)
            return true
        }
        askForCable(um, acc)
        return false
    }

    private fun askForCable(um: android.hardware.usb.UsbManager, acc: android.hardware.usb.UsbAccessory) {
        if (usbAsk == null) {
            val r = object : android.content.BroadcastReceiver() {
                override fun onReceive(c: Context, i: Intent) {
                    val granted = i.getBooleanExtra(android.hardware.usb.UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    val a = cableCarLife()
                    DiagLog.i(tag, "USB accessory permission ${if (granted) "granted, connecting to car" else "denied by user"} | granted=$granted accessoryPresent=${a != null}")
                    if (granted && a != null && prefs.autoConnect) useUsb(a)
                }
            }
            runCatching {
                val f = android.content.IntentFilter(USB_PERMISSION)
                androidx.core.content.ContextCompat.registerReceiver(this, r, f, androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED)
                usbAsk = r
            }.onFailure { DiagLog.w(tag, "Failed to register USB permission broadcast receiver | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
        val pi = PendingIntent.getBroadcast(this, 7, Intent(USB_PERMISSION).setPackage(packageName), flags)
        DiagLog.i(tag, "Detected CarLife USB accessory without permission, requesting user approval | accessory='${UsbCar.describe(acc)}'")
        runCatching { um.requestPermission(acc, pi) }
            .onFailure { DiagLog.w(tag, "Failed to request USB accessory permission | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    private var pendingUsb: android.hardware.usb.UsbAccessory? = null

    private fun useUsb(acc: android.hardware.usb.UsbAccessory) {
        if (prefs.carProtocol != CarProtocol.CARLIFE) return
        preparationScope.launch {
            foreground(note)
            pendingUsb = acc
            preparation.run(prefs.aaPrepareBeforeConnect) {
                pendingUsb = null
                val manager = getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
                if (manager.accessoryList?.contains(acc) == true) useUsbReady(acc)
            }
        }
    }

    private fun useUsbReady(acc: android.hardware.usb.UsbAccessory) {
        if (mode == 2 && usbLink != null) {
            DiagLog.i(tag, "Car USB accessory re-attached, restarting USB link | accessory='${UsbCar.describe(acc)}'")
        } else {
            DiagLog.i(tag, "Opening CarLife over USB accessory | accessory='${UsbCar.describe(acc)}'")
        }
        val um = getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        startCable(acc, "the car's ${acc.model ?: "CarLife"} over the cable") {
            val pfd = um.openAccessory(acc) ?: return@startCable null
            AccessoryLink.Pipe(java.io.FileInputStream(pfd.fileDescriptor), java.io.FileOutputStream(pfd.fileDescriptor)) { pfd.close() }
        }
    }

    private fun startCable(acc: android.hardware.usb.UsbAccessory?, what: String, open: () -> AccessoryLink.Pipe?) {
        if (prefs.carProtocol != CarProtocol.CARLIFE) return
        if (mode != -1) stopLink()
        mode = 2
        usbAccessory = acc
        usbStartedAt = android.os.SystemClock.elapsedRealtime()
        foreground({ Lang.str(R.string.note_usb_connected) })
        _state.update { it.copy(direct = false, usb = true, listening = true) }
        val l = AccessoryLink("USB", what, open)
        usbLink = l
        attachSession(l)
    }

    private fun listenForTestCable() {
        if (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0 || testCable != null) return
        testCable = scope.launch {
            val ss = runCatching { NetUtil.listen(TEST_CABLE_PORT) { true } }.getOrNull() ?: return@launch
            testCableServer = ss
            DiagLog.i(tag, "Listening for debug USB test cable connections | port=$TEST_CABLE_PORT")
            try {
                while (true) {
                    val s = ss.accept()
                    runCatching { s.tcpNoDelay = true }
                    launch(Dispatchers.Main) {
                        if (prefs.carProtocol != CarProtocol.CARLIFE) {
                            runCatching { s.close() }
                            return@launch
                        }
                        DiagLog.i(tag, "Accepted debug USB test cable connection, starting USB link | port=$TEST_CABLE_PORT")
                        startCable(null, "the test cable") { AccessoryLink.Pipe(s.getInputStream(), s.getOutputStream()) { s.close() } }
                    }
                }
            } catch (t: Throwable) {
                DiagLog.d(tag, "Debug USB test cable listener stopped | error=${t.javaClass.simpleName} message=${t.message ?: "none"}")
            } finally {
                runCatching { ss.close() }
            }
        }
    }

    private fun usbGone(why: String) {
        if (mode != 2 || usbLink == null) return
        DiagLog.i(tag, "USB accessory link ended, returning to configured transport | reason='$why' autoConnect=${prefs.autoConnect}")
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - usbStartedAt < USB_QUICK_END_MS) usbQuietUntil = now + USB_QUIET_MS
        stopLink()
        mode = -1
        if (prefs.autoConnect) startChosenWay()
    }

    private fun waitingNote(): () -> String {
        val m = mode
        return {
            Lang.str(
                when (m) {
                    1 -> R.string.note_waiting_bt
                    2 -> R.string.note_waiting_usb
                    else -> R.string.note_waiting_hotspot
                }
            )
        }
    }

    private fun foreground(text: () -> String, projection: Boolean = false, microphone: Boolean = false) {
        note = text
        val keepProjection = projection || this.projection != null
        val keepMicrophone = microphone || audio.active
        var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (keepProjection) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        if (keepMicrophone) type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        val built = notification(text())
        val fallback = type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE.inv()
        runCatching { startForeground(NOTIFICATION_ID, built, type) }
            .onFailure { t ->
                DiagLog.w(tag, "Android refused foreground service type, retrying without microphone type | refusedType=$type(${foregroundTypeName(type)}) fallbackType=$fallback(${foregroundTypeName(fallback)}) error=${t.javaClass.simpleName} message=${t.message ?: "none"}")
                runCatching { startForeground(NOTIFICATION_ID, built, fallback) }
            }
        awake()
        _state.update { it.copy(running = true, ip = NetUtil.localIpv4()) }
    }

    private fun foregroundTypeName(type: Int): String = buildList {
        if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE != 0) add("connected_device")
        if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION != 0) add("media_projection")
        if (type and ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE != 0) add("microphone")
    }.joinToString("+").ifEmpty { "none" }

    private fun holdWifiSteady() {
        if (wifiLock?.isHeld == true) return
        val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? android.net.wifi.WifiManager ?: return
        val mode = if (Build.VERSION.SDK_INT >= 29) android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else @Suppress("DEPRECATION") android.net.wifi.WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = runCatching { wm.createWifiLock(mode, "FT:car") }.getOrNull()?.also {
            it.setReferenceCounted(false)
            runCatching { it.acquire() }
                .onSuccess { _ -> DiagLog.i(tag, "Acquired low-latency Wi-Fi lock for car link | wifiLockMode=$mode") }
        }
    }

    private fun releaseWifi() {
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    private fun awake() {
        if (mode == 2) releaseWifi() else holdWifiSteady()
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FT:carlife").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }
    }

    private fun canRecord(): Boolean =
        checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun startWifiLink() {
        if (wifiLink != null) return
        val p = prefs
        val l = WifiChannelLink(
            mapOf(
                CarLifeProtocol.CH_CMD to p.cmdPort,
                CarLifeProtocol.CH_VIDEO to p.videoPort,
                CarLifeProtocol.CH_MEDIA to p.mediaPort,
                CarLifeProtocol.CH_TTS to p.ttsPort,
                CarLifeProtocol.CH_VR to p.vrPort,
                CarLifeProtocol.CH_CTRL to p.touchPort
            ),
            refuse = { socket -> wrongWay(socket) },
            onBusy = { port -> portBusy(port) },
            onBound = { port -> portBound(port) },
            onCommandConnected = {
                // A listener survives group changes. Only a fresh CMD connection
                // can make a group's projection eligible to confirm its identity.
                wifiCommandGroup = finder?.takeIf { it.joined }?.let { it to it.connectionGeneration }
            },
            admissionDispatcher = Dispatchers.Main.immediate
        )
        wifiLink = l
        _state.update { it.copy(listening = true) }
        attachSession(l)
        discovery.start()
    }

    private fun useLocalHotspot(): Boolean = prefs.carLifeLocalHotspot && CarLifeHotspot.supported()

    private fun applyHotspotSource() {
        val useLocal = useLocalHotspot()
        val changed = selectedLocalHotspot != useLocal
        selectedLocalHotspot = useLocal
        if (!changed && (!useLocal || hotspotSwitch?.isActive == true)) return
        hotspotSwitch?.cancel()
        if (!useLocal) localHotspot.stop()
        hotspotSwitch = preparationScope.launch {
            hotspotSwitchLock.withLock {
                if (useLocal) {
                    if (manualHotspotProfile == prefs.profileId || CarLifeHotspot.linkedCarConnected(this@CarLifeService, prefs)) {
                        localHotspot.start()
                    }
                } else if (Root.granted) {
                    localHotspot.awaitRelease()
                    val context = this@CarLifeService
                    val hotspotUp = NetUtil.wifiTetheringActive(context) ?: (NetUtil.hotspotIpv4(context) != null)
                    withContext(Dispatchers.IO) { RootPrep.ensureHotspot(context, hotspotUp) }
                }
            }
            if (!useLocal && Root.granted) {
                delay(3_000)
                RootPrep.poke()
            }
        }
    }

    private fun startHotspot() {
        step("Waiting for the car to join the hotspot")
        updateBeacon()
        hotspotClients.start()
    }

    private fun onHotspotClients(list: List<String>?) {
        if (mode != 0) return
        _state.update { it.copy(hotspotClients = list) }
        if (wifiLink?.connected == true) return
        when {
            list == null -> DiagLog.i(tag, "Phone hotspot does not appear active yet, waiting for AP interface | interfaces='${NetUtil.apInterfaces(this).ifEmpty { setOf("none") }.joinToString()}'")
            list.isEmpty() -> {
                DiagLog.i(tag, "Hotspot is active with no connected clients yet, waiting for head unit")
                step("Waiting for the car to join the hotspot")
            }
            else -> {
                DiagLog.i(tag, "Detected client(s) on phone hotspot, probing them directly | count=${list.size} clients='${list.joinToString()}'")
                step("Something joined the hotspot (${list.joinToString()}), waiting for it to connect")
            }
        }
    }

    private fun portBusy(port: Int) {
        busyPorts.add(port)
        val baidu = installed("com.baidu.carlife")
        DiagLog.w(tag, "CarLife TCP port is already in use, retrying until free | port=$port baiduCarLifeInstalled=$baidu")
        _state.update {
            it.copy(blocked = if (baidu) R.string.blocked_baidu else R.string.blocked_other)
        }
    }

    private fun portBound(port: Int) {
        if (!busyPorts.remove(port) || busyPorts.isNotEmpty()) return
        DiagLog.i(tag, "All CarLife TCP ports are bound and listening | clearedPort=$port")
        _state.update { it.copy(blocked = 0) }
    }

    private fun installed(pkg: String): Boolean = runCatching { packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    private data class VehicleCandidate(val address: String, val name: String, val revision: Int)
    private val vehicleCandidates = java.util.concurrent.ConcurrentHashMap<String, VehicleCandidate>()

    private fun startDirect() {
        _state.update { it.copy(carWifiRecoveryNeeded = false) }
        vehicleCandidates.clear()
        val revision = prefs.carLifeVehicleRevision
        wireless.reset()
        bt.onFrame = { generation, frame ->
            synchronized(wireless) {
                val bound = prefs.carLifeVehicleAddress
                if (mode == 1 && bt.connectionGeneration == generation &&
                    (bound.isBlank() || bound.equals(bt.carAddress, true))) wireless.feed(frame)
            }
        }
        bt.onStep = { text ->
            DiagLog.i(tag, text)
            _state.update { it.withBluetoothStep(text) }
        }
        bt.onCar = { generation, name ->
            synchronized(wireless) {
                val address = bt.carAddress
                val bound = prefs.carLifeVehicleAddress
                if (mode == 1 && bt.connectionGeneration == generation &&
                    (name == null || bound.isBlank() || bound.equals(address, true))) {
                    if (name != null) {
                        wirelessBluetoothGeneration = generation
                        wireless.reset()
                    } else wireless.bluetoothDisconnected()
                    val f = finder
                    scope.launch(Dispatchers.Main) {
                        if (mode != 1 || finder !== f) return@launch
                        // The close belonged to the active socket when queued. The
                        // same car may reconnect before Main processes the event.
                        if (name == null && wifiLink?.connected != true) {
                            f?.onBluetoothClosed(address, generation)
                        }
                        if (bt.connectionGeneration == generation) {
                            _state.update { it.withBluetoothCar(name) }
                            if (name != null) {
                                vehicleCandidates[address.uppercase(java.util.Locale.ROOT)] = VehicleCandidate(address, name, revision)
                                f?.beginBluetoothExchange(address)
                            }
                        }
                    }
                    if (name != null) {
                        DiagLog.i(tag, "Car connected over Bluetooth SPP, starting wireless capability exchange | car='$name' address=$address btGen=$generation")
                        wireless.begin()
                    }
                }
            }
        }
        step("Waiting for the car to call over bluetooth")
        startFinder()
        bt.start()
        wakeCarBluetooth()
        if (prefs.carP2pName.isNotBlank()) finder?.search()
        watchWifiDirect()
    }

    private fun watchWifiDirect() {
        p2pWatch?.cancel()
        startupRetry?.cancel()
        startupWatch.reset()
        peerWatch.reset()
        directStartedAt = android.os.SystemClock.elapsedRealtime()
        blockerNote = ""
        lastOtherWifi = -1
        hotspotStoppedForDirect = false
        p2pWatch = scope.launch {
            var ticks = 0
            while (mode == 1) {
                delay(2000)
                withContext(Dispatchers.Main) { checkWirelessStartup(android.os.SystemClock.elapsedRealtime()) }
                if (wifiLink?.connected == true) {
                    withContext(Dispatchers.Main) { peerWatch.reset() }
                    continue
                }
                if (ticks++ % 5 == 0) checkDirectBlockers()
                askCarAgain()
                // Only finder may approve a group as the car's transport.
                // An arbitrary p2p interface can belong to casting or another app.
                finder?.checkExisting()
                val ip = if (finder?.joined == true) NetUtil.wifiDirectIpv4(p2pIface) else null
                val up = _state.value.wifiDirect
                if (ip != null && !up) {
                    DiagLog.i(tag, "Wi-Fi Direct interface acquired IP address, notifying head unit | ip=$ip iface=${p2pIface ?: "unknown"}")
                    _state.update { it.copy(wifiDirect = true, ip = ip, joinTimedOutSeconds = 0) }
                    wireless.wifiDirectReady(ip)
                    updateBeacon()
                } else if (ip == null && up) {
                    DiagLog.i(tag, "Wi-Fi Direct IP address lost, clearing ready state | iface=${p2pIface ?: "unknown"}")
                    _state.update { it.copy(wifiDirect = false) }
                    wireless.wifiDirectReady(null)
                    updateBeacon()
                }
            }
        }
    }

    /** Read and act on Main, which also serializes group and CMD admission callbacks. */
    internal fun wirelessStartupPoint(): CarLifeStartupWatch.Point? {
        if (mode != 1 || _state.value.waitingForShare) return null
        val f = finder ?: return null
        val l = wifiLink ?: return null
        val st = session?.state?.value
        if (st is CarLifeSession.State.Negotiated || st is CarLifeSession.State.Projecting) return null
        if (l.connected) return CarLifeStartupWatch.Point(CarLifeStartupWatch.Stage.NEGOTIATION, l.commandGeneration)
        if (f.joined) return CarLifeStartupWatch.Point(
            if (_state.value.wifiDirect) CarLifeStartupWatch.Stage.COMMAND else CarLifeStartupWatch.Stage.ADDRESS,
            f.connectionGeneration
        )
        if (!bt.open || bt.connectionGeneration != wirelessBluetoothGeneration || wireless.carWifiName != null) return null
        return CarLifeStartupWatch.Point(CarLifeStartupWatch.Stage.BLUETOOTH, wirelessBluetoothGeneration, wireless.exchange)
    }

    internal fun checkWirelessStartup(now: Long) {
        // Finder owns cleanup and its fresh-name wait. Do not create a second
        // preparation or reset the retry budget while that preparation runs.
        val f = finder ?: return
        if (f.preparingRetry || startupRetry?.isActive == true) return
        val point = wirelessStartupPoint()
        val attempt = startupWatch.next(point, now) ?: return
        val l = wifiLink ?: return
        startupRetry = scope.launch(Dispatchers.Main) { retryWirelessStartup(f, l, point!!, attempt) }
    }

    internal suspend fun retryWirelessStartup(
        f: CarFinder, l: WifiChannelLink, point: CarLifeStartupWatch.Point, attempt: Int
    ) {
        currentCoroutineContext().ensureActive()
        if (finder !== f || wifiLink !== l || f.preparingRetry || wirelessStartupPoint() != point) return
        DiagLog.w(
            tag,
            "Wireless startup stalled, triggering stage recovery | " +
                "stage=${point.stage} attempt=$attempt/${CarLifeStartupWatch.MAX_RETRIES} " +
                "groupGen=${f.connectionGeneration} cmdGen=${l.commandGeneration} " +
                "btGen=$wirelessBluetoothGeneration exchange=${wireless.exchange}"
        )
        when (point.stage) {
            CarLifeStartupWatch.Stage.BLUETOOTH -> withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                synchronized(wireless) {
                    job.ensureActive()
                    // A write can wait for an earlier Bluetooth operation. Check
                    // the socket, exchange and accepted reply again after waiting.
                    if (mode == 1 && finder === f && wifiLink === l && !f.joined && !l.connected &&
                        bt.open && bt.connectionGeneration == point.generation && wirelessBluetoothGeneration == point.generation &&
                        wireless.exchange == point.exchange && wireless.carWifiName == null) wireless.begin()
                }
            }
            CarLifeStartupWatch.Stage.ADDRESS -> {
                // No address is an Android/group issue, not a reason to remove
                // a valid group or restart listening sockets.
                f.checkExisting()
            }
            CarLifeStartupWatch.Stage.COMMAND -> f.retry()
            CarLifeStartupWatch.Stage.NEGOTIATION -> {
                // Only the stalled CMD incarnation is retired; listeners and
                // the approved P2P group remain available for the next call.
                if (l.retryCommand(point.generation) { wirelessStartupPoint() == point }) f.retry()
            }
        }
    }

    private fun checkDirectBlockers() {
        if (mode != 1 || wifiLink?.connected == true) return
        val waited = android.os.SystemClock.elapsedRealtime() - directStartedAt
        val hotspot = NetUtil.hotspotIpv4(this) != null
        val other = DiagSnapshot.otherWifiMhz(this)
        val called = _state.value.btCar != null || _state.value.carWifi != null
        if ((other ?: 0) != lastOtherWifi) {
            lastOtherWifi = other ?: 0
            DiagLog.i(
                tag,
                if (other != null) "Phone is connected to another Wi-Fi network; Wi-Fi Direct may require the same channel | band=${DiagSnapshot.band(other)} freqMhz=$other"
                else "Phone is not connected to any other Wi-Fi network"
            )
        }
        if (hotspot && Root.granted && !hotspotStoppedForDirect) {
            hotspotStoppedForDirect = true
            DiagLog.i(tag, "Phone hotspot is active and blocks Wi-Fi Direct, turning it off via root")
            Root.stopHotspot()
        }
        val busy = finder?.busyStreak ?: 0
        val note = when {
            hotspot -> "Turn off the phone's hotspot, it blocks WiFi Direct"
            busy >= 3 -> "The phone won't search for the car: turn off its hotspot and any screen casting"
            !called && waited > 25_000 -> "Open CarLife on the car's screen so the car calls the phone"
            other != null && called && waited > 30_000 -> "Disconnect the phone from other Wi-Fi so it can join the car"
            else -> ""
        }
        if (note == blockerNote) return
        blockerNote = note
        if (note.isEmpty()) return
        DiagLog.w(
            tag,
            "Wi-Fi Direct connection blocked: $note | hotspot=$hotspot searchRefused=$busy " +
                "otherWifi=${other?.let { "${DiagSnapshot.band(it)}(${it}MHz)" } ?: "none"} " +
                "carCalled=$called waitedSec=${waited / 1000}"
        )
        step(note)
    }

    private fun canRecoverMissingPeer(f: CarFinder, name: String, generation: Long): Boolean =
        mode == 1 && finder === f && bt.open && bt.connectionGeneration == generation &&
            wirelessBluetoothGeneration == generation && _state.value.carWifi == name &&
            !_state.value.wifiDirect && wifiLink?.connected != true && !f.joined &&
            !f.preparingRetry && startupRetry?.isActive != true && !f.inSight(name) &&
            session?.projecting != true

    internal suspend fun askCarAgain(now: Long = android.os.SystemClock.elapsedRealtime()) {
        withContext(Dispatchers.Main) {
            val f = finder
            val name = _state.value.carWifi
            val generation = wirelessBluetoothGeneration
            if (f == null || name == null) {
                peerWatch.reset()
                return@withContext
            }
            val action = peerWatch.next(generation, name, canRecoverMissingPeer(f, name, generation),
                now) ?: return@withContext
            if (action == WirelessPeerWatch.Action.RECONNECT_BLUETOOTH) {
                // Main also admits peers/groups/CMD. No working transport can
                // be admitted between this last check and retiring the socket.
                if (canRecoverMissingPeer(f, name, generation)) {
                    DiagLog.w(tag, "Car Wi-Fi Direct peer remained absent after recovery, disconnecting Bluetooth to restart handshake | peer='$name' btGen=$generation waitingForAddress=${wireless.waitingForAddress}")
                    if (wireless.waitingForAddress) {
                        DiagLog.w(tag, "Car requested IP address but no local group or peer appeared; user should reopen CarLife on head unit | peer='$name' btGen=$generation")
                        _state.update { it.copy(carWifiRecoveryNeeded = true) }
                    }
                    bt.disconnect(generation)
                }
                return@withContext
            }
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                synchronized(wireless) {
                    job.ensureActive()
                    if (!canRecoverMissingPeer(f, name, generation)) return@synchronized
                    if (action == WirelessPeerWatch.Action.REARM_WIFI) {
                        DiagLog.i(tag, "Car Wi-Fi Direct peer still absent, asking head unit to re-enable Wi-Fi Direct over Bluetooth | peer='$name' btGen=$generation")
                        wireless.begin()
                    } else {
                        DiagLog.i(tag, "Car Wi-Fi Direct peer absent, requesting fresh Wi-Fi Direct target name over Bluetooth | peer='$name' btGen=$generation")
                        wireless.askName()
                    }
                }
            }
        }
    }

    private fun stopLink() {
        hotspotSwitch?.cancel()
        hotspotSwitch = null
        selectedLocalHotspot = null
        localHotspot.stop()
        stopCarCallRoute()
        CarAssistantPanel.close(this)
        stopAndroidAuto("the car link closed")
        mirrorClose()
        p2pWatch?.cancel()
        p2pWatch = null
        startupRetry?.cancel()
        startupRetry = null
        startupWatch.reset()
        peerWatch.reset()
        beacon.stop()
        discovery.stop()
        // Cancel pending retry preparation before closing/resetting its transport.
        stopFinder()
        bt.stop()
        bt.onCar = null
        bt.onFrame = null
        vehicleCandidates.clear()
        wireless.reset()
        p2pIface = null
        carP2pIp = null
        session?.stop()
        finishMusicBufferHistory()
        session = null
        sessionLink = null
        wifiCommandGroup = null
        AaHeadUnitService.onCarMicWanted = null
        AaHeadUnitService.onNavigation = null
        gearForget()
        stateJob?.cancel()
        stateJob = null
        musicJob?.cancel()
        musicJob = null
        wifiLink?.stop()
        wifiLink = null
        usbLink?.stop()
        usbLink = null
        usbAccessory = null
        hotspotClients.stop()
        busyPorts.clear()
        pendingLaunch = null
        carDisplay.stop()
        carDisplay.setFrameRateCap(0)
        _state.update {
            it.copy(
                link = "", session = CarLifeSession.State.Idle, listening = false, aaOverlay = false,
                mirroring = false, mirrorPackage = "", btCar = null, carWifi = null, wifiDirect = false, carWifiRecoveryNeeded = false,
                beacon = false, step = "", refused = 0, waitingForShare = false, usb = false,
                blocked = 0, hotspotClients = null, joinTimedOutSeconds = 0
            )
        }
    }

    private fun startFinder() {
        if (finder != null) return
        val f = CarFinder(this, prefs, scope)
        finder = f
        f.onJoinTimeout = { seconds ->
            _state.update { it.copy(joinTimedOutSeconds = seconds).withWirelessAttemptEnded() }
        }
        f.onVehicleIdentified = { confirmWirelessVehicle() }
        f.onJoined = { l ->
            wifiCommandGroup = null
            _state.update { it.copy(joinTimedOutSeconds = 0, carWifiRecoveryNeeded = false) }
            DiagLog.i(
                tag,
                "Joined car Wi-Fi Direct group, resolving local IP address | " +
                    "group='${l.name.ifBlank { l.groupOwnerIp }}' iface=${l.iface ?: "unknown"} " +
                    "role=${if (l.weAreOwner) "phone_owner" else "car_owner"} ownerIp=${l.groupOwnerIp}"
            )
            step("WiFi Direct connected")
            p2pIface = l.iface
            carP2pIp = if (l.weAreOwner) null else l.groupOwnerIp
            ipJob?.cancel()
            ipJob = scope.launch {
                var ip: String? = null
                var tries = 0
                while (ip == null && tries++ < 40) {
                    ip = NetUtil.wifiDirectIpv4(l.iface)
                    if (ip == null) delay(500)
                }
                val got = ip
                if (got == null) {
                    DiagLog.w(tag, "Wi-Fi Direct group is active but local IPv4 address is not assigned yet | iface=${l.iface ?: "unknown"}")
                    return@launch
                }
                DiagLog.i(tag, "Resolved local Wi-Fi Direct IP, sending address and starting discovery beacon | ip=$got iface=${l.iface ?: "unknown"}")
                _state.update { it.copy(wifiDirect = true, ip = got) }
                wireless.wifiDirectReady(got)
                updateBeacon()
            }
        }
        f.onRetry = { _, attempt -> step("Still joining the car's WiFi Direct, trying again (try $attempt)") }
        f.onRetryReady = { groupKept -> prepareWirelessRetry(f, groupKept) }
        f.onLeft = {
            wifiCommandGroup = null
            ipJob?.cancel()
            p2pIface = null
            carP2pIp = null
            wireless.wifiDirectReady(null)
            _state.update { it.copy(wifiDirect = false, ip = null).withWirelessAttemptEnded() }
            updateBeacon()
            step("WiFi Direct dropped, looking for the car again")
            f.search()
            scope.launch {
                if (mode == 1 && finder === f && !_state.value.wifiDirect && bt.open) {
                    wireless.begin()
                }
            }
        }
        f.start()
    }

    private fun stopFinder() {
        ipJob?.cancel()
        ipJob = null
        finder?.stop()
        finder = null
    }

    internal suspend fun prepareWirelessRetry(f: CarFinder, groupKept: Boolean): Boolean {
        val reply = withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            // A Bluetooth write can hold this monitor. Never wait for it on Main,
            // and recheck cancellation after acquiring it, not only before waiting.
            synchronized(wireless) {
                job.ensureActive()
                if (mode != 1 || finder !== f || wifiLink?.connected == true) return@synchronized null
                DiagLog.i(tag, "Preparing wireless exchange after Wi-Fi Direct recovery | groupKept=$groupKept btOpen=${bt.open} btGen=$wirelessBluetoothGeneration")
                if (bt.open) {
                    step("Asking the car again over bluetooth")
                    val pending = wireless.restartAwaitingName(keepIp = groupKept)
                    Triple(pending, wirelessBluetoothGeneration, wireless.exchange)
                } else {
                    wireless.reset(keepIp = groupKept)
                    null
                }
            }
        }
        // Resume on the caller's Main dispatcher. A cancelled old worker must
        // never restart the Bluetooth listener after stopLink has closed it.
        currentCoroutineContext().ensureActive()
        if (mode != 1 || finder !== f || wifiLink?.connected == true) return false
        if (reply == null) {
            if (!groupKept) _state.update { it.withWirelessAttemptEnded() }
            step("Waiting for the car to call over bluetooth; open CarLife on the car")
            // start() is idempotent and preserves the existing RFCOMM listeners.
            bt.start()
            wakeCarBluetooth()
            return false
        }
        // An existing group does not depend on a repeated name announcement.
        if (groupKept) return true
        val ready = withTimeoutOrNull(8_000) { reply.first.await() } == true &&
            bt.connectionGeneration == reply.second && wireless.exchange == reply.third
        currentCoroutineContext().ensureActive()
        if (mode != 1 || finder !== f || wifiLink?.connected == true) return false
        if (!ready) step("Waiting for the car's WiFi Direct name over bluetooth")
        return ready
    }

    private fun retry() {
        if (mode != 1 || wifiLink?.connected == true) return
        DiagLog.i(tag, "Manual wireless connection retry requested, restarting P2P discovery | mode=$mode(${modeName(mode)})")
        _state.update { it.copy(joinTimedOutSeconds = 0, carWifiRecoveryNeeded = false) }
        startFinder()
        finder?.retry()
        updateBeacon()
    }

    private fun onWifiDirectSide(iface: String): Boolean =
        iface.startsWith("p2p") || iface == p2pIface

    private fun carInterface(iface: String): Boolean =
        finder?.joined == true && !p2pIface.isNullOrBlank() && iface == p2pIface

    private fun beaconTargets(): Collection<java.net.InetAddress> {
        if (mode != 1) {
            val out = LinkedHashSet<java.net.InetAddress>(NetUtil.broadcastAddresses { !onWifiDirectSide(it) })
            _state.value.hotspotClients?.forEach { ip -> runCatching { java.net.InetAddress.getByName(ip) }.getOrNull()?.let(out::add) }
            return out
        }
        if (finder?.joined != true) return emptyList()
        val out = LinkedHashSet<java.net.InetAddress>(NetUtil.broadcastAddresses { carInterface(it) })
        carP2pIp?.let { ip -> runCatching { java.net.InetAddress.getByName(ip) }.getOrNull()?.let(out::add) }
        return out
    }

    private fun carGroupOwner(): java.net.InetAddress? =
        if (mode == 1) carP2pIp?.let { ip -> runCatching { java.net.InetAddress.getByName(ip) }.getOrNull() } else null

    @SuppressLint("MissingPermission")
    private fun helloForCar(): String = runCatching {
        val bt = runCatching { (getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter?.name }.getOrNull().orEmpty()
        val info = org.json.JSONObject().put("bluetoothName", bt).put("wifiP2pName", finder?.myName.orEmpty())
        org.json.JSONObject().put("carlifehost", "carlife").put("deviceInfo", info).toString()
    }.getOrDefault("")

    private fun sameWay(from: java.net.InetAddress): Boolean {
        val iface = NetUtil.interfaceFor(from) ?: return false
        if (iface == "lo") return true
        return if (mode == 1) carInterface(iface) else !onWifiDirectSide(iface)
    }

    private fun wrongWay(socket: java.net.Socket): String? {
        val local = socket.localAddress ?: return null
        if (local.isLoopbackAddress) return null
        val iface = runCatching { java.net.NetworkInterface.getByInetAddress(local)?.name }.getOrNull().orEmpty()
        val side = onWifiDirectSide(iface)
        val why = if (mode == 1) {
            if (carInterface(iface)) null else "The connection is outside the car's confirmed WiFi Direct group"
        } else {
            if (!side) null else "The car tried WiFi Direct, but FT is set to Hotspot"
        }
        val shown = if (mode == 1) R.string.refused_hotspot else R.string.refused_direct
        if (why != null && _state.value.refused != shown) {
            DiagLog.w(tag, "$why, refusing connection | iface=${iface.ifBlank { "unknown" }} mode=$mode(${modeName(mode)})")
            _state.update { it.copy(refused = shown) }
        }
        return why
    }

    private fun updateBeacon() {
        val busy = wifiLink?.connected == true
        val ready = when (mode) {
            0 -> true
            1 -> _state.value.wifiDirect
            else -> false
        }
        val want = wifiLink != null && !busy && ready
        if (want) beacon.start() else beacon.stop()
        _state.update { it.copy(beacon = want) }
    }

    private fun confirmWirelessVehicle() {
        scope.launch(Dispatchers.Main.immediate) { confirmWirelessVehicleOnMain() }
    }

    private fun confirmWirelessVehicleOnMain() {
        if (mode != 1 || wifiLink == null || sessionLink !== wifiLink ||
            session?.state?.value !is CarLifeSession.State.Projecting) return
        val found = finder ?: return
        val commandGroup = wifiCommandGroup ?: return
        if (!found.joined || commandGroup.first !== found ||
            commandGroup.second != found.connectionGeneration) return
        // Group identity may arrive after projection; only its own accepted BT
        // exchange may confirm it, never a later unrelated caller.
        val candidate = vehicleCandidates[found.connectedBluetoothAddress.uppercase(java.util.Locale.ROOT)] ?: return
        val prefs = this.prefs
        if (candidate.address.equals(prefs.carLifeVehicleAddress, true) &&
            found.connectedPeerAddress.equals(prefs.carLifeWifiAddress, true)) return
        if (prefs.confirmCarLifeVehicle(candidate.address, candidate.name, found.connectedPeerAddress, candidate.revision)) {
            DiagLog.i(tag, "Confirmed CarLife vehicle identity | name='${candidate.name}' btAddress=${candidate.address} wifiAddress=${found.connectedPeerAddress} revision=${candidate.revision}")
        }
    }

    /** Binds a [CarLifeSession] to the given transport [l] and wires video, audio, touch, gear, and AA callbacks. */
    private fun attachSession(l: CarLifeLink) {
        session?.stop()
        finishMusicBufferHistory()
        val s = CarLifeSession(this, l, prefs, scope)
        s.fullRateStart = mode != 1
        synchronized(gearSound) {
            if (session != null) gearForget()
            session = s
        }
        sessionLink = l
        songInfoAt = 0L
        s.allowSongInfo(!songInfoSuspended)
        s.onVideoConfig = { plan -> onVideoConfig(plan) }
        s.onFrameRate = { fps -> carDisplay.setFrameRate(VideoPlans.withinCap(fps, thermalCap)) }
        s.queuedAudioMs = { (queuedBytes.get() * 1000L / SOUND_BYTES_PER_SECOND).toInt() }
        s.onVideoBitrate = { bitrate -> if (session === s) carDisplay.setBitrate(bitrate) }
        s.onNeedKeyframe = { carDisplay.requestKeyframe() }
        s.onVideoBack = { carDisplay.wake() }
        s.onProjectionShown = { onGearProjectionShown(s) }
        s.onGear = { g -> onGear(s, g) }
        s.onStopVideo = { onStopVideo() }
        s.onTouch = { t -> routeTouch(t) }
        s.onHardKey = { k -> onHardKey(k) }
        s.onVoiceAudio = { pcm -> AaHeadUnitService.current?.feedCarMicrophone(pcm) }
        AaHeadUnitService.onCarMicWanted = { on -> runCatching { s.carMicrophone(on) } }
        AaHeadUnitService.onNavigation = { info -> s.sendNavigation(info) }
        s.onPauseMedia = {
            carMusic(false)
            AaHeadUnitService.current?.pauseMediaForCar()
        }
        s.onMusicControl = { play -> carMusic(play) }
        s.onSongInfo = { songInfoAt = android.os.SystemClock.elapsedRealtime() }
        s.onClosed = { reason ->
            if (session === s) finishMusicBufferHistory()
            if (l === wifiLink) {
                wifiCommandGroup = null
                if (mode == 1) _state.update { it.withWirelessAttemptEnded() }
            }
            DiagLog.i(tag, "CarLife session link closed, resetting active state | link=${l.name} reason='$reason'")
            // Guard against head units that crash/drop shortly after receiving ID3/album-art metadata.
            val sinceSong = android.os.SystemClock.elapsedRealtime() - songInfoAt
            if (songInfoAt > 0 && sinceSong < 3000 && prefs.carSongInfo) {
                songInfoSuspended = true
                s.allowSongInfo(false)
                DiagLog.w(tag, "Head unit dropped connection shortly after receiving song metadata, suspending metadata for this session | elapsedMs=$sinceSong prefCarSongInfo=${prefs.carSongInfo}")
            }
            songInfoAt = 0
            carPaused = false
            synchronized(gearSound) {
                if (session === s) gearForget()
            }
            stopAndroidAuto("the car disconnected")
            mediaReady = false
            routePlayer()
            stopSoundWatch()
            soundDeclined = false
            blockedSoundNoticed = false
            updateBeacon()
            if (l === usbLink) scope.launch(Dispatchers.Main) { if (l === usbLink) usbGone(reason) }
        }
        musicJob?.cancel()
        musicJob = scope.launch { AaHeadUnitService.music.collect { s.sendAaMusic(it) } }
        stateJob?.cancel()
        stateJob = scope.launch {
            s.state.collect { st ->
                _state.update { it.withSessionState(st, l.name) }
                if (st is CarLifeSession.State.Idle) stopCarCallRoute()
                else if (CarCallRoute.isMessengerMode(lastAudioMode)) {
                    withContext(Dispatchers.Main.immediate) {
                        if (CarCallRoute.isMessengerMode(lastAudioMode)) preferCarCallRoute()
                    }
                }
                updateBeacon()
                if (st is CarLifeSession.State.Projecting && !mediaReady) {
                    mediaReady = true
                    confirmWirelessVehicle()
                    routePlayer()
                    startSoundWatch()
                    scope.launch {
                        delay(3000)
                        if (mediaReady) CarPlayer.state.value.track?.let { t -> if (!t.video) tellCarTheSong(t) }
                    }
                } else if (st is CarLifeSession.State.Idle && mediaReady) {
                    mediaReady = false
                    routePlayer()
                    stopSoundWatch()
                }
                if (st is CarLifeSession.State.Projecting && prefs.shouldAutoStartAa && !aaAutoLaunched) {
                    aaAutoLaunched = true
                    DiagLog.i(tag, "Projection started, auto-launching embedded Android Auto")
                    startAndroidAuto()
                }
                if (st is CarLifeSession.State.Projecting && !autoOpened) {
                    autoOpened = true
                    openOnConnect()
                    if (!prefs.aaOnly && prefs.supercastOn && !SuperCast.ready.value) {
                        val request = SuperCast.prepareStart(prefs = prefs)
                        try {
                            scope.launch(Dispatchers.IO) {
                                if (prefs.aaOnly) return@launch
                                DiagLog.i(tag, "Projection started, launching SuperCast apps helper")
                                request.start(applicationContext)
                            }.invokeOnCompletion { request.close() }
                        } catch (error: Throwable) {
                            request.close()
                            throw error
                        }
                    }
                }
            }
        }
        s.start()
    }

    private fun onAudioMode(m: Int) {
        if (lastAudioMode != m) {
            val prevDesc = lastAudioMode?.let { "$it(${CarCallRoute.audioModeName(it)})" } ?: "none"
            DiagLog.i(tag, "Android audio mode changed | previous=$prevDesc current=$m(${CarCallRoute.audioModeName(m)})")
            lastAudioMode = m
            if (CarCallRoute.isMessengerMode(m)) preferCarCallRoute() else stopCarCallRoute()
        }
        val calling = CarCallRoute.isCallMode(m)
        if (calling == CarAudioBus.inCall) return
        if (calling) {
            callRecovery = null
            callRecoveryJob?.cancel()
            resumePhoneAudio = if (audio.active) projection?.let { it to audio.startedAt } else null
        }
        CarAudioBus.inCall = calling
        DiagLog.i(
            tag,
            if (calling) "Phone call started, keeping car voice channel closed until call ends | audioMode=$m(${CarCallRoute.audioModeName(m)})"
            else "Phone call ended, resuming normal audio routing | audioMode=$m(${CarCallRoute.audioModeName(m)})"
        )
        val resume = resumePhoneAudio
        if (!calling && resume != null) {
            resumePhoneAudio = null
            val ticket = Any()
            callRecovery = ticket
            recoverCallAudio(resume, ticket, 0)
        }
    }

    private fun carCallRouteAllowed(): Boolean =
        session?.projecting == true || _state.value.session !is CarLifeSession.State.Idle

    private fun ensureCallRoute(): CarCallRoute {
        callRoute?.let { return it }
        return CarCallRoute(
            context = this,
            prefs = prefs,
            scope = scope,
            tag = tag,
            canRoute = ::carCallRouteAllowed,
            dispatcher = callRouteDispatcher ?: Dispatchers.Main.immediate
        ).also { callRoute = it }
    }

    private fun preferCarCallRoute() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainExecutor?.execute { preferCarCallRoute() }
            return
        }
        if (!carCallRouteAllowed()) return
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (!CarCallRoute.isMessengerMode(am.mode)) return
        ensureCallRoute().start(am)
    }

    private fun stopCarCallRoute() {
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainExecutor?.execute { stopCarCallRoute() }
            return
        }
        callRoute?.stop(getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
    }

    private fun recoverCallAudio(resume: Pair<MediaProjection, Long>, ticket: Any, attempt: Int) {
        soundLater {
            if (callRecovery !== ticket || session?.projecting != true || CarAudioBus.inCall ||
                projection !== resume.first || audio.startedAt != resume.second) return@soundLater
            if (attempt == 0) audio.stop() else if (audio.active) return@soundLater
            val result = startAudioToCar()
            if (result != AudioStart.SKIPPED && attempt < 3) {
                val next = resume.first to audio.startedAt
                callRecoveryJob = scope.launch {
                    delay(750)
                    recoverCallAudio(next, ticket, attempt + 1)
                }
            }
        }
    }

    private fun watchCalls() {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        onAudioMode(am.mode)
        if (Build.VERSION.SDK_INT >= 31) {
            val l = android.media.AudioManager.OnModeChangedListener { m -> onAudioMode(m) }
            runCatching { am.addOnModeChangedListener(mainExecutor, l) }
                .onSuccess { callWatch = l }
                .onFailure { DiagLog.w(tag, "Audio mode listener failed, falling back to 1s polling | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
        }
        if (callWatch == null) {
            callPoll = scope.launch {
                while (true) {
                    delay(1000)
                    onAudioMode(am.mode)
                }
            }
        }
    }

    private fun stopWatchingCalls() {
        stopCarCallRoute()
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        if (Build.VERSION.SDK_INT >= 31) {
            (callWatch as? android.media.AudioManager.OnModeChangedListener)?.let { runCatching { am.removeOnModeChangedListener(it) } }
        }
        callWatch = null
        callPoll?.cancel()
        callPoll = null
        resumePhoneAudio = null
        callRecovery = null
        callRecoveryJob?.cancel()
        callRecoveryJob = null
        CarAudioBus.inCall = false
    }

    private fun onVideoConfig(plan: VideoPlan) {
        val s = session ?: return
        carDisplay.start(
            plan,
            onConfig = { cfg -> s.videoConfig(cfg) },
            onFrame = s::videoFrameWithHeaderSpace
        ) {
            CarTheme { CarScreen() }
        }
        if (thermalCap > 0) carDisplay.setFrameRate(VideoPlans.withinCap(plan.fps, thermalCap))
        val w = plan.streamWidth
        val h = plan.streamHeight
        updateNotification({ Lang.str(R.string.note_projecting, w, h) })
        soundToCar()
    }

    private fun carMusic(play: Boolean) {
        if (!play) {
            if (CarPlayer.playing) {
                CarPlayer.pause()
                carPaused = true
                DiagLog.i(tag, "Paused FT music player as requested by head unit")
            }
            return
        }
        if (!carPaused) return
        carPaused = false
        if (!prefs.aaOnly && CarPlayer.hasTrack && !CarPlayer.playing) {
            CarPlayer.resume()
            DiagLog.i(tag, "Resumed FT music player as requested by head unit")
        }
    }

    private fun onStopVideo() {
        mirrorClose()
        CarPlayer.stopVideo()
        carDisplay.stop()
        aaAutoLaunched = false
        autoOpened = false
        _state.update { it.copy(aaOverlay = false) }
        carDisplay.setFrameRateCap(0)
        updateNotification(waitingNote())
    }

    private fun sendBluetooth(hex: String) {
        val clean = hex.replace(Regex("[^0-9A-Fa-f]"), "")
        if (clean.length < 2 || clean.length % 2 != 0) {
            DiagLog.w(tag, "Ignored Bluetooth hex send due to invalid hex string | input='$hex'")
            return
        }
        val bytes = ByteArray(clean.length / 2) { i -> clean.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        bt.send(bytes)
    }

    private fun echoBluetooth(on: Boolean) {
        bt.onFrame = if (on) { generation, frame -> bt.send(frame, generation) } else null
        DiagLog.i(tag, "Bluetooth loopback echo ${if (on) "enabled" else "disabled"} | echo=$on")
    }

    @SuppressLint("MissingPermission")
    private fun triggerAaWireless() {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter
        val bonded = runCatching { adapter?.bondedDevices?.toList() }.getOrNull().orEmpty()
        val locked = prefs.carLifeVehicleAddress
        val wantAddress = locked.ifBlank { prefs.carBtAddress }.trim()
        val want = prefs.carBtName.trim()
        val byAddress = bonded.firstOrNull { d -> wantAddress.isNotEmpty() && d.address.equals(wantAddress, true) }
        val byName = bonded.firstOrNull { d -> locked.isBlank() && want.isNotEmpty() && runCatching { d.name }.getOrNull()?.contains(want, true) == true }
        val byClass = bonded.filter { d -> locked.isBlank() && runCatching { d.bluetoothClass?.deviceClass }.getOrNull() == android.bluetooth.BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO }
        val device = byAddress ?: byName ?: byClass.singleOrNull()
        val matchReason = when {
            byAddress != null -> "matched saved car address (${byAddress.address})"
            locked.isNotBlank() -> "confirmed car is not paired"
            byName != null -> "matched saved car name ('$want')"
            byClass.size == 1 -> "only paired car-class device"
            byClass.size > 1 -> "ambiguous (${byClass.size} car-class devices paired)"
            else -> "no matching paired car device"
        }
        val pairedDetails = if (prefs.showOtherDevicesInLogs) {
            " paired=[${bonded.joinToString { d -> "'${runCatching { d.name }.getOrNull() ?: "?"}'(${runCatching { Integer.toHexString(d.bluetoothClass?.deviceClass ?: 0) }.getOrNull()})" }}]"
        } else ""
        DiagLog.i(tag, "Resolved Bluetooth device for Android Auto wireless startup: $matchReason | found=${device != null}$pairedDetails")
        if (device == null) {
            DiagLog.w(tag, "No bonded Bluetooth device available for Android Auto wireless startup")
            return
        }
        val name = runCatching { device.name }.getOrNull() ?: device.address
        DiagLog.d(tag, "Target car Bluetooth device is bonded, triggering Android Auto wireless startup | name='$name'")
        askAndroidAutoToConnect()
    }

    private fun askAndroidAutoToConnect() {
        val port = prefs.aaPort
        val i = Intent("com.google.android.apps.auto.wireless.setup.receiver.wirelessstartup.START")
            .setComponent(
                android.content.ComponentName(
                    "com.google.android.projection.gearhead",
                    "com.google.android.apps.auto.wireless.setup.receiver.WirelessStartupReceiver"
                )
            )
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
            .putExtra("ip_address", "127.0.0.1")
            .putExtra("projection_port", port)
        runCatching { sendBroadcast(i) }
            .onSuccess { DiagLog.i(tag, "Sent wireless startup broadcast to Android Auto | target=127.0.0.1:$port") }
            .onFailure { DiagLog.w(tag, "Failed to send wireless startup broadcast to Android Auto | port=$port error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    private fun matchCarScreen() {
        if (!prefs.aaMatchCar) return
        val s = _state.value.session
        val size = when (s) {
            is CarLifeSession.State.Projecting -> Triple(s.width, s.height, s.fps)
            is CarLifeSession.State.Negotiated -> Triple(s.width, s.height, s.fps)
            else -> null
        } ?: return
        if (size.first <= 0 || size.second <= 0) return
        if (prefs.aaWidth == size.first && prefs.aaHeight == size.second) return
        prefs.aaWidth = size.first
        prefs.aaHeight = size.second
        DiagLog.i(tag, "Updated Android Auto display resolution to match car screen | width=${size.first} height=${size.second} fps=${size.third}")
    }

    /**
     * Starts or focuses embedded Android Auto projection onto the car display, launches AA's
     * head unit server if needed, and observes AA state to show/hide the AA overlay or recover
     * if AA disconnects while active.
     */
    private fun startAndroidAuto() {
        if (prefs.aaOnly && _state.value.session is CarLifeSession.State.Projecting) aaAutoLaunched = true
        val pkg = prefs.aaPackage
        if (runCatching { packageManager.getPackageInfo(pkg, 0) }.isFailure) {
            DiagLog.w(tag, "Cannot start Android Auto because package is not installed | package=$pkg")
            return
        }
        mirrorStop()
        matchCarScreen()
        if (AaHeadUnitService.current == null && !AaHeadUnitService.state.value.listening) {
            AaHeadUnitService.start(this, prefs.aaBluetooth)
        }
        DiagLog.i(tag, "Starting embedded Android Auto bridge onto car display | package=$pkg")
        aaStartJob?.cancel()
        val reused = AaHeadUnitService.requestVideoFocus(true, "CarLife start")
        aaStartJob = if (reused) null else scope.launch {
            if (!AaInstaller.serverRunning(prefs.aaSelfPort)) {
                DiagLog.i(tag, if (Root.granted) "Starting Android Auto head unit server via root" else "Starting Android Auto head unit server via accessibility")
                AaKeep.switchOn(this@CarLifeService)
            }
            delay(1500)
            askAndroidAutoToConnect()
        }
        scope.launch(Dispatchers.Main.immediate) { bluetoothReconnect?.refresh() }
        aaWatch?.cancel()
        aaWatch = scope.launch {
            var shown = _state.value.aaOverlay
            resumedMedia = reused
            AaHeadUnitService.state.collect { s ->
                if (s.phase == AaSession.Phase.STREAMING && !resumedMedia) {
                    resumedMedia = true
                    val session = AaHeadUnitService.current
                    scope.launch {
                        delay(2500)
                        if (session != null && AaHeadUnitService.current === session &&
                            session.videoFocus.value == AaVideoFocus.PROJECTED) {
                            DiagLog.i(tag, "Android Auto is streaming, sending media play key to resume playback | key=126(play)")
                            session.sendKey(126)
                        }
                    }
                }
                if (s.connected) {
                    aaReturn?.cancel()
                    aaReturn = null
                    if (s.showProjection && !_state.value.aaOverlay) {
                        DiagLog.i(tag, "Android Auto started projecting, showing AA overlay on car display")
                        shown = true
                        aaOverlay(true)
                    } else if (!s.showProjection && _state.value.aaOverlay) {
                        DiagLog.i(tag, "Android Auto yielded video focus, returning to FT screen while keeping AA connected")
                        aaOverlay(false)
                    }
                } else if (s.videoFocus == AaVideoFocus.NATIVE) {
                    aaReturn?.cancel()
                    aaReturn = null
                    if (_state.value.aaOverlay) aaOverlay(false)
                } else if (shown && aaReturn?.isActive != true) {
                    aaReturn = scope.launch {
                        DiagLog.i(tag, "Android Auto disconnected unexpectedly, retrying startup broadcast")
                        step("Android Auto went quiet, waiting for it")
                        var wait = 1200L
                        repeat(6) {
                            delay(wait)
                            if (AaHeadUnitService.state.value.connected) return@launch
                            askAndroidAutoToConnect()
                            wait = (wait * 2).coerceAtMost(8000L)
                        }
                        if (!AaHeadUnitService.state.value.connected) {
                            shown = false
                            stopAndroidAuto("Android Auto did not come back")
                        }
                    }
                }
            }
        }
    }

    private val aaGestureViewport = AaTouchGestureViewport()

    /**
     * Routes a touch event from the car head unit to the currently active target:
     * FT's own touch zones/assistant panel first, then Android Auto overlay, then mirrored app
     * (either virtual car display or letterboxed phone screen), or finally FT's car UI.
     */
    private fun routeTouch(raw: CarTouch) {
        val st = _state.value
        val (x, y) = carDisplay.toContent(raw.x, raw.y)
        val second = if (raw.x2 >= 0 && raw.y2 >= 0) carDisplay.toContent(raw.x2, raw.y2) else -1 to -1
        val t = raw.copy(x = x, y = y, x2 = second.first, y2 = second.second)
        val assistantTouch = CarAssistantPanel.routesTouch(this, t.action)
        if (t.action == CarTouch.DOWN) {
            touchFt = assistantTouch || CarTouchZones.hit(x, y)
            DiagLog.i(tag, "Car screen touched, routing gesture | raw=${raw.x},${raw.y} display=$x,$y touchFt=$touchFt aaOverlay=${st.aaOverlay} mirroring=${st.mirroring}")
        }
        if (touchFt) {
            aaGestureViewport.reset()
            carDisplay.dispatchTouch(t)
            return
        }
        val action = when (t.action) {
            CarTouch.DOWN, CarTouch.UP, CarTouch.MOVE -> t.action
            else -> -1
        }
        val aa = AaHeadUnitService.current
        if (st.aaOverlay && aa != null && aa.phase.value >= AaSession.Phase.DISCOVERED) {
            if (action < 0) {
                aaGestureViewport.reset()
                return
            }
            val p = prefs
            val display = aa.displayConfig
            val point = aaGestureViewport.map(
                action, x, y, AaTouchViewport.bounds,
                display?.width ?: p.aaWidth, display?.height ?: p.aaHeight
            ) ?: return
            aa.sendTouch(point.first, point.second, action)
            return
        }
        // The mirror/FT route may resume without a new AA DOWN.
        aaGestureViewport.reset()
        if (st.mirroring) {
            val svc = FTTouchService.instance
            if (svc != null && mirror.active) {
                if (action < 0) return
                if (mirror.ownDisplay) {
                    svc.inject(action, x.toFloat().coerceIn(0f, mirror.width - 1f), y.toFloat().coerceIn(0f, mirror.height - 1f), mirror.displayId)
                } else {
                    val w = carDisplay.width.coerceAtLeast(1).toFloat()
                    val h = carDisplay.height.coerceAtLeast(1).toFloat()
                    val scale = minOf(w / mirror.width.coerceAtLeast(1), h / mirror.height.coerceAtLeast(1))
                    val offX = (w - mirror.width * scale) / 2f
                    val offY = (h - mirror.height * scale) / 2f
                    if (action == CarTouch.DOWN) {
                        touchBeside = x < offX - BESIDE_SLOP || x > w - offX + BESIDE_SLOP || y < offY - BESIDE_SLOP || y > h - offY + BESIDE_SLOP
                        if (touchBeside) DiagLog.i(tag, "Touch landed outside letterboxed phone mirror area, ignoring | display=$x,$y")
                    }
                    if (touchBeside) return
                    svc.inject(action, ((x - offX) / scale).coerceIn(0f, mirror.width - 1f), ((y - offY) / scale).coerceIn(0f, mirror.height - 1f))
                }
                return
            }
        }
        carDisplay.dispatchTouch(t)
    }

    @SuppressLint("MissingPermission")
    private fun carBtDevice(): android.bluetooth.BluetoothDevice? {
        val a = (getSystemService(Context.BLUETOOTH_SERVICE) as? android.bluetooth.BluetoothManager)?.adapter ?: return null
        val bonded = runCatching { a.bondedDevices?.toList() }.getOrNull().orEmpty()
        val locked = prefs.carLifeVehicleAddress.orEmpty()
        val want = locked.ifBlank { prefs.carBtAddress }.trim()
        if (want.isNotEmpty()) bonded.firstOrNull { it.address.equals(want, true) }?.let { return it }
        if (locked.isNotBlank()) return null
        val name = prefs.carBtName.trim()
        if (name.isNotEmpty()) {
            bonded.firstOrNull { runCatching { it.name }.getOrNull()?.contains(name, true) == true }?.let { return it }
        }
        return null
    }

    private fun androidAutoOwnsAudio() = AaHeadUnitService.busy.value ||
        AaHeadUnitService.state.value.connected || AaHeadUnitService.state.value.listening

    private fun phoneSoundOverBluetooth() = prefs.soundOverBluetooth && !androidAutoOwnsAudio()

    private fun projectionCarriesMusic() = androidAutoOwnsAudio() ||
        (_state.value.session !is CarLifeSession.State.Idle && !prefs.soundOverBluetooth)

    private fun wakeCarBluetooth() {
        if (projectionCarriesMusic()) return
        scope.launch {
            btAudio.open()
            delay(1500)
            // Projection may have started while the profile proxy was being acquired.
            if (projectionCarriesMusic()) return@launch
            val car = btAudio.theCar(prefs.carBtName, prefs.carLifeVehicleAddress.orEmpty().ifBlank { prefs.carBtAddress }, prefs.carLifeVehicleAddress.orEmpty().isNotBlank()) ?: carBtDevice()
            if (car == null) {
                DiagLog.i(tag, "Cannot wake car over Bluetooth because no paired car device is known")
                return@launch
            }
            val who = try {
                car.name ?: car.address
            } catch (_: SecurityException) {
                DiagLog.w(tag, "Bluetooth permission denied, cannot wake car over Bluetooth")
                return@launch
            }
            if (btAudio.somethingIsPlaying() != null) {
                DiagLog.i(tag, "Car is already connected over Bluetooth audio, skipping wake | car='$who'")
                return@launch
            }
            step("Connecting to '$who' over bluetooth")
            if (btAudio.askCarToPlay(car)) DiagLog.i(tag, "Requested car Bluetooth audio connection to wake head unit | car='$who'")
        }
    }

    private fun onCarRaisedWifiDirect(name: String, network: CarWirelessSetup.P2pNetworkInfo? = null) {
        if (mode != 1) return
        prefs.carP2pName = name
        _state.update { it.copy(carWifi = name) }
        if (wifiLink?.connected == true) {
            // Refresh identity without reconnecting or regressing the projection status.
            finder?.connectByName(name)
            DiagLog.i(tag, "Already connected over TCP, refreshing peer identity without touching Wi-Fi Direct | peer='$name'")
            return
        }
        step("Joining the car's WiFi Direct '$name'")
        startFinder()
        finder?.search()
        finder?.connectByName(name, network)
    }

    private fun keyName(code: Int) = when (code) {
        87 -> "next track"
        88 -> "previous track"
        85 -> "play or pause"
        126 -> "play"
        127 -> "pause"
        84 -> "voice"
        3 -> "home"
        4 -> "back"
        else -> "key $code"
    }

    private fun onHardKey(key: Int) {
        val swap = prefs.swapTrackKeys
        val mapped = when (key) {
            15 -> if (swap) 87 else 88
            16 -> if (swap) 88 else 87
            14 -> 85
            231, 219 -> 84
            79 -> 85
            else -> key
        }
        val extra = when (mapped) {
            87 -> prefs.wheelLongNext
            88 -> prefs.wheelLongPrev
            else -> WheelAction.NONE
        }
        if (extra == WheelAction.NONE) {
            handleHardKey(key, mapped)
            return
        }
        val pending = wheelPending
        if (pending != null && mapped == wheelKey) {
            pending.cancel()
            wheelPending = null
            wheelKey = -1
            val elapsedMs = android.os.SystemClock.uptimeMillis() - wheelAt
            DiagLog.i(tag, "Steering wheel key double-pressed, running secondary action | key=$mapped(${keyName(mapped)}) elapsedMs=$elapsedMs action=$extra(${wheelActionName(extra)})")
            runWheelAction(extra)
            return
        }
        wheelPending?.cancel()
        wheelKey = mapped
        wheelAt = android.os.SystemClock.uptimeMillis()
        wheelPending = scope.launch {
            delay(WHEEL_AGAIN_MS)
            wheelPending = null
            wheelKey = -1
            handleHardKey(key, mapped)
        }
    }

    private fun openOnConnect() {
        if (prefs.aaOnly) return
        val wanted = prefs.openOnConnect.trim()
        if (wanted.isEmpty() || wanted == "aa") return
        scope.launch {
            delay(1500)
            if (prefs.aaOnly) return@launch
            DiagLog.i(tag, "Auto-opening configured target after car connected | target='$wanted'")
            when {
                wanted == "maps" -> launch(prefs.mapsPackage)
                wanted == "phone" -> phoneScreen()
                wanted.startsWith("app:") -> launch(wanted.removePrefix("app:"))
                else -> _openView.tryEmit(wanted)
            }
        }
    }

    private val gearSound = GearSound()
    private var gearHidProjection = false
    private var gearReturn: Job? = null
    private var gearSettle: Job? = null
    private var gearHeld: Job? = null
    private var gearLook: Job? = null
    private var gearVolumeHold: Job? = null
    private var gearShown = -1
    private var lastUnknownGear = -1
    private var gearPausedFt = false
    private var gearVolumeBefore = -1
    private var gearVolumeSet = -1

    /**
     * Handles vehicle gear-shift events from [CarLifeSession]: debounces transient exits from
     * Reverse/Park so rapid gear sweeps (e.g. P->R->N->D) do not flap projection or sound.
     */
    private fun onGear(s: CarLifeSession, gear: Int): Unit = synchronized(gearSound) {
        if (session !== s) return
        if (gear !in 1..5 && gear != lastUnknownGear) {
            lastUnknownGear = gear
            DiagLog.w(tag, "Head unit sent unrecognized gear code, applying only if sustained | gear=$gear holdMs=$GEAR_HOLD_MS")
        } else if (gear in 1..5) {
            lastUnknownGear = -1
        }
        gearHeld?.cancel()
        gearHeld = null
        if (gear == GearAction.GEAR_REVERSE) {
            cancelGearReturn()
            gearHidProjection = true
        }
        val stopped = gearShown == GearAction.GEAR_REVERSE || gearShown == GearAction.GEAR_PARK
        val stopping = gear == GearAction.GEAR_REVERSE || gear == GearAction.GEAR_PARK
        if (stopped && !stopping) {
            gearHeld = scope.launch {
                delay(GEAR_HOLD_MS)
                synchronized(gearSound) {
                    if (!isActive || session !== s) return@launch
                    gearHeld = null
                    applyGear(s, gear)
                }
            }
            return
        }
        applyGear(s, gear)
    }

    private fun applyGear(s: CarLifeSession, gear: Int) {
        if (gear == gearShown) return
        val wasReverse = gearShown == GearAction.GEAR_REVERSE
        gearShown = gear
        val p = prefs
        val action = when (gear) {
            GearAction.GEAR_REVERSE -> p.gearReverse
            GearAction.GEAR_PARK -> p.gearPark
            else -> GearAction.NONE
        }
        when (gear) {
            GearAction.GEAR_REVERSE -> gearSoundFor(gear, p.gearReverseSound, p.gearReverseLevel)
            GearAction.GEAR_PARK -> gearSoundFor(gear, p.gearParkSound, p.gearParkLevel)
            else -> gearSoundFor(gear, GearAction.SOUND_KEEP, 100)
        }
        if (GearAction.restores(action)) {
            cancelGearReturn()
            carHome(gear)
        } else if (gear != GearAction.GEAR_REVERSE && gearHidProjection && gearReturn == null) {
            // Park acts immediately for sound, but the camera still needs time to close.
            val firstDelay = if (wasReverse && gear == GearAction.GEAR_PARK) GEAR_HOLD_MS else 0L
            requestGearProjectionReturn(s, firstDelay)
        }
        if (action != GearAction.NONE) {
            DiagLog.i(tag, "Car shifted gear, running configured gear action | gear=$gear(${gearName(gear)}) action=$action(${gearActionName(action)})")
            runGearAction(action)
        }
    }

    private fun requestGearProjectionReturn(s: CarLifeSession, firstDelay: Long) {
        gearHidProjection = true
        gearReturn = scope.launch(Dispatchers.Main) {
            delay(firstDelay)
            repeat(GEAR_RETURN_ATTEMPTS) { attempt ->
                synchronized(gearSound) {
                    if (!isActive || session !== s) return@launch
                    val queued = s.requestForeground()
                    DiagLog.i(tag, "Requesting projection foreground return after leaving gear | attempt=${attempt + 1}/$GEAR_RETURN_ATTEMPTS queued=$queued")
                }
                delay(GEAR_RETURN_RETRY_MS)
            }
            synchronized(gearSound) {
                if (!isActive || session !== s) return@launch
                gearHidProjection = false
                gearReturn = null
                DiagLog.w(tag, "Head unit did not confirm projection return after leaving gear | attempts=$GEAR_RETURN_ATTEMPTS")
            }
        }
    }

    private fun onGearProjectionShown(s: CarLifeSession): Unit = synchronized(gearSound) {
        if (session !== s || !gearHidProjection) return
        if (gearReturn == null && gearHeld?.isActive != true) return
        gearHidProjection = false
        cancelGearReturn()
        DiagLog.i(tag, "Head unit confirmed projection return after leaving gear")
    }

    private fun cancelGearReturn() {
        gearReturn?.cancel()
        gearReturn = null
    }

    private fun gearSoundFor(gear: Int, sound: Int, lowerTo: Int) = synchronized(gearSound) {
        gearSettle?.cancel()
        gearSettle = null
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        val ftPlaying = CarPlayer.playing
        val phonePlaying = !ftPlaying && am.isMusicActive
        val before = gearSound.level
        val move = gearSound.shift(sound, lowerTo, ftPlaying || phonePlaying)
        if (move.level != before) {
            CarAudioBus.soundLevel = move.level
            gearPhoneVolume(am, move.level)
            if (move.level < 1f) {
                DiagLog.i(tag, "Ducking car audio volume for gear shift | gear=$gear(${gearName(gear)}) levelPct=${(move.level * 100).toInt()}")
            } else {
                DiagLog.i(tag, "Restoring car audio volume to normal after gear shift | gear=$gear(${gearName(gear)})")
            }
        }
        gearLook?.cancel()
        gearLook = null
        if (sound != GearAction.SOUND_KEEP) {
            gearLook = scope.launch {
                delay(GEAR_LOOK_MS)
                DiagLog.i(tag, "Gear shift audio state settled: ${gearSoundReport(am)} | gear=$gear(${gearName(gear)})")
            }
        }
        if (move.pause) {
            gearPausedFt = ftPlaying
            if (ftPlaying) CarPlayer.pause() else phoneMediaKey(am, android.view.KeyEvent.KEYCODE_MEDIA_PAUSE)
            DiagLog.i(tag, "Paused media playback for gear shift | gear=$gear(${gearName(gear)}) target=${if (ftPlaying) "ft_player" else "phone_media"}")
            if (move.level < 1f) {
                gearSettle = scope.launch {
                    delay(GEAR_SETTLE_MS)
                    synchronized(gearSound) {
                        if (gearSound.settle()) {
                            CarAudioBus.soundLevel = 1f
                            gearPhoneVolume(am, 1f)
                            DiagLog.i(tag, "Restored car audio volume after playback paused in gear | gear=$gear(${gearName(gear)})")
                        }
                    }
                }
            }
        }
        if (move.resume) {
            if (gearPausedFt) {
                if (!prefs.aaOnly && CarPlayer.hasTrack && !CarPlayer.playing) CarPlayer.resume()
            } else {
                phoneMediaKey(am, android.view.KeyEvent.KEYCODE_MEDIA_PLAY)
            }
            DiagLog.i(tag, "Resumed media playback paused by previous gear | gear=$gear(${gearName(gear)}) target=${if (gearPausedFt) "ft_player" else "phone_media"}")
        }
    }

    private fun gearSoundReport(am: android.media.AudioManager): String {
        val stream = android.media.AudioManager.STREAM_MUSIC
        val volume = runCatching { "${am.getStreamVolume(stream)}/${am.getStreamMaxVolume(stream)}" }.getOrDefault("?")
        val bluetooth = runCatching {
            am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS).firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP }?.let { device ->
                val known = prefs.carLifeVehicleAddress.ifBlank { prefs.carBtAddress }
                if (prefs.showOtherDevicesInLogs || known.isNotBlank() && device.address.equals(known, true))
                    device.productName.toString() else "Bluetooth audio"
            }
        }.getOrNull()
        val route = if (CarPlayer.toCar || !phoneSoundOverBluetooth()) "the CarLife sound channel" else "bluetooth"
        return "${CarAudioBus.describe()}, sound goes over $route, phone media volume $volume" +
            (if (savedVolume >= 0) " (phone speaker silenced by FT)" else "") +
            (if (bluetooth != null) ", bluetooth sound connected to '$bluetooth'${if (am.isMusicActive) " and playing" else ""}" else ", no bluetooth sound connected")
    }

    private fun gearPhoneVolume(am: android.media.AudioManager, level: Float) {
        val stream = android.media.AudioManager.STREAM_MUSIC
        val now = runCatching { am.getStreamVolume(stream) }.getOrDefault(-1)
        if (now < 0) return
        if (gearVolumeSet >= 0 && now != gearVolumeSet) {
            gearVolumeBefore = -1
            gearVolumeSet = -1
        }
        val hearsPhone = savedVolume < 0 && phoneSoundOverBluetooth()
        val target = if (level < 1f && hearsPhone) (am.getStreamMaxVolume(stream) * level).toInt() else Int.MAX_VALUE
        val base = if (gearVolumeSet >= 0) gearVolumeBefore else now
        if (target < base) {
            if (gearVolumeSet < 0) gearVolumeBefore = now
            runCatching { am.setStreamVolume(stream, target, 0) }
            gearVolumeSet = target
            holdPhoneVolume(am, target)
        } else if (gearVolumeSet >= 0) {
            gearVolumeHold?.cancel()
            gearVolumeHold = null
            runCatching { am.setStreamVolume(stream, gearVolumeBefore, 0) }
            gearVolumeBefore = -1
            gearVolumeSet = -1
        }
    }

    private fun holdPhoneVolume(am: android.media.AudioManager, target: Int) {
        gearVolumeHold?.cancel()
        gearVolumeHold = scope.launch {
            val stream = android.media.AudioManager.STREAM_MUSIC
            val until = android.os.SystemClock.elapsedRealtime() + GEAR_VOLUME_HOLD_MS
            var said = false
            while (android.os.SystemClock.elapsedRealtime() < until) {
                delay(250)
                synchronized(gearSound) {
                    if (gearVolumeSet != target) return@launch
                    val now = runCatching { am.getStreamVolume(stream) }.getOrDefault(target)
                    if (now > target) {
                        runCatching { am.setStreamVolume(stream, target, 0) }
                        if (!said) DiagLog.i(tag, "Head unit raised phone volume during gear duck, lowering back to target | current=$now target=$target")
                        said = true
                    }
                }
            }
        }
    }

    private fun phoneMediaKey(am: android.media.AudioManager, key: Int): Boolean =
        runCatching {
            am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, key))
            am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, key))
        }.onFailure { DiagLog.w(tag, "Failed to dispatch media key to phone | key=$key(${keyName(key)}) error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }.isSuccess

    private fun gearForget() = synchronized(gearSound) {
        gearSettle?.cancel()
        gearSettle = null
        gearHeld?.cancel()
        gearHeld = null
        cancelGearReturn()
        gearLook?.cancel()
        gearLook = null
        gearVolumeHold?.cancel()
        gearVolumeHold = null
        gearShown = -1
        lastUnknownGear = -1
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        if (gearSound.level < 1f) {
            CarAudioBus.soundLevel = 1f
            gearPhoneVolume(am, 1f)
        }
        gearSound.forget()
        gearHidProjection = false
    }

    private fun gearName(gear: Int): String = when (gear) {
        1 -> "neutral"; 2 -> "park"; 3 -> "drive"; 4 -> "low"; 5 -> "reverse"; else -> "unknown"
    }

    private fun gearActionName(action: Int): String = when (action) {
        GearAction.NONE -> "none"
        GearAction.CAR_SCREEN -> "car_screen"
        GearAction.FT_HOME -> "ft_home"
        GearAction.MAPS -> "maps"
        GearAction.ANDROID_AUTO -> "android_auto"
        else -> "unknown"
    }

    private fun wheelActionName(action: Int): String = when (action) {
        WheelAction.NONE -> "none"
        WheelAction.ANDROID_AUTO -> "android_auto"
        WheelAction.CAR_HOME -> "car_home"
        WheelAction.MAPS -> "maps"
        WheelAction.PHONE_SCREEN -> "phone_screen"
        WheelAction.PLAY_PAUSE -> "play_pause"
        WheelAction.VOICE -> "voice"
        else -> "unknown"
    }

    private fun runGearAction(action: Int) {
        when (action) {
            GearAction.FT_HOME -> _screenKeys.tryEmit(3)
            GearAction.MAPS -> launch(prefs.mapsPackage)
            GearAction.ANDROID_AUTO -> startAndroidAuto()
        }
    }

    private fun runWheelAction(action: Int) {
        when (action) {
            WheelAction.ANDROID_AUTO -> startAndroidAuto()
            WheelAction.CAR_HOME -> _screenKeys.tryEmit(3)
            WheelAction.MAPS -> launch(prefs.mapsPackage)
            WheelAction.PHONE_SCREEN -> phoneScreen()
            WheelAction.PLAY_PAUSE -> if (prefs.aaOnly) AaHeadUnitService.current?.sendKey(85) else mediaKey(85)
            WheelAction.VOICE -> voiceAssistant.press()
        }
    }

    private fun handleHardKey(key: Int, mapped: Int) {
        if ((mapped == 3 || mapped == 4) && CarAssistantPanel.close(this)) return
        if (mapped == 84) {
            voiceAssistant.press()
            return
        }
        val st = _state.value
        when {
            st.aaOverlay -> {
                val aa = AaHeadUnitService.current
                when {
                    aa == null -> Unit
                    mapped in AA_KEYS -> {
                        DiagLog.i(tag, "Forwarded steering wheel key to Android Auto | rawKey=$key mappedKey=$mapped(${keyName(mapped)})")
                        aa.sendKey(mapped)
                        if (mapped == 87 || mapped == 88) catchUp(keyName(mapped))
                    }
                    else -> DiagLog.w(tag, "Steering wheel key has no Android Auto mapping, ignoring | rawKey=$key mappedKey=$mapped(${keyName(mapped)})")
                }
            }
            st.mirroring -> when (mapped) {
                4 -> FTTouchService.instance?.back()
                3 -> mirrorStop()
                in MEDIA_KEYS -> mediaKey(mapped)
                else -> DiagLog.i(tag, "Ignored steering wheel key while mirroring phone | rawKey=$key mappedKey=$mapped(${keyName(mapped)})")
            }
            prefs.aaOnly -> Unit
            else -> when (mapped) {
                in MEDIA_KEYS -> mediaKey(mapped)
                3, 4 -> _screenKeys.tryEmit(mapped)
                else -> DiagLog.i(tag, "Ignored steering wheel key with no FT screen action | rawKey=$key mappedKey=$mapped(${keyName(mapped)})")
            }
        }
    }

    private fun mediaKey(key: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        if (!prefs.aaOnly && (CarPlayer.playing || (CarPlayer.hasTrack && !am.isMusicActive))) {
            when (key) {
                85 -> CarPlayer.toggle()
                126 -> CarPlayer.resume()
                127 -> CarPlayer.pause()
                87 -> CarPlayer.next()
                88 -> CarPlayer.previous()
            }
            DiagLog.i(tag, "Handled steering wheel media key on FT player | key=$key(${keyName(key)})")
            return
        }
        if (phoneMediaKey(am, key)) DiagLog.i(tag, "Forwarded steering wheel media key to active phone app | key=$key(${keyName(key)})")
    }

    private fun aaOverlay(on: Boolean) {
        if (_state.value.aaOverlay != on) aaGestureViewport.reset()
        if (on) mirrorStop()
        _state.update { it.copy(aaOverlay = on) }
        carDisplay.setFrameRateCap(if (on) prefs.aaFps else 0)
        DiagLog.i(tag, "Android Auto overlay ${if (on) "shown" else "hidden"} on car display | aaOverlay=$on")
    }

    private fun launch(pkg: String) {
        if (prefs.aaOnly) return
        val ticket = launchTicket.incrementAndGet()
        soundLater {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent == null) {
                DiagLog.w(tag, "Cannot launch app because package has no launch intent | package=$pkg")
                return@soundLater
            }
            launchIntent(intent, pkg, ticket = ticket)
        }
    }

    private fun carHome(gear: Int? = null) {
        val s = session
        if (s == null || !mediaReady) {
            DiagLog.i(tag, "Cannot switch to car native screen because no car session is active")
            return
        }
        scope.launch(Dispatchers.Main) {
            synchronized(gearSound) {
                if (session !== s || !mediaReady) return@launch
                if (gear == null) {
                    gearHidProjection = false
                    cancelGearReturn()
                } else if (gear != gearShown) {
                    return@launch
                }
                val sent = s.goToCarHome()
                if (gear != null && sent) {
                    gearHidProjection = true
                }
            }
        }
    }

    private fun phoneScreen() {
        if (prefs.aaOnly) return
        val ticket = launchTicket.incrementAndGet()
        soundLater {
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val pkg = runCatching { packageManager.resolveActivity(home, 0)?.activityInfo?.packageName }.getOrNull() ?: "android"
            launchIntent(home, pkg, phone = true, ticket = ticket)
        }
    }

    /**
     * Launches [intent] either on a car-sized VirtualDisplay (via [ActivityOptions.setLaunchDisplayId])
     * or by mirroring the phone's default display, requesting [MediaProjection] permission first if needed.
     */
    private fun launchIntent(intent: Intent, pkg: String, phone: Boolean = intent.hasCategory(Intent.CATEGORY_HOME), ticket: Int = launchTicket.get()) {
        if (prefs.aaOnly) return
        if (ticket != launchTicket.get()) {
            DiagLog.i(tag, "Skipped delayed app launch because a newer launch replaced it | package=$pkg ticket=$ticket currentTicket=${launchTicket.get()}")
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        if (phone && mirror.ready && mirror.ownDisplay) {
            if (Build.VERSION.SDK_INT >= 34) releaseProjection()
            else mirror.close()
        }
        if (!mirror.ready && projection == null && (app.mirrorResultCode == 0 || app.mirrorData == null)) {
            pendingLaunch = PendingLaunch(intent, pkg, phone, ticket)
            if (canShareQuietly()) {
                _state.update { it.copy(mirroring = false, mirrorPackage = pkg) }
                shareQuietly()
                return
            }
            _state.update { it.copy(mirroring = false, mirrorPackage = pkg, waitingForShare = true, shareForSound = false) }
            askForScreenShare()
            return
        }
        if (!mirror.ready && !mirrorOpen(pkg, ownDisplay = !phone)) {
            _state.update { it.copy(mirroring = false, mirrorPackage = pkg) }
            return
        }
        if (ticket != launchTicket.get()) {
            DiagLog.i(tag, "Skipped delayed app launch because a newer launch replaced it | package=$pkg ticket=$ticket currentTicket=${launchTicket.get()}")
            return
        }
        var placed = false
        if (!phone && mirror.ownDisplay && mirror.displayId > 0) {
            placed = runCatching {
                val options = ActivityOptions.makeBasic().setLaunchDisplayId(mirror.displayId)
                startActivity(intent, options.toBundle())
                true
            }.getOrElse { t ->
                DiagLog.w(tag, "Failed to launch app on virtual car display, falling back to phone screen mirror | package=$pkg displayId=${mirror.displayId} error=${t.javaClass.simpleName} message=${t.message ?: "none"}")
                false
            }
            if (!placed) {
                DiagLog.w(tag, "Device blocked placing app on virtual car display; turn off 'Car-sized apps' in Settings to mirror instead | package=$pkg")
            }
        }
        if (!placed) {
            runCatching { startActivity(intent) }.onFailure { DiagLog.e(tag, "Failed to launch app activity | package=$pkg", it) }
        }
        DiagLog.i(tag, "Launched app for projection | package=$pkg target=${if (mirror.ownDisplay) "car_virtual_display" else "phone_mirror"}")
        mirrorStart(pkg, ticket)
    }

    private fun mirrorStart(pkg: String, ticket: Int) {
        if (!mirror.ready && !mirrorOpen(pkg, ownDisplay = true)) {
            _state.update { it.copy(mirroring = false, mirrorPackage = pkg) }
            return
        }
        if (ticket != launchTicket.get()) return
        aaGestureViewport.reset() // AA -> mirror may occur without a touch event.
        _state.update { it.copy(aaOverlay = false, mirroring = true, mirrorPackage = pkg) }
        carDisplay.setFrameRateCap(0)
        watchTurning()
        mirrorJob?.cancel()
        mirrorJob = scope.launch {
            MirrorSink.surface.collect { surface ->
                try {
                    if (surface != null) mirror.show(surface) else mirror.hide()
                } catch (t: Throwable) {
                    DiagLog.e(tag, "Failed to attach or update mirror surface", t)
                }
            }
        }
    }

    /**
     * Obtains or reuses the active [MediaProjection] under [projectionLock], elevating the
     * foreground service type with `MEDIA_PROJECTION` before calling `getMediaProjection`.
     */
    private fun ensureProjection(reason: () -> String, quiet: Boolean = false): MediaProjection? {
        return synchronized(projectionLock) {
            projection?.let { return it }
            val code = app.mirrorResultCode
            val data = app.mirrorData
            if (code == 0 || data == null) {
                if (!quiet) DiagLog.i(tag, "Screen sharing permission not granted yet")
                return null
            }
            try {
                foreground(reason, projection = true, microphone = canRecord())
                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                val mp = mpm.getMediaProjection(code, data)
                forgetGrant(data)
                if (mp == null) {
                    DiagLog.w(tag, "MediaProjection returned null, clearing mirror grant")
                    app.mirrorGranted.value = false
                    return null
                }
                mp.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        soundLater {
                            if (projection !== mp) {
                                DiagLog.d(tag, "Superseded MediaProjection stopped; keeping active projection")
                                return@soundLater
                            }
                            DiagLog.i(tag, "Active MediaProjection stopped, closing mirror and audio capture")
                            projection = null
                            app.mirrorGranted.value = false
                            audio.stop()
                            mirrorJob?.cancel()
                            mirrorJob = null
                            mirror.close()
                            _state.update { it.copy(mirroring = false, mirrorPackage = "") }
                        }
                    }
                }, Handler(Looper.getMainLooper()))
                val previous = projection
                projection = mp
                if (previous != null && previous !== mp) runCatching { previous.stop() }
                mp
            } catch (t: Throwable) {
                DiagLog.e(tag, "Failed to create MediaProjection for screen sharing", t)
                forgetGrant(data)
                app.mirrorGranted.value = false
                null
            }
        }
    }

    private fun forgetGrant(data: Intent) {
        if (app.mirrorData !== data) return
        app.mirrorResultCode = 0
        app.mirrorData = null
    }

    private fun soundLater(block: () -> Unit) {
        runCatching { soundQueue.execute { runCatching { block() }.onFailure { DiagLog.e(tag, "a step of the car sound failed", it) } } }
            .onFailure { DiagLog.d(tag, "Car sound queue is shut down, skipping late audio task") }
    }

    private fun soundToCar() = soundLater { startAudioToCar() }

    private enum class AudioStart { RUNNING, FAILED, SKIPPED }

    private fun startAudioToCar(): AudioStart {
        if (audio.active) return AudioStart.RUNNING
        if (carPlaysOurSound()) return AudioStart.SKIPPED
        if (!canRecord()) {
            DiagLog.w(tag, "Microphone permission missing, projecting video without captured phone audio")
            return AudioStart.SKIPPED
        }
        val mp = ensureProjection({ Lang.str(R.string.note_sound) }, quiet = true) ?: return AudioStart.SKIPPED
        return if (audio.start(mp)) {
            silencePhone()
            AudioStart.RUNNING
        } else AudioStart.FAILED
    }

    private fun carPlaysOurSound(): Boolean {
        if (!phoneSoundOverBluetooth()) return false
        btAudio.open()
        if (!btAudio.ready()) return false
        val playing = btAudio.somethingIsPlaying()
        if (playing != null) {
            val who = try {
                if (prefs.showOtherDevicesInLogs || playing.address.equals(prefs.carLifeVehicleAddress.orEmpty().ifBlank { prefs.carBtAddress }, true))
                    playing.name ?: playing.address else "Bluetooth audio device"
            } catch (_: SecurityException) {
                "car"
            }
            restorePhone()
            audio.stop()
            DiagLog.i(tag, "Phone audio is already playing over Bluetooth, skipping CarLife audio stream | device='$who'")
            return true
        }
        val car = btAudio.theCar(prefs.carBtName, prefs.carLifeVehicleAddress.orEmpty().ifBlank { prefs.carBtAddress }, prefs.carLifeVehicleAddress.orEmpty().isNotBlank())
        if (car != null && btAudio.askCarToPlay(car)) {
            restorePhone()
            return true
        }
        DiagLog.i(tag, "No Bluetooth audio device is taking phone audio, streaming audio over CarLife")
        return false
    }

    private fun silencePhone() {
        if (!prefs.muteWhileProjecting || savedVolume >= 0) return
        if (phoneVolume.mute()) DiagLog.i(tag, "Muted phone speaker so audio plays only on car | savedVolume=$savedVolume")
    }

    private fun restorePhone() {
        if (phoneVolume.restore()) DiagLog.i(tag, "Restored phone speaker volume while preserving user changes")
    }

    private fun canShareQuietly() = !quietShareFailed && QuietShare.allowed(this)

    private fun shareQuietly() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - quietShareAt < 10_000) return
        quietShareAt = now
        runCatching {
            ShareActivity.request(this, quiet = true)
        }.onFailure { DiagLog.w(tag, "Failed to start silent screen sharing request | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    private fun askForScreenShare() {
        DiagLog.i(tag, "Prompting user on phone for screen sharing permission while car waits")
        runCatching {
            ShareActivity.request(this)
        }.onFailure { DiagLog.w(tag, "Failed to open screen sharing prompt activity | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    fun volume(up: Boolean) = soundLater {
        val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
        if (savedVolume >= 0) {
            if (phoneVolume.adjust(up)) {
                DiagLog.i(tag, "Adjusted saved phone disconnect volume (use head unit volume for car) | direction=${if (up) "up" else "down"} savedVolume=$savedVolume")
            }
            return@soundLater
        }
        am.adjustStreamVolume(
            android.media.AudioManager.STREAM_MUSIC,
            if (up) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER,
            android.media.AudioManager.FLAG_SHOW_UI
        )
    }

    private fun mirrorOpen(pkg: String, ownDisplay: Boolean): Boolean {
        val shownName = runCatching { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        val mp = ensureProjection({ Lang.str(R.string.note_showing_app, shownName) }) ?: return false
        return try {
            val useCar = ownDisplay && prefs.carSizedApps && carDisplay.width > 0 && carDisplay.height > 0
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val metrics = if (Build.VERSION.SDK_INT >= 30) {
                wm.maximumWindowMetrics.bounds
            } else {
                val size = android.graphics.Point()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealSize(size)
                android.graphics.Rect(0, 0, size.x, size.y)
            }
            val w = if (useCar) carDisplay.width else metrics.width()
            val h = if (useCar) carDisplay.height else metrics.height()
            val d = if (useCar) prefs.carDensity else resources.displayMetrics.densityDpi
            val ok = mirror.open(mp, w, h, d, useCar, carDisplay.width, carDisplay.height)
            if (ok && !audio.active) soundToCar()
            if (!ok && Build.VERSION.SDK_INT >= 34) releaseProjection()
            ok
        } catch (t: Throwable) {
            DiagLog.e(tag, "Failed to open phone mirror display | package=$pkg ownDisplay=$ownDisplay", t)
            if (Build.VERSION.SDK_INT >= 34) releaseProjection()
            false
        }
    }

    private fun mirrorStop() {
        launchTicket.incrementAndGet()
        mirrorJob?.cancel()
        mirrorJob = null
        val was = mirror.active
        mirror.hide()
        if (_state.value.mirroring) _state.update { it.copy(mirroring = false, mirrorPackage = "") }
        if (was) DiagLog.i(tag, "Stopped phone screen mirroring")
    }

    private fun mirrorClose() {
        mirrorStop()
        stopWatchingTurning()
        restoreRotation()
        soundLater {
            if (releaseProjection()) {
                DiagLog.i(tag, "Released MediaProjection screen sharing grant; next drive will re-acquire")
            }
        }
    }

    private fun releaseProjection(): Boolean {
        val released = synchronized(projectionLock) { projection.also { projection = null } }
        mirrorJob?.cancel()
        mirrorJob = null
        audio.stop()
        restorePhone()
        mirror.close()
        if (released == null) return false
        app.mirrorGranted.value = app.mirrorData != null
        runCatching { released.stop() }
        return true
    }

    private fun home() {
        mirrorStop()
        if (AaHeadUnitService.requestVideoFocus(false, "CarLife FT button")) return
        stopAndroidAuto("you went back to FT")
    }

    private fun stopAndroidAuto(reason: String) {
        aaStartJob?.cancel()
        aaStartJob = null
        aaReturn?.cancel()
        aaReturn = null
        val wasOn = _state.value.aaOverlay
        val wasRunning = AaHeadUnitService.current != null || AaHeadUnitService.state.value.listening
        if (!wasOn && !wasRunning) return
        aaWatch?.cancel()
        aaWatch = null
        if (wasOn) aaOverlay(false)
        CarAudioBus.clear(CarAudioBus.LANE_MEDIA)
        CarAudioBus.clear(CarAudioBus.LANE_SPEECH)
        CarAudioBus.clear(CarAudioBus.LANE_SYSTEM)
        if (wasRunning) AaHeadUnitService.stop(this)
        DiagLog.i(tag, "Stopped embedded Android Auto bridge | reason='$reason'")
    }

    private fun teardown() {
        pendingUsb = null
        manualHotspotProfile = null
        preparation.cancel()
        aaStartJob?.cancel()
        aaStartJob = null
        if (AaHeadUnitService.running) runCatching { AaHeadUnitService.stop(this) }
        if (SuperCast.ready.value) SuperCast.later {
            SuperCast.phoneScreen(true)
            SuperCast.keepAwake(false)
        }
        stopLink()
        stopSoundWatch()
        stopWatchingTurning()
        restoreRotation()
        mediaReady = false
        soundDeclined = false
        blockedSoundNoticed = false
        routePlayer()
        aaAutoLaunched = false
        autoOpened = false
        carPaused = false
        quietShareFailed = false
        quietShareAt = 0L
        aaWatch?.cancel()
        aaWatch = null
        mode = -1
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        releaseWifi()
        _state.value = CarState()
    }

    private fun routePlayer() {
        val linked = mediaReady && session != null && CarAudioBus.open
        val overBluetooth = linked && phoneSoundOverBluetooth() && runCatching {
            btAudio.open()
            btAudio.ready() && btAudio.somethingIsPlaying() != null
        }.getOrDefault(false)
        val want = linked && !overBluetooth
        if (CarPlayer.toCar == want) return
        if (!want && CarPlayer.playing) {
            CarPlayer.pause()
            DiagLog.i(tag, "Car link disconnected, pausing FT player instead of switching to phone speaker")
        }
        CarPlayer.toCar = want
        DiagLog.i(
            tag,
            when {
                want -> "Routed FT music player output to CarLife audio channel"
                overBluetooth -> "Routed FT music player output to Bluetooth audio"
                else -> "Routed FT music player output to phone speaker"
            }
        )
    }

    private val placeholderCover: ByteArray? by lazy {
        runCatching { resources.openRawResource(R.raw.song_placeholder).use { it.readBytes() } }.getOrNull()
    }

    private suspend fun tellCarTheSong(t: Track) {
        val s = session ?: return
        if (songInfoSuspended || !prefs.carSongInfo || !CarPlayer.toCar) return
        if (AaHeadUnitService.music.value.let { it.playing && it.track != null }) return
        val art = MediaLibrary.artBytes(this, t, 240)?.let { big ->
            if (big.size <= 24_000) big else MediaLibrary.artBytes(this, t, 160)
        }?.takeIf { it.size <= 30_000 } ?: placeholderCover
        if (session !== s || songInfoSuspended || !prefs.carSongInfo || !CarPlayer.toCar) return
        if (AaHeadUnitService.music.value.let { it.playing && it.track != null }) return
        val st = CarPlayer.state.value
        runCatching { s.sendSong(t.title, t.artist, t.album, art, t.durationMs, st.count, t.id.toString()) }
            .onFailure { DiagLog.w(tag, "Failed to send current track metadata to head unit | track='${t.title}' error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    private fun songPosition(st: CarPlayer.State) {
        if (AaHeadUnitService.music.value.let { it.playing && it.track != null }) return
        val t = st.track ?: return
        if (t.video || !st.playing || !st.toCar || songInfoSuspended || !prefs.carSongInfo) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastSongPositionAt < 1000) return
        lastSongPositionAt = now
        runCatching { session?.sendSongPosition(st.positionMs) }
    }

    private fun startSoundWatch() {
        if (soundWatch?.isActive == true) return
        soundWatch = scope.launch {
            val am = getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            var heard = 0
            while (true) {
                delay(800)
                val st = _state.value
                checkBlockedSound(am, st)
                val busy = st.waitingForShare || st.aaOverlay || st.mirroring || audio.active || CarPlayer.playing ||
                    CarAudioBus.inCall || soundDeclined || AaHeadUnitService.current != null || session?.projecting != true
                if (busy || !am.isMusicActive) {
                    heard = 0
                    continue
                }
                if (++heard < 2) continue
                heard = 0
                routePhoneSound("the phone is playing")
            }
        }
    }

    private fun routePhoneSound(why: String) {
        if (audio.active) return
        if (phoneSoundOverBluetooth() && btAudio.ready() && btAudio.somethingIsPlaying() != null) return
        if (!canRecord()) return
        if (projection != null || (app.mirrorResultCode != 0 && app.mirrorData != null)) {
            DiagLog.i(tag, "Routing phone audio to car using existing screen share | reason='$why'")
            soundToCar()
            return
        }
        if (canShareQuietly()) {
            DiagLog.i(tag, "Starting silent screen share to route phone audio to car | reason='$why'")
            shareQuietly()
            return
        }
        DiagLog.i(tag, "Prompting for screen share on phone to route audio to car | reason='$why'")
        _state.update { it.copy(waitingForShare = true, shareForSound = true, mirrorPackage = "") }
        askForScreenShare()
    }

    internal fun soundSoon() {
        val st = _state.value
        if (st.waitingForShare || st.aaOverlay || st.mirroring || audio.active) return
        if (CarAudioBus.inCall || soundDeclined || AaHeadUnitService.current != null) return
        if (session?.projecting != true) return
        routePhoneSound("a screen that plays opened on the car")
    }

    private fun checkBlockedSound(am: android.media.AudioManager, st: CarState) {
        if (blockedSoundNoticed || !audio.active) return
        val now = android.os.SystemClock.elapsedRealtime()
        val blocked = SoundCheck.blocked(
            captureRunningMs = now - audio.startedAt,
            msSinceLoud = now - audio.lastLoudAt,
            phonePlaying = am.isMusicActive,
            ftPlaying = CarPlayer.playing,
            androidAuto = st.aaOverlay || AaHeadUnitService.current != null,
            inCall = CarAudioBus.inCall
        )
        if (!blocked) return
        blockedSoundNoticed = true
        DiagLog.i(tag, "Phone is playing media but captured car audio is silent; app blocks audio capture")
        notice(R.string.notice_sound_blocked)
    }

    private fun notice(text: Int) {
        _state.update { it.copy(notice = text) }
        scope.launch {
            delay(8000)
            _state.update { if (it.notice == text) it.copy(notice = 0) else it }
        }
    }

    private fun stopSoundWatch() {
        soundWatch?.cancel()
        soundWatch = null
        if (_state.value.shareForSound) _state.update { it.copy(waitingForShare = false, shareForSound = false) }
    }

    @Suppress("DEPRECATION")
    private fun phoneSize(): Pair<Int, Int>? {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
        val d = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY) ?: return null
        val p = android.graphics.Point()
        d.getRealSize(p)
        return if (p.x > 0 && p.y > 0) p.x to p.y else null
    }

    private fun watchTurning() {
        if (turnWatch != null || mirror.ownDisplay) return
        val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
        val l = object : android.hardware.display.DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId != android.view.Display.DEFAULT_DISPLAY || mirror.ownDisplay) return
                val (w, h) = phoneSize() ?: return
                mirror.resize(w, h)
            }
        }
        dm.registerDisplayListener(l, Handler(Looper.getMainLooper()))
        turnWatch = l
        phoneSize()?.let { (w, h) -> mirror.resize(w, h) }
    }

    private fun stopWatchingTurning() {
        val l = turnWatch ?: return
        turnWatch = null
        val dm = getSystemService(Context.DISPLAY_SERVICE) as android.hardware.display.DisplayManager
        runCatching { dm.unregisterDisplayListener(l) }
    }

    private fun rotate() {
        if (!android.provider.Settings.System.canWrite(this)) {
            DiagLog.i(tag, "Requesting 'Modify system settings' permission to rotate phone for mirroring")
            runCatching {
                startActivity(
                    Intent(android.provider.Settings.ACTION_MANAGE_WRITE_SETTINGS, android.net.Uri.parse("package:$packageName"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }.onFailure { DiagLog.w(tag, "Failed to open system settings permission screen | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
            val back = _state.value.mirrorPackage
            rotateJob?.cancel()
            rotateJob = scope.launch {
                repeat(120) {
                    delay(1000)
                    if (android.provider.Settings.System.canWrite(this@CarLifeService)) {
                        DiagLog.i(tag, "Write settings permission granted, rotating phone for mirroring")
                        turnPhone()
                        if (back.isNotBlank() && _state.value.mirroring) {
                            packageManager.getLaunchIntentForPackage(back)?.let { i ->
                                runCatching { startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                            }
                        }
                        return@launch
                    }
                }
            }
            return
        }
        turnPhone()
    }

    private fun turnPhone() {
        val cr = contentResolver
        runCatching {
            if (savedRotation == null) {
                savedRotation = android.provider.Settings.System.getInt(cr, android.provider.Settings.System.ACCELEROMETER_ROTATION, 1) to
                    android.provider.Settings.System.getInt(cr, android.provider.Settings.System.USER_ROTATION, 0)
            }
            val was = phoneSize()
            val (w, h) = was ?: (0 to 0)
            val upright = h >= w
            val next = if (upright) android.view.Surface.ROTATION_90 else android.view.Surface.ROTATION_0
            android.provider.Settings.System.putInt(cr, android.provider.Settings.System.ACCELEROMETER_ROTATION, 0)
            android.provider.Settings.System.putInt(cr, android.provider.Settings.System.USER_ROTATION, next)
            DiagLog.i(tag, "Requested phone orientation change for mirroring | target=${if (upright) "landscape" else "portrait"}")
            turnJob?.cancel()
            turnJob = scope.launch { watchTheTurn(was) }
        }.onFailure { DiagLog.w(tag, "Failed to change phone orientation | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    private suspend fun watchTheTurn(was: Pair<Int, Int>?) {
        repeat(20) {
            delay(100)
            val now = phoneSize()
            if (now != null && now != was) {
                DiagLog.i(tag, "Phone orientation changed for mirroring | orientation=${if (now.first > now.second) "landscape" else "portrait"} width=${now.first} height=${now.second}")
                mirror.resize(now.first, now.second)
                return
            }
        }
        DiagLog.w(tag, "Phone did not rotate after orientation change; foreground app locks orientation")
    }

    private fun restoreRotation() {
        rotateJob?.cancel()
        rotateJob = null
        turnJob?.cancel()
        turnJob = null
        val (auto, user) = savedRotation ?: return
        savedRotation = null
        runCatching {
            val cr = contentResolver
            android.provider.Settings.System.putInt(cr, android.provider.Settings.System.USER_ROTATION, user)
            android.provider.Settings.System.putInt(cr, android.provider.Settings.System.ACCELEROMETER_ROTATION, auto)
            DiagLog.i(tag, "Restored original phone orientation settings | autoRotate=$auto userRotation=$user")
        }
    }

    private var btWatch: android.content.BroadcastReceiver? = null
    private var usbWatch: android.content.BroadcastReceiver? = null
    @Volatile private var envLoggedAt = -1L
    @Volatile private var directStartedAt = 0L
    @Volatile private var blockerNote = ""
    @Volatile private var lastOtherWifi = -1
    @Volatile private var hotspotStoppedForDirect = false
    @Volatile private var usbStartedAt = 0L
    @Volatile private var usbQuietUntil = 0L
    private var lastUsb = ""

    private fun watchUsb() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                when (i.action) {
                    "android.hardware.usb.action.USB_STATE" -> {
                        val ex = i.extras
                        val flags = ex?.keySet()?.sorted()?.filter { ex.getBoolean(it, false) }.orEmpty()
                        val line = "connected=${ex?.getBoolean("connected") == true} configured=${ex?.getBoolean("configured") == true} activeFlags=[${flags.joinToString().ifBlank { "none" }}]"
                        if (line == lastUsb) return
                        lastUsb = line
                        DiagLog.i("USB", "USB state broadcast changed | $line")
                    }
                    android.hardware.usb.UsbManager.ACTION_USB_ACCESSORY_DETACHED -> {
                        DiagLog.i("USB", "USB accessory detached | accessory='${usbAccessory(i)}'")
                        val detached = accessoryFrom(i)
                        if (pendingUsb != null && pendingUsb == detached) {
                            pendingUsb = null
                            preparation.cancel()
                            _state.update { it.copy(aaPreparation = null) }
                            if (usbLink == null && prefs.autoConnect) startChosenWay()
                        }
                        if (mode == 2 && usbLink != null) usbGone("the cable was unplugged")
                    }
                    android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED, android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED ->
                        DiagLog.i("USB", "USB host device ${if (i.action == android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED) "attached" else "detached"}")
                }
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction("android.hardware.usb.action.USB_STATE")
            addAction(android.hardware.usb.UsbManager.ACTION_USB_ACCESSORY_DETACHED)
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_EXPORTED) else registerReceiver(r, f)
            usbWatch = r
        }.onFailure { DiagLog.w(tag, "Failed to register USB broadcast receiver | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
        val um = getSystemService(Context.USB_SERVICE) as? android.hardware.usb.UsbManager
        runCatching {
            um?.accessoryList?.forEach { a ->
                DiagLog.i("USB", "USB accessory already attached at startup | manufacturer='${a.manufacturer}' model='${a.model}' version='${a.version}' description='${a.description}'")
            }
        }
    }

    private fun accessoryFrom(i: Intent): android.hardware.usb.UsbAccessory? =
        if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_ACCESSORY, android.hardware.usb.UsbAccessory::class.java)
            else @Suppress("DEPRECATION") i.getParcelableExtra(android.hardware.usb.UsbManager.EXTRA_ACCESSORY)

    private fun usbAccessory(i: Intent): String {
        val a = accessoryFrom(i)
        return a?.let { "${it.manufacturer} ${it.model} ${it.version} ${it.description}" } ?: "unknown"
    }

    @SuppressLint("MissingPermission")
    private fun watchCarBluetoothAudio() {
        val r = object : android.content.BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                val device: android.bluetooth.BluetoothDevice? = if (Build.VERSION.SDK_INT >= 33) {
                    i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE, android.bluetooth.BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION") i.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                }
                val known = prefs.carLifeVehicleAddress.orEmpty().ifBlank { prefs.carBtAddress }
                if (!prefs.showOtherDevicesInLogs && (known.isBlank() || device?.address?.equals(known, true) != true)) return
                val who = runCatching { device?.name }.getOrNull() ?: device?.address ?: "a device"
                val what = if (i.action == android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED) "audio" else "calls"
                val state = when (i.getIntExtra(android.bluetooth.BluetoothProfile.EXTRA_STATE, -1)) {
                    android.bluetooth.BluetoothProfile.STATE_CONNECTED -> "connected"
                    android.bluetooth.BluetoothProfile.STATE_CONNECTING -> "connecting"
                    android.bluetooth.BluetoothProfile.STATE_DISCONNECTING -> "disconnecting"
                    android.bluetooth.BluetoothProfile.STATE_DISCONNECTED -> "disconnected"
                    else -> return
                }
                val st = _state.value
                val carLife = when (st.session) {
                    is CarLifeSession.State.Projecting -> "on screen"
                    is CarLifeSession.State.Idle -> "off"
                    else -> "connecting"
                }
                val aa = if (st.aaOverlay) "on the car" else if (AaHeadUnitService.current != null) "starting" else "off"
                DiagLog.i("CarBT", "Car Bluetooth $what profile $state | device='$who' carLifeState=$carLife aaState=$aa")
            }
        }
        val f = android.content.IntentFilter().apply {
            addAction(android.bluetooth.BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
            addAction(android.bluetooth.BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(r, f, Context.RECEIVER_EXPORTED) else registerReceiver(r, f)
            btWatch = r
        }.onFailure { DiagLog.w(tag, "Failed to register car Bluetooth audio receiver | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("FT")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_stat_name)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: () -> String) {
        note = text
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text()))
    }

    override fun onDestroy() {
        preparationScope.cancel()
        bluetoothReconnect?.close(); bluetoothReconnect = null
        prefs.unregisterListener(navigationPreferenceListener)
        teardown()
        soundQueue.shutdown()
        runCatching { soundQueue.awaitTermination(SOUND_DRAIN_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
        releaseWifi()
        btWatch?.let { runCatching { unregisterReceiver(it) } }
        btWatch = null
        usbWatch?.let { runCatching { unregisterReceiver(it) } }
        usbWatch = null
        usbAsk?.let { runCatching { unregisterReceiver(it) } }
        usbAsk = null
        testCableServer?.let { runCatching { it.close() } }
        testCableServer = null
        testCable?.cancel()
        testCable = null
        progressJob?.cancel()
        CarPlayer.onTrack = null
        CarPlayer.onBreak = null
        CarAudioBus.onBreak = null
        runCatching { getSystemService(PowerManager::class.java)?.removeThermalStatusListener(heatListener) }
        scope.cancel()
        writer?.interrupt()
        writer = null
        outbound.clear()
        queuedBytes.set(0)
        CarAudioBus.voice = null
        stopWatchingCalls()
        voiceWriter?.interrupt()
        voiceWriter = null
        voiceOut.clear()
        voiceQueued.set(0)
        btAudio.close()
        CarAudioBus.sink = null
        AaHeadUnitService.onNavigation = null
        instance = null
        _state.value = CarState()
        CarConnection.lifecycleChanged()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
