package app.ft.core

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import app.ft.WakeActivity

/** Wakes the phone screen reliably across OEM power policies when projection needs user attention. */
object ScreenWake {
    private const val TAG = "Screen"
    private const val HOLD_MS = 10_000L
    private const val CHECK_MS = 700L

    /**
     * Attempts to turn on the phone screen for [why] using a short wake lock,
     * falling back to launching [WakeActivity] if the screen remains non-interactive after [CHECK_MS].
     */
    fun wake(context: Context, why: String) {
        val app = context.applicationContext
        val pm = app.getSystemService(PowerManager::class.java) ?: return
        DiagLog.i(TAG, "Waking phone screen for projection | reason=$why")
        runCatching {
            @Suppress("DEPRECATION")
            pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE, "FT:car-screen")
                .apply { setReferenceCounted(false) }
                .acquire(HOLD_MS)
        }.onFailure { DiagLog.w(TAG, "Could not acquire screen wake lock; will fall back to WakeActivity if needed | error=${it.message ?: it.javaClass.simpleName}") }
        // Some OEM ROMs ignore ACQUIRE_CAUSES_WAKEUP; verify interactivity shortly after and fall back to WakeActivity.
        Handler(Looper.getMainLooper()).postDelayed({
            if (pm.isInteractive) {
                DiagLog.i(TAG, "Phone screen is now interactive")
                return@postDelayed
            }
            DiagLog.i(TAG, "Screen remained off after wake lock; launching WakeActivity fallback | delayMs=$CHECK_MS")
            runCatching {
                app.startActivity(
                    Intent(app, WakeActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                )
            }.onFailure { DiagLog.w(TAG, "Failed to launch WakeActivity fallback to wake screen | error=${it.message ?: it.javaClass.simpleName}") }
        }, CHECK_MS)
    }
}
