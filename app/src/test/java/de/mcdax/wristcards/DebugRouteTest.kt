package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Test

class DebugRouteTest {
    private val pages = listOf("CARDS", "SYNC")

    @Test fun `the settings overview opens on its own`() {
        assertEquals(listOf("settings"), debugBackStack("settings", pages))
    }

    @Test fun `a settings page opens above the overview, as after tapping it there`() {
        assertEquals(listOf("settings", "settings/page/SYNC"), debugBackStack("settings/page/SYNC", pages))
    }

    @Test fun `a page that does not exist opens nothing`() {
        assertEquals(emptyList<String>(), debugBackStack("settings/page/SOUNDS", pages))
        assertEquals(emptyList<String>(), debugBackStack("settings/page/", pages))
    }

    @Test fun `other routes open nothing`() {
        assertEquals(emptyList<String>(), debugBackStack("review/1", pages))
        assertEquals(emptyList<String>(), debugBackStack("", pages))
    }

    @Test fun `a page below another page comes with that page as well`() {
        assertEquals(
            listOf("settings", "settings/page/CARDS", "settings/page/SYNC"),
            debugBackStack("settings/page/SYNC", pages, parents = mapOf("SYNC" to "CARDS")),
        )
    }

    /** ci/screens.py takes no other routes, so a page with another name could not be photographed. */
    @Test fun `page names are plain letters`() {
        assertEquals(emptyList<String>(), settingsPageNames.filterNot { it.matches(Regex("[A-Za-z]+")) })
    }

    @Test fun `the rating buttons' pages lie below the rating page`() {
        for (page in listOf("BUTTONS", "HEIGHT", "TAPAREA", "FADE", "STYLE", "ROUNDSIZE", "ROUNDDISTANCE", "ROUNDTAPAREA", "TRANSPARENCY", "LABELS")) {
            assertEquals(
                listOf("settings", "settings/page/RATING", "settings/page/$page"),
                debugBackStack("settings/page/$page", settingsPageNames, settingsPageParents),
            )
        }
    }
}
