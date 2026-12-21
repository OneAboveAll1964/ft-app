package app.ft.carlife

import app.ft.core.NavigationInfo
import app.ft.core.ProtoWriter
import java.util.concurrent.CountDownLatch

/**
 * Coordinates turn-by-turn navigation HUD updates (`CMD_NAVI_NEXT_TURN_INFO`) and
 * `MODULE_NAVI` ownership on the CarLife link.
 *
 * State transitions are mutated under [lock] and queued into a single-consumer [pending]
 * queue drained via [dispatch], guaranteeing ordered side effects without holding [lock]
 * during I/O.
 */
class NavigationRelay(
    private val send: (action: Int, info: NavigationInfo, totalDistance: Int) -> Unit,
    private val module: (Boolean) -> Unit,
    private val dispatch: (() -> Unit) -> Unit,
    private var enabled: Boolean = true,
    private val onError: (Exception) -> Unit = {},
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private val lock = Any()
    private val pending = ArrayDeque<() -> Unit>()
    private val voiceWaiters = HashSet<CountDownLatch>()
    private var draining = false
    private var latest = NavigationInfo()
    private var subscribed = false
    private var voice = false
    private var shown: NavigationInfo? = null
    private var total = 0
    private var lastUpdateAt = 0L
    private var shownAt = 0L
    private var used = false
    /** Whether `MODULE_NAVI` is currently claimed on the head unit. */
    @Volatile var active = false
        private set
    /** When the turn card now on the head unit was first sent, or 0 when none is shown. */
    val showingSince: Long get() = synchronized(lock) { if (shown != null) shownAt else 0L }
    /** Whether a turn card was sent on this link since the last [reset]. */
    val usedOnLink: Boolean get() = synchronized(lock) { used }

    /** Publishes updated navigation state from Android Auto / the navigation source. */
    fun update(info: NavigationInfo) = change {
        lastUpdateAt = clock()
        latest = info
        publish()
    }
    /** Sets whether the head unit has subscribed to navigation turn updates. */
    fun subscribe(on: Boolean) = change { subscribed = on; publish() }
    /** Enables or disables relaying turn-by-turn updates to the head unit. */
    fun enable(on: Boolean) = change { enabled = on; publish() }
    /** Claims or releases `MODULE_NAVI` for TTS/voice guidance independently of turn cards. */
    fun voice(on: Boolean) = change { voice = on; updateModule() }

    /**
     * Updates voice guidance state and blocks until the corresponding `MODULE_NAVI`
     * change has been drained, or until [reset] unblocks waiters.
     */
    fun voiceAndWait(on: Boolean, current: () -> Boolean = { true }) {
        val done = CountDownLatch(1)
        try {
            change {
                // Reset uses the same lock. A voice command queued before it
                // must not reclaim NAVI in the replacement session.
                if (!current()) {
                    done.countDown()
                    return@change
                }
                voice = on
                updateModule()
                voiceWaiters += done
                pending.addLast {
                    synchronized(lock) { voiceWaiters -= done }
                    done.countDown()
                }
            }
            done.await()
        } finally {
            synchronized(lock) { voiceWaiters -= done }
        }
    }

    /**
     * Dismisses the currently displayed maneuver if no fresh navigation update has arrived
     * within [ZERO_DISTANCE_STALE_MS] (when <= 10m from the turn) or [GENERAL_STALE_MS].
     */
    fun checkStale(now: Long = clock()) = change {
        if (shown == null) return@change
        val isZeroDistance = (latest.distanceMeters ?: Int.MAX_VALUE) <= 10
        val zeroTimeout = isZeroDistance && (now - lastUpdateAt >= ZERO_DISTANCE_STALE_MS)
        val generalTimeout = (now - lastUpdateAt >= GENERAL_STALE_MS)
        if (zeroTimeout || generalTimeout) {
            // Action 3 with maneuver 39 clears the maneuver banner on the head unit.
            pending.addLast { send(3, NavigationInfo(maneuver = 39), 0) }
            shown = null
            total = 0
            latest = latest.copy(maneuver = 0, distanceMeters = null)
        }
    }

    /** Clears queued effects, unblocks any [voiceAndWait] callers, and resets session state. */
    fun reset() = synchronized(lock) {
        pending.clear()
        voiceWaiters.forEach { it.countDown() }
        voiceWaiters.clear()
        latest = NavigationInfo(); subscribed = false; voice = false
        shown = null; total = 0; active = false
        lastUpdateAt = 0L
        shownAt = 0L
        used = false
    }

    /** Applies [block] under [lock] and schedules [drain] if new effects were queued and no drainer is running. */
    private fun change(block: () -> Unit) {
        val start = synchronized(lock) {
            block()
            if (!draining && pending.isNotEmpty()) { draining = true; true } else false
        }
        if (start) {
            try { dispatch(::drain) } catch (e: Exception) {
                synchronized(lock) { draining = false }
                throw e
            }
        }
    }

    /** Drains queued side effects sequentially outside [lock] until [pending] is empty. */
    private fun drain() {
        while (true) {
            val effect = synchronized(lock) {
                if (pending.isEmpty()) { draining = false; return }
                pending.removeFirst()
            }
            try { effect() } catch (e: Exception) {
                runCatching { onError(e) }
            }
        }
    }

    /** Reconciles [active] module state against current voice and navigation demand. */
    private fun updateModule() {
        val wanted = voice || (enabled && subscribed && latest.active)
        if (wanted != active) { active = wanted; pending.addLast { module(wanted) } }
    }

    /** Computes and queues HUD start (1), update (2), or stop (3) packets based on state deltas. */
    private fun publish() {
        if (enabled && subscribed && latest.active) updateModule()
        val previous = shown
        if (!enabled || !subscribed || !latest.active || latest.maneuver == 0) {
            if (previous != null) pending.addLast { send(3, NavigationInfo(maneuver = 39), 0) }
            shown = null
            total = 0
        } else if (latest.distanceMeters != null && latest != previous) {
            // Reset the total leg distance whenever the upcoming maneuver, road, or exit changes.
            val changed = previous == null || previous.maneuver != latest.maneuver ||
                previous.road != latest.road || previous.exit != latest.exit
            if (changed) total = latest.distanceMeters ?: 0
            val action = if (previous == null) 1 else 2
            if (previous == null) shownAt = clock()
            used = true
            val info = latest
            val distance = total
            pending.addLast { send(action, info, distance) }
            shown = latest
        }
        updateModule()
    }

    companion object {
        /** Timeout before clearing an imminent turn (<= 10m remaining) if updates stop arriving. */
        const val ZERO_DISTANCE_STALE_MS = 5_000L
        /** General timeout before clearing any displayed maneuver if updates stop arriving. */
        const val GENERAL_STALE_MS = 25_000L

        /** Maps an internal/Android Auto [maneuver] ID to the corresponding CarLife turn code. */
        fun turnCode(maneuver: Int): Int = when (maneuver) {
            1 -> 23
            3, 5, 13, 21, 25, 27 -> 8
            4, 6, 14, 22, 26, 28 -> 2
            7, 15, 23 -> 7
            8, 16, 24 -> 3
            9, 17 -> 6
            10, 18 -> 4
            11, 12, 19, 20 -> 5
            30, 32, 33, 34, 35, 43, 45 -> 9
            31, 44, 46 -> 10
            39, 40, 41, 42 -> 24
            else -> 1
        }

        fun turnCode(maneuver: Int, plain: Boolean): Int = turnCode(maneuver).let { if (plain && it == DEPART) STRAIGHT else it }

        fun road(info: NavigationInfo, plain: Boolean): String = if (plain && info.road.isBlank()) UNNAMED_ROAD else info.road

        private const val DEPART = 23
        private const val STRAIGHT = 1
        const val UNNAMED_ROAD = "-"

        /**
         * Encodes a `CMD_NAVI_NEXT_TURN_INFO` protobuf payload. Field 6 is the turn icon on
         * [newVehicle] head units; older ones also get the seconds to the turn there.
         */
        fun payload(action: Int, info: NavigationInfo, totalDistance: Int, icon: ByteArray, newVehicle: Boolean, plain: Boolean = false): ByteArray {
            val remain = (info.distanceMeters ?: 0).coerceAtLeast(0)
            val w = ProtoWriter().int32(1, action).int32(2, turnCode(info.maneuver, plain))
                .string(3, road(info, plain)).int32(4, maxOf(totalDistance, remain, 1))
                .int32(5, remain)
            if (!newVehicle) w.int32(6, info.timeSeconds.coerceAtLeast(0))
            return w.bytes(6, icon).toByteArray()
        }
    }
}
