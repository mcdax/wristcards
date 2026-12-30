package de.mcdax.wristcards

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.roundToIntRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** The round rating buttons: every combination of size, distance to the edge, tap area and number, on every kind of display. */
class RoundButtonsTest {
    private val displays = listOf(192, 204, 213, 225, 227, 240).map { GradeDisplay(it, it, round = true) } +
        listOf(180 to 180, 192 to 192, 201 to 238, 227 to 227, 240 to 240).map { (w, h) -> GradeDisplay(w, h, round = false) }

    private fun RoundButtonsSpec.on(d: GradeDisplay, density: Float = 1f) =
        geometry(Density(density), d.width * density, d.height * density)

    /** Everything that can be set with [count] buttons, as it ends up on this display, each result once. */
    private fun GradeDisplay.all(count: Int, tapExtra: Int = 0) = ROUND_BUTTON_SIZES.flatMap { size ->
        ROUND_BUTTON_DISTANCES.map { distance -> fitRoundButtons(count, size, distance, tapExtra) }
    }.distinct()

    private fun each(tapExtra: Int = 0, check: (GradeDisplay, RoundButtonsSpec, RoundButtonsGeometry) -> Unit) {
        for (d in displays) for (count in 1..4) for (spec in d.all(count, tapExtra)) check(d, spec, spec.on(d))
    }

    /** A few of them for checks that look at many points. */
    private fun some(tapExtra: Int, check: (GradeDisplay, RoundButtonsSpec, RoundButtonsGeometry) -> Unit) {
        for (d in displays) for (count in 1..4) for (size in listOf(28, 40, 60)) for (distance in listOf(0, 4, GRADE_TAP_EXTRAS.last)) {
            val spec = d.fitRoundButtons(count, size, distance, tapExtra)
            check(d, spec, spec.on(d))
        }
    }

    private fun RoundButtonsGeometry.centres() = List(count) { centre(it) }

    private fun GradeDisplay.contains(p: Offset, slack: Float = 0f) =
        if (round) (p - Offset(width / 2f, height / 2f)).getDistance() <= width / 2f * GRADE_CONTENT_REACH + slack
        else p.x >= -slack && p.y >= -slack && p.x <= width + slack && p.y <= height + slack

    @Test fun `at every setting the buttons are whole on the display and apart from each other`() = each { d, spec, buttons ->
        val centres = buttons.centres()
        val r = spec.size / 2f
        centres.forEachIndexed { i, c ->
            val name = "$d $spec button $i at $c"
            if (d.round) {
                assertTrue(name, (c - Offset(d.width / 2f, d.height / 2f)).getDistance() + r <= d.width / 2f + 0.01f)
            } else {
                assertTrue(name, c.x - r >= -0.02f && c.x + r <= d.width + 0.02f && c.y + r <= d.height + 0.01f)
            }
            for (other in centres.drop(i + 1)) assertTrue("$name, $other", (other - c).getDistance() >= spec.size + 3.9f)
        }
        assertEquals("$d $spec", spec.count, centres.size)
    }

    @Test fun `they go from left to right, symmetrically, the outer ones higher on round displays`() = each { d, spec, buttons ->
        val c = buttons.centres()
        for (i in 0 until spec.count) {
            assertEquals("$d $spec", d.width - c[i].x, c[spec.count - 1 - i].x, 0.01f)
            assertEquals("$d $spec", c[i].y, c[spec.count - 1 - i].y, 0.01f)
        }
        for ((a, b) in c.zipWithNext()) assertTrue("$d $spec", a.x < b.x)
        // From the middle outwards.
        for ((a, b) in c.drop(spec.count / 2).zipWithNext()) assertTrue("$d $spec", if (d.round) b.y < a.y - 1 else b.y == a.y)
    }

    @Test fun `the card's text and the controls of the settings keep the upper half`() = each { d, spec, buttons ->
        val top = d.height - (buttons.centres().minOf { it.y } - spec.size / 2f)
        assertEquals("$d $spec", top, spec.top(d.width, d.height), 0.01f)
        assertTrue("$d $spec: $top", top <= d.height / 2f - 4)
    }

    @Test fun `every step of size and distance within its range shows`() {
        for (d in displays) for (count in 1..4) {
            val sizes = d.roundButtonSizes(count)
            assertEquals("$d $count", 28, sizes.first)
            assertTrue("$d $count: $sizes", sizes.last >= 40)
            for (size in sizes) {
                val distances = d.roundButtonDistances(count, size)
                assertEquals("$d $count $size", 0, distances.first)
                val specs = distances.map { d.fitRoundButtons(count, size, it, 0) }
                assertEquals("$d $count", distances.map { size to it }, specs.map { it.size to it.distance })
                specs.map { it.top(d.width, d.height) }.zipWithNext { a, b -> assertTrue("$d $count $size", b > a) }
            }
        }
    }

    @Test fun `every button is as far from the edge as set, on round displays the outer ones too`() = each { d, spec, buttons ->
        for (c in buttons.centres()) {
            val toEdge = if (d.round) d.width / 2f - (c - Offset(d.width / 2f, d.height / 2f)).getDistance() else d.height - c.y
            assertEquals("$d $spec at $c", spec.distance + spec.size / 2f, toEdge, 0.01f)
        }
    }

    @Test fun `what does not fit becomes the largest that fits`() {
        val d = GradeDisplay(192, 192, round = true)
        val four = d.fitRoundButtons(4, 60, 40, 4)
        assertEquals(d.roundButtonSizes(4).last, four.size)
        assertEquals(d.roundButtonDistances(4, four.size).last, four.distance)
        assertTrue("$four", four.size in 40..59 && four.distance < 24)
        // One button alone has room for the largest.
        assertEquals(60, d.fitRoundButtons(1, 60, 2, 4).size)
        // Not a watch anyone wears, but nothing may break on it either.
        val tiny = GradeDisplay(100, 100, round = true).fitRoundButtons(4, 40, 6, 0)
        assertTrue("$tiny", tiny.size in 1..31)
    }

    @Test fun `the defaults fit everywhere with four buttons and give Wear's 48 dp to touch`() {
        val s = AppSettings(gradeStyle = GradeStyle.ROUND)
        for (d in displays) {
            val spec = s.gradeSpec(d)
            assertEquals(RoundButtonsSpec(4, 40, 4, d.round, 4), spec)
            assertTrue("$d: ${spec.top(d.width, d.height)}", spec.top(d.width, d.height) <= 74)
        }
        assertEquals(48, s.roundButtonSize + 2 * s.roundButtonTapExtra)
    }

    /** Points all over the lower two thirds of the display, closer together than the gaps are wide. */
    @Test fun `taps on a button and in the room around it go to the nearest one, all others to none`() {
        for (extra in listOf(0, 4, GRADE_TAP_EXTRAS.last)) some(extra) { d, spec, buttons ->
            val centres = buttons.centres()
            for (ix in 0..d.width step 2) for (iy in d.height / 3..d.height step 2) {
                val p = Offset(ix + 0.25f, iy + 0.25f)
                val distances = centres.map { (it - p).getDistance() }
                val on = distances.indexOfFirst { it <= spec.size / 2f }
                val near = distances.indices.filter { distances[it] <= spec.size / 2f + extra }
                val hit = buttons.hit(p.x, p.y)
                val name = "$d $spec at $p"
                val inside = if (d.round) (p - Offset(d.width / 2f, d.height / 2f)).getDistance() <= d.width / 2f else p.x <= d.width && p.y <= d.height
                if (!inside) {
                    assertNull(name, hit)
                } else {
                    // On the button as drawn: always that one, however large the room around the others is.
                    if (on >= 0) assertEquals(name, on, hit)
                    assertEquals(name, on >= 0, buttons.drawnAt(p.x, p.y))
                    if (near.isEmpty()) assertNull(name, hit) else assertEquals(name, distances.min(), distances[hit!!], 0.001f)
                }
            }
        }
    }

    @Test fun `every button takes the taps on its whole outline at every setting`() = each(tapExtra = GRADE_TAP_EXTRAS.last) { d, spec, buttons ->
        for (i in 0 until spec.count) for (angle in 0 until 360 step 15) {
            val a = Math.toRadians(angle.toDouble())
            val p = buttons.centre(i) + Offset(cos(a).toFloat(), sin(a).toFloat()) * (spec.size / 2f - 0.1f)
            assertEquals("$d $spec button $i at $angle°", i, buttons.hit(p.x, p.y))
            assertTrue("$d $spec button $i at $angle°", buttons.drawnAt(p.x, p.y))
        }
    }

    /** What the tap area page draws is what hit() does: just inside the outline it is this button, just outside not. */
    @Test fun `the tap area is drawn exactly as it is used`() {
        for (extra in listOf(1, 4, 12, GRADE_TAP_EXTRAS.last)) some(extra) { d, spec, buttons ->
            for (i in 0 until spec.count) for (angle in 0 until 360 step 3) {
                val name = "$d $spec button $i at $angle°"
                val a = Math.toRadians(angle.toDouble())
                val direction = Offset(cos(a).toFloat(), sin(a).toFloat())
                val reach = buttons.tapReach(i, angle.toFloat(), inset = 0f)
                assertTrue(name, reach >= spec.size / 2f - 0.01f && reach <= spec.size / 2f + extra + 0.01f)
                val inside = buttons.centre(i) + direction * (reach - 0.05f)
                // A button at the edge reaches past GRADE_CONTENT_REACH, up to the edge itself.
                assertTrue(name, d.contains(inside, slack = d.width / 2f * (1 - GRADE_CONTENT_REACH)))
                assertEquals(name, i, buttons.hit(inside.x, inside.y))
                val outside = buttons.centre(i) + direction * (reach + 0.05f)
                // At the edge there is nothing left to tap; the outline ends just inside it to stay visible.
                if (d.contains(outside)) assertTrue(name, buttons.hit(outside.x, outside.y) != i)
            }
        }
    }

    /** In whole pixels, as the nodes are placed. */
    @Test fun `the described bounds do not overlap and have their middle in their own drawn button`() {
        for (density in listOf(1f, 1.5f, 2f)) for (d in displays) for (count in 1..4) for (spec in d.all(count)) {
            val buttons = spec.on(d, density)
            val nodes = (0 until count).map { buttons.nodeBounds(it).roundToIntRect() }
            nodes.forEachIndexed { i, node ->
                val name = "$d $spec density $density button $i: $node"
                val middle = Offset((node.left + node.right) / 2f, (node.top + node.bottom) / 2f)
                assertEquals(name, i, buttons.hit(middle.x, middle.y))
                assertTrue(name, buttons.drawnAt(middle.x, middle.y))
                // Half a pixel, because 213 dp at 1.5 are not whole pixels.
                assertTrue(name, node.left >= 0 && node.right <= d.width * density + 0.5f && node.bottom <= d.height * density + 0.5f)
                assertTrue(name, node.width >= 26 * density && node.height >= 34 * density)
                // ci/screens.py taps the middle of a node down to this height.
                assertTrue(name, middle.y <= d.height * density * 0.95f)
                for (other in nodes.drop(i + 1)) assertFalse("$name, $other", node.overlaps(other))
            }
        }
    }

    @Test fun `a larger tap area does not change what screen readers get`() = some(GRADE_TAP_EXTRAS.last) { d, spec, larger ->
        val plain = spec.copy(tapExtra = 0).on(d)
        for (i in 0 until spec.count) assertEquals(plain.nodeBounds(i), larger.nodeBounds(i))
    }

    /** Word and interval as in GradeBarTest. */
    private fun label(word: String, fontScale: Float) =
        listOf(Size(word.length * 0.6f * 13f * fontScale, 13f * fontScale), Size(4 * 0.55f * 11f * fontScale, 11f * fontScale))

    @Test fun `labels stay inside their button at every size, count and font size`() = some(0) { d, spec, buttons ->
        for (fontScale in listOf(1f, 1.3f)) for (word in listOf("Easy", "Again", "Schwer", "Повторить")) for (i in 0 until spec.count) {
            val name = "$d $spec $word"
            val scale = buttons.labelScale(i, label(word, fontScale), 1.5f)
            assertTrue(name, scale > 0.2f)
            for (box in buttons.labelBoxes(i, label(word, fontScale), scale)) {
                assertTrue(name, buttons.holds(i, box, 1.4f))
                for (corner in listOf(box.topLeft, box.topRight, box.bottomLeft, box.bottomRight)) {
                    assertTrue(name, (corner - buttons.centre(i)).getDistance() <= spec.size / 2f)
                }
            }
        }
    }

    @Test fun `labels are readable at the default size`() {
        for (d in displays) {
            val scale = AppSettings().fittedRoundButtons(d).on(d).labelScale(0, label("Again", 1f), 1.5f)
            assertTrue("$d: ${13 * scale}", 13 * scale >= 9f)
        }
    }

    @Test fun `without buttons nothing is drawn, kept free or tapped`() {
        for (d in displays) {
            val spec = d.fitRoundButtons(0, 40, 6, 24)
            assertEquals(0f, spec.top(d.width, d.height), 0f)
            assertNull(spec.on(d).hit(d.width / 2f, d.height - 20f))
        }
    }

    @Test fun `the style decides which of the two is shown, each with its own values`() {
        val d = GradeDisplay(192, 192, round = true)
        val s = AppSettings(gradeBarHeight = 30, gradeTapExtra = 9, roundButtonSize = 36, roundButtonDistance = 3, roundButtonTapExtra = 7)
        assertEquals(GradeBarSpec(4, 30, true, 9), s.gradeSpec(d))
        assertEquals(RoundButtonsSpec(4, 36, 3, true, 7), s.copy(gradeStyle = GradeStyle.ROUND).gradeSpec(d))
        assertEquals(gradeBarTop(192, GradeBarSpec(4, 30, true)), s.gradeSpec(d).top(192, 192), 0f)
    }
}
