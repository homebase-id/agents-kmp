package id.homebase.agent

import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

// The brain publishes and sends through claude.ai connector tools; a Claude Code PreToolUse hook (scripts/publish-gate.sh) asks this
// gate, over the run's own tool-server lease, whether each call matches an approved request, and the PostToolUse hook reports what went out.
const val BUFFER_CREATE = "mcp__claude_ai_Buffer__create_post"
const val BUFFER_EDIT = "mcp__claude_ai_Buffer__edit_post"
const val GMAIL_SEND = "mcp__claude_ai_Gmail__send_message"
const val GMAIL_REPLY = "mcp__claude_ai_Gmail__reply"
const val GMAIL_FORWARD = "mcp__claude_ai_Gmail__forward"
const val GMAIL_UPDATE_DRAFT = "mcp__claude_ai_Gmail__update_draft"
val GATED_TOOLS = setOf(BUFFER_CREATE, BUFFER_EDIT, GMAIL_SEND, GMAIL_REPLY, GMAIL_FORWARD, GMAIL_UPDATE_DRAFT)

// Buffer fetches an asset when it posts, so only URLs pinned to a commit are accepted: their bytes cannot change after the check
private val PINNED_ASSET = listOf(
    Regex("https://raw\\.githubusercontent\\.com/[\\w.-]+/[\\w.-]+/[0-9a-f]{40}/[^?#]+"),
    Regex("https://cdn\\.jsdelivr\\.net/gh/[\\w.-]+/[\\w.-]+@[0-9a-f]{40}/[^?#]+"),
)
private val BUFFER_ID = Regex("[0-9a-f]{24}")
private val RESPONSE_ID = Regex("\\\\*\"id\\\\*\"\\s*:\\s*\\\\*\"([A-Za-z0-9_-]{6,})")
private const val ASSET_TIMEOUT_S = 30L
private const val REMEMBERED_MS = 60 * 60_000L

class GateVerdict(val allow: Boolean, val reason: String)

private val http by lazy { HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(ASSET_TIMEOUT_S)).build() }

fun fetchPinnedAsset(url: String): ByteArray {
    val r = http.send(HttpRequest.newBuilder(URI(url)).timeout(Duration.ofSeconds(ASSET_TIMEOUT_S)).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
    r.body().use { body ->
        require(r.statusCode() == 200) { "HTTP ${r.statusCode()}" }
        val bytes = body.readNBytes((MAX_POST_BYTES + 1).toInt())
        require(bytes.size <= MAX_POST_BYTES) { "over ${formatSize(MAX_POST_BYTES)}" }
        return bytes
    }
}

private fun JsonObject.str(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.obj(k: String) = this[k] as? JsonObject
private fun JsonObject.arr(k: String) = this[k] as? JsonArray
private fun present(e: JsonElement?) = e != null && e !is JsonNull

// a thread as Buffer takes it, every item with the first = text; post.json "thread" holds the items after the first (or all of them)
fun approvedThread(post: JsonObject): List<String>? {
    val items = post.arr("thread")?.map { (it as? JsonPrimitive)?.contentOrNull ?: (it as? JsonObject)?.str("text") ?: "" }?.takeIf { it.isNotEmpty() } ?: return null
    val text = post.str("text") ?: return items
    return if (items.first() == text) items else listOf(text) + items
}

// the addresses of a field given as a string ("a@x, b@y") or a list, compared case-insensitively and in any order
private fun addresses(e: JsonElement?): Set<String> = when (e) {
    is JsonArray -> e.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
    is JsonPrimitive -> e.contentOrNull?.split(',').orEmpty()
    else -> emptyList()
}.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

private class Approved(val approval: Approval, val post: JsonObject, val hashes: Set<String>)

class PublishGate(
    private val gate: ApprovalGate,
    channels: Map<String, String>,
    private val fetch: (String) -> ByteArray,
    private val log: (String) -> Unit,
    private val now: () -> Long,
) {
    private val channels = channels.mapKeys { normalizeChannel(it.key) }
    private val store get() = gate.store

    // an allowed call, by its input, until its PostToolUse report says it went out: approval id and what to record
    private class Allowed(val approval: String, val key: String, val at: Long)
    private val allowed = ConcurrentHashMap<String, Allowed>()

    private fun digest(conversation: Uuid, tool: String, input: JsonObject) = sha256Hex("$conversation\u0000$tool\u0000${canonicalJson(input)}".toByteArray())

    // the post as approved, or why it no longer is: its folder must still hash to the approved hash
    private fun load(a: Approval): Result<Approved> = runCatching {
        val files = readPostFiles(File(a.dir))
        require(postHash(files) == a.hash) { "the post folder ${File(a.dir).name} changed since it was approved; request_approval again" }
        Approved(a, parsePost(files.first { it.first == POST_FILE }.second), files.filter { it.first != POST_FILE }.map { sha256Hex(it.second) }.toSet())
    }

    // the Buffer channel ids a post may go to; a channel without a configured id goes nowhere
    fun bufferIds(post: JsonObject): Map<String, String> = postChannels(post).mapNotNull { c ->
        (channels[c] ?: c.takeIf { BUFFER_ID.matches(it) && it in channels.values })?.let { it to c }
    }.toMap()

    fun check(conversation: Uuid, tool: String, input: JsonObject): GateVerdict {
        val v = runCatching {
            when (tool) {
                BUFFER_CREATE -> create(conversation, input)
                BUFFER_EDIT -> edit(conversation, input)
                GMAIL_SEND, GMAIL_REPLY, GMAIL_FORWARD -> email(conversation, tool, input)
                GMAIL_UPDATE_DRAFT -> updateDraft(conversation, input)
                else -> GateVerdict(true, "not gated")
            }
        }.getOrElse { GateVerdict(false, "the publish gate could not check this call (${it.message}); nothing was sent") }
        log("publish gate $conversation ${tool.substringAfterLast("__")} ${if (v.allow) "allowed" else "denied"}: ${v.reason}")
        return v
    }

    private fun allow(conversation: Uuid, tool: String, input: JsonObject, a: Approval, key: String?, why: String): GateVerdict {
        val t = now()
        allowed.entries.removeIf { t - it.value.at > REMEMBERED_MS }
        if (key != null) allowed[digest(conversation, tool, input)] = Allowed(a.id, key, t)
        return GateVerdict(true, "$why matches ${gate.ref(a)}")
    }

    // the PostToolUse report of a call that went out: the post or email is recorded, so the same approval cannot go out twice
    fun record(conversation: Uuid, tool: String, input: JsonObject, response: String) {
        val hit = allowed.remove(digest(conversation, tool, input)) ?: return
        val id = RESPONSE_ID.find(response)?.groupValues?.get(1) ?: "?"
        val a = store.markDone(hit.approval, "${hit.key}=$id") { done -> complete(done) }
        log("publish gate $conversation recorded ${hit.key}=$id for ${hit.approval}${if (a?.status == ApprovalStatus.PUBLISHED) ", now published" else ""}")
    }

    private fun doneKeys(a: Approval) = a.done.map { it.substringBefore('=') }.toSet()

    // every channel (or every approved email) went out
    private fun complete(a: Approval): Boolean {
        val post = runCatching { parsePost(File(a.dir, POST_FILE).readBytes()) }.getOrNull() ?: return false
        val keys = doneKeys(a)
        val emails = postEmails(post)
        return if (emails != null) approvedItems(a, emails.size).all { "email:$it" in keys } else bufferIds(post).keys.all { "buffer:$it" in keys }
    }

    private fun approvedItems(a: Approval, count: Int) = a.items ?: (1..count).toList()

    private fun approvedHere(conversation: Uuid) = store.list(conversation).filter { it.status == ApprovalStatus.APPROVED }.reversed()

    private fun create(conversation: Uuid, input: JsonObject): GateVerdict {
        val channel = input.str("channelId") ?: return GateVerdict(false, "create_post has no channelId")
        val candidates = approvedHere(conversation).mapNotNull { load(it).getOrNull() }
            .filter { postEmails(it.post) == null && channel in bufferIds(it.post) && "buffer:$channel" !in doneKeys(it.approval) }
        if (candidates.isEmpty()) {
            val names = channels.entries.filter { it.value == channel }.joinToString("/") { it.key }.ifEmpty { "not one this agent may post to" }
            return GateVerdict(false, "no approved, unpublished post for Buffer channel $channel ($names) in this chat. Put the post in a folder, call request_approval and publish only after an operator approves it; do not work around this")
        }
        var first: String? = null
        for (c in candidates) {
            val why = buffer(c, input, edit = false) ?: return allow(conversation, BUFFER_CREATE, input, c.approval, "buffer:$channel", "create_post to $channel")
            if (first == null) first = "${gate.ref(c.approval)}: $why"
        }
        return GateVerdict(false, "create_post does not match the approved post $first. Send exactly what was approved, or change the post and request_approval again; do not work around this")
    }

    private fun edit(conversation: Uuid, input: JsonObject): GateVerdict {
        val postId = input.str("postId") ?: return GateVerdict(false, "edit_post has no postId")
        val a = store.list(conversation).lastOrNull { a -> a.status != ApprovalStatus.REJECTED && a.done.any { it.startsWith("buffer:") && it.substringAfter('=') == postId } }
            ?: return GateVerdict(false, "Buffer post $postId was not created through an approved create_post in this chat, so it cannot be edited from here; ask the operator")
        val approved = load(a).getOrElse { return GateVerdict(false, it.message ?: "the approved post cannot be read") }
        val why = buffer(approved, input, edit = true) ?: return allow(conversation, BUFFER_EDIT, input, a, null, "edit_post of $postId")
        return GateVerdict(false, "edit_post of $postId does not match the approved post ${gate.ref(a)}: $why. Only the approved content can go out; change the post and request_approval again")
    }

    // null = the Buffer call carries exactly the approved post; else what differs. An edit may leave a field out (Buffer keeps it).
    private fun buffer(c: Approved, input: JsonObject, edit: Boolean): String? {
        val post = c.post
        val text = post.str("text") ?: return "the approved post has no text"
        if (!(edit && !present(input["text"])) && input.str("text") != text) return "text differs from the approved text"
        val metadata = input.obj("metadata")
        val platforms = metadata?.values?.mapNotNull { it as? JsonObject }.orEmpty()
        val thread = platforms.firstNotNullOfOrNull { it.arr("thread") }
        val wanted = approvedThread(post)
        if (wanted != null) {
            if (thread == null) { if (!edit) return "the approved post is a thread of ${wanted.size}; send every item in metadata.<platform>.thread" }
            else {
                val got = thread.map { (it as? JsonObject)?.str("text") ?: "" }
                if (got.size != wanted.size) return "the thread has ${got.size} items, the approved thread ${wanted.size}"
                got.indices.firstOrNull { got[it] != wanted[it] }?.let { return "thread item ${it + 1} differs from the approved one" }
            }
        } else if (thread != null && thread.isNotEmpty()) return "the approved post is not a thread"
        platforms.forEach { p ->
            if (present(p["retweet"])) return "a repost or quote post was not approved"
            p.str("firstComment")?.takeIf { it.isNotEmpty() }?.let { if (it != post.str("first_comment")) return "the first comment differs from the approved first_comment" }
            p.obj("linkAttachment")?.str("url")?.let { if (it != post.str("link")) return "the link attachment is not the approved link" }
        }
        val top = input.arr("assets")
        val all = (top.orEmpty() + thread.orEmpty().flatMap { (it as? JsonObject)?.arr("assets").orEmpty() }).mapNotNull { it as? JsonObject }
        val format = post.str("format")
        if (!edit && all.isEmpty() && format in setOf("image", "document")) return "the approved post is a ${format} post; attach its approved files"
        for (asset in all) {
            val (kind, body) = asset.entries.singleOrNull()?.let { it.key to (it.value as? JsonObject) } ?: return "an asset is not one image, video or document"
            if (body == null) return "an asset is empty"
            val urls = listOfNotNull(body.str("url"), body.str("thumbnailUrl")?.takeIf { it.isNotEmpty() })
            for (url in urls) {
                if (PINNED_ASSET.none { it.matches(url) }) return "$url is not pinned to a commit (use raw.githubusercontent.com/<owner>/<repo>/<commit sha>/... or cdn.jsdelivr.net/gh/<owner>/<repo>@<commit sha>/...)"
                val bytes = runCatching { fetch(url) }.getOrElse { return "$url could not be downloaded (${it.message})" }
                if (sha256Hex(bytes) !in c.hashes) return "$url is not one of the approved files (sha256 ${sha256Hex(bytes).take(12)})"
            }
            if (asset in top.orEmpty()) {
                if (kind == "image") post.str("alt")?.let { if (body.obj("metadata")?.str("altText") != it) return "the image alt text differs from the approved alt" }
                if (kind == "document") post.str("title")?.let { if (body.str("title") != it) return "the document title differs from the approved title" }
            }
        }
        return null
    }

    private fun email(conversation: Uuid, tool: String, input: JsonObject): GateVerdict {
        if (input.arr("attachments")?.isNotEmpty() == true) return GateVerdict(false, "attachments can only go out inside an approved Gmail draft (send it by draftId)")
        val draft = input.str("draftId").takeIf { tool == GMAIL_SEND }
        var first: String? = null
        for (c in approvedHere(conversation).mapNotNull { load(it).getOrNull() }) {
            val emails = postEmails(c.post) ?: continue
            val done = doneKeys(c.approval)
            for (n in approvedItems(c.approval, emails.size)) {
                val e = emails.getOrNull(n - 1) ?: continue
                val why = emailDiff(tool, e, input, draft) ?: run {
                    if ("email:$n" in done) return GateVerdict(false, "email $n of ${gate.ref(c.approval)} was already sent")
                    return allow(conversation, tool, input, c.approval, "email:$n", "email $n")
                }
                if (first == null && why.second) first = "email $n of ${gate.ref(c.approval)}: ${why.first}"
            }
        }
        val pending = store.list(conversation).any { a -> a.status == ApprovalStatus.PENDING && draft != null && runCatching { postEmails(parsePost(File(a.dir, POST_FILE).readBytes())) }.getOrNull()?.any { it.str("draft_id") == draft } == true }
        return GateVerdict(false, when {
            pending -> "draft $draft is in an approval request that is still pending; wait for the operator"
            first != null -> "this email does not match the approved $first. Send exactly what was approved, or request_approval again"
            else -> "no approved email in this chat matches this ${tool.substringAfterLast("__")}${draft?.let { " (draft $it)" }.orEmpty()}. Put the emails in a batch folder, call request_approval and send only the numbers an operator approves; do not work around this"
        })
    }

    // null = this call sends approved email [e]; else (what differs, whether this call is about [e] at all, for the reason shown)
    private fun emailDiff(tool: String, e: JsonObject, input: JsonObject, draft: String?): Pair<String, Boolean>? {
        if (draft != null) return if (e.str("draft_id") == draft) null else "a different draft" to false
        val target = when (tool) { GMAIL_REPLY -> "reply_to"; GMAIL_FORWARD -> "forward"; else -> null }
        if (target != null && input.str("messageId") != e.str(target)) return "not the approved message to ${if (target == "forward") "forward" else "reply to"}" to false
        if (target == null && (e.str("reply_to") != null || e.str("forward") != null)) return "the approved email is a reply or forward" to false
        val about = target != null || addresses(input["to"]).intersect(addresses(e["to"])).isNotEmpty()
        fun differs(k: String) = addresses(input[k]) != addresses(e[k])
        // a reply without to/cc goes to the original sender, which is only what was approved when the email named no one
        if (differs("to")) return "the recipients differ" to about
        if (differs("cc")) return "the cc recipients differ" to about
        if (differs("bcc")) return "the bcc recipients differ" to about
        if (tool == GMAIL_REPLY && ((input["replyAll"] as? JsonPrimitive)?.contentOrNull == "true") != ((e["reply_all"] as? JsonPrimitive)?.contentOrNull == "true")) return "reply-all was not approved as such (reply_all)" to about
        if (target == null && input.str("subject") != e.str("subject")) return "the subject differs" to about
        if (input.str(if (tool == GMAIL_FORWARD) "forwardText" else "body") != e.str("body")) return "the body differs from the approved body" to about
        if (input.str("htmlBody") != e.str("html")) return "the HTML body differs from the approved html" to about
        if (target == null && present(input["replyThreadId"]) && input.str("replyThreadId") != e.str("thread_id")) return "the thread is not the approved thread_id" to about
        if (target == null && present(input["replyToMessageId"])) return "replyToMessageId was not approved (make it a reply_to email)" to about
        return null
    }

    // a draft that is waiting for or has an approval is frozen: changing it would send something nobody saw
    private fun updateDraft(conversation: Uuid, input: JsonObject): GateVerdict {
        val draft = input.str("draftId") ?: return GateVerdict(true, "no draftId")
        for (a in store.list(conversation).filter { it.status == ApprovalStatus.PENDING || it.status == ApprovalStatus.APPROVED }) {
            val emails = runCatching { postEmails(parsePost(File(a.dir, POST_FILE).readBytes())) }.getOrNull() ?: continue
            val n = emails.indexOfFirst { it.str("draft_id") == draft }.takeIf { it >= 0 }?.plus(1) ?: continue
            if ("email:$n" in doneKeys(a)) continue
            return GateVerdict(false, "draft $draft is email $n of ${gate.ref(a)}, which is ${a.status.name.lowercase()}; an approved draft cannot change. Make a new draft and request_approval again")
        }
        return GateVerdict(true, "draft $draft is in no open approval")
    }
}

// the hook's request body: {"tool_name", "tool_input", "tool_response"?}; "pre" answers "allow" or "deny <reason>"
fun publishGateAnswer(scope: ApprovalScope?, event: String?, body: String): String {
    val o = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return "deny the publish gate got no hook input"
    val tool = (o["tool_name"] as? JsonPrimitive)?.contentOrNull ?: return "deny the publish gate got no tool_name"
    if (tool !in GATED_TOOLS) return "allow"
    if (scope == null) return "deny approvals are not available in this run, so nothing can be published or sent from it"
    val input = o["tool_input"] as? JsonObject ?: JsonObject(emptyMap())
    val publishGate = scope.gate.publishGate
    return when (event) {
        "pre" -> publishGate.check(scope.conversation, tool, input).let { if (it.allow) "allow" else "deny ${it.reason}" }
        "post" -> { publishGate.record(scope.conversation, tool, input, o["tool_response"]?.toString().orEmpty()); "ok" }
        else -> "deny unknown hook event $event"
    }
}
