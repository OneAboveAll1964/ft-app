package app.ft.supercast

import android.content.Context
import app.ft.core.DiagLog
import app.ft.core.Root
import app.ft.supercast.adb.AdbClient
import app.ft.supercast.adb.AdbKeys

/**
 * Builds launch commands and manages starting/stopping the privileged `app_process` SuperCast
 * helper process ([HelperMain] running `app.ft.server.Main`) via root or the local ADB bridge.
 */
object Helper {
    private const val TAG = "SuperCast"
    const val MAIN = "app.ft.server.Main"
    /** Class `app_process` starts: [HelperMain] keeps the keyboard on the car, then runs [MAIN]. */
    const val ENTRY = "app.ft.supercast.HelperMain"
    // MAIN stays on the line so `pgrep -f`/`pkill -f` on MAIN keep finding the helper.
    private const val START = "$ENTRY $MAIN"
    /**
     * Stops running helpers from a shell. `pkill -f` also matches the `sh -c` line that runs it, so the
     * pattern is bracketed to never match its own text; it must still run in its own shell, apart from
     * any line that contains [MAIN].
     */
    const val KILL = "pkill -f 'app.ft.server.Mai[n]'"
    const val LOG = "/data/local/tmp/ft-helper.log"
    const val OPEN_BRIDGE = "adb tcpip 5555"
    private const val SHELL_UID = 2000

    /** Outcome of attempting to start the helper over the phone's localhost ADB bridge. */
    enum class Adb { STARTED, NOT_ALLOWED, NO_BRIDGE, FAILED }

    /** Returns the installed APK path used as `CLASSPATH` when spawning `app_process`. */
    fun apkPath(context: Context): String? = runCatching {
        context.packageManager.getApplicationInfo(context.packageName, 0).sourceDir
    }.getOrNull()

    private val pkg: String get() = app.ft.BuildConfig.APPLICATION_ID

    // The helper looks for app.ft unless told otherwise; only the Play build has another package.
    internal val pkgArg: String get() = if (app.ft.BuildConfig.PLAY) " pkg=$pkg" else ""

    /** Formats a foreground `app_process` invocation for the helper with [token]. */
    fun run(apk: String, token: String): String =
        "CLASSPATH=$apk app_process / $START token=$token$pkgArg"

    internal fun viaEnv(apk: String, token: String): String =
        "env CLASSPATH=$apk app_process / $START token=$token$pkgArg"

    /** Returns a copy-pasteable `adb shell` command for launching the helper from a host PC. */
    fun computerCommand(context: Context, token: String): String {
        val apk = apkPath(context) ?: "\$(pm path $pkg | cut -d: -f2)"
        return "adb shell \"rm -f $LOG; CLASSPATH=$apk nohup app_process / $START token=$token$pkgArg >$LOG 2>&1 &\""
    }

    /** Returns true if a helper process matching [MAIN] is currently running (requires root). */
    fun running(): Boolean =
        Root.run("pgrep -f $MAIN")?.stdout?.trim()?.isNotEmpty() == true

    /**
     * Starts the helper with root privileges, trying UID 2000 (shell) first before falling back to root.
     *
     * Blocks up to ~6s waiting for [connected] to report true.
     */
    fun startWithRoot(context: Context, token: String, connected: () -> Boolean = { true }): Boolean {
        if (!Root.ensure()) {
            DiagLog.w(TAG, "Root access unavailable; cannot start SuperCast helper via root")
            return false
        }
        val apk = apkPath(context) ?: return false
        Root.run("pkill -f $MAIN")
        val direct = "nohup ${viaEnv(apk, token)} >$LOG 2>&1 &"
        Root.run("rm -f $LOG")
        // Prefer running as shell (uid 2000) for least privilege; fall back to root if su rejects it.
        for (command in listOf("su $SHELL_UID -c '$direct'", direct)) {
            Root.run(command)
            if (waitFor(connected)) {
                DiagLog.i(TAG, "SuperCast helper started via root | uid=${SuperCast.helperUid} role=${who()}")
                return true
            }
            Root.run("pkill -f $MAIN")
        }
        val why = lastLog()
        DiagLog.w(TAG, if (why.isEmpty()) "SuperCast helper failed to start via root; no helper log output captured" else "SuperCast helper failed to start via root | log=$why")
        return false
    }

    private fun who(): String = when (SuperCast.helperUid) {
        0 -> "root"
        SHELL_UID -> "shell"
        else -> "uid-${SuperCast.helperUid}"
    }

    private fun waitFor(connected: () -> Boolean): Boolean {
        var alive = false
        repeat(24) { tick ->
            Thread.sleep(250)
            if (connected()) return true
            if (running()) alive = true
            // Exit early if the process died after starting or failed to appear within ~2s.
            else if (alive || tick > 8) return false
        }
        return connected()
    }

    /** Connects to the local ADB TCP bridge and spawns the helper in a detached shell session. */
    fun startWithAdb(context: Context, token: String): Adb {
        val apk = apkPath(context) ?: return Adb.FAILED
        val keys = AdbKeys.of(context) ?: return Adb.FAILED
        val client = AdbClient(keys)
        try {
            when (client.connect()) {
                AdbClient.Result.READY -> Unit
                AdbClient.Result.NOT_ALLOWED -> return Adb.NOT_ALLOWED
                else -> return Adb.NO_BRIDGE
            }
            client.shell(KILL)
            client.shell("rm -f $LOG; setsid nohup ${viaEnv(apk, token)} >$LOG 2>&1 </dev/null &", waitMs = 2000)
            // Closing the bridge at once can kill the child before it has left the shell's session.
            repeat(24) {
                if (SuperCast.ready.value) return@repeat
                Thread.sleep(250)
            }
            DiagLog.i(TAG, "SuperCast helper launch command sent over local ADB bridge; awaiting handshake | ready=${SuperCast.ready.value}")
            return Adb.STARTED
        } finally {
            client.close()
        }
    }

    /** Kills any running helper process via root. */
    fun stop() {
        Root.run("pkill -f $MAIN")
    }

    /** Reads the last 20 lines of the helper's log file via root. */
    fun lastLog(): String = Root.run("tail -20 $LOG")?.stdout?.trim().orEmpty()
}
