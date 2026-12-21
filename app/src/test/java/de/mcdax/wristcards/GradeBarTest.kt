package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** The rating buttons reach down to the bottom edge of the display; see [gradeSegments]. */
class GradeBarTest {
    private val sizes = listOf(260, 240, 227, 213, 198, 192, 183, 160)

    private fun four(screen: Int, round: Boolean = true, twoLines: Boolean = true) = gradeSegments(screen, round, 4, twoLines)
    private fun two(screen: Int, round: Boolean = true, twoLines: Boolean = true) = gradeSegments(screen, round, 2, twoLines)

    /** Whether the point [x] dp from the left and [y] dp above the bottom edge lies at least [margin] inside the round display. */
    private fun inside(screen: Int, x: Float, y: Float, margin: Float): Boolean {
        val r = screen / 2f
        return hypot(x - r, r - y) <= r - margin + 0.01f
    }

    @Test fun `arc is flat on small watches and rises on large ones`() {
        assertEquals(10f, gradeBarRaise(160), 0.01f)
        assertEquals(10f, gradeBarRaise(192), 0.01f)
        assertEquals(18f, gradeBarRaise(227), 0.01f)
        assertEquals(18f, gradeBarRaise(260), 0.01f)
    }

    // The buttons end where they used to (14 dp above the edge plus word and time, the outer ones raised); they only
    // grow downwards, so the answer keeps all the room it had.
    @Test fun `buttons keep their tops and cover no more of the card than before`() {
        for (screen in sizes) for (round in listOf(true, false)) for (twoLines in listOf(true, false)) {
            val label = gradeButtonHeight(twoLines)
            val raise = gradeBarRaise(screen, round)
            val clearance = gradeBarClearance(screen, round)
            val f = four(screen, round, twoLines)
            assertEquals(listOf(14f + label + raise, 14f + label, 14f + label, 14f + label + raise), f.map { it.height })
            two(screen, round, twoLines).forEach { assertEquals(14f + label, it.height, 0.01f) }
            (f + two(screen, round, twoLines)).forEach {
                assertTrue("$screen dp: ${it.height} below $clearance", it.height <= clearance)
            }
        }
    }

    @Test fun `every button is at least 48 dp tall`() {
        for (screen in sizes) for (round in listOf(true, false)) for (twoLines in listOf(true, false)) {
            (four(screen, round, twoLines) + two(screen, round, twoLines)).forEach {
                assertTrue("$screen dp, round $round: $it", it.height >= 48f)
            }
        }
    }

    @Test fun `row is centred with the same width for every button`() {
        for (screen in sizes) for (round in listOf(true, false)) for (count in listOf(2, 4)) {
            val s = gradeSegments(screen, round, count, true)
            assertTrue(s.all { it.width == s[0].width })
            assertEquals(screen.toFloat(), s.first().left + s.last().left + s.last().width, 0.01f)
            assertTrue("no overlap: $s", s.zipWithNext().all { (a, b) -> a.left + a.width < b.left })
        }
    }

    // On a round display word and time stay inside the circle, also at the outer bottom corner of the text of the
    // outermost button, where the curve comes closest.
    @Test fun `text on round displays stays above the curve`() {
        for (screen in sizes) for (twoLines in listOf(true, false)) {
            for (s in four(screen, twoLines = twoLines) + two(screen, twoLines = twoLines)) {
                val textBottom = s.height - s.labelHeight + GRADE_LABEL_INSET
                val textLeft = s.left + GRADE_LABEL_SIDE
                val textRight = s.left + s.width - GRADE_LABEL_SIDE
                assertTrue("$screen dp: $s", inside(screen, textLeft, textBottom, GRADE_LABEL_EDGE))
                assertTrue("$screen dp: $s", inside(screen, textRight, textBottom, GRADE_LABEL_EDGE))
                assertTrue("$screen dp: $s", inside(screen, textRight, s.height, GRADE_LABEL_EDGE))
            }
        }
    }

    @Test fun `buttons on round displays are about as wide as before and shrink with the display`() {
        assertEquals(41f, four(227)[0].width, 1f)
        assertTrue("192 dp: ${four(192)[0].width}", four(192)[0].width in 31f..36f)
        assertEquals(44f, four(260)[0].width, 0.01f)
        val widths = sizes.map { four(it)[0].width }
        assertTrue("monotonic: $widths", widths.zipWithNext().all { (a, b) -> a >= b })
        assertTrue("floor: $widths", widths.all { it >= 24f })
        // Two buttons: wide enough for any word, at most 70 dp as before.
        val twos = sizes.map { two(it)[0].width }
        assertTrue("two: $twos", twos.all { it in 48f..70f })
    }

    // Not round: a straight bar over the full width, equal heights, word and time in the middle of each button.
    @Test fun `a display that is not round gets a full-width bar of equal height`() {
        for (screen in listOf(192, 201, 240)) for (count in listOf(2, 4)) {
            val s = gradeSegments(screen, round = false, count = count, twoLines = true)
            assertEquals(0f, s.first().left, 0.01f)
            assertEquals(screen.toFloat(), s.last().left + s.last().width, 0.01f)
            assertTrue(s.all { it.height == s[0].height && it.labelHeight == it.height })
        }
        assertEquals((192f - 3 * 2f) / 4, four(192, round = false)[0].width, 0.01f)
        assertTrue("wider than on the round display", four(192, round = false)[0].width > four(192)[0].width)
    }
}
