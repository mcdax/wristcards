package de.mcdax.wristcards

import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import anki.cards.Card
import anki.scheduler.CardAnswer
import anki.scheduler.QueuedCards
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

/** [ReviewSession] with a stand-in for the collection, whose calls can be held up or made to fail. */
class ReviewSessionTest {
    private class Cards : ReviewCards {
        val steps = UndoSteps()
        override val undoStep get() = steps.current
        val due = ArrayDeque(listOf(1L, 2L, 3L))
        val flags = mutableMapOf<Long, Int>()
        val marks = mutableSetOf<Long>()
        val log = mutableListOf<String>()
        /** Writes wait for it. */
        var gate: CompletableDeferred<Unit>? = null
        var loadFails = false

        private suspend fun write(entry: String) {
            log += entry
            gate?.await()
        }
        private fun take(card: ReviewCard): UndoStep {
            due.remove(card.queued.card.id)
            return steps.record(log.size)
        }
        private fun load(id: Long): ReviewCard {
            if (loadFails) throw IOException("load")
            val queued = QueuedCards.QueuedCard.newBuilder().setCard(Card.newBuilder().setId(id)).build()
            val side = CardSide(emptyList(), emptyList(), emptyList(), emptyList())
            return ReviewCard(queued, side, side, emptyList(), 0, flags[id] ?: 0, id in marks)
        }

        override suspend fun selectDeck(deckId: Long) { log += "deck" }
        override suspend fun nextCard() = due.firstOrNull()?.let(::load)
        override suspend fun cardById(cardId: Long) = load(cardId)
        override suspend fun answer(card: ReviewCard, rating: CardAnswer.Rating): UndoStep {
            write("rate ${card.queued.card.id}")
            return take(card)
        }
        override suspend fun remove(card: ReviewCard, how: Removal): UndoStep {
            write("$how ${card.queued.card.id}")
            return take(card)
        }
        override suspend fun setFlag(card: ReviewCard, flag: Int): ReviewCard {
            write("flag $flag")
            flags[card.queued.card.id] = flag
            return card.copy(flag = flag)
        }
        override suspend fun setMarked(card: ReviewCard, marked: Boolean): ReviewCard {
            write("mark $marked")
            if (marked) marks += card.queued.card.id else marks -= card.queued.card.id
            return card.copy(marked = marked)
        }
        override suspend fun undoAnswer(step: UndoStep, cardId: Long) {
            write("undo $cardId")
            steps.undo(step, step.number) { due.addFirst(cardId) }
        }
    }

    private val cards = Cards()
    private val hints = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SharedPreferences::class.java)) { _, method, args ->
        if (method.name == "getInt") args[1] else null
    } as SharedPreferences
    private var undoable: UndoableStep? = null
    private var done = 0
    private val session = ReviewSession(
        cards, 7, null, CoroutineScope(Dispatchers.Unconfined), hints, mutableStateOf(false), mutableStateOf(0),
    ).also { runBlocking { it.load() } }

    private val shown get() = session.card?.queued?.card?.id
    private fun rate() {
        session.revealed = true
        session.rate(session.card!!, 2, onRated = { undoable = it }, onDeckDone = { done++ })
    }
    private fun remove(how: Removal) = session.remove(session.card!!, how, onRemoved = { undoable = it }, onDeckDone = { done++ })

    /** Holds up the writes [block] starts until [meanwhile] is through. */
    private fun during(block: () -> Unit, meanwhile: () -> Unit) {
        val gate = CompletableDeferred<Unit>().also { cards.gate = it }
        block()
        meanwhile()
        cards.gate = null
        gate.complete(Unit)
    }

    @Test fun `a second menu tap waits for the first one to be saved`() {
        cards.log.clear()
        during({ assertTrue(session.setMarked(session.card!!, true)) }) {
            assertFalse(session.setMarked(session.card!!, true))
            assertFalse(session.setFlag(session.card!!, 1))
            assertFalse(remove(Removal.BURY))
            rate()
            // The card stays on the screen meanwhile.
            assertEquals(1L, shown)
            assertFalse(session.busy)
        }
        assertEquals(listOf("mark true"), cards.log)
        assertTrue(session.card!!.marked)
        assertTrue(session.setFlag(session.card!!, 1))
        assertEquals(1, session.card!!.flag)
        assertTrue(session.card!!.marked)
    }

    @Test fun `a change does not start from an outdated copy of the card`() {
        val before = session.card!!
        session.setMarked(before, true)
        assertFalse(session.setFlag(before, 3))
        assertTrue(session.card!!.marked)
    }

    @Test fun `nothing is changed while a rating or its undo is being saved`() {
        val first = session.card!!
        during({ rate() }) {
            assertFalse(session.setFlag(first, 1))
            assertFalse(session.setMarked(first, true))
        }
        assertEquals(2L, shown)
        val second = session.card!!
        during({ assertTrue(session.undo(undoable!!)) }) {
            assertFalse(session.setFlag(second, 1))
            assertFalse(session.undo(undoable!!))
        }
        assertEquals(1L, shown)
        assertEquals(emptyMap<Long, Int>(), cards.flags)
    }

    @Test fun `after a failed change the next one goes through`() {
        val gate = CompletableDeferred<Unit>().also { cards.gate = it }
        session.setFlag(session.card!!, 2)
        gate.completeExceptionally(IOException("write"))
        cards.gate = null
        assertEquals(ReviewError.ChangeFailed, session.error)
        assertEquals(0, session.card!!.flag)
        assertTrue(session.setFlag(session.card!!, 2))
        assertEquals(2, session.card!!.flag)
        assertNull(session.error)
    }

    @Test fun `undo brings the card back on its side and counts back`() {
        rate()
        assertEquals(1, session.studied)
        assertFalse(session.revealed)
        session.undo(undoable!!)
        assertEquals(1L, shown)
        assertTrue(session.revealed)
        assertEquals(0, session.studied)
        remove(Removal.SUSPEND)
        assertEquals(2L, shown)
        session.undo(undoable!!)
        assertEquals(1L, shown)
        assertEquals(0, session.studied)
    }

    @Test fun `if only loading the card fails after undo, only that is repeated`() {
        rate()
        cards.loadFails = true
        cards.log.clear()
        session.undo(undoable!!)
        assertTrue(session.error is ReviewError.LoadFailed)
        assertNull(session.card)
        assertEquals(0, session.studied)
        session.retryLoad()
        assertTrue(session.error is ReviewError.LoadFailed)
        cards.loadFails = false
        // Another card on top must not take the place of the one undo names.
        cards.due.addFirst(9)
        session.retryLoad()
        assertEquals(1L, shown)
        assertTrue(session.revealed)
        assertNull(session.error)
        assertEquals(listOf("undo 1"), cards.log)
        rate()
        assertEquals(9L, shown)
    }

    @Test fun `a stale undo leaves the card, the count and the collection alone`() {
        rate()
        val stale = undoable!!
        cards.steps.drop()
        session.undo(stale)
        assertEquals(ReviewError.UndoFailed, session.error)
        assertEquals(2L, shown)
        assertEquals(1, session.studied)
        assertEquals(listOf(2L, 3L), cards.due.toList())
    }

    @Test fun `loading again after a rating neither rates again nor ends undo`() {
        cards.log.clear()
        cards.loadFails = true
        rate()
        assertTrue(session.error is ReviewError.LoadFailed)
        cards.loadFails = false
        session.retryLoad()
        assertEquals(2L, shown)
        // Choosing the deck again would be the core's last step.
        assertEquals(listOf("rate 1"), cards.log)
        assertTrue(cards.undoStep.value === undoable!!.undo)
    }

    @Test fun `burying the last card finishes the deck`() {
        repeat(2) { rate() }
        assertEquals(0, done)
        remove(Removal.BURY)
        assertEquals(1, done)
        assertNull(session.card)
        assertEquals(2, session.studied)
    }
}
