package de.mcdax.wristcards

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.ScreenScaffoldDefaults
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Lists for the round display, as required by the Wear OS app quality guidelines
 * (Play rejected 1.0.0 for "missing scrollbar" and "content cut off on round screens"):
 * items have Wear's own transformation, like the lists of the system: they shrink and fade while they pass the
 * top and bottom edge, and a scroll indicator shows the position on the right.
 *
 * Wear's transformation does not keep a row inside the circle by itself: while a row passes the edge, the edge cuts
 * it off, as in the lists of the system. Every row has to be fully readable once it is scrolled towards the middle,
 * the first and the last one too; the content padding of [RoundList] makes room for that. ci/round_test.py checks it.
 *
 * Plain texts ([ListText]: headings, hints, questions) only fade and are fitted line by line instead ([fitLines]):
 * they have no container that could pass the edge, and shrinking a tall text block as a whole makes every line tiny.
 * Each line shrinks only as far as the circle requires where that line is.
 *
 * Only on round displays: a square or upright display has no round edge to keep items away from, there the
 * lists do not transform their items at all ([FlatTransformationSpec]) and behave like a plain list.
 */

/** Share of the radius that stays free between a line of a [ListText] and the round edge. */
private const val EDGE_MARGIN = 0.015f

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
 * Geometry of the list, to locate the lines of a [ListText] on the screen: size in px and the list's own layout
 * coordinates, written when the list is laid out, read while its items are drawn.
 */
private class Viewport(
    val round: Boolean,
    var width: Int = 0,
    var height: Int = 0,
    var coords: LayoutCoordinates? = null,
)

/** Wear's transformation without its shrinking, only the fading: for plain text, see [fitLines]. */
private class FadeOnlySpec(private val base: TransformationSpec) : TransformationSpec by base {
    override fun getTransformedHeight(measuredHeight: Int, scrollProgress: TransformingLazyColumnItemScrollProgress): Int =
        measuredHeight

    override fun GraphicsLayerScope.applyContainerTransformation(scrollProgress: TransformingLazyColumnItemScrollProgress) =
        with(base) { applyContentTransformation(scrollProgress) }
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
    // Not round: a plain list without any edge effect (see FlatTransformation.kt); fitLines is off there too.
    val wear = if (round) rememberTransformationSpec() else FlatTransformationSpec
    val list = remember(wear, round) { ListSpec(wear, Viewport(round = round)) }
    // Wear default: percentage of the screen size, enough to keep first and last item off the edge.
    // On round screens more room at the bottom: the last item can then be scrolled up to where the circle
    // is wide enough, instead of staying shrunk at the bottom edge (e.g. the last entry of the settings).
    val wearPadding = ScreenScaffoldDefaults.contentPadding
    val screenHeight = LocalConfiguration.current.screenHeightDp.dp
    val clockSpace = if (showsClock()) clockSpace() else 0.dp
    val padding = remember(wearPadding, round, screenHeight, clockSpace) {
        PaddingValues(
            start = wearPadding.calculateStartPadding(LayoutDirection.Ltr),
            // The first item starts below the time.
            top = max(wearPadding.calculateTopPadding(), clockSpace),
            end = wearPadding.calculateEndPadding(LayoutDirection.Ltr),
            bottom = if (round) max(wearPadding.calculateBottomPadding(), screenHeight * BOTTOM_PADDING) else wearPadding.calculateBottomPadding(),
        )
    }
    CompositionLocalProvider(LocalListSpec provides list) {
        // The time scrolls away with the list. Scroll bar and padding are our own, and pulling down past the start syncs.
        ScreenScaffold(state, Modifier.background(c.background), scrollIndicator = null, overscrollEffect = null) {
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

@Composable
private fun transformation(): TransformationSpec = checkNotNull(LocalListSpec.current) { "only inside RoundList" }.wear

/** Transformation for Material components (Button, SwitchButton, ...) and the helpers below. */
@Composable
internal fun TransformingLazyColumnItemScope.itemTransformation(): SurfaceTransformation {
    val spec = transformation()
    return remember(spec) { SurfaceTransformation(spec) }
}

/** Root of every list item: its height follows the edge transformation. */
@Composable
internal fun TransformingLazyColumnItemScope.itemModifier(): Modifier = Modifier.transformedHeight(this, transformation())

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
    val spec = remember(list) { FadeOnlySpec(list.wear) }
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
 * (dx + s hw)^2 + (dy + s hh)^2 <= r^2, solved for s.
 */
internal fun lineFit(r: Float, dx: Float, dy: Float, hw: Float, hh: Float): Float {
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
