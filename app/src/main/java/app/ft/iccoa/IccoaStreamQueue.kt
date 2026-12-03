package app.ft.iccoa

import java.util.ArrayDeque
import java.util.concurrent.TimeUnit

/**
 * One bounded queue and one writer for both TS streams. Resume starts at a fresh video keyframe.
 * Enqueue transfers ownership of the encoded array; producers must not modify or reuse it.
 */
internal class IccoaStreamQueue {
    /** Single encoded video or audio access unit queued for muxing. */
    data class Frame(val data: ByteArray, val pts: Long, val video: Boolean, val key: Boolean = false, val epoch: Long = 0)
    private val frames = ArrayDeque<Frame>()
    private var videoCount = 0
    private var audioCount = 0
    private var paused = true
    private var needsKey = true
    private var minimumPts = Long.MIN_VALUE
    // Incremented on pause or queue overflow so stale in-flight audio/frames are discarded.
    private var epoch = 0L
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    private fun signal() { (this as java.lang.Object).notifyAll() }

    /** Suspends intake, bumps the epoch, and drops all buffered frames until [resume]. */
    @Synchronized fun pause() {
        paused = true
        epoch++
        clear()
        needsKey = true
        signal()
    }

    /** Enables intake starting at [nowUs]; the first accepted video frame must be a keyframe. */
    @Synchronized fun resume(nowUs: Long) {
        if (!paused) return
        clear()
        minimumPts = nowUs
        needsKey = true
        paused = false
        signal()
    }

    /** True asks the encoder for an IDR after dropping a broken GOP. */
    @Synchronized fun video(data: ByteArray, key: Boolean, pts: Long): Boolean {
        if (paused || pts < minimumPts || data.isEmpty() || data.size > 4 * 1024 * 1024) return false
        if (needsKey && !key) return false
        // Cap queued video to 8 frames (~267 ms at 30 fps) to keep latency bounded under backpressure.
        if (videoCount >= 8) {
            clear()
            epoch++
            needsKey = true
            minimumPts = pts
            if (!key) return true
        }
        if (key) needsKey = false
        frames.addLast(Frame(data, pts, true, key, epoch))
        videoCount++
        signal()
        return false
    }

    /** Enqueues an AAC frame if it belongs to the active [generation] and follows the initial keyframe. */
    @Synchronized fun audio(data: ByteArray, pts: Long, generation: Long) {
        if (paused || needsKey || generation != epoch || pts < minimumPts || data.size !in 1..8184) return
        // Drop old audio alone when the encoder gets ahead; preserve queued video dependencies.
        if (audioCount >= 32) {
            val iterator = frames.iterator()
            while (iterator.hasNext()) if (!iterator.next().video) { iterator.remove(); audioCount--; break }
        }
        frames.addLast(Frame(data, pts, false, epoch = epoch))
        audioCount++
        signal()
    }

    private fun clear() {
        frames.clear()
        videoCount = 0
        audioCount = 0
    }

    private fun removeFirst(): Frame? = frames.pollFirst()?.also {
        if (it.video) videoCount-- else audioCount--
    }

    /** Returns the active epoch for tagging audio captures, or null while paused. */
    @Synchronized fun audioEpoch(): Long? = if (paused) null else epoch
    /** Pops the next queued frame without waiting, or returns null if empty. */
    @Synchronized fun poll(): Frame? = removeFirst()
    /** Waits up to [timeoutMs] for a frame to arrive, returning null on timeout. */
    @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
    @Synchronized fun poll(timeoutMs: Long): Frame? {
        require(timeoutMs >= 0)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (true) {
            removeFirst()?.let { return it }
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) return null
            // Intrinsic timedWait releases this monitor while awaiting pause/resume/enqueue.
            TimeUnit.NANOSECONDS.timedWait(this as java.lang.Object, remaining)
        }
    }
    /** Returns true if [frame] has not been invalidated by a subsequent pause or overflow reset. */
    @Synchronized fun current(frame: Frame): Boolean = !paused && frame.epoch == epoch && frame.pts >= minimumPts
}
