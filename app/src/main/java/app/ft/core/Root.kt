package app.ft.core

import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Optional root (`su`) shell runner for non-Play builds.
 *
 * Probes for a working `su` binary, caches its path and grant [State], and provides
 * bounded helpers for system permissions, radios, Wi-Fi SoftAp, and Android Auto server control.
 */
object Root {
    enum class State { UNKNOWN, NONE, DENIED, GRANTED }

    /** Result of a shell command execution. */
    data class Out(val code: Int, val stdout: String, val stderr: String) {
        val ok: Boolean get() = code == 0
    }

    /** Parsed SoftAp hotspot configuration read from Android's Wi-Fi config store. */
    data class SoftAp(val ssid: String, val passphrase: String, val open: Boolean, val band: Int)

    private val candidates = listOf("su", "/system/bin/su", "/debug_ramdisk/su", "/sbin/su", "/system/xbin/su")
    private const val SOFTAP_STORE = "/data/misc/apexdata/com.android.wifi/WifiConfigStoreSoftAp.xml"

    @Volatile private var binary: String? = null
    private val _state = MutableStateFlow(State.UNKNOWN)
    val stateFlow: StateFlow<State> = _state.asStateFlow()
    val state: State get() = _state.value
    @Volatile private var checkedAt = 0L

    val granted: Boolean get() = _state.value == State.GRANTED

    /** Probes `su` availability and `uid=0` access, updating [stateFlow]. Always [State.NONE] on Play builds. */
    fun refresh(): State {
        if (app.ft.BuildConfig.PLAY) {
            _state.value = State.NONE
            return State.NONE
        }
        val out = probe()
        val next = when {
            out == null -> State.NONE
            out.ok && out.stdout.contains("uid=0") -> State.GRANTED
            else -> State.DENIED
        }
        checkedAt = android.os.SystemClock.elapsedRealtime()
        if (next != _state.value) {
            val desc = when (next) {
                State.GRANTED -> "granted"
                State.DENIED -> "denied"
                State.NONE -> "unavailable (no su binary or Play build)"
                State.UNKNOWN -> "unknown"
            }
            DiagLog.i("Root", "Root access status changed to $desc | state=$next")
        }
        _state.value = next
        return next
    }

    /** Returns whether root is granted, re-probing if unknown or older than [maxAgeMs]. */
    fun ensure(maxAgeMs: Long = 10_000): Boolean {
        if (state == State.UNKNOWN || android.os.SystemClock.elapsedRealtime() - checkedAt > maxAgeMs) refresh()
        return granted
    }

    /**
     * Executes [commands] sequentially in a fresh `su` shell with a 15-second timeout.
     *
     * Returns `null` on Play builds, missing binary, interruption, or execution failure.
     */
    fun run(vararg commands: String): Out? {
        // The Play build never asks for root.
        if (app.ft.BuildConfig.PLAY) return null
        val su = binary ?: findBinary() ?: return null
        return try {
            collect(ProcessBuilder(su).start(), 15_000, commands.toList())
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            null
        } catch (t: Exception) {
            DiagLog.d("Root", "Root shell execution failed; clearing cached su path | error=${t.message ?: t.javaClass.simpleName}")
            // Clear cached path so the next probe can rediscover su if it moved or disappeared.
            if (binary == su) binary = null
            null
        }
    }

    private fun ok(cmd: String): Boolean = run(cmd)?.ok == true

    /** AA startup must never wait for a fresh root grant or an unbounded shell. */
    internal fun runAaCommand(command: String): Boolean {
        if (Thread.currentThread().isInterrupted) throw InterruptedException()
        if (!granted) return false
        val su = binary ?: return false
        return try {
            val process = ProcessBuilder(su, "-c", command)
                .redirectOutput(java.io.File("/dev/null"))
                .redirectError(java.io.File("/dev/null"))
                .start()
            AaRootProcess.await(process)
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            DiagLog.d("Root", "Android Auto root command failed | error=${e.javaClass.simpleName}")
            false
        }
    }

    fun appop(pkg: String, op: String, mode: String) = ok("appops set $pkg $op $mode")

    fun grant(pkg: String, permission: String) = ok("pm grant $pkg $permission")

    fun wifi(on: Boolean) = ok("svc wifi ${if (on) "enable" else "disable"}") ||
        ok("cmd wifi set-wifi-enabled ${if (on) "enabled" else "disabled"}")

    fun bluetooth(on: Boolean) = ok("svc bluetooth ${if (on) "enable" else "disable"}") ||
        ok("cmd bluetooth_manager ${if (on) "enable" else "disable"}")

    fun location(on: Boolean) = ok("settings put secure location_mode ${if (on) 3 else 0}")

    fun whitelistBattery(pkg: String) = ok("dumpsys deviceidle whitelist +$pkg")

    /** Appends [component] to `enabled_accessibility_services` (if absent) and enables accessibility. */
    fun enableAccessibility(pkg: String, component: String): Boolean {
        val current = run("settings get secure enabled_accessibility_services")?.stdout?.trim().orEmpty()
        if (current.contains(component)) return ok("settings put secure accessibility_enabled 1")
        val next = if (current.isBlank() || current == "null") component else "$current:$component"
        return ok("settings put secure enabled_accessibility_services $next") &&
            ok("settings put secure accessibility_enabled 1")
    }

    /** Reads and parses the device's saved SoftAp configuration via root. */
    fun readSoftAp(): SoftAp? {
        val xml = run("cat $SOFTAP_STORE")?.takeIf { it.ok }?.stdout ?: return null
        return parseSoftAp(xml)
    }

    /** Extracts SSID, passphrase, security mode, and band (5 GHz vs 2.4 GHz) from SoftAp XML. */
    internal fun parseSoftAp(xml: String): SoftAp? {
        val ssid = tag(xml, "SSID") ?: tag(xml, "WifiSsid") ?: return null
        val passphrase = tag(xml, "Passphrase") ?: tag(xml, "PreSharedKey").orEmpty()
        val security = intAttr(xml, "SecurityType") ?: if (passphrase.isBlank()) 0 else 1
        val band = intAttr(xml, "ApBand") ?: intAttr(xml, "Band") ?: 0
        // Android stores 5 GHz as ApBand/Band == 1; cmd wifi start-softap expects band 5 or 2.
        return SoftAp(ssid, passphrase, open = security == 0, band = if (band == 1) 5 else 2)
    }

    /** Starts the phone Wi-Fi hotspot with [ap] parameters using `cmd wifi start-softap`. */
    fun startHotspot(ap: SoftAp): Boolean {
        if (ap.ssid.isBlank()) return false
        val auth = if (ap.open) "open" else "wpa2"
        val pass = if (ap.open) "" else shellQuote(ap.passphrase)
        return ok("cmd wifi start-softap ${shellQuote(ap.ssid)} $auth $pass ${ap.band}".replace("  ", " ").trim())
    }

    fun stopHotspot() = ok("cmd wifi stop-softap")

    fun aaServerUp(): Boolean {
        return app.ft.aa.AaInstaller.serverRunning(app.ft.FTApp.instance.prefs.aaSelfPort)
    }

    fun startAaServer(context: android.content.Context? = null): Boolean {
        if (aaServerUp()) return true
        if (context == null) return false
        app.ft.aa.AaInstaller.settingsPackage(context)?.let { if (app.ft.aa.AaInstaller.stub(context, it)) return false }
        if (app.ft.aa.AaServer.start(context)) return true
        return app.ft.aa.AaSwitch.canTap() && app.ft.aa.AaSwitch.start(context) == app.ft.aa.AaSwitch.Result.ON
    }

    fun stopAaServer(context: android.content.Context? = null): Boolean {
        if (!aaServerUp()) return true
        return context != null && app.ft.aa.AaServer.stop(context)
    }
    private fun probe(): Out? {
        findBinary() ?: return null
        return run("id")
    }

    private fun findBinary(): String? {
        binary?.let { return it }
        for (c in candidates) {
            val found = try {
                collect(ProcessBuilder(c, "-c", "id").redirectErrorStream(true).start(), 3_000)
                    .stdout.contains("uid=")
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return null
            } catch (_: Exception) { false }
            if (found) { binary = c; return c }
        }
        return null
    }

    private fun tag(xml: String, name: String): String? {
        val m = Regex("<string name=\"$name\">(.*?)</string>", RegexOption.DOT_MATCHES_ALL).find(xml) ?: return null
        val raw = m.groupValues[1]
            .replace("&quot;", "\"").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&apos;", "'")
        return raw.trim().removeSurrounding("\"").takeIf { it.isNotBlank() }
    }

    private fun intAttr(xml: String, name: String): Int? =
        Regex("<int name=\"$name\" value=\"(-?\\d+)\"").find(xml)?.groupValues?.get(1)?.toIntOrNull()

    private fun shellQuote(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /**
     * Runs [process] to completion within [timeoutMs], feeding [commands] to stdin and draining
     * stdout/stderr concurrently on daemon threads to avoid pipe buffer deadlocks.
     */
    internal fun collect(process: Process, timeoutMs: Long, commands: List<String>? = null): Out {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        fun remaining() = (deadline - System.nanoTime()).coerceAtLeast(0)
        fun <T> worker(name: String, task: () -> T): FutureTask<T> =
            FutureTask(task).also { Thread(it, name).apply { isDaemon = true; start() } }

        val output = worker("su-stdout") { process.inputStream.bufferedReader().use { it.readText() } }
        val errors = worker("su-stderr") { process.errorStream.bufferedReader().use { it.readText() } }
        val input = worker("su-stdin") {
            process.outputStream.bufferedWriter().use { writer ->
                if (commands != null) {
                    commands.forEach { writer.appendLine(it) }
                    writer.appendLine("exit")
                }
            }
        }
        try {
            if (!process.waitFor(remaining(), TimeUnit.NANOSECONDS)) throw TimeoutException("su timed out")
            input.get(remaining(), TimeUnit.NANOSECONDS)
            return Out(process.exitValue(), output.get(remaining(), TimeUnit.NANOSECONDS), errors.get(remaining(), TimeUnit.NANOSECONDS))
        } finally {
            if (process.isAlive) process.destroyForcibly()
            listOf(input, output, errors).forEach { it.cancel(true) }
        }
    }
}
