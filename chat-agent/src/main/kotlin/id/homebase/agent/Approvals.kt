package id.homebase.agent

import id.homebase.api.common.OdinId
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

const val POST_FILE = "post.json"
const val POSTS_DIR = "posts"
const val PUBLISH_TIMEOUT_MS = 10 * 60_000L
const val MAX_POST_BYTES = 100L * 1024 * 1024
private const val MAX_APPROVALS = 500
private const val KEPT_OUTPUT_CODEPOINTS = 4000
private val APPROVAL_ID = Regex("[0-9a-f]{6}")
private val SLIDE_FILE = Regex("slide-\\d+\\.(png|jpe?g)", RegexOption.IGNORE_CASE)
private val PDF_FILE = Regex(".+\\.pdf", RegexOption.IGNORE_CASE)
private const val MAX_LISTED_FILES = 40
// post.json fields that change what gets published. Adding a name never changes the hash of a post that lacks the field,
// so older requests keep matching; one that has it re-hashes differently and needs a new request (approve refuses, fail closed).
private val HASHED_FIELDS = setOf("text", "channels", "title", "alt", "slides", "format", "link", "first_comment")
val APPROVAL_TOOL_NAMES = setOf("request_approval", "publish_post")

// a standing "always allow" for one channel in one conversation; only the operator command path creates one
data class Grant(val conversation: String, val channel: String, val grantedBy: String, val grantedAt: Long)

// case-insensitive, and x and twitter are one channel
fun normalizeChannel(channel: String): String = channel.trim().lowercase().let { if (it == "twitter") "x" else it }

// a post that names no channels goes to the agent's own default destination: its grants use this key
const val DEFAULT_CHANNEL = "default"

fun postChannels(post: JsonObject): List<String> =
    ((post["channels"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: listOfNotNull((post["channels"] as? JsonPrimitive)?.contentOrNull))
        .map(::normalizeChannel).filter { it.isNotEmpty() }.distinct().ifEmpty { listOf(DEFAULT_CHANNEL) }

private const val LABEL_CODEPOINTS = 80
private const val RECENT_LISTED = 10
private val PDF_PAGE = Regex("/Type\\s*/Page(?![s\\w])")

fun field(post: JsonObject, k: String): String? = when (val v = post[k]) {
    is JsonArray -> v.joinToString(", ") { (it as? JsonPrimitive)?.contentOrNull ?: it.toString() }
    is JsonPrimitive -> v.contentOrNull
    else -> null
}?.takeIf { it.isNotBlank() }

// a cheap count of uncompressed page objects; null when it finds none (object streams hide them)
fun pdfPages(bytes: ByteArray): Int? = PDF_PAGE.findAll(String(bytes, Charsets.ISO_8859_1)).count().takeIf { it > 0 }

class Decision(val id: String, val approval: Approval?, val ok: Boolean, val text: String)

enum class ApprovalStatus { PENDING, APPROVED, REJECTED, PUBLISHED }

data class Approval(
    val id: String,
    val conversation: String,
    val dir: String,
    val hash: String,
    val requestedBy: String,
    val requestedAt: Long,
    val status: ApprovalStatus = ApprovalStatus.PENDING,
    val decidedBy: String? = null,
    val decidedAt: Long? = null,
    val publishedAt: Long? = null,
    val output: String? = null,
    // the request card's message id: only a button on that card can decide this approval
    val card: String? = null,
    val label: String? = null,
    // the post's channels at request time, for naming it back to people
    val channels: List<String> = emptyList(),
    // the request's other messages (slides, PDFs, the text request): a reply to one of them, like one to the card, is about this approval
    val messages: List<String> = emptyList(),
)

fun canonicalJson(e: JsonElement): String = when (e) {
    is JsonObject -> e.entries.sortedBy { it.key }.joinToString(",", "{", "}") { JsonPrimitive(it.key).toString() + ":" + canonicalJson(it.value) }
    is JsonArray -> e.joinToString(",", "[", "]") { canonicalJson(it) }
    else -> e.toString()
}

private fun postFiles(root: Path): List<Pair<String, Path>> {
    val out = ArrayList<Pair<String, Path>>()
    Files.walk(root).use { paths ->
        paths.forEach { p ->
            val name = root.relativize(p).invariantSeparatorsPathString
            require(!Files.isSymbolicLink(p)) { "$name is a symlink; a post holds plain files only" }
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) out += name to p
        }
    }
    return out.sortedBy { it.first }
}

private fun readPostFiles(root: File): List<Pair<String, ByteArray>> {
    var total = 0L
    return postFiles(root.toPath()).map { (name, path) ->
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes((MAX_POST_BYTES - total + 1).toInt()) }
        total += bytes.size
        require(total <= MAX_POST_BYTES) { "post is over ${formatSize(MAX_POST_BYTES)}" }
        name to bytes
    }
}

private fun parsePost(bytes: ByteArray): JsonObject =
    runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrElse { throw IllegalArgumentException("$POST_FILE is not a JSON object") }

// post.json fields the brain writes after approval (approved_by, buffer, ...) stay out of the hash
fun postHash(files: List<Pair<String, ByteArray>>): String {
    val md = MessageDigest.getInstance("SHA-256")
    fun field(name: String, bytes: ByteArray) {
        md.update(name.toByteArray())
        md.update(0)
        md.update(bytes.size.toString().toByteArray())
        md.update(0)
        md.update(bytes)
    }
    val post = files.firstOrNull { it.first == POST_FILE } ?: throw IllegalArgumentException("no $POST_FILE in the post dir")
    files.filter { it.first != POST_FILE }.forEach { (name, bytes) -> field(name, bytes) }
    field(POST_FILE, canonicalJson(JsonObject(parsePost(post.second).filterKeys { it in HASHED_FIELDS })).toByteArray())
    return md.digest().joinToString("") { "%02x".format(it) }
}

private fun sha256Hex(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

fun postHash(dir: File): String = postHash(readPostFiles(dir))

fun resolvePostDir(cwd: File, dir: String): File {
    require(dir.isNotBlank() && '\u0000' !in dir) { "dir is empty" }
    val root = try {
        File(cwd, POSTS_DIR).toPath().toRealPath()
    } catch (_: java.io.IOException) {
        throw IllegalArgumentException("${File(cwd, POSTS_DIR)} does not exist")
    }
    val real = try {
        val raw = Path.of(dir)
        (if (raw.isAbsolute) raw else cwd.toPath().toRealPath().resolve(raw)).toRealPath()
    } catch (_: java.io.IOException) {
        throw IllegalArgumentException("no such post dir: $dir")
    } catch (_: java.nio.file.InvalidPathException) {
        throw IllegalArgumentException("invalid post dir: $dir")
    }
    require(real.startsWith(root) && real != root) { "$dir is not inside $root" }
    require(Files.isDirectory(real)) { "$dir is not a directory" }
    require(Files.isRegularFile(real.resolve(POST_FILE), LinkOption.NOFOLLOW_LINKS)) { "no $POST_FILE in $dir" }
    return real.toFile()
}

// what is shown, hashed and published is this private copy, so a later write into the post dir cannot slip in
private fun snapshot(files: List<Pair<String, ByteArray>>): File {
    val dir = tempDir("post")
    for ((name, bytes) in files) File(dir, name).apply { parentFile.mkdirs() }.writeBytes(bytes)
    return dir
}

class ApprovalStore(private val file: File?, private val log: (String) -> Unit = {}, private val now: () -> Long = System::currentTimeMillis) {
    private val items = ArrayList<Approval>()
    private val grants = ArrayList<Grant>()
    private val grantsFile = file?.let { File(it.absoluteFile.parentFile, it.nameWithoutExtension + "-grants.json") }

    init {
        loadJsonRecords(file, "approvals", now, log) { o ->
            fun s(k: String) = o.getValue(k).jsonPrimitive.content
            fun opt(k: String) = o[k]?.jsonPrimitive?.contentOrNull
            fun list(k: String) = (o[k] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.orEmpty()
            items += Approval(
                s("id").also { require(APPROVAL_ID.matches(it)) }, Uuid.parse(s("conversation")).toString(), s("dir"), s("hash"), s("requestedBy"),
                o.getValue("requestedAt").jsonPrimitive.long, ApprovalStatus.valueOf(s("status").uppercase()),
                opt("decidedBy"), o["decidedAt"]?.jsonPrimitive?.longOrNull, o["publishedAt"]?.jsonPrimitive?.longOrNull, opt("output"),
                opt("card"), opt("label"), list("channels"), list("messages"),
            )
        }
        loadJsonRecords(grantsFile, "approval grants", now, log) { o ->
            fun s(k: String) = o.getValue(k).jsonPrimitive.content
            grants += Grant(Uuid.parse(s("conversation")).toString(), normalizeChannel(s("channel")).also { require(it.isNotEmpty()) }, s("grantedBy"), o.getValue("grantedAt").jsonPrimitive.long)
        }
    }

    private fun saveGrants() {
        grantsFile?.let { f ->
            atomicWrite(f, JsonArray(grants.map { g ->
                buildJsonObject { put("conversation", g.conversation); put("channel", g.channel); put("grantedBy", g.grantedBy); put("grantedAt", g.grantedAt) }
            }).toString())
        }
    }

    @Synchronized fun grant(conversation: Uuid, channels: List<String>, by: String) {
        val chans = channels.map(::normalizeChannel).toSet()
        grants.removeAll { it.conversation == conversation.toString() && it.channel in chans }
        chans.forEach { grants += Grant(conversation.toString(), it, by, now()) }
        saveGrants()
    }

    // null = every grant in the conversation; returns what was removed
    @Synchronized fun revoke(conversation: Uuid, channel: String?): List<Grant> {
        val gone = grants.filter { it.conversation == conversation.toString() && (channel == null || it.channel == normalizeChannel(channel)) }
        if (gone.isNotEmpty()) { grants.removeAll(gone.toSet()); saveGrants() }
        return gone
    }

    @Synchronized fun grants(conversation: Uuid) = grants.filter { it.conversation == conversation.toString() }

    private fun save() {
        file?.let { f ->
            atomicWrite(f, JsonArray(items.map { a ->
                fun opt(v: String?) = v?.let(::JsonPrimitive) ?: JsonNull
                fun opt(v: Long?) = v?.let(::JsonPrimitive) ?: JsonNull
                buildJsonObject {
                    put("id", a.id); put("conversation", a.conversation); put("dir", a.dir); put("hash", a.hash); put("requestedBy", a.requestedBy)
                    put("requestedAt", a.requestedAt); put("status", a.status.name.lowercase()); put("decidedBy", opt(a.decidedBy)); put("decidedAt", opt(a.decidedAt))
                    put("publishedAt", opt(a.publishedAt)); put("output", opt(a.output)); put("card", opt(a.card)); put("label", opt(a.label))
                    put("channels", JsonArray(a.channels.map(::JsonPrimitive))); put("messages", JsonArray(a.messages.map(::JsonPrimitive)))
                }
            }).toString())
        }
    }

    @Synchronized fun request(conversation: Uuid, dir: String, hash: String, requestedBy: String, label: String? = null, channels: List<String> = emptyList()): Pair<Approval, List<Approval>> {
        val superseded = items.filter { it.dir == dir && it.status == ApprovalStatus.PENDING }
        items.removeAll(superseded.toSet())
        val id = generateSequence { newToken(3) }.first { c -> items.none { it.id == c } }
        val a = Approval(id, conversation.toString(), dir, hash, requestedBy, now(), label = label, channels = channels)
        items += a
        while (items.size > MAX_APPROVALS) items.firstOrNull { it.status == ApprovalStatus.REJECTED || it.status == ApprovalStatus.PUBLISHED }?.let(items::remove) ?: break
        save()
        return a to superseded
    }

    @Synchronized fun find(conversation: Uuid, id: String) = items.firstOrNull { it.id == id.lowercase() && it.conversation == conversation.toString() }

    @Synchronized fun setSent(id: String, card: Uuid?, messages: List<Uuid>) {
        val i = items.indexOfFirst { it.id == id }
        if (i >= 0) { items[i] = items[i].copy(card = card?.toString(), messages = messages.map { it.toString() }); save() }
    }

    // the approval whose request card or other request message [message] is
    @Synchronized fun byMessage(conversation: Uuid, message: Uuid): Approval? = message.toString().let { m ->
        items.lastOrNull { it.conversation == conversation.toString() && (it.card == m || m in it.messages) }
    }

    @Synchronized fun remove(id: String) {
        if (items.removeAll { it.id == id }) save()
    }

    @Synchronized fun transition(id: String, from: Set<ApprovalStatus>, change: (Approval) -> Approval): Approval? {
        val i = items.indexOfFirst { it.id == id && it.status in from }
        if (i < 0) return null
        items[i] = change(items[i])
        save()
        return items[i]
    }

    @Synchronized fun list(conversation: Uuid) = items.filter { it.conversation == conversation.toString() }

    @Synchronized fun pendingCount() = items.count { it.status == ApprovalStatus.PENDING }
}

class ApprovalGate(
    val store: ApprovalStore,
    private val cwd: File?,
    private val nickname: String,
    private val publishCommand: String?,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val publishTimeoutMs: Long = PUBLISH_TIMEOUT_MS,
) {
    private val publishing = ConcurrentHashMap.newKeySet<String>()

    fun banner() = "approvals: ${store.pendingCount()} pending, posts in ${cwd?.let { File(it, POSTS_DIR).path } ?: "(no operatorCwd, request_approval refuses)"}, publishCommand ${if (publishCommand != null) "set" else "unset (publish_post refuses)"}"

    private fun name(a: Approval) = File(a.dir).name

    fun label(a: Approval) = a.label ?: humanizeSlug(name(a))

    private fun channelsShown(a: Approval) = a.channels.takeIf { it.isNotEmpty() }?.joinToString(", ", transform = ::channelLabel)

    // how people see a request: the post's name and its channels, e.g. "Launch · LinkedIn, X"
    fun title(a: Approval) = listOfNotNull(label(a), channelsShown(a)).joinToString(" \u00b7 ")

    // the name first, the id after it for typed commands
    fun ref(a: Approval) = "${title(a)} (${a.id})"

    // a card row: the name in bold, then the channels
    fun rowLabel(a: Approval) = listOfNotNull("**${label(a)}**", channelsShown(a)).joinToString(" \u00b7 ")

    fun describe(a: Approval) =
        "${ref(a)}: ${a.status.name.lowercase()}, requested by ${a.requestedBy}" + (a.decidedBy?.let { ", ${if (a.status == ApprovalStatus.REJECTED) "rejected" else "approved"} by $it" } ?: "")

    fun replyTarget(conversation: Uuid, parent: Uuid) = store.byMessage(conversation, parent)

    suspend fun request(backend: AgentBackend, scope: ApprovalScope, dir: String): ToolReply {
        val base = cwd ?: return ToolReply("approvals need operatorCwd; posts live in <operatorCwd>/$POSTS_DIR", true)
        val real = resolvePostDir(base, dir)
        val files = readPostFiles(real)
        val hash = postHash(files)
        val post = parsePost(files.first { it.first == POST_FILE }.second)
        val slides = files.filter { SLIDE_FILE.matches(it.first) }.map { OutFile(File(it.first).name, it.second) }
        // every hashed file is either sent for review or listed with its size and digest: nothing approved goes unseen
        val pdfs = files.filter { PDF_FILE.matches(it.first) && it.second.isNotEmpty() && it.second.size <= MAX_OUT_BYTES }
        val (a, superseded) = store.request(scope.conversation, real.path, hash, scope.requester, postLabel(post, real), postChannels(post))
        superseded.forEach { log("approval ${it.id} superseded by ${a.id} dir=${it.dir}") }
        log("approval ${a.id} requested by ${scope.requester} in ${scope.conversation} dir=${a.dir} hash=$hash")
        val channels = postChannels(post)
        val held = store.grants(scope.conversation).associateBy { it.channel }
        if (channels.all { it in held }) {
            val by = "auto:" + channels.map { held.getValue(it).grantedBy }.distinct().joinToString(",")
            store.transition(a.id, setOf(ApprovalStatus.PENDING)) { it.copy(status = ApprovalStatus.APPROVED, decidedBy = by, decidedAt = now()) }
            log("approval ${a.id} auto-approved by standing grant ($by) channels=${channels.joinToString(",")} dir=${a.dir} hash=$hash")
            return ToolReply("approval ${a.id} (${title(a)}) is pre-approved: an operator has a standing approval for ${channels.joinToString(", ")} in this chat, so nothing was sent for review. Call publish_post with id ${a.id} now. Any change to the post after this needs a new request.")
        }
        try {
            val messages = ArrayList<Uuid>()
            slides.chunked(MAX_OUT_FILES).forEachIndexed { i, chunk ->
                val first = i * MAX_OUT_FILES + 1
                messages += backend.sendFiles(scope.conversation, chunk, tagged(backend.sendPrefix, "${label(a)}: slides $first-${first + chunk.size - 1} of ${slides.size} (${a.id})"))
            }
            pdfs.forEachIndexed { i, (name, bytes) ->
                messages += backend.sendFiles(scope.conversation, listOf(OutFile(File(name).name, bytes)), tagged(backend.sendPrefix, "${label(a)}: document ${i + 1} of ${pdfs.size}: $name (${a.id})"))
            }
            val sent = pdfs.map { it.first }.toSet()
            val card = sendRequestCard(backend, scope.conversation, a, post, files, slides, pdfs)
            if (card == null) messages += backend.send(scope.conversation, tagged(backend.sendPrefix, approvalText(a, post, files, slides.size, sent)))
            store.setSent(a.id, card, messages)
        } catch (e: Exception) {
            store.remove(a.id)
            log("approval ${a.id} dropped: the request could not be sent (${e.message})")
            throw e
        }
        closeSuperseded(backend, scope.conversation, superseded, a.id)
        return ToolReply("approval ${a.id} (${title(a)}) requested. An operator must press Approve on the request card, reply yes / no / always to it, or send '@$nickname approve ${a.id}' in this chat (several ids in one message and 'approve all' also work; 'approve all always' also gives a standing approval for the post's channels, so later posts there publish without asking; in a DM the @$nickname tag is optional). Only the operator's own command approves: you cannot, so when asked to stop asking, point them to 'approve all always'; once one does, you are woken with a new message naming the approved id(s), so do not wait or poll: end this turn, then call publish_post with id ${a.id} when woken. Any change to the post after this needs a new request.")
    }

    private fun postLabel(post: JsonObject, dir: File) = (field(post, "title") ?: field(post, "topic"))?.oneLine(LABEL_CODEPOINTS) ?: humanizeSlug(dir.name)

    private fun commands(a: Approval) =
        "Publish exactly this: @$nickname approve ${a.id}\nDiscard it: @$nickname reject ${a.id}\nEverything pending: @$nickname approve all (add 'always' to stop asking for these channels)"

    private fun how(name: String, bytes: ByteArray, sentPdfs: Set<String>) = when {
        SLIDE_FILE.matches(name) -> "sent as a slide"
        name in sentPdfs -> "sent as a document"
        PDF_FILE.matches(name) -> if (bytes.isEmpty()) "NOT sent: empty" else "NOT sent: over ${formatSize(MAX_OUT_BYTES)}, check it on the machine"
        else -> "not sent"
    }

    // the card, or null when this chat or client cannot take one (then the caller sends the text)
    private suspend fun sendRequestCard(
        backend: AgentBackend, conversation: Uuid, a: Approval, post: JsonObject, files: List<Pair<String, ByteArray>>, slides: List<OutFile>, pdfs: List<Pair<String, ByteArray>>,
    ): Uuid? {
        if (backend.disclose(conversation, "").isNotBlank()) return null
        val sentPdfs = pdfs.map { it.first }.toSet()
        val images = slides.filter { it.bytes.size <= MAX_OUT_BYTES && decodeImage(it.bytes) != null }
        val hashed = files.filter { it.first != POST_FILE }
        val info = RequestCardInfo(
            id = a.id, name = label(a), channels = postChannels(post), format = field(post, "format"), text = field(post, "text"),
            link = field(post, "link"), firstComment = field(post, "first_comment"), imageCount = images.size,
            documents = pdfs.map { (name, bytes) -> name + (pdfPages(bytes)?.let { ", $it page${if (it == 1) "" else "s"}" } ?: "") },
            files = hashed.map { (name, bytes) -> FileRow(name, formatSize(bytes.size.toLong()), sha256Hex(bytes).take(12), how(name, bytes, sentPdfs)) },
            requestedBy = a.requestedBy,
        )
        val tree = requestCardTree(info) ?: return null
        val body = approvalText(a, post, files, slides.size, sentPdfs)
        val fallback = body.substringBefore('\n') + "\n" + commands(a) + "\n" + body.substringAfter('\n').substringBeforeLast(commands(a)).trim()
        return try {
            sendUi(backend, conversation, tree, fallback, "Approval needed: ${info.name}", images)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("approval ${a.id} card not sent, sending text instead: ${e.message}")
            null
        }
    }

    private suspend fun closeSuperseded(backend: AgentBackend, conversation: Uuid, superseded: List<Approval>, by: String) {
        val cards = superseded.mapNotNull { a -> a.card?.let { a to it } }.ifEmpty { return }
        try {
            val recent = backend.messages(conversation, LOOKUP_WINDOW)
            for ((a, card) in cards) {
                val msg = recent.firstOrNull { it.id.toString() == card } ?: continue
                editUi(backend, conversation, msg, resultCardTree(title(a), a.id, "Superseded", "secondary", "A newer request replaced this one."), "${title(a)}: superseded by a newer request (${a.id}, replaced by $by)", null)
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            log("superseded approval card not updated: ${e.message}")
        }
    }

    private fun approvalText(a: Approval, post: JsonObject, files: List<Pair<String, ByteArray>>, slides: Int, sentPdfs: Set<String>): String {
        fun text(k: String) = field(post, k)
        return buildString {
            appendLine("Approval needed: ${title(a)} (requested by ${a.requestedBy}, id ${a.id})")
            appendLine("Channels: ${text("channels") ?: DEFAULT_CHANNEL}")
            text("title")?.let { appendLine("Title: $it") }
            text("format")?.let { appendLine("Format: $it") }
            text("link")?.let { appendLine("Link: $it") }
            text("first_comment")?.let { appendLine("First comment: $it") }
            appendLine("Slides: $slides")
            val hashed = files.filter { it.first != POST_FILE }
            appendLine("Files approved (${hashed.size}, sha256 prefix):")
            hashed.take(MAX_LISTED_FILES).forEach { (name, bytes) ->
                appendLine("- $name, ${formatSize(bytes.size.toLong())}, ${sha256Hex(bytes).take(12)}: ${how(name, bytes, sentPdfs)}")
            }
            if (hashed.size > MAX_LISTED_FILES) appendLine("- ... and ${hashed.size - MAX_LISTED_FILES} more")
            appendLine("Text:")
            appendLine(text("text") ?: "(none)")
            appendLine()
            append(commands(a))
        }
    }

    private fun isAll(ids: List<String>) = ids.singleOrNull()?.equals("all", ignoreCase = true) == true

    // "all" = every pending request in this conversation, as listed now; anything else is taken as typed
    fun ids(conversation: Uuid, ids: List<String>): List<String> =
        if (isAll(ids))
            store.list(conversation).filter { it.status == ApprovalStatus.PENDING }.map { it.id }.ifEmpty { listOf("all") }
        else ids

    // an untagged decision counts only if it names real requests here: "all" alone with something pending, or ids that all exist (any status)
    fun isUntaggedTarget(conversation: Uuid, ids: List<String>): Boolean =
        if (isAll(ids)) store.list(conversation).any { it.status == ApprovalStatus.PENDING }
        else ids.isNotEmpty() && ids.all { store.find(conversation, it) != null }

    fun hasGrant(conversation: Uuid, channel: String) = store.grants(conversation).any { it.channel == normalizeChannel(channel) }

    // only for an id approve() just approved: its post.json still matches the approved hash; null = unreadable, nothing granted
    fun grantFor(conversation: Uuid, id: String, by: OdinId): List<String>? {
        val a = store.find(conversation, id) ?: return null
        val channels = runCatching { postChannels(parsePost(File(a.dir, POST_FILE).readBytes())) }.getOrNull() ?: return null
        store.grant(conversation, channels, by.toString())
        log("approval grant by $by in $conversation channels=${channels.joinToString(",")} from ${a.id}")
        return channels
    }

    fun revoke(conversation: Uuid, channel: String?, by: OdinId): String {
        val gone = store.revoke(conversation, channel)
        if (gone.isEmpty()) return if (channel == null) "no standing approvals in this conversation" else "no standing approval for ${normalizeChannel(channel)} in this conversation"
        log("approval grants revoked by $by in $conversation channels=${gone.joinToString(",") { it.channel }}")
        return "revoked standing approval for ${gone.joinToString(", ") { it.channel }}"
    }

    fun approve(conversation: Uuid, id: String, by: OdinId): Decision {
        val a = store.find(conversation, id) ?: return Decision(id, null, false, "no approval request $id in this conversation")
        fun no(text: String) = Decision(a.id, a, false, text)
        if (a.status != ApprovalStatus.PENDING) return no("${ref(a)} is ${a.status.name.lowercase()}, not pending")
        val current = runCatching { postHash(File(a.dir)) }.getOrElse { return no("${ref(a)} cannot be checked (${it.message}); a new request is needed") }
        if (current != a.hash) {
            log("approval ${a.id} refused for $by: post changed since the request dir=${a.dir}")
            return no("${ref(a)} changed since it was requested, not approved; a new request is needed")
        }
        val done = store.transition(a.id, setOf(ApprovalStatus.PENDING)) { it.copy(status = ApprovalStatus.APPROVED, decidedBy = by.toString(), decidedAt = now()) }
            ?: return no("${ref(a)} is no longer pending")
        log("approval ${a.id} approved by $by requestedBy=${a.requestedBy} dir=${a.dir} hash=${a.hash}")
        return Decision(a.id, done, true, "Approved: ${ref(a)}")
    }

    fun reject(conversation: Uuid, id: String, by: OdinId): Decision {
        val a = store.find(conversation, id) ?: return Decision(id, null, false, "no approval request $id in this conversation")
        val done = store.transition(a.id, setOf(ApprovalStatus.PENDING, ApprovalStatus.APPROVED)) { it.copy(status = ApprovalStatus.REJECTED, decidedBy = by.toString(), decidedAt = now()) }
            ?: return Decision(a.id, a, false, "${ref(a)} is ${a.status.name.lowercase()}, cannot be rejected")
        log("approval ${a.id} rejected by $by requestedBy=${a.requestedBy} dir=${a.dir}")
        return Decision(a.id, done, true, "Rejected: ${ref(a)}")
    }

    // the approval a press on [card] decides, only when that card is the one request() sent for it
    fun cardDecision(conversation: Uuid, card: Uuid, actionId: String): OperatorCommand? {
        val (command, id) = approvalActionCommand(actionId) ?: return null
        return command.takeIf { store.find(conversation, id)?.card == card.toString() }
    }

    fun list(conversation: Uuid): String {
        val grants = store.grants(conversation).map { "standing approval: ${it.channel}, granted by ${it.grantedBy}" }
        val requests = store.list(conversation).map(::describe).ifEmpty { listOf("no approval requests in this conversation") }
        return (grants + requests).joinToString("\n")
    }

    fun statusChip(a: Approval) = a.status.name.lowercase().replaceFirstChar { it.uppercaseChar() }

    fun listCard(conversation: Uuid): ByteArray {
        val standing = store.grants(conversation).groupBy { it.grantedBy }.map { (by, g) -> "${g.joinToString(", ") { channelLabel(it.channel) }} (granted by $by)" }
        val (pending, done) = store.list(conversation).partition { it.status == ApprovalStatus.PENDING }
        fun row(a: Approval) = DecisionRow(rowLabel(a), statusChip(a), a.status != ApprovalStatus.REJECTED, listOfNotNull(a.decidedBy?.let { "by $it" }, "id ${a.id}").joinToString(" \u00b7 "))
        return approvalsListTree(standing, pending.takeLast(CARD_ROWS).map(::row), done.takeLast(RECENT_LISTED).reversed().map(::row))
    }

    suspend fun publish(conversation: Uuid, id: String, by: String): ToolReply {
        val command = publishCommand ?: return ToolReply("publishing not configured: set publishCommand in agent.conf", true)
        val a = store.find(conversation, id) ?: return ToolReply("no approval request $id in this conversation", true)
        when (a.status) {
            ApprovalStatus.PUBLISHED -> return ToolReply("${a.id} was already published at ${Instant.ofEpochMilli(a.publishedAt ?: 0)}", true)
            ApprovalStatus.PENDING -> return ToolReply("${a.id} is not approved yet; an operator must send '@$nickname approve ${a.id}' (or 'approve all', or 'approve all always' for a standing approval of these channels; you cannot approve)", true)
            ApprovalStatus.REJECTED -> return ToolReply("${a.id} was rejected", true)
            ApprovalStatus.APPROVED -> Unit
        }
        if (!publishing.add(a.id)) return ToolReply("${a.id} is already being published", true)
        try {
            val files = readPostFiles(File(a.dir))
            if (postHash(files) != a.hash) {
                log("approval ${a.id} publish refused: post changed since approval dir=${a.dir}")
                return ToolReply("${a.id} changed since it was approved, not published; request a new approval", true)
            }
            val snap = snapshot(files)
            try {
                log("approval ${a.id} publishing by $by approvedBy=${a.decidedBy} requestedBy=${a.requestedBy} dir=${a.dir}")
                val r = runShell(command.replace("{dir}", shellWord(snap.absolutePath)), emptyList(), mapOf("POST_DIR" to snap.absolutePath), publishTimeoutMs)
                val output = (r.out.trim() + r.errTail.takeIf { it.isNotEmpty() }?.let { "\nstderr: $it" }.orEmpty()).trim()
                if (r.timedOut || r.exit != 0) {
                    val why = if (r.timedOut) "timed out after ${publishTimeoutMs / 1000}s" else "exit ${r.exit}"
                    log("approval ${a.id} publish failed: $why")
                    return ToolReply(capTextBytes("publish of ${ref(a)} failed ($why); it is still approved\n$output"), true)
                }
                store.transition(a.id, setOf(ApprovalStatus.APPROVED)) {
                    it.copy(status = ApprovalStatus.PUBLISHED, publishedAt = now(), output = output.oneLineTail(KEPT_OUTPUT_CODEPOINTS))
                }
                log("approval ${a.id} published by $by approvedBy=${a.decidedBy}")
                return ToolReply(capTextBytes("published ${ref(a)}\n$output"))
            } finally {
                snap.deleteRecursively()
            }
        } finally {
            publishing.remove(a.id)
        }
    }
}

class ApprovalScope(val gate: ApprovalGate, val conversation: Uuid, val requester: String)

private suspend fun withApprovals(b: AgentBackend, block: suspend (ApprovalScope) -> ToolReply): ToolReply = guarded {
    block(b.approvals ?: return@guarded ToolReply("approvals are not available", true))
}

fun approvalTools(): List<ToolDef> = listOf(
    ToolDef(
        "request_approval",
        "Ask the operators in this chat to approve a prepared post before it is published. dir is the post folder under $POSTS_DIR/ (post.json plus slide-NN.png, optionally PDFs). The chat-agent itself sends the slides, PDFs, a list of every file, the text and an approval id; nothing can be published until an operator approves that id. Any change to the folder afterwards needs a new request.",
        buildJsonObject { put("dir", buildJsonObject { put("type", "string"); put("description", "Post folder, e.g. $POSTS_DIR/2026-11-05-launch") }) },
        listOf("dir"), stdio = false, write = true,
    ) { b, a -> withApprovals(b) { scope -> scope.gate.request(b, scope, stringArg(a, "dir") ?: "") } },
    ToolDef(
        "publish_post",
        "Publish a post an operator has approved, by approval id. Runs the configured publish command once on exactly the approved files and returns its output.",
        buildJsonObject { put("id", buildJsonObject { put("type", "string"); put("description", "Approval id") }) },
        listOf("id"), stdio = false, write = true,
    ) { b, a -> withApprovals(b) { scope ->
        val id = stringArg(a, "id") ?: return@withApprovals ToolReply("id is empty", true)
        scope.gate.publish(scope.conversation, id, scope.requester)
    } },
)
