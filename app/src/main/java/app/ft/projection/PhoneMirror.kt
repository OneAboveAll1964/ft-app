package app.ft.projection

import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.view.Surface
import app.ft.core.DiagLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Describes the active virtual display dimensions and whether it uses an isolated car display. */
data class MirrorFrame(val width: Int = 0, val height: Int = 0, val own: Boolean = false)

/**
 * Shared rendezvous between the car projection surface producer (encoder/GL pipeline)
 * and [PhoneMirror].
 */
object MirrorSink {
    private val _surface = MutableStateFlow<Surface?>(null)
    /** Current destination [Surface] waiting to receive mirrored frames, or `null` when detached. */
    val surface: StateFlow<Surface?> = _surface
    private val _frame = MutableStateFlow(MirrorFrame())
    /** Latest output frame geometry and display mode reported by [PhoneMirror]. */
    val frame: StateFlow<MirrorFrame> = _frame
    /** Attaches [surface] as the active sink surface. */
    fun attach(surface: Surface) { _surface.value = surface }
    /** Unconditionally clears the current sink surface. */
    fun detach() { _surface.value = null }
    /** Detaches [surface] only if it is still the active surface, avoiding races with a newer surface. */
    fun detach(surface: Surface) { _surface.compareAndSet(surface, null) }
    /** Optional callback invoked just before a destroyed surface is detached. */
    @Volatile var onGone: ((Surface) -> Unit)? = null
    /** Notifies [onGone] and detaches [surface] when the underlying surface is destroyed. */
    fun gone(surface: Surface) {
        onGone?.invoke(surface)
        detach(surface)
    }
    /** Publishes updated output frame dimensions and mode to observers. */
    fun frame(width: Int, height: Int, own: Boolean) { _frame.value = MirrorFrame(width, height, own) }
}

/**
 * Manages the Android [VirtualDisplay] backed by a [MediaProjection] for either full-phone mirroring
 * or an independent presentation display (`ownDisplay = true`).
 */
class PhoneMirror {
    private val tag = "Mirror"
    private var projection: MediaProjection? = null
    @Volatile private var display: VirtualDisplay? = null
    @Volatile private var pending: Surface? = null
    @Volatile private var shown = false
    var width = 0; private set
    var height = 0; private set
    var dpi = 160; private set
    @Volatile var ownDisplay = false; private set
    private var fitWidth = 0
    private var fitHeight = 0

    /** True when a [VirtualDisplay] has been created. */
    val ready: Boolean get() = display != null
    /** True when a [VirtualDisplay] exists and currently has an output [Surface] attached. */
    val active: Boolean get() = shown && display != null
    /** Underlying Android display ID, or `-1` when no virtual display is open. */
    val displayId: Int get() = display?.display?.displayId ?: -1

    /**
     * Opens a new [VirtualDisplay] from [projection] at [width]x[height] and [dpi].
     *
     * When [ownDisplay] is false and [fitWidth]/[fitHeight] are positive, the virtual display
     * output is downscaled to fit within those bounds without exceeding 1:1.
     */
    fun open(projection: MediaProjection, width: Int, height: Int, dpi: Int, ownDisplay: Boolean, fitWidth: Int = 0, fitHeight: Int = 0): Boolean {
        releaseDisplay()
        this.projection = projection
        this.fitWidth = fitWidth
        this.fitHeight = fitHeight
        return createDisplay(width, height, dpi, ownDisplay)
    }

    private fun outputSize(width: Int, height: Int): Pair<Int, Int> {
        if (ownDisplay || fitWidth <= 0 || fitHeight <= 0) return width to height
        val scale = minOf(fitWidth.toFloat() / width, fitHeight.toFloat() / height, 1f)
        // Round down to even dimensions (`and 1.inv()`) for H.264/Surface compatibility.
        val w = (width * scale).toInt().coerceAtLeast(2) and 1.inv()
        val h = (height * scale).toInt().coerceAtLeast(2) and 1.inv()
        return w to h
    }

    /**
     * Recreates the virtual display to switch between mirror mode and own-display mode,
     * re-attaching the previously shown surface if present.
     */
    fun switchMode(ownDisplay: Boolean, width: Int, height: Int, dpi: Int): Boolean {
        if (projection == null) return false
        val surface = pending
        releaseDisplay()
        val ok = createDisplay(width, height, dpi, ownDisplay)
        if (ok && surface != null) show(surface)
        return ok
    }

    private fun createDisplay(width: Int, height: Int, dpi: Int, ownDisplay: Boolean): Boolean {
        val p = projection ?: return false
        this.width = width
        this.height = height
        this.dpi = dpi
        this.ownDisplay = ownDisplay
        val (outW, outH) = outputSize(width, height)
        val flags = if (ownDisplay) {
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        } else {
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR
        }
        val mode = if (ownDisplay) "car" else "mirror"
        display = runCatching {
            p.createVirtualDisplay(if (ownDisplay) "FT-Car" else "FT-Mirror", outW, outH, dpi, flags, null, null, null)
        }.getOrElse {
            DiagLog.e(tag, "Failed to create virtual display for $mode mode | size=${width}x$height output=${outW}x$outH dpi=$dpi", it)
            null
        }
        if (display == null) return false
        MirrorSink.frame(outW, outH, ownDisplay)
        DiagLog.i(tag, "Virtual display ready for $mode mode | displayId=$displayId size=${width}x$height output=${outW}x$outH dpi=$dpi")
        return true
    }

    /**
     * Resizes the mirror virtual display after a phone orientation/size change.
     *
     * Detaches the current surface first so the caller can re-bind a surface matching the new frame size.
     */
    fun resize(width: Int, height: Int): Boolean {
        val d = display ?: return false
        if (ownDisplay || (width == this.width && height == this.height) || width <= 0 || height <= 0) return false
        val (outW, outH) = outputSize(width, height)
        runCatching {
            // Clear the output surface before resizing so stale-sized buffers are not pushed during transition.
            d.surface = null
            shown = false
            pending = null
            d.resize(outW, outH, dpi)
        }.onFailure {
            DiagLog.w(tag, "Failed to resize virtual display after phone rotation; keeping previous size | requested=${width}x$height output=${outW}x$outH error=${it.javaClass.simpleName} detail=${it.message ?: "none"}")
            return false
        }
        this.width = width
        this.height = height
        MirrorSink.frame(outW, outH, false)
        DiagLog.i(tag, "Resized mirror virtual display after phone rotation | size=${width}x$height output=${outW}x$outH")
        return true
    }

    /** Attaches [surface] to the virtual display so rendered frames flow into it. */
    fun show(surface: Surface) {
        pending = surface
        val d = display ?: return
        d.surface = surface
        if (!shown) DiagLog.i(tag, "Attached output surface to ${if (ownDisplay) "car" else "mirror"} virtual display | displayId=$displayId size=${width}x$height")
        shown = true
    }

    /** Returns true if the virtual display is currently outputting to [surface]. */
    fun isShowing(surface: Surface): Boolean = shown && pending === surface

    /** Detaches the current output surface from the virtual display without releasing the display itself. */
    fun hide() {
        val d = display
        if (d != null && shown) {
            d.surface = null
            DiagLog.i(tag, "Detached output surface from ${if (ownDisplay) "car" else "mirror"} virtual display | displayId=$displayId")
        }
        shown = false
    }

    private fun releaseDisplay() {
        runCatching { display?.release() }
        display = null
        shown = false
    }

    /** Hides output, releases the virtual display, and clears the [MediaProjection] reference. */
    fun close() {
        hide()
        pending = null
        releaseDisplay()
        projection = null
    }
}
