package id.homebase.agent

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import id.homebase.api.common.OdinId
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class CallSpeechTest {
    private val owner = OdinId("owner.example.com")
    private val secret = "s3cret-token-value"
    private var server: HttpServer? = null

    @AfterTest
    fun stop() {
        server?.stop(0)
    }

    private fun serve(handler: (HttpExchange) -> Unit): URI {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.executor = java.util.concurrent.Executors.newCachedThreadPool()
        s.createContext("/") { ex -> handler(ex) }
        s.start()
        server = s
        return URI("http://127.0.0.1:${s.address.port}")
    }

    private fun closedPort() = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).let { val p = it.address.port; it.stop(0); p }

    private fun pcm24k(samples: Int) = ByteArray(samples * 2) { if (it % 2 == 0) 0x10 else 0 }

    private val noFallback: PcmStream = { _, _ -> error("fallback used") }

    @Test
    fun chunksAreHandedOnBeforeTheResponseCompletesWithTokenAndJson() = runBlocking<Unit> {
        val seen = CopyOnWriteArrayList<String>()
        val firstSeen = CountDownLatch(1)
        val url = serve { ex ->
            seen += "${ex.requestMethod} ${ex.requestURI.path} ${ex.requestHeaders.getFirst("Authorization")} ${ex.requestHeaders.getFirst("Content-Type")}"
            seen += String(ex.requestBody.readBytes())
            ex.responseHeaders.add("X-Sample-Rate", "24000")
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { out ->
                out.write(pcm24k(480)); out.flush()
                // the second chunk only goes out once the client has handed on the first
                firstSeen.await(5, TimeUnit.SECONDS)
                out.write(pcm24k(480))
            }
        }
        val chunks = CopyOnWriteArrayList<ByteArray>()
        val tts = speechServerTts(url, "george", SpeechToken(secret), noFallback, {})
        val ok = withTimeout(10_000) { tts("Hold on, let me check.") { chunks += it; firstSeen.countDown() } }
        assertTrue(ok)
        assertTrue(chunks.size >= 2, "${chunks.size} chunks")
        // 960 samples at 24 kHz become about 1920 at 48 kHz (the last sample is held back for interpolation)
        assertEquals(1918, chunks.sumOf { it.size } / 2)
        assertEquals("POST /speak Bearer $secret application/json", seen[0])
        assertEquals("""{"text":"Hold on, let me check.","voice":"george"}""", seen[1])
    }

    @Test
    fun noVoiceAndNoTokenSendNeither() = runBlocking<Unit> {
        val seen = CopyOnWriteArrayList<String>()
        val url = serve { ex ->
            seen += "${ex.requestHeaders.getFirst("Authorization")}"
            seen += String(ex.requestBody.readBytes())
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write(pcm24k(100)) }
        }
        assertTrue(speechServerTts(url, null, null, noFallback, {})("Hi there.") {})
        assertEquals(listOf("null", """{"text":"Hi there."}"""), seen)
    }

    @Test
    fun cancellingMidStreamAbortsTheRequest() = runBlocking<Unit> {
        val aborted = CompletableDeferred<Unit>()
        val url = serve { ex ->
            ex.requestBody.readBytes()
            ex.sendResponseHeaders(200, 0)
            try {
                repeat(500) { ex.responseBody.write(pcm24k(480)); ex.responseBody.flush(); Thread.sleep(20) }
            } catch (e: IOException) {
                aborted.complete(Unit)
            }
        }
        val first = CompletableDeferred<Unit>()
        var fellBack = false
        val tts = speechServerTts(url, null, null, { _, _ -> fellBack = true; true }, {})
        val job = async(Dispatchers.Default) { tts("A long story.") { first.complete(Unit) } }
        withTimeout(5_000) { first.await() }
        job.cancelAndJoin()
        withTimeout(5_000) { aborted.await() }
        assertFalse(fellBack)
    }

    @Test
    fun serverDownFallsBackLogsOnceAndRetriesOnlyAfterTheRetryWindow() = runBlocking<Unit> {
        val logged = CopyOnWriteArrayList<String>()
        var clock = 0L
        val scripted = AtomicInteger()
        val fallback: PcmStream = { _, emit -> scripted.incrementAndGet(); emit(ByteArray(4)); true }
        val base = URI("http://127.0.0.1:${closedPort()}")
        val tts = speechServerTts(base, null, SpeechToken(secret), fallback, logged::add, retryMs = 30_000, now = { clock })
        assertTrue(tts("One.") {})
        assertTrue(tts("Two.") {})
        assertEquals(2, scripted.get())
        assertEquals(1, logged.size, logged.toString())
        assertTrue(logged.single().startsWith("call tts server at $base failed ("), logged.single())
        assertTrue(logged.single().endsWith("using callTts= until it answers"), logged.single())
        assertTrue(logged.none { secret in it })
    }

    @Test
    fun recoveryIsLoggedOnceAfterTheRetryWindow() = runBlocking<Unit> {
        var status = 401
        val requests = AtomicInteger()
        val url = serve { ex ->
            requests.incrementAndGet()
            ex.requestBody.readBytes()
            if (status != 200) { ex.sendResponseHeaders(status, -1); ex.close(); return@serve }
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.use { it.write(pcm24k(100)) }
        }
        val logged = CopyOnWriteArrayList<String>()
        var clock = 0L
        val tts = speechServerTts(url, null, SpeechToken(secret), wholePcmStream { ByteArray(8) }, logged::add, retryMs = 1_000, now = { clock })
        val got = CopyOnWriteArrayList<ByteArray>()
        assertTrue(tts("One.") { got += it })
        assertContentEquals(ByteArray(8), got.single())
        assertTrue("HTTP 401" in logged.single(), logged.toString())
        status = 200
        clock = 500
        assertTrue(tts("Two.") {})
        assertEquals(1, requests.get())
        clock = 1_500
        assertTrue(tts("Three.") {})
        assertTrue(tts("Four.") {})
        assertEquals(3, requests.get())
        assertEquals(2, logged.size, logged.toString())
        assertEquals("call tts server at $url answers again", logged[1])
    }

    @Test
    fun anEmptyBodyOrAStalledStreamFallsBack() = runBlocking<Unit> {
        var stall = false
        val url = serve { ex ->
            ex.requestBody.readBytes()
            ex.sendResponseHeaders(200, 0)
            if (stall) runCatching { Thread.sleep(3_000) }
            ex.close()
        }
        val logged = CopyOnWriteArrayList<String>()
        val scripted = AtomicInteger()
        val fallback: PcmStream = { _, emit -> scripted.incrementAndGet(); emit(ByteArray(4)); true }
        assertTrue(speechServerTts(url, null, null, fallback, logged::add)("Busy.") {})
        assertTrue("(no audio)" in logged.single(), logged.toString())
        stall = true
        logged.clear()
        assertTrue(speechServerTts(url, null, null, fallback, logged::add, readTimeoutMs = 300)("Stalled.") {})
        assertTrue("(timed out)" in logged.single(), logged.toString())
        assertEquals(2, scripted.get())
    }

    @Test
    fun resamplerIsContinuousAcrossOddChunkSplits() {
        val input = ByteArray(2 * 97) { (it * 37 % 251).toByte() }
        val whole = PcmResampler(24_000).feed(input)
        val pieces = java.io.ByteArrayOutputStream()
        val split = PcmResampler(24_000)
        var i = 0
        for (n in generateSequence(1) { it % 7 + 1 }) {
            if (i >= input.size) break
            val len = minOf(n, input.size - i)
            pieces.write(split.feed(input.copyOfRange(i, i + len)))
            i += len
        }
        assertContentEquals(whole, pieces.toByteArray())
        assertEquals(2 * 2 * 96, whole.size)
        // a 48 kHz source passes through unchanged (but for the held-back last sample)
        assertContentEquals(input.copyOf(input.size - 2), PcmResampler(48_000).feed(input))
    }

    @Test
    fun transcribeSendsTheBearerToken() = runBlocking<Unit> {
        val auth = CopyOnWriteArrayList<String?>()
        val url = serve { ex ->
            auth += ex.requestHeaders.getFirst("Authorization")
            ex.requestBody.readBytes()
            val out = "hello".toByteArray()
            ex.sendResponseHeaders(200, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        val wav = wavBytes(ShortArray(160))
        assertEquals("hello", whisperServerTranscriber(url, { _, _ -> error("fallback") }, {}, token = SpeechToken(secret))(wav, "u.wav"))
        assertEquals("hello", whisperServerTranscriber(url, { _, _ -> error("fallback") }, {})(wav, "u.wav"))
        assertEquals(listOf("Bearer $secret", null), auth)
    }

    @Test
    fun configParsesUrlVoiceAndTokenFileWithoutLeakingTheToken() {
        val tokenFile = File.createTempFile("speech", ".token").apply { writeText("  $secret\n"); deleteOnExit() }
        val on = "calls=on\ntts=/bin/true\n"
        val c = parseConfig(on + "callTtsUrl=http://speech.local:8790/\ncallTtsVoice=George\nspeechToken=${tokenFile.path}", owner)
        assertEquals(URI("http://speech.local:8790"), c.callTtsUrl)
        assertEquals("george", c.callTtsVoice)
        assertEquals("Bearer $secret", c.speechToken?.header)
        assertEquals("SpeechToken(redacted)", c.speechToken.toString())
        assertTrue(secret !in c.toString() && c.warnings.none { secret in it })
        assertTrue(c.warnings.none { "callTts" in it || "speechToken" in it }, c.warnings.toString())

        val unset = parseConfig(on, owner)
        assertNull(unset.callTtsUrl)
        assertNull(unset.callTtsVoice)
        assertNull(unset.speechToken)

        val bad = parseConfig(on + "callTtsUrl=/opt/speak.sh\ncallTtsVoice=no way\nspeechToken=/nonexistent/token", owner)
        assertNull(bad.callTtsUrl)
        assertNull(bad.speechToken)
        assertTrue(bad.warnings.any { "invalid callTtsUrl" in it }, bad.warnings.toString())
        assertTrue(bad.warnings.any { "speechToken file /nonexistent/token is missing" in it }, bad.warnings.toString())

        val off = parseConfig("callTtsUrl=http://speech.local:8790\nspeechToken=${tokenFile.path}", owner)
        assertNull(off.callTtsUrl)
        assertNull(off.speechToken)
        assertTrue(off.warnings.any { "callTtsUrl is set but calls are off" in it }, off.warnings.toString())
    }
}
