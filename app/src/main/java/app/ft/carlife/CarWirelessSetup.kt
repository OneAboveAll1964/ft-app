package app.ft.carlife

import app.ft.core.Bytes
import app.ft.core.DiagLog
import app.ft.core.ProtoReader
import app.ft.core.ProtoWriter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/**
 * Runs the Baidu CarLife Bluetooth RFCOMM setup handshake (`0x0010xxxx`) that bootstraps a
 * Wi-Fi Direct connection: queries wireless capabilities, retrieves the car's P2P name/credentials,
 * and replies with the phone's Wi-Fi Direct IPv4 address once the group is up.
 */
class CarWirelessSetup(
    private val send: (ByteArray) -> Boolean,
    private val onCarWifiName: (String) -> Unit,
    private val progress: (String) -> Unit = {},
    private val commandConnected: () -> Boolean = { false },
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
    private val onIpRequestWithoutAddress: () -> Unit = {}
) {
    /** Direct Wi-Fi P2P group credentials advertised by newer head units (`ssid,passphrase[,freqMhz]`). */
    data class P2pNetworkInfo(val ssid: String, val passphrase: String, val freqMhz: Int? = null) {
        companion object {
            /** Parses a comma-separated `DIRECT-...,passphrase[,freq]` descriptor, returning `null` if invalid. */
            fun parse(raw: String?): P2pNetworkInfo? {
                val parts = raw?.split(',') ?: return null
                val ssid = parts.getOrNull(0)?.trim().orEmpty()
                val pass = parts.getOrNull(1)?.trim().orEmpty()
                if (!ssid.startsWith("DIRECT-") || ssid.length < 9 || pass.length !in 8..63) return null
                val freq = parts.getOrNull(2)?.trim()?.toIntOrNull()?.takeIf { it in 2400..5900 }
                return P2pNetworkInfo(ssid, pass, freq)
            }
        }
    }

    private val tag = "CarBT"
    private val buffer = ArrayList<Byte>(1024)
    @Volatile var carWifiName: String? = null
        private set
    @Volatile var carWifiNetwork: P2pNetworkInfo? = null
        private set
    private var ipWanted = false
    private var ipSent = false
    private var ipSentAt: Long? = null
    private var phoneIp: String? = null
    private var lastWirelessInfo: Pair<Int, Int>? = null
    /** Monotonic exchange generation incremented on every [reset] to discard stale callbacks. */
    @Volatile var exchange = 0L
        private set
    @Volatile var waitingForAddress = false
        private set
    private var nameReply = CompletableDeferred<Boolean>()

    /** Resets handshake state and advances [exchange]; clears [phoneIp] only when [keepIp] is `false`. */
    @Synchronized
    fun reset(keepIp: Boolean = true) {
        exchange++
        nameReply.complete(false)
        nameReply = CompletableDeferred()
        buffer.clear()
        carWifiName = null
        carWifiNetwork = null
        lastWirelessInfo = null
        ipWanted = false
        waitingForAddress = false
        ipSent = false
        ipSentAt = null
        // A new Bluetooth exchange may reuse a live P2P group. Only discard
        // its address when the caller has confirmed that group was removed.
        if (!keepIp) phoneIp = null
    }

    /** Resets state and immediately sends [MD_WIRELESS_INFO_REQUEST] to begin a new exchange. */
    @Synchronized
    fun restart(keepIp: Boolean = true): Boolean {
        reset(keepIp)
        return begin()
    }

    /** Install the waiter before writing: the head unit can reply immediately. */
    @Synchronized
    fun restartAwaitingName(keepIp: Boolean): Deferred<Boolean> {
        reset(keepIp)
        val reply = nameReply
        if (!begin()) reply.complete(false)
        return reply
    }

    /** Clears transient RX buffering when the Bluetooth RFCOMM link drops. */
    @Synchronized
    fun bluetoothDisconnected() {
        buffer.clear()
        nameReply.complete(false)
        // An SPP close during group negotiation is normal. Keep the accepted
        // name and IP; only a new exchange invalidates their queued callbacks.
    }

    /** Sends [MD_WIRELESS_INFO_REQUEST] over Bluetooth to prompt the head unit to enable Wi-Fi Direct. */
    @Synchronized
    fun begin(): Boolean {
        val ok = send(CarLifeFraming.cmd(MD_WIRELESS_INFO_REQUEST))
        if (ok) progress("Asking the car to turn on WiFi Direct") else DiagLog.d(tag, "Cannot send wireless info request because Bluetooth link is closed")
        return ok
    }

    /** Clears any previously received P2P name and re-requests [MD_TARGET_INFO_REQUEST]. */
    @Synchronized
    fun askName(): Boolean {
        carWifiName = null
        carWifiNetwork = null
        val ok = send(CarLifeFraming.cmd(MD_TARGET_INFO_REQUEST))
        if (ok) progress("Asking the car for its WiFi Direct name again")
        return ok
    }

    /** Updates the local Wi-Fi Direct IPv4 address and sends it to the car if already requested. */
    @Synchronized
    fun wifiDirectReady(ip: String?) {
        if (ip == null || ip != phoneIp) {
            ipSent = false
            ipSentAt = null
        }
        phoneIp = ip
        // An old request must not be mistaken for a new request after group loss.
        waitingForAddress = false
        if (ip != null && ipWanted) sendIp()
    }

    /**
     * Appends raw bytes from the Bluetooth RFCOMM stream, extracts complete CarLife command frames
     * (re-synchronizing byte-by-byte on invalid headers), and dispatches them within the current [exchange].
     */
    @Synchronized
    fun feed(chunk: ByteArray) {
        val currentExchange = exchange
        val frames = ArrayList<Pair<Int, ByteArray>>()
        for (b in chunk) buffer.add(b)
        var at = 0
        while (buffer.size - at >= CarLifeProtocol.HEAD_CMD) {
            val head = ByteArray(CarLifeProtocol.HEAD_CMD) { buffer[at + it] }
            val len = Bytes.u16(head, 0)
            // Resync one byte forward if the length exceeds bounds or reserved bytes [2..3] are non-zero.
            if (len > MAX_BODY || Bytes.u16(head, 2) != 0) {
                at++
                continue
            }
            if (buffer.size - at < CarLifeProtocol.HEAD_CMD + len) break
            val body = ByteArray(len) { buffer[at + CarLifeProtocol.HEAD_CMD + it] }
            at += CarLifeProtocol.HEAD_CMD + len
            frames += Bytes.u32(head, 4) to body
        }
        buffer.subList(0, at).clear()
        for ((id, body) in frames) {
            // A callback may start a new exchange on the same thread. Do not
            // apply the remainder of this old read to the reset state.
            if (exchange != currentExchange) break
            handle(id, body)
        }
    }

    private fun handle(serviceId: Int, body: ByteArray) {
        when (serviceId) {
            HU_WIRELESS_INFO -> {
                val r = ProtoReader(body)
                val type = r.int(1, -1)
                val band = r.int(2, 0)
                val info = type to band
                val changed = info != lastWirelessInfo
                lastWirelessInfo = info
                val line = "Car reported wireless capabilities${if (carWifiName == null) ", requesting Wi-Fi Direct name" else ""} | " +
                    "type=$type(${wirelessTypeName(type)}) band=$band(${wirelessBandName(band)})"
                if (changed) DiagLog.i(tag, line) else DiagLog.d(tag, line)
                // This describes supported transports, not an open WPS window.
                if (carWifiName != null) return
                progress("Asking the car for its WiFi Direct name")
                send(CarLifeFraming.cmd(MD_TARGET_INFO_REQUEST))
            }
            HU_TARGET_INFO -> {
                if (carWifiName != null) {
                    DiagLog.d(tag, "Car repeated its Wi-Fi Direct name, ignoring duplicate")
                    return
                }
                val r = ProtoReader(body)
                val name = r.string(1).orEmpty().trim()
                val rawNet = r.string(4).orEmpty()
                val net = P2pNetworkInfo.parse(rawNet)
                val networkSummary = when {
                    net != null -> "<ssidLen=${net.ssid.length}, freq=${net.freqMhz ?: "auto"}>"
                    rawNet.isEmpty() -> "absent"
                    else -> "<invalid descriptor, length=${rawNet.length}>"
                }
                DiagLog.i(tag, "Car sent Wi-Fi Direct target details | name='$name' info='${r.string(2).orEmpty()}' network=$networkSummary")
                if (name.isBlank()) {
                    DiagLog.w(tag, "Car sent empty Wi-Fi Direct target name, ignoring")
                    return
                }
                carWifiName = name
                carWifiNetwork = net
                progress("The car is on WiFi Direct as '$name'")
                val reply = nameReply
                onCarWifiName(name)
                reply.complete(true)
            }
            HU_IP_REQUEST -> {
                ipWanted = true
                val connected = commandConnected()
                val actionDesc = when {
                    connected -> ", ignoring because command channel is already connected"
                    phoneIp != null -> ", sending $phoneIp"
                    else -> ", waiting for Wi-Fi Direct address"
                }
                DiagLog.i(tag, "Car requested phone IP address$actionDesc | exchange=$exchange addressReady=${phoneIp != null} cmdConnected=$connected")
                waitingForAddress = phoneIp == null && !connected
                if (phoneIp != null) sendIp(requested = true) else if (!connected) {
                    progress("The car is waiting for WiFi Direct to connect")
                    onIpRequestWithoutAddress()
                }
            }
            HU_STATUS -> DiagLog.i(tag, "Car reported wireless setup status | status=${ProtoReader(body).int(1, -1)}")
            else -> DiagLog.rx(tag, "bluetooth ${CarLifeProtocol.name(serviceId)}", body)
        }
    }

    private fun wirelessTypeName(type: Int) = when (type) {
        0 -> "none"
        1 -> "Wi-Fi"
        2, 3 -> "Wi-Fi Direct"
        else -> "unknown"
    }

    private fun wirelessBandName(band: Int) = when (band) {
        0 -> "unspecified"
        1 -> "5 GHz"
        2 -> "2.4 GHz"
        in 2400..2500 -> "2.4 GHz"
        in 5000..5924 -> "5 GHz"
        else -> "unknown"
    }

    /**
     * Sends [MD_WIFI_IP] with the phone's Wi-Fi Direct IPv4 address if the CMD TCP channel is not
     * already connected, throttling repeated responses within [IP_REPLY_INTERVAL_MS].
     */
    @Synchronized
    private fun sendIp(requested: Boolean = false) {
        val ip = phoneIp ?: return
        // The vehicle SDK restarts its TCP client on MD_WIFI_IP. Answer a fresh
        // request during startup, but never restart an established CMD channel.
        if (commandConnected()) return
        val at = now()
        if (ipSent && (!requested || ipSentAt?.let { at - it < IP_REPLY_INTERVAL_MS } == true)) return
        ipSent = true
        ipSentAt = at
        if (send(CarLifeFraming.cmd(MD_WIFI_IP, ProtoWriter().string(1, ip).toByteArray()))) {
            progress("Told the car to connect to $ip")
        } else {
            ipSent = false
            ipSentAt = null
        }
    }

    companion object {
        private const val MAX_BODY = 4096
        private const val IP_REPLY_INTERVAL_MS = 2000L
        // Baidu CarLife Bluetooth SPP/RFCOMM wireless bootstrap service IDs (0x0010xxxx).
        const val MD_WIRELESS_INFO_REQUEST = 0x00100001
        const val HU_WIRELESS_INFO = 0x00108002
        const val MD_TARGET_INFO_REQUEST = 0x00100004
        const val HU_TARGET_INFO = 0x00108005
        const val HU_IP_REQUEST = 0x00108006
        const val MD_WIFI_IP = 0x00100007
        const val HU_STATUS = 0x00108009
    }
}
