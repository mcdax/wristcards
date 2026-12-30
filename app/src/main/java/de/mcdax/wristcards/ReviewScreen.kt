package de.mcdax.wristcards

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDown
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.ScreenScaffold
import androidx.wear.compose.material3.Text
import anki.decks.DeckTreeNode
import anki.scheduler.CardAnswer
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import kotlin.math.sqrt

@Composable
internal fun ReviewScreen(repo: AnkiRepository, deck: DeckTreeNode?, previewCard: Long? = null, onBack: () -> Unit = {}) {
    val c = LocalAnkiColors.current
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val settings = LocalSettings.current
    val hintPrefs = remember { context.getSharedPreferences(HINT_PREFS, android.content.Context.MODE_PRIVATE) }
    val revealedState = rememberSaveable { mutableStateOf(false) }
    val studiedState = rememberSaveable { mutableStateOf(0) }
    val session = remember(deck?.deckId, previewCard) {
        ReviewSession(repo, deck?.deckId, previewCard, scope, hintPrefs, revealedState, studiedState)
    }
    // A card left on screen while the watch sleeps must not be changed by background sync.
    DisposableEffect(session) {
        SyncController.openReviews.incrementAndGet()
        onDispose { SyncController.openReviews.decrementAndGet() }
    }
    var lastShownCardId by rememberSaveable { mutableStateOf<Long?>(null) }
    var lastShownReps by rememberSaveable { mutableStateOf(-1) }
    var lastShownAnswer by rememberSaveable { mutableStateOf(false) }
    val scroll = rememberScrollState()
    val focus = remember { FocusRequester() }
    val audio = remember { CardAudio(context) }
    var zoomed by remember { mutableStateOf<ImageBitmap?>(null) }
    var extraOpen by rememberSaveable { mutableStateOf(false) }
    val haptics = LocalHapticFeedback.current
    // Overlay after every rating, with undo, for as long as it is visible.
    var ratedNote by remember { mutableStateOf<RatedNote?>(null) }
    // The last rating, bury or suspend, for undo in the card menu: also after the overlay, or without one.
    var undoable by remember { mutableStateOf<UndoableStep?>(null) }
    val ratedLabels = listOf(
        stringResource(R.string.rated_again), stringResource(R.string.rated_hard),
        stringResource(R.string.rated_good), stringResource(R.string.rated_easy),
    )
    // Order as in Removal.
    val removedLabels = listOf(stringResource(R.string.card_buried), stringResource(R.string.card_suspended))
    val removedColor = MaterialTheme.colorScheme.onSurface
    // Intro tips (Tips.kt): at most one per side of a card. A side that has shown one shows no other; the gesture
    // handlers below route around a shown tip (Tips.performs).
    val tipStore = remember { TipStore.get(context) }
    val tipsSeen by tipStore.seen.collectAsState()
    val tipTargets = remember { TipTargets() }
    val sideKey = Triple(session.card?.queued?.card?.id, session.card?.queued?.card?.reps, session.revealed)
    // Since when this side is on screen: the tap that revealed it is no part of a double tap.
    val sideShownAt = remember(sideKey) { android.os.SystemClock.uptimeMillis() }
    // When a finger last came down on the question shown; 0 = none (screen reader, key).
    val questionTouchedAt = remember(sideKey) { longArrayOf(0L) }
    var shownTip by remember(sideKey) { mutableStateOf<Tip?>(null) }
    var tipDoneOnSide by remember(sideKey) { mutableStateOf(false) }
    // Whether the chosen tip is really on screen (TipHost); gestures and the crown go by this.
    var tipVisible by remember(sideKey) { mutableStateOf(false) }
    // The menu of the card shown (long press): down time of the touch that opened it (0 = screen reader), null = closed.
    var menuOpenedBy by remember(sideKey) { mutableStateOf<Long?>(null) }
    val menuOpen = menuOpenedBy != null
    // The assistant for the buttons (ButtonWizard.kt), once in place of a tip.
    var wizardOpen by remember(sideKey) { mutableStateOf(false) }
    // Something lies over the card that takes all touches and the way back.
    val covered = zoomed != null || menuOpen || wizardOpen
    fun dismissTip() {
        val tip = shownTip ?: return
        tipStore.markSeen(tip)
        shownTip = null
        tipDoneOnSide = true
    }
    val noCard = session.card == null
    LaunchedEffect(ratedNote, noCard) {
        if (ratedNote != null) {
            kotlinx.coroutines.delay(ratedNoteSeconds(settings.ratedNoteSeconds, noCard) * 1000L)
            ratedNote = null
        }
    }
    // Undo goes as soon as its step can no longer be undone, e.g. because a sync has started.
    LaunchedEffect(undoable) {
        val step = undoable ?: return@LaunchedEffect
        repo.undoStep.first { it !== step.undo }
        if (ratedNote?.step === step) ratedNote = null
        undoable = null
    }
    // At the latest when the next card's answer is shown: undo then refers to a card no longer in view.
    LaunchedEffect(session.revealed) {
        if (session.revealed) ratedNote = null
    }
    // The message is on the card.
    LaunchedEffect(session.error) { if (session.error == ReviewError.ChangeFailed) menuOpenedBy = null }
    val errorText = when (val e = session.error) {
        ReviewError.RateFailed -> stringResource(R.string.rating_failed)
        ReviewError.UndoFailed -> stringResource(R.string.undo_failed)
        ReviewError.ChangeFailed -> stringResource(R.string.change_failed)
        is ReviewError.LoadFailed -> e.message
        null -> null
    }
    DisposableEffect(Unit) { onDispose { audio.release() } }
    DisposableEffect(context) {
        val lifecycle = (context as? ComponentActivity)?.lifecycle
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_STOP) {
                // No background audio: screen off or leaving the app ends the sound.
                audio.stop()
                debugLog("AnkiResume") { "review stopped scroll=${scroll.value} revealed=${session.revealed}" }
            }
        }
        lifecycle?.addObserver(observer)
        onDispose { lifecycle?.removeObserver(observer) }
    }

    // Keep the screen awake only while studying, not in the deck list.
    DisposableEffect(settings.keepScreenOn) {
        val window = (context as? android.app.Activity)?.window
        if (settings.keepScreenOn) window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    LaunchedEffect(session) {
        val loadStart = android.os.SystemClock.uptimeMillis()
        session.load()
        // After a rebuild: if it is no longer the same card, it starts hidden.
        val loadedCard = session.card?.queued?.card
        if (lastShownCardId != null && (loadedCard?.id != lastShownCardId || loadedCard?.reps != lastShownReps)) {
            session.revealed = false
        }
        debugLog("AnkiResume") { "review ready wait=${android.os.SystemClock.uptimeMillis() - loadStart}ms revealed=${session.revealed}" }
    }
    LaunchedEffect(session.card?.queued?.card?.id) {
        if (session.card != null && previewCard == null) {
            // The visible card takes priority over its possible successors.
            androidx.compose.runtime.withFrameNanos { }
            kotlinx.coroutines.delay(100)
            try { repo.preloadUpcomingCards() }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { android.util.Log.w("AnkiPerf", "Optional preloading skipped", e) }
        }
    }
    // For ci/swipe_test.py: whether a gesture moved the card.
    if (BuildConfig.DEBUG) LaunchedEffect(scroll) {
        androidx.compose.runtime.snapshotFlow { scroll.isScrollInProgress }.collect { moving ->
            if (!moving) debugLog(TAG) { "scroll stopped at ${scroll.value} of ${scroll.maxValue}" }
        }
    }
    // New card or revealed: start at the top, point the crown at the text again.
    LaunchedEffect(session.revealed, session.card?.queued?.card?.id) {
        val shown = session.card ?: return@LaunchedEffect
        val revealed = session.revealed
        val sameSide = lastShownCardId == shown.queued.card.id &&
            lastShownReps == shown.queued.card.reps && lastShownAnswer == revealed
        if (!sameSide) {
            scroll.scrollTo(0)
            extraOpen = false
        }
        lastShownCardId = shown.queued.card.id
        lastShownReps = shown.queued.card.reps
        lastShownAnswer = revealed
        focus.requestFocus()
        // Restoring the same side neither resets the scroll position
        // nor restarts its audio. New sides behave as before.
        val side = if (revealed) shown.answer else shown.question
        if (!sameSide && settings.audioMode == AudioMode.AUTO) {
            audio.play(side.audioIndexes().mapNotNull { side.audioFiles.getOrNull(it) }, settings.audioOutput)
        } else {
            audio.stop()
        }
        if (BuildConfig.DEBUG) {
            androidx.compose.runtime.withFrameNanos { }
            android.util.Log.d("AnkiResume", "side ready same=$sameSide scroll=${scroll.value} revealed=$revealed")
        }
    }

    fun deckDone() {
        if (settings.vibrateOnDeckDone) vibrate(context, android.os.VibrationEffect.EFFECT_DOUBLE_CLICK)
    }
    fun rate(current: ReviewCard, idx: Int) = session.rate(
        current, idx,
        onRated = { step ->
            undoable = step
            if (settings.ratedNoteSeconds > 0) {
                ratedNote = RatedNote(ratedLabels[idx], listOf(c.again, c.hard, c.good, c.easy)[idx], step)
            }
            if (settings.vibrateOnRate) vibrate(context, android.os.VibrationEffect.EFFECT_TICK)
        },
        onDeckDone = ::deckDone,
    )

    /** Buries or suspends from the card menu, with the same note as after a rating. */
    fun remove(current: ReviewCard, how: Removal) {
        val started = session.remove(
            current, how,
            onRemoved = { step ->
                undoable = step
                if (settings.ratedNoteSeconds > 0) ratedNote = RatedNote(removedLabels[how.ordinal], removedColor, step)
            },
            onDeckDone = ::deckDone,
        )
        // While the change before is still being saved, the menu stays open and the tap does nothing.
        if (!started) return
        menuOpenedBy = null
        debugLog(TAG) { "result $how" }
    }

    // Flag and mark are the core's last step from then on. Undo would take them back instead of the rating, so it goes.
    fun setFlag(current: ReviewCard, flag: Int) {
        if (flag != current.flag) {
            if (!session.setFlag(current, flag)) return
            ratedNote = null
            undoable = null
            debugLog(TAG) { "result flag $flag" }
        }
        menuOpenedBy = null
    }
    fun setMarked(current: ReviewCard, marked: Boolean) {
        if (!session.setMarked(current, marked)) return
        ratedNote = null
        undoable = null
        debugLog(TAG) { "result marked $marked" }
    }

    /** Rates by a gesture on the card: swipe or double tap. */
    fun rateBySwipe(current: ReviewCard, action: SwipeAction) {
        // Index as for the buttons: Again, Hard, Good, Easy
        val idx = when (action) {
            SwipeAction.AGAIN -> 0
            SwipeAction.HARD -> 1
            SwipeAction.GOOD -> 2
            SwipeAction.EASY -> 3
            SwipeAction.NONE -> return
        }
        debugLog(TAG) { "result rate $action" }
        rate(current, idx)
    }

    /** Rates by a button of the rating bar. */
    fun rateByButton(current: ReviewCard, grade: Grade) {
        debugLog(TAG) { "result button $grade" }
        rate(current, grade.ordinal)
    }

    fun undo(note: RatedNote) {
        // Only the note that is there now, not one that is fading out.
        if (ratedNote === note && session.undo(note.step)) ratedNote = null
    }

    /** Undo from the card menu. While a change is still being saved, the menu stays open and the tap does nothing. */
    fun undoFromMenu(step: UndoableStep) {
        if (!session.undo(step)) return
        ratedNote = null
        undoable = null
        menuOpenedBy = null
        debugLog(TAG) { "result undo" }
    }

    fun revealByTap() {
        // The time of the touch, not of handling it: a slow watch gets to a quick tap only after the lock has ended.
        val touchedAt = questionTouchedAt[0].takeIf { it != 0L } ?: android.os.SystemClock.uptimeMillis()
        questionTouchedAt[0] = 0L
        val sinceRating = touchedAt - session.ratedAt
        if (Gestures.tapReveals(settings.doubleTap != SwipeAction.NONE, sinceRating)) session.reveal()
        else debugLog(TAG) { "tap locked, $sinceRating ms after the rating" }
    }

    val current = session.card
    val revealed = session.revealed
    // The system intercepts right swipes before the card sees them. From the left edge (BACK_ZONE) = back,
    // otherwise revealed = rate, hidden = nothing. The back button gives no swipe progress and always goes back.
    val screenWidth = context.resources.displayMetrics.widthPixels
    val swipeMin = with(LocalDensity.current) { Gestures.RIGHT_SWIPE_DP.dp.toPx() }
    // Card and system may report the same gesture; going back twice would close the deck list.
    var left by remember { mutableStateOf(false) }
    fun leave() {
        if (left) return
        left = true
        debugLog(TAG) { "result back" }
        onBack()
    }
    // The back button with a tip shown only closes the tip, unless the tip is about going back.
    fun pressedBack() {
        val tip = shownTip.takeIf { tipVisible }
        if (tip != null) {
            dismissTip()
            if (!Tips.performs(tip, TipGesture.BACK)) {
                debugLog(TAG) { "tip $tip closed by the back button" }
                return
            }
        }
        leave()
    }
    var handledGesture by remember { mutableLongStateOf(0L) }
    fun tappedButton(position: Int) {
        val shown = session.card ?: return
        val grade = settings.gradeButtons.getOrNull(position) ?: return
        handledGesture = lastTouchDownTime
        rateByButton(shown, grade)
    }
    // A tap on a rating button that the system took for its back gesture, because the finger moved to the right a
    // little. Belongs to the touch that began at the given time.
    val interruptedTap = remember { mutableStateOf<Pair<Long, GradeTouch>?>(null) }
    /** Opens the card menu; [byTouch]: with the finger still down, so this touch must do nothing else. */
    fun openMenu(byTouch: Boolean): Boolean {
        if (session.card == null || session.busy || zoomed != null || menuOpenedBy != null || shownTip != null && tipVisible) return false
        if (byTouch) handledGesture = lastTouchDownTime
        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
        debugLog(TAG) { "result menu" }
        menuOpenedBy = if (byTouch) lastTouchDownTime else 0L
        return true
    }
    fun swipedRight() {
        // Once per touch: after rating, the next card would be hidden and the same swipe a back.
        if (handledGesture == lastTouchDownTime) return
        handledGesture = lastTouchDownTime
        val shown = session.card
        val decision = Gestures.rightSwipe(
            downX = lastTouchDownX,
            width = screenWidth,
            hasCard = shown != null,
            revealed = session.revealed,
            rateRightEnabled = settings.swipeRight != SwipeAction.NONE,
            sinceRatingMs = lastTouchDownTime - session.ratedAt,
        )
        debugLog(TAG) { "right down=$lastTouchDownX revealed=${session.revealed} card=${shown != null} -> $decision" }
        // A shown tip: the swipe closes it, and goes on only if it is the gesture the tip shows (swipe to grade,
        // back from the edge). A swipe in the rating lock still belongs to the rating before the tip.
        val tip = shownTip.takeIf { tipVisible }
        if (tip != null && decision != Gestures.Right.LOCKED) {
            dismissTip()
            val gesture = when (decision) {
                Gestures.Right.RATE -> TipGesture.RATE
                Gestures.Right.BACK -> TipGesture.BACK
                else -> TipGesture.OTHER
            }
            if (!Tips.performs(tip, gesture)) {
                debugLog(TAG) { "tip $tip closed by $decision" }
                return
            }
        }
        when (decision) {
            // A quick second swipe still belongs to the last rating, even if it starts at the edge.
            Gestures.Right.LOCKED -> Unit
            Gestures.Right.BACK -> leave()
            Gestures.Right.RATE -> rateBySwipe(shown!!, settings.swipeRight)
            Gestures.Right.HIDE -> {
                debugLog(TAG) { "result hide" }
                session.hide()
            }
            Gestures.Right.REVEAL -> {
                debugLog(TAG) { "result reveal" }
                session.reveal()
            }
        }
    }
    val leftMin = with(LocalDensity.current) { Gestures.LEFT_SWIPE_DP.dp.toPx() }
    // Left swipe, from the card (with intermediate points) or the activity (very fast, without); once per touch.
    fun swipedLeft(dx: Float) {
        val shown = session.card ?: return
        if (handledGesture == lastTouchDownTime) return
        val decision = Gestures.leftSwipe(dx, leftMin, session.revealed, lastTouchDownTime - session.ratedAt)
        // As on the right: a shown tip is closed, and only grading on the swipe tip goes on.
        val tip = shownTip.takeIf { tipVisible }
        if (tip != null && decision != Gestures.Left.NONE) {
            handledGesture = lastTouchDownTime
            dismissTip()
            if (decision != Gestures.Left.RATE || !Tips.performs(tip, TipGesture.RATE)) {
                debugLog(TAG) { "tip $tip closed by left $decision" }
                return
            }
        }
        when (decision) {
            Gestures.Left.RATE -> {
                handledGesture = lastTouchDownTime
                rateBySwipe(shown, settings.swipeLeft)
            }
            Gestures.Left.REVEAL -> {
                handledGesture = lastTouchDownTime
                debugLog(TAG) { "result reveal" }
                session.reveal()
            }
            Gestures.Left.NONE -> Unit
        }
    }
    // Lambdas instead of function references: those compare equal, so the state would never update.
    val latestSwipe by rememberUpdatedState({ swipedRight() })
    val latestLeftSwipe by rememberUpdatedState({ dx: Float -> swipedLeft(dx) })
    DisposableEffect(covered) {
        val handler = { latestSwipe() }
        val leftHandler = { dx: Float -> latestLeftSwipe(dx) }
        if (!covered) {
            onRightSwipe = handler
            onLeftSwipe = leftHandler
        }
        onDispose {
            if (onRightSwipe === handler) onRightSwipe = null
            if (onLeftSwipe === leftHandler) onLeftSwipe = null
        }
    }
    androidx.activity.compose.PredictiveBackHandler(enabled = !covered) { progress ->
        var swiped = false
        var lastX = 0f
        var maxX = 0f
        // The touch began on a rating button, and whether it is still a tap there. Known once the first progress is
        // here: by then the touch was interrupted.
        var fromButton = false
        var tap: GradeTouch? = null
        fun finished(counts: Boolean) {
            val button = tap
            when {
                button != null -> tappedButton(button.index)
                // Off the button, but not far enough for a swipe.
                fromButton && lastX - lastTouchDownX <= swipeMin -> Unit
                counts -> swipedRight()
            }
        }
        try {
            progress.collect {
                if (!swiped) {
                    tap = interruptedTap.value?.takeIf { (touch, _) -> touch == lastTouchDownTime }?.second
                    fromButton = tap != null
                }
                swiped = true
                lastX = it.touchX
                maxX = maxOf(maxX, lastX)
                val moved = Offset(it.touchX - lastTouchDownX, it.touchY - lastTouchDownY)
                debugLog(TAG) { "progress moved=$moved tap=${tap?.index}" }
                tap = tap?.takeIf { touch -> touch.staysOn(moved) }
            }
            debugLog(TAG) { "invoked swiped=$swiped down=$lastTouchDownX last=$lastX" }
            if (swiped) finished(counts = true) else pressedBack()
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            debugLog(TAG) { "cancelled down=$lastTouchDownX last=$lastX max=$maxX" }
            // The system sometimes cancels fast swipes. Fingers pulled back stay a cancel.
            if (swiped) finished(counts = Gestures.cancelledBackCounts(lastTouchDownX, lastX, maxX, swipeMin))
            throw e
        }
    }
    // Which tip this side shows, if any. Only on a card that is fully there: not while rating, covered or failed.
    val minImage = with(LocalDensity.current) { 32.dp.toPx() }
    val zoomable = revealed && (tipTargets[TipTargetKeys.IMAGE]?.bounds?.height ?: 0f) >= minImage
    val tipReady = previewCard == null && session.loaded && current != null && !session.busy && !covered && session.error == null
    val tipCandidate = when {
        !tipReady -> null
        revealed -> Tips.answer(tipsSeen, settings.swipeLeft, settings.swipeRight, zoomable, settings.gradeButtons.isNotEmpty(), tipInVisit = tipDoneOnSide || shownTip != null)
        else -> Tips.question(tipsSeen, tipInVisit = tipDoneOnSide || shownTip != null)
    }
    LaunchedEffect(tipCandidate) {
        if (tipCandidate == null || shownTip != null || tipDoneOnSide) return@LaunchedEffect
        if (tipCandidate == Tip.WIZARD) wizardOpen = true else shownTip = tipCandidate
    }
    val activeTip = shownTip.takeIf { tipReady }
    val tipFrame = when (activeTip) {
        Tip.SWIPE -> swipeTip(settings.swipeLeft, settings.swipeRight, hasButtons = settings.gradeButtons.isNotEmpty(), ::dismissTip)
        Tip.BACK -> backTip(::dismissTip)
        Tip.ZOOM -> zoomTip(::dismissTip)
        Tip.BUTTONS -> buttonsTip(gradeBarSpec(settings), ::dismissTip)
        else -> null
    }
    val tipOnScreen = activeTip != null && tipVisible
    // The tip, the menu or the assistant had the crown; give it back to the card.
    LaunchedEffect(tipOnScreen, menuOpen, wizardOpen) {
        if (!tipOnScreen && !menuOpen && !wizardOpen && session.loaded && session.card != null) runCatching { focus.requestFocus() }
    }
    // A chosen tip whose target is gone again (an image scrolled out of view) is dropped, not counted as seen; it
    // comes back at its next occasion.
    LaunchedEffect(shownTip, tipOnScreen) {
        if (shownTip != null && !tipOnScreen) {
            kotlinx.coroutines.delay(TIP_LOST_MS)
            shownTip = null
        }
    }
    val screen = LocalConfiguration.current.screenHeightDp.dp
    // The round display is narrow at the top and bottom, so the text keeps wide margins there. A square or
    // upright display has its full width everywhere and needs only a small gap to the edge.
    val round = LocalConfiguration.current.isScreenRound
    val sideMargin = if (round) 28.dp else 12.dp
    // Card flags sit above the text, where a square display has no room without a wider margin.
    val shownFlag = current?.let { CardFlag.of(it.flag) }
    // With the time at the top the flag sits below it.
    val clock = showsClock()
    // In a long card it doesn't come back while text is under it: that would cover the line being read.
    val clockOut = with(LocalDensity.current) { CLOCK_OUT.roundToPx() }
    val textUnderClock by remember(scroll, clockOut) { derivedStateOf { scroll.value > clockOut } }
    if (clock && textUnderClock) HideClock()
    val flagTop = if (clock) clockSpace() - 1.dp else if (round) 15.dp else 6.dp
    val topMargin = when {
        shownFlag != null && clock -> flagTop + 20.dp
        round -> 36.dp
        shownFlag != null -> 26.dp
        clock -> clockSpace()
        else -> 16.dp
    }
    val gradeBar = gradeBarSpec(settings)
    val pressedGrade = rememberPressedGrade()
    val barHeight = gradeBarClearance(gradeBar)
    // Without buttons the answer keeps the same margin at the bottom as at the top.
    val answerBottom = if (gradeBar.count == 0) topMargin else barHeight + GRADE_BAR_GAP
    val gradeActions = if (settings.gradeButtons.isEmpty()) Grade.entries.map { it to stringResource(it.label) } else emptyList()
    // With an interaction source of its own the ripple is set up along with the question. Otherwise that happens on the
    // first touch of every card and delays that tap on a slow device.
    val cardPress = remember { MutableInteractionSource() }
    val menuLabel = stringResource(R.string.menu_card)
    val density = LocalDensity.current
    val doubleTapDistance = with(LocalDensity.current) { DOUBLE_TAP_DISTANCE.toPx() }
    // The time at the top scrolls away with the card.
    ScreenScaffold(scroll, scrollIndicator = null, overscrollEffect = null) {
    TipHost(tipTargets, tipFrame, onShowing = { tipVisible = it }) {
    Box(
        Modifier.fillMaxSize().background(c.background).gradeBarTaps(
            gradeBar, enabled = revealed && current != null && !session.busy && !covered && !tipVisible, pressedGrade,
            scrolls = { scroll.canScrollForward || scroll.canScrollBackward },
            onInterrupted = { interruptedTap.value = lastTouchDownTime to it },
            onTap = { tappedButton(it) },
        ).then(
            // Behind the menu or the question the card is out of reach, for screen readers too.
            if (menuOpen || wizardOpen) Modifier.clearAndSetSemantics { } else Modifier,
        ),
    ) {
        // Don't clamp an existing scroll position to 0 with an empty loading column.
        if (session.loaded) Column(
            modifier = Modifier
                .fillMaxSize()
                .cardLongPress(
                    // Not on a rating button, not on a touch that stops the scrolling text.
                    accepts = { down, size ->
                        val onButton = revealed && gradeBar.count > 0 && density
                            .gradeBarGeometry(gradeBar, size.width.toFloat(), size.height.toFloat())
                            .drawnAt(down.position.x, down.position.y)
                        !onButton && !scroll.isScrollInProgress
                    },
                    // A card that came up under the finger is not the one meant.
                    onLongPress = { down -> down.uptimeMillis >= sideShownAt && openMenu(byTouch = true) },
                )
                .then(
                    if (current != null) Modifier.semantics {
                        onLongClick(label = menuLabel) { openMenu(byTouch = false) }
                    } else Modifier,
                )
                .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = scroll), focus)
                .verticalScroll(scroll)
                .then(
                    // Not a switched-off clickable once the answer is there: that marks the card as disabled for screen
                    // readers and still takes every tap, also those meant for the rating bar (gradeBarTaps).
                    if (current != null && revealed) Modifier.semantics(mergeDescendants = true) {
                        // No rating buttons on screen: screen readers get the ratings as actions of the card.
                        if (gradeActions.isNotEmpty()) customActions = gradeActions.map { (grade, name) ->
                            CustomAccessibilityAction(name) { rate(current, grade.ordinal); true }
                        }
                    } else Modifier
                        .pointerInput(questionTouchedAt) {
                            awaitPointerEventScope {
                                while (true) {
                                    val down = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.changedToDown() }
                                    if (down != null) questionTouchedAt[0] = down.uptimeMillis
                                }
                            }
                        }
                        .clickable(cardPress, LocalIndication.current, enabled = current != null) { revealByTap() },
                )
                // Swipe shortcut (revealed only); a right swipe can also be back, see swipedRight.
                .then(
                    if (current != null) Modifier.pointerInput(current, revealed, settings) {
                        // Horizontal only once the movement is clearly horizontal (as on the right: |dy| < |dx|/2).
                        // On the round watch the thumb moves in an arc; diagonal scrolling thus stays scrolling.
                        val slop = viewConfiguration.touchSlop
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var dx = 0f
                            var dy = 0f
                            var horizontal = false
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull() ?: break
                                if (!change.pressed) break
                                // Scrolling has taken over the gesture.
                                if (!horizontal && change.isConsumed) return@awaitEachGesture
                                val delta = change.positionChange()
                                dx += delta.x
                                dy += delta.y
                                if (!horizontal) when (Gestures.axis(dx, dy, slop)) {
                                    Gestures.Axis.HORIZONTAL -> horizontal = true
                                    Gestures.Axis.VERTICAL -> return@awaitEachGesture
                                    null -> Unit
                                }
                                if (horizontal) change.consume()
                            }
                            if (!horizontal) return@awaitEachGesture
                            swipedLeft(dx)
                        }
                    } else Modifier,
                )
                // Double tap to rate; not even installed while it is off, so single taps stay as they are.
                .then(
                    if (current != null && revealed && settings.doubleTap != SwipeAction.NONE) {
                        Modifier.pointerInput(sideKey, settings.doubleTap) {
                            var first: Gestures.Tap? = null
                            awaitEachGesture {
                                val tap = awaitCardTap(scrolling = { scroll.isScrollInProgress })
                                val before = first
                                first = tap
                                if (tap != null && Gestures.isDoubleTap(before, tap, sideShownAt, session.ratedAt, doubleTapDistance)) {
                                    first = null
                                    session.card?.let { rateBySwipe(it, settings.doubleTap) }
                                }
                            }
                        }
                    } else Modifier,
                )
                .padding(horizontal = sideMargin)
                // Short text centered, longer text starts at the top and scrolls. Question and answer both sit in
                // the middle of the screen, so the text does not jump when the answer appears; an answer that
                // would reach the rating buttons moves up just enough. With the answer shown, the text runs on
                // behind the buttons (so you see that it continues) and can be scrolled until its last line is
                // fully above them.
                .centeredOnScreen(
                    screen = screen,
                    top = topMargin,
                    // Without a card (finished deck, errors: pages of their own below) there is no toast at the bottom.
                    bottom = if (revealed) answerBottom else if (current == null) 16.dp else 60.dp,
                ),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when {
                // Short local card changes without a flashing loading hint.
                !session.loaded || session.busy -> Unit
                // Finished deck and load error are pages of their own with the EdgeButton, see below.
                current == null -> Unit
                else -> {
                    val side = if (revealed) current.answer else current.question
                    val cloze = if (revealed) c.answerBg to c.answerFg else c.hintBg to c.hintFg
                    // Question: tapping the image reveals as everywhere. Answer: tapping enlarges.
                    val ctx = remember(repo, side, cloze, revealed) {
                        BlockContext(repo, side, audio, cloze, zoomable = revealed, onImageTap = { if (revealed) zoomed = it else revealByTap() })
                    }
                    Blocks(side.main, ctx, dim = false)
                    side.hints.forEach { HintChip(it) }
                    // How do you reveal? For the first cards, below the question, scrolls with the text.
                    // Not at the same time as the overlay of the last rating, otherwise two hints at once.
                    if (session.showRevealHint && ratedNote == null) {
                        Text(
                            stringResource(R.string.tap_to_reveal),
                            color = c.textDim,
                            fontSize = 12.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                        )
                    }
                    if (side.extra.isNotEmpty() && settings.extraMode != ExtraMode.HIDE) {
                        Box(Modifier.fillMaxWidth().height(1.dp).background(c.surface))
                        if (settings.extraMode == ExtraMode.SHOW || extraOpen) {
                            Blocks(side.extra, ctx, dim = true)
                        } else {
                            Text(
                                stringResource(R.string.show_more),
                                color = c.textDim,
                                fontSize = 13.sp,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(c.surface)
                                    .clickable { extraOpen = true }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                            )
                        }
                    }
                }
            }
            if (session.error !is ReviewError.LoadFailed) errorText?.let { Text(it, color = c.again, fontSize = 12.sp) }
        }

        // End of the deck and a failed load: full-screen pages with Material's EdgeButton at the bottom edge,
        // above the (then empty) card column.
        if (session.loaded && !session.busy && current == null) when (session.error) {
            is ReviewError.LoadFailed -> ErrorNote(
                stringResource(R.string.load_failed), errorText,
                onRetry = session::retryLoad,
                onBack = { leave() },
            )
            // Undo of the last rating sits on this page; the toast would cover it.
            null -> DoneNote(
                deck?.name.orEmpty(), session.studied, onBack = { leave() },
                rated = ratedNote, onUndo = ::undo,
            )
            else -> Unit
        }

        // The card's flag, at the top above the text; it scrolls along.
        if (shownFlag != null && session.loaded && !session.busy) {
            Icon(
                painterResource(R.drawable.ic_flag),
                contentDescription = stringResource(R.string.flag_shown, stringResource(shownFlag.label)),
                tint = shownFlag.color,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = flagTop)
                    .offset { IntOffset(0, -scroll.value) }
                    .size(18.dp),
            )
        }

        val barShown = revealed && current != null && gradeBar.count > 0
        // Indicates that the card continues (text under the buttons).
        // Only if something is really out of sight; every card is minimally scrollable because of the minimum height.
        if (settings.showScrollbar && session.loaded && current != null && scroll.maxValue > with(LocalDensity.current) { 60.dp.toPx() }) {
            ScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
        }
        if (barShown) {
            GradeBar(
                settings.gradeButtons, gradeBar, current.intervals,
                showLabels = settings.showButtonLabels, showIntervals = settings.showIntervals,
                showSymbols = settings.showButtonSymbols,
                pressed = pressedGrade, enabled = !session.busy, transparency = settings.gradeTransparency,
            ) { rateByButton(current, it) }
        }
        zoomed?.let { ZoomOverlay(it) { zoomed = null } }
        androidx.compose.animation.AnimatedVisibility(
            visible = ratedNote != null && current != null,
            enter = androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.fadeOut(),
            // Low on the screen, below the card text: after rating, the next card is hidden, so there are no
            // buttons there. The single-row pill is narrow enough for the round edge.
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = NOTE_BOTTOM.dp),
        ) {
            val note = ratedNote
            if (note != null) {
                // One row: rating word, divider, undo arrow. The word alone would not fit next to
                // "Undo" spelled out at the bottom of the round display, so the arrow carries the action.
                // Wear Material 3 has no toast or snackbar, so the bar stays our own; shape, colour roles and
                // label style are Material's, as on the buttons.
                val scheme = MaterialTheme.colorScheme
                val style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp, fontWeight = FontWeight.Medium)
                val noteWidth = with(LocalConfiguration.current) { ratedNoteWidth(screenWidthDp.toFloat(), isScreenRound) }.dp
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .widthIn(max = noteWidth)
                        .height(NOTE_HEIGHT.dp)
                        .clip(ButtonDefaults.shape)
                        .background(scheme.surfaceContainer.copy(alpha = 0.97f)),
                ) {
                    Text(
                        note.text,
                        color = note.color,
                        // "Suspended" is longer than any rating, in some languages much longer.
                        style = style.copy(fontSize = fittingSize(listOf(note.text), style, noteWidth - NOTE_WITHOUT_TEXT)),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).padding(start = 14.dp, end = 8.dp),
                    )
                    Box(Modifier.width(1.dp).height(16.dp).background(scheme.outlineVariant))
                    val undoLabel = stringResource(R.string.undo)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxHeight()
                            .clickable(onClickLabel = undoLabel) { undo(note) }
                            .padding(start = 8.dp, end = 12.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.ic_undo),
                            contentDescription = undoLabel,
                            tint = scheme.primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
    val menuCard = session.card
    menuOpenedBy?.takeIf { menuCard != null }?.let { openedBy ->
        CardMenu(
            flag = menuCard!!.flag,
            marked = menuCard.marked,
            openedBy = openedBy,
            onFlag = { setFlag(menuCard, it) },
            onMark = { setMarked(menuCard, it) },
            onRemove = { remove(menuCard, it) },
            onUndo = undoable?.let { step -> { undoFromMenu(step) } },
            onClose = { menuOpenedBy = null },
        )
    }
    if (wizardOpen) FirstButtonWizard {
        tipStore.markSeen(Tip.WIZARD)
        tipDoneOnSide = true
        wizardOpen = false
    }
    }
    }
}

/** Overlay after a rating, bury or suspend; [step] is what its undo takes back. */
private data class RatedNote(val text: String, val color: Color, val step: UndoableStep)

/**
 * How long the note is there, in seconds, as [chosen] in the settings. On the finished screen ([deckDone]) there is no
 * card whose menu has undo as well, so the button there stays a little longer.
 */
internal fun ratedNoteSeconds(chosen: Int, deckDone: Boolean): Int = if (deckDone) maxOf(chosen, DONE_UNDO_SECONDS) else chosen

private const val DONE_UNDO_SECONDS = 3
private const val NOTE_BOTTOM = 22f
private const val NOTE_HEIGHT = 32f
/** Paddings, divider and arrow of the note. */
private val NOTE_WITHOUT_TEXT = 61.dp

/** Largest width (dp) of the note after a rating: on a round display its rounded ends have to stay inside the circle. */
internal fun ratedNoteWidth(display: Float, round: Boolean): Float {
    if (!round) return NOTE_MAX_WIDTH
    val end = NOTE_HEIGHT / 2
    val radius = display / 2
    val reach = radius - end - 4f
    val down = radius - NOTE_BOTTOM - end
    return minOf(NOTE_MAX_WIDTH, 2 * (sqrt(reach * reach - down * down) + end))
}

private const val NOTE_MAX_WIDTH = 150f
/** Paddings of the undo button on the finished screen and the gap after its arrow. */
private val DONE_UNDO_PADDING = 36.dp

/**
 * The line "N cards studied in <deck>" on the finished screen. With a large system font it is left out, so that the
 * undo button still fits above the EdgeButton on small round watches.
 */
internal fun showsDoneCount(fontScale: Float) = fontScale < 1.15f

/**
 * End of a deck: what has been done, "Back to decks" as the button of [EdgeButtonPage] and, as long as
 * the toast would have been shown, a compact button to undo the last rating, bury or suspend.
 */
@Composable
private fun DoneNote(deckName: String, studied: Int, onBack: () -> Unit, rated: RatedNote?, onUndo: (RatedNote) -> Unit) {
    val c = LocalAnkiColors.current
    val scheme = MaterialTheme.colorScheme
    // Larger texts on larger displays; the undo button grows half as much.
    val scale = pageTextScale()
    val undoScale = 1f + (scale - 1f) / 2
    // Undo for the last card, as long as the toast would have been shown. It sits midway between the centred text
    // and "Back to decks" while it is shown or fading out.
    val undoVisible = remember { androidx.compose.animation.core.MutableTransitionState(rated != null) }
    undoVisible.targetState = rated != null
    // Burying or suspending the last card finishes the deck as well, also without a rating before.
    val justFinished = remember { rated != null }
    val finished = studied > 0 || justFinished
    val undo: (@Composable () -> Unit)? = if (undoVisible.currentState || undoVisible.targetState) {
        {
            androidx.compose.animation.AnimatedVisibility(
                visibleState = undoVisible,
                enter = androidx.compose.animation.fadeIn(),
                exit = androidx.compose.animation.fadeOut(),
            ) {
                // Keeps the last note while fading out.
                val note = remember { mutableStateOf(rated) }.apply { if (rated != null) value = rated }.value
                if (note != null) BoxWithConstraints {
                    val iconSize = 16.dp * undoScale
                    val style = MaterialTheme.typography.labelSmall.let {
                        it.copy(fontSize = it.fontSize * undoScale, letterSpacing = 0.sp)
                    }
                    // Material's compact button: undo arrow and the word of the note in its colour. While fading out
                    // it is only a picture of itself.
                    val container = ButtonDefaults.filledTonalButtonColors().containerColor
                    CompactButton(
                        onClick = { onUndo(note) },
                        enabled = rated != null,
                        modifier = if (rated != null) Modifier else Modifier.clearAndSetSemantics { },
                        icon = {
                            Icon(
                                painterResource(R.drawable.ic_undo),
                                contentDescription = stringResource(R.string.undo),
                                tint = scheme.primary,
                                modifier = Modifier.size(iconSize),
                            )
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(disabledContainerColor = container),
                    ) {
                        Text(
                            note.text,
                            color = note.color,
                            style = style.copy(
                                fontSize = fittingSize(listOf(note.text), style, this@BoxWithConstraints.maxWidth - iconSize - DONE_UNDO_PADDING),
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    } else null
    EdgeButtonPage(stringResource(R.string.back_to_decks), onBack, below = undo) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (finished) "✓" else "☕", color = c.good, fontSize = 20.sp * scale)
            Text(
                if (finished) stringResource(R.string.done_title) else stringResource(R.string.nothing_due),
                color = scheme.onSurface,
                fontSize = 16.sp * scale,
                // Titles and button labels in medium weight, other text normal (see AnkiTheme).
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
            )
        }
        if (showsDoneCount(LocalDensity.current.fontScale)) Text(
            if (studied > 0) androidx.compose.ui.res.pluralStringResource(R.plurals.done_count, studied, studied, deckName)
            else deckName,
            color = scheme.onSurfaceVariant,
            fontSize = 13.sp * scale,
            textAlign = TextAlign.Center,
        )
    }
}

/** Gap between the card text's last line and the rating bar on round displays. */
private val GRADE_BAR_GAP = 8.dp

/** How far apart the two taps of a double tap may be. */
private val DOUBLE_TAP_DISTANCE = 48.dp

/**
 * The next touch, if it is a tap on the card itself; null for anything else: scrolling, swiping, a second finger, a
 * touch that stops a moving list ([scrolling]), and taps already taken by an image, a sound, a link or the rating bar.
 * Follows the touch in the final pass: the bar may take a tap only there, see [gradeBarTaps].
 */
private suspend fun AwaitPointerEventScope.awaitCardTap(scrolling: () -> Boolean): Gestures.Tap? {
    val down = awaitFirstDown(requireUnconsumed = false)
    var tap = !down.isConsumed && !scrolling()
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Final)
        val change = event.changes.firstOrNull { it.id == down.id } ?: return null
        if (event.changes.size > 1 || change.isConsumed) tap = false
        if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) tap = false
        if (!change.pressed) {
            return if (tap) Gestures.Tap(down.uptimeMillis, change.uptimeMillis, down.position.x, down.position.y) else null
        }
    }
}

/**
 * Centers the content within a [screen]-high area. Growing content moves up just enough to keep
 * [bottom] free; once it no longer fits, it starts at [top] and the height covers both margins (scrolling).
 */
private fun Modifier.centeredOnScreen(screen: Dp, top: Dp, bottom: Dp) = layout { measurable, constraints ->
    val content = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    val (y, height) = centeredContent(content.height.toFloat(), screen.toPx(), top.toPx(), bottom.toPx())
    layout(content.width, height.roundToInt()) { content.place(0, y.roundToInt()) }
}

/** Top offset and total height for content of height [content], see [centeredOnScreen]. */
internal fun centeredContent(content: Float, screen: Float, top: Float, bottom: Float): Pair<Float, Float> {
    val y = maxOf(top, minOf((screen - content) / 2, screen - bottom - content))
    return y to maxOf(screen, y + content + bottom)
}

private fun vibrate(context: android.content.Context, effect: Int) {
    // VibratorManager came with Android 12. On Android 11 (Wear OS 3, minSdk) a release build crashes as soon as
    // it names that class, so there the vibrator service is asked for directly.
    val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
        Android12.defaultVibrator(context)
    } else {
        context.getSystemService(android.os.Vibrator::class.java)
    } ?: return
    runCatching { vibrator.vibrate(android.os.VibrationEffect.createPredefined(effect)) }
}

/** Calls that need Android 12, in a class of their own so that Android 11 never has to load it. */
@androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.S)
private object Android12 {
    fun defaultVibrator(context: android.content.Context): android.os.Vibrator? =
        context.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
}
