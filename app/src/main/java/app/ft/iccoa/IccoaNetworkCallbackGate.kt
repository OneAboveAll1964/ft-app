package app.ft.iccoa

/**
 * Tracks Android Network callbacks and guards auth socket binding.
 * Key/listener activation is serialized with these callbacks on the main looper.
 * All public operations are synchronized for auth workers.
 */
internal class IccoaNetworkCallbackGate<T : Any> {
    private var selected: T? = null
    private var lastLost: T? = null

    /**
     * Marks [network] as the currently selected network and clears any prior loss marker.
     * Returns `true` if the active network changed.
     */
    @Synchronized fun onAvailable(network: T): Boolean {
        val changed = selected != network
        selected = network
        lastLost = null
        return changed
    }

    /** Returns `true` if [network] is still the active selected network. */
    @Synchronized fun isCurrent(network: T): Boolean = selected == network

    /**
     * Invokes [bind] atomically under the gate lock only if [network] is still current.
     * Returns `true` when [bind] ran.
     */
    @Synchronized fun bindIfCurrent(network: T, bind: () -> Unit): Boolean {
        if (selected != network) return false
        bind()
        return true
    }

    /**
     * Atomically creates a resource via [create] if [network] is still current, or returns `null`
     * if superseded or lost.
     */
    @Synchronized fun <R> createIfCurrent(network: T, create: () -> R): R? =
        if (selected == network) create() else null

    /**
     * Records loss of [network] only if it is still the selected network; stale losses for
     * previously replaced networks return `false`.
     */
    @Synchronized fun onLost(network: T): Boolean {
        if (selected != network) return false
        selected = null
        lastLost = network
        return true
    }

    /** Returns `true` if [network] was lost and no replacement network has become available yet. */
    @Synchronized fun isUnreplacedLoss(network: T): Boolean =
        selected == null && lastLost == network

    /** Resets both the current network selection and the last-lost marker. */
    @Synchronized fun clear() {
        selected = null
        lastLost = null
    }
}
