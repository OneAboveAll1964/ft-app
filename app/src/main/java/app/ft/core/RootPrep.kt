package app.ft.core

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Automates privileged app setup and radio recovery when root access is available.
 *
 * Grants screen-capture/overlay app-ops, runtime permissions, accessibility touch injection,
 * battery whitelist exemption, and turns on Wi-Fi, Bluetooth, and Location if disabled.
 */
object RootPrep {
    private val _revision = MutableStateFlow(0)
    /** Monotonic counter incremented after setup or hotspot changes so UI status badges refresh. */
    val revision: StateFlow<Int> = _revision.asStateFlow()

    private val RUNTIME = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.POST_NOTIFICATIONS)
            add(Manifest.permission.NEARBY_WIFI_DEVICES)
        }
        if (Build.VERSION.SDK_INT >= 31) {
            add(Manifest.permission.BLUETOOTH_CONNECT)
            add(Manifest.permission.BLUETOOTH_SCAN)
            add(Manifest.permission.BLUETOOTH_ADVERTISE)
        }
        add(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    @Volatile private var done = false

    /**
     * Applies one-time permission/service grants (unless [force] is true or [reset] was called)
     * and re-enables disabled Wi-Fi, Bluetooth, or Location radios on every invocation.
     */
    fun grants(context: Context, force: Boolean = false) {
        if (!Root.ensure()) return
        val pkg = context.packageName
        val ranGrants = force || !done
        var missingCount = 0

        if (ranGrants) {
            Root.appop(pkg, "PROJECT_MEDIA", "allow")
            Root.appop(pkg, "SYSTEM_ALERT_WINDOW", "allow")
            val missing = RUNTIME.filter { context.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            missing.forEach { Root.grant(pkg, it) }
            missingCount = missing.size
            Root.enableAccessibility(pkg, "$pkg/app.ft.FTTouchService")
            Root.whitelistBattery(pkg)
            done = true
        }

        val wm = context.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm?.isWifiEnabled == false) Root.wifi(true)
        val bt = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (runCatching { bt?.isEnabled == false }.getOrDefault(false)) Root.bluetooth(true)
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
        if (lm?.isLocationEnabled == false) Root.location(true)

        _revision.value++
        DiagLog.i("Root", "${if (ranGrants) "Applied root grants (media projection, overlay, permissions, battery, radios)" else "Verified radios via root"} | ranGrants=$ranGrants grantedPermissions=$missingCount")
    }

    /** Starts the phone's saved Wi-Fi hotspot via root when [hotspotUp] is false. */
    fun ensureHotspot(context: Context, hotspotUp: Boolean) {
        if (!Root.granted || hotspotUp) return
        val ap = Root.readSoftAp()
        if (ap == null) {
            DiagLog.d("Root", "Could not read saved SoftAp hotspot config; cannot auto-start hotspot")
            return
        }
        if (Root.startHotspot(ap)) {
            DiagLog.i("Root", "Started phone Wi-Fi hotspot for the car | ssid=${ap.ssid} band=${ap.band}GHz open=${ap.open}")
            _revision.value++
        }
    }

    /** Manually bumps [revision] to trigger UI status re-evaluation. */
    fun poke() { _revision.value++ }

    /** Clears the one-time grant cache so the next [grants] call re-applies permissions and app-ops. */
    fun reset() { done = false }
}
