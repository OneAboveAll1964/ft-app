package app.ft.iccoa

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Display
import android.view.Surface
import app.ft.FTApp
import app.ft.FTTouchService
import app.ft.ShareActivity
import app.ft.aa.AaHeadUnitService
import app.ft.aa.AaSession
import app.ft.aa.AaTouchGestureViewport
import app.ft.aa.AaTouchViewport
import app.ft.core.CarAssistantPanel
import app.ft.core.CarVoiceAssistant
import app.ft.core.CarAudioBus
import app.ft.core.DiagLog
import app.ft.core.Prefs
import app.ft.aa.AaKeep
import app.ft.media.CarPlayer
import app.ft.projection.AudioCapture
import app.ft.projection.CarControls
import app.ft.projection.CarDisplay
import app.ft.projection.CarTouch
import app.ft.projection.TouchProbe
import app.ft.projection.CarTouchZones
import app.ft.projection.CarTouchCalibration
import app.ft.projection.MirrorSink
import app.ft.projection.MirrorTouchMap
import app.ft.projection.MirrorTouchSequence
import app.ft.projection.MirrorTouchCalibration
import app.ft.projection.PhoneMirror
import app.ft.projection.VideoPlan
import app.ft.ui.car.CarScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** FT's presentation and phone controls, independent of the ICCOA wire session. */
class IccoaProjection(
    private val context: Context,
    private val promoteProjection: () -> Unit,
    private val onCarHome: () -> Unit,
    private val onAudio: (ByteArray) -> Unit,
    private val onFailure: (String) -> Unit = {},
    private val onAaConnectionChanged: (Boolean) -> Unit = {},
    private val prefs: Prefs = FTApp.instance.prefs
) : CarControls.Backend {
    private val app get() = FTApp.instance
    private val main = Handler(Looper.getMainLooper())
    private val voiceAssistant by lazy {
        CarVoiceAssistant(context, { prefs }, { state.value.aaOverlay }, showAlice = {
            if (active) CarAssistantPanel.toggle(this)
        }) { AaHeadUnitService.current?.sendKey(84) }
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val display = CarDisplay(context, allowFormatCapabilityProbe = true)
    private val mirror = PhoneMirror()
    private val audio = AudioCapture { CarAudioBus.write(CarAudioBus.LANE_PHONE, it) }
    private val mutableState = MutableStateFlow(CarControls.ScreenState())
    override val state: StateFlow<CarControls.ScreenState> = mutableState
    private val keys = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    override val screenKeys = keys.asSharedFlow()
    private val views = Channel<String>(Channel.CONFLATED)
    override val openView = views.receiveAsFlow()
    private var projection: MediaProjection? = null
    private var mirrorJob: Job? = null
    private var aaJob: Job? = null
    private var aaStartJob: Job? = null
    private var pendingLaunch: Pair<Intent, String>? = null
    // Track whether the active touch gesture (DOWN..UP) was captured by FT controls or outside an overlay viewport.
    private var touchFt = false
    private val aaGestureViewport = AaTouchGestureViewport()
    private var touchBeside = false
    private val mirrorTouches = MirrorTouchSequence()
    private var active = false
    private var displayPlan: VideoPlan? = null
    private var closed = false
    private var soundDeclined = false
    private var ownsAa = false
    private var savedRotation: Pair<Int, Int>? = null
    // Actual captured content dimensions reported by MediaProjection.Callback on Android 14+.
    private var capturedSize: Pair<Int, Int>? = null
    private val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
    private val rotationListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && mirror.ready && capturedSize == null) {
                val (w, h) = phoneSize()
                if (mirror.resize(w, h)) MirrorSink.surface.value?.let { mirror.show(it) }
            }
        }
    }
    private val surfaceGone: (Surface) -> Unit = { surface ->
        onMain { if (mirror.isShowing(surface)) mirror.hide() }
    }

    init { CarControls.attach(this) }

    /** Marshals [block] onto the main looper and skips execution once [close] has been called. */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!closed) block()
        } else main.post { if (!closed) block() }
    }

    /** Starts or reconfigures FT's virtual car display for [plan], routing audio and optionally auto-starting AA. */
    fun start(plan: VideoPlan, onConfig: (ByteArray) -> Unit, onTimedFrame: (ByteArray, Boolean, Long) -> Unit) = onMain {
        if (active && displayPlan == plan) {
            display.requestKeyframe()
            return@onMain
        }
        try {
            val firstStart = !active
            if (!active) {
                active = true
                soundDeclined = false
                CarAudioBus.sink = onAudio
                CarPlayer.toCar = true
                MirrorSink.onGone = surfaceGone
                displayManager.registerDisplayListener(rotationListener, main)
            }
            // Reconfigure only our encoded display. Keep the single-use projection grant,
            // its audio/mirror capture and the Android Auto session across PLAY/resume.
            val oldWidth = display.width
            val oldHeight = display.height
            display.start(plan, onConfig, { _, _ -> }, onTimedFrame,
                onFailure = { projectionFailed(it) },
                alignedStreamLimit = IccoaVideoPlan.streamLimit) { CarScreen() }
            if (!firstStart && (display.width != oldWidth || display.height != oldHeight)) {
                CarTouchCalibration.cancel()
            }
            displayPlan = plan
            mutableState.update { it.copy(
                phase = CarControls.Phase.PROJECTING, via = "ICCOA",
                width = display.streamWidth, height = display.streamHeight, fps = plan.fps
            ) }
            startCapturedAudio()
            if (firstStart) openOnConnect()
        } catch (t: Throwable) {
            projectionFailed(t)
        }
    }

    private fun openOnConnect() {
        val target = prefs.openOnConnect.trim()
        when {
            prefs.shouldAutoStartAa -> startAa()
            target.isEmpty() -> Unit
            target == "maps" -> launchApp(prefs.mapsPackage)
            target == "phone" -> showPhone()
            target.startsWith("app:") -> launchApp(target.removePrefix("app:"))
            else -> views.trySend(target)
        }
    }

    private fun projectionFailed(error: Throwable) {
        stopInternal()
        DiagLog.e("ICCOA", "Could not start FT virtual car display; stopping projection", error)
        onFailure("Could not create FT's car display (${error.javaClass.simpleName})")
    }

    /** Requests an immediate IDR keyframe from the virtual display encoder. */
    fun requestKeyFrame() = onMain { display.requestKeyframe() }

    /** Phone-side button: never require the misaligned HU touch to start calibration. */
    fun startTouchCalibration() = onMain {
        if (!active || state.value.aaOverlay || state.value.mirroring) {
            DiagLog.w("ICCOA", "Cannot start FT touch calibration while Android Auto or phone mirror is active | active=$active aaOverlay=${state.value.aaOverlay} mirroring=${state.value.mirroring}")
            return@onMain
        }
        CarAssistantPanel.close(this)
        CarTouchCalibration.begin(display.width, display.height, prefs.profileId)
        DiagLog.i("ICCOA", "Started FT touch calibration from phone | display=${display.width}x${display.height}")
    }
    /** Clears stored HU touch calibration offsets for the current display dimensions and profile. */
    fun resetTouchCalibration() = onMain {
        if (!active) return@onMain
        CarTouchCalibration.reset(context, display.width, display.height, prefs.profileId)
    }
    /**
     * Translates a raw UIBC [nativeTouch] from HU stream coordinates to FT content coordinates,
     * applies touch calibration, and routes to calibration, FT chrome, Android Auto, phone mirror, or default UI.
     */
    internal fun touch(nativeTouch: CarTouch, video: IccoaVideoConfig) = onMain {
        if (!active) return@onMain
        val raw = IccoaInputEvent.toStream(nativeTouch, video, display.streamWidth, display.streamHeight)
        val (initialX, y) = display.toContent(raw.x, raw.y)
        val second = if (raw.x2 >= 0 && raw.y2 >= 0) display.toContent(raw.x2, raw.y2) else -1 to -1
        // The calibration screen sits above FT controls. AA and phone mirror route their own input.
        if (!state.value.aaOverlay && !state.value.mirroring &&
            CarTouchCalibration.consume(context, raw.action, initialX, y, prefs.profileId)) return@onMain
        // Apply the stored HU X/Y calibration before routing FT, mirror and AA touch.
        val applyCalibration = true
        val (mappedX, mappedY) = if (applyCalibration)
            CarTouchCalibration.correct(context, initialX, y, display.width, display.height, prefs.profileId) else initialX to y
        val (mappedX2, mappedY2) = if (applyCalibration && second.first >= 0 && second.second >= 0)
            CarTouchCalibration.correct(context, second.first, second.second, display.width, display.height, prefs.profileId) else second
        val t = raw.copy(x = mappedX, y = mappedY, x2 = mappedX2, y2 = mappedY2)
        if (TouchProbe.consume(t, display.width, display.height)) return@onMain
        val assistantTouch = CarAssistantPanel.routesTouch(this, t.action)
        if (t.action == CarTouch.DOWN) touchFt = assistantTouch || CarTouchZones.hit(mappedX, mappedY)
        if (touchFt || !state.value.aaOverlay) aaGestureViewport.reset()
        if (touchFt) {
            if (t.action == CarTouch.DOWN) DiagLog.i("ICCOA", "Routing car touch DOWN to FT controls | route=FT content=$mappedX,$mappedY")
            display.dispatchTouch(t)
            return@onMain
        }
        val aa = AaHeadUnitService.current
        when {
            state.value.aaOverlay && aa != null && aa.phase.value >= AaSession.Phase.DISCOVERED -> {
                val config = aa.displayConfig
                aaGestureViewport.route(t, AaTouchViewport.bounds,
                    config?.width ?: prefs.aaWidth, config?.height ?: prefs.aaHeight, aa::sendTouch)
            }
            state.value.mirroring -> {
                if (!mirror.active) return@onMain
                val frame = MirrorSink.frame.value
                val viewport = MirrorTouchMap(
                    display.width, display.height, frame.width, frame.height,
                    mirror.width, mirror.height
                )
                val mapped = viewport.map(mappedX, mappedY, clipToBounds = t.action != CarTouch.DOWN)
                if (t.action == CarTouch.DOWN) {
                    mirrorTouches.reset()
                    touchBeside = mapped == null
                    DiagLog.i("Mirror", "Routing car touch DOWN to phone mirror | car=$mappedX,$mappedY phone=${mapped?.first},${mapped?.second} " +
                        "source=${mirror.width}x${mirror.height} surface=${frame.width}x${frame.height}")
                }
                if (!touchBeside && mapped != null) {
                    val injector = FTTouchService.instance ?: return@onMain
                    fun mappedTouch() = t.mapped { px, py -> viewport.map(px, py, true) ?: mapped }
                    if (t.action == CarTouch.CANCEL) {
                        mirrorTouches.reset()
                        injector.inject(mappedTouch())
                    } else if (t.action == CarTouch.POINTER_DOWN || t.action == CarTouch.POINTER_UP || t.x2 >= 0) {
                        mirrorTouches.beginPinch()?.let { injector.inject(CarTouch(it.action, it.x.toInt(), it.y.toInt())) }
                        injector.inject(mappedTouch())
                    } else {
                        mirrorTouches.accept(t.action, mapped.first, mapped.second, android.os.SystemClock.uptimeMillis()).forEach { cmd ->
                            if (cmd.action == MirrorTouchSequence.TAP) injector.tap(cmd.x, cmd.y, cmd.durationMs)
                            else injector.inject(CarTouch(cmd.action, cmd.x.toInt(), cmd.y.toInt()))
                        }
                    }
                }
            }
            else -> display.dispatchTouch(t)
        }
    }

    /** Dispatches an Android key event from the HU (voice assistant, back/home, media controls, or AA forwarding). */
    fun key(code: Int) = onMain {
        if (!active) return@onMain
        if ((code == 3 || code == 4) && CarAssistantPanel.close(this)) return@onMain
        if (CarTouchCalibration.state.value.step != 0 && (code == 3 || code == 4)) {
            CarTouchCalibration.cancel()
            return@onMain
        }
        // Standard Android voice/search/assist keycodes trigger FT's voice assistant handler.
        if (code == 84 || code == 219 || code == 231) {
            voiceAssistant.wheelPress()
        } else if (state.value.aaOverlay) {
            AaHeadUnitService.current?.sendKey(code)
        } else if (!prefs.aaOnly) when (code) {
            3 -> { goHome(); keys.tryEmit(code) }
            4 -> if (state.value.mirroring) navBack() else keys.tryEmit(code)
            85 -> CarPlayer.toggle()
            87 -> CarPlayer.next()
            88 -> CarPlayer.previous()
            126 -> CarPlayer.resume()
            127 -> CarPlayer.pause()
            else -> keys.tryEmit(code)
        }
    }

    /** Ensures playback audio capture is active, prompting for MediaProjection consent if needed. */
    override fun soundSoon() = onMain {
        if (!active || soundDeclined || audio.active || state.value.waitingForShare || state.value.aaOverlay) return@onMain
        if (projection != null || app.mirrorData != null) startCapturedAudio()
        else if (canRecord()) askShare(forSound = true)
    }

    /** Completes a pending phone-mirror launch or audio capture once screen-share permission is granted. */
    override fun startAudio(context: Context) = onMain {
        if (!active) return@onMain
        val launch = pendingLaunch
        pendingLaunch = null
        mutableState.update { it.copy(waitingForShare = false, shareForSound = false) }
        if (launch != null) launchMirror(launch.first, launch.second) else startCapturedAudio()
    }

    override fun shareDeclined(context: Context, quiet: Boolean) = cancelShareWait()
    override fun cancelShareWait() = onMain {
        if (state.value.shareForSound) soundDeclined = true
        pendingLaunch = null
        mutableState.update { it.copy(waitingForShare = false, shareForSound = false, mirrorPackage = "") }
    }

    private fun canRecord() = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
    private fun startCapturedAudio() {
        if (audio.active || !canRecord()) return
        ensureProjection()?.let { audio.start(it) }
    }

    private fun ensureProjection(): MediaProjection? {
        projection?.let { return it }
        val data = app.mirrorData ?: return null
        val code = app.mirrorResultCode
        if (code == 0) return null
        // Android 14 grants are single-use. Promote the owning service before consuming one.
        return try {
            promoteProjection()
            val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val mp = manager.getMediaProjection(code, data) ?: error("MediaProjection is unavailable")
            projection = mp
            mp.registerCallback(object : MediaProjection.Callback() {
                override fun onCapturedContentResize(width: Int, height: Int) {
                    onMain {
                        if (projection !== mp || width < 1 || height < 1) return@onMain
                        capturedSize = width to height
                        DiagLog.i("Mirror", "Android reported MediaProjection capture size | size=${width}x${height}")
                        if (mirror.resize(width, height)) MirrorSink.surface.value?.let { mirror.show(it) }
                    }
                }
                override fun onStop() {
                    if (projection !== mp) return
                    releaseProjection(stop = false)
                    hideMirror()
                }
            }, main)
            app.mirrorGranted.value = true
            mp
        } catch (t: Throwable) {
            releaseProjection()
            app.mirrorGranted.value = false
            DiagLog.e("ICCOA", "Could not start MediaProjection screen sharing; releasing projection", t)
            null
        } finally {
            if (app.mirrorData === data) {
                app.mirrorData = null
                app.mirrorResultCode = 0
            }
        }
    }

    private fun askShare(forSound: Boolean) {
        mutableState.update { it.copy(waitingForShare = true, shareForSound = forSound) }
        runCatching {
            ShareActivity.request(context)
        }.onFailure { DiagLog.w("ICCOA", "Could not open screen-sharing prompt; user must open FT on phone | error=${it.message ?: it.javaClass.simpleName}") }
    }

    override fun showPhone() = onMain {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val pkg = context.packageManager.resolveActivity(intent, 0)?.activityInfo?.packageName ?: "android"
        launchMirror(intent, pkg)
    }

    override fun launchApp(pkg: String) = onMain {
        context.packageManager.getLaunchIntentForPackage(pkg)?.let { launchMirror(it, pkg) }
    }

    private fun launchMirror(intent: Intent, pkg: String) {
        if (!active || prefs.aaOnly) return
        stopAa()
        val mp = ensureProjection()
        if (mp == null) {
            pendingLaunch = intent to pkg
            mutableState.update { it.copy(mirrorPackage = pkg) }
            askShare(forSound = false)
            return
        }
        // Reuse one display per consent token. Recreating it requires new consent on Android 14+.
        if (!mirror.ready) {
            val (w, h) = capturedSize ?: phoneSize()
            if (!mirror.open(mp, w, h, context.resources.displayMetrics.densityDpi, false, display.width, display.height)) {
                releaseProjection()
                return
            }
        }
        runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)) }
            .onFailure { DiagLog.e("ICCOA", "Could not launch app '$pkg' for phone mirror", it); return }
        CarTouchCalibration.cancel()
        mutableState.update { it.copy(mirroring = true, mirrorPackage = pkg, waitingForShare = false, shareForSound = false) }
        mirrorJob?.cancel()
        mirrorJob = scope.launch {
            MirrorSink.surface.collect { surface ->
                runCatching { if (surface == null) mirror.hide() else mirror.show(surface) }
                    .onFailure { DiagLog.e("ICCOA", "Could not attach phone mirror surface", it) }
            }
        }
        startCapturedAudio()
    }

    @Suppress("DEPRECATION")
    private fun phoneSize(): Pair<Int, Int> {
        val point = android.graphics.Point()
        displayManager.getDisplay(Display.DEFAULT_DISPLAY)?.getRealSize(point)
        return point.x.coerceAtLeast(1) to point.y.coerceAtLeast(1)
    }

    override fun stopMirror() = onMain { hideMirror() }
    private fun hideMirror() {
        mirrorTouches.reset()
        pendingLaunch = null
        mirrorJob?.cancel()
        mirrorJob = null
        mirror.hide()
        restoreRotation()
        mutableState.update { it.copy(mirroring = false, mirrorPackage = "", waitingForShare = false, shareForSound = false) }
    }

    /** Starts or reveals the embedded Android Auto head-unit session sized to the car display. */
    override fun startAa() = onMain {
        if (!active) return@onMain
        if (runCatching { context.packageManager.getPackageInfo(prefs.aaPackage, 0) }.isFailure) return@onMain
        hideMirror()
        if (prefs.aaMatchCar) {
            val (width, height) = IccoaAaSize.fit(display.width, display.height)
            prefs.aaWidth = width
            prefs.aaHeight = height
            DiagLog.i("ICCOA", "Fitted Android Auto resolution to car display | aa=${width}x$height car=${display.width}x${display.height}")
        }
        ownsAa = true
        if (AaHeadUnitService.current == null && !AaHeadUnitService.state.value.listening) {
            AaHeadUnitService.start(context, prefs.aaBluetooth)
        }
        aaJob?.cancel()
        aaJob = scope.launch {
            var lastConnected: Boolean? = null
            AaHeadUnitService.state.collect { aa ->
                val connected = aa.connected
                if (mutableState.value.aaOverlay != aa.showProjection) {
                    aaGestureViewport.reset()
                    DiagLog.i("ICCOA", "Android Auto overlay visibility changed (${if (aa.showProjection) "shown" else "hidden"}) | visible=${aa.showProjection} connected=$connected focus=${aa.videoFocus}")
                    if (aa.showProjection) CarTouchCalibration.cancel()
                    mutableState.update { it.copy(aaOverlay = aa.showProjection) }
                    display.setFrameRateCap(if (aa.showProjection) prefs.aaFps else 0)
                }
                if (lastConnected != connected) {
                    lastConnected = connected
                    onAaConnectionChanged(connected)
                }
            }
        }
        aaStartJob?.cancel()
        val reused = AaHeadUnitService.requestVideoFocus(true, "ICCOA start")
        aaStartJob = if (reused) null else scope.launch {
            AaKeep.switchOn(context, requireAutoConnect = true)
            delay(1500)
            requestAaConnection()
        }
    }

    override fun startAaWireless() = startAa()
    private fun requestAaConnection() {
        runCatching {
            context.sendBroadcast(Intent("com.google.android.apps.auto.wireless.setup.receiver.wirelessstartup.START")
                .setComponent(ComponentName("com.google.android.projection.gearhead",
                    "com.google.android.apps.auto.wireless.setup.receiver.WirelessStartupReceiver"))
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES or Intent.FLAG_RECEIVER_FOREGROUND)
                .putExtra("ip_address", "127.0.0.1").putExtra("projection_port", prefs.aaPort))
        }.onFailure { DiagLog.w("ICCOA", "Failed to send Android Auto wireless startup broadcast | error=${it.message ?: it.javaClass.simpleName}") }
    }

    private fun stopAa() {
        aaJob?.cancel()
        aaJob = null
        aaStartJob?.cancel()
        aaStartJob = null
        if (ownsAa) {
            AaHeadUnitService.stop(context)
            CarAudioBus.clear(CarAudioBus.LANE_MEDIA)
            CarAudioBus.clear(CarAudioBus.LANE_SPEECH)
            CarAudioBus.clear(CarAudioBus.LANE_SYSTEM)
        }
        ownsAa = false
        mutableState.update { it.copy(aaOverlay = false) }
        display.setFrameRateCap(0)
        onAaConnectionChanged(false)
    }

    override fun navBack() = onMain { FTTouchService.instance?.back() }
    override fun navHome() = onMain { FTTouchService.instance?.home() }
    override fun navRecents() = onMain { FTTouchService.instance?.recents() }
    override fun navNotifications() = onMain { FTTouchService.instance?.notifications() }
    override fun rotatePhone() = onMain {
        if (!Settings.System.canWrite(context)) {
            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                android.net.Uri.parse("package:${context.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            return@onMain
        }
        val cr = context.contentResolver
        runCatching {
            if (savedRotation == null) savedRotation = Settings.System.getInt(cr, Settings.System.ACCELEROMETER_ROTATION, 1) to
                Settings.System.getInt(cr, Settings.System.USER_ROTATION, 0)
            val (w, h) = phoneSize()
            Settings.System.putInt(cr, Settings.System.ACCELEROMETER_ROTATION, 0)
            Settings.System.putInt(cr, Settings.System.USER_ROTATION, if (h >= w) Surface.ROTATION_90 else Surface.ROTATION_0)
        }.onFailure { DiagLog.w("ICCOA", "Could not change phone screen rotation | error=${it.message ?: it.javaClass.simpleName}") }
    }

    private fun restoreRotation() {
        val (auto, rotation) = savedRotation ?: return
        savedRotation = null
        runCatching {
            Settings.System.putInt(context.contentResolver, Settings.System.USER_ROTATION, rotation)
            Settings.System.putInt(context.contentResolver, Settings.System.ACCELEROMETER_ROTATION, auto)
        }
    }

    override fun goToCarHome() = onMain { if (active) onCarHome() }
    override fun goHome() = onMain {
        hideMirror()
        if (!AaHeadUnitService.requestVideoFocus(false, "ICCOA FT button")) stopAa()
    }

    private fun releaseProjection(stop: Boolean = true) {
        mirrorJob?.cancel()
        mirrorJob = null
        audio.stop()
        mirror.close()
        capturedSize = null
        val mp = projection
        projection = null
        if (mp != null) {
            app.mirrorGranted.value = false
            if (stop) runCatching { mp.stop() }
        }
    }

    /** Stops projection, AA, audio capture, and display listeners while leaving the backend attached. */
    fun stop() = onMain { stopInternal() }
    private fun stopInternal() {
        views.tryReceive()
        CarAssistantPanel.close(this)
        CarTouchCalibration.cancel()
        MirrorTouchCalibration.cancel()
        active = false
        displayPlan = null
        hideMirror()
        stopAa()
        releaseProjection()
        runCatching { displayManager.unregisterDisplayListener(rotationListener) }
        if (MirrorSink.onGone === surfaceGone) MirrorSink.onGone = null
        if (CarAudioBus.sink === onAudio) {
            CarPlayer.pause()
            CarPlayer.toCar = false
            CarAudioBus.sink = null
        }
        display.stop()
        mutableState.value = CarControls.ScreenState()
    }

    /** Permanently tears down the projection backend, detaches from [CarControls], and cancels its scope. */
    fun close() = onMain {
        stopInternal()
        closed = true
        CarControls.detach(this)
        scope.cancel()
    }
}
