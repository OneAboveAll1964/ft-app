package app.ft.iccoa

import app.ft.projection.VideoPlan

/** Keep the receiver's geometry, but avoid encoding duplicate AA frames at 60 Hz. */
internal object IccoaVideoPlan {
    private const val MAX_WIDTH = 1920
    private const val MAX_HEIGHT = 1080
    /** Maximum encoded stream dimensions (1080p) supported by the ICCOA AVC target profile. */
    val streamLimit = MAX_WIDTH to MAX_HEIGHT

    /**
     * Builds a [VideoPlan] from the head unit's negotiated [config], aligning dimensions
     * to even values and capping the encoded stream at 1080p@30fps within AVC Level 4.0 limits.
     */
    fun from(config: IccoaVideoConfig): VideoPlan {
        // H.264 YUV 4:2:0 requires even width and height.
        val width = config.width and -2
        val height = config.height and -2
        // AVC Level 4.0 max: 8,192 macroblocks/frame and 245,760/sec.
        // 1920x1080@30 => 8,160/frame and 244,800/sec.
        val capNative = width > MAX_WIDTH || height > MAX_HEIGHT
        val streamWidth = if (capNative) MAX_WIDTH else width
        val streamHeight = if (capNative) MAX_HEIGHT else height
        return VideoPlan(width, height, streamWidth, streamHeight, config.fps.coerceIn(1, 30),
            8_000_000, constantBitrate = true, preserveAspect = capNative, allowVbrFallback = true)
    }
}
