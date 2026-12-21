package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Test

/** Thumb of the straight scroll bar on displays that are not round. */
class ScrollBarTest {
    private fun assertSpan(expected: Pair<Float, Float>, actual: Pair<Float, Float>) {
        assertEquals(expected.first, actual.first, 0.001f)
        assertEquals(expected.second, actual.second, 0.001f)
    }

    @Test fun `thumb shows the visible share of the content`() {
        assertEquals(0.5f, thumbSize(200f, 400f), 0.001f)
    }

    @Test fun `thumb stays grabbable on long content and short of the whole track on short content`() {
        assertEquals(THUMB_MIN, thumbSize(200f, 10_000f), 0.001f)
        assertEquals(THUMB_MAX, thumbSize(200f, 210f), 0.001f)
        assertEquals(THUMB_MAX, thumbSize(0f, 0f), 0.001f)
    }

    @Test fun `thumb runs from the top of the track to its bottom`() {
        assertSpan(0f to 0.4f, thumbSpan(0f, 0.4f))
        assertSpan(0.3f to 0.7f, thumbSpan(0.5f, 0.4f))
        assertSpan(0.6f to 1f, thumbSpan(1f, 0.4f))
    }

    @Test fun `thumb never leaves the track, e g while overscrolling`() {
        assertSpan(0f to 0.4f, thumbSpan(-0.2f, 0.4f))
        assertSpan(0.6f to 1f, thumbSpan(1.3f, 0.4f))
    }

    @Test fun `list position is the share of the hidden items above all hidden items`() {
        assertEquals(0f, listPosition(0f, 4f, 10), 0.001f)
        assertEquals(0.5f, listPosition(3f, 7f, 10), 0.001f)
        assertEquals(1f, listPosition(6f, 10f, 10), 0.001f)
        // Everything visible: at the start.
        assertEquals(0f, listPosition(0f, 3f, 3), 0.001f)
    }

    @Test fun `first item counts as scrolled out only once the top padding is gone`() {
        // Item 0 (100 px) below a 20 px padding, list at rest.
        assertEquals(0f, firstItemDecimal(0, 20, 100, 20), 0.001f)
        // Scrolled by 60 px: the padding and 40 px of the item are out, 60 of 120.
        assertEquals(0.5f, firstItemDecimal(0, -40, 100, 20), 0.001f)
        // A later item half out at the top.
        assertEquals(3.5f, firstItemDecimal(3, -50, 100, 0), 0.001f)
    }

    @Test fun `last item counts its visible part, with the bottom padding for the last one`() {
        // Item 5 (100 px) starts 50 px above the bottom of a 400 px viewport.
        assertEquals(5.5f, lastItemDecimal(5, 350, 100, 0, 400), 0.001f)
        // Last item and its 20 px padding fully on screen.
        assertEquals(10f, lastItemDecimal(9, 200, 100, 20, 400), 0.001f)
    }

    @Test fun `track covers most of the height, centered`() {
        // 192 dp square watch at 2 px/dp: 10 % above and below, beyond the 14 dp (28 px) margin.
        assertSpan(38.4f to 345.6f, trackSpan(384f, 28f))
        assertEquals(TRACK_HEIGHT * 384f, trackSpan(384f, 28f).let { it.second - it.first }, 0.001f)
    }

    @Test fun `track keeps the margin from the corners on short bars`() {
        assertSpan(28f to 172f, trackSpan(200f, 28f))
    }

    @Test fun `bar too short for both margins gets no track`() {
        val (top, bottom) = trackSpan(40f, 28f)
        assertEquals(top, bottom, 0.001f)
        assertSpan(0f to 0f, trackSpan(0f, 28f))
    }
}
