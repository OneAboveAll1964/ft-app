package app.ft.carlife

/** Turns instrument cluster directions off for a car whose CarLife keeps dropping the link soon after showing them. */
internal object ClusterNavigationGuard {
    const val WINDOW_MS = 5 * 60_000L
    const val LIMIT = 2

    /** Returns the car's drop count after its link ended. [showingSince] is 0 when no turn card was up. */
    fun drops(previous: Int, showingSince: Long, used: Boolean, now: Long): Int = when {
        showingSince > 0L && now - showingSince in 0..WINDOW_MS -> previous + 1
        used -> 0
        else -> previous
    }

    fun refusesCards(manufacturer: String?, board: String?, device: String?): Boolean =
        manufacturer.equals("DesaySV", ignoreCase = true) && listOf(board, device).any { it.equals("g6sa", ignoreCase = true) }
}
