package id.homebase.agent

import id.homebase.api.file.FileOperationsProvider
import id.homebase.api.file.JvmFileOperationsProvider
import id.homebase.api.client.drives.files.PayloadFile
import id.homebase.api.util.truncateToCodePoints
import id.homebase.chat.agentui.AgentUiActionDescriptor
import id.homebase.chat.agentui.AgentUiDescriptor
import id.homebase.chat.agentui.AgentUiLimits
import id.homebase.chat.agentui.AgentUiTree
import id.homebase.chat.agentui.AgentUiTreeResult
import id.homebase.chat.services.ChatProtocol
import id.homebase.chat.services.content.MessageContent
import id.homebase.chat.services.content.MessageContentParser
import id.homebase.upload.PayloadBundle
import java.io.File
import kotlin.uuid.Uuid
import id.homebase.api.client.KeyHeader
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

const val SEND_UI_TOOL = "send_ui"
const val EDIT_UI_TOOL = "edit_ui"
val AGENT_UI_TOOLS = setOf(SEND_UI_TOOL, EDIT_UI_TOOL)

fun ChatMsg.agentUiCard(): AgentUiDescriptor? =
    (MessageContentParser.parse(dataType, rawContent) as? MessageContent.AgentUi)?.descriptor

fun ChatMsg.agentUiAction(): AgentUiActionDescriptor? =
    (MessageContentParser.parse(dataType, rawContent) as? MessageContent.AgentUiAction)?.descriptor

private val NODE_TYPES = listOf(
    "card", "row", "column", "list", "text", "image", "chip", "divider", "table", "progress",
    "button", "toggle", "textInput", "select", "multiSelect", "listItem", "facts", "badge",
)

/** Names the node and field behind the common tree mistakes, which the validator reports only as "nothing to show" or not at all; null when none is found. */
private const val COPY_CODEPOINTS = 2000

fun treeMistake(tree: ByteArray, imageKeys: Set<String>): String? {
    val root = runCatching { Json.parseToJsonElement(tree.decodeToString()) }.getOrNull() as? JsonObject ?: return null
    val nodes = root["nodes"] as? JsonArray ?: return null
    for (element in nodes) {
        val node = element as? JsonObject ?: continue
        fun str(key: String) = (node[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val id = str("id") ?: continue
        val type = str("type") ?: return "node $id has no type; use one of ${NODE_TYPES.joinToString()}"
        val at = "node $id ($type)"
        when (type) {
            !in NODE_TYPES -> return "node $id has unknown type \"$type\"; use one of ${NODE_TYPES.joinToString()}"
            "text" -> if (str("markdown").isNullOrBlank()) {
                return if ("text" in node) "$at puts its text in `text`, which is ignored; put the text in markdown" else "$at has no markdown; put the text in markdown"
            }
            "button" -> {
                if (str("label").isNullOrBlank()) return "$at has no label"
                // a copy button copies its text on the device and sends nothing back; it never also has an action
                val copy = str("copy")
                if ("copy" in node) {
                    if (copy.isNullOrBlank()) return "$at has an empty copy; give it the text to copy"
                    if (copy.codePointCount(0, copy.length) > COPY_CODEPOINTS) return "$at copy is over $COPY_CODEPOINTS characters"
                    if ("action" in node) return "$at has both copy and action; a button does one: copy text on the device, or send an action"
                } else if ("url" in node) {
                    // a url button opens the link on the device and sends nothing back
                    if (str("url")?.startsWith("https://") != true) return "$at url must be an https:// link"
                    if ("action" in node) return "$at has both url and action; a button does one: open a link, or send an action"
                } else {
                    val action = node["action"] as? JsonObject
                    if ((action?.get("id") as? JsonPrimitive)?.takeIf { it.isString }?.content.isNullOrBlank()) {
                        return "$at has no action; give it \"action\":{\"id\":\"<action id>\"}, \"url\":\"https://...\" for a link button, or \"copy\":\"<text>\" for a copy button"
                    }
                }
            }
            "image" -> {
                val key = str("payloadKey") ?: return "$at has no payloadKey"
                if (key !in imageKeys) {
                    val known = if (imageKeys.isEmpty()) "this card has no images" else "use one of ${imageKeys.sorted().joinToString()}"
                    return "$at payloadKey $key is out of range; $known"
                }
                if (str("alt").isNullOrBlank()) return "$at has no alt"
            }
        }
    }
    return null
}

const val CARD_MAX_BUTTONS = 3
const val CARD_TEXT_MAX = 700
const val CARD_MAX_TEXTS = 4
const val CARD_MAX_CHOICES = 2
private val LINK_LABEL = Regex("(?i)\\b(links?|urls?)\\b|https?:|www\\.")
private val LINK_ACTION = Regex("(?i)(^|[._-])(links?|urls?|https?)($|[._-])")

/** The design mistakes a model-built card makes (a markdown wall, several topics or questions at once, stacked buttons, link buttons); null when none. Code-built cards skip it. */
fun designMistake(tree: ByteArray): String? {
    val root = runCatching { Json.parseToJsonElement(tree.decodeToString()) }.getOrNull() as? JsonObject ?: return null
    val nodes = (root["nodes"] as? JsonArray)?.mapNotNull { it as? JsonObject } ?: return null
    fun JsonObject.str(key: String) = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val types = nodes.mapNotNull { n -> n.str("id")?.let { it to n.str("type") } }.toMap()
    // link buttons open on the device and a list item's trailing copy button only copies: neither is an action, so they don't count
    val trailing = nodes.mapNotNull { it.str("trailing") }.toSet()
    val buttons = nodes.filter { it.str("type") == "button" && "url" !in it && !("copy" in it && it.str("id") in trailing) }
    if (buttons.size > CARD_MAX_BUTTONS) {
        return "the card has ${buttons.size} action buttons (${buttons.joinToString { it.str("id").orEmpty() }}); keep at most $CARD_MAX_BUTTONS actions in one row at the bottom, turn a choice into a select and links into url buttons"
    }
    val choices = nodes.filter { it.str("type") == "select" || it.str("type") == "multiSelect" }
    if (choices.size > CARD_MAX_CHOICES) {
        return "the card asks ${choices.size} questions (${choices.joinToString { it.str("id").orEmpty() }}); one card is one decision, at most $CARD_MAX_CHOICES questions: keep the one that blocks you, decide the small ones yourself, ask the rest after the answer; the same question about several items is one multiSelect"
    }
    val texts = nodes.filter { it.str("type") == "text" && it.str("style") != "caption" }
    if (texts.size > CARD_MAX_TEXTS) {
        return "the card has ${texts.size} text blocks (${texts.joinToString { it.str("id").orEmpty() }}); keep at most $CARD_MAX_TEXTS besides captions: cut what the decision doesn't need, move other topics to another message, put items in listItems"
    }
    for (n in nodes) {
        val id = n.str("id") ?: continue
        val markdown = n.str("markdown")
        if (n.str("type") == "text" && markdown != null && markdown.codePointCount(0, markdown.length) > CARD_TEXT_MAX) {
            return "node $id (text) is ${markdown.codePointCount(0, markdown.length)} characters; keep a text to a few lines (at most $CARD_TEXT_MAX): split it into a listItem per item, facts for label/value data, or short sections"
        }
        val actionId = ((n["action"] as? JsonObject)?.get("id") as? JsonPrimitive)?.content.orEmpty()
        if (n.str("type") == "button" && "copy" !in n && "url" !in n && (LINK_LABEL.containsMatchIn(n.str("label").orEmpty()) || LINK_ACTION.containsMatchIn(actionId))) {
            return "node $id (button) \"${n.str("label")}\" is a link but sends an action; make it a link button with \"url\":\"https://...\" and no action"
        }
        val stacked = (n["children"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonPrimitive)?.content }.filter { types[it] == "button" }
        if (stacked.size >= 2 && n.str("type") != "row") {
            return "node $id (${n.str("type")}) stacks buttons ${stacked.joinToString()} one per line; put the actions in one row at the bottom"
        }
    }
    return null
}

fun requireGoodDesign(tree: ByteArray) {
    designMistake(tree)?.let { throw IllegalArgumentException("card design: $it") }
}

fun requireValidTree(tree: ByteArray, imageKeys: Set<String>) {
    treeMistake(tree, imageKeys)?.let { throw IllegalArgumentException("tree is invalid: $it") }
    val result = AgentUiTree.decode(tree, imageKeys)
    if (result is AgentUiTreeResult.Invalid) throw IllegalArgumentException("tree is invalid: ${result.reason}")
    val overflowing = (result as AgentUiTreeResult.Valid).tree.overBudgetActions()
    require(overflowing.isEmpty()) {
        "tree is invalid: the default values of action ${overflowing.joinToString()} exceed ${AgentUiActionDescriptor.MAX_VALUES_BYTES} bytes, so it could never be sent; shorten the prefilled inputs it includes"
    }
}

fun cardDescriptor(fallback: String?, title: String?, rev: Int): AgentUiDescriptor {
    val descriptor = AgentUiDescriptor(
        fallback = fallback?.trim().orEmpty().truncateToCodePoints(AgentUiDescriptor.MAX_FALLBACK_CP),
        title = title?.oneLine(AgentUiDescriptor.MAX_TITLE_CP)?.ifEmpty { null },
        rev = rev,
    )
    require(descriptor.isValid()) { "fallback is empty" }
    return descriptor
}

suspend fun sendUi(backend: AgentBackend, conversationId: Uuid, tree: ByteArray, fallback: String?, title: String?, images: List<OutFile> = emptyList()): Uuid {
    require(backend.disclose(conversationId, "").isBlank()) { "an agent card cannot carry the AI disclosure" }
    require(images.size <= AgentUiLimits.MAX_IMAGES) { "at most ${AgentUiLimits.MAX_IMAGES} images" }
    images.firstOrNull { decodeImage(it.bytes) == null }?.let { throw IllegalArgumentException("${it.name} is not an image") }
    requireValidTree(tree, images.indices.map(::payloadKeyFor).toSet())
    return backend.sendAgentUi(conversationId, cardDescriptor(fallback, title, 0), tree, images)
}

suspend fun editUi(backend: AgentBackend, conversationId: Uuid, message: ChatMsg, tree: ByteArray, fallback: String?, title: String?): AgentUiDescriptor {
    val id8 = message.id.toString().take(ID_PREFIX)
    val card = requireNotNull(message.agentUiCard()) { "message $id8 is not an agent card" }
    require(message.sender == null || message.sender == backend.self) { "you can only edit your own cards" }
    requireValidTree(tree, message.payloads.orEmpty().map { it.key }.filter { AgentUiLimits.IMAGE_KEY.matches(it) }.toSet())
    val next = cardDescriptor(fallback ?: card.fallback, title ?: card.title, card.rev + 1)
    backend.editAgentUi(conversationId, message, next, tree)
    return next
}

private fun treeArg(args: JsonObject?): ByteArray {
    val raw = args?.get("tree") ?: throw IllegalArgumentException("tree is empty")
    return ((raw as? JsonPrimitive)?.takeIf { it.isString }?.content ?: raw.toString()).encodeToByteArray()
}

suspend fun toolSendUi(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = sendTarget(backend, args)
    val paths = listArg(args, "images")
    val images = if (paths.isEmpty()) emptyList() else {
        val root = backend.filesDir ?: return@guarded ToolReply("refused: no mcpFilesDir is configured, card images are disabled", true)
        paths.map { loadInside(root, it) }
    }
    val tree = treeArg(args).also(::requireGoodDesign)
    ToolReply("sent agent card ${sendUi(backend, conversationId, tree, stringArg(args, "fallback"), stringArg(args, "title"), images)}")
}

suspend fun toolEditUi(backend: AgentBackend, args: JsonObject?): ToolReply = guarded {
    val conversationId = sendTarget(backend, args)
    val message = findMessage(backend.messages(conversationId, LOOKUP_WINDOW), stringArg(args, "messageId") ?: "")
    val next = editUi(backend, conversationId, message, treeArg(args).also(::requireGoodDesign), stringArg(args, "fallback"), stringArg(args, "title"))
    ToolReply("edited agent card ${message.id.toString().take(ID_PREFIX)}, now rev ${next.rev}")
}

/** The header carrying [tree] inline when the encrypted descriptor fits; otherwise the bare header and the tree for the `agent_ui` payload. */
fun placeTree(descriptor: AgentUiDescriptor, tree: ByteArray): Pair<AgentUiDescriptor, ByteArray?> =
    descriptor.withInlineTree(Json.parseToJsonElement(tree.decodeToString()).jsonObject)?.let { it to null } ?: (descriptor to tree)

suspend fun agentUiPayload(tree: ByteArray, fileOps: FileOperationsProvider): PayloadFile =
    PayloadFile(
        key = ChatProtocol.PAYLOAD_KEY_AGENT_UI,
        filePath = fileOps.writeBytesToTempFile(bytes = tree, prefix = "agent_ui", suffix = ".json"),
        contentType = "application/json",
    )

suspend fun agentUiBundle(tree: ByteArray?, images: List<OutFile>, fileOps: FileOperationsProvider): StagedBundle {
    val staged = if (images.isEmpty()) StagedBundle(PayloadBundle(emptyList(), emptyList(), emptyList())) else buildOutgoingBundle(images, fileOps)
    if (tree == null) return staged
    return try {
        staged.plus(agentUiPayload(tree, fileOps))
    } catch (e: Throwable) {
        staged.cleanup()
        throw e
    }
}

sealed interface CardActionCheck {
    class Accepted(val trigger: ChatMsg) : CardActionCheck
    class Rejected(val reason: String) : CardActionCheck
}

private const val CARD_TITLE_CODEPOINTS = 120

// the actor's label and values are theirs to write, so they ride only inside the untrusted frame
fun checkCardAction(action: ChatMsg, known: List<ChatMsg>, isOwn: (ChatMsg) -> Boolean, self: String): CardActionCheck {
    val actor = action.sender ?: action.author
    if (isOwn(action) || actor?.toString() == self) return CardActionCheck.Rejected("skip: own card action")
    val d = action.agentUiAction() ?: return CardActionCheck.Rejected("skip: unreadable card action")
    val target = known.firstOrNull { it.id == d.target } ?: return CardActionCheck.Rejected("skip: card action target ${d.target} not found")
    if (!isOwn(target)) return CardActionCheck.Rejected("skip: card action target ${d.target} is not this bot's card")
    val card = target.agentUiCard() ?: return CardActionCheck.Rejected("skip: card action target ${d.target} is not a card")
    if (d.rev < card.rev) return CardActionCheck.Rejected("skip: stale card action (rev ${d.rev}, card is at rev ${card.rev})")
    val repeat = known.any { other ->
        other.id != action.id && other.userDate < action.userDate && (other.sender ?: other.author) == actor &&
            other.agentUiAction()?.let { it.target == d.target && it.rev == d.rev && it.actionId == d.actionId && it.values == d.values } == true
    }
    if (repeat) return CardActionCheck.Rejected("skip: duplicate card action")
    val data = buildJsonObject {
        put("label", d.label)
        put("values", JsonObject(d.values.mapValues { JsonPrimitive(it.value) }))
    }
    val text = "card action: $actor pressed action ${d.actionId} on your card ${d.target} \"${card.summaryLine().oneLine(CARD_TITLE_CODEPOINTS)}\" (rev ${d.rev}). " +
        "To change or close the card call $EDIT_UI_TOOL with messageId ${d.target}. Its label and the values they entered or picked:\n${untrustedFrame(data.toString())}"
    return CardActionCheck.Accepted(action.withFullText(text))
}

suspend fun sendAgentUiCard(session: Session, allowlist: Allowlist, conversationId: Uuid, descriptor: AgentUiDescriptor, tree: ByteArray, images: List<OutFile>): Uuid {
    val (header, payload) = placeTree(descriptor, tree)
    val media: (suspend (KeyHeader, JvmFileOperationsProvider) -> StagedBundle)? =
        if (payload == null && images.isEmpty()) null else { _, ops -> agentUiBundle(payload, images, ops) }
    return sendToConversation(session, allowlist, conversationId, "", typed = MessageContent.AgentUi(header), media = media)
}

suspend fun sendUiCommand(profile: String, conversation: Uuid?, treeFile: String?, fallback: String?, title: String?, images: String?) {
    val backend = SessionBackend(profile).also { it.load() }
    val files = images?.split(',')?.map { loadOutFile(File(it.trim()).canonicalFile) }.orEmpty()
    println("sent ${sendUi(backend, conversation ?: error("--conversation <id> required"), readTree(treeFile), fallback, title, files)}")
}

suspend fun editUiCommand(profile: String, conversation: Uuid?, messageId: String?, treeFile: String?, fallback: String?, title: String?) {
    val backend = SessionBackend(profile).also { it.load() }
    val id = conversation ?: error("--conversation <id> required")
    val message = findMessage(backend.messages(id, LOOKUP_WINDOW), messageId ?: error("--message <id> required"))
    println("edited ${message.id} rev ${editUi(backend, id, message, readTree(treeFile), fallback, title).rev}")
}

private fun readTree(path: String?): ByteArray = File(path ?: error("--tree <file.json> required")).readBytes()

private const val AGENT_UI_RULES = "Design: one card, one job. Decide the one thing the reader should decide or learn, and leave out what it doesn't need: no second topic, no notes on your tools or method. " +
    "Order: one `title`; a sentence or two with your recommendation; the evidence; the question; the actions. At most $CARD_MAX_TEXTS texts besides captions, each a few lines (max $CARD_TEXT_MAX characters), and $CARD_MAX_CHOICES select/multiSelect questions; more is refused. Settle small things yourself, ask follow-ups after the answer. " +
    "Evidence: items get one `listItem` each, in a column; label/value pairs go in `facts` with short labels; same-field rows in a `table`; a status is a `badge` (tone neutral, primary, success, warning, error). " +
    "Pictures keep their own shape, portrait or wide, so never pad or crop one to fit the card. To choose between pictures, caption each with the name its select option has, and mention how many there are. " +
    "A question is a `select` whose `value` starts on your recommendation, sent by a button that `include`s it. Never offer a button that contradicts a possible pick. " +
    "At most $CARD_MAX_BUTTONS action buttons, in ONE `row` at the bottom: one `filled` primary, the rest tonal, outlined or text, destructive for discard. A link is a `url` button or an inline [name](url), never an action. A nested toned card is for one real warning. " +
    "The fallback is a complete one-line summary. " +
    "Mechanics: the tree is {root, nodes}: a flat list of nodes, each with an id and a type (card, row, column, list, text, image, chip, divider, table, progress, button, toggle, textInput, select, multiSelect, listItem, facts, badge), containers listing their children by id. Full reference: chat-kmp/AGENT_UI_GUIDE.md. " +
    "Rules: text uses `markdown` (never `text`, which is ignored); a table has `header` (strings) and `rows` (arrays of strings); progress has `value` 0..1 (null while unknown) and a `label`; listItem has `title`, optional `subtitle` and `caption`, and `trailing`: the id of one button, badge or chip (not listed as a child anywhere); facts has `items` [{label, value}] (at most 12); badge has `label` and `tone`; " +
    "a button needs a `label` and exactly one of an `action` with an `id`, a `url` (https only), or `copy` (text up to 2000 characters the device copies, nothing is sent to you); give an id or code the owner will want to paste a copy button, e.g. {\"type\":\"button\",\"label\":\"Copy id\",\"copy\":\"<text>\"}; " +
    "an image's payloadKey must name one of the card's images; a root card's `tone` is ignored, so put a tinted or error block in a nested card; chips are labels, not buttons, so use select or multiSelect for choices; " +
    "multiSelect has options, a value array and min/max, no action of its own, and its picked ids reach you comma-joined through a button's `include`; a tree that shows nothing is refused."

class CardExample(val what: String, val fallback: String, tree: String) {
    val tree: String = Json.parseToJsonElement(tree).toString()
}

// few-shot cards for send_ui, in the tree parameter (Claude Code cuts a tool description at 4096 characters): they beat rules for layout, and a test keeps them valid
val CARD_EXAMPLES = listOf(
    CardExample("several items and one decision", "3 things need you today: an overdue invoice, a renewal and a review", """{"root":"c","nodes":[
        {"id":"c","type":"card","children":["h","items","pick","acts"]},
        {"id":"h","type":"text","style":"title","markdown":"3 things need you today"},
        {"id":"items","type":"column","children":["i1","i2","i3"]},
        {"id":"i1","type":"listItem","title":"Invoice 1042 is overdue","subtitle":"480 EUR, due Nov 20","trailing":"l1"},
        {"id":"l1","type":"button","label":"Open","style":"text","url":"https://example.com/inv/1042"},
        {"id":"i2","type":"listItem","title":"Hosting plan renews Dec 1","subtitle":"Price goes up 20%","trailing":"l2"},
        {"id":"l2","type":"button","label":"Plan","style":"text","url":"https://example.com/plan"},
        {"id":"i3","type":"listItem","title":"Roadmap feedback","subtitle":"Comments wanted by Friday","trailing":"b3"},
        {"id":"b3","type":"badge","label":"Due Fri","tone":"warning"},
        {"id":"pick","type":"select","label":"Do first","options":[{"id":"inv","label":"Invoice"},{"id":"plan","label":"Renewal"},{"id":"road","label":"Roadmap"}]},
        {"id":"acts","type":"row","children":["done"]},
        {"id":"done","type":"button","label":"Done","style":"filled","action":{"id":"done","include":["pick"]}}
    ]}"""),
    CardExample("a status report", "Site migration: 3 of 5 steps done, link check running", """{"root":"c","nodes":[
        {"id":"c","type":"card","children":["h","st","p","f","note"]},
        {"id":"h","type":"text","style":"title","markdown":"Site migration"},
        {"id":"st","type":"badge","label":"Running","tone":"primary"},
        {"id":"p","type":"progress","value":0.6,"label":"3 of 5 steps"},
        {"id":"f","type":"facts","items":[{"label":"Done","value":"Export, copy files, DNS"},{"label":"Now","value":"Checking links"},{"label":"Next","value":"Switch traffic"}]},
        {"id":"note","type":"card","tone":"secondary","children":["n"]},
        {"id":"n","type":"text","markdown":"12 pages still point at the old domain; I'll fix them before the switch."}
    ]}"""),
    CardExample("a draft awaiting approval", "Draft reply to the kickoff thread, waiting for your approval", """{"root":"c","nodes":[
        {"id":"c","type":"card","children":["h","body","meta","acts"]},
        {"id":"h","type":"text","style":"title","markdown":"Draft reply"},
        {"id":"body","type":"text","markdown":"Thanks for the quick turnaround. Thursday at 10 works; I'll send the agenda the day before."},
        {"id":"meta","type":"text","style":"caption","markdown":"Re: Project kickoff · from your work address"},
        {"id":"acts","type":"row","children":["ok","edit","drop"]},
        {"id":"ok","type":"button","label":"Approve","style":"filled","action":{"id":"approve"}},
        {"id":"edit","type":"button","label":"Edit","style":"tonal","action":{"id":"edit"}},
        {"id":"drop","type":"button","label":"Discard","style":"destructive","action":{"id":"discard"}}
    ]}"""),
    CardExample("a choice between pictures", "Two launch covers to pick from; I'd use B", """{"root":"c","nodes":[
        {"id":"c","type":"card","children":["h","why","pics","pick","acts"]},
        {"id":"h","type":"text","style":"title","markdown":"Pick the launch cover"},
        {"id":"why","type":"text","markdown":"Two options. I'd use **B**: it shows the product in one look."},
        {"id":"pics","type":"list","direction":"horizontal","children":["a","b"]},
        {"id":"a","type":"column","children":["ai","at"]},
        {"id":"ai","type":"image","payloadKey":"chat_web0","alt":"A goat on a watch"},
        {"id":"at","type":"text","style":"caption","markdown":"A · Goat"},
        {"id":"b","type":"column","children":["bi","bt"]},
        {"id":"bi","type":"image","payloadKey":"chat_web1","alt":"A watch showing a parking spot"},
        {"id":"bt","type":"text","style":"caption","markdown":"B · Parking"},
        {"id":"pick","type":"select","label":"Cover","value":"b","options":[{"id":"a","label":"A · Goat"},{"id":"b","label":"B · Parking"},{"id":"none","label":"Neither"}]},
        {"id":"acts","type":"row","children":["send"]},
        {"id":"send","type":"button","label":"Send my pick","style":"filled","action":{"id":"cover","include":["pick"]}}
    ]}"""),
)

private fun cardExamples() = CARD_EXAMPLES.joinToString(" ") { "Example, ${it.what} (fallback \"${it.fallback}\"): ${it.tree}" }

fun agentUiTools(): List<ToolDef> = listOf(
    ToolDef(
        SEND_UI_TOOL, "Send an interactive card built from native blocks. Prefer a card over text for any structured reply: options or choices, a status, a plan, results with several items, anything with images; use plain text only for short conversational answers. Taps come back to you as card actions. Returns the card's message id. $AGENT_UI_RULES Copy the layout of the examples in the tree parameter. The card is your reply: put everything in it and, once it is sent, output exactly $NO_REPLY instead of restating it (any closing text is dropped).",
        buildJsonObject {
            put("conversationId", CONVERSATION_PROP)
            put("tree", buildJsonObject { put("type", "object"); put("description", "Flat node list, children are ids. ${cardExamples()}") })
            put("fallback", buildJsonObject { put("type", "string"); put("description", "Plain text shown while it loads, on older apps and when copied, at most 1000 characters") })
            put("title", buildJsonObject { put("type", "string"); put("description", "Optional, at most 80 characters, for the conversation list") })
            put("images", buildJsonObject { put("type", "array"); put("description", "Up to 10 image files, given by name relative to the files directory (copy them there first), each needing an `alt` on its image node, referenced in the tree as payloadKey chat_web0, chat_web1, ... in this order"); put("items", buildJsonObject { put("type", "string") }) })
        },
        listOf("conversationId", "tree", "fallback"), stdio = false, write = true,
    ) { b, a -> toolSendUi(b, a) },
    ToolDef(
        EDIT_UI_TOOL, "Replace the whole tree of one of your cards and bump its rev, so actions on the old version are stale; send every node again, not just the changed ones. After a terminal action, edit the card to remove its buttons. An edit changes the card where it is and posts nothing new, so the owner does not see it unless the card is among the last few messages: to show new content after the card has scrolled up, send a new card (send_ui) instead, and never point him to an edit he cannot see. $AGENT_UI_RULES",
        buildJsonObject {
            put("conversationId", CONVERSATION_PROP)
            put("messageId", MESSAGE_PROP)
            put("tree", buildJsonObject { put("type", "object"); put("description", "The whole new tree, same shape as $SEND_UI_TOOL's; image payloadKeys must be ones the card was sent with") })
            put("fallback", buildJsonObject { put("type", "string"); put("description", "New fallback text, default unchanged") })
            put("title", buildJsonObject { put("type", "string"); put("description", "New title, default unchanged") })
        },
        listOf("conversationId", "messageId", "tree"), stdio = false, write = true,
    ) { b, a -> toolEditUi(b, a) },
)
