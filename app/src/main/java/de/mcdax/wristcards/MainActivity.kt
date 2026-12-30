package de.mcdax.wristcards

import android.database.ContentObserver
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.wear.compose.material3.Text
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    // Wear OS treats a right swipe from anywhere as back; the starting point decides whether it is rating.
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) {
            lastTouchDownX = ev.x
            lastTouchDownY = ev.y
            lastTouchDownTime = ev.downTime
        }
        // Very fast left swipes also arrive without intermediate points; the card would not see them as a swipe.
        // The study view handles each touch only once, so passing the event on to the card does no harm.
        val left = onLeftSwipe
        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP && ev.downTime == lastTouchDownTime && left != null &&
            Gestures.isLeftSwipe(ev.x - lastTouchDownX, ev.y - lastTouchDownY, Gestures.LEFT_SWIPE_DP * resources.displayMetrics.density)
        ) left(ev.x - lastTouchDownX)
        // Here instead of in the card: very fast swipes arrive without intermediate points and would look like a tap there.
        // If the system intercepts the gesture, no ACTION_UP arrives; then the PredictiveBackHandler reports it.
        val handler = onRightSwipe
        val dx = ev.x - lastTouchDownX
        if (ev.actionMasked == android.view.MotionEvent.ACTION_UP && ev.downTime == lastTouchDownTime && handler != null &&
            Gestures.isRightSwipe(dx, ev.y - lastTouchDownY, Gestures.RIGHT_SWIPE_DP * resources.displayMetrics.density)
        ) {
            val cancel = android.view.MotionEvent.obtain(ev).apply { action = android.view.MotionEvent.ACTION_CANCEL }
            super.dispatchTouchEvent(cancel)
            cancel.recycle()
            handler()
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val splash = installSplashScreen()
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) android.util.Log.d("AnkiResume", "create restored=${savedInstanceState != null}")
        // Prepare in parallel to the first UI composition, not only after the loading frame.
        val startup = lifecycleScope.async(Dispatchers.IO) { openRepository(applicationContext) }
        // Plan the background sync (and the run after the day rollover); a planned run stays as it is.
        BackgroundSync.schedule(applicationContext)
        // Keep the splash until the first real screen is composed, so no empty frame shows in between.
        var contentReady = false
        splash.setKeepOnScreenCondition { !contentReady }
        // While studying, don't dim mid-card (otherwise Wear OS likes to kill the process).
        // Color variant to try out: adb shell am start ... --ei theme 1
        // Debug build only: the activity is exported, foreign intents must not trigger any of this.
        val debugIntent = intent.takeIf { BuildConfig.DEBUG }
        val variant = (debugIntent?.getIntExtra("theme", 0) ?: 0).coerceIn(themeVariants.indices)
        // For screenshots in the emulator: --es deck <name> opens the deck directly.
        val openDeck = debugIntent?.getStringExtra("deck")
        val previewCard = debugIntent?.getLongExtra("card", 0L)?.takeIf { it != 0L }
        // For screenshots: --ez conflict true shows the full-sync conflict prompt without a server.
        if (debugIntent?.getBooleanExtra("conflict", false) == true) SyncController.previewConflictOnStart = true
        // For screenshots: --es clock 10:09 shows that time at the top instead of the current one.
        FixedTime.time = debugIntent?.getStringExtra("clock")
        // For screenshots: --ei barHeight 24, --ei tapExtra 12, --es gradeButtons AGAIN,GOOD (or none) and --ez swipes false show the
        // rating bar that way until the app is closed, without storing it (withDebugExtras). --ez roundButtons true shows
        // the round buttons instead, --ei roundSize 40, --ei roundDistance 4 and --ei roundTapExtra 4 how,
        // --ei transparency 50 lets the card show through either, and --ei barFade 80 lets the bar's colour run out inwards.
        // --es buttonText words,times (or symbols, or none) sets what is on the buttons.
        if (debugIntent != null) {
            SettingsStore.get(this).preview {
                fun number(extra: String) = debugIntent.getIntExtra(extra, -1).takeIf { n -> n >= 0 }
                fun flag(extra: String) = if (debugIntent.hasExtra(extra)) debugIntent.getBooleanExtra(extra, true) else null
                it.withDebugExtras(
                    height = debugIntent.getIntExtra("barHeight", 0).takeIf { dp -> dp > 0 },
                    buttons = debugIntent.getStringExtra("gradeButtons"),
                    swipes = flag("swipes"),
                    tapExtra = number("tapExtra"),
                    round = flag("roundButtons"),
                    roundSize = number("roundSize"),
                    roundDistance = number("roundDistance"),
                    roundTapExtra = number("roundTapExtra"),
                    transparency = number("transparency"),
                    fade = number("barFade"),
                    buttonText = debugIntent.getStringExtra("buttonText"),
                )
            }
        }
        // For screenshots: --es debugRoute settings/page/SYNC opens that settings page, with the pages a user passes
        // on the way below it (debugBackStack). ci/screens.py looks for this name in the APK.
        val openRoute = debugIntent?.getStringExtra("debugRoute")
        // "Set up on phone": test relays and screenshots of single states, see app/src/debug.
        SetupDebug.start(applicationContext, debugIntent)
        // Follows the system's rotation, including the one the user set (the Wear OS wrist setting); "Lock
        // orientation" only stops auto-rotate from turning the app further. Reasons in requestedOrientation().
        // Applied here too and not only by the collector below, so that it does not depend on when that first runs.
        applyOrientation()
        contentResolver.registerContentObserver(Settings.System.getUriFor(Settings.System.ACCELEROMETER_ROTATION), false, autoRotateObserver)
        lifecycleScope.launch {
            SettingsStore.get(applicationContext).flow.map { it.lockOrientation }.distinctUntilChanged().collect { applyOrientation() }
        }
        // Status bar of Android watches without Wear OS: hidden on request, a swipe from the top shows it briefly.
        lifecycleScope.launch {
            SettingsStore.get(applicationContext).flow.map { it.hideStatusBar }.distinctUntilChanged().collect { applyStatusBar(it) }
        }
        setContent {
            AnkiTheme(themeVariants[variant]) {
                // From Android 15 the window also covers the area behind the status and navigation bar. Wear OS has
                // neither (the insets are zero, nothing changes there); Android watches without Wear OS do, and
                // the bars would sit on top of the screen titles and the rating buttons.
                Box(Modifier.fillMaxSize().background(LocalAnkiColors.current.background).windowInsetsPadding(WindowInsets.systemBars)) {
                    App(startup, openDeck, previewCard, openRoute, restoring = savedInstanceState != null, onReady = { contentReady = true })
                }
            }
        }
    }

    /**
     * The request depends on the system's auto-rotate, which can be switched while the app is open (quick settings).
     * Android tells an app in the background only seconds later, so onResume() applies the request as well.
     */
    private val autoRotateObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = applyOrientation()
    }

    private fun applyOrientation() {
        val autoRotate = Settings.System.getInt(contentResolver, Settings.System.ACCELEROMETER_ROTATION, 0) == 1
        requestedOrientation = requestedOrientation(SettingsStore.get(applicationContext).flow.value.lockOrientation, autoRotate)
    }

    override fun onDestroy() {
        contentResolver.unregisterContentObserver(autoRotateObserver)
        super.onDestroy()
    }

    private fun applyStatusBar(hide: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (hide) controller.hide(WindowInsetsCompat.Type.statusBars()) else controller.show(WindowInsetsCompat.Type.statusBars())
    }

    // Some systems show hidden bars again after a dialog or the notification shade; hide them again.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && SettingsStore.get(applicationContext).flow.value.hideStatusBar) applyStatusBar(true)
    }

    override fun onResume() {
        super.onResume()
        applyOrientation()
        if (BuildConfig.DEBUG) android.util.Log.d("AnkiResume", "resume")
    }
    override fun onStart() {
        super.onStart()
        SyncController.startedActivities.incrementAndGet()
    }

    override fun onStop() {
        super.onStop()
        SyncController.startedActivities.decrementAndGet()
        if (BuildConfig.DEBUG) android.util.Log.d("AnkiResume", "stop")
        // Update the watch face only now, not after every single rating.
        refreshDueComplication(this)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // Background or low memory: images can be reloaded at any time.
        if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) CardImages.trim()
    }
}

/** Result of the start: open the collection and load decks, or the error (e.g. corrupt file). */
internal suspend fun openRepository(context: android.content.Context): Result<AnkiRepository> = runCatching {
    AnkiRepository.get(context).also { it.decks() }
}

/** Logging in the debug build only; in release the text isn't even built. */
internal inline fun debugLog(tag: String, message: () -> String) {
    if (BuildConfig.DEBUG) android.util.Log.d(tag, message())
}

/** Start point of the last touch in pixels. */
internal var lastTouchDownX = 0f
internal var lastTouchDownY = 0f
internal var lastTouchDownTime = 0L

/** Set by the study view: right swipe that the app itself gets to see. */
internal var onRightSwipe: (() -> Unit)? = null

/** Set by the study view: left swipe (distance in px) recognized from down and up point alone. */
internal var onLeftSwipe: ((Float) -> Unit)? = null

/** Fraction of the width from which a right swipe is no longer back but rates. */
internal const val BACK_ZONE = 0.20f

internal const val TAG = "AnkiBack"

/** For this long after a rating, right swipes are ignored. */
internal const val RATE_LOCK_MS = 400L
