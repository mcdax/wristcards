package de.mcdax.wristcards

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
}
