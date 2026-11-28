package app.ft

import android.app.Activity
import android.os.Bundle

/**
 * Short-lived activity used by [app.ft.core.ScreenWake] as a fallback to turn the display on
 * when a [android.os.PowerManager] wake lock alone leaves the screen off; finishes after 1.2 seconds.
 */
class WakeActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        // Give the display pipeline a moment to wake before dismissing this helper activity.
        window.decorView.postDelayed({ finish() }, 1200)
    }
}
