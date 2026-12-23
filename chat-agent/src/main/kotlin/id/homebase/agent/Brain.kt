package id.homebase.agent

import id.homebase.api.util.truncateToCodePoints
import java.io.File
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

const val BRAIN_TIMEOUT_MS = 120_000L
const val NO_REPLY = "NO_REPLY"
const val PASS_REPLY = "PASS"
const val JOIN_REPLY = "JOIN"
private val PASS_PATTERN = Regex("PASS[\\p{P}\\s]*", RegexOption.IGNORE_CASE)

fun isPass(reply: String) = PASS_PATTERN.matches(reply.trim())
const val REPLY_CODEPOINTS = 1500
const val MAX_TEXT_BYTES = 200_000
const val FAILURE_CODEPOINTS = 120

sealed interface BrainOutcome {
    class Output(val stdout: String, val files: List<OutFile> = emptyList(), val session: SessionUsage? = null) : BrainOutcome
    class Failed(val reason: String) : BrainOutcome
}

fun failureLine(reason: String) = sanitizeReply(reason).oneLine(FAILURE_CODEPOINTS)

fun capTextBytes(text: String, maxBytes: Int = MAX_TEXT_BYTES): String {
    if (text.encodeToByteArray().size <= maxBytes) return text
    var end = 0
    var used = 0
    while (end < text.length) {
        val next = text.offsetByCodePoints(end, 1)
        val size = text.substring(end, next).encodeToByteArray().size
        if (used + size > maxBytes) break
        used += size
        end = next
    }
    return text.substring(0, end).trimEnd() + "\n\n…(truncated: over ${maxBytes / 1000} KB)"
}

enum class ReplyKind { SILENT, PASS, TEXT }

class Reply(val kind: ReplyKind, val text: String)

fun classifyReply(stdout: String, honourPass: Boolean = false): Reply {
    val text = sanitizeReply(stdout)
    val kind = when {
        text.isEmpty() || text == NO_REPLY -> ReplyKind.SILENT
        honourPass && isPass(text) -> ReplyKind.PASS
        else -> ReplyKind.TEXT
    }
    return Reply(kind, text)
}

fun brainReply(outcome: BrainOutcome, prefix: String = BOT_PREFIX, operator: Boolean = false): String? =
    brainReply(outcome, (outcome as? BrainOutcome.Output)?.let { classifyReply(it.stdout) }, prefix, operator)

fun brainReply(outcome: BrainOutcome, reply: Reply?, prefix: String, operator: Boolean): String? = when (outcome) {
    is BrainOutcome.Failed -> tagged(prefix, "failed: ${failureLine(outcome.reason)}")
    is BrainOutcome.Output -> reply!!.takeIf { it.kind != ReplyKind.SILENT }?.let {
        tagged(prefix, if (operator) capTextBytes(it.text) else it.text.truncateToCodePoints(REPLY_CODEPOINTS))
    }
}

private val DISCLOSURE_SPOOF = Regex("^\\S+'s AI assistant:\\s*")

fun sanitizeReply(raw: String): String {
    var text = raw.trim()
    while (true) {
        val next = text.removePrefix(BOT_PREFIX).trimStart().replace(DISCLOSURE_SPOOF, "")
        if (next == text) return text
        text = next
    }
}

fun withAttachments(output: BrainOutcome.Output, root: File?): BrainOutcome.Output {
    val attached = collectAttachments(output.stdout, root)
    attached.skipped.forEach { System.err.println("attachment skipped: $it") }
    return if (attached.files.isEmpty() && attached.skipped.isEmpty()) output else BrainOutcome.Output(attached.text, attached.files, output.session)
}

const val NO_PERSISTENCE_FLAG = "--no-session-persistence"
const val MCP_PLACEHOLDER = "{mcp}"

private val SHELL_SAFE = Regex("[A-Za-z0-9_@%+=:,./-]+")

internal fun shellWord(path: String) = if (SHELL_SAFE.matches(path)) path else "'" + path.replace("'", "'\\''") + "'"

// private by default: {mcp} puts this path in argv for every local user to see; operatorGroup is the only way to share it, never world-readable
internal fun writeMcpConfig(dir: File, lease: ToolLease, group: String?): File {
    val file = File(dir, "mcp.json")
    file.writeText(lease.configJson())
    shareWithGroup(dir, listOf(file), group, "the MCP token file")
    return file
}

// operatorGroup lets an operator brain running as another OS user read these; unset or unusable = private to the watcher user
internal fun shareWithGroup(dir: File, files: List<File>, group: String?, what: String) {
    val shared = group != null && runCatching {
        val principal = dir.toPath().fileSystem.userPrincipalLookupService.lookupPrincipalByGroupName(group)
        for (path in listOf(dir) + files) Files.getFileAttributeView(path.toPath(), PosixFileAttributeView::class.java).setGroup(principal)
    }.onFailure { System.err.println("WARNING: operatorGroup '$group' unusable (${it.message}); $what stays private to the watcher user") }.isSuccess
    val (dirPerms, filePerms) = if (shared) PosixFilePermissions.fromString("rwxr-x---") to PosixFilePermissions.fromString("rw-r-----") else DIR_PERMS to FILE_PERMS
    Files.setPosixFilePermissions(dir.toPath(), dirPerms)
    files.forEach { Files.setPosixFilePermissions(it.toPath(), filePerms) }
}

// the claude auth vars ride along: a headless box logs in with a token, not ~/.claude, and the locked brain has no tools to leak them
private val LOCKED_ENV_KEYS = listOf("PATH", "HOME", "USER", "LANG", "CLAUDE_CODE_OAUTH_TOKEN", "ANTHROPIC_API_KEY")

// own process group so a double-forked daemon dies with the brain (perl fallback: no setsid on macOS)
private const val GROUP_LAUNCHER =
    "if command -v setsid >/dev/null 2>&1; then exec setsid sh -c \"\$1\"; " +
        "elif command -v perl >/dev/null 2>&1; then exec perl -e 'use POSIX; setpgid(0,0); exec @ARGV' sh -c \"\$1\"; " +
        "else exec sh -c \"\$1\"; fi"

// TERM first: a brain run as another user via sudo can't be signalled by us, but sudo relays TERM to it (a KILL to sudo
// left the brain running on after a timeout)
internal fun killGroup(pid: Long) {
    runCatching {
        ProcessBuilder("sh", "-c", "kill -TERM -- -$pid 2>/dev/null && { sleep 2; kill -KILL -- -$pid; }").redirectErrorStream(true).start().apply { outputStream.close() }
            .also { it.inputStream.readBytes(); it.waitFor(4, TimeUnit.SECONDS) }
    }
}

// a chat job's live run (operatorSteer=true), carried in the coroutine context: the brain streams with stdin held open and
// operator messages sent while it works are written to it as stream-json user turns, picked up at the next tool boundary.
// A result while background tasks (subagents, commands) still run is not the end: its text goes to onTurn, the brain idles
// (so a new message starts a turn at once) and is woken as each task finishes; the run ends at a result with none left.
class Steer : AbstractCoroutineContextElement(Steer) {
    companion object Key : CoroutineContext.Key<Steer>

    // every message sent so far: held before the process starts and replayed into a retry (a failed resume)
    private val lines = ArrayList<String>()
    private var input: OutputStream? = null
    private var done = false
    // what the run is doing (its last tool_use), for the "Stopped: ..." line
    @Volatile var step: String? = null
    // set by interrupt(): the run ends with whatever result it gives, and is a stop, not a failure
    @Volatile var interrupted = false
        private set
    // kills the run's process group: the fallback when an interrupt gets no result in time
    @Volatile internal var kill: (() -> Unit)? = null
    // the text of each result given while background tasks still run (not the final one, which the job delivers)
    @Volatile var onTurn: ((String) -> Unit)? = null
    // the run keeps a session, so its replies may end with NOTES: (never part of the text)
    @Volatile internal var sessions = false
    // claude's background_tasks_changed: tasks still running
    @Volatile private var background = false

    // the stream-json control interrupt (as Esc in Claude Code); false = no live run to interrupt
    @Synchronized
    fun interrupt(): Boolean {
        val out = input ?: return false
        if (done || !write(out, "{\"type\":\"control_request\",\"request_id\":\"stop-${System.nanoTime()}\",\"request\":{\"subtype\":\"interrupt\"}}\n")) return false
        interrupted = true
        Thread {
            Thread.sleep(INTERRUPT_GRACE_MS)
            if (!synchronized(this) { done }) kill?.invoke()
        }.apply { isDaemon = true }.start()
        return true
    }

    internal fun observe(line: String) {
        streamStep(line)?.let { step = it }
        backgroundTasks(line)?.let { background = it > 0 }
        if (!isResultEvent(line)) return
        if (!background || interrupted) return close()
        (parseStreamResult(line, sessions) as? BrainOutcome.Output)?.stdout?.trim()?.takeIf { classifyReply(it).kind != ReplyKind.SILENT }?.let { onTurn?.invoke(it) }
    }

    // false = the run already gave its result (or stdin broke): the caller makes a follow-up job instead
    @Synchronized
    fun send(text: String): Boolean {
        if (done) return false
        val line = streamJsonInput(text, emptyList())
        input?.let { if (!write(it, line)) return false }
        lines += line
        return true
    }

    // the prompt goes first, outside the lock (it can be large); messages sent meanwhile are held, then replayed
    internal fun open(out: OutputStream, prompt: String) {
        if (!write(out, prompt)) return
        synchronized(this) {
            done = false
            input = out
            lines.forEach { write(out, it) }
        }
    }

    // the result event (or the end of the process): no more input, and closing stdin lets the brain exit
    @Synchronized
    internal fun close() {
        done = true
        input?.let { runCatching { it.close() } }
        input = null
    }

    private fun write(out: OutputStream, line: String) = runCatching { out.write(line.encodeToByteArray()); out.flush() }.isSuccess
}

// an interrupted run that gives no result in this long is killed
const val INTERRUPT_GRACE_MS = 20_000L

suspend fun runBrain(
    brain: Brain,
    prompt: String,
    timeoutMs: Long = BRAIN_TIMEOUT_MS,
    tier: Tier = Tier.LOCKED,
    operatorCwd: String? = null,
    attachments: List<Attachment> = emptyList(),
    lease: ToolLease? = null,
    mcpGroup: String? = null,
    sessionFlags: String? = null,
): BrainOutcome {
    val scratch = if (tier == Tier.LOCKED) tempDir("brain") else null
    val attachDir = scratch ?: attachments.takeIf { a -> a.any { it.onDisk } }?.let { tempDir("attach") }
    val cwd = scratch ?: operatorCwd?.let(::File)
    val mcpDir = lease?.let { tempDir("mcp") }
    try {
        val files = attachDir?.let { writeAttachments(it, attachments) }.orEmpty()
        if (attachDir != null && attachDir !== scratch) shareWithGroup(attachDir, files, mcpGroup.takeIf { tier == Tier.OPERATOR }, "attachments")
        val mcpConfig = lease?.let { writeMcpConfig(mcpDir!!, it, mcpGroup.takeIf { tier == Tier.OPERATOR }) }
        val env = (if (files.isEmpty()) emptyMap() else mapOf("CHAT_AGENT_ATTACHMENTS" to files.joinToString("\n") { it.absolutePath })) +
            (if (lease != null && mcpConfig != null) mcpEnvironment(lease, mcpConfig) else emptyMap())
        val steer = currentCoroutineContext()[Steer]?.takeIf { tier == Tier.OPERATOR }
        steer?.sessions = sessionFlags != null
        val stream = steer != null || (brain.streamJson && attachments.any { it.modelBlock })
        val ephemeral = attachments.any { it.ephemeral }
        val placeholders = buildMap {
            mcpConfig?.let { put(MCP_PLACEHOLDER, shellWord(it.absolutePath)) }
            // streaming replaces the session's json output; the result event carries the same fields
            if (tier == Tier.OPERATOR) put(SESSION_PLACEHOLDER, sessionFlags.orEmpty().let { if (stream) it.replace(JSON_OUTPUT_FLAG, "").trim() else it })
        }
        val command = placeholders.entries.fold(brain.command) { c, (k, v) -> c.replace(k, v) }.let { if (ephemeral) "$it $NO_PERSISTENCE_FLAG" else it }
        val outcome = runBrainProcess(
            if (stream) "$command $STREAM_JSON_FLAGS" else command,
            if (stream) streamJsonInput(prompt, attachments) else prompt,
            timeoutMs, tier, cwd, env, steer,
        )
        val parsed = when {
            // a stop is not a failure: the session (when the result came) is kept so the next job resumes it
            steer?.interrupted == true && outcome is BrainOutcome.Output ->
                BrainOutcome.Output("Stopped" + steer.step?.let { ": $it" }.orEmpty(), session = stoppedSession(outcome.stdout).takeIf { sessionFlags != null })
            stream && outcome is BrainOutcome.Output -> parseStreamResult(outcome.stdout, sessions = sessionFlags != null && tier == Tier.OPERATOR)
            sessionFlags != null && tier == Tier.OPERATOR && outcome is BrainOutcome.Output -> parseSessionOutput(outcome.stdout) ?: outcome
            else -> outcome
        }
        return if (parsed is BrainOutcome.Output) withAttachments(parsed, cwd) else parsed
    } finally {
        mcpDir?.deleteRecursively()
        scratch?.deleteRecursively()
        if (attachDir != null && attachDir !== scratch) attachDir.deleteRecursively()
    }
}

// why the brain exited non-zero: claude prints its errors (an expired login, a bad flag) on stdout, in the result event or as plain text
internal fun exitDetail(stderr: String, stdout: String): String {
    val said = stderr.trim().lineSequence().firstOrNull().orEmpty().ifEmpty {
        lastResultEvent(stdout)?.get("result")?.jsonPrimitive?.contentOrNull?.trim()?.lineSequence()?.firstOrNull()
            ?: stdout.lineSequence().map { it.trim() }.lastOrNull { it.isNotEmpty() && !it.startsWith("{") && !it.startsWith("[") }.orEmpty()
    }
    return if ("Failed to authenticate" in said || "claude auth login" in said) "my Claude login has expired; reply \"claude login\" to renew it" else said
}

internal fun startBrainProcess(command: String, tier: Tier, cwd: File?, extraEnv: Map<String, String>): Process =
    ProcessBuilder("sh", "-c", GROUP_LAUNCHER, "chat-agent-brain", command).apply {
        cwd?.let { directory(it) }
        if (tier == Tier.LOCKED) {
            val keep = LOCKED_ENV_KEYS.mapNotNull { k -> System.getenv(k)?.let { k to it } }
            environment().apply { clear(); putAll(keep) }
        }
        environment().putAll(extraEnv)
    }.start()

private suspend fun runBrainProcess(command: String, prompt: String, timeoutMs: Long, tier: Tier, cwd: File?, extraEnv: Map<String, String>, steer: Steer? = null): BrainOutcome =
    withContext(Dispatchers.IO) {
        val process = try {
            startBrainProcess(command, tier, cwd, extraEnv)
        } catch (e: Exception) {
            return@withContext BrainOutcome.Failed("could not start: ${e.message}")
        }
        val out = if (steer == null) process.inputStream.readTextAsync() else process.inputStream.readTextAsync(steer::observe)
        val err = process.errorStream.readTextAsync()
        steer?.kill = { killGroup(process.pid()); process.destroyForcibly() }
        Thread {
            if (steer != null) steer.open(process.outputStream, prompt)
            else runCatching { process.outputStream.use { it.write(prompt.encodeToByteArray()) } }
        }.apply { isDaemon = true }.start()
        try {
            if (!runInterruptible { process.waitFor(timeoutMs, TimeUnit.MILLISECONDS) }) {
                return@withContext BrainOutcome.Failed("timeout after ${timeoutMs / 1000}s")
            }
        } finally {
            steer?.close()
            val descendants = process.descendants().toList()
            killGroup(process.pid())
            if (process.isAlive) {
                descendants.forEach { it.destroyForcibly() }
                process.destroyForcibly()
            }
        }
        val code = process.exitValue()
        if (code != 0 && steer?.interrupted != true) {
            val detail = exitDetail(err.get(2, TimeUnit.SECONDS), runCatching { out.get(2, TimeUnit.SECONDS) }.getOrDefault(""))
            return@withContext BrainOutcome.Failed("exit $code${if (detail.isNotEmpty()) ": $detail" else ""}")
        }
        BrainOutcome.Output(out.get(2, TimeUnit.SECONDS))
    }
