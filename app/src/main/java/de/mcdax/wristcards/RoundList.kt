package de.mcdax.wristcards

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScrollProgress
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.ScreenScaffoldDefaults
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.TransformedContainerPainterScope
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Lists for the round display, as required by the Wear OS app quality guidelines
 * (Play rejected 1.0.0 for "missing scrollbar" and "content cut off on round screens"):
 * items shrink and narrow towards the top and bottom edge instead of running into it,
 * and a scroll indicator shows the position on the right.
 *
 * Play rejected 1.0.1 again: Wear's own transformation only looks at the edge of an item that is nearer to
 * the screen centre, so a tall item that starts just below the centre keeps its full width while its lower
 * corners already lie outside the circle. Here every item is additionally scaled down just as far as the
 * circle requires at the place where the item currently is ([edgeFit]), but never below [MIN_FIT], and its
 * height in the list shrinks by the same factor, so the gaps between items stay the same. In the middle of the
 * screen items keep the full width of Wear's default padding, so texts do not wrap earlier than on a square screen.
 *
 * Plain texts ([ListText]: headings, hints, questions) are fitted line by line instead ([fitLines]): scaling a tall
 * text block as a whole lets its outermost line decide, so near the top every line got tiny, even those in the
 * middle of the screen. Each line now only shrinks as far as the circle requires where that line is.
 *
 * Only on round displays: a square or upright display has no round edge to keep items away from, there the
 * lists do not transform their items at all ([FlatTransformationSpec]) and behave like a plain list.
 */

/** Share of the radius that stays free between an item's corners and the round edge. */
private const val EDGE_MARGIN = 0.015f

/**
 * Items are never scaled below this for the circle's sake, so the list only narrows a little towards the top and
 * bottom, like other lists on Wear OS. An item that would need less is already scrolling out through the edge,
 * which then cuts it off, as in every scrolling list. In the rows beside the middle (up to 0.6 of the radius, what
 * Play looked at) everything still has to lie inside the circle: ci/round_test.py.
 */
internal const val MIN_FIT = 0.8f

/** Corner radius of Material's buttons, the usual rows of the list; the corners that have to fit are round, not square. */
private val ROW_CORNER = 26.dp

/**
 * Lines of a [ListText] never shrink below this: a few tiny lines inside a paragraph of normal ones look broken.
 * A line that would need less fades out instead ([LINE_GONE]), as Wear's items do at the edge.
 */
private const val LINE_MIN = 0.8f

/** Scale a line would need for the circle at which it is fully faded out; from [LINE_MIN] down to here it fades. */
private const val LINE_GONE = 0.6f

/** Largest size difference between two neighbouring lines of a [ListText], so a paragraph shrinks evenly. */
private const val LINE_STEP = 0.1f

/** Space between two items of a list. */
private val ROW_GAP = 5.dp

/** Bottom content padding of round lists as a share of the screen height, see [RoundList]. */
private const val BOTTOM_PADDING = 0.22f

/**
 * Geometry of the list in px. Size is written when the list is laid out, read while its items are measured
 * and drawn; [sidePadding] is the list's left plus right content padding, [gap] the space between two items;
 * [coords]: the list's own layout coordinates, to locate the lines of a [ListText] on the screen.
 */
private class Viewport(
    var width: Int = 0,
    var height: Int = 0,
    var sidePadding: Float = 0f,
    var gap: Float = 0f,
    var round: Boolean = false,
    var coords: LayoutCoordinates? = null,
)

/**
 * Largest scale (at most [wearScale], the scale of Wear's own transformation) at which an item fits into the
 * round display at its current position.
 *
 * The item is [width] px wide (unscaled) with corners of radius [corner], and its centre lies [shift] px beside the
 * screen centre. The list gives its position as [progress]: top and bottom as fractions of the list height, computed
 * with the unscaled height, so only one of the two is where the item is really drawn. Items are laid out from the
 * middle outwards: that is the bottom edge of an item above the centre, and the top edge of one below it. The item
 * that covers the centre is laid out from its top edge too; there both ends can reach the circle. So is the item right
 * above the centre while the centre lies in the gap below it.
 */
private fun edgeFit(
    viewport: Viewport,
    progress: TransformingLazyColumnItemScrollProgress,
    width: Float,
    shift: Float,
    corner: Float,
    wearScale: Float,
): Float {
    if (!viewport.round || viewport.height == 0 || progress.isUnspecified || width <= 0f) return wearScale
    val h = viewport.height.toFloat()
    val r = min(viewport.width, viewport.height) / 2f * (1 - EDGE_MARGIN)
    val top = progress.topOffsetFraction * h - h / 2
    val bottom = progress.bottomOffsetFraction * h - h / 2
    return min(wearScale, itemFit(top, bottom, width / 2, shift, r, corner, viewport.gap).coerceAtLeast(MIN_FIT))
}

/**
 * [edgeFit] with the item's unscaled [top] and [bottom] in px below the screen centre (negative: above it); [gap]: the
 * space between two items.
 */
internal fun itemFit(top: Float, bottom: Float, halfWidth: Float, shift: Float, r: Float, corner: Float, gap: Float): Float {
    val height = bottom - top
    if (bottom <= -gap) return cornerFit(-bottom, height, halfWidth, shift, r, corner)
    val fit = cornerFit(top, height, halfWidth, shift, r, corner)
    return if (top >= 0f) fit else min(fit, fixedEdgeFit(-top, height, halfWidth, shift, r, corner))
}

/**
 * Scale s at which the outer corner of an item touches the circle of radius [r]; 0 if there is none. The item starts
 * at distance [c] from the screen centre and is s * [height] tall and s * [halfWidth] wide to each side of [shift].
 * Its corners are rounded by s * [corner]. A corner's arc lies inside the circle if its centre is at least its
 * radius away from it:
 * (shift + s * (halfWidth - corner))^2 + (c + s * (height - corner))^2 <= (r - s * corner)^2, solved for s.
 */
internal fun cornerFit(c: Float, height: Float, halfWidth: Float, shift: Float, r: Float, corner: Float): Float {
    val k = min(corner, min(height / 2, halfWidth))
    val a = height - k
    val b = halfWidth - k
    // qa s^2 + 2 qb s + qc = 0; qc < 0 as long as the item starts inside the circle.
    val qa = a * a + b * b - k * k
    val qb = c * a + shift * b + r * k
    val qc = c * c + shift * shift - r * r
    val disc = qb * qb - qa * qc
    if (qc >= 0f || disc < 0f) return 0f
    // Not (-qb + sqrt(disc)) / qa: qa is 0 for a circle-shaped item.
    val d = qb + sqrt(disc)
    return if (d > 0f) -qc / d else 0f
}

/**
 * Like [cornerFit], for the corner at the edge that stays where it is while the item shrinks, at distance [edge]
 * from the screen centre: (shift + s * (halfWidth - corner))^2 + (edge - s * corner)^2 <= (r - s * corner)^2.
 */
internal fun fixedEdgeFit(edge: Float, height: Float, halfWidth: Float, shift: Float, r: Float, corner: Float): Float {
    val k = min(corner, min(height / 2, halfWidth))
    val b = halfWidth - k
    val qa = b * b
    val qb = shift * b + k * (r - edge)
    val qc = edge * edge + shift * shift - r * r
    if (qc >= 0f) return 0f
    val d = qb + sqrt(qb * qb - qa * qc)
    return if (d > 0f) -qc / d else 0f
}

/**
 * Wear's transformation plus [edgeFit]: the item (container with its content) is scaled by the smaller of both
 * factors, and its height in the list by the same factor, so the gaps to the neighbours stay the same.
 * [indent]: left padding in px of an item that is otherwise as wide as the list. [corner]: its corner radius in px.
 * [wearShrink] false: the item does not take part in Wear's shrinking towards the top and bottom and only
 * shrinks when it would reach the round edge; it still fades like the other items. For plain text (headings,
 * hints: they would get small for nothing at the top of a page) and input fields (the keyboard opens on tap,
 * a small field only makes the value hard to read).
 * [fitItem] false: the item is not scaled for the circle at all, it keeps its size and height (plain text, whose
 * lines are fitted one by one, see [fitLines]).
 */
private class EdgeFitSpec(
    private val base: TransformationSpec,
    private val viewport: Viewport,
    private val indent: Float,
    private val corner: Float,
    private val wearShrink: Boolean = true,
    private val fitItem: Boolean = true,
) : TransformationSpec {
    private fun scale(measuredHeight: Int, progress: TransformingLazyColumnItemScrollProgress, wearScale: Float): Float {
        val wear = if (wearShrink) wearScale else 1f
        if (measuredHeight <= 0 || !fitItem) return wear
        val w = viewport.width - viewport.sidePadding - indent
        return edgeFit(viewport, progress, w, indent / 2, corner, wear)
    }

    override fun getTransformedHeight(measuredHeight: Int, scrollProgress: TransformingLazyColumnItemScrollProgress): Int {
        val wear = base.getTransformedHeight(measuredHeight, scrollProgress)
        if (measuredHeight <= 0) return wear
        val s = scale(measuredHeight, scrollProgress, wear.toFloat() / measuredHeight)
        return ceil(s * measuredHeight).toInt()
    }

    override fun GraphicsLayerScope.applyContentTransformation(scrollProgress: TransformingLazyColumnItemScrollProgress) =
        with(base) { applyContentTransformation(scrollProgress) }

    override fun GraphicsLayerScope.applyContainerTransformation(scrollProgress: TransformingLazyColumnItemScrollProgress) {
        if (wearShrink) with(base) { applyContainerTransformation(scrollProgress) }
        // Only Wear's fading (its content transformation), not its shrinking.
        else with(base) { applyContentTransformation(scrollProgress) }
        fitLayer(scale(size.height.toInt(), scrollProgress, scaleX))
    }

    override fun TransformedContainerPainterScope.createTransformedContainerPainter(painter: Painter, shape: Shape, border: BorderStroke?): Painter =
        with(base) { createTransformedContainerPainter(painter, shape, border) }
}

/** Scales the layer by [s] and moves it up so its top stays at the top of its (shrunk) slot, as Wear does. */
private fun GraphicsLayerScope.fitLayer(s: Float) {
    if (s >= scaleX) return
    scaleX = s
    scaleY = s
    translationY = -size.height * (1 - s) / 2
}

private class ListSpec(val wear: TransformationSpec, val viewport: Viewport)

/** Transformation of the list that is currently being composed; read by the item helpers below. */
private val LocalListSpec = staticCompositionLocalOf<ListSpec?> { null }

/** Scrolling list with crown support, scroll indicator and padding that scales with the screen. */
@Composable
internal fun RoundList(
    state: TransformingLazyColumnState,
    modifier: Modifier = Modifier,
    // False while something on top (a tip) has the crown; the list takes it back when this turns true again.
    focused: Boolean = true,
    content: TransformingLazyColumnScope.() -> Unit,
) {
    val c = LocalAnkiColors.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(focused) { if (focused) focus.requestFocus() }
    val round = LocalConfiguration.current.isScreenRound
    // Not round: a plain list without any edge effect (see FlatTransformation.kt); edgeFit is off there too.
    val wear = if (round) rememberTransformationSpec() else FlatTransformationSpec
    val list = remember(wear, round) { ListSpec(wear, Viewport(round = round)) }
    // Wear default: percentage of the screen size, enough to keep first and last item off the edge.
    // On round screens more room at the bottom: the last item can then be scrolled up to where the circle
    // is wide enough, instead of staying shrunk at the bottom edge (e.g. the last entry of the settings).
    val wearPadding = ScreenScaffoldDefaults.contentPadding
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val padding = remember(wearPadding, round, screenHeight) {
        if (!round) wearPadding else PaddingValues(
            start = wearPadding.calculateStartPadding(LayoutDirection.Ltr),
            top = wearPadding.calculateTopPadding(),
            end = wearPadding.calculateEndPadding(LayoutDirection.Ltr),
            bottom = max(wearPadding.calculateBottomPadding(), screenHeight * BOTTOM_PADDING),
        )
    }
    val direction = LocalLayoutDirection.current
    list.viewport.sidePadding = with(LocalDensity.current) {
        (padding.calculateLeftPadding(direction) + padding.calculateRightPadding(direction)).toPx()
    }
    list.viewport.gap = with(LocalDensity.current) { ROW_GAP.toPx() }
    CompositionLocalProvider(LocalListSpec provides list) {
        Box(Modifier.fillMaxSize().background(c.background)) {
            TransformingLazyColumn(
                state = state,
                modifier = modifier
                    .fillMaxSize()
                    .onSizeChanged { list.viewport.width = it.width; list.viewport.height = it.height }
                    .onPlaced { list.viewport.coords = it }
                    .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = state), focus),
                contentPadding = padding,
                verticalArrangement = Arrangement.spacedBy(ROW_GAP),
                // Rotary input comes from the modifier above (with our own focus requester).
                rotaryScrollableBehavior = null,
                content = content,
            )
            ScrollBar(state, Modifier.align(Alignment.CenterEnd))
        }
    }
}

/** Transformation of one item: Wear's plus the circle fit; [indent] as in [itemTransformation]. */
@Composable
private fun TransformingLazyColumnItemScope.rememberItemSpec(indent: Dp, wearShrink: Boolean, corner: Dp): TransformationSpec {
    val list = checkNotNull(LocalListSpec.current) { "only inside RoundList" }
    val px = with(LocalDensity.current) { indent.toPx() }
    val cornerPx = with(LocalDensity.current) { corner.toPx() }
    return remember(list, px, cornerPx, wearShrink) { EdgeFitSpec(list.wear, list.viewport, px, cornerPx, wearShrink) }
}

/**
 * Transformation for Material components (Button, SwitchButton, ...) and the helpers below.
 * [indent]: left padding of an item that is otherwise as wide as the list (subdecks), so the circle check
 * knows that its right corners lie further out. [wearShrink] false: only shrink where the round edge requires it
 * (input fields, see [EdgeFitSpec]). [corner]: corner radius of the item. Pass the same to [itemModifier].
 */
@Composable
internal fun TransformingLazyColumnItemScope.itemTransformation(
    indent: Dp = 0.dp,
    wearShrink: Boolean = true,
    corner: Dp = ROW_CORNER,
): SurfaceTransformation {
    val spec = rememberItemSpec(indent, wearShrink, corner)
    return remember(spec) { SurfaceTransformation(spec) }
}

/** Root of every list item: its height follows the edge transformation. */
@Composable
internal fun TransformingLazyColumnItemScope.itemModifier(
    indent: Dp = 0.dp,
    wearShrink: Boolean = true,
    corner: Dp = ROW_CORNER,
): Modifier = Modifier.transformedHeight(this, rememberItemSpec(indent, wearShrink, corner))

/**
 * Plain text item (heading, hint, question): fades towards the edge like the other items, but is not scaled as a
 * whole; instead each of its lines shrinks only as far as the round edge requires where that line is
 * ([fitLines]), so lines in the middle of the screen keep their full size. Height and gaps stay the same.
 * Without fillMaxWidth in [modifier] the item is as wide as its text, centred by the list.
 * [modifier] comes after the item root (padding, click handling, semantics); the text itself is innermost.
 */
@Composable
internal fun TransformingLazyColumnItemScope.ListText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    style: TextStyle = LocalTextStyle.current,
) = ListText(AnnotatedString(text), modifier, color, fontSize, fontWeight, textAlign, maxLines, overflow, style)

@Composable
internal fun TransformingLazyColumnItemScope.ListText(
    text: AnnotatedString,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    fontSize: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    textAlign: TextAlign? = null,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    style: TextStyle = LocalTextStyle.current,
) {
    val list = checkNotNull(LocalListSpec.current) { "only inside RoundList" }
    val spec = remember(list) { EdgeFitSpec(list.wear, list.viewport, 0f, 0f, wearShrink = false, fitItem = false) }
    val lines = remember { TextLines() }
    val scope = this
    Text(
        text,
        modifier = Modifier.transformedHeight(this, spec)
            .graphicsLayer {
                val progress = with(scope) { scrollProgress }
                with(spec) { applyContainerTransformation(progress) }
            }
            .then(modifier)
            .fitLines(lines, list.viewport, scope),
        color = color,
        fontSize = fontSize,
        fontWeight = fontWeight,
        textAlign = textAlign,
        maxLines = maxLines,
        overflow = overflow,
        onTextLayout = { lines.layout = it },
        style = style,
    )
}

/**
 * Text layout of a [ListText] and the coordinates where it is drawn; written on layout, read on draw.
 * [paint] and [circle] are reused by every frame of [fitLines].
 */
private class TextLines(var layout: TextLayoutResult? = null, var coords: LayoutCoordinates? = null) {
    val paint = Paint()
    val circle = Path()
}

/**
 * Largest scale (at most 1; 0 if even a point there lies outside) at which one line of text, scaled about its own
 * centre, fits into the round display: the line is 2 [hw] wide and 2 [hh] tall, its centre [dx], [dy] px beside
 * and above/below the screen centre. Its outer corner must stay inside the circle:
 * (dx + s hw)^2 + (dy + s hh)^2 <= r^2, solved for s (the condition of [cornerFit] for square corners, with the
 * line's centre instead of the item's inner edge).
 */
private fun lineFit(r: Float, dx: Float, dy: Float, hw: Float, hh: Float): Float {
    val qa = hw * hw + hh * hh
    if (qa <= 0f) return 1f
    val qb = dx * hw + dy * hh
    val qc = dx * dx + dy * dy - r * r
    val disc = qb * qb - qa * qc
    val fit = if (disc <= 0f) 0f else (-qb + sqrt(disc)) / qa
    return fit.coerceIn(0f, 1f)
}

/**
 * Draws the text line by line, each line scaled about its own centre as far as the circle requires at its current
 * place on the screen ([lineFit]), so lines in the middle keep their size. Each line is clipped to its own band, so
 * a shrunk line shows no slivers of its neighbours. Lines never get smaller than [LINE_MIN]; one that would need
 * less fades out towards [LINE_GONE] and is cut at the circle, so nothing sticks out at the sides. Neighbouring
 * lines differ by at most [LINE_STEP] (only by shrinking the larger one, which always still fits).
 * When every line fits (always on square screens) the text is drawn once as usual.
 * Must be the innermost modifier of the text, so the draw area is the text layout. Reading the item's scroll
 * progress makes this draw again whenever the list scrolls.
 */
private fun Modifier.fitLines(lines: TextLines, viewport: Viewport, scope: TransformingLazyColumnItemScope): Modifier =
    onPlaced { lines.coords = it }.drawWithContent {
        with(scope) { scrollProgress }
        val layout = lines.layout
        val coords = lines.coords
        val list = viewport.coords
        if (!viewport.round || layout == null || coords == null || list == null || !coords.isAttached || !list.isAttached) {
            drawContent()
            return@drawWithContent
        }
        val origin = list.localPositionOf(coords, Offset.Zero)
        // Screen centre in the text's own coordinates.
        val cx = viewport.width / 2f - origin.x
        val cy = viewport.height / 2f - origin.y
        val r = min(viewport.width, viewport.height) / 2f * (1 - EDGE_MARGIN)
        val n = layout.lineCount
        val fits = FloatArray(n) { i ->
            val left = layout.getLineLeft(i)
            val right = layout.getLineRight(i)
            val top = layout.getLineTop(i)
            val bottom = layout.getLineBottom(i)
            lineFit(r, abs((left + right) / 2 - cx), abs((top + bottom) / 2 - cy), abs(right - left) / 2, (bottom - top) / 2)
        }
        if (fits.all { it >= 0.999f }) {
            drawContent()
            return@drawWithContent
        }
        val scales = FloatArray(n) { fits[it].coerceAtLeast(LINE_MIN) }
        for (i in 1 until n) scales[i] = min(scales[i], scales[i - 1] + LINE_STEP)
        for (i in n - 2 downTo 0) scales[i] = min(scales[i], scales[i + 1] + LINE_STEP)
        lines.circle.reset()
        lines.circle.addOval(Rect(Offset(cx, cy), r))
        // Generous horizontally (glyph overhang); the first and last band reach beyond the text vertically.
        val wide = size.width
        clipPath(lines.circle) {
            for (i in 0 until n) {
                val alpha = ((fits[i] - LINE_GONE) / (LINE_MIN - LINE_GONE)).coerceIn(0f, 1f)
                if (alpha <= 0f) continue
                val top = if (i == 0) -size.height else layout.getLineTop(i)
                val bottom = if (i == n - 1) 2 * size.height else layout.getLineBottom(i)
                val pivot = Offset((layout.getLineLeft(i) + layout.getLineRight(i)) / 2, (layout.getLineTop(i) + layout.getLineBottom(i)) / 2)
                scale(scales[i], pivot) {
                    clipRect(-wide, top, 2 * wide, bottom) {
                        if (alpha >= 1f) {
                            this@drawWithContent.drawContent()
                        } else drawIntoCanvas { canvas ->
                            lines.paint.alpha = alpha
                            canvas.saveLayer(Rect(-wide, top, 2 * wide, bottom), lines.paint)
                            this@drawWithContent.drawContent()
                            canvas.restore()
                        }
                    }
                }
            }
        }
    }

/** For an item made of several parts (label above a field): the whole item narrows towards the round edge. */
internal fun Modifier.transformedContainer(t: SurfaceTransformation): Modifier =
    graphicsLayer { with(t) { applyContainerTransformation() } }

/** Content inside [transformedContainer]. */
internal fun Modifier.transformedContent(t: SurfaceTransformation): Modifier =
    graphicsLayer { with(t) { applyContentTransformation() } }
