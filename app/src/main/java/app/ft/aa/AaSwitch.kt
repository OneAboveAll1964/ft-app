package app.ft.aa

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.core.content.ContextCompat
import app.ft.FTApp
import app.ft.core.DiagLog
import app.ft.carlife.CarLifeService
import app.ft.carlife.CarLifeSession
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Non-root fallback that toggles Android Auto's developer head unit server through
 * [AaStarterAccessibilityService] when root is unavailable.
 */
object AaSwitch {
    /** Outcome of a UI-assisted head unit server start or stop attempt. */
    enum class Result {
        ON, OFF, LOCKED, NO_HELPER, NOT_INSTALLED, FAILED,
        NO_AA_WINDOW, MENU_UNAVAILABLE, START_UNAVAILABLE, STOP_UNAVAILABLE, ACTION_REJECTED, NOT_CONFIRMED, FOCUS_LOST;

        /** True when a UI attempt actually ran and failed, warranting per-profile suppression. */
        val failedAttempt: Boolean get() = this !in setOf(ON, OFF, LOCKED, NO_HELPER, NOT_INSTALLED)
    }

    /** Checks whether [AaStarterAccessibilityService] is enabled in system secure settings. */
    fun isStarterServiceEnabled(context: Context): Boolean {
        val expected = ComponentName(context, AaStarterAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
        return enabled.orEmpty().split(':').any { ComponentName.unflattenFromString(it) == expected }
    }

    /** Opens the accessibility settings page for [AaStarterAccessibilityService], falling back to the top-level list. */
    fun openAccessibilitySettings(context: Context) {
        val component = ComponentName(context, AaStarterAccessibilityService::class.java)
        // This Settings action exists in AOSP but its constant is hidden from the public SDK.
        val detail = Intent("android.settings.ACCESSIBILITY_DETAILS_SETTINGS")
            .putExtra(Intent.EXTRA_COMPONENT_NAME, component.flattenToString())
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(detail) }.isSuccess) return
        runCatching { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
    }

    /** Calls [onStarted] after an accepted start click followed by a probe finding the port open. */
    internal fun start(context: Context, port: Int, onStarted: (Int) -> Unit): Result =
        switch(context, stopping = false, requestedPort = port, onStarted = onStarted)

    /** Stops the Google Android Auto head unit server and checks that its port became free. Call from IO. */
    internal fun stop(context: Context, port: Int): Result =
        switch(context, stopping = true, requestedPort = port)

    private fun switch(
        context: Context,
        stopping: Boolean,
        requestedPort: Int,
        onStarted: (Int) -> Unit = {}
    ): Result {
        if (Thread.currentThread().isInterrupted) return Result.FAILED
        if (Looper.myLooper() == Looper.getMainLooper()) return Result.FAILED
        val port = requestedPort
        if (AaInstaller.serverRunning(port) == !stopping) return if (stopping) Result.OFF else Result.ON
        DiagLog.i("AA", "Switching Android Auto head-unit server via accessibility helper | stopping=$stopping enabled=${isStarterServiceEnabled(context)} connected=${AaStarterAccessibilityService.connected.value}")
        val service = AaStarterAccessibilityService.instance ?: return Result.NO_HELPER
        if (!isStarterServiceEnabled(context)) return Result.NO_HELPER
        val installed = if (stopping) AaInstaller.installed(context) else AaInstaller.settingsPackage(context) == AaInstaller.GEARHEAD
        if (!installed || AaInstaller.stub(context)) return Result.NOT_INSTALLED
        if (locked(context)) return Result.LOCKED
        val answer = CompletableFuture<Pair<Result, Boolean>>()
        val token = Any()
        val handler = Handler(Looper.getMainLooper())
        handler.post {
            if (answer.isDone) return@post
            try {
                if (AaStarterAccessibilityService.instance !== service || !isStarterServiceEnabled(context)) {
                    answer.complete(Result.NO_HELPER to false)
                } else if (locked(context)) {
                    answer.complete(Result.LOCKED to false)
                } else if (!service.armForLaunch(token, port, stopping) { result, started ->
                        answer.complete(result to started)
                    }) {
                    answer.complete(Result.FAILED to false)
                } else if (!AaInstaller.openStarterSettings(context)) {
                    service.cancel(token)
                }
            } catch (e: Exception) {
                DiagLog.w("AA", "Failed while launching Android Auto settings for accessibility starter | error=${e.javaClass.simpleName}")
                service.cancel(token)
                answer.complete(Result.FAILED to false)
            }
        }
        return try {
            val (result, started) = answer.get(AaStarterAccessibilityService.TIMEOUT_MS + 2_000, TimeUnit.MILLISECONDS)
            if (started) onStarted(port)
            result
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            Result.FAILED
        } catch (e: Exception) {
            DiagLog.w("AA", "Timed out or failed waiting for accessibility starter result | error=${e.javaClass.simpleName}")
            Result.FAILED
        } finally {
            answer.cancel(false)
            handler.post { service.cancel(token) }
        }
    }

    /** Returns true if the keyguard is locked or the screen is non-interactive. */
    internal fun locked(context: Context): Boolean =
        context.getSystemService(KeyguardManager::class.java)?.isKeyguardLocked == true ||
            context.getSystemService(PowerManager::class.java)?.isInteractive == false
}

/**
 * Coordinates automatic keeping/re-enabling of Android Auto's head unit server across projection
 * attempts, enforcing cooldowns, lock-screen deferral, and per-profile failure suppression.
 */
object AaKeep {
    private const val TAG = "AA"
    private const val GAP_MS = 20_000L
    private const val REST_MS = 10 * 60_000L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastTry = 0L
    @Volatile private var restUntil = 0L
    @Volatile private var waiting: BroadcastReceiver? = null
    @Volatile private var stubSaid = false

    /** Rate-limited nudge during active CarLife projection to ensure AA's head unit server is running. */
    fun poke(context: Context) {
        if (!FTApp.instance.prefs.autoConnect) return
        if (CarLifeService.state.value.session !is CarLifeSession.State.Projecting) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTry < GAP_MS || now < restUntil) return
        lastTry = now
        scope.launch { switchOn(context, requireAutoConnect = true) }
    }

    // Serializes switchOnNow() calls so root/accessibility toggles never overlap.
    private val one = Mutex()

    @Volatile private var failedPreparationProfile: String? = null

    /** A new explicit preflight may retry immediately, regardless of an earlier auto-start cooldown. */
    internal fun preparing() {
        failedPreparationProfile = null
        restUntil = 0L
    }

    internal fun prepared(profileId: String, result: AaSwitch.Result) {
        // LOCKED and NO_HELPER may recover when the user unlocks or enables the helper.
        // Only a completed, unsuccessful UI attempt is suppressed for this vehicle attempt.
        failedPreparationProfile = profileId.takeIf { result.failedAttempt }
    }

    /** Returns true when preflight UI start already failed for [profileId] and automatic retries should stay suppressed. */
    internal fun preparationFailed(profileId: String, enabled: Boolean): Boolean =
        enabled && failedPreparationProfile == profileId

    /** Synchronously ensures AA's head unit server is up via root or accessibility, returning true if active. */
    suspend fun switchOn(context: Context, requireAutoConnect: Boolean = false): Boolean {
        if (Thread.currentThread().isInterrupted) return false
        return withContext(Dispatchers.IO) {
            one.withLock { switchOnNow(context, requireAutoConnect) }
        }
    }

    private suspend fun switchOnNow(context: Context, requireAutoConnect: Boolean): Boolean {
        val app = context.applicationContext
        if (AaInstaller.serverRunning(FTApp.instance.prefs.aaSelfPort)) return true
        val prefs = FTApp.instance.prefs
        if (preparationFailed(prefs.profileId, prefs.aaPrepareBeforeConnect)) return false
        if (!AaInstaller.installed(app)) return false
        val target = AaInstaller.settingsPackage(app) ?: return false
        if (AaInstaller.stub(app, target)) {
            if (!stubSaid) DiagLog.i(TAG, "Android Auto on this phone is only a system stub; skipping automatic head-unit server start | package=$target")
            stubSaid = true
            return false
        }
        if (SystemClock.elapsedRealtime() < restUntil) return false
        val on = when (AaServerLifecycle.start(app, prefs.aaSelfPort, requireAutoConnect, prefs.profileId)) {
            AaSwitch.Result.ON -> true
            AaSwitch.Result.LOCKED -> {
                whenUnlocked(app)
                return false
            }
            AaSwitch.Result.NO_HELPER -> return false
            else -> false
        }
        restUntil = if (on) 0L else SystemClock.elapsedRealtime() + REST_MS
        return on
    }

    // Registers a one-shot USER_PRESENT listener to retry switching AA on once the user unlocks.
    private fun whenUnlocked(context: Context) {
        if (waiting != null) return
        DiagLog.i(TAG, "Phone is locked; deferring Android Auto head-unit server startup until screen unlock")
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                runCatching { context.unregisterReceiver(this) }
                waiting = null
                if (FTApp.instance.prefs.autoConnect && AaHeadUnitService.isBusy) scope.launch {
                    switchOn(context, requireAutoConnect = true)
                }
            }
        }
        waiting = receiver
        val filter = IntentFilter(Intent.ACTION_USER_PRESENT)
        runCatching { ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED) }.onFailure { waiting = null }
    }
}
