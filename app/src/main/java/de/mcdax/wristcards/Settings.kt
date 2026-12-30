package de.mcdax.wristcards

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

// Only watch settings; scheduling/FSRS stays in Anki's deck options.

enum class FontSize { SMALL, NORMAL, LARGE }

/** Explanation/extra field on the back. */
enum class ExtraMode { SHOW, COLLAPSED, HIDE }

enum class AudioMode { AUTO, ON_TAP }

/** BLUETOOTH means: prefer headphones, use the watch speaker without connected headphones. */
enum class AudioOutput { NEVER, BLUETOOTH_ONLY, ALWAYS }

/** What a swipe across or a double tap on the revealed card does. */
enum class SwipeAction { NONE, AGAIN, HARD, GOOD, EASY }

/** The four ratings, in Anki's order: the ordinal is the index ReviewSession.rate and the intervals use. */
enum class Grade { AGAIN, HARD, GOOD, EASY }

/** The rating buttons as one bar along the edge of the display, or as separate round buttons. */
enum class GradeStyle { BAR, ROUND }

/** Height of the rating bar in dp, see [AppSettings.gradeBarHeight]. */
internal val GRADE_BAR_HEIGHTS = 20..46

/** Room above the rating bar that takes taps for its buttons, in dp, see [AppSettings.gradeTapExtra]. */
internal val GRADE_TAP_EXTRAS = 0..32

/** Size of the round rating buttons in dp, see [AppSettings.roundButtonSize]. The display may not have room for the largest. */
internal val ROUND_BUTTON_SIZES = 28..60

/** Distance of the round rating buttons to the edge in dp, see [AppSettings.roundButtonDistance]. At 0 they touch it. */
internal val ROUND_BUTTON_DISTANCES = 0..24

/** Transparency of the rating buttons in percent, see [AppSettings.gradeTransparency]. At 100 they are invisible, but still take taps. */
internal val GRADE_TRANSPARENCIES = 0..100

/** How strongly a bar's colour fades towards the card, in percent, see [AppSettings.gradeBarFade]. */
internal val GRADE_BAR_FADES = 0..100

enum class MediaMode { ALL, NONE }

data class AppSettings(
    // Studying
    val fontSize: FontSize = FontSize.NORMAL,
    val extraMode: ExtraMode = ExtraMode.SHOW,
    val audioMode: AudioMode = AudioMode.ON_TAP,
    val audioOutput: AudioOutput = AudioOutput.ALWAYS,
    val vibrateOnRate: Boolean = true,
    val vibrateOnDeckDone: Boolean = true,
    // Swipe left = Again, right = Good
    val swipeLeft: SwipeAction = SwipeAction.AGAIN,
    val swipeRight: SwipeAction = SwipeAction.GOOD,
    // Seconds the short overlay with undo stays after a rating; 0 = off. Undo is in the card menu as well.
    val ratedNoteSeconds: Int = 1,
    // Rating a double tap on the answer gives; NONE = taps are not watched at all
    val doubleTap: SwipeAction = SwipeAction.NONE,
    // Rating buttons from left to right, each at most once; empty = no rating bar
    val gradeButtons: List<Grade> = Grade.entries,
    // Height of the rating bar in dp, within GRADE_BAR_HEIGHTS
    val gradeBarHeight: Int = 30,
    // How many dp around the bar as drawn taps still count for its buttons, within GRADE_TAP_EXTRAS
    val gradeTapExtra: Int = 14,
    // How far the card shows through the bar, in percent, within GRADE_TRANSPARENCIES
    val gradeBarTransparency: Int = 10,
    // Over how much of its height the bar's colour runs out towards the card, in percent, within GRADE_BAR_FADES.
    // At 0 it ends at an edge.
    val gradeBarFade: Int = 0,
    // Bar or round buttons. Each style keeps its own values, so trying out the other one loses nothing.
    val gradeStyle: GradeStyle = GradeStyle.BAR,
    // Width of a round button in dp, within ROUND_BUTTON_SIZES; what fits is decided by fitRoundButtons
    val roundButtonSize: Int = 40,
    // How many dp the round buttons are away from the edge, within ROUND_BUTTON_DISTANCES
    val roundButtonDistance: Int = 4,
    // As gradeTapExtra, for the round buttons: the gaps between them take taps, and with 40 dp they get Wear's 48 dp
    val roundButtonTapExtra: Int = 4,
    // As gradeBarTransparency, for the round buttons
    val roundButtonTransparency: Int = 0,
    // Words (Again/Hard/Good/Easy) on the buttons; off = only times or symbols
    val showButtonLabels: Boolean = true,
    val showIntervals: Boolean = true,
    // Symbols on the buttons when neither words nor times are; off = only the colours
    val showButtonSymbols: Boolean = true,
    // Bar at the edge when the card is longer than the screen
    val showScrollbar: Boolean = true,
    // The time at the top edge of every screen (Clock.kt)
    val showTime: Boolean = true,
    val keepScreenOn: Boolean = true,
    // Keep the current orientation (including the user's own rotation) even when system auto-rotate is on;
    // off = follow the system setting
    val lockOrientation: Boolean = false,
    // Android watches without Wear OS: hide the system status bar (swipe from the top shows it briefly)
    val hideStatusBar: Boolean = false,
    // Sync; all triggers off = manual only (tap/pull down)
    val syncOnOpen: Boolean = true,
    val syncOnDeckExit: Boolean = true,
    // Every few hours and after Anki's day rollover, so the watch face counts what was studied elsewhere.
    val backgroundSync: Boolean = true,
    // Wi-Fi and phone (Bluetooth) always work; the watch's own LTE only if allowed.
    val cellularSync: Boolean = false,
    val mediaMode: MediaMode = MediaMode.ALL,
    // Deck list
    // Leaving the app only with a second back (button or swipe)
    val confirmExit: Boolean = false,
    val hideEmptyDecks: Boolean = false,
    // "New · Learning · Due" row above the decks
    val showLegend: Boolean = false,
    val pinnedDecks: Set<Long> = emptySet(),
    val hiddenDecks: Set<Long> = emptySet(),
    val collapseSubdecks: Boolean = false,
    // Decks whose collapsed state differs from the default
    val toggledDecks: Set<Long> = emptySet(),
) {
    val manualSyncOnly: Boolean get() = !syncOnOpen && !syncOnDeckExit && !backgroundSync
    /** What is on the rating buttons; stored as the three switches it was before it became one choice. */
    internal val gradeLabel: GradeLabel get() = gradeLabel(showButtonLabels, showIntervals, showButtonSymbols)
    val swipeToRate: Boolean get() = swipeLeft != SwipeAction.NONE || swipeRight != SwipeAction.NONE
    /** Whether anything on the answer side gives a rating (TalkBack always can, see ReviewScreen). */
    val canRate: Boolean get() = gradeButtons.isNotEmpty() || swipeToRate || doubleTap != SwipeAction.NONE

    /** Without everything that refers to decks of the current collection. */
    fun withoutDecks() = copy(pinnedDecks = emptySet(), hiddenDecks = emptySet(), toggledDecks = emptySet())

    fun isCollapsed(deckId: Long) = collapseSubdecks != (deckId in toggledDecks)
}

/**
 * Stores [AppSettings] in SharedPreferences and keeps the current state as a StateFlow,
 * so UI and repository can read without a detour via disk.
 */
class SettingsStore private constructor(context: Context) {
    companion object {
        @Volatile private var instance: SettingsStore? = null

        fun get(context: Context): SettingsStore =
            instance ?: synchronized(this) {
                instance ?: SettingsStore(context.applicationContext).also { instance = it }
            }
    }

    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(readSettings(prefs))

    val flow: StateFlow<AppSettings> = state.asStateFlow()
    val current: AppSettings get() = state.value

    @Synchronized
    fun update(change: (AppSettings) -> AppSettings) {
        val next = change(state.value)
        if (next == state.value) return
        writeSettings(prefs, next)
        state.value = next
    }

    /** Changes the settings only until the app is closed, without storing them: for the debug extras (MainActivity). */
    fun preview(change: (AppSettings) -> AppSettings) {
        state.value = change(state.value)
    }
}

internal fun writeSettings(p: SharedPreferences, s: AppSettings) {
    fun Set<Long>.str() = mapTo(HashSet()) { it.toString() }
    p.edit()
        .putString("fontSize", s.fontSize.name)
        .putString("extraMode", s.extraMode.name)
        .putString("audioMode", s.audioMode.name)
        .putString("audioOutput", s.audioOutput.name)
        .putBoolean("vibrateOnRate", s.vibrateOnRate)
        .putBoolean("vibrateOnDeckDone", s.vibrateOnDeckDone)
        .putString("swipeLeft", s.swipeLeft.name)
        .putString("swipeRight", s.swipeRight.name)
        .putInt("ratedNoteSeconds", s.ratedNoteSeconds)
        .putString("doubleTap", s.doubleTap.name)
        .putString("gradeButtons", s.gradeButtons.joinToString(",") { it.name })
        .putInt("gradeBarHeight", s.gradeBarHeight)
        .putInt("gradeTapExtra", s.gradeTapExtra)
        .putInt("gradeBarTransparency", s.gradeBarTransparency)
        .putInt("gradeBarFade", s.gradeBarFade)
        .putString("gradeStyle", s.gradeStyle.name)
        .putInt("roundButtonSize", s.roundButtonSize)
        .putInt("roundButtonDistance", s.roundButtonDistance)
        .putInt("roundButtonTapExtra", s.roundButtonTapExtra)
        .putInt("roundButtonTransparency", s.roundButtonTransparency)
        // Replaced by gradeButtons, see parseGradeButtons.
        .remove("twoButtons")
        .putBoolean("showButtonLabels", s.showButtonLabels)
        .putBoolean("showIntervals", s.showIntervals)
        .putBoolean("showButtonSymbols", s.showButtonSymbols)
        .putBoolean("showScrollbar", s.showScrollbar)
        .putBoolean("showLegend", s.showLegend)
        .putBoolean("showTime", s.showTime)
        .putBoolean("keepScreenOn", s.keepScreenOn)
        .putBoolean("lockOrientation", s.lockOrientation)
        .putBoolean("hideStatusBar", s.hideStatusBar)
        .putBoolean("syncOnOpen", s.syncOnOpen)
        .putBoolean("syncOnDeckExit", s.syncOnDeckExit)
        .putBoolean("backgroundSync", s.backgroundSync)
        .putBoolean("cellularSync", s.cellularSync)
        .putString("mediaMode", s.mediaMode.name)
        .putBoolean("confirmExit", s.confirmExit)
        .putBoolean("hideEmptyDecks", s.hideEmptyDecks)
        .putStringSet("pinnedDecks", s.pinnedDecks.str())
        .putStringSet("hiddenDecks", s.hiddenDecks.str())
        .putBoolean("collapseSubdecks", s.collapseSubdecks)
        .putStringSet("toggledDecks", s.toggledDecks.str())
        .apply()
}

internal fun readSettings(p: SharedPreferences): AppSettings {
    val d = AppSettings()
    // Unknown values (e.g. after a rename) silently fall back to the default.
    fun <E : Enum<E>> enum(key: String, default: E, values: Array<E>) =
        p.getString(key, null)?.let { v -> values.firstOrNull { it.name == v } } ?: default
    fun ids(key: String, default: Set<Long>) =
        p.getStringSet(key, null)?.mapNotNullTo(HashSet()) { it.toLongOrNull() } ?: default
    return AppSettings(
        fontSize = enum("fontSize", d.fontSize, FontSize.entries.toTypedArray()),
        extraMode = enum("extraMode", d.extraMode, ExtraMode.entries.toTypedArray()),
        audioMode = enum("audioMode", d.audioMode, AudioMode.entries.toTypedArray()),
        // Migrate older values: audio "OFF" → Never, "BLUETOOTH" → Bluetooth only, "SPEAKER" → always.
        audioOutput = when {
            p.getString("audioMode", null) == "OFF" -> AudioOutput.NEVER
            else -> when (p.getString("audioOutput", null)) {
                "BLUETOOTH" -> AudioOutput.BLUETOOTH_ONLY
                "SPEAKER" -> AudioOutput.ALWAYS
                else -> enum("audioOutput", d.audioOutput, AudioOutput.entries.toTypedArray())
            }
        },
        vibrateOnRate = p.getBoolean("vibrateOnRate", d.vibrateOnRate),
        vibrateOnDeckDone = p.getBoolean("vibrateOnDeckDone", d.vibrateOnDeckDone),
        // The earlier switch "swipeToRate" corresponded to left = Again, right = Good.
        swipeLeft = if (p.getBoolean("swipeToRate", false) && !p.contains("swipeLeft")) SwipeAction.AGAIN
            else enum("swipeLeft", d.swipeLeft, SwipeAction.entries.toTypedArray()),
        swipeRight = if (p.getBoolean("swipeToRate", false) && !p.contains("swipeRight")) SwipeAction.GOOD
            else enum("swipeRight", d.swipeRight, SwipeAction.entries.toTypedArray()),
        // Older switch "swipeFeedback" = false meant no toast.
        ratedNoteSeconds = if (!p.contains("ratedNoteSeconds") && !p.getBoolean("swipeFeedback", true)) 0
            else p.getInt("ratedNoteSeconds", d.ratedNoteSeconds),
        doubleTap = enum("doubleTap", d.doubleTap, SwipeAction.entries.toTypedArray()),
        gradeButtons = parseGradeButtons(p.getString("gradeButtons", null), twoButtons = p.getBoolean("twoButtons", false)),
        gradeBarHeight = p.getInt("gradeBarHeight", d.gradeBarHeight).coerceIn(GRADE_BAR_HEIGHTS),
        gradeTapExtra = p.getInt("gradeTapExtra", d.gradeTapExtra).coerceIn(GRADE_TAP_EXTRAS),
        gradeBarTransparency = p.getInt("gradeBarTransparency", d.gradeBarTransparency).coerceIn(GRADE_TRANSPARENCIES),
        gradeBarFade = p.getInt("gradeBarFade", d.gradeBarFade).coerceIn(GRADE_BAR_FADES),
        gradeStyle = enum("gradeStyle", d.gradeStyle, GradeStyle.entries.toTypedArray()),
        roundButtonSize = p.getInt("roundButtonSize", d.roundButtonSize).coerceIn(ROUND_BUTTON_SIZES),
        roundButtonDistance = p.getInt("roundButtonDistance", d.roundButtonDistance).coerceIn(ROUND_BUTTON_DISTANCES),
        roundButtonTapExtra = p.getInt("roundButtonTapExtra", d.roundButtonTapExtra).coerceIn(GRADE_TAP_EXTRAS),
        roundButtonTransparency = p.getInt("roundButtonTransparency", d.roundButtonTransparency).coerceIn(GRADE_TRANSPARENCIES),
        showButtonLabels = p.getBoolean("showButtonLabels", d.showButtonLabels),
        showIntervals = p.getBoolean("showIntervals", d.showIntervals),
        showButtonSymbols = p.getBoolean("showButtonSymbols", d.showButtonSymbols),
        showScrollbar = p.getBoolean("showScrollbar", d.showScrollbar),
        showLegend = p.getBoolean("showLegend", d.showLegend),
        showTime = p.getBoolean("showTime", d.showTime),
        keepScreenOn = p.getBoolean("keepScreenOn", d.keepScreenOn),
        // 1.0.2 had "autoRotate" (off = locked) and saved it for everyone who changed any setting; not migrated,
        // so everyone starts with the new default: follow the system.
        lockOrientation = p.getBoolean("lockOrientation", d.lockOrientation),
        hideStatusBar = p.getBoolean("hideStatusBar", d.hideStatusBar),
        syncOnOpen = p.getBoolean("syncOnOpen", d.syncOnOpen),
        syncOnDeckExit = p.getBoolean("syncOnDeckExit", d.syncOnDeckExit),
        backgroundSync = p.getBoolean("backgroundSync", d.backgroundSync),
        // The earlier switch "wifiOnly" has nothing to migrate: LTE is now off by default.
        cellularSync = p.getBoolean("cellularSync", d.cellularSync),
        mediaMode = enum("mediaMode", d.mediaMode, MediaMode.entries.toTypedArray()),
        confirmExit = p.getBoolean("confirmExit", d.confirmExit),
        hideEmptyDecks = p.getBoolean("hideEmptyDecks", d.hideEmptyDecks),
        pinnedDecks = ids("pinnedDecks", d.pinnedDecks),
        hiddenDecks = ids("hiddenDecks", d.hiddenDecks),
        collapseSubdecks = p.getBoolean("collapseSubdecks", d.collapseSubdecks),
        toggledDecks = ids("toggledDecks", d.toggledDecks),
    )
}

/** Adds [id] or removes it. */
fun Set<Long>.toggle(id: Long): Set<Long> = if (id in this) this - id else this + id

/**
 * The rating buttons from their stored form ("AGAIN,GOOD"). Unknown and repeated names are ignored; an empty text is
 * the choice "no buttons". Nothing stored yet (null): the earlier switch [twoButtons] meant Again and Good.
 */
internal fun parseGradeButtons(stored: String?, twoButtons: Boolean = false): List<Grade> = when {
    stored != null -> stored.split(',').mapNotNull { name -> Grade.entries.firstOrNull { it.name == name.trim() } }.distinct()
    twoButtons -> listOf(Grade.AGAIN, Grade.GOOD)
    else -> Grade.entries
}

/** Takes [grade] out, or adds it as the last button: switching them on one after the other gives the order. */
internal fun List<Grade>.toggle(grade: Grade): List<Grade> = if (grade in this) this - grade else this + grade

/** Transparency of the rating buttons in the chosen style, in percent. */
internal val AppSettings.gradeTransparency: Int
    get() = when (gradeStyle) {
        GradeStyle.BAR -> gradeBarTransparency
        GradeStyle.ROUND -> roundButtonTransparency
    }

/** These settings with another [gradeTransparency]; the other style keeps its own. */
internal fun AppSettings.withGradeTransparency(percent: Int): AppSettings = when (gradeStyle) {
    GradeStyle.BAR -> copy(gradeBarTransparency = percent)
    GradeStyle.ROUND -> copy(roundButtonTransparency = percent)
}

/** [value] moved by [steps], kept within the [range] the setting allows. */
internal fun stepWithin(range: IntRange, value: Int, steps: Int): Int = (value + steps).coerceIn(range)

/**
 * Whole steps in [turned] pixels of crown movement at [perStep] pixels each, and the rest to carry over to the next
 * event (fine crowns report many small movements).
 */
internal fun crownSteps(turned: Float, perStep: Float): Pair<Int, Float> {
    val steps = (turned / perStep).toInt()
    return steps to turned - steps * perStep
}

/**
 * Settings of the debug extras for screenshots: [height] of the rating bar, [tapExtra] around it, [buttons] as stored (any other word, e.g.
 * "none", leaves no button), [swipes] false switches grading by swipe off. [round] shows the round buttons (true) or
 * the bar (false), with their size, distance and tap area; [transparency] is that of the style shown, and
 * [fade] is how far the bar's colour runs out inwards. [buttonText] lists what may be on the buttons, e.g. "words,times"
 * or "symbols" (any other word, e.g. "none", leaves only the colours). Null = as set.
 */
internal fun AppSettings.withDebugExtras(
    height: Int?,
    buttons: String?,
    swipes: Boolean?,
    tapExtra: Int? = null,
    round: Boolean? = null,
    roundSize: Int? = null,
    roundDistance: Int? = null,
    roundTapExtra: Int? = null,
    transparency: Int? = null,
    fade: Int? = null,
    buttonText: String? = null,
): AppSettings = copy(
    showButtonLabels = buttonText?.split(',')?.contains("words") ?: showButtonLabels,
    showIntervals = buttonText?.split(',')?.contains("times") ?: showIntervals,
    showButtonSymbols = buttonText?.split(',')?.contains("symbols") ?: showButtonSymbols,
    gradeBarFade = fade?.coerceIn(GRADE_BAR_FADES) ?: gradeBarFade,
    gradeBarHeight = height?.coerceIn(GRADE_BAR_HEIGHTS) ?: gradeBarHeight,
    gradeTapExtra = tapExtra?.coerceIn(GRADE_TAP_EXTRAS) ?: gradeTapExtra,
    gradeStyle = when (round) {
        null -> gradeStyle
        true -> GradeStyle.ROUND
        false -> GradeStyle.BAR
    },
    roundButtonSize = roundSize?.coerceIn(ROUND_BUTTON_SIZES) ?: roundButtonSize,
    roundButtonDistance = roundDistance?.coerceIn(ROUND_BUTTON_DISTANCES) ?: roundButtonDistance,
    roundButtonTapExtra = roundTapExtra?.coerceIn(GRADE_TAP_EXTRAS) ?: roundButtonTapExtra,
    gradeButtons = buttons?.let { parseGradeButtons(it) } ?: gradeButtons,
    swipeLeft = if (swipes == false) SwipeAction.NONE else swipeLeft,
    swipeRight = if (swipes == false) SwipeAction.NONE else swipeRight,
).let { s -> transparency?.let { s.withGradeTransparency(it.coerceIn(GRADE_TRANSPARENCIES)) } ?: s }
