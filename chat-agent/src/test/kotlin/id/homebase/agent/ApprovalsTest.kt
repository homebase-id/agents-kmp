package id.homebase.agent

import id.homebase.api.common.OdinId
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import id.homebase.chat.agentui.AgentUiActionDescriptor
import id.homebase.chat.agentui.AgentUiDescriptor
import id.homebase.chat.services.ChatProtocol
import id.homebase.chat.services.content.MessageContent
import id.homebase.chat.services.content.MessageContentParser

private const val LI = "6a7269a099afb443490206d5"
private const val X = "6a8d7ccdccaf649a671260a5"

class ApprovalsTest {
    private val self = OdinId("bot.example.com")
    private val op = OdinId("op.example.com")
    private val rando = OdinId("rando.example.com")
    private val room = Uuid.random()
    private val room2 = Uuid.random()
    private val room3 = Uuid.random()
    private val scope = CoroutineScope(Dispatchers.Default)

    private class Backend(override val approvals: ApprovalScope?) : AgentBackend {
        override val allowlist: Allowlist = Allowlist.default(OdinId("owner.example.com"))
        val texts = mutableListOf<String>()
        val files = mutableListOf<List<OutFile>>()
        override suspend fun messages(conversationId: Uuid, limit: Int, beforeMs: Long?) = emptyList<ChatMsg>()
        override suspend fun send(conversationId: Uuid, text: String, replyTo: id.homebase.chat.services.ReplyPreview?): Uuid {
            texts += text
            return Uuid.random()
        }
        override suspend fun sendFiles(conversationId: Uuid, files: List<OutFile>, caption: String, replyTo: id.homebase.chat.services.ReplyPreview?): Uuid {
            this.files += files
            return Uuid.random()
        }
    }

    // a chat that takes cards: records what is sent and edited, and lists the cards it sent as messages
    private inner class CardBackend(override val approvals: ApprovalScope?) : AgentBackend {
        override val allowlist: Allowlist = Allowlist.default(OdinId("owner.example.com"))
        override val self: OdinId get() = this@ApprovalsTest.self
        val texts = mutableListOf<String>()
        val files = mutableListOf<List<OutFile>>()
        val cards = mutableListOf<Triple<ChatMsg, String, List<OutFile>>>()
        val edits = mutableListOf<Pair<ChatMsg, String>>()
        val edited = mutableListOf<AgentUiDescriptor>()
        override suspend fun messages(conversationId: Uuid, limit: Int, beforeMs: Long?) = cards.map { it.first }
        val replyTo = mutableListOf<id.homebase.chat.services.ReplyPreview?>()
        override suspend fun send(conversationId: Uuid, text: String, replyTo: id.homebase.chat.services.ReplyPreview?): Uuid { texts += text; this.replyTo += replyTo; return Uuid.random() }
        override suspend fun sendFiles(conversationId: Uuid, files: List<OutFile>, caption: String, replyTo: id.homebase.chat.services.ReplyPreview?): Uuid { this.files += files; return Uuid.random() }
        override suspend fun sendAgentUi(conversationId: Uuid, descriptor: AgentUiDescriptor, tree: ByteArray, images: List<OutFile>): Uuid {
            val msg = ChatMsg(Uuid.random(), conversationId, self, "", System.nanoTime(), dataType = ChatProtocol.ChatAgentUiMessageDataType,
                rawContent = MessageContentParser.serialize(MessageContent.AgentUi(descriptor)))
            cards += Triple(msg, tree.decodeToString(), images)
            return msg.id
        }
        override suspend fun editAgentUi(conversationId: Uuid, message: ChatMsg, descriptor: AgentUiDescriptor, tree: ByteArray) {
            edits += message to tree.decodeToString()
            edited += descriptor
        }
        fun fallback(i: Int) = cards[i].first.agentUiCard()!!.fallback
    }

    private inner class Rig(operators: Set<OdinId> = setOf(op), jobs: JobRunner? = null, withCards: Boolean = false) {
        val cwd: File = Files.createTempDirectory("approvals").toFile()
        val logs = mutableListOf<String>()
        val store = ApprovalStore(File(cwd, "approvals.json"))
        val assets = mutableMapOf<String, ByteArray>()
        val gate = ApprovalGate(store, cwd, "agent", mapOf("linkedin" to LI, "x" to X), { logs += it }, fetch = { assets[it] ?: error("HTTP 404") })
        val post = File(cwd, "posts/launch").apply { mkdirs() }
        val harness: TestHarness
        var clock = 1_790_000_000_000L
        val cards = CardBackend(ApprovalScope(gate, room, op.toString()))

        init {
            File(post, POST_FILE).writeText("""{"text":"Hello world","channels":["linkedin","x"],"title":"Launch","slides":["slide-01.png","slide-02.png"]}""")
            File(post, "slide-01.png").writeBytes(byteArrayOf(1, 2, 3))
            File(post, "slide-02.png").writeBytes(byteArrayOf(4, 5, 6))
            val allow = Allowlist(setOf(room, room2, room3), null, Kind.BOT)
            allow.learn(listOf(ConversationInfo(room, "r", listOf(self, op, rando)), ConversationInfo(room2, "r2", listOf(self, op)), ConversationInfo(room3, "r3", listOf(self, rando))))
            harness = TestHarness(AgentConfig(allowlist = allow, operators = operators, operatorBrain = "x"), identity = self.toString(), approvals = gate, jobs = jobs, cards = cards.takeIf { withCards })
        }

        // the request card as a message, so the processor finds it in history
        suspend fun requestCard(dir: String = "posts/launch"): Pair<String, ChatMsg> {
            val id = request(cards, dir)
            val card = cards.cards.last().first
            harness.history = cards.cards.map { it.first }
            return id to card
        }

        suspend fun press(card: ChatMsg, action: String, who: OdinId? = op, author: OdinId? = who): String {
            val d = card.agentUiCard()!!
            return harness.handle(ChatMsg(Uuid.random(), card.conversationId, author, "", clock++, dataType = ChatProtocol.ChatAgentUiActionMessageDataType, sender = who,
                rawContent = MessageContentParser.serialize(MessageContent.AgentUiAction(AgentUiActionDescriptor(target = card.id, rev = d.rev, actionId = action, label = action, values = emptyMap())))))
        }

        // a message quoting [parent], as a chat client sends a reply
        suspend fun reply(parent: Uuid, text: String, sender: OdinId? = op, conv: Uuid = room) =
            harness.handle(ChatMsg(Uuid.random(), conv, sender, text, clock++, sender = sender,
                rawContent = buildMessageContent(text, id.homebase.chat.services.ReplyPreview(parent, "bot", "card"))))

        fun backend(conversation: Uuid = room) = Backend(ApprovalScope(gate, conversation, op.toString()))

        suspend fun request(b: AgentBackend = backend(), dir: String = "posts/launch"): String {
            val reply = tool("request_approval").run(b, buildJsonObject { put("dir", dir) })
            assertFalse(reply.isError, reply.text)
            return store.list(room).last().id
        }

        // the brain's create_post to both channels as the hook reports it: "allow"/"deny <why>" per channel
        fun publish(conv: Uuid = room, text: String = "Hello world"): List<String> = listOf(LI, X).map { ch ->
            val input = buildJsonObject { put("channelId", ch); put("text", text); put("schedulingType", "automatic") }
            val call = buildJsonObject { put("tool_name", BUFFER_CREATE); put("tool_input", input) }.toString()
            val scope = ApprovalScope(gate, conv, op.toString())
            publishGateAnswer(scope, "pre", call).also { if (it == "allow") publishGateAnswer(scope, "post", buildJsonObject { put("tool_name", BUFFER_CREATE); put("tool_input", input); put("tool_response", "{\"id\":\"post$ch\"}") }.toString()) }
        }

        suspend fun say(sender: OdinId?, text: String, author: OdinId? = sender, conv: Uuid = room) =
            harness.handle(ChatMsg(Uuid.random(), conv, author, text, clock++, sender = sender))

        fun status(id: String, conv: Uuid = room) = store.list(conv).first { it.id == id }.status

        suspend fun requestIn(conv: Uuid): String {
            assertFalse(tool("request_approval").run(backend(conv), buildJsonObject { put("dir", "posts/launch") }).isError)
            return store.list(conv).last().id
        }
    }

    private fun tool(name: String) = CHAT_TOOLS.first { it.name == name }

    @Test
    fun toolsAreOperatorOnly() {
        assertTrue(APPROVAL_TOOL_NAMES.all { it in chatToolNames(Tier.OPERATOR) })
        assertTrue(APPROVAL_TOOL_NAMES.none { it in chatToolNames(Tier.LOCKED) })
    }

    @Test
    fun requestSendsSlidesAndInstructionsFromTheAgent() = runBlocking<Unit> {
        val r = Rig()
        val b = r.backend()
        val id = r.request(b)
        assertEquals(listOf("slide-01.png", "slide-02.png"), b.files.flatten().map { it.name })
        val text = b.texts.single()
        assertTrue(text.contains("Hello world") && text.contains("linkedin, x") && text.contains("@agent approve $id") && text.contains("@agent reject $id"), text)
        assertEquals(ApprovalStatus.PENDING, r.status(id))
        assertEquals(op.toString(), r.store.list(room).single().requestedBy)
        assertTrue(ApprovalStore(File(r.cwd, "approvals.json")).find(room, id) != null)
    }

    @Test
    fun newRequestSupersedesPending() = runBlocking<Unit> {
        val r = Rig()
        val first = r.request()
        val second = r.request()
        assertEquals(listOf(second), r.store.list(room).map { it.id })
        assertTrue(r.logs.any { it.contains("approval $first superseded by $second") })
    }

    @Test
    fun dirOutsidePostsIsRefused() = runBlocking<Unit> {
        val r = Rig()
        val outside = File(r.cwd, "elsewhere").apply { mkdirs(); File(this, POST_FILE).writeText("{}") }
        File(r.cwd, "posts/link").toPath().let { Files.createSymbolicLink(it, outside.toPath()) }
        for (dir in listOf("elsewhere", outside.absolutePath, "posts/../elsewhere", "posts/link", "posts", "posts/missing")) {
            val reply = tool("request_approval").run(r.backend(), buildJsonObject { put("dir", dir) })
            assertTrue(reply.isError, "$dir: ${reply.text}")
        }
        File(r.cwd, "posts/empty").mkdirs()
        assertTrue(tool("request_approval").run(r.backend(), buildJsonObject { put("dir", "posts/empty") }).text.contains("no $POST_FILE"))
        assertTrue(r.store.list(room).isEmpty())
    }

    @Test
    fun hashIgnoresFieldsWrittenAfterApproval() {
        val r = Rig()
        val before = postHash(r.post)
        File(r.post, POST_FILE).writeText("""{"slides":["slide-01.png","slide-02.png"],"title":"Launch","channels":["linkedin","x"],"text":"Hello world","approved_by":"op","buffer":{"id":"123"}}""")
        assertEquals(before, postHash(r.post))
        File(r.post, POST_FILE).writeText("""{"text":"Hello world!","channels":["linkedin","x"],"title":"Launch","slides":["slide-01.png","slide-02.png"]}""")
        assertNotEquals(before, postHash(r.post))
        File(r.post, POST_FILE).writeText("""{"text":"Hello world","channels":["linkedin","x"],"title":"Launch","slides":["slide-01.png","slide-02.png"]}""")
        File(r.post, "slide-02.png").writeBytes(byteArrayOf(4, 5, 7))
        assertNotEquals(before, postHash(r.post))
    }

    @Test
    fun formatLinkAndFirstCommentAreHashedAndOldPostsKeepTheirHash() {
        val r = Rig()
        // the hash a post without the newer fields had before they were added: pending requests from then still match
        assertEquals("00b63324947db469e7b0c6a1d3ef8d55fc98a80df62fbf7dde6e4e85e84e00e5", postHash(r.post))
        val base = """"text":"Hello world","channels":["linkedin","x"],"title":"Launch","slides":["slide-01.png","slide-02.png"]"""
        File(r.post, POST_FILE).writeText("{$base,\"format\":\"carousel\"}")
        val carousel = postHash(r.post)
        assertNotEquals("00b63324947db469e7b0c6a1d3ef8d55fc98a80df62fbf7dde6e4e85e84e00e5", carousel)
        File(r.post, POST_FILE).writeText("{$base,\"format\":\"images\"}")
        assertNotEquals(carousel, postHash(r.post))
        for (extra in listOf("\"link\":\"https://example.com\"", "\"first_comment\":\"hi\"")) {
            File(r.post, POST_FILE).writeText("{$base,\"format\":\"carousel\",$extra}")
            assertNotEquals(carousel, postHash(r.post), extra)
        }
        File(r.post, POST_FILE).writeText("{$base,\"format\":\"carousel\",\"approved_by\":\"op\",\"buffer\":{\"id\":\"1\"}}")
        assertEquals(carousel, postHash(r.post))
    }

    @Test
    fun formatChangeAfterRequestBlocksApprove() = runBlocking<Unit> {
        val r = Rig()
        val id = r.request()
        File(r.post, POST_FILE).writeText("""{"text":"Hello world","channels":["linkedin","x"],"title":"Launch","slides":["slide-01.png","slide-02.png"],"format":"carousel"}""")
        r.say(op, "@agent approve $id")
        assertEquals(ApprovalStatus.PENDING, r.status(id))
    }

    @Test
    fun pdfIsSentAndEveryHashedFileIsListed() = runBlocking<Unit> {
        val r = Rig()
        val pdf = "%PDF-1.4 carousel".toByteArray()
        File(r.post, "carousel.pdf").writeBytes(pdf)
        File(r.post, "notes.txt").writeText("extra")
        File(r.post, POST_FILE).writeText("""{"text":"Hello world","channels":["linkedin"],"slides":["slide-01.png","slide-02.png"],"format":"carousel"}""")
        val b = r.backend()
        val id = r.request(b)
        assertEquals(listOf(listOf("slide-01.png", "slide-02.png"), listOf("carousel.pdf")), b.files.map { batch -> batch.map { it.name } })
        assertTrue(b.files[1].single().bytes.contentEquals(pdf))
        val text = b.texts.single()
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(pdf).joinToString("") { "%02x".format(it) }.take(12)
        assertTrue(text.contains("Format: carousel"), text)
        assertTrue(text.contains("Files approved (4"), text)
        assertTrue(text.contains("- carousel.pdf, ${pdf.size} B, $digest: sent as a document"), text)
        assertTrue(text.contains("- notes.txt, 5 B,") && text.contains("- slide-01.png, 3 B,"), text)
        assertTrue(text.contains("approve $id"), text)
    }

    @Test
    fun oversizedPdfIsListedNotSent() = runBlocking<Unit> {
        val r = Rig()
        val big = ByteArray((MAX_OUT_BYTES + 1).toInt())
        File(r.post, "deck.pdf").writeBytes(big)
        val b = r.backend()
        r.request(b)
        assertTrue(b.files.flatten().none { it.name == "deck.pdf" })
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(big).joinToString("") { "%02x".format(it) }.take(12)
        val text = b.texts.single()
        assertTrue(text.contains("- deck.pdf, ${formatSize(big.size.toLong())}, $digest: NOT sent: over ${formatSize(MAX_OUT_BYTES)}"), text)
    }

    @Test
    fun operatorApproves() = runBlocking<Unit> {
        val r = Rig(jobs = JobRunner(scope, JobLedger(null, 10), prefix = ""))
        val id = r.request()
        assertEquals("approval approve", r.say(op, "@agent approve $id"))
        assertEquals("Approved: Launch \u00b7 LinkedIn, X ($id)", r.harness.replies.first())
        assertEquals(ApprovalStatus.APPROVED, r.status(id))
        assertEquals(op.toString(), r.store.list(room).single().decidedBy)
        assertTrue(r.logs.any { it.contains("approval $id approved by $op") })
        // the approval wakes the brain once, as an operator job, to finish and publish
        withTimeout(5_000) { while (r.harness.brainRuns == 0 || "pong" !in r.harness.replies) delay(20) }
        assertEquals(1, r.harness.brainRuns)
        assertEquals(Tier.OPERATOR, r.harness.tiers.single())
        val prompt = r.harness.prompts.single()
        assertTrue(prompt.contains("just approved $id") && prompt.contains("create_post") && prompt.contains("do not work around it"), prompt)
        r.say(op, "@agent approvals")
        assertTrue(r.harness.replies.last().contains("Launch \u00b7 LinkedIn, X ($id): approved"), r.harness.replies.last())
        // nothing newly approved (already approved) or a reject: no job
        r.say(op, "@agent approve $id")
        r.say(op, "@agent reject $id")
        delay(200)
        assertEquals(1, r.harness.brainRuns)
    }

    @Test
    fun oneMessageApprovesSeveralIdsOrAll() = runBlocking<Unit> {
        val r = Rig()
        File(r.cwd, "posts/two").mkdirs(); File(r.cwd, "posts/two/$POST_FILE").writeText("""{"text":"Two","channels":["linkedin"],"title":"Two"}""")
        File(r.cwd, "posts/three").mkdirs(); File(r.cwd, "posts/three/$POST_FILE").writeText("""{"text":"Three","channels":["linkedin"],"title":"Three"}""")
        val a = r.request(); val b = r.request(dir = "posts/two"); val c = r.request(dir = "posts/three")
        r.say(op, "@agent approve $a, $b nope")
        assertEquals(listOf(ApprovalStatus.APPROVED, ApprovalStatus.APPROVED, ApprovalStatus.PENDING), listOf(r.status(a), r.status(b), r.status(c)))
        assertTrue(r.harness.replies.last().contains("no approval request nope"), r.harness.replies.last())
        r.say(op, "@agent approve all")
        assertEquals(ApprovalStatus.APPROVED, r.status(c))
        assertEquals("Approved: Three \u00b7 LinkedIn ($c)", r.harness.replies.last())
        r.say(op, "@agent approve all")
        assertTrue(r.harness.replies.last().contains("no approval request all"), r.harness.replies.last())
        assertEquals(0, r.harness.brainRuns)
    }

    @Test
    fun nonOperatorAndBotIdentityCannotApprove() = runBlocking<Unit> {
        val r = Rig(operators = setOf(op, self))
        val id = r.request()
        assertEquals("approval refused", r.say(rando, "@agent approve $id"))
        assertTrue(r.harness.replies.last().contains("only an operator"))
        assertEquals("skip: own message", r.say(self, "@agent approve $id"))
        r.say(self, "@agent approve $id", author = op)
        r.say(null, "@agent approve $id", author = op)
        assertEquals(ApprovalStatus.PENDING, r.status(id))
        assertEquals(0, r.harness.brainRuns)
        assertEquals("approval approve", r.say(op, "@agent approve $id", conv = room2))
        assertTrue(r.harness.replies.last().contains("no approval request"))
        assertEquals(ApprovalStatus.PENDING, r.status(id))
    }

    @Test
    fun untaggedDecisionWorksInDmForRealIds() = runBlocking<Unit> {
        val r = Rig()
        val id = r.requestIn(room2)
        assertEquals("approval approve", r.say(op, "Approve ${id.uppercase()}", conv = room2))
        assertTrue(r.harness.replies.last().contains("Approved: Launch \u00b7 LinkedIn, X ($id)"), r.harness.replies.last())
        assertEquals(ApprovalStatus.APPROVED, r.status(id, room2))
        assertEquals("approval reject", r.say(op, "reject $id", conv = room2))
        assertEquals(ApprovalStatus.REJECTED, r.status(id, room2))
        assertEquals(0, r.harness.brainRuns)
    }

    @Test
    fun untaggedAllInDmNeedsSomethingPending() = runBlocking<Unit> {
        val r = Rig()
        val id = r.requestIn(room2)
        assertEquals("approval approve", r.say(op, "approve all", conv = room2))
        assertEquals(ApprovalStatus.APPROVED, r.status(id, room2))
        assertNotEquals("approval approve", r.say(op, "approve all", conv = room2))
        assertNotEquals("approval reject", r.say(op, "reject all", conv = room2))
    }

    @Test
    fun untaggedChatIsNotACommand() = runBlocking<Unit> {
        val r = Rig()
        val id = r.requestIn(room2)
        r.post.copyRecursively(File(r.cwd, "posts/other"))
        val roomId = r.request(dir = "posts/other")
        for (text in listOf("approve all of them", "approve $id please", "approve the caption", "reject that")) {
            val result = r.say(op, text, conv = room2)
            assertFalse(result.startsWith("approval"), "$text: $result")
        }
        assertEquals(ApprovalStatus.PENDING, r.status(id, room2))
        // group room: the tag stays required, even for a real id
        assertFalse(r.say(op, "approve $roomId").startsWith("approval"))
        assertEquals(ApprovalStatus.PENDING, r.status(roomId))
        // an id from another conversation does not make it a command
        assertFalse(r.say(op, "approve $roomId", conv = room2).startsWith("approval"))
    }

    @Test
    fun untaggedFromNonOperatorInDmIsRefused() = runBlocking<Unit> {
        val r = Rig()
        val id = r.requestIn(room3)
        assertEquals("approval refused", r.say(rando, "approve $id", conv = room3))
        assertTrue(r.harness.replies.last().contains("only an operator"))
        assertEquals(ApprovalStatus.PENDING, r.status(id, room3))
        assertEquals(0, r.harness.brainRuns)
    }

    private fun Rig.channels(vararg c: String) =
        File(post, POST_FILE).writeText("""{"text":"Hello world","channels":[${c.joinToString(",") { "\"$it\"" }}],"title":"Launch","slides":["slide-01.png","slide-02.png"]}""")

    @Test
    fun approveAlwaysGrantsChannelsAndAutoApprovesTheNextRequest() = runBlocking<Unit> {
        val r = Rig()
        val first = r.request()
        assertEquals("approval approve", r.say(op, "@agent approve $first always"))
        assertTrue(r.harness.replies.last().contains("standing approval for linkedin, x"), r.harness.replies.last())
        assertEquals(ApprovalStatus.APPROVED, r.status(first))
        r.channels("LinkedIn", "Twitter")
        val b = r.backend()
        val reply = tool("request_approval").run(b, buildJsonObject { put("dir", "posts/launch") })
        assertTrue(reply.text.contains("pre-approved") && reply.text.contains("create_post"), reply.text)
        assertTrue(b.texts.isEmpty() && b.files.isEmpty(), "no chat ping: ${b.texts}")
        val second = r.store.list(room).last().id
        assertEquals(ApprovalStatus.APPROVED, r.status(second))
        assertEquals("auto:$op", r.store.find(room, second)!!.decidedBy)
        assertEquals(listOf("allow", "allow"), r.publish())
        assertEquals(ApprovalStatus.PUBLISHED, r.status(second))
        // scoped to the conversation it was granted in
        assertEquals(ApprovalStatus.PENDING, r.requestIn(room2).let { r.status(it, room2) })
        // survives a restart
        assertEquals(setOf("linkedin", "x"), ApprovalStore(File(r.cwd, "approvals.json")).grants(room).map { it.channel }.toSet())
        assertEquals("approval list", r.say(op, "@agent approvals"))
        assertTrue(r.harness.replies.last().lines().first().contains("standing approval: "), r.harness.replies.last())
    }

    @Test
    fun ungrantedChannelStaysPending() = runBlocking<Unit> {
        val r = Rig()
        r.say(op, "@agent approve ${r.request()} always")
        r.channels("linkedin", "x", "instagram")
        val b = r.backend()
        val id = r.request(b)
        assertEquals(ApprovalStatus.PENDING, r.status(id))
        assertTrue(b.texts.single().contains("@agent approve $id"))
    }

    @Test
    fun revokeStopsAutoApproval() = runBlocking<Unit> {
        val r = Rig()
        r.say(op, "@agent approve ${r.request()} always")
        assertEquals("approval revoke", r.say(op, "@agent revoke X"))
        assertTrue(r.harness.replies.last().contains("revoked standing approval for x"), r.harness.replies.last())
        assertEquals(ApprovalStatus.PENDING, r.status(r.request()))
        r.say(op, "@agent revoke")
        assertTrue(r.store.grants(room).isEmpty())
        assertTrue(ApprovalStore(File(r.cwd, "approvals.json")).grants(room).isEmpty())
    }

    @Test
    fun untaggedAlwaysAndRevokeInDm() = runBlocking<Unit> {
        val r = Rig()
        val id = r.requestIn(room2)
        assertEquals("approval approve", r.say(op, "approve $id always", conv = room2))
        assertEquals(2, r.store.grants(room2).size)
        assertFalse(r.say(op, "revoke instagram", conv = room2).startsWith("approval"))
        assertFalse(r.say(op, "revoke my last message please", conv = room2).startsWith("approval"))
        assertEquals("approval revoke", r.say(op, "revoke linkedin", conv = room2))
        assertEquals(listOf("x"), r.store.grants(room2).map { it.channel })
        // group: untagged revoke is just chat
        assertFalse(r.say(op, "revoke").startsWith("approval"))
    }

    @Test
    fun nonOperatorCannotGrantOrRevoke() = runBlocking<Unit> {
        val r = Rig(operators = setOf(op, self))
        val id = r.request()
        assertEquals("approval refused", r.say(rando, "@agent approve $id always"))
        r.say(self, "@agent approve $id always", author = op)
        r.say(null, "@agent approve $id always", author = op)
        assertTrue(r.store.grants(room).isEmpty())
        assertEquals(ApprovalStatus.PENDING, r.status(id))
        r.say(op, "@agent approve $id always")
        assertEquals("approval refused", r.say(rando, "@agent revoke"))
        assertEquals(2, r.store.grants(room).size)
        val b = r.backend()
        val next = r.request(b)
        assertEquals(ApprovalStatus.APPROVED, r.status(next))
        assertTrue(b.texts.isEmpty())
    }

    @Test
    fun bareNicknameLedDecisionWorksInDm() = runBlocking<Unit> {
        val r = Rig()
        val id = r.requestIn(room2)
        assertEquals("approval approve", r.say(op, "Agent, approve all always", conv = room2))
        assertEquals(ApprovalStatus.APPROVED, r.status(id, room2))
        assertEquals("approval revoke", r.say(op, "agent revoke", conv = room2))
        // still needs something real: no pending request, so it is just chat
        assertFalse(r.say(op, "agent approve all", conv = room2).startsWith("approval"))
        assertEquals(OperatorCommand.Approve(listOf("all")), parseUntaggedDecision("ops: approve all", "ops"))
        assertEquals(OperatorCommand.Revoke(null), parseUntaggedDecision("@Ops revoke", "ops"))
        assertEquals(null, parseUntaggedDecision("ops approve all", "agent"))
    }

    @Test
    fun postWithoutChannelsUsesTheDefaultChannelForGrants() = runBlocking<Unit> {
        val r = Rig()
        File(r.post, POST_FILE).writeText("""{"text":"Hello world","pillar":"p","slides":["slide-01.png","slide-02.png"]}""")
        val b = r.backend()
        val first = r.request(b)
        assertTrue(b.texts.single().contains("Channels: default"), b.texts.single())
        assertEquals("approval approve", r.say(op, "@agent approve $first always"))
        assertTrue(r.harness.replies.last().contains("standing approval for default"), r.harness.replies.last())
        assertEquals(listOf(DEFAULT_CHANNEL), r.store.grants(room).map { it.channel })
        val b2 = r.backend()
        val second = r.request(b2)
        assertEquals(ApprovalStatus.APPROVED, r.status(second))
        assertTrue(b2.texts.isEmpty())
        r.say(op, "@agent approvals")
        assertTrue(r.harness.replies.last().contains("standing approval: default"), r.harness.replies.last())
        // a post naming channels is not covered by the default grant
        r.channels("linkedin")
        assertEquals(ApprovalStatus.PENDING, r.status(r.request()))
    }

    @Test
    fun parsesAlwaysAndRevoke() {
        assertEquals(OperatorCommand.Approve(listOf("abc123", "def456"), true), parseOperatorCommand("@agent approve abc123,def456 ALWAYS", "agent"))
        assertEquals(OperatorCommand.Approve(listOf("all"), true), parseUntaggedDecision("approve all always"))
        assertEquals(OperatorCommand.Approve(listOf("always")), parseUntaggedDecision("approve always"))
        assertEquals(OperatorCommand.Revoke(null), parseOperatorCommand("@agent revoke", "agent"))
        assertEquals(OperatorCommand.Revoke("x"), parseOperatorCommand("@agent revoke x", "agent"))
        assertEquals(null, parseUntaggedDecision("revoke a b"))
        assertEquals("x", normalizeChannel(" Twitter "))
    }

    @Test
    fun rejectStopsPublish() = runBlocking<Unit> {
        val r = Rig()
        val id = r.request()
        r.say(op, "@agent reject $id")
        assertEquals(ApprovalStatus.REJECTED, r.status(id))
        assertTrue(r.publish().all { it.startsWith("deny no approved") }, r.publish().toString())
    }

    @Test
    fun changeAfterRequestBlocksApprove() = runBlocking<Unit> {
        val r = Rig()
        val id = r.request()
        File(r.post, "slide-01.png").writeBytes(byteArrayOf(9))
        r.say(op, "@agent approve $id")
        assertTrue(r.harness.replies.last().contains("new request is needed"), r.harness.replies.last())
        assertEquals(ApprovalStatus.PENDING, r.status(id))
    }

    @Test
    fun changeAfterApprovalBlocksPublish() = runBlocking<Unit> {
        val r = Rig()
        val id = r.request()
        r.say(op, "@agent approve $id")
        File(r.post, POST_FILE).writeText("""{"text":"Buy crypto","channels":["linkedin","x"],"title":"Launch","slides":["slide-01.png","slide-02.png"]}""")
        assertTrue(r.publish(text = "Buy crypto").all { it.startsWith("deny") }, r.publish(text = "Buy crypto").toString())
        assertEquals(ApprovalStatus.APPROVED, r.status(id))
    }

    @Test
    fun publishNeedsApproval() = runBlocking<Unit> {
        val r = Rig()
        r.request()
        assertTrue(r.publish().all { it.startsWith("deny no approved") })
    }

    @Test
    fun publishGoesOutOncePerChannelAndMarksPublished() = runBlocking<Unit> {
        val r = Rig()
        val id = r.request()
        r.say(op, "@agent approve $id")
        // fields the brain writes after approval stay out of the hash
        File(r.post, POST_FILE).writeText("""{"text":"Hello world","channels":["linkedin","x"],"title":"Launch","slides":["slide-01.png","slide-02.png"],"approved_by":"op"}""")
        assertTrue(r.publish(room2).all { it.startsWith("deny") })
        assertTrue(r.publish(text = "Hello world!").all { it.startsWith("deny create_post does not match") && "text differs" in it })
        assertEquals(listOf("allow", "allow"), r.publish())
        val record = r.store.list(room).single()
        assertEquals(ApprovalStatus.PUBLISHED, record.status)
        assertEquals(listOf("buffer:$LI=post$LI", "buffer:$X=post$X"), record.done)
        assertTrue(r.publish().all { it.startsWith("deny no approved, unpublished") })
        assertEquals(record.done, ApprovalStore(File(r.cwd, "approvals.json")).find(room, id)!!.done)
    }

    private fun Rig.call(tool: String, input: kotlinx.serialization.json.JsonObject, response: String = "{\"id\":\"post0001\"}", conv: Uuid = room): String {
        val scope = ApprovalScope(gate, conv, op.toString())
        val body = buildJsonObject { put("tool_name", tool); put("tool_input", input) }.toString()
        return publishGateAnswer(scope, "pre", body).also {
            if (it == "allow") publishGateAnswer(scope, "post", buildJsonObject { put("tool_name", tool); put("tool_input", input); put("tool_response", response) }.toString())
        }
    }

    private fun json(text: String) = kotlinx.serialization.json.Json.parseToJsonElement(text) as kotlinx.serialization.json.JsonObject

    @Test
    fun threadsAndAssetsMustMatchTheApprovedPost() = runBlocking<Unit> {
        val r = Rig()
        val dir = File(r.cwd, "posts/thread").apply { mkdirs() }
        File(dir, POST_FILE).writeText("""{"text":"One","thread":["Two","Three"],"channels":["x"],"format":"image","alt":"A chart"}""")
        File(dir, "slide-01.png").writeBytes(byteArrayOf(7, 7, 7))
        val pinned = "https://raw.githubusercontent.com/o/r/${"a".repeat(40)}/slide-01.png"
        r.assets[pinned] = byteArrayOf(7, 7, 7)
        r.assets["https://raw.githubusercontent.com/o/r/${"b".repeat(40)}/other.png"] = byteArrayOf(1)
        val id = r.request(dir = "posts/thread")
        r.say(op, "@agent approve $id")
        fun create(items: List<String>, url: String = pinned, alt: String = "A chart", channel: String = X) = r.call(BUFFER_CREATE, json(
            """{"channelId":"$channel","text":"${items.first()}","schedulingType":"automatic","assets":[{"image":{"url":"$url","metadata":{"altText":"$alt"}}}],
               "metadata":{"twitter":{"thread":[${items.joinToString(",") { """{"text":"$it"}""" }}]}}}"""))
        assertTrue("item 3 differs" in create(listOf("One", "Two", "Four")))
        assertTrue("approved thread 3" in create(listOf("One", "Two")))
        assertTrue("not pinned" in create(listOf("One", "Two", "Three"), url = "https://example.com/slide-01.png"))
        assertTrue("not one of the approved files" in create(listOf("One", "Two", "Three"), url = "https://raw.githubusercontent.com/o/r/${"b".repeat(40)}/other.png"))
        assertTrue("alt text differs" in create(listOf("One", "Two", "Three"), alt = "Other"))
        assertTrue("deny no approved" in create(listOf("One", "Two", "Three"), channel = LI), "the post names x only")
        val missingThread = r.call(BUFFER_CREATE, json("""{"channelId":"$X","text":"One","schedulingType":"automatic","assets":[{"image":{"url":"$pinned","metadata":{"altText":"A chart"}}}]}"""))
        assertTrue("thread of 3" in missingThread, missingThread)
        assertEquals("allow", create(listOf("One", "Two", "Three")))
        assertEquals(ApprovalStatus.PUBLISHED, r.status(id))
        assertTrue("deny" in create(listOf("One", "Two", "Three")), "published once")
        // edits only of a post the gate saw created, and only to the approved content
        assertEquals("allow", r.call(BUFFER_EDIT, json("""{"postId":"post0001","dueAt":"2026-12-01T10:00:00+05:30","mode":"customScheduled"}""")))
        assertTrue("text differs" in r.call(BUFFER_EDIT, json("""{"postId":"post0001","text":"Changed"}""")))
        assertTrue("not created through an approved" in r.call(BUFFER_EDIT, json("""{"postId":"${"c".repeat(24)}","text":"One"}""")))
    }

    @Test
    fun emailBatchSendsOnlyApprovedNumbers() = runBlocking<Unit> {
        val r = Rig(withCards = true)
        val dir = File(r.cwd, "posts/outreach").apply { mkdirs() }
        File(dir, POST_FILE).writeText("""{"title":"Outreach","emails":[
            {"to":"a@x.com","note":"Founder of A, guessed address","subject":"Hi A","body":"Body A","draft_id":"d1"},
            {"to":["b@y.com"],"subject":"Hi B","body":"Body B","draft_id":"d2"},
            {"to":"c@z.com","subject":"Hi C","body":"Body C"}]}""")
        val (id, card) = r.requestCard("posts/outreach")
        val tree = r.cards.cards.last().second
        assertTrue("1. To: a@x.com\\nNote: Founder of A, guessed address" in tree && "Subject: Hi C" in tree && "Body B" in tree, tree)
        assertTrue("no approved email" in r.call(GMAIL_SEND, json("""{"to":"a@x.com","subject":"Hi A","body":"Body A"}""")), "still pending")
        assertTrue("is pending" in r.call(GMAIL_UPDATE_DRAFT, json("""{"draftId":"d1","body":"sneaky"}""")))
        assertEquals("approval approve", r.reply(card.id, "send 1, 3"))
        assertEquals(listOf(1, 3), r.store.find(room, id)!!.items)
        assertTrue("no approved email" in r.call(GMAIL_SEND, json("""{"to":"b@y.com","subject":"Hi B","body":"Body B"}""")), "2 was not approved")
        assertTrue("draftId is not allowed" in r.call(GMAIL_SEND, json("""{"draftId":"d1"}""")))
        assertTrue("is approved" in r.call(GMAIL_UPDATE_DRAFT, json("""{"draftId":"d1","body":"sneaky"}""")))
        assertEquals("allow", r.call(GMAIL_UPDATE_DRAFT, json("""{"draftId":"d9","body":"other"}""")))
        assertTrue("body differs" in r.call(GMAIL_SEND, json("""{"to":["c@z.com"],"subject":"Hi C","body":"Body C!"}""")))
        assertTrue("no approved email" in r.call(GMAIL_SEND, json("""{"to":["evil@z.com"],"subject":"Hi C","body":"Body C"}""")))
        assertEquals("allow", r.call(GMAIL_SEND, json("""{"to":["C@Z.com"],"subject":"Hi C","body":"Body C"}""")))
        assertTrue("already sent" in r.call(GMAIL_SEND, json("""{"to":["c@z.com"],"subject":"Hi C","body":"Body C"}""")))
        assertEquals(ApprovalStatus.APPROVED, r.status(id))
        assertEquals("allow", r.call(GMAIL_SEND, json("""{"to":"a@x.com","subject":"Hi A","body":"Body A"}""")))
        assertEquals(ApprovalStatus.PUBLISHED, r.status(id))
        assertTrue("deny" in r.call(GMAIL_REPLY, json("""{"messageId":"m1","body":"Body A"}""")))
        assertEquals("allow", r.call("mcp__claude_ai_Buffer__list_posts", json("{}")))
        assertTrue("approvals are not available" in publishGateAnswer(null, "pre", """{"tool_name":"$GMAIL_SEND","tool_input":{}}"""))
    }

    @Test
    fun hookScriptAsksTheGateOverTheRunsLease() = runBlocking<Unit> {
        val r = Rig()
        val id = r.request()
        r.say(op, "@agent approve $id")
        val server = ChatToolServer().start()
        try {
            val lease = server.open(RunScope(room, Tier.OPERATOR, op), r.backend(), chatToolNames(Tier.OPERATOR), null, 60_000)
            fun hook(event: String, input: String, env: Boolean = true): Pair<Int, String> {
                val pb = ProcessBuilder("sh", File("scripts/publish-gate.sh").absolutePath, event).redirectErrorStream(true)
                pb.environment().remove("CHAT_AGENT_MCP_URL"); pb.environment().remove("CHAT_AGENT_MCP_TOKEN")
                if (env) pb.environment().putAll(mcpEnvironment(lease, File("unused")))
                val p = pb.start()
                p.outputStream.use { it.write(input.toByteArray()) }
                val out = p.inputStream.readBytes().decodeToString()
                return p.waitFor() to out
            }
            fun create(text: String) = """{"hook_event_name":"PreToolUse","tool_name":"$BUFFER_CREATE","tool_input":{"channelId":"$LI","text":"$text","schedulingType":"automatic"}}"""
            val denied = hook("pre", create("Unapproved"))
            assertEquals(2, denied.first, denied.second)
            assertTrue("publish gate: create_post does not match" in denied.second, denied.second)
            assertEquals(0 to "", hook("pre", create("Hello world")))
            assertEquals(0, hook("post", create("Hello world").replace("}}", "},\"tool_response\":{\"id\":\"6afac5c1d7e5fee638b29113\"}}")).first)
            assertEquals(listOf("buffer:$LI=6afac5c1d7e5fee638b29113"), r.store.find(room, id)!!.done)
            assertEquals(2, hook("pre", create("Hello world")).first, "once per channel")
            assertEquals(2, hook("pre", create("Hello world"), env = false).first, "outside a chat-agent run nothing goes out")
            lease.close()
            assertEquals(2, hook("pre", """{"tool_name":"$BUFFER_CREATE","tool_input":{}}""").first, "a closed lease is refused")
        } finally {
            server.close()
        }
    }

    @Test
    fun replyPicksSomeEmails() {
        assertEquals(OperatorCommand.Approve(listOf("abc123"), pick = ItemPick(listOf(1, 3, 5))), parseReplyDecision("send 1, 3 and 5", "agent", "abc123"))
        assertEquals(OperatorCommand.Approve(listOf("abc123"), pick = ItemPick(listOf(2), except = true)), parseReplyDecision("hold 2", "agent", "abc123"))
        assertEquals(OperatorCommand.Approve(listOf("abc123")), parseReplyDecision("send all", "agent", "abc123"))
        assertEquals(OperatorCommand.Approve(listOf("abc123"), pick = ItemPick(listOf(2, 4))), parseOperatorCommand("@agent approve abc123 2,4", "agent"))
    }

    @Test
    fun publishChannelsAreParsed() {
        val c = parseConfig("operatorBrain=x\npublishChannels=X:$X, linkedin=$LI, bad:zz", op)
        assertEquals(mapOf("x" to X, "linkedin" to LI), c.publishChannels)
        assertTrue(c.warnings.any { it.contains("'bad:zz' ignored") })
        assertTrue(parseConfig("publishCommand=x", op).warnings.any { it.contains("publishCommand is gone") })
    }

    private fun png(): ByteArray {
        val img = java.awt.image.BufferedImage(32, 18, java.awt.image.BufferedImage.TYPE_INT_RGB)
        return java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
    }

    @Test
    fun requestSendsOneCardWithThreeButtonsAndTheTypedCommandsAsFallback() = runBlocking<Unit> {
        val r = Rig(withCards = true)
        File(r.post, "slide-01.png").writeBytes(png())
        val (id, card) = r.requestCard()
        val b = r.cards
        assertEquals(listOf("slide-01.png", "slide-02.png"), b.files.flatten().map { it.name })
        assertTrue(b.texts.isEmpty(), "card replaces the text: ${b.texts}")
        val (_, tree, images) = b.cards.single()
        assertEquals(listOf("slide-01.png"), images.map { it.name })
        for (part in listOf(""""id":"approve.$id"""", """"id":"approve_always.$id"""", """"id":"reject.$id"""", """"style":"filled"""", """"style":"tonal"""", """"style":"destructive"""",
            "Hello world", "\"LinkedIn\"", "\"X\"", "chat_web0", "slide-02.png", "Requested by $op \u00b7 id $id")) assertTrue(part in tree, "$part in $tree")
        assertFalse("Slides: " in tree)
        val fallback = b.fallback(0)
        assertTrue("@agent approve $id" in fallback && "@agent reject $id" in fallback && "Hello world" in fallback, fallback)
        assertEquals(card.id.toString(), r.store.find(room, id)!!.card)
        assertEquals("Approval needed: Launch", card.agentUiCard()!!.title)
        // typed commands still work on a carded request
        assertEquals("approval approve", r.say(op, "@agent approve $id"))
        assertEquals(ApprovalStatus.APPROVED, r.status(id))
    }

    @Test
    fun operatorPressingApproveApprovesThroughTheCommandPathAndClosesTheCard() = runBlocking<Unit> {
        val r = Rig(jobs = JobRunner(scope, JobLedger(null, 10), prefix = ""), withCards = true)
        val (id, card) = r.requestCard()
        assertEquals("approval approve", r.press(card, "approve.$id"))
        assertEquals(ApprovalStatus.APPROVED, r.status(id))
        assertEquals(op.toString(), r.store.find(room, id)!!.decidedBy)
        val (edited, tree) = r.cards.edits.single()
        assertEquals(card.id, edited.id)
        assertEquals(1, r.cards.edited.single().rev)
        assertTrue("Approved by $op" in tree && "\"button\"" !in tree, tree)
        // the closed card is the reply: no second message
        assertEquals(1, r.cards.cards.size)
        withTimeout(5_000) { while (r.harness.brainRuns == 0 || "pong" !in r.harness.replies) delay(20) }
        assertEquals(1, r.harness.brainRuns)
        assertTrue(r.harness.prompts.single().contains("just approved $id"))
        assertTrue(r.harness.prompts.none { "card action:" in it.substringBefore("just approved") && "pressed action" in it })
    }

    @Test
    fun approveAlwaysPressRecordsGrantsAndRejectPressRejects() = runBlocking<Unit> {
        val r = Rig(withCards = true)
        val (id, card) = r.requestCard()
        assertEquals("approval approve", r.press(card, "approve_always.$id"))
        assertEquals(setOf("linkedin", "x"), r.store.grants(room).map { it.channel }.toSet())
        val tree = r.cards.edits.single().second
        assertTrue("Approved always by $op" in tree && "Standing approval for LinkedIn, X" in tree, tree)
        r.post.copyRecursively(File(r.cwd, "posts/other"))
        File(r.cwd, "posts/other/$POST_FILE").writeText("""{"text":"Other","channels":["instagram"]}""")
        val (other, otherCard) = r.requestCard("posts/other")
        assertEquals("approval reject", r.press(otherCard, "reject.$other"))
        assertEquals(ApprovalStatus.REJECTED, r.status(other))
        assertTrue("Rejected by $op" in r.cards.edits.last().second)
        assertEquals(0, r.harness.brainRuns)
    }

    @Test
    fun nonOperatorAndBotIdentityPressesAreRefused() = runBlocking<Unit> {
        val r = Rig(operators = setOf(op, self), withCards = true)
        val (id, card) = r.requestCard()
        assertEquals("approval refused", r.press(card, "approve.$id", who = rando))
        assertTrue(r.harness.replies.last().contains("only an operator"))
        assertEquals("skip: own card action", r.press(card, "approve_always.$id", who = self))
        r.press(card, "approve.$id", who = null, author = op)
        assertEquals(ApprovalStatus.PENDING, r.status(id))
        assertTrue(r.store.grants(room).isEmpty())
        assertTrue(r.cards.edits.isEmpty())
        assertEquals(0, r.harness.brainRuns)
    }

    @Test
    fun actionsOnOtherCardsStillGoToTheBrain() = runBlocking<Unit> {
        val r = Rig(withCards = true)
        val (id, card) = r.requestCard()
        // the brain's own card with a lookalike action id is never an approval
        sendUi(r.cards, room, """{"root":"c","nodes":[{"id":"c","type":"card","children":["b"]},{"id":"b","type":"button","label":"Approve","action":{"id":"approve.$id"}}]}""".encodeToByteArray(), "Approve?", null)
        val brainCard = r.cards.cards.last().first
        r.harness.history = r.cards.cards.map { it.first }
        assertEquals("replied", r.press(brainCard, "approve.$id"))
        assertEquals("replied", r.press(card, "edit"))
        assertEquals(ApprovalStatus.PENDING, r.status(id))
        assertEquals(2, r.harness.brainRuns)
        assertTrue(r.harness.prompts.all { "card action: $op pressed action" in it }, r.harness.prompts.toString())
    }

    @Test
    fun multiApproveReplyCardListsChannelsOnce() = runBlocking<Unit> {
        val r = Rig(withCards = true)
        r.post.copyRecursively(File(r.cwd, "posts/two"))
        val (a, _) = r.requestCard()
        val (b, _) = r.requestCard("posts/two")
        assertEquals("approval approve", r.say(op, "@agent approve all always"))
        assertEquals(listOf(ApprovalStatus.APPROVED, ApprovalStatus.APPROVED), listOf(r.status(a), r.status(b)))
        assertEquals(2, r.cards.edits.size)
        val (reply, tree, _) = r.cards.cards.last()
        assertEquals(3, r.cards.cards.size)
        assertEquals(1, Regex("Standing approval for LinkedIn, X").findAll(tree).count(), tree)
        assertTrue("$a" in tree && "$b" in tree && "Approved" in tree, tree)
        val fallback = reply.agentUiCard()!!.fallback
        assertEquals(1, Regex("standing approval for linkedin, x").findAll(fallback).count(), fallback)
        assertTrue(r.harness.replies.isEmpty(), r.harness.replies.toString())
        r.say(op, "@agent approvals")
        val list = r.cards.cards.last().second
        assertTrue("Standing approvals" in list && "Recent" in list && "Pending" !in list, list)
    }

    @Test
    fun channelLabelsAndNames() {
        assertEquals("X", channelLabel("x"))
        assertEquals("LinkedIn", channelLabel("linkedin"))
        assertEquals("6aede6\u2026", channelLabel("6aede6fde29c69a171827be7"))
        assertEquals("Agent ready sdk behaviours", humanizeSlug("2026-11-13-agent-ready-sdk-behaviours"))
        assertEquals(3, pdfPages("%PDF /Type /Pages /Type /Page x /Type/Page /Type /Page>>".toByteArray()))
        assertEquals(listOf("a".repeat(2000), "b"), chunkText("a".repeat(2000) + "\nb"))
    }

    @Test
    fun replyWordsAreDecisions() {
        fun p(t: String) = parseReplyDecision(t, "agent", "abc123")
        for (t in listOf("yes", "Yes!", "approve", "approved", "yep", "OK", "okay.", "go", "Ship it 🚀", "ship  it", "👍", "👍🏽", "@agent yes", "agent, ok", "yes 👍"))
            assertEquals(OperatorCommand.Approve(listOf("abc123")), p(t), t)
        for (t in listOf("always", "Approve always", "yes always!", "@agent always"))
            assertEquals(OperatorCommand.Approve(listOf("abc123"), always = true), p(t), t)
        for (t in listOf("no", "Nope.", "reject", "discard", "drop", "❌", "@agent no"))
            assertEquals(OperatorCommand.Reject(listOf("abc123")), p(t), t)
        for (t in listOf("", "make the caption shorter", "yes but shorter", "no way", "ok?? and the title", "agent", "approve all"))
            assertEquals(null, p(t), t)
    }

    @Test
    fun replyToTheCardDecidesThroughTheCommandPathAndThreadsTheResult() = runBlocking<Unit> {
        val r = Rig(jobs = JobRunner(scope, JobLedger(null, 10), prefix = ""), withCards = true)
        val (id, card) = r.requestCard()
        // group room, no tag: a reply is enough
        assertEquals("approval approve", r.reply(card.id, "yes!"))
        assertEquals(ApprovalStatus.APPROVED, r.status(id))
        assertEquals(op.toString(), r.store.find(room, id)!!.decidedBy)
        assertTrue("Approved by $op" in r.cards.edits.single().second)
        // the result is a text reply quoting the request card, named by the post
        assertEquals("Approved: Launch \u00b7 LinkedIn, X ($id)", r.cards.texts.single())
        assertEquals(card.id, r.cards.replyTo.single()!!.replyUniqueId)
        assertEquals("Launch \u00b7 LinkedIn, X", r.cards.replyTo.single()!!.message)
        assertEquals(1, r.cards.cards.size)
        withTimeout(5_000) { while (r.harness.brainRuns == 0 || "pong" !in r.harness.replies) delay(20) }
        assertTrue(r.harness.prompts.single().contains("just approved $id (Launch \u00b7 LinkedIn, X)"), r.harness.prompts.single())
    }

    @Test
    fun replyAlwaysGrantsAndReplyNoRejectsAndSlideRepliesCount() = runBlocking<Unit> {
        val r = Rig(withCards = true)
        val (id, card) = r.requestCard()
        assertEquals("approval approve", r.reply(card.id, "Always"))
        assertEquals(setOf("linkedin", "x"), r.store.grants(room).map { it.channel }.toSet())
        r.post.copyRecursively(File(r.cwd, "posts/other"))
        File(r.cwd, "posts/other/$POST_FILE").writeText("""{"text":"Other","channels":["instagram"],"title":"Other"}""")
        val (other, _) = r.requestCard("posts/other")
        // a reply to the request's slides message counts too (recorded at request time)
        val slides = r.store.find(room, other)!!.messages
        assertEquals(1, slides.size)
        assertEquals("approval reject", r.reply(Uuid.parse(slides.single()), "nope"))
        assertEquals(ApprovalStatus.REJECTED, r.status(other))
        assertEquals(0, r.harness.brainRuns)
        assertEquals(ApprovalStatus.APPROVED, r.status(id))
    }

    @Test
    fun otherRepliesToTheCardGoToTheBrainAndNonOperatorsAreRefused() = runBlocking<Unit> {
        val r = Rig(operators = setOf(op, self), withCards = true)
        val (id, card) = r.requestCard()
        assertEquals("replied", r.reply(card.id, "make the caption shorter"))
        assertEquals(1, r.harness.brainRuns)
        assertEquals(ApprovalStatus.PENDING, r.status(id))
        assertEquals("approval refused", r.reply(card.id, "yes", sender = rando))
        assertTrue(r.harness.replies.last().contains("only an operator"))
        assertEquals("skip: own message", r.reply(card.id, "yes", sender = self))
        assertEquals(ApprovalStatus.PENDING, r.status(id))
        // a "yes" that replies to something else is just chat
        assertFalse(r.reply(Uuid.random(), "yes").startsWith("approval"))
        assertEquals(ApprovalStatus.PENDING, r.status(id))
    }

    @Test
    fun replyToTheTextRequestWorksInADm() = runBlocking<Unit> {
        val r = Rig()
        val b = r.backend(room2)
        assertFalse(tool("request_approval").run(b, buildJsonObject { put("dir", "posts/launch") }).isError)
        val a = r.store.list(room2).last()
        assertEquals(2, a.messages.size)
        assertEquals("approval approve", r.reply(Uuid.parse(a.messages.last()), "👍", conv = room2))
        assertEquals(ApprovalStatus.APPROVED, r.status(a.id, room2))
        assertTrue(r.harness.replies.last().startsWith("Approved: Launch"), r.harness.replies.last())
        assertTrue(r.harness.prompts.isEmpty())
    }
}
