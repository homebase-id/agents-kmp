package id.homebase.agent

import id.homebase.api.common.OdinId
import id.homebase.api.serialization.OdinSystemSerializer
import id.homebase.chat.services.ChatDeliveryStatus
import id.homebase.chat.services.ChatProtocol
import id.homebase.chat.services.MessageAppData
import id.homebase.chat.services.ReplyPreview
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class ThreadToolsTest {
    private val owner = OdinId("owner.example.com")
    private val conv = ChatProtocol.ConversationWithYourselfId

    // `old` sits outside the read window: only messageById reaches it
    private class Backend(val window: List<ChatMsg>, val old: List<ChatMsg> = emptyList()) : AgentBackend {
        override val allowlist = Allowlist.default(OdinId("owner.example.com"))
        override suspend fun messages(conversationId: Uuid, limit: Int, beforeMs: Long?) = window
        override suspend fun messageById(conversationId: Uuid, id: Uuid) = (window + old).firstOrNull { it.id == id }
        override suspend fun send(conversationId: Uuid, text: String, replyTo: ReplyPreview?) = Uuid.random()
        override suspend fun downloadFiles(message: ChatMsg) =
            listOf(Attachment(message.id, true, "1-paper.pdf", "application/pdf", 2048, bytes = byteArrayOf(1)) to File("/tmp/x/1-paper.pdf"))
    }

    private fun msg(text: String, at: Long, replyTo: Uuid? = null): ChatMsg {
        val raw = OdinSystemSerializer.serialize(
            MessageAppData(message = JsonPrimitive(text), deliveryStatus = ChatDeliveryStatus.Sent.value, version = 1, replyPreview = replyTo?.let { ReplyPreview(it, owner.toString(), "q") }),
        )
        return ChatMsg(Uuid.random(), conv, owner, text, at, rawContent = raw)
    }

    private fun args(id: String) = buildJsonObject { put("conversationId", conv.toString()); put("messageId", id) }

    @Test
    fun threadWalksRepliesPastTheWindowOldestFirst() = runBlocking<Unit> {
        val root = msg("the dSwap paper", 1)
        val mid = msg("what about the abstract?", 2, root.id)
        val leaf = msg("use its numbers", 3, mid.id)
        val reply = toolGetThread(Backend(listOf(leaf), old = listOf(root, mid)), args(leaf.id.toString().take(ID_PREFIX)))
        assertFalse(reply.isError, reply.text)
        val at = listOf(root, mid, leaf).map { reply.text.indexOf("${it.id} ") }
        assertTrue(at.all { it >= 0 } && at == at.sorted(), reply.text)
    }

    @Test
    fun threadIncludesRepliesAndRepliesToReplies() = runBlocking<Unit> {
        val root = msg("paper", 1)
        val a = msg("first reply", 2, root.id)
        val b = msg("reply to the reply", 3, a.id)
        val other = msg("unrelated", 4)
        val reply = toolGetThread(Backend(listOf(root, a, b, other)), args(root.id.toString()))
        assertTrue(listOf(root, a, b).all { reply.text.contains("${it.id} ") }, reply.text)
        assertFalse(reply.text.contains(other.id.toString()), reply.text)
        assertTrue(reply.text.contains("(reply to ${a.id.toString().take(ID_PREFIX)})"), reply.text)
    }

    @Test
    fun threadSaysWhereAMissingParentWas() = runBlocking<Unit> {
        val gone = Uuid.random()
        val leaf = msg("re", 1, gone)
        val reply = toolGetThread(Backend(listOf(leaf)), args(leaf.id.toString()))
        assertTrue(reply.text.contains("replies to $gone, which is deleted or not visible"), reply.text)
    }

    @Test
    fun attachmentsListsPathsForAnOldMessage() = runBlocking<Unit> {
        val old = msg("paper", 1)
        val reply = toolGetAttachments(Backend(emptyList(), old = listOf(old)), args(old.id.toString()))
        assertEquals("/tmp/x/1-paper.pdf (application/pdf, 2 KB)", reply.text)
    }
}
