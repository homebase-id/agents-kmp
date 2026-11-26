package id.homebase.agent

import id.homebase.api.util.truncateToCodePoints
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.measureTimedValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await

typealias Transcriber = suspend (ByteArray, String) -> String?

const val CALL_TRANSCRIBE_TIMEOUT_MS = 20_000L
const val WHISPER_SERVER_RESTART_MS = 30_000L

/** Parses `callTranscribe=`: a whisper-server base URL such as `http://127.0.0.1:8178`; anything else is null. */
fun parseCallTranscribeUrl(value: String?): URI? =
    value?.trim()?.trimEnd('/')?.let { runCatching { URI(it) }.getOrNull() }
        ?.takeIf { (it.scheme == "http" || it.scheme == "https") && it.host != null && it.port > 0 && it.rawPath.isEmpty() }

/**
 * Posts a call utterance (an in-memory 16 kHz mono WAV) to a warm whisper.cpp `whisper-server`. When the server does not
 * answer, the utterance goes to [fallback] (the `transcribe=` script) and that is logged once until the server answers again;
 * [onDown] gets the chance to start the server again.
 */
fun whisperServerTranscriber(
    base: URI,
    fallback: Transcriber,
    log: (String) -> Unit,
    onDown: () -> Unit = {},
    token: SpeechToken? = null,
    timeoutMs: Long = CALL_TRANSCRIBE_TIMEOUT_MS,
    client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(1)).build(),
): Transcriber {
    val down = AtomicBoolean(false)
    val inference = base.resolve("/inference")
    return { wav, name ->
        try {
            val boundary = "chat-agent-${System.nanoTime()}"
            val body = multipart(boundary, wav, name, mapOf("response_format" to "text", "temperature" to "0.0"))
            val request = HttpRequest.newBuilder(inference).timeout(Duration.ofMillis(timeoutMs))
                .header("Content-Type", "multipart/form-data; boundary=$boundary")
                .apply { token?.let { header("Authorization", it.header) } }
                .POST(HttpRequest.BodyPublishers.ofByteArray(body)).build()
            val response = client.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
            check(response.statusCode() == 200) { "HTTP ${response.statusCode()}: ${response.body().take(200)}" }
            if (down.compareAndSet(true, false)) log("call transcribe server at $base answers again")
            response.body().trim().truncateToCodePoints(INLINE_TEXT_CODEPOINTS)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (down.compareAndSet(false, true)) log("call transcribe server at $base failed (${e.message ?: e.javaClass.simpleName}), using transcribe= until it answers")
            onDown()
            fallback(wav, name)
        }
    }
}

/** Adds the per-utterance `call transcribed N chars in M ms` line. */
fun timedCallTranscriber(inner: Transcriber, log: (String) -> Unit): Transcriber = { wav, name ->
    val (text, took) = measureTimedValue { inner(wav, name) }
    if (text != null) log("call transcribed ${text.length} chars in ${took.inWholeMilliseconds} ms")
    text
}

private fun multipart(boundary: String, wav: ByteArray, name: String, fields: Map<String, String>): ByteArray {
    val out = java.io.ByteArrayOutputStream(wav.size + 512)
    fields.forEach { (k, v) -> out.write("--$boundary\r\nContent-Disposition: form-data; name=\"$k\"\r\n\r\n$v\r\n".toByteArray()) }
    out.write("--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"${safeName(name)}\"\r\nContent-Type: audio/wav\r\n\r\n".toByteArray())
    out.write(wav)
    out.write("\r\n--$boundary--\r\n".toByteArray())
    return out.toByteArray()
}

/**
 * `callTranscribeServer=`: the command (e.g. `scripts/whisper-server.sh`) run as `<cmd> <port>` that keeps whisper-server up.
 * Started once with the agent, started again when the transcriber finds the server down and the process gone (at most every
 * [WHISPER_SERVER_RESTART_MS]); its output goes to [logFile].
 */
class WhisperServerProcess(
    private val command: String,
    private val port: Int,
    private val logFile: File,
    private val log: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
    private var process: Process? = null
    private var startedAt = Long.MIN_VALUE

    @Synchronized
    fun ensure() {
        if (process?.isAlive == true) return
        if (startedAt != Long.MIN_VALUE && now() - startedAt < WHISPER_SERVER_RESTART_MS) return
        startedAt = now()
        process?.let { log("call transcribe server exited (${it.exitValue()}), starting it again; see ${logFile.name}") }
        process = runCatching {
            ProcessBuilder("sh", "-c", "$command \"\$@\"", "sh", port.toString())
                .redirectErrorStream(true).redirectOutput(logFile).redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                .start()
        }.onFailure { log("call transcribe server did not start: ${it.message}") }.getOrNull()
    }

    @Synchronized
    override fun close() {
        process?.let { p ->
            p.descendants().forEach { it.destroy() }
            p.destroy()
        }
        process = null
    }
}

/** The transcriber live calls use: the warm server when `callTranscribe=` is set, else (and as its fallback) the script. */
fun callTranscriber(script: String, url: URI?, server: WhisperServerProcess?, log: (String) -> Unit, token: SpeechToken? = null): Transcriber {
    val shell = shellTranscriber(script, log, emptyOk = true)
    val inner = if (url == null) shell else whisperServerTranscriber(url, shell, log, onDown = { server?.ensure() }, token = token)
    return timedCallTranscriber(inner, log)
}
