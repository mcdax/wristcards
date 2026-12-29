package de.mcdax.wristcards

import anki.backend.BackendError
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import net.ankiweb.rsdroid.BackendException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which connection each part of a sync uses, and when it is tried again over another one. */
class SyncNetworkTest {
    // Stands for what a real message can carry: the address, the user name, a server answer.
    private val marker = "https://mk-host.example/mk-path/ mk-user mk-answer"

    private fun backend(kind: BackendError.Kind, message: String = marker): BackendException =
        BackendException.fromError(BackendError.newBuilder().setKind(kind).setMessage(message).build())

    private val unreachable = backend(BackendError.Kind.NETWORK_ERROR)

    /** Everything that happens during one sync, in order; networks are named after their transport. */
    private inner class Watch(
        /** What the system prefers; a phase can change it. */
        var current: Transport? = Transport.PHONE,
        val wifi: Boolean = true,
        val cellularAllowed: Boolean = false,
        /** Networks over which the server cannot be reached. */
        val dead: Set<Transport> = emptySet(),
        val waitForever: Boolean = false,
    ) : Networks<Transport> {
        val events = mutableListOf<String>()
        val log = mutableListOf<String>()
        val waiting = CompletableDeferred<Unit>()
        var bound: Transport? = null
        var released = 0
        /** Networks the system no longer knows. */
        val gone = mutableSetOf<Transport>()
        private var now = 0L

        override fun current() = current
        override fun transport(network: Transport) = network.takeUnless { it in gone }
        override suspend fun requestWifi(): Transport? {
            events += "ask"
            now += 4_000
            if (waitForever) {
                waiting.complete(Unit)
                awaitCancellation()
            }
            return Transport.WIFI.takeIf { wifi }
        }

        override fun bind(network: Transport): Boolean {
            bound = network
            return true
        }

        override fun release() {
            bound = null
            released++
        }

        /** A phase that notes the network it ran on and fails if the server cannot be reached over it. */
        fun phase(name: String): suspend () -> String = {
            events += "$name ${checkNotNull(bound)}"
            now += 1_500
            if (bound in dead) throw unreachable
            name
        }

        suspend fun <T> sync(block: suspend SyncConnection<Transport>.() -> T): T = SyncConnection.use(
            this,
            allowCellular = { cellularAllowed },
            noNetwork = { NoNetworkException("no Wi-Fi") },
            onSwitch = { events += "switch" },
            log = { log += it },
            clock = { now },
            block = block,
        )

        fun run(block: suspend SyncConnection<Transport>.() -> Unit): Throwable? {
            val result = runCatching { runBlocking { sync(block) } }
            assertEquals("binding and Wi-Fi request given back", 1, released)
            assertEquals(null, bound)
            return result.exceptionOrNull()
        }
    }

    @Test fun `a normal sync starts at once over the phone, only media ask for Wi-Fi`() {
        val watch = Watch()
        assertEquals(null, watch.run { atOnce("collection", watch.phase("collection")); wifiFirst("media", watch.phase("media")) })
        assertEquals(listOf("switch", "collection PHONE", "ask", "switch", "media WIFI"), watch.events)
    }

    @Test fun `media fall back to the connection the watch has`() {
        val watch = Watch(wifi = false)
        assertEquals(null, watch.run { atOnce("collection", watch.phase("collection")); wifiFirst("media", watch.phase("media")) })
        assertEquals(listOf("switch", "collection PHONE", "ask", "media PHONE"), watch.events)
    }

    @Test fun `media go back to the phone if the server is not reachable over Wi-Fi`() {
        val watch = Watch(dead = setOf(Transport.WIFI))
        assertEquals(null, watch.run { atOnce("collection", watch.phase("collection")); wifiFirst("media", watch.phase("media")) })
        assertEquals(
            listOf("switch", "collection PHONE", "ask", "switch", "media WIFI", "switch", "media PHONE"),
            watch.events,
        )
    }

    @Test fun `a short media check stays on the connection of the collection`() {
        val watch = Watch()
        assertEquals(null, watch.run { atOnce("collection", watch.phase("collection")); atOnce("media check", watch.phase("check")) })
        assertEquals(listOf("switch", "collection PHONE", "check PHONE"), watch.events)
    }

    @Test fun `a first sync waits for Wi-Fi and takes the phone without it`() {
        val watch = Watch()
        assertEquals(null, watch.run { wifiFirst("full sync", watch.phase("full")) })
        assertEquals(listOf("ask", "switch", "full WIFI"), watch.events)

        val without = Watch(wifi = false)
        assertEquals(null, without.run { wifiFirst("full sync", without.phase("full")) })
        assertEquals(listOf("ask", "switch", "full PHONE"), without.events)
    }

    @Test fun `a server that is not reachable over the phone is tried once more over Wi-Fi`() {
        val watch = Watch(dead = setOf(Transport.PHONE))
        assertEquals(null, watch.run { atOnce("collection", watch.phase("collection")); wifiFirst("media", watch.phase("media")) })
        // The media stay on Wi-Fi and do not ask for it again.
        assertEquals(listOf("switch", "collection PHONE", "ask", "switch", "collection WIFI", "media WIFI"), watch.events)
    }

    @Test fun `a server that is not reachable at all is tried over each connection once`() {
        val watch = Watch(dead = setOf(Transport.PHONE, Transport.WIFI))
        assertSame(unreachable, watch.run { atOnce("collection", watch.phase("collection")) })
        assertEquals(listOf("switch", "collection PHONE", "ask", "switch", "collection WIFI"), watch.events)
    }

    @Test fun `without Wi-Fi the first error stays`() {
        val watch = Watch(wifi = false, dead = setOf(Transport.PHONE))
        assertSame(unreachable, watch.run { atOnce("collection", watch.phase("collection")) })
        assertEquals(listOf("switch", "collection PHONE", "ask"), watch.events)
    }

    @Test fun `a first sync over a Wi-Fi without internet goes on over the phone, once`() {
        val watch = Watch(dead = setOf(Transport.WIFI))
        assertEquals(null, watch.run { wifiFirst("full sync", watch.phase("full")) })
        assertEquals(listOf("ask", "switch", "full WIFI", "switch", "full PHONE"), watch.events)

        val neither = Watch(dead = setOf(Transport.WIFI, Transport.PHONE))
        assertSame(unreachable, neither.run { wifiFirst("full sync", neither.phase("full")) })
        assertEquals(listOf("ask", "switch", "full WIFI", "switch", "full PHONE"), neither.events)
    }

    @Test fun `a server that answers over Wi-Fi is not asked again over the phone`() {
        val error = backend(BackendError.Kind.SYNC_AUTH_ERROR)
        val watch = Watch()
        assertSame(error, watch.run { wifiFirst("full sync") { throw error } })
        assertEquals(listOf("ask", "switch"), watch.events)
    }

    @Test fun `a sync goes on over the phone if Wi-Fi is lost, and without another connection its error stays`() {
        fun lost(next: Transport?, cellularAllowed: Boolean = false): Pair<Watch, Throwable?> {
            val watch = Watch(current = Transport.WIFI, dead = setOf(Transport.WIFI), cellularAllowed = cellularAllowed)
            val phase = watch.phase("collection")
            return watch to watch.run {
                atOnce("collection") {
                    if (watch.bound == Transport.WIFI) {
                        watch.gone += Transport.WIFI
                        watch.current = next
                    }
                    phase()
                }
            }
        }
        val (phone, done) = lost(Transport.PHONE)
        assertEquals(null, done)
        assertEquals(listOf("switch", "collection WIFI", "switch", "collection PHONE"), phone.events)

        assertSame(unreachable, lost(null).second)
        // The watch's own cellular takes over: only with the setting.
        val (off, error) = lost(Transport.CELLULAR)
        assertSame(unreachable, error)
        assertEquals(listOf("switch", "collection WIFI"), off.events)
        assertEquals(null, lost(Transport.CELLULAR, cellularAllowed = true).second)
    }

    @Test fun `a phase does not stay on a network that is gone`() {
        for (cellularAllowed in listOf(false, true)) {
            val watch = Watch(current = Transport.WIFI, cellularAllowed = cellularAllowed)
            assertEquals(null, watch.run {
                atOnce("collection", watch.phase("collection"))
                watch.gone += Transport.WIFI
                watch.current = Transport.PHONE
                atOnce("media check", watch.phase("check"))
            })
            assertEquals(listOf("switch", "collection WIFI", "switch", "check PHONE"), watch.events)
        }
    }

    @Test fun `without cellular a VPN waits for Wi-Fi and is the way out without it`() {
        val watch = Watch(current = Transport.VPN)
        assertEquals(null, watch.run { atOnce("collection", watch.phase("collection")) })
        assertEquals(listOf("ask", "switch", "collection WIFI"), watch.events)

        val without = Watch(current = Transport.VPN, wifi = false)
        assertEquals(null, without.run { atOnce("collection", without.phase("collection")); atOnce("media check", without.phase("check")) })
        assertEquals(listOf("ask", "switch", "collection VPN", "check VPN"), without.events)

        // A server that is only reachable through the VPN.
        val inside = Watch(current = Transport.VPN, dead = setOf(Transport.WIFI))
        assertEquals(null, inside.run { atOnce("collection", inside.phase("collection")) })
        assertEquals(listOf("ask", "switch", "collection WIFI", "switch", "collection VPN"), inside.events)

        val cellular = Watch(current = Transport.VPN_CELLULAR, wifi = false)
        assertTrue(cellular.run { atOnce("collection", cellular.phase("collection")) } is NoNetworkException)
        assertEquals(listOf("ask"), cellular.events)
    }

    @Test fun `with cellular a VPN is used at once, and Wi-Fi if the server is not reachable through it`() {
        for (vpn in listOf(Transport.VPN, Transport.VPN_CELLULAR)) {
            val watch = Watch(current = vpn, cellularAllowed = true)
            assertEquals(null, watch.run { atOnce("collection", watch.phase("collection")) })
            assertEquals(listOf("switch", "collection $vpn"), watch.events)

            val home = Watch(current = vpn, cellularAllowed = true, dead = setOf(vpn))
            assertEquals(null, home.run { atOnce("collection", home.phase("collection")) })
            assertEquals(listOf("switch", "collection $vpn", "ask", "switch", "collection WIFI"), home.events)
        }
    }

    @Test fun `over Wi-Fi there is nothing else to try`() {
        val watch = Watch(current = Transport.WIFI, dead = setOf(Transport.WIFI))
        assertSame(unreachable, watch.run { atOnce("collection", watch.phase("collection")) })
        assertEquals(listOf("switch", "collection WIFI"), watch.events)
    }

    @Test fun `no second try after an answer of the server or an error of the watch`() {
        val errors = listOf(
            backend(BackendError.Kind.SYNC_AUTH_ERROR),
            backend(BackendError.Kind.SYNC_SERVER_MESSAGE),
            backend(BackendError.Kind.SYNC_OTHER_ERROR),
            backend(BackendError.Kind.NETWORK_ERROR, "HTTP status client error (404 Not Found) for url ($marker)"),
            backend(BackendError.Kind.INTERRUPTED),
            backend(BackendError.Kind.DB_ERROR),
            IllegalStateException(marker),
        )
        for (error in errors) {
            assertFalse(error.toString(), isConnectionFailure(error))
            val watch = Watch()
            var runs = 0
            assertSame(error, watch.run { atOnce("collection") { runs++; throw error } })
            assertEquals(1, runs)
            assertEquals(listOf("switch"), watch.events)
        }
        assertTrue(isConnectionFailure(unreachable))
    }

    @Test fun `an answer of the server over Wi-Fi does not send the media back to the phone`() {
        val error = backend(BackendError.Kind.SYNC_SERVER_MESSAGE)
        val watch = Watch()
        assertSame(error, watch.run { atOnce("collection", watch.phase("collection")); wifiFirst("media") { throw error } })
        assertEquals(listOf("switch", "collection PHONE", "ask", "switch"), watch.events)
    }

    @Test fun `cellular of the watch is only used with the setting`() {
        val off = Watch(current = Transport.CELLULAR, wifi = false)
        assertTrue(off.run { atOnce("collection", off.phase("collection")) } is NoNetworkException)
        assertEquals(listOf("ask"), off.events)

        val offWithWifi = Watch(current = Transport.CELLULAR)
        assertEquals(null, offWithWifi.run { atOnce("collection", offWithWifi.phase("collection")) })
        assertEquals(listOf("ask", "switch", "collection WIFI"), offWithWifi.events)

        val first = Watch(current = Transport.CELLULAR, wifi = false)
        assertTrue(first.run { wifiFirst("full sync", first.phase("full")) } is NoNetworkException)
        assertEquals(listOf("ask"), first.events)

        val on = Watch(current = Transport.CELLULAR, cellularAllowed = true)
        assertEquals(null, on.run { atOnce("collection", on.phase("collection")) })
        assertEquals(listOf("switch", "collection CELLULAR"), on.events)
    }

    @Test fun `without any connection it asks for Wi-Fi and then says so`() {
        val watch = Watch(current = null, wifi = false)
        assertTrue(watch.run { atOnce("collection", watch.phase("collection")) } is NoNetworkException)
        assertEquals(listOf("ask"), watch.events)
    }

    @Test fun `cancelling while waiting for Wi-Fi gives everything back`() = runBlocking {
        val watch = Watch(waitForever = true)
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            watch.sync { atOnce("collection", watch.phase("collection")); wifiFirst("media", watch.phase("media")) }
        }
        watch.waiting.await()
        job.cancelAndJoin()
        assertEquals(listOf("switch", "collection PHONE", "ask"), watch.events)
        assertEquals(1, watch.released)
        assertEquals(null, watch.bound)
    }

    @Test fun `cancelling a phase does not try it again`() = runBlocking {
        val watch = Watch()
        val started = CompletableDeferred<Unit>()
        val job = launch { watch.sync { atOnce("collection") { started.complete(Unit); awaitCancellation() } } }
        started.await()
        job.cancelAndJoin()
        assertEquals(listOf("switch"), watch.events)
        assertEquals(1, watch.released)
        assertTrue(watch.log.single().contains("cancelled"))
    }

    @Test fun `the log has duration and transport of each phase and nothing about the server`() {
        val watch = Watch(dead = setOf(Transport.PHONE))
        watch.run { atOnce("collection", watch.phase("collection")); wifiFirst("media", watch.phase("media")) }
        assertEquals(
            listOf(
                "sync: collection over PHONE failed after 1500 ms",
                "sync: Wi-Fi after 4000 ms",
                "sync: collection over WIFI done after 1500 ms",
                "sync: media over WIFI done after 1500 ms",
            ),
            watch.log,
        )
        assertFalse(watch.log.any { "mk-" in it })
    }

    @Test fun `the transport is the one that costs or saves most`() {
        fun of(vararg on: String) = transportOf("vpn" in on, "bluetooth" in on, "cellular" in on, "wifi" in on)
        assertEquals(Transport.PHONE, of("bluetooth"))
        assertEquals(Transport.CELLULAR, of("cellular"))
        assertEquals(Transport.CELLULAR, of("cellular", "wifi"))
        assertEquals(Transport.WIFI, of("wifi"))
        assertEquals(Transport.OTHER, of())
        assertEquals(Transport.VPN, of("vpn", "wifi"))
        assertEquals(Transport.VPN, of("vpn", "bluetooth"))
        assertEquals(Transport.VPN, of("vpn"))
        assertEquals(Transport.VPN_CELLULAR, of("vpn", "cellular"))
        assertEquals(Transport.VPN_CELLULAR, of("vpn", "cellular", "wifi"))
        // The phone's own cellular, as in 1.2.0.
        assertEquals(Transport.VPN, of("vpn", "cellular", "bluetooth"))
    }
}
