package app.ft.carlife

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiSsid
import android.os.Build
import android.util.Base64
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import app.ft.core.DiagLog
import app.ft.core.Prefs
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import java.security.SecureRandom

enum class CarLifeHotspotStatus { IDLE, STARTING, READY, EXISTING_HOTSPOT, FAILED }

/** Owns FT's local-only access point. Requests, teardown and platform callbacks run on main. */
@MainThread
internal class CarLifeHotspot(
    private val context: Context,
    private val onStatus: (CarLifeHotspotStatus) -> Unit
) {
    private var request: WifiManager.LocalOnlyHotspotCallback? = null
    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var wanted = false
    private var closing = false

    suspend fun start() {
        if (!supported()) return
        if (reservation != null) return
        if (request != null) {
            wanted = true
            onStatus(CarLifeHotspotStatus.STARTING)
            return
        }
        if (closing) awaitRelease()
        // Keep using an existing system hotspot if the user has already started one.
        if (NetUtil.wifiTetheringActive(context) == true) {
            onStatus(CarLifeHotspotStatus.EXISTING_HOTSPOT)
            return
        }
        if (context.checkSelfPermission(Manifest.permission.NEARBY_WIFI_DEVICES) != PackageManager.PERMISSION_GRANTED) {
            failed("Nearby Wi-Fi permission denied")
            return
        }
        wanted = true
        val callback = object : WifiManager.LocalOnlyHotspotCallback() {
            override fun onStarted(result: WifiManager.LocalOnlyHotspotReservation) {
                if (request !== this || !wanted) {
                    if (request === this) request = null
                    close(result)
                    return
                }
                reservation = result
                DiagLog.i(TAG, "Local-only CarLife hotspot started")
                onStatus(CarLifeHotspotStatus.READY)
            }

            override fun onStopped() {
                if (request !== this) return
                request = null
                reservation = null
                wanted = false
                DiagLog.i(TAG, "Android stopped the local-only CarLife hotspot")
                onStatus(CarLifeHotspotStatus.IDLE)
            }

            override fun onFailed(reason: Int) {
                if (request !== this) return
                request = null
                if (wanted) failed("Android error $reason")
            }
        }
        request = callback
        onStatus(CarLifeHotspotStatus.STARTING)
        try {
            startConfigured(callback)
        } catch (e: RuntimeException) {
            failed(e.javaClass.simpleName)
        } catch (e: LinkageError) {
            failed(e.javaClass.simpleName)
        }
    }

    @RequiresApi(36)
    private fun startConfigured(callback: WifiManager.LocalOnlyHotspotCallback) {
        val wifi = checkNotNull(context.applicationContext.getSystemService(WifiManager::class.java))
        val config = SoftApConfiguration.Builder()
            .setWifiSsid(WifiSsid.fromBytes(SSID.toByteArray(Charsets.UTF_8)))
            .setPassphrase(passphrase(context), SoftApConfiguration.SECURITY_TYPE_WPA2_PSK)
            .build()
        wifi.startLocalOnlyHotspotWithConfiguration(config, context.mainExecutor, callback)
    }

    fun stop() {
        wanted = false
        reservation?.let {
            // A pending request stays tracked until Android returns its reservation or rejects it.
            request = null
            reservation = null
            close(it)
        }
        onStatus(CarLifeHotspotStatus.IDLE)
    }

    /** Give Android time to remove FT's SoftAP before root requests the system SoftAP. */
    suspend fun awaitRelease() {
        withTimeoutOrNull(4_000) {
            while (request != null || (closing && NetUtil.hotspotIpv4(context) != null)) delay(200)
        }
        closing = false
    }

    private fun close(result: WifiManager.LocalOnlyHotspotReservation) {
        closing = true
        runCatching { result.close() }.onFailure {
            DiagLog.w(TAG, "Could not release the local-only hotspot | error=${it.javaClass.simpleName}")
        }
    }

    private fun failed(reason: String) {
        wanted = false
        request = null
        DiagLog.w(TAG, "Could not start the local-only hotspot | error=$reason")
        onStatus(CarLifeHotspotStatus.FAILED)
    }

    companion object {
        const val SSID = "FT CarLife"
        private const val TAG = "CarLifeHotspot"

        fun supported(): Boolean = Build.VERSION.SDK_INT >= 36 &&
            Build.VERSION.SDK_INT_FULL >= Build.VERSION_CODES_FULL.BAKLAVA_1

        fun hasAssociation(context: Context, address: String): Boolean =
            address.isNotBlank() && supported() && runCatching {
                app.ft.core.CarBluetoothCompanion.create(context)?.association(address) != null
            }.getOrDefault(false)

        @SuppressLint("MissingPermission", "NewApi")
        fun linkedCarConnected(context: Context, prefs: Prefs): Boolean {
            if (!supported() || context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) return false
            val address = prefs.carLifeHotspotBluetoothAddress
            if (!hasAssociation(context, address)) return false
            return runCatching {
                val device = context.getSystemService(BluetoothManager::class.java)?.adapter?.getRemoteDevice(address)
                    ?: return@runCatching false
                device.isConnected(BluetoothDevice.TRANSPORT_BREDR) || device.isConnected(BluetoothDevice.TRANSPORT_LE)
            }.getOrDefault(false)
        }

        @Synchronized
        fun passphrase(context: Context): String {
            val settings = context.getSharedPreferences("ft-carlife-hotspot", Context.MODE_PRIVATE)
            return settings.getString("passphrase", null) ?: run {
                val random = ByteArray(12).also(SecureRandom()::nextBytes)
                Base64.encodeToString(random, Base64.NO_PADDING or Base64.NO_WRAP or Base64.URL_SAFE)
                    .also { settings.edit().putString("passphrase", it).apply() }
            }
        }
    }
}
