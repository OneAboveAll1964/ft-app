package app.ft.core

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.LinkedBlockingQueue

/** Single diagnostic log record kept in memory and persisted to rotating log files. */
data class DiagEntry(val time: Long, val tag: String, val text: String, val level: Int, val id: Long)

/**
 * In-app diagnostic logger mirroring entries to Android's logcat, a bounded in-memory [StateFlow]
 * for the UI, and an asynchronous rotating file writer when [attach] has been called.
 */
object DiagLog {
    private val nextEntryId = AtomicLong()
    private const val MAX = 800
    private const val FILE_LIMIT = 4L * 1024 * 1024
    private const val FILES_KEPT = 4
    private val _entries = MutableStateFlow<List<DiagEntry>>(emptyList())
    /** Recent log entries (capped at [MAX]) observed by the diagnostics UI. */
    val entries: StateFlow<List<DiagEntry>> = _entries
    // Bounded queue so a slow disk never blocks caller threads; excess entries are dropped via offer().
    private val pending = LinkedBlockingQueue<DiagEntry>(5000)
    @Volatile private var dir: File? = null
    private var writer: Thread? = null

    /**
     * Attaches persistent file logging to [folder] and starts the background writer thread.
     * Safe to call multiple times; subsequent calls after a folder is attached are no-ops.
     */
    fun attach(folder: File?) {
        if (folder == null || dir != null) return
        runCatching { folder.mkdirs() }
        dir = folder
        writer = Thread {
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
            val levels = mapOf(Log.DEBUG to "D", Log.INFO to "I", Log.WARN to "W", Log.ERROR to "E")
            while (true) {
                val first = runCatching { pending.take() }.getOrNull() ?: break
                val batch = ArrayList<DiagEntry>(64).apply { add(first) }
                pending.drainTo(batch, 500)
                val file = current() ?: continue
                runCatching {
                    file.appendText(batch.joinToString("") { e ->
                        "${stamp.format(Date(e.time))} ${levels[e.level] ?: "I"} ${e.tag}: ${e.text}\n"
                    })
                }
            }
        }.apply { isDaemon = true; name = "ft-log-file"; priority = Thread.MIN_PRIORITY; start() }
    }

    /** Returns the active `ft.log` file, rotating `ft.log` -> `ft.1.log` .. `ft.N.log` when full. */
    private fun current(): File? {
        val d = dir ?: return null
        val now = File(d, "ft.log")
        if (now.exists() && now.length() > FILE_LIMIT) {
            for (i in FILES_KEPT - 1 downTo 1) {
                val from = File(d, "ft.$i.log")
                if (from.exists()) from.renameTo(File(d, "ft.${i + 1}.log"))
            }
            now.renameTo(File(d, "ft.1.log"))
            File(d, "ft.${FILES_KEPT + 1}.log").delete()
        }
        return now
    }

    /** Logs an informational message. */
    fun i(tag: String, text: String) = add(tag, text, Log.INFO)
    /** Logs a warning message. */
    fun w(tag: String, text: String) = add(tag, text, Log.WARN)
    /** Logs a debug message. */
    fun d(tag: String, text: String) = add(tag, text, Log.DEBUG)
    /** Logs an error message, appending up to 6 chained stack traces if [t] is non-null. */
    fun e(tag: String, text: String, t: Throwable? = null) =
        add(tag, if (t != null) "$text: ${t.javaClass.simpleName} ${t.message ?: ""}\n${trace(t)}" else text, Log.ERROR)

    // Unstructured protobuf/ICCOA payloads may encode exact coordinates or destinations.
    // Hide them too unless the owner explicitly opts into location-bearing diagnostics.
    private fun rawPayloadEnabled(): Boolean =
        runCatching { app.ft.FTApp.instance.prefs.vehicleCoordinateLogging }.getOrDefault(false)

    /** Logs an inbound protocol payload (hex-dumped only when coordinate logging is enabled). */
    fun rx(tag: String, what: String, data: ByteArray) = add(tag,
        if (rawPayloadEnabled()) "RX $what  ${Bytes.hex(data, PAYLOAD_LIMIT)}"
        else "RX $what bytes=${data.size} payload=OMITTED", Log.DEBUG)
    /** Logs an outbound protocol payload (hex-dumped only when coordinate logging is enabled). */
    fun tx(tag: String, what: String, data: ByteArray) = add(tag,
        if (rawPayloadEnabled()) "TX $what  ${Bytes.hex(data, PAYLOAD_LIMIT)}"
        else "TX $what bytes=${data.size} payload=OMITTED", Log.DEBUG)

    /** Formats [t] and up to 6 causal exceptions, keeping at most [maxFrames] frames per cause. */
    fun trace(t: Throwable, maxFrames: Int = 40): String {
        val sb = StringBuilder()
        var cause: Throwable? = t
        var depth = 0
        while (cause != null && depth < 6) {
            if (depth > 0) sb.append("Caused by: ${cause.javaClass.name}: ${cause.message ?: ""}\n")
            cause.stackTrace.take(maxFrames).forEach { sb.append("    at ").append(it).append('\n') }
            if (cause.stackTrace.size > maxFrames) sb.append("    … ${cause.stackTrace.size - maxFrames} more\n")
            cause = cause.cause.takeIf { it !== cause }
            depth++
        }
        return sb.toString().trimEnd()
    }

    /**
     * Synchronously drains queued log entries and appends an uncaught-exception record to `ft.log`
     * before the crashing process terminates.
     */
    fun crash(thread: Thread, t: Throwable) {
        val text = "FT crashed on thread '${thread.name}': ${t.javaClass.name}: ${t.message ?: ""}\n${trace(t, 80)}"
        Log.println(Log.ERROR, "FT/Crash", text)
        val d = dir ?: return
        runCatching {
            val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
            val queued = ArrayList<DiagEntry>().also { pending.drainTo(it) }
            File(d, "ft.log").appendText(
                queued.joinToString("") { e -> "${stamp.format(Date(e.time))} ${levelName(e.level)} ${e.tag}: ${e.text}\n" } +
                    "${stamp.format(Date())} E Crash: $text\n"
            )
        }
    }

    /** Returns existing log files ordered from oldest rotated archive to the active `ft.log`. */
    fun files(): List<File> {
        val d = dir ?: return emptyList()
        return (FILES_KEPT + 1 downTo 1).map { File(d, "ft.$it.log") }.filter { it.exists() } + listOfNotNull(File(d, "ft.log").takeIf { it.exists() })
    }

    /** Waits briefly for the background writer thread to drain [pending] before reading log files. */
    fun flush(timeoutMs: Long = 1500) {
        val end = System.currentTimeMillis() + timeoutMs
        while (pending.isNotEmpty() && System.currentTimeMillis() < end) Thread.sleep(25)
        // Give the writer thread a moment to finish writing the batch it just drained.
        Thread.sleep(60)
    }

    private fun levelName(level: Int) = when (level) {
        Log.DEBUG -> "D"; Log.WARN -> "W"; Log.ERROR -> "E"; else -> "I"
    }

    private const val PAYLOAD_LIMIT = 1024

    private fun add(tag: String, text: String, level: Int) {
        Log.println(level, "FT/$tag", text)
        val entry = DiagEntry(System.currentTimeMillis(), tag, text, level, nextEntryId.incrementAndGet())
        _entries.update { (it + entry).takeLast(MAX) }
        if (dir != null) pending.offer(entry)
    }

    /** Clears the in-memory log list shown in the UI without deleting persisted log files. */
    fun clear() = _entries.update { emptyList() }
}
