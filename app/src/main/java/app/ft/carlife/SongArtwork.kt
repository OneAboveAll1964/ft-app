package app.ft.carlife

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayOutputStream

/** Bound both decoder allocation and packet size; a missing cover must not hide the track. */
object SongArtwork {
    /**
     * Downsamples and re-encodes raw album art [bytes] into a JPEG thumbnail capped at 256px
     * (longest side) and 12,000 bytes so it fits safely inside a CarLife metadata packet.
     * Returns `null` if [bytes] is empty, exceeds 2 MB / 8192px, fails to decode, or cannot fit.
     */
    fun jpeg(bytes: ByteArray?): ByteArray? {
        if (bytes == null || bytes.isEmpty() || bytes.size > 2 * 1024 * 1024) return null
        return try {
            // Probe dimensions first so malformed or huge images are rejected before allocating pixel memory.
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            if (options.outWidth !in 1..8192 || options.outHeight !in 1..8192) return null
            // Choose the smallest power-of-two sample size that brings the longest edge <= 256px.
            options.inSampleSize = 1
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 256) options.inSampleSize *= 2
            options.inJustDecodeBounds = false
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
            try {
                // Step down JPEG quality until the encoded payload fits within the 12 KB packet budget.
                for (quality in intArrayOf(80, 60, 40)) {
                    val out = ByteArrayOutputStream()
                    if (bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out) && out.size() <= 12_000) return out.toByteArray()
                }
                null
            } finally { bitmap.recycle() }
        } catch (_: Exception) { null }
    }
}
