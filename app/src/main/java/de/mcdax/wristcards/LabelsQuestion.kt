package de.mcdax.wristcards

import android.os.SystemClock
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnScope
import androidx.wear.compose.foundation.lazy.items
import androidx.wear.compose.material3.Button
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.RadioButton
import androidx.wear.compose.material3.Text

// Presets of the rating bar: what the buttons show, with the height and fade that suit it. After a few cards the app asks
// once for one of them (issue #134); later they are at the top of the rating settings.

/** Ratings on this device before the question comes: by then the user has seen the buttons, and the first tips are over. */
internal const val RATINGS_BEFORE_LABELS_QUESTION = 3

/** Height of the bar (dp) with a single line on the buttons, or none. Words and times need the default height. */
internal const val ONE_LINE_BAR_HEIGHT = 26

/** Fade (percent) of buttons that are only colours. */
internal const val COLORS_ONLY_FADE = 80

/** An answer: what is on the buttons, and how strongly their colour fades towards the card (percent). */
internal data class LabelsAnswer(val label: GradeLabel, val fade: Int = 0)

/** The answers, few on purpose: symbols and colours that do not fade are only in the settings. */
internal val LABELS_ANSWERS = listOf(
    LabelsAnswer(GradeLabel.WORD_AND_TIME), LabelsAnswer(GradeLabel.WORD), LabelsAnswer(GradeLabel.TIME), LabelsAnswer(GradeLabel.NONE, fade = COLORS_ONLY_FADE),
)

/** These settings with [answer], and the height that fits it. */
internal fun AppSettings.withLabelsAnswer(answer: LabelsAnswer): AppSettings = withGradeLabel(answer.label).copy(
    gradeBarHeight = if (answer.label == GradeLabel.WORD_AND_TIME) AppSettings().gradeBarHeight else ONE_LINE_BAR_HEIGHT,
    gradeBarFade = answer.fade,
)

/** The answer these settings are as set by; null if the bar was changed by hand. */
internal val AppSettings.labelsAnswer: LabelsAnswer?
    get() = LABELS_ANSWERS.firstOrNull {
        val set = withLabelsAnswer(it)
        gradeLabel == it.label && gradeBarHeight == set.gradeBarHeight && gradeBarFade == set.gradeBarFade
    }

/** One row per answer. A choice applies at once and the page stays open, so they can be compared on the real buttons. */
private fun TransformingLazyColumnScope.labelsAnswers(s: AppSettings, store: SettingsStore) {
    val chosen = s.labelsAnswer
    items(LABELS_ANSWERS, key = { it.label.name }) { answer ->
        RadioButton(
            selected = answer == chosen,
            onSelect = { store.update { it.withLabelsAnswer(answer) } },
            colors = radioColors(),
            modifier = itemModifier().fillMaxWidth(),
            transformation = itemTransformation(),
            label = { Text(stringResource(answer.label.label), maxLines = Int.MAX_VALUE) },
        )
    }
}

/** The answers as a page of the settings. */
@Composable
internal fun LabelsPresetScreen() {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val s by store.flow.collectAsState()
    // Opens at the chosen row, as the page of the labels does.
    val start = remember { LABELS_ANSWERS.indexOf(s.labelsAnswer).let { if (it <= 0) 0 else it + 1 } }
    PreviewList(s, start) {
        item { Header(R.string.set_presets) }
        labelsAnswers(s, store)
    }
}

/**
 * Whether to ask, after [ratings] ratings: only while the bar is as it came. Whoever has changed its labels, height, fade
 * or style has found the settings, and an answer would overwrite that choice.
 */
internal fun AppSettings.asksForLabels(ratings: Int): Boolean {
    val default = AppSettings()
    return ratings >= RATINGS_BEFORE_LABELS_QUESTION && gradeButtons.isNotEmpty() &&
        gradeStyle == default.gradeStyle && gradeLabel == default.gradeLabel &&
        gradeBarHeight == default.gradeBarHeight && gradeBarFade == default.gradeBarFade
}

/**
 * The question, over the whole display, above the real buttons. The button at the end and back close it. [ratedAt]: time of the last rating, whose
 * gesture must not answer or close the question unseen.
 */
@Composable
internal fun LabelsQuestion(ratedAt: Long, onClose: () -> Unit) {
    val context = LocalContext.current
    val store = remember { SettingsStore.get(context) }
    val s by store.flow.collectAsState()
    val c = LocalAnkiColors.current
    val shownAt = remember { SystemClock.uptimeMillis() }
    val close by rememberUpdatedState(onClose)
    PredictiveBackHandler { progress ->
        var swiped = false
        progress.collect { swiped = true }
        // A quick second swipe still belongs to the rating, as on a card.
        if (!swiped || lastTouchDownTime - ratedAt >= RATE_LOCK_MS) close()
    }
    val title = stringResource(R.string.labels_question)
    Box(
        Modifier
            .fillMaxSize()
            .background(c.background)
            .semantics { paneTitle = title }
            // A tap meant for the next card comes right after the rating and would choose an option.
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    var early = true
                    while (true) {
                        val changes = awaitPointerEvent(PointerEventPass.Initial).changes
                        changes.firstOrNull { it.changedToDown() }?.let { early = it.uptimeMillis - shownAt < TIP_GRACE_MS }
                        if (early) changes.forEach { it.consume() }
                    }
                }
            },
    ) {
        PreviewList(s) {
            item { Header(R.string.labels_question) }
            item {
                val where = stringResource(R.string.tip_settings_path, stringResource(R.string.settings), stringResource(R.string.page_rating))
                ListText(
                    stringResource(R.string.labels_change_later, where),
                    color = c.textDim,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(horizontal = 8.dp),
                )
            }
            labelsAnswers(s, store)
            item {
                Button(
                    onClick = { close() },
                    // Plain like the rows: a bright one would shine through the bar in front of it.
                    colors = ButtonDefaults.buttonColors(containerColor = c.surface, contentColor = c.text),
                    modifier = itemModifier().fillMaxWidth(),
                    transformation = itemTransformation(),
                    label = { Text(stringResource(R.string.done), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
                )
            }
        }
    }
}
