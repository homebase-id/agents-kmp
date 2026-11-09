package id.homebase.agent

import id.homebase.api.common.OdinId
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class ReplyNoteTest {
    private val parent = Uuid.parse("0a1b2c3d-0000-4000-8000-000000000001")
    private val raw = """{"replyPreview":{"replyUniqueId":"$parent","authorOdinId":"operator.example.com","message":"we should\nprice family at 15"},"message":"this is too low","version":1}"""
    private val msg = ChatMsg(Uuid.random(), Uuid.random(), OdinId("bishwajeetparhi.dev"), "this is too low", 0L, rawContent = raw)

    @Test
    fun replyIsShownEverywhereTheBrainReadsMessages() {
        val note = "(replying to 0a1b2c3d [operator.example.com]: \"we should price family at 15\")"
        assertTrue(formatMessageLine(msg).contains("$note this is too low"), formatMessageLine(msg))
        assertTrue(buildPrompt(listOf(msg), emptyList()).contains("$note this is too low"))
        assertTrue(buildPrompt(emptyList(), listOf(msg)).contains("$note this is too low"))
    }

    @Test
    fun plainMessageHasNoNote() {
        assertNull(replyNote("""{"message":"hi","version":1}"""))
        assertNull(replyNote(null))
    }
}
