package app.ft.aa

import android.content.Context
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView

/**
 * [TextureView] host that exposes its [Surface] to [AaVideoSink] and applies [AaVideoLayout]
 * buffer sizing and scale transforms to crop out AA padding margins.
 */
class AaVideoView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener {
    private var video = AaVideoLayout.forFrame(800, 480, 800, 480)
    private var output: Surface? = null

    init {
        surfaceTextureListener = this
        isOpaque = true
    }

    /** Updates the video buffer size and display transform when [layout] changes. */
    fun setVideoLayout(layout: AaVideoLayout) {
        if (video == layout) return
        video = layout
        surfaceTexture?.setDefaultBufferSize(video.frameWidth, video.frameHeight)
        transformPicture()
    }

    /** Scales around the view center so padded AA margins fall outside the view bounds. */
    private fun transformPicture() {
        setTransform(Matrix().apply {
            setScale(video.scaleX, video.scaleY, width / 2f, height / 2f)
        })
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        texture.setDefaultBufferSize(video.frameWidth, video.frameHeight)
        transformPicture()
        output = Surface(texture).also { AaVideoSink.attach(it, video.frameWidth, video.frameHeight) }
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        texture.setDefaultBufferSize(video.frameWidth, video.frameHeight)
        transformPicture()
    }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        // Detach before releasing so the decoder stops using the Surface synchronously.
        AaVideoSink.detach(output)
        output?.release()
        output = null
        return true
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
}
