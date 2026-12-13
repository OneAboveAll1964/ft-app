package app.ft.core

import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.Display

/** External project URLs and helpers for opening web links on the phone display. */
object Links {
    const val GITHUB = "https://github.com/OneAboveAll1964"
    const val CONTRIBUTOR = "https://github.com/mykolaq"
    const val RELEASES = "https://github.com/OneAboveAll1964/ft-app/releases"
    const val NEW_ISSUE = "https://github.com/OneAboveAll1964/ft-app/issues/new"

    /**
     * Opens [url] in a browser on [Display.DEFAULT_DISPLAY].
     *
     * Explicit display targeting ensures links tapped from a car projection display
     * still launch on the phone screen rather than the virtual car display.
     */
    fun openOnPhone(context: Context, url: String) {
        val app = context.applicationContext
        runCatching {
            app.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                ActivityOptions.makeBasic().setLaunchDisplayId(Display.DEFAULT_DISPLAY).toBundle()
            )
        }.onFailure { DiagLog.w("App", "Could not open external link on phone display | url=$url error=${it.message ?: it.javaClass.simpleName}") }
    }
}
