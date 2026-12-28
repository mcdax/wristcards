package de.mcdax.wristcards

// "Set up on phone" as a pure state machine: (model, event, time) → (model, effects). PhoneSetup.kt feeds it events
// and carries out the effects; PhoneSetupScreen.kt draws the state.

/**
 * What the setup screen shows. States that hold secrets are plain classes whose [toString] names only the class, so
 * a state that ends up in a log or an exception reveals nothing.
 */
internal sealed interface SetupState {
    /** No setup running. */
    data object Idle : SetupState

    /** Looking for a relay that answers; the code is shown only after its `ready`. */
    class Connecting(
        /** Secrets of the attempt at [queue]'s first relay; every relay gets fresh ones. Null while looking up relays. */
        val session: SetupSession?,
        val deadline: Long,
        val queue: List<Relay>,
        val tried: Set<Relay>,
        /** The relays of the stored list, used if the mirrors have nothing better. */
        val stored: List<Relay>?,
        val lookup: Lookup?,
        /** The mirrors have been asked. */
        val fetched: Boolean,
        /** Something answered, so the problem is not the watch's connection. */
        val answered: Boolean,
        /** Origin of the setup page, once the watch has checked which one answers. */
        val page: String?,
    ) : SetupState {
        /** Getting into the Wi-Fi, see [SetupWay.WIFI]. */
        val local get() = queue.firstOrNull() == LOCAL_RELAY
        override fun toString() = "Connecting"
    }

    /** The relay is ready. The code is on the screen as soon as [page] is known too; until then it is "Connecting…". */
    class Waiting(
        val session: SetupSession,
        val relay: Relay,
        val deadline: Long,
        val connected: Boolean,
        /** Reconnects since the last `ready`, for the backoff. */
        val retries: Int,
        val page: String?,
    ) : SetupState {
        val local get() = relay == LOCAL_RELAY
        override fun toString() = "Waiting"
    }

    /** "Sign in?". [url] is the checked address: shown, and used unchanged. */
    class Confirm(val credentials: SetupCredentials, val url: String, val encrypted: Boolean, val deadline: Long) : SetupState {
        override fun toString() = "Confirm"
    }

    /** [left]: the user has left the screen; the sign-in goes on, but a failure is no longer shown. */
    data class SigningIn(val left: Boolean = false) : SetupState

    data class Problem(val kind: SetupProblem) : SetupState

    data object Done : SetupState
}

/** Where relays are looked up: the stored signed list, or its mirrors. */
internal enum class Lookup { STORED, MIRRORS }

internal sealed interface SetupProblem {
    data object Expired : SetupProblem
    data object Offline : SetupProblem
    data object Unavailable : SetupProblem
    /** Only in the Wi-Fi: the watch did not get into one, or lost it. */
    data object NoWifi : SetupProblem
    data object BadMessage : SetupProblem
    data object BadServer : SetupProblem
    data object UpdateApp : SetupProblem
    data class SignInFailed(val error: SignInError) : SetupProblem
}

/**
 * How the message gets from the phone to the watch: [INTERNET] through a relay, or [WIFI] straight to the watch, which
 * then is page and relay itself ([LOCAL_RELAY], WifiServer.kt). Only the user changes the way: whoever controls the
 * Wi-Fi could otherwise force it by blocking the relays, and over plain HTTP put a page of his own in its place.
 */
internal enum class SetupWay { INTERNET, WIFI }

/** The watch itself in the code of [SetupWay.WIFI]; setup-page/watch/config.js knows the id. No relay may ever get it. */
internal val LOCAL_RELAY = Relay("w", "")

/** What a timer or a connection belongs to: the setup [gen] and the connection attempt [conn] that started it. */
internal data class SetupTag(val gen: Int, val conn: Int)

/** Per connection: [ATTEMPT], [RECONNECT]; per setup: [CONNECTING] (the whole search for a relay), [DEADLINE]. */
internal enum class SetupTimer { ATTEMPT, CONNECTING, RECONNECT, DEADLINE }

internal sealed interface SetupEvent {
    /** The button on the start screen. */
    data object Open : SetupEvent
    data object NewCode : SetupEvent
    /** A new code for the other [way]. */
    data class Switch(val way: SetupWay) : SetupEvent
    data object Accept : SetupEvent
    data object Decline : SetupEvent
    /** The setup screen came to the front, went to the background, was left for good. */
    data object Shown : SetupEvent
    data object Hidden : SetupEvent
    data object Leave : SetupEvent

    /** Events that belong to an effect; they are dropped if their [tag] is no longer the current one. */
    sealed interface Tagged : SetupEvent { val tag: SetupTag }
    /** [relays] null: no valid list. [reached]: a mirror answered at all. */
    class RelaysFound(override val tag: SetupTag, val relays: List<Relay>?, val reached: Boolean) : Tagged
    /** The setup page for the QR code of this setup. */
    class PageFound(override val tag: SetupTag, val origin: String) : Tagged
    class SocketOpened(override val tag: SetupTag) : Tagged
    class SocketText(override val tag: SetupTag, val text: String) : Tagged
    class SocketEnvelope(override val tag: SetupTag, val bytes: ByteArray) : Tagged
    /** Closed by the relay with [code]. */
    class SocketClosed(override val tag: SetupTag, val code: Int) : Tagged
    /** Refused with the HTTP [status], or (null) no answer or a lost connection. */
    class SocketFailed(override val tag: SetupTag, val status: Int?) : Tagged
    class TimerFired(override val tag: SetupTag, val timer: SetupTimer) : Tagged
    /** [error] null: signed in. */
    class SignInFinished(override val tag: SetupTag, val error: SignInError?) : Tagged
}

internal sealed interface SetupEffect {
    class FindRelays(val tag: SetupTag, val lookup: Lookup) : SetupEffect
    /** Checks which setup page answers; always ends with [SetupEvent.PageFound]. */
    class FindPage(val tag: SetupTag) : SetupEffect
    class Connect(val tag: SetupTag, val relay: Relay, val session: SetupSession, val mode: WatchMode) : SetupEffect {
        override fun toString() = "Connect"
    }
    /** Closes the connection of [tag], after sending [farewell] if it is open. */
    class Close(val tag: SetupTag, val farewell: Farewell?) : SetupEffect
    /** (Re)starts [timer]. */
    class StartTimer(val tag: SetupTag, val timer: SetupTimer, val delayMs: Long) : SetupEffect
    class StopTimers(val timers: Set<SetupTimer>) : SetupEffect
    class SignIn(val tag: SetupTag, val credentials: SetupCredentials, val url: String) : SetupEffect {
        override fun toString() = "SignIn"
    }
}

/** Last word to the relay: envelope received, or the user left. */
internal enum class Farewell(val text: String) { ACK("ack"), CANCEL("cancel") }

/**
 * [gen] counts setups (start button, "New code"), [conn] connection attempts and lookups. [sessionConn] is the first
 * attempt of the current session: a connection that opens late may only be cancelled at the relay if it belongs to
 * another session. [paused]: the screen is in the background. [way] stays the same for "New code" and "Try again".
 */
internal class SetupModel(
    val state: SetupState = SetupState.Idle,
    val gen: Int = 0,
    val conn: Int = 0,
    val sessionConn: Int = 0,
    val paused: Boolean = false,
    val way: SetupWay = SetupWay.INTERNET,
) {
    val tag get() = SetupTag(gen, conn)

    fun with(state: SetupState = this.state, conn: Int = this.conn, sessionConn: Int = this.sessionConn, paused: Boolean = this.paused) =
        SetupModel(state, gen, conn, sessionConn, paused, way)
}

internal class SetupStep(val model: SetupModel, val effects: List<SetupEffect> = emptyList())

/** The watch drops a session this long after it created it, 10 s before the relay does. */
internal const val SESSION_MS = (SESSION_SECONDS - 10) * 1000L

/** Safety margin on the remaining time the relay names. */
private const val READY_MARGIN_MS = 5_000L

/** Per relay until `ready`, and for the whole "Connecting…". */
internal const val ATTEMPT_MS = 6_000L
internal const val CONNECTING_MS = 25_000L

/** Until the watch is in the Wi-Fi: next to its phone it usually keeps it switched off. */
internal const val WIFI_MS = 20_000L

private val BACKOFF_MS = listOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

/** Close code of the relay for "expired". */
private const val CLOSE_EXPIRED = 4000

private val NOT_FOUND_OR_GONE = setOf(404, 410)

/** [builtIn]: the app's own relays, preferred one first. [newSession] makes fresh secrets. */
internal class SetupFlow(private val builtIn: List<Relay>, private val newSession: () -> SetupSession) {

    /** Times are milliseconds of one monotonic clock. */
    fun reduce(model: SetupModel, event: SetupEvent, now: Long): SetupStep {
        // The deadline comes first, whatever the event is: nothing may act on an expired session.
        val deadline = when (val s = model.state) {
            is SetupState.Connecting -> s.deadline
            is SetupState.Waiting -> s.deadline
            is SetupState.Confirm -> s.deadline
            else -> null
        }
        if (deadline != null && now >= deadline) {
            val expired = end(model, SetupState.Problem(SetupProblem.Expired))
            // Leaving and asking for a new code still do what they say.
            if (event != SetupEvent.Leave && event != SetupEvent.NewCode && event !is SetupEvent.Switch) return expired
            val next = reduce(expired.model, event, now)
            return SetupStep(next.model, expired.effects + next.effects)
        }
        return when (event) {
            SetupEvent.Open -> open(model, SetupWay.INTERNET, now)
            SetupEvent.NewCode -> open(model, model.way, now)
            is SetupEvent.Switch -> open(model, event.way, now)
            SetupEvent.Accept -> accept(model)
            SetupEvent.Decline -> if (model.state is SetupState.Confirm) end(model, SetupState.Idle) else SetupStep(model)
            SetupEvent.Shown -> shown(model, now)
            SetupEvent.Hidden -> hidden(model)
            SetupEvent.Leave -> when (model.state) {
                // Signing in cannot be interrupted safely: it goes on, and if it works the deck list shows it.
                is SetupState.SigningIn -> SetupStep(model.with(SetupState.SigningIn(left = true)))
                else -> end(model, SetupState.Idle)
            }
            is SetupEvent.Tagged -> if (current(model, event)) tagged(model, event, now) else stale(model, event)
        }
    }

    private fun current(model: SetupModel, event: SetupEvent.Tagged): Boolean {
        // These cover a whole setup, not one connection.
        val perSetup = event is SetupEvent.PageFound || event is SetupEvent.TimerFired && (event.timer == SetupTimer.DEADLINE || event.timer == SetupTimer.CONNECTING)
        return if (perSetup) event.tag.gen == model.gen else event.tag == model.tag
    }

    /** An event of something that is no longer current: ignored, but a connection must not stay open. */
    private fun stale(model: SetupModel, event: SetupEvent.Tagged): SetupStep {
        val farewell = when (event) {
            is SetupEvent.SocketOpened -> {
                val sameSession = event.tag.gen == model.gen && event.tag.conn >= model.sessionConn &&
                    (model.state is SetupState.Connecting || model.state is SetupState.Waiting)
                if (sameSession) null else Farewell.CANCEL
            }
            is SetupEvent.SocketText, is SetupEvent.SocketEnvelope -> null
            else -> return SetupStep(model)
        }
        return SetupStep(model, listOf(SetupEffect.Close(event.tag, farewell)))
    }

    private fun tagged(model: SetupModel, event: SetupEvent.Tagged, now: Long): SetupStep = when (event) {
        is SetupEvent.RelaysFound -> relaysFound(model, event, now)
        is SetupEvent.PageFound -> when (val s = model.state) {
            is SetupState.Connecting -> SetupStep(model.with(s.copy(page = event.origin)))
            is SetupState.Waiting -> SetupStep(model.with(s.copy(page = event.origin)))
            else -> SetupStep(model)
        }
        is SetupEvent.SocketOpened -> when (val s = model.state) {
            is SetupState.Connecting -> SetupStep(model.with(s.copy(answered = true)))
            else -> SetupStep(model)
        }
        is SetupEvent.SocketText -> when (val seconds = parseRelayText(event.text)) {
            null -> lost(model, now, answered = true)
            else -> ready(model, now, seconds)
        }
        is SetupEvent.SocketEnvelope -> envelope(model, event.bytes, now)
        is SetupEvent.SocketClosed ->
            if (event.code == CLOSE_EXPIRED && model.state is SetupState.Waiting) end(model, SetupState.Problem(SetupProblem.Expired))
            else lost(model, now, answered = true)
        is SetupEvent.SocketFailed ->
            if (event.status in NOT_FOUND_OR_GONE && model.state is SetupState.Waiting) end(model, SetupState.Problem(SetupProblem.Expired))
            else lost(model, now, answered = event.status != null)
        is SetupEvent.TimerFired -> timer(model, event.timer, now)
        is SetupEvent.SignInFinished -> when (val s = model.state) {
            is SetupState.SigningIn -> SetupStep(
                model.with(
                    when {
                        s.left -> SetupState.Idle
                        event.error == null -> SetupState.Done
                        else -> SetupState.Problem(SetupProblem.SignInFailed(event.error))
                    },
                ),
            )
            else -> SetupStep(model)
        }
    }

    private fun open(model: SetupModel, way: SetupWay, now: Long): SetupStep {
        if (model.state is SetupState.SigningIn) return SetupStep(model)
        val left = end(model, SetupState.Idle)
        val fresh = SetupModel(gen = model.gen + 1, conn = model.conn + 1, way = way)
        val state = SetupState.Connecting(
            session = null, deadline = now + SESSION_MS, queue = emptyList(), tried = emptySet(), stored = null,
            lookup = Lookup.STORED, fetched = false, answered = false, page = null,
        )
        val phase = left.effects + SetupEffect.StartTimer(fresh.tag, SetupTimer.CONNECTING, CONNECTING_MS)
        if (way == SetupWay.WIFI) {
            // Nothing to look up: the watch names its page itself once it is in the Wi-Fi.
            val step = attempt(fresh, state.copy(queue = listOf(LOCAL_RELAY), lookup = null, fetched = true), now)
            return SetupStep(step.model, phase + step.effects)
        }
        return SetupStep(
            fresh.with(state, sessionConn = fresh.conn),
            phase + SetupEffect.FindRelays(fresh.tag, Lookup.STORED) + SetupEffect.FindPage(fresh.tag),
        )
    }

    /** Order of relays: the stored list or the preferred built-in one; then a newly fetched list or all built-in ones. */
    private fun relaysFound(model: SetupModel, event: SetupEvent.RelaysFound, now: Long): SetupStep {
        val s = model.state as? SetupState.Connecting ?: return SetupStep(model)
        val next = when (s.lookup) {
            Lookup.STORED -> s.copy(stored = event.relays, queue = event.relays ?: builtIn.take(1))
            Lookup.MIRRORS -> s.copy(
                fetched = true, answered = s.answered || event.reached,
                queue = (event.relays ?: s.stored ?: builtIn).filterNot { it in s.tried },
            )
            null -> return SetupStep(model)
        }
        return attempt(model, next.copy(lookup = null), now)
    }

    /** Connects to the first relay of the queue with fresh secrets, or looks for more relays, or gives up. */
    private fun attempt(model: SetupModel, s: SetupState.Connecting, now: Long): SetupStep {
        val conn = model.conn + 1
        val tag = SetupTag(model.gen, conn)
        val relay = s.queue.firstOrNull()
        if (relay == null) {
            if (s.fetched) return end(model, unreachable(model, s))
            val state = s.copy(session = null, lookup = Lookup.MIRRORS)
            return SetupStep(
                model.with(state, conn = conn, sessionConn = conn),
                listOf(SetupEffect.StopTimers(setOf(SetupTimer.ATTEMPT)), SetupEffect.FindRelays(tag, Lookup.MIRRORS)),
            )
        }
        val session = newSession()
        val state = s.copy(session = session, deadline = now + SESSION_MS, tried = s.tried + relay)
        return SetupStep(model.with(state, conn = conn, sessionConn = conn), connect(tag, relay, session, WatchMode.CREATE, state.deadline, now))
    }

    private fun unreachable(model: SetupModel, s: SetupState.Connecting) = SetupState.Problem(
        if (model.way == SetupWay.WIFI) SetupProblem.NoWifi else if (s.answered) SetupProblem.Unavailable else SetupProblem.Offline,
    )

    private fun connect(tag: SetupTag, relay: Relay, session: SetupSession, mode: WatchMode, deadline: Long, now: Long) = listOf(
        SetupEffect.StartTimer(tag, SetupTimer.DEADLINE, deadline - now),
        SetupEffect.StartTimer(tag, SetupTimer.ATTEMPT, if (relay == LOCAL_RELAY) WIFI_MS else ATTEMPT_MS),
        SetupEffect.Connect(tag, relay, session, mode),
    )

    /** `ready`: the code can be shown. The relay's remaining time can only shorten the watch's own deadline. */
    private fun ready(model: SetupModel, now: Long, seconds: Int): SetupStep {
        val relayDeadline = now + seconds * 1000L - READY_MARGIN_MS
        val state = when (val s = model.state) {
            is SetupState.Connecting -> SetupState.Waiting(
                s.session ?: return SetupStep(model), s.queue.first(), minOf(s.deadline, relayDeadline), connected = true, retries = 0, s.page,
            )
            is SetupState.Waiting -> s.copy(deadline = minOf(s.deadline, relayDeadline), connected = true, retries = 0)
            else -> return SetupStep(model)
        }
        return SetupStep(
            model.with(state),
            listOf(
                SetupEffect.StopTimers(setOf(SetupTimer.ATTEMPT, SetupTimer.CONNECTING, SetupTimer.RECONNECT)),
                SetupEffect.StartTimer(model.tag, SetupTimer.DEADLINE, state.deadline - now),
            ),
        )
    }

    /** The connection is gone, refused or broke the protocol: next relay, or back to the same one while the code is shown. */
    private fun lost(model: SetupModel, now: Long, answered: Boolean): SetupStep = when (val s = model.state) {
        is SetupState.Connecting -> {
            if (s.session == null) SetupStep(model) else {
                val step = attempt(model, s.copy(queue = s.queue.drop(1), answered = s.answered || answered), now)
                SetupStep(step.model, listOf(SetupEffect.Close(model.tag, Farewell.CANCEL)) + step.effects)
            }
        }
        // The address in the code leads nowhere any more.
        is SetupState.Waiting -> if (model.way == SetupWay.WIFI) end(model, SetupState.Problem(SetupProblem.NoWifi)) else {
            val conn = model.conn + 1
            val tag = SetupTag(model.gen, conn)
            val state = s.copy(connected = false, retries = s.retries + 1)
            SetupStep(
                model.with(state, conn = conn),
                listOf(
                    SetupEffect.Close(model.tag, null),
                    SetupEffect.StopTimers(setOf(SetupTimer.ATTEMPT)),
                    SetupEffect.StartTimer(tag, SetupTimer.RECONNECT, BACKOFF_MS[s.retries.coerceAtMost(BACKOFF_MS.lastIndex)]),
                ),
            )
        }
        else -> SetupStep(model, listOf(SetupEffect.Close(model.tag, null)))
    }

    private fun resume(model: SetupModel, s: SetupState.Waiting, now: Long): SetupStep {
        val conn = model.conn + 1
        val tag = SetupTag(model.gen, conn)
        return SetupStep(model.with(s, conn = conn, paused = false), connect(tag, s.relay, s.session, WatchMode.RESUME, s.deadline, now))
    }

    private fun timer(model: SetupModel, timer: SetupTimer, now: Long): SetupStep {
        val s = model.state
        return when (timer) {
            // Already under way when `ready` stopped it: the connection is fine.
            SetupTimer.ATTEMPT -> if (s is SetupState.Waiting && s.connected) SetupStep(model) else lost(model, now, answered = false)
            SetupTimer.CONNECTING -> if (s !is SetupState.Connecting) SetupStep(model) else end(model, unreachable(model, s))
            SetupTimer.RECONNECT -> if (s is SetupState.Waiting) resume(model, s, now) else SetupStep(model)
            // Fired a little early (the deadline itself was checked above): once more for the rest.
            SetupTimer.DEADLINE -> {
                val deadline = when (s) {
                    is SetupState.Connecting -> s.deadline
                    is SetupState.Waiting -> s.deadline
                    is SetupState.Confirm -> s.deadline
                    else -> return SetupStep(model)
                }
                SetupStep(model, listOf(SetupEffect.StartTimer(model.tag, SetupTimer.DEADLINE, deadline - now)))
            }
        }
    }

    private fun envelope(model: SetupModel, bytes: ByteArray, now: Long): SetupStep {
        val s = model.state as? SetupState.Waiting ?: return lost(model, now, answered = true)
        val state = when (val result = openEnvelope(bytes, s.session)) {
            is EnvelopeResult.Ok -> when (val check = checkSyncUrl(result.credentials.server, SyncUrlMode.PHONE)) {
                is SyncUrlCheck.Ok -> SetupState.Confirm(result.credentials, check.url, check.encrypted, s.deadline)
                is SyncUrlCheck.Refused -> SetupState.Problem(SetupProblem.BadServer)
            }
            EnvelopeResult.Unsupported -> SetupState.Problem(SetupProblem.UpdateApp)
            EnvelopeResult.Invalid -> SetupState.Problem(SetupProblem.BadMessage)
        }
        val step = end(model, state, Farewell.ACK)
        // The confirmation keeps the code's deadline.
        val deadline = if (state !is SetupState.Confirm) emptyList() else {
            listOf(SetupEffect.StartTimer(step.model.tag, SetupTimer.DEADLINE, s.deadline - now))
        }
        return SetupStep(step.model, step.effects + deadline)
    }

    private fun accept(model: SetupModel): SetupStep {
        val s = model.state as? SetupState.Confirm ?: return SetupStep(model)
        val step = end(model, SetupState.SigningIn())
        return SetupStep(step.model, step.effects + SetupEffect.SignIn(step.model.tag, s.credentials, s.url))
    }

    private fun hidden(model: SetupModel): SetupStep = when (val s = model.state) {
        // The relay keeps the session, and a message sent meanwhile, until the watch is back. In the Wi-Fi the watch is
        // the relay: it goes on, so the phone can still reach it.
        is SetupState.Connecting, is SetupState.Waiting -> if (model.way == SetupWay.WIFI) SetupStep(model.with(paused = true)) else {
            val state = if (s is SetupState.Waiting) s.copy(connected = false, retries = 0) else s
            val next = model.with(state, conn = model.conn + 1, paused = true)
            val allButDeadline = SetupTimer.entries.toSet() - SetupTimer.DEADLINE
            SetupStep(next, listOf(SetupEffect.Close(model.tag, null), SetupEffect.StopTimers(allButDeadline)))
        }
        is SetupState.Confirm -> end(model, SetupState.Problem(SetupProblem.Expired))
        else -> SetupStep(model)
    }

    private fun shown(model: SetupModel, now: Long): SetupStep {
        if (!model.paused) return SetupStep(model)
        if (model.way == SetupWay.WIFI) return SetupStep(model.with(paused = false))
        return when (val s = model.state) {
            is SetupState.Waiting -> resume(model, s, now)
            is SetupState.Connecting -> {
                val next = model.with(s, conn = model.conn + 1, paused = false)
                val phase = SetupEffect.StartTimer(next.tag, SetupTimer.CONNECTING, CONNECTING_MS)
                val relay = s.queue.firstOrNull()
                // The interrupted attempt again with the same secrets: if the relay already has the session, it attaches.
                if (s.session != null && relay != null) {
                    SetupStep(next, listOf(phase) + connect(next.tag, relay, s.session, WatchMode.CREATE, s.deadline, now))
                } else {
                    SetupStep(next, listOf(phase, SetupEffect.FindRelays(next.tag, s.lookup ?: Lookup.STORED)))
                }
            }
            else -> SetupStep(model.with(paused = false))
        }
    }

    /**
     * Ends the connection and every timer and goes to [state]. Secrets of the old state are gone with it. The new
     * connection number makes everything still under way stale.
     */
    private fun end(model: SetupModel, state: SetupState, farewell: Farewell = Farewell.CANCEL): SetupStep {
        val effects = when (model.state) {
            is SetupState.Connecting, is SetupState.Waiting ->
                listOf(SetupEffect.Close(model.tag, farewell), SetupEffect.StopTimers(SetupTimer.entries.toSet()))
            is SetupState.Confirm -> listOf(SetupEffect.StopTimers(SetupTimer.entries.toSet()))
            else -> emptyList()
        }
        return SetupStep(model.with(state, conn = model.conn + 1, paused = false), effects)
    }
}

private fun SetupState.Connecting.copy(
    session: SetupSession? = this.session,
    deadline: Long = this.deadline,
    queue: List<Relay> = this.queue,
    tried: Set<Relay> = this.tried,
    stored: List<Relay>? = this.stored,
    lookup: Lookup? = this.lookup,
    fetched: Boolean = this.fetched,
    answered: Boolean = this.answered,
    page: String? = this.page,
) = SetupState.Connecting(session, deadline, queue, tried, stored, lookup, fetched, answered, page)

private fun SetupState.Waiting.copy(
    deadline: Long = this.deadline,
    connected: Boolean = this.connected,
    retries: Int = this.retries,
    page: String? = this.page,
) = SetupState.Waiting(session, relay, deadline, connected, retries, page)
