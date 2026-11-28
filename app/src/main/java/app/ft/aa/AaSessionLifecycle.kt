package app.ft.aa

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Serializes session message handling against one-shot teardown for [AaSession].
 *
 * [interrupt] runs immediately (outside [gate]) on the first [close] call to unblock I/O,
 * while [cleanup] is deferred until any active [dispatch] block exits [gate] and executes at most once.
 */
internal class AaSessionLifecycle(
    private val interrupt: () -> Unit,
    private val cleanup: (String) -> Unit
) {
    private val started = AtomicBoolean(false)
    private val reason = AtomicReference<String?>(null)
    // Serializes dispatched protocol callbacks and defers cleanup until in-flight work finishes.
    private val gate = Any()
    private var cleaned = false

    /** True once [start] has succeeded and [close] has not yet been requested. */
    val running: Boolean get() = started.get() && reason.get() == null

    /** Transitions to running exactly once; returns false if already started or closed. */
    fun start(): Boolean = started.compareAndSet(false, true) && reason.get() == null

    /**
     * Executes [block] under [gate] if the session is still running.
     * If [close] was called re-entrantly inside [block], runs [cleanup] on exit.
     */
    fun dispatch(block: () -> Unit) {
        synchronized(gate) {
            if (!running) return
            try {
                block()
            } finally {
                finishLocked()
            }
        }
    }

    /**
     * Marks the session closed with [why], invokes [interrupt] once to unblock readers/writers,
     * and runs [cleanup] immediately unless the current thread is inside [dispatch] (which will
     * run it in its `finally` block).
     */
    fun close(why: String) {
        try {
            if (reason.compareAndSet(null, why)) interrupt()
        } finally {
            // Avoid re-entering cleanup while dispatch() still holds gate; dispatch() will call finishLocked().
            if (!Thread.holdsLock(gate)) synchronized(gate) { finishLocked() }
        }
    }

    private fun finishLocked() {
        val why = reason.get() ?: return
        if (cleaned) return
        cleaned = true
        cleanup(why)
    }
}
