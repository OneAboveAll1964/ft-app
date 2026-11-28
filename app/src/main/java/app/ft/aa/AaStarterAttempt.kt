package app.ft.aa

/** State of one bounded request; all access belongs to the service's main thread. */
internal class AaStarterAttempt(private val deadline: Long) {
    /** Next action the accessibility service should take after inspecting the current UI/server state. */
    enum class Action { WAIT, OPEN_MENU, START, ON, LOCKED, FAILED }

    /** True once the Android Auto settings window has been observed in the foreground. */
    var observedAa = false
        private set
    private var openedMenu = false
    private var clickedStart = false

    /** Returns true once [now] (elapsedRealtime ms) has reached or passed the request deadline. */
    fun expired(now: Long): Boolean = now >= deadline

    /** Maps a timeout at the current progress stage to the most specific diagnostic [AaSwitch.Result]. */
    fun timeoutResult(): AaSwitch.Result = when {
        clickedStart -> AaSwitch.Result.NOT_CONFIRMED
        openedMenu -> AaSwitch.Result.START_UNAVAILABLE
        observedAa -> AaSwitch.Result.MENU_UNAVAILABLE
        else -> AaSwitch.Result.NO_AA_WINDOW
    }

    /**
     * Advances the state machine using the latest foreground, server, and node visibility snapshot.
     *
     * @param aaWindow Whether the active window belongs to Android Auto, or null if unknown.
     * @param serverOn Whether the head unit TCP server port is already accepting connections.
     * @param start Whether the "Start head unit server" menu item is visible.
     * @param stop Whether the "Stop head unit server" item is visible (proves server is running).
     * @param overflow Whether the toolbar overflow button is visible to open the menu.
     */
    fun next(
        now: Long,
        locked: Boolean,
        aaWindow: Boolean?,
        serverOn: Boolean = false,
        start: Boolean = false,
        stop: Boolean = false,
        overflow: Boolean = false
    ): Action {
        if (locked) return Action.LOCKED
        if (expired(now)) return Action.FAILED
        // Once AA was seen, a non-AA foreground window means focus was lost (e.g., user navigated away).
        if (aaWindow == false && observedAa) return Action.FAILED
        if (aaWindow == true) observedAa = true
        if (serverOn || (aaWindow == true && stop)) return Action.ON
        if (aaWindow != true || clickedStart) return Action.WAIT
        if (start) {
            clickedStart = true
            return Action.START
        }
        // One click per request: repeated events must never toggle an open menu closed.
        if (overflow && !openedMenu) {
            openedMenu = true
            return Action.OPEN_MENU
        }
        return Action.WAIT
    }
}
