package app.ft.core

import java.util.concurrent.TimeUnit

/** Utility for waiting on short-lived root helper [Process] instances with guaranteed cleanup. */
internal object AaRootProcess {
    /**
     * Waits up to 2 seconds for [process] to exit and returns `true` only if it exited with code 0.
     * Always destroys (and forcibly kills if still alive) the process before returning.
     */
    fun await(process: Process): Boolean = try {
        process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0
    } finally {
        // Includes timeout and coroutine interruption. Output is redirected before launch.
        process.destroy()
        if (process.isAlive) process.destroyForcibly()
    }
}
