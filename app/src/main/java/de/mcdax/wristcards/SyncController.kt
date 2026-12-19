package de.mcdax.wristcards

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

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

        /** Whether the app is on screen; it syncs on its own then, so the background sync stays out. */
        @Volatile var appVisible = false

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

    /**
     * Sync from [BackgroundSync], waiting for the result; null if a sync is already running (it is not repeated).
     * The deck list sees it as running; afterwards it shows "Synced" only on success. Anything else leaves the
     * previous state: a conflict is asked about by the app's own next sync, and an error in the background is
     * nothing the user has to read later.
     */
    suspend fun syncInBackground(): SyncResult? {
        val before: SyncState
        synchronized(this) {
            if (_state.value == SyncState.Running) return null
            before = _state.value
            _state.value = SyncState.Running
        }
        val result = try {
            repo.sync(background = true)
        } catch (e: Throwable) {
            _state.compareAndSet(SyncState.Running, before)
            throw e
        }
        _state.compareAndSet(SyncState.Running, if (result == SyncResult.Ok) SyncState.Done else before)
        runCatching { repo.decks() }
        return result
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
