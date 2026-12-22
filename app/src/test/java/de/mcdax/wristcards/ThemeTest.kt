package de.mcdax.wristcards

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ThemeTest {
    /** The items of a style in themes.xml, by name. Gradle runs the tests in the module directory. */
    private fun styleItems(style: String): Map<String, String> {
        val file = File("src/main/res/values/themes.xml")
        val styles = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file).getElementsByTagName("style")
        val element = (0 until styles.length).map { styles.item(it) as Element }.single { it.getAttribute("name") == style }
        val items = element.getElementsByTagName("item")
        return (0 until items.length).map { items.item(it) as Element }.associate { it.getAttribute("name") to it.textContent.trim() }
    }

    // Wear OS turns the native title bar off by itself; Android watches without Wear OS show it unless the theme says no.
    @Test fun `the app theme has no native title bar`() {
        val items = styleItems("AppTheme")
        assertEquals("true", items["android:windowNoTitle"])
        assertEquals("false", items["android:windowActionBar"])
    }

    // Material components take their colours from the scheme: the background stays pure black (OLED), the deck
    // rows use surfaceContainer and surfaceContainerLow, "Again" is the error role.
    @Test fun `the Material colour scheme is mapped from the app colours`() {
        for (c in themeVariants) {
            val scheme = ankiColorScheme(c)
            assertEquals(Color.Black, scheme.background)
            assertEquals(c.accent, scheme.primary)
            assertEquals(c.surface, scheme.surfaceContainer)
            assertEquals(c.subSurface, scheme.surfaceContainerLow)
            assertEquals(c.text, scheme.onSurface)
            assertEquals(c.textDim, scheme.onSurfaceVariant)
            assertEquals(c.again, scheme.error)
            assertEquals(c.again, scheme.onErrorContainer)
            assertEquals(tonalContainer(c.again, c.background), scheme.errorContainer)
        }
    }

    // Rating buttons lie over the card text: their containers must be opaque, as the old hue-over-black buttons.
    @Test fun `tonal containers are opaque and keep the old rating button colour`() {
        val c = themeVariants[0]
        for (hue in listOf(c.again, c.hard, c.good, c.easy)) {
            val tonal = tonalContainer(hue, c.background)
            assertEquals(1f, tonal.alpha, 0.001f)
            assertEquals(hue.red * TONAL_ALPHA, tonal.red, 0.01f)
            assertEquals(hue.green * TONAL_ALPHA, tonal.green, 0.01f)
            assertEquals(hue.blue * TONAL_ALPHA, tonal.blue, 0.01f)
        }
    }
}
