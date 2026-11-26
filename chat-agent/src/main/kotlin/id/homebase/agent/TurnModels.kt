package id.homebase.agent

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

const val VAD_MODEL_FILE = "silero_vad.onnx"
const val TURN_MODEL_FILE = "smart-turn-v3.2-cpu.onnx"
const val VAD_FRAME_SAMPLES = 512
private const val VAD_CONTEXT_SAMPLES = 64
private const val VAD_STATE_SIZE = 2 * 128

/** Speech probability of one 512-sample 16 kHz frame; implementations carry their own state from frame to frame. */
fun interface SpeechProbability {
    fun speech(frame: FloatArray): Float
}

/** Probability that the speaker has finished their turn, given the utterance so far (16 kHz, any length). */
fun interface TurnCompletion {
    fun complete(audio16k: FloatArray): Float
}

/** Both ONNX models, loaded once per process. A call gets its own [SileroVad] stream (its state), the turn model is stateless. */
class TurnModels private constructor(private val env: OrtEnvironment, private val vad: OrtSession, private val turn: OrtSession, val dir: File) : TurnCompletion {
    fun newVad(): SpeechProbability = SileroVad(env, vad)

    override fun complete(audio16k: FloatArray): Float {
        val features = WhisperFeatures.compute(audio16k)
        OnnxTensor.createTensor(env, FloatBuffer.wrap(features), longArrayOf(1, WhisperFeatures.MELS.toLong(), WhisperFeatures.FRAMES.toLong())).use { input ->
            turn.run(mapOf("input_features" to input)).use { out ->
                @Suppress("UNCHECKED_CAST")
                return (out[0].value as Array<FloatArray>)[0][0]
            }
        }
    }

    companion object {
        fun load(dir: File): TurnModels {
            val env = OrtEnvironment.getEnvironment()
            fun session(name: String, threads: Int): OrtSession {
                val file = File(dir, name)
                require(file.isFile) { "${file.path} not found" }
                val options = OrtSession.SessionOptions().apply {
                    setInterOpNumThreads(1)
                    setIntraOpNumThreads(threads)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                }
                return env.createSession(file.path, options)
            }
            return TurnModels(env, session(VAD_MODEL_FILE, 1), session(TURN_MODEL_FILE, 2), dir)
        }

        /** `CHAT_AGENT_MODELS`, else `models/` next to `lib/` of the installed distribution (`/opt/chat-agent/models` in the image). */
        fun defaultDir(env: Map<String, String> = System.getenv()): File? {
            env["CHAT_AGENT_MODELS"]?.takeIf { it.isNotBlank() }?.let { return File(it) }
            val code = TurnModels::class.java.protectionDomain?.codeSource?.location ?: return null
            val jar = runCatching { File(code.toURI()) }.getOrNull() ?: return null
            if (!jar.isFile) return null
            return jar.parentFile?.parentFile?.let { File(it, "models") }
        }

        val shared: Result<TurnModels> by lazy {
            runCatching { load(defaultDir() ?: error("no models directory (set CHAT_AGENT_MODELS)")) }
        }
    }
}

/** Silero VAD v5/v6 on 16 kHz: each call sees the last 64 samples of the previous frame in front of its 512, and the recurrent state is carried. */
class SileroVad internal constructor(private val env: OrtEnvironment, private val session: OrtSession) : SpeechProbability {
    private val state = FloatArray(VAD_STATE_SIZE)
    private val input = FloatArray(VAD_CONTEXT_SAMPLES + VAD_FRAME_SAMPLES)

    override fun speech(frame: FloatArray): Float {
        require(frame.size == VAD_FRAME_SAMPLES) { "silero needs $VAD_FRAME_SAMPLES samples, got ${frame.size}" }
        frame.copyInto(input, VAD_CONTEXT_SAMPLES)
        val tensors = listOf(
            OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, input.size.toLong())),
            OnnxTensor.createTensor(env, FloatBuffer.wrap(state), longArrayOf(2, 1, 128)),
            OnnxTensor.createTensor(env, SEGMENT_RATE.toLong()),
        )
        try {
            session.run(mapOf("input" to tensors[0], "state" to tensors[1], "sr" to tensors[2])).use { out ->
                (out[1] as OnnxTensor).floatBuffer.get(state)
                input.copyInto(input, 0, input.size - VAD_CONTEXT_SAMPLES, input.size)
                @Suppress("UNCHECKED_CAST")
                return (out[0].value as Array<FloatArray>)[0][0]
            }
        } finally {
            tensors.forEach { it.close() }
        }
    }
}

/**
 * Whisper log-mel input for smart-turn, as the reference inference does it: transformers `WhisperFeatureExtractor(chunk_length=8)` (numpy path)
 * on the last 8 s, zeros padded in front, `do_normalize=True` (zero mean, unit variance over the whole 8 s), 400-point periodic Hann STFT with
 * hop 160 and reflect padding, power spectrum, 80 slaney mel filters 0 to 8 kHz, log10 with a 1e-10 floor, the last frame dropped, clamped to
 * max - 8, then (x + 4) / 4. Returns [80][800] row-major.
 */
object WhisperFeatures {
    const val MELS = 80
    const val FRAMES = 800
    const val SAMPLES = 8 * SEGMENT_RATE
    private const val N_FFT = 400
    private const val HOP = 160
    private const val BINS = N_FFT / 2 + 1

    private val window = DoubleArray(N_FFT) { 0.5 - 0.5 * cos(2 * PI * it / N_FFT) }
    private val cosTable = DoubleArray(N_FFT) { cos(2 * PI * it / N_FFT) }
    private val sinTable = DoubleArray(N_FFT) { -sin(2 * PI * it / N_FFT) }
    private val filters: Array<DoubleArray> = melFilters()

    fun compute(audio: FloatArray): FloatArray {
        val x = FloatArray(SAMPLES)
        if (audio.size >= SAMPLES) audio.copyInto(x, 0, audio.size - SAMPLES) else audio.copyInto(x, SAMPLES - audio.size)
        var mean = 0.0
        for (v in x) mean += v
        mean /= SAMPLES
        var variance = 0.0
        for (v in x) variance += (v - mean) * (v - mean)
        variance /= SAMPLES
        val scale = sqrt(variance + 1e-7)
        val half = N_FFT / 2
        val padded = DoubleArray(SAMPLES + N_FFT)
        for (i in 0 until SAMPLES) padded[half + i] = ((x[i] - mean) / scale).toFloat().toDouble()
        for (k in 1..half) {
            padded[half - k] = padded[half + k]
            padded[half + SAMPLES - 1 + k] = padded[half + SAMPLES - 1 - k]
        }
        val out = DoubleArray(MELS * FRAMES)
        val re = DoubleArray(N_FFT)
        val im = DoubleArray(N_FFT)
        val power = DoubleArray(BINS)
        var top = Double.NEGATIVE_INFINITY
        for (t in 0 until FRAMES) {
            for (i in 0 until N_FFT) {
                re[i] = padded[t * HOP + i] * window[i]
                im[i] = 0.0
            }
            val (fr, fi) = fft(re, im, N_FFT, 0, 1)
            for (k in 0 until BINS) {
                // the reference keeps the spectrum as complex64
                val a = fr[k].toFloat().toDouble()
                val b = fi[k].toFloat().toDouble()
                power[k] = a * a + b * b
            }
            for (m in 0 until MELS) {
                val f = filters[m]
                var s = 0.0
                for (k in 0 until BINS) s += f[k] * power[k]
                val v = log10(max(s, 1e-10)).toFloat().toDouble()
                out[m * FRAMES + t] = v
                if (v > top) top = v
            }
        }
        val floor = top - 8.0
        return FloatArray(out.size) { ((max(out[it], floor) + 4.0) / 4.0).toFloat() }
    }

    /** Mixed-radix decimation in time over the factors of 400 (2 and 5). */
    private fun fft(re: DoubleArray, im: DoubleArray, n: Int, offset: Int, stride: Int): Pair<DoubleArray, DoubleArray> {
        if (n == 1) return doubleArrayOf(re[offset]) to doubleArrayOf(im[offset])
        val p = if (n % 2 == 0) 2 else if (n % 5 == 0) 5 else error("fft size $n")
        val m = n / p
        val subs = Array(p) { r -> fft(re, im, m, offset + r * stride, stride * p) }
        val outRe = DoubleArray(n)
        val outIm = DoubleArray(n)
        val step = N_FFT / n
        for (k in 0 until n) {
            var sr = 0.0
            var si = 0.0
            for (r in 0 until p) {
                val w = (r * k % n) * step
                val (ar, ai) = subs[r].first[k % m] to subs[r].second[k % m]
                sr += ar * cosTable[w] - ai * sinTable[w]
                si += ar * sinTable[w] + ai * cosTable[w]
            }
            outRe[k] = sr
            outIm[k] = si
        }
        return outRe to outIm
    }

    private fun hzToMel(f: Double): Double = if (f >= 1000.0) 15.0 + ln(f / 1000.0) * (27.0 / ln(6.4)) else 3.0 * f / 200.0
    private fun melToHz(m: Double): Double = if (m >= 15.0) 1000.0 * exp(ln(6.4) / 27.0 * (m - 15.0)) else 200.0 * m / 3.0

    private fun melFilters(): Array<DoubleArray> {
        val top = hzToMel(SEGMENT_RATE / 2.0)
        val points = MELS + 2
        val step = top / (points - 1)
        val hz = DoubleArray(points) { if (it == points - 1) melToHz(top) else melToHz(it * step) }
        val fftHz = DoubleArray(BINS) { it * (SEGMENT_RATE / 2.0) / (BINS - 1) }
        return Array(MELS) { m ->
            val enorm = 2.0 / (hz[m + 2] - hz[m])
            DoubleArray(BINS) { k ->
                val down = -(hz[m] - fftHz[k]) / (hz[m + 1] - hz[m])
                val up = (hz[m + 2] - fftHz[k]) / (hz[m + 2] - hz[m + 1])
                max(0.0, minOf(down, up)) * enorm
            }
        }
    }
}

/** 48 kHz (or any multiple of 16 kHz) to 16 kHz: a 121-tap Hamming-windowed sinc low-pass at 7.5 kHz, then every ratio-th sample. Streams. */
class Decimator(private val ratio: Int) {
    private val taps = 121
    private val kernel: DoubleArray = run {
        val cutoff = 7_500.0 / (SEGMENT_RATE * ratio)
        val mid = (taps - 1) / 2
        val raw = DoubleArray(taps) { i ->
            val n = i - mid
            val sinc = if (n == 0) 2 * cutoff else sin(2 * PI * cutoff * n) / (PI * n)
            sinc * (0.54 - 0.46 * cos(2 * PI * i / (taps - 1)))
        }
        val sum = raw.sum()
        DoubleArray(taps) { raw[it] / sum }
    }
    private val history = DoubleArray(taps)
    private var pos = 0
    private var phase = 0

    fun feed(mono: FloatArray): FloatArray {
        val out = FloatArray((mono.size + phase) / ratio + 1)
        var n = 0
        for (v in mono) {
            history[pos] = v.toDouble()
            pos = (pos + 1) % taps
            if (phase++ % ratio == ratio - 1) {
                var s = 0.0
                for (i in 0 until taps) s += kernel[i] * history[(pos + i) % taps]
                out[n++] = s.toFloat()
            }
        }
        phase %= ratio
        return out.copyOf(n)
    }
}
