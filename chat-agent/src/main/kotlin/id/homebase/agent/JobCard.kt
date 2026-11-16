package id.homebase.agent

import id.homebase.api.serialization.OdinSystemSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// the live status card of a chat job (operatorSteer): posted once the job has run this long, edited at most this often
const val JOB_CARD_AFTER_MS = 45_000L
const val JOB_CARD_EDIT_MS = 10_000L
const val STOP_ACTION = "stop"
private const val STEP_CODEPOINTS = 80

fun elapsedText(ms: Long): String {
    val s = ms / 1000
    return if (s < 60) "${s}s" else "${s / 60}m ${s % 60}s"
}

// what a tool_use is doing, for the card: descriptions, file names and hosts only, never commands, queries or other inputs (they can hold tokens)
fun toolStep(name: String, input: JsonObject?): String {
    fun str(key: String) = (input?.get(key) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    fun file() = str("file_path")?.substringAfterLast('/') ?: str("notebook_path")?.substringAfterLast('/')
    val step = when (name) {
        "Bash" -> str("description") ?: "Running a command"
        "Read" -> file()?.let { "Reading $it" } ?: "Reading a file"
        "Edit", "MultiEdit", "NotebookEdit" -> file()?.let { "Editing $it" } ?: "Editing a file"
        "Write" -> file()?.let { "Writing $it" } ?: "Writing a file"
        "Grep", "Glob" -> "Searching files"
        "WebFetch" -> str("url")?.let { runCatching { java.net.URI(it).host }.getOrNull() }?.let { "Fetching $it" } ?: "Fetching a page"
        "WebSearch" -> "Searching the web"
        "Task", "Agent" -> str("description") ?: "Running a subagent"
        "TodoWrite" -> "Planning"
        else -> if (name.startsWith("mcp__")) name.substringAfterLast("__").replace('_', ' ').replaceFirstChar { it.uppercaseChar() } else name
    }
    return step.oneLine(STEP_CODEPOINTS)
}

// the step of the last tool_use in a stream-json assistant event, or null
fun streamStep(line: String): String? {
    if (!line.contains("\"tool_use\"")) return null
    val event = runCatching { OdinSystemSerializer.json.parseToJsonElement(line).jsonObject }.getOrNull() ?: return null
    if (event["type"]?.jsonPrimitive?.contentOrNull != "assistant") return null
    val content = runCatching { event["message"]!!.jsonObject["content"]!!.jsonArray }.getOrNull() ?: return null
    val use = content.lastOrNull { (it as? JsonObject)?.get("type")?.jsonPrimitive?.contentOrNull == "tool_use" } as? JsonObject ?: return null
    return toolStep(use["name"]?.jsonPrimitive?.contentOrNull ?: return null, use["input"] as? JsonObject)
}

fun workingCardTree(step: String?, elapsedMs: Long): ByteArray {
    val t = CardTree()
    val head = t.text("**Working** · ${if (elapsedMs < 60_000) "under a minute" else "${elapsedMs / 60_000}m"}")
    val now = t.text(step ?: "Thinking", style = "caption")
    val stop = t.button("Stop", "outlined", STOP_ACTION)
    return t.bytes(t.parent("card", listOf(head, now, stop)))
}

fun finalCardTree(line: String): ByteArray {
    val t = CardTree()
    return t.bytes(t.parent("card", listOf(t.text(line))))
}
