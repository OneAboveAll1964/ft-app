package app.ft.aa

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import app.ft.core.Bytes
import app.ft.core.DiagLog
import app.ft.core.ProtoWriter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Wi-Fi hotspot credentials and head-unit IP advertised to the phone over Bluetooth. */
data class HotspotInfo(val ssid: String, val password: String, val ip: String)

/**
 * Bootstraps wireless Android Auto connections by hosting a local-only Wi-Fi hotspot and
 * advertising the head-unit TCP endpoint over an RFCOMM Bluetooth service socket.
 */
@SuppressLint("MissingPermission")
class AaBluetoothAdvertiser(private val context: Context, private val port: Int) {
    private val tag = "AA-BT"
    private val running = AtomicBoolean(false)
    private var server: BluetoothServerSocket? = null
    private var job: Job? = null
    private var hotspot: WifiManager.LocalOnlyHotspotReservation? = null
    private val _info = MutableStateFlow<HotspotInfo?>(null)
    /** Current hotspot credentials and IP once the local-only AP is started, or `null` when idle. */
    val info: StateFlow<HotspotInfo?> = _info
    private val _status = MutableStateFlow("idle")
    /** Human-readable advertiser state (`"idle"`, `"advertising"`, `"bluetooth off"`, or `"stopped"`). */
    val status: StateFlow<String> = _status

    /**
     * Starts the local-only Wi-Fi hotspot and accepts incoming AA Bluetooth bootstrap connections
     * on [scope] until [stop] is called.
     */
    fun start(scope: CoroutineScope) {
        if (!running.compareAndSet(false, true)) return
        startHotspot()
        job = scope.launch(Dispatchers.IO) {
            val adapter = BluetoothAdapter.getDefaultAdapter()
            if (adapter == null || !adapter.isEnabled) {
                _status.value = "bluetooth off"
                DiagLog.w(tag, "Bluetooth adapter is unavailable or turned off, stopping AA Bluetooth advertiser")
                return@launch
            }
            try {
                val ss = adapter.listenUsingRfcommWithServiceRecord("Android Auto Wireless", UUID.fromString(AaProtocol.BT_UUID))
                server = ss
                _status.value = "advertising"
                DiagLog.i(tag, "Listening on Bluetooth RFCOMM for wireless Android Auto | uuid=${AaProtocol.BT_UUID}")
                while (isActive && running.get()) {
                    val s = ss.accept()
                    DiagLog.i(tag, "Phone connected over Bluetooth RFCOMM, starting Wi-Fi bootstrap | device=${s.remoteDevice.name ?: "unknown"}")
                    handle(s)
                }
            } catch (t: Throwable) {
                if (running.get()) DiagLog.w(tag, "Bluetooth RFCOMM server ended unexpectedly | error=${t.javaClass.simpleName} message=${t.message ?: "unknown"}")
                _status.value = "stopped"
            }
        }
    }

    private fun startHotspot() {
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    hotspot = reservation
                    val (ssid, pass) = if (android.os.Build.VERSION.SDK_INT >= 30) {
                        val cfg = reservation.softApConfiguration
                        val name = if (android.os.Build.VERSION.SDK_INT >= 33) {
                            cfg.wifiSsid?.toString()?.trim('"')
                        } else {
                            @Suppress("DEPRECATION")
                            cfg.ssid
                        }
                        (name ?: "FT") to (cfg.passphrase ?: "")
                    } else {
                        @Suppress("DEPRECATION")
                        val cfg = reservation.wifiConfiguration
                        (cfg?.SSID?.trim('"') ?: "FT") to (cfg?.preSharedKey ?: "")
                    }
                    // Default Android tethering gateway IP if interface enumeration yields nothing.
                    val ip = app.ft.carlife.NetUtil.localIpv4() ?: "192.168.43.1"
                    _info.value = HotspotInfo(ssid, pass, ip)
                    DiagLog.i(tag, "Local-only Wi-Fi hotspot ready for wireless Android Auto | ssid=$ssid ip=$ip")
                }

                override fun onFailed(reason: Int) {
                    DiagLog.w(tag, "Local-only Wi-Fi hotspot failed to start (${hotspotFailureText(reason)}) | reason=$reason")
                }
            }, Handler(Looper.getMainLooper()))
        } catch (t: Throwable) {
            DiagLog.w(tag, "Local-only Wi-Fi hotspot unavailable | error=${t.javaClass.simpleName} message=${t.message ?: "unknown"}")
        }
    }

    /** Runs the length-prefixed Bluetooth Wi-Fi provisioning handshake for one connected phone. */
    private fun handle(s: BluetoothSocket) {
        try {
            val i = s.inputStream
            val o = s.outputStream
            val hs = _info.value
            val ip = hs?.ip ?: app.ft.carlife.NetUtil.localIpv4() ?: "192.168.43.1"
            // Proactively tell the phone which IP and TCP port to connect to once Wi-Fi is up.
            write(o, AaProtocol.BT_WIFI_START_REQUEST, ProtoWriter().string(1, ip).int32(2, port).toByteArray())
            while (running.get() && s.isConnected) {
                // Wire framing: [u16 payload length][u16 message type][protobuf payload].
                val h = ByteArray(4)
                Bytes.readFully(i, h)
                val len = Bytes.u16(h, 0)
                val type = Bytes.u16(h, 2)
                val body = ByteArray(len)
                Bytes.readFully(i, body)
                DiagLog.rx(tag, "bt ${btMessageName(type)} type=$type", body)
                when (type) {
                    AaProtocol.BT_WIFI_INFO_REQUEST -> {
                        val info = _info.value
                        write(
                            o, AaProtocol.BT_WIFI_INFO_RESPONSE,
                            ProtoWriter()
                                .string(1, info?.ssid ?: "FT")
                                .string(2, info?.password ?: "")
                                .string(3, "")
                                .enum(4, AaProtocol.WIFI_SECURITY_WPA2_PERSONAL)
                                .enum(5, AaProtocol.WIFI_AP_DYNAMIC)
                                .toByteArray()
                        )
                    }
                    AaProtocol.BT_WIFI_VERSION_REQUEST -> write(o, AaProtocol.BT_WIFI_VERSION_RESPONSE, ByteArray(0))
                    AaProtocol.BT_WIFI_CONNECT_STATUS -> DiagLog.i(tag, "Received Wi-Fi connection status from phone over Bluetooth")
                    else -> Unit
                }
            }
        } catch (t: Throwable) {
            DiagLog.d(tag, "Bluetooth bootstrap session ended | error=${t.javaClass.simpleName} message=${t.message ?: "unknown"}")
        } finally {
            runCatching { s.close() }
        }
    }

    private fun write(o: java.io.OutputStream, type: Int, body: ByteArray) {
        val f = ByteArray(4 + body.size)
        Bytes.putU16(body.size, f, 0)
        Bytes.putU16(type, f, 2)
        System.arraycopy(body, 0, f, 4, body.size)
        DiagLog.tx(tag, "bt ${btMessageName(type)} type=$type", body)
        o.write(f)
        o.flush()
    }

    private fun btMessageName(type: Int): String = when (type) {
        AaProtocol.BT_WIFI_START_REQUEST -> "WIFI_START_REQUEST"
        AaProtocol.BT_WIFI_INFO_REQUEST -> "WIFI_INFO_REQUEST"
        AaProtocol.BT_WIFI_INFO_RESPONSE -> "WIFI_INFO_RESPONSE"
        AaProtocol.BT_WIFI_VERSION_REQUEST -> "WIFI_VERSION_REQUEST"
        AaProtocol.BT_WIFI_VERSION_RESPONSE -> "WIFI_VERSION_RESPONSE"
        AaProtocol.BT_WIFI_CONNECT_STATUS -> "WIFI_CONNECT_STATUS"
        else -> "UNKNOWN"
    }

    private fun hotspotFailureText(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "no channel available"
        WifiManager.LocalOnlyHotspotCallback.ERROR_GENERIC -> "generic error"
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> "incompatible mode"
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "tethering disallowed"
        else -> "unknown"
    }

    /** Stops the RFCOMM listener, closes the local-only hotspot, and resets published state. */
    fun stop() {
        running.set(false)
        runCatching { server?.close() }
        server = null
        runCatching { hotspot?.close() }
        hotspot = null
        _info.value = null
        _status.value = "idle"
        job?.cancel()
    }
}
