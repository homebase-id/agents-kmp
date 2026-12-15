package id.homebase.agent

import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.uuid.Uuid
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

// Goals: multi-day work the brain keeps chasing. A due follow-up wakes a scheduled-lane job in the goal's conversation; the brain
// does the next step and sets the next follow-up with update_goal (or closes the goal).

const val MAX_OPEN_GOALS_PER_CONVERSATION = 20
const val MAX_GOAL_NOTES = 20
const val GOAL_RETRY_MS = 15 * 60_000L
const val GOAL_FOLLOW_UP_FORMS = "in <N>m|h|d, once YYYY-MM-DD HH:MM"
private const val GOAL_TITLE_CODEPOINTS = 120
private const val GOAL_STEP_CODEPOINTS = 500
private const val GOAL_NOTE_CODEPOINTS = 300
private const val PROMPT_GOALS = 10
private const val PROMPT_TITLE_CODEPOINTS = 40
private val GOAL_ID = Regex("[0-9a-f]{6}")
private val IN_FORM = Regex("in (\\d{1,4}) ?([mhd])")
private val GOAL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

enum class GoalStatus {
    OPEN, WAITING, DONE, DROPPED;

    val closed get() = this == DONE || this == DROPPED

    companion object {
        fun parse(text: String): GoalStatus = entries.firstOrNull { it.name.equals(text.trim(), ignoreCase = true) }
            ?: throw IllegalArgumentException("status must be open, waiting, done or dropped")
    }
}

class Goal(
    val id: String,
    val conversation: String,
    val creator: String,
    val title: String,
    val status: GoalStatus,
    val nextStep: String,
    val followUp: Long?,
    val created: Long,
    val updated: Long,
    val notes: List<String>,
) {
    fun copy(status: GoalStatus = this.status, nextStep: String = this.nextStep, followUp: Long? = this.followUp, updated: Long = this.updated, notes: List<String> = this.notes) =
        Goal(id, conversation, creator, title, status, nextStep, followUp, created, updated, notes)
}

// "in 30m", "in 2h", "in 3d" or "once YYYY-MM-DD HH:MM" (in zone, must be in the future) -> epoch ms
fun parseFollowUp(text: String, zone: ZoneId, now: Long): Long {
    val t = canonicalWhen(text)
    IN_FORM.matchEntire(t)?.let { m ->
        val n = m.groupValues[1].toLong()
        require(n > 0) { "follow_up must be in the future" }
        return now + n * when (m.groupValues[2]) { "m" -> 60_000L; "h" -> 3_600_000L; else -> 86_400_000L }
    }
    if (t.startsWith("once ")) {
        val base = Instant.ofEpochMilli(now).atZone(zone)
        return (parseWhen(t, zone, base) as When.Once).next(base)!!.toInstant().toEpochMilli()
    }
    throw IllegalArgumentException("unrecognised follow_up '$text'; forms: $GOAL_FOLLOW_UP_FORMS")
}

class GoalStore(
    private val file: File?,
    val zone: ZoneId,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val items = ArrayList<Goal>()

    init {
        loadJsonRecords(file, "goals", now, log) { o ->
            fun s(k: String) = o.getValue(k).jsonPrimitive.content
            items += Goal(
                s("id").also { require(GOAL_ID.matches(it)) }, Uuid.parse(s("conversation")).toString(), s("creator"), s("title"),
                GoalStatus.parse(s("status")), s("nextStep"), o["followUp"]?.jsonPrimitive?.longOrNull,
                o.getValue("created").jsonPrimitive.long, o.getValue("updated").jsonPrimitive.long,
                o["notes"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty(),
            )
        }
    }

    private fun save() {
        file?.let { f -> atomicWrite(f, JsonArray(items.map { g ->
            buildJsonObject {
                put("id", g.id); put("conversation", g.conversation); put("creator", g.creator); put("title", g.title)
                put("status", g.status.name.lowercase()); put("nextStep", g.nextStep); put("followUp", g.followUp?.let(::JsonPrimitive) ?: JsonNull)
                put("created", g.created); put("updated", g.updated); put("notes", JsonArray(g.notes.map(::JsonPrimitive)))
            }
        }).toString()) }
    }

    private fun time(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).format(GOAL_TIME)

    private fun note(g: Goal, text: String) = (g.notes + "${time(now())} ${text.oneLine(GOAL_NOTE_CODEPOINTS)}").takeLast(MAX_GOAL_NOTES)

    private fun step(text: String) = text.oneLine(GOAL_STEP_CODEPOINTS).also { require(it.isNotEmpty()) { "next_step is empty" } }

    private fun openCount(conversation: Uuid) = items.count { it.conversation == conversation.toString() && !it.status.closed }

    @Synchronized fun create(conversation: Uuid, creator: String, title: String, nextStep: String, followUp: String): Goal {
        val t = title.oneLine(GOAL_TITLE_CODEPOINTS)
        require(t.isNotEmpty()) { "title is empty" }
        require(openCount(conversation) < MAX_OPEN_GOALS_PER_CONVERSATION) { "this conversation already has $MAX_OPEN_GOALS_PER_CONVERSATION open goals; close one first" }
        val at = now()
        val id = generateSequence { newToken(3) }.first { c -> items.none { it.id == c } }
        val g = Goal(id, conversation.toString(), creator, t, GoalStatus.OPEN, step(nextStep), parseFollowUp(followUp, zone, at), at, at, emptyList())
        items += g
        save()
        return g
    }

    // done/dropped clear the follow-up; reopening counts against the open-goal cap
    @Synchronized fun update(conversation: Uuid, id: String, status: String?, note: String?, nextStep: String?, followUp: String?): Goal {
        val i = items.indexOfFirst { it.id == id.trim().lowercase() && it.conversation == conversation.toString() }
        require(i >= 0) { "no goal $id in this conversation" }
        var g = items[i]
        val s = status?.let(GoalStatus::parse) ?: g.status
        if (g.status.closed && !s.closed) require(openCount(conversation) < MAX_OPEN_GOALS_PER_CONVERSATION) { "this conversation already has $MAX_OPEN_GOALS_PER_CONVERSATION open goals" }
        val at = now()
        g = g.copy(
            status = s,
            nextStep = nextStep?.let(::step) ?: g.nextStep,
            followUp = if (s.closed) null else followUp?.let { parseFollowUp(it, zone, at) } ?: g.followUp,
            updated = at,
            notes = note?.takeIf { it.isNotBlank() }?.let { note(g, it) } ?: g.notes,
        )
        items[i] = g
        save()
        return g
    }

    @Synchronized fun list(conversation: Uuid, includeClosed: Boolean = false) =
        items.filter { it.conversation == conversation.toString() && (includeClosed || !it.status.closed) }

    @Synchronized fun open() = items.filter { !it.status.closed }

    // due follow-ups, cleared as they are handed out (the brain sets the next one)
    @Synchronized fun due(): List<Goal> {
        val at = now()
        val fired = items.filter { !it.status.closed && it.followUp != null && it.followUp <= at }
        if (fired.isEmpty()) return fired
        items.replaceAll { g -> if (fired.any { it.id == g.id }) g.copy(followUp = null) else g }
        save()
        return fired
    }

    // a follow-up that could not start (a scheduled job busy there, a budget used up) comes again later
    @Synchronized fun retry(id: String) {
        items.replaceAll { if (it.id == id && it.followUp == null && !it.status.closed) it.copy(followUp = now() + GOAL_RETRY_MS) else it }
        save()
    }

    fun describe(g: Goal): String =
        "${g.id} \"${g.title}\" ${g.status.name.lowercase()}, next step: ${g.nextStep}, follow-up ${g.followUp?.let(::time) ?: "none"}, by ${g.creator}" +
            g.notes.takeLast(3).takeIf { it.isNotEmpty() }?.joinToString("; ", prefix = "; notes: ").orEmpty()

    // one compact line for operator job prompts in a conversation with open goals
    fun promptLine(conversation: Uuid): String? {
        val open = list(conversation).takeIf { it.isNotEmpty() } ?: return null
        val shown = open.take(PROMPT_GOALS).joinToString("; ") {
            "${it.id} \"${it.title.oneLine(PROMPT_TITLE_CODEPOINTS)}\" ${it.status.name.lowercase()}, follow-up ${it.followUp?.let(::time) ?: "none"}"
        }
        val more = if (open.size > PROMPT_GOALS) " (+${open.size - PROMPT_GOALS} more, see list_goals)" else ""
        return "Open goals in this conversation (keep them moving; record progress with update_goal): $shown$more."
    }

    fun followUpText(g: Goal): String =
        "Follow up on goal ${g.id}: ${g.title}. Next step: ${g.nextStep}." +
            g.notes.takeLast(5).takeIf { it.isNotEmpty() }?.joinToString(" | ", prefix = " Recent notes: ").orEmpty() +
            " Do the next step, then call update_goal with what happened and the next follow_up, or mark it done."
}

class GoalScope(val store: GoalStore, val conversation: Uuid, val creator: String)

private suspend fun withGoals(b: AgentBackend, block: suspend (GoalScope) -> ToolReply): ToolReply = guarded {
    block(b.goals ?: return@guarded ToolReply("goals are not available", true))
}

fun goalTools(): List<ToolDef> = listOf(
    ToolDef(
        "create_goal",
        "Track multi-day work in this conversation that you keep chasing until it is done. At follow_up you are woken with the goal " +
            "to do its next step. follow_up: $GOAL_FOLLOW_UP_FORMS. Max $MAX_OPEN_GOALS_PER_CONVERSATION open goals per conversation.",
        buildJsonObject {
            put("title", prop("string", "What the goal is, in a few words"))
            put("next_step", prop("string", "The next concrete thing to do"))
            put("follow_up", prop("string", "When to wake you for the next step, e.g. 'in 2d' or 'once 2026-12-20 09:00'"))
        },
        listOf("title", "next_step", "follow_up"), stdio = false, write = true,
    ) { b, a -> withGoals(b) { scope ->
        val g = scope.store.create(scope.conversation, scope.creator, stringArg(a, "title") ?: "", stringArg(a, "next_step") ?: "", stringArg(a, "follow_up") ?: "")
        ToolReply("created goal ${scope.store.describe(g)}")
    } },
    ToolDef(
        "update_goal",
        "Update one of this conversation's goals: status open|waiting|done|dropped (done and dropped clear the follow-up), a note on what " +
            "happened (the last $MAX_GOAL_NOTES are kept), a new next_step and/or follow_up ($GOAL_FOLLOW_UP_FORMS).",
        buildJsonObject {
            put("id", prop("string", "Goal id"))
            put("status", prop("string", "open, waiting, done or dropped"))
            put("note", prop("string", "What happened"))
            put("next_step", prop("string", "The next concrete thing to do"))
            put("follow_up", prop("string", "When to wake you next"))
        },
        listOf("id"), stdio = false, write = true,
    ) { b, a -> withGoals(b) { scope ->
        val g = scope.store.update(scope.conversation, stringArg(a, "id") ?: "", stringArg(a, "status"), stringArg(a, "note"), stringArg(a, "next_step"), stringArg(a, "follow_up"))
        ToolReply("updated goal ${scope.store.describe(g)}")
    } },
    ToolDef(
        "list_goals", "List this conversation's open goals (include_closed=true adds done and dropped ones).",
        buildJsonObject { put("include_closed", prop("boolean", "Also list done and dropped goals")) },
        stdio = false,
    ) { b, a -> withGoals(b) { scope ->
        val all = a?.get("include_closed")?.jsonPrimitive?.content?.toBooleanStrictOrNull() == true
        ToolReply(scope.store.list(scope.conversation, all).joinToString("\n") { scope.store.describe(it) }.ifEmpty { "(no goals)" })
    } },
)

val GOAL_TOOL_NAMES = setOf("create_goal", "update_goal", "list_goals")
