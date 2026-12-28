package de.mcdax.wristcards

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.security.SecureRandom

/**
 * "Set up on phone": runs [SetupFlow] in the process scope, so a setup survives an activity rebuild. The secrets of a
 * setup are only ever in its state, in memory: never in preferences, files, saved instance state or the log. If the
 * process dies they are gone, and a restored setup screen finds [SetupState.Idle] and goes back to the start.
 */
internal class PhoneSetup private constructor(context: Context) {
    companion object {
        @Volatile private var instance: PhoneSetup? = null

        /** Null if the feature is not configured (gradle.properties); the app then offers only the manual sign-in. */
        val config: SetupConfig?
            get() = SetupDebug.config ?: builtInConfig

        private val builtInConfig = setupConfig(
            BuildConfig.SETUP_PAGE_ORIGIN, BuildConfig.SETUP_PAGE_FALLBACK, BuildConfig.SETUP_RELAY_A, BuildConfig.SETUP_RELAY_B,
        )

        fun get(context: Context): PhoneSetup = instance ?: synchronized(this) {
            instance ?: PhoneSetup(context.applicationContext).also { instance = it }
        }
    }

    private val repo = AnkiRepository.get(context)
    private val store = EndpointListStore(context)
    private val transport: RelayTransport = OkHttpTransport()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wifi = WifiRelay(context, scope, away = { model.paused })
    private val random = SecureRandom()
    private val _state = MutableStateFlow<SetupState>(SetupState.Idle)
    val state: StateFlow<SetupState> get() = _state

    // Changed only by dispatch().
    @Volatile private var model = SetupModel()
    private val effects = Channel<SetupEffect>(Channel.UNLIMITED)

    // Used by the one coroutine that carries out the effects.
    private val sockets = mutableMapOf<SetupTag, RelaySocket>()
    private val timers = mutableMapOf<SetupTimer, Job>()

    init {
        // One after the other, in the order the state machine gave them: e.g. "ack" goes out before the sign-in, which
        // may bind the process to another network.
        scope.launch { for (effect in effects) perform(effect) }
    }

    fun open() = dispatch(SetupEvent.Open)

    @Synchronized
    fun dispatch(event: SetupEvent) {
        val step = SetupFlow(config?.relays.orEmpty()) { newSetupSession(random) }
            .reduce(model, event, SystemClock.elapsedRealtime())
        model = step.model
        _state.value = step.model.state
        step.effects.forEach { effects.trySend(it) }
    }

    private fun perform(effect: SetupEffect) {
        when (effect) {
            is SetupEffect.Connect -> {
                val tag = effect.tag
                val onEvent = { event: RelayEvent ->
                    dispatch(
                        when (event) {
                            RelayEvent.Opened -> SetupEvent.SocketOpened(tag)
                            is RelayEvent.Text -> SetupEvent.SocketText(tag, event.text)
                            is RelayEvent.Page -> SetupEvent.PageFound(tag, event.origin)
                            is RelayEvent.Envelope -> SetupEvent.SocketEnvelope(tag, event.bytes)
                            is RelayEvent.Closed -> SetupEvent.SocketClosed(tag, event.code)
                            is RelayEvent.Failed -> SetupEvent.SocketFailed(tag, event.status)
                        },
                    )
                }
                sockets[tag] = if (effect.relay == LOCAL_RELAY) wifi.connect(effect.session, onEvent)
                else transport.connect(effect.relay, effect.session, effect.mode, onEvent)
            }
            is SetupEffect.Close -> sockets.remove(effect.tag)?.close(effect.farewell)
            is SetupEffect.StartTimer -> {
                timers.remove(effect.timer)?.cancel()
                timers[effect.timer] = scope.launch {
                    delay(effect.delayMs)
                    dispatch(SetupEvent.TimerFired(effect.tag, effect.timer))
                }
            }
            is SetupEffect.StopTimers -> effect.timers.forEach { timers.remove(it)?.cancel() }
            is SetupEffect.FindRelays -> scope.launch { dispatch(findRelays(effect)) }
            is SetupEffect.FindPage -> scope.launch { config?.let { dispatch(SetupEvent.PageFound(effect.tag, findPage(it))) } }
            is SetupEffect.SignIn -> scope.launch {
                val result = repo.signIn(effect.url, effect.credentials.user, effect.credentials.password, SyncUrlMode.PHONE)
                val error = if (result == SyncResult.Ok) null else (result as? SyncResult.Failed)?.error ?: SignInError.OTHER
                dispatch(SetupEvent.SignInFinished(effect.tag, error))
            }
        }
    }

    private fun findRelays(effect: SetupEffect.FindRelays): SetupEvent.RelaysFound {
        val builtIn = config
        // Without a pinned key no list can be accepted, so nothing is fetched.
        if (builtIn == null || ENDPOINT_LIST_KEYS.isEmpty()) return SetupEvent.RelaysFound(effect.tag, null, reached = false)
        if (effect.lookup == Lookup.STORED) return SetupEvent.RelaysFound(effect.tag, store.load(builtIn)?.relays, reached = false)
        val answers = transport.fetch(ENDPOINT_LIST_MIRRORS).filterNotNull()
        return SetupEvent.RelaysFound(effect.tag, store.accept(answers, builtIn)?.relays, reached = answers.isNotEmpty())
    }

    /** Blocks for a few seconds at most; see [choosePage]. */
    private fun findPage(config: SetupConfig): String = choosePage(
        config.pages,
        listed = {
            if (ENDPOINT_LIST_KEYS.isEmpty()) emptyList() else {
                (store.load(config) ?: store.accept(transport.fetch(ENDPOINT_LIST_MIRRORS).filterNotNull(), config))?.pages.orEmpty()
            }
        },
        answering = { pages ->
            val answers = transport.fetch(pages.map { it + PAGE_CHECK_PATH })
            pages.filterIndexed { i, _ -> isSetupPageAnswer(answers[i]) }.toSet()
        },
    )
}

/** The last accepted signed list and the highest serial seen, which outlives the list. Nothing in here is secret. */
internal class EndpointListStore(context: Context) {
    private val prefs = context.getSharedPreferences("setup_endpoints", Context.MODE_PRIVATE)

    /** The stored list while it is fresh; its signature is checked again every time. */
    @Synchronized
    fun load(builtIn: SetupConfig): EndpointList? {
        val now = System.currentTimeMillis()
        if (!endpointListFresh(prefs.getLong("fetched", 0), now)) return null
        val bytes = prefs.getString("list", null)?.let { Base64.decode(it, Base64.NO_WRAP) } ?: return null
        return acceptEndpointList(bytes, ENDPOINT_LIST_KEYS, prefs.getLong("serial", 0), now / 1000, builtIn)
    }

    /**
     * Stores and returns the newest valid list among [answers], or returns null. Lookups can overlap: comparing with
     * the stored serial and saving are one step, so an older list never replaces a newer one.
     */
    @Synchronized
    fun accept(answers: List<ByteArray>, builtIn: SetupConfig): EndpointList? {
        val now = System.currentTimeMillis()
        val (bytes, list) = answers
            .mapNotNull { bytes -> acceptEndpointList(bytes, ENDPOINT_LIST_KEYS, prefs.getLong("serial", 0), now / 1000, builtIn)?.let { bytes to it } }
            .maxByOrNull { it.second.serial } ?: return null
        prefs.edit()
            .putString("list", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .putLong("fetched", now)
            .putLong("serial", list.serial)
            .apply()
        return list
    }
}
