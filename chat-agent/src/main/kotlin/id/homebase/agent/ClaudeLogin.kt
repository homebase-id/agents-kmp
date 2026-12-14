package id.homebase.agent

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// The brain's claude.ai login (not the Homebase identity). A /login has a hard lifetime that refresh cannot extend,
// so the owner is warned before it lapses and renews it from chat: "claude login" -> sign-in link -> paste the code back.

data class BrainAuth(val loggedIn: Boolean, val expiresAt: Long?)

const val LOGIN_WARN_BEFORE_MS = 3 * 86_400_000L
const val LOGIN_WARN_EVERY_MS = 86_400_000L
const val LOGIN_CHECK_EVERY_MS = 3_600_000L
private const val LOGIN_CODE_WAIT_MS = 15 * 60_000L
private const val LOGIN_URL_WAIT_MS = 30_000L
private val CLAUDE_PREFIX = Regex("^(.*?\\bclaude)(\\s|$)")
private val URL = Regex("https://\\S+")
private val LOGIN_CODE = Regex("\\S{20,}")
private val WHEN = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm")

// operatorBrain up to its claude binary, so the auth command runs as the same OS user with the same HOME
fun brainAuthCommand(operatorBrain: String?): String? =
    operatorBrain?.let { CLAUDE_PREFIX.find(it)?.groupValues?.get(1) }?.let { "$it auth" }

fun parseBrainAuth(out: String): BrainAuth? = runCatching {
    val o = Json.parseToJsonElement(out.substring(out.indexOf('{'), out.lastIndexOf('}') + 1)).jsonObject
    val at = o["loginExpiresAt"]?.jsonPrimitive?.contentOrNull?.let { s ->
        s.toLongOrNull()?.let { if (it < 100_000_000_000L) it * 1000 else it } ?: Instant.parse(s).toEpochMilli()
    }
    BrainAuth(o["loggedIn"]?.jsonPrimitive?.booleanOrNull == true, at)
}.getOrNull()

// "claude login", or "@nick claude login"
fun isLoginCommand(text: String, nickname: String) =
    text.trim().removePrefix("@").let { t -> if (t.startsWith("$nickname ", ignoreCase = true)) t.drop(nickname.length) else t }
        .trim().trimEnd('.', '!').equals("claude login", ignoreCase = true)

fun looksLikeLoginCode(text: String) = LOGIN_CODE.matches(text.trim())

// the owner's warning, or null when the login is fine (or its state is unknown)
fun loginWarning(auth: BrainAuth?, now: Long, zone: ZoneId): String? = when {
    auth == null -> null
    !auth.loggedIn -> "My Claude login has expired, so I can't work on anything until it's renewed. Reply \"claude login\" and I'll send you a sign-in link."
    auth.expiresAt != null && auth.expiresAt - now < LOGIN_WARN_BEFORE_MS ->
        "My Claude login expires ${WHEN.format(Instant.ofEpochMilli(auth.expiresAt).atZone(zone))}. Reply \"claude login\" and I'll send you a sign-in link to renew it."
    else -> null
}

class ClaudeLogin(private val command: String, private val zone: ZoneId, private val log: (String) -> Unit, private val clock: () -> Long = System::currentTimeMillis) {
    private var process: Process? = null
    private var output = StringBuffer()
    private var conversation: Uuid? = null
    private var startedAt = 0L
    private var warnedAt = 0L // ponytail: in memory, so a restart may repeat today's warning once

    suspend fun status(): BrainAuth? = withContext(Dispatchers.IO) {
        val p = ProcessBuilder("sh", "-c", "$command status --json").redirectErrorStream(true).redirectInput(File("/dev/null")).start()
        if (!p.waitFor(30, TimeUnit.SECONDS)) return@withContext null.also { p.destroyForcibly() }
        parseBrainAuth(p.inputStream.bufferedReader().readText())
    }

    // the hourly check: a warning to send now, at most once a day
    suspend fun due(): String? {
        val now = clock()
        if (now - warnedAt < LOGIN_WARN_EVERY_MS) return null
        return loginWarning(status(), now, zone)?.also { warnedAt = now }
    }

    fun awaiting(conversation: Uuid): Boolean {
        if (process != null && clock() - startedAt > LOGIN_CODE_WAIT_MS) stop()
        return process != null && this.conversation == conversation
    }

    // starts `claude auth login` and returns the owner's reply: the sign-in link, or why there is none
    suspend fun start(conversation: Uuid): String = withContext(Dispatchers.IO) {
        stop()
        val p = ProcessBuilder("sh", "-c", "$command login --claudeai").redirectErrorStream(true).start()
        val out = StringBuffer().also { output = it }
        Thread { runCatching { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } } }.apply { isDaemon = true }.start()
        val deadline = clock() + LOGIN_URL_WAIT_MS
        var url: String? = null
        while (url == null && p.isAlive && clock() < deadline) {
            url = URL.find(out)?.value
            if (url == null) Thread.sleep(200)
        }
        url = url ?: URL.find(out)?.value
        if (url == null) {
            p.destroy()
            log("claude login: no sign-in link: ${out.toString().trim().takeLast(300)}")
            return@withContext "I couldn't start the Claude sign-in: ${out.toString().trim().takeLast(300).ifEmpty { "no output" }}"
        }
        process = p
        this@ClaudeLogin.conversation = conversation
        startedAt = clock()
        log("claude login: sign-in link sent, waiting for the code")
        "Open this, sign in to Claude and approve, then paste the code it shows you here (within 15 minutes):\n$url"
    }

    // feeds the pasted code to the waiting login and returns the owner's reply
    suspend fun finish(code: String): String = withContext(Dispatchers.IO) {
        val p = process ?: return@withContext "No sign-in is waiting; reply \"claude login\" to start one."
        process = null
        conversation = null
        runCatching { p.outputStream.bufferedWriter().apply { write(code.trim()); newLine(); flush() } }
        if (!p.waitFor(60, TimeUnit.SECONDS)) p.destroy()
        val auth = status()
        if (auth?.loggedIn == true) {
            warnedAt = 0
            log("claude login: renewed")
            return@withContext "Signed in to Claude again" + (auth.expiresAt?.let { ", good until ${WHEN.format(Instant.ofEpochMilli(it).atZone(zone))}" } ?: "") + "."
        }
        val said = output.toString().lines().lastOrNull { it.isNotBlank() && URL.find(it) == null }?.trim()
        log("claude login: failed: $said")
        "That didn't work${said?.let { ": $it" } ?: ""}. Reply \"claude login\" to try again with a fresh link."
    }

    private fun stop() {
        process?.destroy()
        process = null
        conversation = null
    }
}
