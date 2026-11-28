package app.ft.core

/** Stable preference IDs, independent of the CarLife transport (hotspot/direct/USB). */
enum class CarProtocol(val id: String) {
    /** Baidu CarLife protocol (Toyota/Lexus head units). */
    CARLIFE("carlife"),
    /** ICCOA Carlink protocol. */
    ICCOA("iccoa");

    companion object {
        /** Resolves a persisted protocol [id], defaulting to [CARLIFE] when unknown or null. */
        fun fromId(id: String?) = entries.firstOrNull { it.id == id } ?: CARLIFE
    }
}
