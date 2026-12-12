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
import androidx.compose.ui.draw.paint
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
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
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.TransformedContainerPainterScope
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight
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
 * circle requires at the place where the item currently is ([edgeFit]), and its height in the list shrinks
 * by the same factor, so the gaps between items stay the same. In the middle of the screen items keep the
 * full width of Wear's default padding, so texts do not wrap earlier than on a square screen.
 */

/** Share of the radius that stays free between an item's corners and the round edge. */
private const val EDGE_MARGIN = 0.015f

/**
 * Items are never scaled below this for the circle's sake: an item that is half scrolled out through the top
 * or bottom would otherwise shrink to a dot. Below this the edge cuts it off, as in every scrolling list.
 */
private const val MIN_FIT = 0.5f

/** Bottom content padding of round lists as a share of the screen height, see [RoundList]. */
private const val BOTTOM_PADDING = 0.22f

/**
 * Geometry of the list in px. Size is written when the list is laid out, read while its items are measured
 * and drawn; [sidePadding] is the list's left plus right content padding.
 */
private class Viewport(var width: Int = 0, var height: Int = 0, var sidePadding: Float = 0f, var round: Boolean = false)

/**
 * Largest scale (at most [wearScale], the scale of Wear's own transformation) at which an item fits into the
 * round display at its current position.
 *
 * The item is [width] px wide (unscaled) and its centre lies [shift] px beside the screen centre. The list gives
 * its position as [progress]: top and bottom as fractions of the list height, computed with the unscaled
 * height. Items are laid out from the middle outwards, so the edge nearer to the centre is exact; the scaled
 * item starts there (top edge for items in the lower half, bottom edge in the upper half) and is s * height
 * tall. Its outer corners must stay inside the circle:
 * (shift + s * width/2)^2 + (c + s * height)^2 <= r^2, with c = signed distance of that exact edge from the
 * screen centre, positive towards the outside; solved for s.
 */
private fun edgeFit(
    viewport: Viewport,
    progress: TransformingLazyColumnItemScrollProgress,
    width: Float,
    shift: Float,
    wearScale: Float,
): Float {
    if (!viewport.round || viewport.height == 0 || progress.isUnspecified || width <= 0f) return wearScale
    val h = viewport.height.toFloat()
    val top = progress.topOffsetFraction * h
    val bottom = progress.bottomOffsetFraction * h
    val c = if (top + bottom > h) top - h / 2 else h / 2 - bottom
    val r = min(viewport.width, viewport.height) / 2f * (1 - EDGE_MARGIN)
    val a = bottom - top
    val b = width / 2
    // (a^2 + b^2) s^2 + 2 (c a + shift b) s + c^2 + shift^2 - r^2 = 0
    val qa = a * a + b * b
    val qb = c * a + shift * b
    val qc = c * c + shift * shift - r * r
    val disc = qb * qb - qa * qc
    val fit = if (disc <= 0f) 0f else (-qb + sqrt(disc)) / qa
    return min(wearScale, fit.coerceAtLeast(MIN_FIT))
}

/** Measured width in px of a centred item narrower than the list (plain text); written while it is measured. */
private class ItemWidth(var px: Int = 0)

/**
 * Wear's transformation plus [edgeFit]: the item (container with its content) is scaled by the smaller of both
 * factors, and its height in the list by the same factor, so the gaps to the neighbours stay the same.
 * [indent]: left padding in px of an item that is otherwise as wide as the list.
 * [wearShrink] false: the item does not take part in Wear's shrinking towards the top and bottom and only
 * shrinks when it would reach the round edge; it still fades like the other items. For plain text (headings,
 * hints: they would get small for nothing at the top of a page) and input fields (the keyboard opens on tap,
 * a small field only makes the value hard to read).
 * [width]: measured width of a centred item narrower than the list (plain text); null = as wide as the list.
 */
private class EdgeFitSpec(
    private val base: TransformationSpec,
    private val viewport: Viewport,
    private val indent: Float,
    private val wearShrink: Boolean = true,
    private val width: ItemWidth? = null,
) : TransformationSpec {
    private fun scale(measuredHeight: Int, progress: TransformingLazyColumnItemScrollProgress, wearScale: Float): Float {
        if (measuredHeight <= 0) return wearScale
        val w = width?.px?.takeIf { it > 0 }?.toFloat() ?: (viewport.width - viewport.sidePadding - indent)
        return edgeFit(viewport, progress, w, indent / 2, if (wearShrink) wearScale else 1f)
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
    content: TransformingLazyColumnScope.() -> Unit,
) {
    val c = LocalAnkiColors.current
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val wear = rememberTransformationSpec()
    val round = LocalConfiguration.current.isScreenRound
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
    CompositionLocalProvider(LocalListSpec provides list) {
        Box(Modifier.fillMaxSize().background(c.background)) {
            TransformingLazyColumn(
                state = state,
                modifier = modifier
                    .fillMaxSize()
                    .onSizeChanged { list.viewport.width = it.width; list.viewport.height = it.height }
                    .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = state), focus),
                contentPadding = padding,
                verticalArrangement = Arrangement.spacedBy(5.dp),
                // Rotary input comes from the modifier above (with our own focus requester).
                rotaryScrollableBehavior = null,
                content = content,
            )
            ScrollIndicator(state, Modifier.align(Alignment.CenterEnd))
        }
    }
}

/** Transformation of one item: Wear's plus the circle fit; [indent] as in [itemTransformation]. */
@Composable
private fun TransformingLazyColumnItemScope.rememberItemSpec(indent: Dp, wearShrink: Boolean): TransformationSpec {
    val list = checkNotNull(LocalListSpec.current) { "only inside RoundList" }
    val px = with(LocalDensity.current) { indent.toPx() }
    return remember(list, px, wearShrink) { EdgeFitSpec(list.wear, list.viewport, px, wearShrink) }
}

/**
 * Transformation for Material components (Button, SwitchButton, ...) and the helpers below.
 * [indent]: left padding of an item that is otherwise as wide as the list (subdecks), so the circle check
 * knows that its right corners lie further out. [wearShrink] false: only shrink where the round edge requires it
 * (input fields, see [EdgeFitSpec]). Pass the same to [itemModifier].
 */
@Composable
internal fun TransformingLazyColumnItemScope.itemTransformation(indent: Dp = 0.dp, wearShrink: Boolean = true): SurfaceTransformation {
    val spec = rememberItemSpec(indent, wearShrink)
    return remember(spec) { SurfaceTransformation(spec) }
}

/** Root of every list item: its height follows the edge transformation. */
@Composable
internal fun TransformingLazyColumnItemScope.itemModifier(indent: Dp = 0.dp, wearShrink: Boolean = true): Modifier =
    Modifier.transformedHeight(this, rememberItemSpec(indent, wearShrink))

/**
 * Plain text items (headings, hints): fade towards the edge and only shrink when the text itself would reach
 * the round edge. The item is as wide as its text (no fillMaxWidth after this), centred by the list.
 */
@Composable
internal fun TransformingLazyColumnItemScope.textItemModifier(): Modifier {
    val list = checkNotNull(LocalListSpec.current) { "only inside RoundList" }
    val width = remember { ItemWidth() }
    val spec = remember(list) { EdgeFitSpec(list.wear, list.viewport, 0f, wearShrink = false, width = width) }
    val scope = this
    return Modifier.transformedHeight(this, spec)
        // Records the text's width before transformedHeight asks the spec for the height.
        .layout { measurable, constraints ->
            val placeable = measurable.measure(constraints)
            width.px = placeable.width
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        }
        .graphicsLayer {
            val progress = with(scope) { scrollProgress }
            with(spec) { applyContainerTransformation(progress) }
        }
}

/** Own background that narrows towards the round edge like the Material components do. */
internal fun Modifier.transformedBackground(t: SurfaceTransformation, color: Color, shape: Shape): Modifier =
    graphicsLayer { with(t) { applyContainerTransformation() } }
        .paint(t.createContainerPainter(ColorPainter(color), shape), sizeToIntrinsics = false)

/** For an item made of several parts (label above a field): the whole item narrows towards the round edge. */
internal fun Modifier.transformedContainer(t: SurfaceTransformation): Modifier =
    graphicsLayer { with(t) { applyContainerTransformation() } }

/** Content on top of [transformedBackground] or inside [transformedContainer]. */
internal fun Modifier.transformedContent(t: SurfaceTransformation): Modifier =
    graphicsLayer { with(t) { applyContentTransformation() } }
