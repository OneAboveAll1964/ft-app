package app.ft.core

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/**
 * Detects and helps remove conflicting FT package builds (such as an older package ID)
 * that would otherwise compete for USB accessories, Bluetooth links, and accessibility bindings.
 */
object DuplicateAppHelper {
    /** Package IDs used across current and legacy builds of FT. */
    val KNOWN_VARIANTS = listOf("com.shkomaghdid.ft", "app.ft", "app.ft.rustore")

    /** Returns the first installed variant whose package name differs from the running app, or null. */
    fun findConflictingPackage(context: Context): String? {
        val current = context.packageName
        val pm = context.packageManager ?: return null
        for (pkg in KNOWN_VARIANTS) {
            if (pkg == current) continue
            try {
                if (pm.getPackageInfo(pkg, 0) != null) return pkg
            } catch (_: PackageManager.NameNotFoundException) {
            } catch (_: Exception) {
            }
        }
        return null
    }

    /** Launches Android's system uninstall prompt for [packageName], returning false if no handler exists. */
    fun requestUninstall(context: Context, packageName: String): Boolean {
        val intent = Intent(Intent.ACTION_DELETE).apply {
            data = Uri.parse("package:$packageName")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }
}
