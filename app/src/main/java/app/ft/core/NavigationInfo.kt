package app.ft.core

/** Turn-by-turn navigation state forwarded from Android Auto to the car cluster/dashboard. */
data class NavigationInfo(
    val active: Boolean = false,
    /** Protocol-specific maneuver icon/type identifier. */
    val maneuver: Int = 0,
    val road: String = "",
    /** Roundabout exit number when applicable. */
    val exit: Int = 0,
    /** Distance remaining to the next maneuver in meters, or `null` when unavailable. */
    val distanceMeters: Int? = null,
    val timeSeconds: Int = 0
)
