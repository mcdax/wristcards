package de.mcdax.wristcards

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.MaterialTheme

// The assistant for the rating buttons (issue #134): a few questions, each above the real buttons. It comes by itself when
// the first deck is opened, later it is at the top of the rating settings. It works on a draft
// that is stored at the end, and works out itself what is not worth a question (height for the labels, fade).
// A step nobody touches changes nothing, so values set by hand survive tapping through.

internal enum class WizardStep(@StringRes val title: Int) {
    STYLE(R.string.set_button_style),
    BUTTONS(R.string.set_buttons),
    LABELS(R.string.set_button_labels),
    SIZE(R.string.set_round_size),
    LOOK(R.string.wizard_look),
    TAP_AREA(R.string.set_tap_extra),
}

internal enum class WizardSize(@StringRes val label: Int) {
    EXTRA_SMALL(R.string.opt_extra_small), SMALL(R.string.opt_small), NORMAL(R.string.opt_normal), LARGE(R.string.opt_large),
    EXTRA_LARGE(R.string.opt_extra_large)
}

/** The looks, with their [transparency] in percent; null: that of the defaults. */
internal enum class WizardLook(@StringRes val label: Int, val transparency: Int?) {
    SOLID(R.string.look_solid, 0),
    SLIGHTLY_SEE_THROUGH(R.string.look_slightly_see_through, 10), // the default bar
    SEE_THROUGH(R.string.look_see_through, 40),
    VERY_SEE_THROUGH(R.string.look_very_see_through, 70),
    FADING(R.string.set_bar_fading, null)
}

/** What a bar and a round button normally offer a finger (dp), drawn part and tap area together: as with the defaults. */
private const val BAR_TAP_HEIGHT = 44
private const val ROUND_TAP_SIZE = 48

/** Each size above the normal one is this much (dp) larger than the one before. */
private const val SIZE_STEP = 8

/** Height of the normal bar (dp) with a single line on the buttons, or none. Words and times need the default height. */
private const val ONE_LINE_BAR_HEIGHT = 26

/** Fade (percent) of [WizardLook.FADING]. */
private const val FADE = 80

/** The questions for these settings: without buttons there is nothing to say about their labels, size and look. */
internal val AppSettings.wizardSteps: List<WizardStep>
    get() = if (gradeButtons.isEmpty()) listOf(WizardStep.STYLE, WizardStep.BUTTONS) else WizardStep.entries

// Style

internal fun AppSettings.withWizardStyle(style: GradeStyle, display: GradeDisplay): AppSettings {
    val size = wizardSize
    val changed = copy(gradeStyle = style)
    // The size goes along, so the bar's height also suits labels chosen for the round buttons. One set by hand stays with its style.
    return if (style == gradeStyle || size == null) changed else changed.withWizardSize(size, display)
}

// Buttons

/** Which buttons to offer: all, Again and Good, none, and the present ones if they are others. */
internal fun AppSettings.wizardButtons(): List<List<Grade>> =
    (listOf(Grade.entries.toList(), listOf(Grade.AGAIN, Grade.GOOD)) + listOf(gradeButtons, emptyList())).distinct()

/** These settings with [buttons]. Fewer round buttons may be larger, so the tap area goes along. One set by hand stays. */
internal fun AppSettings.withWizardButtons(buttons: List<Grade>, display: GradeDisplay): AppSettings {
    val area = wizardTap(display)
    val changed = copy(gradeButtons = buttons)
    return if (area == null) changed else changed.withWizardTap(area, display)
}

// Labels

/** Symbols are only in the settings, unless they are the present choice. */
internal fun AppSettings.wizardLabels(): List<GradeLabel> =
    listOf(GradeLabel.WORD_AND_TIME, GradeLabel.WORD, GradeLabel.TIME, GradeLabel.NONE, gradeLabel).distinct()

/** These settings with [label], the size kept in proportion. A bar of nothing but colors fades. */
internal fun AppSettings.withWizardLabel(label: GradeLabel, display: GradeDisplay): AppSettings {
    if (label == gradeLabel) return this
    val size = wizardSize ?: WizardSize.NORMAL
    val labelled = withGradeLabel(label).withWizardSize(size, display)
    if (gradeStyle == GradeStyle.ROUND) return labelled
    return when {
        label == GradeLabel.NONE -> labelled.withWizardLook(WizardLook.FADING)
        // The fade came with "colors only".
        gradeLabel == GradeLabel.NONE && wizardLook == WizardLook.FADING -> labelled.copy(gradeBarFade = 0)
        else -> labelled
    }
}

// Size

private fun AppSettings.wizardDp(size: WizardSize): Int {
    val normal = when {
        gradeStyle == GradeStyle.ROUND -> AppSettings().roundButtonSize
        gradeLabel == GradeLabel.WORD_AND_TIME -> AppSettings().gradeBarHeight
        else -> ONE_LINE_BAR_HEIGHT
    }
    val smallest = (if (gradeStyle == GradeStyle.ROUND) ROUND_BUTTON_SIZES else GRADE_BAR_HEIGHTS).first
    return when (size) {
        WizardSize.EXTRA_SMALL -> smallest
        WizardSize.SMALL -> (smallest + normal) / 2
        else -> normal + (size.ordinal - WizardSize.NORMAL.ordinal) * SIZE_STEP
    }
}

/** The size these settings have; null if it is none of those offered. */
internal val AppSettings.wizardSize: WizardSize?
    get() = WizardSize.entries.firstOrNull {
        wizardDp(it) == if (gradeStyle == GradeStyle.ROUND) roundButtonSize else gradeBarHeight
    }

/** These settings with [size]. The tap area goes along with it, so it stays as chosen in relation to the buttons. */
internal fun AppSettings.withWizardSize(size: WizardSize, display: GradeDisplay): AppSettings {
    val dp = wizardDp(size)
    val sized = if (gradeStyle == GradeStyle.ROUND) copy(roundButtonSize = dp) else copy(gradeBarHeight = dp)
    return sized.withWizardTap(wizardTap(display) ?: WizardSize.NORMAL, display)
}

private const val MIN_BAR_TAP_EXTRA = 6
private const val MIN_ROUND_TAP_EXTRA = 2

/** The sizes that differ on [display]: many round buttons may already be as large as fits. */
internal fun AppSettings.wizardSizes(display: GradeDisplay): List<WizardSize> = WizardSize.entries.distinctBy {
    if (gradeStyle == GradeStyle.ROUND) copy(roundButtonSize = wizardDp(it)).fittedRoundButtons(display).size else it.ordinal
}

// Tap area

/**
 * The room (dp) around the buttons that takes taps too. Normal makes up for what the buttons, as large as they are on
 * [display], lack to a comfortable target. The smallest is none.
 */
private fun AppSettings.wizardTapDp(area: WizardSize, display: GradeDisplay): Int {
    val round = gradeStyle == GradeStyle.ROUND
    val normal = if (round) ((ROUND_TAP_SIZE - fittedRoundButtons(display).size + 1) / 2).coerceAtLeast(MIN_ROUND_TAP_EXTRA)
    else (BAR_TAP_HEIGHT - gradeBarHeight).coerceAtLeast(MIN_BAR_TAP_EXTRA)
    return when (area) {
        WizardSize.EXTRA_SMALL -> 0
        WizardSize.SMALL -> normal / 2
        // Round buttons grow on both sides.
        else -> normal + (area.ordinal - WizardSize.NORMAL.ordinal) * if (round) SIZE_STEP / 2 else SIZE_STEP
    }.coerceIn(GRADE_TAP_EXTRAS)
}

private val AppSettings.tapExtra: Int get() = if (gradeStyle == GradeStyle.ROUND) roundButtonTapExtra else gradeTapExtra

/** The tap area these settings have on [display]; null if it is none of those offered. */
internal fun AppSettings.wizardTap(display: GradeDisplay): WizardSize? = WizardSize.entries.firstOrNull { wizardTapDp(it, display) == tapExtra }

internal fun AppSettings.withWizardTap(area: WizardSize, display: GradeDisplay): AppSettings = wizardTapDp(area, display).let {
    if (gradeStyle == GradeStyle.ROUND) copy(roundButtonTapExtra = it) else copy(gradeTapExtra = it)
}

/** The tap areas that differ: next to a thin bar the largest may already be as large as allowed. */
internal fun AppSettings.wizardTaps(display: GradeDisplay): List<WizardSize> = WizardSize.entries.distinctBy { wizardTapDp(it, display) }

// Look

/** The round buttons cannot fade. */
internal fun AppSettings.wizardLooks(): List<WizardLook> =
    if (gradeStyle == GradeStyle.ROUND) WizardLook.entries - WizardLook.FADING else WizardLook.entries

internal fun AppSettings.withWizardLook(look: WizardLook): AppSettings =
    withGradeTransparency(look.transparency ?: AppSettings(gradeStyle = gradeStyle).gradeTransparency).let {
        if (gradeStyle == GradeStyle.ROUND) it else it.copy(gradeBarFade = if (look == WizardLook.FADING) FADE else 0)
    }

/** The look these settings have; null if it is none of those offered. */
internal val AppSettings.wizardLook: WizardLook? get() = wizardLooks().firstOrNull { withWizardLook(it) == this }

/**
 * The assistant over the first card of the first deck. Back on its first step closes it too, then the buttons stay as
 * they are. It does not come again either way.
 */
@Composable
internal fun FirstButtonWizard(onClose: () -> Unit) {
    val shownAt = remember { SystemClock.uptimeMillis() }
    BackHandler(onBack = onClose)
    Box(
        // A second tap on the deck, or one meant for the card, must not answer anything.
        Modifier.fillMaxSize().pointerInput(Unit) {
            awaitPointerEventScope {
                var early = true
                while (true) {
                    val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                    changes.firstOrNull { it.changedToDown() }?.let { early = it.uptimeMillis - shownAt < TIP_GRACE_MS }
                    if (early) changes.forEach { it.consume() }
                }
            }
        },
    ) { ButtonWizardScreen(onClose) }
}

/** The assistant, a page of the rating settings. [onDone] leaves it; back does so without storing anything. */
@Composable
internal fun ButtonWizardScreen(onDone: () -> Unit) {
    // Its title and preview need the whole display.
    HideClock()
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    var draft by remember { mutableStateOf(store.current) }
    var step by remember { mutableStateOf(WizardStep.STYLE) }
    val steps = draft.wizardSteps
    val display = gradeDisplay()
    val at = steps.indexOf(step)
    // On the first step back leaves the page, as everywhere.
    val back = { step = steps[at - 1] }
    BackHandler(enabled = at > 0, onBack = back)
    fun finish() {
        store.update { it.withButtonsOf(draft) }
        // Opened from the settings before the first deck: then it need not come by itself.
        TipStore.get(context).markSeen(Tip.WIZARD)
        onDone()
    }
    val next = { if (at + 1 < steps.size) step = steps[at + 1] else finish() }
    val previous = back.takeIf { at > 0 }
    key(step) {
        when (step) {
            WizardStep.STYLE -> WizardPage(
                step, at, steps.size, draft, GradeStyle.entries, draft.gradeStyle, { stringResource(it.label) }, { draft = draft.withWizardStyle(it, display) }, next, previous,
            )
            WizardStep.BUTTONS -> WizardPage(
                // As it was on opening the step: the present choice must not vanish with a tap to another.
                step, at, steps.size, draft, remember { draft.wizardButtons() }, draft.gradeButtons,
                { if (it.isEmpty()) stringResource(R.string.wizard_no_buttons) else gradeNames(it).replace(" ·", "\u00A0·") }, // no line starts with a dot
                { draft = draft.withWizardButtons(it, display) }, next, previous,
            )
            WizardStep.LABELS -> WizardPage(
                // Likewise.
                step, at, steps.size, draft, remember { draft.wizardLabels() }, draft.gradeLabel, { stringResource(it.label) },
                { draft = draft.withWizardLabel(it, display) }, next, previous,
            )
            WizardStep.SIZE -> WizardPage(
                step, at, steps.size, draft, draft.wizardSizes(display), draft.wizardSize, { stringResource(it.label) },
                { draft = draft.withWizardSize(it, display) }, next, previous,
            )
            WizardStep.LOOK -> WizardPage(
                step, at, steps.size, draft, draft.wizardLooks(), draft.wizardLook, { stringResource(it.label) },
                { draft = draft.withWizardLook(it) }, next, previous,
            )
            WizardStep.TAP_AREA -> WizardPage(
                step, at, steps.size, draft, draft.wizardTaps(display), draft.wizardTap(display), { stringResource(it.label) },
                { draft = draft.withWizardTap(it, display) }, next, previous,
            )
        }
    }
}

/** These settings with the buttons of [draft]. Without any, swiping must rate, as the assistant says. */
internal fun AppSettings.withButtonsOf(draft: AppSettings): AppSettings = copy(
    gradeButtons = draft.gradeButtons, gradeStyle = draft.gradeStyle,
    gradeBarHeight = draft.gradeBarHeight, gradeTapExtra = draft.gradeTapExtra,
    gradeBarTransparency = draft.gradeBarTransparency, gradeBarFade = draft.gradeBarFade,
    roundButtonSize = draft.roundButtonSize, roundButtonTapExtra = draft.roundButtonTapExtra,
    roundButtonTransparency = draft.roundButtonTransparency,
    showButtonLabels = draft.showButtonLabels, showIntervals = draft.showIntervals, showButtonSymbols = draft.showButtonSymbols,
).let {
    val swipes = AppSettings()
    if (it.gradeButtons.isNotEmpty() || it.swipeToRate) it else it.copy(swipeLeft = swipes.swipeLeft, swipeRight = swipes.swipeRight)
}

/** The option [steps] further, going round. From a value of one's own (null, not offered) to the first or the last one. */
internal fun <T> List<T>.optionAfter(current: T?, steps: Int): T {
    val at = indexOf(current)
    return this[(if (at < 0) (if (steps > 0) steps - 1 else steps) else at + steps).mod(size)]
}

/** Size of the arrows, in dp. */
private const val ARROW_SIZE = 44

/**
 * One question, all in view without scrolling: arrows or the crown go through the [options], the buttons below show each at
 * once. [current] is null if the settings have a value of their own, [onBack] on the first step.
 */
@Composable
private fun <T : Any> WizardPage(
    step: WizardStep,
    at: Int,
    count: Int,
    draft: AppSettings,
    options: List<T>,
    current: T?,
    label: @Composable (T) -> String,
    choose: (T) -> Unit,
    onNext: () -> Unit,
    onBack: (() -> Unit)?,
) {
    val c = LocalAnkiColors.current
    val spec = gradeBarSpec(draft)
    val pressed = rememberPressedGrade()
    val display = gradeDisplay()
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val perStep = with(LocalDensity.current) { CROWN_STEP.toPx() }
    var turned by remember { mutableFloatStateOf(0f) }
    val pane = stringResource(step.title)
    // On the smallest displays the buttons move closer together, to stay clear of the largest rating buttons.
    val roomy = display.height >= 210
    val rowAbove = if (roomy) 34 else 30 // centre of the row with the arrows, above the middle
    val nextHeight = if (roomy) 34 else 30
    val nextTop = ARROW_SIZE / 2 - rowAbove + if (roomy) 4 else 2 // from the middle
    val backHeight = if (roomy) 26 else 22
    Box(
        Modifier.fillMaxSize().background(c.background).semantics { paneTitle = pane }
            .gradeBarTaps(spec, enabled = true, pressed) {}
            .onRotaryScrollEvent {
                val (steps, rest) = crownSteps(turned + it.verticalScrollPixels, perStep)
                turned = rest
                if (steps != 0) choose(options.optionAfter(current, steps))
                true
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        if (step == WizardStep.LOOK) SampleText(Modifier.align(Alignment.BottomCenter), below = nextTop + nextHeight + backHeight)
        FittingText(
            stringResource(R.string.wizard_step, at + 1, count), 10, color = c.textDim,
            modifier = Modifier.align(Alignment.TopCenter).padding(top = if (display.round) 12.dp else 3.dp).width(84.dp),
        )
        PreviewTitle(step.title, display.round, Modifier.align(Alignment.TopCenter))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.align(Alignment.Center).offset(y = -rowAbove.dp),
        ) {
            // Screen readers hear where an arrow leads.
            val previous = options.optionAfter(current, -1)
            val following = options.optionAfter(current, 1)
            StepButton("‹", label(previous), size = ARROW_SIZE.dp) { choose(previous) }
            val width = (display.width * 0.92f - 2 * ARROW_SIZE - 8).coerceAtMost(120f)
            Box(contentAlignment = Alignment.Center, modifier = Modifier.size(width.dp, ARROW_SIZE.dp)) {
                OptionText(if (current == null) stringResource(R.string.wizard_custom) else label(current), width.dp)
            }
            StepButton("›", label(following), size = ARROW_SIZE.dp) { choose(following) }
        }
        Button(
            onClick = onNext,
            colors = ButtonDefaults.buttonColors(containerColor = c.accent, contentColor = c.background),
            contentPadding = PaddingValues(horizontal = 8.dp),
            modifier = Modifier.align(Alignment.Center).offset(y = (nextTop + nextHeight / 2).dp).size(76.dp, nextHeight.dp),
        ) {
            FittingText(
                stringResource(if (at + 1 < count) R.string.wizard_next else R.string.done), 14, color = c.background,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        PreviewBar(draft, spec, pressed, showTapExtra = step == WizardStep.TAP_AREA, transparency = draft.gradeTransparency)
        if (onBack != null) Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.align(Alignment.Center).offset(y = (nextTop + nextHeight + backHeight / 2).dp).size(76.dp, backHeight.dp)
                .clip(CircleShape).clickable(role = Role.Button, onClick = onBack),
        ) { FittingText(stringResource(R.string.wizard_back), 13, color = c.accent, modifier = Modifier.fillMaxWidth()) }
    }
}

/** The chosen option in up to three lines, as large as fits between the arrows without breaking a word. */
@Composable
private fun OptionText(text: String, width: Dp) {
    val measurer = rememberTextMeasurer()
    val style = MaterialTheme.typography.titleMedium.copy(color = LocalAnkiColors.current.text, textAlign = TextAlign.Center, lineHeight = 1.1.em)
    val room = with(LocalDensity.current) { Constraints(maxWidth = width.roundToPx(), maxHeight = ARROW_SIZE.dp.roundToPx()) }
    val size = remember(text, style, room) {
        (15 downTo 7).firstOrNull {
            val sized = style.copy(fontSize = it.sp)
            // Every word on a line of its own is as wide as the longest one.
            measurer.measure(text.replace(' ', '\n'), sized, softWrap = false).size.width <= room.maxWidth &&
                !measurer.measure(text, sized, maxLines = 3, constraints = room).hasVisualOverflow
        } ?: 7
    }
    BasicText(text, style = style.copy(fontSize = size.sp), maxLines = 3, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

/** One line of at most [size] sp that gets smaller to fit. */
@Composable
private fun FittingText(text: String, size: Int, color: Color, modifier: Modifier) = BasicText(
    text,
    style = MaterialTheme.typography.titleMedium.copy(color = color, textAlign = TextAlign.Center),
    maxLines = 1,
    softWrap = false,
    autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = size.sp, stepSize = 0.5.sp),
    modifier = modifier,
)
