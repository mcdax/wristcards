package de.mcdax.wristcards

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReferenceArray

/** Network of "Set up on phone". Never logs anything: addresses, tokens and messages stay in here. */
internal interface RelayTransport {
    /** Connects to the watch route of a relay; [onEvent] is called from other threads. */
    fun connect(relay: Relay, session: SetupSession, mode: WatchMode, onEvent: (RelayEvent) -> Unit): RelaySocket

    /** Fetches [urls] at the same time; null for each one that failed. Blocks for a few seconds at most. */
    fun fetch(urls: List<String>): List<ByteArray?>
}

internal interface RelaySocket {
    /** Sends [farewell] if the connection is open, and closes it. */
    fun close(farewell: Farewell?)
}

internal sealed interface RelayEvent {
    data object Opened : RelayEvent
    class Text(val text: String) : RelayEvent
    /** Only [LOCAL_RELAY]: where the page of this session is. */
    class Page(val origin: String) : RelayEvent
    class Envelope(val bytes: ByteArray) : RelayEvent
    class Closed(val code: Int) : RelayEvent
    class Failed(val status: Int?) : RelayEvent
}

/**
 * The only place that uses OkHttp. It runs over the watch's default network and does not ask for Wi-Fi, so it also
 * works through the phone's Bluetooth connection.
 *
 * OkHttp 5 has no limit for the size of an incoming message: it is assembled in memory before the size check in
 * openEnvelope(). The relay is the app's own (over TLS), so the worst case is that this relay makes the app run out
 * of memory; nothing is disclosed.
 */
internal class OkHttpTransport : RelayTransport {
    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(ATTEMPT_MS, TimeUnit.MILLISECONDS)
            .pingInterval(25, TimeUnit.SECONDS)
            // Any answer but 101 means that this relay failed; the token must not travel anywhere else.
            .followRedirects(false)
            .followSslRedirects(false)
            .build()
    }

    override fun connect(relay: Relay, session: SetupSession, mode: WatchMode, onEvent: (RelayEvent) -> Unit): RelaySocket {
        val request = Request.Builder()
            .url(watchSocketUrl(relay.url, session.sid, mode))
            .header("Authorization", "Bearer ${base64Url(session.token)}")
            .build()
        val socket = OkHttpSocket(onEvent)
        socket.webSocket = client.newWebSocket(request, socket)
        return socket
    }

    override fun fetch(urls: List<String>): List<ByteArray?> {
        val results = AtomicReferenceArray<ByteArray?>(urls.size)
        val pending = CountDownLatch(urls.size)
        val fetcher = client.newBuilder().callTimeout(FETCH_MS, TimeUnit.MILLISECONDS).build()
        urls.forEachIndexed { i, url ->
            fetcher.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = pending.countDown()
                override fun onResponse(call: Call, response: Response) {
                    try {
                        response.use {
                            val source = it.body.source()
                            if (it.code == 200 && !source.request(MAX_FETCH_BYTES + 1L)) results.set(i, source.readByteArray())
                        }
                    } catch (_: IOException) {
                        // As not reachable.
                    } finally {
                        pending.countDown()
                    }
                }
            })
        }
        pending.await(FETCH_MS + 500, TimeUnit.MILLISECONDS)
        return List(urls.size) { results.get(it) }
    }

    private companion object {
        const val FETCH_MS = 4_000L
        const val MAX_FETCH_BYTES = 16 * 1024
    }
}

private class OkHttpSocket(private val onEvent: (RelayEvent) -> Unit) : WebSocketListener(), RelaySocket {
    @Volatile var webSocket: WebSocket? = null
    @Volatile private var open = false

    override fun onOpen(webSocket: WebSocket, response: Response) {
        this.webSocket = webSocket
        open = true
        onEvent(RelayEvent.Opened)
    }

    override fun onMessage(webSocket: WebSocket, text: String) = onEvent(RelayEvent.Text(text))

    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = onEvent(RelayEvent.Envelope(bytes.toByteArray()))

    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
        webSocket.close(1000, null)
        onEvent(RelayEvent.Closed(code))
    }

    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
        onEvent(RelayEvent.Failed(if (open) null else response?.code))

    override fun close(farewell: Farewell?) {
        val socket = webSocket ?: return
        if (!open) return socket.cancel()
        farewell?.let { socket.send(it.text) }
        // Closes after everything sent has gone out.
        socket.close(1000, null)
    }
}
