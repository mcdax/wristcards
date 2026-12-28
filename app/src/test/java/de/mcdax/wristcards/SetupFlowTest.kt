package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SetupFlowTest {
    private val a = Relay("a", "https://a.example")
    private val b = Relay("b", "https://b.example")
    private val c = Relay("c", "https://c.example")

    /** Drives the state machine and remembers what it asked for. */
    private inner class Run(builtIn: List<Relay> = listOf(a, b)) {
        private val random = SecureRandom()
        private val flow = SetupFlow(builtIn) { newSetupSession(random) }
        var model = SetupModel()
        var now = 1_000_000L
        var effects = emptyList<SetupEffect>()
        val state get() = model.state
        val tag get() = model.tag

        fun send(event: SetupEvent): Run {
            val step = flow.reduce(model, event, now)
            model = step.model
            effects = step.effects
            return this
        }

        inline fun <reified T : SetupEffect> effect(): T = effects.filterIsInstance<T>().single()
        inline fun <reified T : SetupEffect> none() = assertTrue(effects.toString(), effects.none { it is T })
        fun closes(tag: SetupTag, farewell: Farewell?) = assertEquals(listOf(tag to farewell), effects.filterIsInstance<SetupEffect.Close>().map { it.tag to it.farewell })
        fun problem(kind: SetupProblem) = assertEquals(SetupState.Problem(kind), state)

        fun pageFound(origin: String = "https://page.example") = send(SetupEvent.PageFound(tag, origin))
        fun connecting() = send(SetupEvent.Open).pageFound().send(SetupEvent.RelaysFound(tag, null, reached = false))
        fun failed(status: Int? = null) = send(SetupEvent.SocketFailed(tag, status))
        fun waiting() = connecting().send(SetupEvent.SocketOpened(tag)).send(SetupEvent.SocketText(tag, "ready 600"))
        fun confirm(server: String = "") = waiting().send(SetupEvent.SocketEnvelope(tag, seal((state as SetupState.Waiting).session, server)))
        fun signingIn() = confirm().send(SetupEvent.Accept)
    }

    private fun seal(session: SetupSession, server: String, user: String = "anna", password: String = "secret"): ByteArray {
        val payload = java.nio.ByteBuffer.allocate(4067).put(1)
        for (field in listOf(server, user, password)) field.toByteArray().let { payload.putShort(it.size.toShort()).put(it) }
        val nonce = ByteArray(12) { it.toByte() }
        val sealed = Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(session.key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD("wristcards-setup/v1|${session.sid}".toByteArray())
            doFinal(payload.array())
        }
        return byteArrayOf(1) + nonce + sealed
    }

    // ---- The normal way ----

    @Test
    fun `from the button to signed in`() {
        val run = Run().send(SetupEvent.Open)
        assertEquals(Lookup.STORED, run.effect<SetupEffect.FindRelays>().lookup)
        run.send(SetupEvent.RelaysFound(run.tag, null, reached = false))
        val connect = run.effect<SetupEffect.Connect>()
        assertEquals(a, connect.relay)
        assertEquals(WatchMode.CREATE, connect.mode)
        assertEquals("Connecting", run.state.toString())
        run.send(SetupEvent.SocketOpened(run.tag))
        assertEquals("no code before ready", "Connecting", run.state.toString())
        run.send(SetupEvent.SocketText(run.tag, "ready 600"))
        val waiting = run.state as SetupState.Waiting
        assertSame(connect.session, waiting.session)
        assertTrue(waiting.connected)
        val socket = run.tag
        run.send(SetupEvent.SocketEnvelope(run.tag, seal(waiting.session, "https://anki.example.com")))
        val confirm = run.state as SetupState.Confirm
        assertEquals("https://anki.example.com/", confirm.url)
        assertTrue(confirm.encrypted)
        run.closes(socket, Farewell.ACK)
        run.send(SetupEvent.Accept)
        val signIn = run.effect<SetupEffect.SignIn>()
        assertEquals("what was shown is what is used", confirm.url, signIn.url)
        assertEquals("anna" to "secret", signIn.credentials.user to signIn.credentials.password)
        run.send(SetupEvent.SignInFinished(run.tag, null))
        assertEquals(SetupState.Done, run.state)
    }

    @Test
    fun `the page is checked while the relay connects, whichever is first`() {
        val run = Run().send(SetupEvent.Open)
        val opened = run.effect<SetupEffect.FindPage>().tag
        run.send(SetupEvent.RelaysFound(run.tag, null, reached = false)).send(SetupEvent.SocketOpened(run.tag))
        run.send(SetupEvent.SocketText(run.tag, "ready 600"))
        assertNull("no code before the page is known", (run.state as SetupState.Waiting).page)
        run.send(SetupEvent.PageFound(opened, "https://page2.example"))
        assertTrue(run.effects.isEmpty())
        assertEquals("https://page2.example", (run.state as SetupState.Waiting).page)
        run.failed().send(SetupEvent.TimerFired(run.tag, SetupTimer.RECONNECT))
        assertEquals("kept while reconnecting", "https://page2.example", (run.state as SetupState.Waiting).page)

        val other = Run().waiting()
        assertEquals("known before the relay is ready", "https://page.example", (other.state as SetupState.Waiting).page)
        val old = other.tag
        other.send(SetupEvent.NewCode).effect<SetupEffect.FindPage>()
        other.send(SetupEvent.PageFound(old, "https://old.example"))
        assertNull("of an earlier setup", (other.state as SetupState.Connecting).page)
    }

    @Test
    fun `a page found in the background is not lost`() {
        val run = Run().send(SetupEvent.Open)
        val opened = run.effect<SetupEffect.FindPage>().tag
        run.send(SetupEvent.Hidden).send(SetupEvent.PageFound(opened, "https://page.example")).send(SetupEvent.Shown)
        run.none<SetupEffect.FindPage>()
        assertEquals("https://page.example", (run.state as SetupState.Connecting).page)
    }

    @Test
    fun `an empty server is AnkiWeb, http is marked`() {
        assertEquals("", (Run().confirm("").state as SetupState.Confirm).url)
        assertFalse((Run().confirm("http://192.168.1.5:27701/").state as SetupState.Confirm).encrypted)
    }

    @Test
    fun `declining drops everything`() {
        val run = Run().confirm().send(SetupEvent.Decline)
        assertEquals(SetupState.Idle, run.state)
        run.none<SetupEffect.SignIn>()
    }

    @Test
    fun `accepting twice signs in once`() {
        val run = Run().signingIn()
        run.effect<SetupEffect.SignIn>()
        run.send(SetupEvent.Accept).none<SetupEffect.SignIn>()
    }

    // ---- Choosing a relay ----

    @Test
    fun `the next relay gets fresh secrets`() {
        val run = Run().connecting()
        val first = run.effect<SetupEffect.Connect>().session
        val tag = run.tag
        run.failed()
        run.closes(tag, Farewell.CANCEL)
        assertEquals("the mirrors come before the other built-in relays", Lookup.MIRRORS, run.effect<SetupEffect.FindRelays>().lookup)
        run.send(SetupEvent.RelaysFound(run.tag, null, reached = false))
        val connect = run.effect<SetupEffect.Connect>()
        assertEquals(b, connect.relay)
        assertNotSame(first, connect.session)
        assertNotEquals(first.sid, connect.session.sid)
    }

    @Test
    fun `a stored list is used first, a fetched one next`() {
        val run = Run().send(SetupEvent.Open)
        run.send(SetupEvent.RelaysFound(run.tag, listOf(c), reached = false))
        assertEquals(c, run.effect<SetupEffect.Connect>().relay)
        run.failed()
        run.send(SetupEvent.RelaysFound(run.tag, listOf(c, b), reached = true))
        assertEquals("not c again", b, run.effect<SetupEffect.Connect>().relay)
    }

    @Test
    fun `no answer from anything is offline, any answer means not available`() {
        fun allFail(status: Int?, reached: Boolean) = Run().connecting().failed(status)
            .let { it.send(SetupEvent.RelaysFound(it.tag, null, reached)) }.failed().also { it.none<SetupEffect.FindRelays>() }
        allFail(null, false).problem(SetupProblem.Offline)
        allFail(503, false).problem(SetupProblem.Unavailable)
        allFail(null, true).problem(SetupProblem.Unavailable)
    }

    @Test
    fun `an attempt that takes too long ends, and so does the whole search`() {
        val run = Run().connecting()
        assertEquals(ATTEMPT_MS, run.effects.filterIsInstance<SetupEffect.StartTimer>().single { it.timer == SetupTimer.ATTEMPT }.delayMs)
        run.send(SetupEvent.TimerFired(run.tag, SetupTimer.ATTEMPT)).effect<SetupEffect.FindRelays>()
        // Started with the setup, so its connection number is an old one by now.
        run.send(SetupEvent.TimerFired(SetupTag(run.tag.gen, 1), SetupTimer.CONNECTING)).problem(SetupProblem.Offline)
    }

    @Test
    fun `a relay that breaks the protocol is left`() {
        for (text in listOf("ready 0", "ready 601", "hello")) {
            val run = Run().connecting()
            run.send(SetupEvent.SocketOpened(run.tag)).send(SetupEvent.SocketText(run.tag, text)).effect<SetupEffect.FindRelays>()
        }
        val run = Run().connecting()
        run.send(SetupEvent.SocketEnvelope(run.tag, ByteArray(4096))).effect<SetupEffect.FindRelays>()
    }

    // ---- What the phone sent ----

    @Test
    fun `bad messages`() {
        fun after(change: (ByteArray) -> ByteArray) = Run().waiting().let { run ->
            val socket = run.tag
            run.send(SetupEvent.SocketEnvelope(run.tag, change(seal((run.state as SetupState.Waiting).session, ""))))
            run.closes(socket, Farewell.ACK)
            run
        }
        after { it.also { e -> e[100] = (e[100] + 1).toByte() } }.problem(SetupProblem.BadMessage)
        after { it.copyOf(4095) }.problem(SetupProblem.BadMessage)
        after { it.also { e -> e[0] = 2 } }.problem(SetupProblem.UpdateApp)
        Run().confirm("ftp://x").problem(SetupProblem.BadServer)
    }

    @Test
    fun `a failed sign-in shows its class`() {
        val run = Run().signingIn()
        run.send(SetupEvent.SignInFinished(run.tag, SignInError.WRONG_CREDENTIALS)).problem(SetupProblem.SignInFailed(SignInError.WRONG_CREDENTIALS))
    }

    // ---- Time ----

    @Test
    fun `the watch's deadline is shorter than the relay's and cannot be extended`() {
        val run = Run().waiting()
        val deadline = (run.state as SetupState.Waiting).deadline
        assertEquals(run.now + SESSION_MS, deadline)
        run.now += 60_000
        run.send(SetupEvent.SocketText(run.tag, "ready 600"))
        assertEquals(deadline, (run.state as SetupState.Waiting).deadline)
        run.send(SetupEvent.SocketText(run.tag, "ready 100"))
        assertEquals(run.now + 95_000, (run.state as SetupState.Waiting).deadline)
    }

    @Test
    fun `an expired code opens nothing`() {
        val run = Run().waiting()
        val envelope = seal((run.state as SetupState.Waiting).session, "")
        val socket = run.tag
        run.now += SESSION_MS
        run.send(SetupEvent.SocketEnvelope(run.tag, envelope)).problem(SetupProblem.Expired)
        run.closes(socket, Farewell.CANCEL)
    }

    @Test
    fun `the confirmation expires with the code`() {
        val run = Run().confirm()
        assertEquals(SESSION_MS, run.effect<SetupEffect.StartTimer>().delayMs)
        run.now += SESSION_MS
        run.send(SetupEvent.Accept).problem(SetupProblem.Expired)
        run.none<SetupEffect.SignIn>()
    }

    @Test
    fun `the deadline timer ends the code, and starts again if it was early`() {
        val run = Run().waiting()
        run.now += SESSION_MS - 5
        assertEquals(5L, run.send(SetupEvent.TimerFired(run.tag, SetupTimer.DEADLINE)).effect<SetupEffect.StartTimer>().delayMs)
        run.now += 5
        run.send(SetupEvent.TimerFired(run.tag, SetupTimer.DEADLINE)).problem(SetupProblem.Expired)
    }

    // ---- Connection losses ----

    @Test
    fun `a lost connection comes back to the same session, waiting longer each time`() {
        val run = Run().waiting()
        val session = (run.state as SetupState.Waiting).session
        for (delay in listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L, 15_000L)) {
            run.failed()
            assertFalse((run.state as SetupState.Waiting).connected)
            assertEquals(delay, run.effect<SetupEffect.StartTimer>().delayMs)
            run.send(SetupEvent.TimerFired(run.tag, SetupTimer.RECONNECT))
            val connect = run.effect<SetupEffect.Connect>()
            assertSame(session, connect.session)
            assertEquals(WatchMode.RESUME, connect.mode)
        }
        run.send(SetupEvent.SocketOpened(run.tag)).send(SetupEvent.SocketText(run.tag, "ready 300"))
        assertTrue((run.state as SetupState.Waiting).connected)
        run.failed()
        assertEquals(1_000L, run.effect<SetupEffect.StartTimer>().delayMs)
    }

    @Test
    fun `a session the relay no longer has is expired, not created again`() {
        for (status in listOf(404, 410)) Run().waiting().failed().let { it.send(SetupEvent.TimerFired(it.tag, SetupTimer.RECONNECT)) }.failed(status).run {
            problem(SetupProblem.Expired)
            none<SetupEffect.Connect>()
        }
        Run().waiting().let { it.send(SetupEvent.SocketClosed(it.tag, 4000)) }.problem(SetupProblem.Expired)
        assertTrue("replaced or any other close", Run().waiting().let { it.send(SetupEvent.SocketClosed(it.tag, 4001)) }.state is SetupState.Waiting)
    }

    // ---- Late events ----

    @Test
    fun `an attempt timer that fires just after ready does not end the connection`() {
        val run = Run().waiting()
        val before = run.model
        run.send(SetupEvent.TimerFired(run.tag, SetupTimer.ATTEMPT))
        assertSame(before, run.model)
        assertTrue(run.effects.isEmpty())
        // While reconnecting it still counts.
        run.failed().send(SetupEvent.TimerFired(run.tag, SetupTimer.RECONNECT)).send(SetupEvent.TimerFired(run.tag, SetupTimer.ATTEMPT))
        assertEquals(2_000L, run.effect<SetupEffect.StartTimer>().delayMs)
    }

    @Test
    fun `a connection that opens after leaving is cancelled`() {
        val run = Run().connecting()
        val old = run.tag
        run.send(SetupEvent.Leave)
        assertEquals(SetupState.Idle, run.state)
        run.send(SetupEvent.SocketOpened(old))
        assertEquals(SetupState.Idle, run.state)
        run.closes(old, Farewell.CANCEL)
    }

    @Test
    fun `a late ready of a given-up relay shows nothing`() {
        val run = Run().connecting()
        val old = run.tag
        run.failed().send(SetupEvent.SocketText(old, "ready 600"))
        assertEquals("Connecting", run.state.toString())
        run.closes(old, null)
    }

    @Test
    fun `an old connection of the same session is closed without cancelling the session`() {
        val run = Run().waiting()
        val old = run.tag
        run.failed().send(SetupEvent.SocketOpened(old)).closes(old, null)
        assertTrue(run.state is SetupState.Waiting)
    }

    @Test
    fun `a new code replaces the session, events of the old one do nothing`() {
        val run = Run().waiting()
        val old = run.tag
        val session = (run.state as SetupState.Waiting).session
        run.send(SetupEvent.NewCode).closes(old, Farewell.CANCEL)
        run.send(SetupEvent.RelaysFound(run.tag, null, reached = false))
        assertNotEquals(session.sid, run.effect<SetupEffect.Connect>().session.sid)
        val before = run.state
        run.send(SetupEvent.SocketClosed(old, 4000)).send(SetupEvent.SocketFailed(old, 410)).send(SetupEvent.TimerFired(old, SetupTimer.DEADLINE))
            .send(SetupEvent.TimerFired(old, SetupTimer.CONNECTING))
        assertSame(before, run.state)
    }

    // ---- Leaving the screen ----

    @Test
    fun `in the background the connection ends and the code stays`() {
        val run = Run().waiting()
        val session = (run.state as SetupState.Waiting).session
        val socket = run.tag
        run.send(SetupEvent.Hidden).closes(socket, null)
        assertFalse("the deadline goes on", SetupTimer.DEADLINE in run.effect<SetupEffect.StopTimers>().timers)
        run.now += 60_000
        run.send(SetupEvent.Shown)
        assertSame(session, run.effect<SetupEffect.Connect>().session)
        assertEquals(WatchMode.RESUME, run.effect<SetupEffect.Connect>().mode)
        run.send(SetupEvent.Hidden)
        run.now += SESSION_MS
        run.send(SetupEvent.Shown).problem(SetupProblem.Expired)
    }

    @Test
    fun `hiding while connecting goes on with the same relay and secrets`() {
        val run = Run().connecting()
        val session = run.effect<SetupEffect.Connect>().session
        run.send(SetupEvent.Hidden).send(SetupEvent.Shown)
        assertSame(session, run.effect<SetupEffect.Connect>().session)
        assertEquals(WatchMode.CREATE, run.effect<SetupEffect.Connect>().mode)

        val early = Run().send(SetupEvent.Open).send(SetupEvent.Hidden).send(SetupEvent.Shown)
        assertEquals(Lookup.STORED, early.effect<SetupEffect.FindRelays>().lookup)
    }

    @Test
    fun `hiding drops received credentials`() {
        Run().confirm().send(SetupEvent.Hidden).problem(SetupProblem.Expired)
    }

    @Test
    fun `shown without having been hidden changes nothing`() {
        val run = Run().waiting()
        val before = run.model
        assertTrue(run.send(SetupEvent.Shown).effects.isEmpty())
        assertSame(before, run.model)
    }

    @Test
    fun `leaving in every state`() {
        for (run in listOf(Run(), Run().send(SetupEvent.Open), Run().connecting(), Run().waiting(), Run().confirm(), Run().confirm("ftp://x"))) {
            val was = run.state
            val tag = run.tag
            run.send(SetupEvent.Leave)
            assertEquals(was.toString(), SetupState.Idle, run.state)
            if (was is SetupState.Waiting) run.closes(tag, Farewell.CANCEL)
        }
    }

    @Test
    fun `leaving does not stop a sign-in, but hides its failure`() {
        val failed = Run().signingIn().send(SetupEvent.Leave)
        assertTrue(failed.state is SetupState.SigningIn)
        failed.send(SetupEvent.Open)
        assertTrue("no second setup meanwhile", failed.state is SetupState.SigningIn)
        assertEquals(SetupState.Idle, failed.send(SetupEvent.SignInFinished(failed.tag, SignInError.SERVER)).state)
    }

    // ---- In the same Wi-Fi, without a relay ----

    private val origin = "http://192.168.1.7:40123"

    /** The code for the Wi-Fi is on the screen. */
    private fun wifi(run: Run = Run().waiting()) = run.send(SetupEvent.Switch(SetupWay.WIFI)).also {
        it.pageFound(origin).send(SetupEvent.SocketOpened(it.tag)).send(SetupEvent.SocketText(it.tag, "ready 600"))
    }

    @Test
    fun `over the Wi-Fi the watch asks nobody`() {
        val run = Run().waiting()
        val session = (run.state as SetupState.Waiting).session
        val old = run.tag
        run.send(SetupEvent.Switch(SetupWay.WIFI)).closes(old, Farewell.CANCEL)
        run.none<SetupEffect.FindRelays>()
        run.none<SetupEffect.FindPage>()
        val connect = run.effect<SetupEffect.Connect>()
        assertEquals(LOCAL_RELAY, connect.relay)
        assertNotEquals("the relay has never heard of this session", session.sid, connect.session.sid)
        assertEquals(WIFI_MS, run.effects.filterIsInstance<SetupEffect.StartTimer>().single { it.timer == SetupTimer.ATTEMPT }.delayMs)
        assertTrue(run.effects.any { it is SetupEffect.StartTimer && it.timer == SetupTimer.CONNECTING })
        run.pageFound(origin).send(SetupEvent.SocketOpened(run.tag)).send(SetupEvent.SocketText(run.tag, "ready 600"))
        val waiting = run.state as SetupState.Waiting
        assertEquals(LOCAL_RELAY to origin, waiting.relay to waiting.page)
        run.send(SetupEvent.SocketEnvelope(run.tag, seal(waiting.session, ""))).send(SetupEvent.Accept).effect<SetupEffect.SignIn>()
    }

    @Test
    fun `without Wi-Fi the watch says so and looks for no relay`() {
        fun switched() = Run().waiting().send(SetupEvent.Switch(SetupWay.WIFI))
        val ends = listOf<(Run) -> Unit>(
            { it.failed() },
            { it.send(SetupEvent.TimerFired(it.tag, SetupTimer.ATTEMPT)) },
            { it.send(SetupEvent.TimerFired(SetupTag(it.tag.gen, 1), SetupTimer.CONNECTING)) },
        )
        for (end in ends) switched().also(end).run {
            problem(SetupProblem.NoWifi)
            none<SetupEffect.FindRelays>()
            none<SetupEffect.Connect>()
        }
        // The code names an address that is gone.
        val lost = wifi()
        val old = lost.tag
        lost.failed().problem(SetupProblem.NoWifi)
        lost.closes(old, Farewell.CANCEL)
    }

    @Test
    fun `only the user changes the way`() {
        val run = Run().connecting().failed().let { it.send(SetupEvent.RelaysFound(it.tag, null, reached = false)) }.failed()
        run.problem(SetupProblem.Offline)
        assertEquals(SetupWay.INTERNET, run.model.way)
        run.send(SetupEvent.Switch(SetupWay.WIFI)).failed().problem(SetupProblem.NoWifi)
        assertEquals("try again", LOCAL_RELAY, run.send(SetupEvent.NewCode).effect<SetupEffect.Connect>().relay)
        run.send(SetupEvent.Switch(SetupWay.INTERNET)).effect<SetupEffect.FindRelays>()
        run.none<SetupEffect.Connect>()
        assertEquals("the start screen's button", Lookup.STORED, wifi().send(SetupEvent.Open).effect<SetupEffect.FindRelays>().lookup)
    }

    @Test
    fun `in the background the watch goes on listening in the Wi-Fi`() {
        val run = wifi()
        val before = run.state as SetupState.Waiting
        val socket = run.tag
        assertTrue(run.send(SetupEvent.Hidden).effects.isEmpty())
        assertTrue(run.model.paused)
        assertTrue(run.send(SetupEvent.Shown).effects.isEmpty())
        assertFalse(run.model.paused)
        assertSame(before, run.state)
        run.send(SetupEvent.Hidden).send(SetupEvent.SocketEnvelope(run.tag, seal(before.session, "")))
        run.closes(socket, Farewell.ACK)
        val confirm = run.state
        assertTrue(confirm is SetupState.Confirm)
        assertSame("asks when the user is back", confirm, run.send(SetupEvent.Shown).state)
        run.send(SetupEvent.Hidden).problem(SetupProblem.Expired)

        val connecting = Run().waiting().send(SetupEvent.Switch(SetupWay.WIFI))
        assertTrue(connecting.send(SetupEvent.Hidden).effects.isEmpty())
        connecting.failed().problem(SetupProblem.NoWifi)
    }

    @Test
    fun `an expired code can still be exchanged for one of the other way`() {
        val run = Run().waiting()
        run.now += SESSION_MS
        assertEquals(LOCAL_RELAY, run.send(SetupEvent.Switch(SetupWay.WIFI)).effect<SetupEffect.Connect>().relay)
        val busy = Run().signingIn().send(SetupEvent.Switch(SetupWay.WIFI))
        assertTrue(busy.state is SetupState.SigningIn)
        assertTrue(busy.effects.isEmpty())
    }
}
