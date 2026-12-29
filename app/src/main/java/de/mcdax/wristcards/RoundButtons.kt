package de.mcdax.wristcards

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// The rating buttons as separate circles, the other choice beside the bar along the edge (GradeBar.kt).

/** Gap between two round buttons, in dp. Two alone have room for more. */
private fun roundButtonGap(count: Int) = if (count == 2) 12f else 4f

/** The buttons stay this many dp below the middle of the display: above it is the card's text, in the settings the controls. */
private const val ROUND_BUTTON_HEADROOM = 4f

/** A display in dp. */
internal data class GradeDisplay(val width: Int, val height: Int, val round: Boolean)

/**
 * Middles of [count] round buttons, from left to right. All lengths share one unit (pixels when drawing, dp in tests).
 * Each of them is [distance] away from the edge: on a round display they lie on an arc along it, the outer ones higher,
 * on other displays in a straight row above the bottom edge.
 */
internal fun roundButtonCentres(
    count: Int, size: Float, distance: Float, gap: Float, width: Float, height: Float, round: Boolean,
): List<Offset> {
    val pitch = size + gap
    if (!round) return List(count) { Offset(width / 2 + (it - (count - 1) / 2f) * pitch, height - distance - size / 2) }
    val reach = minOf(width, height) / 2 - distance - size / 2
    // The angle at which two neighbours are a button and a gap apart. An arc too small for that spreads them so far that
    // they end up at the display's half height or above, which fitRoundButtons never lets through.
    val step = 2 * asin(pitch / (2 * reach.coerceAtLeast(pitch / 2)))
    return List(count) {
        val angle = (it - (count - 1) / 2f) * step
        Offset(width / 2 + reach * sin(angle), height / 2 + reach * cos(angle))
    }
}

private fun centresInDp(count: Int, size: Int, distance: Int, width: Int, height: Int, round: Boolean) = roundButtonCentres(
    count, size.toFloat(), distance.toFloat(), roundButtonGap(count), width.toFloat(), height.toFloat(), round,
)

/** Whether the buttons are whole on the display and clear of its upper half. */
private fun GradeDisplay.fits(count: Int, size: Int, distance: Int): Boolean {
    val centres = centresInDp(count, size, distance, width, height, round)
    return centres.all {
        it.y - size / 2f >= height / 2f + ROUND_BUTTON_HEADROOM && (round || it.x - size / 2f >= -0.01f)
    }
}

/** The sizes of [ROUND_BUTTON_SIZES] at which [count] buttons fit on this display; smaller ones only if none of them does. */
internal fun GradeDisplay.roundButtonSizes(count: Int): IntRange {
    val largest = (ROUND_BUTTON_SIZES.last downTo 1).firstOrNull { fits(count, it, ROUND_BUTTON_DISTANCES.first) } ?: 1
    return minOf(ROUND_BUTTON_SIZES.first, largest)..largest
}

/** How far from the edge [count] buttons of this [size] can be on this display, within [ROUND_BUTTON_DISTANCES]. */
internal fun GradeDisplay.roundButtonDistances(count: Int, size: Int): IntRange =
    ROUND_BUTTON_DISTANCES.first..(ROUND_BUTTON_DISTANCES.takeWhile { fits(count, size, it) }.lastOrNull() ?: ROUND_BUTTON_DISTANCES.first)

/**
 * The only place that decides what of the settings fits: a [size] too large for this display and [count] becomes the
 * largest that fits, then a [distance] too large for that size the largest that fits. The size goes first, so each step
 * of its setting shows. What is stored stays as it is, for another number of buttons.
 */
internal fun GradeDisplay.fitRoundButtons(count: Int, size: Int, distance: Int, tapExtra: Int): RoundButtonsSpec {
    val fitted = size.coerceIn(roundButtonSizes(count))
    return RoundButtonsSpec(count, fitted, distance.coerceIn(roundButtonDistances(count, fitted)), round, tapExtra)
}

/** The round buttons as set, as far as they fit on [display]. */
internal fun AppSettings.fittedRoundButtons(display: GradeDisplay) =
    display.fitRoundButtons(gradeButtons.size, roundButtonSize, roundButtonDistance, roundButtonTapExtra)

/**
 * Round rating buttons that fit on the display ([fitRoundButtons]): [count] circles [size] dp wide, [distance] dp
 * away from the edge. [tapExtra] dp around each of them take taps too, up to the middle between two buttons.
 */
internal data class RoundButtonsSpec(
    override val count: Int, val size: Int, val distance: Int, override val round: Boolean, val tapExtra: Int,
) : GradeSpec {
    override fun geometry(density: Density, width: Float, height: Float) = with(density) {
        RoundButtonsGeometry(
            width, height, round, count, size.dp.toPx(), distance.dp.toPx(), tapExtra.dp.toPx(),
            gap = roundButtonGap(count).dp.toPx(), minNodeSize = GRADE_NODE_DEPTH.dp.toPx(),
        )
    }

    private fun tops(width: Int, height: Int) = centresInDp(count, size, distance, width, height, round).map { height - it.y + size / 2f }

    override fun top(width: Int, height: Int) = tops(width, height).maxOrNull() ?: 0f
}

/** Where the round buttons are ([roundButtonCentres]) and which taps belong to them. All lengths share one unit. */
internal class RoundButtonsGeometry(
    val width: Float,
    val height: Float,
    val round: Boolean,
    override val count: Int,
    val size: Float,
    val distance: Float,
    val tapExtra: Float,
    gap: Float,
    minNodeSize: Float,
) : GradeGeometry() {
    private val centres = roundButtonCentres(count, size, distance, gap, width, height, round)
    private val middle = Offset(width / 2, height / 2)
    private val radius = minOf(width, height) / 2
    private val nodeSize = maxOf(size, minNodeSize)

    private fun nearest(p: Offset): Int? = centres.indices.minByOrNull { (centres[it] - p).getDistance() }

    /**
     * The nearest button, if the tap is on it or in the room around it. The buttons are equally large and apart from
     * each other, so a tap on one of them is always nearest to that one, and two neighbours share the room between them.
     */
    override fun hit(x: Float, y: Float): Int? {
        val p = Offset(x, y)
        val onDisplay = if (round) (p - middle).getDistance() <= radius else x in 0f..width && y in 0f..height
        return nearest(p)?.takeIf { onDisplay && (centres[it] - p).getDistance() <= size / 2 + tapExtra }
    }

    override fun drawnAt(x: Float, y: Float) = centres.any { (it - Offset(x, y)).getDistance() <= size / 2 }

    override fun centre(index: Int) = centres[index]

    /**
     * Around the button, at least 48 dp high as far as the display reaches. As with the bar only as wide as the distance to the next
     * button allows; a little less, so that two of them don't overlap by a pixel once rounded.
     */
    override fun nodeBounds(index: Int): Rect {
        val c = centres[index]
        val gaps = listOfNotNull(centres.getOrNull(index - 1), centres.getOrNull(index + 1)).map { abs(it.x - c.x) }
        val halfWidth = minOf(minOf(nodeSize, gaps.minOrNull() ?: nodeSize) / 2 - 0.01f, c.x, width - c.x)
        return Rect(c.x - halfWidth, c.y - nodeSize / 2, c.x + halfWidth, minOf(c.y + nodeSize / 2, height))
    }

    override fun holds(index: Int, box: Rect, padding: Float) =
        listOf(box.topLeft, box.topRight, box.bottomLeft, box.bottomRight).all { (it - centres[index]).getDistance() <= size / 2 - padding }

    override fun path(index: Int) = Path().apply { addOval(Rect(centres[index], size / 2)) }

    /**
     * How far the taps for button [index] ([hit]) reach from its middle in the direction [angle] (degrees clockwise
     * from the right): the room around the button, ending halfway to the others and at the edge of the display. On a
     * round display [GRADE_CONTENT_REACH] counts as the edge; [inset] keeps a line along it on the display.
     * A button closer to the edge than that belongs to its own area as a whole.
     */
    fun tapReach(index: Int, angle: Float, inset: Float): Float {
        val a = angle * PI.toFloat() / 180
        val direction = Offset(cos(a), sin(a))
        fun Offset.along() = x * direction.x + y * direction.y
        val c = centres[index]
        val halfway = centres.filterIndexed { i, _ -> i != index }.mapNotNull { other ->
            val to = other - c
            to.along().takeIf { it > 0 }?.let { to.getDistanceSquared() / 2 / it }
        }
        val edge = if (round) {
            val from = c - middle
            val rim = radius * GRADE_CONTENT_REACH - inset
            sqrt(from.along() * from.along() + rim * rim - from.getDistanceSquared()) - from.along()
        } else {
            minOf(
                if (direction.x > 0) (width - inset - c.x) / direction.x else if (direction.x < 0) (inset - c.x) / direction.x else Float.MAX_VALUE,
                if (direction.y > 0) (height - inset - c.y) / direction.y else if (direction.y < 0) (inset - c.y) / direction.y else Float.MAX_VALUE,
            )
        }
        return (halfway + edge + (size / 2 + tapExtra)).min().coerceAtLeast(size / 2)
    }

    /** The whole area that takes taps for button [index]; the button itself is drawn over its middle. */
    override fun tapExtraPath(index: Int, inset: Float) = Path().apply {
        if (tapExtra <= 0) return@apply
        val c = centres[index]
        for (angle in 0 until 360) {
            val reach = tapReach(index, angle.toFloat(), inset)
            val a = angle * PI.toFloat() / 180
            val p = c + Offset(cos(a), sin(a)) * reach
            if (angle == 0) moveTo(p.x, p.y) else lineTo(p.x, p.y)
        }
        close()
    }
}
