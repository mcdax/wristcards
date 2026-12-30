package de.mcdax.wristcards

import androidx.compose.ui.geometry.Rect
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * One-time tips of the intro mode (issue #71). [key] is what is stored for a seen tip; never change it, or users
 * see the tip again. A later release adds a tip with a new key, and existing users see only that one once.
 */
internal enum class Tip(val key: String) {
    /** Deck list, the very first tip: tap a deck, long-press to pin or hide; offers "Skip all tips". */
    DECKS("decks"),
    /** Answer side: swipe to grade, labelled with the swipe actions set under Settings › Rating. */
    SWIPE("swipe"),
    /** After a rating: the rated note's undo. */
    UNDO("undo"),
    /** Question side of the first study session: swipe from the left edge or press back to go back. */
    BACK("back"),
    /** Question side after the tips above: long-press the card for its menu. */
    MENU("menu"),
    /** Answer side with a zoomable image: tap it to enlarge, then the crown zooms. */
    ZOOM("zoom"),
    /** Answer side after the swipe tip: the rating buttons can be set up under Settings › Rating. */
    BUTTONS("buttons"),
    /** Deck list on Wear OS, after the first successful sync: the watch-face complication. */
    COMPLICATION("complication"),
    /** Question side after some ratings: what the buttons should show. A page of its own (LabelsQuestion.kt). */
    LABELS("labels"),
}

/** What a gesture on a screen with a tip would do; the tip decides whether it happens (see [Tips.performs]). */
internal enum class TipGesture { RATE, BACK, OTHER }

/**
 * Which tip shows where, as pure functions. Every screen visit (a deck-list visit, one side of a card) shows at most
 * one tip; once a tip was shown on it, the screen passes [tipInVisit] = true and nothing else shows there. A tip that
 * has to wait (another one is showing) comes at its next occasion.
 */
internal object Tips {
    /** Seen tips from their stored keys; unknown keys (from a newer release) are ignored. */
    fun parse(keys: Set<String>?): Set<Tip> = keys.orEmpty().mapNotNullTo(HashSet()) { k -> Tip.entries.firstOrNull { it.key == k } }

    /** Keys to store for [seen]. */
    fun keys(seen: Set<Tip>): Set<String> = seen.mapTo(HashSet()) { it.key }

    /** "Skip all tips": every tip of this release counts as seen. */
    fun skipAll(seen: Set<Tip>): Set<Tip> = seen + Tip.entries

    /**
     * Tip for the deck list. [hasDeck]: at least one deck row to point at. [watch]: the device has watch faces
     * (Wear OS). [syncedOnce]: a sync has succeeded on this device.
     */
    fun deckList(seen: Set<Tip>, hasDeck: Boolean, watch: Boolean, syncedOnce: Boolean, tipInVisit: Boolean): Tip? = when {
        tipInVisit || !hasDeck -> null
        Tip.DECKS !in seen -> Tip.DECKS
        watch && syncedOnce && Tip.COMPLICATION !in seen -> Tip.COMPLICATION
        else -> null
    }

    /**
     * Tip for the question side. [undoShown]: the note of the previous rating with its undo is on screen (it only
     * appears when the rated note is switched on). [askLabels]: enough cards are rated and the buttons are still as
     * they came ([asksForLabels]).
     */
    fun question(seen: Set<Tip>, undoShown: Boolean, askLabels: Boolean, tipInVisit: Boolean): Tip? = when {
        tipInVisit -> null
        // The note goes away after a few seconds, the way back stays: undo first.
        undoShown && Tip.UNDO !in seen -> Tip.UNDO
        Tip.BACK !in seen -> Tip.BACK
        Tip.MENU !in seen -> Tip.MENU
        askLabels && Tip.LABELS !in seen -> Tip.LABELS
        else -> null
    }

    /**
     * Tip for the answer side. [left] and [right] are the swipe actions (Settings › Rating); the swipe tip is
     * skipped when both are off. [zoomableImage]: a zoomable image is in view. [hasButtons]: there are rating buttons.
     */
    fun answer(seen: Set<Tip>, left: SwipeAction, right: SwipeAction, zoomableImage: Boolean, hasButtons: Boolean, tipInVisit: Boolean): Tip? = when {
        tipInVisit -> null
        Tip.SWIPE !in seen && (left != SwipeAction.NONE || right != SwipeAction.NONE) -> Tip.SWIPE
        // Images are rarer than buttons: their tip first.
        Tip.ZOOM !in seen && zoomableImage -> Tip.ZOOM
        Tip.BUTTONS !in seen && hasButtons -> Tip.BUTTONS
        else -> null
    }

    /**
     * Whether a gesture made while [tip] is shown also does what it normally does. Every gesture closes the tip;
     * only the one the tip shows is carried out as well (swipe to grade on the swipe tip, back on the back tip).
     * Anything else only closes the tip, so a stray touch neither grades nor leaves.
     */
    fun performs(tip: Tip, gesture: TipGesture): Boolean = when (tip) {
        Tip.SWIPE -> gesture == TipGesture.RATE
        Tip.BACK -> gesture == TipGesture.BACK
        else -> false
    }

    /**
     * The largest part of [rect] whose corners stay [margin] inside a round display of radius [radius] around
     * ([cx], [cy]), or null when that part would be narrower or lower than [minSize]; [rect] unchanged on a display
     * that is not [round]. The highlight ring is drawn around it and must not be cut off by the round edge. A picture
     * reaching far up or down is cut off there instead of shrinking to a sliver: each height limit around the centre
     * gives the width the circle leaves at it, and the one with the largest area wins.
     */
    fun fitInCircle(rect: Rect, cx: Float, cy: Float, radius: Float, margin: Float, round: Boolean, minSize: Float = 0f): Rect? {
        if (!round) return rect
        val r = radius - margin
        if (r <= 0f) return null
        val reach = minOf(r, maxOf(abs(rect.top - cy), abs(rect.bottom - cy)))
        var best: Rect? = null
        for (i in 1..FIT_STEPS) {
            val dy = reach * i / FIT_STEPS
            val half = sqrt(r * r - dy * dy)
            val part = Rect(maxOf(rect.left, cx - half), maxOf(rect.top, cy - dy), minOf(rect.right, cx + half), minOf(rect.bottom, cy + dy))
            if (part.width <= 0f || part.height <= 0f || part.width < minSize || part.height < minSize) continue
            if (best == null || part.width * part.height > best.width * best.height) best = part
        }
        return best
    }

    private const val FIT_STEPS = 48

    /**
     * Where the tip's text goes: the larger of the space above and below the [highlight] (top, bottom), each [gap]
     * away from it, within [top] and [bottom] of the screen. Without a highlight the whole range.
     */
    fun textArea(highlight: Rect?, top: Float, bottom: Float, gap: Float, gapAbove: Float = gap): Pair<Float, Float> {
        if (highlight == null) return top to bottom
        val above = top to minOf(bottom, highlight.top - gapAbove)
        val below = maxOf(top, highlight.bottom + gap) to bottom
        return if (above.second - above.first > below.second - below.first) above else below
    }
}
