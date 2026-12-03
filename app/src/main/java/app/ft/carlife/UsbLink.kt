package app.ft.carlife

import app.ft.core.Bytes
import app.ft.core.DiagLog
import kotlinx.coroutines.CoroutineScope
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Framing and demultiplexing helpers for CarLife packets multiplexed over a single
 * USB Android Open Accessory (AOA) bulk pipe.
 *
 * Each outer USB packet carries an 8-byte header (`[channel: u32][length: u32]`)
 * followed by [length] bytes belonging to that CarLife logical channel.
 */
object AoaFraming {
    const val HEAD = 8
    const val MAX_PACKET = 8 * 1024 * 1024

    /** Encodes an 8-byte AOA channel header for [channel] and payload [length]. */
    fun head(channel: Int, length: Int): ByteArray {
        val h = ByteArray(HEAD)
        Bytes.putU32(channel, h, 0)
        Bytes.putU32(length, h, 4)
        return h
    }

    /** Reads the CarLife logical channel ID from an 8-byte AOA [head]. */
    fun channel(head: ByteArray): Int = Bytes.u32(head, 0)

    /** Reads and validates the payload length from an 8-byte AOA [head] against [MAX_PACKET]. */
    fun length(head: ByteArray): Int {
        val n = Bytes.u32(head, 4)
        if (n < 0 || n > MAX_PACKET) throw IllegalStateException("bad usb packet: channel ${channel(head)}, $n bytes")
        return n
    }

    /** Returns true if [channel] falls within the known CarLife channel range. */
    fun known(channel: Int) = channel in CarLifeProtocol.CH_CMD..CarLifeProtocol.CH_CTRL

    /**
     * Reassembles inner CarLife messages per channel from outer USB AOA chunks,
     * since a single CarLife frame may span multiple USB packets.
     */
    class Demux(private val onMessage: LinkMessage) {
        private val streams = HashMap<Int, Growable>()

        /** Appends [length] bytes from [src] at [from] for [channel] and emits all complete CarLife frames. */
        fun packet(channel: Int, src: ByteArray, from: Int = 0, length: Int = src.size) {
            val s = streams.getOrPut(channel) { Growable() }
            s.append(src, from, length)
            val hl = CarLifeFraming.headLen(channel)
            var at = 0
            while (s.size - at >= hl) {
                val head = s.data.copyOfRange(at, at + hl)
                val len = CarLifeFraming.bodyLen(channel, head)
                if (len < 0 || len > CarLifeFraming.maxBody(channel)) throw IllegalStateException("bad ${CarLifeProtocol.channelName(channel)} message: $len bytes")
                if (s.size - at - hl < len) break
                val body = s.data.copyOfRange(at + hl, at + hl + len)
                at += hl + len
                onMessage(channel, head, body)
            }
            s.drop(at)
        }
    }

    /** Simple doubling byte buffer with prefix compaction for stream reassembly. */
    private class Growable {
        var data = ByteArray(32 * 1024)
        var size = 0

        fun append(src: ByteArray, from: Int, count: Int) {
            if (size + count > data.size) data = data.copyOf(maxOf(size + count, data.size * 2))
            System.arraycopy(src, from, data, size, count)
            size += count
        }

        fun drop(count: Int) {
            if (count <= 0) return
            System.arraycopy(data, count, data, 0, size - count)
            size -= count
        }
    }
}

/** Helpers for recognizing and describing Baidu CarLife [android.hardware.usb.UsbAccessory] devices. */
object UsbCar {
    /** Returns true if [a] identifies itself as a Baidu CarLife accessory. */
    fun isCarLife(a: android.hardware.usb.UsbAccessory): Boolean = isCarLife(a.manufacturer, a.model)

    /** Case-insensitive match for manufacturer `"Baidu"` and model starting with `"CarLife"`. */
    fun isCarLife(manufacturer: String?, model: String?): Boolean =
        manufacturer.equals("Baidu", true) && model?.startsWith("CarLife", true) == true

    /** Formats a single-line human-readable description of [a] for logs and UI. */
    fun describe(a: android.hardware.usb.UsbAccessory): String =
        listOfNotNull(a.manufacturer, a.model, a.version, a.description).filter { it.isNotBlank() }.joinToString(" ")
}

/**
 * [CarLifeLink] transport over a USB AOA [Pipe], running a dedicated high-priority reader
 * thread (`ft-usb-read`) and a [CarLifeWriter] (`ft-usb-send`) for outbound packets.
 */
class AccessoryLink(
    override val name: String,
    private val what: String,
    private val open: () -> Pipe?
) : CarLifeLink {
    /** Opened USB accessory stream pair and its close callback. */
    class Pipe(val input: InputStream, val output: OutputStream, val close: () -> Unit)

    private val tag = "USB"
    private val running = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private class Connection(val pipe: Pipe, val writer: CarLifeWriter<Pair<Int, ByteArray>>)
    private val connectionLock = Any()
    @Volatile private var connection: Connection? = null
    private var reader: Thread? = null
    private var unknownNoted = false

    override val isOpen: Boolean get() = running.get() && connection != null
    override val connected: Boolean get() = isOpen

    /** Opens the USB [Pipe], starts reading AOA packets, and invokes lifecycle callbacks. */
    override fun start(scope: CoroutineScope, onMessage: LinkMessage, onEvent: (String) -> Unit, onConnected: () -> Unit, onClosed: (String) -> Unit) {
        running.set(true)
        closing.set(false)
        reader = Thread({
            val p = runCatching { open() }
                .onFailure { DiagLog.e(tag, "Failed to open USB accessory link; connection will not start | link=$name target=$what", it) }
                .getOrNull()
            if (p == null) {
                if (running.get()) onClosed("$what could not be opened")
                return@Thread
            }
            val c = synchronized(connectionLock) {
                // Handle stop() racing with open() before registering the active connection.
                if (!running.get()) {
                    runCatching { p.close() }
                    return@Thread
                }
                Connection(p, CarLifeWriter("ft-usb-send") { (channel, inner) -> write(p, channel, inner) })
                    .also { connection = it }
            }
            onEvent("$name connected to $what")
            onConnected()
            val why = read(p, onMessage)
            // Ensure onClosed fires at most once when the read loop exits naturally vs stop().
            val mine = closing.compareAndSet(false, true)
            synchronized(connectionLock) { if (connection === c) connection = null }
            runCatching { p.close() }
            c.writer.close()
            if (mine && running.get()) {
                onEvent("$name disconnected: $why")
                onClosed(why)
            }
        }, "ft-usb-read").apply {
            isDaemon = true
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    /** Blocking loop that reads outer AOA packets from [p] and demultiplexes known channels. */
    private fun read(p: Pipe, onMessage: LinkMessage): String {
        val demux = AoaFraming.Demux(onMessage)
        val head = ByteArray(AoaFraming.HEAD)
        var body = ByteArray(16 * 1024)
        return try {
            while (running.get()) {
                exactly(p.input, head, AoaFraming.HEAD)
                val channel = AoaFraming.channel(head)
                val length = AoaFraming.length(head)
                if (length > body.size) body = ByteArray(length)
                exactly(p.input, body, length)
                if (AoaFraming.known(channel)) {
                    demux.packet(channel, body, 0, length)
                } else if (!unknownNoted) {
                    unknownNoted = true
                    DiagLog.i(tag, "Car sent data on an unused USB channel; skipping unknown channels | link=$name channel=$channel bytes=$length")
                }
            }
            "stopped"
        } catch (t: Throwable) {
            if (running.get()) {
                val detail = t.message?.takeIf { it.isNotBlank() }?.let { " detail=$it" } ?: ""
                DiagLog.d(tag, "USB accessory read loop ended; closing link | link=$name error=${t.javaClass.simpleName}$detail")
            }
            t.message?.let { "cable link ended ($it)" } ?: "cable link ended"
        }
    }

    /** Reads exactly [count] bytes into [dst] or throws [java.io.EOFException] on premature EOF. */
    private fun exactly(input: InputStream, dst: ByteArray, count: Int) {
        var off = 0
        while (off < count) {
            val n = input.read(dst, off, count - off)
            if (n < 0) throw java.io.EOFException("the car closed the cable link")
            off += n
        }
    }

    /** Queues or writes a CarLife frame onto the active USB writer (async when called on CarLife's main thread). */
    override fun send(channel: Int, inner: ByteArray): Boolean {
        val c = connection ?: return false
        return c.writer.send(channel to inner, asynchronous = onCarLifeMainThread())
    }

    /** Writes an AOA-framed packet to [p] and flushes immediately. */
    private fun write(p: Pipe, channel: Int, inner: ByteArray): Boolean {
        return try {
            p.output.write(AoaFraming.head(channel, inner.size))
            p.output.write(inner)
            p.output.flush()
            true
        } catch (t: Throwable) {
            val chName = CarLifeProtocol.channelName(channel)
            if (running.get() && !closing.get()) {
                DiagLog.e(tag, "USB accessory write failed on $chName channel; packet not sent | link=$name channel=$channel name=$chName bytes=${inner.size}", t)
            }
            false
        }
    }

    /** Tears down the active USB pipe, writer, and reader thread. */
    override fun stop() {
        running.set(false)
        closing.set(true)
        val c = synchronized(connectionLock) { connection.also { connection = null } }
        c?.let {
            runCatching { it.pipe.close() }
            it.writer.close()
        }
        reader?.interrupt()
        reader = null
    }

}
