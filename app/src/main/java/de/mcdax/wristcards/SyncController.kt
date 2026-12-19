package de.mcdax.wristcards

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

/** What the deck list shows about the sync. */
sealed interface SyncState {
    data object Idle : SyncState
    data object Running : SyncState
    data object Done : SyncState
    data class Failed(val message: String) : SyncState
    /** Full sync needed that would replace the watch's collection: only after confirmation. */
    data object NeedsConfirmation : SyncState
}

/**
 * Starts syncs independently of the UI: they keep running in the process even if Wear OS
 * rebuilds the activity, and never more than one runs at a time.
 */
class SyncController private constructor(private val repo: AnkiRepository) {
    companion object {
        @Volatile private var instance: SyncController? = null

        // Activities can overlap. A stopped activity can still hold a card with old scheduling states.
        val startedActivities = AtomicInteger()
        val openReviews = AtomicInteger()

        fun canSyncInBackground(context: Context) = backgroundAllowed(
            SettingsStore.get(context).current, SyncCredentials(context).account,
            startedActivities.get() > 0, openReviews.get() > 0,
        )

        /** Debug builds only (screenshots): the deck list starts with the conflict prompt. */
        @Volatile var previewConflictOnStart = false

        fun get(context: Context): SyncController =
            instance ?: synchronized(this) {
                instance ?: SyncController(AnkiRepository.get(context)).also { instance = it }
            }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<SyncState>(SyncState.Idle)
    val state: StateFlow<SyncState> get() = _state

    /** [resolve]: on a conflict the side confirmed by the user; otherwise null. */
    fun sync(resolve: ConflictChoice? = null) {
        synchronized(this) {
            if (_state.value == SyncState.Running) return
            _state.value = SyncState.Running
        }
        scope.launch {
            _state.value = when (val r = repo.sync(resolve)) {
                SyncResult.Ok -> SyncState.Done
                SyncResult.NeedsFullDownload -> SyncState.NeedsConfirmation
                is SyncResult.Failed -> SyncState.Failed(r.message)
            }
            // Numbers after the sync; an error while reloading must not overwrite the sync status.
            runCatching { repo.decks() }
        }
    }

    private var backgroundRunning = false

    /** Coalesce workers, but never swallow a foreground request (it also handles conflicts and media).
     * The repository serializes both under networkLock. Only foreground work owns the UI state. */
    suspend fun syncInBackground(): SyncResult? {
        synchronized(this) {
            if (backgroundRunning || _state.value == SyncState.Running) return null
            backgroundRunning = true
        }
        try {
            return repo.syncInBackground()
        } finally {
            synchronized(this) { backgroundRunning = false }
        }
    }

    /** Debug builds only (screenshots): show the conflict prompt as if a sync had asked for it. */
    fun previewConflictIfRequested() {
        if (BuildConfig.DEBUG && previewConflictOnStart) {
            previewConflictOnStart = false
            _state.value = SyncState.NeedsConfirmation
        }
    }

    /** Prompt declined: replace nothing, the next sync asks again. */
    fun dismissConfirmation() {
        _state.compareAndSet(SyncState.NeedsConfirmation, SyncState.Idle)
    }
}
