package id.homebase.agent

import dev.onvoid.webrtc.media.audio.HeadlessAudioDeviceModule
import id.homebase.api.common.OdinId
import id.homebase.chat.services.calling.AudioRoute
import id.homebase.chat.services.calling.CallController
import id.homebase.chat.services.calling.CallDirection
import id.homebase.chat.services.calling.CallEndReason
import id.homebase.chat.services.calling.CallEngineFactory
import id.homebase.chat.services.calling.CallPhase
import id.homebase.chat.services.calling.CallSession
import id.homebase.chat.services.calling.CallState
import id.homebase.chat.services.calling.CallVideos
import id.homebase.chat.services.calling.LoopbackSignaling
import id.homebase.chat.services.calling.WebRtcJavaCallEngine
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalCoroutinesApi::class)
class CallTurnLoopTest {
    private val owner = "samwise.gamgee.demo.rocks"
    private val canned = DEFAULT_CALL_FILLERS + DEFAULT_CALL_TOOL_FILLERS + DEFAULT_CALL_CHECK_INS + DEFAULT_CALL_BACKCHANNELS

    private fun tonePcm(ms: Int, rate: Int = CALL_SAMPLE_RATE, amplitude: Double = 0.5): ByteArray {
        val samples = rate * ms / 1000
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val v = (sin(2 * PI * 440.0 * i / rate) * amplitude * Short.MAX_VALUE).toInt()
            out[2 * i] = (v and 0xff).toByte()
            out[2 * i + 1] = ((v shr 8) and 0xff).toByte()
        }
        return out
    }

    private fun shorts(pcm: ByteArray) = ShortArray(pcm.size / 2) { ((pcm[2 * it].toInt() and 0xff) or (pcm[2 * it + 1].toInt() shl 8)).toShort() }

    private class FakeAudio : CallAudioOut {
        val played = CopyOnWriteArrayList<Int>()
        val flushes = AtomicInteger()
        val cancelled = AtomicInteger()
        @Volatile var playMs = 0L

        override suspend fun play(pcm: ByteArray) {
            try {
                if (playMs > 0) delay(playMs)
                played += pcm.size
            } catch (e: CancellationException) {
                cancelled.incrementAndGet()
                throw e
            }
        }

        override fun flush() { flushes.incrementAndGet() }
    }

    private inner class Rig(
        val audio: FakeAudio = FakeAudio(),
        val maxMinutes: Int = 15,
        val brainTimeoutMs: Long = CALL_BRAIN_TIMEOUT_MS,
        val stream: PcmStream? = null,
        val fillers: List<String> = DEFAULT_CALL_FILLERS,
        val checkIns: List<String> = DEFAULT_CALL_CHECK_INS,
        val backchannels: List<String> = DEFAULT_CALL_BACKCHANNELS,
        // silero + smart-turn stand-ins: energy for speech, turnP for the turn score
        val vad: Boolean = false,
    ) {
        @Volatile var turnP = 0.9f
        val frames = Channel<ShortArray>(Channel.UNLIMITED)
        val transcripts = ArrayDeque<String?>()
        val brainReplies = ArrayDeque<suspend (suspend (String) -> Unit, suspend (String) -> Unit) -> BrainOutcome>()
        val logs = CopyOnWriteArrayList<String>()
        val prompts = CopyOnWriteArrayList<String>()
        val spoken = CopyOnWriteArrayList<String>()
        val commands = CopyOnWriteArrayList<OperatorCommand>()
        val notes = CopyOnWriteArrayList<String>()
        val hangups = AtomicInteger()
        var commandReply: String? = "🤖 no jobs"
        var speakResult: ByteArray? = ByteArray(960 * 50)

        fun say(text: String?) = transcripts.addLast(text)
        fun brain(text: String) = brainReplies.addLast { _, _ -> BrainOutcome.Output(text) }
        fun brainWith(block: suspend (suspend (String) -> Unit) -> BrainOutcome) = brainReplies.addLast { s, _ -> block(s) }
        fun brainWithTools(block: suspend (suspend (String) -> Unit, suspend (String) -> Unit) -> BrainOutcome) = brainReplies.addLast(block)

        fun loop() = CallTurnLoop(
            peer = owner, nickname = "agent", frames = frames.receiveAsFlow(), audio = audio,
            transcribe = { _, _ -> transcripts.removeFirstOrNull() },
            brain = { prompt, _, stream, tool -> prompts += prompt; brainReplies.removeFirstOrNull()?.invoke(stream, tool) ?: BrainOutcome.Output("ok") },
            speak = { text -> spoken += text; speakResult }, speakStream = stream,
            command = { commands += it; commandReply },
            postNotes = { notes += it },
            hangup = { hangups.incrementAndGet() },
            fillers = fillers, toolFillers = if (fillers.isEmpty()) emptyList() else DEFAULT_CALL_TOOL_FILLERS, checkIns = checkIns,
            backchannels = backchannels, random = kotlin.random.Random(7), maxMinutes = maxMinutes, brainTimeoutMs = brainTimeoutMs, tailMs = 0, log = { logs += it },
            newSegmenter = if (vad) { speaking -> VadSegmenter({ f -> if (f.map { it * it }.average() > 0.0025) 0.9f else 0.05f }, { turnP }, speaking, { logs += it }) } else { speaking -> callSegmenter({ logs += it }, agentSpeaking = speaking) },
        )

        fun silence(ms: Int) { repeat(ms / 10) { frames.trySend(ShortArray(480)) } }
        fun voice(ms: Int) { repeat(ms / 10) { frames.trySend(shorts(tonePcm(10))) } }
        fun utterance(ms: Int = 800) { silence(300); voice(ms); silence(900) }
    }

    private fun TestScope.start(rig: Rig, greeting: String? = null): Deferred<CallEnd> = async { rig.loop().run(greeting) }.also { runCurrent() }

    @Test
    fun aTranscriptLeadsToAReplyThatIsPlayed() = runTest {
        val rig = Rig()
        rig.say("what time is it"); rig.brain("It is noon.")
        val run = start(rig)
        rig.utterance()
        runCurrent()
        assertEquals(listOf("It is noon."), rig.spoken.filter { it !in canned })
        assertEquals(listOf(960 * 50), rig.audio.played)
        val prompt = rig.prompts.single()
        assertTrue("live voice call with $owner" in prompt && "one or two short sentences per turn" in prompt && "No lists, no markdown" in prompt && "Say GOODBYE to end the call" in prompt)
        assertTrue("$owner: what time is it" in prompt)
        run.cancel()
    }

    @Test
    fun onlyTheLastSixTurnsReachTheBrain() = runTest {
        val rig = Rig()
        for (i in 1..4) { rig.say("question $i"); rig.brain("answer $i") }
        val run = start(rig)
        repeat(4) { rig.utterance(); runCurrent() }
        val last = rig.prompts.last()
        assertTrue("question 4" in last && "answer 3" in last && "question 2" in last)
        assertTrue("question 1" !in last && "answer 1" in last)
        run.cancel()
    }

    @Test
    fun goodbyeIsSpokenThenTheCallHangsUp() = runTest {
        val rig = Rig()
        rig.say("thanks that is all"); rig.brain("Bye now. GOODBYE")
        val run = start(rig)
        rig.utterance()
        runCurrent()
        assertEquals(CallEnd.GOODBYE, run.await())
        assertEquals(1, rig.hangups.get())
        assertEquals(listOf(960 * 50), rig.audio.played, "${rig.logs}")
        assertTrue(rig.spoken.any { "GOODBYE" in it })
    }

    @Test
    fun anOperatorCommandIsRoutedAndNeverReachesTheBrain() = runTest {
        val rig = Rig()
        rig.say("Status.")
        val run = start(rig)
        rig.utterance()
        runCurrent()
        assertEquals(listOf<OperatorCommand>(OperatorCommand.Status), rig.commands.toList())
        assertTrue(rig.prompts.isEmpty())
        assertTrue("no jobs" in rig.spoken && rig.spoken.none { "🤖" in it })
        assertEquals(1, rig.audio.played.size)
        run.cancel()
    }

    @Test
    fun aDisabledCommandFallsThroughToTheBrain() = runTest {
        val rig = Rig().also { it.commandReply = null }
        rig.say("cancel"); rig.brain("Nothing to cancel.")
        val run = start(rig)
        rig.utterance()
        runCurrent()
        assertEquals(1, rig.commands.size)
        assertEquals(1, rig.prompts.size)
        run.cancel()
    }

    @Test
    fun spokenCommandsOnlyMatchWholeShortUtterances() {
        assertEquals(OperatorCommand.Status, spokenCommand("Status!", "agent"))
        assertEquals(OperatorCommand.New, spokenCommand("new", "agent"))
        assertEquals(OperatorCommand.Cancel(null), spokenCommand("Cancel.", "agent"))
        assertEquals(OperatorCommand.Cancel(3), spokenCommand("cancel 3", "agent"))
        assertNull(spokenCommand("what is the status of the build", "agent"))
        assertNull(spokenCommand("schedules", "agent"))
    }

    @Test
    fun whisperFillerIsIgnoredWithoutCountingAsAFailure() = runTest {
        val rig = Rig()
        repeat(4) { rig.say("[BLANK_AUDIO]") }
        rig.say("(silence)"); rig.say("  ")
        val run = start(rig)
        repeat(6) { rig.utterance(); runCurrent() }
        assertTrue(rig.prompts.isEmpty())
        assertTrue(run.isActive)
        assertNull(cleanTranscript("[ Silence ]"))
        assertEquals("hello there", cleanTranscript("[MUSIC] hello  there (laughs)"))
        run.cancel()
    }

    @Test
    fun aVoicedOnsetWhileTheBotIsSpeakingFlushesPlaybackAndCancelsTheReply() = runTest {
        val rig = Rig(FakeAudio().also { it.playMs = 10_000 })
        rig.say("tell me a story"); rig.brain("Once upon a time.")
        rig.say("stop, what is two plus two"); rig.brain("Four.")
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(2_000)
        assertEquals(0, rig.audio.flushes.get())
        assertEquals(1, rig.prompts.size)
        rig.audio.playMs = 0
        rig.voice(800)
        rig.silence(900)
        runCurrent()
        assertEquals(1, rig.audio.flushes.get())
        assertEquals(1, rig.audio.cancelled.get())
        assertEquals(2, rig.prompts.size)
        assertEquals(listOf(960 * 50), rig.audio.played)
        run.cancel()
    }

    @Test
    fun aCoughWhileTheBrainThinksDoesNotCancelTheReply() = runTest {
        val rig = Rig()
        rig.say("what time is it"); rig.brainWith { delay(5_000); BrainOutcome.Output("Noon.") }
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(1_000)
        rig.voice(100)
        rig.silence(900)
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(0, rig.audio.flushes.get())
        assertTrue("Noon." in rig.spoken)
        run.cancel()
    }

    @Test
    fun threeFailuresInARowSayLosingYouAndHangUp() = runTest {
        val rig = Rig()
        repeat(3) { rig.say(null) }
        val run = start(rig)
        repeat(3) { rig.utterance(); runCurrent() }
        assertEquals(CallEnd.FAILURES, run.await())
        assertEquals(1, rig.hangups.get())
        assertTrue("I'm losing you." in rig.spoken)
        assertEquals(1, rig.audio.played.size)
    }

    @Test
    fun aSuccessfulTurnResetsTheFailureCount() = runTest {
        val rig = Rig()
        listOf("a", "b", "c", "d", "e", "f").forEach { rig.say(it) }
        listOf(false, false, true, false, false, false).forEach { ok -> rig.brainWith { if (ok) BrainOutcome.Output("fine") else BrainOutcome.Failed("boom") } }
        val run = start(rig)
        repeat(5) { rig.utterance(); runCurrent() }
        assertTrue(run.isActive)
        assertEquals(0, rig.hangups.get())
        rig.utterance(); runCurrent()
        assertEquals(CallEnd.FAILURES, run.await())
        assertEquals(1, rig.hangups.get())
    }

    @Test
    fun aBrainThatTakesOverTheTimeoutIsAFailure() = runTest {
        val rig = Rig(brainTimeoutMs = 60_000)
        repeat(3) { rig.say("hello"); rig.brainWith { delay(1_000_000); BrainOutcome.Output("late") } }
        val run = start(rig)
        repeat(3) { rig.utterance(); runCurrent(); advanceTimeBy(60_001) }
        assertEquals(CallEnd.FAILURES, run.await())
        assertTrue("late" !in rig.spoken)
    }

    @Test
    fun callMaxMinutesEndsTheCallUnderVirtualTime() = runTest {
        val rig = Rig(maxMinutes = 2)
        val run = start(rig)
        advanceTimeBy(119_000)
        runCurrent()
        assertTrue(run.isActive)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(CallEnd.MAX_MINUTES, run.await())
        assertEquals(1, rig.hangups.get())
    }

    @Test
    fun theFillerIsPlayedOnceWhileASlowReplyIsMade() = runTest {
        val rig = Rig()
        rig.say("hard question"); rig.brainWith { delay(4_000); BrainOutcome.Output("Here you go.") }
        val run = start(rig)
        runCurrent()
        rig.utterance()
        runCurrent()
        assertTrue(rig.audio.played.isEmpty())
        advanceTimeBy(CALL_FILLER_AFTER_MS + 100)
        assertEquals(1, rig.audio.played.size)
        advanceTimeBy(4_000)
        assertEquals(2, rig.audio.played.size)
        assertEquals(1, rig.logs.count { it.startsWith("call filler (wait)") })
        run.cancel()
    }

    private fun fillersSaid(rig: Rig) = rig.logs.filter { it.startsWith("call filler") }.map { it.substringAfter('"').substringBefore('"') }

    @Test
    fun fillersVaryAndNeverRepeatBackToBackAndComeOncePerTurn() = runTest {
        val rig = Rig(checkIns = emptyList())
        repeat(8) { rig.say("question $it"); rig.brainWith { delay(4_000); BrainOutcome.Output("Here you go.") } }
        val run = start(rig)
        repeat(8) { rig.utterance(); runCurrent(); advanceTimeBy(5_000) }
        val said = fillersSaid(rig)
        assertEquals(8, said.size)
        assertTrue(said.all { it in DEFAULT_CALL_FILLERS })
        assertTrue(said.zipWithNext().none { (a, b) -> a == b }, "$said")
        assertTrue(said.toSet().size > 1)
        assertEquals(16, rig.audio.played.size)
        run.cancel()
    }

    @Test
    fun theOwnersFillerListIsUsedAndASinglePhraseMayRepeat() {
        assertEquals(null, parseCallFillers(null))
        assertEquals(emptyList(), parseCallFillers(" OFF "))
        assertEquals(listOf("Hang on.", "One moment."), parseCallFillers("Hang on. | One moment.|"))
        val random = kotlin.random.Random(1)
        assertEquals("Hang on.", pickPhrase(listOf("Hang on."), "Hang on.", random))
        repeat(20) { assertEquals("b", pickPhrase(listOf("a", "b"), "a", random)) }
        assertEquals(null, pickPhrase(listOf("a", "b"), null, random) { false })
    }

    @Test
    fun aToolStartSaysACheckPhraseAndNoSecondFillerFollows() = runTest {
        val rig = Rig(checkIns = emptyList())
        rig.say("what is on my calendar")
        rig.brainWithTools { s, tool -> delay(300); tool("mcp__chat__read"); delay(4_000); s("You have two meetings."); BrainOutcome.Output("x") }
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(500)
        assertEquals(1, rig.audio.played.size)
        assertTrue(fillersSaid(rig).single() in DEFAULT_CALL_TOOL_FILLERS)
        advanceTimeBy(5_000)
        assertEquals(2, rig.audio.played.size)
        assertEquals(1, fillersSaid(rig).size)
        run.cancel()
    }

    @Test
    fun aToolStartAfterTheReplyBeganSaysNothing() = runTest {
        val rig = Rig(checkIns = emptyList())
        rig.say("check it")
        rig.brainWithTools { s, tool -> s("Sure, I will look at the calendar now. "); delay(100); tool("Read"); delay(3_000); BrainOutcome.Output("x") }
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(5_000)
        assertEquals(1, rig.audio.played.size)
        assertTrue(fillersSaid(rig).isEmpty())
        run.cancel()
    }

    @Test
    fun theReplyWaitsForTheFillerToFinish() = runTest {
        val rig = Rig(checkIns = emptyList())
        rig.audio.playMs = 1_000
        rig.say("slow one"); rig.brainWith { s -> delay(1_700); s("The answer is forty two."); BrainOutcome.Output("x") }
        val run = start(rig)
        rig.utterance()
        // the first sentence is ready at 1.7 s, while the filler (1.5 s to 2.5 s) plays: it waits
        advanceTimeBy(CALL_FILLER_AFTER_MS + 300)
        assertEquals(0, rig.audio.played.size)
        assertTrue(rig.logs.any { it.startsWith("call first sentence cut") })
        assertTrue(rig.logs.none { it.startsWith("call first sentence ") && !it.startsWith("call first sentence cut") }, "${rig.logs}")
        advanceTimeBy(800)
        assertEquals(1, rig.audio.played.size)
        advanceTimeBy(1_100)
        assertEquals(2, rig.audio.played.size)
        assertEquals(0, rig.audio.cancelled.get())
        run.cancel()
    }

    @Test
    fun aBargeInCutsTheFiller() = runTest {
        val rig = Rig(checkIns = emptyList())
        rig.audio.playMs = 3_000
        rig.say("slow one"); rig.brainWith { delay(20_000); BrainOutcome.Output("Too late.") }
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(CALL_FILLER_AFTER_MS + 500)
        assertEquals(1, fillersSaid(rig).size)
        rig.voice(800)
        runCurrent()
        assertEquals(1, rig.audio.cancelled.get())
        assertTrue(rig.audio.flushes.get() >= 1)
        assertTrue(rig.audio.played.isEmpty())
        run.cancel()
    }

    @Test
    fun fillersOffSaysNothingWhileWaiting() = runTest {
        val rig = Rig(fillers = emptyList(), checkIns = emptyList())
        rig.say("slow one")
        rig.brainWithTools { s, tool -> tool("Read"); delay(4_000); s("Done."); BrainOutcome.Output("x") }
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(6_000)
        assertEquals(1, rig.audio.played.size)
        assertTrue(fillersSaid(rig).isEmpty())
        assertTrue(rig.spoken.none { it in DEFAULT_CALL_TOOL_FILLERS || it == "Hmm, let me think." })
        run.cancel()
    }

    private fun checkInsSaid(rig: Rig) = rig.logs.count { it.startsWith("call check-in") }

    @Test
    fun aCheckInComesOnceAfterALongSilenceAndAgainOnlyAfterTheCallerSpeaks() = runTest {
        val rig = Rig()
        rig.say("hi"); rig.brain("Hello there.")
        val run = start(rig)
        advanceTimeBy(DEFAULT_CALL_CHECK_IN_SECONDS * 1_000L - 500)
        assertEquals(0, checkInsSaid(rig))
        advanceTimeBy(1_000)
        assertEquals(1, checkInsSaid(rig))
        assertEquals(1, rig.audio.played.size)
        advanceTimeBy(60_000)
        assertEquals(1, checkInsSaid(rig))
        rig.utterance()
        runCurrent()
        assertEquals(2, rig.audio.played.size)
        advanceTimeBy(DEFAULT_CALL_CHECK_IN_SECONDS * 1_000L + 500)
        assertEquals(2, checkInsSaid(rig))
        assertEquals(3, rig.audio.played.size)
        // a check-in is not a model turn
        rig.say("again"); rig.brain("Yes.")
        rig.utterance()
        runCurrent()
        assertTrue(rig.prompts.none { p -> DEFAULT_CALL_CHECK_INS.any { it in p } })
        run.cancel()
    }

    @Test
    fun noCheckInWhileTheCallerIsMidUtteranceOrTheBotIsSpeaking() = runTest {
        val rig = Rig()
        rig.audio.playMs = 12_000
        rig.say("tell me everything"); rig.brain("Here is the long story.")
        val run = start(rig)
        rig.silence(300)
        rig.voice(1_000)
        runCurrent()
        // speech without its end yet: the clock passes but nobody is cut in on
        advanceTimeBy(DEFAULT_CALL_CHECK_IN_SECONDS * 1_000L + 2_000)
        assertEquals(0, checkInsSaid(rig))
        rig.silence(900)
        runCurrent()
        // the reply plays for 12 s, longer than the check-in delay
        advanceTimeBy(11_000)
        assertEquals(0, checkInsSaid(rig))
        advanceTimeBy(1_500)
        assertEquals(1, rig.audio.played.size)
        advanceTimeBy(DEFAULT_CALL_CHECK_IN_SECONDS * 1_000L - 1_000)
        assertEquals(0, checkInsSaid(rig))
        advanceTimeBy(2_000)
        assertEquals(1, checkInsSaid(rig))
        run.cancel()
    }

    private fun backchannelsSaid(rig: Rig) = rig.logs.filter { it.startsWith("call backchannel") }.map { it.substringAfter('"').substringBefore('"') }

    // a first exchange, so the next utterance is not the call's first; then mid-thought pauses come from turnP < 0.5
    private fun TestScope.vadRig(backchannels: List<String> = DEFAULT_CALL_BACKCHANNELS): Pair<Rig, Deferred<CallEnd>> {
        val rig = Rig(checkIns = emptyList(), backchannels = backchannels, vad = true)
        rig.say("hi"); rig.brain("Hello there.")
        val run = start(rig)
        rig.utterance()
        runCurrent()
        assertEquals(1, rig.audio.played.size, "${rig.logs}")
        rig.turnP = 0.1f
        return rig to run
    }

    @Test
    fun aMidThoughtPauseGetsASoftBackchannelThatDoesNotSplitTheUtterance() = runTest {
        val (rig, run) = vadRig()
        rig.say("and then the second part")
        rig.voice(3_000); rig.silence(500)
        runCurrent()
        assertEquals(1, backchannelsSaid(rig).size, "${rig.logs}")
        assertTrue(backchannelsSaid(rig).single() in DEFAULT_CALL_BACKCHANNELS)
        assertTrue(rig.logs.single { it.startsWith("call backchannel") }.matches(Regex("call backchannel \".+\" at \\d+ ms into utterance")))
        assertEquals(2, rig.audio.played.size)
        // the caller goes on: same utterance, no barge-in, one transcript
        rig.voice(1_000); rig.turnP = 0.9f; rig.silence(900)
        runCurrent()
        assertEquals(2, rig.logs.count { it.startsWith("call heard") })
        assertTrue(rig.logs.none { it.startsWith("call barge-in") })
        assertTrue(rig.prompts.none { p -> DEFAULT_CALL_BACKCHANNELS.any { "You: $it" in p } })
        run.cancel()
    }

    @Test
    fun noBackchannelOnACompleteTurnAShortOneOrTheFirstUtterance() = runTest {
        val rig = Rig(checkIns = emptyList(), vad = true).also { it.turnP = 0.1f }
        rig.say("a long first thing"); rig.brain("Okay then.")
        val run = start(rig)
        // the call's first utterance pauses mid-thought: no backchannel
        rig.silence(300); rig.voice(3_000); rig.silence(500); rig.voice(500); rig.silence(2_000)
        runCurrent()
        assertTrue(backchannelsSaid(rig).isEmpty())
        // complete turn
        rig.turnP = 0.9f
        rig.say("done"); rig.brain("Good.")
        rig.voice(3_000); rig.silence(900)
        runCurrent()
        // too short so far
        rig.turnP = 0.1f
        rig.say("short"); rig.brain("Sure.")
        rig.voice(1_000); rig.silence(2_000)
        runCurrent()
        assertTrue(backchannelsSaid(rig).isEmpty(), "${rig.logs}")
        assertEquals(3, rig.logs.count { it.startsWith("call heard") })
        run.cancel()
    }

    @Test
    fun backchannelsAreRateLimitedAndNeverTheSameTwiceInARow() = runTest {
        val (rig, run) = vadRig()
        rig.voice(3_000); rig.silence(500)
        rig.voice(1_000); rig.silence(500) // 1.5 s later: too soon
        rig.voice(5_000); rig.silence(500) // over 6 s after the first
        rig.voice(6_000); rig.silence(500)
        runCurrent()
        val said = backchannelsSaid(rig)
        assertEquals(3, said.size, "${rig.logs}")
        assertTrue(said.zipWithNext().none { (a, b) -> a == b })
        run.cancel()
    }

    @Test
    fun theCallerResumingStopsTheBackchannelAtOnce() = runTest {
        val (rig, run) = vadRig()
        rig.audio.playMs = 1_000
        rig.voice(3_000); rig.silence(500)
        runCurrent()
        assertEquals(1, backchannelsSaid(rig).size)
        rig.voice(300)
        runCurrent()
        assertEquals(1, rig.audio.cancelled.get())
        assertTrue(rig.audio.flushes.get() >= 1)
        assertTrue(rig.logs.none { it.startsWith("call barge-in") })
        run.cancel()
    }

    @Test
    fun backchannelOffSaysNothing() = runTest {
        val (rig, run) = vadRig(backchannels = emptyList())
        rig.voice(3_000); rig.silence(500)
        runCurrent()
        assertTrue(backchannelsSaid(rig).isEmpty())
        assertEquals(1, rig.audio.played.size)
        run.cancel()
    }

    @Test
    fun cannedPhrasesLoseTheirPaddingAndBackchannelsPlaySofter() {
        val pcm = ByteArray(48_000) + tonePcm(200) + ByteArray(48_000)
        val trimmed = trimSilence(pcm)
        assertTrue(trimmed.size in tonePcm(200).size..tonePcm(280).size, "${trimmed.size}")
        assertEquals(pcm.size, trimSilence(ByteArray(pcm.size)).size)
        val loud = shorts(tonePcm(50)).maxOf { it.toInt() }
        val quiet = shorts(softer(tonePcm(50))).maxOf { it.toInt() }
        assertTrue(kotlin.math.abs(loud / 2 - quiet) <= 1, "$loud $quiet")
    }

    @Test
    fun checkInOffNeverChecksIn() = runTest {
        val rig = Rig(checkIns = emptyList())
        val run = start(rig)
        advanceTimeBy(120_000)
        assertEquals(0, checkInsSaid(rig))
        assertTrue(rig.audio.played.isEmpty())
        run.cancel()
    }

    @Test
    fun aQuickReplyNeverPlaysTheFiller() = runTest {
        val rig = Rig()
        rig.say("hi"); rig.brain("Hello.")
        val run = start(rig)
        rig.utterance()
        runCurrent()
        advanceTimeBy(5_000)
        assertEquals(1, rig.audio.played.size)
        run.cancel()
    }

    @Test
    fun theGreetingIsSpokenBeforeAnyoneTalks() = runTest {
        val rig = Rig()
        val run = start(rig, "Agent here.")
        runCurrent()
        assertEquals("Agent here.", rig.spoken.first())
        assertEquals(1, rig.audio.played.size)
        run.cancel()
    }

    @Test
    fun theSummaryIsPostedToTheOwnerConversation() = runTest {
        val rig = Rig()
        rig.say("deploy the thing tomorrow"); rig.brain("Okay, tomorrow.")
        rig.brain("Owner asked to deploy tomorrow; agreed.")
        val loop = rig.loop()
        val run = async { loop.run() }
        rig.utterance()
        runCurrent()
        run.cancel()
        loop.postSummary()
        assertEquals(listOf("call notes: Owner asked to deploy tomorrow; agreed."), rig.notes.toList())
        assertTrue("deploy the thing tomorrow" in rig.prompts.last() && "Summarize" in rig.prompts.last())
    }

    @Test
    fun aFailedSummaryFallsBackToTheLastThingTheOwnerSaidAndAnEmptyCallPostsNothing() = runTest {
        val rig = Rig()
        rig.say("remind me about milk"); rig.brain("Sure.")
        rig.brainWith { BrainOutcome.Failed("down") }
        val loop = rig.loop()
        val run = async { loop.run() }
        rig.utterance()
        runCurrent()
        run.cancel()
        loop.postSummary()
        assertTrue(rig.notes.single().startsWith("call notes: ") && "remind me about milk" in rig.notes.single())

        val quiet = Rig()
        quiet.loop().postSummary()
        assertTrue(quiet.notes.isEmpty())
    }

    private suspend fun (suspend (String) -> Unit).write(vararg pieces: String) = pieces.forEach { this(it) }

    @Test
    fun streamedSentencesArePlayedInOrderAsEachIsCompleteBeforeTheResult() = runTest {
        val rig = Rig(FakeAudio().also { it.playMs = 500 })
        rig.say("tell me about the build")
        rig.brainWith { s ->
            s.write("The build is ", "green on main. ", "Two tests ")
            delay(3_000)
            s.write("were flaky but passed on retry. ")
            delay(3_000)
            BrainOutcome.Output("The build is green on main. Two tests were flaky but passed on retry.")
        }
        val run = start(rig)
        rig.utterance()
        runCurrent()
        assertEquals(listOf("The build is green on main."), rig.spoken.filter { it !in canned })
        advanceTimeBy(600)
        assertEquals(1, rig.audio.played.size)
        advanceTimeBy(3_000)
        assertEquals(listOf("The build is green on main.", "Two tests were flaky but passed on retry."), rig.spoken.filter { it !in canned })
        // both played while the brain is still before its result (at 6 s)
        assertEquals(2, rig.audio.played.size)
        assertTrue(testScheduler.currentTime < 6_000)
        run.cancel()
    }

    @Test
    fun aStreamedSentencePlaysItsFirstChunkBeforeSynthesisEnds() = runTest {
        val finished = CopyOnWriteArrayList<String>()
        val rig = Rig(stream = { text, emit ->
            emit(ByteArray(960)); delay(1_000); emit(ByteArray(1_920)); finished += text; true
        })
        rig.say("hi"); rig.brain("Hello there, Sam.")
        val run = start(rig)
        rig.utterance()
        runCurrent()
        assertEquals(listOf(960), rig.audio.played)
        assertTrue(finished.isEmpty())
        advanceTimeBy(1_100)
        assertEquals(listOf(960, 1_920), rig.audio.played)
        assertEquals(listOf("Hello there, Sam."), finished)
        run.cancel()
    }

    @Test
    fun aBargeInCancelsTheSentenceStillStreaming() = runTest {
        val streamCancelled = AtomicInteger()
        val rig = Rig(stream = { text, emit ->
            if (text == "Four.") { emit(ByteArray(960)); true } else {
                emit(ByteArray(960))
                try { delay(10_000) } catch (e: CancellationException) { streamCancelled.incrementAndGet(); throw e }
                emit(ByteArray(960)); true
            }
        })
        rig.say("tell me a story"); rig.brain("Once upon a time there was a hobbit.")
        rig.say("what is two plus two"); rig.brain("Four.")
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(1_500)
        assertEquals(listOf(960), rig.audio.played)
        rig.voice(800)
        rig.silence(900)
        runCurrent()
        assertEquals(1, streamCancelled.get())
        assertTrue(rig.audio.flushes.get() >= 1)
        assertEquals(listOf(960, 960), rig.audio.played)
        run.cancel()
    }

    @Test
    fun theFillerIsNotPlayedWhenTheFirstSentenceStreamsInTime() = runTest {
        val rig = Rig()
        rig.say("hard question")
        rig.brainWith { s -> s.write("Here is the first part. "); delay(4_000); s.write("And the rest of it."); BrainOutcome.Output("x") }
        val run = start(rig)
        runCurrent()
        rig.utterance()
        advanceTimeBy(6_000)
        assertEquals(2, rig.audio.played.size)
        run.cancel()
    }

    @Test
    fun withoutPartialsTheWholeResultIsStillSpokenSentenceBySentence() = runTest {
        val rig = Rig()
        rig.say("hi"); rig.brain("Hello there, Sam. The deploy finished at noon.")
        val run = start(rig)
        rig.utterance()
        runCurrent()
        assertEquals(listOf("Hello there, Sam.", "The deploy finished at noon."), rig.spoken.filter { it !in canned })
        assertEquals(2, rig.audio.played.size)
        run.cancel()
    }

    @Test
    fun aBargeInMidReplyStopsPlaybackDropsTheQueueAndOnlyPlayedSentencesAreRemembered() = runTest {
        val rig = Rig(FakeAudio().also { it.playMs = 5_000 })
        rig.say("tell me a story")
        rig.brainWith { s -> s.write("Once upon a time there was a hobbit. ", "He lived in a hole in the ground. ", "It was a comfortable hole. "); delay(20_000); BrainOutcome.Output("late") }
        rig.say("stop, what is two plus two"); rig.brain("Four, of course.")
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(6_000) // the first sentence played, the second is playing
        assertEquals(1, rig.audio.played.size)
        rig.audio.playMs = 0
        rig.voice(800)
        rig.silence(900)
        runCurrent()
        assertEquals(1, rig.audio.cancelled.get())
        assertTrue(rig.audio.flushes.get() >= 1)
        // the third sentence was never played; the next turn got its own reply
        assertEquals(listOf(960 * 50, 960 * 50), rig.audio.played)
        assertTrue("Four, of course." in rig.spoken)
        assertTrue("You: Once upon a time there was a hobbit." in rig.prompts.last())
        assertTrue("comfortable hole" !in rig.prompts.last() && "hole in the ground" !in rig.prompts.last())
        run.cancel()
    }

    @Test
    fun anOnsetInTheGapBetweenSentencesBargesIn() = runTest {
        val rig = Rig(FakeAudio().also { it.playMs = 500 })
        rig.say("tell me two things")
        rig.brainWith { s -> s.write("The first thing is this. "); delay(10_000); s.write("The second thing is that."); BrainOutcome.Output("x") }
        val run = start(rig)
        rig.utterance()
        advanceTimeBy(1_000) // the first sentence finished, the brain is still writing
        assertEquals(1, rig.audio.played.size)
        rig.voice(100)
        runCurrent()
        assertTrue(rig.audio.flushes.get() >= 1)
        advanceTimeBy(15_000)
        assertTrue("The second thing is that." !in rig.spoken)
        run.cancel()
    }

    @Test
    fun passIsNeverSpokenAndAGoodbyeSplitAcrossChunksEndsTheCall() = runTest {
        val rig = Rig()
        rig.say("nothing"); rig.brainWith { s -> s.write("PA", "SS"); BrainOutcome.Output("PASS") }
        rig.say("thanks, bye"); rig.brainWith { s -> s.write("Talk to you later, Sam. GOOD", "BYE"); BrainOutcome.Output("Talk to you later, Sam. GOODBYE") }
        val run = start(rig)
        rig.utterance(); runCurrent()
        assertTrue(rig.spoken.none { "PASS" in it })
        assertTrue(rig.audio.played.isEmpty())
        rig.utterance(); runCurrent()
        assertEquals(CallEnd.GOODBYE, run.await())
        assertEquals(1, rig.hangups.get())
    }

    @Test
    fun theReplyCapDropsSentencesPastIt() = runTest {
        val rig = Rig()
        val long = "This sentence is exactly about fifty characters ok. "
        rig.say("go on"); rig.brainWith { s -> repeat(10) { s.write(long) }; BrainOutcome.Output("x") }
        val run = start(rig)
        rig.utterance(); runCurrent()
        val said = rig.spoken.filter { it !in canned }
        assertTrue(said.sumOf { it.length } <= CALL_REPLY_CHARS)
        assertEquals(CALL_REPLY_CHARS / long.trim().length, said.size)
        run.cancel()
    }

    @Test
    fun failedSentencesInOneReplyCountAsOneFailure() = runTest {
        val rig = Rig().also { it.speakResult = null }
        rig.say("a"); rig.brain("First sentence here. Second sentence here. Third sentence here.")
        rig.say("b"); rig.brain("Another one fails. And this too. And this.")
        val run = start(rig)
        repeat(2) { rig.utterance(); runCurrent() }
        assertTrue(run.isActive)
        assertEquals(0, rig.hangups.get())
        run.cancel()
    }

    @Test
    fun sentenceSplitterEdgeCases() {
        fun split(vararg chunks: String): List<String> {
            val s = SentenceSplitter()
            return chunks.flatMap { s.feed(it) } + listOfNotNull(s.finish())
        }
        assertEquals(listOf("It costs 3.5 euros per month.", "That is cheap."), split("It costs 3", ".", "5 euros per month. That is cheap."))
        assertEquals(listOf("Dr. Watson met Mr. Holmes today.", "They talked, e.g. about tea."), split("Dr. Watson met Mr. Holmes today. They talked, e.g. about tea."))
        assertEquals(listOf("See example.com/a?b=1 for the docs.", "Or ask J. R. R. Tolkien."), split("See example.com/a?b=1 for the docs. Or ask J. R. R. Tolkien."))
        assertEquals(listOf("Yes. That works for me.", "no trailing punctuation"), split("Yes. That works for me. no trailing punctuation"))
        assertEquals(listOf("Ok!", ), split("Ok!"))
        assertEquals(listOf("First line of text", "Hi. Second line here."), split("First line of text\nHi.\nSecond line here."))
        assertEquals(listOf("Really?! I did not know that."), split("Really?! I did not know that."))
        assertEquals(listOf("He said \"stop now please.\"", "Then left."), split("He said \"stop now please.\" Then left."))
        val s = SentenceSplitter()
        assertEquals(listOf("The first one is done."), s.feed("The first one is done. The sec"))
        assertEquals(emptyList(), s.feed("ond one is not"))
    }

    @Test
    fun sentenceSplitterCutsOnlyTheFirstChunkAtAClause() {
        fun split(vararg chunks: String): List<String> {
            val s = SentenceSplitter()
            return chunks.flatMap { s.feed(it) } + listOfNotNull(s.finish())
        }
        // first chunk at a comma once 20 characters are in; later chunks only at sentence ends
        assertEquals(listOf("Sure, I can look into that,", "it takes a minute, maybe two.", "Then, we can talk, okay?"),
            split("Sure, I can look into ", "that, it takes a minute, maybe two. Then, we can talk, okay?"))
        val s = SentenceSplitter()
        assertEquals(listOf("The meeting moved to Friday,"), s.feed("The meeting moved to Friday, so we have"))
        // a short "Hi," is not cut alone, it merges into the first chunk
        assertEquals(listOf("Hi, the order shipped today;", "it arrives Monday."), split("Hi, the order shipped today; it arrives Monday."))
        // never inside 1,000 or 3:30, also when the number is split across deltas
        assertEquals(listOf("It costs about 1,000 euros a month,", "all in."), split("It costs about 1,", "000 euros a month", ", all in."))
        assertEquals(listOf("Version 3.5 costs 1,000 euros a month."), split("Version 3.5 costs 1,000 euros a month."))
        // dashes and colons followed by a space cut too, 3:30 does not
        assertEquals(listOf("We meet at 3:30 in the lobby —", "bring your badge."), split("We meet at 3:30 in the lobby — bring your badge."))
        assertEquals(listOf("Here is what I found:", "two flights tomorrow."), split("Here is what I found: two flights tomorrow."))
    }

    private class FakeCall : CallSession {
        val mutable = MutableStateFlow(CallState())
        override val state: StateFlow<CallState> = mutable.asStateFlow()
        override val transitions: Flow<CallState> = mutable
        override val videos: StateFlow<CallVideos> = MutableStateFlow(CallVideos())
        val accepts = AtomicInteger()
        val declines = AtomicInteger()
        val hangups = AtomicInteger()

        fun ring(peer: String, id: String = "call-1") {
            mutable.value = CallState(phase = CallPhase.Incoming, callId = id, peer = peer, direction = CallDirection.Incoming)
        }

        override fun startCall(peer: String, video: Boolean) = Unit
        override fun accept() { accepts.incrementAndGet(); mutable.value = mutable.value.copy(phase = CallPhase.Connected) }
        override fun decline() { declines.incrementAndGet(); mutable.value = mutable.value.copy(phase = CallPhase.Ended(CallEndReason.Declined)) }
        override fun hangup() { hangups.incrementAndGet(); mutable.value = mutable.value.copy(phase = CallPhase.Ended(CallEndReason.Hangup(remote = false))) }
        override fun setMuted(muted: Boolean) = Unit
        override fun setVideo(on: Boolean) = Unit
        override fun switchCamera() = Unit
        override fun setAudioRoute(route: AudioRoute) = Unit
    }

    private fun inbound(call: FakeCall, converse: suspend (OdinId) -> Unit = {}, enabled: Boolean = true, ready: Boolean = true, single: Mutex = Mutex()) =
        InboundCalls(setOf(OdinId(owner)), enabled, call, single, converse, { ready }, acceptDelayMs = 1_000, connectTimeoutMs = 5_000)

    @Test
    fun anOperatorCallIsAnsweredAfterASecondAndTheLoopRuns() = runTest {
        val call = FakeCall()
        val conversed = CopyOnWriteArrayList<String>()
        call.ring(owner)
        val handled = async { inbound(call, { conversed += it.toString() }).handle(call.state.value) }
        runCurrent()
        assertEquals(0, call.accepts.get())
        advanceTimeBy(999); runCurrent()
        assertEquals(0, call.accepts.get())
        advanceTimeBy(2); runCurrent()
        handled.await()
        assertEquals(1, call.accepts.get())
        assertEquals(0, call.declines.get())
        assertEquals(listOf(owner), conversed.toList())
        assertEquals(1, call.hangups.get())
    }

    @Test
    fun aStrangerIsDeclinedImmediately() = runTest {
        val call = FakeCall()
        call.ring("stranger.example.org")
        inbound(call).handle(call.state.value)
        assertEquals(1, call.declines.get())
        assertEquals(0, call.accepts.get())
        assertEquals(0, testScheduler.currentTime)
    }

    @Test
    fun aCallWhileAlreadyInACallIsDeclined() = runTest {
        val call = FakeCall()
        val busy = Mutex().also { it.tryLock() }
        call.ring(owner)
        inbound(call, single = busy).handle(call.state.value)
        assertEquals(1, call.declines.get())
        assertEquals(0, call.accepts.get())
    }

    @Test
    fun anOperatorIsDeclinedWhenCallsAreOffOrTheLoopIsNotWired() = runTest {
        val off = FakeCall().also { it.ring(owner) }
        inbound(off, enabled = false).handle(off.state.value)
        val unwired = FakeCall().also { it.ring(owner) }
        inbound(unwired, ready = false).handle(unwired.state.value)
        for (call in listOf(off, unwired)) {
            assertEquals(1, call.declines.get())
            assertEquals(0, call.accepts.get())
        }
    }

    @Test
    fun aCallerWhoHangsUpBeforeTheAnswerIsNotAnswered() = runTest {
        val call = FakeCall()
        call.ring(owner)
        val handled = async { inbound(call).handle(call.state.value) }
        runCurrent()
        call.mutable.value = call.mutable.value.copy(phase = CallPhase.Ended(CallEndReason.Cancelled))
        advanceTimeBy(2_000)
        handled.await()
        assertEquals(0, call.accepts.get())
        assertEquals(0, call.hangups.get())
    }

    @Test
    fun startHandlesEachRingingCallOnce() = runTest {
        val call = FakeCall()
        val conversed = AtomicInteger()
        val watcher = inbound(call, { conversed.incrementAndGet() }).start(this)
        runCurrent()
        call.ring(owner)
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(1, conversed.get())
        call.ring(owner, "call-2")
        advanceTimeBy(1_500)
        runCurrent()
        assertEquals(2, conversed.get())
        watcher.cancel()
    }

    private fun runWithin(timeoutMs: Long, body: () -> Unit) {
        var failure: Throwable? = null
        val worker = Thread({ try { body() } catch (e: Throwable) { failure = e } }, "native-test").apply { isDaemon = true }
        worker.start()
        worker.join(timeoutMs)
        if (worker.isAlive) throw AssertionError("test body still running after $timeoutMs ms:\n" + worker.stackTrace.joinToString("\n") { "  at $it" })
        failure?.let { throw it }
    }

    @Test
    fun theCalleeLoopHearsAToneAnswersAndTheCallerHearsTheAnswer() = runWithin(180_000) {
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val callerPlayer = PcmPlayer()
            val calleePlayer = PcmPlayer()
            val callerRemote = RemoteAudio()
            val calleeRemote = RemoteAudio()
            try {
                val net = LoopbackSignaling()
                val callerFactory = CallEngineFactory { WebRtcJavaCallEngine(emptyList(), HeadlessAudioDeviceModule(), audioSource = { callerPlayer.source }, remoteAudioSink = callerRemote, renderVideo = false) }
                val calleeFactory = CallEngineFactory { WebRtcJavaCallEngine(emptyList(), HeadlessAudioDeviceModule(), audioSource = { calleePlayer.source }, remoteAudioSink = calleeRemote, renderVideo = false) }
                val caller = CallController("frodo.baggins.demo.rocks", net.endpoint("frodo.baggins.demo.rocks"), callerFactory, scope)
                val callee = CallController(owner, net.endpoint(owner), calleeFactory, scope)

                val heardMs = AtomicInteger(-1)
                val loop = CallTurnLoop(
                    peer = "frodo.baggins.demo.rocks", nickname = "agent", frames = calleeRemote.frames, audio = calleePlayer,
                    transcribe = { wav, _ ->
                        val ms = (wav.size - 44) / 2 / 16
                        heardMs.set(ms)
                        if (ms in 500..2_500) "hello" else ""
                    },
                    brain = { _, _, _, _ -> BrainOutcome.Output("hi GOODBYE") },
                    speak = { tonePcm(600) },
                    command = { null },
                    postNotes = { },
                    hangup = callee::hangup,
                    tailMs = 300,
                )
                val ended = async { loop.run() }

                caller.startCall(owner, video = false)
                withTimeout(15_000) { callee.state.first { it.phase == CallPhase.Incoming && it.pendingOfferSdp != null } }
                callee.accept()
                withTimeout(30_000) {
                    caller.state.first { it.phase == CallPhase.Connected }
                    callee.state.first { it.phase == CallPhase.Connected }
                }
                delay(1_500)

                val answer = async { withTimeout(30_000) { callerRemote.frames.first { rms(it) > 0.05 } } }
                callerPlayer.play(tonePcm(1_000))
                assertTrue(rms(answer.await()) > 0.05)
                assertEquals(CallEnd.GOODBYE, withTimeout(30_000) { ended.await() })
                assertTrue(heardMs.get() in 500..2_500, "utterance length ${heardMs.get()} ms")

                withTimeout(10_000) {
                    caller.state.first { it.phase is CallPhase.Ended }
                    callee.state.first { it.phase is CallPhase.Ended }
                }
                caller.close()
                callee.close()
            } finally {
                scope.coroutineContext[Job]!!.cancelAndJoin()
                callerPlayer.stop()
                calleePlayer.stop()
            }
        }
    }
}
