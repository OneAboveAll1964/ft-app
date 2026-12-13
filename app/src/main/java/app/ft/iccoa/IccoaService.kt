package app.ft.iccoa

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import app.ft.FTApp
import app.ft.core.CarAudioBus
import app.ft.core.CarCallRoute
import app.ft.core.Prefs
import app.ft.core.CarConnection
import app.ft.core.ServiceLaunches
import app.ft.MainActivity
import app.ft.R
import app.ft.aa.AaHeadUnitService
import app.ft.aa.AaConnectionPreparation
import app.ft.core.ConnectionPreparation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import app.ft.core.CarProtocol
import app.ft.core.DiagLog
import app.ft.core.Lang
import app.ft.core.ProtoWriter
import app.ft.core.VehicleTelemetry
import app.ft.core.VehicleLocation
import app.ft.core.NavigationInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Snapshot of the ICCOA foreground service lifecycle, BLE discovery, and pairing state. */
data class IccoaState(
    val aaPreparation: AaConnectionPreparation.Status? = null,
    val running: Boolean = false,
    val discovery: IccoaDiscoveryState = IccoaDiscoveryState(),
    val status: String = "",
    val pinRequired: Boolean = false,
    val connecting: Boolean = false,
    val connected: Boolean = false
)

/** Independent ICCOA connection, control and WFD lifecycle. */
class IccoaService : Service() {
    private val main = Handler(Looper.getMainLooper())
    // Guards session/media teardown and generation increments across main and network threads.
    private val lifecycle = Any()
    private lateinit var prefs: Prefs
    private val preparationScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val preparation = ConnectionPreparation(preparationScope) {
        AaConnectionPreparation.prepare(this@IccoaService, prefs, this) { status ->
            _state.update { it.copy(aaPreparation = status) }
        }
    }
    private val rememberedCar by lazy { IccoaRememberedCar(this, prefs.profileId) }
    private var pendingCar: IccoaPeer? = null
    private var autoConnectAttempted = false
    private val dropRecovery = IccoaDropRecovery()
    private val normalFallback = IccoaNormalFallback()
    private var recoveryScanScheduled = false
    private val recoveryScan = Runnable {
        recoveryScanScheduled = false
        if (dropRecovery.active && _state.value.running &&
            !_state.value.connecting && !_state.value.connected)
            discovery?.start()
    }
    private fun cancelRecoveryScan() {
        main.removeCallbacks(recoveryScan)
        recoveryScanScheduled = false
    }
    private fun cancelAutomaticConnection() {
        autoConnectAttempted = true
        normalFallback.cancel()
        cancelRecoveryScan()
        dropRecovery.onExplicitOwnerRequest()
    }
    private fun scheduleRecoveryScan(number: Int) {
        if (recoveryScanScheduled) return
        val delayMs = when (number) { 1 -> 0L; 2 -> 3_000L; else -> 6_000L }
        recoveryScanScheduled = true
        DiagLog.i("ICCOA", "Scheduling BLE scan to recover connection to remembered car | attempt=$number/${IccoaDropRecovery.MAX_ATTEMPTS} delayMs=$delayMs")
        main.postDelayed(recoveryScan, delayMs)
    }
    // Monotonic token incremented on every endConnection() to ignore stale callbacks from prior attempts.
    @Volatile private var generation = 0
    private var discovery: IccoaDiscovery? = null
    @Volatile private var session: IccoaSession? = null
    @Volatile private var media: IccoaMediaTransport? = null
    private var projection: IccoaProjection? = null
    private var microphone: IccoaMicrophone? = null
    private var microphoneHook: ((Boolean) -> Unit)? = null
    private var navigationHook: ((NavigationInfo) -> Unit)? = null
    private var latestNavigation = NavigationInfo()
    private var navigationRetries = 0
    // OEM SensorMgr is enabled only while Android Auto is connected or real navigation runs.
    // This is an experimentally verifiable activation hint, never a fabricated GPS fix.
    private var aaSensorAssist = false
    // OEM GPS is also needed for FT's own coordinate/course widgets.
    // Only enabled while an actual ICCOA video projection is established.
    private var ftProjectionSensorAssist = false
    private val navigationSend = object : Runnable {
        override fun run() {
            val connection = session ?: return
            val activation = IccoaNavigation.sensorActivation(latestNavigation, aaSensorAssist, ftProjectionSensorAssist)
            if (connection.sendControl(IccoaNavigation.CONTROL_METHOD,
                    IccoaNavigation.encode(activation))) {
                navigationRetries = 0
                DiagLog.i("ICCOA", "Sent OEM GPS activation hint (${if (activation.active) "enable" else "disable"}) to car | active=${activation.active} guided=${latestNavigation.active} aaConnected=$aaSensorAssist ftProjected=$ftProjectionSensorAssist")
            } else if (navigationRetries++ < 8) {
                main.postDelayed(this, 500)
            }
        }
    }

    private val microphoneRetry = object : Runnable {
        override fun run() {
            if (microphone?.flush() == true) main.postDelayed(this, 500)
        }
    }
    private var projecting = false
    private var foregroundMode: Boolean? = null
    private var lastVideoConfig: IccoaVideoConfig? = null
    private val audioPlayerState = IccoaAudioPlayerState()
    private val audioStateRetry = Runnable { flushAudioState() }
    private var gpsFrameCount = 0L
    private var gpsFixCount = 0L
    private var gearSpeedFrames = 0L
    private var gearSpeedValid = 0L
    private var lastCarGps: IccoaGpsFix? = null
    /** Routes incoming OEM sensor frames (GearInfo and GPS fixes) into [VehicleTelemetry]. */
    private fun onSensorMessage(method: Int, body: ByteArray) {
        if (method == IccoaGearWire.SENSOR_METHOD) {
            gearSpeedFrames++
            if (IccoaGearWire.accept(body)) gearSpeedValid++
            if (gearSpeedFrames <= 3 || gearSpeedFrames and (gearSpeedFrames - 1) == 0L) {
                DiagLog.i("ICCOA", "Received OEM GearInfo sensor frame | count=$gearSpeedFrames valid=$gearSpeedValid payloadBytes=${body.size} rawGear=${VehicleTelemetry.current.value?.gearRaw ?: "NA"} rawSpeed=${VehicleTelemetry.current.value?.gearSpeedRaw ?: "NA"} unit=unconfirmed")
            }
            return
        }
        if (method != IccoaGpsWire.GPS_METHOD) return
        gpsFrameCount++
        val fix = IccoaGpsWire.decode(body)
        if (fix != null) {
            gpsFixCount++
            lastCarGps = fix
            VehicleTelemetry.publish(VehicleLocation(
                source = "ICCOA", receivedAtMs = System.currentTimeMillis(),
                latitude = fix.latitude, longitude = fix.longitude,
                // OEM CarLinkSensorMgr reads Android Location.getLatitude/Longitude.
                // WGS84 is the Android API contract; confirm actual HU values on-road.
                coordinatesUnit = "ANDROID_LOCATION_WGS84",
                speedRaw = fix.speedRaw, headingRaw = fix.headingRaw,
                speedKmh = IccoaGpsUnits.speedKmh(fix.speedRaw),
                headingDegrees = IccoaGpsUnits.headingDegrees(fix.headingRaw),
                speedUnit = "ANDROID_LOCATION_MPS_FLOORED",
                headingUnit = "ANDROID_LOCATION_DEGREES_FLOORED",
                satellitesUsed = fix.satellitesUsed, satellitesVisible = fix.satellitesVisible,
                deviceTimestampRaw = fix.timestampRaw
            ))
        }
        if (gpsFrameCount <= 3 || gpsFrameCount and (gpsFrameCount - 1) == 0L) {
            DiagLog.i("ICCOA", "Received OEM GPS sensor frame from car | count=$gpsFrameCount valid=$gpsFixCount payloadBytes=${body.size} fixPresent=${fix != null} satUsed=${fix?.satellitesUsed ?: -1} satVisible=${fix?.satellitesVisible ?: -1}")
        }
    }

    private var configScheduled = false
    private val requestConfig = object : Runnable {
        override fun run() {
            if (session?.sendControl(24, byteArrayOf()) == true) {
                DiagLog.i("ICCOA", "Requested car capabilities config over control channel | method=24")
            } else if (session != null) main.postDelayed(this, 500)
        }
    }
    private val connectionTimeout = Runnable {
        if (_state.value.connecting) connectionFailed(Lang.str(R.string.iccoa_msg_timeout))
    }

    private var bluetoothCalls: app.ft.core.BluetoothCalls? = null
    private var bluetoothReconnect: app.ft.core.CarBluetoothReconnect? = null
    private var callWatch: Any? = null
    private var callPoll: Job? = null
    @Volatile private var lastAudioMode: Int? = null
    private var callRoute: CarCallRoute? = null
    private var callRouteDispatcher: CoroutineDispatcher? = null
    private var callScope: CoroutineScope? = null

    override fun onCreate() {
        super.onCreate()
        prefs = FTApp.instance.prefs
        instance = this
        CarConnection.lifecycleChanged()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "ICCOA Carlink", NotificationManager.IMPORTANCE_LOW)
        )
        discovery = IccoaDiscovery(this) { result ->
            _state.update { it.copy(discovery = result) }
            maybeAutoConnect(result)
        }
        projection = IccoaProjection(this, ::promoteProjection, {
            session?.sendControl(5, byteArrayOf())
        }, { pcm -> media?.audio(pcm) }, onFailure = ::connectionFailed,
            onAaConnectionChanged = { connected ->
                main.post {
                    if (aaSensorAssist != connected) {
                        aaSensorAssist = connected
                        navigationRetries = 0
                        main.removeCallbacks(navigationSend)
                        DiagLog.i("ICCOA", "Android Auto state changed, updating OEM GPS activation hint | aaConnected=$connected")
                        navigationSend.run()
                    }
                }
            }, prefs = prefs)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        launches.received(intent)
        // Forget is an owner action from the foreground UI and needs no Bluetooth
        // permission, selected protocol, or automatic-connection setting.
        if (intent?.action == FORGET) {
            val wasRunning = _state.value.running
            cancelAutomaticConnection()
            endConnection()
            val key = IccoaTrustedCarKey(this, prefs.profileId).clear()
            val car = rememberedCar.clear()
            IccoaTrustedPin(this, prefs.profileId).clear()
            DiagLog.i("ICCOA", "Cleared remembered car pairing and trust key by owner request | keyCleared=$key carCleared=$car")
            _state.update { it.copy(status = if (key && car) "Pairing removed" else "Could not fully remove pairing; try again") }
            if (!wasRunning) stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == STOP || prefs.carProtocol != CarProtocol.ICCOA || !prefs.autoConnect) {
            cancelAutomaticConnection()
            endConnection()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!hasBluetoothPermission()) {
            cancelAutomaticConnection()
            _state.value = IccoaState(discovery = IccoaDiscoveryState(phase = IccoaPhase.PERMISSION_REQUIRED))
            stopSelf()
            return START_NOT_STICKY
        }
        try { foreground(projecting) } catch (e: SecurityException) {
            cancelAutomaticConnection()
            _state.value = IccoaState(status = "Android permission required: open FT and allow Nearby devices.",
                discovery = IccoaDiscoveryState(phase = IccoaPhase.PERMISSION_REQUIRED))
            stopSelf()
            return START_NOT_STICKY
        }
        if (bluetoothCalls == null) {
            bluetoothCalls = app.ft.core.BluetoothCalls(this).also { it.start() }
        }
        if (bluetoothReconnect == null) {
            bluetoothReconnect = app.ft.core.CarBluetoothReconnect(this, prefs).also { it.start() }
        }
        watchCalls()
        val wasRunning = _state.value.running
        _state.update { it.copy(running = true) }
        when (intent?.action) {
            CONNECT, CONNECT_NORMAL -> intent.getStringExtra("address")?.let { address ->
                cancelAutomaticConnection()
                preparation.cancel()
                connectTo(address, forceCurrentPin = intent.action == CONNECT_NORMAL)
            }
            PIN -> intent.getStringExtra("pin")?.let { pin ->
                cancelAutomaticConnection()
                if (_state.value.pinRequired && pin.matches(Regex("[0-9]{6}"))) {
                    _state.update { it.copy(pinRequired = false, status = "Confirming the code with the car…") }
                    session?.submitPin(pin)
                }
            }
            DISCONNECT -> {
                cancelAutomaticConnection()
                preparation.cancel()
                endConnection()
                _state.update { it.copy(status = "Disconnected") }
            }
            INSPECT -> if (!_state.value.connecting && !_state.value.connected) intent.getStringExtra("address")?.let {
                cancelAutomaticConnection()
                discovery?.inspect(it)
            }
            SCAN -> {
                cancelAutomaticConnection()
                preparation.cancel()
                endConnection()
                _state.update { it.copy(status = "") }
                discovery?.start()
            }
            else -> if (!wasRunning) discovery?.start()
        }
        return START_NOT_STICKY
    }

    /** Evaluates discovery updates for remembered-car auto-connect, drop recovery, or NORMAL fallback. */
    private fun maybeAutoConnect(result: IccoaDiscoveryState) {
        if (!IccoaNormalFallbackAdmission.allows(
                prefs.autoConnect, normalFallback.active,
                prefs.carProtocol == CarProtocol.ICCOA, _state.value.running)) {
            cancelAutomaticConnection()
            return
        }
        if (_state.value.connecting || _state.value.connected) return
        if (result.phase in setOf(IccoaPhase.PERMISSION_REQUIRED, IccoaPhase.BLUETOOTH_OFF, IccoaPhase.LOCATION_OFF)) {
            cancelAutomaticConnection()
            return
        }
        if (normalFallback.active) {
            if (result.phase == IccoaPhase.SCANNING || result.phase == IccoaPhase.SCAN_COMPLETE) {
                val car = normalFallback.select(result.peers, result.phase == IccoaPhase.SCAN_COMPLETE,
                    SystemClock.elapsedRealtime())
                if (car != null) {
                    connectTo(car.address, forceCurrentPin = true)
                    return
                }
            }
            if (result.phase == IccoaPhase.FAILED || result.phase == IccoaPhase.SCAN_COMPLETE) {
                cancelAutomaticConnection()
                _state.update { it.copy(status = "Select the receiver again and enter the current PIN") }
            }
            return
        }
        if (autoConnectAttempted) return
        // Failed discovery consumes only a bounded transport-recovery slot.
        if (result.phase == IccoaPhase.FAILED) {
            if (dropRecovery.active && !recoveryScanScheduled) {
                val next = dropRecovery.onFailure(false, true, true)
                if (next != null) scheduleRecoveryScan(next)
                else {
                    cancelAutomaticConnection()
                    DiagLog.w("ICCOA", "BLE discovery failed and exhausted transport recovery attempts; stopping auto-reconnect")
                }
            } else if (!dropRecovery.active) {
                cancelAutomaticConnection()
            }
            return
        }
        if (result.phase != IccoaPhase.SCANNING &&
            result.phase != IccoaPhase.SCAN_COMPLETE) return
        val car = rememberedCar.select(result.peers, result.phase == IccoaPhase.SCAN_COMPLETE)
        if (car == null) {
            if (dropRecovery.active && result.phase == IccoaPhase.SCAN_COMPLETE &&
                !recoveryScanScheduled) {
                val next = dropRecovery.onFailure(false, true, true)
                if (next != null) scheduleRecoveryScan(next)
                else {
                    cancelAutomaticConnection()
                    DiagLog.w("ICCOA", "Remembered car was not found during recovery scan; stopping auto-reconnect")
                }
            }
            return
        }
        autoConnectAttempted = true
        val attempt = dropRecovery.onInitialRememberedCarAutoSelect()
        DiagLog.i("ICCOA", "Found remembered car, starting automatic connection | attempt=$attempt/${IccoaDropRecovery.MAX_ATTEMPTS}")
        connectTo(car.address)
    }

    /** Restarts BLE discovery to locate the car's current rotating address for a fresh PIN pairing. */
    private fun beginNormalFallback() {
        val previous = pendingCar
        cancelAutomaticConnection()
        endConnection()
        if (!normalFallback.begin(previous, SystemClock.elapsedRealtime())) {
            _state.update { it.copy(status = "Select the receiver again and enter the current PIN") }
            return
        }
        DiagLog.i("ICCOA", "Quick Auth was rejected, restarting BLE scan for fresh PIN pairing")
        _state.update { it.copy(status = "Searching for the car to enter its current PIN…") }
        discovery?.start()
    }

    private fun connectTo(address: String, forceCurrentPin: Boolean = false) {
        endConnection()
        _state.update { it.copy(connecting = true) }
        discovery?.stop()
        preparation.run(prefs.aaPrepareBeforeConnect) { connectReady(address, forceCurrentPin) }
    }

    private fun connectReady(address: String, forceCurrentPin: Boolean) {
        pendingCar = _state.value.discovery.peers.singleOrNull { it.address.equals(address, ignoreCase = true) }
        val known = rememberedCar.matches(pendingCar, _state.value.discovery.peers)
        // Toyota BLE name can be blank and its MAC rotates; OEM EC signature authenticates the peer.
        val trustedCarName = IccoaQuickTrustPolicy.PRIMARY_TRUST_SCOPE
        endConnection(cancelPreparation = false)
        // Mark connecting before stopping discovery: stop can publish SCAN_COMPLETE.
        _state.update { it.copy(connecting = true, status = "Connecting to the car…") }
        discovery?.stop()
        val token = generation
        main.postDelayed(connectionTimeout, 180_000)
        fun current(action: () -> Unit) { main.post { if (generation == token) action() } }
        lateinit var connection: IccoaSession
        val carMicrophone = IccoaMicrophone(
            sendControl = { method, body -> connection.sendControl(method, body) },
            onPcm = { pcm -> if (generation == token) AaHeadUnitService.feedCarMicrophone(pcm) },
            log = { DiagLog.i("ICCOA", it) },
            phoneStateBody = ::phoneState,
            gain = { prefs.iccoaMicGain })
        microphone = carMicrophone
        val hook: (Boolean) -> Unit = { wanted ->
            carMicrophone.setWanted(wanted)
            main.post {
                if (generation == token) {
                    main.removeCallbacks(microphoneRetry)
                    microphoneRetry.run()
                }
            }
        }
        val navHook: (NavigationInfo) -> Unit = { info ->
            main.post {
                if (generation == token) {
                    latestNavigation = info
                    navigationRetries = 0
                    main.removeCallbacks(navigationSend)
                    navigationSend.run()
                }
            }
        }
        connection = IccoaSession(this,
            onStatus = { text -> current { _state.update { it.copy(status = text) } } },
            onPinRequired = { current {
                cancelAutomaticConnection()
                _state.update { it.copy(pinRequired = true, status = "Enter the six-digit code shown by the car") }
            } },
            onReady = { network, peer ->
                // AuthConfirm must only advertise our address after these listeners are bound.
                synchronized(lifecycle) {
                    check(generation == token) { "Connection cancelled" }
                    val transport = IccoaMediaTransport(network, peer,
                        decryptInput = { session?.decryptInput(it) ?: error("Session ended") },
                        onPlay = { config -> current { play(config) } },
                        onPause = { current { pauseProjection() } },
                        onKeyframe = { current { projection?.requestKeyFrame() } },
                        onTouch = { touch, config -> current { projection?.touch(touch, config) } },
                        onKey = { code -> current { projection?.key(code) } },
                        onClosed = { reason, cause -> current {
                            connectionFailed(reason, retryableTransportFailure = cause == IccoaCloseReason.TRANSPORT_FAILURE)
                        } })
                    transport.start()
                    media = transport
                }
                current {
                    _state.update { it.copy(pinRequired = false, status = "Paired. Waiting for the car to start projection…") }
                    navigationRetries = 0
                    navigationSend.run()
                }
            },
            onMessage = { category, method, body ->
                if (category == 4) {
                    if (generation == token) carMicrophone.receive(method, body)
                } else current {
                    if (category == IccoaGpsWire.SENSOR_CATEGORY) onSensorMessage(method, body)
                    else control(category, method, body)
                }
            },
            onClosed = { reason, cause -> current {
                when (cause) {
                    IccoaCloseReason.NORMAL_REQUIRED -> beginNormalFallback()
                    IccoaCloseReason.TRANSPORT_FAILURE -> connectionFailed(reason, retryableTransportFailure = true)
                    IccoaCloseReason.FAILED -> connectionFailed(reason)
                }
            } },
            onControlReady = { current {
                navigationRetries = 0
                main.removeCallbacks(navigationSend)
                navigationSend.run()
            } },
            trustedCarName = trustedCarName,
            tryRememberedPin = IccoaQuickTrustPolicy.mayAttemptQuick(known, true, forceCurrentPin),
            forceCurrentPin = forceCurrentPin, vehicleProfileId = prefs.profileId)
        session = connection
        main.postDelayed({
            if (generation == token && session === connection && gearSpeedFrames > 0L && gpsFrameCount == 0L)
                DiagLog.w("ICCOA", "Car sensor channel is sending gear/speed data without GPS frames; guided navigation may be needed | gearFrames=$gearSpeedFrames gpsFrames=$gpsFrameCount")
        }, 20_000L)
        // Publish only after the captured session has been initialized: AA callbacks
        // arrive on its reader thread and can run as soon as the hook is visible.
        microphoneHook = hook
        navigationHook = navHook
        AaHeadUnitService.onCarMicWanted = hook
        AaHeadUnitService.onNavigation = navHook
        runCatching { connection.start(address) }.onFailure { connectionFailed(it.message ?: "Connection failed") }
    }

    private fun play(config: IccoaVideoConfig) {
        lastVideoConfig = config
        val plan = IccoaVideoPlan.from(config)
        val output = media ?: return
        val projection = projection ?: return
        DiagLog.i("ICCOA", "Starting ICCOA video projection (CBR preferred, VBR fallback allowed) | stream=${plan.streamWidth}x${plan.streamHeight} fps=${plan.fps} requestedFps=${config.fps} bitrateKbps=${plan.bitrate / 1000}")
        projection.start(plan, output::configure, output::frame)
        if (media !== output) return // A synchronous projection failure has already ended this connection.
        if (!ftProjectionSensorAssist) {
            ftProjectionSensorAssist = true
            navigationRetries = 0
            main.removeCallbacks(navigationSend)
            DiagLog.i("ICCOA", "FT projection ready, requesting OEM GPS updates for coordinate widgets")
            navigationSend.run()
        }
        main.removeCallbacks(connectionTimeout)
        output.resume()
        audioPlayerState.play()
        flushAudioState()
        if (!configScheduled) {
            configScheduled = true
            main.postDelayed(requestConfig, 3_000)
        }
        pendingCar?.let { car ->
            if (rememberedCar.remember(car)) DiagLog.i("ICCOA", "Saved authenticated car for automatic reconnect on next launch")
        }
        cancelRecoveryScan()
        dropRecovery.onConnected()
        val screen = projection.state.value
        _state.update { it.copy(connecting = false, connected = true, pinRequired = false,
            status = Lang.str(R.string.iccoa_msg_linked, screen.width, screen.height, screen.fps)) }
        if (CarCallRoute.isMessengerMode(lastAudioMode)) preferCarCallRoute()
    }

    /** Reference 7.62 phone state: no experimental call-state field is advertised. */
    private fun phoneState(voice: Boolean): ByteArray {
        val locked = getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true
        val battery = getSystemService(BatteryManager::class.java)
        val capacity = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val charging = battery?.isCharging == true
        val thermal = getSystemService(PowerManager::class.java)?.currentThermalStatus ?: 0
        return ProtoWriter().bool(2, locked).bool(4, voice)
            .bool(5, capacity in 0..15 && !charging)
            .bool(6, thermal >= PowerManager.THERMAL_STATUS_SEVERE).toByteArray()
    }

    /** Handles incoming ICCOA control-channel requests (port negotiation, play/pause, voice, config, keepalive). */
    private fun control(category: Int, method: Int, body: ByteArray) {
        if (category != 1) return
        when (method) {
            IccoaPortNegotiation.REQUEST -> {
                IccoaPortNegotiation.responseFor(body)?.let { response ->
                    if (session?.sendControl(IccoaPortNegotiation.RESPONSE, response) == true)
                        DiagLog.i("ICCOA", "Answered car sensor port request with bound listener | requestMethod=${IccoaPortNegotiation.REQUEST} responseMethod=${IccoaPortNegotiation.RESPONSE} port=${IccoaPortNegotiation.SENSOR_PORT}")
                }
            }
            4 -> lastVideoConfig?.let(::play)
            5, 41 -> pauseProjection()
            16 -> projection?.key(84) // Same AA voice/search key as the CarLife voice button.
            25 -> runCatching { IccoaCarConfig.describe(body) }
                .onSuccess { DiagLog.i("ICCOA", "Received car capabilities config | $it") }
                .onFailure { DiagLog.w("ICCOA", "Failed to decode car capabilities config | bytes=${body.size} error=${it.javaClass.simpleName}") }
            // OEM ucar.proto ControlIndex 26/27 is the app list request/response, not a keepalive
            // (a Deepal S05 sends 26 once, right after PLAY). FT answers with an empty list because
            // the list's field layout is unknown, so the car is offered no phone app to open.
            26 -> session?.sendControl(27, byteArrayOf())
        }
    }

    private fun pauseProjection() {
        // The car can hide its projection surface without ending capture or Android Auto.
        media?.pause()
        audioPlayerState.pause()
        flushAudioState()
        _state.update { it.copy(status = "Car paused projection") }
    }

    private fun flushAudioState() {
        main.removeCallbacks(audioStateRetry)
        audioPlayerState.flush { session?.sendControl(8, it) == true }?.let {
            val stateLabel = when (it) {
                0 -> "start"
                2 -> "pause"
                3 -> "resume"
                else -> "unknown"
            }
            DiagLog.i("ICCOA", "Queued AAC audio player state ($stateLabel) to car | state=$it ($stateLabel) rateHz=48000 channels=2")
        }
        if (audioPlayerState.pending && session != null) main.postDelayed(audioStateRetry, 500)
    }

    private fun connectionFailed(reason: String, retryableTransportFailure: Boolean = false) {
        DiagLog.w("ICCOA", "ICCOA connection failed: $reason | retryable=$retryableTransportFailure wasConnected=${_state.value.connected}")
        val number = dropRecovery.onFailure(
            _state.value.connected, prefs.autoConnect, retryableTransportFailure
        )
        cancelRecoveryScan()
        normalFallback.cancel()
        endConnection()
        if (number != null) {
            // A new scan is mandatory: Toyota can rotate its BLE address.
            autoConnectAttempted = false
            _state.update { it.copy(status = Lang.str(R.string.iccoa_msg_reconnecting, reason, number, IccoaDropRecovery.MAX_ATTEMPTS)) }
            scheduleRecoveryScan(number)
        } else {
            autoConnectAttempted = true
            _state.update { it.copy(status = Lang.str(R.string.iccoa_msg_retries_stopped, reason)) }
            // A manual receiver selection is still possible after any failure.
            if (_state.value.running) discovery?.start()
        }
    }

    /** Tears down the active session, media transport, sensors, and projection state cleanly. */
    private fun endConnection(cancelPreparation: Boolean = true) {
        if (cancelPreparation) preparation.cancel(reset = false)
        stopCarCallRoute()
        main.removeCallbacks(connectionTimeout)
        main.removeCallbacks(audioStateRetry)
        main.removeCallbacks(requestConfig)
        main.removeCallbacks(microphoneRetry)
        main.removeCallbacks(navigationSend)
        if (AaHeadUnitService.onNavigation === navigationHook) AaHeadUnitService.onNavigation = null
        navigationHook = null
        latestNavigation = NavigationInfo()
        aaSensorAssist = false
        ftProjectionSensorAssist = false
        navigationRetries = 0
        if (AaHeadUnitService.onCarMicWanted === microphoneHook) AaHeadUnitService.onCarMicWanted = null
        microphoneHook = null
        microphone?.close()
        microphone = null
        audioPlayerState.reset()
        configScheduled = false
        synchronized(lifecycle) {
            generation++
            media?.close(); media = null
            session?.stop(); session = null
        }
        projection?.stop()
        lastVideoConfig = null
        lastCarGps = null
        gpsFrameCount = 0L
        gpsFixCount = 0L
        gearSpeedFrames = 0L
        gearSpeedValid = 0L
        VehicleTelemetry.clear("ICCOA")
        _state.update { it.copy(pinRequired = false, connecting = false, connected = false) }
    }

    private fun foreground(withProjection: Boolean) {
        if (foregroundMode == withProjection) return
        val launch = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val note = NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_tile_ft)
            .setContentTitle(Lang.str(R.string.iccoa_msg_notification_title)).setContentText(Lang.str(R.string.iccoa_msg_notification_text))
            .setContentIntent(launch).setOngoing(true).build()
        val type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or
            (if (withProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
        startForeground(NOTIFICATION, note, type)
        foregroundMode = withProjection
    }

    private fun promoteProjection() { foreground(true); projecting = true }
    private fun hasBluetoothPermission(): Boolean = Build.VERSION.SDK_INT < 31 ||
        listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT).all {
            checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED
        }

    private fun ensureCallScope(): CoroutineScope =
        callScope ?: CoroutineScope(SupervisorJob() + Dispatchers.IO).also { callScope = it }

    private fun ensureCallRoute(): CarCallRoute {
        callRoute?.let { return it }
        return CarCallRoute(
            context = this,
            prefs = prefs,
            scope = ensureCallScope(),
            tag = "ICCOA",
            canRoute = { _state.value.connected },
            dispatcher = callRouteDispatcher ?: Dispatchers.Main.immediate
        ).also { callRoute = it }
    }

    private fun preferCarCallRoute() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainExecutor?.execute { preferCarCallRoute() }
            return
        }
        if (!_state.value.connected) return
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        if (!CarCallRoute.isMessengerMode(am.mode)) return
        ensureCallRoute().start(am)
    }

    private fun stopCarCallRoute() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            mainExecutor?.execute { stopCarCallRoute() }
            return
        }
        callRoute?.stop(getSystemService(Context.AUDIO_SERVICE) as? AudioManager)
    }

    private fun onAudioMode(m: Int) {
        if (lastAudioMode != m) {
            val prevDesc = lastAudioMode?.let { "$it(${CarCallRoute.audioModeName(it)})" } ?: "none"
            DiagLog.i("ICCOA", "Android audio mode changed | previous=$prevDesc current=$m(${CarCallRoute.audioModeName(m)})")
            lastAudioMode = m
            if (CarCallRoute.isMessengerMode(m)) preferCarCallRoute() else stopCarCallRoute()
        }
        val calling = CarCallRoute.isCallMode(m)
        if (calling == CarAudioBus.inCall) return
        CarAudioBus.inCall = calling
        DiagLog.i(
            "ICCOA",
            if (calling) "Phone call started, keeping car voice channel closed until call ends | audioMode=$m(${CarCallRoute.audioModeName(m)})"
            else "Phone call ended, resuming normal audio routing | audioMode=$m(${CarCallRoute.audioModeName(m)})"
        )
    }

    private fun watchCalls() {
        if (callWatch != null || callPoll != null) return
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        onAudioMode(am.mode)
        if (Build.VERSION.SDK_INT >= 31) {
            val l = AudioManager.OnModeChangedListener { m -> onAudioMode(m) }
            runCatching { am.addOnModeChangedListener(mainExecutor, l) }
                .onSuccess { callWatch = l }
                .onFailure { DiagLog.w("ICCOA", "Audio mode listener failed, falling back to 1s polling | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
        }
        if (callWatch == null) {
            callPoll = ensureCallScope().launch {
                while (true) {
                    delay(1000)
                    onAudioMode(am.mode)
                }
            }
        }
    }

    private fun stopWatchingCalls() {
        stopCarCallRoute()
        val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (Build.VERSION.SDK_INT >= 31 && am != null) {
            (callWatch as? AudioManager.OnModeChangedListener)?.let { runCatching { am.removeOnModeChangedListener(it) } }
        }
        callWatch = null
        callPoll?.cancel()
        callPoll = null
        CarAudioBus.inCall = false
    }

    override fun onDestroy() {
        preparationScope.cancel()
        cancelAutomaticConnection()
        stopWatchingCalls()
        callScope?.cancel(); callScope = null
        bluetoothReconnect?.close(); bluetoothReconnect = null
        bluetoothCalls?.close(); bluetoothCalls = null
        discovery?.stop(); discovery = null
        endConnection()
        projection?.close(); projection = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        foregroundMode = null
        instance = null
        _state.update { it.copy(running = false) }
        CarConnection.lifecycleChanged()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val CHANNEL = "iccoa_projection"
        private const val NOTIFICATION = 43
        private const val START = "app.ft.iccoa.START"
        private const val STOP = "app.ft.iccoa.STOP"
        private const val SCAN = "app.ft.iccoa.SCAN"
        private const val INSPECT = "app.ft.iccoa.INSPECT"
        private const val CONNECT = "app.ft.iccoa.CONNECT"
        private const val CONNECT_NORMAL = "app.ft.iccoa.CONNECT_NORMAL"
        private const val PIN = "app.ft.iccoa.PIN"
        private const val DISCONNECT = "app.ft.iccoa.DISCONNECT"
        private const val FORGET = "app.ft.iccoa.FORGET"
        private val _state = MutableStateFlow(IccoaState())
        val state: StateFlow<IccoaState> = _state
        @Volatile private var instance: IccoaService? = null
        private val launches = ServiceLaunches()
        /** True while the service is alive or a foreground start intent is still pending delivery. */
        val isBusy: Boolean get() = instance != null || launches.hasPending
        /** Starts the ICCOA foreground service and begins BLE discovery if idle. */
        fun start(context: Context) = send(context, START)
        /** Cancels any active connection and starts a fresh BLE scan. */
        fun scanAgain(context: Context) = send(context, SCAN)
        /** Queries GATT metadata on the peer at [address] without initiating projection. */
        fun inspect(context: Context, address: String) = send(context, INSPECT, address = address)
        /** Connects to [address], using Quick Auth if trusted identity exists. */
        fun connect(context: Context, address: String) = send(context, CONNECT, address = address)
        /** Connects to [address] forcing interactive NORMAL 6-digit PIN pairing. */
        fun connectNormal(context: Context, address: String) = send(context, CONNECT_NORMAL, address = address)
        /** Submits the user-entered 6-digit [pin] to the active GATT bootstrap session. */
        fun submitPin(context: Context, pin: String) = send(context, PIN, pin = pin)
        /** Disconnects the current car session while keeping the service running. */
        fun disconnect(context: Context) = send(context, DISCONNECT)
        /** Clears all persisted Quick Auth keys, remembered car metadata, and stored PINs. */
        fun forget(context: Context) = send(context, FORGET)
        /** Launches on-screen HU touch calibration if a car session is currently connected. */
        fun calibrateTouch() { if (_state.value.connected) instance?.projection?.startTouchCalibration() }
        /** Resets stored HU touch calibration offsets while connected. */
        fun resetTouchCalibration() { if (_state.value.connected) instance?.projection?.resetTouchCalibration() }
        /** Requests service shutdown if currently running or pending launch. */
        fun stop(context: Context) { if (isBusy) send(context, STOP) }
        private fun send(context: Context, action: String, address: String? = null, pin: String? = null) {
            val intent = Intent(context, IccoaService::class.java).setAction(action)
                .putExtra("address", address).putExtra("pin", pin)
            launches.dispatch(intent)
            runCatching {
                if (action == STOP || action == FORGET) context.startService(intent) else context.startForegroundService(intent)
            }.onFailure { launches.finished(); DiagLog.w("ICCOA", "Android refused to start ICCOA service; open FT and try again | action=$action error=${it.javaClass.simpleName}") }
        }
    }
}
