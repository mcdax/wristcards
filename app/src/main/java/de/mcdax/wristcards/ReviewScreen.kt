package de.mcdax.wristcards

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.compose.foundation.layout.PaddingValues
import androidx.wear.compose.material3.ButtonDefaults
import androidx.wear.compose.material3.CompactButton
import androidx.wear.compose.material3.CompactButtonDefaults
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import anki.decks.DeckTreeNode
import anki.scheduler.CardAnswer
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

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
    // Overlay after every rating, with undo, for as long as it is visible.
    var ratedNote by remember { mutableStateOf<RatedNote?>(null) }
    val ratedLabels = listOf(
        stringResource(R.string.rated_again), stringResource(R.string.rated_hard),
        stringResource(R.string.rated_good), stringResource(R.string.rated_easy),
    )
    // Intro tips (Tips.kt): at most one per side of a card. A side that has shown one shows no other; the gesture
    // handlers below route around a shown tip (Tips.performs).
    val tipStore = remember { TipStore.get(context) }
    val tipsSeen by tipStore.seen.collectAsState()
    val tipTargets = remember { TipTargets() }
    val sideKey = Triple(session.card?.queued?.card?.id, session.card?.queued?.card?.reps, session.revealed)
    var shownTip by remember(sideKey) { mutableStateOf<Tip?>(null) }
    var tipDoneOnSide by remember(sideKey) { mutableStateOf(false) }
    // Whether the chosen tip is really on screen (TipHost); gestures and the crown go by this.
    var tipVisible by remember(sideKey) { mutableStateOf(false) }
    fun dismissTip() {
        val tip = shownTip ?: return
        tipStore.markSeen(tip)
        shownTip = null
        tipDoneOnSide = true
    }
    // The undo tip keeps the note (and its undo) on screen until it is closed; the note's time starts again then.
    val undoTipShown = shownTip == Tip.UNDO
    LaunchedEffect(ratedNote, undoTipShown) {
        if (ratedNote != null && !undoTipShown) {
            kotlinx.coroutines.delay(settings.ratedNoteSeconds * 1000L)
            ratedNote = null
        }
    }
    // At the latest when the next card's answer is shown: undo then refers to a card no longer in view.
    LaunchedEffect(session.revealed) {
        if (session.revealed) ratedNote = null
    }
    val errorText = when (val e = session.error) {
        ReviewError.RateFailed -> stringResource(R.string.rating_failed)
        ReviewError.UndoFailed -> stringResource(R.string.undo_failed)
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

    fun rate(current: ReviewCard, idx: Int) = session.rate(
        current, idx,
        onRated = {
            if (settings.ratedNoteSeconds > 0) {
                ratedNote = RatedNote(ratedLabels[idx], listOf(c.again, c.hard, c.good, c.easy)[idx], current.queued.card.id)
            }
            if (settings.vibrateOnRate) vibrate(context, android.os.VibrationEffect.EFFECT_TICK)
        },
        onDeckDone = { if (settings.vibrateOnDeckDone) vibrate(context, android.os.VibrationEffect.EFFECT_DOUBLE_CLICK) },
    )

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

    fun undo(note: RatedNote) {
        ratedNote = null
        session.undo(note.cardId)
    }

    val current = session.card
    val revealed = session.revealed
    // The system intercepts right swipes before the card sees them. From the left edge (BACK_ZONE) = back,
    // otherwise revealed = rate, hidden = nothing. The back button gives no swipe progress and always goes back.
    val screenWidth = context.resources.displayMetrics.widthPixels
    val swipeMin = with(LocalDensity.current) { 50.dp.toPx() }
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
    val leftMin = with(LocalDensity.current) { 80.dp.toPx() }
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
    DisposableEffect(zoomed == null) {
        val handler = { latestSwipe() }
        val leftHandler = { dx: Float -> latestLeftSwipe(dx) }
        if (zoomed == null) {
            onRightSwipe = handler
            onLeftSwipe = leftHandler
        }
        onDispose {
            if (onRightSwipe === handler) onRightSwipe = null
            if (onLeftSwipe === leftHandler) onLeftSwipe = null
        }
    }
    androidx.activity.compose.PredictiveBackHandler(enabled = zoomed == null) { progress ->
        var swiped = false
        var lastX = 0f
        var maxX = 0f
        try {
            progress.collect {
                swiped = true
                lastX = it.touchX
                maxX = maxOf(maxX, lastX)
            }
            debugLog(TAG) { "invoked swiped=$swiped down=$lastTouchDownX last=$lastX" }
            if (swiped) swipedRight() else pressedBack()
        } catch (e: kotlin.coroutines.cancellation.CancellationException) {
            debugLog(TAG) { "cancelled down=$lastTouchDownX last=$lastX max=$maxX" }
            // The system sometimes cancels fast swipes. Fingers pulled back stay a cancel.
            if (swiped && Gestures.cancelledBackCounts(lastTouchDownX, lastX, maxX, swipeMin)) swipedRight()
            throw e
        }
    }
    // Which tip this side shows, if any. Only on a card that is fully there: not while rating, zoomed or failed.
    val minImage = with(LocalDensity.current) { 32.dp.toPx() }
    val undoShown = ratedNote != null && tipTargets[TipTargetKeys.UNDO] != null
    val zoomable = revealed && (tipTargets[TipTargetKeys.IMAGE]?.bounds?.height ?: 0f) >= minImage
    val tipReady = previewCard == null && session.loaded && current != null && !session.busy && zoomed == null && session.error == null
    val tipCandidate = when {
        !tipReady -> null
        revealed -> Tips.answer(tipsSeen, settings.swipeLeft, settings.swipeRight, zoomable, tipInVisit = tipDoneOnSide || shownTip != null)
        else -> Tips.question(tipsSeen, undoShown, tipInVisit = tipDoneOnSide || shownTip != null)
    }
    LaunchedEffect(tipCandidate) {
        if (tipCandidate != null && shownTip == null && !tipDoneOnSide) shownTip = tipCandidate
    }
    val activeTip = shownTip.takeIf { tipReady }
    val tipFrame = when (activeTip) {
        Tip.SWIPE -> swipeTip(settings.swipeLeft, settings.swipeRight, ::dismissTip)
        Tip.UNDO -> undoTip(::dismissTip)
        Tip.BACK -> backTip(::dismissTip)
        Tip.ZOOM -> zoomTip(::dismissTip)
        else -> null
    }
    val tipOnScreen = activeTip != null && tipVisible
    // The tip had the crown; give it back to the card.
    LaunchedEffect(tipOnScreen) {
        if (!tipOnScreen && session.loaded && session.card != null) runCatching { focus.requestFocus() }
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
    val topMargin = if (round) 36.dp else 16.dp
    TipHost(tipTargets, tipFrame, onShowing = { tipVisible = it }) {
    Box(Modifier.fillMaxSize().background(c.background)) {
        // Don't clamp an existing scroll position to 0 with an empty loading column.
        if (session.loaded) Column(
            modifier = Modifier
                .fillMaxSize()
                .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = scroll), focus)
                .verticalScroll(scroll)
                .clickable(enabled = current != null && !revealed) { session.reveal() }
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
                .padding(horizontal = sideMargin)
                // Short text centered, longer text starts at the top and scrolls. The question sits in the
                // middle of the screen; the answer in the middle of the free space between the top margin and
                // the rating buttons, so it does not look pushed onto them. With the answer shown, the text
                // runs faded behind the buttons (so you see that it continues) and can be scrolled until its
                // last line is fully above them.
                .centeredOnScreen(
                    screen = screen,
                    middle = if (revealed) (topMargin + screen - gradeBarClearance(settings.twoButtons)) / 2 else screen / 2,
                    top = topMargin,
                    // Without a card (finished deck, errors: pages of their own below) there is no toast at the bottom.
                    bottom = if (revealed) gradeBarClearance(settings.twoButtons) + 14.dp else if (current == null) 16.dp else 60.dp,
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
                        BlockContext(repo, side, audio, cloze, zoomable = revealed, onImageTap = { if (revealed) zoomed = it else session.reveal() })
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

        // Indicates that the card continues (text under the buttons).
        // Only if something is really out of sight; every card is minimally scrollable because of the minimum height.
        if (settings.showScrollbar && session.loaded && current != null && scroll.maxValue > with(LocalDensity.current) { 60.dp.toPx() }) {
            ScrollBar(scroll, Modifier.align(Alignment.CenterEnd))
        }
        if (revealed && current != null) {
            // Text behind the buttons stays faintly visible.
            Box(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(gradeBarClearance(settings.twoButtons) + 20.dp)
                    .background(Brush.verticalGradient(0f to Color.Transparent, 0.25f to c.background.copy(alpha = 0.75f), 1f to c.background.copy(alpha = 0.92f))),
            )
            GradeBar(
                current.intervals, enabled = !session.busy, twoButtons = settings.twoButtons,
                showLabels = settings.showButtonLabels, showIntervals = settings.showIntervals,
            ) { rate(current, it) }
        }
        zoomed?.let { ZoomOverlay(it) { zoomed = null } }
        androidx.compose.animation.AnimatedVisibility(
            visible = ratedNote != null && current != null,
            enter = androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.fadeOut(),
            // Low on the screen, below the card text: after rating, the next card is hidden, so there are no
            // buttons there. The single-row pill is narrow enough for the round edge.
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 22.dp),
        ) {
            val note = ratedNote
            if (note != null) {
                // One row: rating word, divider, undo arrow. The word alone would not fit next to
                // "Undo" spelled out at the bottom of the round display, so the arrow carries the action.
                // Wear Material 3 has no toast or snackbar, so the bar stays our own; shape, colour roles and
                // label style are Material's, as on the buttons.
                val scheme = MaterialTheme.colorScheme
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .widthIn(max = TOAST_MAX_WIDTH)
                        .height(32.dp)
                        .tipTarget(TipTargetKeys.UNDO_NOTE)
                        .clip(ButtonDefaults.shape)
                        .background(scheme.surfaceContainer.copy(alpha = 0.97f)),
                ) {
                    Text(
                        note.text,
                        color = note.color,
                        style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp),
                        fontWeight = FontWeight.Medium,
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
                            .tipTarget(TipTargetKeys.UNDO, onTap = { undo(note) })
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
    }
}

/** Overlay after a rating; cardId for undo. */
private data class RatedNote(val text: String, val color: Color, val cardId: Long)




/**
 * The line "N cards studied in <deck>" on the finished screen. With a large system font it is left out, so that the
 * undo button still fits above the EdgeButton on small round watches.
 */
internal fun showsDoneCount(fontScale: Float) = fontScale < 1.15f

/**
 * End of a deck: what has been done, "Back to decks" as the button of [EdgeButtonPage] and, as long as
 * the toast would have been shown, a compact button to undo the last rating.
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
    val undo: (@Composable () -> Unit)? = if (undoVisible.currentState || undoVisible.targetState) {
        {
            androidx.compose.animation.AnimatedVisibility(
                visibleState = undoVisible,
                enter = androidx.compose.animation.fadeIn(),
                exit = androidx.compose.animation.fadeOut(),
            ) {
                // Keeps the last note while fading out.
                val note = remember { mutableStateOf(rated) }.apply { if (rated != null) value = rated }.value
                if (note != null) {
                    // Material's compact button: undo arrow and the rating word in its colour.
                    CompactButton(
                        onClick = { onUndo(note) },
                        icon = {
                            Icon(
                                painterResource(R.drawable.ic_undo),
                                contentDescription = stringResource(R.string.undo),
                                tint = scheme.primary,
                                modifier = Modifier.size(16.dp * undoScale),
                            )
                        },
                        colors = ButtonDefaults.filledTonalButtonColors(),
                    ) {
                        Text(
                            note.text,
                            color = note.color,
                            style = MaterialTheme.typography.labelSmall.let {
                                it.copy(fontSize = it.fontSize * undoScale, letterSpacing = 0.sp)
                            },
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    } else null
    EdgeButtonPage(stringResource(R.string.back_to_decks), onBack, below = undo) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(if (studied > 0) "✓" else "☕", color = c.good, fontSize = 20.sp * scale)
            Text(
                if (studied > 0) stringResource(R.string.done_title) else stringResource(R.string.nothing_due),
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

/**
 * Rating buttons at the bottom edge: word on top, next review small below.
 * On a round display each button sits as low as the circle lets it (see [gradeBarBottoms]), so the outer ones sit
 * higher, like the edge of the display; on a display that is not round they form a straight row over the full
 * width, right at the bottom edge. onRate gets the index (Again, Hard, Good, Easy).
 */
@Composable
private fun androidx.compose.foundation.layout.BoxScope.GradeBar(
    intervals: List<String>,
    enabled: Boolean,
    twoButtons: Boolean,
    showLabels: Boolean,
    showIntervals: Boolean,
    onRate: (Int) -> Unit,
) {
    val c = LocalAnkiColors.current
    val scheme = MaterialTheme.colorScheme
    // "Again" is Material's error role; Hard, Good and Easy have no Material role and keep Anki's colours.
    val colors = listOf(scheme.onErrorContainer, c.hard, c.good, c.easy)
    val containers = listOf(scheme.errorContainer, tonalContainer(c.hard, scheme.background), tonalContainer(c.good, scheme.background), tonalContainer(c.easy, scheme.background))
    val labelStyle = MaterialTheme.typography.labelSmall.copy(letterSpacing = 0.sp)
    val labels = listOf(
        stringResource(R.string.opt_again), stringResource(R.string.opt_hard),
        stringResource(R.string.opt_good), stringResource(R.string.opt_easy),
    )
    val buttons = if (twoButtons) listOf(0, 2) else listOf(0, 1, 2, 3)
    val screen = LocalConfiguration.current.screenWidthDp
    val round = LocalConfiguration.current.isScreenRound
    val gap = gradeBarGap(twoButtons)
    // Four buttons must fit the round display; two wide ones sit in the middle.
    val width = gradeBarButtonWidth(screen, round, twoButtons)
    // Without words and without times a symbol remains, so the button isn't empty.
    val symbols = listOf("✕", "–", "✓", "★")
    val twoLines = showLabels && showIntervals
    val height = gradeButtonHeight(twoLines)
    // Each button as low as the display allows: on the round edge, or at the bottom edge of other displays.
    val bottoms = gradeBarBottoms(screen, round, buttons.size, width, gap, height)
    // Material's CompactButton is 48 dp tall: a 32 dp container plus 8 dp of tap padding above and below. The
    // container keeps the old height here (the slot replaces the 48 dp). The row sits 8 dp lower, so the lower tap
    // padding may run off the display and the container ends exactly [bottoms] above the bottom edge.
    val tapPadding = CompactButtonDefaults.TapTargetPadding.calculateTopPadding().value
    Row(
        modifier = Modifier.align(Alignment.BottomCenter).offset(y = tapPadding.dp),
        horizontalArrangement = Arrangement.spacedBy(gap.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        buttons.forEachIndexed { pos, i ->
            val color = colors[i]
            Column(Modifier.padding(bottom = bottoms[pos].dp)) {
                // What of the tap padding runs off the display is added above the button, so its tap target on the
                // display stays at least 48 dp tall. It has no ripple of its own; the button's semantics stay unchanged.
                val extra = gradeButtonTapExtra(bottoms[pos], height, tapPadding)
                if (extra > 0f) {
                    Box(
                        Modifier.width(width.dp).height(extra.dp)
                            .pointerInput(enabled, i) { detectTapGestures { if (enabled) onRate(i) } },
                    )
                }
                CompactButton(
                    onClick = { onRate(i) },
                    enabled = enabled,
                    modifier = Modifier
                        .width(width.dp)
                        .height(gradeButtonSlot(twoLines, tapPadding).dp),
                    // Opaque tonal containers, so card text behind them doesn't show through.
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = containers[i],
                        contentColor = color,
                        disabledContainerColor = tonalContainer(color, scheme.background, TONAL_DISABLED_ALPHA),
                        // The buttons are disabled only for a moment while a rating is saved; dimming the words would flicker.
                        disabledContentColor = color,
                    ),
                    // Material's 12 dp side padding would leave no room for the word on a 33 dp button.
                    contentPadding = PaddingValues(0.dp),
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxSize(),
                    ) {
                        if (showLabels || !showIntervals) {
                            // Shrinks long words (e.g. "Nochmal" on narrow buttons) instead of cutting them off.
                            androidx.compose.foundation.text.BasicText(
                                if (showLabels) labels[i] else symbols[i],
                                style = labelStyle.copy(color = color, fontWeight = FontWeight.Medium, lineHeight = 11.sp),
                                maxLines = 1,
                                softWrap = false,
                                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(
                                    minFontSize = 7.sp, maxFontSize = if (showLabels) 10.sp else 15.sp, stepSize = 0.5.sp,
                                ),
                                modifier = Modifier.padding(horizontal = 2.dp),
                            )
                        }
                        if (showIntervals) {
                            androidx.compose.foundation.text.BasicText(
                                intervals.getOrElse(i) { "" },
                                style = labelStyle.copy(
                                    color = if (twoLines) color.copy(alpha = 0.8f) else color,
                                    fontWeight = if (twoLines) FontWeight.Normal else FontWeight.Medium,
                                    lineHeight = 10.sp,
                                ),
                                maxLines = 1,
                                softWrap = false,
                                autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(
                                    minFontSize = 7.sp, maxFontSize = if (twoLines) 9.sp else 11.sp, stepSize = 0.5.sp,
                                ),
                                modifier = Modifier.padding(horizontal = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Visible height in dp of a rating button: word and time in two lines, or one of them. */
internal fun gradeButtonHeight(twoLines: Boolean): Float = if (twoLines) 40f else 34f

/** Height of a rating button's slot: Material's CompactButton draws its container [tapPadding] dp inside on top and bottom. */
internal fun gradeButtonSlot(twoLines: Boolean, tapPadding: Float): Float = gradeButtonHeight(twoLines) + 2 * tapPadding

/**
 * Gap between the bottom edge and the middle buttons the button widths are tuned for. The buttons themselves now
 * sit lower (see [gradeBarBottoms]); this only keeps their size as it was.
 */
internal const val GRADE_BAR_BOTTOM = 14f

/** Gap between two rating buttons. */
internal fun gradeBarGap(twoButtons: Boolean): Float = if (twoButtons) 12f else 2f

/** Width of one rating button: two wide ones in the middle, or four that fit the display (see [gradeButtonWidth]). */
internal fun gradeBarButtonWidth(screenDp: Int, round: Boolean, twoButtons: Boolean): Float =
    if (twoButtons) 70f
    else gradeButtonWidth(screenDp, 4, gradeBarGap(false), maxWidth = 44f, raisedBottom = GRADE_BAR_BOTTOM + gradeBarRaise(screenDp, round), round = round)

/** Corner radius of Material's CompactButton (the theme's medium shape); drawn at most half the shorter side. */
internal const val GRADE_BUTTON_CORNER = 18f

/** Safety band inside the round edge, as a fraction of the radius: the MARGIN of ci/round_test.py. */
internal const val ROUND_EDGE_MARGIN = 0.01f

/**
 * Gap in dp between the bottom edge of a round display of [screenDp] dp and a button [width] x [height] dp with
 * [corner] dp rounded corners whose outer side is [outerX] dp from the vertical centre line, so that its lower
 * outer corner lies on the circle shrunk by [ROUND_EDGE_MARGIN]: as low as possible without being cut off.
 */
internal fun bottomOnRoundEdge(screenDp: Int, outerX: Float, width: Float, height: Float, corner: Float = GRADE_BUTTON_CORNER): Float {
    val r = screenDp / 2f
    val c = minOf(corner, width / 2, height / 2)
    // The lower outer corner is a quarter circle of radius c; its centre must stay c inside the shrunk circle.
    val inner = r * (1 - ROUND_EDGE_MARGIN) - c
    val dx = (outerX - c).coerceAtLeast(0f)
    if (dx >= inner) return r - c
    return (r - c - kotlin.math.sqrt(inner * inner - dx * dx)).coerceAtLeast(0f)
}

/**
 * Gap in dp between the bottom edge and each of [count] rating buttons ([width] x [height] dp, [gap] dp apart,
 * centred): on a round display each one as low as the circle allows ([bottomOnRoundEdge]), so the outer ones
 * sit higher by themselves; on a display that is not [round] all of them right at the bottom edge.
 */
internal fun gradeBarBottoms(screenDp: Int, round: Boolean, count: Int, width: Float, gap: Float, height: Float): List<Float> {
    if (!round) return List(count) { 0f }
    val total = count * width + (count - 1) * gap
    return List(count) { k ->
        val left = -total / 2 + k * (width + gap)
        bottomOnRoundEdge(screenDp, maxOf(kotlin.math.abs(left), kotlin.math.abs(left + width)), width, height)
    }
}

/**
 * Extra tap area in dp above a rating button whose container ends [bottom] dp above the bottom edge: the part of
 * the lower [tapPadding] that runs off the display, so that at least 48 dp of the tap target stay on it.
 */
internal fun gradeButtonTapExtra(bottom: Float, height: Float, tapPadding: Float): Float =
    (48f - (tapPadding + height + minOf(tapPadding, bottom))).coerceAtLeast(0f)

/**
 * How far above [GRADE_BAR_BOTTOM] the outer rating buttons' width is fitted to the round edge: 10 dp at 192 dp
 * and below, rising to 18 dp at 227 dp and above, where the extra room makes all four buttons wider. 0 on a display
 * that is not [round]: there is no edge to follow. Only the width depends on it; the position is [gradeBarBottoms].
 */
internal fun gradeBarRaise(screenDp: Int, round: Boolean = true): Float =
    if (round) 10f + 8f * ((screenDp - 192) / 35f).coerceIn(0f, 1f) else 0f

/** Height of the rating row from the bottom edge (padding, raised outer buttons, button height, gap). */
/**
 * Centers the content on [middle] within a [screen]-high area. Growing content moves up just enough to keep
 * [bottom] free; once it no longer fits, it starts at [top] and the height covers both margins (scrolling).
 */
private fun Modifier.centeredOnScreen(screen: Dp, middle: Dp, top: Dp, bottom: Dp) = layout { measurable, constraints ->
    val content = measurable.measure(constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity))
    val (y, height) = centeredContent(content.height.toFloat(), screen.toPx(), middle.toPx(), top.toPx(), bottom.toPx())
    layout(content.width, height.roundToInt()) { content.place(0, y.roundToInt()) }
}

/** Top offset and total height for content of height [content], see [centeredOnScreen]. */
internal fun centeredContent(content: Float, screen: Float, middle: Float, top: Float, bottom: Float): Pair<Float, Float> {
    val y = maxOf(top, minOf(middle - content / 2, screen - bottom - content))
    return y to maxOf(screen, y + content + bottom)
}

@Composable
private fun gradeBarClearance(twoButtons: Boolean): Dp {
    val configuration = LocalConfiguration.current
    return gradeBarTop(configuration.screenWidthDp, configuration.isScreenRound, twoButtons).dp
}

/**
 * Height in dp of the rating row from the bottom edge (highest button with word and time, plus 2 dp): the card
 * text keeps this much free at the bottom once the answer is shown.
 */
internal fun gradeBarTop(screenDp: Int, round: Boolean, twoButtons: Boolean): Float {
    val height = gradeButtonHeight(twoLines = true)
    val bottoms = gradeBarBottoms(
        screenDp, round, if (twoButtons) 2 else 4, gradeBarButtonWidth(screenDp, round, twoButtons), gradeBarGap(twoButtons), height,
    )
    return bottoms.max() + height + 2f
}

/** Gap between the rating row and the left and right edge of a display that is not round. */
private const val GRADE_BAR_SIDE = 8f

/**
 * Width of one rating button so that the row, with its outer buttons raised to [raisedBottom] dp above the
 * bottom edge, stays inside the round display of [screenDp] dp. The rounded corners may touch the edge.
 * On a display that is not [round] the row may use the full width minus a small gap on both sides.
 */
internal fun gradeButtonWidth(
    screenDp: Int, count: Int, gap: Float, maxWidth: Float, raisedBottom: Float, round: Boolean = true,
): Float {
    if (!round) return ((screenDp - 2 * GRADE_BAR_SIDE - gap * (count - 1)) / count).coerceIn(24f, maxWidth)
    val r = screenDp / 2f
    val dy = r - raisedBottom
    val reach = kotlin.math.sqrt((r * r - dy * dy).coerceAtLeast(0f)) + 6f
    return ((2 * reach - gap * (count - 1)) / count).coerceIn(24f, maxWidth)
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
