package app.ft.aa

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.res.Resources
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import app.ft.MainActivity
import app.ft.FTApp
import app.ft.core.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Independent, user-enabled helper. No gestures, global actions or window enumeration. */
class AaStarterAccessibilityService : AccessibilityService() {
    companion object {
        internal const val TIMEOUT_MS = 8_000L
        private const val OPPO_CAR_PACKAGE = "com.oplus.ocar"
        @Volatile internal var instance: AaStarterAccessibilityService? = null
            private set
        private val mutableConnected = MutableStateFlow(false)
        /** Emits whether Android currently has this accessibility service bound. */
        val connected: StateFlow<Boolean> = mutableConnected
        /** Result of the most recent starter attempt, exposed for UI/diagnostics. */
        @Volatile var lastResult: AaSwitch.Result? = null
            private set
        private val mutableMissingCommand = MutableStateFlow<AaSwitch.Result?>(null)
        internal val missingCommand: StateFlow<AaSwitch.Result?> = mutableMissingCommand

        internal fun dismissMissingCommand() {
            mutableMissingCommand.value = null
        }
    }

    private class Request(
        val token: Any,
        val attempt: AaStarterAttempt,
        val labels: AaStarterNodes.CustomLabels,
        val completed: (AaSwitch.Result, Boolean) -> Unit
    ) {
        var job: Job? = null
        var finishing = false
        var observation: String? = null
    }

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var request: Request? = null
    private var overflowLabels = emptySet<String>()
    private var commandLabels = AaCommandLabels.BUILT_IN
    private var commandLabelsKey: String? = null
    private var commandLabelsJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        mutableConnected.value = true
        overflowLabels = overflowLabels()
        DiagLog.i("AA", "Accessibility helper for starting Android Auto connected | capabilities=${serviceInfo?.capabilities} flags=${serviceInfo?.flags} overflowLabels=${overflowLabels.size}")
        refreshCommandLabels()
    }

    private fun refreshCommandLabels() {
        if (commandLabelsJob?.isActive == true) return
        val previous = commandLabelsKey
        commandLabelsJob = scope.launch {
            val loaded = withContext(Dispatchers.Default) {
                try {
                    AaCommandLabels.load(this@AaStarterAccessibilityService, previous)
                } catch (e: Exception) {
                    DiagLog.w("AA", "Couldn't read the server command names from Android Auto's own texts | error=${e.javaClass.simpleName}")
                    null
                }
            } ?: return@launch
            commandLabelsKey = loaded.key
            commandLabels = loaded.labels
            DiagLog.i("AA", "Read the server command names from Android Auto's own texts | found=${loaded.ids} languages=${loaded.locales} start=${loaded.labels.start.size} stop=${loaded.labels.stop.size} ms=${loaded.millis}")
        }
    }

    /** Called on main, before opening AA settings. An overlapping request is rejected. */
    internal fun armForLaunch(
        token: Any,
        port: Int,
        stopping: Boolean,
        completed: (AaSwitch.Result, Boolean) -> Unit
    ): Boolean {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (request != null) return false
        val prefs = FTApp.instance.prefs
        val labels = AaStarterNodes.CustomLabels(prefs.aaServerStartLabel.trim(), prefs.aaServerStopLabel.trim())
        val current = Request(token, AaStarterAttempt(SystemClock.elapsedRealtime() + TIMEOUT_MS, stopping), labels, completed)
        request = current
        lastResult = null
        refreshCommandLabels()
        DiagLog.i("AA", "Armed accessibility helper for Android Auto head-unit server | stopping=$stopping port=$port timeoutMs=$TIMEOUT_MS")
        // Use `current` as the Handler token so finish() can cancel only this attempt's callbacks.
        handler.postDelayed({
            if (request === current) finish(current, current.attempt.timeoutResult())
        }, current, TIMEOUT_MS)
        current.job = scope.launch {
            // Polling also detects a foreground change: events from other packages are filtered out.
            while (request === current && !current.finishing) {
                val toggleDispatched = current.attempt.dispatchedToggle
                val on = withContext(Dispatchers.IO) { AaInstaller.serverRunning(port) }
                // Confirm the click with a probe started after it.
                if (toggleDispatched == current.attempt.dispatchedToggle) inspect(current, on)
                delay(150)
            }
        }
        return true
    }

    /** Aborts the in-flight request matching [token] without returning to FT. */
    internal fun cancel(token: Any) {
        request?.takeIf { it.token === token }?.let { finish(it, AaSwitch.Result.FAILED, returnToFt = false, immediately = true) }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val current = request ?: return
        if (current.finishing || current.attempt.dispatchedToggle || event?.packageName?.toString() != AaInstaller.GEARHEAD) return
        inspect(current, serverOn = null)
    }

    private fun inspect(current: Request, serverOn: Boolean?) {
        if (request !== current || current.finishing) return
        try {
            if (current.attempt.expired(SystemClock.elapsedRealtime())) {
                finish(current, current.attempt.timeoutResult())
                return
            }
            val locked = AaSwitch.locked(this)
            if (locked) {
                finish(current, AaSwitch.Result.LOCKED, returnToFt = false)
                return
            }
            val root = if (current.attempt.dispatchedToggle) null else rootInActiveWindow
            val activePackage = root?.packageName?.toString()
            val aaWindow = activePackage?.let { it == AaInstaller.GEARHEAD }
            val drivingWindow = activePackage == OPPO_CAR_PACKAGE
            val customLabels = current.labels.takeIf { current.attempt.openedMenu }
            val nodes = if (aaWindow == true) AaStarterNodes.menu(root, overflowLabels, customLabels, commandLabels) else AaStarterNodes.Menu()
            // Log only bounded structural facts, never window text or other apps' package names.
            val observation = "aaWindow=$aaWindow drivingWindow=$drivingWindow server=$serverOn nodes=${nodes.visited} start=${nodes.start != null} stop=${nodes.stop != null} overflow=${nodes.overflow != null}"
            if (current.observation != observation) {
                current.observation = observation
                DiagLog.i("AA", "Accessibility starter inspected active window | $observation")
            }
            when (current.attempt.next(SystemClock.elapsedRealtime(), false, aaWindow, serverOn,
                nodes.start != null, nodes.stop != null, nodes.overflow != null, drivingWindow)) {
                AaStarterAttempt.Action.ON -> finish(current, AaSwitch.Result.ON)
                AaStarterAttempt.Action.OFF -> finish(current, AaSwitch.Result.OFF)
                AaStarterAttempt.Action.LOCKED -> finish(current, AaSwitch.Result.LOCKED, returnToFt = false)
                AaStarterAttempt.Action.FAILED -> finish(current, if (current.attempt.expired(SystemClock.elapsedRealtime())) current.attempt.timeoutResult() else AaSwitch.Result.FOCUS_LOST)
                AaStarterAttempt.Action.OPEN_MENU -> click(current, nodes.overflow!!, root!!.windowId, "open_menu")
                AaStarterAttempt.Action.START -> click(current, nodes.start!!, root!!.windowId, "start_server")
                AaStarterAttempt.Action.STOP -> click(current, nodes.stop!!, root!!.windowId, "stop_server")
                AaStarterAttempt.Action.WAIT -> Unit
            }
        } catch (e: Exception) {
            DiagLog.w("AA", "Accessibility starter inspection failed; aborting attempt | error=${e.javaClass.simpleName}")
            finish(current, AaSwitch.Result.FAILED)
        }
    }

    private fun click(current: Request, node: AccessibilityNodeInfo, windowId: Int, action: String) {
        // Recheck focus immediately before ACTION_CLICK; never fall back to screen coordinates.
        val active = rootInActiveWindow
        when {
            current.attempt.expired(SystemClock.elapsedRealtime()) -> finish(current, current.attempt.timeoutResult())
            AaSwitch.locked(this) -> finish(current, AaSwitch.Result.LOCKED, returnToFt = false)
            active?.packageName?.toString() == OPPO_CAR_PACKAGE && current.attempt.pauseForDrivingWindow() ->
                DiagLog.i("AA", "Driving window interrupted Android Auto before click | action=$action")
            active?.packageName?.toString() != AaInstaller.GEARHEAD || active.windowId != windowId ->
                finish(current, AaSwitch.Result.FOCUS_LOST, returnToFt = false)
            else -> {
                val accepted = AaStarterNodes.click(node, windowId)
                DiagLog.i("AA", "Accessibility starter dispatched UI click | action=$action accepted=$accepted")
                if (!accepted) finish(current, AaSwitch.Result.ACTION_REJECTED)
            }
        }
    }

    private fun finish(current: Request, result: AaSwitch.Result, returnToFt: Boolean = true, immediately: Boolean = false) {
        if (request !== current || (current.finishing && !immediately)) return
        current.finishing = true
        current.job?.cancel()
        handler.removeCallbacksAndMessages(current)
        val complete = Runnable {
            if (request !== current) return@Runnable
            // Do not take focus back from an app the user has switched to.
            if (returnToFt && current.attempt.observedAa && !AaSwitch.locked(this)) {
                runCatching {
                    if (rootInActiveWindow?.packageName?.toString() == AaInstaller.GEARHEAD) {
                        startActivity(Intent(this, MainActivity::class.java).addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                    }
                }
            }
            request = null
            lastResult = result
            if (result == AaSwitch.Result.START_UNAVAILABLE || result == AaSwitch.Result.STOP_UNAVAILABLE) {
                mutableMissingCommand.value = result
            }
            DiagLog.i("AA", "Accessibility starter finished (${resultDescription(result)}) | result=$result returnToFt=$returnToFt")
            current.completed(result, result == AaSwitch.Result.ON && current.attempt.dispatchedToggle)
        }
        // Brief delay lets AA finish closing/updating its settings UI before returning to FT.
        if (immediately) complete.run() else handler.postDelayed(complete, current, 200)
    }

    private fun resultDescription(result: AaSwitch.Result): String = when (result) {
        AaSwitch.Result.ON -> "head-unit server is running"
        AaSwitch.Result.OFF -> "head-unit server is stopped"
        AaSwitch.Result.LOCKED -> "phone screen is locked"
        AaSwitch.Result.NO_HELPER -> "accessibility helper unavailable"
        AaSwitch.Result.NOT_INSTALLED -> "Android Auto not installed or stub"
        AaSwitch.Result.FAILED -> "starter attempt failed"
        AaSwitch.Result.NO_AA_WINDOW -> "Android Auto settings window did not appear"
        AaSwitch.Result.MENU_UNAVAILABLE -> "overflow menu not found"
        AaSwitch.Result.START_UNAVAILABLE -> "start server item not found"
        AaSwitch.Result.STOP_UNAVAILABLE -> "stop server item not found"
        AaSwitch.Result.ACTION_REJECTED -> "accessibility click rejected"
        AaSwitch.Result.NOT_CONFIRMED -> "server port did not reach the requested state after click"
        AaSwitch.Result.FOCUS_LOST -> "left Android Auto window before completion"
    }

    override fun onInterrupt() {
        DiagLog.i("AA", "Accessibility starter interrupted by system; cancelling active attempt")
        request?.let { finish(it, AaSwitch.Result.FAILED, returnToFt = false, immediately = true) }
    }

    private fun disconnected(reason: String) {
        DiagLog.i("AA", "Accessibility starter disconnected from system | reason=$reason")
        request?.let { finish(it, AaSwitch.Result.NO_HELPER, returnToFt = false, immediately = true) }
        if (instance === this) {
            instance = null
            mutableConnected.value = false
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        disconnected("unbind")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        disconnected("destroy")
        scope.cancel()
        super.onDestroy()
    }

    /** Collects localized "More options" / overflow content descriptions from Gearhead and Android system resources. */
    private fun overflowLabels(): Set<String> = buildSet {
        addAll(AaStarterNodes.DEFAULT_OVERFLOW_LABELS)
        runCatching {
            val res = packageManager.getResourcesForApplication(AaInstaller.GEARHEAD)
            for (name in listOf("abc_action_menu_overflow_description", "m3c_top_app_bar_overflow_description", "more_options")) {
                val id = res.getIdentifier(name, "string", AaInstaller.GEARHEAD)
                if (id != 0) add(res.getString(id))
            }
        }
        runCatching {
            val res = Resources.getSystem()
            val id = res.getIdentifier("action_menu_overflow_description", "string", "android")
            if (id != 0) add(res.getString(id))
        }
    }
}

/**
 * Bounded BFS node lookup and safe click dispatch inside Android Auto's settings window.
 */
internal object AaStarterNodes {
    // Resource names in the installed AA APK may be obfuscated; keep exact known labels too.
    val DEFAULT_OVERFLOW_LABELS = setOf("More options", "Ещё", "Еще", "Другие параметры", "Дополнительные параметры")
    data class CustomLabels(val start: String, val stop: String)
    data class Menu(val start: AccessibilityNodeInfo? = null, val stop: AccessibilityNodeInfo? = null, val overflow: AccessibilityNodeInfo? = null, val visited: Int = 0)

    private fun sameWindow(node: AccessibilityNodeInfo, windowId: Int) =
        node.packageName?.toString() == AaInstaller.GEARHEAD && node.windowId == windowId

    private fun allowed(node: AccessibilityNodeInfo, windowId: Int) =
        sameWindow(node, windowId) && node.isVisibleToUser && node.isEnabled

    /**
     * Traverses up to 512 nodes in [root] (scoped to Gearhead's [AccessibilityNodeInfo.getWindowId])
     * to locate the overflow menu button and the Start/Stop head unit server items.
     */
    fun menu(
        root: AccessibilityNodeInfo,
        overflowLabels: Set<String>,
        custom: CustomLabels? = null,
        commands: AaCommandLabels = AaCommandLabels.BUILT_IN
    ): Menu {
        if (root.packageName?.toString() != AaInstaller.GEARHEAD) return Menu()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var start: AccessibilityNodeInfo? = null
        var stop: AccessibilityNodeInfo? = null
        var customStart: AccessibilityNodeInfo? = null
        var customStop: AccessibilityNodeInfo? = null
        var overflow: AccessibilityNodeInfo? = null
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 512) {
            val node = queue.removeFirst()
            if (!sameWindow(node, root.windowId)) continue
            // Layout containers can be hidden/disabled while exposing visible actionable children.
            // Visibility and enabled state constrain candidates and clicks, not traversal.
            if (allowed(node, root.windowId)) {
                val label = node.text?.toString()
                when {
                    label in commands.start -> start = node
                    label in commands.stop -> stop = node
                    custom != null && !label.isNullOrBlank() && custom.start != custom.stop -> when (label) {
                        custom.start -> customStart = node
                        custom.stop -> customStop = node
                    }
                }
                if (node.contentDescription?.toString() in overflowLabels ||
                    node.className?.toString()?.endsWith("OverflowMenuButton") == true) overflow = node
            }
            for (i in 0 until node.childCount.coerceAtMost(64)) {
                if (queue.size >= 512) break
                node.getChild(i)?.let(queue::addLast)
            }
        }
        // A recognized command identifies the menu's state. Only try aliases in the
        // popup, where the toolbar is absent, after the service has opened the menu.
        if (start == null && stop == null && overflow == null) {
            start = customStart
            stop = customStop
        }
        return Menu(start, stop, overflow, visited.coerceAtMost(512))
    }

    /** Walks up to 8 ancestors from [node] to click the nearest enabled, visible clickable container in [windowId]. */
    fun click(node: AccessibilityNodeInfo, windowId: Int): Boolean {
        var current: AccessibilityNodeInfo? = node
        repeat(8) {
            val candidate = current ?: return false
            if (!allowed(candidate, windowId)) return false
            if (candidate.isClickable) return candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            current = candidate.parent
        }
        return false
    }
}
