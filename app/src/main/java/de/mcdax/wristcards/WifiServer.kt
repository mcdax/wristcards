package de.mcdax.wristcards

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/** The setup page as it lies in the app's assets (app/build.gradle.kts), and the type of each file. */
internal val PAGE_FILES = mapOf(
    "index.html" to "text/html; charset=utf-8", "setup.css" to "text/css; charset=utf-8", "icon.png" to "image/png",
) + listOf("app.js", "config.js", "protocol.js", "strings.js", "subtle.js", "gcm.js").associateWith { "text/javascript; charset=utf-8" }

/**
 * "On the same Wi-Fi": the watch hands the setup page to the phone and takes its one message, with the answers of
 * relay/PROTOCOL.md, so the page is the same as on the internet. The message is encrypted as always: others in the
 * Wi-Fi cannot read it. This does not protect against somebody who replaces the page on its way to the phone.
 *
 * [away]: the app is in the background. [now]: a clock in milliseconds; the session ends when it reaches [expires].
 * A connection may take [limitMs] altogether.
 * [file] reads one of [PAGE_FILES]. [onEnvelope] gets the first message once it is answered. Never logs anything.
 */
internal class WifiServer(
    address: InetAddress,
    private val sid: String,
    private val away: () -> Boolean,
    private val now: () -> Long,
    private val expires: Long,
    private val limitMs: Long = 10_000,
    private val file: (String) -> ByteArray,
    private val onEnvelope: (ByteArray) -> Unit,
) {
    private val socket = ServerSocket().apply { bind(InetSocketAddress(address, 0), 8) }

    /** The connections that are open. */
    private val clients = HashSet<Socket>()

    // Guarded by this.
    private var envelope: ByteArray? = null
    private var delivered = false

    val origin: String = "http://${address.hostAddress}:${socket.localPort}"

    /** The app took the message. */
    @Synchronized
    fun delivered() {
        delivered = true
    }

    /** Until the coroutine is cancelled or the address is gone. */
    suspend fun serve() {
        // Threads of its own: strangers who keep connections open must not hold up the rest of the app. One is waiting for the next.
        withContext(Dispatchers.IO.limitedParallelism(MAX_CLIENTS + 1)) {
            try {
                coroutineScope {
                    // accept() does not notice a cancelled coroutine, closing the socket ends it. Undispatched: cancelled
                    // before it runs, it would never close anything.
                    val closer = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { close() } }
                    try {
                        while (true) accept(this)
                    } catch (_: IOException) {
                        // Closed.
                    } finally {
                        closer.cancel()
                    }
                }
            } finally {
                close()
            }
        }
    }

    /** Also ends the connections that are open. */
    fun close() {
        socket.close()
        synchronized(clients) { clients.toList() }.forEach { runCatching(it::close) }
    }

    private fun accept(scope: CoroutineScope) {
        val client = socket.accept()
        val room = synchronized(clients) { clients.size < MAX_CLIENTS && clients.add(client) }
        if (!room || socket.isClosed) return client.close()
        scope.launch {
            // Whoever sends a byte now and then never runs into the timeout of a socket.
            val limit = launch(Dispatchers.Default) { delay(limitMs); client.close() }
            try {
                client.use(::handle)
            } catch (_: IOException) {
                // The phone asks again.
            } finally {
                limit.cancel()
                synchronized(clients) { clients -= client }
            }
        }
    }

    private fun handle(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val head = input.head()
        val request = head.first().split(' ')
        val path = request.getOrNull(1).orEmpty().substringBefore('?')
        val name = path.removePrefix("/").ifEmpty { "index.html" }
        when (path) {
            "/v1/sessions/$sid" -> if (request[0] == "GET") client.respond(status()) else client.respond(Answer(405))
            "/v1/sessions/$sid/message" -> if (request[0] == "POST") receive(client, head, input) else client.respond(Answer(405))
            else -> when {
                name !in PAGE_FILES -> client.respond(Answer(404))
                request[0] != "GET" -> client.respond(Answer(405))
                else -> client.respond(Answer(200, file(name), PAGE_FILES.getValue(name)))
            }
        }
    }

    private fun receive(client: Socket, head: List<String>, input: InputStream) {
        fun header(name: String) = head.firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()
        val type = header("Content-Type").orEmpty().substringBefore(';').trim()
        val length = header("Content-Length")?.toLongOrNull() ?: 0
        if (!type.equals("application/octet-stream", ignoreCase = true)) return client.respond(Answer(415))
        if (length > ENVELOPE_BYTES) return client.respond(Answer(413))
        if (length <= 0) return client.respond(Answer(400))
        val body = ByteArray(length.toInt())
        var read = 0
        while (read < body.size) read += input.read(body, read, body.size - read).also { if (it < 0) throw IOException("cut off") }
        val (answer, first) = submit(body)
        // The phone hears of it even if the app then ends the session; and the app gets it even if the phone is gone.
        try { client.respond(answer) } finally { if (first) onEnvelope(body) }
    }

    @Synchronized
    private fun status(): Answer {
        val left = expires - now()
        if (left <= 0) return Answer(404)
        val state = if (delivered) "delivered" else if (envelope != null) "submitted" else "open"
        return json("""{"state":"$state","expiresIn":${(left + 999) / 1000}}""")
    }

    /** The answer, and whether [body] is the message of this session. The same message may come again, after a lost answer. */
    @Synchronized
    private fun submit(body: ByteArray): Pair<Answer, Boolean> {
        if (now() >= expires) return Answer(404) to false
        val known = envelope
        if (known != null && !known.contentEquals(body)) return Answer(409) to false
        envelope = body
        // In the background the user has to open the app first: the page then says so.
        val pushed = delivered || !away()
        return json("""{"pushed":$pushed}""", if (pushed) 200 else 202) to (known == null)
    }

    private class Answer(val status: Int, val body: ByteArray = ByteArray(0), val type: String = "text/plain; charset=utf-8")

    private fun json(text: String, status: Int = 200) = Answer(status, text.encodeToByteArray(), "application/json; charset=utf-8")

    /** The headers of setup-page/public/_headers, without those that need HTTPS. */
    private fun Socket.respond(answer: Answer) {
        val head = "HTTP/1.1 ${answer.status} ${if (answer.status < 300) "OK" else "Error"}\r\nContent-Type: ${answer.type}\r\n" +
            "Content-Length: ${answer.body.size}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\n" +
            "X-Content-Type-Options: nosniff\r\nX-Frame-Options: DENY\r\n" +
            "Content-Security-Policy: default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; " +
            "form-action 'none'; base-uri 'none'; frame-ancestors 'none'\r\nConnection: close\r\n\r\n"
        getOutputStream().apply { write(head.encodeToByteArray()); write(answer.body); flush() }
    }

    /** The lines before the body; a limit keeps a stranger from filling the memory. */
    private fun InputStream.head(): List<String> {
        val lines = ArrayList<String>()
        val line = StringBuilder()
        repeat(MAX_HEAD) {
            val c = read()
            when {
                c < 0 -> throw IOException("cut off")
                c != '\n'.code -> line.append(c.toChar())
                else -> {
                    val text = line.toString().trimEnd('\r')
                    if (text.isEmpty() && lines.isNotEmpty()) return lines
                    lines += text
                    line.clear()
                }
            }
        }
        throw IOException("head too long")
    }

    private companion object {
        const val MAX_HEAD = 16 * 1024
        const val MAX_CLIENTS = 16
    }
}
