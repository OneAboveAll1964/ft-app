package app.ft.aa

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.view.Surface
import app.ft.core.DiagLog
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock

/**
 * Shared holder for the active car-projection render [Surface] and decoded Android Auto frame size.
 */
object AaVideoSink {
    private val _surface = MutableStateFlow<Surface?>(null)
    /** Currently attached output surface rendered onto the car projection display, or null. */
    val surface: StateFlow<Surface?> = _surface
    private val _frame = MutableStateFlow<Pair<Int, Int>?>(null)
    /** Active decoded video dimensions `(width, height)` reported by the decoder. */
    val frame: StateFlow<Pair<Int, Int>?> = _frame
    var width = 0
    var height = 0

    /** Registers [surface] with its container dimensions so [AaVideoDecoder] can render into it. */
    fun attach(surface: Surface, width: Int, height: Int) {
        this.width = width
        this.height = height
        _surface.value = surface
    }

    /** Clears the active surface only if it still matches [surface] (avoids clobbering a newer surface). */
    fun detach(surface: Surface?) {
        if (surface != null) _surface.compareAndSet(surface, null)
    }

    /** Publishes the decoded video dimensions to UI observers for aspect-ratio layout. */
    fun frameSize(width: Int, height: Int) {
        _frame.value = width to height
    }
}

/**
 * Hardware-backed H.264 [MediaCodec] decoder for Android Auto's video stream.
 *
 * Handles surface attach/detach races, MediaTek `setOutputSurface` quirks (rebuilding the codec
 * instead of hot-swapping surfaces), and requests a keyframe via [askForAFreshPicture] if frames
 * were dropped while no surface was available.
 */
class AaVideoDecoder(private val width: Int, private val height: Int) {
    private val tag = "AaDecoder"
    private val lock = Any()
    // Acquired under lock when beginning output work; held without lock while rendering.
    // stopLocked acquires it before destroying the codec, preventing use-after-release.
    private val outputLock = ReentrantLock()
    private val running = AtomicBoolean(false)
    private val _frames = MutableStateFlow(0L)
    /** Monotonic count of decoded frames rendered to the car surface. */
    val frames: StateFlow<Long> = _frames

    @Volatile private var codec: MediaCodec? = null
    @Volatile private var config: ByteArray? = null
    @Volatile private var drain: Thread? = null
    @Volatile private var surface: Surface? = null
    @Volatile private var generation = 0L
    @Volatile private var missed = 0
    /** Callback invoked after recovering from missed frames to ask AA for a fresh IDR/keyframe. */
    @Volatile var askForAFreshPicture: (() -> Unit)? = null
    /** Callback invoked when the running codec fails asynchronously (e.g. codec server death `-32`). */
    @Volatile var onCodecError: (() -> Unit)? = null

    // Snapshot only: avoid taking the codec lock while logging from the session gate.
    internal fun diagnosticState(): String = "decoder running=${running.get()} generation=$generation " +
        "surface=${surface != null} valid=${runCatching { surface?.isValid }.getOrNull()} " +
        "config=${config != null} drawn=${frames.value} missed=$missed"

    init {
        if (mediaTek) {
            DiagLog.i(tag, "Detected MediaTek chipset; decoder will recreate MediaCodec on surface changes instead of hot-swapping | hardware=${Build.HARDWARE}")
        }
    }

    /**
     * Attaches or clears the target output [Surface]. On non-MediaTek devices, moves a running
     * codec onto the new surface via `setOutputSurface`; on MediaTek or failure, tears down and
     * recreates the decoder using the cached codec config.
     */
    fun setSurface(s: Surface?) {
        synchronized(lock) {
            if (s === surface) return
            val had = surface != null
            surface = s
            if (s != null) DiagLog.i(tag, "Car projection surface attached to Android Auto video decoder | valid=${runCatching { s.isValid }.getOrNull()} generation=$generation")
            else if (had) DiagLog.i(tag, "Car projection surface detached; stopping video decoder until a surface returns | generation=$generation")
            if (s == null) {
                if (had) missed++
                stopLocked()
                return
            }
            if (mediaTek && !s.isValid) {
                DiagLog.w(tag, "Attached car projection surface is already invalid on MediaTek; waiting for a valid surface | generation=$generation")
                surface = null
                stopLocked()
                return
            }
            val c = codec
            if (running.get() && c != null) {
                if (!mediaTek) {
                    val moved = runCatching { c.setOutputSurface(s) }
                    if (moved.isSuccess) {
                        DiagLog.i(tag, "Hot-swapped video decoder onto the new car projection surface | generation=$generation")
                        return
                    }
                    DiagLog.w(tag, "Could not hot-swap video decoder to new surface; recreating decoder | error=${moved.exceptionOrNull()?.javaClass?.simpleName} generation=$generation")
                }
                stopLocked()
                missed++
            }
            if (!running.get() && config != null) startLocked()
        }
    }

    /** Stores H.264 SPS/PPS codec-specific data and starts or feeds the decoder. */
    fun onConfig(csd: ByteArray) {
        val copy = csd.copyOf()
        val notifyError = synchronized(lock) {
            config = copy
            if (!running.get()) {
                if (surface != null) startLocked()
                return
            }
            feedLocked(copy, true)
        }
        runCatching { notifyError?.invoke() }
    }

    // Consumes the selected bytes synchronously; the session may reuse data after return.
    fun onFrame(data: ByteArray, ptsUs: Long, offset: Int = 0, length: Int = data.size - offset) {
        require(offset >= 0 && length >= 0 && offset <= data.size && length <= data.size - offset)
        val notifyError = synchronized(lock) {
            if (!running.get()) {
                if (surface != null && config != null) startLocked()
                if (!running.get()) {
                    missed++
                    return
                }
            }
            if (mediaTek && surface?.isValid != true) {
                DiagLog.w(tag, "Car projection surface became invalid during playback on MediaTek; resetting decoder for next frame | generation=$generation")
                stopLocked()
                return
            }
            feedLocked(data, false, ptsUs, offset, length)
        }
        runCatching { notifyError?.invoke() }
    }

    private fun startLocked() {
        val s = surface ?: return
        val csd = config ?: return
        if (mediaTek && !s.isValid) {
            DiagLog.w(tag, "Skipped starting video decoder because MediaTek surface is not valid | generation=$generation")
            return
        }
        if (!running.compareAndSet(false, true)) return
        val mine = generation + 1
        generation = mine
        var made: MediaCodec? = null
        try {
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height)
            format.setByteBuffer("csd-0", ByteBuffer.wrap(csd))
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            val c = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            made = c
            c.configure(format, s, null, 0)
            c.start()
            codec = c
            made = null
            AaVideoSink.frameSize(width, height)
            drain = Thread({ drainLoop(c, mine) }, "FT-AaDrain-$mine").also { it.start() }
            DiagLog.i(tag, "Started H.264 video decoder for Android Auto | size=${width}x$height codec=${runCatching { c.name }.getOrNull() ?: "unknown"} generation=$mine")
            if (missed > 0) {
                DiagLog.i(tag, "Frames were dropped while surface was unavailable; requesting fresh keyframe from Android Auto | missedFrames=$missed generation=$mine")
                missed = 0
                runCatching { askForAFreshPicture?.invoke() }
            }
        } catch (t: Throwable) {
            running.set(false)
            codec = null
            runCatching { made?.release() }
            DiagLog.e(tag, "Failed to configure or start H.264 video decoder | size=${width}x$height generation=$mine", t)
        }
    }

    private fun feedLocked(
        data: ByteArray, isConfig: Boolean, ptsUs: Long = 0L,
        offset: Int = 0, length: Int = data.size - offset
    ): (() -> Unit)? {
        val c = codec ?: return null
        var slot = -1
        var given = false
        try {
            slot = c.dequeueInputBuffer(20_000)
            if (slot < 0) return null
            val buf = c.getInputBuffer(slot)
            // A recycled codec ByteBuffer may retain a nonzero position/limit.
            // Capacity, not pre-clear remaining(), determines whether the
            // complete H.264 access unit fits after resetting its window.
            buf?.clear()
            if (buf == null || length > buf.remaining()) {
                if (buf != null) DiagLog.w(tag, "Video access unit exceeded decoder input buffer capacity; skipping frame | bytes=$length capacity=${buf.remaining()} generation=$generation")
                c.queueInputBuffer(slot, 0, 0, ptsUs, 0)
                given = true
                return null
            }
            buf.put(data, offset, length)
            c.queueInputBuffer(slot, 0, length, ptsUs, if (isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0)
            given = true
        } catch (t: Throwable) {
            DiagLog.e(tag, "Failed feeding H.264 input buffer to decoder | isConfig=$isConfig bytes=$length generation=$generation", t)
            if (t is IllegalStateException && !(t is MediaCodec.CodecException && t.isTransient)) {
                return releaseFailedLocked()
            }
            if (slot >= 0 && !given) runCatching { c.queueInputBuffer(slot, 0, 0, ptsUs, 0) }
        }
        return null
    }

    // Dedicated output drain loop for a single codec generation [mine].
    private fun drainLoop(c: MediaCodec, mine: Long) {
        val info = MediaCodec.BufferInfo()
        var firstFrame = true
        while (running.get() && generation == mine) {
            try {
                val idx = c.dequeueOutputBuffer(info, 20_000)
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    // Format publication remains atomic with reset/generation changes.
                    synchronized(lock) {
                        if (!running.get() || generation != mine || codec !== c) return
                        shown(c.outputFormat)
                    }
                } else if (idx >= 0) {
                    // Lock order: lock -> outputLock. Do not reacquire lock while
                    // outputLock is held: stopLocked takes lock before outputLock.
                    synchronized(lock) {
                        if (!running.get() || generation != mine || codec !== c) return
                        outputLock.lock()
                    }
                    try {
                        c.releaseOutputBuffer(idx, true)
                        _frames.value = _frames.value + 1
                        if (firstFrame) {
                            firstFrame = false
                            DiagLog.i(tag, "Rendered first decoded Android Auto video frame on car surface | generation=$mine ${diagnosticState()}")
                        }
                    } finally {
                        outputLock.unlock()
                    }
                }
            } catch (t: Throwable) {
                if (!running.get() || generation != mine) return
                DiagLog.e(tag, "Video decoder output loop failed; resetting decoder | generation=$mine", t)
                val notifyError = synchronized(lock) {
                    if (codec !== c || generation != mine) return
                    releaseFailedLocked()
                }
                runCatching { notifyError?.invoke() }
                return
            }
        }
    }

    private fun releaseFailedLocked(): (() -> Unit)? {
        val failedGeneration = generation
        missed++
        stopLocked()
        DiagLog.w(tag, "Released failed video decoder; will recreate on the next incoming frame | generation=$failedGeneration missedFrames=$missed")
        return onCodecError
    }

    // Computes visible crop size from the codec output format and publishes it to AaVideoSink.
    private fun shown(f: MediaFormat) {
        val w = if (f.containsKey("crop-right") && f.containsKey("crop-left")) f.getInteger("crop-right") - f.getInteger("crop-left") + 1 else f.getInteger(MediaFormat.KEY_WIDTH)
        val h = if (f.containsKey("crop-bottom") && f.containsKey("crop-top")) f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 else f.getInteger(MediaFormat.KEY_HEIGHT)
        if (w <= 0 || h <= 0) return
        DiagLog.i(tag, "Decoder output format changed | output=${w}x$h requested=${width}x$height matched=${w == width && h == height}")
        AaVideoSink.frameSize(w, h)
    }

    private fun stopLocked() {
        val old = codec
        generation++
        if (!running.getAndSet(false) && old == null) return
        codec = null
        drain = null
        outputLock.lock()
        try {
            runCatching { old?.stop() }
            runCatching { old?.release() }
        } finally {
            outputLock.unlock()
        }
    }

    /** Stops and releases the active [MediaCodec], keeping cached [config] for fast restart. */
    fun stop() {
        synchronized(lock) { stopLocked() }
    }

    /** Stops the decoder and clears cached codec config and keyframe callback when the session closes. */
    fun reset() {
        synchronized(lock) {
            stopLocked()
            config = null
            askForAFreshPicture = null
        }
    }

    companion object {
        /** True on MediaTek SoCs where `MediaCodec.setOutputSurface` is unreliable across surface changes. */
        val mediaTek: Boolean by lazy {
            val hardware = Build.HARDWARE.orEmpty().lowercase()
            val board = Build.BOARD.orEmpty().lowercase()
            val maker = Build.MANUFACTURER.orEmpty().lowercase()
            hardware.startsWith("mt") || hardware.contains("mtk") || hardware.contains("mediatek") ||
                board.startsWith("mt") || maker.contains("mediatek")
        }
    }
}
