package id.homebase.agent

import kotlin.math.max

const val SEGMENT_RATE = 16_000
const val SEGMENT_FRAME_MS = 20
const val SEGMENT_START_FRAMES = 3
const val SEGMENT_END_SILENCE_MS = 700
const val SEGMENT_MIN_MS = 400
const val SEGMENT_MAX_MS = 20_000
private const val CALIBRATION_FRAMES = 5
private const val CALIBRATION_CEILING = 0.03
private const val FLOOR_MAX = 0.02
private const val FLOOR_MIN = 0.001
private const val FLOOR_RISE_RATE = 0.005
private const val FLOOR_FALL_RATE = 0.05
private const val FLOOR_TRACK_RATIO = 2.0
private const val THRESHOLD_FACTOR = 3.0
private const val THRESHOLD_MIN = 0.01

class Utterance(val pcm16k: ShortArray, val startMs: Long, val endMs: Long) {
    val durationMs get() = endMs - startMs
}

sealed interface SegmentEvent {
    class Onset(val atMs: Long) : SegmentEvent
    class Done(val utterance: Utterance) : SegmentEvent
    // a mid-thought pause: PAUSE_MS of silence that smart-turn scored as not complete; speechMs = the utterance's speech so far
    class Pause(val atMs: Long, val speechMs: Long) : SegmentEvent
    // speech again after a Pause, in the same utterance
    data object Resume : SegmentEvent
}

fun interface AudioSegmenter {
    fun feed(chunk: ShortArray): List<SegmentEvent>
    // between an onset and its end (or its drop as too short)
    val inSpeech: Boolean get() = false
}

/** The fixed rule: energy onset after 60 ms, end after 700 ms of silence. Used when the turn models are not loaded. */
class Segmenter(private val inputRate: Int = CALL_SAMPLE_RATE, private val channels: Int = 1) : AudioSegmenter {
    init {
        require(inputRate % SEGMENT_RATE == 0 && channels >= 1) { "input rate $inputRate must be a multiple of $SEGMENT_RATE" }
    }

    private val ratio = inputRate / SEGMENT_RATE
    private val frameSamples = SEGMENT_RATE / 1000 * SEGMENT_FRAME_MS
    private val endFrames = SEGMENT_END_SILENCE_MS / SEGMENT_FRAME_MS
    private val maxFrames = SEGMENT_MAX_MS / SEGMENT_FRAME_MS
    private val minFrames = SEGMENT_MIN_MS / SEGMENT_FRAME_MS

    private var carry = ShortArray(0)
    private var frameIndex = 0L
    private var floor = FLOOR_MIN
    private val calibration = ArrayList<Double>()

    private var speaking = false
    override val inSpeech get() = speaking
    private var pendingVoiced = 0
    private var silentRun = 0
    private var startFrame = 0L
    private val pending = ArrayList<ShortArray>()
    private val body = ArrayList<ShortArray>()
    private var bodyFramesToLastVoiced = 0

    override fun feed(chunk: ShortArray): List<SegmentEvent> {
        val mono = downsample(chunk)
        val all = if (carry.isEmpty()) mono else carry + mono
        val events = ArrayList<SegmentEvent>()
        var offset = 0
        while (all.size - offset >= frameSamples) {
            frame(all.copyOfRange(offset, offset + frameSamples), events)
            offset += frameSamples
        }
        carry = all.copyOfRange(offset, all.size)
        return events
    }

    private fun downsample(chunk: ShortArray): ShortArray {
        val frames = chunk.size / channels
        val outLen = frames / ratio
        val out = ShortArray(outLen)
        for (i in 0 until outLen) {
            var sum = 0L
            for (j in 0 until ratio) for (c in 0 until channels) sum += chunk[(i * ratio + j) * channels + c]
            out[i] = (sum / (ratio * channels)).toShort()
        }
        return out
    }

    private fun frame(samples: ShortArray, events: MutableList<SegmentEvent>) {
        val level = rms(samples)
        val index = frameIndex++
        if (calibration.size < CALIBRATION_FRAMES && level < CALIBRATION_CEILING) {
            calibration += level
            floor = calibration.average().coerceIn(FLOOR_MIN, FLOOR_MAX)
            return
        }
        val voiced = level > max(floor * THRESHOLD_FACTOR, THRESHOLD_MIN)
        if (!voiced && level < floor * FLOOR_TRACK_RATIO) {
            val rate = if (level > floor) FLOOR_RISE_RATE else FLOOR_FALL_RATE
            floor = (floor + (level - floor) * rate).coerceIn(FLOOR_MIN, FLOOR_MAX)
        }
        if (!speaking) {
            idle(samples, voiced, index, events)
            return
        }
        body += samples
        if (voiced) {
            silentRun = 0
            bodyFramesToLastVoiced = body.size
        } else {
            silentRun++
            if (silentRun >= endFrames) {
                finish(events)
                return
            }
        }
        if (body.size >= maxFrames) {
            emit(body.size, events)
            restart(index + 1)
        }
    }

    private fun idle(samples: ShortArray, voiced: Boolean, index: Long, events: MutableList<SegmentEvent>) {
        if (!voiced) {
            pendingVoiced = 0
            pending.clear()
            return
        }
        pending += samples
        pendingVoiced++
        if (pendingVoiced < SEGMENT_START_FRAMES) return
        speaking = true
        startFrame = index + 1 - pending.size
        body.addAll(pending)
        pending.clear()
        pendingVoiced = 0
        silentRun = 0
        bodyFramesToLastVoiced = body.size
        events += SegmentEvent.Onset(startFrame * SEGMENT_FRAME_MS)
    }

    private fun restart(nextFrame: Long) {
        body.clear()
        bodyFramesToLastVoiced = 0
        silentRun = 0
        startFrame = nextFrame
    }

    private fun finish(events: MutableList<SegmentEvent>) {
        emit(bodyFramesToLastVoiced, events)
        body.clear()
        speaking = false
        silentRun = 0
        bodyFramesToLastVoiced = 0
    }

    private fun emit(frames: Int, events: MutableList<SegmentEvent>) {
        if (frames < minFrames) return
        val pcm = ShortArray(frames * frameSamples)
        for (i in 0 until frames) body[i].copyInto(pcm, i * frameSamples)
        events += SegmentEvent.Done(Utterance(pcm, startFrame * SEGMENT_FRAME_MS, (startFrame + frames) * SEGMENT_FRAME_MS))
    }
}

const val VAD_FRAME_MS = VAD_FRAME_SAMPLES * 1000 / SEGMENT_RATE
const val VAD_SPEECH = 0.5f
const val VAD_SILENCE = 0.35f
const val VAD_START_MS = 96
const val BARGE_IN_SPEECH_MS = 250
const val TURN_CHECK_SILENCE_MS = 200
const val TURN_MAX_SILENCE_MS = 1_600
const val TURN_COMPLETE = 0.5f
const val PAUSE_MS = 400
private const val VAD_PREROLL_FRAMES = 2

private fun framesFor(ms: Int) = (ms + VAD_FRAME_MS - 1) / VAD_FRAME_MS

/**
 * Silero VAD on 32 ms frames finds speech; after [TURN_CHECK_SILENCE_MS] of silence smart-turn decides: complete (p >= 0.5) ends the
 * utterance, otherwise it ends after [TURN_MAX_SILENCE_MS] of silence unless speech resumes. While [agentSpeaking], speech must last
 * [BARGE_IN_SPEECH_MS] before it counts (its onset is the barge-in), so short bursts of the bot's own echo do not cut it off.
 */
class VadSegmenter(
    private val vad: SpeechProbability,
    private val turn: TurnCompletion,
    private val agentSpeaking: () -> Boolean = { false },
    private val log: (String) -> Unit = {},
    inputRate: Int = CALL_SAMPLE_RATE,
    private val channels: Int = 1,
) : AudioSegmenter {
    init {
        require(inputRate % SEGMENT_RATE == 0 && channels >= 1) { "input rate $inputRate must be a multiple of $SEGMENT_RATE" }
    }

    private val decimator = (inputRate / SEGMENT_RATE).takeIf { it > 1 }?.let(::Decimator)
    private val checkFrames = framesFor(TURN_CHECK_SILENCE_MS)
    private val capFrames = framesFor(TURN_MAX_SILENCE_MS)
    private val fallbackFrames = framesFor(SEGMENT_END_SILENCE_MS)
    private val maxFrames = SEGMENT_MAX_MS / VAD_FRAME_MS
    private val minFrames = framesFor(SEGMENT_MIN_MS)

    private var carry = FloatArray(0)
    private var frameIndex = 0L
    private var speaking = false
    override val inSpeech get() = speaking
    private val pending = ArrayList<FloatArray>()
    private var voicedRun = 0
    private var startFrame = 0L
    private val body = ArrayList<FloatArray>()
    private var lastVoiced = 0
    private var silentRun = 0
    private var endFrames = capFrames
    private var lastP: Float? = null
    private val pauseFrames = framesFor(PAUSE_MS)
    private var paused = false

    override fun feed(chunk: ShortArray): List<SegmentEvent> {
        val mono = FloatArray(chunk.size / channels) { i ->
            var sum = 0
            for (c in 0 until channels) sum += chunk[i * channels + c]
            sum / (channels * 32768f)
        }
        val down = decimator?.feed(mono) ?: mono
        val all = if (carry.isEmpty()) down else carry + down
        val events = ArrayList<SegmentEvent>()
        var offset = 0
        while (all.size - offset >= VAD_FRAME_SAMPLES) {
            frame(all.copyOfRange(offset, offset + VAD_FRAME_SAMPLES), events)
            offset += VAD_FRAME_SAMPLES
        }
        carry = all.copyOfRange(offset, all.size)
        return events
    }

    private fun frame(samples: FloatArray, events: MutableList<SegmentEvent>) {
        val p = vad.speech(samples)
        val index = frameIndex++
        if (!speaking) return idle(samples, p, index, events)
        body += samples
        if (p >= VAD_SILENCE) {
            if (paused) { paused = false; events += SegmentEvent.Resume }
            silentRun = 0
            lastVoiced = body.size
            endFrames = capFrames
        } else {
            silentRun++
            if (silentRun == checkFrames) {
                lastP = try {
                    turn.complete(flatten(body.takeLast(WhisperFeatures.SAMPLES / VAD_FRAME_SAMPLES)))
                } catch (e: Exception) {
                    log("call smart-turn failed (${e.message}), this turn ends after $SEGMENT_END_SILENCE_MS ms of silence")
                    null
                }
                endFrames = lastP?.let { if (it >= TURN_COMPLETE) checkFrames else capFrames } ?: fallbackFrames
            }
            if (silentRun >= endFrames) return finish(events)
            if (silentRun == pauseFrames && lastP?.let { it < TURN_COMPLETE } == true) {
                paused = true
                events += SegmentEvent.Pause((index + 1) * VAD_FRAME_MS, lastVoiced * VAD_FRAME_MS.toLong())
            }
        }
        if (body.size >= maxFrames) {
            emit(body.size, events)
            body.clear()
            lastVoiced = 0
            silentRun = 0
            startFrame = index + 1
        }
    }

    private fun idle(samples: FloatArray, p: Float, index: Long, events: MutableList<SegmentEvent>) {
        pending += samples
        if (p >= VAD_SPEECH) voicedRun++ else voicedRun = 0
        val bargeIn = agentSpeaking()
        if (voicedRun < framesFor(if (bargeIn) BARGE_IN_SPEECH_MS else VAD_START_MS)) {
            while (pending.size > voicedRun + VAD_PREROLL_FRAMES) pending.removeAt(0)
            return
        }
        speaking = true
        startFrame = index + 1 - pending.size
        body.addAll(pending)
        pending.clear()
        lastVoiced = body.size
        silentRun = 0
        endFrames = capFrames
        lastP = null
        if (bargeIn) log("call barge-in after ${voicedRun * VAD_FRAME_MS} ms speech")
        voicedRun = 0
        events += SegmentEvent.Onset(startFrame * VAD_FRAME_MS)
    }

    private fun finish(events: MutableList<SegmentEvent>) {
        val p = lastP?.let { "smart-turn p=${"%.2f".format(java.util.Locale.ROOT, it)}" } ?: "smart-turn unavailable"
        log("call turn end after ${silentRun * VAD_FRAME_MS} ms silence ($p)")
        emit(lastVoiced, events)
        body.clear()
        speaking = false
        paused = false
        silentRun = 0
        lastVoiced = 0
    }

    private fun emit(frames: Int, events: MutableList<SegmentEvent>) {
        if (frames < minFrames) return
        val pcm = ShortArray(frames * VAD_FRAME_SAMPLES)
        for (i in 0 until frames) for (j in 0 until VAD_FRAME_SAMPLES) {
            pcm[i * VAD_FRAME_SAMPLES + j] = (body[i][j] * 32768f).toInt().coerceIn(-32768, 32767).toShort()
        }
        events += SegmentEvent.Done(Utterance(pcm, startFrame * VAD_FRAME_MS, (startFrame + frames) * VAD_FRAME_MS))
    }

    private fun flatten(frames: List<FloatArray>): FloatArray {
        val out = FloatArray(frames.size * VAD_FRAME_SAMPLES)
        frames.forEachIndexed { i, f -> f.copyInto(out, i * VAD_FRAME_SAMPLES) }
        return out
    }
}

/** The call's segmenter: silero VAD + smart-turn when both models load, else the fixed 700 ms rule (logged once per call). */
fun callSegmenter(
    log: (String) -> Unit,
    models: Result<TurnModels> = TurnModels.shared,
    agentSpeaking: () -> Boolean,
): AudioSegmenter = models.fold(
    onSuccess = {
        log("call turn detection: silero vad + smart-turn (${it.dir.path})")
        VadSegmenter(it.newVad(), it, agentSpeaking, log)
    },
    onFailure = {
        log("call turn detection: fixed $SEGMENT_END_SILENCE_MS ms silence, turn models not loaded: ${it.message}")
        Segmenter()
    },
)

fun wavBytes(pcm: ShortArray, rate: Int = SEGMENT_RATE): ByteArray {
    val data = pcm.size * 2
    val out = java.nio.ByteBuffer.allocate(44 + data).order(java.nio.ByteOrder.LITTLE_ENDIAN)
    out.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
    out.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
    out.put("data".toByteArray()).putInt(data)
    pcm.forEach { out.putShort(it) }
    return out.array()
}
