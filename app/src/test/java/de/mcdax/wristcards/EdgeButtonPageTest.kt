package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Test

/** Text sizes and the place of the undo button on the finished and error screens. */
class EdgeButtonPageTest {
    @Test fun `texts keep their sizes on a 192 dp watch and below`() {
        assertEquals(1f, pageTextScale(192, 1f), 0.001f)
        assertEquals(1f, pageTextScale(180, 1f), 0.001f)
    }

    @Test fun `texts grow linearly with the width up to a cap`() {
        assertEquals(1.1f, pageTextScale(210, 1f), 0.01f)
        assertEquals(1.2f, pageTextScale(227, 1f), 0.001f)
        assertEquals(1.2f, pageTextScale(260, 1f), 0.001f)
    }

    @Test fun `a large system font leaves only the growth that still fits`() {
        // 1.1 × 1.09 stays within the 1.2 the width allows.
        assertEquals(1.2f / 1.1f, pageTextScale(227, 1.1f), 0.001f)
        // 130 %: already larger than the width allows, so no growth at all (the page scrolls as before).
        assertEquals(1f, pageTextScale(227, 1.3f), 0.001f)
        assertEquals(1f, pageTextScale(192, 1.3f), 0.001f)
        // A small system font does not make the texts grow beyond the cap.
        assertEquals(1.2f, pageTextScale(227, 0.9f), 0.001f)
    }

    // A 200 high area, the button's top 7 below it, at least 13 free around the undo button.
    private fun place(content: Int, below: Int = 30) = placeBelow(200, content, below, 7, 13)

    @Test fun `the content is centred and the undo button midway between it and the button`() {
        val p = place(60)
        assertEquals(70, p.contentTop)
        // 70 + 60 = 130 to the button's top at 207 leaves 77, 30 of them the undo button: 23.5 above and below.
        assertEquals(153, p.belowTop)
        assertEquals(200, p.height)
        val above = p.belowTop - (p.contentTop + 60)
        val beneath = 207 - (p.belowTop + 30)
        assertEquals(above.toFloat(), beneath.toFloat(), 1f)
    }

    @Test fun `without room below the centred content it moves up and keeps the least gaps`() {
        val p = place(120)
        // Centred at 40 it would leave 47 for 30 + 2 × 13 = 56; it moves up to 207 - 120 - 30 - 26 = 31.
        assertEquals(31, p.contentTop)
        assertEquals(31 + 120 + 13, p.belowTop)
        assertEquals(207 - 13, p.belowTop + 30)
        assertEquals(200, p.height)
    }

    @Test fun `content too tall for the area starts at the top and scrolls`() {
        val p = place(180)
        assertEquals(0, p.contentTop)
        assertEquals(193, p.belowTop)
        // 13 below the undo button to the button's top, which lies 7 below the area.
        assertEquals(180 + 13 + 30 + 13 - 7, p.height)
    }

    @Test fun `the first line starts where the round edge leaves room for it`() {
        assertEquals(0, roundTop(200, 0f))
        // 60 wide each way at 80 above the centre.
        assertEquals(20, roundTop(200, 120f))
        assertEquals(100, roundTop(200, 200f))
        val p = placeBelow(200, 120, 30, 7, 13, minTop = 40)
        assertEquals(40, p.contentTop)
        assertEquals(40 + 120 + 13, p.belowTop)
        assertEquals(40 + 120 + 13 + 30 + 13 - 7, p.height)
        assertEquals("room enough", place(60), placeBelow(200, 60, 30, 7, 13, minTop = 40))
    }
}
