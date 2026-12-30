package de.mcdax.wristcards

import androidx.activity.compose.PredictiveBackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.indication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.Icon
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.Text
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Anki's flags in Anki's order; the core counts them from 1. The names are Anki's own in every language. */
internal enum class CardFlag(val color: Color, @StringRes val label: Int) {
    RED(Color(0xFFF28B82), R.string.flag_red),
    ORANGE(Color(0xFFF5A95B), R.string.flag_orange),
    GREEN(Color(0xFF7DCB85), R.string.flag_green),
    BLUE(Color(0xFF6FA6F0), R.string.flag_blue),
    PINK(Color(0xFFF29AD0), R.string.flag_pink),
    TURQUOISE(Color(0xFF5CD6CB), R.string.flag_turquoise),
    PURPLE(Color(0xFFB99AF5), R.string.flag_purple);

    val number get() = ordinal + 1

    companion object {
        /** The flag the core stores as [number]; null for none (0). */
        fun of(number: Int): CardFlag? = entries.getOrNull(number - 1)
    }
}

/**
 * Where the card menu's parts go on a display of [width] x [height], everything in dp. Four buttons in two rows and,
 * for the flag, seven colors in a ring, all within the largest circle that fits the display.
 */
internal class CardMenuLayout(width: Float, height: Float) {
    private val radius = minOf(width, height) / 2
    private val scale = radius / 113.5f
    private val large = radius > 105f
    val centre = Offset(width / 2, height / 2)

    /** Diameter of a menu button. */
    val button = if (large) 54f else 48f

    /** Centre of menu button [index], row by row. */
    fun button(index: Int) = centre + Offset(
        if (index % 2 == 0) -COLUMN * scale else COLUMN * scale,
        if (index < 2) -UPPER_ROW * scale else LOWER_ROW * scale,
    )

    /** Diameter of the undo button, and its centre: at the top, between the two buttons of the upper row. */
    val undo = if (large) 44f else if (radius >= 95f) 40f else 36f
    val undoCentre = centre - Offset(0f, height / 2 - UNDO_MARGIN - undo / 2)

    /** Room for a label under its button: up to its neighbour, and what the round edge leaves below the lower row. */
    val labelWidth: Float = run {
        val bottom = LOWER_ROW * scale + button / 2 + LABEL_HEIGHT
        val toEdge = sqrt(radius * radius - bottom * bottom) - COLUMN * scale
        2 * (minOf(toEdge, COLUMN * scale) - LABEL_MARGIN)
    }

    /** Diameter of a color in the ring. */
    val dot = if (large) 46f else 42f
    private val ring = radius - dot / 2 - if (large) 8f else 6f

    /** Centre of color [index]: clockwise, the first one at the top. */
    fun dot(index: Int): Offset {
        val angle = 2 * PI * index / CardFlag.entries.size - PI / 2
        return centre + Offset((ring * cos(angle)).toFloat(), (ring * sin(angle)).toFloat())
    }

    /** Room for the word "Remove" under the cross in the middle of the ring. */
    val removeWidth: Float = run {
        val free = ring - dot / 2 - 2f
        val bottom = REMOVE_LABEL + LABEL_HEIGHT / 2
        2 * sqrt(free * free - bottom * bottom)
    }

    companion object {
        const val LABEL_HEIGHT = 16f
        /** Diameter of the cross in the middle of the ring; its centre and that of the word, from the display's centre. */
        const val REMOVE = 42f
        const val REMOVE_CROSS = -7f
        const val REMOVE_LABEL = 25f
        private const val COLUMN = 41f
        private const val UPPER_ROW = 48f
        private const val LOWER_ROW = 33f
        private const val LABEL_MARGIN = 3f
        private const val UNDO_MARGIN = 4f
    }
}

/**
 * Menu of the card shown, over the whole display: flag, mark, bury, suspend. Flag leads on to the ring of colors.
 * [onUndo] takes back the last rating, bury or suspend, i.e. that of the card before; null = nothing to undo, no button.
 * Back goes from the ring to the menu and from there to the card, and so does a tap beside the buttons. [openedBy]:
 * down time of the touch that opened the menu and may still be on the screen (0 = none); a swipe it turns into does
 * not close the menu again.
 */
@Composable
internal fun CardMenu(
    flag: Int,
    marked: Boolean,
    openedBy: Long,
    onFlag: (Int) -> Unit,
    onMark: (Boolean) -> Unit,
    onRemove: (Removal) -> Unit,
    onUndo: (() -> Unit)?,
    onClose: () -> Unit,
) {
    HideClock()
    var picking by remember { mutableStateOf(false) }
    fun back() = if (picking) picking = false else onClose()
    val latestBack by rememberUpdatedState({ back() })
    PredictiveBackHandler { progress ->
        var swiped = false
        progress.collect { swiped = true }
        if (!swiped || lastTouchDownTime != openedBy) latestBack()
    }
    // The crown must not scroll the card behind the menu.
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    val title = stringResource(if (picking) R.string.menu_flag else R.string.menu_card)
    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .semantics { paneTitle = title }
            .onRotaryScrollEvent { true }
            .focusRequester(focus)
            .focusable()
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                    // detectTapGestures would also take a swipe across the menu for a tap.
                    if ((up.position - down.position).getDistance() <= viewConfiguration.touchSlop) latestBack()
                }
            },
    ) {
        val layout = remember(maxWidth, maxHeight) { CardMenuLayout(maxWidth.value, maxHeight.value) }
        if (picking) FlagRing(layout, flag, onFlag) else MenuButtons(layout, flag, marked, { picking = true }, onMark, onRemove, onUndo)
    }
}

@Composable
private fun MenuButtons(
    layout: CardMenuLayout,
    flag: Int,
    marked: Boolean,
    onFlag: () -> Unit,
    onMark: (Boolean) -> Unit,
    onRemove: (Removal) -> Unit,
    onUndo: (() -> Unit)?,
) {
    val color = CardFlag.of(flag)
    val labels = listOf(
        stringResource(R.string.menu_flag),
        stringResource(if (marked) R.string.menu_marked else R.string.menu_mark),
        stringResource(R.string.menu_bury),
        stringResource(R.string.menu_suspend),
    )
    // One size for all four, so the longest word decides.
    val size = fittingSize(labels, labelStyle(), layout.labelWidth.dp)
    val flagState = color?.let { stringResource(it.label) }
    MenuButton(layout, 0, R.drawable.ic_flag, labels[0], size, color?.color, flagState, onFlag)
    MenuButton(layout, 1, R.drawable.ic_mark, labels[1], size, MARKED_COLOR.takeIf { marked }) { onMark(!marked) }
    MenuButton(layout, 2, R.drawable.ic_bury, labels[2], size) { onRemove(Removal.BURY) }
    MenuButton(layout, 3, R.drawable.ic_suspend, labels[3], size) { onRemove(Removal.SUSPEND) }
    // Without a word below it, for which there is no room. After the others, so that it takes the taps where their
    // corners reach under it.
    if (onUndo != null) RoundIcon(
        layout.undoCentre, layout.undo, R.drawable.ic_undo, 20f,
        fill = BUTTON_COLOR, tint = ICON_COLOR, description = stringResource(R.string.undo), onClick = onUndo,
    )
}

/** One of the four: the round button with its [label] below; both take the tap. [active]: color of a state that is on. */
@Composable
private fun MenuButton(
    layout: CardMenuLayout,
    index: Int,
    @DrawableRes icon: Int,
    label: String,
    labelSize: TextUnit,
    active: Color? = null,
    state: String? = null,
    onClick: () -> Unit,
) {
    val centre = layout.button(index)
    val width = maxOf(layout.labelWidth, layout.button)
    val press = remember { MutableInteractionSource() }
    Box(
        Modifier
            .offset((centre.x - width / 2).dp, (centre.y - layout.button / 2).dp)
            .size(width.dp, (layout.button + CardMenuLayout.LABEL_HEIGHT).dp)
            .clickable(press, indication = null, role = Role.Button, onClick = onClick)
            .semantics { if (state != null) stateDescription = state },
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .size(layout.button.dp)
                .clip(CircleShape)
                .background(active?.over(0.3f) ?: BUTTON_COLOR)
                .indication(press, LocalIndication.current),
        ) {
            Icon(painterResource(icon), contentDescription = null, tint = active ?: ICON_COLOR, modifier = Modifier.size(24.dp))
        }
        Text(
            label,
            color = LABEL_COLOR,
            style = labelStyle().copy(fontSize = labelSize),
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.Center,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

/** Anki's seven colors; the one that is set is filled, and the middle then removes it. */
@Composable
private fun FlagRing(layout: CardMenuLayout, flag: Int, onFlag: (Int) -> Unit) {
    if (CardFlag.of(flag) == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.menu_flag), color = RING_TEXT_COLOR, fontSize = 15.sp, maxLines = 1)
        }
    } else {
        RemoveButton(layout) { onFlag(0) }
    }
    // After the middle, so that they take the taps where its corners reach under them.
    CardFlag.entries.forEachIndexed { i, entry ->
        val set = entry.number == flag
        RoundIcon(
            layout.dot(i), layout.dot, R.drawable.ic_flag, 22f,
            fill = if (set) entry.color else entry.color.over(0.24f),
            tint = if (set) Color.Black else entry.color,
            description = stringResource(entry.label),
            selected = set,
        ) { onFlag(entry.number) }
    }
}

/** The cross in the middle of the ring with "Remove" below; both take the tap. */
@Composable
private fun RemoveButton(layout: CardMenuLayout, onClick: () -> Unit) {
    val label = stringResource(R.string.menu_flag_remove)
    val style = labelStyle()
    val width = maxOf(layout.removeWidth, CardMenuLayout.REMOVE)
    val top = CardMenuLayout.REMOVE_CROSS - CardMenuLayout.REMOVE / 2
    val press = remember { MutableInteractionSource() }
    Box(
        Modifier
            .offset((layout.centre.x - width / 2).dp, (layout.centre.y + top).dp)
            .size(width.dp, (CardMenuLayout.REMOVE_LABEL + CardMenuLayout.LABEL_HEIGHT / 2 - top).dp)
            .clickable(press, indication = null, role = Role.Button, onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .size(CardMenuLayout.REMOVE.dp)
                .clip(CircleShape)
                .background(REMOVE_COLOR)
                .indication(press, LocalIndication.current),
        ) {
            Icon(painterResource(R.drawable.ic_close), contentDescription = null, tint = ICON_COLOR, modifier = Modifier.size(20.dp))
        }
        Box(Modifier.align(Alignment.BottomCenter).height(CardMenuLayout.LABEL_HEIGHT.dp), contentAlignment = Alignment.Center) {
            Text(
                label,
                color = RING_TEXT_COLOR,
                style = style.copy(fontSize = fittingSize(listOf(label), style, layout.removeWidth.dp)),
                maxLines = 1,
                softWrap = false,
                // With a large system font the line is higher than the word itself.
                modifier = Modifier.wrapContentHeight(unbounded = true),
            )
        }
    }
}

@Composable
private fun RoundIcon(
    centre: Offset,
    diameter: Float,
    @DrawableRes icon: Int,
    iconSize: Float,
    fill: Color,
    tint: Color,
    description: String,
    selected: Boolean? = null,
    onClick: () -> Unit,
) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .offset((centre.x - diameter / 2).dp, (centre.y - diameter / 2).dp)
            .size(diameter.dp)
            .clip(CircleShape)
            .background(fill)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = description
                if (selected != null) this.selected = selected
            },
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = tint, modifier = Modifier.size(iconSize.dp))
    }
}

/** Style of the small words; without letter spacing, which would take the room from the long ones. */
@Composable
private fun labelStyle() = LocalTextStyle.current.copy(fontSize = LABEL_SIZE, letterSpacing = 0.sp)

/**
 * The largest font size up to that of [style] at which every one of [texts] is at most [width] wide. Measured step by
 * step: with a large system font Android scales big text less than small text, so the width does not follow the size.
 */
@Composable
internal fun fittingSize(texts: List<String>, style: TextStyle, width: Dp): TextUnit {
    val measurer = rememberTextMeasurer()
    val room = with(LocalDensity.current) { width.toPx() }
    return remember(texts, style, room, measurer) {
        var size = style.fontSize.value
        while (size > MIN_LABEL_SIZE &&
            texts.any { measurer.measure(it, style.copy(fontSize = size.sp), softWrap = false, maxLines = 1).size.width > room }
        ) size -= 0.25f
        size.sp
    }
}

/**
 * Reports a long press anywhere on this element, also on a sound, an image or the text of the card. It looks at the
 * touch before the content does; from the long press on, the touch belongs to it alone, so lifting the finger neither
 * taps nor swipes. [accepts] is asked when the finger comes down (with the size of this element), [onLongPress] returns whether it did something.
 */
internal fun Modifier.cardLongPress(accepts: (PointerInputChange, IntSize) -> Boolean, onLongPress: (PointerInputChange) -> Boolean): Modifier = composed {
    val latestAccepts by rememberUpdatedState(accepts)
    val latestLongPress by rememberUpdatedState(onLongPress)
    pointerInput(Unit) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (!latestAccepts(down, size)) return@awaitEachGesture
            val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.singleOrNull()
                    // Lifted, moved, a second finger, or taken by someone else.
                    if (change == null || change.id != down.id || !change.pressed || change.isConsumed) break
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                }
            }
            if (ended != null || !latestLongPress(down)) return@awaitEachGesture
            do {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
            } while (event.changes.any { it.pressed })
        }
    }
}

/** This color at [share] on the menu's black. */
private fun Color.over(share: Float) = copy(alpha = share).compositeOver(Color.Black)

private val LABEL_SIZE = 12.sp
private const val MIN_LABEL_SIZE = 6f

private val BUTTON_COLOR = Color(0xFF1E1F22)
private val ICON_COLOR = Color(0xFFE6E6E6)
private val LABEL_COLOR = Color(0xFFC4C6CA)
private val MARKED_COLOR = Color(0xFF8AB4F8)
private val REMOVE_COLOR = Color(0xFF2A2B2F)
private val RING_TEXT_COLOR = Color(0xFF9A9DA1)
