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
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.FilledTonalIconButton
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.SwitchButton
import androidx.wear.compose.material3.Text

// The settings pages of the rating bar. All show the real bar, in its real size and place, as a live preview.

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
    val spec = gradeBarSpec(s)
    val pressed = rememberPressedGrade()
    val barHeight = gradeBarClearance(spec)
    // The preview takes the taps on it, so none reaches a switch hidden behind the bar.
    Box(Modifier.fillMaxSize().gradeBarTaps(spec, enabled = true, pressed) {}) {
        SettingsList {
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
    range = GRADE_BAR_HEIGHTS,
    get = { it.gradeBarHeight },
    set = { s, v -> s.copy(gradeBarHeight = v) },
)

/** How far above the bar taps still count for its buttons. Only here that room is drawn, and it lights up when tapped. */
@Composable
internal fun GradeTapExtraScreen() = BarStepScreen(
    title = R.string.set_tap_extra,
    value = R.string.tap_extra_value,
    less = R.string.tap_extra_smaller,
    more = R.string.tap_extra_larger,
    range = GRADE_TAP_EXTRAS,
    get = { it.gradeTapExtra },
    set = { s, v -> s.copy(gradeTapExtra = v) },
    showTapExtra = true,
)

/** A size of the rating bar in dp: minus and plus or the crown, one dp at a time, above the bar itself. */
@Composable
private fun BarStepScreen(
    @StringRes title: Int,
    @StringRes value: Int,
    @StringRes less: Int,
    @StringRes more: Int,
    range: IntRange,
    get: (AppSettings) -> Int,
    set: (AppSettings, Int) -> AppSettings,
    showTapExtra: Boolean = false,
) {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val s by store.flow.collectAsState()
    val c = LocalAnkiColors.current
    val spec = gradeBarSpec(s)
    val pressed = rememberPressedGrade()
    val round = LocalConfiguration.current.isScreenRound
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val perStep = with(LocalDensity.current) { CROWN_STEP.toPx() }
    var turned by remember { mutableFloatStateOf(0f) }
    fun step(steps: Int) = store.update { set(it, stepWithin(range, get(it), steps)) }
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
        // Above the middle: at the largest height the ends of the arc reach up to the middle of the display.
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.align(Alignment.Center).offset(y = (-8).dp),
        ) {
            StepButton("−", stringResource(less), enabled = get(s) > range.first) { step(-1) }
            BasicText(
                stringResource(value, get(s)),
                style = MaterialTheme.typography.titleLarge.copy(color = c.text, fontWeight = FontWeight.Medium, textAlign = TextAlign.Center),
                maxLines = 1,
                softWrap = false,
                autoSize = TextAutoSize.StepBased(minFontSize = 10.sp, maxFontSize = 20.sp, stepSize = 0.5.sp),
                modifier = Modifier.width(62.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
            StepButton("+", stringResource(more), enabled = get(s) < range.last) { step(1) }
        }
        PreviewBar(s, spec, pressed, showTapExtra)
    }
}

@Composable
private fun StepButton(sign: String, description: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalIconButton(onClick, Modifier.size(52.dp).semantics { contentDescription = description }, enabled = enabled) {
        Text(sign, fontSize = 24.sp, fontWeight = FontWeight.Medium)
    }
}

/** The rating bar as on a card, with sample intervals. */
@Composable
private fun PreviewBar(s: AppSettings, spec: GradeBarSpec, pressed: MutableState<Int?>, showTapExtra: Boolean = false) {
    GradeBar(
        s.gradeButtons, spec, stringResource(R.string.sample_intervals).split(' '),
        showLabels = s.showButtonLabels, showIntervals = s.showIntervals, pressed = pressed, showTapExtra = showTapExtra,
    )
}
