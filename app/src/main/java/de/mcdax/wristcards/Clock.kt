package de.mcdax.wristcards

import android.view.WindowInsets
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Text
import androidx.wear.compose.material3.TimeSource
import androidx.wear.compose.material3.TimeText
import androidx.wear.compose.material3.TimeTextDefaults

/*
 * The time at the top edge ("Show the time at the top"), as in the apps of the system: AppScaffold (AppNav.kt) draws
 * it over every screen, and a screen that scrolls in a ScreenScaffold takes it along; it comes back when the screen
 * rests. Views that need the top edge themselves switch it off while they are there ([HideClock]).
 */

/** Debug builds: a fixed time instead of the current one, for comparable screenshots (MainActivity). */
internal object FixedTime {
    var time: String? = null
}

/** How many views on screen want the clock gone. */
@Stable
internal class ClockCover {
    var count by mutableIntStateOf(0)
}

internal val LocalClockCover = staticCompositionLocalOf { ClockCover() }

/** No clock as long as this is part of the screen. */
@Composable
internal fun HideClock() {
    val cover = LocalClockCover.current
    DisposableEffect(cover) {
        cover.count++
        onDispose { cover.count-- }
    }
}

/**
 * Whether the screens show the time, and so leave room for it: not next to the status bar of an Android watch without
 * Wear OS, which has a clock of its own. The window keeps its content below that bar and does not pass the insets on,
 * so they come from the window metrics.
 */
@Composable
internal fun showsClock(): Boolean {
    val context = LocalContext.current
    val hasStatusBar = remember(context) {
        context.getSystemService(WindowManager::class.java).currentWindowMetrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.statusBars()).top > 0
    }
    val settings = LocalSettings.current
    return settings.showTime && (!hasStatusBar || settings.hideStatusBar)
}

/** Room the first line of a screen leaves at the top for [Clock], which grows with the system's font size. */
@Composable
internal fun clockSpace(): Dp = 24.dp + 16.dp * (LocalDensity.current.fontScale - 1f).coerceIn(0f, 0.5f)

/** Scrolled this far, a card has taken the clock out of the display. */
internal val CLOCK_OUT = 32.dp

/** The time: along the edge of a round display, a small straight pill on any other. */
@Composable
internal fun Clock() {
    val fixed = FixedTime.time
    val source = if (fixed == null) TimeTextDefaults.rememberTimeSource(TimeTextDefaults.timeFormat()) else object : TimeSource {
        @Composable override fun currentTime() = fixed
    }
    if (LocalConfiguration.current.isScreenRound) {
        TimeText(timeSource = source)
        return
    }
    val colors = MaterialTheme.colorScheme
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Text(
            source.currentTime(),
            Modifier
                .clearAndSetSemantics { }
                .padding(top = 2.dp)
                .background(colors.background.copy(alpha = 0.85f), CircleShape)
                .padding(horizontal = 8.dp, vertical = 1.dp),
            color = colors.onBackground,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}
