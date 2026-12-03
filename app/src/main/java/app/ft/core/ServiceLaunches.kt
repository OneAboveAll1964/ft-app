package app.ft.core

import android.content.Intent
import java.util.concurrent.atomic.AtomicInteger

/** Keeps profile selection locked between dispatch and Android's service callbacks. */
internal class ServiceLaunches(private val onChanged: () -> Unit = { CarConnection.lifecycleChanged() }) {
    private val pending = AtomicInteger()
    /** True while at least one dispatched service start has not yet been received or cancelled. */
    val hasPending: Boolean get() = pending.get() > 0

    /** Marks [intent] as a tracked launch and increments the in-flight counter before `startService`. */
    fun dispatch(intent: Intent) {
        pending.incrementAndGet()
        intent.putExtra(EXTRA, true)
        onChanged()
    }

    /** Completes tracking when `onStartCommand` receives an [intent] tagged by [dispatch]. */
    fun received(intent: Intent?) {
        if (intent?.getBooleanExtra(EXTRA, false) == true) finished()
    }

    /** Decrements the pending counter (clamped at 0) and notifies [onChanged], e.g. on launch failure. */
    fun finished() {
        pending.updateAndGet { (it - 1).coerceAtLeast(0) }
        onChanged()
    }

    private companion object { const val EXTRA = "app.ft.PROFILE_SERVICE_LAUNCH" }
}
