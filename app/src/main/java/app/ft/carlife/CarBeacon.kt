package app.ft.carlife

import app.ft.core.DiagLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * Periodically broadcasts CarLife UDP discovery beacons so the head unit can locate this phone
 * on the active Wi-Fi / P2P / hotspot link.
 */
class CarBeacon(
    private val scope: CoroutineScope,
    private val targets: () -> Collection<InetAddress>,
    private val groupOwner: () -> InetAddress? = { null },
    private val hello: () -> String = { "" }
) {
    private val tag = "Beacon"
    private var job: Job? = null
    private var sent = 0

    /** True while the periodic beacon coroutine is active. */
    val running: Boolean get() = job?.isActive == true

    /** Starts sending discovery UDP packets every 1.5 seconds if not already running. */
    fun start() {
        if (running) return
        sent = 0
        job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                tick()
                delay(1500)
            }
        }
    }

    /** Stops the periodic beacon loop. */
    fun stop() {
        job?.cancel()
        job = null
    }

    /** Sends one round of CarLife discovery broadcasts and optional unicast hello to [groupOwner]. */
    private fun tick() {
        val targets = LinkedHashSet<InetAddress>(targets())
        val owner = groupOwner()
        var ok = 0
        var helloSent = false
        if (targets.isNotEmpty() || owner != null) {
            runCatching {
                DatagramSocket().use { s ->
                    s.broadcast = true
                    for (t in targets) {
                        runCatching { s.send(DatagramPacket(HOST, HOST.size, t, CarLifeProtocol.DISCOVERY_PORT)); ok++ }
                            .onFailure { e -> if (sent == 0) DiagLog.d(tag, "Failed sending CarLife discovery beacon | target=${t.hostAddress ?: "unknown"} port=${CarLifeProtocol.DISCOVERY_PORT} error=${e.javaClass.simpleName} message=${e.message ?: "none"}") }
                    }
                    if (owner != null) {
                        // Some P2P head units only respond to a direct JSON hello on HELLO_PORT (8999).
                        val h = hello().toByteArray()
                        if (h.isNotEmpty()) runCatching { s.send(DatagramPacket(h, h.size, owner, HELLO_PORT)); helloSent = true }
                            .onFailure { e -> if (sent == 0) DiagLog.d(tag, "Failed sending CarLife P2P hello packet | owner=${owner.hostAddress ?: "unknown"} port=$HELLO_PORT error=${e.javaClass.simpleName} message=${e.message ?: "none"}") }
                    }
                }
            }.onFailure { e -> DiagLog.w(tag, "Could not open UDP socket for CarLife discovery beacon | error=${e.javaClass.simpleName} message=${e.message ?: "none"}") }
        }
        sent++
        // Throttle periodic info logs (#1, #4, then every 40 ticks / ~60s) to avoid flooding DiagLog.
        if (sent == 1 || sent == 4 || sent % 40 == 0) {
            val targetList = targets.joinToString(",") { it.hostAddress ?: "?" }.ifBlank { "none" }
            val ownerInfo = if (helloSent) " helloOwner=${owner?.hostAddress ?: "unknown"} helloPort=$HELLO_PORT" else ""
            DiagLog.i(
                tag,
                if (targets.isEmpty() && !helloSent) {
                    "CarLife discovery beacon skipped because no broadcast network is active | tick=$sent port=${CarLifeProtocol.DISCOVERY_PORT}"
                } else {
                    "Broadcasted CarLife discovery beacon so the head unit can find this phone | tick=$sent port=${CarLifeProtocol.DISCOVERY_PORT} sentCount=$ok targets=$targetList$ownerInfo"
                }
            )
        }
    }

    companion object {
        /** UDP port used for direct JSON hello handshakes with a P2P group owner. */
        const val HELLO_PORT = 8999
        private val HOST = "CarlifeHost".toByteArray()
    }
}
