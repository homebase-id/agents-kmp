package id.homebase.agent

import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

const val JOB_ACK_DELAY_MS = 120_000L

// the late ack is skipped when the bot posted in the conversation this recently: the owner can see it is engaged
const val ACK_QUIET_MS = 5 * 60_000L

enum class JobStatus { DONE, FAILED, CANCELLED }

// a job a restart dropped (journal), with what a re-run needs: the prompt is rebuilt from history, so trigger ids suffice
class DroppedJob(val id: Int, val conversation: Uuid, val operators: Set<String>, val triggers: List<Uuid>, val attempt: Int, val scheduled: Boolean)

class JobReport(val id: Int, val conversation: Uuid, val status: JobStatus, val durationMs: Long, val firstLine: String, val schedule: String? = null)

class JobRunner(
    private val scope: CoroutineScope,
    private val ledger: JobLedger,
    private val log: (String) -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    private val prefix: String = BOT_PREFIX,
    private val journal: File? = null,
    private val ackDelayMs: Long = 0,
    private val onFinished: (suspend (JobReport) -> Unit)? = null,
    // a job that takes joins waits this long after its last trigger before it may start
    private val settleMs: Long = 0,
    // dailyCostCap: new jobs are refused once today's spend reaches the cap
    val spend: SpendLedger? = null,
) {
    private class Job(val id: Int, val conversation: Uuid, val operators: Set<String>, val work: suspend () -> BrainOutcome, val deliver: suspend (String) -> Unit, val schedule: String?, val join: ((List<ChatMsg>) -> Unit)?, val steer: Steer?) {
        var ready = false
        // ended by the shutdown, not by finishing: its journal line stays so the next start can recover it
        var dropped = false
        var settleTimer: kotlinx.coroutines.Job? = null
        @Volatile var userCancelled = false
        var startedAt = 0L
        var coroutine: kotlinx.coroutines.Job? = null
        var ackTimer: kotlinx.coroutines.Job? = null
        var acked = false
        // two lanes: scheduled jobs run beside chat jobs, so a long scheduled run never holds up chat; each lane is serial
        val scheduled get() = schedule != null
    }

    private val lock = Any()
    private val queue = ArrayDeque<Job>()
    private val running = HashMap<Boolean, Job>()
    private var nextId = 1
    @Volatile private var stopping = false
    // a dropped job's line is in the journal, so it must not be deleted when the runner goes idle
    private var kept = false

    // the process is shutting down: jobs that end from here on without a result stay in the journal
    fun stop() { stopping = true }

    suspend fun submit(
        conversation: Uuid,
        operators: Set<String>,
        announce: suspend (String) -> Unit,
        deliver: suspend (String) -> Unit,
        schedule: String? = null,
        join: ((List<ChatMsg>) -> Unit)? = null,
        // the "On it" / "Got it" holding message; defaults to announce (refusals always go through announce)
        holding: (suspend (String) -> Unit)? = null,
        // the trigger message ids and how many restarts already dropped this request (a re-run was charged the first time)
        triggers: List<Uuid> = emptyList(),
        attempt: Int = 0,
        // the run's open stdin (operatorSteer): while it runs, later triggers are sent into it instead of making a follow-up job
        steer: Steer? = null,
        work: suspend () -> BrainOutcome,
    ): String {
        if (attempt == 0 && spend?.capped() == true) {
            val refusal = tagged(prefix, "I've hit today's spend cap (${usd(spend.cap!!)}), try again after midnight.")
            announce(refusal)
            return refusal
        }
        val accepted = synchronized(lock) {
            if (attempt == 0 && !operators.all(ledger::allows)) {
                null
            } else {
                if (attempt == 0) operators.forEach(ledger::record)
                val job = Job(nextId++, conversation, operators, work, deliver, schedule, join.takeIf { schedule == null }, steer.takeIf { schedule == null })
                val ahead = queue.lastOrNull { it.scheduled == job.scheduled } ?: running[job.scheduled]
                queue.addLast(job)
                journal?.appendText("+\t${job.id}\t$conversation\t${if (schedule != null) "scheduled" else "chat"}\t$attempt\t${operators.joinToString(",")}\t${triggers.joinToString(",")}\n")
                job to ahead?.id
            }
        }
        if (accepted == null) {
            val refusal = tagged(prefix, "I've hit today's job limit, try again tomorrow.")
            announce(refusal)
            return refusal
        }
        val (job, aheadId) = accepted
        val ack = ackText(aheadId)
        postAck(job, ack, holding ?: announce)
        log("$conversation job ${job.id} accepted")
        return ack
    }

    private fun ackText(aheadId: Int?) =
        tagged(prefix, if (aheadId == null) "On it, I'll get back to you shortly." else "Got it. I'm finishing something else first, then I'll get to this.")

    private suspend fun postAck(job: Job, ack: String, announce: suspend (String) -> Unit) {
        if (ackDelayMs <= 0) {
            try {
                announce(ack)
            } finally {
                release(job)
            }
            return
        }
        // Quick jobs answer without an ack; only a slow or queued job says so.
        job.ackTimer = scope.launch {
            delay(ackDelayMs)
            val late = synchronized(lock) {
                // one holding message per conversation: a job there that already said so covers this one too
                val covered = (running.values + queue).any { it !== job && it.conversation == job.conversation && it.acked }
                when {
                    covered -> null
                    running[job.scheduled] === job -> ackText(null)
                    job in queue -> ackText(running[job.scheduled]?.id ?: queue.first { it.scheduled == job.scheduled }.id.takeIf { it != job.id })
                    else -> null
                }?.also { job.acked = true }
            }
            late?.let { announce(it) }
        }
        release(job)
    }

    private fun release(job: Job) = synchronized(lock) { settle(job) }

    // under lock: ready now, or after settleMs of quiet for a job that takes joins
    private fun settle(job: Job) {
        job.settleTimer?.cancel()
        if (settleMs <= 0 || job.join == null) {
            job.ready = true
            startNext()
            return
        }
        job.ready = false
        job.settleTimer = scope.launch {
            delay(settleMs)
            synchronized(lock) { if (job in queue) { job.ready = true; startNext() } }
        }
    }

    // triggers join a job that is still waiting (not running) for the same conversation and operators: no new job, ack or charge
    fun merge(conversation: Uuid, operators: Set<String>, triggers: List<ChatMsg>): Boolean = synchronized(lock) {
        val job = queue.lastOrNull { it.join != null && it.conversation == conversation && it.operators == operators } ?: return false
        job.join!!(triggers)
        journal?.appendText("t\t${job.id}\t${triggers.joinToString(",") { it.id.toString() }}\n")
        // not yet released: release() starts the settle timer after the ack
        if (job.ready || job.settleTimer != null) settle(job)
        log("$conversation ${triggers.size} trigger(s) joined waiting job ${job.id}")
        true
    }

    // triggers sent into the running chat job of this conversation (same operators): no new job, ack or charge; journaled so a re-run includes them
    fun steer(conversation: Uuid, operators: Set<String>, triggers: List<ChatMsg>, text: String): Boolean = synchronized(lock) {
        val job = running[false]?.takeIf { it.conversation == conversation && it.operators.containsAll(operators) } ?: return false
        if (job.steer?.send(text) != true) return false
        journal?.appendText("t\t${job.id}\t${triggers.joinToString(",") { it.id.toString() }}\n")
        log("$conversation ${triggers.size} trigger(s) sent into running job ${job.id}")
        true
    }

    fun canRun(operator: String) = ledger.allows(operator)

    // scheduled = only that lane's jobs count (null = any job)
    fun busy(conversation: Uuid, scheduled: Boolean? = null) = synchronized(lock) {
        (running.values + queue).any { it.conversation == conversation && (scheduled == null || it.scheduled == scheduled) }
    }

    suspend fun refuse(operator: String, announce: suspend (String) -> Unit) {
        if (ledger.markNotified(operator)) announce(tagged(prefix, "I've hit today's job limit, try again tomorrow."))
    }

    // a chat job dropped once is handed to resume (true = re-queued); a second drop, an old journal line or a failed resume gets the apology; a scheduled one only logs (its next slot runs it)
    suspend fun recoverDropped(resume: (suspend (DroppedJob) -> Boolean)? = null, announce: suspend (Uuid, String) -> Unit) {
        val live = LinkedHashMap<String, DroppedJob>()
        journal?.takeIf { it.exists() }?.readLines().orEmpty().forEach { line ->
            val parts = line.split('\t')
            fun ids(field: String?) = field.orEmpty().split(',').mapNotNull { runCatching { Uuid.parse(it) }.getOrNull() }
            when {
                parts.size >= 3 && parts[0] == "+" -> {
                    val conversation = runCatching { Uuid.parse(parts[2]) }.getOrNull() ?: return@forEach
                    // a 3-field line predates re-runs: no triggers, so it can only be apologised for
                    val attempt = parts.getOrNull(4)?.toIntOrNull() ?: RERUN_LIMIT
                    val operators = parts.getOrNull(5).orEmpty().split(',').filter { it.isNotEmpty() }.toSet()
                    live[parts[1]] = DroppedJob(parts[1].toIntOrNull() ?: 0, conversation, operators, ids(parts.getOrNull(6)), attempt, parts.getOrNull(3) == "scheduled")
                }
                parts.size == 3 && parts[0] == "t" -> live[parts[1]]?.let { d -> live[parts[1]] = DroppedJob(d.id, d.conversation, d.operators, (d.triggers + ids(parts[2])).distinct(), d.attempt, d.scheduled) }
                parts.size == 2 && parts[0] == "-" -> live.remove(parts[1])
            }
        }
        // re-runs journal themselves again from here
        journal?.delete()
        for (d in live.values) {
            if (d.scheduled) {
                log("${d.conversation} scheduled job ${d.id} was dropped by a restart; not re-run, its next slot will fire")
                continue
            }
            val resumed = resume != null && d.attempt < RERUN_LIMIT && d.triggers.isNotEmpty() && try {
                resume(d)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("${d.conversation} re-run of job ${d.id} failed: ${e.message}")
                false
            }
            if (resumed) {
                log("${d.conversation} job ${d.id} dropped by a restart, re-queued")
                continue
            }
            try {
                announce(d.conversation, tagged(prefix, "I restarted and lost your request. Could you send it again?"))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("dropped-job notice error: ${e.message}")
            }
        }
    }

    private fun journalDrop(job: Job) {
        val f = journal ?: return
        if (running.isEmpty() && queue.isEmpty() && !kept) f.delete() else f.appendText("-\t${job.id}\n")
    }

    private fun startNext() {
        if (stopping) return
        for (lane in listOf(false, true)) {
            if (lane in running) continue
            val job = queue.firstOrNull { it.scheduled == lane }?.takeIf { it.ready } ?: continue
            queue.remove(job)
            running[lane] = job
            launchJob(job)
        }
    }

    private fun launchJob(job: Job) {
        job.startedAt = now()
        job.coroutine = scope.launch {
            var status = JobStatus.DONE
            var line = ""
            val text: String? = try {
                val outcome = job.work()
                if (outcome is BrainOutcome.Failed) status = JobStatus.FAILED
                line = jobSummary(outcome)
                jobText(outcome, prefix)
            } catch (e: CancellationException) {
                if (job.userCancelled) report(job, JobStatus.CANCELLED, "")
                throw e
            } catch (e: Exception) {
                status = JobStatus.FAILED
                line = failureLine(e.message ?: e.toString())
                tagged(prefix, "Sorry, I couldn't finish that: $line")
            }
            // the shutdown signal also reaches the brain, so a run failing now failed because of it: no "Sorry", the next start re-runs it
            if (stopping && status == JobStatus.FAILED) {
                job.dropped = true
                log("job ${job.id} ended by the shutdown, left for the next start")
                return@launch
            }
            try {
                if (text != null) job.deliver(text)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("job ${job.id} send error: ${e.message}")
            }
            report(job, status, line)
        }.also {
            it.invokeOnCompletion { cause ->
                // cancelled but not by the operator = the scope is shutting down: keep the journal line
                if (cause != null && !job.userCancelled) job.dropped = true
                synchronized(lock) { if (job.dropped) kept = true; job.ackTimer?.cancel(); if (running[job.scheduled] === job) running.remove(job.scheduled); if (!job.dropped) journalDrop(job); startNext() }
            }
        }
    }

    private fun report(job: Job, status: JobStatus, line: String) {
        val hook = onFinished ?: return
        val report = JobReport(job.id, job.conversation, status, now() - job.startedAt, line, job.schedule)
        scope.launch {
            try {
                hook(report)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("job ${job.id} finish hook error: ${e.message}")
            }
        }
    }

    fun status(operator: String? = null): String = synchronized(lock) {
        val mine = operator?.let { "; your jobs today: ${ledger.used(it)}/${ledger.perDay}" }.orEmpty() + spend?.let { "; ${it.summary()}" }.orEmpty()
        if (running.isEmpty() && queue.isEmpty()) return tagged(prefix, "No jobs right now$mine")
        val working = running.values.sortedBy { it.id }.joinToString(" and ") { r ->
            "job ${r.id}${if (r.scheduled) " (scheduled)" else ""} for ${(now() - r.startedAt) / 60_000}m"
        }.ifEmpty { "nothing yet" }
        val waiting = if (queue.isEmpty()) "" else "; next up: ${queue.joinToString(", ") { it.id.toString() }}"
        tagged(prefix, "Working on $working$waiting$mine")
    }

    // a clean stop: the running chat job's brain gets the interrupt and ends with a "Stopped: ..." reply, keeping its session; null = sent.
    // A job that cannot take it (not streaming, queued, scheduled) is cancelled instead
    fun interrupt(id: Int?, mayCancel: (Uuid) -> Boolean = { true }): String? {
        val job = synchronized(lock) { running[false]?.takeIf { (id == null || it.id == id) && mayCancel(it.conversation) } }
        if (job?.steer?.interrupt() == true) return null.also { log("${job.conversation} job ${job.id} interrupted") }
        return cancel(id, mayCancel)
    }

    fun cancel(id: Int?, mayCancel: (Uuid) -> Boolean = { true }): String = synchronized(lock) {
        // a bare cancel takes the chat job first: the one the operator is most likely waiting on
        val target = id ?: running[false]?.id ?: running[true]?.id ?: queue.firstOrNull()?.id ?: return tagged(prefix, "No jobs right now.")
        val job = (running.values + queue).firstOrNull { it.id == target } ?: return tagged(prefix, "No job $target here.")
        if (!mayCancel(job.conversation)) return tagged(prefix, "Job $target was started in another conversation.")
        if (running[job.scheduled] === job) {
            job.userCancelled = true
            job.coroutine?.cancel()
        } else {
            queue.remove(job)
            job.ackTimer?.cancel()
            job.settleTimer?.cancel()
            journalDrop(job)
        }
        tagged(prefix, "Cancelled job $target.")
    }
}

// a dropped request is re-run this many times; dropped again, it gets the apology
private const val RERUN_LIMIT = 1

class JobLedger(
    private val file: File?,
    val perDay: Int,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Entry(val at: Long, val operator: String, val notice: Boolean)

    private val entries = ArrayList<Entry>()
    private var diskLines = 0

    init {
        val cutoff = now() - DAY_MS
        file?.takeIf { it.exists() }?.readLines()?.forEach {
            diskLines++
            val parts = it.split('\t')
            val at = parts.getOrNull(0)?.toLongOrNull() ?: return@forEach
            val op = parts.getOrNull(1)?.takeIf { s -> s.isNotEmpty() } ?: return@forEach
            if (at >= cutoff) entries += Entry(at, op, parts.getOrNull(2) == NOTICE)
        }
        if (diskLines > entries.size) compact()
    }

    private fun live(): List<Entry> {
        val cutoff = now() - DAY_MS
        entries.removeAll { it.at < cutoff }
        return entries
    }

    @Synchronized
    fun used(operator: String) = live().count { it.operator == operator && !it.notice }

    fun allows(operator: String) = used(operator) < perDay

    @Synchronized
    fun record(operator: String) = add(Entry(now(), operator, false))

    @Synchronized
    fun markNotified(operator: String): Boolean {
        if (live().any { it.operator == operator && it.notice }) return false
        add(Entry(now(), operator, true))
        return true
    }

    private fun add(e: Entry) {
        entries += e
        file?.appendText(line(e))
        if (++diskLines > 2 * entries.size + 100) compact()
    }

    private fun line(e: Entry) = "${e.at}\t${e.operator}${if (e.notice) "\t$NOTICE" else ""}\n"

    private fun compact() {
        file?.let { atomicWrite(it, entries.joinToString("") { e -> line(e) }) }
        diskLines = entries.size
    }

    private companion object {
        const val DAY_MS = 86_400_000L
        const val NOTICE = "notice"
    }
}

fun jobText(outcome: BrainOutcome, prefix: String = BOT_PREFIX): String? = when (outcome) {
    is BrainOutcome.Failed -> tagged(prefix, "Sorry, I couldn't finish that: ${failureLine(outcome.reason)}")
    is BrainOutcome.Output -> classifyReply(outcome.stdout).let {
        when {
            it.kind != ReplyKind.SILENT -> tagged(prefix, capTextBytes(it.text))
            outcome.files.isEmpty() -> null
            else -> tagged(prefix, "Here's what I made.")
        }
    }
}

sealed interface OperatorCommand {
    data object Status : OperatorCommand
    data class Cancel(val id: Int?) : OperatorCommand
    data class Stop(val id: Int?) : OperatorCommand
    data object New : OperatorCommand
    data object Schedules : OperatorCommand
    data class Unschedule(val id: String) : OperatorCommand
    data object Approvals : OperatorCommand
    // ["all"] = every pending request; always = also a standing grant for the posts' channels; pick = only some emails of one batch
    data class Approve(val ids: List<String>, val always: Boolean = false, val pick: ItemPick? = null) : OperatorCommand
    data class Reject(val ids: List<String>) : OperatorCommand
    data class Revoke(val channel: String?) : OperatorCommand // null = every standing grant in this conversation
}

private fun decision(verb: String, words: List<String>): OperatorCommand {
    val always = verb == "approve" && words.size > 1 && words.last().equals("always", ignoreCase = true)
    val ids = (if (always) words.dropLast(1) else words).flatMap { it.split(',') }.filter { it.isNotEmpty() }.distinct()
    // "approve <id> 1,3": one batch, some of its emails
    val numbers = ids.drop(1).map { it.toIntOrNull() }
    if (verb == "approve" && ids.size > 1 && numbers.all { it != null }) return OperatorCommand.Approve(ids.take(1), always, ItemPick(numbers.filterNotNull()))
    return if (verb == "approve") OperatorCommand.Approve(ids, always) else OperatorCommand.Reject(ids)
}

// "approve <ids|all> [always]" / "reject <ids|all>" / "revoke [channel]" without the @nickname tag, or led by the bare nickname
// ("<nick> approve all", "<Nick>, revoke"); the caller decides whether the ids make it a command
fun parseUntaggedDecision(text: String, nickname: String? = null): OperatorCommand? {
    val words = text.trim().split(WHITESPACE)
    val lead = words[0].removePrefix("@").trimEnd(',', ':')
    val parts = if (nickname != null && words.size > 1 && lead.equals(nickname, ignoreCase = true)) words.drop(1) else words
    val verb = parts[0].lowercase()
    return when {
        verb == "revoke" && parts.size <= 2 -> OperatorCommand.Revoke(parts.getOrNull(1))
        parts.size > 1 && verb in setOf("approve", "reject") -> decision(verb, parts.drop(1))
        else -> null
    }
}

private val REPLY_APPROVE = setOf("approve", "approved", "yes", "yep", "ok", "okay", "go", "ship it", "send", "send all", "send them", "\uD83D\uDC4D")
// "send 1, 3", "approve 1 and 3", "1, 3" / "hold 2", "skip 2 and 4": some emails of a batch
private val REPLY_PICK = Regex("(?:(send|approve|ok|yes)\\s+)?(?:only\\s+)?(\\d+(?:\\s*(?:,|and|&|\\s)\\s*\\d+)*)")
private val REPLY_HOLD = Regex("(?:hold|skip|not|except|all but|send all but|send all except)\\s+(\\d+(?:\\s*(?:,|and|&|\\s)\\s*\\d+)*)")
private val NUMBER = Regex("\\d+")
private val REPLY_ALWAYS = setOf("approve always", "always", "yes always")
private val REPLY_REJECT = setOf("reject", "no", "nope", "discard", "drop", "\u274C")
// skin tones and the emoji presentation selector, so every thumbs-up reads the same
private val EMOJI_MODIFIERS = Regex("[\\x{1F3FB}-\\x{1F3FF}\\x{FE0F}]")
private val TRAILING_PUNCTUATION = Regex("[\\p{Punct}\\s]+$")
private val TRAILING_NON_WORD = Regex("[^\\p{L}\\p{N}]+$")

// a reply to an approval request that is, as a whole, a decision on it: "yes", "@nick ok!", "ship it 🚀", "always", "no", "👍"
fun parseReplyDecision(text: String, nickname: String?, id: String): OperatorCommand? {
    var words = text.replace(EMOJI_MODIFIERS, "").trim().lowercase().split(WHITESPACE).filter { it.isNotEmpty() }
    if (nickname != null && words.size > 1 && words[0].removePrefix("@").trimEnd(',', ':') == nickname.lowercase()) words = words.drop(1)
    val joined = words.joinToString(" ").replace(TRAILING_PUNCTUATION, "")
    val phrase = joined.takeIf { it in REPLY_APPROVE || it in REPLY_REJECT } ?: joined.replace(TRAILING_NON_WORD, "")
    REPLY_HOLD.matchEntire(joined)?.let { m -> return OperatorCommand.Approve(listOf(id), pick = ItemPick(NUMBER.findAll(m.groupValues[1]).map { it.value.toInt() }.toList(), except = true)) }
    REPLY_PICK.matchEntire(joined)?.let { m -> return OperatorCommand.Approve(listOf(id), pick = ItemPick(NUMBER.findAll(m.groupValues[2]).map { it.value.toInt() }.toList())) }
    return when (phrase) {
        in REPLY_ALWAYS -> OperatorCommand.Approve(listOf(id), always = true)
        in REPLY_APPROVE -> OperatorCommand.Approve(listOf(id))
        in REPLY_REJECT -> OperatorCommand.Reject(listOf(id))
        else -> null
    }
}

fun parseOperatorCommand(text: String, nickname: String): OperatorCommand? {
    val parts = text.trim().split(WHITESPACE)
    if (parts.size < 2 || !parts[0].equals("@$nickname", ignoreCase = true)) return null
    val verb = parts[1].lowercase()
    if (parts.size > 2 && verb in setOf("approve", "reject")) return decision(verb, parts.drop(2))
    if (parts.size > 3) return null
    if (parts.size == 3) {
        return when (verb) {
            "cancel" -> parts[2].toIntOrNull()?.let(OperatorCommand::Cancel)
            "stop" -> parts[2].toIntOrNull()?.let(OperatorCommand::Stop)
            "unschedule" -> OperatorCommand.Unschedule(parts[2])
            "revoke" -> OperatorCommand.Revoke(parts[2])
            else -> null
        }
    }
    return when (verb) {
        "status" -> OperatorCommand.Status
        "cancel" -> OperatorCommand.Cancel(null)
        "stop" -> OperatorCommand.Stop(null)
        "new" -> OperatorCommand.New
        "schedules" -> OperatorCommand.Schedules
        "approvals" -> OperatorCommand.Approvals
        "revoke" -> OperatorCommand.Revoke(null)
        else -> null
    }
}
