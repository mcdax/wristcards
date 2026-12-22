package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Four rating buttons on an arc whose height follows the display size (bottom padding 14 dp). */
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

    // Material's CompactButton draws its container inside 8 dp of tap padding on top and bottom. The rating
    // buttons keep their visible size (34 dp, 40 dp with word and time) and their 14 dp gap to the bottom edge.
    @Test fun `Material compact buttons keep the visible size and position of the rating buttons`() {
        assertEquals(34f, gradeButtonSlot(twoLines = false, tapPadding = 8f) - 2 * 8f, 0.01f)
        assertEquals(40f, gradeButtonSlot(twoLines = true, tapPadding = 8f) - 2 * 8f, 0.01f)
        assertEquals(14f, gradeBarBottomPadding(tapPadding = 8f) + 8f, 0.01f)
        assertEquals(0f, gradeBarBottomPadding(tapPadding = 20f), 0.01f)
    }
}
