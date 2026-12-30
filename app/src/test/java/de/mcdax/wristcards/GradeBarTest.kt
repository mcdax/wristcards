package de.mcdax.wristcards

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.roundToIntRect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

/** The rating bar's geometry in dp: ring segments on round displays, a row at the bottom edge on others. */
class GradeBarTest {
    private val roundSizes = listOf(192f, 227f, 260f)
    private val flatSizes = listOf(180f to 180f, 201f to 238f, 227f to 227f)
    private val heights = listOf(20, 24, AppSettings().gradeBarHeight, 35, 46)

    private val extras = listOf(0, 1, 12, GRADE_TAP_EXTRAS.last)

    private fun bar(width: Float, height: Float, round: Boolean, count: Int, thickness: Int, extra: Int = 0) =
        GradeBarGeometry(width, height, round, count, thickness.toFloat(), extra.toFloat(), GRADE_NODE_DEPTH)

    /** Every bar worth checking. */
    private fun bars(extra: Int = 0) = (1..4).flatMap { count ->
        heights.flatMap { h ->
            roundSizes.map { bar(it, it, true, count, h, extra) } + flatSizes.map { (w, ht) -> bar(w, ht, false, count, h, extra) }
        }
    }

    private val GradeBarGeometry.name get() = "$width x $height round=$round count=$count thickness=$thickness"

    /** Point at [angle] degrees from the lowest point (negative = left), [fromEdge] dp inside the round edge. */
    private fun GradeBarGeometry.at(angle: Float, fromEdge: Float): Offset {
        val a = Math.toRadians(angle.toDouble())
        val r = width / 2 - fromEdge
        return Offset(width / 2 + r * sin(a).toFloat(), height / 2 + r * cos(a).toFloat())
    }

    private fun GradeBarGeometry.hit(p: Offset) = hit(p.x, p.y)

    @Test fun `round buttons are equal pieces of the arc that touch each other`() {
        val bar = bar(227f, 227f, true, 4, 35)
        assertEquals(-62f, bar.startAngle(0), 0.001f)
        assertEquals(62f, bar.endAngle(3), 0.001f)
        for (i in 0..3) assertEquals(31f, bar.endAngle(i) - bar.startAngle(i), 0.001f)
        for (i in 0..2) assertEquals(bar.endAngle(i), bar.startAngle(i + 1), 0.001f)
    }

    @Test fun `the set height is measured from the edge of the display`() {
        for (size in roundSizes) for (h in heights) {
            val bar = bar(size, size, true, 4, h)
            assertEquals(size / 2 - h, bar.inner, 0.001f)
            assertEquals("no gap to the edge", size / 2, bar.outer, 0.001f)
        }
    }

    @Test fun `labels keep a distance to the round edge although the buttons reach it`() {
        val bar = bar(227f, 227f, true, 4, 35)
        val dot = { fromEdge: Float -> Rect(Offset(113.5f + 20f, 0f), Size(0.1f, 0.1f)).let { box ->
            val r = 113.5f - fromEdge
            box.translate(0f, 113.5f + sqrt(r * r - 20f * 20f))
        } }
        assertTrue(bar.holds(2, dot(2f), 0f))
        assertFalse(bar.holds(2, dot(1f), 0f))
    }

    @Test fun `a tap in the middle of a button hits it`() {
        for (bar in bars()) for (i in 0 until bar.count) assertEquals(bar.name, i, bar.hit(bar.centre(i)))
    }

    @Test fun `along the round bar every tap hits exactly one button, in order from the left`() {
        for (bar in bars(extra = GRADE_TAP_EXTRAS.last).filter { it.round }) for (fromEdge in listOf(0f, 12f, 19f, bar.thickness + 23f)) {
            var last = 0
            var angle = -61.9f
            while (angle < 62f) {
                val hit = bar.hit(bar.at(angle, fromEdge))
                assertTrue("${bar.name} at $angle: $hit", hit == last || hit == last + 1)
                last = hit!!
                angle += 0.1f
            }
            assertEquals(bar.name, bar.count - 1, last)
        }
    }

    @Test fun `along the straight bar every tap hits exactly one button, edge to edge`() {
        for (bar in bars().filter { !it.round }) {
            var last = 0
            for (x in 0..bar.width.toInt()) {
                val hit = bar.hit(x.toFloat(), bar.height - 1)
                assertTrue("${bar.name} at $x: $hit", hit == last || hit == last + 1)
                last = hit!!
            }
            assertEquals(bar.count - 1, last)
        }
    }

    @Test fun `taps reach as far beyond the drawn bar as set, and no further`() {
        for (extra in extras) for (bar in bars(extra)) {
            val end = bar.thickness + extra
            val inside = if (bar.round) bar.at(5f, end - 0.5f) else Offset(5f, bar.height - end + 0.5f)
            val beyond = if (bar.round) bar.at(5f, end + 0.5f) else Offset(5f, bar.height - end - 0.5f)
            assertTrue(bar.name, bar.hit(inside) != null)
            assertNull(bar.name, bar.hit(beyond))
        }
    }

    @Test fun `on round displays the tap area also grows beyond both ends of the arc`() {
        for (extra in extras) for (bar in bars(extra).filter { it.round }) for (fromEdge in listOf(1f, bar.thickness - 0.5f, bar.thickness + extra - 0.5f)) {
            val r = bar.width / 2 - fromEdge
            // So close to the center everything at this depth is within the tap area.
            if (r <= extra + 0.3f) continue
            // As many dp at every depth: the limit runs parallel to the end of the bar.
            fun angle(beyond: Float) = 62f + Math.toDegrees(asin(beyond / r.toDouble())).toFloat()
            for ((side, button) in listOf(-1 to 0, 1 to bar.count - 1)) {
                val name = "${bar.name} extra=$extra side=$side fromEdge=$fromEdge"
                val inside = bar.at(side * angle(extra - 0.3f), fromEdge)
                assertEquals(name, button, bar.hit(inside))
                assertNull(name, bar.hit(bar.at(side * angle(extra + 0.3f), fromEdge)))
                if (extra > 0) assertTrue(name, !bar.drawnAt(inside.x, inside.y))
            }
        }
    }

    /** The drawn bar takes a tap before the card, the room above it only a tap nothing on the card took. */
    @Test fun `only the drawn bar takes taps before the card does`() {
        for (bar in bars(extra = GRADE_TAP_EXTRAS.last)) {
            fun point(fromEdge: Float) = if (bar.round) bar.at(5f, fromEdge) else Offset(5f, bar.height - fromEdge)
            for (fromEdge in listOf(0.5f, 12f, bar.thickness - 0.5f)) {
                val p = point(fromEdge)
                assertTrue("${bar.name} $fromEdge", bar.hit(p) != null && bar.drawnAt(p.x, p.y))
            }
            for (fromEdge in listOf(bar.thickness + 0.5f, bar.thickness + 23.5f)) {
                val p = point(fromEdge)
                assertTrue("${bar.name} $fromEdge", bar.hit(p) != null && !bar.drawnAt(p.x, p.y))
            }
            for (i in 0 until bar.count) bar.centre(i).let { assertTrue(bar.name, bar.drawnAt(it.x, it.y)) }
        }
        // The arc's inner edge is meant, not a height: next to its upper ends the same height is card in the middle.
        val bar = bar(192f, 192f, true, 4, 24)
        val end = bar.at(60f, 12f)
        assertTrue(bar.drawnAt(end.x, end.y))
        assertTrue(!bar.drawnAt(96f, end.y))
    }

    @Test fun `the inner corners at both ends of the arc are rounded, the ones at the rim are not`() {
        for (bar in bars().filter { it.round }) for (side in listOf(-1, 1)) {
            val end = { fromEdge: Float, beforeEnd: Float ->
                val r = bar.width / 2 - fromEdge
                bar.at(side * (62f - Math.toDegrees(asin(beforeEnd / r.toDouble())).toFloat()), fromEdge)
            }
            fun drawn(p: Offset) = bar.drawnAt(p.x, p.y)
            val corner = bar.thickness / 3
            val name = "${bar.name} side=$side"
            assertFalse(name, drawn(end(bar.thickness - 0.5f, 0.5f)))
            // On the diagonal the rounding leaves out (1 - 1 / sqrt(2)) of its radius to each side, about 0.29.
            assertFalse(name, drawn(end(bar.thickness - corner * 0.2f, corner * 0.2f)))
            assertTrue(name, drawn(end(bar.thickness - corner * 0.45f, corner * 0.45f)))
            // It ends one radius away along both edges.
            assertTrue(name, drawn(end(bar.thickness - corner * 1.1f, 0.1f)))
            assertTrue(name, drawn(end(bar.thickness - 0.1f, corner * 1.5f)))
            assertTrue(name, drawn(end(0.5f, 0.5f)))
            // Taps there still rate, once nothing on the card took them.
            assertEquals(name, if (side < 0) 0 else bar.count - 1, bar.hit(end(bar.thickness - 0.5f, 0.5f)))
        }
    }

    @Test fun `a label does not reach into a rounded corner`() {
        val bar = bar(192f, 192f, true, 4, 46)
        fun holds(fromEdge: Float) = bar.holds(3, Rect(bar.at(58f, fromEdge), 0.5f), 0f)
        assertTrue(holds(20f))
        assertFalse(holds(43f))
    }

    @Test fun `the card beside and above the arc takes its own taps`() {
        for (bar in bars().filter { it.round }) {
            assertNull(bar.hit(bar.at(-63f, 10f)))
            assertNull(bar.hit(bar.at(63f, 10f)))
            assertNull(bar.hit(bar.width / 2, bar.height / 2))
            assertNull(bar.hit(bar.width / 2, 5f))
        }
    }

    @Test fun `without buttons nothing takes taps`() {
        assertNull(bar(192f, 192f, true, 0, 35).hit(96f, 190f))
        assertNull(bar(192f, 192f, false, 0, 35).hit(96f, 190f))
    }

    /** What a tap on the button's node hits: uiautomator, screen readers and ci/screens.py tap its middle. */
    @Test fun `tapping the middle of the described bounds hits the button`() {
        for (bar in bars()) for (i in 0 until bar.count) {
            val node = bar.nodeBounds(i)
            assertTrue(node.left >= 0 && node.right <= bar.width + 0.01f && node.bottom <= bar.height + 0.01f)
            assertEquals(bar.name, i, bar.hit(node.center))
            // ci/screens.py taps the middle of a node down to this height.
            assertTrue(bar.name, node.center.y <= bar.height * 0.95f)
        }
    }

    @Test fun `a larger tap area does not change what screen readers get`() {
        for ((plain, larger) in bars().zip(bars(extra = GRADE_TAP_EXTRAS.last))) for (i in 0 until plain.count) {
            assertEquals(plain.name, plain.nodeBounds(i), larger.nodeBounds(i))
        }
    }

    /** Also in whole pixels, as the nodes are placed: a tap on the middle of one must never rate with its neighbour. */
    @Test fun `the described bounds do not overlap and have their middle in their own drawn button`() {
        for (size in listOf(192f, 227f)) for (h in heights) for (count in 1..4) for (round in listOf(true, false)) for (density in listOf(1f, 1.5f, 2f)) {
            val bar = GradeBarGeometry(size * density, size * density, round, count, h * density, 0f, GRADE_NODE_DEPTH * density)
            val nodes = (0 until count).map { bar.nodeBounds(it).roundToIntRect() }
            nodes.forEachIndexed { i, node ->
                val name = "${bar.name} button $i: $node"
                assertEquals(name, i, bar.hit(node.exactCenter()))
                assertTrue(name, bar.drawnAt(node.exactCenter().x, node.exactCenter().y))
                assertTrue(name, node.width >= 32 * density && node.height >= minOf(45f, h * 1.9f - 1) * density)
                for (other in nodes.drop(i + 1)) assertTrue("$name, $other", !node.overlaps(other))
            }
        }
    }

    private fun IntRect.exactCenter() = Offset((left + right) / 2f, (top + bottom) / 2f)

    /** Word and interval in a bold and a normal face about [em] of the font size wide per letter. */
    private fun label(word: String, fontScale: Float, em: Float = 0.6f) =
        listOf(Size(word.length * em * 13f * fontScale, 13f * fontScale), Size(4 * 0.55f * 11f * fontScale, 11f * fontScale))

    @Test fun `labels stay inside their button at every size, count and font size`() {
        // On a ring only symbols stand upright (the words are bent, see below), so its thinnest bars need no room for words.
        for (bar in bars().filter { !it.bendsLabels || it.thickness >= 24 }) for (fontScale in listOf(1f, 1.3f)) for (word in words) {
            for (i in 0 until bar.count) {
                val lines = label(word, fontScale)
                val scale = bar.labelScale(i, lines, 1.5f)
                assertTrue("${bar.name} $word", scale > 0.2f)
                for (box in bar.labelBoxes(i, lines, scale)) assertTrue("${bar.name} $word", bar.holds(i, box, 1.4f))
            }
        }
    }

    private val words = listOf("Easy", "Again", "Schwer", "Повторить")

    @Test fun `bent labels stay inside their button at every size, count and font size`() {
        for (bar in bars().filter { it.bendsLabels }) for (fontScale in listOf(1f, 1.3f)) for (word in words) for (i in 0 until bar.count) {
            val lines = label(word, fontScale)
            val scale = bar.arcLabelScale(i, lines, 1.5f)
            assertTrue("${bar.name} $word", scale > 0.2f)
            for ((arc, line) in bar.arcLines(i, lines, scale).zip(lines)) {
                val reach = Math.toDegrees((line.width * scale / 2 / arc.middle).toDouble()).toFloat()
                for (r in listOf(arc.top, arc.bottom)) for (turn in listOf(-reach, 0f, reach)) {
                    val p = bar.at(arc.angle + turn, bar.width / 2 - r)
                    assertTrue("${bar.name} $word", bar.drawnAt(p.x, p.y))
                    assertEquals("${bar.name} $word", i, bar.hit(p))
                    assertTrue("${bar.name} $word", r <= bar.width / 2 * GRADE_CONTENT_REACH)
                }
            }
        }
    }

    // On the thickest bar of a small watch the outer words lose a little to the rounded ends, the inner ones gain more.
    @Test fun `the smallest label of a bar does not shrink by being bent`() {
        for (size in roundSizes) for (h in heights) for (word in words) {
            val bar = bar(size, size, true, 4, h)
            val lines = label(word, 1f)
            val upright = (0..3).minOf { bar.labelScale(it, lines, 1.5f) }
            val bent = (0..3).minOf { bar.arcLabelScale(it, lines, 1.5f) }
            assertTrue("${bar.name} $word: $bent < $upright", bent >= upright - 0.011f)
        }
    }

    @Test fun `only the ring of a round display bends its labels`() {
        assertTrue(bar(192f, 192f, true, 4, 35).bendsLabels)
        assertTrue(!bar(180f, 180f, false, 4, 35).bendsLabels)
    }

    @Test fun `a label is split into letters, accents stay with theirs`() {
        assertEquals(listOf(0..0, 1..1, 2..2), letters("<1m"))
        assertEquals(listOf(0..0, 1..2, 3..3), letters("be\u0301a"))
        assertEquals(emptyList<IntRange>(), letters(""))
    }

    @Test fun `labels are readable at the default height`() {
        for (size in roundSizes) for (i in 0..3) {
            val scale = bar(size, size, true, 4, AppSettings().gradeBarHeight).arcLabelScale(i, label("Again", 1f), 1.5f)
            assertTrue("$size button $i: ${13 * scale}", 13 * scale >= 8f)
        }
    }

    @Test fun `a label across the arc's inner edge or a button's side does not count as inside`() {
        val bar = bar(192f, 192f, true, 4, 35)
        val c = bar.centre(1)
        assertTrue(bar.holds(1, Rect(c, 5f), 1f))
        // Its lower corners are in the ring, the middle of its upper side is not.
        assertTrue(!bar.holds(1, Rect(c.x - 5, c.y - 25, c.x + 5, c.y + 5), 1f))
        assertTrue(!bar.holds(1, Rect(c, 5f).translate(Offset(20f, 0f)), 1f))
        assertTrue(!bar.holds(2, Rect(c, 5f), 1f))
    }

    @Test fun `labels keep to similar sizes`() {
        assertEquals(listOf(0.5f, 0.625f, 0.55f), evenScales(listOf(0.5f, 1f, 0.55f)))
        assertEquals(emptyList<Float>(), evenScales(emptyList()))
    }

    @Test fun `the card keeps free what the bar takes`() {
        for (size in roundSizes) for (h in heights) {
            val spec = GradeBarSpec(4, h, round = true)
            val bar = bar(size, size, true, 4, h)
            // Highest point of the arc: the inner corner of its ends.
            val corner = bar.at(62f, h.toFloat())
            assertEquals(size - corner.y, gradeBarTop(size.toInt(), spec), 0.6f)
            assertEquals(bar.inner, hypot(corner.x - size / 2, corner.y - size / 2), 0.01f)
        }
        assertEquals(35f, gradeBarTop(201, GradeBarSpec(4, 35, round = false)), 0f)
        assertTrue(gradeBarTop(192, GradeBarSpec(4, 24, true)) < gradeBarTop(192, GradeBarSpec(4, 46, true)))
        assertEquals(0f, gradeBarTop(192, GradeBarSpec(0, 46, true)), 0f)
        assertEquals(0f, gradeBarTop(192, GradeBarSpec(0, 46, false)), 0f)
    }

    private fun touch(bar: GradeBarGeometry, down: Offset) =
        GradeTouch(bar, bar.hit(down)!!, down, Density(1f), slop = 8f)

    @Test fun `a finger may move on its button and in the room around it`() {
        val bar = bar(227f, 227f, true, 4, 30, extra = 14)
        val down = bar.at(15f, 15f)
        val touch = touch(bar, down)
        assertEquals(2, touch.index)
        for (angle in listOf(1f, 15f, 30f)) for (fromEdge in listOf(1f, 15f, 29f, 31f, 43f)) {
            assertTrue("$angle degrees, $fromEdge dp", touch.staysOn(bar.at(angle, fromEdge) - down))
        }
    }

    @Test fun `a finger that leaves its button is no tap, also not on the next one`() {
        val bar = bar(227f, 227f, true, 4, 30, extra = 14)
        val down = bar.at(15f, 15f)
        val touch = touch(bar, down)
        for (to in listOf(bar.at(-2f, 15f), bar.at(33f, 15f), bar.at(15f, 46f), bar.at(-2f, 40f))) {
            assertFalse("$to", touch.staysOn(to - down))
        }
        // However close: the next button never counts as this one.
        val edge = bar.at(0.5f, 15f)
        assertFalse(touch(bar, edge).staysOn(bar.at(-0.5f, 15f) - edge))
    }

    @Test fun `a tap at the edge may slip out a little`() {
        val bar = bar(227f, 227f, true, 4, 30, extra = 14)
        val down = bar.at(15f, 42f)
        val touch = touch(bar, down)
        assertTrue(touch.staysOn(bar.at(15f, 48f) - down))
        assertFalse(touch.staysOn(bar.at(15f, 52f) - down))
    }

    @Test fun `a swipe on a wide button is no tap`() {
        val bar = bar(227f, 227f, false, 1, 30, extra = 14)
        val left = touch(bar, Offset(200f, 215f))
        assertTrue(left.staysOn(Offset(-Gestures.LEFT_SWIPE_DP.toFloat(), 0f)))
        assertFalse(left.staysOn(Offset(-Gestures.LEFT_SWIPE_DP - 1f, 0f)))
        val right = touch(bar, Offset(20f, 215f))
        assertTrue(right.staysOn(Offset(Gestures.RIGHT_SWIPE_DP.toFloat(), 0f)))
        assertFalse(right.staysOn(Offset(Gestures.RIGHT_SWIPE_DP + 1f, 0f)))
    }
}
