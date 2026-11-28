package app.ft.core

/** Track metadata reported by the active media source or projection session. */
data class MusicTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val durationSeconds: Int,
    /** Encoded album artwork bytes, if provided. */
    val art: ByteArray? = null
)

/** Metadata and status arrive independently; a position is unknown until AA supplies it. */
data class MusicInfo(
    val track: MusicTrack? = null,
    val playing: Boolean = false,
    val positionMs: Int? = null
)
