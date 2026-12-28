package de.mcdax.wristcards

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress

/**
 * [LOCAL_RELAY]: gets the watch into the Wi-Fi, runs [WifiServer] there and reports to the state machine what a relay
 * would. [away]: the app is in the background.
 */
internal class WifiRelay(context: Context, private val scope: CoroutineScope, private val away: () -> Boolean) {
    private val manager = context.getSystemService(ConnectivityManager::class.java)
    private val assets = context.assets

    fun connect(session: SetupSession, onEvent: (RelayEvent) -> Unit): RelaySocket {
        val socket = LocalSocket()
        // As the state machine counts: the page must not promise more time than the watch gives.
        val expires = SystemClock.elapsedRealtime() + SESSION_MS
        socket.job = scope.launch {
            val address = MutableStateFlow<InetAddress?>(null)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) {
                    address.value = properties.linkAddresses.map { it.address }.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                }
                override fun onLost(network: Network) {
                    address.value = null
                }
            }
            try {
                // Next to its phone a watch usually has its Wi-Fi switched off; the request also keeps it on. It does
                // not have to reach the internet.
                val request = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
                manager.requestNetwork(request, callback)
                val own = address.filterNotNull().first()
                val server = WifiServer(
                    own, session.sid, away, SystemClock::elapsedRealtime, expires,
                    file = { name -> assets.open("setup/$name").use { it.readBytes() } },
                    onEnvelope = { onEvent(RelayEvent.Envelope(it)) },
                )
                socket.server = server
                coroutineScope {
                    launch { server.serve(); address.value = null }
                    onEvent(RelayEvent.Page(server.origin))
                    onEvent(RelayEvent.Opened)
                    onEvent(RelayEvent.Text("ready $SESSION_SECONDS"))
                    // The code names this address: with another one it is of no use.
                    address.first { it != own }
                    coroutineContext.cancelChildren()
                }
                onEvent(RelayEvent.Failed(null))
            } catch (_: IOException) {
                onEvent(RelayEvent.Failed(null))
            } catch (_: SecurityException) {
                onEvent(RelayEvent.Failed(null))
            } finally {
                socket.server?.close()
                runCatching { manager.unregisterNetworkCallback(callback) }
            }
        }
        return socket
    }

    private inner class LocalSocket : RelaySocket {
        lateinit var job: Job
        @Volatile var server: WifiServer? = null

        override fun close(farewell: Farewell?) {
            if (farewell != Farewell.ACK) return job.cancel()
            server?.delivered()
            scope.launch { delay(LINGER_MS); job.cancel() }
        }
    }

    private companion object {
        /** If the answer got lost, the page sends the message again after 15 s (TIMEOUT_MS in setup-page/public/protocol.js). */
        const val LINGER_MS = 30_000L
    }
}
