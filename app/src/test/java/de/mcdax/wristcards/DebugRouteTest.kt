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
}
