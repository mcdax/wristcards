package de.mcdax.wristcards

import android.graphics.ComposeShader
import android.graphics.PorterDuff
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.geometry.toRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.LinearGradientShader
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.RadialGradientShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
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
import androidx.compose.ui.text.TextLayoutResult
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
import java.text.BreakIterator
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.pow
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

/** Radius of the two rounded corners at the inner ends of the arc, as a fraction of the bar's height. */
internal const val GRADE_CORNER = 1 / 3f

/** How far from the ends of the arc a fading bar reaches its full colour, in dp. */
private const val GRADE_FADE_END = 29f

/** Free room between a label and the edges of its segment, in dp. */
private const val LABEL_PADDING = 1.5f

/**
 * What the rating buttons look like, apart from the display's size: the bar along the edge ([GradeBarSpec]) or separate
 * round buttons ([RoundButtonsSpec]). Everything around them only knows this and [GradeGeometry].
 */
internal sealed interface GradeSpec {
    val count: Int
    val round: Boolean

    /** The buttons on a display of [width] x [height] pixels. */
    fun geometry(density: Density, width: Float, height: Float): GradeGeometry

    /** Height in dp the buttons take at the bottom of a display of [width] x [height] dp. The card text keeps this much free. */
    fun top(width: Int, height: Int): Float

    /** How the card's text fades out towards the buttons on such a display. */
    fun fade(width: Int, height: Int): GradeFade
}

/** Heights in dp above the bottom edge: up to [solid] text is hardly visible, from [top] on it is untouched. */
internal data class GradeFade(val solid: Float, val top: Float)

/** Height in dp of the fade above the buttons on upright displays; the text's last line ends above it. */
internal const val FLAT_BAR_FADE = 20f

/** Where the rating buttons are and which taps belong to them. Button 0 is always the leftmost. */
internal abstract class GradeGeometry {
    abstract val count: Int

    /** The button a tap at ([x], [y]) belongs to, or null. */
    abstract fun hit(x: Float, y: Float): Int?

    /** Whether a tap at ([x], [y]) that [hit] gives to a button is on the button as drawn, not in the room around it. */
    abstract fun drawnAt(x: Float, y: Float): Boolean

    /** Middle of button [index] as drawn; its label is centred here. */
    abstract fun centre(index: Int): Offset

    /**
     * Rectangle screen readers and UI tests see for button [index]. Its middle, where they tap, lies in the button as
     * drawn, and no two of them overlap: a screen reader could pick the neighbouring rating.
     */
    abstract fun nodeBounds(index: Int): Rect

    /** Whether [box] lies in button [index] as drawn, at least [padding] away from its edges. */
    abstract fun holds(index: Int, box: Rect, padding: Float): Boolean

    /** Outline of button [index]. */
    abstract fun path(index: Int): Path

    /** How opaque the colour of a fading bar is; null if it is opaque throughout. */
    open fun colorFade(): Brush? = null

    /** How far a fading bar hides the card behind its words; null if its colour hides it anyway. */
    open fun cardFade(): Brush? = null

    /** Outline of the room that takes taps for button [index] as well ([hit]), [inset] inside the display; empty if there is none. */
    abstract fun tapExtraPath(index: Int, inset: Float): Path

    /** All buttons as one shape. */
    fun outline(): Path = Path().apply { for (i in 0 until count) addPath(path(i)) }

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

    /** Whether words and times follow the display's edge: on the ring of a round display ([GradeBarGeometry.arcLines]). */
    open val bendsLabels: Boolean get() = false
}

/** A line of a label bent around the display's [centre]: its line box lies between the radii [top] and [bottom], its middle at [angle]. */
internal data class ArcLine(val centre: Offset, val angle: Float, val top: Float, val bottom: Float) {
    /** Radius at which the letters keep the distances they have on a straight line. */
    val middle get() = (top + bottom) / 2
}

/**
 * What the bar looks like, apart from the display's size: [count] buttons, [height] dp from the edge inwards, and
 * [tapExtra] dp around them that take taps too: further inwards, and on a round display beyond the arc's two ends.
 * With [fading] the colour runs out towards the card instead of ending at an edge; the buttons are where they were.
 */
internal data class GradeBarSpec(
    override val count: Int, val height: Int, override val round: Boolean, val tapExtra: Int = 0, val fadePercent: Int = 0,
) : GradeSpec {
    override fun geometry(density: Density, width: Float, height: Float) = with(density) {
        GradeBarGeometry(
            width, height, round, count, thickness = this@GradeBarSpec.height.dp.toPx(), tapExtra = tapExtra.dp.toPx(),
            minNodeDepth = GRADE_NODE_DEPTH.dp.toPx(), fadeShare = fadePercent / 100f, fadeEnd = GRADE_FADE_END.dp.toPx(),
        )
    }

    override fun top(width: Int, height: Int) = gradeBarTop(width, this)

    /** Inside the arc of a round display text stays readable for longer: the thinner the bar, the further down. */
    override fun fade(width: Int, height: Int) = GradeFade(this.height.toFloat(), this.height + if (round) 48f else FLAT_BAR_FADE)
}

/** The buttons of [spec] on a display of [width] x [height] pixels. */
internal fun Density.gradeBarGeometry(spec: GradeSpec, width: Float, height: Float) = spec.geometry(this, width, height)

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
    override val count: Int,
    val thickness: Float,
    private val tapExtra: Float,
    minNodeDepth: Float,
    /** How strongly the colour fades, up to 1, and how far from the arc's ends; 0 = the bar has one colour all over. */
    private val fadeShare: Float = 0f, private val fadeEnd: Float = 0f,
) : GradeGeometry() {
    private val radius = minOf(width, height) / 2
    private val cx = width / 2
    private val cy = height / 2
    val inner = radius - thickness
    val outer = radius
    private val contentOuter = radius * GRADE_CONTENT_REACH
    private val depth = thickness + tapExtra

    // The rounded corners of a round display's bar: circles that touch the inner arc and an end of the bar. Each one's
    // centre is cornerRadius away from the display's centre, cornerTurn degrees before the end.
    private val corner = thickness * GRADE_CORNER
    private val cornerRadius = inner + corner
    private val cornerTurn = asin(corner / cornerRadius) * 180 / PI.toFloat()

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
    override fun hit(x: Float, y: Float): Int? {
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

    override fun drawnAt(x: Float, y: Float): Boolean {
        if (!round) return y >= height - thickness
        val dx = x - cx
        val dy = y - cy
        return hypot(dx, dy) >= inner && abs(angle(dx, dy)) <= GRADE_ARC_HALF && !inCutCorner(dx, dy, 0f)
    }

    /** Whether a point at ([dx], [dy]) from the display's centre is cut off by a rounded corner or less than [padding] from it. */
    private fun inCutCorner(dx: Float, dy: Float, padding: Float): Boolean {
        // Both corners are alike: seen from the right one.
        val beforeEnd = (GRADE_ARC_HALF - angle(abs(dx), dy)) * PI.toFloat() / 180
        val r = hypot(dx, dy)
        val centreAlongEnd = cornerRadius * cos(cornerTurn * PI.toFloat() / 180)
        if (beforeEnd * 180 / PI.toFloat() >= cornerTurn || r * cos(beforeEnd) >= centreAlongEnd) return false
        val centre = polar(GRADE_ARC_HALF - cornerTurn, cornerRadius)
        return hypot(cx + abs(dx) - centre.x, cy + dy - centre.y) > corner - padding
    }

    override val bendsLabels get() = round

    /**
     * A label's [lines] (sizes at full size) bent along the ring at [scale], stacked and centred in button [index]
     * between the inner arc and the edge that content keeps to.
     */
    fun arcLines(index: Int, lines: List<Size>, scale: Float): List<ArcLine> {
        val angle = (startAngle(index) + endAngle(index)) / 2
        var top = (inner + contentOuter - lines.sumOf { it.height.toDouble() }.toFloat() * scale) / 2
        return lines.map { line ->
            val bent = ArcLine(Offset(cx, cy), angle, top, top + line.height * scale)
            top = bent.bottom
            bent
        }
    }

    /** Whether the bent line, [width] long, keeps [padding] from every edge of button [index]. */
    fun holds(index: Int, line: ArcLine, width: Float, padding: Float): Boolean {
        if (line.top < inner + padding || line.bottom > contentOuter - padding) return false
        val half = (endAngle(index) - startAngle(index)) / 2
        val reach = width / 2 / line.middle * 180 / PI.toFloat()
        return reach < half && listOf(line.top, line.bottom).all { r ->
            r * sin((half - reach) * PI.toFloat() / 180) >= padding && listOf(-reach, reach).all { turn ->
                val corner = polar(line.angle + turn, r)
                !inCutCorner(corner.x - cx, corner.y - cy, padding)
            }
        }
    }

    /** Like [labelScale], for lines bent along the ring. */
    fun arcLabelScale(index: Int, lines: List<Size>, padding: Float): Float {
        var scale = 1f
        while (scale > LABEL_MIN_SCALE &&
            !arcLines(index, lines, scale).zip(lines).all { (bent, line) -> holds(index, bent, line.width * scale, padding) }
        ) scale -= 0.01f
        return scale
    }

    override fun centre(index: Int): Offset =
        if (round) polar((startAngle(index) + endAngle(index)) / 2, (inner + contentOuter) / 2)
        else Offset((index + 0.5f) * width / count, height - thickness / 2)

    /**
     * On a round display the buttons sit on a curve, so the rectangle is only as wide as the distance to the next
     * button allows.
     */
    override fun nodeBounds(index: Int): Rect {
        if (!round) return Rect(index * width / count, height - nodeDepth, (index + 1) * width / count, height)
        fun middle(i: Int) = polar((startAngle(i) + endAngle(i)) / 2, radius - nodeDepth / 2)
        val c = middle(index)
        val gaps = listOf(index - 1, index + 1).filter { it in 0 until count }.map { abs(middle(it).x - c.x) }
        val halfWidth = minOf(nodeDepth, gaps.minOrNull() ?: nodeDepth) / 2
        return Rect(c.x - halfWidth, c.y - nodeDepth / 2, c.x + halfWidth, c.y + nodeDepth / 2)
            .intersect(Rect(0f, 0f, width, height))
    }

    override fun holds(index: Int, box: Rect, padding: Float): Boolean {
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
                dy * sin(end) - dx * cos(end) >= padding &&
                !inCutCorner(dx, dy, padding)
        }
    }

    override fun path(index: Int): Path = Path().apply {
        if (round) {
            arc(outer, startAngle(index), endAngle(index))
            innerEdge(index)
            close()
        } else {
            addRect(Rect(index * width / count, height - thickness, (index + 1) * width / count, height))
        }
    }

    /** Clear at the inner edge and at the arc's ends, and over the whole height, so that no solid band is left at the rim. */
    override fun colorFade(): Brush? = if (fadeShare <= 0) null else fade(colorShares(fadeShare), thickness, fadeEnd)

    /** Reaches its full strength by half the height: the words lie there, and the colour alone would let the card through. */
    override fun cardFade(): Brush? {
        if (fadeShare <= 0) return null
        val share = minOf(fadeShare, 0.5f)
        return fade(FADE_SHARES, thickness * share, fadeEnd * share)
    }

    /** Opacity by [shares] from the inner edge over [depth] and from the arc's ends over [endDepth]. */
    private fun fade(shares: List<Float>, depth: Float, endDepth: Float): Brush {
        val colors = shares.map { Color.Black.copy(alpha = it) }
        if (!round) {
            val edge = height - thickness
            return ShaderBrush(LinearGradientShader(Offset(0f, edge), Offset(0f, edge + depth), colors))
        }
        val steps = colors.indices.map { (inner + depth * it / colors.lastIndex) / outer }
        val inwards = RadialGradientShader(Offset(cx, cy), outer, colors, steps)
        // Straight across the arc's ends, each beginning at one of them. Multiplied, so that the corners fade evenly.
        return ShaderBrush(
            listOf(-1f, 1f).fold(inwards) { shader, side ->
                val end = polar(side * GRADE_ARC_HALF, outer)
                val along = polar(side * (GRADE_ARC_HALF - 90), endDepth) - Offset(cx, cy)
                ComposeShader(shader, LinearGradientShader(end, end + along, colors), PorterDuff.Mode.DST_IN)
            },
        )
    }

    /**
     * Outline of the room around the bar that takes taps for button [index] as well ([hit]); empty if there is none.
     * On a round display it ends [inset] inside [GRADE_CONTENT_REACH], so that a line along it stays on the display.
     */
    override fun tapExtraPath(index: Int, inset: Float): Path = Path().apply {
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
        innerEdge(index)
        if (first) arc(rim, start, beyond(start, rim))
        close()
    }

    /** Adds the inner edge of button [index] from its right to its left side, with the rounded corners at the bar's ends. */
    private fun Path.innerEdge(index: Int) {
        val first = index == 0
        val last = index == count - 1
        // Compose angles, see arc(): a corner starts at the end of the bar or at the inner arc, and turns left either way.
        if (last) corner(GRADE_ARC_HALF - cornerTurn, from = -GRADE_ARC_HALF)
        arc(inner, if (last) GRADE_ARC_HALF - cornerTurn else endAngle(index), if (first) cornerTurn - GRADE_ARC_HALF else startAngle(index))
        if (first) corner(cornerTurn - GRADE_ARC_HALF, from = GRADE_ARC_HALF - cornerTurn - 90)
    }

    /** Adds the rounded corner whose centre is at [angle], beginning at the Compose angle [from]. */
    private fun Path.corner(angle: Float, from: Float) =
        arcTo(Rect(polar(angle, cornerRadius), corner), from, cornerTurn - 90, forceMoveTo = false)

    /** Adds the arc at radius [r] from angle [from] to [to], joined to what the path has so far by a straight line. */
    private fun Path.arc(r: Float, from: Float, to: Float) =
        // Compose counts angles clockwise from the right, this class counter-clockwise from the bottom.
        arcTo(Rect(Offset(cx, cy), r), 90 - from, from - to, forceMoveTo = isEmpty)
}

private const val LABEL_MIN_SCALE = 0.2f

/**
 * The fade of a bar as an image, made once per size and tinted when drawn. As a shader it would multiply three gradients
 * for every pixel in each frame, which crashed the graphics of the Wear OS 4 and 5 emulators.
 */
private class FadeMask(private val brush: GradeGeometry.() -> Brush?) {
    private var size = Size.Unspecified
    private var mask: Brush? = null

    fun mask(bar: GradeGeometry, size: Size): Brush? {
        if (size != this.size) {
            this.size = size
            mask = bar.brush()?.let { fade ->
                val image = ImageBitmap(ceil(size.width).toInt(), ceil(size.height).toInt(), ImageBitmapConfig.Alpha8)
                Canvas(image).drawRect(size.toRect(), Paint().also { fade.applyTo(size, it, 1f) })
                ShaderBrush(ImageShader(image))
            }
        }
        return mask
    }
}

/** Opacity along a fade in equal steps from 0 to 1, slow at both ends: a plain gradient would show where it begins. */
internal val FADE_SHARES = List(9) { i -> easeInOut(i / 8f) }

/**
 * Opacity of a bar's colour from its inner edge to the rim, in equal steps. The larger [fadeShare] (up to 1), the further
 * out the colour gathers.
 */
internal fun colorShares(fadeShare: Float): List<Float> = List(25) { i ->
    val t = i / 24f
    easeInOut((t / (0.5f * fadeShare)).coerceAtMost(1f)) * t.pow(1.5f * fadeShare)
}

private fun easeInOut(t: Float) = t * t * (3 - 2 * t)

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

/** The display the app is on. */
@Composable
@ReadOnlyComposable
internal fun gradeDisplay() = LocalConfiguration.current.let { GradeDisplay(it.screenWidthDp, it.screenHeightDp, it.isScreenRound) }

/** The rating buttons for these settings on [display], in the chosen style. */
internal fun AppSettings.gradeSpec(display: GradeDisplay): GradeSpec = when (gradeStyle) {
    GradeStyle.BAR -> GradeBarSpec(gradeButtons.size, gradeBarHeight, display.round, gradeTapExtra, gradeBarFade)
    GradeStyle.ROUND -> fittedRoundButtons(display)
}

/** [gradeSpec] on this display. */
@Composable
@ReadOnlyComposable
internal fun gradeBarSpec(settings: AppSettings): GradeSpec = settings.gradeSpec(gradeDisplay())

/** [GradeSpec.top] on this display. */
@Composable
@ReadOnlyComposable
internal fun gradeBarClearance(spec: GradeSpec): Dp = gradeDisplay().let { spec.top(it.width, it.height) }.dp

/** [GradeSpec.fade] on this display. */
@Composable
@ReadOnlyComposable
internal fun gradeBarFade(spec: GradeSpec): GradeFade = gradeDisplay().let { spec.fade(it.width, it.height) }

/**
 * Lets the card's text fade out towards the buttons, across the bottom of the display. With [transparency] in percent it
 * fades less by as much, or nothing would be left to show through the buttons. Behind a bar that fades inwards the text
 * stays as it is: the card is meant to be seen there.
 */
@Composable
internal fun GradeFadeOut(spec: GradeSpec, transparency: Int, modifier: Modifier = Modifier) {
    if (spec is GradeBarSpec && spec.fadePercent > 0) return
    val fade = gradeBarFade(spec)
    val background = LocalAnkiColors.current.background
    val opacity = 1f - transparency / 100f
    Box(
        modifier.fillMaxWidth().height(fade.top.dp).background(
            Brush.verticalGradient(
                0f to Color.Transparent,
                1f - fade.solid / fade.top to background.copy(alpha = 0.92f * opacity),
                1f to background.copy(alpha = opacity),
            ),
        ),
    )
}

/** The button under the finger, shared by [gradeBarTaps] and [GradeBar]. */
@Composable
internal fun rememberPressedGrade(): MutableState<Int?> = remember { mutableStateOf(null) }

/**
 * Taps on the rating buttons, for the container of everything they lie on. Touches are left alone until a tap is
 * complete: scrolling and swiping that start on them still reach the card. On the buttons as drawn the container looks
 * at them before the content does, so a tap never reaches an image or a link behind them. In the invisible room
 * around them, it looks after the content: an image, a sound or a link there takes its own taps, and only a tap nobody
 * took counts for the button. [onTap] gets the button's position.
 */
internal fun Modifier.gradeBarTaps(spec: GradeSpec, enabled: Boolean, pressed: MutableState<Int?>, onTap: (Int) -> Unit): Modifier = composed {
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
 * The rating bar or the round buttons, over the whole display: [buttons] from left to right, the word bold and the next
 * interval below it. What of that is drawn is up to [gradeLabel]; screen readers always get both.
 * Only draws and describes the buttons to screen readers; touches are taken by [gradeBarTaps] on the container.
 * [intervals] are in Anki's order (index = [Grade.ordinal]). [onRate] null: a preview. [showTapExtra] also draws the
 * otherwise invisible room around the buttons that takes taps (for its setting). [transparency] in percent fades the
 * buttons and their words alike, down to invisible; taps and screen readers still find them. The words then have an
 * outline against the card's text behind them, as on a bar that fades inwards.
 */
@Composable
internal fun GradeBar(
    buttons: List<Grade>,
    spec: GradeSpec,
    intervals: List<String>,
    showLabels: Boolean,
    showIntervals: Boolean,
    showSymbols: Boolean,
    pressed: MutableState<Int?>,
    enabled: Boolean = true,
    showTapExtra: Boolean = false,
    transparency: Int = 0,
    onRate: ((Grade) -> Unit)? = null,
) {
    if (buttons.isEmpty()) return
    val fade = remember(spec, LocalDensity.current) { FadeMask { colorFade() } }
    val cardFade = remember(spec, LocalDensity.current) { FadeMask { cardFade() } }
    val c = LocalAnkiColors.current
    val scheme = MaterialTheme.colorScheme
    // "Again" is Material's error role; Hard, Good and Easy have no Material role and keep Anki's colours. The
    // containers are opaque, so card text behind them shows through only as far as set.
    val hues = listOf(scheme.onErrorContainer, c.hard, c.good, c.easy)
    val containers = listOf(scheme.errorContainer) + hues.drop(1).map { tonalContainer(it, scheme.background) }
    val names = Grade.entries.map { stringResource(it.label) }
    val style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp, lineHeight = TextUnit.Unspecified)
    val label = gradeLabel(showLabels, showIntervals, showSymbols)
    val labels = buttons.map { grade ->
        val interval = intervals.getOrElse(grade.ordinal) { "" }
        val color = labelColor(hues[grade.ordinal])
        when (label) {
            GradeLabel.WORD_AND_TIME -> listOf(
                LabelLine(names[grade.ordinal], style.copy(color = color, fontSize = 13.sp, fontWeight = FontWeight.Bold)),
                LabelLine(interval, style.copy(color = color, fontSize = 11.sp, fontWeight = FontWeight.Normal)),
            )
            GradeLabel.WORD -> listOf(LabelLine(names[grade.ordinal], style.copy(color = color, fontSize = 14.sp, fontWeight = FontWeight.Bold)))
            GradeLabel.TIME -> listOf(LabelLine(interval, style.copy(color = color, fontSize = 14.sp, fontWeight = FontWeight.Bold)))
            GradeLabel.SYMBOL -> listOf(LabelLine(SYMBOLS[grade.ordinal], style.copy(color = color, fontSize = 17.sp, fontWeight = FontWeight.Bold)))
            GradeLabel.NONE -> emptyList()
        }
    }
    val measurer = rememberTextMeasurer(cacheSize = 96)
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
            // Disabled only for a moment while a rating is saved; dimming the words too would flicker.
            val mask = fade.mask(bar, size)
            // Without words there is nothing to keep legible, and the card may show through the colour.
            val cardMask = if (labels.any { it.isNotEmpty() }) cardFade.mask(bar, size) else null
            val colors = buttons.map {
                if (enabled) containers[it.ordinal] else tonalContainer(hues[it.ordinal], scheme.background, TONAL_DISABLED_ALPHA)
            }
            val outline = Stroke(1.dp.toPx())
            val extraPaths = if (showTapExtra) buttons.indices.map { bar.tapExtraPath(it, inset = outline.width) } else emptyList()
            // Text is measured at full size, fitted by its line boxes and laid out again at the size that fits.
            val sizes = labels.map { lines ->
                lines.map { Size(measurer.measure(it.text, it.style, maxLines = 1, softWrap = false).size.width.toFloat(), it.style.fontSize.toPx()) }
            }
            // Words and times follow the ring. Symbols stay upright: a turned cross is a plus.
            val ring = (bar as? GradeBarGeometry)?.takeIf { it.bendsLabels && label != GradeLabel.SYMBOL }
            val padding = LABEL_PADDING.dp.toPx()
            val scales = evenScales(sizes.mapIndexed { i, lines -> ring?.arcLabelScale(i, lines, padding) ?: bar.labelScale(i, lines, padding) })
            val texts = labels.flatMapIndexed { i, lines ->
                fun fitted(line: LabelLine, text: String = line.text) =
                    measurer.measure(text, line.style.copy(fontSize = line.style.fontSize * scales[i]), maxLines = 1, softWrap = false)
                if (ring != null) ring.arcLines(i, sizes[i], scales[i]).flatMapIndexed { k, arc ->
                    val line = fitted(lines[k])
                    // Every letter upright at the lowest point of the circle, then turned to its place.
                    val baseline = arc.centre.y + arc.top + (arc.bottom - arc.top) * BASELINE
                    letters(lines[k].text).map { range ->
                        val letter = fitted(lines[k], lines[k].text.substring(range))
                        val x = (line.getBoundingBox(range.first).left + line.getBoundingBox(range.last).right - line.size.width) / 2
                        val turn = -(arc.angle + x / arc.middle * 180 / PI.toFloat())
                        DrawnText(letter, Offset(arc.centre.x - letter.size.width / 2f, baseline - letter.firstBaseline), i, turn, arc.centre)
                    }
                } else bar.labelBoxes(i, sizes[i], scales[i]).mapIndexed { k, box ->
                    val line = fitted(lines[k])
                    DrawnText(line, Offset(box.center.x - line.size.width / 2f, box.top + box.height * BASELINE - line.firstBaseline), i)
                }
            }
            // One layer for areas and words, so that both fade alike.
            val layer = if (transparency > 0) Paint().apply { alpha = 1f - transparency / 100f } else null
            val halo = if (transparency > 0 || mask != null) Stroke(4.dp.toPx(), join = StrokeJoin.Round) else null
            // In the button's own colour on a fading bar, where the background's would stand out as a dark patch.
            val haloColors = buttons.indices.map { if (mask != null) colors[it] else scheme.background }
            onDrawBehind {
                extraPaths.forEachIndexed { i, path ->
                    val hue = hues[buttons[i].ordinal]
                    drawPath(path, hue.copy(alpha = if (pressed.value == i) 0.35f else 0.12f))
                    drawPath(path, hue.copy(alpha = 0.6f), style = outline)
                }
                drawIntoCanvas { canvas ->
                    if (layer != null) canvas.saveLayer(size.toRect(), layer)
                    if (cardMask != null) paths.forEach { drawPath(it, cardMask, colorFilter = ColorFilter.tint(scheme.background)) }
                    paths.forEachIndexed { i, path ->
                        if (mask == null) drawPath(path, colors[i]) else drawPath(path, mask, colorFilter = ColorFilter.tint(colors[i]))
                        if (pressed.value == i && layer == null) drawPath(path, hues[buttons[i].ordinal].copy(alpha = 0.2f))
                    }
                    // All outlines first, so that none of them cuts into a neighbouring line.
                    if (halo != null) texts.forEach { rotate(it.turn, it.pivot) { drawText(it.layout, haloColors[it.button], it.topLeft, drawStyle = halo) } }
                    // Fill has to be named: a layout keeps the style it was last drawn with.
                    texts.forEach { rotate(it.turn, it.pivot) { drawText(it.layout, topLeft = it.topLeft, drawStyle = Fill) } }
                    if (layer != null) canvas.restore()
                }
                // Outside the layer: even an invisible button shows that it was hit.
                if (layer != null) pressed.value?.let { i -> paths.getOrNull(i)?.let { drawPath(it, hues[buttons[i].ordinal].copy(alpha = 0.2f)) } }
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

/** What is on a rating's button. */
internal enum class GradeLabel { WORD_AND_TIME, WORD, TIME, SYMBOL, NONE }

/** Symbols only stand in for words and times: without either they keep the button from being a mere colour, unless switched off too. */
internal fun gradeLabel(words: Boolean, times: Boolean, symbols: Boolean): GradeLabel = when {
    words && times -> GradeLabel.WORD_AND_TIME
    words -> GradeLabel.WORD
    times -> GradeLabel.TIME
    symbols -> GradeLabel.SYMBOL
    else -> GradeLabel.NONE
}

/** These settings with [label] on the buttons, the counterpart of [gradeLabel]. */
internal fun AppSettings.withGradeLabel(label: GradeLabel): AppSettings = copy(
    showButtonLabels = label == GradeLabel.WORD_AND_TIME || label == GradeLabel.WORD,
    showIntervals = label == GradeLabel.WORD_AND_TIME || label == GradeLabel.TIME,
    showButtonSymbols = label != GradeLabel.NONE,
)

/** One line of a button's label. */
private class LabelLine(val text: String, val style: TextStyle)

/** A line of button [button]'s label, or one letter of a bent line: drawn at [topLeft], then turned by [turn] degrees around [pivot]. */
private class DrawnText(
    val layout: TextLayoutResult,
    val topLeft: Offset,
    val button: Int,
    val turn: Float = 0f,
    val pivot: Offset = Offset.Zero,
)

/**
 * The ranges of [text]'s letters as a reader sees them: an accent stays with its letter. Bent labels are drawn letter
 * by letter, which suits every language the app has; a script with joined letters (Arabic, Hindi) would fall apart.
 */
internal fun letters(text: String): List<IntRange> {
    val breaks = BreakIterator.getCharacterInstance().apply { setText(text) }
    return generateSequence(breaks.first()) { breaks.next().takeIf { it != BreakIterator.DONE } }
        .zipWithNext { start, end -> start until end }.toList()
}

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
