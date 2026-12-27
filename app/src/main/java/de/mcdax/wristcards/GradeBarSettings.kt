package de.mcdax.wristcards

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text

// The settings pages of the rating buttons, for the bar and for the round buttons. All show the real buttons, in their
// real size and place, as a live preview.

/** Crown movement for one dp: a click of a watch bezel is about 64 dp, fine crowns report small fractions of it. */
private val CROWN_STEP = 48.dp

/** Names of the rating buttons from left to right, or "Off". */
@Composable
internal fun gradeNames(grades: List<Grade>): String =
    if (grades.isEmpty()) stringResource(R.string.opt_off) else grades.map { stringResource(it.label) }.joinToString(" · ")

/**
 * Which rating buttons there are and in which order, without dragging: every rating is a switch, and switching one on
 * adds it at the right end. "All off" starts over, so any order takes at most five taps.
 */
@Composable
internal fun GradeButtonsScreen() {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val s by store.flow.collectAsState()
    val c = LocalAnkiColors.current
    PreviewList(s) {
        item { Header(R.string.set_buttons) }
        item { Note(R.string.buttons_order_hint) }
        items(Grade.entries, key = { it.name }) { grade ->
            val position = s.gradeButtons.indexOf(grade)
            SwitchButton(
                checked = position >= 0,
                onCheckedChange = { store.update { it.copy(gradeButtons = it.gradeButtons.toggle(grade)) } },
                colors = switchColors(),
                modifier = itemModifier().fillMaxWidth(),
                transformation = itemTransformation(),
                // Always there, so the rows keep their height and stay under the finger.
                secondaryLabel = {
                    Text(if (position >= 0) stringResource(R.string.buttons_position, position + 1) else stringResource(R.string.opt_off))
                },
                label = { Text(stringResource(grade.label)) },
            )
        }
        if (s.gradeButtons.isNotEmpty()) item {
            Button(
                onClick = { store.update { it.copy(gradeButtons = emptyList()) } },
                colors = ButtonDefaults.buttonColors(containerColor = c.surface, contentColor = c.text),
                modifier = itemModifier().fillMaxWidth(),
                transformation = itemTransformation(),
                label = { Text(stringResource(R.string.buttons_all_off), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
            )
        }
        if (!s.canRate) item { Warning(R.string.cannot_rate) }
    }
}

/** Names of the two styles. */
internal val GradeStyle.label: Int
    @StringRes get() = when (this) {
        GradeStyle.BAR -> R.string.style_bar
        GradeStyle.ROUND -> R.string.style_round
    }

/** Bar or round buttons. */
@Composable
internal fun GradeStyleScreen() = PreviewChoiceScreen(
    R.string.set_button_style, GradeStyle.entries, { it.label }, get = { it.gradeStyle }, set = { s, v -> s.copy(gradeStyle = v) },
)

/** Names of what can be on the buttons. */
internal val GradeLabel.label: Int
    @StringRes get() = when (this) {
        GradeLabel.WORD_AND_TIME -> R.string.labels_words_times
        GradeLabel.WORD -> R.string.labels_words
        GradeLabel.TIME -> R.string.labels_times
        GradeLabel.SYMBOL -> R.string.labels_symbols
        GradeLabel.NONE -> R.string.labels_none
    }

/** What is on the buttons: words, times, both, symbols or only the colours. */
@Composable
internal fun GradeLabelScreen() = PreviewChoiceScreen(
    R.string.set_button_labels, GradeLabel.entries, { it.label }, get = { it.gradeLabel }, set = { s, v -> s.withGradeLabel(v) },
)

/** One of [options]. Unlike other choices the page stays open: the buttons below change at once. */
@Composable
private fun <T : Enum<T>> PreviewChoiceScreen(
    @StringRes title: Int,
    options: List<T>,
    label: (T) -> Int,
    get: (AppSettings) -> T,
    set: (AppSettings, T) -> AppSettings,
) {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val s by store.flow.collectAsState()
    // Opens at the chosen row, which could lie below the buttons otherwise; the first one is in view below the title.
    val start = remember { options.indexOf(get(s)).let { if (it == 0) 0 else it + 1 } }
    PreviewList(s, start) {
        item { Header(title) }
        items(options, key = { it.name }) { option ->
            RadioButton(
                selected = get(s) == option,
                onSelect = { store.update { set(it, option) } },
                colors = radioColors(),
                modifier = itemModifier().fillMaxWidth(),
                transformation = itemTransformation(),
                label = { Text(stringResource(label(option))) },
            )
        }
    }
}

/** A settings list that scrolls behind the real rating buttons. */
@Composable
private fun PreviewList(s: AppSettings, start: Int = 0, content: TransformingLazyColumnScope.() -> Unit) {
    val c = LocalAnkiColors.current
    val spec = gradeBarSpec(s)
    val pressed = rememberPressedGrade()
    val barHeight = gradeBarClearance(spec)
    // The preview takes the taps on it, so none reaches a switch hidden behind the bar.
    Box(Modifier.fillMaxSize().gradeBarTaps(spec, enabled = true, pressed) {}) {
        SettingsList(start) {
            content()
            // The last row can be scrolled above the bar.
            if (spec.count > 0) item { Spacer(Modifier.height(barHeight)) }
        }
        if (spec.count > 0) {
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(barHeight + 12.dp)
                    .background(Brush.verticalGradient(0f to Color.Transparent, 0.3f to c.background.copy(alpha = 0.85f), 1f to c.background)),
            )
            PreviewBar(s, spec, pressed)
        }
    }
}

/** Height of the rating bar; the bar below follows at once. */
@Composable
internal fun GradeBarHeightScreen() = BarStepScreen(
    title = R.string.set_bar_height,
    value = R.string.bar_height_value,
    less = R.string.bar_lower,
    more = R.string.bar_higher,
    range = { GRADE_BAR_HEIGHTS },
    get = { s, _ -> s.gradeBarHeight },
    set = { s, v -> s.copy(gradeBarHeight = v) },
)

/** How far above the bar taps still count for its buttons. Only here that room is drawn, and it lights up when tapped. */
@Composable
internal fun GradeTapExtraScreen() = BarStepScreen(
    title = R.string.set_tap_extra,
    value = R.string.tap_extra_value,
    less = R.string.tap_extra_smaller,
    more = R.string.tap_extra_larger,
    range = { GRADE_TAP_EXTRAS },
    get = { s, _ -> s.gradeTapExtra },
    set = { s, v -> s.copy(gradeTapExtra = v) },
    showTapExtra = true,
)

/** How far the bar's colour runs out towards the card, with sample text behind it. */
@Composable
internal fun GradeBarFadeScreen() = BarStepScreen(
    title = R.string.set_bar_fading,
    value = R.string.transparency_value,
    less = R.string.size_smaller,
    more = R.string.size_larger,
    range = { GRADE_BAR_FADES },
    get = { s, _ -> s.gradeBarFade },
    set = { s, v -> s.copy(gradeBarFade = v) },
    stepSize = 10,
    showSampleText = true,
)

/** Size of the round buttons, up to the largest at which the chosen buttons fit on this display. */
@Composable
internal fun RoundButtonSizeScreen() = BarStepScreen(
    title = R.string.set_round_size,
    value = R.string.bar_height_value,
    less = R.string.size_smaller,
    more = R.string.size_larger,
    range = { display -> display.roundButtonSizes(gradeButtons.size) },
    get = { s, display -> s.fittedRoundButtons(display).size },
    set = { s, v -> s.copy(roundButtonSize = v) },
)

/** How far the round buttons are away from the edge, as far as their size leaves room. */
@Composable
internal fun RoundButtonDistanceScreen() = BarStepScreen(
    title = R.string.set_round_distance,
    value = R.string.bar_height_value,
    less = R.string.size_smaller,
    more = R.string.size_larger,
    range = { display -> display.roundButtonDistances(gradeButtons.size, fittedRoundButtons(display).size) },
    get = { s, display -> s.fittedRoundButtons(display).distance },
    set = { s, v -> s.copy(roundButtonDistance = v) },
)

/** [GradeTapExtraScreen] for the round buttons. */
@Composable
internal fun RoundButtonTapExtraScreen() = BarStepScreen(
    title = R.string.set_tap_extra,
    value = R.string.tap_extra_value,
    less = R.string.tap_extra_smaller,
    more = R.string.tap_extra_larger,
    range = { GRADE_TAP_EXTRAS },
    get = { s, _ -> s.roundButtonTapExtra },
    set = { s, v -> s.copy(roundButtonTapExtra = v) },
    showTapExtra = true,
)

/** How far the card shows through the buttons, with sample text behind them. */
@Composable
internal fun GradeTransparencyScreen() = BarStepScreen(
    title = R.string.set_transparency,
    value = R.string.transparency_value,
    less = R.string.size_smaller,
    more = R.string.size_larger,
    range = { GRADE_TRANSPARENCIES },
    get = { s, _ -> s.gradeTransparency },
    set = { s, v -> s.withGradeTransparency(v) },
    stepSize = 5,
    showSampleText = true,
)

/**
 * A size of the rating buttons in dp, or another number [stepSize] at a time: minus and plus or the crown, above the buttons
 * themselves.
 * [range] and [get] give what the display has room for, so every step shows.
 */
@Composable
private fun BarStepScreen(
    @StringRes title: Int,
    @StringRes value: Int,
    @StringRes less: Int,
    @StringRes more: Int,
    range: AppSettings.(GradeDisplay) -> IntRange,
    get: (AppSettings, GradeDisplay) -> Int,
    set: (AppSettings, Int) -> AppSettings,
    showTapExtra: Boolean = false,
    stepSize: Int = 1,
    showSampleText: Boolean = false,
) {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val s by store.flow.collectAsState()
    val c = LocalAnkiColors.current
    val spec = gradeBarSpec(s)
    val pressed = rememberPressedGrade()
    val display = gradeDisplay()
    val round = display.round
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val perStep = with(LocalDensity.current) { CROWN_STEP.toPx() }
    var turned by remember { mutableFloatStateOf(0f) }
    fun step(steps: Int) = store.update { set(it, stepWithin(it.range(display), get(it, display), steps * stepSize)) }
    val current = get(s, display)
    val allowed = s.range(display)
    Box(
        Modifier.fillMaxSize().background(c.background)
            .gradeBarTaps(spec, enabled = true, pressed) {}
            .onRotaryScrollEvent {
                val (steps, rest) = crownSteps(turned + it.verticalScrollPixels, perStep)
                turned = rest
                if (steps != 0) step(steps)
                true
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        if (showSampleText) SampleText(spec, s.gradeTransparency, Modifier.align(Alignment.BottomCenter))
        BasicText(
            stringResource(title),
            style = MaterialTheme.typography.titleMedium.copy(color = c.text, textAlign = TextAlign.Center),
            maxLines = 1,
            softWrap = false,
            autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 15.sp, stepSize = 0.5.sp),
            // The round display is narrow up there.
            modifier = Modifier.align(Alignment.TopCenter).padding(top = if (round) 26.dp else 16.dp)
                .fillMaxWidth(if (round) 0.62f else 0.9f).semantics { heading() },
        )
        // Above the middle: at the largest height the ends of the arc reach up to the middle of the display. The round
        // buttons can get closer to it (ROUND_BUTTON_HEADROOM), so there the controls sit right below the title.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.align(Alignment.Center)
                .offset { IntOffset(0, (if (s.gradeStyle == GradeStyle.ROUND) -24 else -8).dp.roundToPx()) },
        ) {
            StepButton("−", stringResource(less), enabled = current > allowed.first) { step(-1) }
            BasicText(
                stringResource(value, current),
                style = MaterialTheme.typography.titleLarge.copy(color = c.text, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center),
                maxLines = 1,
                softWrap = false,
                autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 20.sp, stepSize = 0.5.sp),
                modifier = Modifier.width(62.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
            StepButton("+", stringResource(more), enabled = current < allowed.last) { step(1) }
        }
        PreviewBar(s, spec, pressed, showTapExtra, if (showSampleText) s.gradeTransparency else 0)
    }
}

@Composable
private fun StepButton(sign: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick, Modifier.size(52.dp).semantics { contentDescription = description }, enabled = enabled) {
        Text(sign, fontSize = 24.sp, fontWeight = FontWeight.Medium)
    }
}

/** Placeholder text in the lower half, fading out towards the buttons as a card's text does. */
@Composable
private fun SampleText(spec: GradeSpec, transparency: Int, modifier: Modifier) {
    Text(
        stringResource(R.string.sample_text),
        color = LocalAnkiColors.current.text, fontSize = 14.sp, textAlign = TextAlign.Center, overflow = TextOverflow.Clip,
        // Below the controls. Nothing to read, so screen readers pass it over.
        modifier = modifier.fillMaxWidth(0.9f).height((gradeDisplay().height / 2 - 22).dp).clearAndSetSemantics {},
    )
    GradeFadeOut(spec, transparency, modifier)
}

/** The rating bar as on a card, with sample intervals. Opaque except on the page that sets the [transparency]. */
@Composable
private fun PreviewBar(s: AppSettings, spec: GradeSpec, pressed: MutableState<Int?>, showTapExtra: Boolean = false, transparency: Int = 0) {
    GradeBar(
        s.gradeButtons, spec, stringResource(R.string.sample_intervals).split(' '),
        showLabels = s.showButtonLabels, showIntervals = s.showIntervals, showSymbols = s.showButtonSymbols, pressed = pressed, showTapExtra = showTapExtra,
        transparency = transparency,
    )
}
