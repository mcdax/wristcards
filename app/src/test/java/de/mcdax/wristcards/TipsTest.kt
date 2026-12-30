package de.mcdax.wristcards

import androidx.compose.ui.geometry.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TipsTest {
    private val none = emptySet<Tip>()
    private fun seenAllBut(vararg tips: Tip) = Tip.entries.toSet() - tips.toSet()

    // --- Deck list ---

    @Test fun `the deck tip is the very first tip`() {
        assertEquals(Tip.DECKS, Tips.deckList(none, hasDeck = true, watch = true, syncedOnce = true, tipInVisit = false))
    }

    @Test fun `the deck tip waits for a deck to point at`() {
        assertNull(Tips.deckList(none, hasDeck = false, watch = true, syncedOnce = false, tipInVisit = false))
    }

    @Test fun `the complication tip comes in a later visit than the deck tip`() {
        // Same visit: the deck tip was shown, nothing else comes.
        assertNull(Tips.deckList(setOf(Tip.DECKS), hasDeck = true, watch = true, syncedOnce = true, tipInVisit = true))
        // Next visit.
        assertEquals(Tip.COMPLICATION, Tips.deckList(setOf(Tip.DECKS), hasDeck = true, watch = true, syncedOnce = true, tipInVisit = false))
    }

    @Test fun `the complication tip needs a successful sync`() {
        assertNull(Tips.deckList(setOf(Tip.DECKS), hasDeck = true, watch = true, syncedOnce = false, tipInVisit = false))
    }

    @Test fun `the complication tip only shows on Wear OS`() {
        assertNull(Tips.deckList(setOf(Tip.DECKS), hasDeck = true, watch = false, syncedOnce = true, tipInVisit = false))
    }

    @Test fun `no deck-list tip once both are seen`() {
        assertNull(Tips.deckList(setOf(Tip.DECKS, Tip.COMPLICATION), hasDeck = true, watch = true, syncedOnce = true, tipInVisit = false))
    }

    // --- Question side ---

    @Test fun `the back tip comes on the first question`() {
        assertEquals(Tip.BACK, Tips.question(setOf(Tip.DECKS), undoShown = false, askLabels = false, tipInVisit = false))
    }

    @Test fun `the undo tip comes with the first rated note and goes before the back tip`() {
        assertEquals(Tip.UNDO, Tips.question(setOf(Tip.DECKS), undoShown = true, askLabels = false, tipInVisit = false))
        assertEquals(Tip.UNDO, Tips.question(setOf(Tip.BACK), undoShown = true, askLabels = false, tipInVisit = false))
    }

    @Test fun `the card menu tip comes last on the question side`() {
        assertEquals(Tip.MENU, Tips.question(setOf(Tip.BACK), undoShown = false, askLabels = false, tipInVisit = false))
        assertEquals(Tip.UNDO, Tips.question(setOf(Tip.BACK, Tip.MENU), undoShown = true, askLabels = false, tipInVisit = false))
        assertNull(Tips.question(setOf(Tip.BACK), undoShown = false, askLabels = false, tipInVisit = true))
        assertNull(Tips.question(seenAllBut(Tip.SWIPE), undoShown = true, askLabels = false, tipInVisit = false))
    }

    @Test fun `the undo tip is skipped while the rated note is not shown (off in the settings)`() {
        assertNull(Tips.question(seenAllBut(Tip.UNDO), undoShown = false, askLabels = false, tipInVisit = false))
    }

    @Test fun `the question about the labels comes after the tips, once`() {
        fun tip(seen: Set<Tip>, ask: Boolean = true) = Tips.question(seen, undoShown = false, askLabels = ask, tipInVisit = false)
        assertEquals(Tip.LABELS, tip(seenAllBut(Tip.LABELS)))
        assertEquals(Tip.MENU, tip(seenAllBut(Tip.LABELS, Tip.MENU)))
        assertNull(tip(seenAllBut(Tip.LABELS), ask = false))
        assertNull(tip(seenAllBut()))
        assertNull(Tips.question(seenAllBut(Tip.LABELS), undoShown = false, askLabels = true, tipInVisit = true))
    }

    @Test fun `the labels are asked for only with enough ratings and an unchanged bar`() {
        val enough = RATINGS_BEFORE_LABELS_QUESTION
        val s = AppSettings()
        assertTrue(s.asksForLabels(enough))
        assertFalse(s.asksForLabels(enough - 1))
        assertFalse(s.copy(gradeBarHeight = 35).asksForLabels(enough))
        assertFalse(s.copy(gradeStyle = GradeStyle.ROUND).asksForLabels(enough))
        assertFalse(s.copy(gradeBarFade = 40).asksForLabels(enough))
        assertFalse(s.copy(gradeButtons = emptyList()).asksForLabels(enough))
        GradeLabel.entries.filter { it != GradeLabel.WORD_AND_TIME }.forEach { assertFalse(s.withGradeLabel(it).asksForLabels(enough)) }
    }

    @Test fun `each answer sets the labels, the height that fits them and the fade`() {
        LABELS_ANSWERS.forEach { answer ->
            // Whatever was tried before leaves nothing behind.
            val s = AppSettings().withLabelsAnswer(LABELS_ANSWERS.last()).withLabelsAnswer(answer)
            assertEquals(answer, LabelsAnswer(s.gradeLabel, s.gradeBarFade))
            assertEquals(if (answer.label == GradeLabel.WORD_AND_TIME) 30 else 26, s.gradeBarHeight)
        }
        assertEquals(AppSettings(), AppSettings().withLabelsAnswer(LABELS_ANSWERS.last()).withLabelsAnswer(LABELS_ANSWERS.first()))
        assertEquals(LABELS_ANSWERS.size, LABELS_ANSWERS.toSet().size)
    }

    @Test fun `one tip per question side`() {
        assertNull(Tips.question(none, undoShown = true, askLabels = false, tipInVisit = true))
    }

    // --- Answer side ---

    @Test fun `the swipe tip comes on the first answer`() {
        assertEquals(Tip.SWIPE, Tips.answer(none, SwipeAction.AGAIN, SwipeAction.GOOD, zoomableImage = false, hasButtons = true, tipInVisit = false))
    }

    @Test fun `the swipe tip shows with only one swipe direction set`() {
        assertEquals(Tip.SWIPE, Tips.answer(none, SwipeAction.NONE, SwipeAction.EASY, zoomableImage = false, hasButtons = true, tipInVisit = false))
        assertEquals(Tip.SWIPE, Tips.answer(none, SwipeAction.HARD, SwipeAction.NONE, zoomableImage = false, hasButtons = true, tipInVisit = false))
    }

    @Test fun `the swipe tip is skipped when both swipes are off`() {
        assertEquals(Tip.BUTTONS, Tips.answer(none, SwipeAction.NONE, SwipeAction.NONE, zoomableImage = false, hasButtons = true, tipInVisit = false))
        assertEquals(Tip.ZOOM, Tips.answer(none, SwipeAction.NONE, SwipeAction.NONE, zoomableImage = true, hasButtons = true, tipInVisit = false))
    }

    @Test fun `the zoom tip waits for the next image while the swipe tip is due`() {
        assertEquals(Tip.SWIPE, Tips.answer(none, SwipeAction.AGAIN, SwipeAction.GOOD, zoomableImage = true, hasButtons = true, tipInVisit = false))
        // The swipe tip was shown on this answer: the zoom tip does not follow on the same side.
        assertNull(Tips.answer(setOf(Tip.SWIPE), SwipeAction.AGAIN, SwipeAction.GOOD, zoomableImage = true, hasButtons = true, tipInVisit = true))
        // Next answer with an image.
        assertEquals(Tip.ZOOM, Tips.answer(setOf(Tip.SWIPE), SwipeAction.AGAIN, SwipeAction.GOOD, zoomableImage = true, hasButtons = true, tipInVisit = false))
    }

    @Test fun `the zoom tip needs an image`() {
        assertNull(Tips.answer(seenAllBut(Tip.ZOOM), SwipeAction.AGAIN, SwipeAction.GOOD, zoomableImage = false, hasButtons = true, tipInVisit = false))
    }

    @Test fun `the tip about the buttons comes on an answer after the swipe tip and lets an image go first`() {
        fun tip(seen: Set<Tip>, image: Boolean = false, buttons: Boolean = true, inVisit: Boolean = false) =
            Tips.answer(seen, SwipeAction.AGAIN, SwipeAction.GOOD, zoomableImage = image, hasButtons = buttons, tipInVisit = inVisit)
        assertNull(tip(setOf(Tip.SWIPE), inVisit = true))
        assertEquals(Tip.BUTTONS, tip(setOf(Tip.SWIPE)))
        assertEquals(Tip.ZOOM, tip(setOf(Tip.SWIPE), image = true))
        assertEquals(Tip.BUTTONS, tip(setOf(Tip.SWIPE, Tip.ZOOM), image = true))
        // Switched off already: nothing to point at, and the user knows where.
        assertNull(tip(setOf(Tip.SWIPE), buttons = false))
        assertNull(tip(seenAllBut()))
    }

    // --- Skip all, reset, storage ---

    @Test fun `skip all marks every tip as seen`() {
        val seen = Tips.skipAll(setOf(Tip.DECKS))
        assertEquals(Tip.entries.toSet(), seen)
        assertNull(Tips.deckList(seen, hasDeck = true, watch = true, syncedOnce = true, tipInVisit = false))
        assertNull(Tips.question(seen, undoShown = true, askLabels = false, tipInVisit = false))
        assertNull(Tips.answer(seen, SwipeAction.AGAIN, SwipeAction.GOOD, zoomableImage = true, hasButtons = true, tipInVisit = false))
    }

    @Test fun `after a reset the first tip shows again`() {
        // "Show tips again" stores no seen tips at all.
        val reset = Tips.parse(null)
        assertEquals(Tip.DECKS, Tips.deckList(reset, hasDeck = true, watch = false, syncedOnce = false, tipInVisit = false))
    }

    @Test fun `stored keys round-trip and unknown keys from a newer release are ignored`() {
        assertEquals(Tip.entries.toSet(), Tips.parse(Tips.keys(Tip.entries.toSet())))
        assertEquals(setOf(Tip.SWIPE), Tips.parse(setOf("swipe", "some-future-tip")))
    }

    @Test fun `stored keys stay what they were`() {
        // Renaming a key would show the tip again to everyone who has seen it.
        assertEquals(listOf("decks", "swipe", "undo", "back", "menu", "zoom", "buttons", "complication", "labels"), Tip.entries.map { it.key })
    }

    @Test fun `a new tip in a later release still shows for users who skipped all`() {
        // Skipping stores the tips that exist now; a key it did not store is unseen.
        val stored = Tips.keys(Tips.skipAll(none))
        assertFalse("newtip" in stored)
    }

    // --- Gestures while a tip is shown ---

    @Test fun `only the gesture a tip shows goes through`() {
        assertTrue(Tips.performs(Tip.SWIPE, TipGesture.RATE))
        assertFalse(Tips.performs(Tip.SWIPE, TipGesture.BACK))
        assertFalse(Tips.performs(Tip.SWIPE, TipGesture.OTHER))
        assertTrue(Tips.performs(Tip.BACK, TipGesture.BACK))
        assertFalse(Tips.performs(Tip.BACK, TipGesture.RATE))
        assertFalse(Tips.performs(Tip.BACK, TipGesture.OTHER))
        for (tip in listOf(Tip.DECKS, Tip.UNDO, Tip.MENU, Tip.ZOOM, Tip.BUTTONS, Tip.COMPLICATION)) {
            for (g in TipGesture.entries) assertFalse("$tip $g", Tips.performs(tip, g))
        }
    }

    // --- Layout ---

    @Test fun `the ring is pulled in where the round edge would cut it`() {
        // 454 px display, a row across nearly the full width near the top.
        val fitted = Tips.fitInCircle(Rect(30f, 116f, 423f, 192f), 227f, 227f, 227f, 10f, round = true)!!
        val r = 217f
        for (x in listOf(fitted.left, fitted.right)) for (y in listOf(fitted.top, fitted.bottom)) {
            val d = kotlin.math.sqrt((x - 227f) * (x - 227f) + (y - 227f) * (y - 227f))
            assertTrue("corner ($x, $y) at $d", d <= r + 0.01f)
        }
        assertEquals(116f, fitted.top, 0f)
        assertEquals(192f, fitted.bottom, 0f)
    }

    @Test fun `a picture reaching up to the edge is cut at the top instead of shrinking to a sliver`() {
        // 384 px display (192 dp), a square picture from 36 to 172 dp at 2 px/dp: its top corners are near the edge.
        val fitted = Tips.fitInCircle(Rect(56f, 72f, 328f, 344f), 192f, 192f, 192f, 18f, round = true, minSize = 48f)!!
        val r = 174f
        for (x in listOf(fitted.left, fitted.right)) for (y in listOf(fitted.top, fitted.bottom)) {
            val d = kotlin.math.sqrt((x - 192f) * (x - 192f) + (y - 192f) * (y - 192f))
            assertTrue("corner ($x, $y) at $d", d <= r + 0.01f)
        }
        // Keeps most of the picture: far wider than the sliver the full height would leave.
        assertTrue("width ${fitted.width}", fitted.width > 200f)
        assertTrue("height ${fitted.height}", fitted.height > 200f)
    }

    @Test fun `no ring when nothing large enough fits inside the round display`() {
        // A thin strip right at the top edge.
        assertNull(Tips.fitInCircle(Rect(100f, 0f, 284f, 20f), 192f, 192f, 192f, 18f, round = true, minSize = 48f))
    }

    @Test fun `the ring is left alone on a square display`() {
        val rect = Rect(2f, 2f, 380f, 60f)
        assertEquals(rect, Tips.fitInCircle(rect, 192f, 192f, 192f, 10f, round = false))
    }

    @Test fun `the text goes into the larger space next to the highlight`() {
        // Highlight near the top: text below.
        assertEquals(110f to 400f, Tips.textArea(Rect(0f, 50f, 100f, 100f), 20f, 400f, 10f))
        // Highlight near the bottom: text above, with the extra gap for the arrow.
        assertEquals(20f to 300f, Tips.textArea(Rect(0f, 334f, 100f, 380f), 20f, 400f, 10f, gapAbove = 34f))
        // No highlight: the whole range.
        assertEquals(20f to 400f, Tips.textArea(null, 20f, 400f, 10f))
    }
}
