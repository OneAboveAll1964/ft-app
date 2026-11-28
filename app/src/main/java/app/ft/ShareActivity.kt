package app.ft

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import app.ft.projection.CarControls
import app.ft.core.DiagLog

/**
 * Transparent trampoline activity that requests Android MediaProjection screen-sharing
 * consent on behalf of background services and stores the resulting token on [FTApp].
 */
class ShareActivity : ComponentActivity() {
    // True when consent is being auto-accepted by root/helper without showing UI animation.
    private val quiet get() = intent.getBooleanExtra("quiet", false)

    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val app = application as FTApp
        if (r.resultCode == Activity.RESULT_OK && r.data != null) {
            app.mirrorResultCode = r.resultCode
            app.mirrorData = r.data
            app.mirrorGranted.value = true
            DiagLog.i("App", "${if (quiet) "Screen sharing auto-granted without prompt" else "Screen mirroring permission granted"}, starting car audio | quiet=$quiet")
            CarControls.startAudio(this)
        } else {
            DiagLog.w("App", "Screen sharing permission denied, notifying projection controls | quiet=$quiet")
            CarControls.shareDeclined(this, quiet)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Avoid re-launching the system consent dialog on configuration change.
        if (savedInstanceState != null) return
        val mpm = getSystemService(MediaProjectionManager::class.java)
        if (mpm == null) {
            CarControls.shareDeclined(this, quiet)
            finish()
            return
        }
        runCatching {
            val request = if (Build.VERSION.SDK_INT >= 34) mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay()) else mpm.createScreenCaptureIntent()
            consent.launch(request)
        }.onFailure {
            DiagLog.w("App", "Failed to launch screen sharing permission prompt | quiet=$quiet error=${it.javaClass.simpleName} message=${it.message ?: "unknown"}")
            CarControls.shareDeclined(this, quiet)
            finish()
        }
    }

    companion object {
        /**
         * Launches [ShareActivity] outside the app task stack to prompt for MediaProjection consent.
         */
        fun request(context: Context, quiet: Boolean = false) {
            context.startActivity(
                Intent(context, ShareActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                    .apply { if (quiet) addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION) }
                    .putExtra("quiet", quiet)
            )
        }
    }
}
