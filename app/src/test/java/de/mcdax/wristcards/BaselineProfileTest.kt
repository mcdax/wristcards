package de.mcdax.wristcards

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The app's own profile rules; without them ART only compiles dependency profiles and JITs the UI after cold start. */
class BaselineProfileTest {
    private fun rules(name: String): List<String> =
        File("src/main/baselineProfiles/$name").readLines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }

    @Test
    fun `baseline profile covers the app's own classes`() {
        assertTrue(rules("baseline-prof.txt").any { it.contains("Lde/mcdax/wristcards/") })
    }

    @Test
    fun `startup profile covers the app's own classes`() {
        assertTrue(rules("startup-prof.txt").any { it.contains("Lde/mcdax/wristcards/") })
    }
}
