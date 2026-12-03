package app.ft.supercast.adb

import app.ft.core.DiagLog
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal pure-Kotlin ADB TCP client targeting the device's local debug bridge (`127.0.0.1:5555`
 * by default) to push and launch the SuperCast helper over TCP/IP ADB.
 */
class AdbClient(private val keys: AdbKeys, private val host: String = "127.0.0.1", private val port: Int = 5555) {
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: OutputStream? = null
    // Monotonic local stream ID used when opening new ADB service channels.
    private var nextId = 1

    /** True while the underlying TCP socket is open and connected. */
    val connected: Boolean get() = socket?.isConnected == true && socket?.isClosed == false

    /**
     * Opens a TCP connection to the ADB daemon and completes the `CNXN`/`AUTH` handshake.
     * Returns [Result.READY] on success, [Result.NOT_ALLOWED] if the user rejects/ignores the
     * authorization dialog, [Result.UNREACHABLE] on socket error, or [Result.TIMED_OUT].
     */
    fun connect(timeoutMs: Int = 8000): Result {
        close()
        return runCatching {
            val made = Socket()
            made.tcpNoDelay = true
            made.connect(InetSocketAddress(host, port), timeoutMs)
            made.soTimeout = timeoutMs
            socket = made
            input = DataInputStream(made.getInputStream().buffered())
            output = made.getOutputStream()
            DiagLog.i(TAG, "Connected TCP socket to local ADB bridge | host=$host port=$port timeoutMs=$timeoutMs")
            send(AdbWire.connect())
            DiagLog.i(TAG, "Sent ADB CNXN handshake to local debug bridge | host=$host port=$port")
            handshake(timeoutMs)
        }.getOrElse {
            close()
            DiagLog.w(TAG, "Failed to reach local ADB bridge | host=$host port=$port error=${it.javaClass.simpleName} detail=${it.message ?: "none"}")
            Result.UNREACHABLE
        }
    }

    private fun handshake(timeoutMs: Int): Result {
        var sentSignature = false
        // Allow up to 3x timeoutMs to accommodate interactive user confirmation on AUTH_PUBLIC_KEY.
        val deadline = System.currentTimeMillis() + timeoutMs.toLong() * 3
        while (System.currentTimeMillis() < deadline) {
            val message = read() ?: return Result.UNREACHABLE
            val cmd = String(ByteArray(4) { i -> ((message.command shr (i * 8)) and 0xFF).toByte() })
            val desc = when (message.command) {
                AdbWire.CNXN -> "connected"
                AdbWire.AUTH -> if (message.arg0 == AdbWire.AUTH_TOKEN) "auth challenge" else "auth arg0=${message.arg0}"
                else -> cmd
            }
            DiagLog.i(TAG, "Received ADB handshake packet ($desc) | command=$cmd arg0=${message.arg0} payloadBytes=${message.payload.size}")
            when (message.command) {
                AdbWire.CNXN -> {
                    DiagLog.i(TAG, "Local ADB bridge accepted FT connection | host=$host port=$port")
                    return Result.READY
                }
                AdbWire.AUTH -> when {
                    message.arg0 != AdbWire.AUTH_TOKEN -> Unit
                    // First challenge: prove possession of an already-trusted RSA private key.
                    !sentSignature -> {
                        sentSignature = true
                        send(AdbMessage(AdbWire.AUTH, AdbWire.AUTH_SIGNATURE, 0, keys.sign(message.payload)))
                    }
                    // Signature wasn't recognized: send public key to trigger the on-device prompt.
                    else -> {
                        send(AdbMessage(AdbWire.AUTH, AdbWire.AUTH_PUBLIC_KEY, 0, keys.line(NAME)))
                        DiagLog.i(TAG, "Sent public key to ADB bridge; waiting for user to tap Allow on USB debugging prompt | host=$host port=$port")
                        return waitForAccept(deadline)
                    }
                }
                else -> Unit
            }
        }
        return Result.TIMED_OUT
    }

    private fun waitForAccept(deadline: Long): Result {
        while (System.currentTimeMillis() < deadline) {
            // Socket read timeouts may fire while waiting for the user to tap Allow; keep polling.
            val message = runCatching { read() }.getOrNull() ?: continue
            if (message.command == AdbWire.CNXN) {
                DiagLog.i(TAG, "User authorized FT on local ADB bridge | host=$host port=$port")
                return Result.READY
            }
        }
        return Result.NOT_ALLOWED
    }

    /** Executes [command] over `shell,v2,raw:` and returns combined trimmed stdout/stderr, or null if open fails. */
    fun shell(command: String, waitMs: Int = 8000): String? {
        val id = open("shell,v2,raw:$command") ?: return null
        val raw = java.io.ByteArrayOutputStream()
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            val message = runCatching { read() }.getOrNull() ?: break
            when (message.command) {
                AdbWire.WRTE -> {
                    raw.write(message.payload)
                    send(AdbWire.okay(id.first, id.second))
                }
                AdbWire.CLSE -> break
                else -> Unit
            }
        }
        return AdbWire.shellOutput(raw.toByteArray()).trim()
    }

    /** Uploads [local] to [remote] via ADB's `sync:` protocol with POSIX file [mode] (default 0755). */
    fun push(local: File, remote: String, mode: Int = 493): Boolean {
        val id = open("sync:") ?: return false
        return runCatching {
            val header = "$remote,$mode"
            writeSync("SEND", header.length, id)
            sendData(header.toByteArray(), id)
            local.inputStream().buffered().use { stream ->
                val chunk = ByteArray(CHUNK)
                while (true) {
                    val read = stream.read(chunk)
                    if (read <= 0) break
                    writeSync("DATA", read, id)
                    sendData(chunk.copyOf(read), id)
                }
            }
            // DONE carries the file's modification timestamp in whole seconds.
            writeSync("DONE", (System.currentTimeMillis() / 1000).toInt(), id)
            drain(id)
            DiagLog.i(TAG, "Uploaded file to device via ADB sync | remote=$remote bytes=${local.length()}")
            true
        }.onFailure { DiagLog.w(TAG, "Failed to upload file via ADB sync | remote=$remote error=${it.javaClass.simpleName} detail=${it.message ?: "none"}") }.getOrDefault(false)
    }

    // Writes an 8-byte ADB sync sub-packet header ([4-byte ASCII tag][4-byte LE int]).
    private fun writeSync(tag: String, value: Int, id: Pair<Int, Int>) {
        val buffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(tag.toByteArray())
        buffer.putInt(value)
        sendData(buffer.array(), id)
    }

    private fun sendData(data: ByteArray, id: Pair<Int, Int>) {
        send(AdbWire.write(id.first, id.second, data))
        waitFor(AdbWire.OKAY)
    }

    private fun drain(id: Pair<Int, Int>) {
        runCatching {
            val message = read()
            if (message != null && message.command == AdbWire.WRTE) send(AdbWire.okay(id.first, id.second))
        }
    }

    // Opens an ADB service stream and returns (localId, remoteId) once acknowledged by OKAY.
    private fun open(service: String): Pair<Int, Int>? {
        val local = nextId++
        send(AdbWire.open(local, service))
        val answer = waitFor(AdbWire.OKAY) ?: return null
        return local to answer.arg0
    }

    private fun waitFor(command: Int, tries: Int = 8): AdbMessage? {
        repeat(tries) {
            val message = runCatching { read() }.getOrNull() ?: return null
            if (message.command == command) return message
            if (message.command == AdbWire.CLSE) return null
        }
        return null
    }

    private fun send(message: AdbMessage) {
        val stream = output ?: throw IOException("not connected")
        stream.write(AdbWire.frame(message))
        stream.flush()
    }

    private fun read(): AdbMessage? {
        val stream = input ?: return null
        val header = ByteArray(AdbWire.HEADER)
        stream.readFully(header)
        val fields = AdbWire.readHeader(header)
        if (!AdbWire.headerValid(fields)) throw IOException("bad adb header")
        val payload = ByteArray(fields[3])
        if (payload.isNotEmpty()) stream.readFully(payload)
        return AdbMessage(fields[0], fields[1], fields[2], payload)
    }

    /** Closes the underlying ADB TCP socket and resets stream references. */
    fun close() {
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }

    /** Outcome of an [AdbClient.connect] attempt. */
    enum class Result { READY, NOT_ALLOWED, UNREACHABLE, TIMED_OUT }

    companion object {
        private const val TAG = "SuperCast"
        private const val NAME = "FT"
        // Sync DATA chunk size kept well under ADB's max payload and sync buffer limits.
        private const val CHUNK = 15360
    }
}
