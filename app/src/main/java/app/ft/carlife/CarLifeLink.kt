package app.ft.carlife

import android.content.Context
import android.net.TetheringInterface
import android.net.TetheringManager
import android.os.Build
import androidx.annotation.RequiresApi
import app.ft.core.Bytes
import app.ft.core.DiagLog
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** Callback invoked for each complete framed CarLife message received on [channel]. */
typealias LinkMessage = (channel: Int, head: ByteArray, body: ByteArray) -> Unit

/**
 * Transport abstraction for a CarLife session (multi-socket Wi-Fi TCP or multiplexed USB AOA).
 */
interface CarLifeLink {
    val name: String
    val isOpen: Boolean
    val connected: Boolean
    /** Starts listening/reading and delivers lifecycle and framed message callbacks. */
    fun start(scope: CoroutineScope, onMessage: LinkMessage, onEvent: (String) -> Unit, onConnected: () -> Unit, onClosed: (String) -> Unit)
    /** Sends a pre-framed [inner] CarLife packet on [channel]; returns `false` if unavailable or dropped. */
    fun send(channel: Int, inner: ByteArray): Boolean
    /** Stops the transport and closes all underlying sockets or streams. */
    fun stop()
}

/**
 * TCP multi-channel server transport for Baidu CarLife over Wi-Fi (Hotspot or Wi-Fi Direct).
 *
 * Binds one `ServerSocket` per CarLife channel in [ports]. Socket acceptance and disconnect
 * handling are serialized on [admissionDispatcher] so [cmdGeneration] and socket state transitions
 * stay ordered with session startup and watchdog checks.
 */
class WifiChannelLink(
    private val ports: Map<Int, Int>,
    private val refuse: (Socket) -> String? = { null },
    private val onBusy: (Int) -> Unit = {},
    private val onBound: (Int) -> Unit = {},
    private val onCommandConnected: () -> Unit = {},
    private val admissionDispatcher: CoroutineDispatcher = Dispatchers.IO
) : CarLifeLink {
    override val name = "WiFi"
    private val tag = "Link"
    private val running = AtomicBoolean(false)
    private val servers = HashMap<Int, ServerSocket>()
    private val sockets = HashMap<Int, Socket>()
    private val writers = HashMap<Int, CarLifeWriter<ByteArray>>()
    private val jobs = ArrayList<Job>()
    private var cmdGeneration = 0
    // Non-null while readLoop is executing onMessage for the active CH_CMD socket.
    private var commandProcessing: Socket? = null
    private var closedHook: ((String) -> Unit)? = null
    private var watch: Job? = null

    override val isOpen: Boolean get() = running.get() && synchronized(sockets) { sockets.isNotEmpty() }
    override val connected: Boolean get() = running.get() && synchronized(sockets) { sockets.containsKey(CarLifeProtocol.CH_CMD) }
    internal val commandGeneration: Long get() = synchronized(sockets) { cmdGeneration.toLong() }

    /**
     * Retires a stalled `CH_CMD` connection matching [expectedGeneration] if it is not actively
     * processing a message and [stillWaiting] holds. Called on [admissionDispatcher], just like
     * acceptance and disconnect callbacks.
     */
    internal fun retryCommand(expectedGeneration: Long, stillWaiting: () -> Boolean = { true }): Boolean {
        val command = synchronized(sockets) {
            if (cmdGeneration.toLong() != expectedGeneration) return false
            sockets[CarLifeProtocol.CH_CMD] ?: return false
        }
        // The IO handler may be finishing negotiation right now. Do not wait
        // for it on Main, and test its resulting state atomically with retirement.
        if (!dropAll(expectedCommand = command) { commandProcessing !== command && stillWaiting() }) return false
        closedHook?.invoke("CarLife startup negotiation timed out")
        return true
    }

    override fun start(scope: CoroutineScope, onMessage: LinkMessage, onEvent: (String) -> Unit, onConnected: () -> Unit, onClosed: (String) -> Unit) {
        running.set(true)
        closedHook = onClosed
        for ((channel, port) in ports) {
            jobs += scope.launch(Dispatchers.IO) {
                try {
                    val ss = NetUtil.listen(port, { onBusy(port) }) { running.get() } ?: return@launch
                    synchronized(servers) { servers[channel] = ss }
                    if (!running.get()) {
                        runCatching { ss.close() }
                        return@launch
                    }
                    onBound(port)
                    onEvent("WIFI ${CarLifeProtocol.channelName(channel)} listening on $port")
                    while (isActive && running.get()) {
                        val s = ss.accept()
                        // Admission and the CMD identity stamp must observe one group.
                        val generation = withContext(admissionDispatcher) {
                            if (refuse(s) != null) {
                                runCatching { s.close() }
                                return@withContext null
                            }
                            tune(s, channel)
                            val stale = synchronized(sockets) { sockets[channel] }
                            if (stale != null && channel == CarLifeProtocol.CH_CMD) {
                                DiagLog.w(tag, "Head unit reconnected on command channel while previous socket was open, restarting session | channel=${CarLifeProtocol.channelName(channel)}")
                                dropAll()
                                onClosed("head unit connected again")
                            }
                            var replaced: Pair<Socket?, CarLifeWriter<ByteArray>?>? = null
                            val acceptedGeneration = synchronized(sockets) {
                                if (!running.get()) {
                                    s.close()
                                    return@withContext null
                                }
                                replaced = sockets.put(channel, s) to writers.remove(channel)
                                writers[channel] = CarLifeWriter("ft-wifi-send-$channel") { write(channel, s, it) }
                                if (channel == CarLifeProtocol.CH_CMD) cmdGeneration++
                                cmdGeneration
                            }
                            replaced?.let { (oldSocket, oldWriter) ->
                                runCatching { oldSocket?.close() }
                                oldWriter?.close()
                            }
                            onEvent("WIFI ${CarLifeProtocol.channelName(channel)} connected from ${s.inetAddress.hostAddress}")
                            if (channel == CarLifeProtocol.CH_CMD) {
                                onConnected()
                                onCommandConnected()
                                watchCar(scope, s)
                            }
                            acceptedGeneration
                        } ?: continue
                        scope.launch(Dispatchers.IO) {
                            readLoop(channel, s, onMessage)
                            withContext(admissionDispatcher) {
                                if (channel == CarLifeProtocol.CH_CMD) {
                                    // Command EOF ends the whole Baidu session, not just this lane.
                                    if (dropAll(expectedCommand = s)) {
                                        onEvent("WIFI ${CarLifeProtocol.channelName(channel)} disconnected")
                                        onClosed("head unit disconnected")
                                    }
                                    return@withContext
                                }
                                var writer: CarLifeWriter<ByteArray>? = null
                                val current = synchronized(sockets) {
                                    val mine = sockets[channel] === s
                                    if (mine) {
                                        sockets.remove(channel)
                                        writer = writers.remove(channel)
                                    }
                                    mine
                                }
                                writer?.close()
                                if (!current) return@withContext
                                onEvent("WIFI ${CarLifeProtocol.channelName(channel)} disconnected")
                            }
                        }
                    }
                } catch (t: Throwable) {
                    if (running.get()) DiagLog.w(tag, "Wi-Fi server socket loop ended unexpectedly | channel=${CarLifeProtocol.channelName(channel)} error=${t.message ?: t.javaClass.simpleName}")
                }
            }
        }
    }

    /** Applies TCP low-latency, linger-zero (fast port reuse), buffer sizing, and QoS traffic class per channel. */
    private fun tune(s: Socket, channel: Int) {
        runCatching { s.tcpNoDelay = true }
        runCatching { s.keepAlive = true }
        // Force RST on close so reconnecting head units do not collide with lingering sockets.
        runCatching { s.setSoLinger(true, 0) }
        runCatching { s.receiveBufferSize = BUFFER }
        runCatching {
            s.sendBufferSize = when (channel) {
                CarLifeProtocol.CH_TTS -> VOICE_BUFFER
                CarLifeProtocol.CH_MEDIA -> MUSIC_BUFFER
                else -> BUFFER
            }
        }
        trafficClass(channel)?.let { tc -> runCatching { s.trafficClass = tc } }
    }

    private fun trafficClass(channel: Int): Int? = when (channel) {
        CarLifeProtocol.CH_MEDIA, CarLifeProtocol.CH_TTS -> TOS_VOICE
        CarLifeProtocol.CH_VIDEO -> TOS_VIDEO
        else -> null
    }

    /**
     * Atomically clears all channel sockets/writers and bumps [cmdGeneration], optionally guarded
     * by [expectedCommand] and [canDrop] under the `sockets` lock.
     */
    private fun dropAll(expectedCommand: Socket? = null, canDrop: () -> Boolean = { true }): Boolean {
        val all = synchronized(sockets) {
            if (expectedCommand != null && sockets[CarLifeProtocol.CH_CMD] !== expectedCommand) return false
            if (!canDrop()) return false
            val list = sockets.values.toList() to writers.values.toList()
            sockets.clear()
            writers.clear()
            cmdGeneration++
            list
        }
        watch?.cancel()
        all.first.forEach { runCatching { it.close() } }
        all.second.forEach { it.close() }
        return true
    }

    @Volatile private var progressAt = 0L

    private fun sinceProgress(): Long = android.os.SystemClock.elapsedRealtime() - progressAt

    /**
     * Periodically checks head unit liveness while [s] is the active `CH_CMD` socket,
     * keeping the link open as long as either reachability probes or recent traffic succeed.
     */
    private fun watchCar(scope: CoroutineScope, s: Socket) {
        watch?.cancel()
        watch = scope.launch(Dispatchers.IO) {
            var misses = 0
            while (isActive && running.get() && !s.isClosed) {
                delay(REACH_EVERY_MS)
                if (s.isClosed || synchronized(sockets) { sockets[CarLifeProtocol.CH_CMD] !== s }) break
                val reachable = probeCar(s)
                if (CarWatch.alive(reachable, sinceProgress())) {
                    if (!reachable) DiagLog.i(tag, "Head unit did not answer ping, keeping connection because traffic is active | idleMs=${sinceProgress()}")
                    misses = 0
                    continue
                }
                misses++
                DiagLog.w(tag, "Head unit missed ping and sent no data recently, retrying reachability check | idleSec=${sinceProgress() / 1000} misses=$misses")
                if (misses < 2) {
                    delay(REACH_RETRY_MS)
                    val again = probeCar(s)
                    if (CarWatch.alive(again, sinceProgress())) {
                        misses = 0
                        continue
                    }
                    misses++
                }
                DiagLog.w(tag, "Head unit stopped answering pings and traffic, closing connection | idleSec=${sinceProgress() / 1000} misses=$misses")
                withContext(admissionDispatcher) {
                    if (dropAll(expectedCommand = s)) closedHook?.invoke("head unit stopped answering")
                }
                break
            }
        }
    }

    private fun probeCar(s: Socket): Boolean = CarWatch.probe(
        { s.inetAddress.isReachable(REACH_TIMEOUT_MS) },
        { DiagLog.w(tag, "Head unit reachability check failed | error=${it.javaClass.simpleName} msg=${it.message.orEmpty()}") }
    )

    /** Reads length-prefixed CarLife frames from [s] until EOF, protocol error, or socket replacement. */
    private fun readLoop(channel: Int, s: Socket, onMessage: LinkMessage) {
        try {
            val i = java.io.BufferedInputStream(s.getInputStream(), 32 * 1024)
            val hl = CarLifeFraming.headLen(channel)
            while (running.get() && !s.isClosed) {
                val head = ByteArray(hl)
                Bytes.readFully(i, head)
                val len = CarLifeFraming.bodyLen(channel, head)
                if (len < 0 || len > CarLifeFraming.maxBody(channel)) throw IllegalStateException("bad body length $len")
                val body = ByteArray(len)
                Bytes.readFully(i, body)
                if (channel == CarLifeProtocol.CH_CMD) {
                    synchronized(sockets) {
                        if (!running.get() || sockets[channel] !== s) return
                        commandProcessing = s
                    }
                    try {
                        progressAt = android.os.SystemClock.elapsedRealtime()
                        onMessage(channel, head, body)
                    } finally {
                        synchronized(sockets) { if (commandProcessing === s) commandProcessing = null }
                    }
                } else {
                    progressAt = android.os.SystemClock.elapsedRealtime()
                    onMessage(channel, head, body)
                }
            }
        } catch (t: Throwable) {
            if (running.get()) DiagLog.d(tag, "Wi-Fi channel read loop ended | channel=${CarLifeProtocol.channelName(channel)} error=${t.message ?: t.javaClass.simpleName}")
        } finally {
            runCatching { s.close() }
            var writer: CarLifeWriter<ByteArray>? = null
            synchronized(sockets) {
                if (sockets[channel] === s) writer = writers.remove(channel)
            }
            writer?.close()
        }
    }

    override fun send(channel: Int, inner: ByteArray): Boolean {
        val writer = synchronized(sockets) { writers[channel] } ?: return false
        return writer.send(inner, asynchronous = onCarLifeMainThread())
    }

    /** Capture the writer under the same lock as the command identity. */
    internal fun sendForCommand(generation: Long, channel: Int, inner: ByteArray): Boolean {
        val writer = synchronized(sockets) {
            if (cmdGeneration.toLong() != generation || !sockets.containsKey(CarLifeProtocol.CH_CMD)) return false
            writers[channel]
        } ?: return false
        return writer.send(inner, asynchronous = onCarLifeMainThread())
    }

    private fun write(channel: Int, s: Socket, inner: ByteArray): Boolean {
        if (!running.get() || s.isClosed) return false
        return try {
            val o = s.getOutputStream()
            o.write(inner)
            o.flush()
            progressAt = android.os.SystemClock.elapsedRealtime()
            true
        } catch (t: Throwable) {
            if (!running.get() || s.isClosed) {
                DiagLog.d(tag, "Wi-Fi channel write ended because socket closed | channel=${CarLifeProtocol.channelName(channel)} error=${t.message ?: t.javaClass.simpleName}")
            } else {
                DiagLog.e(tag, "Wi-Fi channel write failed | channel=${CarLifeProtocol.channelName(channel)}", t)
            }
            runCatching { s.close() }
            false
        }
    }

    override fun stop() {
        running.set(false)
        watch?.cancel()
        dropAll()
        synchronized(servers) { servers.values.forEach { runCatching { it.close() } }; servers.clear() }
        jobs.forEach { it.cancel() }
        jobs.clear()
    }

    companion object {
        private const val BUFFER = 327_680
        private const val VOICE_BUFFER = 8 * 1024
        private const val MUSIC_BUFFER = 16 * 1024
        private const val TOS_VOICE = 0xB8
        private const val TOS_VIDEO = 0x88
        private const val REACH_EVERY_MS = 180_000L
        private const val REACH_RETRY_MS = 10_000L
        private const val REACH_TIMEOUT_MS = 5000
    }
}

/**
 * Network binding, interface discovery, and subnet helpers for Wi-Fi Direct and Hotspot links.
 */
object NetUtil {
    /**
     * Binds a `ServerSocket` on [port] with `SO_REUSEADDR`, retrying until [alive] becomes false.
     * Invokes [onBusy] once after [BUSY_AFTER_TRIES] consecutive `BindException`s (if non-null),
     * or throws after 40 attempts when [onBusy] is `null`.
     */
    suspend fun listen(port: Int, onBusy: (() -> Unit)? = null, alive: () -> Boolean): ServerSocket? {
        var tries = 0
        while (alive()) {
            val ss = ServerSocket()
            try {
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(port))
                return ss
            } catch (e: BindException) {
                runCatching { ss.close() }
                tries++
                if (onBusy == null && tries >= 40) throw e
                if (tries == 1) DiagLog.d("Link", "TCP port is still in use, retrying bind | port=$port")
                if (onBusy != null && tries == BUSY_AFTER_TRIES) onBusy()
                delay(if (tries < BUSY_AFTER_TRIES) 250 else 2000)
            }
        }
        return null
    }

    private const val BUSY_AFTER_TRIES = 8

    /** Returns the first active non-loopback site-local IPv4 address on the device, or `null`. */
    fun localIpv4(): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address && it.isSiteLocalAddress }
            ?.hostAddress
    } catch (_: Throwable) {
        null
    }

    /** Returns the IPv4 address assigned to the given Wi-Fi Direct [iface], or `null`. */
    fun wifiDirectIpv4(iface: String?): String? = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !iface.isNullOrBlank() && it.name == iface }
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is Inet4Address }
            ?.hostAddress
    } catch (_: Throwable) {
        null
    }

    /** Returns `true` if any `p2p-*` network interface is currently up. */
    fun p2pGroupUp(): Boolean = try {
        NetworkInterface.getNetworkInterfaces().toList().any { it.isUp && it.name.startsWith("p2p-") }
    } catch (_: Throwable) {
        false
    }

    /** Reads Android broadcasts for Wi-Fi AP interfaces, excluding USB and Bluetooth tethering. */
    fun apInterfaces(context: android.content.Context?): Set<String> {
        val out = LinkedHashSet<String>()
        if (context == null) return out
        fun sticky(action: String): android.content.Intent? = runCatching {
            val f = android.content.IntentFilter(action)
            if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(null, f, android.content.Context.RECEIVER_NOT_EXPORTED) else context.registerReceiver(null, f)
        }.getOrNull()
        // wifi_state == 13 corresponds to WifiManager.WIFI_AP_STATE_ENABLED.
        sticky("android.net.wifi.WIFI_AP_STATE_CHANGED")?.let { i ->
            if (i.getIntExtra("wifi_state", -1) == 13) i.getStringExtra("wifi_ap_interface_name")?.takeIf { it.isNotBlank() }?.let { out += it }
        }
        sticky("android.net.conn.TETHER_STATE_CHANGED")?.let { i ->
            val tethered = i.getStringArrayListExtra("tetherArray") ?: i.getStringArrayListExtra("activeArray")
            tethered?.filter { it == "wlan0" || isSoftApInterfaceName(it) }?.let { out += it }
        }
        return out
    }

    /** Reads the system's typed tethering state. A null result means the state was unavailable. */
    internal suspend fun wifiTetheringActive(context: Context): Boolean? {
        if (Build.VERSION.SDK_INT < 36) return null
        return wifiTetheringSnapshot(context)
    }

    @RequiresApi(36)
    private suspend fun wifiTetheringSnapshot(context: Context): Boolean? {
        val manager = context.getSystemService(TetheringManager::class.java) ?: return null
        var callback: TetheringManager.TetheringEventCallback? = null
        return try {
            withTimeoutOrNull(1_000) {
                suspendCancellableCoroutine { result ->
                    val listener = object : TetheringManager.TetheringEventCallback {
                        override fun onTetheredInterfacesChanged(interfaces: Set<TetheringInterface>) {
                            if (result.isActive) result.resume(interfaces.any { it.type == TetheringManager.TETHERING_WIFI })
                        }
                    }
                    callback = listener
                    try {
                        manager.registerTetheringEventCallback(context.mainExecutor, listener)
                    } catch (_: RuntimeException) {
                        if (result.isActive) result.resume(null)
                    }
                }
            }
        } finally {
            callback?.let { runCatching { manager.unregisterTetheringEventCallback(it) } }
        }
    }

    private fun stationInterfaces(context: android.content.Context?): Set<String> {
        val cm = context?.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager ?: return emptySet()
        return runCatching {
            @Suppress("DEPRECATION")
            cm.allNetworks.filter { n -> cm.getNetworkCapabilities(n)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) == true }
                .mapNotNull { n -> cm.getLinkProperties(n)?.interfaceName }.toSet()
        }.getOrDefault(emptySet())
    }

    /**
     * Returns active hotspot `NetworkInterface`s, preferring explicit AP/tether broadcast names and
     * falling back to common SoftAP interface prefixes while excluding Wi-Fi client interfaces.
     */
    fun hotspotInterfaces(context: android.content.Context? = null): List<NetworkInterface> = try {
        val all = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        val named = apInterfaces(context)
        val station = stationInterfaces(context)
        // ColorOS can expose a tethered wlan2 as a Wi-Fi network as well. Explicit
        // tethering information takes precedence over the transport heuristic.
        val byName = all.filter { it.name in named && it.inetAddresses.toList().any { a -> a is Inet4Address } }
        if (byName.isNotEmpty()) byName
        else {
            all.filter { n -> n.name !in station && isSoftApInterfaceName(n.name) && n.inetAddresses.toList().any { it is Inet4Address } }
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /** Returns the first IPv4 address bound to an active hotspot interface, or `null`. */
    fun hotspotIpv4(context: android.content.Context? = null): String? =
        hotspotInterfaces(context).flatMap { it.inetAddresses.toList() }.firstOrNull { it is Inet4Address }?.hostAddress

    /** Returns `(address, prefixLength)` pairs for all active hotspot IPv4 interfaces. */
    fun hotspotAddresses(context: android.content.Context?): List<Pair<Inet4Address, Int>> =
        hotspotInterfaces(context).flatMap { n -> n.interfaceAddresses.mapNotNull { a -> (a.address as? Inet4Address)?.let { it to a.networkPrefixLength.toInt() } } }

    private val HOTSPOT_NAMES = listOf("swlan", "ap", "softap", "wlan1", "wlan2", "wifi_ap")
    private fun isSoftApInterfaceName(name: String): Boolean = HOTSPOT_NAMES.any { name.startsWith(it) }

    /** Returns distinct IPv4 broadcast addresses for up, non-loopback interfaces matching [include]. */
    fun broadcastAddresses(include: (String) -> Boolean): List<InetAddress> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && include(it.name) }
            .flatMap { it.interfaceAddresses }
            .mapNotNull { it.broadcast }
            .filter { it is Inet4Address }
            .distinct()
    } catch (_: Throwable) {
        emptyList()
    }

    /** Finds the local network interface whose subnet contains [remote], or `"lo"` for loopback. */
    fun interfaceFor(remote: InetAddress): String? = try {
        if (remote.isLoopbackAddress) "lo"
        else NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp }
            .firstOrNull { n -> n.interfaceAddresses.any { a -> sameSubnet(a.address, remote, a.networkPrefixLength.toInt()) } }
            ?.name
    } catch (_: Throwable) {
        null
    }

    private fun sameSubnet(a: InetAddress, b: InetAddress, prefix: Int): Boolean {
        val x = a.address
        val y = b.address
        if (x.size != y.size || prefix <= 0) return false
        var bits = prefix.coerceAtMost(x.size * 8)
        var i = 0
        while (bits > 0) {
            val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            if ((x[i].toInt() and mask) != (y[i].toInt() and mask)) return false
            bits -= 8
            i++
        }
        return true
    }
}

/** Reachability/liveness helper for [WifiChannelLink.watchCar]. */
internal object CarWatch {
    const val TAKING_DATA_MS = 15_000L

    /** Considers the head unit alive if it answered a probe or sent/received traffic within [TAKING_DATA_MS]. */
    fun alive(answeredPing: Boolean, sinceProgressMs: Long): Boolean = answeredPing || sinceProgressMs < TAKING_DATA_MS

    /** Executes [check], catching and reporting exceptions via [onError] and returning `false`. */
    fun probe(check: () -> Boolean, onError: (Exception) -> Unit): Boolean = try {
        check()
    } catch (e: Exception) {
        onError(e)
        false
    }
}
