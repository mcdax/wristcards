package de.mcdax.wristcards

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.ui.layout.Layout
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonColors
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.EdgeButton
import androidx.wear.compose.material3.EdgeButtonSize
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.LocalContentColor
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.em
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text
import kotlin.math.ceil
import kotlin.math.sqrt

/**
 * Error with a short explanation; "Try again" is the Material 3 EdgeButton at the bottom edge, "Back" (optional)
 * a tonal button below the text.
 */
@Composable
internal fun ErrorNote(title: String, detail: String?, onRetry: () -> Unit, onBack: (() -> Unit)? = null) {
    val scheme = MaterialTheme.colorScheme
    // Larger texts on larger displays.
    val scale = pageTextScale()
    EdgeButtonPage(stringResource(R.string.retry), onRetry) {
        Text("⚠", color = scheme.error, fontSize = 24.sp * scale)
        Text(title, color = scheme.onSurface, fontSize = 15.sp * scale, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
        detail?.let {
            Text(it, color = scheme.onSurfaceVariant, fontSize = 11.sp * scale, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        onBack?.let { PillButton(stringResource(R.string.back_to_decks), ButtonDefaults.filledTonalButtonColors(), it) }
    }
}

/** Gap between the content of an [EdgeButtonPage] and the space of its EdgeButton (3 dp more to the visible button). */
private val EDGE_BUTTON_GAP = 4.dp

/**
 * Space Material's EdgeButtonSize.Small takes at the bottom edge: the 56 dp button with 3 dp above and below it
 * (the top of its shape is its highest point). Material exposes neither value.
 */
private val EDGE_BUTTON_SMALL_SPACE = 3.dp + 56.dp + 3.dp

/** Height of the pill that replaces the EdgeButton on a display that is not round: the 48 dp touch target. */
private val BOTTOM_PILL_HEIGHT = 48.dp

/** Side padding inside that pill. */
private val BOTTOM_PILL_PADDING = 18.dp

/** Smallest width of that pill, so a short label still gives a button that is easy to hit. */
private val BOTTOM_PILL_MIN_WIDTH = 96.dp

/** Margin below that pill and on its sides. */
private val BOTTOM_PILL_MARGIN = 8.dp

/**
 * Screen with one main action at the bottom and short content centred in the space above it: finished deck,
 * errors. On a round display the action is Material 3's EdgeButton (small size), whose bottom follows the round
 * edge. Its shape is fixed, so on a display that is not round (square Wear OS watch, upright watch without Wear OS)
 * it would look like a circle segment; there it is a Material 3 Button instead, a pill as wide as its label,
 * centred at the bottom with a small margin, same colours. Both use the same label ([ButtonLabelText]). The content
 * scrolls (crown too) inside the space above the button only, so it never runs under the button: if it does not fit
 * (small watch, large font), it is cut off above the button and can be scrolled.
 *
 * [below], if given, is a secondary action between the content and the button: the content stays centred and
 * [below] sits exactly midway between the content's last line and the button's top (on a round display the top of
 * the EdgeButton's shape), so it has as much room above as below; where that does not fit, see [placeBelow].
 * [firstLineWidth] (px, read after the content is measured; used only with [below]) keeps the content's first line low
 * enough on a round display that the edge does not cut it off.
 */
@Composable
internal fun EdgeButtonPage(
    buttonLabel: String,
    onButton: () -> Unit,
    below: (@Composable () -> Unit)? = null,
    firstLineWidth: () -> Float = { 0f },
    content: @Composable ColumnScope.() -> Unit,
) {
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val round = LocalConfiguration.current.isScreenRound
    // Round: the content sits in the wide middle band of the circle; 20 dp keeps e.g. "1 card studied in Flags" on
    // one line at 192 dp, so the undo button still fits above the EdgeButton.
    val side = if (round) 20.dp else 12.dp
    val colors = ButtonDefaults.buttonColors()
    val top = if (round) 20.dp else if (showsClock()) clockSpace() else 12.dp
    // The time at the top scrolls away with the content.
    ScreenScaffold(scroll, scrollIndicator = null, overscrollEffect = null) {
    BoxWithConstraints(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        val pageWidthPx = constraints.maxWidth
        // Widest the pill's label can get: the page minus the pill's margins and padding.
        val pillLabelMaxWidth = maxWidth - BOTTOM_PILL_MARGIN * 2 - BOTTOM_PILL_PADDING * 2
        // Round: the EdgeButton's space is fixed and reserved by padding. Not round: the pill sits below the
        // content in the same column, so the content gets exactly the height the pill leaves.
        Column(Modifier.fillMaxSize().padding(bottom = if (round) EDGE_BUTTON_SMALL_SPACE + EDGE_BUTTON_GAP else 0.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val scrolling = Modifier
                    .fillMaxSize()
                    .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = scroll), focus)
                    .verticalScroll(scroll)
                    // At least as tall as the space above the button, so short content stays centred in it.
                    .heightIn(min = maxHeight)
                    .padding(start = side, end = side, top = top)
                if (below == null) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                        modifier = scrolling,
                        content = content,
                    )
                } else {
                    // The content centred as without [below] (so it stays put when [below] goes), [below] midway
                    // between it and the button; see [placeBelow]. The bottom of this area is still [buttonGap]
                    // above the button's top.
                    val density = LocalDensity.current
                    val buttonGapPx = with(density) { (if (round) EDGE_BUTTON_GAP + 3.dp else EDGE_BUTTON_GAP).roundToPx() }
                    val minGapPx = with(density) { BELOW_MIN_GAP.roundToPx() } + buttonGapPx
                    Layout(
                        content = {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                content = content,
                            )
                            Box { below() }
                        },
                        modifier = scrolling,
                    ) { measurables, constraints ->
                        val loose = constraints.copy(minWidth = 0, minHeight = 0)
                        val block = measurables[0].measure(loose)
                        val chip = measurables[1].measure(loose)
                        val minTop = if (round) (roundTop(pageWidthPx, firstLineWidth()) - 20.dp.roundToPx()).coerceAtLeast(0) else 0
                        // minHeight: the space above the button (heightIn above, minus the top padding).
                        val place = placeBelow(constraints.minHeight, block.height, chip.height, buttonGapPx, minGapPx, minTop)
                        val width = constraints.maxWidth
                        layout(width, maxOf(place.height, constraints.minHeight)) {
                            block.place((width - block.width) / 2, place.contentTop)
                            chip.place((width - chip.width) / 2, place.belowTop)
                        }
                    }
                }
            }
            if (!round) {
                Button(
                    onClick = onButton,
                    modifier = Modifier
                        .align(Alignment.CenterHorizontally)
                        .padding(start = BOTTOM_PILL_MARGIN, end = BOTTOM_PILL_MARGIN, top = EDGE_BUTTON_GAP, bottom = BOTTOM_PILL_MARGIN)
                        .heightIn(min = BOTTOM_PILL_HEIGHT),
                    colors = colors,
                    contentPadding = PaddingValues(horizontal = BOTTOM_PILL_PADDING, vertical = 4.dp),
                ) {
                    // The minimum width sits on the label, which centres itself in it: Material's button row
                    // would put a short label at its start. Material's Button asks its content for its intrinsic
                    // width, which a BoxWithConstraints cannot answer (it throws), so the label gets its widest
                    // width from the page instead of from its constraints.
                    Box(Modifier.widthIn(min = BOTTOM_PILL_MIN_WIDTH - BOTTOM_PILL_PADDING * 2), contentAlignment = Alignment.Center) {
                        ButtonLabelText(buttonLabel, with(LocalDensity.current) { pillLabelMaxWidth.roundToPx() })
                    }
                }
            }
        }
        // Only when something is really out of sight (dp to px rounding can leave a pixel of play).
        val minScroll = with(LocalDensity.current) { 1.dp.toPx() }
        if (scroll.maxValue > minScroll) ScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
        if (round) {
            EdgeButton(
                onClick = onButton,
                modifier = Modifier.align(Alignment.BottomCenter),
                buttonSize = EdgeButtonSize.Small,
                colors = colors,
            ) {
                EdgeButtonLabel(buttonLabel)
            }
        }
    }
    }
}

/** Least free space between the content of an [EdgeButtonPage] and its secondary action, and below that action. */
private val BELOW_MIN_GAP = 6.dp

/** Where [EdgeButtonPage] puts its content and its secondary action ("below"), in px from the top of its area. */
internal data class BelowPlacement(val contentTop: Int, val belowTop: Int, val height: Int)

/**
 * Places the content ([content] high) and the secondary action ([below] high) in an [area] high space whose bottom
 * is [buttonGap] above the top of the button. The content is centred in the area, as it is without the action, and
 * the action sits exactly midway between the content and the button's top. Where that leaves less than [minGap] on
 * either side of the action, the content moves up so both gaps are [minGap]; if even that does not fit, the content
 * starts at [minTop] (never higher) and the page scrolls ([BelowPlacement.height] is then larger than [area]).
 */
internal fun placeBelow(area: Int, content: Int, below: Int, buttonGap: Int, minGap: Int, minTop: Int = 0): BelowPlacement {
    val span = area + buttonGap
    val centredTop = (area - content) / 2
    val centredGap = (span - centredTop - content - below) / 2
    if (centredTop >= minTop && centredGap >= minGap) {
        return BelowPlacement(centredTop, centredTop + content + centredGap, area)
    }
    val raisedTop = span - content - below - 2 * minGap
    if (raisedTop >= minTop) return BelowPlacement(raisedTop, raisedTop + content + minGap, area)
    return BelowPlacement(minTop, minTop + content + minGap, minTop + content + 2 * minGap + below - buttonGap)
}

/** Distance from the top, in px, from which on a centred line [width] wide fits into a circle of [diameter]. */
internal fun roundTop(diameter: Int, width: Float): Int {
    val radius = diameter / 2f
    val half = (width / 2).coerceAtMost(radius)
    return ceil(radius - sqrt(radius * radius - half * half)).toInt()
}

/** Width the texts of the finished and error screens are made for; they keep their sizes there and below. */
private const val PAGE_TEXT_BASE_WIDTH = 192f

/** Width at which those texts reach [PAGE_TEXT_MAX_SCALE]. */
private const val PAGE_TEXT_FULL_WIDTH = 227f

/** Largest factor for those texts, so they do not grow without end on large watches. */
private const val PAGE_TEXT_MAX_SCALE = 1.2f

/**
 * Factor for the texts of the finished and error screens, so they fill larger displays: 1 at [PAGE_TEXT_BASE_WIDTH]
 * dp and below, rising linearly to [PAGE_TEXT_MAX_SCALE] at [PAGE_TEXT_FULL_WIDTH] dp and capped there. A large
 * system font ([fontScale] above 1) already makes the texts bigger, while the room only grows with the width; the
 * factor then shrinks so that system font times factor stays within the width's factor, but never below 1 (such
 * text scrolls as before).
 */
internal fun pageTextScale(screenWidthDp: Int, fontScale: Float): Float {
    val progress = ((screenWidthDp - PAGE_TEXT_BASE_WIDTH) / (PAGE_TEXT_FULL_WIDTH - PAGE_TEXT_BASE_WIDTH)).coerceIn(0f, 1f)
    val byWidth = 1f + (PAGE_TEXT_MAX_SCALE - 1f) * progress
    return (byWidth / fontScale.coerceAtLeast(1f)).coerceIn(1f, byWidth)
}

/** [pageTextScale] for the current display and system font. */
@Composable
internal fun pageTextScale(): Float =
    pageTextScale(LocalConfiguration.current.screenWidthDp, LocalDensity.current.fontScale)

/** Largest size of an EdgeButton label, as [PillButton]. */
private val EDGE_LABEL_MAX = 14.sp

/** Smallest size an EdgeButton label shrinks to while it stays on one line. */
private val EDGE_LABEL_MIN_ONE_LINE = 11.sp

/** Smallest size of a label on two lines: only so it is never cut off by the button's curved edge (large fonts). */
private val EDGE_LABEL_MIN_TWO_LINES = 8.sp

/**
 * Label of the button of an [EdgeButtonPage], medium weight without Material's letter spacing like [PillButton]. The label area of
 * the small EdgeButton is narrow (about 92 dp wide at 227 dp, about 75 dp at 192 dp) and low, so the label
 * prefers one line and shrinks from 14 down to 11 sp for it ("Back to decks" stays on one line at 192 dp). Only
 * when even 11 sp is too wide (large font, long translations) it uses two lines, which shrink further until they
 * fit the height of the label area; the label is never cut off.
 */
@Composable
private fun EdgeButtonLabel(label: String) {
    BoxWithConstraints(contentAlignment = Alignment.Center) {
        ButtonLabelText(label, constraints.maxWidth)
    }
}

/**
 * The text of [EdgeButtonLabel] for a label area at most [maxWidthPx] wide. Without a SubcomposeLayout, so it also
 * works inside Material's Button, which measures its content's intrinsic width.
 */
@Composable
private fun ButtonLabelText(label: String, maxWidthPx: Int) {
    val style = LocalTextStyle.current.copy(
        color = LocalContentColor.current,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp,
        // The size its intrinsic width is measured at (autoSize sets the size it is drawn at): Material's Button
        // is as wide as that.
        fontSize = EDGE_LABEL_MAX,
        // Relative, so the line height shrinks with the font.
        lineHeight = 1.15.em,
        textAlign = TextAlign.Center,
    )
    val measurer = rememberTextMeasurer()
    val oneLine = remember(label, style, maxWidthPx, measurer) {
        measurer.measure(label, style.copy(fontSize = EDGE_LABEL_MIN_ONE_LINE), maxLines = 1, softWrap = false)
            .size.width <= maxWidthPx
    }
    BasicText(
        label,
        style = style,
        maxLines = if (oneLine) 1 else 2,
        softWrap = !oneLine,
        autoSize = TextAutoSize.StepBased(
            minFontSize = if (oneLine) EDGE_LABEL_MIN_ONE_LINE else EDGE_LABEL_MIN_TWO_LINES,
            maxFontSize = EDGE_LABEL_MAX,
            stepSize = 0.5.sp,
        ),
    )
}

/**
 * Smallest height of a [PillButton]. Material's Button asks for 52 dp; the pill is as tall as its content
 * (about 38 dp for one line), as before the switch to Material. Any value above 0 replaces Material's minimum.
 */
private val PILL_MIN_HEIGHT = 36.dp

/**
 * Material 3 Button at the size of the app's former pill: 14 sp label without Material's letter spacing, 18 dp
 * side and 10 dp top and bottom padding, no 52 dp minimum height. As wide as its label (long labels wrap centred
 * inside the button), so on a round display it stays clear of the edge. [transformation] for list items.
 */
@Composable
internal fun PillButton(
    label: String,
    colors: ButtonColors,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    transformation: SurfaceTransformation? = null,
) {
    Button(
        onClick = onClick,
        modifier = modifier.heightIn(min = PILL_MIN_HEIGHT),
        transformation = transformation,
        colors = colors,
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 10.dp),
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp, letterSpacing = 0.sp),
            textAlign = TextAlign.Center,
        )
    }
}

/** There is little room at the bottom of the round display: keep hints high and narrow enough to stay fully visible. */
internal val TOAST_BOTTOM = 36.dp
internal val TOAST_MAX_WIDTH = 150.dp

/** Short hint at the bottom; wraps to a second line if needed instead of being cut off at the edge. */
@Composable
internal fun Toast(text: String, modifier: Modifier = Modifier) {
    val c = LocalAnkiColors.current
    Text(
        text,
        color = c.text,
        fontSize = 12.sp,
        lineHeight = 15.sp,
        textAlign = TextAlign.Center,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
            .widthIn(max = TOAST_MAX_WIDTH)
            .clip(RoundedCornerShape(16.dp))
            .background(c.surface.copy(alpha = 0.95f))
            .padding(horizontal = 12.dp, vertical = 6.dp),
    )
}

/** Secondary action without a container: accent text with a comfortable touch height. */
@Composable
internal fun TextLink(label: String, onClick: () -> Unit) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 40.dp)
            .padding(horizontal = 12.dp, vertical = 4.dp),
    ) {
        Text(label, color = LocalAnkiColors.current.accent, fontSize = 13.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
    }
}

/**
 * Shown instead of the deck list while signed out. With [onPhoneSetup]: "Set up on phone" and, below it, the manual
 * sign-in; while a phone sign-in is still running ([signingIn]) neither. Without: app icon, a large sign-in button
 * and one sentence.
 */
@Composable
internal fun WelcomeScreen(onSignIn: () -> Unit, onPhoneSetup: (() -> Unit)? = null, signingIn: Boolean = false) {
    HideClock()
    val c = LocalAnkiColors.current
    // Scrollable: on small watches or with a large system font the sign-in button would otherwise be cut off.
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val screenDp = LocalConfiguration.current.screenHeightDp
    Box(Modifier.fillMaxSize().background(c.background)) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
            modifier = Modifier
                .fillMaxSize()
                .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = scroll), focus)
                .verticalScroll(scroll)
                // At least screen height so short content stays centered; longer content scrolls.
                .heightIn(min = screenDp.dp)
                .padding(horizontal = if (onPhoneSetup == null) 30.dp else 22.dp, vertical = if (onPhoneSetup == null) 28.dp else 20.dp),
        ) {
            if (onPhoneSetup != null) PhoneSetupWelcome(onSignIn, onPhoneSetup, signingIn) else ManualWelcome(onSignIn, screenDp)
        }
        // Only when something is really out of sight (the minimum height leaves a few pixels of play).
        val minScroll = with(LocalDensity.current) { 24.dp.toPx() }
        if (scroll.maxValue > minScroll) ScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
    }
}

@Composable
private fun ManualWelcome(onSignIn: () -> Unit, screenDp: Int) {
    val c = LocalAnkiColors.current
    androidx.compose.foundation.Image(
        painter = androidx.compose.ui.res.painterResource(R.drawable.logo),
        contentDescription = null,
        modifier = Modifier.size(if (screenDp < 200) 44.dp else 56.dp),
    )
    Text(
        stringResource(R.string.sign_in),
        color = c.background,
        fontSize = 16.sp,
        fontWeight = FontWeight.Medium,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(50))
            .background(c.accent)
            .clickable(onClick = onSignIn)
            .padding(vertical = 14.dp),
    )
    // Below the button: the action stays visible without scrolling, the explanation may need a scroll.
    Text(stringResource(R.string.welcome_text), color = c.text, fontSize = 13.sp, textAlign = TextAlign.Center)
}

@Composable
private fun PhoneSetupWelcome(onSignIn: () -> Unit, onPhoneSetup: () -> Unit, signingIn: Boolean) {
    val c = LocalAnkiColors.current
    val scale = pageTextScale()
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.app_name), color = c.text, fontSize = 16.sp * scale, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
        Text(stringResource(R.string.welcome_text), color = c.textDim, fontSize = 11.sp * scale, textAlign = TextAlign.Center)
        if (signingIn) {
            Text(stringResource(R.string.signing_in), color = c.accent, fontSize = 14.sp * scale, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 10.dp))
        } else {
            Button(
                onClick = onPhoneSetup,
                modifier = Modifier.padding(top = 4.dp).heightIn(min = 48.dp),
                colors = ButtonDefaults.buttonColors(),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Icon(painterResource(R.drawable.ic_phone), contentDescription = null, modifier = Modifier.padding(end = 6.dp).size(18.dp))
                Text(
                    stringResource(R.string.setup_on_phone),
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 14.sp, letterSpacing = 0.sp),
                    textAlign = TextAlign.Center,
                    modifier = Modifier.weight(1f, fill = false),
                )
            }
            TextLink(stringResource(R.string.sign_in_on_watch), onSignIn)
        }
    }
}
