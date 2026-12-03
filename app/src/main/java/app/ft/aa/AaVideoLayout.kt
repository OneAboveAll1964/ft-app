package app.ft.aa

/**
 * Describes how the decoded Android Auto video buffer maps onto the visible content region.
 *
 * Android Auto negotiates standard bucket resolutions (e.g. 1280x720 or 1920x1080) with
 * letterboxing/margins when the car viewport is smaller; [scaleX] and [scaleY] stretch the
 * [TextureView] transform around its center so only the active content fills the view.
 */
data class AaVideoLayout(
    val frameWidth: Int,
    val frameHeight: Int,
    val contentWidth: Int,
    val contentHeight: Int
) {
    /** Horizontal scale factor to expand [contentWidth] up to [frameWidth]. */
    val scaleX: Float get() = frameWidth.toFloat() / contentWidth
    /** Vertical scale factor to expand [contentHeight] up to [frameHeight]. */
    val scaleY: Float get() = frameHeight.toFloat() / contentHeight

    companion object {
        /**
         * Builds a layout for target dimensions ([width] x [height]) and decoded frame size
         * ([frameWidth] x [frameHeight]), detecting whether the frame matches a padded AA standard size.
         */
        fun forFrame(width: Int, height: Int, frameWidth: Int, frameHeight: Int): AaVideoLayout {
            val (standardWidth, standardHeight) = AaProtocol.standardSize(width, height)
            val padded = frameWidth == standardWidth && frameHeight == standardHeight
            return AaVideoLayout(
                frameWidth, frameHeight,
                if (padded) width.coerceIn(1, frameWidth) else frameWidth,
                if (padded) height.coerceIn(1, frameHeight) else frameHeight
            )
        }
    }
}
