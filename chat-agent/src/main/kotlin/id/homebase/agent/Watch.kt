package id.homebase.agent

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import id.homebase.api.client.drives.SystemDriveConstants
import id.homebase.api.client.eventbus.EventBus
import id.homebase.api.client.drives.files.SendReadReceiptResult
import id.homebase.api.client.drives.files.SendReadReceiptResultStatus
import id.homebase.api.common.OdinId
import id.homebase.chat.services.XorIdUtil
import java.io.File
import java.time.Instant
import kotlin.coroutines.coroutineContext
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

private const val POLL_WINDOW = 50
private const val REDISCOVER_EVERY = 6

fun deriveDirectChats(self: OdinId, msgs: List<ChatMsg>, allowlist: Allowlist): List<ChatMsg> {
    val already = allowlist.allowedConversationIds()
    return msgs.filter { msg ->
        val peer = (msg.sender ?: msg.author)?.takeIf { it != self } ?: return@filter false
        if (msg.conversationId in already) return@filter false
        if (!XorIdUtil.isOneToOneWithSender(self, peer, msg.conversationId)) return@filter false
        allowlist.learnDerived(ConversationInfo(msg.conversationId, peer.toString(), listOf(self, peer)))
        true
    }
}

suspend fun pollMessages(session: Session, allowlist: Allowlist): List<ChatMsg> {
    if (!allowlist.memberMode) return fetchMessages(session, allowlist.allowedConversationIds().toList(), POLL_WINDOW)
    val all = fetchMessages(session, null, POLL_WINDOW)
    val allowed = allowlist.allowedConversationIds()
    return all.filter { it.conversationId in allowed } + deriveDirectChats(session.identity, all, allowlist)
}

private fun logReceiptStatuses(log: (String) -> Unit, result: SendReadReceiptResult) {
    result.results.flatMap { it.status }.filter { it.status != SendReadReceiptResultStatus.Enqueued }
        .groupingBy { it.status }.eachCount()
        .forEach { (status, n) -> log("read receipt not enqueued: $status x$n") }
}

suspend fun watch(profile: String, verbose: Boolean = false) {
    val session = openSession(profile)
    val dir = Profile.dataDir(profile).also { it.mkdirs() }
    val logFile = File(dir, "logs/agent.log").also { it.parentFile.mkdirs() }
    fun log(line: String) {
        val entry = "${Instant.now()} ${line.replace('\n', ' ')}"
        println(entry)
        logFile.appendText(entry + "\n")
    }
    val config = loadConfig(profile, session.identity)
    val stateFile = File(dir, "last_seen.txt")
    val cursor = SeenCursor(stateFile.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: System.currentTimeMillis())
    val timings = PollTimings()
    val previews = config.previewsFor(session)
    val background = CoroutineScope(SupervisorJob(coroutineContext.job))
    val voice = config.tts?.let {
        VoiceOut(
            shellSpeaker(it, ttsEnvironment(config), config.ttsTimeoutMs, ::log, config.ttsMaxChars),
            RunLimiter(File(dir, "voice.txt"), Int.MAX_VALUE, config.maxVoicePerDay),
        )
    }
    val sendVoiceNote: suspend (Uuid, OutVoice, String) -> Uuid = { conversation, spoken, caption ->
        sendToConversation(session, config.allowlist, conversation, caption, media = { _, _ -> stageVoice(spoken) })
    }
    val eventBus = EventBus()
    val agentCalls = buildAgentCalls(session, eventBus, background, config, ::log)
    val notifier = config.notifyOwner?.takeIf { config.operatorBrain != null }?.let { ownerId ->
        OwnerNotifier(
            scope = background,
            clock = System::currentTimeMillis,
            owner = ownerId,
            conversation = { config.allowlist.directWith(session.identity, ownerId) },
            policy = config.notifyPolicy,
            send = { conversation, text -> sendToConversation(session, config.allowlist, conversation, text) },
            speak = voice?.let { v -> { text: String -> v.speak(text) } },
            sendVoice = sendVoiceNote,
            caller = agentCalls ?: OwnerCaller.None,
            store = File(dir, "escalations.json"),
            calls = CallBudget(File(dir, "owner-calls.txt"), config.maxOwnerCallsPerDay),
            prefix = config.replyPrefix,
            log = ::log,
            digest = config.digestAt?.let { DigestQueue(File(dir, "digest.json"), it, ::log) },
        )
    }
    val jobs = config.operatorBrain?.let {
        JobRunner(
            background, JobLedger(File(dir, "jobs.txt"), config.maxJobsPerDay), ::log, prefix = config.replyPrefix, journal = File(dir, "jobs-pending.txt"), ackDelayMs = JOB_ACK_DELAY_MS, settleMs = config.operatorSettleMs,
            spend = SpendLedger(File(dir, "spend.txt"), config.zone, config.dailyCostCap),
            onFinished = notifier?.let { n ->
                { report ->
                    val owned = n.ownerConversation()
                    jobNotice(report, config.allowlist.title(report.conversation) ?: report.conversation.toString().take(ID_PREFIX), owned, config.notifyJobsAfterMs,
                        ownerInChat = config.allowlist.info(report.conversation)?.members?.contains(n.owner) == true)
                        ?.let { (urgency, text) -> n.notify(text, urgency, "job ${report.id}") }
                }
            },
        )
    }
    val fetcher = sessionFetcher(session)
    val toolServer = if (config.operatorBrain != null || config.lockedChat) ChatToolServer(::log).start() else null
    val schedules = if (config.operatorBrain != null) ScheduleStore(File(dir, "schedules.json"), config.zone, config.scheduleCatchUpMs, log = ::log) else null
    val goals = if (config.operatorBrain != null) GoalStore(File(dir, "goals.json"), config.zone, ::log) else null
    val watchPrefix = brainShellPrefix(config.operatorBrain)
    val watches = if (config.operatorBrain != null) WatchStore(File(dir, "watches.json"), config.zone, cmdAllowed = watchPrefix != null, log = ::log) else null
    val mailWatcher = config.mailWatch?.takeIf { notifier != null }?.let { m ->
        val password = File(m.passwordFile ?: "mail-password").let { if (it.isAbsolute) it else File(dir, it.path) }
        if (!password.isFile) log("WARNING: mail watch password file ${password.path} is missing; polls fail until it exists")
        MailWatcher(m, password, File(dir, "mail-watch.txt"), ::log)
    }
    val webhooks = config.webhookPort?.let { WebhookStore(File(dir, "webhooks.json"), config.zone, config.webhookPublicUrl, ::log) }
    val approvals = if (config.operatorBrain != null) ApprovalGate(ApprovalStore(File(dir, "approvals.json"), ::log), config.operatorCwd?.let(::File), config.nickname, config.publishChannels, ::log) else null
    // tell_peer: the bot-to-bot 1:1 is the deterministic xor id, learned like any derived 1:1 and sent to through the normal path
    val peerLink = config.peers.takeIf { it.isNotEmpty() && config.operatorBrain != null }?.let { peers ->
        PeerLink(peers, PeerBudget(dir, "peer-out"), send = { peer, text ->
            sendToConversation(session, config.allowlist, ensurePeerConversation(config.allowlist, session.identity, peer), text)
        }, log = ::log)
    }
    val chatTools = toolServer?.let { ChatTools(it, config, session, previews, schedules, voice, notifier, approvals, peerLink, watches, webhooks, goals) }
    suspend fun runOperatorBrain(cmd: String, prompt: String, attachments: List<Attachment>, lease: ToolLease?, session: String?, timeoutMs: Long = config.operatorTimeoutMs) =
        runBrain(Brain(cmd), prompt, timeoutMs, tier = Tier.OPERATOR, operatorCwd = config.operatorCwd, attachments = attachments, lease = lease, mcpGroup = config.operatorGroup, sessionFlags = session)
    val sessionStore = if (config.sessions) SessionStore(File(dir, "sessions.json"), config.sessionMaxTokens, config.sessionMaxTurns, config.sessionWarmMs) else null
    val operatorBrain = config.operatorBrain
    val transcribeCommand = config.transcribe
    val whisperServer = if (agentCalls != null && operatorBrain != null && transcribeCommand != null) {
        config.callTranscribeServer?.let { cmd -> config.callTranscribe?.let { WhisperServerProcess(cmd, it.port, File(dir, "logs/whisper-server.log"), ::log).also(WhisperServerProcess::ensure) } }
    } else null
    if (agentCalls != null && operatorBrain != null && transcribeCommand != null) {
        val callBrain = config.callBrain ?: operatorBrain
        val ownerChat = { peer: OdinId -> config.allowlist.directWith(session.identity, peer) }
        agentCalls.hooks = CallHooks(
            transcribe = callTranscriber(transcribeCommand, config.callTranscribe, whisperServer, ::log, config.speechToken),
            openBrain = { peer ->
                val lease = ownerChat(peer)?.let { chatTools?.lease(it, Tier.OPERATOR, peer, timeoutMs = config.callMaxMinutes * 60_000L) }
                openLiveBrain(Brain(callBrain), config.operatorCwd, lease, config.operatorGroup, ::log)
            },
            summarize = { _, prompt -> runBrain(Brain(callBrain), prompt, tier = Tier.OPERATOR, operatorCwd = config.operatorCwd) },
            command = { peer, command ->
                val chat = ownerChat(peer)
                sharedCommandText(command, jobs, sessionStore, chat, peer.toString(), ownsJob(chat, true, config.allowlist, peer))
            },
            notes = { peer, text -> ownerChat(peer)?.let { sendToConversation(session, config.allowlist, it, tagged(config.replyPrefix, text)) } },
        )
    }
    val claudeLogin = brainAuthCommand(config.operatorBrain)?.let { ClaudeLogin(it, config.zone, ::log) }
    val processor = WatchProcessor(
        config = config,
        identity = session.identity.toString(),
        store = ProcessedStore(File(dir, "processed.txt")),
        limiter = RunLimiter(File(dir, "runs.txt"), config.maxRunsPerHour, config.maxRunsPerDay),
        away = AwayFlag(File(dir, "away")),
        jobs = jobs,
        history = { timings.time("history") { fetchMessages(session, it, maxOf(HISTORY_LIMIT, config.lockedHistory) + 1) } },
        loader = AttachmentLoader(fetcher, config.transcribe?.let { shellTranscriber(it, ::log) }, ::log, DEFAULT_FFMPEG.takeIf { config.videoFrames },
            ViewOnceHooks(
                self = session.identity.toString(),
                signalOpened = { addViewOnceSignal(session, config.allowlist, it.conversationId, it) },
                stripOwnCopy = { stripOwnViewOnceCopy(session, it.conversationId, it) },
                opened = ProcessedStore(File(dir, "viewonce-opened.txt")),
                stripped = ProcessedStore(File(dir, "viewonce-stripped.txt")),
            ),
        ),
        fetcher = fetcher,
        leaseFor = chatTools?.let { tools -> { conversation, tier, sender -> tools.lease(conversation, tier, sender) } },
        schedules = schedules,
        approvals = approvals,
        voice = voice,
        notifier = notifier,
        triageLog = { conversation, msgs, decision -> appendTriage(File(dir, "triage.jsonl"), conversation, msgs, decision) },
        sendVoice = { conversation, spoken, caption -> timings.time("send") { sendVoiceNote(conversation, spoken, caption) } },
        sessions = sessionStore,
        peerNotes = PeerBudget(dir, "peer-in"),
        cards = WatcherBackend(session, config, config.allowlist, previews, visibleTo = { it }),
        // owner's call: scheduled runs have no time limit (a stuck one holds the schedule lane until a restart)
        scheduleBrain = config.scheduleBrain?.let { cmd ->
            { prompt, attachments, lease, session -> timings.time("brain") { runOperatorBrain(cmd, prompt, attachments, lease, session, timeoutMs = Long.MAX_VALUE) } }
        },
        brain = { prompt, tier, attachments, lease, session ->
            timings.time("brain") {
                if (tier == Tier.OPERATOR) runOperatorBrain(config.operatorBrain!!, prompt, attachments, lease, session)
                else runBrain(config.brain, prompt, attachments = attachments, lease = lease)
            }
        },
        send = { conversation, text, files ->
            timings.time("send") { sendToConversation(session, config.allowlist, conversation, text, files = files, previews = previews) }
        },
        login = claudeLogin,
        goals = goals,
        log = ::log,
    )

    val receipts = ReadReceipts(
        enabled = config.sendsReceipts,
        self = session.identity,
        allowlist = config.allowlist,
        store = ProcessedStore(File(dir, "receipts.txt")),
        send = { ids -> logReceiptStatuses(::log, session.driveFiles.sendReadReceiptBatch(SystemDriveConstants.chatDrive.alias, ids)) },
        log = ::log,
    )

    val job = coroutineContext.job
    Runtime.getRuntime().addShutdownHook(Thread {
        jobs?.stop()
        job.cancel()
        runBlocking { job.join() }
        log("stopped")
        Runtime.getRuntime().halt(0)
    })
    runCatching { refreshAllowlist(session, config.allowlist) }.onFailure { log("startup discovery error: ${it.message}") }
    (config.warnings + tierBanner(config)).forEach(::log)
    config.operatorGroup?.let { g ->
        runCatching { java.nio.file.FileSystems.getDefault().userPrincipalLookupService.lookupPrincipalByGroupName(g) }
            .onFailure { log("WARNING: operatorGroup '$g' does not exist; operator MCP token files stay private (700/600), a brain running as another OS user cannot read them") }
    }
    toolServer?.let { log("chat tools on 127.0.0.1:${it.port} (per-run bearer token, loopback only)") }
    notifier?.start()
    jobs?.recoverDropped(resume = { processor.resumeDropped(it) }) { conversation, text ->
        sendToConversation(session, config.allowlist, conversation, text)
        if (notifier != null && conversation != notifier.ownerConversation()) {
            notifier.notify(text.removePrefix(config.replyPrefix).trim(), Urgency.INFO, "restart")
        }
    }
    schedules?.let { log("schedules: ${it.activeCount()} active, timezone ${config.zone}") }
    goals?.let { log("goals: ${it.open().size} open") }
    watches?.let { log("watches: ${it.activeCount()} active; cmd: checks ${if (watchPrefix == null) "off (no claude operatorBrain to derive the brain user from)" else "run as ${watchPrefix.ifEmpty { "this user" }}"}") }
    approvals?.let { log(it.banner()) }
    val webhookServer = webhooks?.let { store ->
        runCatching {
            WebhookServer(store, config.webhookBind, config.webhookPort!!, fire = { h, text -> processor.fireTriggered(Uuid.parse(h.conversation), h.creator, "webhook ${h.id}", "webhook ${h.id}", text) }, log = ::log).start()
        }.onSuccess { log("webhooks on ${config.webhookBind}:${config.webhookPort} (POST /hook/<secret>, ${store.count()} hooks)${config.webhookPublicUrl?.let { u -> ", public URL $u" }.orEmpty()}") }
            .onFailure { log("WARNING: webhook server could not listen on ${config.webhookBind}:${config.webhookPort}: ${it.message}") }.getOrNull()
    }
    log("watching as ${session.identity} nickname=${config.nickname} bot=${config.bot} readReceipts=${config.sendsReceipts} transport=${config.transport.name.lowercase()} transcribe=${if (config.transcribe != null) "on" else "off"} tts=${if (config.tts != null) "on voice=${config.ttsReference?.let { "reference" } ?: config.ttsVoice} preset=${config.ttsPreset} replies=${if (config.voiceReplies) "mirror" else "off"} maxPerDay=${config.maxVoicePerDay}" else "off"} calls=${if (agentCalls != null) "on" else "off"} lastSeen=${cursor.position}")
    var poll = 0
    val waker = PollWaker()
    try {
      coroutineScope {
        startDoorbell(this, config.transport, sessionConnector(session, verbose, ::log, eventBus.takeIf { agentCalls != null }), waker, ::log)
        if (config.listenRooms.isNotEmpty() && config.listenQuietMs > 0) launch {
            while (true) {
                delay(LISTEN_TICK_MS)
                if (processor.listenDue()) waker.ring()
            }
        }
        if (claudeLogin != null && notifier != null) launch {
            log("claude login: checked hourly; the owner is told 3 days before it lapses and renews it with \"claude login\"")
            while (true) {
                try {
                    claudeLogin.due()?.let { notifier.notify(it, Urgency.ATTENTION, "claude login") }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("claude login check error: ${e.message}")
                }
                delay(LOGIN_CHECK_EVERY_MS)
            }
        }
        if (schedules != null) launch {
            while (true) {
                try {
                    processor.fireDue()
                    processor.fireGoals()
                    notifier?.digestTick()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("schedule error: ${e.message}")
                }
                delay(SCHEDULE_TICK_MS)
            }
        }
        if (watches != null) launch {
            val checker = WatchChecker(watchPrefix, config.operatorCwd?.let(::File))
            while (true) {
                try {
                    checkWatches(watches, checker::check, fire = { w, text -> processor.fireTriggered(Uuid.parse(w.conversation), w.creator, "watch ${w.id}", "watch ${w.id}", text) },
                        notify = { text -> notifier?.notify(text, Urgency.INFO, "watch") ?: log(text) }, log = ::log)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("watch error: ${e.message}")
                }
                delay(WATCH_TICK_MS)
            }
        }
        if (mailWatcher != null && notifier != null) launch {
            val m = config.mailWatch!!
            log("mail watch: ${m.mailbox} as ${m.user} every ${m.everyMs / 1000}s; new unread mail wakes a job in the owner's chat")
            while (true) {
                try {
                    mailWatcher.poll()?.let { batch ->
                        val owner = notifier.ownerConversation()
                        if (owner == null) log("mail watch: no chat with the owner yet, retrying next poll")
                        else if (processor.fireTriggered(owner, notifier.owner.toString(), "mail watch", "mail", mailWakeText(m.mailbox, m.prompt, batch)) == Fired.QUEUED) mailWatcher.commit(batch.highestUid)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("mail watch error: ${e.message}")
                    if (mailWatcher.failures == MAIL_FAILURES_BEFORE_NOTICE) notifier.notify("Mail watch has failed $MAIL_FAILURES_BEFORE_NOTICE times in a row: ${e.message?.oneLine(200)}", Urgency.INFO, "mail watch")
                }
                delay(m.everyMs)
            }
        }
        while (true) {
            timings.reset()
            Profile.harden(dir)
            try {
                refreshAllowlist(session, config.allowlist, rediscover = poll++ % REDISCOVER_EVERY == 0, timings = timings)
                val before = cursor.position
                val fresh = cursor.fresh(timings.time("query") { pollMessages(session, config.allowlist) })
                if (verbose) log("poll: fresh=${fresh.size} maxUserDate=${fresh.maxOfOrNull { it.userDate }}")
                if (cursor.position != before) atomicWrite(stateFile, cursor.position.toString())
                coroutineScope {
                    launch { timings.time("receipt") { receipts.mark(fresh) } }
                    processor.handleAll(fresh)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("poll error: ${e.message}")
            }
            timings.slowLine()?.let(::log)
            waker.await()
        }
      }
    } catch (e: CancellationException) {
        log("stopping")
    } finally {
        toolServer?.close()
        webhookServer?.close()
        agentCalls?.close()
        whisperServer?.close()
    }
}

private const val LISTEN_TICK_MS = 5_000L

// one JSON line per listen-room triage: training data for a local classifier later
private fun appendTriage(file: File, conversation: Uuid, msgs: List<ChatMsg>, decision: String) {
    val line = buildJsonObject {
        put("at", JsonPrimitive(System.currentTimeMillis()))
        put("conversation", JsonPrimitive(conversation.toString()))
        put("decision", JsonPrimitive(decision))
        put("messages", JsonArray(msgs.map {
            buildJsonObject {
                put("author", JsonPrimitive(it.author?.toString()))
                put("text", JsonPrimitive(it.text))
            }
        }))
    }
    file.appendText("$line\n")
}
