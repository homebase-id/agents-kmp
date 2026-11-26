package id.homebase.agent

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

// Fixtures in src/test/resources/turn: three macOS `say` clips (16 kHz mono) and turn-reference.txt, the reference values from
// transformers' WhisperFeatureExtractor (numpy path) and onnxruntime in Python, computed the way smart-turn's inference.py does.
class TurnDetectionTest {
    private val models: TurnModels by lazy { TurnModels.load(File(System.getProperty("chat-agent.test-models") ?: error("run through gradle"))) }

    private val reference: Map<String, List<Double>> by lazy {
        resource("turn-reference.txt").decodeToString().lines().filter { it.isNotBlank() && !it.startsWith("#") }
            .associate { line -> line.substringBefore(' ') to line.substringAfter(' ').trim().split(' ').map { it.toDouble() } }
    }

    private fun resource(name: String): ByteArray = javaClass.getResourceAsStream("/turn/$name")!!.use { it.readBytes() }

    private fun wav(name: String): ShortArray {
        val b = ByteBuffer.wrap(resource(name)).order(ByteOrder.LITTLE_ENDIAN)
        b.position(12)
        while (true) {
            val id = ByteArray(4).also { b.get(it) }.decodeToString()
            val size = b.int
            if (id == "data") return ShortArray(size / 2) { b.short }
            b.position(b.position() + size + (size and 1))
        }
    }

    private fun silence(ms: Int, rate: Int = SEGMENT_RATE) = ShortArray(rate * ms / 1000)
    private fun floats(pcm: ShortArray) = FloatArray(pcm.size) { pcm[it] / 32768f }

    private fun run(segmenter: AudioSegmenter, pcm: ShortArray, chunk: Int = 320): List<SegmentEvent> {
        val events = ArrayList<SegmentEvent>()
        var i = 0
        while (i < pcm.size) {
            events += segmenter.feed(pcm.copyOfRange(i, minOf(pcm.size, i + chunk)))
            i += chunk
        }
        return events
    }

    private fun List<SegmentEvent>.utterances() = filterIsInstance<SegmentEvent.Done>().map { it.utterance }

    private fun assertNear(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(abs(expected - actual) <= tolerance, "$what: expected $expected but was $actual")

    @Test
    fun whisperFeaturesMatchTheReferenceExtractor() {
        val f = WhisperFeatures.compute(floats(wav("turn-done.wav") + silence(200)))
        assertEquals(WhisperFeatures.MELS * WhisperFeatures.FRAMES, f.size)
        assertNear(reference.getValue("features.min")[0], f.min().toDouble(), 1e-4, "min")
        assertNear(reference.getValue("features.max")[0], f.max().toDouble(), 1e-4, "max")
        assertNear(reference.getValue("features.mean")[0], f.average(), 1e-5, "mean")
        var worst = 0.0
        reference.getValue("features.sample").forEachIndexed { i, expected ->
            val m = i * 2
            val actual = f[m * WhisperFeatures.FRAMES + 480 + (41 * m) % 320].toDouble()
            worst = maxOf(worst, abs(expected - actual))
            assertNear(expected, actual, 1e-4, "f[$m]")
        }
        println("features: worst sampled difference from the reference %.2e".format(worst))
        reference.getValue("features.colmean").forEachIndexed { i, expected ->
            val t = 480 + i
            val mean = (0 until WhisperFeatures.MELS).sumOf { f[it * WhisperFeatures.FRAMES + t].toDouble() } / WhisperFeatures.MELS
            assertNear(expected, mean, 1e-5, "column $t")
        }
    }

    @Test
    fun sileroCarriesStateLikeTheReferenceWrapper() {
        val audio = floats(wav("turn-done.wav"))
        val vad = models.newVad()
        val expected = reference.getValue("vad.done")
        expected.forEachIndexed { i, p ->
            assertNear(p, vad.speech(audio.copyOfRange(i * VAD_FRAME_SAMPLES, (i + 1) * VAD_FRAME_SAMPLES)).toDouble(), 1e-4, "frame $i")
        }
    }

    @Test
    fun smartTurnScoresTheFixturesLikeTheReference() {
        val done = models.complete(floats(wav("turn-done.wav") + silence(200)))
        val partial = models.complete(floats(wav("turn-partial.wav") + silence(200)))
        // Same onnxruntime version as the reference, but the int8 model rounds its activations: feature noise of 1e-5 moves p by up
        // to 0.02 in Python, and float32-vs-double rounding in the normalization is enough to shift the cut-off clip by 0.006.
        assertNear(reference.getValue("turn.done")[0], done.toDouble(), 0.01, "complete sentence")
        assertNear(reference.getValue("turn.partial")[0], partial.toDouble(), 0.01, "sentence cut off at \"the\"")
        println("smart-turn p: complete %.4f (reference %.4f), cut off %.4f (reference %.4f)".format(done, reference.getValue("turn.done")[0], partial, reference.getValue("turn.partial")[0]))
        assertTrue(done >= TURN_COMPLETE && partial < TURN_COMPLETE)
    }

    @Test
    fun aCompleteSentenceEndsSoonAfterItsLastWord() {
        val logs = ArrayList<String>()
        val segmenter = VadSegmenter(models.newVad(), models, log = { logs += it }, inputRate = SEGMENT_RATE)
        val found = run(segmenter, silence(500) + wav("turn-done.wav") + silence(2_000)).utterances()
        assertEquals(1, found.size)
        val line = logs.single { it.startsWith("call turn end") }
        val (ms, p) = Regex("after (\\d+) ms silence \\(smart-turn p=(0\\.\\d\\d)\\)").find(line)!!.destructured
        assertTrue(ms.toInt() < 500 && p.toDouble() >= TURN_COMPLETE, line)
    }

    @Test
    fun aMidThoughtPauseLongerThanTheOldRuleDoesNotSplitTheTurn() {
        val pcm = silence(500) + wav("turn-partial.wav") + silence(1_000) + wav("turn-rest.wav") + silence(2_000)
        val logs = ArrayList<String>()
        val found = run(VadSegmenter(models.newVad(), models, log = { logs += it }, inputRate = SEGMENT_RATE), pcm).utterances()
        assertEquals(1, found.size, logs.toString())
        assertTrue(found[0].durationMs > 4_500, "${found[0].durationMs} ms")
        assertEquals(2, run(Segmenter(inputRate = SEGMENT_RATE), pcm).utterances().size, "the fixed 700 ms rule splits it")
    }

    @Test
    fun anUnfinishedSentenceEndsAtTheSilenceCap() {
        val logs = ArrayList<String>()
        val found = run(VadSegmenter(models.newVad(), models, log = { logs += it }, inputRate = SEGMENT_RATE), silence(500) + wav("turn-partial.wav") + silence(2_500)).utterances()
        assertEquals(1, found.size)
        assertTrue(logs.single { it.startsWith("call turn end") }.matches(Regex("call turn end after $TURN_MAX_SILENCE_MS ms silence \\(smart-turn p=0\\.[0-4]\\d\\)")), logs.toString())
    }

    @Test
    fun the48kHzCallPathFindsTheSameTurn() {
        val pcm16 = silence(500) + wav("turn-done.wav") + silence(2_000)
        val pcm48 = ShortArray(pcm16.size * 3) { pcm16[it / 3] }
        val found = run(VadSegmenter(models.newVad(), models), pcm48, chunk = 960).utterances()
        assertEquals(1, found.size)
    }

    // Fake models: a frame is speech when it is loud, smart-turn answers what it is told.
    private val loud = SpeechProbability { frame -> if (sqrt(frame.map { it * it }.average()) > 0.05) 0.9f else 0.05f }

    private fun tone(ms: Int, rate: Int = SEGMENT_RATE) = ShortArray(rate * ms / 1000) { (sin(2 * PI * 300 * it / rate) * 0.3 * Short.MAX_VALUE).toInt().toShort() }

    @Test
    fun whileTheBotSpeaksOnlySustainedSpeechIsABargeIn() {
        val logs = ArrayList<String>()
        val segmenter = VadSegmenter(loud, { 1f }, agentSpeaking = { true }, log = { logs += it }, inputRate = SEGMENT_RATE)
        val echo = run(segmenter, silence(300) + tone(160) + silence(300) + tone(200) + silence(300))
        assertTrue(echo.isEmpty(), "short bursts are ignored while the bot speaks")
        val events = run(segmenter, tone(600) + silence(500))
        assertIs<SegmentEvent.Onset>(events.first())
        assertEquals(listOf("call barge-in after 256 ms speech"), logs.filter { it.contains("barge-in") })
    }

    @Test
    fun whenTheBotIsQuietSpeechStartsAfterAboutOneHundredMilliseconds() {
        val events = run(VadSegmenter(loud, { 1f }, inputRate = SEGMENT_RATE), silence(300) + tone(160) + silence(300))
        assertEquals(1, events.filterIsInstance<SegmentEvent.Onset>().size)
        assertTrue(events.utterances().isEmpty(), "under the 400 ms minimum")
    }

    @Test
    fun smartTurnDecidesBetweenWaitingAndEnding() {
        fun endAfter(p: Float): String {
            val logs = ArrayList<String>()
            run(VadSegmenter(loud, { p }, log = { logs += it }, inputRate = SEGMENT_RATE), silence(300) + tone(800) + silence(2_500))
            return logs.single()
        }
        assertEquals("call turn end after 224 ms silence (smart-turn p=0.80)", endAfter(0.8f))
        assertEquals("call turn end after 1600 ms silence (smart-turn p=0.20)", endAfter(0.2f))
    }

    @Test
    fun speechAfterAnIncompletePauseContinuesTheSameUtterance() {
        val found = run(VadSegmenter(loud, { 0.1f }, inputRate = SEGMENT_RATE), silence(300) + tone(800) + silence(1_200) + tone(800) + silence(2_500)).utterances()
        assertEquals(1, found.size)
        assertTrue(found[0].durationMs in 2_700..3_000, "${found[0].durationMs}")
    }

    @Test
    fun aFailingTurnModelFallsBackToTheFixedSilence() {
        val logs = ArrayList<String>()
        run(VadSegmenter(loud, { error("boom") }, log = { logs += it }, inputRate = SEGMENT_RATE), silence(300) + tone(800) + silence(2_500))
        assertTrue(logs.first().startsWith("call smart-turn failed (boom)"))
        assertEquals("call turn end after 704 ms silence (smart-turn unavailable)", logs.last())
    }

    @Test
    fun missingModelsGiveTheFixedRuleAndSayWhy() {
        val error = assertFailsWith<IllegalArgumentException> { TurnModels.load(File("/nonexistent/models")) }
        assertTrue(error.message!!.contains("silero_vad.onnx not found"))
        val logs = ArrayList<String>()
        val segmenter = callSegmenter({ logs += it }, Result.failure(error)) { false }
        assertIs<Segmenter>(segmenter)
        assertTrue(logs.single().startsWith("call turn detection: fixed 700 ms silence, turn models not loaded: /nonexistent/models/silero_vad.onnx not found"))
        assertIs<VadSegmenter>(callSegmenter({}, Result.success(models)) { false })
    }

    @Test
    fun modelsDirectoryComesFromTheEnvironmentOrTheInstall() {
        assertEquals(File("/x/models"), TurnModels.defaultDir(mapOf("CHAT_AGENT_MODELS" to "/x/models")))
        assertEquals(null, TurnModels.defaultDir(emptyMap()), "test classes are not in an installed lib/")
    }

    @Test
    fun theDecimatorKeepsSpeechAndDropsWhatWouldAlias() {
        fun gain(hz: Double): Double {
            val d = Decimator(3)
            val out = d.feed(FloatArray(48_000) { sin(2 * PI * hz * it / 48_000).toFloat() }).drop(1_000)
            return sqrt(out.map { it.toDouble() * it }.average()) * sqrt(2.0)
        }
        assertNear(1.0, gain(1_000.0), 0.01, "1 kHz")
        assertTrue(gain(12_000.0) < 0.01, "12 kHz")
    }

    @Test
    fun inferenceTime() {
        val audio = floats(wav("turn-done.wav") + silence(200))
        repeat(5) { models.complete(audio) }
        val runs = 20
        var t = System.nanoTime()
        repeat(runs) { WhisperFeatures.compute(audio) }
        val features = (System.nanoTime() - t) / 1e6 / runs
        t = System.nanoTime()
        repeat(runs) { models.complete(audio) }
        val turn = (System.nanoTime() - t) / 1e6 / runs
        val vad = models.newVad()
        val frame = audio.copyOfRange(16_000, 16_000 + VAD_FRAME_SAMPLES)
        repeat(50) { vad.speech(frame) }
        t = System.nanoTime()
        repeat(1_000) { vad.speech(frame) }
        val vadMs = (System.nanoTime() - t) / 1e6 / 1_000
        println("turn inference: features %.1f ms, smart-turn total %.1f ms, silero %.3f ms per 32 ms frame".format(features, turn, vadMs))
    }
}
