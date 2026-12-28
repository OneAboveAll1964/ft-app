package app.ft.aa

import app.ft.core.MusicInfo
import app.ft.core.MusicTrack
import app.ft.core.ProtoReader
import java.util.concurrent.atomic.AtomicLong

/** Decoder for AA's playback service, independent of the PCM audio channels. */
class AaMusic(private val onTrackChanged: () -> Unit = {}) {
    private var latest = MusicInfo()

    /** Clears cached playback state and returns an empty [MusicInfo]. */
    fun reset(): MusicInfo = MusicInfo().also { latest = it }

    /**
     * Decodes a `CH_MEDIA_STATUS` message ([id], [payload]) and returns the updated [MusicInfo],
     * or `null` if the message is unrecognized, malformed, or produces no observable state change.
     */
    fun accept(id: Int, payload: ByteArray): MusicInfo? {
        val r = ProtoReader(payload)
        val next = when (id) {
            AaProtocol.MEDIA_PLAYBACK_STATUS -> {
                if (!r.has(1) && !r.has(3)) return null
                val state = r.int(1, -1)
                // Field 3 is elapsed seconds; convert to ms while guarding against Int overflow.
                val position = if (r.has(3)) r.long(3, -1).takeIf { it >= 0 }
                    ?.coerceAtMost(Int.MAX_VALUE / 1000L)?.times(1000)?.toInt() else latest.positionMs
                latest.copy(playing = when (state) {
                    1, 3 -> false
                    2 -> true
                    else -> latest.playing
                }, positionMs = position)
            }
            AaProtocol.MEDIA_PLAYBACK_METADATA -> {
                // Metadata is a complete track description, not a patch to the previous track.
                if ((1..3).none { r.has(it) }) return null
                val title = r.string(1).orEmpty().take(256)
                val artist = r.string(2).orEmpty().take(256)
                val album = r.string(3).orEmpty().take(256)
                val previous = latest.track
                val sameTrack = previous != null && previous.title == title &&
                    previous.artist == artist && previous.album == album
                if (title.isBlank() && artist.isBlank() && album.isBlank()) {
                    latest.copy(track = null, positionMs = null)
                } else {
                    // Cap album art at 2 MiB to protect binder/UI memory on oversized covers.
                    val art = r.bytes(4)?.takeIf { it.isNotEmpty() && it.size <= 2 * 1024 * 1024 }
                    val duration = r.long(6).coerceIn(0, Int.MAX_VALUE.toLong()).toInt()
                    if (sameTrack && previous!!.durationSeconds == duration &&
                        previous.art.contentEquals(art)) return null
                    // Keep current playback position if only cover art or duration refreshed on the same track.
                    latest.copy(track = MusicTrack(
                        if (sameTrack) previous!!.id else trackIds.incrementAndGet(),
                        title, artist, album, duration, art
                    ), positionMs = if (sameTrack || previous == null) latest.positionMs else null)
                }
            }
            else -> return null
        }
        if (next == latest) return null
        val previousId = latest.track?.id
        latest = next
        if (previousId != null && next.track != null && next.track.id != previousId) onTrackChanged()
        return next
    }

    companion object {
        private val trackIds = AtomicLong()
    }
}
