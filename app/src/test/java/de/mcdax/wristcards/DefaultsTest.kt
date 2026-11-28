package de.mcdax.wristcards

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultsTest {
    @Test fun `the reveal hint shows for the first three reveals only`() {
        assertTrue(showsRevealHint(revealed = false, revealsSeen = 0))
        assertTrue(showsRevealHint(revealed = false, revealsSeen = 2))
        assertFalse(showsRevealHint(revealed = false, revealsSeen = 3))
    }

    @Test fun `the reveal hint never shows on the answer`() {
        assertFalse(showsRevealHint(revealed = true, revealsSeen = 0))
    }

    @Test fun `the finished screen leaves out the count with a large system font`() {
        assertTrue(showsDoneCount(1.0f))
        assertTrue(showsDoneCount(1.1f))
        assertFalse(showsDoneCount(1.3f))
    }

    @Test fun `the colour legend above the deck list is off by default`() {
        assertFalse(AppSettings().showLegend)
    }
}
