package id.homebase.agent

import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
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
}
