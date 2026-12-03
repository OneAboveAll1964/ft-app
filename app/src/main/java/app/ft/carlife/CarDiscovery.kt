package app.ft.carlife

import app.ft.core.Bytes
import app.ft.core.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress

/**
 * Listens on UDP [PORT] (8999) for CarLife discovery probes from the head unit and replies
 * with a `ready` JSON payload when the sender's address passes the [allowed] link filter.
 */
class CarDiscovery(private val scope: CoroutineScope, private val allowed: (InetAddress) -> Boolean) {
    private val tag = "Beacon"
    private var job: Job? = null
    @Volatile private var socket: DatagramSocket? = null

    /** Binds UDP [PORT] and starts responding to CarLife host probes on [Dispatchers.IO]. */
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            val s = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(PORT))
                }
            }.getOrElse {
                DiagLog.w(tag, "Could not bind UDP discovery listener, car probes will be missed | port=$PORT error=${it.message ?: it.javaClass.simpleName}")
                return@launch
            }
            socket = s
            val buf = ByteArray(1024)
            // Rate-limit noisy ignored/blocked sender logs to once every 30s per key.
            val heard = HashMap<String, Long>()
            fun note(key: String, line: () -> String) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - (heard[key] ?: 0L) < 30_000) return
                heard[key] = now
                DiagLog.d(tag, line())
            }
            while (isActive) {
                val p = DatagramPacket(buf, buf.size)
                if (runCatching { s.receive(p) }.isFailure) break
                val text = String(p.data, p.offset, p.length, Charsets.UTF_8)
                val from = p.address
                if (!text.contains("carlifehost")) {
                    val shown = text.take(120).replace(Regex("[^\\x20-\\x7E]"), ".")
                    note("other ${from.hostAddress} ${text.take(12)}") { "Ignored non-CarLife UDP packet | port=$PORT from=${from.hostAddress}:${p.port} bytes=${p.length} preview='$shown' hex=${Bytes.hex(p.data.copyOfRange(p.offset, p.offset + p.length), 48)}" }
                    continue
                }
                if (!allowed(from)) {
                    note("blocked ${from.hostAddress}") { "Ignored CarLife discovery probe from wrong network link | from=${from.hostAddress}:${p.port} preview='${text.take(120)}'" }
                    continue
                }
                runCatching { s.send(DatagramPacket(READY, READY.size, from, p.port)) }
                    .onSuccess { DiagLog.i(tag, "Answered CarLife discovery probe from car | from=${from.hostAddress}:${p.port}") }
                    .onFailure { DiagLog.w(tag, "Failed to send CarLife discovery reply to car | to=${from.hostAddress}:${p.port} error=${it.message ?: it.javaClass.simpleName}") }
            }
            runCatching { s.close() }
        }
    }

    /** Closes the UDP socket (unblocking `receive`) and cancels the listener coroutine. */
    fun stop() {
        runCatching { socket?.close() }
        socket = null
        job?.cancel()
        job = null
    }

    companion object {
        /** UDP port on which CarLife head units send JSON discovery probes. */
        const val PORT = 8999
        private val READY = "{\"carlifehost\":\"carlife\",\"status\":\"ready\"}".toByteArray()
    }
}
