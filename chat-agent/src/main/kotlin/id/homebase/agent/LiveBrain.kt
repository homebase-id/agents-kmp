package id.homebase.agent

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

// a cancelled turn's result (the interrupt makes it come at once) is waited for this long before the process is replaced
const val LIVE_DRAIN_MS = 5_000L
// stream_event lines carry the reply's text deltas as they are written (needs --print and --output-format stream-json)
const val PARTIAL_MESSAGES_FLAG = "--include-partial-messages"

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
                        streamTextDelta(line)?.let { proc.out.trySend(Out.Text(turn, it)) }
                    }
                }
            }
            proc.exited()
        }.apply { isDaemon = true; name = "call-brain-out" }.start()
        return proc
    }

    // prompt = the call context with the history (a new process); said = the caller's new utterance (a running one). onText gets the
    // reply as Claude writes it (--include-partial-messages; nothing when the CLI sends no partials), the outcome comes with the result.
    suspend fun ask(prompt: String, said: String, onText: suspend (String) -> Unit = {}): BrainOutcome {
        val began = System.nanoTime()
        val proc = ready() ?: return BrainOutcome.Failed(if (closed) "call ended" else "brain process exited")
        val line = streamJsonInput(if (proc.sent == 0) prompt else said, emptyList())
        val expected = ++proc.sent
        try {
            if (!proc.write(line)) return BrainOutcome.Failed("brain stdin closed").also { stop(proc) }
            // an earlier turn's late text and result (cancelled by barge-in) are still queued: skipped by turn number
            for (event in proc.out) when (event) {
                is Out.Text -> if (event.turn == expected) onText(event.text)
                is Out.Result -> if (event.turn == expected) {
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
