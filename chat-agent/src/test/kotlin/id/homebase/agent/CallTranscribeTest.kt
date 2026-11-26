package id.homebase.agent

import com.sun.net.httpserver.HttpServer
import id.homebase.api.common.OdinId
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

class CallTranscribeTest {
    private val owner = OdinId("owner.example.com")
    private var server: HttpServer? = null
    private val wav = wavBytes(ShortArray(1600))

    @AfterTest
    fun stop() {
        server?.stop(0)
    }

    private fun fake(status: Int = 200, reply: String = " hello there\n", seen: MutableList<String> = mutableListOf()): URI {
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/inference") { ex ->
            val body = ex.requestBody.readBytes()
            seen += "${ex.requestMethod} ${ex.requestURI.path} ${ex.requestHeaders.getFirst("Content-Type")}"
            seen += String(body, Charsets.ISO_8859_1)
            val out = reply.toByteArray()
            ex.sendResponseHeaders(status, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        s.start()
        server = s
        return URI("http://127.0.0.1:${s.address.port}")
    }

    private val noFallback: Transcriber = { _, _ -> error("fallback used") }

    @Test
    fun postsWavToServerAndTrimsText() = runBlocking<Unit> {
        val seen = mutableListOf<String>()
        val url = fake(seen = seen)
        assertEquals("hello there", whisperServerTranscriber(url, noFallback, {})(wav, "utterance.wav"))
        assertTrue(seen[0].startsWith("POST /inference multipart/form-data; boundary="), seen[0])
        val body = seen[1]
        assertTrue("name=\"response_format\"\r\n\r\ntext\r\n" in body, body.take(400))
        assertTrue("name=\"file\"; filename=\"utterance.wav\"\r\nContent-Type: audio/wav\r\n\r\nRIFF" in body, body.take(400))
        assertTrue(body.endsWith("--\r\n"))
    }

    @Test
    fun serverDownFallsBackToScriptAndLogsOnce() = runBlocking<Unit> {
        val port = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).let { val p = it.address.port; it.stop(0); p }
        val logged = mutableListOf<String>()
        var restarts = 0
        var scripted = 0
        val t = whisperServerTranscriber(URI("http://127.0.0.1:$port"), { _, _ -> scripted++; "from script" }, logged::add, onDown = { restarts++ })
        assertEquals("from script", t(wav, "u.wav"))
        assertEquals("from script", t(wav, "u.wav"))
        assertEquals(2, scripted)
        assertEquals(2, restarts)
        assertEquals(1, logged.size, logged.toString())
        assertTrue(logged.single().startsWith("call transcribe server at http://127.0.0.1:$port failed"), logged.single())
    }

    @Test
    fun httpErrorFallsBackToScript() = runBlocking<Unit> {
        val url = fake(status = 500, reply = "boom")
        val logged = mutableListOf<String>()
        assertEquals("script", whisperServerTranscriber(url, { _, _ -> "script" }, logged::add)(wav, "u.wav"))
        assertTrue("HTTP 500: boom" in logged.single(), logged.toString())
    }

    @Test
    fun recoveryAfterDownIsLoggedOnce() = runBlocking<Unit> {
        var status = 503
        val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        s.createContext("/inference") { ex ->
            ex.requestBody.readBytes()
            val out = "ok".toByteArray()
            ex.sendResponseHeaders(status, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        s.start()
        server = s
        val logged = mutableListOf<String>()
        val t = whisperServerTranscriber(URI("http://127.0.0.1:${s.address.port}"), { _, _ -> "script" }, logged::add)
        assertEquals("script", t(wav, "u.wav"))
        status = 200
        assertEquals("ok", t(wav, "u.wav"))
        assertEquals("ok", t(wav, "u.wav"))
        assertEquals(2, logged.size, logged.toString())
        assertTrue(logged[1].endsWith("answers again"), logged[1])
    }

    @Test
    fun timedTranscriberLogsLengthOnly() = runBlocking<Unit> {
        val logged = mutableListOf<String>()
        assertEquals("four", timedCallTranscriber({ _, _ -> "four" }, logged::add)(wav, "u.wav"))
        assertNull(timedCallTranscriber({ _, _ -> null }, logged::add)(wav, "u.wav"))
        assertTrue(Regex("call transcribed 4 chars in \\d+ ms").matches(logged.single()), logged.toString())
    }

    @Test
    fun callTranscriberUsesScriptWhenNoUrl() = runBlocking<Unit> {
        val logged = mutableListOf<String>()
        assertEquals("", callTranscriber("true", null, null, logged::add)(wav, "u.wav"))
        assertTrue(logged.single().startsWith("call transcribed 0 chars"), logged.toString())
    }

    @Test
    fun serverProcessStartsWithPortAndRestartsThrottled() {
        val dir = kotlin.io.path.createTempDirectory("whisper").toFile()
        try {
            val logFile = File(dir, "whisper-server.log")
            var clock = 0L
            val logged = mutableListOf<String>()
            val p = WhisperServerProcess("echo port", 8178, logFile, logged::add, now = { clock })
            p.ensure()
            Thread.sleep(300)
            assertEquals("port 8178", logFile.readText().trim())
            p.ensure()
            assertTrue(logged.isEmpty(), "restart within $WHISPER_SERVER_RESTART_MS ms: $logged")
            clock += WHISPER_SERVER_RESTART_MS
            p.ensure()
            assertTrue(logged.single().startsWith("call transcribe server exited (0)"), logged.toString())
            p.close()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun configParsesCallTranscribe() {
        val on = "calls=on\ntts=speak.sh\n"
        assertNull(parseConfig(on, owner).callTranscribe)
        val c = parseConfig(on + "callTranscribe=http://127.0.0.1:8178/\ncallTranscribeServer=/opt/chat-agent/scripts/whisper-server.sh", owner)
        assertEquals(URI("http://127.0.0.1:8178"), c.callTranscribe)
        assertEquals("/opt/chat-agent/scripts/whisper-server.sh", c.callTranscribeServer)
        assertTrue(c.warnings.none { "callTranscribe" in it }, c.warnings.toString())
        val bad = parseConfig(on + "callTranscribe=/opt/whisper.sh\ncallTranscribeServer=x", owner)
        assertNull(bad.callTranscribe)
        assertNull(bad.callTranscribeServer)
        assertTrue(bad.warnings.any { "invalid callTranscribe" in it } && bad.warnings.any { "callTranscribeServer needs" in it }, bad.warnings.toString())
        val off = parseConfig("callTranscribe=http://127.0.0.1:8178", owner)
        assertNull(off.callTranscribe)
        assertTrue(off.warnings.any { "callTranscribe is set but calls are off" in it }, off.warnings.toString())
        assertNull(parseCallTranscribeUrl("http://127.0.0.1"))
        assertNull(parseCallTranscribeUrl("http://127.0.0.1:8178/inference"))
    }
}
