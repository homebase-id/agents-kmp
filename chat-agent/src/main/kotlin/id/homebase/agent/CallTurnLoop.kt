package id.homebase.agent

import id.homebase.api.util.truncateToCodePoints
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

// what the bot says while a reply is made or when a tool starts (one a turn), and once after a long silence; never twice in a row
val DEFAULT_CALL_FILLERS = listOf("Hmm...", "Okay...", "Yeah...", "Mm-hmm.", "Right...", "Hmm, let me think.")
val DEFAULT_CALL_TOOL_FILLERS = listOf("Let me check that.", "One sec, I'll look.", "Let me look that up.", "Checking now.")
val DEFAULT_CALL_CHECK_INS = listOf("You still there?", "Are you still with me?", "Hello? Still there?")
const val DEFAULT_CALL_CHECK_IN_SECONDS = 8
// played softly while the caller pauses mid-thought, like a listener on the phone
val DEFAULT_CALL_BACKCHANNELS = listOf("Mm-hmm.", "Mhm.", "Yeah.", "Right.", "Okay.")
const val CALL_BACKCHANNEL_AFTER_SPEECH_MS = 2_500L
const val CALL_BACKCHANNEL_EVERY_MS = 6_000L
const val DEFAULT_CALL_MAX_MINUTES = 15
const val CALL_BRAIN_TIMEOUT_MS = 60_000L
const val CALL_FILLER_AFTER_MS = 1_500L
const val CALL_MAX_FAILURES = 3
const val CALL_TTS_TIMEOUT_MS = 30_000L
const val CALL_REPLY_CHARS = 300
private const val CALL_HISTORY_TURNS = 6
private const val CALL_NOTES_CODEPOINTS = 300
private const val LOSING_YOU = "I'm losing you."

// callFiller=: unset = the built-in sets, off = none, else the owner's phrases separated by |
fun parseCallFillers(value: String?): List<String>? = when {
    value.isNullOrBlank() -> null
    value.trim().equals("off", ignoreCase = true) -> emptyList()
    else -> value.split('|').map { it.trim() }.filter { it.isNotEmpty() }
}

private const val CANNED_WINDOW = CALL_SAMPLE_RATE / 100

// Cuts the TTS's leading and trailing silence (Pocket TTS pads a short phrase with 0.3 to 0.6 s each side), keeping 20 ms before
// and 50 ms after the first and last 10 ms window above a tenth of the loudest one.
fun trimSilence(pcm: ByteArray): ByteArray {
    val windows = pcm.size / 2 / CANNED_WINDOW
    if (windows == 0) return pcm
    val level = DoubleArray(windows) { w ->
        var sum = 0.0
        for (i in 0 until CANNED_WINDOW) { val k = 2 * (w * CANNED_WINDOW + i); val v = ((pcm[k].toInt() and 0xff) or (pcm[k + 1].toInt() shl 8)).toShort().toDouble(); sum += v * v }
        sum
    }
    val peak = level.max()
    if (peak <= 0.0) return pcm
    val first = level.indexOfFirst { it > peak / 100 } // energy, so a tenth of the RMS
    val last = level.indexOfLast { it > peak / 100 }
    val from = (first - 2).coerceAtLeast(0) * CANNED_WINDOW * 2
    val to = ((last + 6).coerceAtMost(windows) * CANNED_WINDOW * 2).coerceAtMost(pcm.size)
    return pcm.copyOfRange(from, to)
}

// half the amplitude, about -6 dB
fun softer(pcm: ByteArray): ByteArray = ByteArray(pcm.size).also { out ->
    for (k in 0 until pcm.size - 1 step 2) {
        val v = ((pcm[k].toInt() and 0xff) or (pcm[k + 1].toInt() shl 8)).toShort() / 2
        out[k] = (v and 0xff).toByte(); out[k + 1] = ((v shr 8) and 0xff).toByte()
    }
}

// a phrase from those ready, not the last one said unless it is the only one
fun pickPhrase(phrases: List<String>, last: String?, random: Random, ready: (String) -> Boolean = { true }): String? =
    phrases.filter(ready).let { p -> p.filter { it != last }.ifEmpty { p } }.randomOrNull(random)

enum class CallEnd { GOODBYE, MAX_MINUTES, FAILURES }

interface CallAudioOut {
    suspend fun play(pcm: ByteArray)
    // one sentence as it streams in, played back to back
    suspend fun play(chunks: Flow<ByteArray>) = chunks.collect { play(it) }
    fun flush()
}

private val NOISE_TAG = Regex("[\\[(*][^\\])*]{0,40}[\\])*]")
private val GOODBYE = Regex("\\bgoodbye\\b", RegexOption.IGNORE_CASE)
private val PUNCTUATION = Regex("[^\\p{L}\\p{N} ]")
private val VOICE_COMMANDS = setOf("status", "cancel", "new")

private const val SENTENCE_MIN_CHARS = 12
private const val CLAUSE_MIN_CHARS = 20
private val ABBREVIATIONS = setOf("mr", "mrs", "ms", "dr", "prof", "st", "jr", "sr", "vs", "e.g", "i.e", "approx", "no", "fig", "inc", "ltd", "co")

// Cuts streamed text into sentences as soon as each is complete: after . ! ? (and closing quotes or brackets) followed by whitespace, or
// at a newline. Not after a known abbreviation or a single-letter initial, and never inside 3.5 (the dot must be followed by a space).
// A piece under SENTENCE_MIN_CHARS is kept and merged with the next one; finish() gives the rest, however short.
// Until the first piece is out it also cuts at a clause end (, ; : or an em/en dash, followed by whitespace) once the piece has
// CLAUSE_MIN_CHARS, so speech starts before the first sentence is finished; 1,000 and 3:30 are never cut (no space after the mark).
class SentenceSplitter(private val minChars: Int = SENTENCE_MIN_CHARS, private val clauseMinChars: Int = CLAUSE_MIN_CHARS) {
    private val buffer = StringBuilder()
    private var emitted = false
    // where the next search for a sentence end starts (everything before it was checked)
    private var scanned = 0

    fun feed(text: String): List<String> {
        buffer.append(text)
        val out = ArrayList<String>()
        var i = scanned
        while (i < buffer.length) {
            val c = buffer[i]
            val cut = when {
                c == '\n' -> i
                c == '.' || c == '!' || c == '?' -> {
                    var j = i + 1
                    while (j < buffer.length && buffer[j] in ".!?\"')]”’") j++
                    when {
                        j >= buffer.length -> break // can't tell yet: "3." may become "3.5"
                        !buffer[j].isWhitespace() -> { i = j; continue }
                        c == '.' && abbreviation(i) -> -1
                        else -> j - 1
                    }
                }
                !emitted && c in ",;:—–" -> when {
                    i + 1 >= buffer.length -> break // can't tell yet: "1," may become "1,000"
                    buffer[i + 1].isWhitespace() && buffer.substring(0, i + 1).replace(WHITESPACE, " ").trim().length >= clauseMinChars -> i
                    else -> -1
                }
                else -> -1
            }
            if (cut >= 0) {
                val piece = buffer.substring(0, cut + 1).replace(WHITESPACE, " ").trim()
                if (piece.length >= minChars) {
                    out += piece
                    emitted = true
                    buffer.delete(0, cut + 1)
                    i = 0
                    continue
                }
                if (piece.isEmpty()) { buffer.delete(0, cut + 1); i = 0; continue }
                if (buffer[cut] == '\n') buffer.setCharAt(cut, ' ')
            }
            i++
        }
        scanned = i
        return out
    }

    fun finish(): String? = buffer.toString().replace(WHITESPACE, " ").trim().also { buffer.clear(); scanned = 0; emitted = false }.takeIf { it.isNotEmpty() }

    private fun abbreviation(dot: Int): Boolean {
        var start = dot
        while (start > 0 && !buffer[start - 1].isWhitespace()) start--
        val word = buffer.substring(start, dot).trimStart('(', '"', '\'').lowercase()
        return word in ABBREVIATIONS || (word.length == 1 && word[0].isLetter())
    }
}

private fun elapsedMs(since: Long) = (System.nanoTime() - since) / 1_000_000

fun cleanTranscript(raw: String): String? =
    raw.replace(NOISE_TAG, " ").replace(WHITESPACE, " ").trim().takeIf { it.isNotEmpty() }

fun spokenCommand(text: String, nickname: String): OperatorCommand? {
    val words = text.lowercase().replace(PUNCTUATION, " ").trim().split(WHITESPACE)
    if (words.size !in 1..2 || words.first() !in VOICE_COMMANDS) return null
    return parseOperatorCommand("@$nickname ${words.joinToString(" ")}", nickname)
}

class CallTurnLoop(
    private val peer: String,
    private val nickname: String,
    private val frames: Flow<ShortArray>,
    private val audio: CallAudioOut,
    private val transcribe: suspend (ByteArray, String) -> String?,
    // (the call context with history, the caller's new utterance, the reply's text as it is written, the name of each tool it starts): a
    // live brain sends the context to a fresh process, then only utterances
    private val brain: suspend (String, String, suspend (String) -> Unit, suspend (String) -> Unit) -> BrainOutcome,
    private val speak: suspend (String) -> ByteArray?,
    // a reply's sentences, chunk by chunk as they are synthesized; null = each sentence through speak as one chunk
    speakStream: PcmStream? = null,
    private val command: suspend (OperatorCommand) -> String?,
    private val postNotes: suspend (String) -> Unit,
    private val summarize: suspend (String) -> BrainOutcome = { brain(it, it, {}, {}) },
    private val hangup: () -> Unit,
    private val fillers: List<String> = DEFAULT_CALL_FILLERS,
    private val toolFillers: List<String> = DEFAULT_CALL_TOOL_FILLERS,
    private val checkIns: List<String> = DEFAULT_CALL_CHECK_INS,
    private val checkInMs: Long = DEFAULT_CALL_CHECK_IN_SECONDS * 1_000L,
    private val backchannels: List<String> = DEFAULT_CALL_BACKCHANNELS,
    private val random: Random = Random.Default,
    private val maxMinutes: Int = DEFAULT_CALL_MAX_MINUTES,
    private val persona: String? = null,
    private val brainTimeoutMs: Long = CALL_BRAIN_TIMEOUT_MS,
    private val fillerAfterMs: Long = CALL_FILLER_AFTER_MS,
    private val tailMs: Long = CALL_TAIL_MS,
    private val log: (String) -> Unit = {},
    // (is the bot speaking) -> the turn segmenter: silero + smart-turn when the models load
    private val newSegmenter: (() -> Boolean) -> AudioSegmenter = { callSegmenter(log, agentSpeaking = it) },
) {
    private class Turn(val owner: Boolean, val text: String)

    private val stream: PcmStream = speakStream ?: wholePcmStream(speak)
    private val turns = ArrayList<Turn>()
    private val failures = AtomicInteger()
    @Volatile private var reply: Job? = null
    // the canned phrases, synthesized once after the greeting so they play at once
    private val canned = ConcurrentHashMap<String, ByteArray>()
    private val soft = ConcurrentHashMap<String, ByteArray>()
    @Volatile private var backchannel: Job? = null
    private var lastBackchannel: String? = null
    private var lastBackchannelAt: Long? = null
    private var utterancesDone = 0
    @Volatile private var lastFiller: String? = null
    @Volatile private var lastCheckIn: String? = null
    @Volatile private var checkIn: Job? = null
    private lateinit var call: CoroutineScope
    private var over: Deferred<CallEnd>? = null
    private lateinit var segmenter: AudioSegmenter
    private val playing = AtomicInteger()

    suspend fun run(greeting: String? = null): CallEnd = coroutineScope {
        val ended = CompletableDeferred<CallEnd>()
        over = ended
        val utterances = Channel<Utterance>(Channel.UNLIMITED)
        call = this
        segmenter = newSegmenter { playing.get() > 0 }
        launch {
            delay(maxMinutes * 60_000L)
            log("call reached callMaxMinutes=$maxMinutes")
            hangup()
            ended.complete(CallEnd.MAX_MINUTES)
        }
        launch {
            frames.collect { chunk ->
                for (event in segmenter.feed(chunk)) when (event) {
                    is SegmentEvent.Onset -> { stopBackchannel(); if (playing.get() > 0) bargeIn(); armCheckIn() }
                    is SegmentEvent.Done -> { stopBackchannel(); utterancesDone++; bargeIn(); checkIn?.cancel(); utterances.trySend(event.utterance) }
                    is SegmentEvent.Pause -> backchannel(event)
                    SegmentEvent.Resume -> stopBackchannel()
                }
            }
        }
        launch {
            for (utterance in utterances) heard(utterance, ended)
        }
        val warm = launch(start = CoroutineStart.LAZY) {
            for (phrase in (fillers + toolFillers + checkIns + backchannels).distinct()) speakQuietly(phrase)?.let { pcm ->
                val trimmed = trimSilence(pcm)
                if (phrase in backchannels) soft[phrase] = softer(trimmed)
                if (phrase in fillers || phrase in toolFillers || phrase in checkIns) canned[phrase] = trimmed
            }
        }
        reply = launch {
            try {
                if (greeting != null) say(greeting)
            } finally {
                warm.start()
                armCheckIn()
            }
        }
        ended.await().also { coroutineContext.cancelChildren() }
    }

    // One check-in per silence: checkInMs after the bot last finished a turn (or the caller's last onset) with nobody speaking and no
    // turn in progress. Not re-armed by itself, only by the caller's next onset or turn. Barge-in cuts it; never in the call history.
    private fun armCheckIn() {
        checkIn?.cancel()
        // a turn's cleanup after the call ended (its children are being cancelled) must not start anything new
        if (checkIns.isEmpty() || over?.isCompleted != false) return
        checkIn = call.launch {
            delay(checkInMs)
            if (segmenter.inSpeech || reply?.isActive == true || playing.get() > 0) return@launch
            val text = pickPhrase(checkIns, lastCheckIn, random)?.also { lastCheckIn = it } ?: return@launch
            log("call check-in \"$text\" after ${checkInMs / 1000} s silence")
            reply = call.launch { canned[text]?.let { play(it) } ?: say(text) }
        }
    }

    // A soft "mm-hmm" in a mid-thought pause of a caller who has talked for a while: not in the call's first utterance, at most one every
    // CALL_BACKCHANNEL_EVERY_MS, never while the bot speaks or works on a reply. It is not the bot speaking (the segmenter and barge-in
    // ignore it, so the caller's utterance goes on), it never reaches the call history, and the caller speaking again stops it at once.
    private fun backchannel(pause: SegmentEvent.Pause) {
        if (backchannels.isEmpty() || utterancesDone == 0 || pause.speechMs < CALL_BACKCHANNEL_AFTER_SPEECH_MS) return
        if (lastBackchannelAt?.let { pause.atMs - it < CALL_BACKCHANNEL_EVERY_MS } == true || playing.get() > 0 || reply?.isActive == true) return
        val phrase = pickPhrase(backchannels, lastBackchannel, random) { soft.containsKey(it) } ?: return
        lastBackchannel = phrase
        lastBackchannelAt = pause.atMs
        log("call backchannel \"$phrase\" at ${pause.speechMs} ms into utterance")
        backchannel = call.launch { audio.play(soft.getValue(phrase)) }
    }

    private fun stopBackchannel() {
        val active = backchannel?.takeIf { it.isActive } ?: return
        active.cancel()
        audio.flush()
    }

    private fun bargeIn() {
        val active = reply?.takeIf { it.isActive } ?: return
        active.cancel()
        audio.flush()
        log("call barge-in")
    }

    private suspend fun speakQuietly(text: String): ByteArray? = try {
        speak(text)?.takeIf { it.isNotEmpty() }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("call speak failed: ${e.message}")
        null
    }

    private suspend fun streamQuietly(text: String, emit: (ByteArray) -> Unit): Boolean = try {
        stream(text, emit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("call speak failed: ${e.message}")
        false
    }

    private suspend fun say(text: String): Boolean {
        val pcm = speakQuietly(text)
        if (pcm == null) return false
        play(pcm)
        return true
    }

    private suspend fun play(pcm: ByteArray) {
        playing.incrementAndGet()
        try {
            audio.play(pcm)
        } finally {
            playing.decrementAndGet()
        }
    }

    private suspend fun play(chunks: Flow<ByteArray>) {
        playing.incrementAndGet()
        try {
            audio.play(chunks)
        } finally {
            playing.decrementAndGet()
        }
    }

    private suspend fun heard(utterance: Utterance, ended: CompletableDeferred<CallEnd>) = try {
        hear(utterance, ended)
    } finally {
        armCheckIn()
    }

    private suspend fun hear(utterance: Utterance, ended: CompletableDeferred<CallEnd>) {
        val endpoint = System.nanoTime()
        val raw = try {
            transcribe(wavBytes(utterance.pcm16k), "utterance.wav")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("call transcribe error: ${e.message}")
            null
        }
        if (raw == null) return failed("transcribe", ended)
        val text = cleanTranscript(raw) ?: return
        log("call heard ${text.length} chars in ${utterance.durationMs} ms, transcribed in ${elapsedMs(endpoint)} ms")
        turns += Turn(true, text)
        coroutineScope {
            val job = launch { respond(text, ended) }
            reply = job
            job.join()
        }
    }

    private suspend fun failed(what: String, ended: CompletableDeferred<CallEnd>) {
        val n = failures.incrementAndGet()
        log("call $what failed ($n of $CALL_MAX_FAILURES)")
        if (n < CALL_MAX_FAILURES) return
        say(LOSING_YOU)
        delay(tailMs)
        hangup()
        ended.complete(CallEnd.FAILURES)
    }

    private suspend fun respond(text: String, ended: CompletableDeferred<CallEnd>) {
        val command = spokenCommand(text, nickname)?.let { command(it) }?.let(::sanitizeReply)
        if (command == null) return think(text, ended)
        val spoken = speakableText(command, CALL_REPLY_CHARS)
        if (spoken.isEmpty()) return
        log("call replying ${spoken.length} chars")
        if (!say(spoken)) return failed("speech", ended)
        turns += Turn(false, spoken)
        failures.set(0)
    }

    // The reply is spoken sentence by sentence while Claude writes it: each finished sentence is synthesized (the next one while this one
    // plays, at most one waiting) and played in order, each from its first chunk while the rest streams in. From the first sentence queued to the last played the bot counts as speaking, so
    // an onset in a gap between sentences barges in too. Barge-in cancels this whole scope: the brain turn, synthesis, the queue and
    // playback; only the sentences actually played go into the call history.
    private suspend fun think(text: String, ended: CompletableDeferred<CallEnd>) {
        val heard = System.nanoTime()
        val splitter = SentenceSplitter()
        val sentences = Channel<String>(Channel.UNLIMITED)
        val raw = StringBuilder()
        var budget = CALL_REPLY_CHARS
        val queued = AtomicInteger()
        val fillerStarted = AtomicBoolean()
        val fillerTried = AtomicBoolean()
        val played = AtomicInteger()
        val unspoken = AtomicInteger()
        var lastEnd = 0L
        val said = ArrayList<String>()
        val voice = Mutex()
        var outcome: BrainOutcome? = null
        var speaking = false
        try {
            coroutineScope {
                val pcms = Channel<Pair<String, Channel<ByteArray>>>(1)

                fun queue(sentence: String) {
                    if (budget <= 0) return
                    val clean = classifyReply(sentence, honourPass = true).takeIf { it.kind == ReplyKind.TEXT }?.text ?: return
                    var line = speakableText(clean, CALL_REPLY_CHARS)
                    if (line.isEmpty()) return
                    // over the per-turn cap: the first sentence is cut, later ones are dropped
                    if (line.length > budget) { if (queued.get() > 0) { budget = 0; return }; line = speakableText(line, budget) }
                    budget -= line.length
                    if (queued.getAndIncrement() == 0) {
                        log("call first sentence cut ${elapsedMs(heard)} ms")
                        speaking = true
                        playing.incrementAndGet()
                    }
                    sentences.trySend(line)
                }

                launch {
                    for (sentence in sentences) {
                        val chunks = Channel<ByteArray>(Channel.UNLIMITED)
                        pcms.send(sentence to chunks)
                        val t = System.nanoTime()
                        var first = -1L
                        val ok = try {
                            streamQuietly(sentence) { if (first < 0) first = elapsedMs(t); chunks.trySend(it) }
                        } finally {
                            chunks.close()
                        }
                        log("call tts ${sentence.length} chars first audio ${first.coerceAtLeast(0)} ms total ${elapsedMs(t)} ms${if (!ok) " (failed)" else ""}")
                    }
                    pcms.close()
                }
                launch {
                    for ((sentence, chunks) in pcms) voice.withLock {
                        val head = chunks.receiveCatching().getOrNull()
                        if (head == null) { unspoken.incrementAndGet(); return@withLock }
                        if (played.get() == 0) log("call first sentence ${elapsedMs(heard)} ms") else log("call sentence gap ${elapsedMs(lastEnd)} ms")
                        play(flow { emit(head); for (chunk in chunks) emit(chunk) })
                        lastEnd = System.nanoTime()
                        played.incrementAndGet()
                        said += sentence
                    }
                }
                // at most one filler a turn, never over the reply: skipped once a sentence is queued, and the reply waits for it to end
                suspend fun fill(phrases: List<String>, why: String) {
                    if (queued.get() > 0 || !fillerTried.compareAndSet(false, true)) return
                    val phrase = pickPhrase(phrases, lastFiller, random) { canned.containsKey(it) } ?: return
                    voice.withLock {
                        if (queued.get() > 0) return@withLock
                        lastFiller = phrase
                        fillerStarted.set(true)
                        log("call filler ($why) \"$phrase\" ${elapsedMs(heard)} ms")
                        play(canned.getValue(phrase))
                    }
                }
                // the filler at 1.5 s, unless a sentence of the reply is already queued or playing
                val hold = launch {
                    delay(fillerAfterMs)
                    fill(fillers, "wait")
                }
                outcome = try {
                    withTimeoutOrNull(brainTimeoutMs) {
                        brain(callPrompt(), text, { delta ->
                            if (raw.isBlank() && delta.isNotBlank()) log("call first text ${elapsedMs(heard)} ms")
                            raw.append(delta)
                            splitter.feed(delta).forEach(::queue)
                        }) { _ -> launch { fill(toolFillers, "tool") } }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    BrainOutcome.Failed(e.message ?: "brain error")
                }
                // no partials (or an older CLI): the whole reply, still spoken sentence by sentence
                if (raw.isBlank()) (outcome as? BrainOutcome.Output)?.let { raw.append(it.stdout); splitter.feed(it.stdout + "\n").forEach(::queue) }
                splitter.finish()?.let(::queue)
                sentences.close()
                if (!fillerStarted.get()) hold.cancel()
            }
        } finally {
            if (speaking) playing.decrementAndGet()
            if (said.isNotEmpty()) turns += Turn(false, said.joinToString(" "))
        }
        when (val o = outcome) {
            null -> return failed("brain (timed out after ${brainTimeoutMs / 1000}s)", ended)
            is BrainOutcome.Failed -> return failed("brain (${failureLine(o.reason)})", ended)
            is BrainOutcome.Output -> Unit
        }
        if (played.get() == 0 && unspoken.get() == 0) return
        log("call replying ${said.sumOf { it.length }} chars in ${played.get()} sentences")
        // one failure per turn however many of its sentences failed
        if (played.get() == 0) return failed("speech", ended)
        failures.set(0)
        if (GOODBYE.containsMatchIn(raw) || GOODBYE.containsMatchIn((outcome as BrainOutcome.Output).stdout)) {
            delay(tailMs)
            hangup()
            ended.complete(CallEnd.GOODBYE)
        }
    }

    private fun callPrompt(): String = buildString {
        appendLine("You are on a live voice call with $peer. Talk like a person on the phone: one or two short sentences per turn unless $peer asks for detail. No lists, no markdown. Say GOODBYE to end the call.")
        persona?.let { appendLine(it) }
        appendLine("Call so far, oldest first (speech to text, may contain mistakes):")
        turns.takeLast(CALL_HISTORY_TURNS).forEach { appendLine("${if (it.owner) peer else "You"}: ${it.text}") }
        appendLine("Each later message is the next thing $peer says.")
    }

    suspend fun postSummary() {
        val lines = turns.toList()
        if (lines.none { it.owner }) return
        val prompt = buildString {
            appendLine("Summarize this finished voice call in one short line for the chat history: what $peer asked for and what was decided. Plain text, no markdown, no tools.")
            lines.takeLast(CALL_HISTORY_TURNS * 2).forEach { appendLine("${if (it.owner) peer else "You"}: ${it.text}") }
        }
        val outcome = try {
            withTimeoutOrNull(brainTimeoutMs) { summarize(prompt) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
        val summary = (outcome as? BrainOutcome.Output)?.let { classifyReply(it.stdout) }?.takeIf { it.kind == ReplyKind.TEXT }?.text?.oneLine(CALL_NOTES_CODEPOINTS)
            ?: "${lines.count { it.owner }} owner turns, last: ${lines.last { it.owner }.text.oneLine(80)}"
        try {
            postNotes("call notes: $summary".truncateToCodePoints(CALL_NOTES_CODEPOINTS))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("call notes not posted: ${e.message}")
        }
    }
}
