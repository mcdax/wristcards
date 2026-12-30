package de.mcdax.wristcards

import androidx.compose.ui.geometry.Offset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class CardMenuTest {
    /** Round and square displays the app runs on, and an upright one. */
    private val displays = listOf(192f to 192f, 204f to 204f, 210f to 210f, 213f to 213f, 227f to 227f, 240f to 240f, 180f to 240f)

    private fun forDisplays(check: (String, CardMenuLayout, Offset, Float) -> Unit) = displays.forEach { (w, h) ->
        check("$w x $h", CardMenuLayout(w, h), Offset(w / 2, h / 2), minOf(w, h) / 2)
    }

    private fun distance(a: Offset, b: Offset) = (a - b).getDistance()

    @Test fun `the menu fits the round display with room to spare`() = forDisplays { name, layout, centre, radius ->
        for (i in 0..3) {
            assertTrue("$name button $i", distance(layout.button(i), centre) + layout.button / 2 <= radius - 4f)
            val bottom = layout.button(i).y + layout.button / 2 + CardMenuLayout.LABEL_HEIGHT
            val outer = Offset(layout.button(i).x + (if (i % 2 == 0) -1 else 1) * layout.labelWidth / 2, bottom)
            assertTrue("$name label $i", distance(outer, centre) <= radius)
        }
    }

    @Test fun `menu buttons and labels do not overlap`() = forDisplays { name, layout, _, _ ->
        val width = maxOf(layout.labelWidth, layout.button)
        assertTrue("$name columns", layout.button(1).x - layout.button(0).x >= width)
        assertTrue("$name rows", layout.button(2).y - layout.button(0).y >= layout.button + CardMenuLayout.LABEL_HEIGHT)
        // Room for the longest words at a readable size.
        assertTrue("$name label ${layout.labelWidth}", layout.labelWidth >= 50f)
    }

    @Test fun `undo fits at the top between the upper two buttons`() =
        (displays + (180f to 180f)).forEach { (w, h) ->
            val name = "$w x $h"
            val layout = CardMenuLayout(w, h)
            assertTrue(name, layout.undoCentre.y - layout.undo / 2 >= 4f)
            for (i in 0..1) assertTrue("$name button $i", distance(layout.undoCentre, layout.button(i)) >= (layout.undo + layout.button) / 2 + 2f)
        }

    @Test fun `undo stays longer on the finished screen, which has no card menu`() {
        assertEquals(1, ratedNoteSeconds(1, deckDone = false))
        assertEquals(3, ratedNoteSeconds(1, deckDone = true))
        assertEquals(5, ratedNoteSeconds(5, deckDone = true))
    }

    @Test fun `menu order is flag, mark above bury, suspend`() {
        val layout = CardMenuLayout(227f, 227f)
        assertEquals(layout.button(0).y, layout.button(1).y, 0f)
        assertEquals(layout.button(2).y, layout.button(3).y, 0f)
        assertTrue(layout.button(0).x < layout.button(1).x && layout.button(0).y < layout.button(2).y)
    }

    @Test fun `the ring of colors fits and nothing in it overlaps`() = forDisplays { name, layout, centre, radius ->
        val dots = CardFlag.entries.indices.map { layout.dot(it) }
        val remove = centre + Offset(0f, CardMenuLayout.REMOVE_CROSS)
        for ((i, at) in dots.withIndex()) {
            assertTrue("$name color $i", distance(at, centre) + layout.dot / 2 <= radius - 5f)
            assertTrue("$name remove $i", distance(at, remove) >= layout.dot / 2 + CardMenuLayout.REMOVE / 2 + 1f)
            for (j in 0 until i) assertTrue("$name $i and $j", distance(at, dots[j]) >= layout.dot + 4f)
        }
        assertTrue("$name remove label ${layout.removeWidth}", layout.removeWidth >= 40f)
    }

    @Test fun `the ring starts at the top and runs clockwise`() {
        val layout = CardMenuLayout(227f, 227f)
        assertEquals(113.5f, layout.dot(0).x, 0.01f)
        assertTrue(layout.dot(0).y < layout.dot(1).y)
        assertTrue(layout.dot(1).x > 113.5f)
        assertTrue(layout.dot(6).x < 113.5f)
    }

    @Test fun `flags carry Anki's numbers`() {
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7), CardFlag.entries.map { it.number })
        assertEquals(CardFlag.RED, CardFlag.of(1))
        assertEquals(CardFlag.BLUE, CardFlag.of(4))
        assertEquals(CardFlag.PURPLE, CardFlag.of(7))
        assertNull(CardFlag.of(0))
        assertNull(CardFlag.of(8))
    }

    @Test fun `a note is marked by Anki's tag in any case`() {
        assertTrue(isMarked(listOf("spanish", "marked")))
        assertTrue(isMarked(listOf("Marked")))
        assertFalse(isMarked(emptyList()))
        assertFalse(isMarked(listOf("marked::later", "unmarked")))
    }

    private fun undoable(removal: Removal? = null, revealed: Boolean = true) = UndoableStep(UndoStep(1), 1, removal, revealed)

    @Test fun `undoing counts back only a rating`() {
        assertEquals(4, undoable().studiedAfterUndo(5))
        assertEquals(0, undoable().studiedAfterUndo(0))
        for (how in Removal.entries) assertEquals(5, undoable(how, revealed = false).studiedAfterUndo(5))
    }

    @Test fun `undoing a rating shows the answer again`() {
        assertTrue(undoable().revealed)
    }

    @Test fun `the note after a rating stays inside a round display`() {
        for (display in listOf(180f, 192f, 210f, 227f, 240f, 260f)) {
            val width = ratedNoteWidth(display, round = true)
            assertTrue("$display: $width", width in 110f..150f)
            // Centre of the pill's rounded end (radius 16 dp, 22 dp above the bottom).
            val end = hypot(width / 2 - 16, display / 2 - 22 - 16) + 16
            assertTrue("$display: reaches $end", end <= display / 2 - 3)
        }
        assertEquals(150f, ratedNoteWidth(192f, round = false), 0f)
    }
}
