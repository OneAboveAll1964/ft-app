package app.ft.carlife

import app.ft.core.Bytes

/**
 * Binary packet framing and header parsing for Baidu CarLife channels.
 *
 * Command/control channels (`CH_CMD`, `CH_CTRL`) use an 8-byte header:
 * `[u16 length][u16 reserved=0][u32 serviceId]`.
 * Media/stream channels (`CH_VIDEO`, `CH_MEDIA`, `CH_TTS`, `CH_VR`) use a 12-byte header:
 * `[u32 length][u32 timestamp][u32 serviceId]`.
 */
object CarLifeFraming {
    /** Decoded packet from a command or control channel. */
    data class Cmd(val serviceId: Int, val payload: ByteArray)
    /** Decoded packet from a video or audio stream channel. */
    data class Stream(val serviceId: Int, val timestamp: Int, val payload: ByteArray)

    /** Returns the fixed header size in bytes for [channel]. */
    fun headLen(channel: Int): Int =
        if (channel == CarLifeProtocol.CH_CMD || channel == CarLifeProtocol.CH_CTRL) CarLifeProtocol.HEAD_CMD else CarLifeProtocol.HEAD_STREAM

    /** Extracts the payload body length from [head] according to [channel]'s header format. */
    fun bodyLen(channel: Int, head: ByteArray): Int =
        if (headLen(channel) == CarLifeProtocol.HEAD_CMD) Bytes.u16(head, 0) else Bytes.u32(head, 0)

    /** Returns the maximum permitted body size in bytes for [channel] to guard against corrupt headers. */
    fun maxBody(channel: Int): Int =
        if (headLen(channel) == CarLifeProtocol.HEAD_CMD) CarLifeProtocol.MAX_CMD_BODY else CarLifeProtocol.MAX_STREAM_BODY

    /** Encodes a command/control frame with an 8-byte header and [payload] (max 65,535 bytes). */
    fun cmd(serviceId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        require(payload.size <= 0xffff)
        val out = ByteArray(CarLifeProtocol.HEAD_CMD + payload.size)
        Bytes.putU16(payload.size, out, 0)
        // Bytes 2..3 remain 0 (reserved/version field in CarLife CMD header).
        Bytes.putU32(serviceId, out, 4)
        System.arraycopy(payload, 0, out, CarLifeProtocol.HEAD_CMD, payload.size)
        return out
    }

    /** Encodes a stream frame with a 12-byte header carrying [timestamp] and [serviceId]. */
    fun stream(serviceId: Int, payload: ByteArray, timestamp: Int = System.currentTimeMillis().toInt()): ByteArray {
        val out = ByteArray(CarLifeProtocol.HEAD_STREAM + payload.size)
        putStreamHeader(out, serviceId, timestamp)
        System.arraycopy(payload, 0, out, CarLifeProtocol.HEAD_STREAM, payload.size)
        return out
    }

    internal fun putStreamHeader(out: ByteArray, serviceId: Int, timestamp: Int) {
        Bytes.putU32(out.size - CarLifeProtocol.HEAD_STREAM, out, 0)
        Bytes.putU32(timestamp, out, 4)
        Bytes.putU32(serviceId, out, 8)
    }

    /** Parses an 8-byte command/control [head] and [body] into a [Cmd]. */
    fun parseCmd(head: ByteArray, body: ByteArray): Cmd = Cmd(Bytes.u32(head, 4), body)

    /** Parses a 12-byte stream [head] and [body] into a [Stream]. */
    fun parseStream(head: ByteArray, body: ByteArray): Stream = Stream(Bytes.u32(head, 8), Bytes.u32(head, 4), body)

    /** Extracts the 32-bit service ID directly from [head] for the given [channel]. */
    fun serviceId(channel: Int, head: ByteArray): Int =
        if (headLen(channel) == CarLifeProtocol.HEAD_CMD) Bytes.u32(head, 4) else Bytes.u32(head, 8)

}
