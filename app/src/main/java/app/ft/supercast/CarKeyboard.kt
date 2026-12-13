package app.ft.supercast

import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Process
import android.view.Display
import app.ft.server.Log
import app.ft.server.Providers
import app.ft.server.Sys
import java.lang.reflect.InvocationTargetException

/**
 * Runs inside the privileged helper process. Android shows the keyboard on the phone's own screen
 * unless a display asks for its own, so each display the helper makes for the car is switched to a
 * local keyboard as soon as the window manager knows it: `setDisplayImePolicy(LOCAL)` on Android 12+,
 * `setShouldShowIme` on Android 10 and 11. Displays Android refuses (untrusted ones) keep the
 * keyboard on the phone, as before.
 */
internal object CarKeyboard {
    // WindowManager.DISPLAY_IME_POLICY_LOCAL (hidden, Android 12+).
    private const val LOCAL = 0
    // The window manager learns about a new display a moment after the display manager does.
    private const val TRIES = 15
    private const val GAP_MS = 100L

    @Volatile private var token = ""
    @Volatile private var authority = "app.ft.supercast"

    private val windows: Any? by lazy {
        runCatching {
            val binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String::class.java)
                .invoke(null, "window") as IBinder
            Class.forName("android.view.IWindowManager\$Stub")
                .getMethod("asInterface", IBinder::class.java)
                .invoke(null, binder)
        }.getOrNull()
    }

    /** Starts watching for new displays. Call on the helper's main thread before the server runs. */
    fun follow(args: Array<String>) {
        val options = args.mapNotNull { arg ->
            val split = arg.indexOf('=')
            if (split > 0) arg.substring(0, split) to arg.substring(split + 1) else null
        }.toMap()
        token = options["token"].orEmpty()
        authority = (options["pkg"] ?: "app.ft") + ".supercast"
        // Sys.context() prepares the main looper, so it has to run on this thread.
        val displays = Sys.context().getSystemService(DisplayManager::class.java) ?: return
        val thread = HandlerThread("ft-car-keyboard").apply { isDaemon = true; start() }
        val handler = Handler(thread.looper)
        displays.registerDisplayListener(object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = keep(displays, handler, displayId, 1)
            override fun onDisplayRemoved(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) = Unit
        }, handler)
    }

    private fun keep(displays: DisplayManager, handler: Handler, displayId: Int, attempt: Int) {
        try {
            val display = displays.getDisplay(displayId) ?: return
            if (!ours(display)) return
            when {
                local(displayId) -> tell("Keyboard set to show on the car screen | displayId=$displayId display=${display.name}")
                attempt < TRIES -> handler.postDelayed({ keep(displays, handler, displayId, attempt + 1) }, GAP_MS)
                else -> tell("Keyboard stays on the phone screen; Android did not keep the setting | displayId=$displayId display=${display.name}")
            }
        } catch (t: Throwable) {
            val cause = (t as? InvocationTargetException)?.targetException ?: t
            tell("Keyboard stays on the phone screen | displayId=$displayId reason=${cause.javaClass.simpleName}: ${cause.message ?: "none"}")
        }
    }

    /** True for displays this helper made for FT, which the server names `ft-…`. */
    private fun ours(display: Display): Boolean {
        if (display.name?.startsWith("ft-") != true) return false
        val owner = runCatching { Display::class.java.getMethod("getOwnerUid").invoke(display) as Int }.getOrNull()
        return owner == null || owner == Process.myUid()
    }

    /** Asks for a local keyboard on [displayId]; false until the window manager reads it back. */
    private fun local(displayId: Int): Boolean {
        val wm = windows ?: throw IllegalStateException("no window manager")
        val type = wm.javaClass
        val int = Int::class.java
        return if (Build.VERSION.SDK_INT >= 31) {
            type.getMethod("setDisplayImePolicy", int, int).invoke(wm, displayId, LOCAL)
            type.getMethod("getDisplayImePolicy", int).invoke(wm, displayId) == LOCAL
        } else {
            type.getMethod("setShouldShowIme", int, Boolean::class.java).invoke(wm, displayId, true)
            type.getMethod("shouldShowIme", int).invoke(wm, displayId) == true
        }
    }

    /** Writes [text] to the helper's log and passes it to FT so it shows up in Diagnostics. */
    private fun tell(text: String) {
        Log.i(text)
        if (token.isEmpty()) return
        try {
            Providers.call(authority, SuperCastProvider.NOTE, Bundle().apply {
                putString("token", token)
                putString("text", text)
            })
        } catch (t: Throwable) {
            Log.w("could not pass a note to FT: $t")
        }
    }
}
