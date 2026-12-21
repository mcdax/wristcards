package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Test

class DebugRouteTest {
    @Test fun `the settings overview opens on its own`() {
        assertEquals(listOf("settings"), debugBackStack("settings"))
    }

    @Test fun `a settings page opens above the overview, as after tapping it there`() {
        assertEquals(listOf("settings", "settings/page/SYNC"), debugBackStack("settings/page/SYNC"))
    }

    @Test fun `other routes open nothing`() {
        assertEquals(emptyList<String>(), debugBackStack("review/1"))
        assertEquals(emptyList<String>(), debugBackStack(""))
    }
}
