package de.mcdax.wristcards

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.Spacer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.ScrollIndicatorDefaults

/*
 * Scroll bar of every scrolling screen. Round displays get Wear's ScrollIndicator, an arc along the edge. Wear
 * Material 3 (1.7.2) draws that arc on every display, although its docs promise a straight line on square ones;
 * on a display that is not round the arc sits in the middle of the straight side and looks broken. There this
 * draws a straight bar instead, with Wear's colors, width and thumb sizing.
 */

/** Smallest and largest share of the track the thumb covers (as Wear's indicator, so long lists stay grabbable). */
internal const val THUMB_MIN = 0.3f
internal const val THUMB_MAX = 0.7f

/** Share of the available height the straight track covers, centered. */
internal const val TRACK_HEIGHT = 0.8f

/** Smallest gap above and below the track, clear of the slightly rounded corners of square watches. */
private val TRACK_MARGIN = 14.dp

/**
 * Top and bottom of the straight track in a bar of [height] (px): [TRACK_HEIGHT] of it, centered, but at least
 * [margin] (px) from either end. A bar too short for both margins gets no track (top == bottom).
 */
internal fun trackSpan(height: Float, margin: Float): Pair<Float, Float> {
    if (height <= 0f) return 0f to 0f
    val gap = maxOf(height * (1f - TRACK_HEIGHT) / 2, margin).coerceAtMost(height / 2)
    return gap to height - gap
}

/** Share of the track the thumb covers: the visible share of the content, within [THUMB_MIN]..[THUMB_MAX]. */
internal fun thumbSize(visible: Float, total: Float): Float =
    if (total <= 0f) THUMB_MAX else (visible / total).coerceIn(THUMB_MIN, THUMB_MAX)

/** Top and bottom of the thumb as shares of the track, for a scroll [position] (0 = start, 1 = end) and [size]. */
internal fun thumbSpan(position: Float, size: Float): Pair<Float, Float> {
    val top = position.coerceIn(0f, 1f) * (1f - size)
    return top to top + size
}

/**
 * Scroll position of a list (0 = start, 1 = end) from the visible range in items: [first] and [last] are item
 * indices with the visible part of the first and last visible item as fraction (see [firstItemDecimal]).
 */
internal fun listPosition(first: Float, last: Float, total: Int): Float {
    val after = total - last
    return if (first + after <= 0f) 0f else (first / (first + after)).coerceIn(0f, 1f)
}

/**
 * Index of the first visible item plus the share of it that is scrolled out at the top. [padding] is the list's
 * top padding, counted as part of the first item (so the list start reads 0 only while the padding is visible).
 */
internal fun firstItemDecimal(index: Int, offset: Int, height: Int, padding: Int): Float {
    val hidden = -(offset - padding).coerceAtMost(0)
    return index + hidden.toFloat() / (height + padding).coerceAtLeast(1)
}

/** Index of the last visible item plus the share of it that is visible; [padding] as in [firstItemDecimal]. */
internal fun lastItemDecimal(index: Int, offset: Int, height: Int, padding: Int, viewport: Int): Float {
    val shown = (viewport - offset).coerceIn(0, height + padding)
    return index + shown.toFloat() / (height + padding).coerceAtLeast(1)
}

/** Scroll bar for a [RoundList]. */
@Composable
internal fun ScrollBar(state: TransformingLazyColumnState, modifier: Modifier = Modifier) {
    if (LocalConfiguration.current.isScreenRound) {
        ScrollIndicator(state, modifier)
        return
    }
    // As Wear's indicator: the thumb size is taken anew only when the number of items changes, otherwise items
    // of different heights would make it jump while scrolling.
    val sizeCache = remember(state) { ThumbSizeCache() }
    StraightBar(modifier) {
        val info = state.layoutInfo
        val visible = info.visibleItems
        if (visible.isEmpty()) return@StraightBar null
        val first = visible.first().let {
            firstItemDecimal(it.index, it.offset, it.transformedHeight, if (it.index == 0) info.beforeContentPadding else 0)
        }
        val last = visible.last().let {
            val padding = if (it.index == info.totalItemsCount - 1) info.afterContentPadding else 0
            lastItemDecimal(it.index, it.offset, it.transformedHeight, padding, info.viewportSize.height)
        }
        val size = sizeCache.get(info.totalItemsCount) { thumbSize(last - first, info.totalItemsCount.toFloat()) }
        thumbSpan(listPosition(first, last, info.totalItemsCount), size)
    }
}

/** Scroll bar for a screen scrolled with [androidx.compose.foundation.verticalScroll]. */
@Composable
internal fun ScrollBar(state: ScrollState, modifier: Modifier = Modifier) {
    if (LocalConfiguration.current.isScreenRound) {
        ScrollIndicator(state, modifier)
        return
    }
    StraightBar(modifier) {
        val viewport = state.viewportSize.toFloat()
        val position = if (state.maxValue == 0) 0f else state.value.toFloat() / state.maxValue
        thumbSpan(position, thumbSize(viewport, viewport + state.maxValue))
    }
}

private class ThumbSizeCache {
    private var count = -1
    private var size = 0f

    fun get(count: Int, compute: () -> Float): Float {
        if (count != this.count) {
            this.count = count
            size = compute()
        }
        return size
    }
}

/**
 * Straight vertical track at the end side of the screen with the thumb on top. [thumb] returns the thumb's top and
 * bottom as shares of the track (null: nothing to show yet); it is read while drawing, so scrolling only redraws.
 * The bar fills the height of the screen's content area (below the status bar of Android watches without Wear OS,
 * see MainActivity) and draws the track within it, see [trackSpan].
 */
@Composable
private fun StraightBar(modifier: Modifier, thumb: () -> Pair<Float, Float>?) {
    val colors = ScrollIndicatorDefaults.colors()
    // Wear's indicator: 5 dp wide, 6 dp from 225 dp screen height on, 2 dp from the edge.
    val width = if (LocalConfiguration.current.screenHeightDp >= 225) 6.dp else 5.dp
    Spacer(
        modifier
            .padding(end = 2.dp)
            .width(width)
            .fillMaxHeight()
            .drawBehind {
                val span = thumb() ?: return@drawBehind
                val track = trackSpan(size.height, TRACK_MARGIN.toPx())
                drawSegment(track, 0f, 1f, colors.trackColor)
                drawSegment(track, span.first, span.second, colors.indicatorColor)
            },
    )
}

/** Rounded line from [from] to [to] (shares of the [track], top and bottom in px), as wide as the bar. */
private fun DrawScope.drawSegment(track: Pair<Float, Float>, from: Float, to: Float, color: Color) {
    // The round caps stick out by half the width; keep them inside the track.
    val cap = size.width / 2
    val usable = track.second - track.first - 2 * cap
    if (usable <= 0f) return
    val x = size.width / 2
    val top = track.first + cap
    drawLine(
        color,
        Offset(x, top + from * usable),
        Offset(x, top + to * usable),
        strokeWidth = size.width,
        cap = StrokeCap.Round,
    )
}
