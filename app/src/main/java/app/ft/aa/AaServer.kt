package app.ft.aa

import android.content.Context
import android.content.pm.PackageManager
import app.ft.core.DiagLog
import app.ft.core.Root

/**
 * Root-backed helper for inspecting and toggling Android Auto's built-in developer head unit server
 * (`DeveloperHeadUnitNetworkService`) without interacting with its UI.
 */
object AaServer {
    private const val TAG = "AA"
    const val PACKAGE = "com.google.android.projection.gearhead"
    private const val KNOWN = "com.google.android.projection.gearhead.companion.DeveloperHeadUnitNetworkService"

    private enum class Kind { SERVICE, ACTIVITY, RECEIVER }

    private data class Part(val kind: Kind, val name: String)

    /**
     * Attempts to start the known head unit service directly via `am` under root,
     * trying foreground-service start first and falling back to `startservice`.
     */
    internal fun start(context: Context, port: Int, onStarted: () -> Unit): Boolean {
        if (AaInstaller.serverRunning(port)) return true
        if (!Root.granted) return false
        // A different AA version must fail closed, rather than launch vaguely named activities or receivers.
        for (part in look(context).filter { it.kind == Kind.SERVICE && it.name == KNOWN }) {
            val component = "$PACKAGE/${part.name}"
            val tried = listOf("am start-foreground-service -n $component", "am startservice -n $component")
            var commandAccepted = false
            for (command in tried) {
                if (Root.runAaCommand(command)) commandAccepted = true
                if (settles(port)) {
                    if (commandAccepted) onStarted()
                    DiagLog.i(TAG, "Android Auto head-unit server is listening after root start attempt | port=$port commandAccepted=$commandAccepted")
                    return true
                }
            }
        }
        DiagLog.i(TAG, "Could not start Android Auto head-unit server directly via root | service=${KNOWN.substringAfterLast('.')}")
        return false
    }

    /** Stops the known head unit service under root and waits briefly for it to exit. */
    internal fun stop(port: Int): Boolean {
        if (!AaInstaller.serverRunning(port)) return true
        if (!Root.granted) return false
        Root.runAaCommand("am stopservice -n $PACKAGE/$KNOWN")
        if (gone(port)) {
            DiagLog.i(TAG, "Stopped Android Auto head-unit server via root | service=${KNOWN.substringAfterLast('.')}")
            return true
        }
        return false
    }

    // Poll up to ~2.4 s for the head unit server to go down after stopservice.
    private fun gone(port: Int): Boolean {
        repeat(24) {
            Thread.sleep(100)
            if (!AaInstaller.serverRunning(port)) return true
        }
        return false
    }

    // Poll up to ~2.0 s for the head unit server socket/process to come up.
    private fun settles(port: Int): Boolean {
        repeat(20) {
            Thread.sleep(100)
            if (AaInstaller.serverRunning(port)) return true
        }
        return false
    }

    /** Queries Gearhead's manifest components (including disabled ones) for head-unit-related parts. */
    private fun look(context: Context): List<Part> {
        val wanted = PackageManager.GET_ACTIVITIES or PackageManager.GET_SERVICES or
            PackageManager.GET_RECEIVERS or PackageManager.MATCH_DISABLED_COMPONENTS
        val info = runCatching { context.packageManager.getPackageInfo(PACKAGE, wanted) }.getOrNull()
        val services = info?.services?.map { it.name }.orEmpty()
        val found = mutableListOf<Part>()
        if (services.isEmpty() || KNOWN in services) found += Part(Kind.SERVICE, KNOWN)
        services.forEach { if (fits(it) && it != KNOWN) found += Part(Kind.SERVICE, it) }
        info?.activities?.forEach { if (fits(it.name)) found += Part(Kind.ACTIVITY, it.name) }
        info?.receivers?.forEach { if (fits(it.name)) found += Part(Kind.RECEIVER, it.name) }
        return found
    }

    private fun fits(name: String): Boolean {
        val lower = name.lowercase()
        return lower.contains("headunit") || lower.contains("head_unit")
    }

    /** Returns component class names in Android Auto related to the head unit server, for diagnostics. */
    fun parts(context: Context): List<String> = look(context).map { it.name }
}
