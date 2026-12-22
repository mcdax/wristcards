package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RatingSettingsTest {
    private val all = listOf(Grade.AGAIN, Grade.HARD, Grade.GOOD, Grade.EASY)

    @Test fun `by default all four buttons, 35 dp high, and no double tap`() {
        assertEquals(all, AppSettings().gradeButtons)
        assertEquals(35, AppSettings().gradeBarHeight)
        assertEquals(24..46, GRADE_BAR_HEIGHTS)
        // Taps count exactly where the bar is drawn; the setting can only add to that.
        assertEquals(0, AppSettings().gradeTapExtra)
        assertEquals(0, GRADE_TAP_EXTRAS.first)
        assertEquals(SwipeAction.NONE, AppSettings().doubleTap)
    }

    @Test fun `the earlier choice of two or four buttons is taken over`() {
        assertEquals(listOf(Grade.AGAIN, Grade.GOOD), parseGradeButtons(null, twoButtons = true))
        assertEquals(all, parseGradeButtons(null, twoButtons = false))
        // Once the new setting is stored, the old one no longer counts.
        assertEquals(listOf(Grade.EASY), parseGradeButtons("EASY", twoButtons = true))
    }

    @Test fun `stored buttons keep their order`() {
        assertEquals(listOf(Grade.GOOD, Grade.AGAIN, Grade.EASY), parseGradeButtons("GOOD,AGAIN,EASY"))
    }

    @Test fun `unknown and repeated entries are ignored`() {
        assertEquals(listOf(Grade.GOOD, Grade.AGAIN), parseGradeButtons("GOOD,PERFECT, AGAIN,GOOD,,good"))
    }

    @Test fun `a stored empty list stays empty and does not count as missing`() {
        assertEquals(emptyList<Grade>(), parseGradeButtons(""))
        assertEquals(emptyList<Grade>(), parseGradeButtons("", twoButtons = true))
    }

    @Test fun `switching ratings on one after the other gives the order`() {
        val chosen = listOf(Grade.GOOD, Grade.EASY, Grade.AGAIN).fold(emptyList<Grade>()) { list, g -> list.toggle(g) }
        assertEquals(listOf(Grade.GOOD, Grade.EASY, Grade.AGAIN), chosen)
        assertEquals(listOf(Grade.GOOD, Grade.AGAIN), chosen.toggle(Grade.EASY))
        // Off and on again: moves to the right end.
        assertEquals(listOf(Grade.GOOD, Grade.AGAIN, Grade.EASY), chosen.toggle(Grade.EASY).toggle(Grade.EASY))
    }

    @Test fun `the height moves in single steps and stops at its limits`() {
        assertEquals(36, stepWithin(GRADE_BAR_HEIGHTS, 35, 1))
        assertEquals(34, stepWithin(GRADE_BAR_HEIGHTS, 35, -1))
        assertEquals(24, stepWithin(GRADE_BAR_HEIGHTS, 24, -1))
        assertEquals(46, stepWithin(GRADE_BAR_HEIGHTS, 45, 5))
        assertEquals(0, stepWithin(GRADE_TAP_EXTRAS, 0, -1))
        assertEquals(24, stepWithin(GRADE_TAP_EXTRAS, 23, 5))
    }

    @Test fun `fine crown movements add up to steps in both directions`() {
        assertEquals(0 to 40f, crownSteps(40f, 48f))
        assertEquals(1 to 12f, crownSteps(60f, 48f))
        assertEquals(-2 to -4f, crownSteps(-100f, 48f))
    }

    @Test fun `without buttons, swipes and double tap nothing rates`() {
        val none = AppSettings(gradeButtons = emptyList(), swipeLeft = SwipeAction.NONE, swipeRight = SwipeAction.NONE)
        assertFalse(none.canRate)
        assertTrue(none.copy(doubleTap = SwipeAction.GOOD).canRate)
        assertTrue(none.copy(swipeLeft = SwipeAction.AGAIN).canRate)
        assertTrue(none.copy(gradeButtons = listOf(Grade.GOOD)).canRate)
    }

    @Test fun `debug extras change only what they name`() {
        val s = AppSettings(gradeButtons = listOf(Grade.GOOD))
        assertEquals(s, s.withDebugExtras(null, null, null))
        assertEquals(46, s.withDebugExtras(99, null, null).gradeBarHeight)
        assertEquals(12, s.withDebugExtras(null, null, null, tapExtra = 12).gradeTapExtra)
        assertEquals(24, s.withDebugExtras(null, null, null, tapExtra = 99).gradeTapExtra)
        assertEquals(emptyList<Grade>(), s.withDebugExtras(null, "none", null).gradeButtons)
        assertFalse(s.withDebugExtras(null, "none", false).canRate)
        assertTrue(s.withDebugExtras(null, "none", true).canRate)
    }
}
