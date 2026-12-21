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

/** What a swipe across the revealed card does. */
enum class SwipeAction { NONE, AGAIN, HARD, GOOD, EASY }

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
    // Short overlay after every rating, with undo
    // Seconds the rating toast with undo stays visible; 0 = off.
    val ratedNoteSeconds: Int = 3,
    val twoButtons: Boolean = false,
    // Words (Again/Hard/Good/Easy) on the buttons; off = only times or symbols
    val showButtonLabels: Boolean = true,
    val showIntervals: Boolean = true,
    // Bar at the edge when the card is longer than the screen
    val showScrollbar: Boolean = true,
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
    val swipeToRate: Boolean get() = swipeLeft != SwipeAction.NONE || swipeRight != SwipeAction.NONE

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
    private val state = MutableStateFlow(read(prefs))

    val flow: StateFlow<AppSettings> = state.asStateFlow()
    val current: AppSettings get() = state.value

    @Synchronized
    fun update(change: (AppSettings) -> AppSettings) {
        val next = change(state.value)
        if (next == state.value) return
        write(next)
        state.value = next
    }

    /**
     * Debug builds, for screenshots: changes the settings of this process only, without storing them, so the next
     * start (the screenshot run force-stops the app before every screen) has the stored settings again.
     */
    @Synchronized
    fun preview(change: (AppSettings) -> AppSettings) {
        state.value = change(state.value)
    }

    private fun write(s: AppSettings) {
        fun Set<Long>.str() = mapTo(HashSet()) { it.toString() }
        prefs.edit()
            .putString("fontSize", s.fontSize.name)
            .putString("extraMode", s.extraMode.name)
            .putString("audioMode", s.audioMode.name)
            .putString("audioOutput", s.audioOutput.name)
            .putBoolean("vibrateOnRate", s.vibrateOnRate)
            .putBoolean("vibrateOnDeckDone", s.vibrateOnDeckDone)
            .putString("swipeLeft", s.swipeLeft.name)
            .putString("swipeRight", s.swipeRight.name)
            .putInt("ratedNoteSeconds", s.ratedNoteSeconds)
            .putBoolean("twoButtons", s.twoButtons)
            .putBoolean("showButtonLabels", s.showButtonLabels)
            .putBoolean("showIntervals", s.showIntervals)
            .putBoolean("showScrollbar", s.showScrollbar)
            .putBoolean("showLegend", s.showLegend)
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
}

private fun read(p: SharedPreferences): AppSettings {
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
        twoButtons = p.getBoolean("twoButtons", d.twoButtons),
        showButtonLabels = p.getBoolean("showButtonLabels", d.showButtonLabels),
        showIntervals = p.getBoolean("showIntervals", d.showIntervals),
        showScrollbar = p.getBoolean("showScrollbar", d.showScrollbar),
        showLegend = p.getBoolean("showLegend", d.showLegend),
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
