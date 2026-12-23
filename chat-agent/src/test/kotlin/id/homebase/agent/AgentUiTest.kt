package id.homebase.agent

import id.homebase.api.common.OdinId
import id.homebase.chat.agentui.AgentUiActionDescriptor
import id.homebase.chat.agentui.AgentUiDescriptor
import id.homebase.chat.services.ChatProtocol
import id.homebase.chat.services.content.MessageContent
import id.homebase.chat.services.content.MessageContentParser
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class AgentUiTest {
    private val bot = OdinId("bot.example.com")
    private val op = OdinId("op.example.com")
    private val rando = OdinId("rando.example.com")
    private val grp = Uuid.random()
    private var n = 0L

    private val tree = """{"root":"card","nodes":[
        {"id":"card","type":"card","children":["head","tone","caption","approve"]},
        {"id":"head","type":"text","style":"title","markdown":"Draft post"},
        {"id":"tone","type":"select","label":"Tone","options":[{"id":"casual","label":"Casual"},{"id":"formal","label":"Formal"}]},
        {"id":"caption","type":"textInput","label":"Caption","value":""},
        {"id":"approve","type":"button","label":"Approve","action":{"id":"approve","include":["tone","caption"]}}
    ]}"""

    private inner class Fake(val msgs: List<ChatMsg> = emptyList()) : AgentBackend {
        override val allowlist = Allowlist(setOf(grp), null, Kind.BOT).also { it.learn(listOf(ConversationInfo(grp, "room", listOf(bot, op)))) }
        override val self: OdinId get() = bot
        val sent = CopyOnWriteArrayList<Pair<AgentUiDescriptor, ByteArray>>()
        val edits = CopyOnWriteArrayList<Pair<ChatMsg, AgentUiDescriptor>>()
        override suspend fun messages(conversationId: Uuid, limit: Int, beforeMs: Long?) = msgs
        override suspend fun send(conversationId: Uuid, text: String, replyTo: id.homebase.chat.services.ReplyPreview?) = Uuid.random()
        override suspend fun sendAgentUi(conversationId: Uuid, descriptor: AgentUiDescriptor, tree: ByteArray, images: List<OutFile>): Uuid { sent += descriptor to tree; return Uuid.random() }
        override suspend fun editAgentUi(conversationId: Uuid, message: ChatMsg, descriptor: AgentUiDescriptor, tree: ByteArray) { edits += message to descriptor }
    }

    private fun args(vararg pairs: Pair<String, String>) = JsonObject(mapOf("conversationId" to JsonPrimitive(grp.toString())) + pairs.associate { it.first to JsonPrimitive(it.second) })

    private fun card(rev: Int, author: OdinId = bot, sender: OdinId? = null, title: String? = "Draft post") = ChatMsg(
        Uuid.random(), grp, author, "", ++n, dataType = ChatProtocol.ChatAgentUiMessageDataType, sender = sender,
        rawContent = MessageContentParser.serialize(MessageContent.AgentUi(AgentUiDescriptor(fallback = "Draft post for X", title = title, rev = rev))),
    )

    private fun action(target: Uuid, rev: Int, who: OdinId = op, values: Map<String, String> = mapOf("tone" to "casual", "caption" to "Spring is \"here\"")) = ChatMsg(
        Uuid.random(), grp, who, "", ++n, dataType = ChatProtocol.ChatAgentUiActionMessageDataType, sender = who,
        rawContent = MessageContentParser.serialize(MessageContent.AgentUiAction(AgentUiActionDescriptor(target = target, rev = rev, actionId = "approve", label = "Approve", values = values))),
    )

    @Test
    fun sendUiRefusesATreeWhosePrefilledInputsCouldNeverBeSent() = runBlocking {
        val fake = Fake()
        val long = "\u4E2D".repeat(1000)
        val overfull = """{"root":"r","nodes":[{"id":"r","type":"column","children":["a","go"]},""" +
            """{"id":"a","type":"textInput","label":"a","value":"$long"},""" +
            """{"id":"go","type":"button","label":"Go","action":{"id":"post","include":["a"]}}]}"""
        val reply = toolSendUi(fake, args("tree" to overfull, "fallback" to "x"))
        assertTrue(reply.isError)
        assertTrue(reply.text.contains("action post"), reply.text)
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun sendUiRefusesAnInvalidTreeWithTheDecodeReason() = runBlocking {
        val fake = Fake()
        val dup = toolSendUi(fake, args("tree" to """{"root":"a","nodes":[{"id":"a","type":"text","markdown":"x"},{"id":"a","type":"text","markdown":"y"}]}""", "fallback" to "x"))
        assertTrue(dup.isError)
        assertEquals("refused: tree is invalid: duplicate node id 'a'", dup.text)
        val noRoot = toolSendUi(fake, args("tree" to """{"root":"zz","nodes":[]}""", "fallback" to "x"))
        assertEquals("refused: tree is invalid: root 'zz' is not in nodes", noRoot.text)
        assertTrue(toolSendUi(fake, args("tree" to tree)).isError)
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun aRefusedTreeNamesTheOffendingNodeAndField() = runBlocking {
        val fake = Fake()
        fun refusal(nodes: String) = runBlocking { toolSendUi(fake, args("tree" to """{"root":"c","nodes":[{"id":"c","type":"card","children":["x"]},$nodes]}""", "fallback" to "x")).text }
        assertEquals("refused: tree is invalid: node t0 (text) puts its text in `text`, which is ignored; put the text in markdown", refusal("""{"id":"t0","type":"text","text":"Hello"}"""))
        assertEquals("refused: tree is invalid: node t0 (text) has no markdown; put the text in markdown", refusal("""{"id":"t0","type":"text"}"""))
        assertEquals("refused: tree is invalid: node b (button) has no label", refusal("""{"id":"b","type":"button","action":{"id":"go"}}"""))
        assertTrue(refusal("""{"id":"b","type":"button","label":"Go"}""").startsWith("refused: tree is invalid: node b (button) has no action"))
        assertTrue(refusal("""{"id":"b","type":"button","label":"Go","copy":"x","action":{"id":"go"}}""").contains("has both copy and action"))
        assertTrue(refusal("""{"id":"b","type":"button","label":"Go","copy":" "}""").contains("has an empty copy"))
        assertTrue(refusal("""{"id":"b","type":"button","label":"Go","copy":"${"a".repeat(2001)}"}""").contains("copy is over 2000"))
        assertTrue(fake.sent.isEmpty())
        // label + copy, no action: a valid copy button
        assertFalse(refusal("""{"id":"x","type":"button","label":"Copy id","copy":"abc123"}""").startsWith("refused"))
        fake.sent.clear()
        assertEquals("refused: tree is invalid: node i (image) payloadKey chat_web2 is out of range; this card has no images", refusal("""{"id":"i","type":"image","payloadKey":"chat_web2","alt":"a"}"""))
        assertTrue(refusal("""{"id":"z","type":"banner"}""").startsWith("refused: tree is invalid: node z has unknown type \"banner\"; use one of card, row"))
        assertTrue(fake.sent.isEmpty())
    }

    @Test
    fun theFewShotExamplesAreValidWellDesignedCardsInTheSendUiSchema() {
        val send = agentUiTools().first { it.name == SEND_UI_TOOL }
        val treeDoc = ((send.properties["tree"] as JsonObject)["description"] as JsonPrimitive).content
        assertEquals(4, CARD_EXAMPLES.size)
        for (e in CARD_EXAMPLES) {
            requireValidTree(e.tree.encodeToByteArray(), setOf("chat_web0", "chat_web1"))
            assertEquals(null, designMistake(e.tree.encodeToByteArray()), e.what)
            assertTrue(treeDoc.contains(e.tree), e.what)
        }
        // Claude Code drops a tool description past 4096 characters
        for (t in agentUiTools()) assertTrue(t.description.length < 4096, "${t.name} description is ${t.description.length} characters")
        assertTrue(treeDoc.length < 4096, "tree description is ${treeDoc.length} characters")
    }

    @Test
    fun aBadlyDesignedCardIsRefusedWithTheFix() = runBlocking {
        val fake = Fake()
        fun btn(id: String, label: String = "Go", action: String = id) = """{"id":"$id","type":"button","label":"$label","action":{"id":"$action"}}"""
        fun refusal(children: String, nodes: String) = runBlocking {
            toolSendUi(fake, args("tree" to """{"root":"c","nodes":[{"id":"c","type":"card","children":[$children]},$nodes]}""", "fallback" to "x")).text
        }
        assertEquals("refused: card design: the card has 4 action buttons (a, b, c2, d); keep at most 3 actions in one row at the bottom, turn a choice into a select and links into url buttons",
            refusal("\"r\"", """{"id":"r","type":"row","children":["a","b","c2","d"]},${btn("a")},${btn("b")},${btn("c2")},{"id":"d","type":"button","label":"Copy","copy":"x"}"""))
        assertTrue(refusal("\"t\"", """{"id":"t","type":"text","markdown":"${"a".repeat(701)}"}""")
            .startsWith("refused: card design: node t (text) is 701 characters; keep a text to a few lines (at most 700): split it into a listItem per item"))
        val link = "refused: card design: node b (button) \"%s\" is a link but sends an action; make it a link button with \"url\":\"https://...\" and no action"
        assertEquals(link.format("Invoice link"), refusal("\"b\"", btn("b", "Invoice link")))
        assertEquals(link.format("https://example.com"), refusal("\"b\"", btn("b", "https://example.com")))
        assertEquals(link.format("Invoice"), refusal("\"b\"", btn("b", "Invoice", "open_link.1042")))
        assertEquals("refused: card design: node c (card) stacks buttons a, b one per line; put the actions in one row at the bottom", refusal("\"a\",\"b\"", "${btn("a")},${btn("b")}"))
        assertTrue(fake.sent.isEmpty())
        // a copy button may say link; one button needs no row; actions in a row pass
        assertFalse(refusal("\"b\"", """{"id":"b","type":"button","label":"Copy link","copy":"https://example.com"}""").startsWith("refused"))
        assertFalse(refusal("\"a\"", btn("a", "Unlinked")).startsWith("refused"))
        assertFalse(refusal("\"r\"", """{"id":"r","type":"row","children":["a","b"]},${btn("a")},${btn("b")}""").startsWith("refused"))
        // link buttons in list items don't count as actions: 4 linked items plus 3 actions pass
        val items = (1..4).joinToString(",") { """{"id":"i$it","type":"listItem","title":"Item $it","trailing":"l$it"},{"id":"l$it","type":"button","label":"Open link","url":"https://example.com/$it"}""" }
        assertFalse(refusal("\"col\",\"r\"", """{"id":"col","type":"column","children":["i1","i2","i3","i4"]},$items,{"id":"r","type":"row","children":["a","b","c2"]},${btn("a")},${btn("b")},${btn("c2")}""").startsWith("refused"))
        assertEquals("refused: tree is invalid: node u (button) url must be an https:// link", refusal("\"u\"", """{"id":"u","type":"button","label":"Open","url":"http://example.com"}"""))
    }

    @Test
    fun aCardThatDoesSeveralJobsAtOnceIsRefused() {
        fun mistake(vararg nodes: String) = designMistake("""{"root":"c","nodes":[${nodes.joinToString(",")}]}""".encodeToByteArray())
        fun text(id: String, style: String = "body") = """{"id":"$id","type":"text","style":"$style","markdown":"x"}"""
        fun select(id: String, type: String = "select") = """{"id":"$id","type":"$type","label":"Q","options":[{"id":"y","label":"Yes"}]}"""
        // the Tikli launch card: a plan, three covers, three questions and a note on skills
        val texts = arrayOf(text("head", "title"), text("plan"), text("beta"), text("covers", "label"), text("skills", "caption"), text("from"))
        assertTrue(mistake(*texts, select("cover"), select("apple"), select("webkit"))!!.startsWith("the card asks 3 questions (cover, apple, webkit)"))
        assertTrue(mistake(*texts)!!.startsWith("the card has 5 text blocks (head, plan, beta, covers, from)"))
        assertEquals(null, mistake(*texts.dropLast(1).toTypedArray(), select("cover"), select("nets", "multiSelect")))
        // a copy button per list item is not an action
        val copies = (1..5).flatMap { listOf("""{"id":"i$it","type":"listItem","title":"Lead $it","trailing":"k$it"}""", """{"id":"k$it","type":"button","label":"Copy","copy":"draft $it"}""") }
        assertEquals(null, mistake(*copies.toTypedArray(), """{"id":"go","type":"button","label":"Go","action":{"id":"go"}}"""))
    }

    @Test
    fun editUiNamesTheOffendingNodeAndImagesOutOfRange() = runBlocking {
        val c = card(rev = 0)
        val fake = Fake(listOf(c))
        val reply = toolEditUi(fake, args("messageId" to c.id.toString(), "tree" to """{"root":"t0","nodes":[{"id":"t0","type":"text","text":"Updated"}]}"""))
        assertEquals("refused: tree is invalid: node t0 (text) puts its text in `text`, which is ignored; put the text in markdown", reply.text)
        assertEquals("node i (image) payloadKey chat_web3 is out of range; use one of chat_web0, chat_web1",
            treeMistake("""{"root":"i","nodes":[{"id":"i","type":"image","payloadKey":"chat_web3","alt":"a"}]}""".encodeToByteArray(), setOf("chat_web1", "chat_web0")))
        assertEquals(null, treeMistake(tree.encodeToByteArray(), emptySet()))
        val stacked = """{"root":"c","nodes":[{"id":"c","type":"card","children":["a","b"]},{"id":"a","type":"button","label":"A","action":{"id":"a"}},{"id":"b","type":"button","label":"B","action":{"id":"b"}}]}"""
        assertTrue(toolEditUi(fake, args("messageId" to c.id.toString(), "tree" to stacked)).text.startsWith("refused: card design: node c (card) stacks buttons a, b"))
        assertTrue(fake.edits.isEmpty())
    }

    @Test
    fun editUiSharesTheSchemaRulesOfSendUi() {
        val (send, edit) = agentUiTools().let { tools -> tools.first { it.name == SEND_UI_TOOL } to tools.first { it.name == EDIT_UI_TOOL } }
        assertTrue(edit.description.contains("text uses `markdown` (never `text`"), edit.description)
        assertTrue(edit.description.contains("Replace the whole tree") && edit.description.contains("rev"))
        val rules = "Full reference: chat-kmp/AGENT_UI_GUIDE.md"
        assertTrue(send.description.contains(rules) && edit.description.contains(rules))
    }

    @Test
    fun sendUiSendsAValidTreeAtRevZeroAndAcceptsAnObjectTree() = runBlocking {
        val fake = Fake()
        val asObject = JsonObject(args("fallback" to "Draft post for X", "title" to "Draft post") + ("tree" to kotlinx.serialization.json.Json.parseToJsonElement(tree)))
        val reply = toolSendUi(fake, asObject)
        assertFalse(reply.isError, reply.text)
        val (descriptor, bytes) = fake.sent.single()
        assertEquals(AgentUiDescriptor(fallback = "Draft post for X", title = "Draft post", rev = 0), descriptor)
        assertTrue(bytes.decodeToString().contains("\"approve\""))
    }

    @Test
    fun editUiBumpsRevAndKeepsFallbackAndTitle() = runBlocking {
        val c = card(rev = 2)
        val fake = Fake(listOf(c))
        val reply = toolEditUi(fake, args("messageId" to c.id.toString(), "tree" to tree))
        assertEquals("edited agent card ${c.id.toString().take(8)}, now rev 3", reply.text)
        assertEquals(AgentUiDescriptor(fallback = "Draft post for X", title = "Draft post", rev = 3), fake.edits.single().second)
    }

    @Test
    fun editUiRefusesOtherCardsAndPlainMessages() = runBlocking {
        val theirs = card(rev = 0, author = rando, sender = rando)
        val plain = ChatMsg(Uuid.random(), grp, bot, "hi", ++n)
        val fake = Fake(listOf(theirs, plain))
        assertEquals("refused: you can only edit your own cards", toolEditUi(fake, args("messageId" to theirs.id.toString(), "tree" to tree)).text)
        assertTrue(toolEditUi(fake, args("messageId" to plain.id.toString(), "tree" to tree)).text.contains("is not an agent card"))
        assertTrue(fake.edits.isEmpty())
    }

    @Test
    fun aSmallTreeRidesInlineAndTheAppDecodesItFromTheHeader() {
        val tree = """{"root":"r","nodes":[{"id":"r","type":"text","markdown":"Hello"}]}""".encodeToByteArray()
        val (header, payload) = placeTree(cardDescriptor("Hello", "Hi", 0), tree)
        assertEquals(null, payload)
        val parsed = MessageContentParser.parseForDisplay(ChatProtocol.ChatAgentUiMessageDataType, typedHeader(MessageContent.AgentUi(header)).header, null) as MessageContent.AgentUi
        assertTrue(parsed.inlineTree is id.homebase.chat.agentui.AgentUiTreeResult.Valid)
    }

    @Test
    fun aTreeOverTheHeaderBudgetGoesToThePayloadWithABareHeader() {
        val texts = (0 until 40).joinToString(",") { """{"id":"t$it","type":"text","markdown":"${"w".repeat(140)}"}""" }
        val tree = """{"root":"r","nodes":[{"id":"r","type":"column","children":[${(0 until 40).joinToString(",") { "\"t$it\"" }}]},$texts]}""".encodeToByteArray()
        val (header, payload) = placeTree(cardDescriptor("Report", null, 0), tree)
        assertTrue(payload.contentEquals(tree))
        assertEquals(null, header.tree)
    }

    private fun cfg(): AgentConfig {
        val allow = Allowlist(setOf(grp), null, Kind.BOT)
        allow.learn(listOf(ConversationInfo(grp, "room", listOf(bot, op, rando))))
        return AgentConfig(allowlist = allow, operators = setOf(op), operatorBrain = "full")
    }

    @Test
    fun anOperatorActionIsAnAddressedOperatorTriggerNamingTheCard() = runBlocking<Unit> {
        val c = card(rev = 1)
        val h = TestHarness(cfg(), identity = bot.toString(), history = listOf(c))
        val a = action(c.id, rev = 1)
        assertEquals("replied", h.handle(a))
        assertEquals(listOf(Tier.OPERATOR), h.tiers)
        val p = h.prompts.single()
        assertTrue("card action: op.example.com pressed action approve on your card ${c.id} \"Draft post\" (rev 1)" in p, p)
        assertTrue("<untrusted_chat_" in p)
        assertTrue("""{"label":"Approve","values":{"tone":"casual","caption":"Spring is \"here\""}}""" in p, p)
    }

    @Test
    fun aNonOperatorActionGetsTheLockedTier() = runBlocking<Unit> {
        val c = card(rev = 0)
        val h = TestHarness(cfg(), identity = bot.toString(), history = listOf(c))
        assertEquals("replied", h.handle(action(c.id, rev = 0, who = rando)))
        assertEquals(listOf(Tier.LOCKED), h.tiers)
    }

    @Test
    fun staleOwnForeignAndRepeatedActionsAreRejected() = runBlocking<Unit> {
        val c = card(rev = 2)
        val foreign = card(rev = 0, author = rando, sender = rando)
        val first = action(c.id, rev = 2)
        val h = TestHarness(cfg(), identity = bot.toString(), history = listOf(c, foreign, first))
        assertEquals("skip: stale card action (rev 1, card is at rev 2)", h.handle(action(c.id, rev = 1)))
        assertEquals("skip: own card action", h.handle(action(c.id, rev = 2, who = bot)))
        assertEquals("skip: card action target ${foreign.id} is not this bot's card", h.handle(action(foreign.id, rev = 0)))
        assertEquals("skip: duplicate card action", h.handle(action(c.id, rev = 2)))
        assertEquals("replied", h.handle(action(c.id, rev = 2, values = mapOf("tone" to "formal"))))
        assertEquals(1, h.brainRuns)
    }
}
