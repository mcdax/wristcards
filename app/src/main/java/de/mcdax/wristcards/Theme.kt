package de.mcdax.wristcards

import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.wear.compose.material3.ColorScheme
import androidx.wear.compose.material3.MaterialTheme
import androidx.wear.compose.material3.Shapes
import androidx.wear.compose.material3.Typography

/**
 * Own calm colors instead of the dynamic system colors (which come out pink/green on the watch).
 * Graphite base tone, one accent; gaps and hints get their own muted backgrounds.
 */
data class AnkiColors(
    val name: String,
    val background: Color = Color(0xFF000000),
    val surface: Color = Color(0xFF1E1F22),
    // Subdecks a touch darker than their parent deck
    val subSurface: Color = Color(0xFF151618),
    val text: Color = Color(0xFFE6E6E6),
    val textDim: Color = Color(0xFF9A9DA1),
    val accent: Color,
    // Gap on the front ("[...]" or "[hint]") and hint fields
    val hintBg: Color,
    val hintFg: Color,
    // revealed gap on the back
    val answerBg: Color,
    val answerFg: Color,
    // Counters like in Anki: new / learning / due
    val newCount: Color = Color(0xFF7FA7D9),
    val learnCount: Color = Color(0xFFD98080),
    val reviewCount: Color = Color(0xFF8DBF8B),
    // Rating: Again / Hard / Good / Easy
    val again: Color = Color(0xFFE07A7A),
    val hard: Color = Color(0xFFE0A45E),
    val good: Color = Color(0xFF7DBE82),
    val easy: Color = Color(0xFF6FA6E0),
)

val themeVariants = listOf(
    AnkiColors(
        name = "Graphit/Blau",
        accent = Color(0xFF8AB4F8),
        hintBg = Color(0xFF3A3220), hintFg = Color(0xFFF2CD86),
        answerBg = Color(0xFF1F3350), answerFg = Color(0xFFB9D3FF),
    ),
    AnkiColors(
        name = "Graphit/Bernstein",
        accent = Color(0xFFF2B36B),
        hintBg = Color(0xFF2E3138), hintFg = Color(0xFFC9D1DC),
        answerBg = Color(0xFF3D2E1A), answerFg = Color(0xFFFFD39C),
    ),
    AnkiColors(
        name = "Graphit/Petrol",
        accent = Color(0xFF7CC4C0),
        hintBg = Color(0xFF3A3220), hintFg = Color(0xFFF2CD86),
        answerBg = Color(0xFF173836), answerFg = Color(0xFFA6E3DE),
    ),
)

val LocalAnkiColors = staticCompositionLocalOf { themeVariants[0] }

/** Share of the hue in a tonal container (rating buttons, error container) on the black background. */
internal const val TONAL_ALPHA = 0.22f

/** Same, for a disabled tonal container (rating buttons while a rating is being saved). */
internal const val TONAL_DISABLED_ALPHA = 0.08f

/**
 * Opaque tonal container of [hue] on [background], as Material 3's "container" roles: the hue mixed into the
 * background, so card text behind a rating button does not show through.
 */
internal fun tonalContainer(hue: Color, background: Color, alpha: Float = TONAL_ALPHA): Color =
    hue.copy(alpha = alpha).compositeOver(background)

/**
 * Wear Material 3 colour roles from our own colours, so Material components (buttons, switches, cards, scroll
 * indicator) and our own drawing use the same palette. The background stays pure black (OLED).
 * primary = the theme's accent; error = Anki's "Again" red. Wear Material 3 has no role for Hard, Good and Easy
 * (secondary and tertiary would be further accents of the theme), they keep Anki's colours, see [AnkiColors].
 */
internal fun ankiColorScheme(c: AnkiColors): ColorScheme = ColorScheme(
    primary = c.accent,
    primaryDim = c.accent.copy(alpha = 0.8f).compositeOver(c.background),
    primaryContainer = tonalContainer(c.accent, c.background),
    onPrimary = Color.Black,
    onPrimaryContainer = c.accent,
    secondary = c.accent,
    secondaryDim = c.accent.copy(alpha = 0.8f).compositeOver(c.background),
    secondaryContainer = c.surface,
    onSecondary = Color.Black,
    onSecondaryContainer = c.text,
    tertiary = c.answerFg,
    tertiaryDim = c.answerFg.copy(alpha = 0.8f).compositeOver(c.background),
    tertiaryContainer = c.answerBg,
    onTertiary = Color.Black,
    onTertiaryContainer = c.answerFg,
    surfaceContainerLow = c.subSurface,
    surfaceContainer = c.surface,
    surfaceContainerHigh = Color(0xFF2A2B2F),
    onSurface = c.text,
    onSurfaceVariant = c.textDim,
    outline = c.textDim,
    outlineVariant = Color(0xFF3A3B3F),
    background = c.background,
    onBackground = c.text,
    error = c.again,
    errorDim = c.again.copy(alpha = 0.8f).compositeOver(c.background),
    errorContainer = tonalContainer(c.again, c.background),
    onError = Color.Black,
    onErrorContainer = c.again,
)

@Composable
fun AnkiTheme(colors: AnkiColors, content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = ankiColorScheme(colors),
        // Wear Material 3's own type scale and shapes: the deck list and the rating buttons take their label
        // styles (labelMedium 15/18 sp, labelSmall) and corner radii from here.
        // Comparison variant: the label styles in normal instead of medium weight.
        typography = Typography().let { t ->
            t.copy(
                labelLarge = t.labelLarge.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal),
                labelMedium = t.labelMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal),
                labelSmall = t.labelSmall.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal),
            )
        },
        shapes = Shapes(),
    ) {
        androidx.compose.runtime.CompositionLocalProvider(LocalAnkiColors provides colors) {
            content()
        }
    }
}
