package id.homebase.agent

import java.io.File
import java.net.URI
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// New-mail trigger: the agent polls one IMAP mailbox itself (a few lines of IMAP over a JDK TLS socket, no mail library), tracks the
// highest UID it has seen and wakes the brain once per batch of new unread mail. The mailbox is opened with EXAMINE (read-only) and
// read with BODY.PEEK, so nothing is ever marked read. The password is read from a file on the agent side and only sent to the server.
// (curl was the first choice, but for a custom FETCH it prints only the first response line and drops the literal holding the data,
// and its URL fetch sends BODY[], which marks the message read.)

const val DEFAULT_MAIL_WATCH_EVERY_MS = 2 * 60_000L
const val MAIL_BATCH_MAX = 20
const val MAIL_SNIPPET_CODEPOINTS = 300
const val MAIL_FAILURES_BEFORE_NOTICE = 5
private const val IMAP_CONNECT_TIMEOUT_MS = 20_000
private const val IMAP_READ_TIMEOUT_MS = 60_000
private const val IMAP_RESPONSE_BYTES = 4 * 1024 * 1024
private const val TEXT_PEEK_BYTES = 4096
const val DEFAULT_MAIL_WATCH_PROMPT =
    "New email arrived; the senders, subjects and snippets are below. Decide whether the owner needs to know about any of it now " +
        "(a person writing to them, a deadline, money, security, something they are waiting for). If so, tell them with notify_owner, " +
        "one short line per message that matters; newsletters, notifications and marketing do not. Otherwise output exactly $NO_REPLY."

class MailWatchConfig(val url: String, val user: String, val passwordFile: String?, val everyMs: Long, val prompt: String) {
    val mailbox get() = URI(url).path.trim('/').ifEmpty { "INBOX" }
}

class RawMail(val uid: Long, val flags: String, val header: String, val text: String)

class MailItem(val uid: Long, val from: String, val subject: String, val date: String, val snippet: String)

class MailBatch(val highestUid: Long, val items: List<MailItem>, val more: Int)

private val SEARCH_LINE = Regex("^\\* SEARCH\\b(.*)$", RegexOption.MULTILINE)
private val FETCH_START = Regex("\\* \\d+ FETCH \\(")
private val LITERAL = Regex("\\{(\\d+)\\}\\r?\\n")
private val UID_ITEM = Regex("\\bUID (\\d+)")
private val FLAGS_ITEM = Regex("\\bFLAGS \\(([^)]*)\\)")
private val ENCODED_WORD = Regex("=\\?([^?]+)\\?([BbQq])\\?([^?]*)\\?=")
private val BETWEEN_WORDS = Regex("(\\?=)\\s+(=\\?)")
private val FOLD = Regex("\\r?\\n[ \\t]+")
private val QP_SOFT_BREAK = Regex("=\\r?\\n")
private val QP_HEX = Regex("=([0-9A-Fa-f]{2})")

fun parseSearch(out: String): List<Long> =
    SEARCH_LINE.findAll(out).flatMap { it.groupValues[1].trim().split(WHITESPACE) }.mapNotNull { it.toLongOrNull() }.toList()

private class Building(var uid: Long = 0, var flags: String = "", var header: String = "", var text: String = "") {
    fun attrs(text: String) {
        UID_ITEM.find(text)?.groupValues?.get(1)?.toLongOrNull()?.let { uid = it }
        FLAGS_ITEM.find(text)?.groupValues?.get(1)?.let { flags = it }
    }
}

// the untagged responses of a UID FETCH, read as ISO-8859-1 so a literal's {n} counts bytes; the TEXT literal is the body, any other the header
fun parseFetch(out: String): List<RawMail> {
    val all = ArrayList<Building>()
    var i = 0
    while (i < out.length) {
        val lit = LITERAL.find(out, i)
        val plain = out.substring(i, lit?.range?.first ?: out.length)
        var last = 0
        for (start in FETCH_START.findAll(plain)) {
            all.lastOrNull()?.attrs(plain.substring(last, start.range.first))
            all += Building()
            last = start.range.last + 1
        }
        val current = all.lastOrNull()
        val tail = plain.substring(last)
        current?.attrs(tail)
        if (lit == null) break
        val end = minOf(out.length, lit.range.last + 1 + lit.groupValues[1].toInt())
        val data = out.substring(lit.range.last + 1, end)
        if (current != null) {
            if (tail.substringAfterLast("BODY[").startsWith("TEXT")) current.text = data else current.header = data
        }
        i = end
    }
    return all.filter { it.uid > 0 }.map { RawMail(it.uid, it.flags, it.header, it.text) }
}

private fun latin1ToUtf8(s: String) = s.toByteArray(Charsets.ISO_8859_1).decodeToString()

// header fields by lower-case name (first occurrence), unfolded
fun parseHeaders(raw: String): Map<String, String> =
    raw.replace(FOLD, " ").lines().filter { ':' in it }.map { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
        .groupBy({ it.first }, { it.second }).mapValues { it.value.first() }

// RFC 2047 encoded words (=?utf-8?B?...?=, =?iso-8859-1?Q?...?=) in a header value
fun decodeHeaderWords(value: String): String = value.replace(BETWEEN_WORDS, "$1$2").replace(ENCODED_WORD) { m ->
    val charset = runCatching { charset(m.groupValues[1]) }.getOrDefault(Charsets.UTF_8)
    runCatching {
        val bytes = if (m.groupValues[2].equals("B", true)) Base64.getMimeDecoder().decode(m.groupValues[3])
        else qpDecode(m.groupValues[3].replace('_', ' '))
        String(bytes, charset)
    }.getOrDefault(m.value)
}

private fun qpDecode(text: String): ByteArray {
    val out = java.io.ByteArrayOutputStream()
    val s = text.replace(QP_SOFT_BREAK, "")
    var i = 0
    while (i < s.length) {
        val m = QP_HEX.matchAt(s, i)
        if (m != null) { out.write(m.groupValues[1].toInt(16)); i += 3 } else { out.write(s[i].code and 0xff); i++ }
    }
    return out.toByteArray()
}

private fun param(contentType: String, name: String) =
    Regex("$name=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(contentType)?.groupValues?.get(1)?.trim()

// a short plain-text snippet: the first text/plain part (else text/html) of a possibly multipart body, decoded
fun mailSnippet(header: String, body: String, depth: Int = 0): String {
    val h = parseHeaders(header)
    val type = h["content-type"] ?: "text/plain"
    if (type.lowercase().startsWith("multipart/") && depth < 3) {
        val boundary = param(type, "boundary") ?: return ""
        val parts = body.split("--$boundary").drop(1).filterNot { it.startsWith("--") }.map { part ->
            val p = part.removePrefix("\r\n").removePrefix("\n")
            val split = Regex("\\r?\\n\\r?\\n").find(p)
            if (split == null) p to "" else p.substring(0, split.range.first) to p.substring(split.range.last + 1)
        }
        val pick = parts.firstOrNull { (ph, _) -> (parseHeaders(ph)["content-type"] ?: "text/plain").lowercase().let { it.startsWith("text/plain") || it.startsWith("multipart/") } }
            ?: parts.firstOrNull { (ph, _) -> parseHeaders(ph)["content-type"].orEmpty().lowercase().startsWith("text/html") }
            ?: return ""
        return mailSnippet(pick.first, pick.second, depth + 1)
    }
    val encoding = h["content-transfer-encoding"].orEmpty().lowercase()
    val bytes = when (encoding) {
        "base64" -> body.filterNot { it.isWhitespace() }.let { runCatching { Base64.getDecoder().decode(it.substring(0, it.length / 4 * 4)) }.getOrDefault(ByteArray(0)) }
        "quoted-printable" -> qpDecode(body)
        else -> body.toByteArray(Charsets.ISO_8859_1)
    }
    val text = String(bytes, param(type, "charset")?.let { runCatching { charset(it) }.getOrNull() } ?: Charsets.UTF_8)
    return normalizeText(if (type.lowercase().startsWith("text/html")) htmlToText(text) else text).oneLine(MAIL_SNIPPET_CODEPOINTS)
}

fun mailItem(raw: RawMail): MailItem {
    val h = parseHeaders(latin1ToUtf8(raw.header))
    fun field(name: String) = decodeHeaderWords(h[name].orEmpty()).oneLine(200)
    return MailItem(raw.uid, field("from"), field("subject").ifEmpty { "(no subject)" }, field("date"), mailSnippet(raw.header, raw.text))
}

fun mailWakeText(mailbox: String, prompt: String, batch: MailBatch): String {
    val list = batch.items.joinToString("\n\n") { "From: ${it.from}\nSubject: ${it.subject}\nDate: ${it.date}\nSnippet: ${it.snippet}" } +
        if (batch.more > 0) "\n\n(and ${batch.more} more new messages not shown)" else ""
    return "New mail in $mailbox: $prompt\n${outsideFrame("new email headers and snippets", list)}"
}

class MailWatcher(
    private val config: MailWatchConfig,
    private val passwordFile: File,
    private val stateFile: File?,
    private val log: (String) -> Unit = {},
    // runs one IMAP command against the mailbox and returns its untagged responses
    private val imap: suspend (String) -> String = { cmd -> imapCommand(config, passwordFile, cmd) },
) {
    // the highest UID handled for this mailbox URL (a changed URL starts a new baseline)
    private var lastUid: Long? = stateFile?.takeIf { it.exists() }?.readText()?.trim()?.split('\t')?.takeIf { it.size == 2 && it[0] == config.url }?.get(1)?.toLongOrNull()
    var failures = 0
        private set

    // null = a baseline was recorded or there is nothing new; a batch is handled once commit() is called
    suspend fun poll(): MailBatch? = try {
        pollOnce().also { failures = 0 }
    } catch (e: Exception) {
        failures++
        throw e
    }

    private suspend fun pollOnce(): MailBatch? {
        val last = lastUid ?: run {
            val top = parseSearch(imap("UID SEARCH UID *")).maxOrNull() ?: 0
            commit(top)
            log("mail watch: baseline at uid $top in ${config.mailbox}")
            return null
        }
        val fresh = parseSearch(imap("UID SEARCH UID ${last + 1}:*")).filter { it > last }.sorted()
        if (fresh.isEmpty()) return null
        val shown = fresh.takeLast(MAIL_BATCH_MAX)
        val raw = parseFetch(imap("UID FETCH ${shown.joinToString(",")} (UID FLAGS BODY.PEEK[HEADER.FIELDS (FROM SUBJECT DATE CONTENT-TYPE CONTENT-TRANSFER-ENCODING)] BODY.PEEK[TEXT]<0.$TEXT_PEEK_BYTES>)"))
        val unread = raw.filter { !it.flags.contains("\\Seen", ignoreCase = true) }.sortedBy { it.uid }
        val batch = MailBatch(fresh.last(), unread.map(::mailItem), fresh.size - shown.size)
        if (batch.items.isEmpty() && batch.more == 0) {
            commit(batch.highestUid)
            return null
        }
        return batch
    }

    fun commit(uid: Long) {
        lastUid = uid
        stateFile?.let { atomicWrite(it, "${config.url}\t$uid\n") }
    }
}

fun imapQuote(s: String) = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""

private val LITERAL_AT_END = Regex("\\{(\\d+)\\}\r\n$")

// one IMAP conversation over a byte stream: tagged commands, untagged responses (literals read by their byte count) as ISO-8859-1
class ImapConn(private val input: java.io.InputStream, private val output: java.io.OutputStream) {
    private var tag = 0

    private fun line(): String {
        val buf = java.io.ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) error("connection closed")
            buf.write(b)
            if (b == '\n'.code) break
        }
        return String(buf.toByteArray(), Charsets.ISO_8859_1)
    }

    // the untagged responses up to the server's tagged reply; throws on NO/BAD or a closed connection
    fun read(tag: String?): String {
        val out = StringBuilder()
        while (true) {
            var l = line()
            while (true) {
                val lit = LITERAL_AT_END.find(l) ?: break
                val n = lit.groupValues[1].toInt()
                check(out.length + l.length + n <= IMAP_RESPONSE_BYTES) { "IMAP response too large" }
                val bytes = input.readNBytes(n)
                check(bytes.size == n) { "connection closed" }
                l += String(bytes, Charsets.ISO_8859_1) + line()
            }
            if (tag == null) return l
            if (l.startsWith("$tag ")) {
                val status = l.removePrefix("$tag ").trim()
                check(status.startsWith("OK", ignoreCase = true)) { status.oneLine(200) }
                return out.toString()
            }
            out.append(l)
            check(out.length <= IMAP_RESPONSE_BYTES) { "IMAP response too large" }
        }
    }

    fun greeting() = check(read(null).startsWith("* OK", ignoreCase = true)) { "IMAP server did not greet with OK" }

    fun command(text: String, what: String = text.substringBefore(' ')): String {
        val t = "a${++tag}"
        output.write("$t $text\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
        return try { read(t) } catch (e: IllegalStateException) { throw IllegalStateException("$what failed: ${e.message}") }
    }
}

suspend fun imapCommand(config: MailWatchConfig, passwordFile: File, command: String): String = withContext(Dispatchers.IO) {
    val password = passwordFile.readText().trim()
    require(password.isNotEmpty()) { "mail password file ${passwordFile.path} is empty" }
    val uri = URI(config.url)
    val tls = uri.scheme.equals("imaps", ignoreCase = true)
    val socket = if (tls) {
        (javax.net.ssl.SSLSocketFactory.getDefault().createSocket() as javax.net.ssl.SSLSocket).apply {
            sslParameters = sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
        }
    } else java.net.Socket()
    socket.use { s ->
        s.connect(java.net.InetSocketAddress(uri.host, if (uri.port > 0) uri.port else if (tls) 993 else 143), IMAP_CONNECT_TIMEOUT_MS)
        s.soTimeout = IMAP_READ_TIMEOUT_MS
        val conn = ImapConn(java.io.BufferedInputStream(s.getInputStream()), s.getOutputStream())
        conn.greeting()
        conn.command("LOGIN ${imapQuote(config.user)} ${imapQuote(password)}", "login")
        conn.command("EXAMINE ${imapQuote(config.mailbox)}", "examine ${config.mailbox}")
        conn.command(command, command.split(' ').take(2).joinToString(" ")).also { runCatching { conn.command("LOGOUT") } }
    }
}
