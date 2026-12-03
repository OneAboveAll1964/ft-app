package app.ft.aa

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import app.ft.R
import app.ft.FTApp
import app.ft.core.Prefs
import app.ft.core.CarConnection
import app.ft.core.ServiceLaunches
import app.ft.MainActivity
import app.ft.carlife.NetUtil
import app.ft.core.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import app.ft.core.Lang

/** Observable UI snapshot of the Android Auto head-unit service and active session. */
data class AaState(
    val listening: Boolean = false,
    val port: Int = 0,
    val connected: Boolean = false,
    val phase: AaSession.Phase? = null,
    val deviceName: String = "",
    val bluetooth: String = "idle",
    val selfServer: Boolean = false,
    val hotspot: HotspotInfo? = null,
    val display: AaDisplayConfig? = null,
    val videoFocus: AaVideoFocus = AaVideoFocus.PROJECTED
) {
    /** True when an AA session is connected and holds projected video focus. */
    val showProjection: Boolean get() = connected && videoFocus == AaVideoFocus.PROJECTED
}

/**
 * Foreground Android service implementing an Android Auto head-unit endpoint.
 *
 * Accepts incoming wireless TCP connections (optionally advertised via [AaBluetoothAdvertiser])
 * and also dials the local Android Auto developer head-unit server on loopback (`127.0.0.1`)
 * with exponential backoff via [AaReconnect]. Only one [AaSession] is active at a time,
 * guarded by [AaConnectionOwner].
 */
class AaHeadUnitService : Service() {
    companion object {
        const val ACTION_START = "app.ft.aa.START"
        const val ACTION_STOP = "app.ft.aa.STOP"
        const val EXTRA_BLUETOOTH = "bluetooth"
        private const val CHANNEL = "ft_aa"
        private const val NOTIFICATION_ID = 42

        private val _state = MutableStateFlow(AaState())
        val state: StateFlow<AaState> = _state
        private val videoFocusOwner = AaVideoFocusOwner()
        private val _music = MutableStateFlow(app.ft.core.MusicInfo())
        val music: StateFlow<app.ft.core.MusicInfo> = _music
        internal fun publishMusic(info: app.ft.core.MusicInfo) { _music.value = info }
        private val disconnectHelp = AaDisconnectHelp()
        val disconnectHelpPending: StateFlow<Boolean> = disconnectHelp.pending
        fun dismissDisconnectHelp() = disconnectHelp.dismiss()
        @Volatile var current: AaSession? = null
            private set
        @Volatile var micReady = false
            private set
        private val launches = ServiceLaunches { lifecycleChanged() }
        private val _busy = MutableStateFlow(false)
        val busy: StateFlow<Boolean> = _busy
        val isBusy: Boolean get() = running || launches.hasPending
        @Volatile var running = false
            private set
        private fun lifecycleChanged() {
            _busy.value = isBusy
            CarConnection.lifecycleChanged()
        }

        @Volatile var lastDisconnect = "none"
            private set

        @Volatile var onCarMicWanted: ((Boolean) -> Unit)? = null
        @Volatile var onNavigation: ((app.ft.core.NavigationInfo) -> Unit)? = null

        /** Starts the head-unit foreground service when auto-connect is enabled in preferences. */
        fun start(context: Context, bluetooth: Boolean) {
            if (!FTApp.instance.prefs.autoConnect) {
                DiagLog.i("AA", "FT is switched off, Android Auto is not started")
                return
            }
            val intent = Intent(context, AaHeadUnitService::class.java).setAction(ACTION_START)
                .putExtra(EXTRA_BLUETOOTH, bluetooth)
            launches.dispatch(intent)
            runCatching { context.startForegroundService(intent) }
                .onFailure { launches.finished(); DiagLog.w("AA", "Android blocked starting the Android Auto head-unit foreground service | error=${it.javaClass.simpleName}") }
        }

        /** Forwards car-side 16 kHz PCM audio into the active [AaSession], if any. */
        fun feedCarMicrophone(pcm: ByteArray) {
            current?.feedCarMicrophone(pcm)
        }

        /** Remember explicit UI intent even while discovery/reconnect has no usable channel. */
        fun requestVideoFocus(projected: Boolean, source: String): Boolean {
            videoFocusOwner.select(if (projected) AaVideoFocus.PROJECTED else AaVideoFocus.NATIVE)
            return current?.requestVideoFocus(projected, source) == true
        }

        /** Requests an orderly shutdown of any active session and stops the service. */
        fun stop(context: Context) {
            disconnectHelp.stop()
            if (!isBusy) return
            val intent = Intent(context, AaHeadUnitService::class.java).setAction(ACTION_STOP)
            launches.dispatch(intent)
            runCatching { context.startService(intent) }.onFailure { launches.finished() }
        }
    }

    private val tag = "AA"
    private lateinit var prefs: Prefs
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var server: ServerSocket? = null
    private var acceptJob: Job? = null
    private var dialJob: Job? = null
    private var surfaceJob: Job? = null
    private var bt: AaBluetoothAdvertiser? = null
    private var decoder: AaVideoDecoder? = null
    private val connections = AaConnectionOwner<AaSession>()
    private val reconnect = AaReconnect()
    private var sessionId = 0L

    override fun onCreate() {
        super.onCreate()
        prefs = (application as FTApp).prefs
        running = true
        lifecycleChanged()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, Lang.str(R.string.channel_aa), NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        launches.received(intent)
        if (intent == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        when (intent.action) {
            ACTION_STOP -> {
                shutdown()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_START -> {
                foreground(Lang.str(R.string.note_aa_ready))
                listen(intent.getBooleanExtra(EXTRA_BLUETOOTH, false))
            }
        }
        return START_STICKY
    }

    private fun foreground(text: String) {
        val note = notification(text)
        val canRecord = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (canRecord) {
            val withMic = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            // Starting with MICROPHONE type fails when launched from background on newer Android
            // versions; fall back to CONNECTED_DEVICE alone and mark micReady=false.
            if (runCatching { startForeground(NOTIFICATION_ID, note, withMic) }.isSuccess) {
                micReady = true
                return
            }
        }
        micReady = false
        runCatching { startForeground(NOTIFICATION_ID, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE) }
            .onFailure { DiagLog.w(tag, "Could not promote Android Auto head-unit service to foreground | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    /** Starts the TCP listener, optional Bluetooth wireless advertiser, and local AA self-server dialer. */
    private fun listen(bluetooth: Boolean) {
        if (decoder != null) return
        val port = prefs.aaPort
        val dec = AaVideoDecoder(prefs.aaWidth, prefs.aaHeight)
        decoder = dec
        val run = connections.start()
        disconnectHelp.start()
        surfaceJob = scope.launch {
            AaVideoSink.surface.collect { s -> dec.setSurface(s) }
        }
        if (bluetooth && bt == null) {
            DiagLog.i(tag, "Advertising Android Auto wireless service over Bluetooth and hotspot so the phone can find this head unit | port=$port")
            val advertiser = AaBluetoothAdvertiser(this, port).also { it.start(scope) }
            bt = advertiser
            scope.launch { advertiser.status.collect { s -> connections.withRun(run) { _state.update { it.copy(bluetooth = s) } } } }
            scope.launch { advertiser.info.collect { i -> connections.withRun(run) { _state.update { it.copy(hotspot = i) } } } }
        }
        acceptJob = scope.launch {
            try {
                val ss = NetUtil.listen(port) { isActive } ?: return@launch
                if (!connections.withRun(run) {
                    server = ss
                    _state.update { it.copy(listening = true, port = port) }
                }) {
                    ss.close()
                    return@launch
                }
                DiagLog.i(tag, "Head-unit TCP server listening for Android Auto connections | port=$port")
                while (isActive) {
                    val s = ss.accept()
                    s.tcpNoDelay = true
                    s.keepAlive = true
                    DiagLog.i(tag, "Accepted incoming Android Auto TCP connection | remote=${s.inetAddress.hostAddress} port=${s.port}")
                    // Obtain an idle generation token so concurrent inbound/loopback accepts race cleanly.
                    val token = connections.idleGeneration(run)
                    if (token == null) s.close() else onPhone(s, dec, token, false)
                }
            } catch (t: Throwable) {
                connections.withRun(run) {
                    if (server != null) DiagLog.w(tag, "Head-unit TCP server stopped listening | port=$port error=${t.javaClass.simpleName} message=${t.message ?: "none"}")
                    _state.update { it.copy(listening = false) }
                }
            }
        }
        dialJob = scope.launch {
            var moaned = false
            reconnect.run {
                val token = connections.idleGeneration(run)
                if (token != null) {
                    val candidate = Socket()
                    val s = runCatching {
                        candidate.apply {
                            tcpNoDelay = true
                            keepAlive = true
                            connect(InetSocketAddress("127.0.0.1", prefs.aaSelfPort), 1200)
                        }
                    }.getOrElse { runCatching { candidate.close() }; null }
                    if (s != null) {
                        if (onPhone(s, dec, token, true)) moaned = false
                    } else {
                        // Ask AaKeep to nudge the local AA head-unit server if it is not yet listening.
                        AaKeep.poke(this@AaHeadUnitService)
                        if (!moaned) {
                            DiagLog.d(tag, "Local Android Auto head-unit server is not listening yet; FT will connect once it starts | selfPort=${prefs.aaSelfPort}")
                            moaned = true
                        }
                    }
                    s != null
                } else {
                    // Already connected; pause active probing until release() calls reconnect.wake().
                    true
                }
            }
        }
    }

    /** Attempts to promote socket [s] to the active [AaSession] using generation [token]; closes [s] if rejected. */
    private fun onPhone(s: Socket, dec: AaVideoDecoder, token: Long, selfServer: Boolean): Boolean {
        val accepted = runCatching {
            connections.attach(token, create = {
                val id = ++sessionId
                val since = SystemClock.elapsedRealtime()
                val source = if (selfServer) "developer-server:${s.port}" else "inbound:${s.inetAddress.hostAddress}"
                val sessionJob = SupervisorJob(scope.coroutineContext[Job])
                val sessionScope = CoroutineScope(scope.coroutineContext + sessionJob)
                lateinit var session: AaSession
                session = AaSession(this, s.getInputStream(), s.getOutputStream(), prefs, sessionScope, dec, videoFocusOwner) { reason ->
                    val elapsedMs = SystemClock.elapsedRealtime() - since
                    val state = phoneState()
                    val details = "session=$id source=$source elapsedMs=$elapsedMs $state reason=$reason"
                    DiagLog.i(tag, "Android Auto session ended ($reason) | session=$id source=$source elapsedMs=$elapsedMs $state")
                    runCatching { s.close() }
                    sessionJob.cancel()
                    connections.release(session) { enabled ->
                        disconnectHelp.closed(session.hasStreamed, reason, enabled && prefs.autoConnect, session.remoteBye)
                        lastDisconnect = "${java.util.Date()} $details"
                        current = null
                        _state.update { it.copy(connected = false, phase = null, deviceName = "", selfServer = false, display = null, videoFocus = session.videoFocus.value) }
                        if (enabled) {
                            updateNotification(Lang.str(R.string.note_aa_ready))
                            reconnect.wake()
                        }
                    }
                }
                sessionScope.launch {
                    session.phase.collect { p ->
                        connections.withCurrent(session) {
                            _state.update { it.copy(phase = p, display = session.displayConfig) }
                            if (p == AaSession.Phase.STREAMING) {
                                DiagLog.i(tag, "Android Auto session is now streaming video | session=$id source=$source elapsedMs=${SystemClock.elapsedRealtime() - since}")
                                updateNotification(Lang.str(R.string.note_aa_streaming))
                            }
                        }
                    }
                }
                sessionScope.launch {
                    session.deviceName.collect { n -> connections.withCurrent(session) { _state.update { it.copy(deviceName = n) } } }
                }
                sessionScope.launch {
                    session.videoFocus.collect { focus ->
                        connections.withCurrent(session) { _state.update { it.copy(videoFocus = focus) } }
                    }
                }
                DiagLog.i(tag, "Android Auto session connected; starting protocol handshake | session=$id source=$source ${phoneState()}")
                session
            }) { session ->
                current = session
                _state.update { it.copy(connected = true, phase = AaSession.Phase.CONNECTED, deviceName = "", selfServer = selfServer, display = null, videoFocus = session.videoFocus.value) }
                session.start()
            }
        }.getOrElse {
            DiagLog.w(tag, "Could not attach incoming Android Auto socket to a session | selfServer=$selfServer error=${it.javaClass.simpleName} message=${it.message ?: "none"}")
            false
        }
        if (!accepted) {
            DiagLog.d(tag, "Discarded redundant or already-stopped Android Auto connection | selfServer=$selfServer")
            runCatching { s.close() }
        }
        return accepted
    }

    private fun phoneState(): String = runCatching {
        val power = getSystemService(PowerManager::class.java)
        val keyguard = getSystemService(KeyguardManager::class.java)
        val usb = registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))
        "interactive=${power.isInteractive} keyguard=${keyguard.isKeyguardLocked} deviceLocked=${keyguard.isDeviceLocked} " +
            "usbConnected=${usb?.getBooleanExtra("connected", false)} usbConfigured=${usb?.getBooleanExtra("configured", false)} usbUnlocked=${usb?.getBooleanExtra("unlocked", false)}"
    }.getOrElse { "phone state unavailable: ${it.javaClass.simpleName}" }

    private fun shutdown() {
        disconnectHelp.stop()
        val closing = connections.stop()
        runCatching { server?.close() }
        server = null
        acceptJob?.cancel()
        dialJob?.cancel()
        surfaceJob?.cancel()
        closing?.close("service stopped")
        bt?.stop()
        bt = null
        decoder?.reset()
        decoder = null
        videoFocusOwner.select(AaVideoFocus.PROJECTED)
        _state.value = AaState()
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

    private fun updateNotification(text: String) =
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text))

    override fun onDestroy() {
        shutdown()
        scope.cancel()
        running = false
        lifecycleChanged()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
