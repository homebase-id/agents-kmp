package id.homebase.agent

import id.homebase.api.serialization.OdinSystemSerializer
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// a cancelled turn's result (the interrupt makes it come at once) is waited for this long before the process is replaced
const val LIVE_DRAIN_MS = 5_000L
// stream_event lines carry the reply's text deltas as they are written (needs --print and --output-format stream-json)
const val PARTIAL_MESSAGES_FLAG = "--include-partial-messages"

// What a stream_event line of the call's own turn (not a subagent's) says about the reply before its text
sealed interface StreamMark {
    data object Message : StreamMark
    data object Thinking : StreamMark
    class Tool(val name: String) : StreamMark
    data object Stop : StreamMark
    data object Other : StreamMark
}

fun streamMark(line: String): StreamMark? {
    if (!line.contains("\"stream_event\"")) return null
    val o = runCatching { OdinSystemSerializer.json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
    if (o["type"]?.jsonPrimitive?.contentOrNull != "stream_event") return null
    if (o["parent_tool_use_id"]?.let { it is JsonPrimitive && it.contentOrNull != null } == true) return null
    val event = o["event"] as? JsonObject ?: return null
    fun JsonObject?.str(key: String) = this?.get(key)?.let { it as? JsonPrimitive }?.contentOrNull
    return when (event.str("type")) {
        "message_start" -> StreamMark.Message
        "content_block_stop" -> StreamMark.Stop
        "content_block_start" -> {
            val block = event["content_block"] as? JsonObject
            when (block.str("type")) {
                "thinking", "redacted_thinking" -> StreamMark.Thinking
                "tool_use", "server_tool_use" -> StreamMark.Tool(block.str("name") ?: "?")
                else -> StreamMark.Other
            }
        }
        else -> StreamMark.Other
    }
}

// Times what a turn spent before its first text: thinking blocks (start to stop), each tool (its block start to the next message, so
// it covers writing the input and running it) and the first stream event, all counted from when the turn was sent.
class PreText(private val sent: Long) {
    private var first = -1L
    private var thinkingFrom = -1L
    private var thinkingNs = 0L
    private val open = ArrayList<Pair<String, Long>>()
    private val tools = ArrayList<String>()

    fun mark(mark: StreamMark, at: Long) {
        if (first < 0) first = at
        when (mark) {
            StreamMark.Thinking -> thinkingFrom = at
            StreamMark.Stop -> if (thinkingFrom >= 0) { thinkingNs += at - thinkingFrom; thinkingFrom = -1 }
            is StreamMark.Tool -> open += mark.name to at
            StreamMark.Message -> closeTools(at)
            StreamMark.Other -> Unit
        }
    }

    fun line(at: Long): String {
        closeTools(at)
        if (thinkingFrom >= 0) { thinkingNs += at - thinkingFrom; thinkingFrom = -1 }
        val firstMs = if (first < 0) "none" else "${ms(first - sent)} ms"
        return "call pre-text: thinking ${ms(thinkingNs)} ms, tools [${tools.joinToString(", ")}], first event $firstMs"
    }

    private fun closeTools(at: Long) {
        open.forEach { (name, from) -> tools += "$name ${ms(at - from)} ms" }
        open.clear()
    }

    private fun ms(ns: Long) = ns / 1_000_000
}

// One Claude Code process for a whole live call: stdin stays open and each turn is one stream-json user message, answered by one
// result event. Saves the CLI's startup (seconds) on every turn. The first message carries the call context, later ones only what
// the caller said; a process that dies is started once more, with the context again.
class LiveBrain(
    private val command: String,
    private val cwd: File?,
    private val env: Map<String, String>,
    private val log: (String) -> Unit = {},
    private val drainMs: Long = LIVE_DRAIN_MS,
    private val onClose: () -> Unit = {},
) {
    private class Seen(val results: Int = 0, val exited: Boolean = false)

    // what stdout said, in order: text of turn n (1-based) as it is written, turn n's result line, or the end of the process
    private sealed interface Out {
        class Text(val turn: Int, val text: String) : Out
        class Result(val turn: Int, val line: String) : Out
        class Mark(val turn: Int, val mark: StreamMark, val at: Long) : Out
        data object Exited : Out
    }

    private class Proc(val process: Process, val err: CompletableFuture<String>) {
        val seen = MutableStateFlow(Seen())
        val out = Channel<Out>(Channel.UNLIMITED)
        // user messages written; each gets exactly one result event, an interrupted one included
        var sent = 0
        val drained get() = seen.value.let { it.exited || it.results >= sent }

        fun write(line: String) = runCatching { process.outputStream.apply { write(line.encodeToByteArray()); flush() } }.isSuccess

        fun exited() {
            seen.update { Seen(it.results, exited = true) }
            out.trySend(Out.Exited)
        }
    }

    private var current: Proc? = null
    private var restarts = 0
    @Volatile private var closed = false

    // start at call connect so the CLI's startup overlaps the greeting; ask starts it too when it is not running
    @Synchronized
    fun start() {
        if (closed || current != null) return
        current = try {
            spawn()
        } catch (e: Exception) {
            log("call brain could not start: ${e.message}")
            null
        }
    }

    private fun spawn(): Proc {
        val process = startBrainProcess("$command $STREAM_JSON_FLAGS $PARTIAL_MESSAGES_FLAG", Tier.OPERATOR, cwd, env)
        val proc = Proc(process, process.errorStream.readTextAsync())
        Thread {
            runCatching {
                process.inputStream.bufferedReader().forEachLine { line ->
                    val turn = proc.seen.value.results + 1
                    if (isResultEvent(line)) {
                        proc.out.trySend(Out.Result(turn, line))
                        proc.seen.update { Seen(it.results + 1, it.exited) }
                    } else {
                        streamMark(line)?.let { proc.out.trySend(Out.Mark(turn, it, System.nanoTime())) }
                        streamTextDelta(line)?.let { proc.out.trySend(Out.Text(turn, it)) }
                    }
                }
            }
            proc.exited()
        }.apply { isDaemon = true; name = "call-brain-out" }.start()
        return proc
    }

    // prompt = the call context with the history (a new process); said = the caller's new utterance (a running one). onText gets the
    // reply as Claude writes it (--include-partial-messages; nothing when the CLI sends no partials), onTool the name of each tool the
    // turn starts, the outcome comes with the result. What came before the first text is logged once (call pre-text: ...).
    suspend fun ask(prompt: String, said: String, onText: suspend (String) -> Unit = {}, onTool: suspend (String) -> Unit = {}): BrainOutcome {
        val began = System.nanoTime()
        val proc = ready() ?: return BrainOutcome.Failed(if (closed) "call ended" else "brain process exited")
        val line = streamJsonInput(if (proc.sent == 0) prompt else said, emptyList())
        val expected = ++proc.sent
        try {
            if (!proc.write(line)) return BrainOutcome.Failed("brain stdin closed").also { stop(proc) }
            var preText: PreText? = PreText(System.nanoTime())
            // an earlier turn's late text and result (cancelled by barge-in) are still queued: skipped by turn number
            for (event in proc.out) when (event) {
                is Out.Mark -> if (event.turn == expected) {
                    preText?.mark(event.mark, event.at)
                    (event.mark as? StreamMark.Tool)?.let { onTool(it.name) }
                }
                is Out.Text -> if (event.turn == expected) {
                    if (event.text.isNotBlank()) preText?.let { log(it.line(System.nanoTime())); preText = null }
                    onText(event.text)
                }
                is Out.Result -> if (event.turn == expected) {
                    preText?.let { log(it.line(System.nanoTime()) + ", no streamed text") }
                    return parseStreamResult(event.line).also { log("call brain ${(System.nanoTime() - began) / 1_000_000} ms") }
                }
                Out.Exited -> break
            }
            val detail = runCatching { proc.err.get(2, TimeUnit.SECONDS) }.getOrDefault("").trim().lineSequence().firstOrNull().orEmpty()
            return BrainOutcome.Failed("brain exited${if (detail.isNotEmpty()) ": $detail" else ""}")
        } catch (e: CancellationException) {
            // barge-in or the turn timeout: stop the turn; its result still comes and the next ask skips it
            proc.write("{\"type\":\"control_request\",\"request_id\":\"stop-${System.nanoTime()}\",\"request\":{\"subtype\":\"interrupt\"}}\n")
            throw e
        }
    }

    // the running process once the last turn's result is in; a dead or stuck one is replaced once per call
    private suspend fun ready(): Proc? {
        current?.let { proc ->
            if (!proc.drained && withTimeoutOrNull(drainMs) { proc.seen.first { it.exited || it.results >= proc.sent } } == null) {
                log("call brain stale turn gave no result in ${drainMs} ms, stopping it")
                stop(proc)
            }
        }
        synchronized(this) {
            if (closed) return null
            val proc = current
            if (proc != null && !proc.seen.value.exited && proc.process.isAlive) return proc
            if (proc != null) {
                if (restarts >= 1) return null
                restarts++
                log("call brain process exited (${runCatching { proc.process.exitValue() }.getOrNull() ?: "stopped"}), restarting it")
                current = null
            }
        }
        start()
        return synchronized(this) { current }
    }

    private suspend fun stop(proc: Proc) = withContext(Dispatchers.IO) {
        runCatching { proc.process.outputStream.close() }
        val descendants = proc.process.descendants().toList()
        killGroup(proc.process.pid())
        if (proc.process.isAlive) {
            descendants.forEach { it.destroyForcibly() }
            proc.process.destroyForcibly()
        }
        proc.process.waitFor(2, TimeUnit.SECONDS)
        proc.exited()
    }

    // call end: nothing may outlive the call (TERM first, sudo relays it)
    suspend fun close() {
        val proc = synchronized(this) {
            if (closed) return
            closed = true
            current.also { current = null }
        }
        try {
            proc?.let { stop(it) }
        } finally {
            onClose()
        }
    }
}

// the call's brain: callBrain with its {mcp} config (the owner chat's tools, leased for the whole call), run as operator
fun openLiveBrain(brain: Brain, operatorCwd: String?, lease: ToolLease?, mcpGroup: String?, log: (String) -> Unit): LiveBrain {
    val mcpDir = lease?.let { tempDir("mcp") }
    val release = {
        mcpDir?.deleteRecursively()
        lease?.close()
        Unit
    }
    try {
        val mcpConfig = lease?.let { writeMcpConfig(mcpDir!!, it, mcpGroup) }
        val command = brain.command.replace(SESSION_PLACEHOLDER, "").let { c -> mcpConfig?.let { c.replace(MCP_PLACEHOLDER, shellWord(it.absolutePath)) } ?: c }
        val env = if (lease != null && mcpConfig != null) mcpEnvironment(lease, mcpConfig) else emptyMap()
        return LiveBrain(command, operatorCwd?.let(::File), env, log, onClose = release).also { it.start() }
    } catch (e: Exception) {
        release()
        throw e
    }
}
