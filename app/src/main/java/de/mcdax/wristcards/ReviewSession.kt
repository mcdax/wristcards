package de.mcdax.wristcards

import android.content.SharedPreferences
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import anki.scheduler.CardAnswer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What can go wrong while studying; the UI picks the text for it. */
internal sealed interface ReviewError {
    /** Rating not saved: the card stays. */
    data object RateFailed : ReviewError
    data object UndoFailed : ReviewError
    /** Flag, mark, bury or suspend not saved: the card stays as it was. */
    data object ChangeFailed : ReviewError
    /** Card not loaded (also after a saved rating): "Try again" only reloads. */
    data class LoadFailed(val message: String?) : ReviewError
}

/** What studying needs of the collection; [AnkiRepository], in the JVM tests a stand-in. */
interface ReviewCards {
    /** The step [undoAnswer] can take back at the moment, null = none. */
    val undoStep: StateFlow<UndoStep?>
    suspend fun selectDeck(deckId: Long)
    suspend fun nextCard(): ReviewCard?
    suspend fun cardById(cardId: Long): ReviewCard
    suspend fun answer(card: ReviewCard, rating: CardAnswer.Rating): UndoStep
    suspend fun remove(card: ReviewCard, how: Removal): UndoStep
    suspend fun setFlag(card: ReviewCard, flag: Int): ReviewCard
    suspend fun setMarked(card: ReviewCard, marked: Boolean): ReviewCard
    suspend fun undoAnswer(step: UndoStep, cardId: Long)
}

/** What undo takes back: the last card that was rated, buried or suspended. */
internal class UndoableStep(
    val undo: UndoStep,
    val cardId: Long,
    /** null: it was rated. */
    val removal: Removal? = null,
    /** Which side comes back. A rating is always given on the answer. */
    val revealed: Boolean = true,
) {
    /** How many cards count as studied after undoing this: buried and suspended ones were never counted. */
    fun studiedAfterUndo(studied: Int) = if (removal == null) (studied - 1).coerceAtLeast(0) else studied
}

/**
 * Study flow of a deck without UI: current card, revealed, rate, bury, suspend, flag, mark, undo, errors.
 * Gestures and rendering stay in [ReviewScreen]; they only call the functions here.
 * [revealedState] and [studiedState] come from rememberSaveable so they survive a rebuild.
 */
@Stable
internal class ReviewSession(
    private val repo: ReviewCards,
    private val deckId: Long?,
    private val previewCard: Long?,
    private val scope: CoroutineScope,
    private val hints: SharedPreferences,
    revealedState: MutableState<Boolean>,
    studiedState: MutableState<Int>,
) {
    var card by mutableStateOf<ReviewCard?>(null)
        private set
    /** Only after the first load; before that the view shows nothing instead of "Done". */
    var loaded by mutableStateOf(false)
        private set
    var revealed by revealedState
    /** Rating, burying, suspending, reloading or undo is running; buttons are locked then. */
    var busy by mutableStateOf(false)
        private set
    // A flag or mark is being saved. Not [busy], which would take the card off the screen and with it the place in
    // the text. The two exclude each other: whatever writes next must start from the card as it is after that.
    private var changing = false
    var error by mutableStateOf<ReviewError?>(null)
        private set
    /** Cards rated in this session, for the summary. */
    var studied by studiedState
        private set
    /** Time of the last rating, bury or suspend (uptimeMillis), for the lock against double swipes. */
    var ratedAt by mutableLongStateOf(0L)
        private set

    private var revealsSeen by mutableStateOf(hints.getInt(REVEALS_SEEN_KEY, 0))
    /** Hint "Tap for the answer" for the very first reveals. */
    val showRevealHint get() = showsRevealHint(revealed, revealsSeen)

    // Choosing the deck writes to the collection, so only once: after a failed load, undo must still be possible.
    private var deckSelected = false
    // The card undo brought back, until it is on the screen.
    private var restoring: Long? = null

    /** Loads the first (or after an error the next) card, after undo the one it brought back. */
    suspend fun load() {
        error = null
        card = try {
            val id = restoring ?: previewCard
            if (id != null) {
                repo.cardById(id).also { restoring = null }
            } else {
                if (!deckSelected) deckId?.let { repo.selectDeck(it) }
                deckSelected = true
                repo.nextCard()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w(TAG, "Card could not be loaded", e)
            error = ReviewError.LoadFailed(e.message)
            null
        }
        loaded = true
    }

    fun retryLoad() {
        if (busy || changing) return
        busy = true
        scope.launch {
            try {
                load()
            } finally {
                busy = false
            }
        }
    }

    /** Covers the answer again and returns to the question (back swipe on a revealed card). */
    fun hide() {
        revealed = false
    }

    fun reveal() {
        if (revealed) return
        revealed = true
        if (revealsSeen < REVEAL_HINT_COUNT) {
            revealsSeen++
            hints.edit().putInt(REVEALS_SEEN_KEY, revealsSeen).apply()
        }
    }

    /**
     * Rates [current] with index [idx] (Again, Hard, Good, Easy). [onRated] only comes after the
     * rating is saved (overlay with undo, vibration), [onDeckDone] when nothing is due afterwards.
     */
    fun rate(current: ReviewCard, idx: Int, onRated: (UndoableStep) -> Unit, onDeckDone: () -> Unit) = nextAfter(
        failed = ReviewError.RateFailed,
        commit = { repo.answer(current, GRADES[idx]) },
        onSaved = {
            studied++
            onRated(UndoableStep(it, current.queued.card.id))
        },
        onDeckDone = onDeckDone,
    )

    /**
     * Buries or suspends [current] and goes on with the next card. [onRemoved] gets what undo needs.
     * Returns whether it was started, like all functions here that write: not while another one is still writing.
     */
    fun remove(current: ReviewCard, how: Removal, onRemoved: (UndoableStep) -> Unit, onDeckDone: () -> Unit): Boolean {
        val side = revealed
        return nextAfter(
            failed = ReviewError.ChangeFailed,
            commit = { repo.remove(current, how) },
            onSaved = { onRemoved(UndoableStep(it, current.queued.card.id, how, side)) },
            onDeckDone = onDeckDone,
        )
    }

    /** Saves with [commit] what happens to the card shown and loads the next one. */
    private fun nextAfter(
        failed: ReviewError, commit: suspend () -> UndoStep, onSaved: (UndoStep) -> Unit, onDeckDone: () -> Unit,
    ): Boolean {
        if (busy || changing) return false
        busy = true
        // Set before starting: the swipe lock must already apply to the gesture that is rating right now.
        ratedAt = android.os.SystemClock.uptimeMillis()
        scope.launch {
            try {
                // Preview rates nothing.
                if (previewCard != null) return@launch
                // The native write access is not cancellable. Commit and removal
                // of the old card belong together, even if the view is closed.
                val step = try {
                    withContext(NonCancellable) {
                        commit().also {
                            card = null
                            revealed = false
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "Not saved: $failed", e)
                    error = failed
                    return@launch
                }
                onSaved(step)
                // It is saved now; if only reloading fails, only that is repeated.
                try {
                    card = repo.nextCard()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "Next card could not be loaded", e)
                    error = ReviewError.LoadFailed(e.message)
                    return@launch
                }
                if (card == null) onDeckDone()
                revealed = false
                error = null
            } finally {
                busy = false
            }
        }
        return true
    }

    /** Sets the flag of [current] (0 removes it); the card stays where it is. */
    fun setFlag(current: ReviewCard, flag: Int) = change(current, preview = { it.copy(flag = flag) }) { repo.setFlag(current, flag) }

    /** Marks the note of [current] or removes the mark; the card stays where it is. */
    fun setMarked(current: ReviewCard, marked: Boolean) =
        change(current, preview = { it.copy(marked = marked) }) { repo.setMarked(current, marked) }

    /** Saves a change to the card shown. Not from an outdated copy of it: that would bring back what has changed since. */
    private fun change(current: ReviewCard, preview: (ReviewCard) -> ReviewCard, save: suspend () -> ReviewCard): Boolean {
        if (busy || changing || current !== card) return false
        changing = true
        scope.launch {
            try {
                // A preview changes nothing in the collection.
                card = if (previewCard != null) preview(current) else withContext(NonCancellable) { save() }
                error = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.w(TAG, "Card not changed", e)
                error = ReviewError.ChangeFailed
            } finally {
                changing = false
            }
        }
        return true
    }

    /** Reverts [step] and shows its card again, on the side it was on. */
    fun undo(step: UndoableStep): Boolean {
        if (busy || changing) return false
        busy = true
        scope.launch {
            try {
                try {
                    withContext(NonCancellable) {
                        repo.undoAnswer(step.undo, step.cardId)
                        studied = step.studiedAfterUndo(studied)
                        restoring = step.cardId
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(TAG, "Undo failed", e)
                    error = ReviewError.UndoFailed
                    return@launch
                }
                // It is undone now; if only loading the card fails, only that is repeated. The side changes together
                // with the card, or the card before it would show (and read out) its answer.
                load()
                revealed = step.revealed
            } finally {
                busy = false
            }
        }
        return true
    }
}

/** Reveals counted for the hint "Tap to reveal", in the UI hints ([HINT_PREFS]); "Show tips again" resets it. */
internal const val REVEALS_SEEN_KEY = "revealsSeen"

/** Order like the core's intervals: Again, Hard, Good, Easy. */
private val GRADES = listOf(CardAnswer.Rating.AGAIN, CardAnswer.Rating.HARD, CardAnswer.Rating.GOOD, CardAnswer.Rating.EASY)

/** For up to this many reveals, the question shows the hint "Tap to reveal". */
private const val REVEAL_HINT_COUNT = 3

/** Whether the question shows the hint "Tap to reveal" after [revealsSeen] reveals in total. */
internal fun showsRevealHint(revealed: Boolean, revealsSeen: Int) = !revealed && revealsSeen < REVEAL_HINT_COUNT
