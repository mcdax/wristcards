package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RatingSettingsTest {
    private val all = listOf(Grade.AGAIN, Grade.HARD, Grade.GOOD, Grade.EASY)

    @Test fun `by default all four buttons, 30 dp high with 14 dp more for taps, and no double tap`() {
        assertEquals(all, AppSettings().gradeButtons)
        assertEquals(30, AppSettings().gradeBarHeight)
        assertEquals(20..46, GRADE_BAR_HEIGHTS)
        assertEquals(0, AppSettings().gradeBarFade)
        assertTrue(AppSettings().showButtonLabels && AppSettings().showIntervals)
        // At 0 taps count exactly where the bar is drawn; the setting can only add to that.
        assertEquals(14, AppSettings().gradeTapExtra)
        assertEquals(0, GRADE_TAP_EXTRAS.first)
        assertEquals(SwipeAction.NONE, AppSettings().doubleTap)
        assertEquals(GradeStyle.BAR, AppSettings().gradeStyle)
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
        assertEquals(20, stepWithin(GRADE_BAR_HEIGHTS, 20, -1))
        assertEquals(46, stepWithin(GRADE_BAR_HEIGHTS, 45, 5))
        assertEquals(0, stepWithin(GRADE_TAP_EXTRAS, 0, -1))
        assertEquals(32, stepWithin(GRADE_TAP_EXTRAS, 31, 5))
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
        assertEquals(32, s.withDebugExtras(null, null, null, tapExtra = 99).gradeTapExtra)
        assertEquals(emptyList<Grade>(), s.withDebugExtras(null, "none", null).gradeButtons)
        assertFalse(s.withDebugExtras(null, "none", false).canRate)
        assertTrue(s.withDebugExtras(null, "none", true).canRate)
        val round = s.withDebugExtras(null, null, null, round = true, roundSize = 44, roundDistance = 99, roundTapExtra = 0)
        assertEquals(s.copy(gradeStyle = GradeStyle.ROUND, roundButtonSize = 44, roundButtonDistance = 24, roundButtonTapExtra = 0), round)
        assertEquals(GradeStyle.BAR, round.withDebugExtras(null, null, null, round = false).gradeStyle)
        assertEquals(s.copy(gradeBarTransparency = 50), s.withDebugExtras(null, null, null, transparency = 50))
        assertEquals(round.copy(roundButtonTransparency = 100), s.withDebugExtras(null, null, null, round = true, roundSize = 44, roundDistance = 99, roundTapExtra = 0, transparency = 999))
    }

    @Test fun `symbols stand in for words and times until they are switched off too`() {
        for (symbols in listOf(true, false)) {
            assertEquals(GradeLabel.WORD_AND_TIME, gradeLabel(words = true, times = true, symbols = symbols))
            assertEquals(GradeLabel.WORD, gradeLabel(words = true, times = false, symbols = symbols))
            assertEquals(GradeLabel.TIME, gradeLabel(words = false, times = true, symbols = symbols))
        }
        assertEquals(GradeLabel.SYMBOL, gradeLabel(words = false, times = false, symbols = true))
        assertEquals(GradeLabel.NONE, gradeLabel(words = false, times = false, symbols = false))
    }

    @Test fun `every choice of what is on the buttons is kept, whatever was chosen before`() {
        assertEquals(GradeLabel.WORD_AND_TIME, AppSettings().gradeLabel)
        for (before in GradeLabel.entries) for (label in GradeLabel.entries) {
            assertEquals(label, AppSettings().withGradeLabel(before).withGradeLabel(label).gradeLabel)
        }
        assertEquals(AppSettings(), AppSettings().withGradeLabel(GradeLabel.WORD_AND_TIME))
    }

    @Test fun `the debug extra for the buttons' text names everything that stays`() {
        val s = AppSettings()
        assertEquals(s.copy(showButtonSymbols = false), s.withDebugExtras(null, null, null, buttonText = "words,times"))
        assertEquals(s.copy(showButtonLabels = false, showIntervals = false), s.withDebugExtras(null, null, null, buttonText = "symbols"))
        assertEquals(
            s.copy(showButtonLabels = false, showIntervals = false, showButtonSymbols = false),
            s.withDebugExtras(null, null, null, buttonText = "none"),
        )
    }

    @Test fun `a fading bar only looks different`() {
        val s = AppSettings()
        assertEquals(0, s.gradeBarFade)
        val fading = s.withDebugExtras(null, null, null, fade = 80)
        assertEquals(s.copy(gradeBarFade = 80), fading)
        val display = GradeDisplay(227, 227, round = true)
        assertEquals((s.gradeSpec(display) as GradeBarSpec).copy(fadePercent = 80), fading.gradeSpec(display))
        val round = AppSettings(gradeStyle = GradeStyle.ROUND)
        assertEquals(round.gradeSpec(display), round.copy(gradeBarFade = 80).gradeSpec(display))
    }

    @Test fun `a fade begins clear and ends in the full colour at the rim`() {
        (10..100 step 10).map { colorShares(it / 100f) }.forEach { shares ->
            assertEquals(0f, shares.first(), 0f)
            assertEquals(1f, shares.last(), 0f)
            assertEquals(shares.sorted(), shares)
        }
        // No solid band: halfway to the rim the colour still grows, and the more so the stronger the fade.
        val halfway = listOf(0.2f, 0.5f, 1f).map { colorShares(it)[12] }
        assertEquals(halfway.sortedDescending(), halfway)
        assertTrue(halfway.first() < 0.9f)
    }

    @Test fun `the transparency belongs to the chosen style and leaves the other one's alone`() {
        val s = AppSettings(gradeBarTransparency = 20, roundButtonTransparency = 70)
        assertEquals(20, s.gradeTransparency)
        assertEquals(s.copy(gradeBarTransparency = 25), s.withGradeTransparency(25))
        val round = s.copy(gradeStyle = GradeStyle.ROUND)
        assertEquals(70, round.gradeTransparency)
        assertEquals(round.copy(roundButtonTransparency = 75), round.withGradeTransparency(75))
        assertEquals(100, stepWithin(GRADE_TRANSPARENCIES, 98, 5))
        assertEquals(10, AppSettings().gradeTransparency)
        assertEquals(0, AppSettings(gradeStyle = GradeStyle.ROUND).gradeTransparency)
    }
}
