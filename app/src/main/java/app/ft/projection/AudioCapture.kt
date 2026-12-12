package app.ft.projection

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import app.ft.core.DiagLog
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Captures system playback audio via Android's [AudioPlaybackCaptureConfiguration] and delivers
 * 48 kHz 16-bit stereo PCM chunks to [onPcm].
 */
class AudioCapture internal constructor(
    private val createRecord: (MediaProjection) -> AudioRecord,
    private val onPcm: (ByteArray) -> Unit,
    private val pauseAfterEmptyRead: () -> Unit = { Thread.sleep(10) }
) {
    constructor(onPcm: (ByteArray) -> Unit) : this(::buildRecord, onPcm)

    private val tag = "Audio"
    /** Wraps an [AudioRecord] instance so stop/release runs at most once. */
    private class Capture(val record: AudioRecord) {
        @Volatile var stopping = false
        private val released = AtomicBoolean(false)
        fun close() {
            if (!released.compareAndSet(false, true)) return
            runCatching { record.stop() }
            runCatching { record.release() }
        }
    }
    @Volatile private var capture: Capture? = null
    /** Whether playback capture is currently active. */
    val active: Boolean get() = capture != null
    /** [android.os.SystemClock.elapsedRealtime] timestamp when the current capture started. */
    @Volatile var startedAt = 0L; private set
    /** [android.os.SystemClock.elapsedRealtime] timestamp of the most recent non-silent audio block. */
    @Volatile var lastLoudAt = 0L; private set

    /**
     * Starts capturing playback audio from [projection], replacing any existing capture session.
     * Returns `true` if recording started successfully.
     */
    @Synchronized
    fun start(projection: MediaProjection): Boolean {
        stop()
        var owner: Capture? = null
        return try {
            val next = Capture(createRecord(projection))
            owner = next
            next.record.startRecording()
            startedAt = android.os.SystemClock.elapsedRealtime()
            lastLoudAt = startedAt
            capture = next
            Thread { read(next) }.apply { isDaemon = true; start() }
            DiagLog.i(tag, "Started system playback audio capture for car | sampleRateHz=48000 channels=2 bitsPerSample=16")
            true
        } catch (t: Throwable) {
            if (capture === owner) capture = null
            owner?.close()
            DiagLog.e(tag, "Failed to start system playback audio capture", t)
            false
        }
    }

    private fun read(owner: Capture) {
        try {
            val buf = ByteArray(3840)
            var blocks = 0L
            var peak = 0
            var lastSilent: Boolean? = null
            while (capture === owner && !owner.stopping) {
                val n = owner.record.read(buf, 0, buf.size)
                if (n < 0) {
                    val errorName = when (n) {
                        AudioRecord.ERROR_INVALID_OPERATION -> "ERROR_INVALID_OPERATION"
                        AudioRecord.ERROR_BAD_VALUE -> "ERROR_BAD_VALUE"
                        AudioRecord.ERROR_DEAD_OBJECT -> "ERROR_DEAD_OBJECT"
                        AudioRecord.ERROR -> "ERROR"
                        else -> "unknown"
                    }
                    DiagLog.w(tag, "Audio capture read returned error, stopping capture loop | result=$n ($errorName)")
                    break
                }
                // A zero-byte native read can return immediately. Bound retries
                // without sending silence or holding the capture/stop monitor.
                if (n == 0) {
                    if (capture !== owner) break
                    pauseAfterEmptyRead()
                    continue
                }
                // Serialize publication with stop: a late native read must not send
                // PCM or update the new capture's activity timestamps.
                synchronized(this) {
                    if (capture !== owner || owner.stopping) return
                    var loudest = 0
                    var i = 0
                    while (i + 1 < n) {
                        val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toInt()
                        loudest = maxOf(loudest, kotlin.math.abs(sample))
                        i += 2
                    }
                    peak = maxOf(peak, loudest)
                    if (loudest > 300) lastLoudAt = android.os.SystemClock.elapsedRealtime()
                    blocks++
                    if (blocks % 250 == 0L) {
                        val silent = peak < 40
                        val state = if (silent) "silent" else "active"
                        val text = "Captured playback audio for car ($state) | peak=$peak/32767 blocks=$blocks"
                        if (lastSilent != silent) DiagLog.i(tag, text) else DiagLog.d(tag, text)
                        lastSilent = silent
                        peak = 0
                    }
                    onPcm(buf.copyOf(n))
                }
            }
        } catch (t: Exception) {
            DiagLog.e(tag, "Audio capture read thread crashed, stopping capture", t)
        } finally {
            synchronized(this) {
                if (capture === owner) {
                    capture = null
                    owner.close()
                }
            }
        }
    }

    /** Stops and releases the active [AudioRecord] capture, if any. */
    fun stop() {
        // A busy reader can reacquire the monitor before a waiting stop caller.
        // Signal this session first, then wait for its in-flight callback.
        capture?.stopping = true
        synchronized(this) {
            val previous = capture ?: return
            capture = null
            previous.close()
            DiagLog.i(tag, "Stopped system playback audio capture")
        }
    }

    companion object {
        /**
         * Android 10+ third-party playback capture permits only MEDIA, GAME and
         * UNKNOWN. NAVIGATION_GUIDANCE (12) is not capturable even when requested
         * through addMatchingUsage; app/track capture policy can further deny it.
         * Keep this explicit allowlist independent of AA's own speech channel.
         * AOSP android12-release AudioPlaybackCaptureConfiguration.java.
         */
        internal val capturableUsages: List<Int> = listOf(
            AudioAttributes.USAGE_MEDIA,
            AudioAttributes.USAGE_GAME,
            AudioAttributes.USAGE_UNKNOWN
        )

        private fun buildRecord(projection: MediaProjection): AudioRecord {
            val builder = AudioPlaybackCaptureConfiguration.Builder(projection)
            capturableUsages.forEach(builder::addMatchingUsage)
            val config = builder.build()
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(48000)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val min = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            return AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(config)
                .setAudioFormat(format)
                .setBufferSizeInBytes(maxOf(min, 16384))
                .build()
        }
    }
}
