package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Four rating buttons whose width follows the display size, each one as low as the display allows. */
class GradeBarTest {
    private fun four(screen: Int) = gradeButtonWidth(screen, 4, 2f, 44f, 14f + gradeBarRaise(screen))

    @Test fun `arc is flat on small watches and rises on large ones`() {
        assertEquals(10f, gradeBarRaise(160), 0.01f)
        assertEquals(10f, gradeBarRaise(192), 0.01f)
        assertEquals(18f, gradeBarRaise(227), 0.01f)
        assertEquals(18f, gradeBarRaise(260), 0.01f)
    }

    @Test fun `buttons are wider on the reference watch than on small ones`() {
        assertEquals(41f, four(227), 1f)
        assertTrue("192 dp: ${four(192)}", four(192) in 31f..35f)
    }

    @Test fun `a display that is not round gets a straight row over its width`() {
        assertEquals(0f, gradeBarRaise(192, round = false), 0.01f)
        assertEquals(0f, gradeBarRaise(240, round = false), 0.01f)
        fun flat(screen: Int) = gradeButtonWidth(screen, 4, 2f, 44f, 14f, round = false)
        // 192 dp: 8 dp free on both sides, three gaps of 2 dp, four buttons.
        assertEquals((192f - 16f - 6f) / 4, flat(192), 0.01f)
        assertTrue("wider than on the round display: ${flat(192)} > ${four(192)}", flat(192) > four(192))
        assertEquals(44f, flat(240), 0.01f)
        assertEquals(24f, flat(100), 0.01f)
    }

    @Test fun `width shrinks with the display and keeps a floor`() {
        val widths = listOf(260, 227, 198, 192, 183, 160, 120).map(::four)
        assertTrue("monotonic: $widths", widths.zipWithNext().all { (a, b) -> a >= b })
        assertTrue("floor: $widths", widths.all { it >= 24f })
    }

    // Moving the buttons down keeps their size: same width as before, same visible height.
    @Test fun `the buttons keep their size`() {
        for (screen in listOf(192, 227, 260)) assertEquals(four(screen), gradeBarButtonWidth(screen, round = true, twoButtons = false), 0.001f)
        assertEquals(gradeButtonWidth(192, 4, 2f, 44f, 14f, round = false), gradeBarButtonWidth(192, round = false, twoButtons = false), 0.001f)
        assertEquals(70f, gradeBarButtonWidth(192, round = true, twoButtons = true), 0.001f)
        // Material's CompactButton draws its container inside 8 dp of tap padding on top and bottom.
        assertEquals(34f, gradeButtonSlot(twoLines = false, tapPadding = 8f) - 2 * 8f, 0.01f)
        assertEquals(40f, gradeButtonSlot(twoLines = true, tapPadding = 8f) - 2 * 8f, 0.01f)
    }

    /** Largest distance from the display centre of a [w] x [h] button with rounded corners, [bottom] dp above the edge. */
    private fun farthest(screen: Int, left: Float, w: Float, h: Float, bottom: Float): Float {
        val r = screen / 2f
        val c = minOf(GRADE_BUTTON_CORNER, w / 2, h / 2)
        // Centres of the four corner circles (y downwards from the display centre), then points around each.
        val xs = listOf(left + c, left + w - c)
        val ys = listOf(r - bottom - c, r - bottom - h + c)
        return xs.flatMap { x -> ys.map { y -> x to y } }.maxOf { (x, y) ->
            (0 until 360).maxOf { a -> val t = Math.toRadians(a.toDouble()); hypot(x + c * cos(t), y + c * sin(t)).toFloat() }
        }
    }

    @Test fun `on a round display every button touches the circle and is not cut off`() {
        for (screen in listOf(192, 227, 260)) for (two in listOf(false, true)) for (h in listOf(34f, 40f)) {
            val count = if (two) 2 else 4
            val w = gradeBarButtonWidth(screen, round = true, twoButtons = two)
            val gap = gradeBarGap(two)
            val bottoms = gradeBarBottoms(screen, round = true, count, w, gap, h)
            val total = count * w + (count - 1) * gap
            val edge = screen / 2f * (1 - ROUND_EDGE_MARGIN)
            bottoms.forEachIndexed { k, b ->
                val far = farthest(screen, -total / 2 + k * (w + gap), w, h, b)
                assertTrue("$screen dp, $count buttons, height $h, button $k: $far <= $edge", far <= edge + 0.01f)
                assertTrue("$screen dp, $count buttons, height $h, button $k touches: $far", far >= edge - 0.05f)
            }
            bottoms.zip(bottoms.reversed()).forEach { (a, b) -> assertEquals("symmetric: $bottoms", a, b, 0.001f) }
        }
    }

    @Test fun `the middle buttons sit at the bottom of the circle and the outer ones follow its edge`() {
        val w = gradeBarButtonWidth(192, round = true, twoButtons = false)
        val (again, hard, good, easy) = gradeBarBottoms(192, round = true, 4, w, 2f, 40f)
        assertEquals(hard, good, 0.001f)
        assertEquals(again, easy, 0.001f)
        assertTrue("middle at the bottom: $hard", hard in 0.5f..4f)
        assertTrue("lower than the old 14 dp: $hard", hard < 14f)
        assertTrue("outer ones higher: $again > $hard", again > hard + 10f)
        // 227 dp: the same, with wider buttons.
        val big = gradeBarBottoms(227, round = true, 4, gradeBarButtonWidth(227, round = true, twoButtons = false), 2f, 40f)
        assertTrue("227 dp middle: ${big[1]}", big[1] in 0.5f..5f)
        assertTrue("227 dp outer: ${big[0]}", big[0] < 32f)
    }

    @Test fun `a button across the centre line sits on the safety band at the very bottom`() {
        assertEquals(96f * ROUND_EDGE_MARGIN, bottomOnRoundEdge(192, outerX = 10f, width = 40f, height = 34f), 0.001f)
        // No way to fit: the corner stops at the height of the centre.
        assertEquals(96f - 17f, bottomOnRoundEdge(192, outerX = 200f, width = 40f, height = 34f), 0.001f)
    }

    @Test fun `a display that is not round gets all buttons at the bottom edge in a straight row`() {
        assertEquals(List(4) { 0f }, gradeBarBottoms(192, round = false, 4, 42.5f, 2f, 34f))
        assertEquals(List(2) { 0f }, gradeBarBottoms(201, round = false, 2, 70f, 12f, 40f))
    }

    @Test fun `the card text keeps free exactly the height of the rating row`() {
        // Highest button (word and time, 40 dp) plus 2 dp.
        assertEquals(42f, gradeBarTop(192, round = false, twoButtons = false), 0.001f)
        val w = gradeBarButtonWidth(192, round = true, twoButtons = false)
        assertEquals(gradeBarBottoms(192, true, 4, w, 2f, 40f).max() + 42f, gradeBarTop(192, round = true, twoButtons = false), 0.001f)
        // Before, the row reached 14 dp + raise + 42 dp; now it is lower, so the card text gets more room.
        for (screen in listOf(192, 227)) {
            val old = 14f + gradeBarRaise(screen) + 42f
            assertTrue("$screen dp: ${gradeBarTop(screen, true, false)} < $old", gradeBarTop(screen, true, false) < old)
        }
    }

    @Test fun `the tap target on the display stays at least 48 dp tall`() {
        for (bottom in listOf(0f, 1f, 3f, 8f, 20f)) for (h in listOf(34f, 40f)) {
            val onDisplay = gradeButtonTapExtra(bottom, h, 8f) + 8f + h + minOf(8f, bottom)
            assertTrue("bottom $bottom, height $h: $onDisplay", onDisplay >= 48f - 0.001f)
        }
        assertEquals(6f, gradeButtonTapExtra(0f, 34f, 8f), 0.001f)
        assertEquals(0f, gradeButtonTapExtra(0f, 40f, 8f), 0.001f)
        assertEquals(0f, gradeButtonTapExtra(14f, 34f, 8f), 0.001f)
    }
}
