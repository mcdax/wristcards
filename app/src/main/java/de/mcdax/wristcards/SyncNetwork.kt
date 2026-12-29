package de.mcdax.wristcards

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import net.ankiweb.rsdroid.exceptions.BackendNetworkException
import kotlin.coroutines.resume

/*
 * Which connection a sync uses. Wear OS usually routes traffic through the phone (Bluetooth): there at once and
 * enough for a normal sync, but slow for a whole collection or for media, and a server in the home network is not
 * necessarily reachable from there. Getting Wi-Fi takes seconds, so only what profits from it waits for it.
 * The decisions are in [SyncConnection] (covered by the JVM tests), the system's part in [WatchNetworks].
 */

/**
 * What carries a connection. PHONE: Bluetooth, whatever the phone itself uses. A VPN is on top of another connection,
 * which the system can change any time without a new network: VPN_CELLULAR is one that is on cellular right now.
 */
internal enum class Transport { WIFI, PHONE, CELLULAR, VPN, VPN_CELLULAR, OTHER }

internal fun transportOf(vpn: Boolean, bluetooth: Boolean, cellular: Boolean, wifi: Boolean): Transport = when {
    vpn -> if (cellular && !bluetooth) Transport.VPN_CELLULAR else Transport.VPN
    bluetooth -> Transport.PHONE
    cellular -> Transport.CELLULAR
    wifi -> Transport.WIFI
    else -> Transport.OTHER
}

/** The networks of the watch, as [SyncConnection] needs them. */
internal interface Networks<N : Any> {
    /** The connection the watch has right now, null without one. */
    fun current(): N?

    /** Null if the system no longer knows the network. */
    fun transport(network: N): Transport?

    /** Asks for Wi-Fi and waits a while for it; the request stays until [release]. Null if none came, request ended. */
    suspend fun requestWifi(): N?

    /** Sends everything the process does over [network] from now on; false if that network is gone. */
    fun bind(network: N): Boolean

    /** Ends the binding and the request for Wi-Fi. */
    fun release()
}

/**
 * Whether a sync failed because the server could not be reached, so another connection may help. Not for anything
 * the server answered: errors the core knows have exception types of their own, and an HTTP status it does not know
 * (e.g. 404 for a wrong path) arrives as a network error with the HTTP library's fixed text in its message.
 */
internal fun isConnectionFailure(e: Throwable): Boolean =
    e is BackendNetworkException && e.message?.contains("HTTP status ") != true

/**
 * The connection of one sync. Each phase runs on the network that suits it, bound for that long; a phase is run
 * again only if the server could not be reached ([isConnectionFailure]), and at most once.
 * Cellular of the watch itself is used only if [allowCellular], also when it is the connection the watch has.
 * [onSwitch] runs after each change of the network, before the phase. [log] gets the duration and transport of each
 * phase, nothing about server or account. Use through [use], which always gives binding and Wi-Fi request back.
 */
internal class SyncConnection<N : Any> private constructor(
    private val networks: Networks<N>,
    private val allowCellular: () -> Boolean,
    private val noNetwork: () -> Exception,
    private val onSwitch: suspend () -> Unit,
    private val log: (String) -> Unit,
    private val clock: () -> Long,
) {
    companion object {
        suspend fun <N : Any, T> use(
            networks: Networks<N>,
            allowCellular: () -> Boolean,
            noNetwork: () -> Exception,
            onSwitch: suspend () -> Unit,
            log: (String) -> Unit,
            clock: () -> Long,
            block: suspend SyncConnection<N>.() -> T,
        ): T = try {
            SyncConnection(networks, allowCellular, noNetwork, onSwitch, log, clock).block()
        } finally {
            // Also if cancelled while waiting for Wi-Fi.
            networks.release()
        }
    }

    private var bound: N? = null
    private var wifiRequested = false
    private var wifi: N? = null

    /**
     * Without waiting: on the connection of the phase before, else on the one the watch has. Over Wi-Fi if there is
     * none that may be used, or if the server cannot be reached over it. A VPN could move to cellular meanwhile: if
     * that is not allowed, it is only the way out without Wi-Fi.
     */
    suspend fun <T> atOnce(phase: String, block: suspend () -> T): T {
        val current = usable(bound)
            ?: usable(networks.current())?.takeUnless { networks.transport(it) == Transport.VPN && !allowCellular() }
        if (current == null || !bind(current)) return wifiFirst(phase, block)
        // Asked before: a network that is lost during the phase has no transport anymore.
        val onWifi = networks.transport(current) == Transport.WIFI
        return try {
            run(phase, current, block)
        } catch (e: Exception) {
            if (!isConnectionFailure(e)) throw e
            if (onWifi) return elsewhere(phase, current, null, e, block)
            // Without Wi-Fi the first error stays the one to show.
            if (!bindWifi()) throw e
            run(phase, checkNotNull(wifi), block)
        }
    }

    /**
     * Over Wi-Fi, or without it on the connection the watch has. If the server cannot be reached over Wi-Fi, over the
     * connection of the phase before or the one the system prefers by now.
     */
    suspend fun <T> wifiFirst(phase: String, block: suspend () -> T): T {
        val before = bound
        if (bindWifi()) {
            val wifi = checkNotNull(wifi)
            return try {
                run(phase, wifi, block)
            } catch (e: Exception) {
                if (!isConnectionFailure(e)) throw e
                elsewhere(phase, wifi, before, e, block)
            }
        }
        // Never fall back to an unbound socket (possibly cellular) if a network disappeared.
        val current = usable(networks.current())
        if (current == null || !bind(current)) throw noNetwork()
        return run(phase, current, block)
    }

    /**
     * The second try after [error] over the Wi-Fi network [failed]: over the connection [before], else over the one the
     * system prefers now, e.g. the phone if the Wi-Fi has no internet or is gone. Without another one [error] stays.
     */
    private suspend fun <T> elsewhere(phase: String, failed: N, before: N?, error: Exception, block: suspend () -> T): T {
        val other = listOf(before, networks.current()).firstNotNullOfOrNull { n -> usable(n)?.takeIf { it != failed } }
        if (other == null || !bind(other)) throw error
        return run(phase, other, block)
    }

    /** Runs [block] and logs how long it took on the connection it had. */
    private suspend fun <T> run(phase: String, network: N, block: suspend () -> T): T {
        val transport = networks.transport(network)
        var end = "failed"
        val start = clock()
        try {
            return block().also { end = "done" }
        } catch (e: CancellationException) {
            end = "cancelled"
            throw e
        } finally {
            log("sync: $phase over ${transport ?: "unknown"} $end after ${clock() - start} ms")
        }
    }

    /** [network] if it still exists and is not cellular against the setting. */
    private fun usable(network: N?): N? = network?.takeIf { n ->
        val transport = networks.transport(n)
        transport != null &&
            canUseNetwork(transport == Transport.CELLULAR || transport == Transport.VPN_CELLULAR, allowCellular())
    }

    /** Asks for Wi-Fi once per sync; whether the sync is on it now. */
    private suspend fun bindWifi(): Boolean {
        if (!wifiRequested) {
            wifiRequested = true
            val start = clock()
            wifi = networks.requestWifi()
            log("sync: ${if (wifi != null) "Wi-Fi" else "no Wi-Fi"} after ${clock() - start} ms")
        }
        return wifi?.let { bind(it) } == true
    }

    private suspend fun bind(network: N): Boolean {
        if (network == bound) return true
        if (!networks.bind(network)) return false
        bound = network
        onSwitch()
        return true
    }
}

/** The watch's real networks. The binding is process-wide, so it also applies to the sockets of the Rust core. */
internal class WatchNetworks(context: Context) : Networks<Network> {
    private val cm = context.getSystemService(ConnectivityManager::class.java)
    private var callback: ConnectivityManager.NetworkCallback? = null

    override fun current(): Network? = cm.activeNetwork

    override fun transport(network: Network): Transport? = cm.getNetworkCapabilities(network)?.let { caps ->
        transportOf(
            vpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
            bluetooth = caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH),
            cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
            wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        )
    }

    override suspend fun requestWifi(): Network? = withTimeoutOrNull(WIFI_WAIT_MS) {
        suspendCancellableCoroutine { cont ->
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    if (cont.isActive) cont.resume(network)
                }
            }
            callback = cb
            cm.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                cb,
            )
        }
    }.also { if (it == null) endWifiRequest() }

    private fun endWifiRequest() {
        callback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        callback = null
    }

    override fun bind(network: Network): Boolean = cm.bindProcessToNetwork(network)

    override fun release() {
        cm.bindProcessToNetwork(null)
        endWifiRequest()
    }

    private companion object {
        /** Wi-Fi of a watch is usually off and has to connect first. */
        const val WIFI_WAIT_MS = 15_000L
    }
}
