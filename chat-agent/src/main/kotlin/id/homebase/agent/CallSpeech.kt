package id.homebase.agent

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** Speaks a sentence as 48 kHz s16le mono chunks handed to `emit` as they are made; true when any audio came out. */
typealias PcmStream = suspend (String, (ByteArray) -> Unit) -> Boolean

const val CALL_TTS_READ_TIMEOUT_MS = 3_000L
const val CALL_TTS_RETRY_MS = 30_000L
private const val SPEECH_SERVER_RATE = 24_000

/** `speechToken=`: the bearer token for the G14 speech server, read once from its file. Never printed. */
class SpeechToken(private val value: String) {
    val header get() = "Bearer $value"
    override fun toString() = "SpeechToken(redacted)"

    companion object {
        fun read(file: File): SpeechToken? = file.readText().trim().takeIf { it.isNotEmpty() }?.let(::SpeechToken)
    }
}

private val VOICE_NAME = Regex("[a-z][a-z0-9_]{0,40}")

fun parseCallTtsVoice(value: String?): String? = value?.trim()?.lowercase()?.takeIf { VOICE_NAME.matches(it) }

/** Linear resampler for a stream of s16le mono chunks of any size (odd byte counts included), continuous across chunks. */
class PcmResampler(from: Int, to: Int = CALL_SAMPLE_RATE) {
    private val step = from.toDouble() / to
    private var odd = -1
    private var prev: Int? = null
    // next output position, in input samples, counted from prev (or from the chunk's first sample when there is none)
    private var pos = 0.0

    fun feed(bytes: ByteArray, length: Int = bytes.size): ByteArray {
        val total = length + if (odd >= 0) 1 else 0
        val input = IntArray((if (prev != null) 1 else 0) + total / 2)
        var k = 0
        prev?.let { input[k++] = it }
        var i = 0
        if (odd >= 0 && length > 0) { input[k++] = sample(odd, bytes[0].toInt()); i = 1; odd = -1 }
        while (i + 1 < length) { input[k++] = sample(bytes[i].toInt(), bytes[i + 1].toInt()); i += 2 }
        if (i < length) odd = bytes[i].toInt() and 0xff
        if (input.isEmpty()) return ByteArray(0)
        val out = ByteArray(2 * (((input.size - 1 - pos) / step).toInt().coerceAtLeast(0) + 1))
        var n = 0
        while (pos < input.size - 1 && n < out.size) {
            val a = pos.toInt()
            val v = (input[a] + (input[a + 1] - input[a]) * (pos - a)).toInt()
            out[n++] = (v and 0xff).toByte()
            out[n++] = ((v shr 8) and 0xff).toByte()
            pos += step
        }
        prev = input.last()
        pos -= input.size - 1
        return if (n == out.size) out else out.copyOf(n)
    }

    private fun sample(lo: Int, hi: Int) = ((lo and 0xff) or (hi shl 8)).toShort().toInt()
}

/** The whole-PCM speaker as a stream of one chunk (the `callTts=` script path). */
fun wholePcmStream(speak: suspend (String) -> ByteArray?): PcmStream = { text, emit ->
    speak(text)?.takeIf { it.isNotEmpty() }?.let { emit(it); true } ?: false
}

/** Collects a stream into one buffer, for the greeting, the filler and spoken command answers. */
suspend fun PcmStream.whole(text: String): ByteArray? {
    val out = java.io.ByteArrayOutputStream()
    this(text) { out.write(it) }
    return out.toByteArray().takeIf { it.isNotEmpty() }
}

/**
 * Streams each sentence from the G14 speech server's `/speak` (s16le mono, rate in `X-Sample-Rate`), resampled to the call's 48 kHz
 * and handed on chunk by chunk as it arrives. A failure before any audio speaks the sentence with [fallback] (the `callTts=` script);
 * while the server is down it is tried again at most every [retryMs], and each change of state is logged once. Cancelling the caller
 * (barge-in) closes the response body, which aborts the request.
 */
fun speechServerTts(
    base: URI,
    voice: String?,
    token: SpeechToken?,
    fallback: PcmStream,
    log: (String) -> Unit,
    readTimeoutMs: Long = CALL_TTS_READ_TIMEOUT_MS,
    totalTimeoutMs: Long = CALL_TTS_TIMEOUT_MS,
    retryMs: Long = CALL_TTS_RETRY_MS,
    now: () -> Long = System::currentTimeMillis,
    client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build(),
): PcmStream {
    val speak = base.resolve("/speak")
    var downAt: Long? = null
    return stream@{ text, emit ->
        downAt?.let { if (now() - it < retryMs) return@stream fallback(text, emit) }
        var bytes = 0L
        try {
            withTimeout(totalTimeoutMs) {
                val body = buildJsonObject {
                    put("text", JsonPrimitive(text))
                    voice?.let { put("voice", JsonPrimitive(it)) }
                }.toString()
                val request = HttpRequest.newBuilder(speak).timeout(Duration.ofMillis(readTimeoutMs))
                    .header("Content-Type", "application/json")
                    .apply { token?.let { header("Authorization", it.header) } }
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build()
                val response = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream()).await()
                response.body().use { input ->
                    check(response.statusCode() == 200) { "HTTP ${response.statusCode()}" }
                    val rate = response.headers().firstValue("X-Sample-Rate").orElse(null)?.toIntOrNull() ?: SPEECH_SERVER_RATE
                    val resampler = PcmResampler(rate)
                    val buf = ByteArray(8192)
                    while (true) {
                        val n = withTimeout(readTimeoutMs) { runInterruptible(Dispatchers.IO) { input.read(buf) } }
                        if (n < 0) break
                        val pcm = resampler.feed(buf, n)
                        if (pcm.isNotEmpty()) { bytes += pcm.size; emit(pcm) }
                    }
                }
            }
            check(bytes > 0) { "no audio" }
            if (downAt != null) { downAt = null; log("call tts server at $base answers again") }
            true
        } catch (e: Exception) {
            if (e is CancellationException && e !is TimeoutCancellationException) throw e
            // a barge-in can surface as an IOException from the interrupted read: never fall back for a cancelled sentence
            currentCoroutineContext().ensureActive()
            // a read cut off by its timeout is interrupted, which the response stream reports as an IOException
            val why = if (e is TimeoutCancellationException || generateSequence<Throwable>(e) { it.cause }.any { it is InterruptedException }) "timed out" else e.message ?: e.javaClass.simpleName
            if (downAt == null) log("call tts server at $base failed ($why), using callTts= until it answers")
            downAt = now()
            // audio already played is not repeated: the sentence ends where the server stopped
            bytes > 0 || fallback(text, emit)
        }
    }
}
