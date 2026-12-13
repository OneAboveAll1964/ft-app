package app.ft.supercast

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import app.ft.core.DiagLog
import rikka.shizuku.Shizuku

/**
 * Integrates with the Shizuku service (`moe.shizuku.privileged.api`) so FT can launch the
 * privileged SuperCast helper process with shell permissions without root or local ADB.
 */
object ShizukuSupport {
    private const val TAG = "SuperCast"
    /** Request code passed to [Shizuku.requestPermission] and matched in permission callbacks. */
    const val REQUEST_CODE = 4201

    /** Returns whether the Shizuku manager package is installed on the device. */
    fun isInstalled(context: Context): Boolean = runCatching {
        context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0) != null
    }.getOrDefault(false)

    /** Returns whether the Shizuku binder service is currently alive and reachable. */
    fun isRunning(): Boolean = runCatching {
        Shizuku.pingBinder()
    }.getOrDefault(false)

    /** Returns true if Shizuku is running and has granted runtime permission to FT. */
    fun hasPermission(): Boolean = runCatching {
        if (!isRunning()) false
        else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Triggers Shizuku's runtime permission prompt if the service is active. */
    fun requestPermission() {
        runCatching {
            if (isRunning()) {
                Shizuku.requestPermission(REQUEST_CODE)
            }
        }.onFailure {
            DiagLog.w(TAG, "Failed to request Shizuku permission | error=${it.javaClass.simpleName} detail=${it.message ?: "none"}")
        }
    }

    /** Opens the Shizuku app if installed, or falls back to its download page in a browser. */
    fun openShizukuApp(context: Context) {
        val launchIntent = context.packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
        if (launchIntent != null) {
            context.startActivity(launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } else {
            val marketIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://shizuku.rikka.app/")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(marketIntent)
        }
    }

    // Shizuku.newProcess is marked private/restricted in newer API versions; invoke via reflection.
    private fun newProcess(cmd: Array<String>, env: Array<String>? = null, dir: String? = null): Process {
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply { isAccessible = true }
        return method.invoke(null, cmd, env, dir) as Process
    }

    /** Shell line that starts the helper detached from the shell, logging to [Helper.LOG]. */
    internal fun launchLine(apk: String, token: String): String =
        "rm -f ${Helper.LOG}; setsid nohup ${Helper.viaEnv(apk, token)} >${Helper.LOG} 2>&1 </dev/null &"

    /**
     * Spawns the SuperCast helper process through Shizuku, replacing any existing instance and
     * detaching it with `setsid nohup` so it outlives the spawning shell process.
     */
    fun startHelper(context: Context, token: String): Boolean {
        if (!hasPermission()) {
            DiagLog.w(TAG, "Cannot start SuperCast helper via Shizuku because permission is not granted")
            return false
        }
        val apk = Helper.apkPath(context) ?: return false
        return runCatching {
            // A pkill in the launch line would match that line's own shell and kill it before the launch.
            newProcess(arrayOf("sh", "-c", Helper.KILL)).waitFor()
            val process = newProcess(arrayOf("sh", "-c", launchLine(apk, token)))
            // Wait only for the detached wrapper shell to exit, not the long-lived helper itself.
            val exitCode = process.waitFor()
            DiagLog.i(TAG, "Dispatched SuperCast helper launch command via Shizuku; awaiting Binder handshake | exitCode=$exitCode")
            true
        }.onFailure {
            DiagLog.w(TAG, "Failed to dispatch SuperCast helper via Shizuku | error=${it.javaClass.simpleName} detail=${it.message ?: "none"}")
        }.getOrDefault(false)
    }
}
