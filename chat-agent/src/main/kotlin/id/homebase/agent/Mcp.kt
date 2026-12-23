package id.homebase.agent

import id.homebase.api.client.KeyHeader
import id.homebase.api.common.OdinId
import id.homebase.chat.agentui.AgentUiDescriptor
import id.homebase.chat.groodle.GroodleDescriptor
import id.homebase.chat.groodle.GroodleVote
import id.homebase.api.file.JvmFileOperationsProvider
import id.homebase.chat.viewonce.ViewOnceDescriptor
import id.homebase.api.util.truncateToCodePoints
import id.homebase.chat.poll.PollDescriptor
import id.homebase.chat.services.ChatProtocol
import id.homebase.chat.services.content.MessageContent
import id.homebase.chat.services.ReplyPreview
import id.homebase.chat.widget.mediaPayloads
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.StdioServerTransport
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.io.asSink
import kotlinx.io.asSource
import kotlinx.io.buffered
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

const val MCP_MAX_READ = 50
const val MCP_DEFAULT_READ = 20
const val MCP_DEFAULT_SEARCH = 10
const val MCP_MAX_SEARCH = 20
private const val MCP_TEXT_CODEPOINTS = 1000
private const val ALLOWLIST_TTL_NANOS = 60_000_000_000L

interface AgentBackend {
    val allowlist: Allowlist
    suspend fun messages(conversationId: Uuid, limit: Int, beforeMs: Long? = null): List<ChatMsg>
    suspend fun messageById(conversationId: Uuid, id: Uuid): ChatMsg? = messages(conversationId, LOOKUP_WINDOW).firstOrNull { it.id == id }
    // downloads land in a per-run dir the brain can read; deleted when the run's tool lease closes
    suspend fun downloadFiles(message: ChatMsg): List<Pair<Attachment, File?>> = error("downloading files is not supported")
    fun close() {}
    suspend fun send(conversationId: Uuid, text: String, replyTo: ReplyPreview? = null): Uuid
    val filesDir: File? get() = null
    val schedules: ScheduleScope? get() = null
    val watches: WatchScope? get() = null
    val webhooks: WebhookScope? get() = null
    val goals: GoalScope? get() = null
    val approvals: ApprovalScope? get() = null
    val notifier: OwnerNotifier? get() = null
    val peers: PeerLink? get() = null
    val conversation: Uuid? get() = null
    fun toOwner(): AgentBackend = this
    val sendPrefix: String get() = if (allowlist.delegate) BOT_PREFIX else ""
    suspend fun sendFile(conversationId: Uuid, file: OutFile, caption: String, replyTo: ReplyPreview? = null): Uuid = sendFiles(conversationId, listOf(file), caption, replyTo)
    suspend fun sendFiles(conversationId: Uuid, files: List<OutFile>, caption: String, replyTo: ReplyPreview? = null): Uuid = error("sending files is not supported")
    fun visible(messages: List<ChatMsg>, conversationId: Uuid): List<ChatMsg> =
        messages.filter { allowlist.allowsAuthor(it.author, conversationId) }
    fun frame(lines: String): String = lines
    fun isOwn(message: ChatMsg): Boolean = false
    suspend fun fullText(message: ChatMsg): ChatMsg = message
    suspend fun react(conversationId: Uuid, message: ChatMsg, emoji: String, add: Boolean): Unit = error("reactions are not supported")
    suspend fun edit(conversationId: Uuid, message: ChatMsg, text: String): Unit = error("editing is not supported")
    suspend fun delete(conversationId: Uuid, message: ChatMsg): Unit = error("deleting is not supported")
    fun disclose(conversationId: Uuid, text: String): String = text
    val ffmpeg: Ffmpeg get() = DEFAULT_FFMPEG
    val self: OdinId? get() = null
    suspend fun sendTyped(conversationId: Uuid, content: MessageContent, messageId: Uuid = Uuid.random()): Uuid = error("typed messages are not supported")
    suspend fun voteGroodle(conversationId: Uuid, message: ChatMsg, slot: Int, choice: GroodleVote.Choice, groodle: GroodleDescriptor): Boolean = error("voting is not supported")
    suspend fun vote(conversationId: Uuid, message: ChatMsg, option: Int, poll: PollDescriptor): Boolean = error("voting is not supported")
    suspend fun sendVideo(conversationId: Uuid, video: OutVideo, caption: String, replyTo: ReplyPreview? = null): Uuid = error("sending video is not supported")
    suspend fun sendVoice(conversationId: Uuid, voice: OutVoice, caption: String, replyTo: ReplyPreview? = null): Uuid = error("sending voice notes is not supported")
    suspend fun speak(text: String): OutVoice = error("voice is not configured")
    suspend fun sendViewOnce(conversationId: Uuid, staged: suspend (KeyHeader, JvmFileOperationsProvider) -> StagedBundle, descriptor: ViewOnceDescriptor): Uuid = error("sending view-once media is not supported")
    suspend fun sendAgentUi(conversationId: Uuid, descriptor: AgentUiDescriptor, tree: ByteArray, images: List<OutFile>): Uuid = error("agent cards are not supported")
    suspend fun editAgentUi(conversationId: Uuid, message: ChatMsg, descriptor: AgentUiDescriptor, tree: ByteArray): Unit = error("agent cards are not supported")
}

val DEFAULT_FFMPEG by lazy { Ffmpeg() }

class ToolReply(val text: String, val isError: Boolean = false)

internal const val LOOKUP_WINDOW = 200
internal const val ID_PREFIX = 8
private val LINE_BREAK = Regex("\\R")

fun formatMessageLine(msg: ChatMsg): String {
    val date = Instant.ofEpochMilli(msg.userDate).truncatedTo(ChronoUnit.MINUTES).toString().take(16)
    val shown = msg.display.removeSuffix(" $LONG_MARKER").replace(LINE_BREAK) { "\\n" }
    val text = shown.truncateToCodePoints(MCP_TEXT_CODEPOINTS)
    val id = msg.id.toString().take(ID_PREFIX)
    val hint = if ((msg.isLong && !msg.expanded) || text.length < shown.length) " …[truncated: get_message $id for full text]" else ""
    return "$id $date ${msg.author}: ${replyNote(msg.rawContent)?.let { "$it " }.orEmpty()}$text$hint"
}

internal fun stringArg(args: JsonObject?, name: String): String? =
    args?.get(name)?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }

internal fun intArg(args: JsonObject?, name: String): Int? = args?.get(name)?.jsonPrimitive?.intOrNull

internal fun boolArg(args: JsonObject?, name: String): Boolean? = args?.get(name)?.jsonPrimitive?.booleanOrNull

internal fun doubleArg(args: JsonObject?, name: String): Double? = args?.get(name)?.jsonPrimitive?.doubleOrNull

internal class ToolRefusal(val reply: ToolReply) : RuntimeException(reply.text)

internal fun sendTarget(backend: AgentBackend, args: JsonObject?): Uuid {
    val id = conversationArg(args, backend.allowlist) ?: throw ToolRefusal(BAD_CONVERSATION)
    backend.allowlist.requireSend(id)
    return id
}

private fun filesRoot(backend: AgentBackend): File =
    backend.filesDir ?: throw ToolRefusal(ToolReply("refused: no mcpFilesDir is configured, file sending is disabled", true))

internal fun fileArg(backend: AgentBackend, args: JsonObject?): OutFile {
    val root = filesRoot(backend)
    return loadInside(root, stringArg(args, "path") ?: throw ToolRefusal(ToolReply("path is empty", true)))
}

internal fun conversationArg(args: JsonObject?, allowlist: Allowlist): Uuid? {
    val raw = stringArg(args, "conversationId")?.lowercase() ?: return null
    runCatching { Uuid.parse(raw) }.getOrNull()?.let { return it }
    return allowlist.allowedConversationIds().singleOrNull { it.toString().startsWith(raw) }
}

fun findMessage(messages: List<ChatMsg>, ref: String): ChatMsg {
    val key = ref.trim().lowercase()
    require(key.length >= ID_PREFIX) { "message id needs at least $ID_PREFIX characters" }
    val hits = messages.filter { it.id.toString().startsWith(key) }
    require(hits.isNotEmpty()) { "message $ref not found in the last $LOOKUP_WINDOW messages" }
    require(hits.size == 1) { "message id $ref is ambiguous" }
    return hits.single()
}

private fun parseInstant(raw: String): Long? =
    runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDateTime.parse(raw).toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()
        ?: runCatching { LocalDate.parse(raw).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli() }.getOrNull()

suspend fun guarded(block: suspend () -> ToolReply): ToolReply =
    try {
        block()
    } catch (e: ToolRefusal) {
        e.reply
    } catch (e: IllegalArgumentException) {
        ToolReply("refused: ${e.message}", isError = true)
    } catch (e: NotLoggedInException) {
        ToolReply("not logged in: ${e.message}", isError = true)
    } catch (e: Exception) {
        ToolReply("error: ${e.message}", isError = true)
    }

internal val BAD_CONVERSATION = ToolReply("conversationId must be an allowed conversation id (uuid or prefix)", true)

private fun Allowlist.line(id: Uuid): String =
    "$id ${title(id) ?: "conversation"}" + (memberCount(id)?.let { " ($it members)" } ?: "")

suspend fun toolListConversations(backend: AgentBackend): ToolReply = guarded {
    ToolReply(backend.allowlist.allowedConversationIds().joinToString("\n") { backend.allowlist.line(it) })
}

suspend fun toolGetConversation(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = conversationArg(args, backend.allowlist) ?: return@guarded BAD_CONVERSATION
    val allowlist = backend.allowlist
    allowlist.requireConversation(conversationId)
    val members = if (conversationId == ChatProtocol.ConversationWithYourselfId) "you"
    else allowlist.info(conversationId)?.members?.joinToString(", ") ?: "unknown"
    ToolReply("${allowlist.line(conversationId)}\nmembers: $members\ncan send: ${if (allowlist.allowsSend(conversationId)) "yes" else "no"}")
}

suspend fun toolReadMessages(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = conversationArg(args, backend.allowlist) ?: return@guarded BAD_CONVERSATION
    backend.allowlist.requireConversation(conversationId)
    val limit = (intArg(args, "limit") ?: MCP_DEFAULT_READ).coerceIn(1, MCP_MAX_READ)
    val before = stringArg(args, "before")?.let { ref ->
        parseInstant(ref)
            ?: findMessage(backend.messages(conversationId, LOOKUP_WINDOW), ref).userDate
    }
    val lines = backend.visible(backend.messages(conversationId, limit, before), conversationId).map(::formatMessageLine)
    ToolReply(backend.frame(lines.joinToString("\n").ifEmpty { "(no messages)" }))
}

suspend fun toolGetMessage(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = conversationArg(args, backend.allowlist) ?: return@guarded BAD_CONVERSATION
    backend.allowlist.requireConversation(conversationId)
    val ref = stringArg(args, "messageId") ?: return@guarded ToolReply("messageId is empty", true)
    val found = findMessage(backend.visible(backend.messages(conversationId, LOOKUP_WINDOW), conversationId), ref)
    val msg = backend.fullText(found)
    val date = Instant.ofEpochMilli(msg.userDate).truncatedTo(ChronoUnit.MINUTES).toString().take(16)
    val body = if (msg.expanded) msg.text else msg.display.removeSuffix(" $LONG_MARKER")
    ToolReply(backend.frame("${msg.id.toString().take(ID_PREFIX)} $date ${msg.author}:${replyNote(msg.rawContent)?.let { " $it" }.orEmpty()}\n$body"))
}

const val THREAD_MAX = 50

// a full id reaches any message (old ones too); an 8-char prefix only the last LOOKUP_WINDOW
private suspend fun resolveMessage(backend: AgentBackend, conversationId: Uuid, ref: String): ChatMsg {
    val full = runCatching { Uuid.parse(ref.trim().lowercase()) }.getOrNull()
    val msg = if (full != null) backend.messageById(conversationId, full) ?: error("message $ref not found") else findMessage(backend.messages(conversationId, LOOKUP_WINDOW), ref)
    require(backend.visible(listOf(msg), conversationId).isNotEmpty()) { "message $ref not found" }
    return msg
}

suspend fun toolGetThread(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = conversationArg(args, backend.allowlist) ?: return@guarded BAD_CONVERSATION
    backend.allowlist.requireConversation(conversationId)
    var msg = resolveMessage(backend, conversationId, stringArg(args, "messageId") ?: return@guarded ToolReply("messageId is empty", true))
    val chain = mutableListOf(msg)
    var end: String? = null
    while (true) {
        val parent = replyParentId(msg.rawContent) ?: break
        if (chain.size >= THREAD_MAX) { end = "(chain continues: get_thread $parent)"; break }
        val next = runCatching { resolveMessage(backend, conversationId, parent.toString()) }.getOrNull()
        if (next == null) { end = "(replies to $parent, which is deleted or not visible)"; break }
        msg = next
        chain += msg
    }
    // ponytail: replies are found by scanning the last LOOKUP_WINDOW messages; older replies need a server-side reply index
    val byParent = backend.visible(backend.messages(conversationId, LOOKUP_WINDOW), conversationId).groupBy { replyParentId(it.rawContent) }
    val seen = chain.map { it.id }.toMutableSet()
    val replies = mutableListOf<ChatMsg>()
    val queue = ArrayDeque(listOf(chain.first().id))
    while (queue.isNotEmpty() && replies.size < THREAD_MAX) {
        for (r in byParent[queue.removeFirst()].orEmpty()) if (seen.add(r.id) && replies.size < THREAD_MAX) { replies += r; queue += r.id }
    }
    val lines = (chain.reversed() + replies.sortedBy { it.userDate }).map { m ->
        val full = backend.fullText(m)
        val date = Instant.ofEpochMilli(full.userDate).truncatedTo(ChronoUnit.MINUTES).toString().take(16)
        val body = if (full.expanded) full.text else full.display.removeSuffix(" $LONG_MARKER")
        val files = if (m.payloads.mediaPayloads().isNotEmpty()) "\n(has files: get_attachments ${m.id})" else ""
        val to = replyParentId(m.rawContent)?.let { " (reply to ${it.toString().take(ID_PREFIX)})" }.orEmpty()
        "${m.id} $date ${m.author}$to:\n$body$files"
    }
    ToolReply(backend.frame((listOfNotNull(end) + lines).joinToString("\n\n")))
}

suspend fun toolGetAttachments(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = conversationArg(args, backend.allowlist) ?: return@guarded BAD_CONVERSATION
    backend.allowlist.requireConversation(conversationId)
    val msg = resolveMessage(backend, conversationId, stringArg(args, "messageId") ?: return@guarded ToolReply("messageId is empty", true))
    val got = backend.downloadFiles(msg)
    if (got.isEmpty()) return@guarded ToolReply("message ${msg.id.toString().take(ID_PREFIX)} has no downloadable files")
    ToolReply(got.joinToString("\n") { (a, f) -> "${f?.absolutePath ?: a.fileName} (${a.contentType}, ${formatSize(a.size)})${a.note?.let { " [$it]" }.orEmpty()}" })
}

suspend fun toolSearchMessages(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val query = stringArg(args, "query") ?: return@guarded ToolReply("query is empty", true)
    val limit = (intArg(args, "limit") ?: MCP_DEFAULT_SEARCH).coerceIn(1, MCP_MAX_SEARCH)
    val scoped = stringArg(args, "conversationId")?.let {
        conversationArg(args, backend.allowlist) ?: return@guarded BAD_CONVERSATION
    }
    scoped?.let(backend.allowlist::requireConversation)
    val ids = scoped?.let(::listOf) ?: backend.allowlist.allowedConversationIds().toList()
    // ponytail: client-side scan of the newest 200 per conversation, header text only (long bodies past the preview are not searched); upgrade = server-side search
    val hits = ids.flatMap { id ->
        backend.visible(backend.messages(id, LOOKUP_WINDOW), id).filter { it.display.contains(query, ignoreCase = true) }
    }.sortedBy { it.userDate }.takeLast(limit)
    val lines = hits.map { if (scoped == null) "${it.conversationId.toString().take(ID_PREFIX)} ${formatMessageLine(it)}" else formatMessageLine(it) }
    ToolReply(backend.frame(lines.joinToString("\n").ifEmpty { "(no matches)" }))
}

internal suspend fun replyArg(backend: AgentBackend, conversationId: Uuid, args: JsonObject?): ReplyPreview? =
    stringArg(args, "replyToId")?.let { ref -> findMessage(backend.messages(conversationId, LOOKUP_WINDOW), ref).toReplyPreview() }

suspend fun toolSendMessage(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = sendTarget(backend, args)
    val text = stringArg(args, "text") ?: return@guarded ToolReply("text is empty", true)
    val reply = replyArg(backend, conversationId, args)
    ToolReply("sent ${backend.send(conversationId, tagged(backend.sendPrefix, text), reply)}")
}

suspend fun toolSendFile(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = sendTarget(backend, args)
    val paths = listArg(args, "paths")
    require(paths.size <= MAX_OUT_FILES) { "at most $MAX_OUT_FILES files per message" }
    val files = if (paths.isEmpty()) listOf(fileArg(backend, args)) else paths.map { loadInside(filesRoot(backend), it) }
    val caption = stringArg(args, "caption").orEmpty()
    ToolReply("sent ${backend.sendFiles(conversationId, files, tagged(backend.sendPrefix, caption).trim(), replyArg(backend, conversationId, args))}")
}

class SessionBackend(private val profile: String, private val scope: Uuid? = null, private val readOnly: Boolean = false) : AgentBackend {
    private var session: Session? = null
    private var cachedAllowlist: Allowlist? = null
    private var loadedAt = 0L

    private suspend fun open(): Session = session ?: openSession(profile).also { session = it }

    override val self: OdinId? get() = session?.identity

    override val allowlist: Allowlist
        get() = cachedAllowlist ?: error("allowlist not loaded")

    suspend fun load() {
        if (cachedAllowlist != null && System.nanoTime() - loadedAt < ALLOWLIST_TTL_NANOS) return
        val session = open()
        val config = loadConfig(profile, session.identity)
        filesDir = config.mcpFilesDir
        val allowlist = config.allowlist
        refreshAllowlist(session, allowlist)
        if (!allowlist.memberMode) allowlist.learn(discoverConversations(session))
        cachedAllowlist = allowlist.copy(scope, readOnly)
        loadedAt = System.nanoTime()
    }

    override suspend fun messages(conversationId: Uuid, limit: Int, beforeMs: Long?) =
        fetchMessages(open(), conversationId, limit, beforeMs)

    private var fetcher: PayloadFetcher? = null

    override suspend fun fullText(message: ChatMsg): ChatMsg = expandLongText(message, fetcher ?: sessionFetcher(open()).also { fetcher = it })

    override suspend fun send(conversationId: Uuid, text: String, replyTo: ReplyPreview?) =
        sendToConversation(open(), allowlist, conversationId, text, replyTo)

    override var filesDir: File? = null
        private set

    override suspend fun sendFiles(conversationId: Uuid, files: List<OutFile>, caption: String, replyTo: ReplyPreview?) =
        sendToConversation(open(), allowlist, conversationId, caption, replyTo, files = files)

    override suspend fun sendAgentUi(conversationId: Uuid, descriptor: AgentUiDescriptor, tree: ByteArray, images: List<OutFile>) =
        sendAgentUiCard(open(), allowlist, conversationId, descriptor, tree, images)

    override suspend fun editAgentUi(conversationId: Uuid, message: ChatMsg, descriptor: AgentUiDescriptor, tree: ByteArray) =
        editAgentUiCard(open(), allowlist, conversationId, message, descriptor, tree)
}

class ToolDef(
    val name: String,
    val description: String,
    val properties: JsonObject,
    val required: List<String> = emptyList(),
    val stdio: Boolean = true,
    val scoped: Boolean = true,
    val write: Boolean = false,
    val run: suspend (AgentBackend, JsonObject?) -> ToolReply,
)

internal fun prop(type: String, description: String) = buildJsonObject {
    put("type", type)
    put("description", description)
}

internal val CONVERSATION_PROP = prop("string", "Conversation id or 8-char prefix")
internal val MESSAGE_PROP = prop("string", "Message id (at least 8 characters)")
private val EMOJI_PROP = prop("string", "One emoji")

private val BASE_TOOLS: List<ToolDef> = listOf(
    ToolDef("list_conversations", "List readable conversations: id, title, member count.", buildJsonObject {}, scoped = false) { b, _ -> toolListConversations(b) },
    ToolDef("get_conversation", "Show a conversation's title, members and whether sending is allowed.", buildJsonObject { put("conversationId", CONVERSATION_PROP) }, listOf("conversationId")) { b, a -> toolGetConversation(b, a) },
    ToolDef(
        "read_messages", "Read recent messages, oldest first: '<id8> <minute> <author>: [(replying to <id8> [author]: \"quote\")] <text>'; get_message <id8> shows a replied-to message in full. A line ending '…[truncated: get_message <id8> …]' is cut; call get_message for the full text.",
        buildJsonObject {
            put("conversationId", CONVERSATION_PROP)
            put("limit", prop("integer", "Max 50, default 20"))
            put("before", prop("string", "ISO date or message id; older only"))
        },
        listOf("conversationId"),
    ) { b, a -> toolReadMessages(b, a) },
    ToolDef(
        "get_message", "Read one message in full. Use when a read_messages/search_messages line ends with the truncation hint, or whenever the exact wording matters (briefs, specs, long drafts). Not needed for short messages.",
        buildJsonObject { put("conversationId", CONVERSATION_PROP); put("messageId", MESSAGE_PROP) },
        listOf("conversationId", "messageId"),
    ) { b, a -> toolGetMessage(b, a) },
    ToolDef(
        "get_thread", "The whole reply thread around a message, in full with full ids: the chain it replies to back to the start (up to $THREAD_MAX), then the message, then every reply to it and replies to those (from the last $LOOKUP_WINDOW messages, up to $THREAD_MAX), oldest first, each marked with what it replies to. Use whenever a message replies to something, or to see how a discussion branched.",
        buildJsonObject { put("conversationId", CONVERSATION_PROP); put("messageId", prop("string", "Message id: full id reaches any message, an 8-char prefix only the last $LOOKUP_WINDOW")) },
        listOf("conversationId", "messageId"),
    ) { b, a -> toolGetThread(b, a) },
    ToolDef(
        "get_attachments", "Download a message's files (PDFs, images, documents) to local disk and get their paths, then read them with your own tools however suits (e.g. a PDF in page ranges). Any file type up to 500 MB, so also a zip or other file this job marks as not downloaded for being over a cap. The files are deleted when this job ends: copy what you want to keep. Works on any message, old or replied-to; use when a file you need was not attached to this job.",
        buildJsonObject { put("conversationId", CONVERSATION_PROP); put("messageId", prop("string", "Message id: full id reaches any message, an 8-char prefix only the last $LOOKUP_WINDOW")) },
        listOf("conversationId", "messageId"), stdio = false,
    ) { b, a -> toolGetAttachments(b, a) },
    ToolDef(
        "search_messages", "Case-insensitive text search over each conversation's last 200 messages.",
        buildJsonObject {
            put("query", prop("string", "Text to find"))
            put("conversationId", prop("string", "Limit to one conversation"))
            put("limit", prop("integer", "Max 20, default 10"))
        },
        listOf("query"),
    ) { b, a -> toolSearchMessages(b, a) },
    ToolDef(
        "send_message", "Send a text message, prefixed with the robot emoji, to an allowed conversation.",
        buildJsonObject {
            put("conversationId", CONVERSATION_PROP)
            put("text", prop("string", "Message text"))
            put("replyToId", prop("string", "Message id to quote"))
        },
        listOf("conversationId", "text"), write = true,
    ) { b, a -> toolSendMessage(b, a) },
    ToolDef(
        "send_file", "Send one or more files from the configured files directory to an allowed conversation, as one message. Send files that belong together (a carousel, a set of images) in one call with `paths`, never one call per file.",
        buildJsonObject {
            put("conversationId", CONVERSATION_PROP)
            put("path", prop("string", "One file inside the files directory (max 10 MB); for several use paths"))
            put("paths", listProp("Up to $MAX_OUT_FILES files inside the files directory (max 10 MB each), shown in this order"))
            put("caption", prop("string", "Optional text"))
            put("replyToId", prop("string", "Message id to quote"))
        },
        listOf("conversationId"), write = true,
    ) { b, a -> toolSendFile(b, a) },
    ToolDef("react", "Add an emoji reaction to a message.", buildJsonObject { put("messageId", MESSAGE_PROP); put("emoji", EMOJI_PROP) }, listOf("messageId", "emoji"), stdio = false, write = true) { b, a -> toolReact(b, a, add = true) },
    ToolDef("unreact", "Remove your emoji reaction from a message.", buildJsonObject { put("messageId", MESSAGE_PROP); put("emoji", EMOJI_PROP) }, listOf("messageId", "emoji"), stdio = false, write = true) { b, a -> toolReact(b, a, add = false) },
    ToolDef(
        "edit_message", "Replace the text of one of your own short text messages.",
        buildJsonObject { put("messageId", MESSAGE_PROP); put("text", prop("string", "New text")) },
        listOf("messageId", "text"), stdio = false, write = true,
    ) { b, a -> toolEditMessage(b, a) },
    ToolDef("delete_message", "Delete one of your own messages for everyone.", buildJsonObject { put("messageId", MESSAGE_PROP) }, listOf("messageId"), stdio = false, write = true) { b, a -> toolDeleteMessage(b, a) },
)

val CHAT_TOOLS: List<ToolDef> = BASE_TOOLS + typedTools() + agentUiTools() + scheduleTools() + goalTools() + watchTools() + webhookTools() + approvalTools() + notifyTools() + peerTools()

fun isValidReaction(emoji: String) = emoji.isNotBlank() && emoji.length <= 8 && !emoji.startsWith("_")

private suspend fun ownMessage(backend: AgentBackend, args: JsonObject?, verb: String): Pair<Uuid, ChatMsg>? {
    val conversationId = conversationArg(args, backend.allowlist) ?: return null
    backend.allowlist.requireSend(conversationId)
    val message = findMessage(backend.messages(conversationId, LOOKUP_WINDOW), stringArg(args, "messageId") ?: "")
    require(backend.isOwn(message)) { "you can only $verb your own messages" }
    return conversationId to message
}

suspend fun toolReact(backend: AgentBackend, args: JsonObject?, add: Boolean): ToolReply = guarded {
    val conversationId = sendTarget(backend, args)
    val emoji = stringArg(args, "emoji") ?: return@guarded ToolReply("emoji is empty", true)
    require(isValidReaction(emoji)) { "emoji must be a single emoji" }
    val message = findMessage(backend.messages(conversationId, LOOKUP_WINDOW), stringArg(args, "messageId") ?: "")
    backend.react(conversationId, message, emoji, add)
    ToolReply("${if (add) "reacted" else "removed reaction"} ${message.id.toString().take(ID_PREFIX)}")
}

suspend fun toolEditMessage(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val text = stringArg(args, "text") ?: return@guarded ToolReply("text is empty", true)
    val (conversationId, message) = ownMessage(backend, args, "edit") ?: return@guarded BAD_CONVERSATION
    backend.edit(conversationId, message, tagged(backend.sendPrefix, if (backend.sendPrefix.isEmpty()) text else text.removePrefix(backend.sendPrefix).trimStart()))
    ToolReply("edited ${message.id.toString().take(ID_PREFIX)}")
}

suspend fun toolDeleteMessage(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val (conversationId, message) = ownMessage(backend, args, "delete") ?: return@guarded BAD_CONVERSATION
    backend.delete(conversationId, message)
    ToolReply("deleted ${message.id.toString().take(ID_PREFIX)}")
}

private fun callResult(reply: ToolReply) = CallToolResult(content = listOf(TextContent(reply.text)), isError = reply.isError)

private suspend fun ready(backend: SessionBackend, block: suspend () -> ToolReply): ToolReply =
    guarded {
        backend.load()
        block()
    }

private val FILE_TOOLS = MEDIA_SEND_TOOLS + "send_file"

fun scopedTools(names: Set<String>, filesDir: File?): List<ToolDef> =
    CHAT_TOOLS.filter { it.scoped && it.name in names && (it.name !in FILE_TOOLS || filesDir != null) }.map {
        ToolDef(it.name, it.description, JsonObject(it.properties - "conversationId"), it.required - "conversationId", run = it.run)
    }

fun scopedArguments(args: JsonObject?, conversation: Uuid) =
    JsonObject((args?.toMap().orEmpty() - "conversationId") + ("conversationId" to JsonPrimitive(conversation.toString())))

fun Server.addChatTool(def: ToolDef, handler: suspend (JsonObject?) -> ToolReply) = addTool(
    name = def.name,
    description = def.description,
    inputSchema = ToolSchema(properties = def.properties, required = def.required),
) { request -> callResult(handler(request.arguments)) }

suspend fun mcp(profile: String, scope: Uuid? = null, readOnly: Boolean = false) {
    val protocolOut = System.out
    System.setOut(System.err)

    val backend = SessionBackend(profile, scope, readOnly)
    val server = Server(
        Implementation(name = "chat-agent", version = agentVersion()),
        ServerOptions(capabilities = ServerCapabilities(tools = ServerCapabilities.Tools(listChanged = false))),
    )
    CHAT_TOOLS.filter { it.stdio && !(readOnly && it.write) }.forEach { def ->
        server.addChatTool(def) { args -> ready(backend) { def.run(backend, args) } }
    }

    val transport = StdioServerTransport(exitOnEof(System.`in`).asSource().buffered(), protocolOut.asSink().buffered())
    val closed = CompletableDeferred<Unit>()
    server.onClose { closed.complete(Unit) }
    server.createSession(transport)
    closed.await()
}

private fun exitOnEof(input: java.io.InputStream): java.io.InputStream {
    fun eof() = Thread { Thread.sleep(2000); kotlin.system.exitProcess(0) }.apply { isDaemon = true }.start()
    return object : java.io.InputStream() {
        override fun read(): Int = input.read().also { if (it < 0) eof() }
        override fun read(b: ByteArray, off: Int, len: Int): Int = input.read(b, off, len).also { if (it < 0) eof() }
    }
}
