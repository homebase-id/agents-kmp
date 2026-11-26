package id.homebase.agent

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class LiveBrainTest {
    private val dir: File = Files.createTempDirectory("live-brain-test").toFile()
    private val log = java.util.concurrent.CopyOnWriteArrayList<String>()
    private val released = AtomicBoolean()

    // stands in for `claude -p --input-format stream-json`: one result event per user message ("<n> <text>"), SLOW takes a second,
    // DIE exits, an interrupt only gets a control_response
    private fun fake(): LiveBrain {
        val script = File(dir, "fake.sh")
        script.writeText(
            """
            echo $$ >> "${dir.absolutePath}/pids"
            n=0
            while IFS= read -r line; do
              case "${'$'}line" in *control_request*) echo '{"type":"control_response"}'; continue;; esac
              n=${'$'}((n+1))
              text=${'$'}(printf '%s' "${'$'}line" | sed 's/.*"text":"\([^"]*\)".*/\1/')
              case "${'$'}text" in *SLOW*) sleep 1;; *DIE*) exit 3;; esac
              case "${'$'}text" in *TOOL*)
                printf '{"type":"stream_event","event":{"type":"message_start"},"parent_tool_use_id":null}\n'
                printf '{"type":"stream_event","event":{"type":"content_block_start","index":0,"content_block":{"type":"thinking","thinking":""}},"parent_tool_use_id":null}\n'
                sleep 0.3
                printf '{"type":"stream_event","event":{"type":"content_block_stop","index":0},"parent_tool_use_id":null}\n'
                printf '{"type":"stream_event","event":{"type":"content_block_start","index":1,"content_block":{"type":"tool_use","id":"t","name":"Read","input":{}}},"parent_tool_use_id":null}\n'
                printf '{"type":"stream_event","event":{"type":"content_block_stop","index":1},"parent_tool_use_id":null}\n'
                sleep 0.2
                printf '{"type":"stream_event","event":{"type":"message_start"},"parent_tool_use_id":null}\n'
                printf '{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"Found it."}},"parent_tool_use_id":null}\n'
                ;;
              esac
              case "${'$'}text" in *STREAM*)
                printf '{"type":"stream_event","event":{"type":"content_block_start","index":0,"content_block":{"type":"text","text":""}},"parent_tool_use_id":null}\n'
                for w in "Hello" " there." " Second"; do
                  printf '{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"%s %s"}},"parent_tool_use_id":null}\n' "${'$'}n" "${'$'}w"
                  sleep 0.2
                done
                printf '{"type":"stream_event","event":{"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"sub"}},"parent_tool_use_id":"toolu_1"}\n'
                ;;
              esac
              printf '{"type":"assistant"}\n{"type":"result","subtype":"success","is_error":false,"result":"%s %s"}\n' "${'$'}n" "${'$'}text"
            done
            """.trimIndent(),
        )
        return LiveBrain("sh ${script.absolutePath}", dir, emptyMap(), { log += it }, onClose = { released.set(true) }).also { it.start() }
    }

    private fun pids() = File(dir, "pids").takeIf { it.exists() }?.readLines()?.map { it.trim().toLong() }.orEmpty()

    private fun reply(outcome: BrainOutcome) = assertIs<BrainOutcome.Output>(outcome).stdout

    @Test
    fun oneProcessServesEveryTurnAndOnlyTheFirstGetsTheContext() = runBlocking(Dispatchers.IO) {
        val brain = fake()
        withTimeout(10_000) {
            assertEquals("1 context", reply(brain.ask("context", "hello")))
            assertEquals("2 second", reply(brain.ask("context", "second")))
            assertEquals("3 third", reply(brain.ask("context", "third")))
        }
        assertEquals(1, pids().size)
        assertEquals(3, log.count { it.matches(Regex("call brain \\d+ ms")) })
        brain.close()
    }

    @Test
    fun aCancelledTurnsLateResultIsSkippedByTheNextTurn() = runBlocking(Dispatchers.IO) {
        val brain = fake()
        withTimeout(10_000) {
            assertEquals("1 context", reply(brain.ask("context", "hello")))
            val slow = async { brain.ask("context", "SLOW one") }
            delay(200)
            slow.cancelAndJoin()
            assertEquals("3 after", reply(brain.ask("context", "after")))
            assertEquals("4 next", reply(brain.ask("context", "next")))
        }
        assertEquals(1, pids().size)
        brain.close()
    }

    @Test
    fun textDeltasArriveBeforeTheResult() = runBlocking(Dispatchers.IO) {
        val brain = fake()
        val got = java.util.concurrent.CopyOnWriteArrayList<String>()
        val textAt = java.util.concurrent.CopyOnWriteArrayList<Long>()
        withTimeout(10_000) {
            val began = System.nanoTime()
            val outcome = brain.ask("STREAM", "STREAM", { got += it; textAt += System.nanoTime() - began })
            val done = System.nanoTime() - began
            assertEquals("1 STREAM", reply(outcome))
            assertEquals(listOf("\n", "1 Hello", "1  there.", "1  Second"), got.toList())
            assertTrue(textAt[1] < done - 300_000_000, "the first delta came ${textAt[1] / 1_000_000} ms in, the result ${done / 1_000_000} ms")
        }
        brain.close()
    }

    @Test
    fun aCancelledTurnsLateTextIsNeverGivenToTheNextTurn() = runBlocking(Dispatchers.IO) {
        val brain = fake()
        val got = java.util.concurrent.CopyOnWriteArrayList<String>()
        withTimeout(10_000) {
            val first = async { brain.ask("STREAM", "STREAM", { got += "a:$it" }) }
            delay(250)
            first.cancelAndJoin()
            assertEquals("2 after", reply(brain.ask("context", "after", { got += "b:$it" })))
        }
        assertTrue(got.none { it.startsWith("b:") }, got.toString())
        assertEquals(1, pids().size)
        brain.close()
    }

    @Test
    fun aDeadProcessIsRestartedOnceWithTheContextAgain() = runBlocking(Dispatchers.IO) {
        val brain = fake()
        withTimeout(10_000) {
            assertEquals("1 context", reply(brain.ask("context", "hello")))
            assertIs<BrainOutcome.Failed>(brain.ask("context", "DIE"))
            assertEquals("1 context again", reply(brain.ask("context again", "after")))
            assertEquals(2, pids().size)
            assertTrue(log.any { "restarting it" in it })
            assertIs<BrainOutcome.Failed>(brain.ask("context", "DIE"))
            assertIs<BrainOutcome.Failed>(brain.ask("context", "after"))
        }
        assertEquals(2, pids().size)
        brain.close()
    }

    @Test
    fun closeStopsTheProcessAndReleasesTheLease() = runBlocking(Dispatchers.IO) {
        val brain = fake()
        withTimeout(10_000) { assertEquals("1 context", reply(brain.ask("context", "hello"))) }
        val pid = pids().single()
        assertTrue(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        brain.close()
        assertTrue(released.get())
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        assertIs<BrainOutcome.Failed>(brain.ask("context", "late"))
        assertEquals(1, pids().size)
    }

    @Test
    fun whatCameBeforeTheFirstTextIsLoggedAndToolStartsAreReported() = runBlocking(Dispatchers.IO) {
        val brain = fake()
        val tools = java.util.concurrent.CopyOnWriteArrayList<String>()
        val text = StringBuilder()
        withTimeout(10_000) { brain.ask("TOOL", "TOOL", { text.append(it) }, { tools += it }) }
        assertEquals(listOf("Read"), tools)
        assertEquals("Found it.", text.toString())
        val line = log.single { it.startsWith("call pre-text:") }
        val m = assertNotNull(Regex("call pre-text: thinking (\\d+) ms, tools \\[Read (\\d+) ms], first event (\\d+) ms").matchEntire(line), line)
        assertTrue(m.groupValues[1].toLong() in 250..2_000, line)
        assertTrue(m.groupValues[2].toLong() in 150..2_000, line)
        brain.close()
    }

    @Test
    fun preTextParsesThinkingToolsAndSkipsSubagents() {
        fun event(e: String, parent: String = "null") = """{"type":"stream_event","event":$e,"parent_tool_use_id":$parent}"""
        assertEquals(StreamMark.Message, streamMark(event("""{"type":"message_start"}""")))
        assertEquals(StreamMark.Thinking, streamMark(event("""{"type":"content_block_start","content_block":{"type":"thinking"}}""")))
        assertEquals(StreamMark.Thinking, streamMark(event("""{"type":"content_block_start","content_block":{"type":"redacted_thinking"}}""")))
        assertEquals("mcp__chat__read", (streamMark(event("""{"type":"content_block_start","content_block":{"type":"tool_use","name":"mcp__chat__read"}}""")) as StreamMark.Tool).name)
        assertEquals(StreamMark.Stop, streamMark(event("""{"type":"content_block_stop"}""")))
        assertEquals(StreamMark.Other, streamMark(event("""{"type":"content_block_delta","delta":{"type":"text_delta","text":"x"}}""")))
        assertEquals(null, streamMark(event("""{"type":"message_start"}""", "\"toolu_1\"")))
        assertEquals(null, streamMark("""{"type":"assistant"}"""))
        val ms = 1_000_000L
        val pre = PreText(0)
        pre.mark(StreamMark.Message, 400 * ms)
        pre.mark(StreamMark.Thinking, 450 * ms)
        pre.mark(StreamMark.Stop, 2_450 * ms)
        pre.mark(StreamMark.Tool("Read"), 2_500 * ms)
        pre.mark(StreamMark.Stop, 2_600 * ms)
        pre.mark(StreamMark.Message, 3_300 * ms)
        assertEquals("call pre-text: thinking 2000 ms, tools [Read 800 ms], first event 400 ms", pre.line(3_400 * ms))
        assertEquals("call pre-text: thinking 0 ms, tools [], first event none", PreText(0).line(5 * ms))
    }
}
