package app.ft.aa

import app.ft.core.Bytes
import java.io.InputStream
import java.net.ProtocolException

/**
 * Wire-level framing and message reassembly for the Android Auto transport.
 *
 * Each frame carries a 1-byte channel ID, 1-byte flags (fragment type + control/encrypted bits),
 * a 2-byte payload length, and—on `FRAME_FIRST` fragments—an extra 4-byte total message size.
 */
object AaFraming {
    private const val MAX_MESSAGE_SIZE = 8 * 1024 * 1024
    private const val MAX_PENDING_BYTES = 16 * 1024 * 1024

    /** A single raw wire frame read from the socket before fragment reassembly. */
    class Frame(val channel: Int, val flags: Int, val payload: ByteArray, val totalSize: Int? = null) {
        /** Lower 2 bits encode `FRAME_MIDDLE`, `FRAME_FIRST`, `FRAME_LAST`, or `FRAME_BULK`. */
        val frameType get() = flags and 3
        val encrypted get() = flags and AaProtocol.FLAG_ENCRYPTED != 0
        val control get() = flags and AaProtocol.FLAG_CONTROL != 0
    }

    /** A reassembled, decrypted AA message whose first 2 payload bytes hold the big-endian message ID. */
    class Message(val channel: Int, val control: Boolean, val encrypted: Boolean, val payload: ByteArray) {
        val id: Int get() = if (payload.size >= 2) Bytes.u16(payload, 0) else -1
        val body: ByteArray get() = if (payload.size >= 2) payload.copyOfRange(2, payload.size) else ByteArray(0)
    }

    /**
     * Splits [payload] into one `FRAME_BULK` frame or a sequence of `FRAME_FIRST`/`MIDDLE`/`LAST`
     * fragments capped at [AaProtocol.MAX_FRAME_PAYLOAD], applying [transform] (e.g. TLS encryption)
     * to each fragment's plaintext bytes.
     */
    fun encode(channel: Int, payload: ByteArray, encrypted: Boolean, control: Boolean, transform: (ByteArray) -> ByteArray): List<ByteArray> {
        val base = (if (encrypted) AaProtocol.FLAG_ENCRYPTED else 0) or (if (control) AaProtocol.FLAG_CONTROL else 0)
        val out = ArrayList<ByteArray>()
        if (payload.size <= AaProtocol.MAX_FRAME_PAYLOAD) {
            out += frame(channel, base or AaProtocol.FRAME_BULK, transform(payload), -1)
            return out
        }
        var offset = 0
        var remaining = payload.size
        while (remaining > 0) {
            val n = minOf(remaining, AaProtocol.MAX_FRAME_PAYLOAD)
            val chunk = payload.copyOfRange(offset, offset + n)
            val type = when {
                offset == 0 -> AaProtocol.FRAME_FIRST
                remaining - n > 0 -> AaProtocol.FRAME_MIDDLE
                else -> AaProtocol.FRAME_LAST
            }
            // Only the first fragment carries the unfragmented total payload length.
            out += frame(channel, base or type, transform(chunk), if (type == AaProtocol.FRAME_FIRST) payload.size else -1)
            offset += n
            remaining -= n
        }
        return out
    }

    private fun frame(channel: Int, flags: Int, data: ByteArray, total: Int): ByteArray {
        val ext = total >= 0
        // Standard 4-byte header, or 8-byte header when total unfragmented size is included.
        val head = if (ext) 8 else 4
        val f = ByteArray(head + data.size)
        f[0] = channel.toByte()
        f[1] = flags.toByte()
        Bytes.putU16(data.size, f, 2)
        if (ext) Bytes.putU32(total, f, 4)
        System.arraycopy(data, 0, f, head, data.size)
        return f
    }

    /** Reads exactly one wire frame from [input], blocking until all header and payload bytes arrive. */
    fun readFrame(input: InputStream): Frame {
        val h = ByteArray(2)
        Bytes.readFully(input, h)
        val channel = h[0].toInt() and 0xff
        val flags = h[1].toInt() and 0xff
        val sz = ByteArray(2)
        Bytes.readFully(input, sz)
        val size = Bytes.u16(sz, 0)
        val totalSize = if (flags and 3 == AaProtocol.FRAME_FIRST) {
            val t = ByteArray(4)
            Bytes.readFully(input, t)
            Bytes.u32(t, 0)
        } else null
        val payload = ByteArray(size)
        Bytes.readFully(input, payload)
        return Frame(channel, flags, payload, totalSize)
    }

    /**
     * Stateful per-channel fragment reassembler with bounded total memory reservation.
     *
     * Not thread-safe; callers must serialize [feed] and [clear].
     */
    class Assembler(private val decrypt: (ByteArray) -> ByteArray) {
        private class Pending(val bytes: ByteArray, val encrypted: Boolean, val control: Boolean) {
            var written = 0
        }

        private val buffers = HashMap<Int, Pending>()
        private var reserved = 0

        /** Discards any in-flight fragmented messages and resets the memory reservation counter. */
        fun clear() {
            buffers.clear()
            reserved = 0
        }

        /**
         * Feeds one incoming [Frame], returning a complete [Message] once `FRAME_BULK` or
         * `FRAME_LAST` finishes reassembly, or `null` while more fragments are still expected.
         *
         * Throws [ProtocolException] on malformed fragment ordering, flag mismatches, or
         * messages exceeding [MAX_MESSAGE_SIZE] / [MAX_PENDING_BYTES].
         */
        fun feed(f: Frame): Message? {
            val type = f.frameType
            val current = buffers[f.channel]
            if (type == AaProtocol.FRAME_BULK) {
                if (current != null) throw ProtocolException("bulk frame during fragmented AA message")
                return Message(f.channel, f.control, f.encrypted, decode(f))
            }
            val pending = if (type == AaProtocol.FRAME_FIRST) {
                if (current != null) throw ProtocolException("duplicate first AA fragment")
                val size = f.totalSize ?: throw ProtocolException("missing AA message length")
                // A valid AA message needs at least the 2-byte message ID and must fit within budget.
                if (size !in 2..MAX_MESSAGE_SIZE || size > MAX_PENDING_BYTES - reserved) {
                    throw ProtocolException("AA message exceeds reassembly budget")
                }
                Pending(ByteArray(size), f.encrypted, f.control).also {
                    buffers[f.channel] = it
                    reserved += size
                }
            } else {
                current ?: throw ProtocolException("AA fragment without a first frame")
            }
            if (f.encrypted != pending.encrypted || f.control != pending.control) {
                throw ProtocolException("AA fragment changes message flags")
            }
            val chunk = decode(f)
            if (chunk.size > pending.bytes.size - pending.written ||
                (chunk.isEmpty() && type == AaProtocol.FRAME_MIDDLE)) {
                throw ProtocolException("invalid AA fragment length")
            }
            chunk.copyInto(pending.bytes, pending.written)
            pending.written += chunk.size
            if (type == AaProtocol.FRAME_LAST) {
                if (pending.written != pending.bytes.size) throw ProtocolException("incomplete AA message")
                buffers.remove(f.channel)
                reserved -= pending.bytes.size
                return Message(f.channel, pending.control, pending.encrypted, pending.bytes)
            }
            return null
        }

        private fun decode(frame: Frame): ByteArray =
            if (frame.encrypted) decrypt(frame.payload) else frame.payload
    }
}
