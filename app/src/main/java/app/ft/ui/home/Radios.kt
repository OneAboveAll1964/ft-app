package app.ft.ui.home

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.provider.Settings
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import app.ft.carlife.NetUtil
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Snapshot of device radio states and runtime permissions needed to establish a car link.
 *
 * @property bluetooth Whether the Bluetooth adapter is powered on.
 * @property nearby Whether Bluetooth connection permission is granted (`BLUETOOTH_CONNECT` on API 31+).
 * @property wifi Whether Wi-Fi is enabled.
 * @property wifiAllowed Whether Wi-Fi P2P/nearby discovery permission is granted.
 * @property location Whether system Location is enabled (required for Wi-Fi Direct/scan below API 33).
 * @property hotspot Whether the device's Wi-Fi hotspot (SoftAP) is active.
 */
data class Radios(
    val bluetooth: Boolean,
    val nearby: Boolean,
    val wifi: Boolean,
    val wifiAllowed: Boolean,
    val location: Boolean,
    val hotspot: Boolean
)

// Non-SDK broadcast sent by Android's Wi-Fi service when the tethering SoftAP changes state.
private const val AP_STATE_CHANGED = "android.net.wifi.WIFI_AP_STATE_CHANGED"

/** Reads current radio states and required permissions synchronously from system services. */
fun readRadios(context: Context): Radios {
    val c = context.applicationContext
    fun granted(p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
    val adapter = (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    val wm = c.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    val lm = c.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
    return Radios(
        bluetooth = runCatching { adapter?.isEnabled == true }.getOrDefault(false),
        nearby = Build.VERSION.SDK_INT < 31 || granted(Manifest.permission.BLUETOOTH_CONNECT),
        wifi = wm?.isWifiEnabled == true,
        wifiAllowed = if (Build.VERSION.SDK_INT >= 33) granted(Manifest.permission.NEARBY_WIFI_DEVICES) else granted(Manifest.permission.ACCESS_FINE_LOCATION),
        location = Build.VERSION.SDK_INT >= 33 || lm?.isLocationEnabled != false,
        hotspot = hotspotOn(c)
    )
}

/**
 * Determines whether the Wi-Fi hotspot is active by checking the sticky `WIFI_AP_STATE_CHANGED`
 * extra (`13` = enabled; `10`/`11`/`14` = disabling/disabled/failed) and falling back to
 * inspecting local SoftAP IPv4 interfaces.
 */
private fun hotspotOn(c: Context): Boolean {
    val sticky = runCatching { c.registerReceiver(null, IntentFilter(AP_STATE_CHANGED), Context.RECEIVER_NOT_EXPORTED) }.getOrNull()
    return sticky?.getIntExtra("wifi_state", -1) == 13 ||
        NetUtil.apInterfaces(c).isNotEmpty() || NetUtil.hotspotIpv4(c) != null
}

/**
 * Observes radio and permission state changes via system broadcasts, caller-driven [refresh]
 * ticks (e.g., on lifecycle resume), and [app.ft.core.RootPrep.revision] updates.
 */
@Composable
fun rememberRadios(context: Context, refresh: Int): Radios {
    var radios by remember { mutableStateOf(readRadios(context)) }
    val owner = LocalLifecycleOwner.current
    // Some OEMs suppress AP broadcasts or leave a stale disabled sticky intent.
    LaunchedEffect(owner, context, refresh) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (isActive) {
                val active = NetUtil.wifiTetheringActive(context) ?: hotspotOn(context)
                radios = radios.copy(hotspot = active)
                delay(2000)
            }
        }
    }
    DisposableEffect(Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                radios = readRadios(context)
            }
        }
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(WifiManager.WIFI_STATE_CHANGED_ACTION)
            addAction(AP_STATE_CHANGED)
            addAction("android.net.conn.TETHER_STATE_CHANGED")
            addAction(LocationManager.MODE_CHANGED_ACTION)
        }
        runCatching { context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED) }
        onDispose { runCatching { context.unregisterReceiver(receiver) } }
    }
    LaunchedEffect(refresh) { radios = readRadios(context) }
    LaunchedEffect(Unit) { app.ft.core.RootPrep.revision.collect { radios = readRadios(context) } }
    return radios
}

/**
 * Builds and launches system Settings [Intent]s to resolve missing permissions or disabled radios.
 */
object Fixes {
    fun appSettings(c: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + c.packageName))

    fun bluetooth(c: Context): Intent =
        if (Build.VERSION.SDK_INT < 31 || c.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED)
            Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)
        else Intent(Settings.ACTION_BLUETOOTH_SETTINGS)

    fun wifi(): Intent = Intent(Settings.Panel.ACTION_WIFI)

    fun location(): Intent = Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)

    /**
     * Tries known AOSP/OEM tether settings activities before falling back to wireless settings,
     * since Android lacks a standard public intent for the Wi-Fi hotspot screen.
     */
    fun openHotspot(c: Context) {
        val screens = listOf(
            "com.android.settings.TetherSettings",
            "com.android.settings.Settings\$TetherSettingsActivity",
            "com.android.settings.Settings\$WifiTetherSettingsActivity",
            "com.android.settings.wifi.tether.WifiTetherSettings"
        )
        for (s in screens) {
            val ok = runCatching { c.startActivity(Intent().setClassName("com.android.settings", s).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
            if (ok) return
        }
        open(c, Intent(Settings.ACTION_WIRELESS_SETTINGS))
    }

    fun background(c: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + c.packageName))

    /** Starts [intent] as a new task, falling back to this app's system details page on failure. */
    fun open(c: Context, intent: Intent) {
        runCatching { c.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            .onFailure { runCatching { c.startActivity(appSettings(c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }
    }
}
