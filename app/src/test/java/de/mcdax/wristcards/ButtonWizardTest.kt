package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ButtonWizardTest {
    private val watch = GradeDisplay(227, 227, true)
    private val watches = listOf(GradeDisplay(192, 192, true), GradeDisplay(227, 227, true), GradeDisplay(192, 192, false))

    @Test fun `the defaults are an answer to every question`() {
        for (s in listOf(AppSettings(), AppSettings(gradeStyle = GradeStyle.ROUND))) {
            assertEquals(WizardSize.NORMAL, s.wizardSize)
            assertEquals(if (s.gradeStyle == GradeStyle.BAR) WizardLook.SLIGHTLY_SEE_THROUGH else WizardLook.SOLID, s.wizardLook)
            for (display in watches) {
                assertEquals(s, s.withWizardSize(WizardSize.NORMAL, display))
                assertEquals(WizardSize.NORMAL, s.wizardTap(display))
            }
        }
    }

    @Test fun `the present answer changes nothing, also with values set by hand`() {
        val own = AppSettings(gradeBarHeight = 35, gradeTapExtra = 3, gradeBarFade = 40, gradeBarTransparency = 20)
        assertNull(own.wizardSize)
        assertNull(own.wizardLook)
        assertEquals(own, own.withWizardStyle(GradeStyle.BAR, watch).withWizardLabel(own.gradeLabel, watch))
        assertEquals(own, own.withButtonsOf(own))
    }

    @Test fun `the labels bring the height that fits them, and only colors fade`() {
        for (label in AppSettings().wizardLabels()) {
            // Whatever was tried before leaves nothing behind.
            for (before in AppSettings().wizardLabels()) {
                val s = AppSettings().withWizardLabel(before, watch).withWizardLabel(label, watch)
                assertEquals(label, s.gradeLabel)
                assertEquals("$before $label", if (label == GradeLabel.WORD_AND_TIME) 30 else 26, s.gradeBarHeight)
                assertEquals("$before $label", if (label == GradeLabel.NONE) 80 else 0, s.gradeBarFade)
            }
        }
    }

    @Test fun `symbols are offered only to those who have them`() {
        assertEquals(4, AppSettings().wizardLabels().size)
        assertTrue(GradeLabel.SYMBOL !in AppSettings().wizardLabels())
        assertTrue(GradeLabel.SYMBOL in AppSettings().withGradeLabel(GradeLabel.SYMBOL).wizardLabels())
    }

    @Test fun `each size is larger than the one before, from the smallest to choose at all`() {
        for (style in GradeStyle.entries) for (label in GradeLabel.entries) {
            val sizes = WizardSize.entries.map {
                AppSettings(gradeStyle = style).withGradeLabel(label).withWizardSize(it, watch).run { if (style == GradeStyle.BAR) gradeBarHeight else roundButtonSize }
            }
            assertEquals(sizes.sorted().distinct(), sizes)
            assertEquals((if (style == GradeStyle.BAR) GRADE_BAR_HEIGHTS else ROUND_BUTTON_SIZES).first, sizes.first())
        }
    }

    @Test fun `another label keeps the chosen size`() {
        val large = AppSettings().withWizardSize(WizardSize.LARGE, watch)
        assertEquals(WizardSize.LARGE, large.withWizardLabel(GradeLabel.TIME, watch).wizardSize)
        assertTrue(large.withWizardLabel(GradeLabel.TIME, watch).gradeBarHeight < large.gradeBarHeight)
    }

    @Test fun `the bar suits labels chosen for the round buttons`() {
        val s = AppSettings().withWizardLabel(GradeLabel.TIME, watch).withWizardStyle(GradeStyle.ROUND, watch)
            .withWizardLabel(GradeLabel.WORD_AND_TIME, watch).withWizardStyle(GradeStyle.BAR, watch)
        assertEquals(AppSettings().gradeBarHeight, s.gradeBarHeight)
    }

    @Test fun `every size leaves enough to hit`() {
        for (style in GradeStyle.entries) for (label in GradeLabel.entries) for (size in WizardSize.entries) {
            val s = AppSettings(gradeStyle = style).withGradeLabel(label).withWizardSize(size, watch)
            assertEquals(size, s.wizardSize)
            if (style == GradeStyle.BAR) {
                assertTrue("$label $size", s.gradeBarHeight in GRADE_BAR_HEIGHTS && s.gradeBarHeight + s.gradeTapExtra >= 44)
            } else {
                assertTrue("$label $size", s.roundButtonSize in ROUND_BUTTON_SIZES && s.roundButtonSize + 2 * s.roundButtonTapExtra >= 48)
            }
        }
    }

    @Test fun `only sizes that differ on the display are offered`() {
        for (display in watches) for (count in listOf(2, 4)) {
            val s = AppSettings(gradeStyle = GradeStyle.ROUND, gradeButtons = Grade.entries.take(count))
            val shown = s.wizardSizes(display).map { s.withWizardSize(it, display).fittedRoundButtons(display).size }
            assertEquals(shown.distinct(), shown)
            assertEquals(listOf(WizardSize.EXTRA_SMALL, WizardSize.SMALL, WizardSize.NORMAL), s.wizardSizes(display).take(3))
            assertEquals(WizardSize.entries, s.copy(gradeStyle = GradeStyle.BAR).wizardSizes(display))
        }
    }

    @Test fun `every tap area offered is recognized again and larger than the one before`() {
        for (display in watches) for (style in GradeStyle.entries) for (size in WizardSize.entries) {
            val s = AppSettings(gradeStyle = style).withWizardSize(size, display)
            val areas = s.wizardTaps(display).map { area ->
                s.withWizardTap(area, display).also { assertEquals(area, it.wizardTap(display)) }
                    .run { if (style == GradeStyle.BAR) gradeTapExtra else roundButtonTapExtra }
            }
            assertEquals(0, areas.first())
            assertTrue("$style $size $areas", areas.size >= 4 && areas == areas.sorted().distinct() && areas.all { it in GRADE_TAP_EXTRAS })
        }
    }

    @Test fun `the normal tap area makes up for buttons the display makes smaller`() {
        val s = AppSettings(gradeStyle = GradeStyle.ROUND)
        for (display in watches) for (size in WizardSize.entries) {
            val sized = s.withWizardSize(size, display)
            assertTrue("$display $size", sized.fittedRoundButtons(display).size + 2 * sized.roundButtonTapExtra >= 48)
        }
    }

    @Test fun `other buttons keep the chosen tap area in relation, and none do no harm`() {
        for (display in watches) for (style in GradeStyle.entries) for (area in WizardSize.entries) {
            val s = AppSettings(gradeStyle = style).withWizardSize(WizardSize.LARGE, display).withWizardTap(area, display)
            val two = s.withWizardButtons(listOf(Grade.AGAIN, Grade.GOOD), display)
            assertEquals(area, two.wizardTap(display))
            assertEquals(s, two.withWizardButtons(emptyList(), display).withWizardButtons(s.gradeButtons, display))
        }
        val own = AppSettings(gradeTapExtra = 3)
        assertEquals(3, own.withWizardButtons(emptyList(), watch).gradeTapExtra)
    }

    @Test fun `another size keeps the chosen tap area in relation`() {
        val s = AppSettings().withWizardTap(WizardSize.LARGE, watch)
        assertEquals(WizardSize.LARGE, s.withWizardSize(WizardSize.LARGE, watch).wizardTap(watch))
        assertEquals(WizardSize.EXTRA_SMALL, AppSettings(gradeTapExtra = 0).withWizardSize(WizardSize.SMALL, watch).wizardTap(watch))
    }

    @Test fun `every look offered is recognized again`() {
        for (style in GradeStyle.entries) {
            val s = AppSettings(gradeStyle = style)
            for (look in s.wizardLooks()) assertEquals(look, s.withWizardLook(look).wizardLook)
        }
        assertTrue(WizardLook.FADING !in AppSettings(gradeStyle = GradeStyle.ROUND).wizardLooks())
    }

    @Test fun `solid lets nothing through, and each look after it more`() {
        for (style in GradeStyle.entries) {
            val s = AppSettings(gradeStyle = style)
            val through = (WizardLook.entries - WizardLook.FADING).map { s.withWizardLook(it).gradeTransparency }
            assertEquals(0, through.first())
            assertEquals(through.sorted().distinct(), through)
        }
    }

    @Test fun `the arrows go round, and from a value of one's own to an end`() {
        val options = WizardSize.entries
        assertEquals(WizardSize.LARGE, options.optionAfter(WizardSize.NORMAL, 1))
        assertEquals(WizardSize.EXTRA_LARGE, options.optionAfter(WizardSize.EXTRA_SMALL, -1))
        assertEquals(WizardSize.EXTRA_SMALL, options.optionAfter(WizardSize.EXTRA_LARGE, 1))
        assertEquals(WizardSize.EXTRA_SMALL, options.optionAfter(null, 1))
        assertEquals(WizardSize.EXTRA_LARGE, options.optionAfter(null, -1))
    }

    @Test fun `the present buttons are offered if they are others`() {
        val three = listOf(Grade.AGAIN, Grade.GOOD, Grade.EASY)
        assertEquals(3, AppSettings().wizardButtons().size)
        assertTrue(three in AppSettings(gradeButtons = three).wizardButtons())
    }

    @Test fun `without buttons there are no questions about them, and swiping rates`() {
        val none = AppSettings(gradeButtons = emptyList())
        assertEquals(listOf(WizardStep.STYLE, WizardStep.BUTTONS), none.wizardSteps)
        val off = AppSettings(swipeLeft = SwipeAction.NONE, swipeRight = SwipeAction.NONE)
        assertTrue(off.withButtonsOf(none).swipeToRate)
        // With buttons the swipes stay as they are.
        assertEquals(off, off.withButtonsOf(AppSettings()))
        val own = AppSettings(swipeRight = SwipeAction.EASY)
        assertEquals(SwipeAction.EASY, own.withButtonsOf(none).swipeRight)
    }

    @Test fun `storing touches nothing but the buttons`() {
        val now = AppSettings(fontSize = FontSize.LARGE, pinnedDecks = setOf(1L), roundButtonDistance = 9)
        assertEquals(now.copy(gradeBarHeight = 38, gradeTapExtra = 6), now.withButtonsOf(AppSettings().withWizardSize(WizardSize.LARGE, watch)))
    }
}
