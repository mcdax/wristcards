package de.mcdax.wristcards

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.content.Context
import android.net.Network
import anki.decks.DeckTreeNode
import anki.scheduler.BuryOrSuspendCardsRequest
import anki.scheduler.CardAnswer
import anki.scheduler.QueuedCards
import anki.sync.FullUploadOrDownloadRequest
import anki.sync.SyncAuth
import anki.sync.SyncCollectionResponse.ChangesRequired
import anki.sync.SyncLoginRequest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import net.ankiweb.rsdroid.Backend
import net.ankiweb.rsdroid.BackendException
import net.ankiweb.rsdroid.BackendFactory
import net.ankiweb.rsdroid.exceptions.BackendInvalidInputException
import java.io.File

/** A card as the watch shows it. */
data class ReviewCard(
    val queued: QueuedCards.QueuedCard,
    val question: CardSide,
    val answer: CardSide,
    // Intervals for Again/Hard/Good/Easy, e.g. "<1m", "6m", "1d", "4d"
    val intervals: List<String>,
    val shownAtMillis: Long,
    /** Anki's flag, 1 to 7 ([CardFlag]); 0 = none. */
    val flag: Int = 0,
    /** Whether the note has Anki's tag "marked". */
    val marked: Boolean = false,
)

/** Takes a card out of the queue without rating it (Anki's own operations). */
enum class Removal {
    /** Until the next Anki day. */
    BURY,
    /** Until it is unsuspended in Anki. */
    SUSPEND,
}

/** Result of a sync or sign-in. */
sealed interface SyncResult {
    data object Ok : SyncResult
    /**
     * [keepPassword]: a failed sign-in sent nothing ([SignInError.keepsPassword]); the form keeps the password.
     * [error]: the class of a failed sign-in, null for a failed sync.
     */
    data class Failed(val message: String, val keepPassword: Boolean = false, val error: SignInError? = null) : SyncResult
    /**
     * Server and watch both have incompatible changes (e.g. note type changed on the PC, different account).
     * One side has to win, so only after asking: sync(resolve = …).
     */
    data object NeedsFullDownload : SyncResult
}

/** Deletes the collection, its journals, the media database and the media folder in [dir]; false if something is left. */
internal fun deleteCollectionFiles(dir: File): Boolean =
    dir.listFiles { file -> file.name.startsWith("collection.") }.orEmpty().map { it.deleteRecursively() }.all { it }

/** How a conflict is resolved once the user has confirmed it. */
enum class ConflictChoice {
    /** Replace the watch's collection with the server's; ratings made on the watch since the last sync are lost. */
    USE_SERVER,
    /** Overwrite the server with the watch's collection; changes made on the PC since the last sync are lost. */
    USE_WATCH,
}

/**
 * Holds the Anki collection on the watch and talks directly to the sync server.
 * Suspending core calls run serialized on Dispatchers.IO.
 * Initialization also happens on IO (app and complication).
 */
class AnkiRepository private constructor(private val context: Context) : ReviewCards {
    companion object {
        @Volatile private var instance: AnkiRepository? = null

        /** Whether the collection is already open in this process (then computing fresh is cheap). */
        val isLoaded: Boolean get() = instance != null

        /** Exactly one backend per process, even when the activity is recreated. */
        fun get(context: Context): AnkiRepository =
            instance ?: synchronized(this) {
                instance ?: AnkiRepository(context.applicationContext).also { instance = it }
            }
    }

    // Reading isLoaded for a cache hit must not load the native library.
    init {
        val start = android.os.SystemClock.elapsedRealtime()
        System.loadLibrary("rsdroid")
        if (BuildConfig.DEBUG) android.util.Log.d("AnkiPerf", "native=${android.os.SystemClock.elapsedRealtime()-start}ms thread=${Thread.currentThread().name}")
    }

    // Watch language, so the core translates intervals ("2 d") and messages like Anki itself.
    private val backend: Backend = BackendFactory.getBackend(
        context.resources.configuration.locales.let { l -> (0 until l.size()).map { l[it].toLanguageTag() } },
    )
    private val dir = context.filesDir
    private val collectionFile = File(dir, "collection.anki2")
    private val mediaDir = File(dir, "collection.media").apply { mkdirs() }
    private val mediaDb = File(dir, "collection.media.db")
    // Exists while signing out deletes the user's data; if the process ends in between, the next start finishes it.
    private val signOutMarker = File(dir, "signing-out")

    private val mediaRoot by lazy { mediaDir.canonicalFile.toPath() }

    /**
     * File from the media folder; null if not (yet) synced or outside the folder.
     * Touches the file system, so call only on IO.
     */
    fun mediaFile(name: String): File? = runCatching {
        File(mediaDir, android.net.Uri.decode(name)).canonicalFile
            // Compare path components, not characters: otherwise "collection.media.db" would match too.
            .takeIf { it.toPath().startsWith(mediaRoot) && it.isFile }
    }.getOrNull()
    private var auth: SyncAuth? = null
    // Stored host key and watch settings (Wi-Fi, media)
    private val credentials = SyncCredentials(context)
    private val settings = SettingsStore.get(context)

    // The core cannot handle concurrent calls; during a full sync the collection is closed.
    private val lock = Mutex()
    // Network binding and sign-in/sync never run twice at once; separate from [lock] so waiting
    // for Wi-Fi and the media sync do not block studying.
    private val networkLock = Mutex()

    // Undo reverts exactly the last rating, bury or suspend.
    private val undoSteps = UndoSteps()
    override val undoStep get() = undoSteps.current
    // The card the last undo brought back, until something is done with it, see [answer].
    private var restoredCard: Long? = null

    // Prepared display only, never stored scheduler states.
    // Read/write only under lock; keep small for the ARM32 watch.
    private val renderedCards = linkedMapOf<Long, Pair<CardSide, CardSide>>()
    private var renderGeneration = 0L
    /** Before a sync and whatever else replaces the collection's content: the core forgets its undo history then too. */
    private fun invalidateRenderedCards() {
        undoSteps.drop()
        renderedCards.clear()
        renderGeneration++
    }

    /** Optional preloading: no deck switch, no rating, no network. */
    suspend fun preloadUpcomingCards() {
        val (generation, ids) = io {
            renderGeneration to backend.getQueuedCards(4, false).cardsList.map { it.card.id }
        }
        for (id in ids) {
            kotlinx.coroutines.yield()
            io {
                if (generation == renderGeneration) renderedSides(id)
            }
        }
    }

    private suspend fun <T> io(block: suspend () -> T): T =
        withContext(Dispatchers.IO) { lock.withLock { block() } }

    init {
        val start = android.os.SystemClock.elapsedRealtime()
        if (signOutMarker.exists()) deleteUserData()
        openCollection()
        if (BuildConfig.DEBUG) android.util.Log.d("AnkiPerf", "open=${android.os.SystemClock.elapsedRealtime()-start}ms thread=${Thread.currentThread().name}")
    }

    private fun openCollection() {
        backend.openCollection(collectionFile.path, mediaDir.path, mediaDb.path)
    }

    /** Everything that belongs to the account; settings such as buttons and colours stay. The collection must be closed. */
    private fun deleteUserData() {
        credentials.clear()
        auth = null
        // Deck IDs of this collection mean nothing in the next one.
        settings.update { it.withoutDecks() }
        DueCache(context).clear(context)
        if (deleteCollectionFiles(dir)) signOutMarker.delete()
        else android.util.Log.w("Wristcards", "sign-out: not all files deleted, trying again at the next start")
        mediaDir.mkdirs()
    }

    private fun reopenAfterFullSync() {
        try {
            openCollection()
        } catch (_: BackendInvalidInputException.BackendCollectionAlreadyOpenException) {
            // If the full sync failed before closing, the collection is still open.
        }
    }

    /** [block] decides which connection each of its parts uses ([SyncConnection]); only under [networkLock]. */
    private suspend fun <T> connected(block: suspend SyncConnection<Network>.() -> T): T = SyncConnection.use(
        WatchNetworks(context),
        allowCellular = { settings.current.cellularSync },
        noNetwork = { NoNetworkException(context.getString(R.string.no_wifi)) },
        // The core keeps its HTTP connections open for the next request, even if the process is on another network by
        // then. Setting no certificate of our own is the way to give it a new HTTP client.
        onSwitch = { lock.withLock { backend.setCustomCertificate("") } },
        log = { android.util.Log.i("Wristcards", it) },
        clock = android.os.SystemClock::elapsedRealtime,
        block = block,
    )

    // Order: stored host key, otherwise (never signed in) the BuildConfig values.
    private fun login(): SyncAuth = auth ?: credentials.load()?.also { auth = it } ?: run {
        if (credentials.account == Account.SignedOut) error(context.getString(R.string.not_signed_in))
        backend.syncLogin(
            SyncLoginRequest.newBuilder()
                .setUsername(BuildConfig.SYNC_USER)
                .setPassword(BuildConfig.SYNC_PASSWORD)
                .setEndpoint(BuildConfig.SYNC_ENDPOINT)
                .build()
        ).also { auth = it }
    }

    /**
     * Sign-in; only the host key is stored. The address goes through [checkSyncUrl] first, with the policy for
     * where it came from ([mode]). On failure the user sees one fixed sentence per [SignInError] and the log gets
     * only [signInLogLine]: never the exception's message, which can contain the address or whatever the server
     * answered.
     */
    suspend fun signIn(endpoint: String, user: String, password: String, mode: SyncUrlMode): SyncResult = withContext(Dispatchers.IO) {
        val url = when (val check = checkSyncUrl(endpoint, mode)) {
            is SyncUrlCheck.Ok -> check.url
            is SyncUrlCheck.Refused -> return@withContext signInFailed(SignInError.BAD_ADDRESS, "address refused: ${check.reason}")
        }
        networkLock.withLock {
            try {
                val result = connected {
                    wifiFirst("sign-in") {
                        lock.withLock {
                            backend.syncLogin(
                                SyncLoginRequest.newBuilder()
                                    .setUsername(user)
                                    .setPassword(password)
                                    .apply { if (url.isNotEmpty()) setEndpoint(url) }
                                    .build()
                            )
                        }
                    }
                }
                // The core returns the requested endpoint unchanged (sync_login_inner in rslib), and [save] stores
                // [url], not the answer's endpoint. Should a later core name another one, the sign-in fails here
                // under the same rule as a sync, and nothing is stored.
                if (!endpointSwitchAllowed(url, result.endpoint)) {
                    return@withContext signInFailed(SignInError.SERVER, "endpoint switch refused")
                }
                lock.withLock {
                    invalidateRenderedCards()
                    credentials.save(result, user, url)
                    _accountState.value = credentials.account
                    auth = credentials.load() ?: result
                }
                SyncResult.Ok
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                signInFailed(classifySignInError(e), e.javaClass.name)
            }
        }
    }

    private fun signInFailed(error: SignInError, cause: String): SyncResult.Failed {
        // Also in logcat (the sentence on screen disappears with the next attempt), but only the class.
        android.util.Log.w("Wristcards", signInLogLine(error, cause))
        return SyncResult.Failed(context.getString(error.text), keepPassword = error.keepsPassword, error = error)
    }

    /**
     * Sign out: delete the host key (no fallback to BuildConfig anymore) and everything the account brought to the
     * watch, so that the next one starts empty. Not when the app itself loses the key ([SyncCredentials.load]).
     * Once started it finishes, even if the screen is closed. A sync that is still running stops at [login] or in
     * [syncMedia] because [auth] is gone.
     */
    suspend fun signOut() = withContext(kotlinx.coroutines.NonCancellable) {
        io {
            signOutMarker.createNewFile()
            stopMediaSync()
            runCatching { backend.closeCollection(false) }
                .onFailure { android.util.Log.w("Wristcards", "sign-out: closing failed", it) }
            try {
                deleteUserData()
            } finally {
                openCollection()
            }
            invalidateRenderedCards()
            _deckTree.value = emptyList()
            CardImages.trim()
            _accountState.value = credentials.account
        }
        refreshDueComplication(context)
    }

    /** Under [lock]: the core's media thread must not go on while its files are deleted or its connection is given back. */
    private suspend fun stopMediaSync() {
        runCatching { backend.abortMediaSync() }
        withTimeoutOrNull(10_000) {
            // An aborted media sync reports its end as an error.
            while (runCatching { backend.mediaSyncStatus().active }.getOrDefault(false)) kotlinx.coroutines.delay(100)
        }
    }

    val account: Account get() = credentials.account

    private val _accountState = kotlinx.coroutines.flow.MutableStateFlow(credentials.account)

    /** Current sign-in state; the UI shows only the welcome screen while signed out. */
    val accountState: kotlinx.coroutines.flow.StateFlow<Account> get() = _accountState

    suspend fun sync(resolve: ConflictChoice? = null): SyncResult =
        checkNotNull(sync(resolve, background = false))

    suspend fun syncInBackground(): SyncResult? = sync(null, background = true)

    /**
     * Normal sync; the first time (empty collection on the watch) a full sync as download.
     * A full upload from the watch is deliberately never triggered, it would overwrite the server.
     * It starts at once on the connection the watch has; only what is large asks for Wi-Fi first ([SyncConnection]).
     * The core lock only covers the collection sync; waiting for Wi-Fi and the media sync
     * run alongside so you can keep studying meanwhile.
     * [background]: no full sync at all (also not the first download) and no media; the app does those when opened.
     */
    private suspend fun sync(resolve: ConflictChoice?, background: Boolean): SyncResult? = withContext(Dispatchers.IO) {
        networkLock.withLock {
            try {
                if (background && !SyncController.canSyncInBackground(context)) return@withContext null
                // An empty collection gets everything from the server, a resolved conflict replaces one side: both are
                // large and wait for Wi-Fi.
                val large = !background && (resolve != null || lock.withLock { isEmptyLocked() })
                connected {
                    val collection: suspend () -> Pair<SyncResult?, MediaSync?> = {
                        lock.withLock {
                            // The watch may have woken up while Wi-Fi was being requested.
                            if (background && !SyncController.canSyncInBackground(context)) return@withLock null to null
                            invalidateRenderedCards()
                            syncCollectionLocked(resolve, allowFullSync = !background).also { (result, _) ->
                                // The new numbers show at once, not only when the media are there too.
                                if (!background && result == SyncResult.Ok) runCatching { decksLocked(System.currentTimeMillis()) }
                            }
                        }
                    }
                    val (result, media) = if (large) wifiFirst("full sync", collection) else atOnce("collection", collection)
                    if (!background && media != null && settings.current.mediaMode != MediaMode.NONE) {
                        // Nothing new on the server since the last time: only a short check, not worth waiting for Wi-Fi.
                        if (media.serverUsn == credentials.mediaUsn) atOnce("media check") { syncMedia(media) }
                        else wifiFirst("media") { syncMedia(media) }
                    }
                    result
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Also in logcat: the message on screen disappears with the next sync.
                android.util.Log.w("Wristcards", "sync failed", e)
                SyncResult.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    /**
     * What the media sync after a collection sync needs: the sign-in (possibly switched to the AnkiWeb host) and the
     * number of the last media change on the server.
     */
    private class MediaSync(val auth: SyncAuth, val serverUsn: Int)

    /** Whether the watch has no card at all: then the server's collection replaces it ([ChangesRequired.FULL_DOWNLOAD]). */
    private fun isEmptyLocked(): Boolean =
        backend.fullQueryProto("select exists(select 1 from cards)", emptyArray()).result.rowsList.first().getFields(0).longValue == 0L

    /** Collection sync under [lock]; also returns what the media sync needs if one may follow. */
    private fun syncCollectionLocked(resolve: ConflictChoice?, allowFullSync: Boolean): Pair<SyncResult, MediaSync?> {
        var auth = login()
        val result = backend.syncCollection(auth, false)
        // On the first sync AnkiWeb names the responsible sync host. Full sync and media must go there,
        // otherwise the default host answers with 400 "missing original size" (desktop Anki does the same).
        if (result.hasNewEndpoint() && result.newEndpoint.isNotEmpty() && result.newEndpoint != auth.endpoint) {
            // Any server can name a new endpoint (an HTTP 308 answer to the sync's first request); the core follows
            // it to any host. Only a switch within the same server or within AnkiWeb is kept. Otherwise the stored
            // endpoint stays, and this sync stops before a full sync or the media sync could use the new one.
            //
            // What this cannot prevent: the core follows the 308 inside syncCollection, so by now it has already
            // sent the host key to the new address and run the normal (incremental) sync there, i.e. sent the
            // watch's changes and applied the changes that address returned. The HTTP layer also follows
            // 301/302/303 to any host on its own, with the host key in the request header, and the app never learns
            // of it. The check only keeps a server from moving the watch to another address for good; the user
            // chose to trust the configured server, and the next sync goes there again.
            if (!endpointSwitchAllowed(auth.endpoint, result.newEndpoint)) {
                // Only the class: the addresses must not end up in the log.
                android.util.Log.w("Wristcards", "sync stopped: endpoint switch refused")
                return SyncResult.Failed(context.getString(R.string.sync_error_endpoint_switch)) to null
            }
            auth = auth.toBuilder().setEndpoint(result.newEndpoint).build()
            this.auth = auth
            credentials.updateEndpoint(result.newEndpoint)
        }
        when (result.required) {
            ChangesRequired.NO_CHANGES, ChangesRequired.NORMAL_SYNC -> Unit
            // FULL_DOWNLOAD: the watch has nothing of its own (first sync), downloading loses nothing.
            // FULL_SYNC: both sides have changes; one side loses, so only after asking.
            ChangesRequired.FULL_DOWNLOAD, ChangesRequired.FULL_SYNC -> {
                if (!allowFullSync || (result.required == ChangesRequired.FULL_SYNC && resolve == null)) {
                    return SyncResult.NeedsFullDownload to null
                }
                // Upload only if the user explicitly confirmed it for a conflict; never otherwise.
                val upload = result.required == ChangesRequired.FULL_SYNC && resolve == ConflictChoice.USE_WATCH
                // The core closes the collection itself for the full sync (like Anki's close_for_full_sync);
                // it has to be reopened afterwards.
                // Without the server's media number the core leaves the media alone: [sync] does them as a phase of
                // its own, according to the setting and with a connection held until they are done.
                try {
                    backend.fullUploadOrDownload(
                        FullUploadOrDownloadRequest.newBuilder()
                            .setAuth(auth)
                            .setUpload(upload)
                            .build()
                    )
                } finally {
                    reopenAfterFullSync()
                }
            }
            ChangesRequired.FULL_UPLOAD ->
                return SyncResult.Failed(context.getString(R.string.upload_required)) to null
            else ->
                return SyncResult.Failed(context.getString(R.string.unknown_sync, result.required.toString())) to null
        }
        if (allowFullSync) {
            // No active watch face is required to learn the collection's rollover on first download.
            // A scheduling failure must not turn a completed sync into a sync error.
            runCatching {
                val day = AnkiDay(backend.schedTimingToday().nextDayAt * 1000, backend.getPreferences().scheduling.rollover)
                DueCache(context).synced(context, day)
            }.onFailure { android.util.Log.w("Wristcards", "Could not update rollover", it) }
            refreshDueComplication(context)
        }
        return SyncResult.Ok to MediaSync(auth, result.serverMediaUsn)
    }

    /** The core syncs media in its own thread; here only start it and wait for the end. */
    private suspend fun syncMedia(media: MediaSync) {
        lock.withLock {
            // Signed out since the collection sync: fetch nothing more for that account.
            if (auth == null) return
            backend.syncMedia(media.auth)
        }
        try {
            while (lock.withLock { backend.mediaSyncStatus().active }) kotlinx.coroutines.delay(500)
        } catch (e: kotlinx.coroutines.CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable) { lock.withLock { stopMediaSync() } }
            throw e
        }
        lock.withLock { if (auth != null) credentials.mediaUsn = media.serverUsn }
    }

    private val _deckTree = kotlinx.coroutines.flow.MutableStateFlow<List<DeckTreeNode>>(emptyList())

    /** Most recently loaded deck list; every [decks] query updates it, the UI observes it. */
    val deckTree: kotlinx.coroutines.flow.StateFlow<List<DeckTreeNode>> get() = _deckTree

    suspend fun decks(): List<DeckTreeNode> = io { decksLocked(System.currentTimeMillis()) }

    private fun decksLocked(now: Long): List<DeckTreeNode> {
        val start = android.os.SystemClock.elapsedRealtime()
        val root = backend.deckTree(now / 1000)
        val out = mutableListOf<DeckTreeNode>()
        fun walk(node: DeckTreeNode) {
            node.childrenList.forEach { out += it; walk(it) }
        }
        walk(root)
        if (BuildConfig.DEBUG) android.util.Log.d("AnkiPerf", "decks=${android.os.SystemClock.elapsedRealtime()-start}ms thread=${Thread.currentThread().name}")
        _deckTree.value = out
        return out
    }

    /** Use one timestamp and lock for both the displayed counts and their expiry. */
    suspend fun dueSnapshot(): DueSnapshot = io {
        val now = System.currentTimeMillis()
        val scheduling = backend.getPreferences().scheduling
        val day = AnkiDay(backend.schedTimingToday().nextDayAt * 1000, scheduling.rollover)
        val hidden = settings.current.hiddenDecks
        val decks = decksLocked(now)
        val counts = visibleDueCounts(decks, hidden).copy(studied = studiedTodayLocked(day))
        val next = nextCountChangeLocked(now, scheduling.learnAheadSecs, hiddenDeckIds(decks, hidden))
        DueSnapshot(now, counts, day, next)
    }

    /** Cards reviewed since the start of today's Anki day (manual rescheduling excluded). */
    private fun studiedTodayLocked(day: AnkiDay): Int {
        val result = backend.fullQueryProto(
            "select count(distinct cid) from revlog where id > ? and type in (0, 1, 2, 3)",
            arrayOf(day.nextDayAt - 86_400_000L),
        ).result
        return result.rowsList.firstOrNull()?.getFields(0)?.longValue?.toInt() ?: 0
    }

    /** Mirror Anki's storage/deck/due_counts.sql. Only learning (1) and preview (4) use epoch seconds;
     * reviews (2) and interday learning (3) use day numbers and change at rollover. */
    private fun nextCountChangeLocked(now: Long, ahead: Int, hidden: Set<Long>): Long {
        val cutoff = now / 1000 + ahead
        // Only numeric deck IDs from the core, including descendants of hidden decks.
        val visible = if (hidden.isEmpty()) "" else " and did not in (${hidden.joinToString()})"
        val row = backend.fullQueryProto(
            "select coalesce(min(case when queue = 1 then due end), 0), " +
                "coalesce(min(case when queue = 4 and due > ? then due end), 0) " +
                "from cards where queue in (1, 4) and due >= ?" + visible,
            arrayOf(cutoff, cutoff),
        ).result.rowsList.first()
        return countChangesAt(row.getFields(0).longValue, row.getFields(1).longValue, ahead)
    }

    /** Once when choosing a deck; writes the config, so not per card. */
    override suspend fun selectDeck(deckId: Long) {
        io { backend.setCurrentDeck(deckId) }
    }

    override suspend fun nextCard(): ReviewCard? = io {
        val queued = backend.getQueuedCards(1, false).cardsList.firstOrNull() ?: return@io null
        build(queued)
    }

    /** A specific card: the one undo brought back, in emulator tests any (adb ... --el card <id>). */
    override suspend fun cardById(cardId: Long): ReviewCard = io {
        build(
            QueuedCards.QueuedCard.newBuilder()
                .setCard(backend.getCard(cardId))
                .setStates(backend.getSchedulingStates(cardId))
                .build()
        )
    }

    private fun renderedSides(id: Long): Pair<CardSide, CardSide> {
        renderedCards[id]?.let {
            if (BuildConfig.DEBUG) android.util.Log.d("AnkiPerf", "render cache hit")
            return it
        }
        val rendered = backend.renderExistingCard(id, false, false)
        fun nodes(list: List<anki.card_rendering.RenderedTemplateNode>) =
            list.joinToString("") { if (it.hasText()) it.text else it.replacement.currentText }
        val q = backend.extractAvTags(nodes(rendered.questionNodesList), true)
        val a = backend.extractAvTags(nodes(rendered.answerNodesList), false)
        fun files(tags: List<anki.card_rendering.AVTag>) = tags.map { if (it.hasSoundOrVideo()) it.soundOrVideo else null }
        // Resolve audio files right here (IO), not later in the UI.
        fun CardSide.withFiles() = copy(audioFiles = audio.map { name -> name?.let(::mediaFile) })
        val sides = parseSide(q.text, rendered.css, files(q.avTagsList), isAnswer = false).withFiles() to
            parseSide(
                a.text, rendered.css, files(a.avTagsList), isAnswer = true,
                questionLines = shownLines(q.text, files(q.avTagsList)),
            ).withFiles()
        renderedCards[id] = sides
        while (renderedCards.size > 8) renderedCards.remove(renderedCards.keys.first())
        return sides
    }

    private fun build(queued: QueuedCards.QueuedCard): ReviewCard {
        val sides = renderedSides(queued.card.id)
        return ReviewCard(
            queued = queued,
            question = sides.first,
            answer = sides.second,
            // Always fresh: no scheduled states/intervals from the preload buffer.
            intervals = backend.describeNextStates(queued.states),
            shownAtMillis = System.currentTimeMillis(),
            flag = queued.card.flags and FLAG_BITS,
            marked = isMarked(backend.getNote(queued.card.noteId).tagsList),
        )
    }

    override suspend fun answer(card: ReviewCard, rating: CardAnswer.Rating): UndoStep = io {
        renderedCards.remove(card.queued.card.id)
        val states = card.queued.states
        val newState = when (rating) {
            CardAnswer.Rating.AGAIN -> states.again
            CardAnswer.Rating.HARD -> states.hard
            CardAnswer.Rating.EASY -> states.easy
            else -> states.good
        }
        val now = System.currentTimeMillis()
        val answer = CardAnswer.newBuilder()
            .setCardId(card.queued.card.id)
            .setCurrentState(states.current)
            .setNewState(newState)
            .setRating(rating)
            .setAnsweredAtMillis(now)
            .setMillisecondsTaken((now - card.shownAtMillis).coerceAtMost(60_000).toInt())
            .build()
        try {
            backend.answerCard(answer)
        } catch (e: BackendException) {
            // The core only takes the card on top of its queue. A card brought back by undoing a bury or suspend is
            // sorted in where it belongs, which can be further down. The refused answer changed nothing and dropped
            // the queue, and without a queue the core takes any card.
            if (card.queued.card.id != restoredCard) throw e
            android.util.Log.i("AnkiPerf", "Restored card was not on top, answering again")
            backend.answerCard(answer)
        }
        restoredCard = null
        undoSteps.record(backend.getUndoStatus().lastStep)
    }

    /** Buries or suspends the card, as Anki's reviewer does. [undoAnswer] takes it back like a rating. */
    override suspend fun remove(card: ReviewCard, how: Removal): UndoStep = io {
        val id = card.queued.card.id
        renderedCards.remove(id)
        val mode = when (how) {
            Removal.BURY -> BuryOrSuspendCardsRequest.Mode.BURY_USER
            Removal.SUSPEND -> BuryOrSuspendCardsRequest.Mode.SUSPEND
        }
        backend.buryOrSuspendCards(listOf(id), emptyList(), mode)
        restoredCard = null
        undoSteps.record(backend.getUndoStatus().lastStep)
    }

    /**
     * Sets the card's flag (0 removes it). It becomes the core's last undoable step, so the rating before it can no
     * longer be undone here: that would take back the flag instead.
     */
    override suspend fun setFlag(card: ReviewCard, flag: Int): ReviewCard = io {
        undoSteps.drop()
        renderedCards.remove(card.queued.card.id)
        backend.setFlag(listOf(card.queued.card.id), flag)
        card.copy(flag = flag)
    }

    /** Adds or removes the note's tag "marked", as Anki's "Mark note" does. For undo the same as [setFlag]. */
    override suspend fun setMarked(card: ReviewCard, marked: Boolean): ReviewCard = io {
        undoSteps.drop()
        renderedCards.remove(card.queued.card.id)
        val note = listOf(card.queued.card.noteId)
        if (marked) backend.addNoteTags(note, MARKED_TAG) else backend.removeNoteTags(note, MARKED_TAG)
        card.copy(marked = marked)
    }

    /**
     * Undoes [step], the last rating, bury or suspend (Anki's own undo), which was done to the card [cardId].
     * Only if the last undoable action really is that one. [cardById] then loads the card.
     */
    override suspend fun undoAnswer(step: UndoStep, cardId: Long) = io {
        undoSteps.undo(step, backend.getUndoStatus().lastStep) { backend.undo() }
        restoredCard = cardId
        renderedCards.remove(cardId)
        Unit
    }
}

/** The part of a card's flags that is the color; the rest is reserved by Anki. */
private const val FLAG_BITS = 0b111

/** The tag behind "Mark note" in every Anki client. */
internal const val MARKED_TAG = "marked"

/** Whether a note with [tags] is marked; Anki ignores upper and lower case here. */
internal fun isMarked(tags: List<String>) = tags.any { it.equals(MARKED_TAG, ignoreCase = true) }
