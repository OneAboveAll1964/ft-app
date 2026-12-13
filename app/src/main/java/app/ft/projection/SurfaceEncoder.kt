package app.ft.projection

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
import android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
import android.media.MediaFormat
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import app.ft.core.DiagLog
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * Asynchronous H.264/AVC hardware-first [MediaCodec] encoder backed by an input [Surface].
 *
 * Probes codec capabilities, builds a bounded list of startup candidates (varying profile,
 * operating-rate hint, and optional VBR/size fallbacks), and delivers codec-config buffers and
 * encoded access units on a dedicated `FT-Encoder` handler thread.
 *
 * With [allowDirectFallback], once those candidates are exhausted every AVC encoder (hardware first)
 * is configured directly even if its advertised capabilities rejected the format, relaxing to VBR,
 * baseline at a lower bitrate and an aligned size; startup then fails only after every one of those
 * real configure attempts was rejected.
 */
class SurfaceEncoder(
    width: Int,
    height: Int,
    fps: Int,
    bitrate: Int,
    private val qpFloor: Int,
    private val onConfig: (ByteArray) -> Unit,
    private val onFrame: (frame: ByteArray, keyFrame: Boolean) -> Unit,
    private val gated: Boolean = false,
    private val onTimedFrame: ((ByteArray, Boolean, Long) -> Unit)? = null,
    private val savePower: Boolean = false,
    private val constantBitrate: Boolean = false,
    private val onFailure: ((Throwable) -> Unit)? = null,
    private val startCandidateIndex: Int = 0,
    private val allowFormatCapabilityProbe: Boolean = false,
    private val allowVbrFallback: Boolean = false,
    private val alignedStreamLimit: Pair<Int, Int>? = null,
    private val framePrefixBytes: Int = 0,
    private val allowDirectFallback: Boolean = false
) {
    private val tag = "Encoder"
    private val requestedSize = width to height
    /** Actual negotiated stream width (may differ from requested if [alignedStreamLimit] fallback ran). */
    var width = width
        private set
    /** Actual negotiated stream height (may differ from requested if [alignedStreamLimit] fallback ran). */
    var height = height
        private set
    private val fps = fps.coerceIn(1, 60)
    private val bitrate = bitrate.coerceIn(300_000, 40_000_000)
    private val running = AtomicBoolean(false)
    private val asyncFailed = AtomicBoolean(false)
    private val firstKeyFrameLogged = AtomicBoolean(false)
    private val firstOutputLogged = AtomicBoolean(false)
    private val sawSps = AtomicBoolean(false)
    private val sawPps = AtomicBoolean(false)
    /** Index of the candidate configuration that succeeded in [start], or `-1` before startup. */
    @Volatile var selectedCandidateIndex: Int = -1
        private set
    /** Total number of startup candidates generated during the last [start] attempt. */
    @Volatile var candidateCount: Int = 0
        private set
    /** True once this encoder instance produced at least one encoded output frame. */
    val hasProducedOutput: Boolean get() = firstOutputLogged.get()
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var codec: MediaCodec? = null
    @Volatile private var operatingRateHintEnabled = false
    private var lateNoted = 0L
    /** Input [Surface] exposed by the active [MediaCodec] for rendering frames. */
    var surface: Surface? = null
        private set

    /**
     * Selects an AVC surface encoder, configures and starts it, and populates [surface].
     *
     * @throws IllegalStateException if no advertised, probed or (with [allowDirectFallback]) directly
     * configured H.264 encoder starts.
     */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        asyncFailed.set(false)
        firstKeyFrameLogged.set(false)
        firstOutputLogged.set(false)
        sawSps.set(false)
        sawPps.set(false)
        selectedCandidateIndex = -1
        operatingRateHintEnabled = false
        val t = HandlerThread("FT-Encoder").also { it.start() }
        thread = t
        val h = Handler(t.looper)
        handler = h
        width = requestedSize.first
        height = requestedSize.second
        val sizeCapabilities = alignedStreamLimit?.let { mutableMapOf<String, MediaCodecInfo.VideoCapabilities>() }
        var (bitrateMode, choices) = encoderChoices(sizeCapabilities)
        if (choices.isEmpty() && alignedStreamLimit != null) {
            // Try nearby alignment-compatible sizes (closest Manhattan distance first) if exact size failed.
            val sizes = sizeCapabilities.orEmpty().values.flatMap { nearbySizes(it, alignedStreamLimit) }
                .distinct().filterNot { it == requestedSize }
                .sortedBy { (w, h) -> abs(w - requestedSize.first) + abs(h - requestedSize.second) }
            for ((fallbackWidth, fallbackHeight) in sizes) {
                width = fallbackWidth
                height = fallbackHeight
                val (mode, options) = encoderChoices()
                if (options.isEmpty()) continue
                bitrateMode = mode
                choices = options
                DiagLog.i(tag, "No encoder accepted requested size; using aligned fallback size | requested=${requestedSize.first}x${requestedSize.second} selected=${width}x${height}@$fps")
                break
            }
        }
        if (bitrateMode == BITRATE_MODE_VBR && choices.isNotEmpty()) {
            DiagLog.i(tag, "CBR encoder unavailable; falling back to hardware VBR | format=${width}x${height}@$fps bitrate=$bitrate")
        }
        val modeLabel = bitrateModeLabel(bitrateMode)
        // Optional resource-planning hint; retry the same portable AVC candidate
        // without it if the vendor rejects it. Never force a guessed AVC level.
        // Keep the selected stream geometry across bounded codec startup attempts.
        val candidates = choices.flatMap { choice ->
            (if (choice.probe) listOf("minimal") else listOf("minimal", "baseline")).map { label ->
                Candidate(choice.name, label, probe = choice.probe)
            }
        }.take(MAX_CANDIDATES).flatMap { candidate ->
            // Keep the portable retry as a numbered candidate, including when
            // the hint is rejected asynchronously after configure/start return.
            (if (savePower && !candidate.probe) listOf(true, false) else listOf(false)).map { rateHint ->
                candidate.copy(rateHint = rateHint)
            }
        }
        // Direct attempts are numbered after the capability-approved ones, so they never change which
        // candidate starts first and CarDisplay's asynchronous retries can still reach them.
        val candidateSize = width to height
        val direct = if (allowDirectFallback) directAttempts(candidates, candidateSize, bitrateMode) else emptyList()
        candidateCount = candidates.size + direct.size
        for ((index, candidate) in candidates.withIndex()) {
            if (index < startCandidateIndex) continue
            val (name, label, rateHint, probe) = candidate
            val format = minimal(bitrateMode, baseline = label == "baseline").apply {
                if (rateHint) setFloat(MediaFormat.KEY_OPERATING_RATE, fps.toFloat())
            }
            val c = runCatching { MediaCodec.createByCodecName(name) }.onFailure {
                DiagLog.w(tag, "Failed to instantiate encoder; trying next candidate | codec=$name error=${it.javaClass.simpleName}")
            }.getOrNull() ?: continue
            // Guard callbacks so a failed configure/start attempt cannot trigger onFailure later.
            val attemptActive = AtomicBoolean(true)
            try {
                if (probe) DiagLog.w(tag, "Encoder reported format unsupported but passed individual checks; probing minimal format once | codec=$name format=${width}x${height}@$fps bitrate=$bitrate bitrateMode=$modeLabel")
                c.setCallback(callback(attemptActive), h)
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = c.createInputSurface()
                c.start()
                codec = c
                operatingRateHintEnabled = rateHint
                selectedCandidateIndex = index
                DiagLog.i(tag, "Encoder started and awaiting first SPS/PPS/IDR output | codec=${c.name} candidate=${index + 1}/$candidateCount format=${width}x${height}@$fps bitrate=$bitrate bitrateMode=$modeLabel profile=$label rateHint=$rateHint capabilityProbe=$probe")
                return
            } catch (t: Throwable) {
                attemptActive.set(false)
                DiagLog.w(tag, "Encoder rejected configuration; trying next candidate | codec=$name candidate=${index + 1}/$candidateCount bitrateMode=$modeLabel profile=$label rateHint=$rateHint capabilityProbe=$probe error=${t.javaClass.simpleName}")
                runCatching { surface?.release() }
                surface = null
                runCatching { c.release() }
            }
        }
        if (direct.isNotEmpty() && startCandidateIndex < candidateCount) {
            DiagLog.w(tag, "No capability-approved AVC candidate started; configuring encoders directly as last resort | requested=${requestedSize.first}x${requestedSize.second}@$fps bitrate=$bitrate constantBitrate=$constantBitrate capabilityCandidates=${candidates.size} directAttempts=${direct.size} fromCandidate=${maxOf(startCandidateIndex, candidates.size) + 1} codecs=${direct.map { it.name }.distinct().joinToString(",")}")
            for ((offset, attempt) in direct.withIndex()) {
                val index = candidates.size + offset
                if (index >= startCandidateIndex && startDirect(attempt, index, h)) return
            }
            width = candidateSize.first
            height = candidateSize.second
        }
        running.set(false)
        runCatching { thread?.quitSafely() }
        thread = null
        handler = null
        val reason = when {
            candidateCount == 0 -> "no eligible advertised capabilities"
            candidates.isEmpty() -> "direct configuration attempts exhausted"
            else -> "startup candidates exhausted"
        }
        val size = if (candidates.isEmpty()) requestedSize else width to height
        throw IllegalStateException("no H.264 encoder on this phone accepted ${size.first}x${size.second}: $reason")
    }

    private data class EncoderChoice(val name: String, val probe: Boolean = false)
    private data class Candidate(val name: String, val label: String, val rateHint: Boolean = false, val probe: Boolean = false)
    private data class DirectAttempt(
        val name: String,
        val step: String,
        val width: Int,
        val height: Int,
        val bitrate: Int,
        val bitrateMode: Int?,
        val baseline: Boolean
    )

    /** Configures and starts one last-resort [attempt]; returns false once a rejected codec has been released. */
    private fun startDirect(attempt: DirectAttempt, index: Int, h: Handler): Boolean {
        val modeLabel = bitrateModeLabel(attempt.bitrateMode)
        val profile = if (attempt.baseline) "baseline" else "minimal"
        val c = runCatching { MediaCodec.createByCodecName(attempt.name) }.onFailure {
            DiagLog.w(tag, "Failed to instantiate encoder for direct configuration; trying next fallback | codec=${attempt.name} candidate=${index + 1}/$candidateCount step=${attempt.step} error=${it.javaClass.simpleName}")
        }.getOrNull() ?: return false
        width = attempt.width
        height = attempt.height
        val attemptActive = AtomicBoolean(true)
        try {
            c.setCallback(callback(attemptActive), h)
            c.configure(minimal(attempt.bitrateMode, attempt.baseline, attempt.bitrate), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            surface = c.createInputSurface()
            c.start()
            codec = c
            operatingRateHintEnabled = false
            selectedCandidateIndex = index
            DiagLog.i(tag, "Encoder started from direct configuration and awaiting first SPS/PPS/IDR output | codec=${c.name} candidate=${index + 1}/$candidateCount step=${attempt.step} format=${width}x${height}@$fps bitrate=${attempt.bitrate} bitrateMode=$modeLabel profile=$profile")
            return true
        } catch (t: Throwable) {
            attemptActive.set(false)
            DiagLog.w(tag, "Encoder rejected direct configuration; trying next fallback | codec=${attempt.name} candidate=${index + 1}/$candidateCount step=${attempt.step} format=${width}x${height}@$fps bitrate=${attempt.bitrate} bitrateMode=$modeLabel profile=$profile error=${t.javaClass.simpleName} detail=${t.message ?: "none"}")
            runCatching { surface?.release() }
            surface = null
            runCatching { c.release() }
            return false
        }
    }

    /**
     * Lists last-resort attempts that skip every capability check: each AVC encoder once (aliases
     * collapsed, hardware first) with its [directLadder]. Attempts identical to a capability-approved
     * candidate in [tried] are left out, since that exact configuration was already tried.
     */
    private fun directAttempts(tried: List<Candidate>, triedSize: Pair<Int, Int>, triedMode: Int?): List<DirectAttempt> = runCatching {
        val infos = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
            .sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
        val canonical = infos.associate { it.name to it.canonicalName }
        fun DirectAttempt.key() = copy(name = canonical[name] ?: name, step = "")
        val triedKeys = tried.filterNot { it.rateHint }.map {
            DirectAttempt(it.name, "", triedSize.first, triedSize.second, bitrate, triedMode, it.label == "baseline").key()
        }.toSet()
        infos.distinctBy { it.canonicalName }.flatMap { directLadder(it) }.filterNot { it.key() in triedKeys }
    }.onFailure {
        DiagLog.w(tag, "Failed to prepare direct encoder fallbacks; skipping them | error=${it.javaClass.simpleName}")
    }.getOrDefault(emptyList())

    /**
     * Builds one encoder's relaxation ladder, each step keeping the previous relaxations: the
     * negotiated format, VBR instead of CBR (when allowed), baseline profile at half the bitrate
     * (capped to the codec's reported maximum), then an aligned size when [alignedStreamLimit] allows.
     */
    private fun directLadder(info: MediaCodecInfo): List<DirectAttempt> {
        val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull()
        val video = runCatching { caps?.videoCapabilities }.getOrNull()
        val cbr = runCatching { caps?.encoderCapabilities?.isBitrateModeSupported(BITRATE_MODE_CBR) }.getOrNull()
        val maxBitrate = runCatching { video?.bitrateRange?.upper }.getOrNull()
        // Skip CBR only when the codec explicitly says it lacks it and VBR is an allowed substitute.
        val modes: List<Int?> = when {
            !constantBitrate -> listOf(null)
            !allowVbrFallback -> listOf(BITRATE_MODE_CBR)
            cbr == false -> listOf(BITRATE_MODE_VBR)
            else -> listOf(BITRATE_MODE_CBR, BITRATE_MODE_VBR)
        }
        val relaxedMode = modes.last()
        val lowerBitrate = minOf(bitrate / 2, maxBitrate ?: Int.MAX_VALUE).coerceAtLeast(MIN_BITRATE)
        val (requestedWidth, requestedHeight) = requestedSize
        val aligned = alignedStreamLimit?.let { alignedSize(video, it) }
        return buildList {
            for (mode in modes) {
                val step = if (constantBitrate && mode == BITRATE_MODE_VBR) "vbr" else "negotiated"
                add(DirectAttempt(info.name, step, requestedWidth, requestedHeight, bitrate, mode, baseline = false))
            }
            add(DirectAttempt(info.name, "baseline", requestedWidth, requestedHeight, lowerBitrate, relaxedMode, baseline = true))
            if (aligned != null) {
                add(DirectAttempt(info.name, "aligned", aligned.first, aligned.second, lowerBitrate, relaxedMode, baseline = true))
            }
        }
    }

    /**
     * Returns the size closest to the requested one that the codec's reported ranges and alignment
     * allow, or the requested size rounded to 16-pixel macroblocks when the codec reports nothing
     * different; `null` if that is the requested size itself.
     */
    private fun alignedSize(video: MediaCodecInfo.VideoCapabilities?, limit: Pair<Int, Int>): Pair<Int, Int>? {
        val (requestedWidth, requestedHeight) = requestedSize
        val reported = video?.let { nearbySizes(it, limit) }.orEmpty().filterNot { it == requestedSize }
            .minByOrNull { (w, h) -> abs(w - requestedWidth) + abs(h - requestedHeight) }
        if (reported != null) return reported
        fun macroblocks(size: Int, max: Int): Int = ((size + 15) / 16 * 16).takeIf { it <= max } ?: (size / 16 * 16)
        return (macroblocks(requestedWidth, limit.first) to macroblocks(requestedHeight, limit.second))
            .takeIf { it != requestedSize && it.first > 0 && it.second > 0 }
    }

    private fun bitrateModeLabel(mode: Int?): String = when (mode) {
        BITRATE_MODE_CBR -> "CBR"
        BITRATE_MODE_VBR -> "VBR"
        else -> "default"
    }

    private fun encoderChoices(
        sizeCapabilities: MutableMap<String, MediaCodecInfo.VideoCapabilities>? = null
    ): Pair<Int?, List<EncoderChoice>> {
        val mode = if (constantBitrate) BITRATE_MODE_CBR else null
        val choices = encoders(mode, sizeCapabilities)
        return if (choices.isEmpty() && constantBitrate && allowVbrFallback) {
            BITRATE_MODE_VBR to encoders(BITRATE_MODE_VBR, sizeCapabilities)
        } else mode to choices
    }

    private fun encoders(
        bitrateMode: Int?, sizeCapabilities: MutableMap<String, MediaCodecInfo.VideoCapabilities>?
    ): List<EncoderChoice> {
        val all = runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
                .filter { it.isEncoder && it.supportedTypes.any { t -> t.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) } }
        }.getOrDefault(emptyList())
        val fits = mutableListOf<EncoderChoice>()
        val probes = mutableListOf<EncoderChoice>()
        val vbrFallback = bitrateMode == BITRATE_MODE_VBR
        val modeLabel = bitrateModeLabel(bitrateMode)
        val infos = all.sortedBy { if (it.isHardwareAccelerated) 0 else 1 }
            // During VBR fallback, deduplicate codec aliases by canonicalName to avoid retrying the same HW block.
            .distinctBy { if (vbrFallback) it.canonicalName else it.name }
        for (info in infos) {
            val caps = runCatching { info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC) }.onFailure {
                DiagLog.w(tag, "Failed to query AVC capabilities for codec; skipping | codec=${info.name} error=${it.javaClass.simpleName}")
            }.getOrNull() ?: continue
            val errors = mutableListOf<String>()
            fun <T> read(label: String, block: () -> T): T? = runCatching(block).onFailure {
                errors += "$label:${it.javaClass.simpleName}"
            }.getOrNull()
            // Evaluate independently: a size rejection must not hide CBR/format results.
            val surface = read("surface") { caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) }
            val video = read("video") { caps.videoCapabilities }
            val size = read("size") { video?.isSizeSupported(width, height) }
            val rate = read("sizeRate") { video?.areSizeAndRateSupported(width, height, fps.toDouble()) }
            val bitrateOk = read("bitrate") { video?.bitrateRange?.contains(bitrate) }
            val cbr = read("CBR") { caps.encoderCapabilities?.isBitrateModeSupported(BITRATE_MODE_CBR) }
            val vbr = read("VBR") { caps.encoderCapabilities?.isBitrateModeSupported(BITRATE_MODE_VBR) }
            val format = read("format") { caps.isFormatSupported(minimal(bitrateMode)) }
            val widthAlignment = read("widthAlignment") { video?.widthAlignment }
            val heightAlignment = read("heightAlignment") { video?.heightAlignment }
            val modeSupported = when (bitrateMode) {
                BITRATE_MODE_CBR -> cbr == true
                BITRATE_MODE_VBR -> info.isHardwareAccelerated && vbr == true
                else -> true
            }
            val suitable = surface == true && bitrateOk == true && modeSupported
            val eligible = suitable && rate == true && (!vbrFallback || size == true)
            val probe = allowFormatCapabilityProbe && info.isHardwareAccelerated && eligible && size == true && format == false
            DiagLog.i(tag, "Evaluated AVC encoder capabilities | codec=${info.name} hw=${info.isHardwareAccelerated} target=${width}x${height}@$fps bitrate=$bitrate bitrateMode=$modeLabel alignment=${widthAlignment}x$heightAlignment surface=$surface size=$size sizeRate=$rate bitrateSupported=$bitrateOk cbr=$cbr vbr=$vbr format=$format probeEligible=$probe errors=${errors.joinToString(",").ifEmpty { "none" }}")
            if (eligible && format == true) fits += EncoderChoice(info.name)
            else if (probe) probes += EncoderChoice(info.name, probe = true)
            if (sizeCapabilities != null && suitable && info.isHardwareAccelerated && video != null) {
                sizeCapabilities.putIfAbsent(info.canonicalName, video)
            }
        }
        if (fits.isEmpty()) DiagLog.w(tag, "No advertised AVC surface encoder matched target format | size=${width}x${height}@$fps bitrateKbps=${bitrate / 1000} bitrateMode=$modeLabel probeCandidates=${probes.size}")
        // A probe relaxes only the composite format check for one hardware codec.
        return fits.ifEmpty { probes.take(1) }
    }

    private fun nearbySizes(video: MediaCodecInfo.VideoCapabilities, limit: Pair<Int, Int>): List<Pair<Int, Int>> {
        fun nearby(size: Int, step: Int, range: Range<Int>, limit: Int): List<Int> {
            val min = maxOf(1, range.lower)
            val max = minOf(limit, range.upper)
            if (min > max || step !in 1..max) return emptyList()
            val target = size.coerceIn(min, max)
            val down = target / step * step
            if (down == target) return listOf(target)
            return listOf(down + step, down).filter { it in min..max }
        }
        return runCatching {
            val (requestedWidth, requestedHeight) = requestedSize
            val (maxWidth, maxHeight) = limit
            val stepX = video.widthAlignment
            val stepY = video.heightAlignment
            val widths = nearby(requestedWidth, stepX, video.supportedWidths, maxWidth)
            val heights = nearby(requestedHeight, stepY, video.supportedHeights, maxHeight)
            // The legal height can depend on the width and vice versa.
            val widthFirst = widths.flatMap { w ->
                val range = runCatching { video.getSupportedHeightsFor(w) }.getOrNull() ?: return@flatMap emptyList()
                nearby(requestedHeight, stepY, range, maxHeight).map { h -> w to h }
            }
            val heightFirst = heights.flatMap { h ->
                val range = runCatching { video.getSupportedWidthsFor(h) }.getOrNull() ?: return@flatMap emptyList()
                nearby(requestedWidth, stepX, range, maxWidth).map { w -> w to h }
            }
            widthFirst + heightFirst
        }.onFailure {
            DiagLog.w(tag, "Failed to query encoder supported size ranges; skipping fallback sizes | error=${it.javaClass.simpleName}")
        }.getOrDefault(emptyList())
    }

    private fun minimal(bitrateMode: Int?, baseline: Boolean = false, bitrate: Int = this.bitrate): MediaFormat =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            if (bitrateMode != null) setInteger(MediaFormat.KEY_BITRATE_MODE, bitrateMode)
            if (baseline) setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        }

    private fun callback(attemptActive: AtomicBoolean) = object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit

            override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
                if (!attemptActive.get()) return
                try {
                    val buf = codec.getOutputBuffer(index) ?: return
                    if (info.size <= 0) return
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val offset = if (config) 0 else framePrefixBytes
                    val frame = ByteArray(offset + info.size)
                    buf.get(frame, offset, info.size)
                    recordNals(frame, offset)
                    if (config) {
                        DiagLog.i(tag, "Encoder emitted codec config buffer | bytes=${frame.size} sps=${sawSps.get()} pps=${sawPps.get()}")
                        if (running.get() && !asyncFailed.get()) onConfig(frame)
                        return
                    }
                    if (firstOutputLogged.compareAndSet(false, true))
                        DiagLog.i(tag, "Encoder produced first output frame | bytes=${info.size} sps=${sawSps.get()} pps=${sawPps.get()}")
                    val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                    if (key && info.size >= BIG_FRAME) DiagLog.w(tag, "Encoder emitted unusually large keyframe | sizeKb=${info.size / 1024} bytes=${info.size}")
                    val drawnUs = info.presentationTimeUs
                    val late = (System.nanoTime() / 1000 - drawnUs) / 1000
                    if (drawnUs > 0 && late > 500 && late <= 60_000 && SystemClock.elapsedRealtime() - lateNoted > 5000) {
                        lateNoted = SystemClock.elapsedRealtime()
                        DiagLog.w(tag, "Encoder output lagged behind frame draw time | delayMs=$late")
                    }
                    if (running.get() && !asyncFailed.get()) {
                        onTimedFrame?.invoke(frame, key, info.presentationTimeUs) ?: onFrame(frame, key)
                        if (key && firstKeyFrameLogged.compareAndSet(false, true)) {
                            // NAL unit type 5 indicates an IDR slice.
                            val actualIdr = 5 in AvcNalScan.types(frame, offset)
                            DiagLog.i(tag, "Encoder produced first keyframe and forwarded to transport | idr=$actualIdr sps=${sawSps.get()} pps=${sawPps.get()} bytes=${info.size} ptsUs=${info.presentationTimeUs}")
                        }
                    }
                } catch (t: Throwable) {
                    if (attemptActive.get() && running.get() && asyncFailed.compareAndSet(false, true)) {
                        DiagLog.e(tag, "Encoder output callback failed; notifying projection controller | candidate=${selectedCandidateIndex + 1}/$candidateCount sps=${sawSps.get()} pps=${sawPps.get()}", t)
                        onFailure?.invoke(t)
                    }
                } finally {
                    runCatching { codec.releaseOutputBuffer(index, false) }
                }
            }

            override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
                if (!attemptActive.get()) return
                DiagLog.e(tag, "Encoder reported asynchronous codec error; retrying next candidate if available | codec=${codec.name} errorCode=${e.errorCode} recoverable=${e.isRecoverable} transient=${e.isTransient} candidate=${selectedCandidateIndex + 1}/$candidateCount", e)
                if (running.get() && asyncFailed.compareAndSet(false, true)) onFailure?.invoke(e)
            }

            override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
                if (!attemptActive.get()) return
                val out = ByteArrayOutputStream()
                listOf("csd-0", "csd-1").forEach { k ->
                    format.getByteBuffer(k)?.let { b ->
                        val d = b.duplicate()
                        val bytes = ByteArray(d.remaining())
                        d.get(bytes)
                        recordNals(bytes)
                        out.write(bytes)
                    }
                }
                if (out.size() > 0) {
                    DiagLog.i(tag, "Encoder output format provided codec config | bytes=${out.size()} sps=${sawSps.get()} pps=${sawPps.get()}")
                    if (running.get() && !asyncFailed.get()) onConfig(out.toByteArray())
                }
                DiagLog.i(tag, "Encoder output format changed | size=${format.getInteger(MediaFormat.KEY_WIDTH)}x${format.getInteger(MediaFormat.KEY_HEIGHT)}")
            }
        }

    private fun recordNals(data: ByteArray, offset: Int = 0) {
        val kinds = AvcNalScan.types(data, offset)
        // NAL type 7 = SPS, NAL type 8 = PPS.
        if (7 in kinds) sawSps.set(true)
        if (8 in kinds) sawPps.set(true)
    }

    /** Requests an immediate sync/IDR frame from the running encoder. */
    fun requestKeyframe(): Boolean {
        val c = codec ?: return false
        if (!running.get()) return false
        return runCatching {
            c.setParameters(android.os.Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            })
            true
        }.getOrElse {
            DiagLog.w(tag, "Failed to request sync keyframe from encoder | error=${it.javaClass.simpleName} detail=${it.message ?: "none"}")
            false
        }
    }

    fun setBitrate(bitrate: Int) {
        val activeCodec = codec ?: return
        handler?.post {
            if (!running.get() || codec !== activeCodec) return@post
            runCatching {
                activeCodec.setParameters(Bundle().apply {
                    putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, bitrate)
                })
            }.onFailure { DiagLog.w(tag, "Failed to update video bitrate | bitrate=$bitrate error=$it") }
        }
    }

    /** Updates [MediaFormat.KEY_OPERATING_RATE] on the encoder thread when `savePower` hint is active. */
    fun setOperatingRate(fps: Int) {
        if (!operatingRateHintEnabled) return
        val rate = fps.coerceIn(1, 60)
        val activeCodec = codec ?: return
        handler?.post {
            if (!running.get() || codec !== activeCodec || !operatingRateHintEnabled) return@post
            runCatching {
                activeCodec.setParameters(Bundle().apply {
                    putFloat(MediaFormat.KEY_OPERATING_RATE, rate.toFloat())
                })
            }.onSuccess {
                DiagLog.i(tag, "Updated encoder operating rate hint | fps=$rate")
            }.onFailure {
                DiagLog.w(tag, "Failed to apply encoder operating rate hint | fps=$rate error=${it.javaClass.simpleName} detail=${it.message ?: "none"}")
            }
        }
    }

    /** Stops and releases the active [MediaCodec], input [Surface], and encoder handler thread. */
    @Synchronized
    fun stop() {
        if (!running.getAndSet(false)) return
        val ownedCodec = codec
        val ownedSurface = surface
        codec = null
        operatingRateHintEnabled = false
        surface = null
        handler = null
        runCatching { ownedCodec?.stop() }
        runCatching { ownedCodec?.release() }
        runCatching { ownedSurface?.release() }
        runCatching { thread?.quitSafely() }
        thread = null
        DiagLog.i(tag, "Stopped encoder | candidate=${selectedCandidateIndex + 1}/$candidateCount sps=${sawSps.get()} pps=${sawPps.get()} firstKey=${firstKeyFrameLogged.get()} asyncFailure=${asyncFailed.get()}")
    }

    companion object {
        private const val BIG_FRAME = 256 * 1024
        private const val MAX_CANDIDATES = 8
        private const val MIN_BITRATE = 300_000
    }
}

/** Small pure decoder for AVC NAL headers; does not copy or retain screen data. */
internal object AvcNalScan {
    fun types(data: ByteArray, offset: Int = 0): Set<Int> {
        val found = mutableSetOf<Int>()
        var i = offset
        var annexB = false
        while (i + 3 < data.size) {
            val a = data[i].toInt() and 255
            val b = data[i + 1].toInt() and 255
            val c = data[i + 2].toInt() and 255
            val four = i + 3 < data.size && c == 0 && (data[i + 3].toInt() and 255) == 1
            if (a == 0 && b == 0 && (c == 1 || four)) {
                val pos = i + if (four) 4 else 3
                if (pos < data.size) found += data[pos].toInt() and 31
                annexB = true
                i = pos
            } else i++
        }
        if (annexB) return found
        // Some AVC encoders return length-prefixed access units instead.
        i = offset
        while (i + 4 < data.size) {
            val size = ((data[i].toInt() and 255) shl 24) or
                ((data[i + 1].toInt() and 255) shl 16) or
                ((data[i + 2].toInt() and 255) shl 8) or (data[i + 3].toInt() and 255)
            if (size <= 0 || size > data.size - i - 4) break
            found += data[i + 4].toInt() and 31
            i += 4 + size
        }
        if (found.isEmpty() && offset < data.size && (data[offset].toInt() and 31) in 1..12)
            found += data[offset].toInt() and 31
        return found
    }
}
