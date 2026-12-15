package id.homebase.agent

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.File
import java.net.InetSocketAddress
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.Executors
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

// Webhooks: a POST to /hook/<secret> wakes a scheduled-lane job in the conversation that created the hook. The secret is the only
// credential, so it is never logged.

const val MAX_WEBHOOKS_PER_CONVERSATION = 10
const val MAX_WEBHOOK_PROMPT_CODEPOINTS = 2000
const val WEBHOOK_BODY_BYTES = 64 * 1024
const val WEBHOOK_CALLS_PER_HOUR = 30
const val DEFAULT_WEBHOOK_BIND = "127.0.0.1"
private const val WEBHOOK_NAME_CODEPOINTS = 60
private const val HOOK_PATH = "/hook/"
private val WEBHOOK_ID = Regex("[0-9a-f]{6}")
private val WEBHOOK_SECRET = Regex("[0-9a-f]{32}")
private val CREATED_FORMAT = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm z")

class Webhook(val id: String, val conversation: String, val creator: String, val name: String, val prompt: String, val secret: String, val created: Long)

class WebhookStore(
    private val file: File?,
    private val zone: ZoneId,
    // webhookPublicUrl: where the server is reachable from outside (a reverse proxy); null = only the path is given out
    private val publicUrl: String?,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val items = ArrayList<Webhook>()
    private val calls = HashMap<String, ArrayDeque<Long>>()

    init {
        loadJsonRecords(file, "webhooks", now, log) { o ->
            fun s(k: String) = o.getValue(k).jsonPrimitive.content
            items += Webhook(
                s("id").also { require(WEBHOOK_ID.matches(it)) }, Uuid.parse(s("conversation")).toString(), s("creator"), s("name"), s("prompt"),
                s("secret").also { require(WEBHOOK_SECRET.matches(it)) }, o.getValue("created").jsonPrimitive.long,
            )
        }
    }

    private fun save() {
        file?.let { f -> atomicWrite(f, JsonArray(items.map { h ->
            buildJsonObject {
                put("id", h.id); put("conversation", h.conversation); put("creator", h.creator); put("name", h.name); put("prompt", h.prompt)
                put("secret", h.secret); put("created", h.created)
            }
        }).toString()) }
    }

    @Synchronized fun create(conversation: Uuid, creator: String, name: String, prompt: String): Webhook {
        val n = name.oneLine(WEBHOOK_NAME_CODEPOINTS)
        val text = prompt.trim()
        require(n.isNotEmpty()) { "name is empty" }
        require(text.isNotEmpty()) { "prompt is empty" }
        require(text.codePointCount(0, text.length) <= MAX_WEBHOOK_PROMPT_CODEPOINTS) { "prompt is longer than $MAX_WEBHOOK_PROMPT_CODEPOINTS characters" }
        require(items.count { it.conversation == conversation.toString() } < MAX_WEBHOOKS_PER_CONVERSATION) { "this conversation already has $MAX_WEBHOOKS_PER_CONVERSATION webhooks; delete one first" }
        val id = generateSequence { newToken(3) }.first { c -> items.none { it.id == c } }
        val h = Webhook(id, conversation.toString(), creator, n, text, newToken(16), now())
        items += h
        save()
        return h
    }

    @Synchronized fun list(conversation: Uuid) = items.filter { it.conversation == conversation.toString() }

    @Synchronized fun delete(conversation: Uuid, id: String): Boolean {
        val removed = items.removeAll { it.id == id.lowercase() && it.conversation == conversation.toString() }
        if (removed) save()
        return removed
    }

    @Synchronized fun count() = items.size

    @Synchronized fun bySecret(secret: String): Webhook? = items.firstOrNull { it.secret == secret }

    // at most WEBHOOK_CALLS_PER_HOUR accepted calls per hook in any hour (in memory)
    @Synchronized fun take(id: String): Boolean {
        val q = calls.getOrPut(id) { ArrayDeque() }
        val at = now()
        while (q.isNotEmpty() && at - q.first() >= 3_600_000L) q.removeFirst()
        if (q.size >= WEBHOOK_CALLS_PER_HOUR) return false
        q.addLast(at)
        return true
    }

    fun path(h: Webhook) = "$HOOK_PATH${h.secret}"

    fun url(h: Webhook): String? = publicUrl?.trimEnd('/')?.plus(path(h))

    fun describe(h: Webhook) =
        "${h.id} \"${h.name}\": POST ${url(h) ?: path(h)}, created ${Instant.ofEpochMilli(h.created).atZone(zone).format(CREATED_FORMAT)}, by ${h.creator}:${h.prompt.oneLine(60)}"
}

fun webhookWakeText(h: Webhook, contentType: String, body: String, truncated: Boolean): String =
    "Webhook ${h.id} \"${h.name}\" created by ${h.creator} was called: ${h.prompt}\n" +
        outsideFrame("webhook request", "Content-Type: ${contentType.oneLine(200).ifEmpty { "(none)" }}\n\n${body.ifEmpty { "(empty body)" }}${if (truncated) "\n…[body cut at ${WEBHOOK_BODY_BYTES / 1024} KB]" else ""}")

// POST /hook/<secret> -> the hook's job (202 queued, 503 not now); unknown path 404, other methods 405, over the hourly limit 429
class WebhookServer(
    private val store: WebhookStore,
    private val bind: String,
    private val port: Int,
    private val fire: suspend (Webhook, String) -> Fired,
    private val log: (String) -> Unit,
) : AutoCloseable {
    private var server: HttpServer? = null
    private val pool = Executors.newFixedThreadPool(4) { r -> Thread(r, "webhook").apply { isDaemon = true } }

    val boundPort get() = server?.address?.port ?: 0

    fun start(): WebhookServer {
        val s = HttpServer.create(InetSocketAddress(bind, port), 0)
        s.executor = pool
        s.createContext("/") { ex -> ex.use { handle(it) } }
        s.start()
        server = s
        return this
    }

    private fun handle(ex: HttpExchange) {
        fun respond(code: Int, text: String) {
            val bytes = "$text\n".toByteArray()
            ex.responseHeaders.add("Content-Type", "text/plain; charset=utf-8")
            ex.sendResponseHeaders(code, bytes.size.toLong())
            ex.responseBody.write(bytes)
        }
        try {
            val hook = ex.requestURI.rawPath.takeIf { it.startsWith(HOOK_PATH) }?.removePrefix(HOOK_PATH)?.takeIf { WEBHOOK_SECRET.matches(it) }?.let(store::bySecret)
            when {
                hook == null -> respond(404, "not found")
                ex.requestMethod != "POST" -> {
                    ex.responseHeaders.add("Allow", "POST")
                    respond(405, "use POST")
                }
                !store.take(hook.id) -> {
                    log("webhook ${hook.id} rate limited ($WEBHOOK_CALLS_PER_HOUR calls per hour)")
                    respond(429, "too many calls, try again later")
                }
                else -> {
                    val bytes = readCapped(ex.requestBody, WEBHOOK_BODY_BYTES + 1, drain = false)
                    val truncated = bytes.size > WEBHOOK_BODY_BYTES
                    val body = bytes.copyOf(minOf(bytes.size, WEBHOOK_BODY_BYTES)).decodeToString()
                    val type = ex.requestHeaders.getFirst("Content-Type").orEmpty()
                    log("webhook ${hook.id} called (${bytes.size}${if (truncated) "+" else ""} bytes)")
                    when (runBlocking { fire(hook, webhookWakeText(hook, type, body, truncated)) }) {
                        Fired.QUEUED -> respond(202, "queued")
                        Fired.NOT_OPERATOR -> {
                            log("webhook ${hook.id} refused: ${hook.creator} is no longer an operator")
                            respond(503, "not available")
                        }
                        Fired.SKIPPED -> respond(503, "busy, try again later")
                    }
                }
            }
        } catch (e: Exception) {
            log("webhook error: ${e.message}")
            runCatching { respond(500, "error") }
        }
    }

    override fun close() {
        server?.stop(0)
        pool.shutdownNow()
    }
}

class WebhookScope(val store: WebhookStore, val conversation: Uuid, val creator: String)

private suspend fun withWebhooks(b: AgentBackend, block: suspend (WebhookScope) -> ToolReply): ToolReply = guarded {
    block(b.webhooks ?: return@guarded ToolReply("webhooks are not available", true))
}

fun webhookTools(): List<ToolDef> = listOf(
    ToolDef(
        "create_webhook",
        "Create a webhook for this conversation: a POST to its secret path wakes you with the prompt and the request body " +
            "(up to ${WEBHOOK_BODY_BYTES / 1024} KB, untrusted data). Returns the path (and the full URL when a public URL is configured); " +
            "anyone with it can call it, so share it only with the service that needs it. Max $MAX_WEBHOOKS_PER_CONVERSATION per conversation, $WEBHOOK_CALLS_PER_HOUR calls per hour each.",
        buildJsonObject {
            put("name", prop("string", "Short name, e.g. 'GitHub deploys'"))
            put("prompt", prop("string", "What to do with each call (max $MAX_WEBHOOK_PROMPT_CODEPOINTS characters)"))
        },
        listOf("name", "prompt"), stdio = false, write = true,
    ) { b, a -> withWebhooks(b) { scope ->
        val h = scope.store.create(scope.conversation, scope.creator, stringArg(a, "name") ?: "", stringArg(a, "prompt") ?: "")
        ToolReply("created webhook ${scope.store.describe(h)}")
    } },
    ToolDef("list_webhooks", "List this conversation's webhooks.", buildJsonObject {}, stdio = false) { b, _ -> withWebhooks(b) { scope ->
        ToolReply(scope.store.list(scope.conversation).joinToString("\n") { scope.store.describe(it) }.ifEmpty { "(no webhooks)" })
    } },
    ToolDef(
        "delete_webhook", "Delete one of this conversation's webhooks by id; its path stops working at once.",
        buildJsonObject { put("id", prop("string", "Webhook id")) },
        listOf("id"), stdio = false, write = true,
    ) { b, a -> withWebhooks(b) { scope ->
        val id = stringArg(a, "id") ?: return@withWebhooks ToolReply("id is empty", true)
        if (scope.store.delete(scope.conversation, id)) ToolReply("deleted $id") else ToolReply("no webhook $id in this conversation", true)
    } },
)

val WEBHOOK_TOOL_NAMES = setOf("create_webhook", "list_webhooks", "delete_webhook")
