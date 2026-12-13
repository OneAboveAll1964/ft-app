package app.ft.iccoa

import app.ft.core.DiagLog
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Negotiated WFD video stream and RTP/TCP target parameters from the head unit. */
internal data class IccoaVideoConfig(
    val host: String, val width: Int = 2764, val height: Int = 1426,
    val fps: Int = 30, val rtpPort: Int = 19000
)

/** Phone is the WFD source; HU opens RTSP to :7236 and later listens for RTP/TCP. */
internal class IccoaRtsp(
    private val socket: Socket,
    private val onPlay: (IccoaVideoConfig) -> Unit,
    private val onPause: () -> Unit,
    private val onKeyframe: () -> Unit,
    private val onClosed: (String, IccoaCloseReason) -> Unit
) : AutoCloseable {
    private val pending = ConcurrentHashMap<Int, String>()
    private var sequence = 1
    private var asked = false
    private var setup = false
    private var config = IccoaVideoConfig(socket.inetAddress.hostAddress ?: error("No peer"))
    private val timer = ScheduledThreadPoolExecutor(2) { Thread(it, "ICCOA-RTSP-watch") }.apply {
        removeOnCancelPolicy = true
        executeExistingDelayedTasksAfterShutdownPolicy = false
    }
    private val stopped = AtomicBoolean(false)
    private val heartbeatLock = Any()
    private var keepaliveSent: Long? = null
    private var keepaliveDue = Long.MAX_VALUE
    // Diagnostics only, used by the reader thread: the last negotiation step reached.
    private var step = "connected"
    private var playing = false

    private fun failed(reason: String, cause: IccoaCloseReason) {
        if (closeTransport()) onClosed(reason, cause)
    }

    private fun timedOut(step: String) {
        failed(step, IccoaFailurePolicy.channel(SocketTimeoutException(step)))
    }

    private fun scheduleHeartbeat() = synchronized(heartbeatLock) {
        keepaliveDue = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        keepaliveSent = null
    }

    /** Runs the blocking WFD RTSP M1-M16 handshake, control loop, and heartbeat timers until closed. */
    fun run() {
        try {
            socket.soTimeout = 30000
            // M1: initiate WFD capability negotiation by announcing org.wfa.wfd1.0.
            request("OPTIONS * RTSP/1.0", "M1", extra = "Require: org.wfa.wfd1.0\r\n")
            step = "M1 sent"
            val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
            // Watchdog: fail if an in-flight M16 keepalive receives no response within 10 s.
            timer.scheduleAtFixedRate({
                runCatching {
                    val now = System.nanoTime()
                    val sent = synchronized(heartbeatLock) { keepaliveSent }
                    if (sent != null && now - sent >= TimeUnit.SECONDS.toNanos(10)) {
                        timedOut("RTSP heartbeat timed out")
                    }
                }.onFailure { failed("RTSP: ${it.javaClass.simpleName}", IccoaFailurePolicy.channel(it)) }
            }, 1, 1, TimeUnit.SECONDS)
            // Keepalive sender: emit M16 GET_PARAMETER every 20 s of inactivity once PLAY starts.
            timer.scheduleAtFixedRate({
                runCatching {
                    val due = synchronized(heartbeatLock) {
                        val now = System.nanoTime()
                        (keepaliveSent == null && now >= keepaliveDue).also { if (it) keepaliveSent = now }
                    }
                    if (due) {
                        request("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", "M16", extra = "Session: 1\r\n")
                    }
                }.onFailure { failed("RTSP: ${it.javaClass.simpleName}", IccoaFailurePolicy.channel(it)) }
            }, 1, 1, TimeUnit.SECONDS)
            while (!stopped.get()) {
                val message = read(input)
                val cseq = message.headers["cseq"]?.toIntOrNull() ?: error("Missing RTSP CSeq")
                if (message.first.startsWith("RTSP/")) {
                    val kind = pending.remove(cseq) ?: continue
                    if (kind != "M16") step = "$kind response"
                    val accepted = message.first.split(' ').getOrNull(1) == "200"
                    if (!accepted) DiagLog.w("ICCOA", "Car rejected RTSP $kind | status=${printable(message.first, 80)}")
                    require(accepted) { "RTSP rejected $kind" }
                    when (kind) {
                        // M3 -> M4 -> M5: parse HU display/RTP capabilities, push source params, trigger SETUP.
                        "M3" -> {
                            DiagLog.i("ICCOA", "Car WFD capabilities (M3) | ${describeCapabilities(message.body)}")
                            config = capabilities(config, message.body)
                            request("SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", "M4", parameters())
                            step = "M4 sent"
                        }
                        "M4" -> {
                            request("SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", "M5", "wfd_trigger_method: SETUP\r\n")
                            step = "M5 sent"
                        }
                        "M16" -> scheduleHeartbeat()
                    }
                    continue
                }
                val method = message.first.substringBefore(' ')
                if (!playing) {
                    step = "car ${printable(method, 24)}"
                    DiagLog.i("ICCOA", "Car RTSP request during negotiation | method=${printable(method, 24)} cseq=$cseq")
                }
                when (method) {
                    "OPTIONS" -> {
                        response(cseq, extra = "Public: org.wfa.wfd1.0, SETUP, TEARDOWN, PLAY, PAUSE, GET_PARAMETER, SET_PARAMETER\r\n")
                        if (!asked) {
                            asked = true
                            // Query HU sink capabilities once after its initial OPTIONS request.
                            request("GET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0", "M3",
                                listOf("wfd_video_formats", "wfd_audio_codecs", "wfd_client_rtp_ports", "wfd_content_protection",
                                    "wfd_display_edid", "wfd_uibc_capability", "wfd_coupled_sink", "wfd_standby_resume_capability",
                                    "wfd_connector_type", "wfd_car_display_mode", "iccoa_support_hevc").joinToString("\r\n", postfix = "\r\n"))
                            step = "M3 sent"
                        }
                    }
                    "SETUP" -> {
                        val transport = message.headers["transport"] ?: "RTP/AVP/TCP;unicast;client_port=${config.rtpPort}"
                        DiagLog.i("ICCOA", "Car RTSP SETUP transport | transport=${printable(transport, 160)}")
                        require(transport.contains("RTP/AVP/TCP", true)) { "Only RTP/TCP is supported" }
                        Regex("(?:client_port=|port=)(\\d+)").find(transport)?.groupValues?.get(1)?.toIntOrNull()?.let {
                            require(it in 1..65535); config = config.copy(rtpPort = it)
                        }
                        setup = true
                        response(cseq, extra = "Transport: $transport\r\nSession: 1;timeout=30\r\n")
                    }
                    "PLAY" -> {
                        check(setup) { "PLAY before SETUP" }
                        playing = true
                        response(cseq, extra = "Session: 1\r\n")
                        // Disable blocking socket read timeout once streaming; M16 keepalive monitors liveness.
                        socket.soTimeout = 0
                        synchronized(heartbeatLock) {
                            if (keepaliveSent == null) keepaliveDue = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                        }
                        onPlay(config)
                    }
                    "PAUSE" -> { response(cseq, extra = "Session: 1\r\n"); onPause() }
                    "TEARDOWN" -> { response(cseq, extra = "Session: 1\r\n"); return }
                    "GET_PARAMETER" -> response(cseq, message.body.takeIf { it.isNotBlank() }?.let { wanted ->
                        parameters().lineSequence().filter { line -> line.isNotBlank() && wanted.contains(line.substringBefore(':')) }.joinToString("\r\n", postfix = "\r\n")
                    })
                    "SET_PARAMETER" -> {
                        if (message.body.contains("ovm_control_capability", ignoreCase = true)) {
                            // OEM OVM control port is not yet independently verified; never fake it.
                            DiagLog.w("ICCOA", "Car requested OEM OVM control capability, skipping unverified local service | param=ovm_control_capability")
                        }
                        response(cseq)
                        if (message.body.contains("wfd_idr_request")) onKeyframe()
                    }
                    else -> response(cseq, status = "405 Method Not Allowed")
                }
            }
        } catch (e: Exception) {
            // The user-facing reason stays the class name; the step and FT's own check go to the log.
            if (!stopped.get()) DiagLog.w("ICCOA", "WFD RTSP session failed | step=$step error=${e.javaClass.simpleName} " +
                "detail=${printable(e.message.orEmpty(), 160)} at=${location(e)}")
            failed("RTSP: ${e.javaClass.simpleName}", IccoaFailurePolicy.channel(e))
        } finally {
            failed("RTSP disconnected", IccoaCloseReason.TRANSPORT_FAILURE)
        }
    }

    private fun parameters(): String = "$VIDEO\r\n$AUDIO\r\n" +
        "wfd_client_rtp_ports: RTP/AVP/TCP;unicast ${config.rtpPort} 0 mode=play\r\n" +
        "wfd_presentation_URL: rtsp://${socket.localAddress.hostAddress}/wfd1.0/streamid=0 none\r\n" +
        "wfd_uibc_capability: input_category_list=GENERIC;generic_cap_list=Keyboard, Mouse, SingleTouch;hidc_cap_list=none;port=4321;uibc_encrypted=true\r\n"

    @Synchronized private fun request(first: String, kind: String, body: String? = null, extra: String = "") {
        check(pending.size < 16) { "Too many pending RTSP requests" }
        val cseq = sequence++
        pending[cseq] = kind
        write(first, cseq, body, extra)
    }
    @Synchronized private fun response(cseq: Int, body: String? = null, extra: String = "", status: String = "200 OK") =
        write("RTSP/1.0 $status", cseq, body, extra)

    /** Sends an RTSP request or response guarded by a 10 s write-stall watchdog. */
    private fun write(first: String, cseq: Int, body: String?, extra: String) {
        val bytes = body?.toByteArray(Charsets.ISO_8859_1)
        val header = "$first\r\nCSeq: $cseq\r\n$extra" +
            (if (bytes != null) "Content-Type: text/parameters\r\nContent-Length: ${bytes.size}\r\n" else "") + "\r\n"
        val finished = AtomicBoolean(false)
        val deadline = timer.schedule({
            if (finished.compareAndSet(false, true)) timedOut("RTSP write timed out")
        }, 10, TimeUnit.SECONDS)
        try {
            socket.getOutputStream().apply {
                write(header.toByteArray(Charsets.ISO_8859_1))
                if (bytes != null) write(bytes)
                flush()
            }
        } finally {
            finished.set(true)
            deadline.cancel(false)
        }
    }

    override fun close() {
        closeTransport()
    }

    private fun closeTransport(): Boolean {
        if (!stopped.compareAndSet(false, true)) return false
        runCatching { socket.close() }
        timer.shutdown()
        return true
    }

    /** Parsed RTSP request or response message with lowercased header keys. */
    internal data class Message(val first: String, val headers: Map<String, String>, val body: String)
    companion object {
        private const val VIDEO = "wfd_video_formats: 28 00 01 01 ffffffff ffffffff ffffffff 00 0000 0000 00 none none"
        private const val AUDIO = "wfd_audio_codecs: AAC 00000001 00"
        // These fields have comma-list syntax. Singleton fields must remain unambiguous.
        private val LIST_HEADERS = setOf("public", "allow", "require", "proxy-require", "supported", "unsupported")
        // M3 parameters worth seeing in a report. EDID is reduced to its length.
        private val LOGGED_CAPABILITIES = listOf("wfd_car_display_mode", "wfd_client_rtp_ports", "wfd_video_formats",
            "wfd_audio_codecs", "wfd_uibc_capability", "wfd_content_protection", "wfd_connector_type",
            "wfd_coupled_sink", "wfd_standby_resume_capability", "iccoa_support_hevc")

        /** Printable ASCII only, cut to [max] characters, for log lines built from car text. */
        internal fun printable(text: String, max: Int): String =
            text.take(max).map { if (it in ' '..'~') it else '?' }.joinToString("")

        /** One-line summary of the car's M3 answer: display mode, RTP ports and codecs, no EDID bytes. */
        internal fun describeCapabilities(text: String): String {
            val values = text.lineSequence().map { it.trim() }.filter { ':' in it }
                .associate { it.substringBefore(':').trim().lowercase(Locale.ROOT) to it.substringAfter(':').trim() }
            val parts = LOGGED_CAPABILITIES.mapNotNull { name -> values[name]?.let { "$name=${printable(it, 160)}" } }.toMutableList()
            values["wfd_display_edid"]?.let { parts += "wfd_display_edid=${it.length}chars" }
            val other = values.keys.filter { it !in LOGGED_CAPABILITIES && it != "wfd_display_edid" }
            if (other.isNotEmpty()) parts += "other=${printable(other.joinToString(","), 160)}"
            parts += "bodyChars=${text.length}"
            return parts.joinToString(" ")
        }

        private fun location(e: Throwable): String =
            e.stackTrace.firstOrNull { it.className.startsWith("app.ft.iccoa.") }
                ?.let { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }.orEmpty()

        /** Extracts display resolution/fps and RTP/TCP port from an M3 GET_PARAMETER response body. */
        internal fun capabilities(base: IccoaVideoConfig, text: String): IccoaVideoConfig {
            var config = base
            Regex("display=(\\d+):(\\d+);dpi=(\\d+);fps=(\\d+)").find(text)?.groupValues?.let {
                val width = it[1].toInt(); val height = it[2].toInt(); val fps = it[4].toInt()
                require(width in 320..4096 && height in 240..2160 && fps in 1..120) { "Unsupported car display" }
                config = config.copy(width = width, height = height, fps = fps.coerceAtMost(60))
            }
            Regex("RTP/AVP/TCP;[^\\r\\n]*?\\s(\\d+)\\s+\\d+\\s+mode=play", RegexOption.IGNORE_CASE)
                .find(text)?.groupValues?.get(1)?.toInt()?.let { require(it in 1..65535); config = config.copy(rtpPort = it) }
            return config
        }

        /** Reads one bounded RTSP message (max 8 KiB line, 64 headers, 64 KiB body) from [input]. */
        internal fun read(input: DataInputStream): Message {
            fun line(): String {
                val bytes = ByteArrayOutputStream()
                while (true) {
                    val byte = input.readUnsignedByte()
                    if (byte == 10) break
                    require(bytes.size() < 8192) { "RTSP line too long" }
                    if (byte != 13) bytes.write(byte)
                }
                return bytes.toString("ISO-8859-1")
            }
            var first = line()
            // RFC 2616 4.1 robustness: ignore empty lines where a start line is expected
            // (for example a CRLF sent after a body that Content-Length does not count).
            var skipped = 0
            while (first.isEmpty() && skipped++ < 16) first = line()
            require(first.isNotBlank()) { "Empty RTSP message" }
            val headers = linkedMapOf<String, String>()
            repeat(65) { index ->
                val line = line()
                if (line.isEmpty()) {
                    val size = headers["content-length"]?.let {
                        requireNotNull(it.toIntOrNull()) { "Invalid RTSP Content-Length: ${printable(it, 40)}" }
                    } ?: 0
                    require(size in 0..65536) { "RTSP body too large" }
                    val body = ByteArray(size); input.readFully(body)
                    return Message(first, headers, body.toString(Charsets.ISO_8859_1))
                }
                require(index < 64) { "Too many RTSP headers" }
                require(':' in line) { "Invalid RTSP header line: ${printable(line, 80)}" }
                val name = line.substringBefore(':').trim().lowercase(Locale.ROOT)
                require(name.isNotEmpty()) { "Empty RTSP header name" }
                val value = line.substringAfter(':').trim()
                val previous = headers[name]
                headers[name] = when {
                    previous == null -> value
                    name in LIST_HEADERS -> "$previous, $value"
                    else -> {
                        require(previous == value) { "Conflicting RTSP header: $name" }
                        previous
                    }
                }
            }
            error("RTSP headers too long")
        }
    }
}
