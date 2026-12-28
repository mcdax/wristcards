package de.mcdax.wristcards

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class WifiServerTest {
    private val sid = "AAAAAAAAAAAAAAAAAAAAAA"
    private val scope = CoroutineScope(Dispatchers.IO)
    private val received = LinkedBlockingQueue<ByteArray>()
    @Volatile private var away = false
    @Volatile private var now = 5_000L

    private val expires = now + SESSION_SECONDS * 1000L
    private lateinit var running: Job
    private fun start(limitMs: Long = 10_000) = WifiServer(
        InetAddress.getLoopbackAddress(), sid, { away }, { now }, expires, limitMs, file = { "content of $it".encodeToByteArray() }, onEnvelope = received::add,
    ).also { running = scope.launch { it.serve() } }

    @After
    fun stop() = scope.cancel()

    private class Reply(val status: Int, val text: String, val headers: Map<String, String>)

    private fun WifiServer.ask(path: String, method: String = "GET", body: ByteArray? = null, type: String = "application/octet-stream"): Reply {
        val c = URI(origin + path).toURL().openConnection() as HttpURLConnection
        c.requestMethod = method
        if (body != null) {
            c.doOutput = true
            c.setRequestProperty("Content-Type", type)
            c.outputStream.use { it.write(body) }
        }
        val text = (if (c.responseCode < 400) c.inputStream else c.errorStream)?.use { it.readBytes().decodeToString() }.orEmpty()
        return Reply(c.responseCode, text, c.headerFields.filterKeys { it != null }.mapValues { it.value.first() })
    }

    private fun WifiServer.send(body: ByteArray, type: String = "application/octet-stream") = ask("/v1/sessions/$sid/message", "POST", body, type)
    private fun WifiServer.state() = ask("/v1/sessions/$sid").run { if (status == 200) text else "$status" }
    private fun envelope(fill: Int) = ByteArray(ENVELOPE_BYTES) { fill.toByte() }

    @Test
    fun `serves the page and nothing else`() {
        val server = start()
        assertTrue(server.origin, Regex("http://127\\.0\\.0\\.1:[0-9]+").matches(server.origin))
        assertEquals("content of index.html", server.ask("/").text)
        for ((name, type) in PAGE_FILES) server.ask("/$name").run {
            assertEquals(name, 200, status)
            assertEquals("content of $name", text)
            assertEquals(type, headers["Content-Type"])
            assertEquals("no-store", headers["Cache-Control"])
            assertEquals("no-referrer", headers["Referrer-Policy"])
            assertEquals("nosniff", headers["X-Content-Type-Options"])
        }
        for (path in listOf("/setup.txt", "/../index.html", "/_headers", "/v1/sessions/BBBBBBBBBBBBBBBBBBBBBB", "/v1/sessions/$sid/watch")) {
            assertEquals(path, 404, server.ask(path).status)
        }
        assertEquals(405, server.ask("/", "POST", ByteArray(1)).status)
        assertEquals(405, server.ask("/v1/sessions/$sid/message").status)
    }

    @Test
    fun `the page's rules are those of the hosted page`() {
        val hosted = File("../setup-page/public/_headers").readLines().map { it.trim() }.filter { ':' in it }.associate { it.substringBefore(':') to it.substringAfter(':').trim() }
        val local = start().ask("/").headers
        // The relay is the page's own origin; the others need HTTPS or a search engine.
        assertEquals(hosted.getValue("Content-Security-Policy").replace(Regex("connect-src [^;]*"), "connect-src 'self'"), local["Content-Security-Policy"])
        for (name in hosted.keys - setOf("Content-Security-Policy", "Cross-Origin-Opener-Policy", "Strict-Transport-Security", "X-Robots-Tag")) {
            assertEquals(name, hosted[name], local[name])
        }
    }

    @Test
    fun `every file of the page is in the app`() {
        val files = File("../setup-page/public").list()!!.toSet() - "_headers" + File("../setup-page/watch").list()!!
        assertEquals(PAGE_FILES.keys, files)
    }

    @Test
    fun `takes one message and answers like the relay`() {
        val server = start()
        assertEquals("""{"state":"open","expiresIn":600}""", server.state())
        now += 1_500
        val first = server.send(envelope(1), "Application/Octet-Stream; x=y")
        assertEquals(200 to """{"pushed":true}""", first.status to first.text)
        assertArrayEquals(envelope(1), received.poll(5, TimeUnit.SECONDS))
        assertEquals("""{"state":"submitted","expiresIn":599}""", server.state())
        assertEquals("again, after a lost answer", 200, server.send(envelope(1)).status)
        assertEquals("another one", 409, server.send(envelope(2)).status)
        server.delivered()
        assertEquals("""{"state":"delivered","expiresIn":599}""", server.state())
        assertEquals(200, server.send(envelope(1)).status)
        assertTrue("the app hears of it once", received.isEmpty())
    }

    @Test
    fun `in the background the phone hears that the app has to be opened`() {
        val server = start()
        away = true
        val answer = server.send(envelope(1))
        assertEquals(202 to """{"pushed":false}""", answer.status to answer.text)
        assertArrayEquals(envelope(1), received.poll(5, TimeUnit.SECONDS))
        server.delivered()
        assertEquals(200, server.send(envelope(1)).status)
    }

    @Test
    fun `what cannot be a message is turned away`() {
        val server = start()
        assertEquals(415, server.send(envelope(1), "text/plain").status)
        assertEquals(400, server.send(ByteArray(0)).status)
        // Not sent in full, so that the answer is not lost with the rest of the body.
        assertTrue(raw(server, "POST /v1/sessions/$sid/message HTTP/1.1\r\nContent-Type: application/octet-stream\r\nContent-Length: 4097\r\n\r\n").startsWith("HTTP/1.1 413 "))
        now += SESSION_SECONDS * 1000L
        assertEquals(404, server.send(envelope(1)).status)
        assertEquals("404", server.state())
        assertTrue(received.isEmpty())
    }

    @Test
    fun `cancelled right after its start it closes the port all the same`() = runBlocking {
        repeat(300) {
            start()
            running.cancel()
            withTimeout(5_000) { running.join() }
        }
    }

    private fun raw(server: WifiServer, text: String): String = connect(server).use {
        it.getOutputStream().write(text.encodeToByteArray())
        it.getInputStream().readBytes().decodeToString()
    }

    private fun connect(server: WifiServer) = URI(server.origin).let { Socket(it.host, it.port) }

    @Test
    fun `strangers who keep connections open do not block the phone for long`() {
        val server = start(limitMs = 300)
        val open = List(20) { connect(server) }
        val end = System.nanoTime() + 5_000_000_000
        var answered = false
        while (!answered && System.nanoTime() < end) answered = try { server.ask("/").status == 200 } catch (_: IOException) { false }
        assertTrue(answered)
        open.forEach { it.close() }
    }

    @Test
    fun `the end closes the port and open connections`() = runBlocking {
        val server = start()
        assertEquals(200, server.ask("/").status)
        val open = connect(server).apply { soTimeout = 5_000 }
        running.cancel()
        running.join()
        assertEquals(-1, try { open.getInputStream().read() } catch (_: java.net.SocketException) { -1 })
        assertFalse(runCatching { connect(server) }.isSuccess)
    }
}
