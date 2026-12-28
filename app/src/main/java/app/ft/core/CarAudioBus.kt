package app.ft.core

import java.util.ArrayDeque

/**
 * Central PCM audio router and mixer feeding the car projection link.
 *
 * Accepts 16-bit signed PCM across multiple logical lanes (phone capture, local player, AA media,
 * navigation speech, and system prompts), resamples to 48 kHz stereo (`RATE`), handles music
 * ducking/blending vs. a dedicated car [Voice] channel, and forwards frames to [sink].
 */
object CarAudioBus {
    /** Captured phone playback audio lane. */
    const val LANE_PHONE = 0
    /** FT's built-in car media player lane. */
    const val LANE_PLAYER = 1
    /** Android Auto main media stream lane. */
    const val LANE_MEDIA = 4
    /** Navigation / voice assistant guidance lane. */
    const val LANE_SPEECH = 5
    /** Android Auto system sound effects / chimes lane. */
    const val LANE_SYSTEM = 6
    /** Mix navigation prompts directly into the music stream while ducking music. */
    const val GUIDANCE_IN_STEP = 0
    /** Route guidance to [voice] and duck the music stream while guidance is active. */
    const val GUIDANCE_DIP = 1
    /** Route guidance to [voice] without altering the music stream's gain. */
    const val GUIDANCE_UNTOUCHED = 2

    /** Dedicated head-unit voice/TTS output channel separate from the main music stream. */
    interface Voice {
        /** Opens or configures the voice channel for [rate] Hz and [channels]. */
        fun begin(rate: Int, channels: Int)
        /** Sends a chunk of 16-bit PCM voice audio. */
        fun data(pcm: ByteArray)
        /** Signals the end of the current voice utterance. */
        fun end()
    }

    // Car projection output format: 48 kHz, stereo, 16-bit little-endian (4 bytes/frame).
    private const val RATE = 48000
    private const val REAL_TIME = RATE * 4
    private const val MAIN_ALIVE_NS = 400_000_000L
    private const val MUSIC_HEARD_NS = 2_000_000_000L
    private const val HOLD_CAP = REAL_TIME
    // Hold 150 ms of blended prompt before mixing/ducking so transient silence or jitter doesn't stutter.
    private const val PRIME_BYTES = REAL_TIME * 15 / 100
    private const val PRIME_NS = 150_000_000L
    private const val VOICE_IDLE_NS = 1_500_000_000L
    private const val PHONE_QUIET_NS = 750_000_000L
    private const val SILENT = 300
    private const val VOICE_TARGET = 29000
    private const val BLEND_TARGET = 20000
    private const val VOICE_MAX_GAIN = 4f
    private const val DUCK_LEVEL = 0.35f
    private const val DUCK_DOWN_FRAMES = RATE * 8 / 100
    private const val DUCK_UP_FRAMES = RATE * 40 / 100

    private val lock = Any()
    private var sent = 0L
    private var dropped = 0L
    private val perLane = HashMap<Int, Long>()
    private var reported = System.nanoTime()
    private val waiting = ArrayDeque<ByteArray>()
    private var held = 0
    private var offset = 0
    private var mainAt = 0L
    private var heardAt = 0L
    private var ownAt = 0L
    private var shadowed = 0L
    private var phoneLoudAt = 0L
    private var phoneQuiet = 0L
    private var voiceOpen = false
    private var voiceLane = -1
    private var voiceLoudAt = 0L
    private var voiceGain = 1f
    private var voiceSent = 0L
    private var speaking = false
    private var blending = false
    private var blendLane = -1
    private var blendStartAt = 0L
    private var blendLoudAt = 0L
    private var blendGain = 1f
    private var primed = true
    private var voiceInMusic = false
    private var duckGain = 1f
    private var mainTurn = 1f
    private var voiceTurn = 1f
    private var mainTurnAt = 0L
    private var voiceTurnAt = 0L
    private var mixedIn = 0L
    private val recentLevels = ArrayDeque<DoubleArray>()
    private var recentBytes = 0
    private var measuring = false
    private var beforeSq = 0.0
    private var beforeN = 0.0
    private var promptSq = 0.0
    private var promptN = 0.0
    private var promptSkip = 0

    /** Whether secondary audio (speech/system) is mixed into active music when no [voice] channel is used. */
    @Volatile
    var mixTogether = true

    /** Guidance handling mode: [GUIDANCE_IN_STEP], [GUIDANCE_DIP], or [GUIDANCE_UNTOUCHED]. */
    @Volatile
    var guidance = GUIDANCE_UNTOUCHED

    /** Master output gain multiplier in `[0f, 1f]`, smoothly ramped across samples. */
    @Volatile
    var soundLevel = 1f

    /** Optional dedicated voice-channel sink for guidance audio. */
    @Volatile
    var voice: Voice? = null

    /** True while an HFP phone call is active; suppresses and closes guidance/blended prompts. */
    @Volatile
    var inCall = false
        set(value) {
            if (field == value) return
            field = value
            if (value) synchronized(lock) {
                if (voiceOpen) closeVoice()
                if (blending) finishBlend()
                waiting.clear()
                held = 0
                offset = 0
                speaking = false
            }
        }

    @Volatile
    private var out: ((ByteArray) -> Unit)? = null

    /**
     * Consumer for mixed 48 kHz stereo PCM16 packets.
     *
     * Assigning a new sink (or `null` on disconnect) resets all lane buffers, ducking state, and timers.
     */
    var sink: ((ByteArray) -> Unit)?
        get() = out
        set(value) {
            out = value
            synchronized(lock) {
                perLane.clear()
                waiting.clear()
                held = 0
                offset = 0
                mainAt = 0
                heardAt = 0
                ownAt = 0
                phoneLoudAt = 0
                voiceOpen = false
                voiceLane = -1
                speaking = false
                blending = false
                blendLane = -1
                primed = true
                voiceInMusic = false
                duckGain = 1f
                mainTurnAt = 0
                voiceTurnAt = 0
                recentLevels.clear()
                recentBytes = 0
                measuring = false
            }
        }

    /** Optional callback notified with a reason string when a music lane stops. */
    @Volatile var onBreak: ((String) -> Unit)? = null
    @Volatile var onTrackChanged: (() -> Unit)? = null

    /** True when an output [sink] is attached. */
    val open: Boolean get() = out != null

    /** Resets accounting for [lane] and closes/flushes any active speech/system prompt state. */
    fun clear(lane: Int) {
        synchronized(lock) { perLane.remove(lane) }
        if (lane == LANE_SPEECH || lane == LANE_SYSTEM) {
            end(lane)
            synchronized(lock) {
                if (!blending) {
                    waiting.clear()
                    held = 0
                    offset = 0
                }
            }
        }
    }

    /** Marks [lane] as actively starting (currently tracks [LANE_SPEECH] priority over [LANE_SYSTEM]). */
    fun begin(lane: Int) {
        if (lane == LANE_SPEECH) synchronized(lock) { speaking = true }
    }

    /** Marks [lane] as finished, closing any open [voice] session or blended prompt for that lane. */
    fun end(lane: Int) {
        if (lane == LANE_MEDIA || lane == LANE_PLAYER) onBreak?.invoke("the music stopping")
        synchronized(lock) {
            if (lane == LANE_SPEECH) speaking = false
            if (blending && blendLane == lane) finishBlend()
            if (!voiceOpen || voiceLane != lane) return
            closeVoice()
        }
    }

    /** Periodically closes idle voice or blended prompt sessions that went silent without an explicit [end]. */
    fun tick() {
        synchronized(lock) {
            val now = System.nanoTime()
            if (voiceOpen && now - voiceLoudAt > VOICE_IDLE_NS) closeVoice()
            if (blending && now - blendLoudAt > VOICE_IDLE_NS) finishBlend()
        }
    }

    private fun closeVoice() {
        voiceOpen = false
        voiceLane = -1
        runCatching { voice?.end() }
        if (!blending) endMeasure()
    }

    private fun finishBlend() {
        blending = false
        blendLane = -1
        primed = true
        if (!voiceOpen) endMeasure()
    }

    private fun startMeasure() {
        if (measuring || System.nanoTime() - mainAt > MAIN_ALIVE_NS) return
        measuring = true
        beforeSq = recentLevels.sumOf { it[0] }
        beforeN = recentLevels.sumOf { it[1] }
        promptSq = 0.0
        promptN = 0.0
        promptSkip = REAL_TIME / 4
    }

    private fun endMeasure() {
        if (!measuring) return
        measuring = false
        if (beforeN <= 0 || promptN <= 0) return
        val before = Math.sqrt(beforeSq / beforeN)
        if (before < SILENT) return
        val during = Math.sqrt(promptSq / promptN)
        val db = 20 * Math.log10(maxOf(during, 1.0) / before)
        val deltaDb = "%+.1f dB".format(java.util.Locale.US, db)
        val rawDb = "%.1f".format(java.util.Locale.US, db)
        DiagLog.i("Audio", "Measured incoming music level during guidance ($deltaDb vs pre-prompt baseline) | deltaDb=$rawDb beforeRms=${before.toInt()} duringRms=${during.toInt()}")
    }

    private fun level(pcm: ByteArray) {
        var sq = 0.0
        var i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toDouble()
            sq += v * v
            i += 2
        }
        val n = (pcm.size / 2).toDouble()
        if (measuring) {
            if (promptSkip > 0) promptSkip -= pcm.size
            else {
                promptSq += sq
                promptN += n
            }
            return
        }
        recentLevels.addLast(doubleArrayOf(sq, n, pcm.size.toDouble()))
        recentBytes += pcm.size
        while (recentBytes > REAL_TIME && recentLevels.size > 1) recentBytes -= recentLevels.removeFirst()[2].toInt()
    }

    /** Returns a human-readable summary of whether music is currently being sent and its RMS level. */
    fun describe(): String = synchronized(lock) {
        val now = System.nanoTime()
        if (mainAt == 0L || now - mainAt > MAIN_ALIVE_NS) return "FT is sending no music to the car"
        val sq = recentLevels.sumOf { it[0] }
        val n = recentLevels.sumOf { it[1] }
        val rms = if (n > 0) Math.sqrt(sq / n) else 0.0
        "FT is sending music to the car at ${(mainTurn * 100).toInt()}% of level ${rms.toInt()}"
    }

    /**
     * Submits a PCM16 audio chunk on [lane] at [rate] Hz and [channels].
     *
     * Main media lanes are resampled and written directly via [write]. Speech/system lanes are
     * either blended into active music (when [guidance] is [GUIDANCE_IN_STEP] or [voice] is null)
     * or forwarded to [voice] with automatic gain normalization.
     */
    fun play(lane: Int, pcm: ByteArray, rate: Int, channels: Int) {
        if (pcm.isEmpty() || out == null) return
        if (lane != LANE_SPEECH && lane != LANE_SYSTEM) {
            write(lane, toCarFormat(pcm, rate, channels))
            return
        }
        val v = voice
        val now = System.nanoTime()
        val top = peak(pcm)
        val loud = top > SILENT
        var mix: ByteArray? = null
        var started = false
        var startedGain = 1f
        synchronized(lock) {
            if (inCall) {
                perLane[lane] = (perLane[lane] ?: 0L) + pcm.size
                if (voiceOpen) closeVoice()
                if (blending) finishBlend()
                return
            }
            if (!blending && !voiceOpen) {
                val musicOn = now - mainAt < MAIN_ALIVE_NS && now - heardAt < MUSIC_HEARD_NS
                if (v == null || (guidance == GUIDANCE_IN_STEP && musicOn)) {
                    // Wait for an audible sample before entering blend mode and ducking music.
                    if (!loud) {
                        perLane[lane] = (perLane[lane] ?: 0L) + pcm.size
                        return
                    }
                    blending = true
                    blendLane = lane
                    blendStartAt = now
                    blendLoudAt = now
                    blendGain = gainFor(top, BLEND_TARGET)
                    startedGain = blendGain
                    primed = false
                    started = true
                    startMeasure()
                }
            }
            if (blending) {
                // Navigation speech takes precedence over system chimes while speaking.
                if (lane == LANE_SYSTEM && speaking && blendLane == LANE_SPEECH) {
                    perLane[lane] = (perLane[lane] ?: 0L) + pcm.size
                    return
                }
                if (loud) blendLoudAt = now
                if (!started) {
                    val want = gainFor(top, BLEND_TARGET)
                    // Drop gain immediately to prevent clipping, but recover upward gradually.
                    blendGain = if (want < blendGain) want else blendGain + (want - blendGain) * 0.1f
                }
                mix = toCarFormat(if (blendGain > 1.01f) louder(pcm, blendGain) else pcm, rate, channels)
            }
        }
        if (started) {
            val laneLabel = laneName(lane)
            DiagLog.i("Audio", "Blending $laneLabel prompt into music and ducking music gain | lane=$laneLabel laneId=$lane initialGain=${"%.2f".format(java.util.Locale.US, startedGain)}")
        }
        val m = mix
        if (m != null) {
            write(lane, m)
            return
        }
        if (v != null) speak(v, lane, pcm, rate, channels)
    }

    private fun gainFor(top: Int, target: Int) = (target.toFloat() / maxOf(top, 1)).coerceIn(1f, VOICE_MAX_GAIN)

    private fun speak(v: Voice, lane: Int, pcm: ByteArray, rate: Int, channels: Int) {
        val now = System.nanoTime()
        val top = peak(pcm)
        val loud = top > SILENT
        synchronized(lock) {
            perLane[lane] = (perLane[lane] ?: 0L) + pcm.size
            if (inCall) {
                if (voiceOpen) closeVoice()
                return
            }
            if (lane == LANE_SYSTEM && speaking && voiceLane == LANE_SPEECH) return
            if (loud) voiceLoudAt = now
            val want = gainFor(top, VOICE_TARGET)
            if (!voiceOpen) {
                if (!loud) return
                voiceOpen = true
                voiceGain = want
                startMeasure()
                runCatching { v.begin(rate, channels) }
            } else if (now - voiceLoudAt > VOICE_IDLE_NS) {
                closeVoice()
                return
            } else {
                voiceGain = if (want < voiceGain) want else voiceGain + (want - voiceGain) * 0.1f
            }
            voiceLane = lane
            voiceSent += pcm.size
            runCatching { v.data(turned(if (voiceGain > 1.01f) louder(pcm, voiceGain) else pcm, true, rate, channels)) }
        }
        report(now)
    }

    private fun louder(pcm: ByteArray, gain: Float): ByteArray {
        val out = ByteArray(pcm.size)
        var i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val s = (v * gain).toInt().coerceIn(-32768, 32767)
            out[i] = (s and 0xFF).toByte()
            out[i + 1] = ((s shr 8) and 0xFF).toByte()
            i += 2
        }
        return out
    }

    private fun turned(pcm: ByteArray, voice: Boolean, rate: Int, channels: Int): ByteArray {
        val target = soundLevel.coerceIn(0f, 1f)
        val now = System.nanoTime()
        val fresh = now - (if (voice) voiceTurnAt else mainTurnAt) > MAIN_ALIVE_NS
        if (voice) voiceTurnAt = now else mainTurnAt = now
        var g = if (fresh) target else if (voice) voiceTurn else mainTurn
        if (g == 1f && target == 1f) {
            if (voice) voiceTurn = g else mainTurn = g
            return pcm
        }
        val step = 1f / maxOf(1, rate * channels.coerceAtLeast(1) * 35 / 100)
        val out = pcm.copyOf()
        var i = 0
        while (i + 1 < out.size) {
            if (g != target) g = if (g > target) maxOf(target, g - step) else minOf(target, g + step)
            val v = ((out[i + 1].toInt() shl 8) or (out[i].toInt() and 0xFF)).toShort().toInt()
            val t = (v * g).toInt()
            out[i] = (t and 0xFF).toByte()
            out[i + 1] = ((t shr 8) and 0xFF).toByte()
            i += 2
        }
        if (voice) voiceTurn = g else mainTurn = g
        return out
    }

    private fun duck(media: ByteArray): ByteArray {
        if (voiceInMusic && !blending && held == 0) voiceInMusic = false
        val target = if (voiceInMusic || (guidance == GUIDANCE_DIP && voiceOpen)) DUCK_LEVEL else 1f
        if (duckGain == 1f && target == 1f) return media
        val down = (1f - DUCK_LEVEL) / DUCK_DOWN_FRAMES
        val up = (1f - DUCK_LEVEL) / DUCK_UP_FRAMES
        val out = media.copyOf()
        var i = 0
        while (i + 3 < out.size) {
            duckGain = if (duckGain > target) maxOf(target, duckGain - down) else minOf(target, duckGain + up)
            for (j in 0..2 step 2) {
                val v = ((out[i + j + 1].toInt() shl 8) or (out[i + j].toInt() and 0xFF)).toShort().toInt()
                val s = (v * duckGain).toInt()
                out[i + j] = (s and 0xFF).toByte()
                out[i + j + 1] = ((s shr 8) and 0xFF).toByte()
            }
            i += 4
        }
        return out
    }

    private fun peak(pcm: ByteArray): Int {
        var top = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val v = ((pcm[i + 1].toInt() shl 8) or (pcm[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (v < 0) -v else v
            if (a > top) top = a
            i += 2
        }
        return top
    }

    /**
     * Enqueues or mixes a 48 kHz stereo PCM16 packet for [lane] and dispatches output packets to [sink].
     *
     * All mixing and ducking state is updated under [lock], while [sink] invocation and logging
     * happen outside [lock] to avoid blocking other audio producers.
     */
    fun write(lane: Int, data: ByteArray) {
        val target = out ?: return
        // Every packet contains PCM16 stereo frames. Ignore an incomplete trailing frame,
        // just as the resampler does, so it cannot shift the next packet's samples.
        val size = data.size - data.size % 4
        if (size == 0) return
        val pcm = if (size == data.size) data else data.copyOf(size)
        val now = System.nanoTime()
        val main = lane == LANE_MEDIA || lane == LANE_PLAYER || lane == LANE_PHONE
        val audible = main && peak(pcm) > SILENT
        val send = ArrayList<ByteArray>(3)
        synchronized(lock) {
            perLane[lane] = (perLane[lane] ?: 0L) + pcm.size
            // Suppress phone audio capture while FT's own media/player lanes are actively streaming.
            if (lane == LANE_PHONE && ownAt != 0L && now - ownAt < MAIN_ALIVE_NS) {
                shadowed += pcm.size
                return
            }
            // Gate prolonged silence on phone audio capture so idle capture doesn't hold the bus open.
            if (lane == LANE_PHONE) {
                if (audible) phoneLoudAt = now
                else if (phoneLoudAt == 0L || now - phoneLoudAt > PHONE_QUIET_NS) {
                    phoneQuiet += pcm.size
                    return
                }
            }
            if (blending && now - blendLoudAt > VOICE_IDLE_NS) finishBlend()
            // If the main music stream stopped, flush any queued guidance packets directly.
            if (held > 0 && now - mainAt >= MAIN_ALIVE_NS) {
                while (true) {
                    val first = waiting.pollFirst() ?: break
                    send.add(if (offset > 0) first.copyOfRange(offset, first.size) else first)
                    offset = 0
                }
                held = 0
            }
            if (main) {
                mainAt = now
                if (audible) heardAt = now
                if (lane != LANE_PHONE) ownAt = now
                level(pcm)
                if (!primed && (held >= PRIME_BYTES || now - blendStartAt >= PRIME_NS)) primed = true
                if (primed && blending && held > 0) voiceInMusic = true
                send.add(blend(duck(pcm)))
            } else if (mixTogether && now - mainAt < MAIN_ALIVE_NS) {
                hold(pcm)
                mixedIn += pcm.size
            } else {
                send.add(pcm)
            }
            for (k in send.indices) send[k] = turned(send[k], false, RATE, 2)
            send.forEach { sent += it.size }
        }
        send.forEach { runCatching { target(it) } }
        report(now)
    }

    private fun hold(pcm: ByteArray) {
        waiting.addLast(pcm)
        held += pcm.size
        while (held > HOLD_CAP) {
            val first = waiting.pollFirst() ?: break
            val gone = first.size - offset
            offset = 0
            held -= gone
            dropped += gone
        }
    }

    private fun blend(media: ByteArray): ByteArray {
        if (held == 0 || !primed) return media
        val out = media.copyOf()
        var at = 0
        while (at + 1 < out.size && held > 0) {
            val first = waiting.peekFirst() ?: break
            val take = minOf(first.size - offset, out.size - at)
            var i = 0
            while (i + 1 < take) {
                val a = ((out[at + i + 1].toInt() shl 8) or (out[at + i].toInt() and 0xFF)).toShort()
                val b = ((first[offset + i + 1].toInt() shl 8) or (first[offset + i].toInt() and 0xFF)).toShort()
                val sum = (a + b).coerceIn(-32768, 32767)
                out[at + i] = (sum and 0xFF).toByte()
                out[at + i + 1] = ((sum shr 8) and 0xFF).toByte()
                i += 2
            }
            at += take
            offset += take
            held -= take
            if (offset >= first.size) {
                waiting.pollFirst()
                offset = 0
            }
        }
        return out
    }

    private fun laneName(id: Int) = when (id) {
        LANE_PHONE -> "phone"
        LANE_PLAYER -> "player"
        LANE_MEDIA -> "media"
        LANE_SPEECH -> "guidance"
        LANE_SYSTEM -> "system"
        else -> "lane$id"
    }

    private fun report(now: Long) {
        val line: String
        synchronized(lock) {
            if (now - reported < 5_000_000_000L) return
            val secs = (now - reported) / 1_000_000_000.0
            reported = now
            val sentBps = (sent / secs).toInt()
            val droppedBps = (dropped / secs).toInt()
            val lanes = perLane.entries.joinToString(" ") { "${laneName(it.key)}Bps=${(it.value / secs).toInt()}" }
            val extra = buildList {
                add("sentBps=$sentBps")
                add("targetBps=$REAL_TIME")
                add("droppedBps=$droppedBps")
                if (voiceSent > 0) add("voiceBps=${(voiceSent / secs).toInt()}")
                if (mixedIn > 0) add("mixedBps=${(mixedIn / secs).toInt()}")
                if (shadowed > 0) add("phoneSuppressedBps=${(shadowed / secs).toInt()}")
                if (phoneQuiet > 0) add("phoneSilenceGatedBps=${(phoneQuiet / secs).toInt()}")
                if (lanes.isNotEmpty()) add(lanes)
            }.joinToString(" ")
            val droppedNote = if (droppedBps > 0) " ($droppedBps B/s dropped)" else ""
            line = "Audio bus streaming $sentBps of $REAL_TIME B/s to car$droppedNote | $extra"
            sent = 0
            dropped = 0
            shadowed = 0
            phoneQuiet = 0
            voiceSent = 0
            mixedIn = 0
            perLane.clear()
        }
        DiagLog.i("Audio", line)
    }

    /**
     * Converts 16-bit little-endian [pcm] from [rate] Hz and [channels] to 48 kHz stereo.
     *
     * Uses fast sample duplication for integer divisors of 48 kHz (e.g. 16 kHz, 24 kHz)
     * and linear interpolation otherwise (e.g. 44.1 kHz).
     */
    fun toCarFormat(pcm: ByteArray, rate: Int, channels: Int): ByteArray {
        if (rate == RATE && channels == 2) {
            val size = pcm.size - pcm.size % 4
            return if (size == pcm.size) pcm else pcm.copyOf(size)
        }
        val ch = channels.coerceAtLeast(1)
        val r = rate.coerceAtLeast(1)
        val frames = pcm.size / (2 * ch)
        if (frames == 0) return ByteArray(0)
        if (RATE % r == 0) {
            val step = RATE / r
            val result = ByteArray(frames * step * 4)
            var o = 0
            for (f in 0 until frames) {
                val base = f * 2 * ch
                val lo = pcm[base]
                val hi = pcm[base + 1]
                val ro = if (ch > 1) pcm[base + 2] else lo
                val rh = if (ch > 1) pcm[base + 3] else hi
                for (k in 0 until step) {
                    result[o++] = lo
                    result[o++] = hi
                    result[o++] = ro
                    result[o++] = rh
                }
            }
            return result
        }
        val outFrames = (frames.toLong() * RATE / r).toInt()
        val result = ByteArray(outFrames * 4)
        for (o in 0 until outFrames) {
            val pos = o.toDouble() * r / RATE
            val i = pos.toInt().coerceAtMost(frames - 1)
            val j = (i + 1).coerceAtMost(frames - 1)
            val frac = pos - i
            val left = mixAt(pcm, i, j, 0, ch, frac)
            val right = if (ch > 1) mixAt(pcm, i, j, 1, ch, frac) else left
            result[o * 4] = (left and 0xFF).toByte()
            result[o * 4 + 1] = ((left shr 8) and 0xFF).toByte()
            result[o * 4 + 2] = (right and 0xFF).toByte()
            result[o * 4 + 3] = ((right shr 8) and 0xFF).toByte()
        }
        return result
    }

    private fun mixAt(pcm: ByteArray, i: Int, j: Int, c: Int, ch: Int, frac: Double): Int {
        val a = sample(pcm, (i * ch + c) * 2)
        val b = sample(pcm, (j * ch + c) * 2)
        return (a + (b - a) * frac).toInt().coerceIn(-32768, 32767)
    }

    private fun sample(pcm: ByteArray, at: Int): Int = ((pcm[at + 1].toInt() shl 8) or (pcm[at].toInt() and 0xFF)).toShort().toInt()
}
