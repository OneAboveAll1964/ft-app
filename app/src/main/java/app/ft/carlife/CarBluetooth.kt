package app.ft.carlife

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothServerSocket
import android.bluetooth.BluetoothSocket
import android.content.Context
import app.ft.core.DiagLog
import app.ft.core.Prefs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * RFCOMM server for wireless CarLife setup: advertises both the CarLife-specific UUID and standard
 * SPP UUID, accepts incoming calls from the car, and streams raw exchange frames to [CarWirelessSetup].
 *
 * Each accepted socket increments [connectionGeneration] so stale readers/writers and pending
 * retry logic cannot accidentally act on an older RFCOMM session.
 */
@SuppressLint("MissingPermission")
class CarBluetooth(context: Context, private val prefs: Prefs, private val scope: CoroutineScope) {
    private val tag = "CarBT"
    private val adapter: BluetoothAdapter? = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    @Volatile private var listener: Listener? = null
    @Volatile private var lastListenFailure = ""
    private var serverJob: Job? = null
    /** Invoked on each incoming RFCOMM read chunk with `(generation, frameBytes)`. */
    var onFrame: ((Long, ByteArray) -> Unit)? = null
    /** Invoked with `(generation, deviceName)` when connected, and `(generation, null)` on disconnect. */
    var onCar: ((Long, String?) -> Unit)? = null
    /** Monotonic ID incremented on every new RFCOMM session or explicit [stop]. */
    @Volatile var connectionGeneration = 0L
        private set
    /** Optional UI status callback for human-readable Bluetooth state messages. */
    var onStep: ((String) -> Unit)? = null

    /** True while an RFCOMM socket for the current [Listener] is connected. */
    val open: Boolean get() = listener?.socket?.isConnected == true

    /** Starts the RFCOMM accept loop if not already active. Idempotent across repeated calls. */
    @Synchronized
    fun start() {
        if (serverJob?.isActive == true) return
        listener?.close()
        val owner = Listener()
        listener = owner
        serverJob = scope.launch(Dispatchers.IO) {
            coroutineScope {
                // Cancellation must close blocking accept/read before waiting for their jobs.
                val cleanup = launch(start = CoroutineStart.UNDISPATCHED) {
                    try { awaitCancellation() } finally { owner.close() }
                }
                try { listen(owner) } finally { owner.close(); cleanup.cancel() }
            }
        }
    }

    /** Stops the RFCOMM accept loop, closes all sockets, and bumps [connectionGeneration]. */
    @Synchronized
    fun stop() {
        connectionGeneration++
        serverJob?.cancel()
        serverJob = null
        listener?.close()
        listener = null
    }

    /** Retire only the stalled conversation, keeping the accept loop alive. */
    fun disconnect(generation: Long): Boolean {
        val (owner, socket) = synchronized(this) {
            if (connectionGeneration != generation) return false
            val owner = listener ?: return false
            owner to (owner.socket ?: return false)
        }
        owner.release(socket)
        return true
    }

    /** Writes [bytes] to the active RFCOMM socket if its generation still matches [generation]. */
    fun send(bytes: ByteArray, generation: Long = connectionGeneration): Boolean {
        val s = synchronized(this) {
            if (connectionGeneration != generation) return false
            listener?.socket ?: return false
        }
        return runCatching {
            s.outputStream.write(bytes)
            s.outputStream.flush()
            DiagLog.tx(tag, "bluetooth", bytes)
            true
        }.getOrElse {
            DiagLog.w(tag, "Could not write to car over Bluetooth | error=${it.javaClass.simpleName} msg=${it.message.orEmpty()}")
            false
        }
    }

    // Tracks open server/client Bluetooth sockets so coroutine cancellation can close blocking I/O cleanly.
    private class Listener {
        private var closed = false
        private var servers: List<BluetoothServerSocket> = emptyList()
        private val accepted = HashSet<BluetoothSocket>()
        @Volatile var socket: BluetoothSocket? = null
            private set

        @Synchronized fun offer(next: List<BluetoothServerSocket>) {
            if (closed) next.forEach { runCatching { it.close() } } else servers = next
        }
        @Synchronized fun accept(s: BluetoothSocket): Boolean {
            if (closed) { runCatching { s.close() }; return false }
            accepted.add(s)
            return true
        }
        @Synchronized fun release(s: BluetoothSocket) {
            if (accepted.remove(s)) runCatching { s.close() }
            if (socket === s) socket = null
        }
        @Synchronized fun connect(s: BluetoothSocket): Boolean {
            if (closed || s !in accepted) return false
            socket = s
            return true
        }
        @Synchronized fun closeServers() {
            servers.forEach { runCatching { it.close() } }
            servers = emptyList()
        }
        @Synchronized fun close() {
            closed = true
            closeServers()
            accepted.toList().forEach { release(it) }
        }
    }

    private suspend fun listen(owner: Listener) {
        val a = adapter ?: return
        var moaned = false
        while (currentCoroutineContext().isActive) {
            if (!a.isEnabled) {
                if (!moaned) {
                    moaned = true
                    onStep?.invoke("Turn on bluetooth")
                }
                delay(3000)
                continue
            }
            moaned = false
            // Listen on both CarLife and standard SPP UUIDs; the first accepted connection wins.
            val offers = listOf(CARLIFE_UUID to "CarLife", SPP_UUID to "SPP")
            val failures = ArrayList<String>()
            val offered = offers.mapNotNull { (uuid, label) ->
                runCatching { a.listenUsingRfcommWithServiceRecord(SERVICE_NAME, uuid) }
                    .onFailure { failures += "$label ($uuid): ${it.javaClass.simpleName} ${it.message ?: ""}" }
                    .getOrNull()?.let { it to label }
            }
            val failed = failures.joinToString("; ")
            if (failed.isNotEmpty() && failed != lastListenFailure) DiagLog.w(tag, "Could not offer Bluetooth RFCOMM service, retrying in 3s | failures=$failed")
            lastListenFailure = failed
            if (offered.isEmpty()) {
                delay(3000)
                continue
            }
            owner.offer(offered.map { it.first })
            DiagLog.i(tag, "Offering Bluetooth RFCOMM service '$SERVICE_NAME', waiting for the car to call | channels=${offered.joinToString(",") { it.second }}")
            onStep?.invoke("Waiting for the car to call over bluetooth")
            val call = coroutineScope {
                val winner = CompletableDeferred<Pair<BluetoothSocket, String>?>()
                val waits = offered.map { (ss, label) ->
                    launch(Dispatchers.IO) {
                        while (isActive && !winner.isCompleted) {
                            val s = runCatching { ss.accept() }
                                .onFailure { if (isActive && !winner.isCompleted) DiagLog.d(tag, "Bluetooth listener stopped waiting | channel=$label error=${it.javaClass.simpleName} msg=${it.message.orEmpty()}") }
                                .getOrNull() ?: return@launch
                            // Reject callers from other devices once the vehicle Bluetooth MAC is pinned.
                            val locked = prefs.carLifeVehicleAddress.orEmpty()
                            if (locked.isNotBlank() && !s.remoteDevice?.address.equals(locked, true)) {
                                if (prefs.showOtherDevicesInLogs) DiagLog.d(tag, "Ignored Bluetooth caller from non-matching device | name='${s.remoteDevice?.name}' addr=${s.remoteDevice?.address}")
                                runCatching { s.close() }
                                continue
                            }
                            if (owner.accept(s) && !winner.complete(s to label)) owner.release(s)
                            break
                        }
                    }
                }
                launch { waits.joinAll(); winner.complete(null) }
                try { winner.await() } finally { owner.closeServers() }
            }
            if (call == null) {
                delay(1000)
                continue
            }
            try {
                talk(owner, call.first, call.second)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                DiagLog.e(tag, "Bluetooth session failed, waiting for the car to reconnect", e)
            }
            delay(800)
        }
    }

    private suspend fun talk(owner: Listener, s: BluetoothSocket, label: String) {
        val address = runCatching { s.remoteDevice?.address }.getOrNull().orEmpty()
        fun accepted(): Boolean = prefs.carLifeVehicleAddress.orEmpty().let { it.isBlank() || it.equals(address, true) }
        if (!accepted()) {
            owner.release(s)
            return
        }
        val who = runCatching { s.remoteDevice?.name }.getOrNull() ?: "The car"
        DiagLog.i(tag, "Car '$who' connected over Bluetooth | channel=$label")
        runCatching {
            val d = s.remoteDevice
            val bond = d?.bondState
            val type = d?.type
            val conn = s.connectionType
            DiagLog.i(tag, "Car Bluetooth link details | addr=${d?.address} class=0x${Integer.toHexString(d?.bluetoothClass?.deviceClass ?: 0)} bond=$bond(${bondName(bond)}) type=$type(${btTypeName(type)}) conn=$conn(${connTypeName(conn)}) maxRx=${s.maxReceivePacketSize}")
        }
        val generation = synchronized(this) {
            if (listener !== owner || !owner.connect(s)) return
            carAddress = address
            ++connectionGeneration
        }
        try {
            if (!currentCoroutineContext().isActive) return
            if (prefs.carLifeVehicleAddress.orEmpty().isBlank() && carAddress.isNotBlank()) prefs.carBtAddress = carAddress
            onCar?.invoke(generation, who)
            val input = runCatching { s.inputStream }.getOrNull()
            val buf = ByteArray(512)
            var seen = 0
            var why = "the link ended"
            while (currentCoroutineContext().isActive) {
                val n = runCatching { input?.read(buf) ?: -1 }.getOrElse { why = "${it.javaClass.simpleName} ${it.message ?: ""}"; -1 }
                if (!accepted() || listener !== owner || connectionGeneration != generation) break
                if (n < 0) break
                if (n == 0) continue
                seen++
                val frame = buf.copyOf(n)
                if (seen <= 20 || seen % 30 == 0) DiagLog.rx(tag, "bluetooth #$seen", frame)
                onFrame?.invoke(generation, frame)
            }
            if (accepted() || prefs.showOtherDevicesInLogs) DiagLog.i(tag, "Bluetooth link to '$who' closed, returning to accept loop | reason=\"$why\" frames=$seen")
        } finally {
            owner.release(s)
            if (listener === owner && connectionGeneration == generation) onCar?.invoke(generation, null)
        }
    }

    private fun bondName(state: Int?) = when (state) {
        10 -> "unbonded"
        11 -> "bonding"
        12 -> "bonded"
        else -> "unknown"
    }

    private fun btTypeName(type: Int?) = when (type) {
        1 -> "Classic"
        2 -> "BLE"
        3 -> "Classic+BLE"
        else -> "unknown"
    }

    private fun connTypeName(type: Int) = when (type) {
        1 -> "RFCOMM"
        2 -> "SCO"
        3 -> "L2CAP"
        4 -> "L2CAP_LE"
        else -> "unknown"
    }

    /** Bluetooth MAC address of the most recently accepted car caller. */
    @Volatile var carAddress: String = ""
        private set

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private val CARLIFE_UUID: UUID = UUID.fromString("a45bc7e5-bb50-4949-9de1-f78299cf6d78")
        private const val SERVICE_NAME = "carlife"
    }
}
