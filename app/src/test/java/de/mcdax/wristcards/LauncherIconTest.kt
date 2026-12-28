package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class LauncherIconTest {
    private val main = File("src/main")

    /** Launchers put a plain image on a disc of their own. */
    @Test
    fun launcherIconIsAdaptive() {
        assertTrue(File(main, "AndroidManifest.xml").readText().contains("android:icon=\"@mipmap/ic_launcher\""))
        val icons = File(main, "res").walk().filter { it.nameWithoutExtension.startsWith("ic_launcher") && it.parentFile.name.startsWith("mipmap") }.toList()
        assertEquals(listOf("ic_launcher.xml"), icons.map { it.name })
        assertTrue(icons.single().readText().contains("<adaptive-icon"))
    }

    /** painterResource() crashes on an adaptive icon. */
    @Test
    fun screensDoNotShowTheLauncherIcon() {
        val users = File(main, "java").walk().filter { it.extension == "kt" && it.readText().contains("R.mipmap.ic_launcher") }
        assertEquals(emptyList<String>(), users.map { it.name }.toList())
    }
}
