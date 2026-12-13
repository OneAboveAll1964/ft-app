package app.ft.supercast

import android.os.Bundle
import android.view.Surface
import app.ft.FTApp
import app.ft.core.DiagLog
import app.ft.core.CarConnection
import app.ft.core.Prefs
import app.ft.core.Root
import app.ft.server.IFtClient
import app.ft.server.IFtServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.SecureRandom

/**
 * Client-side coordinator and Binder IPC bridge to the privileged SuperCast helper process,
 * which manages virtual displays, app panes, input injection, and screen power controls.
 */
object SuperCast {
    private const val TAG = "SuperCast"

    /** Shared secret authenticating [SuperCastProvider] handshakes and every helper Binder call. */
    val token: String
        get() {
            val stored = FTApp.instance.prefs.supercastToken
            return if (stored.isNotEmpty()) stored else freshToken()
        }
    @Volatile private var server: IFtServer? = null
    /** UID of the currently attached helper process (typically shell 2000 or root 0), or -1. */
    @Volatile var helperUid: Int = -1

    private val _ready = MutableStateFlow(false)
    /** Emits `true` while an authenticated [IFtServer] helper Binder is connected and alive. */
    val ready: StateFlow<Boolean> = _ready
    // Guards server attachment, token rotation, ready state, and active startup count.
    private val lifecycleLock = Any()
    // Incremented on drop() so queued async tasks from a dead session become no-ops.
    private val generation = java.util.concurrent.atomic.AtomicLong()
    // Tracks in-flight startup reservations so concurrent callers wait instead of rotating the token.
    private val starting = java.util.concurrent.atomic.AtomicInteger()
    /** True when the helper is connected or a startup handshake is currently in progress. */
    val isBusy: Boolean get() = _ready.value || starting.get() > 0

    /** Binder callback endpoint handed to the helper via [SuperCastProvider]. */
    val client: IFtClient = object : IFtClient.Stub() {
        override fun onServer(bound: IFtServer?, sent: String?) = synchronized(lifecycleLock) {
            if (sent != token) {
                DiagLog.w(TAG, "Rejected SuperCast helper registration with mismatched handshake token")
                return
            }
            if (bound == null) {
                drop()
                return
            }
            if (server !== bound) forgetPanes()
            server = bound
            runCatching {
                bound.asBinder().linkToDeath({
                    // Guard against clobbering a newer server if a reconnect raced with death.
                    synchronized(lifecycleLock) { if (server === bound) drop() }
                    DiagLog.w(TAG, "SuperCast helper process died; dropping active session | uid=$helperUid")
                }, 0)
            }.onFailure { drop(); return }
            _ready.value = true
            CarConnection.lifecycleChanged()
            DiagLog.i(TAG, "SuperCast helper connected and ready | uid=$helperUid")
        }

        override fun onEvent(event: Bundle?) {
            DiagLog.i(TAG, "Received event from SuperCast helper | event=${event?.getString("event") ?: "unknown"}")
        }

        override fun onAudio(pcm: ByteArray?, sampleRate: Int, channels: Int) = Unit
    }

    /** Generates and persists a new 24-byte hex handshake token, invalidating prior helpers. */
    fun freshToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        val made = bytes.joinToString("") { "%02x".format(it) }
        FTApp.instance.prefs.supercastToken = made
        return made
    }

    /** Detaches the current helper, rotates [token], bumps [generation], and notifies listeners. */
    fun drop() = synchronized(lifecycleLock) {
        // A disconnected helper cannot reattach after a profile becomes selectable.
        freshToken()
        generation.incrementAndGet()
        server = null
        forgetPanes()
        _ready.value = false
        CarConnection.lifecycleChanged()
    }

    /** Sends an authenticated command [request] to the helper, dropping the session if IPC fails. */
    fun call(request: Bundle): Bundle? {
        val bound = server ?: return null
        request.putString("token", token)
        return runCatching { bound.call(request) }
            .onFailure {
                val cmd = request.getString("do") ?: "unknown"
                DiagLog.w(TAG, "SuperCast helper IPC call failed; dropping session | command=$cmd error=${it.javaClass.simpleName} detail=${it.message ?: "none"}")
                if (server === bound) drop()
            }
            .getOrNull()
    }

    private fun callWith(surface: Surface, request: Bundle): Bundle? {
        val bound = server ?: return null
        request.putString("token", token)
        return runCatching { bound.withSurface(surface, request) }
            .onFailure {
                val cmd = request.getString("do") ?: "unknown"
                DiagLog.w(TAG, "SuperCast helper surface IPC call failed; dropping session | command=$cmd error=${it.javaClass.simpleName} detail=${it.message ?: "none"}")
                if (server === bound) drop()
            }
            .getOrNull()
    }

    private fun ask(what: String, build: Bundle.() -> Unit = {}): Bundle? =
        call(Bundle().apply { putString("do", what); build() })

    /** Verifies round-trip Binder connectivity with the helper. */
    fun ping(): Boolean = ask("ping")?.getString("pong") == "ft"

    // Pane name -> (display, package) last started there, so a reattached surface never restarts its app.
    private val started = java.util.concurrent.ConcurrentHashMap<String, Pair<Int, String>>()
    // Pane name -> whether it shows its app, for panes currently on the car screen.
    private val showing = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    // Phone screen mode last asked of this helper: true dark, false lit while managed, null the phone's own.
    @Volatile private var screenAsked: Boolean? = null
    // True while the phone is lit instead of dark because no pane on the car could show its app.
    @Volatile private var litForFailedPane = false

    // Pane and screen bookkeeping belongs to one helper; a lost or replaced helper starts clean.
    private fun forgetPanes() {
        started.clear()
        showing.clear()
        screenAsked = null
        litForFailedPane = false
    }

    // Runs [update] only if no drop() happened since [session] began, so a late answer never leaks into a new helper.
    private inline fun <T> inSession(session: Long, update: () -> T): T? = synchronized(lifecycleLock) {
        if (generation.get() == session) update() else null
    }

    /**
     * Creates or reattaches a virtual display pane backed by [surface] and starts [packageName] on it
     * unless the pane already runs it. Returns the display ID, or -1 if no display could be made.
     */
    fun openPane(name: String, surface: Surface, width: Int, height: Int, dpi: Int, packageName: String?): Int {
        val session = generation.get()
        val answer = callWith(surface, Bundle().apply {
            putString("do", "open")
            putString("name", name)
            putInt("width", width)
            putInt("height", height)
            putInt("dpi", dpi)
        })
        val display = answer?.getInt("display", -1) ?: -1
        if (display < 0) {
            paneFailed(session, name, packageName, display, "no display")
            return -1
        }
        // Started separately from "open" so a refused start is noticed instead of leaving the phone dark.
        if (!packageName.isNullOrEmpty() && started[name] != display to packageName) {
            if (!launch(name, packageName)) {
                inSession(session) { started.remove(name) }
                paneFailed(session, name, packageName, display, "app did not start")
                return display
            }
            inSession(session) { started[name] = display to packageName }
        }
        paneShown(session, name)
        return display
    }

    /** Lights a phone FT darkened when no pane on the car shows its app, so a failed start leaves the phone usable. */
    private fun paneFailed(session: Long, name: String, packageName: String?, display: Int, reason: String) {
        val relight = inSession(session) {
            showing[name] = false
            screenAsked == true && !litForFailedPane && !showing.containsValue(true)
        } == true
        val relit = relight && screenMode(dark = false) == true
        if (relit) inSession(session) { litForFailedPane = true }
        // A pane without a display is already reported by its caller; only a refused app or a relit phone is news.
        if (relit || display >= 0) {
            DiagLog.w(TAG, "SuperCast pane could not show its app${if (relit) "; phone screen turned back on so the phone stays usable" else ""} | pane=$name pkg=${packageName ?: "none"} displayId=$display reason=$reason")
        }
    }

    /** Marks [name] as showing its app and darkens the phone again if a failed pane had kept it lit. */
    private fun paneShown(session: Long, name: String) {
        val darken = inSession(session) {
            showing[name] = true
            litForFailedPane && screenAsked == true
        } == true
        if (darken && screenMode(dark = true) == true) {
            inSession(session) { litForFailedPane = false }
            DiagLog.i(TAG, "SuperCast pane shows its app; phone screen dark again as set | pane=$name")
        }
    }

    /** Null means the helper accepted the launch; otherwise returns a diagnostic error. */
    fun openAlicePane(name: String, surface: Surface, width: Int, height: Int, dpi: Int): String? {
        val answer = callWith(surface, Bundle().apply {
            putString("do", "assistant-open")
            putString("name", name)
            putInt("width", width)
            putInt("height", height)
            putInt("dpi", dpi)
        }) ?: return "helper"
        return if (answer.getBoolean("ok")) null else answer.getString("error", "display")
    }

    /** Queries the current assistant pane state (`"helper"` if the helper is unreachable). */
    fun alicePaneStatus(name: String): String =
        ask("assistant-status") { putString("name", name) }?.getString("state") ?: "helper"

    /** Destroys the named virtual display pane and its hosted tasks on the helper side. */
    fun closePane(name: String) {
        started.remove(name)
        showing.remove(name)
        ask("close") { putString("name", name) }
    }

    /** Detaches the output [Surface] from [name] while keeping its virtual display alive. */
    fun detachPane(name: String) {
        showing.remove(name)
        ask("detach") { putString("name", name) }
    }

    /** Launches [packageName] onto the already-open virtual display [name]. */
    fun launch(name: String, packageName: String): Boolean =
        ask("launch") { putString("name", name); putString("package", packageName) }?.getBoolean("ok") == true

    // Serialized off-main worker for display/lifecycle IPCs so they don't block Compose or Binder threads.
    private val queue = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "ft-supercast").apply { isDaemon = true }
    }

    /** Enqueues [block] on the SuperCast worker thread, skipping execution if [drop] occurs first. */
    fun later(block: () -> Unit) {
        val expected = generation.get()
        runCatching { queue.execute {
            if (generation.get() == expected) {
                runCatching(block).onFailure { DiagLog.w(TAG, "Queued SuperCast helper operation failed | error=${it.javaClass.simpleName} detail=${it.message ?: "none"}") }
            }
        } }
    }

    /** Release borrowed surfaces even when a helper generation has been cancelled. */
    fun surfaceLater(surface: Surface, block: (Surface) -> Unit) {
        val expected = generation.get()
        try {
            queue.execute {
                try {
                    if (generation.get() == expected) block(surface)
                } catch (e: Exception) {
                    DiagLog.w(TAG, "Queued SuperCast surface operation failed | error=${e.javaClass.simpleName} detail=${e.message ?: "none"}")
                } finally {
                    surface.release()
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            surface.release()
        }
    }

    // Dedicated thread for touch injection so pointer events never queue behind slow pane operations.
    private val touchThread = java.util.concurrent.Executors.newSingleThreadExecutor { task ->
        Thread(task, "ft-supercast-touch").apply { isDaemon = true }
    }
    private val waiting = java.util.concurrent.atomic.AtomicInteger(0)

    /** Forwards a pointer event in view coordinates to the helper for injection on pane [name]. */
    fun touch(name: String, event: android.view.MotionEvent, fromWidth: Int, fromHeight: Int) {
        // Snapshot synchronously, Compose recycles the MotionEvent after the callback.
        if (event.pointerCount !in 1..2) return
        val action = event.action
        val xs = FloatArray(event.pointerCount) { event.getX(it) }
        val ys = FloatArray(event.pointerCount) { event.getY(it) }
        val ids = IntArray(event.pointerCount) { event.getPointerId(it) }
        if (server == null) return
        val expected = generation.get()
        val moving = action == android.view.MotionEvent.ACTION_MOVE
        // Coalesce/drop excess MOVE events under IPC backpressure while preserving DOWN/UP edges.
        if (moving && waiting.get() > 2) return
        waiting.incrementAndGet()
        runCatching {
            touchThread.execute {
                try {
                    if (generation.get() != expected) return@execute
                    ask("touch") {
                        putString("name", name)
                        putInt("action", action)
                        putFloatArray("xs", xs)
                        putFloatArray("ys", ys)
                        putIntArray("ids", ids)
                        putInt("from", fromWidth)
                        putInt("fromHeight", fromHeight)
                    }
                } finally {
                    waiting.decrementAndGet()
                }
            }
        }.onFailure { waiting.decrementAndGet() }
    }

    /** Injects an Android key event into the virtual display [name]. */
    fun key(name: String, keyCode: Int) {
        ask("key") { putString("name", name); putInt("key", keyCode) }
    }

    /** Queries the helper for launchable `(packageName, label)` pairs available to SuperCast. */
    fun apps(): List<Pair<String, String>> {
        val answer = ask("apps") ?: return emptyList()
        val packages = answer.getStringArrayList("packages") ?: return emptyList()
        val labels = answer.getStringArrayList("labels") ?: return emptyList()
        return packages.mapIndexed { index, pkg -> pkg to (labels.getOrNull(index) ?: pkg) }
    }

    /** Requests the helper to toggle the phone's physical screen power state. */
    fun phoneScreen(on: Boolean): Boolean? {
        if (on) {
            screenAsked = null
            litForFailedPane = false
        }
        return ask("screen") { putBoolean("on", on) }?.getBoolean("ok")
    }

    /** Requests the helper to dim/blank the phone display while optionally auto-managing wake state. */
    fun manageScreen(darkenByItself: Boolean): Boolean? {
        val session = generation.get()
        val ok = screenMode(dark = darkenByItself)
        if (ok == true) inSession(session) {
            screenAsked = darkenByItself
            litForFailedPane = false
        }
        return ok
    }

    // Managed mode: dark goes dark at once and after each timeout; lit stays on until the power button.
    private fun screenMode(dark: Boolean): Boolean? =
        ask("screen") { putBoolean("on", false); putBoolean("auto", dark) }?.getBoolean("ok")

    /** Notifies the helper that the phone power button was pressed so screen management can yield. */
    fun powerPressed() {
        ask("power")
    }

    /** Controls whether the helper holds a wake lock / keep-screen-on state on the phone. */
    fun keepAwake(on: Boolean, wake: Boolean = false): Boolean? =
        ask("awake") { putBoolean("on", on); putBoolean("wake", wake) }?.getBoolean("ok")

    /** Stops the remote helper process and clears local Binder state. */
    fun stopAll() {
        ask("stop")
        drop()
    }

    /** Reserve the selected vehicle before handing work to a thread or coroutine. */
    fun prepareStart(bridge: Boolean = false, prefs: Prefs = FTApp.instance.prefs): StartRequest {
        synchronized(lifecycleLock) { starting.incrementAndGet() }
        CarConnection.lifecycleChanged()
        return StartRequest(prefs, bridge)
    }

    /**
     * Scoped startup reservation created by [prepareStart]. Guarantees the [starting] counter is
     * decremented exactly once whether [start] completes or [close] is invoked on cancellation.
     */
    class StartRequest internal constructor(private val prefs: Prefs, private val bridge: Boolean) : AutoCloseable {
        // 0 = pending, 1 = start() active, 2 = completed or cancelled.
        private val state = java.util.concurrent.atomic.AtomicInteger()

        /** Runs the helper startup flow; no-ops and returns false if already started or closed. */
        fun start(context: android.content.Context): Boolean {
            if (!state.compareAndSet(0, 1)) return false
            try {
                return if (bridge) startOverBridge(context) else start(context, prefs)
            } catch (error: Exception) {
                if (error is java.util.concurrent.CancellationException) throw error
                DiagLog.w(TAG, "SuperCast helper startup failed | mode=${if (bridge) "bridge" else "auto"} error=${error.javaClass.simpleName} detail=${error.message ?: "none"}")
                return false
            } finally {
                state.set(2)
                finishStart()
                CarConnection.lifecycleChanged()
            }
        }

        override fun close() {
            // Cancellation must not release a request whose blocking worker is still running.
            if (state.compareAndSet(0, 2)) {
                finishStart()
                CarConnection.lifecycleChanged()
            }
        }
    }

    /** Starts the helper on a background thread using a [prepareStart] reservation. */
    fun startAsync(context: android.content.Context, bridge: Boolean = false) {
        val request = prepareStart(bridge)
        try {
            Thread {
                runCatching { request.start(context) }
                    .onFailure { DiagLog.w(TAG, "Background SuperCast helper setup failed | bridge=$bridge error=${it.javaClass.simpleName} detail=${it.message ?: "none"}") }
            }.start()
        } catch (error: Throwable) {
            request.close()
            throw error
        }
    }

    /** Synchronously starts the helper using the app's default [Prefs]. */
    fun start(context: android.content.Context): Boolean = start(context, FTApp.instance.prefs)

    // Attempts launch backends in priority order: remembered root, Shizuku, root fallback, then local ADB.
    private fun start(context: android.content.Context, prefs: Prefs): Boolean {
        if (_ready.value) return true
        val fresh = beginStart()
        CarConnection.lifecycleChanged()
        try {
            if (prefs.supercastWay == WAY_ROOT && Root.ensure()) {
                if (Helper.startWithRoot(context, fresh) { _ready.value }) {
                    DiagLog.i(TAG, "SuperCast helper is ready via remembered root mode | way=$WAY_ROOT uid=$helperUid")
                    return true
                }
            }
            if (ShizukuSupport.hasPermission()) {
                if (ShizukuSupport.startHelper(context, fresh)) {
                    val up = waitForHandshake()
                    if (up) {
                        prefs.supercastWay = WAY_SHIZUKU
                        DiagLog.i(TAG, "SuperCast helper is ready via Shizuku | way=$WAY_SHIZUKU uid=$helperUid")
                        return true
                    } else {
                        DiagLog.w(TAG, "SuperCast helper launched via Shizuku but did not connect within 6s; trying next backend")
                    }
                }
            }
            if (Root.ensure()) {
                if (Helper.startWithRoot(context, fresh) { _ready.value }) {
                    prefs.supercastWay = WAY_ROOT
                    DiagLog.i(TAG, "SuperCast helper is ready via root | way=$WAY_ROOT uid=$helperUid")
                    return true
                }
                DiagLog.w(TAG, "Root access is available but SuperCast helper failed to connect; trying local ADB bridge")
            }
            return when (Helper.startWithAdb(context, fresh)) {
                Helper.Adb.STARTED -> {
                    val up = waitForHandshake()
                    if (up) {
                        prefs.supercastWay = WAY_BRIDGE
                        DiagLog.i(TAG, "SuperCast helper is ready via local ADB bridge | way=$WAY_BRIDGE uid=$helperUid")
                    } else {
                        DiagLog.w(TAG, "SuperCast helper launched over local ADB bridge but did not connect within 6s")
                    }
                    up
                }
                Helper.Adb.NOT_ALLOWED -> {
                    DiagLog.w(TAG, "Local ADB bridge rejected connection; user must allow USB debugging prompt on phone | result=NOT_ALLOWED")
                    false
                }
                Helper.Adb.NO_BRIDGE -> {
                    DiagLog.w(TAG, "Local ADB TCP bridge is not active; cannot start SuperCast helper automatically | result=NO_BRIDGE")
                    false
                }
                Helper.Adb.FAILED -> false
            }
        } finally {
            finishStart()
            CarConnection.lifecycleChanged()
        }
    }

    // Polls up to 6 seconds (24 x 250ms) for the spawned helper to call back via SuperCastProvider.
    private fun waitForHandshake(): Boolean {
        repeat(24) {
            if (_ready.value) return true
            Thread.sleep(250)
        }
        return _ready.value
    }

    /** Starts the helper explicitly via the local ADB debug bridge (used by guided setup). */
    fun startOverBridge(context: android.content.Context): Boolean {
        val fresh = beginStart()
        CarConnection.lifecycleChanged()
        try {
            val result = Helper.startWithAdb(context, fresh)
            val reason = when (result) {
                Helper.Adb.STARTED -> "helper launched"
                Helper.Adb.NOT_ALLOWED -> "ADB authorization required"
                Helper.Adb.NO_BRIDGE -> "ADB TCP bridge unavailable"
                Helper.Adb.FAILED -> "launch failed"
            }
            DiagLog.i(TAG, "Guided local ADB bridge launch finished ($reason) | result=$result")
            return result == Helper.Adb.STARTED && waitForHandshake()
        } finally {
            finishStart()
            CarConnection.lifecycleChanged()
        }
    }

    private fun beginStart(): String = synchronized(lifecycleLock) {
        starting.incrementAndGet()
        freshToken()
    }

    private fun finishStart() = synchronized(lifecycleLock) {
        // A timed-out launch may still send a late Binder handshake.
        if (starting.get() == 1 && !_ready.value) freshToken()
        starting.decrementAndGet()
    }

    const val WAY_NONE = 0
    const val WAY_ROOT = 1
    const val WAY_BRIDGE = 2
    const val WAY_SHIZUKU = 3
}
