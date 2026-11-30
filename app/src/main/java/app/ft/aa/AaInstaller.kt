package app.ft.aa

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import app.ft.core.DiagLog
import java.io.File

/** Helpers for inspecting, launching settings for, and checking the local Android Auto installation. */
object AaInstaller {
    private const val TAG = "AaSetup"
    const val GEARHEAD = "com.google.android.projection.gearhead"
    private const val PLAY = "com.android.vending"

    private fun info(context: Context): ApplicationInfo? = runCatching {
        context.packageManager.getApplicationInfo(GEARHEAD, 0)
    }.getOrNull()

    /** Returns true if the Android Auto (`gearhead`) package is installed on this device. */
    fun installed(context: Context) = info(context) != null

    /**
     * Probes whether something is already listening on loopback [port] by attempting an exclusive
     * bind; a [java.net.BindException] indicates the AA head-unit server port is occupied.
     */
    @Synchronized
    fun serverRunning(port: Int): Boolean {
        val probe = java.net.ServerSocket()
        return try {
            probe.reuseAddress = false
            probe.bind(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), port), 1)
            false
        } catch (_: java.net.BindException) {
            true
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { probe.close() }
        }
    }

    /** Returns true if [pkg] is an OS stub APK (version name contains "stub"). */
    fun stub(context: Context, pkg: String = GEARHEAD): Boolean = runCatching {
        context.packageManager.getPackageInfo(pkg, 0).versionName.orEmpty().contains("stub", ignoreCase = true)
    }.getOrDefault(false)

    /** Resolves the configured AA server package if installed, falling back to [GEARHEAD]. */
    fun settingsPackage(context: Context): String? {
        val wanted = app.ft.FTApp.instance.prefs.aaServerPackage
        val pkg = if (wanted.isNotBlank() && wanted != GEARHEAD && runCatching { context.packageManager.getApplicationInfo(wanted, 0) }.isSuccess) wanted else GEARHEAD
        return pkg.takeIf { runCatching { context.packageManager.getApplicationInfo(it, 0) }.isSuccess }
    }

    /** Returns the flattened `package/activity` component name used to open AA settings. */
    fun settingsComponent(context: Context): String {
        val pkg = settingsPackage(context) ?: GEARHEAD
        if (pkg == GEARHEAD) return "$GEARHEAD/com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity"
        return context.packageManager.getLaunchIntentForPackage(pkg)?.component?.flattenToString() ?: pkg
    }

    /** Opens Android Auto's companion settings activity directly with `CLEAR_TOP`. */
    internal fun openStarterSettings(context: Context): Boolean = runCatching {
        context.startActivity(Intent().setClassName(GEARHEAD,
            "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
    }.onSuccess {
        app.ft.core.DiagLog.i("AA", "Opened Android Auto settings for accessibility starter")
    }.onFailure {
        app.ft.core.DiagLog.w("AA", "Could not open Android Auto settings for accessibility starter | error=${it.javaClass.simpleName} message=${it.message ?: "none"}")
    }.isSuccess

    /**
     * Opens the AA settings UI, optionally falling back to Android's app-details screen if the
     * settings activity cannot be launched directly.
     */
    fun openSettings(context: Context, fallback: Boolean = true): Boolean {
        val pkg = settingsPackage(context) ?: GEARHEAD
        val settings = (if (pkg == GEARHEAD) {
            Intent().setClassName(GEARHEAD, "com.google.android.projection.gearhead.companion.settings.DefaultSettingsActivity")
        } else {
            context.packageManager.getLaunchIntentForPackage(pkg) ?: Intent()
        }).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or if (fallback) 0 else Intent.FLAG_ACTIVITY_CLEAR_TASK)
        if (runCatching { context.startActivity(settings) }.isSuccess) return true
        if (!fallback) return false
        DiagLog.w(TAG, "Could not open Android Auto settings directly; opening system app details page instead | pkg=$pkg")
        runCatching {
            context.startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$GEARHEAD"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
        return false
    }

    /** Returns the package name that installed Android Auto, or `null` if unavailable. */
    fun installerOfAndroidAuto(context: Context): String? = runCatching {
        if (Build.VERSION.SDK_INT >= 30) {
            context.packageManager.getInstallSourceInfo(GEARHEAD).installingPackageName
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getInstallerPackageName(GEARHEAD)
        }
    }.getOrNull()

    /** Returns true if Android Auto was installed by this app's package. */
    fun weInstalledIt(context: Context): Boolean =
        installed(context) && installerOfAndroidAuto(context) == context.packageName

    /** Returns Android Auto's installed `versionName`, or an empty string if unavailable. */
    fun version(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(GEARHEAD, 0).versionName ?: ""
    }.getOrDefault("")

    /** Opens Android Auto's listing in Google Play (or a browser if Play Store is absent). */
    fun openStore(context: Context) {
        val store = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$GEARHEAD")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (runCatching { context.startActivity(Intent(store).setPackage(PLAY)) }.isSuccess) return
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$GEARHEAD"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { DiagLog.w(TAG, "Could not open Android Auto store page in Play Store or browser | error=${it.javaClass.simpleName} message=${it.message ?: "none"}") }
    }

    /** Deletes legacy cached AA APK copies left in `cacheDir/aa` by older FT versions. */
    fun forgetOldCopy(context: Context) {
        val dir = File(context.cacheDir, "aa")
        if (dir.exists() && dir.deleteRecursively()) DiagLog.i(TAG, "Removed legacy cached Android Auto APK folder left by older FT versions")
    }
}
