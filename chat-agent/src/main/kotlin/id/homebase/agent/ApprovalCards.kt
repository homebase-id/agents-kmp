package id.homebase.agent

import id.homebase.api.util.truncateToCodePoints
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

// card action ids are [a-z0-9_.-]{1,64}: verb.approvalId
const val APPROVE_ACTION = "approve"
const val APPROVE_ALWAYS_ACTION = "approve_always"
const val REJECT_ACTION = "reject"
private val APPROVAL_ACTION = Regex("($APPROVE_ACTION|$APPROVE_ALWAYS_ACTION|$REJECT_ACTION)\\.([0-9a-f]{6})")

// the decision a button on an approval card stands for, or null when the action id is not one
fun approvalActionCommand(actionId: String): Pair<OperatorCommand, String>? {
    val m = APPROVAL_ACTION.matchEntire(actionId) ?: return null
    val id = m.groupValues[2]
    return when (m.groupValues[1]) {
        APPROVE_ACTION -> OperatorCommand.Approve(listOf(id))
        APPROVE_ALWAYS_ACTION -> OperatorCommand.Approve(listOf(id), always = true)
        else -> OperatorCommand.Reject(listOf(id))
    } to id
}

// a table and a text node clamp silently; anything over these goes out as plain text so nothing approved is hidden
const val CARD_TABLE_ROWS = 20
const val CARD_TEXT_CODEPOINTS = 2000
const val CARD_ROWS = 20
private const val CARD_IMAGES = 10
private const val SHORT_ID = 6
private const val MAX_CHUNKS = 20

private val KNOWN_CHANNELS = mapOf(
    "x" to "X", "linkedin" to "LinkedIn", "instagram" to "Instagram", "facebook" to "Facebook", "threads" to "Threads",
    "bluesky" to "Bluesky", "mastodon" to "Mastodon", "youtube" to "YouTube", "tiktok" to "TikTok", "pinterest" to "Pinterest",
    DEFAULT_CHANNEL to "Default",
)

// opaque ids (a 24-hex account id) are shown shortened, never resolved
fun channelLabel(channel: String): String =
    KNOWN_CHANNELS[channel] ?: if (channel.length > 12) channel.take(SHORT_ID) + "…" else channel

private val DATE_SLUG = Regex("^\\d{4}-\\d{2}-\\d{2}[-_]?")

fun humanizeSlug(slug: String): String =
    slug.replace(DATE_SLUG, "").replace(Regex("[-_]+"), " ").trim().ifEmpty { slug }.replaceFirstChar { it.uppercaseChar() }

class CardTree {
    private val nodes = ArrayList<JsonObject>()

    fun node(type: String, props: JsonObjectBuilder.() -> Unit = {}): String {
        val id = "n${nodes.size}"
        nodes += buildJsonObject { put("id", id); put("type", type); props() }
        return id
    }

    fun parent(type: String, children: List<String>, props: JsonObjectBuilder.() -> Unit = {}) =
        node(type) { put("children", JsonArray(children.map(::JsonPrimitive))); props() }

    fun text(markdown: String, style: String = "body", tone: String? = null) = node("text") {
        put("markdown", markdown.truncateToCodePoints(CARD_TEXT_CODEPOINTS)); put("style", style); tone?.let { put("tone", it) }
    }

    fun chip(label: String, selected: Boolean = true) = node("chip") { put("label", label); put("selected", selected) }

    fun button(label: String, style: String, action: String) = node("button") {
        put("label", label); put("style", style); put("action", buildJsonObject { put("id", action) })
    }

    fun chips(labels: List<String>) = labels.takeIf { it.isNotEmpty() }?.let { l -> parent("row", l.take(CARD_ROWS).map { chip(it) }) }

    fun bytes(root: String): ByteArray =
        buildJsonObject { put("root", root); put("nodes", JsonArray(nodes)) }.toString().encodeToByteArray()
}

// splits on line breaks so each text node stays under the clamp
fun chunkText(text: String, max: Int = CARD_TEXT_CODEPOINTS): List<String> {
    val out = ArrayList<String>()
    val cur = StringBuilder()
    fun flush() { if (cur.isNotEmpty()) { out += cur.toString(); cur.clear() } }
    for (line in text.split('\n')) {
        var rest = line
        while (rest.codePointCount(0, rest.length) > max) {
            flush()
            val head = rest.truncateToCodePoints(max)
            out += head
            rest = rest.substring(head.length)
        }
        if (cur.codePointCount(0, cur.length) + rest.codePointCount(0, rest.length) + 1 > max) flush()
        if (cur.isNotEmpty()) cur.append('\n')
        cur.append(rest)
    }
    flush()
    return out
}

class FileRow(val name: String, val size: String, val digest: String, val how: String)

class RequestCardInfo(
    val id: String,
    val name: String,
    val channels: List<String>,
    val format: String?,
    val text: String?,
    val link: String?,
    val firstComment: String?,
    val imageCount: Int,
    val documents: List<String>,
    val files: List<FileRow>,
    val requestedBy: String,
)

// null when the request cannot be shown whole in a card (too many files): the caller sends plain text
fun requestCardTree(info: RequestCardInfo): ByteArray? {
    if (info.files.size > CARD_TABLE_ROWS || info.imageCount > CARD_IMAGES) return null
    val t = CardTree()
    val top = ArrayList<String>()
    top += t.text(info.name, style = "title")
    t.chips(info.channels.map(::channelLabel) + listOfNotNull(info.format?.replaceFirstChar { it.uppercaseChar() }))?.let { top += it }
    if (info.imageCount > 0) {
        val images = (0 until info.imageCount).map { i -> t.node("image") { put("payloadKey", payloadKeyFor(i)); put("alt", "Slide ${i + 1} of ${info.imageCount}") } }
        top += if (images.size == 1) images.single() else t.parent("list", images) { put("direction", "horizontal") }
    }
    val chunks = info.text?.let(::chunkText).orEmpty()
    val comment = info.firstComment?.let { chunkText("First comment: $it") }.orEmpty()
    if (chunks.size > MAX_CHUNKS || comment.size > MAX_CHUNKS) return null
    top += t.parent("card", chunks.map { t.text(it) }.ifEmpty { listOf(t.text("_No text_", tone = "secondary")) })
    info.link?.let { top += t.text("Link: $it", style = "caption") }
    if (comment.isNotEmpty()) top += t.parent("column", comment.map { t.text(it, style = "caption") })
    if (info.documents.isNotEmpty()) top += t.text(info.documents.joinToString("\n") { "Document: $it" }, style = "caption")
    if (info.files.isNotEmpty()) {
        top += t.text("Files approved (${info.files.size})", style = "label")
        top += t.node("table") {
            put("header", JsonArray(listOf("File", "Size", "SHA-256", "Sent").map(::JsonPrimitive)))
            put("rows", JsonArray(info.files.map { f -> JsonArray(listOf(f.name, f.size, f.digest, f.how).map(::JsonPrimitive)) }))
        }
    }
    top += t.text("Requested by ${info.requestedBy} · id ${info.id}", style = "caption", tone = "secondary")
    top += t.parent("row", listOf(
        t.button("Approve", "filled", "$APPROVE_ACTION.${info.id}"),
        t.button("Approve always", "tonal", "$APPROVE_ALWAYS_ACTION.${info.id}"),
        t.button("Reject", "destructive", "$REJECT_ACTION.${info.id}"),
    ))
    return t.bytes(t.parent("card", top))
}

// the request card once decided: no buttons, the outcome in a tinted block
fun resultCardTree(name: String, id: String, outcome: String, tone: String, detail: String?): ByteArray {
    val t = CardTree()
    val block = listOfNotNull(t.text(outcome, style = "label", tone = tone), detail?.let { t.text(it, style = "caption") })
    return t.bytes(t.parent("card", listOf(t.text(name, style = "title"), t.parent("card", block) { put("tone", tone) }, t.text("id $id", style = "caption", tone = "secondary"))))
}

class DecisionRow(val label: String, val status: String, val ok: Boolean, val reason: String?)

private fun CardTree.rows(rows: List<DecisionRow>): List<String> = rows.take(CARD_ROWS).flatMap { r ->
    listOfNotNull(
        parent("row", listOf(chip(r.status, r.ok), text(r.label))),
        r.reason?.let { text(it, style = "caption", tone = if (r.ok) "secondary" else "error") },
    )
}

// one row per post, then the standing approval channels once
fun decisionCardTree(rows: List<DecisionRow>, standing: String?): ByteArray? {
    if (rows.isEmpty() || rows.size > CARD_ROWS) return null
    val t = CardTree()
    val children = t.rows(rows) + listOfNotNull(standing?.let { t.text(it, style = "caption", tone = "secondary") })
    return t.bytes(t.parent("card", children))
}

fun approvalsListTree(standing: List<String>, pending: List<DecisionRow>, recent: List<DecisionRow>): ByteArray {
    val t = CardTree()
    val children = ArrayList<String>()
    children += t.text("Approvals", style = "title")
    fun section(title: String, items: List<String>) {
        if (items.isEmpty()) return
        children += t.text(title, style = "label")
        children += t.parent("column", items)
    }
    section("Standing approvals", standing.take(CARD_ROWS).map { t.text(it) })
    section("Pending", t.rows(pending))
    section("Recent", t.rows(recent))
    if (children.size == 1) children += t.text("No approval requests in this conversation", tone = "secondary")
    return t.bytes(t.parent("card", children))
}

fun noticeCardTree(heading: String, line: String): ByteArray {
    val t = CardTree()
    return t.bytes(t.parent("card", listOf(t.text(heading, style = "label"), t.text(line))))
}
