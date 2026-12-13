package app.ft.supercast

import app.ft.server.Log
import app.ft.server.Main

/**
 * `app_process` entry point of the SuperCast helper. Starts [CarKeyboard] and then runs the
 * server's [Main] exactly as before, so every way of starting the helper (root, Shizuku, the
 * phone's debug bridge, a computer) puts the keyboard on the car screen.
 */
object HelperMain {
    @JvmStatic
    fun main(args: Array<String>) {
        if (args.none { it.startsWith("selftest") }) {
            try {
                CarKeyboard.follow(args)
            } catch (t: Throwable) {
                Log.w("the keyboard stays on the phone: $t")
            }
        }
        // Launch lines repeat the server class only so pgrep/pkill on Helper.MAIN find this helper too.
        Main.main(args.filterNot { it == Helper.MAIN }.toTypedArray())
    }
}
