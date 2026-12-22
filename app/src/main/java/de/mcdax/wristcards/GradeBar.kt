package de.mcdax.wristcards

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.roundToIntRect
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.MaterialTheme
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sign
import kotlin.math.sin

/** Half of the arc the rating bar takes on a round display, in degrees to each side of the lowest point. */
internal const val GRADE_ARC_HALF = 62f

/** Depth in dp from the edge of the display that screen readers get for a button, however thin the bar is drawn. */
internal const val GRADE_NODE_DEPTH = 48f

/**
 * How far out labels and lines on the arc go, as a fraction of the display's radius. Just inside the safety band of
 * ci/round_test.py (0.99, for panels a little smaller than the display), with room for the smoothed edge. Only the
 * buttons' plain surface goes on to the edge.
 */
internal const val GRADE_CONTENT_REACH = 0.985f

/** Free room between a label and the edges of its segment, in dp. */
private const val LABEL_PADDING = 1.5f

/**
 * What the bar looks like, apart from the display's size: [count] buttons, [height] dp from the edge inwards, and
 * [tapExtra] dp around them that take taps too: further inwards, and on a round display beyond the arc's two ends.
 */
internal data class GradeBarSpec(val count: Int, val height: Int, val round: Boolean, val tapExtra: Int = 0)

/** The bar on a display of [width] x [height] pixels. */
internal fun Density.gradeBarGeometry(spec: GradeBarSpec, width: Float, height: Float) = GradeBarGeometry(
    width, height, spec.round, spec.count, thickness = spec.height.dp.toPx(), tapExtra = spec.tapExtra.dp.toPx(),
    minNodeDepth = GRADE_NODE_DEPTH.dp.toPx(),
)

/**
 * Where the rating buttons are. On a round display they are equal pieces of a ring along the lower edge, touching each
 * other, [GRADE_ARC_HALF] degrees to each side; elsewhere equal rectangles over the full width at the bottom edge.
 * All lengths share one unit (pixels when drawing, dp in tests). Angles count from the lowest point of the circle,
 * negative to the left, so button 0 is always the leftmost.
 */
internal class GradeBarGeometry(
    val width: Float,
    val height: Float,
    val round: Boolean,
    val count: Int,
    val thickness: Float,
    private val tapExtra: Float,
    minNodeDepth: Float,
) {
    private val radius = minOf(width, height) / 2
    private val cx = width / 2
    private val cy = height / 2
    val inner = radius - thickness
    val outer = radius
    private val contentOuter = radius * GRADE_CONTENT_REACH
    private val depth = thickness + tapExtra

    /** Depth of [nodeBounds]: its middle still lies in the bar as drawn, however thin that is. */
    private val nodeDepth = minOf(maxOf(thickness, minNodeDepth), thickness * 1.9f)

    /** Angles of button [index]'s left and right side. */
    fun startAngle(index: Int) = -GRADE_ARC_HALF + index * 2 * GRADE_ARC_HALF / count
    fun endAngle(index: Int) = startAngle(index + 1)

    private fun polar(angle: Float, r: Float): Offset {
        val a = angle * PI.toFloat() / 180
        return Offset(cx + r * sin(a), cy + r * cos(a))
    }

    /** The angle [side] of a line that runs [tapExtra] beyond an end of the arc and parallel to it, at radius [r]. */
    private fun beyond(side: Float, r: Float) = side + sign(side) * asin((tapExtra / r).coerceAtMost(1f)) * 180 / PI.toFloat()

    /**
     * The button a tap at ([x], [y]) belongs to, or null. Reaches as much further than the bar as is set: inwards, and
     * on a round display also up from the arc's ends, to the outermost buttons.
     */
    fun hit(x: Float, y: Float): Int? {
        if (count == 0) return null
        if (!round) {
            if (y < height - depth || x < 0 || x > width) return null
            return (x / width * count).toInt().coerceIn(0, count - 1)
        }
        val dx = x - cx
        val dy = y - cy
        val r = hypot(dx, dy)
        if (r < radius - depth) return null
        val angle = angle(dx, dy)
        if (abs(angle) > beyond(GRADE_ARC_HALF, r)) return null
        return ((angle + GRADE_ARC_HALF) / (2 * GRADE_ARC_HALF) * count).toInt().coerceIn(0, count - 1)
    }

    private fun angle(dx: Float, dy: Float) = atan2(dx, dy) * 180 / PI.toFloat()

    /** Whether a tap at ([x], [y]) that [hit] gives to a button is on the bar as drawn, not in the room around it. */
    fun drawnAt(x: Float, y: Float): Boolean =
        if (round) hypot(x - cx, y - cy) >= inner && abs(angle(x - cx, y - cy)) <= GRADE_ARC_HALF else y >= height - thickness

    /** Middle of button [index] as drawn; its label is centred here. */
    fun centre(index: Int): Offset =
        if (round) polar((startAngle(index) + endAngle(index)) / 2, (inner + contentOuter) / 2)
        else Offset((index + 0.5f) * width / count, height - thickness / 2)

    /**
     * Rectangle screen readers and UI tests see for button [index]. Its middle, where they tap, lies in the button as
     * drawn. On a round display the buttons sit on a curve, so the rectangle is only as wide as the distance to the
     * next button allows: overlapping rectangles would let a screen reader pick the neighbouring rating.
     */
    fun nodeBounds(index: Int): Rect {
        if (!round) return Rect(index * width / count, height - nodeDepth, (index + 1) * width / count, height)
        fun middle(i: Int) = polar((startAngle(i) + endAngle(i)) / 2, radius - nodeDepth / 2)
        val c = middle(index)
        val gaps = listOf(index - 1, index + 1).filter { it in 0 until count }.map { abs(middle(it).x - c.x) }
        val halfWidth = minOf(nodeDepth, gaps.minOrNull() ?: nodeDepth) / 2
        return Rect(c.x - halfWidth, c.y - nodeDepth / 2, c.x + halfWidth, c.y + nodeDepth / 2)
            .intersect(Rect(0f, 0f, width, height))
    }

    /** Whether [box] lies in button [index] as drawn, at least [padding] away from its edges. */
    fun holds(index: Int, box: Rect, padding: Float): Boolean {
        if (!round) {
            return box.left >= index * width / count + padding && box.right <= (index + 1) * width / count - padding &&
                box.top >= height - thickness + padding && box.bottom <= height - padding
        }
        // The point of the box closest to the centre decides about the inner edge, its corners about the others.
        val nearX = cx.coerceIn(box.left, box.right) - cx
        val nearY = cy.coerceIn(box.top, box.bottom) - cy
        if (hypot(nearX, nearY) < inner + padding) return false
        val start = startAngle(index) * PI.toFloat() / 180
        val end = endAngle(index) * PI.toFloat() / 180
        return listOf(box.topLeft, box.topRight, box.bottomLeft, box.bottomRight).all { corner ->
            val dx = corner.x - cx
            val dy = corner.y - cy
            hypot(dx, dy) <= contentOuter - padding &&
                dx * cos(start) - dy * sin(start) >= padding &&
                dy * sin(end) - dx * cos(end) >= padding
        }
    }

    /** The boxes of a label's [lines] (sizes at full size), stacked and centred in button [index] at [scale]. */
    fun labelBoxes(index: Int, lines: List<Size>, scale: Float): List<Rect> {
        val c = centre(index)
        var top = c.y - lines.sumOf { it.height.toDouble() }.toFloat() * scale / 2
        return lines.map { line ->
            val box = Rect(Offset(c.x - line.width * scale / 2, top), Size(line.width * scale, line.height * scale))
            top = box.bottom
            box
        }
    }

    /** Largest scale up to 1 at which every one of [lines] stays inside button [index]. */
    fun labelScale(index: Int, lines: List<Size>, padding: Float): Float {
        var scale = 1f
        while (scale > LABEL_MIN_SCALE && !labelBoxes(index, lines, scale).all { holds(index, it, padding) }) scale -= 0.01f
        return scale
    }

    /** Outline of button [index]. */
    fun path(index: Int): Path = Path().apply {
        if (round) {
            arc(outer, startAngle(index), endAngle(index))
            arc(inner, endAngle(index), startAngle(index))
            close()
        } else {
            addRect(Rect(index * width / count, height - thickness, (index + 1) * width / count, height))
        }
    }

    /** All buttons as one shape. */
    fun outline(): Path = Path().apply { for (i in 0 until count) addPath(path(i)) }

    /**
     * Outline of the room around the bar that takes taps for button [index] as well ([hit]); empty if there is none.
     * On a round display it ends [inset] inside [GRADE_CONTENT_REACH], so that a line along it stays on the display.
     */
    fun tapExtraPath(index: Int, inset: Float): Path = Path().apply {
        if (tapExtra <= 0) return@apply
        if (!round) {
            addRect(Rect(index * width / count, height - depth, (index + 1) * width / count, height - thickness))
            return@apply
        }
        val start = startAngle(index)
        val end = endAngle(index)
        val first = index == 0
        val last = index == count - 1
        val near = radius - depth
        val rim = contentOuter - inset
        arc(near, if (first) beyond(start, near) else start, if (last) beyond(end, near) else end)
        if (last) arc(rim, beyond(end, rim), end)
        arc(inner, end, start)
        if (first) arc(rim, start, beyond(start, rim))
        close()
    }

    /** Adds the arc at radius [r] from angle [from] to [to], joined to what the path has so far by a straight line. */
    private fun Path.arc(r: Float, from: Float, to: Float) =
        // Compose counts angles clockwise from the right, this class counter-clockwise from the bottom.
        arcTo(Rect(Offset(cx, cy), r), 90 - from, from - to, forceMoveTo = isEmpty)
}

private const val LABEL_MIN_SCALE = 0.2f

/**
 * Scales the labels are drawn at, from what fits each of them ([fits]): a long word shrinks, and the others stay close
 * to it, so that the bar does not mix very different text sizes.
 */
internal fun evenScales(fits: List<Float>): List<Float> {
    val limit = (fits.minOrNull() ?: 1f) * 1.25f
    return fits.map { minOf(it, limit) }
}

/**
 * Height in dp the bar takes at the bottom of a display [screenDp] dp wide; on a round one up to the top of the arc's
 * ends. The card text keeps this much free. Nothing without buttons.
 */
internal fun gradeBarTop(screenDp: Int, spec: GradeBarSpec): Float = when {
    spec.count == 0 -> 0f
    !spec.round -> spec.height.toFloat()
    else -> {
        val r = screenDp / 2f
        r - (r - spec.height) * cos(GRADE_ARC_HALF * PI.toFloat() / 180)
    }
}

/** The bar for these [settings] on this display. */
@Composable
@ReadOnlyComposable
internal fun gradeBarSpec(settings: AppSettings) =
    GradeBarSpec(settings.gradeButtons.size, settings.gradeBarHeight, LocalConfiguration.current.isScreenRound, settings.gradeTapExtra)

/** [gradeBarTop] on this display. */
@Composable
@ReadOnlyComposable
internal fun gradeBarClearance(spec: GradeBarSpec): Dp = gradeBarTop(LocalConfiguration.current.screenWidthDp, spec).dp

/** The button under the finger, shared by [gradeBarTaps] and [GradeBar]. */
@Composable
internal fun rememberPressedGrade(): MutableState<Int?> = remember { mutableStateOf(null) }

/**
 * Taps on the rating bar, for the container of everything the bar lies on. Touches are left alone until a tap is
 * complete: scrolling and swiping that start on the bar still reach the card. On the bar as drawn the container looks
 * at them before the content does, so a tap never reaches an image or a link behind the bar. In the invisible room
 * around it, it looks after the content: an image, a sound or a link there takes its own taps, and only a tap nobody
 * took counts for the button. [onTap] gets the button's position.
 */
internal fun Modifier.gradeBarTaps(spec: GradeBarSpec, enabled: Boolean, pressed: MutableState<Int?>, onTap: (Int) -> Unit): Modifier = composed {
    val latestTap = rememberUpdatedState(onTap)
    if (!enabled || spec.count == 0) return@composed this
    pointerInput(spec) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val bar = gradeBarGeometry(spec, size.width.toFloat(), size.height.toFloat())
            val index = bar.hit(down.position.x, down.position.y) ?: return@awaitEachGesture
            val pass = if (bar.drawnAt(down.position.x, down.position.y)) PointerEventPass.Initial else PointerEventPass.Final
            if (pass == PointerEventPass.Final) {
                // The same touch once more, after the content has seen it.
                val seen = awaitPointerEvent(pass).changes.firstOrNull { it.id == down.id }
                if (seen == null || seen.isConsumed) return@awaitEachGesture
            }
            pressed.value = index
            try {
                while (true) {
                    val event = awaitPointerEvent(pass)
                    // A second finger, or the finger moved on: not a tap. A consumed change is a cancelled gesture, or
                    // one the content has taken.
                    val change = event.changes.singleOrNull { it.id == down.id } ?: break
                    if (event.changes.size > 1 || change.isConsumed) break
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                    if (!change.pressed) {
                        change.consume()
                        latestTap.value(index)
                        break
                    }
                }
            } finally {
                pressed.value = null
            }
        }
    }
}

/**
 * The rating bar over the whole display: [buttons] from left to right, the word bold and the next interval below it.
 * Only draws and describes the buttons to screen readers; touches are taken by [gradeBarTaps] on the container.
 * [intervals] are in Anki's order (index = [Grade.ordinal]). [onRate] null: a preview. [showTapExtra] also draws the
 * otherwise invisible room around the bar that takes taps (for its setting).
 */
@Composable
internal fun GradeBar(
    buttons: List<Grade>,
    spec: GradeBarSpec,
    intervals: List<String>,
    showLabels: Boolean,
    showIntervals: Boolean,
    pressed: MutableState<Int?>,
    enabled: Boolean = true,
    showTapExtra: Boolean = false,
    onRate: ((Grade) -> Unit)? = null,
) {
    if (buttons.isEmpty()) return
    val c = LocalAnkiColors.current
    val scheme = MaterialTheme.colorScheme
    // "Again" is Material's error role; Hard, Good and Easy have no Material role and keep Anki's colours. The
    // containers are opaque, so card text behind them does not show through.
    val hues = listOf(scheme.onErrorContainer, c.hard, c.good, c.easy)
    val containers = listOf(scheme.errorContainer) + hues.drop(1).map { tonalContainer(it, scheme.background) }
    val names = Grade.entries.map { stringResource(it.label) }
    val style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp, lineHeight = TextUnit.Unspecified)
    // Without words and without times a symbol remains, so the button isn't empty.
    val labels = buttons.map { grade ->
        val interval = intervals.getOrElse(grade.ordinal) { "" }
        val hue = hues[grade.ordinal]
        when {
            showLabels && showIntervals -> listOf(
                LabelLine(names[grade.ordinal], style.copy(color = hue, fontSize = 13.sp, fontWeight = FontWeight.Bold)),
                LabelLine(interval, style.copy(color = hue.copy(alpha = 0.8f), fontSize = 11.sp, fontWeight = FontWeight.Normal)),
            )
            showLabels -> listOf(LabelLine(names[grade.ordinal], style.copy(color = hue, fontSize = 14.sp, fontWeight = FontWeight.Bold)))
            showIntervals -> listOf(LabelLine(interval, style.copy(color = hue, fontSize = 14.sp, fontWeight = FontWeight.Bold)))
            else -> listOf(LabelLine(SYMBOLS[grade.ordinal], style.copy(color = hue, fontSize = 17.sp, fontWeight = FontWeight.Bold)))
        }
    }
    val measurer = rememberTextMeasurer(cacheSize = 32)
    val viewConfiguration = LocalViewConfiguration.current
    val exactNodes = remember(viewConfiguration) {
        object : ViewConfiguration by viewConfiguration {
            override val minimumTouchTargetSize = DpSize.Zero
        }
    }
    Layout(
        content = {
            // Compose would enlarge everything clickable to 48 dp for screen readers, and the nodes would overlap again.
            CompositionLocalProvider(LocalViewConfiguration provides exactNodes) {
                buttons.forEach { grade ->
                    val interval = intervals.getOrElse(grade.ordinal) { "" }
                    val name = names[grade.ordinal]
                    Box(
                        Modifier.clearAndSetSemantics {
                            text = AnnotatedString(if (interval.isEmpty()) name else "$name, $interval")
                            if (onRate != null) {
                                role = Role.Button
                                onClick { onRate(grade); true }
                                if (!enabled) disabled()
                            }
                        },
                    )
                }
            }
        },
        modifier = Modifier.fillMaxSize().drawWithCache {
            val bar = gradeBarGeometry(spec, size.width, size.height)
            val paths = buttons.indices.map(bar::path)
            val outline = Stroke(1.dp.toPx())
            val extraPaths = if (showTapExtra) buttons.indices.map { bar.tapExtraPath(it, inset = outline.width) } else emptyList()
            // Text is measured at full size, fitted by its line boxes and laid out again at the size that fits.
            val sizes = labels.map { lines ->
                lines.map { Size(measurer.measure(it.text, it.style, maxLines = 1, softWrap = false).size.width.toFloat(), it.style.fontSize.toPx()) }
            }
            val scales = evenScales(sizes.mapIndexed { i, lines -> bar.labelScale(i, lines, LABEL_PADDING.dp.toPx()) })
            val texts = labels.flatMapIndexed { i, lines ->
                bar.labelBoxes(i, sizes[i], scales[i]).mapIndexed { k, box ->
                    val fitted = measurer.measure(
                        lines[k].text, lines[k].style.copy(fontSize = lines[k].style.fontSize * scales[i]), maxLines = 1, softWrap = false,
                    )
                    fitted to Offset(box.center.x - fitted.size.width / 2f, box.top + box.height * BASELINE - fitted.firstBaseline)
                }
            }
            onDrawBehind {
                extraPaths.forEachIndexed { i, path ->
                    val hue = hues[buttons[i].ordinal]
                    drawPath(path, hue.copy(alpha = if (pressed.value == i) 0.35f else 0.12f))
                    drawPath(path, hue.copy(alpha = 0.6f), style = outline)
                }
                paths.forEachIndexed { i, path ->
                    val ordinal = buttons[i].ordinal
                    // Disabled only for a moment while a rating is saved; dimming the words too would flicker.
                    drawPath(path, if (enabled) containers[ordinal] else tonalContainer(hues[ordinal], scheme.background, TONAL_DISABLED_ALPHA))
                    if (pressed.value == i) drawPath(path, hues[ordinal].copy(alpha = 0.2f))
                }
                texts.forEach { (layout, topLeft) -> drawText(layout, topLeft = topLeft) }
            }
        },
    ) { measurables, constraints ->
        val bar = gradeBarGeometry(spec, constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val nodes = measurables.mapIndexed { i, measurable ->
            // The edges are rounded, not position and size: neighbours that touch must not overlap by a pixel.
            val bounds = bar.nodeBounds(i).roundToIntRect()
            measurable.measure(Constraints.fixed(bounds.width, bounds.height)) to bounds
        }
        layout(constraints.maxWidth, constraints.maxHeight) {
            nodes.forEach { (node, bounds) -> node.place(bounds.left, bounds.top) }
        }
    }
}

/** One line of a button's label. */
private class LabelLine(val text: String, val style: TextStyle)

/** Where the baseline sits in a line box one font size high; leaves room for descenders and for tall scripts. */
private const val BASELINE = 0.82f

private val SYMBOLS = listOf("✕", "–", "✓", "★")

/** The word on a rating's button. */
internal val Grade.label: Int
    get() = when (this) {
        Grade.AGAIN -> R.string.opt_again
        Grade.HARD -> R.string.opt_hard
        Grade.GOOD -> R.string.opt_good
        Grade.EASY -> R.string.opt_easy
    }
