package app.ft.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A panel belongs to one car connection; stale callbacks cannot close its replacement. */
open class AssistantPanelController {
    /** Token identifying one open assistant panel session and its owning car connection. */
    class Request internal constructor(val id: Long, internal val owner: Any) {
        /** Unique virtual-display/pane identifier associated with this panel request. */
        val paneName: String get() = "alice-$id"
    }
    private val mutable = MutableStateFlow<Request?>(null)
    /** Observed by the UI to show or hide the active assistant panel request. */
    val state = mutable.asStateFlow()
    private var sequence = 0L
    private var touchOwner: Any? = null

    /** Opens a new panel request for [owner], or closes it if [owner] already holds the active panel. */
    @Synchronized fun toggle(owner: Any) {
        mutable.value = if (isOpen(owner)) null else Request(++sequence, owner)
    }

    /** Returns true if the currently active panel belongs to [owner] by reference identity. */
    fun isOpen(owner: Any): Boolean = mutable.value?.owner === owner

    /** Returns true if [request] is still the active panel request by reference identity. */
    fun isCurrent(request: Request): Boolean = mutable.value === request

    /** Closes the panel only if it is currently owned by [owner]; returns whether it was closed. */
    @Synchronized fun close(owner: Any): Boolean {
        if (!isOpen(owner)) return false
        mutable.value = null
        return true
    }

    /** Dismisses the panel only if [request] is still the active request (ignores stale callbacks). */
    @Synchronized fun dismiss(request: Request) {
        if (isCurrent(request)) mutable.value = null
    }

    /** Keep the entire gesture in FT even if its UP closes the panel. */
    @Synchronized fun routesTouch(owner: Any, action: Int): Boolean {
        // Track gesture ownership from ACTION_DOWN (0) until ACTION_UP (1) or ACTION_CANCEL (3).
        if (action == 0) touchOwner = if (isOpen(owner)) owner else null
        val routed = touchOwner === owner
        if (action == 1 || action == 3) touchOwner = null
        return routed
    }
}

/** Shared singleton controller for the in-car assistant panel. */
object CarAssistantPanel : AssistantPanelController()
