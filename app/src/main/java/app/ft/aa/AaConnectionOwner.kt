package app.ft.aa

/**
 * Synchronized single-slot lifecycle owner for an active Android Auto connection [T].
 *
 * Uses monotonic [epoch] (incremented per [start]) and [generation] tokens (incremented on
 * [start], [attach], and [stop]) so stale async connect/disconnect callbacks cannot attach to
 * a stopped run or release a newer connection.
 */
internal class AaConnectionOwner<T : Any> {
    private var enabled = false
    private var generation = 0L
    private var epoch = 0L
    private var current: T? = null

    /** Marks the owner active, invalidates any prior attach tokens, and returns the new run epoch. */
    @Synchronized fun start(): Long { enabled = true; generation++; return ++epoch }

    /**
     * Returns an attach token for [run] only if the owner is enabled, still in [run], and
     * currently has no attached connection.
     */
    @Synchronized fun idleGeneration(run: Long): Long? =
        generation.takeIf { enabled && epoch == run && current == null }

    /** Runs [action] under the owner lock iff enabled and still in [run]. */
    @Synchronized fun withRun(run: Long, action: () -> Unit): Boolean {
        if (!enabled || epoch != run) return false
        action()
        return true
    }

    /**
     * Atomically creates and attaches a connection if [token] matches the current idle generation,
     * advancing [generation] so competing attach attempts fail.
     */
    @Synchronized fun attach(token: Long, create: () -> T, attached: (T) -> Unit): Boolean {
        if (!enabled || current != null || token != generation) return false
        val connection = create()
        current = connection
        generation++
        attached(connection)
        return true
    }

    /** Runs [action] under the owner lock iff enabled and [connection] is still the active instance. */
    @Synchronized fun withCurrent(connection: T, action: () -> Unit) {
        if (enabled && current === connection) action()
    }

    /**
     * Clears [current] if it is still [connection] (by reference identity) and invokes [released]
     * with whether the owner remains enabled.
     */
    @Synchronized fun release(connection: T, released: (Boolean) -> Unit) {
        if (current !== connection) return
        current = null
        released(enabled)
    }

    /** Disables the owner, invalidates pending attach tokens, and returns the active connection if any. */
    @Synchronized fun stop(): T? {
        enabled = false
        generation++
        return current
    }
}
