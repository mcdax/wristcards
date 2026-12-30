package de.mcdax.wristcards

import android.content.Context
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ClipOp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.GlobalPositionAwareModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.wear.compose.foundation.rotary.RotaryScrollableDefaults
import androidx.wear.compose.foundation.rotary.rotaryScrollable
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin

/** Preference file of the UI hints: the reveal hint's counter and the seen tips. Not part of the settings. */
internal const val HINT_PREFS = "ui_hints"

/** Touches starting this soon after a tip appears are swallowed without closing it (see TipOverlay). */
internal const val TIP_GRACE_MS = 400L

/** Height of a tip's button (its touch target plus the gap to the text). */
private val TIP_BUTTON_HEIGHT = 44.dp

/** How long a chosen tip may wait for its target before the screen drops it (unseen). */
internal const val TIP_LOST_MS = 600L

/**
 * Seen tips and whether a sync ever succeeded, in [HINT_PREFS] next to the reveal hint's counter (not in the
 * settings: they are no choice of the user, and "Show tips again" resets them all).
 */
internal class TipStore private constructor(context: Context) {
    companion object {
        @Volatile private var instance: TipStore? = null

        fun get(context: Context): TipStore =
            instance ?: synchronized(this) { instance ?: TipStore(context.applicationContext).also { instance = it } }

        private const val KEY_SEEN = "tipsSeen"
        private const val KEY_SYNCED = "tipsSyncedOnce"
        private const val KEY_RATINGS = "ratingsGiven"
    }

    private val prefs = context.getSharedPreferences(HINT_PREFS, Context.MODE_PRIVATE)
    private val seenState = MutableStateFlow(Tips.parse(prefs.getStringSet(KEY_SEEN, null)))
    private val syncedState = MutableStateFlow(prefs.getBoolean(KEY_SYNCED, false))

    val seen: StateFlow<Set<Tip>> = seenState.asStateFlow()
    val syncedOnce: StateFlow<Boolean> = syncedState.asStateFlow()

    private val ratingsState = MutableStateFlow(prefs.getInt(KEY_RATINGS, 0))

    /** Ratings given on this device, counted up to [RATINGS_BEFORE_LABELS_QUESTION]. */
    val ratings: StateFlow<Int> = ratingsState.asStateFlow()

    fun rated() {
        if (ratingsState.value >= RATINGS_BEFORE_LABELS_QUESTION) return
        ratingsState.value++
        prefs.edit().putInt(KEY_RATINGS, ratingsState.value).apply()
    }

    fun markSeen(tip: Tip) = store(seenState.value + tip)

    fun skipAll() = store(Tips.skipAll(seenState.value))

    /** "Show tips again": every tip and the reveal hint of the first cards come back. */
    @Synchronized
    fun reset() {
        prefs.edit().remove(KEY_SEEN).remove(REVEALS_SEEN_KEY).apply()
        seenState.value = emptySet()
    }

    fun synced() {
        if (syncedState.value) return
        prefs.edit().putBoolean(KEY_SYNCED, true).apply()
        syncedState.value = true
    }

    @Synchronized
    private fun store(seen: Set<Tip>) {
        if (seen == seenState.value) return
        prefs.edit().putStringSet(KEY_SEEN, Tips.keys(seen)).apply()
        seenState.value = seen
    }
}

/** Names of the parts of a screen a tip points at ([tipTarget]). */
internal object TipTargetKeys {
    const val DECK = "deck"
    const val UNDO = "undo"
    const val UNDO_NOTE = "undo_note"
    const val IMAGE = "image"
}

/**
 * Where the parts a tip points at are, measured from the real layout ([tipTarget]), in root coordinates. Several
 * parts under one key (images of a card): the topmost counts.
 */
@Stable
internal class TipTargets {
    class Target(val bounds: Rect, private val node: TipTargetNode) {
        fun tap() = node.onTap?.invoke()
        fun longPress() = node.onLongPress?.invoke()
    }

    private val parts = mutableStateMapOf<TipTargetNode, Rect>()

    operator fun get(key: String): Target? =
        parts.entries.filter { it.key.key == key && !it.value.isEmpty }.minByOrNull { it.value.top }?.let { Target(it.value, it.key) }

    internal fun report(node: TipTargetNode, bounds: Rect) {
        if (parts[node] != bounds) parts[node] = bounds
    }

    internal fun remove(node: TipTargetNode) {
        parts.remove(node)
    }
}

internal val LocalTipTargets = staticCompositionLocalOf<TipTargets?> { null }

/**
 * Marks a part a tip can point at under [key]. Tapping it while its tip is shown runs [onTap] (a long press
 * [onLongPress]) and closes the tip. [aspect]: width / height of a picture drawn with ContentScale.Fit, so the
 * highlight fits the picture rather than its (wider) layout box.
 */
internal fun Modifier.tipTarget(key: String, onTap: (() -> Unit)? = null, onLongPress: (() -> Unit)? = null, aspect: Float? = null) =
    this then TipTargetElement(key, onTap, onLongPress, aspect)

private data class TipTargetElement(
    val key: String,
    val onTap: (() -> Unit)?,
    val onLongPress: (() -> Unit)?,
    val aspect: Float?,
) : ModifierNodeElement<TipTargetNode>() {
    override fun create() = TipTargetNode(key, onTap, onLongPress, aspect)

    override fun update(node: TipTargetNode) {
        node.key = key
        node.onTap = onTap
        node.onLongPress = onLongPress
        node.aspect = aspect
    }
}

internal class TipTargetNode(
    var key: String,
    var onTap: (() -> Unit)?,
    var onLongPress: (() -> Unit)?,
    var aspect: Float?,
) : Modifier.Node(), GlobalPositionAwareModifierNode, CompositionLocalConsumerModifierNode {
    private var targets: TipTargets? = null

    override fun onGloballyPositioned(coordinates: LayoutCoordinates) {
        val t = currentValueOf(LocalTipTargets) ?: return
        targets = t
        // Clipped to what is visible (scrolling, lists).
        val visible = coordinates.boundsInRoot()
        val full = Rect(coordinates.localToRoot(Offset.Zero), coordinates.localToRoot(Offset(coordinates.size.width.toFloat(), coordinates.size.height.toFloat())))
        val drawn = aspect?.let { fitAspect(full, it) } ?: full
        t.report(this, drawn.intersect(visible).takeIf { it.width > 0f && it.height > 0f } ?: Rect.Zero)
    }

    override fun onDetach() {
        targets?.remove(this)
        targets = null
    }
}

/** The part of [box] a picture of [aspect] (width / height) covers when drawn centered with ContentScale.Fit. */
private fun fitAspect(box: Rect, aspect: Float): Rect {
    if (aspect <= 0f || box.height <= 0f) return box
    return if (box.width / box.height > aspect) {
        val w = box.height * aspect
        Rect(box.center.x - w / 2, box.top, box.center.x + w / 2, box.bottom)
    } else {
        val h = box.width / aspect
        Rect(box.left, box.center.y - h / 2, box.right, box.center.y + h / 2)
    }
}

/** The geometry a tip's drawing gets, in the overlay's coordinates. [phase] runs 0..1 (stays 0 without animations). */
internal class TipGeometry(val ring: Rect?, val text: Rect?, val anchor: Rect?, val round: Boolean, val phase: Float)

/**
 * A tip to show: what it points at, its text and drawing. [highlight] is ringed, [sharp] kept sharp and undimmed
 * (both target keys, see [tipTarget]); the tip waits until they are laid out. [anchor] reserves an area of the
 * screen (fractions of its height, top to bottom) for the [decoration] when there is no target. [cutout]: a shape
 * of the screen that stays sharp instead of a target. [onBack] null: the screen routes back itself (study view, see
 * ReviewScreen).
 */
internal class TipFrame(
    val tip: Tip,
    val highlight: String? = null,
    val sharp: String? = highlight,
    val corner: Dp = 16.dp,
    val strongDim: Boolean = false,
    /** The tip is not about the card: it is hidden, or what the blur leaves of it looks like a smudge behind the text. */
    val hideCard: Boolean = false,
    val gapAbove: Dp = 10.dp,
    val anchor: ClosedFloatingPointRange<Float>? = null,
    val cutout: (androidx.compose.ui.unit.Density.(Size) -> Path)? = null,
    val onDismiss: () -> Unit,
    val onBack: (() -> Unit)? = onDismiss,
    val action: TipAction? = null,
    /** What a long press anywhere on the tip does besides closing it. */
    val onLongPress: () -> Unit = {},
    val decoration: DrawScope.(TipGeometry) -> Unit = {},
    val texts: @Composable ColumnScope.(phase: () -> Float) -> Unit,
)

/** Button below a tip's text: a link ("Skip all tips") or a pill ("Got it"). Both close the tip. */
internal class TipAction(val label: String, val pill: Boolean, val onClick: () -> Unit)

/**
 * Shows [content] and, with a [frame], the tip over it: the screen blurred (Android 12+) and dimmed, the parts the
 * tip points at sharp with a ring around them, the text in the larger free space. Every touch on the tip only
 * closes it and never reaches the screen below; a tap on the ringed part also does what tapping it does normally.
 * The screen's own gesture handlers that run before Compose (right and left swipe in the study view) are routed
 * by the screen itself (Tips.performs).
 */
@Composable
internal fun TipHost(targets: TipTargets, frame: TipFrame?, onShowing: (Boolean) -> Unit = {}, content: @Composable () -> Unit) {
    var host by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val origin = host?.takeIf { it.isAttached }?.localToRoot(Offset.Zero) ?: Offset.Zero
    val ringTarget = frame?.highlight?.let { targets[it] }
    val sharpTarget = frame?.sharp?.let { targets[it] }
    val showing = frame != null && (frame.highlight == null || ringTarget != null) && (frame.sharp == null || sharpTarget != null)
    // The screen routes its gestures and the crown by this, not by the tip it chose: a chosen tip waits for its
    // target and is not there until then.
    val latestOnShowing by androidx.compose.runtime.rememberUpdatedState(onShowing)
    LaunchedEffect(showing) { latestOnShowing(showing) }
    val density = LocalDensity.current
    val corner = with(density) { (frame?.corner ?: 0.dp).toPx() }
    val round = LocalConfiguration.current.isScreenRound
    val layer = rememberGraphicsLayer()
    val blur = with(density) { remember(density) { BlurEffect(6.dp.toPx(), 6.dp.toPx(), TileMode.Decal) } }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { host = it }) {
        val area = with(density) { Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat()) }
        // Height the tip's text and button need, measured by TipOverlay; the ring is given up if the space next to
        // the target is smaller (tipLayout).
        var needed by remember(frame?.tip) { androidx.compose.runtime.mutableFloatStateOf(0f) }
        val layout = if (showing && frame != null) {
            tipLayout(frame, area, ringTarget?.bounds?.translate(-origin), sharpTarget?.bounds?.translate(-origin), round, density, needed)
        } else null
        val sharp = layout?.let { l -> l.hole?.let { roundRectPath(it, corner) } ?: frame?.cutout?.invoke(density, area) }
        Box(
            Modifier
                .fillMaxSize()
                // The screen below is out of reach while the tip is shown; screen readers only find the tip.
                .then(if (showing) Modifier.clearAndSetSemantics { } else Modifier)
                .drawWithContent {
                    if (!showing) {
                        drawContent()
                        return@drawWithContent
                    }
                    layer.record { this@drawWithContent.drawContent() }
                    // Blur exists from Android 12 on; Android 11 gets a darker scrim instead (TipOverlay).
                    if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                        layer.renderEffect = blur
                    }
                    drawLayer(layer)
                    if (sharp != null) clipPath(sharp) { this@drawWithContent.drawContent() }
                },
        ) {
            CompositionLocalProvider(LocalTipTargets provides targets) { content() }
        }
        if (showing && frame != null) {
            androidx.compose.runtime.key(frame.tip) {
                TipOverlay(
                    frame,
                    layout!!,
                    sharp,
                    onTarget = { long -> if (long) ringTarget?.longPress() else ringTarget?.tap() },
                    onNeeded = { needed = it },
                )
            }
        }
    }
}

/**
 * Where a shown tip's parts go, in the overlay's coordinates: [ring] around what it points at (pulled inside a
 * round display), [hole] kept sharp, [hit] where a tap also does what the target does (its real bounds, not the
 * pulled-in ring), [anchor] for a tip without a target, and the text between [textTop] and [textBottom].
 */
internal class TipLayout(val ring: Rect?, val hole: Rect?, val hit: Rect?, val anchor: Rect?, val textTop: Float, val textBottom: Float)

/**
 * Lays out a tip. A target the round display leaves no room to ring, or one that leaves less room next to it than
 * the tip's text and button take ([needed], measured), is neither ringed nor kept sharp: the text then goes over the
 * dimmed screen, and a tap only closes the tip. Text longer than the screen scrolls above the button, which always
 * stays in view.
 */
private fun tipLayout(
    frame: TipFrame,
    area: Size,
    ring: Rect?,
    sharp: Rect?,
    round: Boolean,
    density: androidx.compose.ui.unit.Density,
    needed: Float,
): TipLayout =
    with(density) {
        val width = area.width
        val height = area.height
        // Glow (4 dp) plus the round display test's safety band (ci/round_test.py) plus a little room.
        val ringRect = ring?.let { Tips.fitInCircle(it, width / 2, height / 2, minOf(width, height) / 2, 9.dp.toPx(), round, minSize = 24.dp.toPx()) }
        val anchor = frame.anchor?.let { Rect(0f, height * it.start, width, height * it.endInclusive) }
        // Text area: the larger free space above or below what the tip points at, away from the round edge.
        // The round display is narrow near its top and bottom: keep the text a bit further away up there.
        val edgeTop = if (round) height * 0.13f else 12.dp.toPx()
        val edgeBottom = if (round) height * 0.10f else 12.dp.toPx()
        val gap = 6.dp.toPx()
        val pointed = if (ring != null && ringRect == null) null else (ringRect ?: sharp)
        val (top, bottom) = Tips.textArea(pointed ?: anchor, edgeTop, height - edgeBottom, gap, frame.gapAbove.toPx())
        // What the text and button need (measured; before the first measurement two lines and the button).
        val button = if (frame.action != null) TIP_BUTTON_HEIGHT.toPx() else 0f
        val need = if (needed > 0f) needed else 34.dp.toPx() + button
        if (pointed != null && bottom - top < need) {
            // No ring: nothing shows where the target is, so a tap only closes the tip (no hit).
            val (allTop, allBottom) = Tips.textArea(anchor, edgeTop, height - edgeBottom, gap)
            return TipLayout(null, null, null, anchor, allTop, allBottom)
        }
        TipLayout(if (pointed == null) null else ringRect, if (pointed == null) null else sharp, ring, anchor, top, bottom)
    }

@Composable
private fun TipOverlay(frame: TipFrame, layout: TipLayout, sharp: Path?, onTarget: (long: Boolean) -> Unit, onNeeded: (Float) -> Unit) {
    val c = LocalAnkiColors.current
    val density = LocalDensity.current
    val config = LocalConfiguration.current
    val round = config.isScreenRound
    val ringRect = layout.ring
    val cornerPx = with(density) { frame.corner.toPx() }
    // Android 11 has no blur behind the tip: a darker scrim keeps the text readable there.
    val dim = when {
        frame.hideCard -> 1f
        frame.strongDim -> 0.84f
        android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S -> 0.62f
        else -> 0.82f
    }
    val anchor = layout.anchor
    val areaTop = layout.textTop
    val areaBottom = layout.textBottom
    val areaHeight = with(density) { (areaBottom - areaTop).coerceAtLeast(48.dp.toPx()).toDp() }
    val side = if (round) (config.screenWidthDp * 0.13f).dp else 14.dp
    val scroll = rememberScrollState()
    val buttonPx = with(density) { if (frame.action != null) TIP_BUTTON_HEIGHT.toPx() else 0f }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    frame.onBack?.let { androidx.activity.compose.BackHandler(onBack = it) }
    // A moving hint must also make sense as a still picture: CI and users without animations see phase 0.
    val animate = remember { android.animation.ValueAnimator.areAnimatorsEnabled() }
    val phaseState = if (animate) {
        rememberInfiniteTransition(label = "tip").animateFloat(
            0f, 1f, infiniteRepeatable(tween(2400, easing = LinearEasing), RepeatMode.Restart), label = "tipPhase",
        )
    } else null
    val phase = { phaseState?.value ?: 0f }
    var overlay by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var textRect by remember { mutableStateOf<Rect?>(null) }
    val title = stringResource(R.string.tip_pane)
    val closeLabel = stringResource(R.string.close)
    // The screen builds a new frame on every recomposition; a touch in progress must not be restarted by that.
    val latestFrame by androidx.compose.runtime.rememberUpdatedState(frame)
    val latestHit by androidx.compose.runtime.rememberUpdatedState(layout.hit)
    // A touch that was already on its way when the tip came up (the next tap after revealing or grading) is not
    // meant for it: it neither closes the tip nor reaches the target.
    val graceUntil = remember { android.os.SystemClock.uptimeMillis() + TIP_GRACE_MS }
    val latestTarget by androidx.compose.runtime.rememberUpdatedState(onTarget)
    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { overlay = it }
            .semantics {
                paneTitle = title
                // For the emulator tests (ci/flow_test.py): whether the tip rings its target here.
                testTagsAsResourceId = true
            }
            .testTag(if (ringRect != null) "tip_ringed" else "tip")
            .pointerInput(Unit) {
                tipGestures(
                    graceUntil,
                    onTap = { at ->
                        if (latestHit?.contains(at) == true) latestTarget(false)
                        latestFrame.onDismiss()
                    },
                    onLongPress = { at ->
                        if (latestHit?.contains(at) == true) latestTarget(true)
                        val shown = latestFrame
                        shown.onDismiss()
                        shown.onLongPress()
                    },
                )
            }
            .drawBehind {
                val scrim = Color.Black.copy(alpha = dim)
                if (sharp != null) clipPath(sharp, ClipOp.Difference) { drawRect(scrim) } else drawRect(scrim)
                if (ringRect != null) drawRing(ringRect, cornerPx, c.accent)
                frame.decoration(this, TipGeometry(ringRect, textRect, anchor, round, phase()))
            },
    ) {
        // The text scrolls if it is long; the tip's button stays below it, always in view.
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .offset { IntOffset(0, areaTop.roundToInt()) }
                .fillMaxWidth()
                .height(areaHeight),
        ) {
            androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val space = maxHeight
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .fillMaxSize()
                        // More text below: the last visible line fades out instead of looking cut off.
                        .drawWithContent {
                            drawContent()
                            if (scroll.canScrollForward) {
                                val fade = 20.dp.toPx()
                                drawRect(
                                    Brush.verticalGradient(listOf(Color.Transparent, Color.Black), startY = size.height - fade, endY = size.height),
                                    topLeft = Offset(0f, size.height - fade), size = Size(size.width, fade),
                                )
                            }
                        }
                        .rotaryScrollable(RotaryScrollableDefaults.behavior(scrollableState = scroll), focus)
                        .verticalScroll(scroll),
                ) {
                    // At least as high as its space: short text sits in its middle, longer text scrolls.
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                        modifier = Modifier.fillMaxWidth().heightIn(min = space),
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .onGloballyPositioned { coords -> overlay?.takeIf { it.isAttached }?.let { textRect = it.localBoundingBoxOf(coords) } }
                                .onSizeChanged { onNeeded(it.height + buttonPx) }
                                // Read out as soon as it appears; double tap closes it.
                                .semantics(mergeDescendants = true) {
                                    liveRegion = LiveRegionMode.Polite
                                    onClick(label = closeLabel) {
                                        frame.onDismiss()
                                        true
                                    }
                                },
                        ) {
                            frame.texts(this, phase)
                        }
                    }
                }
            }
            frame.action?.let { TipButton(it, side) }
        }
    }
}

/**
 * Touches on a tip: the overlay lies over the screen, so nothing reaches what is below. A tap (no movement beyond the
 * touch slop) or a long press reports where it happened; a drag only scrolls the text (if it is long) and does
 * nothing else. A touch that starts on the tip's button is the button's alone.
 *
 * Small movements are not consumed: a finger hardly ever lifts without one, and both the button's click and the
 * scrolling give up on a touch as soon as someone else consumes a part of it.
 */
private suspend fun androidx.compose.ui.input.pointer.PointerInputScope.tipGestures(
    graceUntil: Long,
    onTap: (Offset) -> Unit,
    onLongPress: (Offset) -> Unit,
) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        if (down.isConsumed) return@awaitEachGesture // the button's (or stops the text while it still scrolls)
        var candidate = down.uptimeMillis >= graceUntil
        down.consume()
        val slop = viewConfiguration.touchSlop
        val longAt = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
        var now = down.uptimeMillis
        while (true) {
            // While it may still become a tap, wait only until the long press is due.
            val event = if (candidate) withTimeoutOrNull((longAt - now).coerceAtLeast(1L)) { awaitPointerEvent() } else awaitPointerEvent()
            if (event == null) {
                candidate = false
                onLongPress(down.position)
                continue
            }
            val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            now = change.uptimeMillis
            if (change.isConsumed || (change.position - down.position).getDistance() > slop) candidate = false
            // Sideways it is nobody's: consumed before the navigation around the tip takes it for its back swipe.
            val sideways = abs(change.position.x - down.position.x) >= slop
            if (sideways || !change.pressed) event.changes.forEach { it.consume() }
            if (!change.pressed) {
                if (candidate) onTap(down.position)
                return@awaitEachGesture
            }
        }
    }
}

@Composable
private fun TipButton(action: TipAction, side: Dp) {
    val c = LocalAnkiColors.current
    // 40 dp high plus the gap above: room for a fingertip without pushing the text out of a small display.
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .padding(top = 4.dp, start = side, end = side)
            .heightIn(min = 40.dp)
            .clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = action.onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
    ) {
        Text(
            action.label,
            color = if (action.pill) c.text else c.accent,
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            modifier = if (action.pill) {
                Modifier.clip(RoundedCornerShape(50)).background(c.surface).padding(horizontal = 16.dp, vertical = 7.dp)
            } else {
                Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            },
        )
    }
}

private fun roundRectPath(rect: Rect, corner: Float) = Path().apply {
    addRoundRect(RoundRect(rect, CornerRadius(minOf(corner, rect.height / 2, rect.width / 2))))
}

/** The highlight: a sharp accent ring with a soft glow around it, all inside [rect]'s ring margin. */
private fun DrawScope.drawRing(rect: Rect, corner: Float, color: Color) {
    val r = minOf(corner, rect.height / 2, rect.width / 2)
    for ((grow, alpha) in listOf(4.dp to 0.12f, 2.5.dp to 0.25f)) {
        val g = grow.toPx()
        drawRoundRect(color.copy(alpha = alpha), Offset(rect.left - g, rect.top - g), Size(rect.width + 2 * g, rect.height + 2 * g),
            CornerRadius(r + g), style = Stroke(1.5.dp.toPx()))
    }
    drawRoundRect(color, rect.topLeft, rect.size, CornerRadius(r), style = Stroke(1.5.dp.toPx()))
}

/** Finger on the screen: a white dot with a ring that grows and fades with [phase] (at 0 the ring is fully there). */
private fun DrawScope.drawTouch(at: Offset, phase: Float, rings: Int = 1) {
    drawCircle(Color.White.copy(alpha = 0.88f), 12.dp.toPx(), at)
    for (i in 0 until rings) {
        val base = (19 + 7 * i).dp.toPx()
        val alpha = (if (i == 0) 0.5f else 0.25f) * (1f - phase)
        drawCircle(Color.White.copy(alpha = alpha), base + 6.dp.toPx() * phase, at, style = Stroke(1.5.dp.toPx()))
    }
}

private fun DrawScope.arrowHead(tip: Offset, pointsRight: Boolean, color: Color, length: Float, half: Float) {
    val back = if (pointsRight) -length else length
    drawPath(Path().apply {
        moveTo(tip.x, tip.y)
        lineTo(tip.x + back, tip.y - half)
        lineTo(tip.x + back, tip.y + half)
        close()
    }, color)
}

// --- The tips themselves ---

/** Primary line of a tip (14 sp). */
@Composable
private fun TipTitle(text: String) {
    val side = tipSide()
    Text(text, color = Color.White, fontSize = 14.sp, lineHeight = 17.sp, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = side))
}

/** Secondary line of a tip (at least 12 sp). */
@Composable
private fun TipLine(text: String, small: Boolean = false) {
    val side = tipSide()
    Text(text, color = if (small) Color(0xFF9E9E9E) else Color(0xFFC4C4C4), fontSize = 12.sp,
        lineHeight = 15.sp, textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = side))
}

@Composable
private fun tipSide(): Dp {
    val config = LocalConfiguration.current
    return if (config.isScreenRound) (config.screenWidthDp * 0.13f).dp else 14.dp
}

/** Tip 1, deck list: the first deck ringed with a finger on it. */
@Composable
internal fun decksTip(onDismiss: () -> Unit, onSkipAll: () -> Unit) = TipFrame(
    tip = Tip.DECKS,
    highlight = TipTargetKeys.DECK,
    corner = 18.dp,
    onDismiss = onDismiss,
    action = TipAction(stringResource(R.string.tip_skip_all), pill = false, onClick = onSkipAll),
    decoration = deco@{ g -> g.ring?.let { drawTouch(Offset(it.left + it.width * 0.68f, it.center.y), g.phase) } },
    texts = {
        TipTitle(stringResource(R.string.tip_decks_title))
        TipLine(stringResource(R.string.tip_decks_body))
        TipLine(stringResource(R.string.tip_decks_sync))
    },
)

/** Tip 2, answer side: arrows for the enabled swipe directions, labelled with what they do; [hasButtons]: the bar is there too. */
@Composable
internal fun swipeTip(left: SwipeAction, right: SwipeAction, hasButtons: Boolean, onDismiss: () -> Unit): TipFrame {
    val c = LocalAnkiColors.current
    val labels = mapOf(
        SwipeAction.AGAIN to (stringResource(R.string.opt_again) to c.again),
        SwipeAction.HARD to (stringResource(R.string.opt_hard) to c.hard),
        SwipeAction.GOOD to (stringResource(R.string.opt_good) to c.good),
        SwipeAction.EASY to (stringResource(R.string.opt_easy) to c.easy),
    )
    val where = stringResource(R.string.tip_settings_path, stringResource(R.string.settings), stringResource(R.string.page_rating))
    // The arrows are a drawing: screen readers get the directions as words.
    val spoken = listOfNotNull(
        labels[left]?.let { stringResource(R.string.tip_swipe_left_spoken, it.first) },
        labels[right]?.let { stringResource(R.string.tip_swipe_right_spoken, it.first) },
    ).joinToString(". ")
    return TipFrame(
        tip = Tip.SWIPE,
        onDismiss = onDismiss,
        onBack = null,
        texts = { phase ->
            TipTitle(stringResource(R.string.tip_swipe_title))
            SwipeArrows(labels[left], labels[right], phase, spoken)
            if (hasButtons) TipLine(stringResource(R.string.tip_swipe_body))
            TipLine(where, small = true)
        },
    )
}

@Composable
private fun SwipeArrows(left: Pair<String, Color>?, right: Pair<String, Color>?, phase: () -> Float, spoken: String) {
    Canvas(Modifier.fillMaxWidth().padding(top = 8.dp).height(30.dp).clearAndSetSemantics { contentDescription = spoken }) {
        val cy = size.height / 2
        val cx = size.width / 2
        val head = 11.dp.toPx()
        val bar = 6.dp.toPx()
        for ((side, dir) in listOf(left to -1f, right to 1f)) {
            val color = side?.second ?: continue
            val tip = cx + dir * size.width * 0.36f
            val start = cx + dir * 14.dp.toPx()
            val end = tip - dir * head * 0.7f
            drawRoundRect(
                Brush.horizontalGradient(listOf(Color.White.copy(alpha = 0f), color.copy(alpha = 0.9f)), startX = start, endX = end),
                Offset(minOf(start, end), cy - bar / 2), Size(abs(end - start), bar), CornerRadius(bar / 2),
            )
            arrowHead(Offset(tip, cy), dir > 0, color, head, 8.dp.toPx())
        }
        // The finger moves towards the enabled sides and back; at phase 0 it rests in the middle.
        val reach = size.width * 0.22f
        val p = phase()
        val shift = when {
            left != null && right != null -> sin(2 * PI * p).toFloat()
            right != null -> sin(PI * p).toFloat()
            else -> -sin(PI * p).toFloat()
        }
        drawCircle(Color.White.copy(alpha = 0.9f), 11.dp.toPx(), Offset(cx + reach * shift, cy))
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp).clearAndSetSemantics { }) {
        for ((i, side) in listOf(left, right).withIndex()) {
            Text(
                side?.first.orEmpty(),
                color = side?.second ?: Color.Transparent,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 2,
                textAlign = if (i == 0) TextAlign.Start else TextAlign.End,
                modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
            )
        }
    }
}

/** Tip 3, after a rating: the rated note kept sharp, its undo ringed, a dashed arrow from the text to it. */
@Composable
internal fun undoTip(onDismiss: () -> Unit): TipFrame {
    val c = LocalAnkiColors.current
    val body = stringResource(R.string.tip_undo_body)
    val spoken = stringResource(R.string.tip_undo_spoken)
    val icon = painterResource(R.drawable.ic_undo)
    return TipFrame(
        tip = Tip.UNDO,
        highlight = TipTargetKeys.UNDO,
        sharp = TipTargetKeys.UNDO_NOTE,
        corner = 16.dp,
        gapAbove = 34.dp,
        onDismiss = onDismiss,
        onBack = null,
        decoration = deco@{ g ->
            val ring = g.ring ?: return@deco
            val text = g.text ?: return@deco
            if (text.bottom > ring.top) return@deco
            val end = Offset(ring.center.x, ring.top - 5.dp.toPx())
            val start = Offset(ring.center.x, text.bottom + 4.dp.toPx())
            if (end.y - start.y < 12.dp.toPx()) return@deco
            val headLength = 7.dp.toPx()
            val path = Path().apply {
                moveTo(start.x - 22.dp.toPx(), start.y)
                cubicTo(end.x - 2.dp.toPx(), start.y, end.x, start.y, end.x, end.y - headLength)
            }
            drawPath(path, c.accent, style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(3.dp.toPx(), 3.dp.toPx())),
                cap = StrokeCap.Round))
            drawPath(Path().apply {
                moveTo(end.x, end.y)
                lineTo(end.x - 4.5.dp.toPx(), end.y - headLength)
                lineTo(end.x + 4.5.dp.toPx(), end.y - headLength)
                close()
            }, c.accent)
        },
        texts = {
            TipTitle(stringResource(R.string.tip_undo_title))
            // The undo arrow as the icon on the note, not as a glyph a screen reader would read out cryptically.
            val parts = body.split('↶', limit = 2)
            val text = buildAnnotatedString {
                append(parts[0])
                if (parts.size == 2) {
                    appendInlineContent("undo", "↶")
                    append(parts[1])
                }
            }
            BasicText(
                text,
                style = TextStyle(color = Color(0xFFC4C4C4), fontSize = 12.sp, lineHeight = 15.sp, textAlign = TextAlign.Center),
                inlineContent = mapOf(
                    "undo" to InlineTextContent(Placeholder(1.2.em, 1.2.em, PlaceholderVerticalAlign.TextCenter)) {
                        Icon(icon, contentDescription = null, tint = c.accent, modifier = Modifier.fillMaxSize())
                    },
                ),
                modifier = Modifier.fillMaxWidth().padding(horizontal = tipSide()).clearAndSetSemantics { contentDescription = spoken },
            )
        },
    )
}

/** Tip 4, first study session: swipe in from the left edge, or the back button. */
@Composable
internal fun backTip(onDismiss: () -> Unit): TipFrame {
    val c = LocalAnkiColors.current
    return TipFrame(
        tip = Tip.BACK,
        anchor = 0.28f..0.40f,
        onDismiss = onDismiss,
        onBack = null,
        decoration = deco@{ g ->
            val band = g.anchor ?: return@deco
            val y = band.center.y
            // The edge lights up: along the circle on a round display, the whole left edge on a square one.
            if (g.round) {
                // The stroke ends 4 dp inside the round edge.
                val r = size.minDimension / 2 - 7.dp.toPx()
                drawArc(
                    Brush.horizontalGradient(listOf(c.accent.copy(alpha = 0.7f), c.accent.copy(alpha = 0f)), startX = 0f, endX = 30.dp.toPx()),
                    startAngle = 155f, sweepAngle = 50f, useCenter = false,
                    topLeft = Offset(size.width / 2 - r, size.height / 2 - r), size = Size(2 * r, 2 * r),
                    style = Stroke(6.dp.toPx(), cap = StrokeCap.Round),
                )
            } else {
                // The whole left edge: the swipe works from anywhere along it.
                drawRect(
                    Brush.horizontalGradient(listOf(c.accent.copy(alpha = 0.6f), c.accent.copy(alpha = 0f)), startX = 0f, endX = 14.dp.toPx()),
                    Offset(0f, 0f), Size(14.dp.toPx(), size.height),
                )
            }
            val x0 = if (g.round) edgeX(y, size.width, size.height) + 16.dp.toPx() else 15.dp.toPx()
            val tip = x0 + 76.dp.toPx()
            drawRoundRect(
                Brush.horizontalGradient(listOf(c.accent.copy(alpha = 0.9f), c.accent.copy(alpha = 0f)), startX = tip, endX = x0),
                Offset(x0, y - 3.dp.toPx()), Size(tip - x0 - 7.dp.toPx(), 6.dp.toPx()), CornerRadius(3.dp.toPx()),
            )
            arrowHead(Offset(tip, y), true, c.accent, 11.dp.toPx(), 8.dp.toPx())
            // The finger starts at the edge (phase 0) and moves along the arrow.
            val p = g.phase
            drawCircle(Color.White.copy(alpha = 0.88f * (1f - 0.6f * p)), 11.dp.toPx(), Offset(x0 + (tip - x0 - 24.dp.toPx()) * p, y))
        },
        texts = {
            TipTitle(stringResource(R.string.tip_back_title))
            TipLine(stringResource(R.string.tip_back_body))
        },
    )
}

/** Tip 8, question side: a finger resting on the card. Doing it right there closes the tip and opens the menu. */
@Composable
internal fun menuTip(onDismiss: () -> Unit, onOpenMenu: () -> Unit) = TipFrame(
    tip = Tip.MENU,
    anchor = 0.16f..0.42f,
    onDismiss = onDismiss,
    onBack = null,
    onLongPress = onOpenMenu,
    decoration = deco@{ g -> g.anchor?.let { drawTouch(it.center, g.phase, rings = 2) } },
    texts = {
        TipTitle(stringResource(R.string.tip_menu_title))
        TipLine(stringResource(R.string.tip_menu_body))
    },
)

/** Left edge of a round display at height [y]. */
private fun edgeX(y: Float, width: Float, height: Float): Float {
    val r = minOf(width, height) / 2
    val dy = (y - height / 2).coerceIn(-r, r)
    return width / 2 - kotlin.math.sqrt(r * r - dy * dy)
}

/** Tip 5, an answer with a zoomable image: the image ringed, a finger on it, the crown turning. */
@Composable
internal fun zoomTip(onDismiss: () -> Unit): TipFrame {
    val c = LocalAnkiColors.current
    return TipFrame(
        tip = Tip.ZOOM,
        highlight = TipTargetKeys.IMAGE,
        corner = 8.dp,
        onDismiss = onDismiss,
        onBack = null,
        decoration = deco@{ g ->
            val ring = g.ring ?: return@deco
            drawTouch(ring.center, g.phase, rings = 2)
            // The crown on the right edge, turned downwards.
            val r = size.minDimension / 2 - 9.dp.toPx()
            val arcTop = Offset(size.width / 2 - r, size.height / 2 - r)
            drawArc(c.accent, -22f, 40f, false, arcTop, Size(2 * r, 2 * r), style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round))
            val a = Math.toRadians(18.0)
            val end = Offset(size.width / 2 + r * kotlin.math.cos(a).toFloat(), size.height / 2 + r * kotlin.math.sin(a).toFloat())
            drawPath(Path().apply {
                moveTo(end.x - 3.dp.toPx(), end.y + 6.dp.toPx())
                lineTo(end.x - 7.dp.toPx(), end.y - 3.dp.toPx())
                lineTo(end.x + 3.dp.toPx(), end.y - 2.dp.toPx())
                close()
            }, c.accent)
        },
        texts = {
            TipTitle(stringResource(R.string.tip_zoom_title))
            TipLine(stringResource(R.string.tip_zoom_body))
        },
    )
}

/** Tip 6, Wear OS deck list after a sync: the due count as a complication would show it. */
@Composable
internal fun complicationTip(due: Int, onDismiss: () -> Unit): TipFrame {
    val c = LocalAnkiColors.current
    return TipFrame(
        tip = Tip.COMPLICATION,
        strongDim = true,
        onDismiss = onDismiss,
        action = TipAction(stringResource(R.string.tip_got_it), pill = true, onClick = onDismiss),
        texts = {
            // The ring only where there is room for it and the text (not on small watches).
            if (LocalConfiguration.current.screenHeightDp >= 210) Box(contentAlignment = Alignment.Center, modifier = Modifier.padding(bottom = 2.dp).size(40.dp).clearAndSetSemantics { }) {
                Canvas(Modifier.fillMaxSize()) {
                    val stroke = 4.dp.toPx()
                    val inset = stroke / 2
                    val arcSize = Size(size.width - stroke, size.height - stroke)
                    drawArc(Color(0xFF3A3F4A), 0f, 360f, false, Offset(inset, inset), arcSize, style = Stroke(stroke))
                    drawArc(c.accent, -90f, 240f, false, Offset(inset, inset), arcSize, style = Stroke(stroke, cap = StrokeCap.Round))
                }
                Text("$due", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            TipTitle(stringResource(R.string.tip_complication_title))
            TipLine(stringResource(R.string.tip_complication_body))
        },
    )
}

/** Tip 7, answer side: the rating buttons of [spec] stay sharp, with where to set them up above them. */
@Composable
internal fun buttonsTip(spec: GradeSpec, onDismiss: () -> Unit): TipFrame {
    val where = stringResource(R.string.tip_settings_path, stringResource(R.string.settings), stringResource(R.string.page_rating))
    return TipFrame(
        tip = Tip.BUTTONS,
        hideCard = true,
        anchor = (1f - gradeBarClearance(spec).value / LocalConfiguration.current.screenHeightDp)..1f,
        cutout = { size -> gradeBarGeometry(spec, size.width, size.height).outline() },
        onDismiss = onDismiss,
        onBack = null,
        texts = {
            TipTitle(stringResource(R.string.tip_buttons_title))
            // Where before what: with a large font on a small display the last line may have to be scrolled to.
            TipLine(where)
            TipLine(stringResource(R.string.tip_buttons_body), small = true)
        },
    )
}
