package app.ft.core

import android.content.Context
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import app.ft.BuildConfig
import app.ft.FTApp
import app.ft.carlife.CarLifeService
import app.ft.iccoa.IccoaService
import app.ft.projection.CarControls
import com.google.firebase.analytics.FirebaseAnalytics
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * Anonymous usage statistics through Firebase Analytics (Google Analytics 4).
 *
 * Only coarse app events are sent: which connection type was used, whether it reached the car
 * screen, and which features were opened. No names, addresses, locations or log text are sent,
 * and the advertising ID is never collected. The user can switch it off in Settings. Collection is
 * also switched off at startup on debug builds and on Firebase Test Lab devices, where Google Play
 * runs its automated checks.
 */
object Analytics {
    @Volatile private var fa: FirebaseAnalytics? = null
    @Volatile private var lastScreen: String? = null
    @Volatile private var realUse = false

    fun init(app: FTApp) {
        fa = runCatching { FirebaseAnalytics.getInstance(app) }.getOrNull() ?: return
        val testLab = onTestLab(app)
        realUse = !BuildConfig.DEBUG && !testLab
        if (!realUse) DiagLog.i("Analytics", "Usage statistics skipped on this install | debugBuild=${BuildConfig.DEBUG} testLab=$testLab")
        apply(app.prefs.analytics)
        prop("store", if (BuildConfig.PLAY) "play" else "github")
        prop("rooted", Root.granted.toString())
        refreshProfile(app)
        watchConnections(app)
    }

    fun apply(enabled: Boolean) {
        runCatching { fa?.setAnalyticsCollectionEnabled(enabled && realUse) }
    }

    /** True on Firebase Test Lab devices, which set this documented flag; Google Play's pre-launch checks run there. */
    private fun onTestLab(context: Context) =
        runCatching { Settings.System.getString(context.contentResolver, "firebase.test.lab") == "true" }.getOrDefault(false)

    fun screen(name: String) {
        val analytics = fa ?: return
        val clean = norm(name, 40)
        if (clean.isEmpty() || clean == lastScreen) return
        lastScreen = clean
        runCatching {
            analytics.logEvent(FirebaseAnalytics.Event.SCREEN_VIEW, Bundle().apply {
                putString(FirebaseAnalytics.Param.SCREEN_NAME, clean)
                putString(FirebaseAnalytics.Param.SCREEN_CLASS, "MainActivity")
            })
        }
    }

    fun log(name: String, vararg params: Pair<String, Any?>) {
        val analytics = fa ?: return
        val event = norm(name, 40)
        if (event.isEmpty()) return
        val bundle = Bundle()
        params.take(25).forEach { (key, value) ->
            val k = norm(key, 40)
            when (value) {
                null -> Unit
                is Int -> bundle.putLong(k, value.toLong())
                is Long -> bundle.putLong(k, value)
                is Double -> bundle.putDouble(k, value)
                is Boolean -> bundle.putString(k, value.toString())
                else -> bundle.putString(k, value.toString().take(100))
            }
        }
        runCatching { analytics.logEvent(event, bundle) }
    }

    fun prop(name: String, value: String?) {
        runCatching { fa?.setUserProperty(norm(name, 24), value?.take(36)) }
    }

    /** Records the active car's protocol, link and model as user properties after a profile change. */
    fun refreshProfile(context: Context = FTApp.instance) {
        val app = context.applicationContext as? FTApp ?: return
        val prefs = app.prefs
        val car = runCatching { app.cars.state.value.let { s -> s.profiles.firstOrNull { it.id == s.activeId } } }.getOrNull()
        prop("car_protocol", if (prefs.carProtocol == CarProtocol.ICCOA) "iccoa" else "carlife")
        prop("link_mode", linkName(prefs.linkMode))
        prop("aa_only", prefs.aaOnly.toString())
        prop("car_model", car?.model?.name?.lowercase())
        prop("app_language", prefs.language.ifBlank { "system" })
        prop("cars_saved", runCatching { app.cars.state.value.profiles.size.toString() }.getOrNull())
    }

    private fun linkName(mode: Int) = when (mode) { 1 -> "direct"; 2 -> "usb"; else -> "hotspot" }

    private data class Snapshot(
        val running: Boolean,
        val mode: String,
        val projecting: Boolean,
        val aa: Boolean,
        val mirroring: Boolean,
        val recovery: Boolean,
        val timedOut: Boolean
    )

    private fun watchConnections(app: FTApp) {
        app.scope.launch {
            var previous = Snapshot(false, "", false, false, false, false, false)
            var startedAt = 0L
            var projectingAt = 0L
            var reachedCar = false
            combine(CarLifeService.state, IccoaService.state, CarControls.state) { car, iccoa, screen ->
                val iccoaOn = iccoa.running || iccoa.connected
                val mode = when {
                    iccoaOn -> "iccoa"
                    car.usb -> "usb"
                    car.direct -> "direct"
                    else -> "hotspot"
                }
                Snapshot(
                    running = car.running || iccoaOn,
                    mode = mode,
                    projecting = screen.phase == CarControls.Phase.PROJECTING,
                    aa = screen.aaOverlay,
                    mirroring = screen.mirroring,
                    recovery = car.carWifiRecoveryNeeded,
                    timedOut = car.joinTimedOutSeconds > 0
                )
            }.distinctUntilChanged().collect { now ->
                val clock = SystemClock.elapsedRealtime()
                if (now.running && !previous.running) {
                    startedAt = clock
                    reachedCar = false
                    log("connect_start", "mode" to now.mode)
                }
                if (now.projecting && !previous.projecting) {
                    projectingAt = clock
                    reachedCar = true
                    log("car_connected", "mode" to now.mode, "seconds_to_connect" to secondsSince(startedAt, clock))
                }
                if (!now.projecting && previous.projecting) {
                    log("car_disconnected", "mode" to previous.mode, "minutes_connected" to minutesSince(projectingAt, clock))
                }
                if (!now.running && previous.running && !reachedCar) {
                    log("connect_gave_up", "mode" to previous.mode, "seconds_waited" to secondsSince(startedAt, clock))
                }
                if (now.aa && !previous.aa) log("android_auto_shown", "mode" to now.mode)
                if (now.mirroring && !previous.mirroring) log("phone_app_on_car", "mode" to now.mode)
                if (now.recovery && !previous.recovery) log("wifi_direct_recovery")
                if (now.timedOut && !previous.timedOut) log("wifi_direct_timeout")
                previous = now
            }
        }
    }

    private fun secondsSince(start: Long, now: Long) = if (start == 0L) 0L else (now - start) / 1000

    private fun minutesSince(start: Long, now: Long) = if (start == 0L) 0L else (now - start) / 60_000

    private fun norm(raw: String, max: Int): String {
        var s = raw.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").replace(Regex("_+"), "_").trim('_')
        if (s.isEmpty()) return ""
        if (!s.first().isLetter()) s = "x_$s"
        return s.take(max)
    }
}
