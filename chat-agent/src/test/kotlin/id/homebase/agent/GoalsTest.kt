package id.homebase.agent

import id.homebase.api.common.OdinId
import java.io.File
import java.nio.file.Files
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class GoalsTest {
    private val oslo = ZoneId.of("Europe/Oslo")
    private val self = OdinId("bot.example.com")
    private val owner = OdinId("owner.example.com")
    private val room = Uuid.random()
    private val ownerDm = Uuid.random()
    private val scope = CoroutineScope(Dispatchers.Default)
    private var clock = ZonedDateTime.parse("2026-12-15T10:00:00+01:00[Europe/Oslo]").toInstant().toEpochMilli()
    private val hour = 3_600_000L

    private fun store(file: File? = null) = GoalStore(file, oslo) { clock }

    @Test
    fun followUpForms() {
        assertEquals(clock + 30 * 60_000L, parseFollowUp("in 30m", oslo, clock))
        assertEquals(clock + 2 * hour, parseFollowUp(" IN 2h ", oslo, clock))
        assertEquals(clock + 72 * hour, parseFollowUp("in 3d", oslo, clock))
        assertEquals(clock + 24 * hour, parseFollowUp("in 1 d", oslo, clock))
        assertEquals(ZonedDateTime.parse("2026-12-20T09:00:00+01:00[Europe/Oslo]").toInstant().toEpochMilli(), parseFollowUp("once 2026-12-20 09:00", oslo, clock))
        for (bad in listOf("in 0m", "tomorrow", "in 2w", "every 30m", "daily 09:00", "once 2020-01-01 10:00", "")) {
            assertFailsWith<IllegalArgumentException>(bad) { parseFollowUp(bad, oslo, clock) }
        }
    }

    @Test
    fun createUpdateCloseAndPersist() {
        val f = File(Files.createTempDirectory("goals").toFile(), "goals.json")
        val s = store(f)
        val g = s.create(room, "op.example.com", "Land the partnership", "email Ana", "in 2d")
        assertTrue(Regex("[0-9a-f]{6}").matches(g.id))
        assertEquals(GoalStatus.OPEN, g.status)
        assertEquals(clock + 48 * hour, g.followUp)
        clock += hour
        val waiting = s.update(room, g.id, "waiting", "emailed Ana, waiting on her reply", "chase Ana", "in 1d")
        assertEquals(GoalStatus.WAITING, waiting.status)
        assertEquals("chase Ana", waiting.nextStep)
        assertEquals(clock + 24 * hour, waiting.followUp)
        assertTrue(waiting.notes.single().endsWith("emailed Ana, waiting on her reply"))
        assertFailsWith<IllegalArgumentException> { s.update(Uuid.random(), g.id, "done", null, null, null) }
        assertFailsWith<IllegalArgumentException> { s.update(room, g.id, "finished", null, null, null) }
        val reloaded = store(f).list(room).single()
        assertEquals(GoalStatus.WAITING, reloaded.status)
        assertEquals(waiting.followUp, reloaded.followUp)
        assertEquals(waiting.notes, reloaded.notes)
        val done = s.update(room, g.id, "done", "signed", null, "in 3d")
        assertNull(done.followUp)
        assertTrue(s.list(room).isEmpty())
        assertEquals(1, s.list(room, includeClosed = true).size)
    }

    @Test
    fun limitsOnOpenGoalsAndNotes() {
        val s = store()
        val first = s.create(room, "op", "goal 0", "step", "in 1h")
        repeat(MAX_OPEN_GOALS_PER_CONVERSATION - 1) { s.create(room, "op", "goal ${it + 1}", "step", "in 1h") }
        assertTrue(assertFailsWith<IllegalArgumentException> { s.create(room, "op", "one more", "step", "in 1h") }.message!!.contains("open goals"))
        s.create(Uuid.random(), "op", "other chat", "step", "in 1h")
        s.update(room, first.id, "dropped", null, null, null)
        val again = s.create(room, "op", "now it fits", "step", "in 1h")
        assertFailsWith<IllegalArgumentException> { s.update(room, first.id, "open", null, null, null) }
        s.update(room, again.id, "done", null, null, null)
        assertEquals(GoalStatus.OPEN, s.update(room, first.id, "open", null, null, null).status)
        repeat(MAX_GOAL_NOTES + 5) { s.update(room, first.id, null, "note $it " + "x".repeat(500), null, null) }
        val notes = s.list(room).first { it.id == first.id }.notes
        assertEquals(MAX_GOAL_NOTES, notes.size)
        assertTrue(notes.last().contains("note ${MAX_GOAL_NOTES + 4}"))
        assertTrue(notes.all { it.length < 330 })
        assertFailsWith<IllegalArgumentException> { s.create(Uuid.random(), "op", " ", "step", "in 1h") }
        assertFailsWith<IllegalArgumentException> { s.create(Uuid.random(), "op", "t", "", "in 1h") }
    }

    @Test
    fun dueClearsTheFollowUpAndRetryBringsItBack() {
        val s = store()
        val g = s.create(room, "op", "ship it", "deploy", "in 1h")
        s.create(room, "op", "later", "wait", "in 2d")
        assertTrue(s.due().isEmpty())
        clock += hour
        assertEquals(listOf(g.id), s.due().map { it.id })
        assertNull(s.list(room).first { it.id == g.id }.followUp)
        assertTrue(s.due().isEmpty())
        s.retry(g.id)
        assertEquals(clock + GOAL_RETRY_MS, s.list(room).first { it.id == g.id }.followUp)
        val text = s.followUpText(g)
        assertTrue(text.startsWith("Follow up on goal ${g.id}: ship it. Next step: deploy."), text)
        assertTrue("call update_goal" in text)
    }

    @Test
    fun promptLineIsCompactAndCapped() {
        val s = store()
        assertNull(s.promptLine(room))
        val g = s.create(room, "op", "A very long goal title that goes on and on well past forty characters", "step", "once 2026-12-16 09:00")
        val line = s.promptLine(room)!!
        assertTrue(line.contains("${g.id} \"A very long goal title that goes on and \" open, follow-up 2026-12-16 09:00"), line)
        repeat(11) { s.create(room, "op", "g$it", "step", "in 1h") }
        val capped = s.promptLine(room)!!
        assertEquals(10, Regex("[0-9a-f]{6} \"").findAll(capped).count())
        assertTrue("(+2 more, see list_goals)" in capped, capped)
        s.list(room).forEach { s.update(room, it.id, "done", null, null, null) }
        assertNull(s.promptLine(room))
    }

    private class Backend(override val goals: GoalScope?) : AgentBackend {
        override val allowlist: Allowlist = Allowlist.default(OdinId("owner.example.com"))
        override suspend fun messages(conversationId: Uuid, limit: Int, beforeMs: Long?) = emptyList<ChatMsg>()
        override suspend fun send(conversationId: Uuid, text: String, replyTo: id.homebase.chat.services.ReplyPreview?) = Uuid.random()
    }

    private fun tool(name: String) = CHAT_TOOLS.first { it.name == name }
    private fun args(vararg kv: Pair<String, String>) = buildJsonObject { kv.forEach { put(it.first, it.second) } }

    @Test
    fun toolsAreOperatorOnlyAndScopedToTheConversation() = runBlocking<Unit> {
        assertTrue(GOAL_TOOL_NAMES.all { it in chatToolNames(Tier.OPERATOR) })
        assertTrue(GOAL_TOOL_NAMES.none { it in chatToolNames(Tier.LOCKED) })
        assertEquals(GOAL_TOOL_NAMES, scopedTools(chatToolNames(Tier.OPERATOR), null).map { it.name }.filter { it in GOAL_TOOL_NAMES }.toSet())
        val s = store()
        val a = Backend(GoalScope(s, room, "op"))
        val created = tool("create_goal").run(a, args("title" to "hire", "next_step" to "post the ad", "follow_up" to "in 1d"))
        assertFalse(created.isError, created.text)
        val id = s.list(room).single().id
        assertTrue(tool("update_goal").run(Backend(GoalScope(s, Uuid.random(), "op")), args("id" to id, "status" to "done")).isError)
        assertFalse(tool("update_goal").run(a, args("id" to id, "status" to "done", "note" to "hired")).isError)
        assertEquals("(no goals)", tool("list_goals").run(a, null).text)
        assertTrue(tool("list_goals").run(a, buildJsonObject { put("include_closed", true) }).text.contains("\"hire\" done"))
        assertTrue(tool("create_goal").run(a, args("title" to "x", "next_step" to "y", "follow_up" to "someday")).isError)
        assertTrue(tool("create_goal").run(Backend(null), args("title" to "x", "next_step" to "y", "follow_up" to "in 1h")).isError)
    }

    private inner class Rig {
        val toOwner = CopyOnWriteArrayList<String>()
        val started = CopyOnWriteArrayList<String>()
        val goals = store()
        val harness: TestHarness

        init {
            val allow = Allowlist(emptySet(), setOf(owner), Kind.BOT, memberMode = true)
            allow.learn(listOf(ConversationInfo(ownerDm, "owner", listOf(self, owner)), ConversationInfo(room, "team", listOf(self, owner))))
            val notifier = OwnerNotifier(scope, { clock }, owner, { ownerDm }, NotifyPolicy(), { _, t -> toOwner += t; Uuid.random() })
            val config = AgentConfig(allowlist = allow, nickname = "agent", operators = setOf(owner), operatorBrain = "x", notifyOwner = owner)
            harness = TestHarness(
                config, identity = self.toString(), notifier = notifier, goals = goals, jobs = JobRunner(scope, JobLedger(null, 10), prefix = ""),
                brainFn = { p, _, _ -> started += p; BrainOutcome.Output("done") },
            )
        }

        suspend fun say(text: String, conv: Uuid = ownerDm, sender: OdinId = owner) = harness.handle(ChatMsg(Uuid.random(), conv, sender, text, clock++, sender = sender))
    }

    private suspend fun until(what: String, cond: () -> Boolean) {
        try {
            withTimeout(5_000) { while (!cond()) delay(20) }
        } catch (e: Exception) {
            error("timed out waiting for $what")
        }
    }

    @Test
    fun aDueFollowUpRunsAJobAndChatJobsSeeTheGoalsLine() = runBlocking<Unit> {
        val r = Rig()
        val g = r.goals.create(room, owner.toString(), "close the deal", "send the contract", "in 1h")
        r.harness.processor.fireGoals()
        delay(100)
        assertTrue(r.started.isEmpty())
        clock += hour
        r.harness.processor.fireGoals()
        until("goal job") { r.started.isNotEmpty() }
        val prompt = r.started.single()
        assertTrue("Follow up on goal ${g.id}: close the deal. Next step: send the contract." in prompt, prompt)
        assertTrue("Open goals in this conversation" in prompt, prompt)
        assertNull(r.goals.list(room).single().followUp)
        until("reply") { r.harness.replies.contains("done") }
        r.say("@agent what's up?", conv = room)
        until("chat job") { r.started.size == 2 }
        assertTrue("${g.id} \"close the deal\" open, follow-up none" in r.started[1], r.started[1])
    }

    @Test
    fun ownerGoalsCommandAnswersWithoutTheBrain() = runBlocking<Unit> {
        val r = Rig()
        assertEquals("owner command", r.say("goals"))
        assertEquals(listOf("no open goals"), r.harness.replies)
        val g = r.goals.create(room, owner.toString(), "close the deal", "send the contract", "in 1h")
        assertEquals("owner command", r.say("@agent goals"))
        assertTrue(r.harness.replies.last().startsWith("team: ${g.id} \"close the deal\" open"), r.harness.replies.last())
        assertEquals(0, r.harness.brainRuns)
        assertEquals(null, ownerCommandWord("goals please", "agent"))
        assertEquals("goals", ownerCommandWord("Agent, Goals!", "agent"))
        // in another conversation it is ordinary text for the brain
        assertFalse(r.say("@agent goals", conv = room) == "owner command")
    }
}
