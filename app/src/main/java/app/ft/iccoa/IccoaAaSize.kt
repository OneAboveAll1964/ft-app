package app.ft.iccoa

import app.ft.aa.AaProtocol

/** Keep the car's aspect ratio inside the largest frame supported by our AA protocol. */
internal object IccoaAaSize {
    /**
     * Fits a car display of [width] x [height] inside [AaProtocol.standardSize] while preserving
     * aspect ratio and guaranteeing even dimensions >= 2 for video encoding.
     */
    fun fit(width: Int, height: Int): Pair<Int, Int> {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val (maxWidth, maxHeight) = AaProtocol.standardSize(w, h)
        if (w <= maxWidth && h <= maxHeight) return w to h
        // Cross-multiply in Long to compare aspect ratios without floating-point rounding.
        return if (w.toLong() * maxHeight >= h.toLong() * maxWidth) {
            maxWidth to even(h.toLong() * maxWidth / w)
        } else {
            even(w.toLong() * maxHeight / h) to maxHeight
        }
    }

    /** Rounds down to an even pixel count (minimum 2) required by H.264/AAC-video surfaces. */
    private fun even(value: Long): Int = (value.toInt() and -2).coerceAtLeast(2)
}
