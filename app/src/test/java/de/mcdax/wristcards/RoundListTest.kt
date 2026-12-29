package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** How far a line of a heading or hint has to shrink to stay inside the round display. */
class RoundListTest {
    private val r = 112f // 227 dp watch

    @Test fun `a line in the middle keeps its size`() {
        assertEquals(1f, lineFit(r, 0f, 0f, 95f, 9f), 0f)
    }

    @Test fun `the outer corner of a shrunk line touches the circle`() {
        for (dx in listOf(0f, 12f)) for (dy in listOf(60f, 80f, 95f)) {
            val s = lineFit(r, dx, dy, 90f, 9f)
            assertTrue("dx=$dx dy=$dy s=$s", s > 0f && s < 1f)
            assertEquals("dx=$dx dy=$dy", r, hypot(dx + s * 90f, dy + s * 9f), 0.05f)
        }
    }

    @Test fun `a line whose centre is outside the circle does not fit at any size`() {
        assertEquals(0f, lineFit(r, 0f, r + 1f, 90f, 9f), 0f)
    }

    @Test fun `an empty line fits everywhere`() {
        assertEquals(1f, lineFit(r, 0f, r, 0f, 0f), 0f)
    }
}
