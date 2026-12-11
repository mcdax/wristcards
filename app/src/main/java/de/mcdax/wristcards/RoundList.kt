package de.mcdax.wristcards

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.dp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumn
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnState
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.ScreenScaffoldDefaults
import androidx.wear.compose.material3.ScrollIndicator
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.lazy.ResponsiveTransformationSpec
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.TransformationVariableSpec
import androidx.wear.compose.material3.lazy.rememberTransformationSpec
import androidx.wear.compose.material3.lazy.transformedHeight

/*
 * Lists for the round display, as required by the Wear OS app quality guidelines
 * (Play rejected 1.0.0 for "missing scrollbar" and "content cut off on round screens"):
 * items shrink and narrow towards the top and bottom edge instead of running into it,
 * and a scroll indicator shows the position on the right.
 */

/**
 * Side padding of every list as a share of the screen width, on each side. Wear's default (5.2 %) let the
 * corners of items in the upper and lower third run past the round edge on small watches; Play rejected 1.0.1
 * for that. A wide padding (12 %) fixed it but made texts wrap in the middle of the screen, where there is room.
 * So the padding stays moderate (11 %; 8 % still touched the edge at 55-60 % of the radius, 10 % with very tall items at 130 % font) and the items shrink earlier and further towards the top and bottom edge
 * (see [roundListSpec]); shrinking scales the whole item, so nothing wraps. Checked by ci/round_test.py.
 * Only on round displays: a square or upright display has no edge to stay clear of, there the lists keep
 * Wear's default padding and transformation and use the full width.
 */
private const val SIDE_PADDING = 0.11f

/**
 * Wear's responsive transformation with a taller transition area (items start to shrink further away from the
 * edge) and a smaller end scale than the defaults (small screen: area 35-55 %, scale 0.7; large: 40-60 %, 0.6).
 */
@Composable
private fun roundListSpec(): TransformationSpec = rememberTransformationSpec(
    ResponsiveTransformationSpec.smallScreen(
        minTransitionAreaHeightFraction = 0.45f,
        maxTransitionAreaHeightFraction = 0.65f,
        scale = TransformationVariableSpec(0.6f),
    ),
    ResponsiveTransformationSpec.largeScreen(
        minTransitionAreaHeightFraction = 0.45f,
        maxTransitionAreaHeightFraction = 0.65f,
        scale = TransformationVariableSpec(0.55f),
    ),
)

/** Transformation of the list that is currently being composed; read by the item helpers below. */
private val LocalListSpec = staticCompositionLocalOf<TransformationSpec?> { null }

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
    val round = LocalConfiguration.current.isScreenRound
    val spec = if (round) roundListSpec() else rememberTransformationSpec()
    // Top and bottom: Wear default (share of the screen height), keeps first and last item off the edge.
    val defaults = ScreenScaffoldDefaults.contentPadding
    val side = LocalConfiguration.current.screenWidthDp.dp * SIDE_PADDING
    val padding = if (round) PaddingValues(
        start = side, end = side,
        top = defaults.calculateTopPadding(), bottom = defaults.calculateBottomPadding(),
    ) else defaults
    CompositionLocalProvider(LocalListSpec provides spec) {
        Box(Modifier.fillMaxSize().background(c.background)) {
            TransformingLazyColumn(
                state = state,
                modifier = modifier
                    .fillMaxSize()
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

/** Transformation for Material components (Button, SwitchButton, ...) and the helpers below. */
@Composable
internal fun TransformingLazyColumnItemScope.itemTransformation(): SurfaceTransformation {
    val spec = checkNotNull(LocalListSpec.current) { "only inside RoundList" }
    return remember(spec, this) { SurfaceTransformation(spec) }
}

/** Root of every list item: its height follows the edge transformation. */
@Composable
internal fun TransformingLazyColumnItemScope.itemModifier(): Modifier =
    Modifier.transformedHeight(this, checkNotNull(LocalListSpec.current) { "only inside RoundList" })

/**
 * Plain text items (headers, hints): shrink and fade towards the edge. Keeps its full layout height on purpose:
 * a transformed height would cut the text box shorter than the drawn text, which then overlaps the next item.
 */
@Composable
internal fun TransformingLazyColumnItemScope.textItemModifier(): Modifier {
    val t = itemTransformation()
    return Modifier.graphicsLayer { with(t) { applyContentTransformation() } }
}

/** Own background that narrows towards the round edge like the Material components do. */
internal fun Modifier.transformedBackground(t: SurfaceTransformation, color: Color, shape: Shape): Modifier =
    graphicsLayer { with(t) { applyContainerTransformation() } }
        .paint(t.createContainerPainter(ColorPainter(color), shape), sizeToIntrinsics = false)

/** Content on top of [transformedBackground]. */
internal fun Modifier.transformedContent(t: SurfaceTransformation): Modifier =
    graphicsLayer { with(t) { applyContentTransformation() } }
