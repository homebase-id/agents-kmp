package id.homebase.agent

import id.homebase.api.common.OdinId
import java.io.File
import java.nio.file.Files
import java.time.LocalTime
import java.time.ZoneOffset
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
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class DigestTest {
    private val self = OdinId("bot.example.com")
    private val owner = OdinId("owner.example.com")
    private val dm = Uuid.random()
    private val scope = CoroutineScope(Dispatchers.Default)
    private val dir = Files.createTempDirectory("digest").toFile()
    private var clock = at("2026-12-15T09:00")
    private val sent = CopyOnWriteArrayList<String>()

    private fun at(text: String) = ZonedDateTime.parse("$text:00Z").toInstant().toEpochMilli()

    private fun notifier(digestAt: LocalTime? = LocalTime.of(18, 0), quiet: QuietHours? = null, file: File? = File(dir, "digest.json")) = OwnerNotifier(
        scope, { clock }, owner, { dm }, NotifyPolicy(quiet = quiet, zone = ZoneOffset.UTC), { _, t -> sent += t; Uuid.random() },
        digest = digestAt?.let { DigestQueue(file, it) },
    )

    private class Backend(override val notifier: OwnerNotifier?, override val filesDir: File? = null) : AgentBackend {
        override val allowlist = Allowlist.default(OdinId("owner.example.com"))
        override val conversation: Uuid = Uuid.random()
        override suspend fun messages(conversationId: Uuid, limit: Int, beforeMs: Long?) = emptyList<ChatMsg>()
        override suspend fun send(conversationId: Uuid, text: String, replyTo: id.homebase.chat.services.ReplyPreview?) = Uuid.random()
    }

    private fun args(vararg pairs: Pair<String, String>) = buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } }

    @Test
    fun configParsesDigestAt() {
        assertEquals(LocalTime.of(18, 30), parseConfig("digestAt=18:30", self).digestAt)
        assertEquals(LocalTime.of(7, 5), parseConfig("digestAt=7:05", self).digestAt)
        assertNull(parseConfig("bot=true", self).digestAt)
        assertFailsWith<IllegalArgumentException> { parseConfig("digestAt=25:00", self) }
        assertFailsWith<IllegalArgumentException> { parseConfig("digestAt=6pm", self) }
        assertEquals(Urgency.DIGEST, Urgency.parse("Digest"))
    }

    @Test
    fun withoutDigestAtDigestSendsNowLikeInfoAndCountsAgainstTheHourlyCap() = runBlocking<Unit> {
        val b = Backend(notifier(digestAt = null))
        val reply = toolNotifyOwner(b, args("text" to "fyi: backup ran", "urgency" to "digest"))
        assertFalse(reply.isError, reply.text)
        assertTrue("(info)" in reply.text, reply.text)
        assertEquals(listOf("fyi: backup ran"), sent)
        repeat(MAX_NOTIFY_PER_HOUR - 1) { assertFalse(toolNotifyOwner(b, args("text" to "n$it", "urgency" to "digest")).isError) }
        assertTrue(toolNotifyOwner(b, args("text" to "over", "urgency" to "digest")).isError)
    }

    @Test
    fun digestItemsQueueWithoutSendingOrSpendingTheHourlyCap() = runBlocking<Unit> {
        val files = Files.createTempDirectory("files").toFile()
        File(files, "report.pdf").writeBytes(ByteArray(4))
        val n = notifier()
        val b = Backend(n, files)
        repeat(MAX_NOTIFY_PER_HOUR + 2) { assertFalse(toolNotifyOwner(b, args("text" to "fyi $it", "urgency" to "digest")).isError) }
        val withFile = toolNotifyOwner(b, args("text" to "the report", "urgency" to "digest", "path" to "report.pdf"))
        assertTrue("daily digest at 18:00" in withFile.text, withFile.text)
        assertTrue(sent.isEmpty())
        repeat(MAX_NOTIFY_PER_HOUR) { assertFalse(toolNotifyOwner(b, args("text" to "now $it")).isError) }
        assertEquals(MAX_NOTIFY_PER_HOUR, sent.size)
        sent.clear()
        clock = at("2026-12-15T18:00")
        n.digestTick()
        val digest = sent.single()
        assertTrue(digest.startsWith("Daily digest (${MAX_NOTIFY_PER_HOUR + 3}):\n1. 09:00 fyi 0\n2. 09:00 fyi 1"), digest)
        assertTrue(digest.endsWith("${MAX_NOTIFY_PER_HOUR + 3}. 09:00 the report\n   file: report.pdf"), digest)
    }

    @Test
    fun sendsOncePerDayAtDigestAtAndSkipsWhenEmpty() = runBlocking<Unit> {
        val n = notifier()
        n.digestTick()
        n.queueDigest("one", null, "chat:a")
        clock = at("2026-12-15T17:59")
        n.digestTick()
        assertTrue(sent.isEmpty())
        clock = at("2026-12-15T18:00")
        n.digestTick()
        assertEquals(listOf("Daily digest (1):\n1. 09:00 one"), sent)
        n.digestTick()
        // an item after today's slot waits for tomorrow's
        clock = at("2026-12-15T20:00")
        n.queueDigest("two", null, "chat:a")
        n.digestTick()
        assertEquals(1, sent.size)
        clock = at("2026-12-16T18:01")
        n.digestTick()
        assertEquals("Daily digest (1):\n1. 20:00 two", sent.last())
        clock = at("2026-12-17T18:00")
        n.digestTick()
        assertEquals(2, sent.size)
    }

    @Test
    fun aDigestAtInQuietHoursGoesOutWhenTheyEnd() = runBlocking<Unit> {
        val n = notifier(digestAt = LocalTime.of(23, 0), quiet = QuietHours(LocalTime.of(22, 0), LocalTime.of(7, 0)))
        clock = at("2026-12-15T06:00")
        n.queueDigest("overnight", null, "chat:a")
        n.digestTick()
        clock = at("2026-12-15T06:59")
        n.digestTick()
        assertTrue(sent.isEmpty())
        clock = at("2026-12-15T07:00")
        n.digestTick()
        assertEquals(listOf("Daily digest (1):\n1. 06:00 overnight"), sent)
        clock = at("2026-12-15T23:00")
        n.queueDigest("late", null, "chat:a")
        n.digestTick()
        assertEquals(1, sent.size)
    }

    @Test
    fun theQueueSurvivesARestartAndAMissedSlotIsSentLaterThatDay() = runBlocking<Unit> {
        notifier().queueDigest("before the crash", "a.png", "chat:a")
        clock = at("2026-12-15T21:30")
        val restarted = notifier()
        restarted.digestTick()
        assertEquals(listOf("Daily digest (1):\n1. 09:00 before the crash\n   file: a.png"), sent)
        clock = at("2026-12-15T22:00")
        notifier().apply { queueDigest("after", null, "chat:a") }.digestTick()
        assertEquals(1, sent.size)
    }

    @Test
    fun ownerDigestCommandSendsThePendingDigestNow() = runBlocking<Unit> {
        val allow = Allowlist(emptySet(), setOf(owner), Kind.BOT, memberMode = true)
        allow.learn(listOf(ConversationInfo(dm, "owner", listOf(self, owner))))
        val config = AgentConfig(allowlist = allow, nickname = "agent", operators = setOf(owner), operatorBrain = "x", notifyOwner = owner)
        fun harness(n: OwnerNotifier) = TestHarness(config, identity = self.toString(), notifier = n)
        suspend fun TestHarness.say(text: String) = handle(ChatMsg(Uuid.random(), dm, owner, text, clock++, sender = owner))
        val n = notifier()
        val h = harness(n)
        assertEquals("owner command", h.say("digest"))
        assertEquals(listOf("the digest is empty"), h.replies)
        n.queueDigest("fyi", null, "chat:a")
        assertEquals("owner command", h.say("@agent digest"))
        assertEquals("Daily digest (1):\n1. 09:00 fyi", sent.single())
        val off = harness(notifier(digestAt = null))
        assertEquals("owner command", off.say("digest"))
        assertTrue(off.replies.single().startsWith("the daily digest is off"))
        assertEquals(0, h.brainRuns + off.brainRuns)
    }
}
