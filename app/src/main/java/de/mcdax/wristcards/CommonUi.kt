package de.mcdax.wristcards

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.res.stringResource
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
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.LocalContentColor
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.em
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SurfaceTransformation
import androidx.wear.compose.material3.Text

/**
 * Error with a short explanation; "Try again" is the Material 3 EdgeButton at the bottom edge, "Back" (optional)
 * a tonal button below the text.
 */
@Composable
internal fun ErrorNote(title: String, detail: String?, onRetry: () -> Unit, onBack: (() -> Unit)? = null) {
    val scheme = MaterialTheme.colorScheme
    EdgeButtonPage(stringResource(R.string.retry), onRetry) {
        Text("⚠", color = scheme.error, fontSize = 24.sp)
        Text(title, color = scheme.onSurface, fontSize = 15.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center)
        detail?.let {
            Text(it, color = scheme.onSurfaceVariant, fontSize = 11.sp, textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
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

/**
 * Screen with one main action as Material 3's EdgeButton along the bottom edge (it follows the round edge; on a
 * display that is not round it keeps its shape at the bottom) and short content centred in the space above it:
 * finished deck, errors. The content scrolls (crown too) inside that space only, so it never runs under the
 * button: if it does not fit (small watch, large font), it is cut off above the button and can be scrolled.
 * The button is Material's small size, its label [EdgeButtonLabel].
 */
@Composable
internal fun EdgeButtonPage(buttonLabel: String, onButton: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val round = LocalConfiguration.current.isScreenRound
    // Round: the content sits in the wide middle band of the circle; 20 dp keeps e.g. "1 card studied in Flags" on
    // one line at 192 dp, so the undo button still fits above the EdgeButton.
    val side = if (round) 20.dp else 12.dp
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(bottom = EDGE_BUTTON_SMALL_SPACE + EDGE_BUTTON_GAP)) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
                modifier = Modifier
                    .fillMaxSize()
                    .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = scroll), focus)
                    .verticalScroll(scroll)
                    // At least as tall as the space above the button, so short content stays centred in it.
                    .heightIn(min = maxHeight)
                    .padding(start = side, end = side, top = if (round) 20.dp else 12.dp),
                content = content,
            )
        }
        // Only when something is really out of sight (dp to px rounding can leave a pixel of play).
        val minScroll = with(LocalDensity.current) { 1.dp.toPx() }
        if (scroll.maxValue > minScroll) ScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
        EdgeButton(
            onClick = onButton,
            modifier = Modifier.align(Alignment.BottomCenter),
            buttonSize = EdgeButtonSize.Small,
        ) {
            EdgeButtonLabel(buttonLabel)
        }
    }
}

/** Largest size of an EdgeButton label, as [PillButton]. */
private val EDGE_LABEL_MAX = 14.sp

/** Smallest size an EdgeButton label shrinks to while it stays on one line. */
private val EDGE_LABEL_MIN_ONE_LINE = 11.sp

/** Smallest size of a label on two lines: only so it is never cut off by the button's curved edge (large fonts). */
private val EDGE_LABEL_MIN_TWO_LINES = 8.sp

/**
 * Label of an EdgeButton, medium weight without Material's letter spacing like [PillButton]. The label area of
 * the small EdgeButton is narrow (about 92 dp wide at 227 dp, about 75 dp at 192 dp) and low, so the label
 * prefers one line and shrinks from 14 down to 11 sp for it ("Back to decks" stays on one line at 192 dp). Only
 * when even 11 sp is too wide (large font, long translations) it uses two lines, which shrink further until they
 * fit the height of the label area; the label is never cut off.
 */
@Composable
private fun EdgeButtonLabel(label: String) {
    val style = LocalTextStyle.current.copy(
        color = LocalContentColor.current,
        fontWeight = FontWeight.Medium,
        letterSpacing = 0.sp,
        // Relative, so the line height shrinks with the font.
        lineHeight = 1.15.em,
        textAlign = TextAlign.Center,
    )
    val measurer = rememberTextMeasurer()
    BoxWithConstraints(contentAlignment = Alignment.Center) {
        val oneLine = remember(label, style, constraints.maxWidth, measurer) {
            measurer.measure(label, style.copy(fontSize = EDGE_LABEL_MIN_ONE_LINE), maxLines = 1, softWrap = false)
                .size.width <= constraints.maxWidth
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

/** Shown instead of the deck list while signed out: app icon, one sentence, a large sign-in button. */
@Composable
internal fun WelcomeScreen(onSignIn: () -> Unit) {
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
                .padding(horizontal = 30.dp, vertical = 28.dp),
        ) {
            androidx.compose.foundation.Image(
                painter = androidx.compose.ui.res.painterResource(R.mipmap.ic_launcher),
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
        // Only when something is really out of sight (the minimum height leaves a few pixels of play).
        val minScroll = with(LocalDensity.current) { 24.dp.toPx() }
        if (scroll.maxValue > minScroll) ScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
    }
}
