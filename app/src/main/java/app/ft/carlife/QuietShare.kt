package app.ft.carlife

import android.app.AppOpsManager
import android.content.Context
import android.os.Process

/**
 * Helpers for checking and managing Android's `PROJECT_MEDIA` AppOp, which allows
 * media/screen projection without repeated user consent dialogs when pre-granted via ADB.
 */
object QuietShare {
    /** AppOps string name for the `PROJECT_MEDIA` permission. */
    const val OP = "android:project_media"

    /** Returns the ADB shell command to grant `PROJECT_MEDIA` for this app. */
    fun command(context: Context) = "adb shell appops set ${context.packageName} PROJECT_MEDIA allow"

    /** Returns the ADB shell command to reset `PROJECT_MEDIA` back to default. */
    fun undo(context: Context) = "adb shell appops set ${context.packageName} PROJECT_MEDIA default"

    /** Returns true if `PROJECT_MEDIA` is currently explicitly allowed for this process. */
    fun allowed(context: Context): Boolean {
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return false
        return runCatching {
            // Query the system AppOp state for our own UID without throwing on restricted devices.
            ops.unsafeCheckOpNoThrow(OP, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }
}
