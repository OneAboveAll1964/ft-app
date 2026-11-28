package app.ft.iccoa

import app.ft.core.ProtoWriter
import java.io.Closeable

/** Starts on control accept, independently of authentication and UI/encoder startup. */
internal class IccoaHeartbeat(
    private val send: (ByteArray) -> Boolean,
    private val schedule: (Long, () -> Unit) -> Unit
) : Closeable {
    private var started = false
    private var closed = false

    /** Starts the periodic 2-second heartbeat loop once; subsequent calls are no-ops. */
    @Synchronized fun start() {
        if (started || closed) return
        started = true
        tick()
    }

    /** Sends a timestamped protobuf heartbeat and schedules the next tick unless closed or failed. */
    @Synchronized private fun tick() {
        if (closed) return
        // The reference writes once before its first 2-second sleep.
        if (!send(ProtoWriter().int64(1, System.currentTimeMillis()).toByteArray())) {
            // Stop scheduling permanently once the control lane rejects or drops a write.
            closed = true
            return
        }
        schedule(2_000, ::tick)
    }

    /** Stops future heartbeat ticks; safe to call multiple times or before [start]. */
    @Synchronized override fun close() { closed = true }
}
