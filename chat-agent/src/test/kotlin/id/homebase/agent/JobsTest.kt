package id.homebase.agent

import id.homebase.api.common.OdinId
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class JobsTest {
    private val self = OdinId("bot.example.com")
    private val op = OdinId("op.example.com")
    private val rando = OdinId("rando.example.com")
    private val dm = Uuid.random()
    private val dm2 = Uuid.random()
    private val scope = CoroutineScope(Dispatchers.Default)

    private class Rig(
        val self: OdinId, val op: OdinId, val rando: OdinId, val dm: Uuid, val dm2: Uuid, scope: CoroutineScope,
        maxJobs: Int = 10,
        settleMs: Long = 0,
        steer: Boolean = false,
        cards: AgentBackend? = null,
        val operatorWork: suspend (String) -> BrainOutcome,
    ) {
        val started = CopyOnWriteArrayList<String>()
        val harness: TestHarness
        val processor get() = harness.processor
        val replies get() = harness.sends.map { it.first to it.second }
        var n = 0L

        init {
            val allow = Allowlist(setOf(dm, dm2), null, Kind.BOT)
            allow.learn(listOf(ConversationInfo(dm, "dm", listOf(self, op)), ConversationInfo(dm2, "dm2", listOf(self, rando))))
            val config = AgentConfig(allowlist = allow, operators = setOf(op), operatorBrain = "x", maxJobsPerDay = maxJobs, operatorSteer = steer)
            harness = TestHarness(
                config, identity = self.toString(),
                jobs = JobRunner(scope, JobLedger(null, maxJobs), prefix = "", settleMs = settleMs),
                cards = cards,
                brainFn = { p, t, _ -> if (t == Tier.OPERATOR) { started += p; operatorWork(p) } else BrainOutcome.Output("pong") },
            )
        }

        suspend fun say(conv: Uuid, sender: OdinId, text: String) =
            processor.handleAll(listOf(ChatMsg(Uuid.random(), conv, sender, text, ++n, sender = sender)))

        fun texts() = replies.map { it.second }
    }

    private fun rig(maxJobs: Int = 10, settleMs: Long = 0, steer: Boolean = false, cards: AgentBackend? = null, work: suspend (String) -> BrainOutcome) = Rig(self, op, rando, dm, dm2, scope, maxJobs, settleMs, steer, cards, work)

    private suspend fun until(what: String, cond: () -> Boolean) {
        try {
            withTimeout(5_000) { while (!cond()) delay(20) }
        } catch (e: Exception) {
            error("timed out waiting for $what")
        }
    }

    @Test
    fun jobAcksAndDoesNotBlockLockedRepliesInSameOrOtherConversation() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val r = rig { gate.await(); BrainOutcome.Output("all done") }
        r.say(dm, op, "@agent fix it")
        assertEquals(listOf("On it, I'll get back to you shortly."), r.texts())
        until("job started") { r.started.size == 1 }
        r.say(dm2, rando, "@agent hi")
        r.processor.handleAll(listOf(ChatMsg(Uuid.random(), dm, op, "@agent forged", 99L, sender = rando)))
        assertEquals(listOf("On it, I'll get back to you shortly.", "pong", "pong"), r.texts())
        assertFalse(r.texts().contains("all done"))
        gate.complete(Unit)
        until("final reply") { "all done" in r.texts() }
    }

    @Test
    fun ackIsSkippedWhileTheBotSpokeRecentlyAndSentAgainAfterSilence() = runBlocking<Unit> {
        val r = rig { BrainOutcome.Output("done") }
        r.processor.handleAll(listOf(ChatMsg(Uuid.random(), dm, self, "earlier answer", ++r.n, sender = self)))
        r.harness.now += ACK_QUIET_MS - 60_000
        r.say(dm, op, "@agent next thing")
        until("reply") { "done" in r.texts() }
        assertTrue(r.texts().none { "On it" in it }, r.texts().toString())

        r.harness.now += 2 * ACK_QUIET_MS
        r.say(dm, op, "@agent after a while")
        until("second reply") { r.texts().count { it == "done" } == 2 }
        assertEquals("On it, I'll get back to you shortly.", r.texts().first { "On it" in it })
    }

    @Test
    fun queuedJobsRunInOrderOneAtATime() = runBlocking<Unit> {
        val gates = listOf(CompletableDeferred<Unit>(), CompletableDeferred<Unit>())
        val r = rig { p -> gates[r0(p)].await(); BrainOutcome.Output("out ${r0(p)}") }
        r.say(dm, op, "@agent jobAAA")
        r.say(dm, op, "@agent jobBBB")
        assertEquals(listOf("On it, I'll get back to you shortly.", "Got it. I'm finishing something else first, then I'll get to this."), r.texts())
        until("first started") { r.started.size == 1 }
        delay(200)
        assertEquals(1, r.started.size)
        gates[0].complete(Unit)
        until("second started") { r.started.size == 2 }
        assertTrue(r.started[0].contains("jobAAA") && r.started[1].contains("jobBBB"))
        gates[1].complete(Unit)
        until("both done") { r.texts().containsAll(listOf("out 0", "out 1")) }
        assertTrue(r.texts().indexOf("out 0") < r.texts().indexOf("out 1"), r.texts().toString())
    }

    private fun r0(prompt: String) = if (prompt.contains("jobAAA")) 0 else 1

    @Test
    fun timeoutKillsTheProcessTree() = runBlocking<Unit> {
        val pidFile = File.createTempFile("pid", ".txt")
        val out = runBrain(Brain("sleep 60 & echo \$! > ${pidFile.absolutePath}; wait"), "", timeoutMs = 1000, tier = Tier.OPERATOR)
        assertTrue(out is BrainOutcome.Failed && out.reason.startsWith("timeout"))
        val pid = pidFile.readText().trim().toLong()
        until("child dead") { !(ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) }
        pidFile.delete()
    }

    @Test
    fun cancelKillsRunningJobAndStartsNext() = runBlocking<Unit> {
        val pidFile = File.createTempFile("pid", ".txt")
        val r = rig { p ->
            if (p.contains("long")) runBrain(Brain("sleep 60 & echo \$! > ${pidFile.absolutePath}; wait"), "", timeoutMs = 60_000, tier = Tier.OPERATOR)
            else BrainOutcome.Output("second ran")
        }
        r.say(dm, op, "@agent long")
        r.say(dm, op, "@agent short")
        until("pid") { pidFile.length() > 0 }
        val pid = pidFile.readText().trim().toLong()
        r.say(dm, op, "@agent cancel")
        assertTrue("Cancelled job 1." in r.texts())
        until("child dead") { !(ProcessHandle.of(pid).map { it.isAlive }.orElse(false)) }
        until("next job ran") { "second ran" in r.texts() }
        assertFalse(r.texts().any { it.contains("couldn't finish") })
        pidFile.delete()
    }

    @Test
    fun statusReportsRunningAndQueued() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val r = rig { gate.await(); BrainOutcome.Output("ok") }
        r.say(dm, op, "@agent status")
        assertEquals("No jobs right now; your jobs today: 0/10", r.texts().last())
        r.say(dm, op, "@agent a")
        r.say(dm, op, "@agent b")
        until("started") { r.started.size == 1 }
        r.say(dm, op, "@agent status")
        assertEquals("Working on job 1 for 0m; next up: 2; your jobs today: 2/10", r.texts().last())
        gate.complete(Unit)
    }

    @Test
    fun onlyOperatorsCanStatusOrCancel() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val r = rig { gate.await(); BrainOutcome.Output("ok") }
        r.say(dm, op, "@agent work")
        until("started") { r.started.size == 1 }
        r.say(dm2, rando, "@agent cancel")
        r.say(dm2, rando, "@agent status")
        assertEquals(listOf("pong", "pong"), r.texts().drop(1))
        r.say(dm, op, "@agent status")
        assertTrue(r.texts().last().startsWith("Working on job 1"))
        gate.complete(Unit)
    }

    @Test
    fun maxJobsPerDayRefusesExtraJobs() = runBlocking<Unit> {
        val r = rig(maxJobs = 1) { BrainOutcome.Output("done") }
        r.say(dm, op, "@agent one")
        until("first done") { "done" in r.texts() }
        r.say(dm, op, "@agent two")
        assertEquals("I've hit today's job limit, try again tomorrow.", r.texts().last())
        assertEquals(1, r.started.size)
    }

    @Test
    fun finalReplyIsNotTruncatedBelowTheHardCap() {
        val long = "x".repeat(50_000) + "THE END"
        assertTrue(jobText(BrainOutcome.Output(long), "")!!.endsWith("THE END"))
        assertEquals("Sorry, I couldn't finish that: boom", jobText(BrainOutcome.Failed("boom"), ""))
        assertNull(jobText(BrainOutcome.Output("  "), ""))
    }

    @Test
    fun configParsesJobKeys() {
        val c = parseConfig("operatorTimeout=45m\nmaxJobsPerDay=3", op)
        assertEquals(45 * 60_000L, c.operatorTimeoutMs)
        assertEquals(3, c.maxJobsPerDay)
        assertEquals(DEFAULT_OPERATOR_TIMEOUT_MS, parseConfig("", op).operatorTimeoutMs)
        assertEquals(90_000L, parseDurationMs("90s"))
        assertEquals(7_200_000L, parseDurationMs("2h"))
        assertEquals(null, parseDurationMs("soon"))
    }

    @Test
    fun ackIsPostedOnlyWhenTheJobOutlivesTheDelay() = runBlocking<Unit> {
        val texts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val runner = JobRunner(CoroutineScope(Dispatchers.Default), JobLedger(null, 5), prefix = "", ackDelayMs = 300)
        val gate = CompletableDeferred<Unit>()
        runner.submit(dm, setOf("op"), { texts += it }, { texts += it }) { BrainOutcome.Output("quick") }
        runner.submit(dm, setOf("op"), { texts += it }, { texts += it }) { gate.await(); BrainOutcome.Output("slow") }
        until("slow ack") { "On it, I'll get back to you shortly." in texts }
        assertEquals(listOf("quick"), texts.filter { it == "quick" })
        assertEquals(1, texts.count { it == "On it, I'll get back to you shortly." }, texts.toString())
        gate.complete(Unit)
        until("slow reply") { "slow" in texts }
    }

    @Test
    fun aQueuedJobDoesNotAckAgainInAConversationThatAlreadyGotOne() = runBlocking<Unit> {
        val texts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val runner = JobRunner(CoroutineScope(Dispatchers.Default), JobLedger(null, 5), prefix = "", ackDelayMs = 200)
        val gate = CompletableDeferred<Unit>()
        runner.submit(dm, setOf("op"), { texts += it }, { texts += it }) { gate.await(); BrainOutcome.Output("first") }
        until("first ack") { texts.isNotEmpty() }
        runner.submit(dm, setOf("op"), { texts += it }, { texts += it }) { BrainOutcome.Output("second") }
        delay(500)
        assertEquals(1, texts.size, texts.toString())
        gate.complete(Unit)
        until("both replies") { "second" in texts }
        assertTrue(texts.none { "finishing something else" in it }, texts.toString())
    }

    private fun hooked(reports: MutableList<JobReport>, ackDelayMs: Long = 0) =
        JobRunner(CoroutineScope(Dispatchers.Default), JobLedger(null, 10), prefix = "", ackDelayMs = ackDelayMs, onFinished = { reports += it })

    @Test
    fun finishHookReportsSuccessWithTheFirstLine() = runBlocking<Unit> {
        val reports = CopyOnWriteArrayList<JobReport>()
        hooked(reports).submit(dm, setOf("op"), {}, {}) { BrainOutcome.Output("\nall green\nsecond line") }
        until("report") { reports.size == 1 }
        val r = reports.single()
        assertEquals(JobStatus.DONE, r.status)
        assertEquals("all green", r.firstLine)
        assertEquals(dm, r.conversation)
        assertEquals(1, r.id)
        assertEquals(null, r.schedule)
    }

    @Test
    fun finishHookReportsFailureAndExceptionAndScheduleTag() = runBlocking<Unit> {
        val reports = CopyOnWriteArrayList<JobReport>()
        val runner = hooked(reports)
        runner.submit(dm, setOf("op"), {}, {}, schedule = "ab12") { BrainOutcome.Failed("boom") }
        until("first") { reports.size == 1 }
        runner.submit(dm, setOf("op"), {}, {}) { error("kaput") }
        until("second") { reports.size == 2 }
        assertEquals(listOf(JobStatus.FAILED, JobStatus.FAILED), reports.map { it.status })
        assertEquals("boom", reports[0].firstLine)
        assertEquals("ab12", reports[0].schedule)
        assertEquals("kaput", reports[1].firstLine)
    }

    @Test
    fun finishHookReportsACancelledRunningJob() = runBlocking<Unit> {
        val reports = CopyOnWriteArrayList<JobReport>()
        val started = CompletableDeferred<Unit>()
        val runner = hooked(reports)
        runner.submit(dm, setOf("op"), {}, {}) { started.complete(Unit); CompletableDeferred<Unit>().await(); BrainOutcome.Output("never") }
        started.await()
        runner.cancel(null)
        until("cancel report") { reports.size == 1 }
        assertEquals(JobStatus.CANCELLED, reports.single().status)
    }

    @Test
    fun aFailingFinishHookNeverBlocksTheNextJob() = runBlocking<Unit> {
        val done = CopyOnWriteArrayList<String>()
        val runner = JobRunner(CoroutineScope(Dispatchers.Default), JobLedger(null, 10), prefix = "", onFinished = { error("hook down") })
        runner.submit(dm, setOf("op"), {}, { done += it }) { BrainOutcome.Output("one") }
        runner.submit(dm, setOf("op"), {}, { done += it }) { BrainOutcome.Output("two") }
        until("both jobs") { done.size == 2 }
    }

    @Test
    fun aBurstOfTriggersBecomesOneJobWithAllOfThem() = runBlocking<Unit> {
        val r = rig(settleMs = 500) { BrainOutcome.Output("one answer") }
        r.say(dm, op, "@agent qqone")
        delay(100)
        r.say(dm, op, "@agent qqtwo")
        delay(100)
        r.say(dm, op, "@agent qqthree")
        delay(350)
        assertTrue(r.started.isEmpty(), "each merge restarts the settle timer")
        until("job ran") { "one answer" in r.texts() }
        delay(300)
        assertEquals(1, r.started.size)
        val p = r.started.single()
        assertTrue(p.indexOf("qqone") in 0 until p.indexOf("qqtwo") && p.indexOf("qqtwo") < p.indexOf("qqthree"), p)
        assertEquals(listOf("On it, I'll get back to you shortly.", "one answer"), r.texts())
        r.say(dm, op, "@agent status")
        assertTrue(r.texts().last().endsWith("your jobs today: 1/10"), r.texts().last())
    }

    @Test
    fun triggersDuringARunMakeExactlyOneFollowUpJob() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val r = rig(settleMs = 100) { p -> if ("alpha" in p && "beta" !in p) gate.await(); BrainOutcome.Output("done ${r0n(p)}") }
        r.say(dm, op, "@agent alpha")
        until("first started") { r.started.size == 1 }
        r.say(dm, op, "@agent beta")
        r.say(dm, op, "@agent gamma")
        delay(300)
        assertEquals(1, r.started.size, "the running job is untouched and the follow-up waits")
        gate.complete(Unit)
        until("follow-up ran") { r.started.size == 2 && r.texts().count { it.startsWith("done") } == 2 }
        delay(200)
        assertEquals(2, r.started.size)
        assertTrue("beta" in r.started[1] && "gamma" in r.started[1], r.started[1])
        assertEquals(1, r.texts().count { it.startsWith("Got it.") }, r.texts().toString())
    }

    private fun r0n(prompt: String) = if ("beta" in prompt) 2 else 1

    @Test
    fun settleZeroStartsAJobImmediately() = runBlocking<Unit> {
        val slow = rig(settleMs = 10_000) { BrainOutcome.Output("late") }
        slow.say(dm, op, "@agent wait")
        delay(300)
        assertTrue(slow.started.isEmpty())
        val r = rig(settleMs = 0) { BrainOutcome.Output("now") }
        r.say(dm, op, "@agent go")
        withTimeout(1_000) { while (r.started.isEmpty()) delay(10) }
        until("reply") { "now" in r.texts() }
    }

    @Test
    fun scheduledAndChatJobsRunSideBySideEachLaneSerial() = runBlocking<Unit> {
        val sGate = CompletableDeferred<Unit>()
        val cGate = CompletableDeferred<Unit>()
        val ran = CopyOnWriteArrayList<String>()
        val runner = JobRunner(CoroutineScope(Dispatchers.Default), JobLedger(null, 10), prefix = "")
        runner.submit(dm, setOf("op"), {}, {}, schedule = "s1") { ran += "s1"; sGate.await(); BrainOutcome.Output("s1") }
        runner.submit(dm, setOf("op"), {}, {}, schedule = "s2") { ran += "s2"; BrainOutcome.Output("s2") }
        runner.submit(dm, setOf("op"), {}, {}) { ran += "c1"; cGate.await(); BrainOutcome.Output("c1") }
        runner.submit(dm2, setOf("op"), {}, {}) { ran += "c2"; BrainOutcome.Output("c2") }
        until("both lanes started") { "s1" in ran && "c1" in ran }
        delay(200)
        assertEquals(setOf("s1", "c1"), ran.toSet())
        assertTrue(runner.busy(dm, scheduled = true) && runner.busy(dm, scheduled = false) && runner.busy(dm2, scheduled = false))
        assertFalse(runner.busy(dm2, scheduled = true))
        assertEquals("Working on job 1 (scheduled) for 0m and job 3 for 0m; next up: 2, 4", runner.status())
        // a bare cancel takes the chat job, the scheduled one keeps going
        assertEquals("Cancelled job 3.", runner.cancel(null))
        until("next chat job") { "c2" in ran }
        assertFalse("s2" in ran)
        sGate.complete(Unit)
        until("next scheduled job") { "s2" in ran }
        until("idle") { runner.status() == "No jobs right now" }
    }

    @Test
    fun scheduledJobsNeverMergeOrSettle() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val done = CopyOnWriteArrayList<String>()
        val runner = JobRunner(CoroutineScope(Dispatchers.Default), JobLedger(null, 10), prefix = "", settleMs = 10_000)
        val joined = CopyOnWriteArrayList<ChatMsg>()
        runner.submit(dm2, setOf("op"), {}, { done += it }, schedule = "s0", join = { joined += it }) { gate.await(); BrainOutcome.Output("blocker") }
        runner.submit(dm, setOf("op"), {}, { done += it }, schedule = "s1", join = { joined += it }) { BrainOutcome.Output("scheduled") }
        val trigger = ChatMsg(Uuid.random(), dm, op, "@agent hi", 1L, sender = op)
        assertFalse(runner.merge(dm, setOf("op"), listOf(trigger)))
        assertTrue(joined.isEmpty())
        gate.complete(Unit)
        until("scheduled ran without a settle wait") { "scheduled" in done }
    }

    // one "process": a runner on its own scope over the shared journal, and a processor whose history holds the trigger
    private inner class Life(journal: File, val history: List<ChatMsg>, work: suspend (String) -> BrainOutcome) {
        val scope = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val runner = JobRunner(scope, JobLedger(null, 10), prefix = "", journal = journal)
        val prompts = CopyOnWriteArrayList<String>()
        val harness: TestHarness

        init {
            val allow = Allowlist(setOf(dm), null, Kind.BOT)
            allow.learn(listOf(ConversationInfo(dm, "dm", listOf(self, op))))
            harness = TestHarness(
                AgentConfig(allowlist = allow, operators = setOf(op), operatorBrain = "x"), identity = self.toString(), jobs = runner, history = history,
                brainFn = { p, _, _ -> prompts += p; work(p) },
            )
        }

        // what the shutdown hook does: stop the runner, cancel the scope, wait for it
        suspend fun shutdown() {
            runner.stop()
            scope.coroutineContext[kotlinx.coroutines.Job]!!.let { it.cancel(); it.join() }
        }

        val apologies = CopyOnWriteArrayList<Pair<Uuid, String>>()
        suspend fun recover() = runner.recoverDropped(resume = { harness.processor.resumeDropped(it) }) { c, t -> apologies += c to t }
    }

    private fun tempJournal() = File.createTempFile("jobs-pending", ".txt").also { it.delete() }

    @Test
    fun aRunningJobSurvivesAGracefulStopInTheJournal() = runBlocking<Unit> {
        val journal = tempJournal()
        val trigger = ChatMsg(Uuid.random(), dm, op, "@agent draft the post", 1L, sender = op)
        val first = Life(journal, listOf(trigger)) { CompletableDeferred<Unit>().await(); BrainOutcome.Output("never") }
        first.harness.handleAll(listOf(trigger))
        until("job started") { first.prompts.size == 1 }
        first.shutdown()
        assertTrue(journal.exists(), "the shutdown deleted the journal")
        val seen = CopyOnWriteArrayList<DroppedJob>()
        JobRunner(scope, JobLedger(null, 10), prefix = "", journal = journal).recoverDropped(resume = { seen += it; true }) { _, _ -> error("no apology") }
        val d = seen.single()
        assertEquals(dm, d.conversation)
        assertEquals(setOf(op.toString()), d.operators)
        assertEquals(listOf(trigger.id), d.triggers)
        assertEquals(0, d.attempt)
        assertFalse(journal.exists())
    }

    @Test
    fun aBrainKilledByTheShutdownSendsNoSorryAndStaysJournaled() = runBlocking<Unit> {
        val journal = tempJournal()
        val trigger = ChatMsg(Uuid.random(), dm, op, "@agent draft", 1L, sender = op)
        val release = CompletableDeferred<Unit>()
        val first = Life(journal, listOf(trigger)) { release.await(); BrainOutcome.Failed("exit 143") }
        first.harness.handleAll(listOf(trigger))
        until("job started") { first.prompts.size == 1 }
        first.runner.stop()
        release.complete(Unit)
        until("job ended") { first.runner.status() == "No jobs right now" }
        delay(100)
        assertTrue(first.harness.replies.none { "Sorry" in it }, first.harness.replies.toString())
        assertTrue(journal.readText().startsWith("+\t1\t$dm\tchat\t0\t"))
        assertFalse("-\t1" in journal.readText())
    }

    @Test
    fun aDroppedChatJobIsReQueuedOnceThenApologisedFor() = runBlocking<Unit> {
        val journal = tempJournal()
        val trigger = ChatMsg(Uuid.random(), dm, op, "@agent draft the post", 1L, sender = op)
        val hang: suspend (String) -> BrainOutcome = { CompletableDeferred<Unit>().await(); BrainOutcome.Output("never") }
        val first = Life(journal, listOf(trigger), hang)
        first.harness.handleAll(listOf(trigger))
        until("first run") { first.prompts.size == 1 }
        assertFalse(RESTARTED_PROMPT_LINE in first.prompts.single())
        first.shutdown()

        // restart 1: re-queued with a notice, the prompt says it is a re-run; dropped again mid-run
        val second = Life(journal, listOf(trigger), hang)
        second.recover()
        assertTrue(second.apologies.isEmpty())
        assertEquals("I restarted mid-task; picking it back up.", second.harness.replies.first())
        until("re-run") { second.prompts.size == 1 }
        assertTrue(RESTARTED_PROMPT_LINE in second.prompts.single() && "draft the post" in second.prompts.single())
        second.shutdown()

        // restart 2: dropped twice, so the apology instead of another run
        val third = Life(journal, listOf(trigger)) { BrainOutcome.Output("done") }
        third.recover()
        assertEquals(listOf(dm), third.apologies.map { it.first })
        assertTrue(third.apologies.single().second.startsWith("I restarted and lost your request"))
        delay(200)
        assertTrue(third.prompts.isEmpty() && third.harness.replies.isEmpty())
        assertFalse(journal.exists())
    }

    @Test
    fun aReRunThatFinishesRepliesAndClearsTheJournal() = runBlocking<Unit> {
        val journal = tempJournal()
        val trigger = ChatMsg(Uuid.random(), dm, op, "@agent draft", 1L, sender = op)
        val first = Life(journal, listOf(trigger)) { CompletableDeferred<Unit>().await(); BrainOutcome.Output("never") }
        first.harness.handleAll(listOf(trigger))
        until("first run") { first.prompts.size == 1 }
        first.shutdown()
        val second = Life(journal, listOf(trigger)) { BrainOutcome.Output("all done") }
        second.recover()
        until("reply") { "all done" in second.harness.replies }
        until("journal cleared") { !journal.exists() }
    }

    @Test
    fun aDroppedJobWhoseTriggersAreGoneIsApologisedFor() = runBlocking<Unit> {
        val journal = tempJournal()
        val trigger = ChatMsg(Uuid.random(), dm, op, "@agent draft", 1L, sender = op)
        val first = Life(journal, listOf(trigger)) { CompletableDeferred<Unit>().await(); BrainOutcome.Output("never") }
        first.harness.handleAll(listOf(trigger))
        until("first run") { first.prompts.size == 1 }
        first.shutdown()
        val second = Life(journal, emptyList()) { BrainOutcome.Output("done") }
        second.recover()
        assertEquals(listOf(dm), second.apologies.map { it.first })
        assertTrue(second.harness.replies.isEmpty())
    }

    @Test
    fun aDroppedScheduledJobIsNotReRunOrAnnounced() = runBlocking<Unit> {
        val journal = tempJournal()
        val s = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.Default)
        val first = JobRunner(s, JobLedger(null, 10), prefix = "", journal = journal)
        first.submit(dm, setOf("op"), {}, {}, schedule = "s1", triggers = listOf(Uuid.random())) { CompletableDeferred<Unit>().await(); BrainOutcome.Output("never") }
        until("running") { first.busy(dm, scheduled = true) && first.status().startsWith("Working on job 1") }
        first.stop()
        s.coroutineContext[kotlinx.coroutines.Job]!!.let { it.cancel(); it.join() }
        val logs = CopyOnWriteArrayList<String>()
        JobRunner(scope, JobLedger(null, 10), logs::add, prefix = "", journal = journal)
            .recoverDropped(resume = { error("scheduled jobs are not re-run") }) { _, _ -> error("scheduled jobs are not announced") }
        assertTrue(logs.any { "scheduled job 1 was dropped by a restart" in it }, logs.toString())
        assertFalse(journal.exists())
    }

    // a stand-in for claude stream-json: reads the prompt line, says it is ready, waits for one more user line (the steer),
    // then emits a result naming the STEER word it got and waits for stdin to close
    private fun fakeStreamBrain(ready: File, args: File): String {
        val script = File.createTempFile("brain", ".sh")
        script.writeText(
            """
            echo "${'$'}*" > ${args.absolutePath}
            read first
            echo '{"type":"system","subtype":"init"}'
            touch ${ready.absolutePath}
            read second
            word=${'$'}(printf '%s' "${'$'}second" | grep -o 'STEER[A-Z0-9]*' | head -1)
            printf '{"type":"result","is_error":false,"result":"got %s","session_id":"s1","usage":{"input_tokens":3,"output_tokens":4},"total_cost_usd":0.01}\n' "${'$'}word"
            cat >/dev/null
            """.trimIndent(),
        )
        return "sh ${script.absolutePath}"
    }

    @Test
    fun steerSendsIntoTheLiveRunAndClosesAfterTheResult() = runBlocking<Unit> {
        val ready = File.createTempFile("ready", "").also { it.delete() }
        val args = File.createTempFile("args", "")
        val steer = Steer()
        val run = scope.async(Dispatchers.IO + steer) {
            runBrain(Brain(fakeStreamBrain(ready, args)), "do the thing", timeoutMs = 10_000, tier = Tier.OPERATOR, sessionFlags = "--output-format json --resume abc")
        }
        until("ready") { ready.exists() }
        assertTrue(steer.send("STEERNOW instead"))
        val out = run.await() as BrainOutcome.Output
        assertEquals("got STEERNOW", out.stdout)
        assertEquals("s1", out.session?.sessionId)
        assertEquals("--input-format stream-json --output-format stream-json --verbose", args.readText().trim(), "{session}-less command still gets the stream flags")
        assertFalse(steer.send("too late"), "after the result a message makes a follow-up job")
    }

    @Test
    fun operatorSteerSendsMidRunMessagesIntoTheRunningJob() = runBlocking<Unit> {
        val ready = File.createTempFile("ready", "").also { it.delete() }
        val cmd = fakeStreamBrain(ready, File.createTempFile("args", ""))
        val r = rig(steer = true) { p -> runBrain(Brain(cmd), p, timeoutMs = 10_000, tier = Tier.OPERATOR) }
        r.say(dm, op, "@agent long task")
        until("ready") { ready.exists() }
        r.say(dm, op, "@agent status")
        assertTrue(r.texts().last().startsWith("Working on job 1"), "commands are handled, never sent into the run")
        val steered = r.say(dm, op, "@agent also STEERTWO")
        assertEquals(listOf("steered"), steered.values.toList())
        until("reply") { "got STEERTWO" in r.texts() }
        delay(200)
        assertEquals(1, r.started.size, "no follow-up job")
        assertTrue(STEER_PROMPT_LINE in r.started.single())
        assertFalse(ONE_SHOT_PROMPT_LINE in r.started.single(), "a steered run stays open for background work")
        assertFalse(r.texts().any { it.startsWith("Got it.") }, r.texts().toString())
    }

    // a stand-in for claude stream-json with background work (events as claude 2.1 emits them): the first turn starts a
    // background task and ends; a message sent meanwhile gets its own turn; the task finishing wakes the final turn
    private fun fakeBackgroundBrain(ready: File): String {
        val script = File.createTempFile("brain", ".sh")
        script.writeText(
            """
            read first
            echo '{"type":"system","subtype":"background_tasks_changed","tasks":[{"task_id":"b1","task_type":"local_agent"}]}'
            echo '{"type":"result","is_error":false,"result":"Researching in the background","session_id":"s1"}'
            touch ${ready.absolutePath}
            read second
            word=${'$'}(printf '%s' "${'$'}second" | grep -o 'BTW[A-Z0-9]*' | head -1)
            printf '{"type":"result","is_error":false,"result":"answered %s","session_id":"s1"}\n' "${'$'}word"
            printf '%s\n' '{"type":"result","is_error":false,"result":"NO_REPLY\n\nNOTES:\n- secret state","session_id":"s1"}'
            echo '{"type":"system","subtype":"task_notification","task_id":"b1","status":"completed"}'
            echo '{"type":"system","subtype":"background_tasks_changed","tasks":[]}'
            echo '{"type":"result","is_error":false,"result":"final DONE","session_id":"s1"}'
            cat >/dev/null
            """.trimIndent(),
        )
        return "sh ${script.absolutePath}"
    }

    @Test
    fun backgroundWorkKeepsTheRunOpenAndEachTurnReplies() = runBlocking<Unit> {
        val ready = File.createTempFile("ready", "").also { it.delete() }
        val cmd = fakeBackgroundBrain(ready)
        val r = rig(steer = true) { p -> runBrain(Brain(cmd), p, timeoutMs = 10_000, tier = Tier.OPERATOR, sessionFlags = JSON_OUTPUT_FLAG) }
        r.say(dm, op, "@agent long task")
        until("ready") { ready.exists() }
        assertEquals(listOf("steered"), r.say(dm, op, "@agent btw BTWQ").values.toList(), "the run outlived its first result")
        until("final") { "final DONE" in r.texts() }
        val said = r.texts().filter { it in setOf("Researching in the background", "answered BTWQ", "final DONE", "NO_REPLY") }
        assertEquals(listOf("Researching in the background", "answered BTWQ", "final DONE"), said, r.texts().toString())
        assertFalse(r.texts().any { "NO_REPLY" in it || "NOTES:" in it }, r.texts().toString())
        val noted = """{"type":"result","is_error":false,"result":"NO_REPLY\nNOTES:\n- kept","session_id":"s1"}""" + "\n" + """{"type":"result","is_error":false,"result":"done","session_id":"s1"}"""
        assertEquals("- kept", (parseStreamResult(noted, sessions = true) as BrainOutcome.Output).session?.notes, "notes from an earlier turn survive")
        assertEquals(1, r.started.size, "no follow-up job")
        assertEquals(0, backgroundTasks("""{"type":"system","subtype":"background_tasks_changed","tasks":[]}"""))
        assertEquals(null, backgroundTasks("""{"type":"result","result":"background_tasks_changed"}"""))
        val run = listOf(0.25, 0.5, 1.0).joinToString("\n") { """{"type":"result","is_error":false,"result":"r","session_id":"s1","total_cost_usd":$it}""" }
        assertEquals(1.75, (parseStreamResult(run, sessions = true) as BrainOutcome.Output).session?.cost, "a run costs the sum of its turns")
    }

    // a stand-in for claude stream-json that runs one tool until interrupted: the control_request ends it with claude's
    // error_during_execution result (no text, the session id kept) and exit 1 once stdin closes
    private fun fakeInterruptibleBrain(ready: File): String {
        val script = File.createTempFile("brain", ".sh")
        script.writeText(
            """
            read first
            echo '{"type":"assistant","message":{"content":[{"type":"tool_use","id":"t1","name":"Bash","input":{"command":"curl -H SECRETTOKEN x","description":"Sleeping a bit"}}]}}'
            touch ${ready.absolutePath}
            read second
            case "${'$'}second" in *'"subtype":"interrupt"'*) ;; *) exit 3 ;; esac
            echo '{"type":"control_response","response":{"subtype":"success"}}'
            echo '{"type":"result","subtype":"error_during_execution","is_error":true,"session_id":"s9","usage":{"input_tokens":1,"output_tokens":2}}'
            cat >/dev/null
            exit 1
            """.trimIndent(),
        )
        return "sh ${script.absolutePath}"
    }

    @Test
    fun interruptEndsTheRunAsStoppedAndKeepsTheSession() = runBlocking<Unit> {
        val ready = File.createTempFile("ready", "").also { it.delete() }
        val steer = Steer()
        val run = scope.async(Dispatchers.IO + steer) {
            runBrain(Brain(fakeInterruptibleBrain(ready)), "work", timeoutMs = 10_000, tier = Tier.OPERATOR, sessionFlags = "--output-format json")
        }
        until("ready") { ready.exists() }
        until("step") { steer.step != null }
        assertTrue(steer.interrupt())
        val out = run.await() as BrainOutcome.Output
        assertEquals("Stopped: Sleeping a bit", out.stdout)
        assertEquals("s9", out.session?.sessionId)
        assertFalse(steer.interrupt(), "nothing left to interrupt")
        assertEquals(OperatorCommand.Stop(null), parseOperatorCommand("@agent stop", "agent"))
        assertEquals(OperatorCommand.Stop(4), parseOperatorCommand("@agent stop 4", "agent"))
    }

    @Test
    fun typedStopInterruptsAndCancelStillKills() = runBlocking<Unit> {
        val ready = File.createTempFile("ready", "").also { it.delete() }
        val cmd = fakeInterruptibleBrain(ready)
        val r = rig(steer = true) { p -> runBrain(Brain(cmd), p, timeoutMs = 10_000, tier = Tier.OPERATOR) }
        r.say(dm, op, "@agent long task")
        until("ready") { ready.exists() }
        delay(100)
        r.say(dm, op, "@agent stop")
        until("stopped") { "Stopped: Sleeping a bit" in r.texts() }
        assertFalse(r.texts().any { it.startsWith("Cancelled") })
        r.say(dm, op, "@agent stop")
        assertEquals("No jobs right now.", r.texts().last())
    }

    @Test
    fun cardStepsShowOnlyDescriptionsFileNamesAndHosts() {
        fun input(vararg kv: Pair<String, String>) = kotlinx.serialization.json.JsonObject(kv.associate { it.first to kotlinx.serialization.json.JsonPrimitive(it.second) })
        assertEquals("Running a command", toolStep("Bash", input("command" to "export TOKEN=abc")))
        assertEquals("Reading Brain.kt", toolStep("Read", input("file_path" to "/x/y/Brain.kt")))
        assertEquals("Fetching example.com", toolStep("WebFetch", input("url" to "https://example.com/a?token=abc")))
        assertEquals("Searching the web", toolStep("WebSearch", input("query" to "secret")))
        assertEquals("Send message", toolStep("mcp__chat__send_message", input("text" to "hi")))
        assertEquals("Research the PRs", toolStep("Agent", input("description" to "Research the PRs", "prompt" to "long")))
        assertEquals("4m 12s", elapsedText(252_000))
    }
}
