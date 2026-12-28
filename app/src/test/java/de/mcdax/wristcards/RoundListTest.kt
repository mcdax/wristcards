package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot
import kotlin.math.sqrt

/** How far a list row has to shrink to stay inside the round display. */
class RoundListTest {
    private val r = 112f // 227 dp watch
    private val half = 101f
    private val gap = 5f

    /** Distance of the scaled row's outermost point from the screen centre. */
    private fun reach(s: Float, c: Float, height: Float, shift: Float, corner: Float) =
        hypot(shift + s * (half - corner), c + s * (height - corner)) + s * corner

    @Test fun `the rounded outer corner touches the circle`() {
        for (c in listOf(-20f, 0f, 30f, 60f, 85f)) for (height in listOf(52f, 70f, 110f)) for (shift in listOf(0f, 6f)) {
            val s = cornerFit(c, height, half, shift, r, 26f)
            assertEquals("c=$c height=$height shift=$shift", r, reach(s, c, height, shift, 26f), 0.05f)
        }
    }

    @Test fun `without rounding it is the corner of the rectangle`() {
        val s = cornerFit(40f, 52f, half, 0f, r, 0f)
        assertEquals(r, hypot(s * half, 40f + s * 52f), 0.05f)
    }

    @Test fun `rounded corners need less shrinking than square ones`() {
        assertTrue(cornerFit(40f, 52f, half, 0f, r, 26f) > cornerFit(40f, 52f, half, 0f, r, 0f) + 0.03f)
    }

    @Test fun `an item that starts outside the circle does not fit at any size`() {
        assertEquals(0f, cornerFit(r + 1f, 52f, half, 0f, r, 26f), 0f)
    }

    @Test fun `a row across the middle or right above it keeps its top edge and fits at both ends`() {
        for (height in listOf(40f, 73f, 100f, 130f)) for (corner in listOf(15f, 26f)) {
            // A top edge outside the circle stays outside at any size.
            var top = maxOf(-height - gap, -r) + 1f
            while (top < 0f) {
                val s = itemFit(top, top + height, half, 0f, r, corner, gap).coerceAtMost(1f)
                val k = minOf(corner, height / 2)
                val upper = hypot(s * (half - k), -top - s * k) + s * k
                // The corner's arc only counts where the row reaches that far beyond the centre.
                val lower = hypot(s * (half - k), top + s * (height - k)) + s * k
                assertTrue("top=$top height=$height corner=$corner s=$s: $upper", upper <= r + 0.05f)
                assertTrue("top=$top height=$height corner=$corner s=$s: $lower", lower <= r + 0.05f)
                top += 1f
            }
        }
    }

    @Test fun `the size does not jump when a row leaves the middle upwards`() {
        for (height in listOf(52f, 73f, 100f)) {
            // The centre reaches the end of the gap below it: from then on the list places it by its bottom edge.
            var top = 0f
            while (top + itemFit(top, top + height, half, 0f, r, 26f, gap).coerceAtMost(1f) * height > -gap) top -= 0.05f
            val before = itemFit(top, top + height, half, 0f, r, 26f, gap).coerceAtMost(1f)
            val after = itemFit(-height - gap, -gap, half, 0f, r, 26f, gap).coerceAtMost(1f)
            assertEquals("height=$height", after, before, 0.01f)
        }
    }

    @Test fun `at the smallest scale a row stays inside the circle in the rows Play looked at`() {
        // ci/round_test.py checks the rows up to 0.6 of the radius; a row is at most `half` wide.
        val chord = sqrt(1 - 0.6f * 0.6f) * r
        assertTrue(MIN_FIT * half <= chord)
    }
}
