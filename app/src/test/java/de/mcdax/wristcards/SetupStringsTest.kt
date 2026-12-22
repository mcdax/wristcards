package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** A setup screen must not fall back to English in one of the app's languages (lint only warns). */
class SetupStringsTest {
    private fun names(file: File) = Regex("<string name=\"((?:setup_|sign_in_on_watch)[a-z_]*)\"(?! translatable=\"false\")").findAll(file.readText()).map { it.groupValues[1] }.toSet()

    @Test
    fun `every language has every setup text`() {
        val folders = File("src/main/res").listFiles { dir -> dir.name.startsWith("values") && File(dir, "strings.xml").exists() }!!
        assertEquals(16, folders.size)
        val expected = names(File("src/main/res/values/strings.xml"))
        assertTrue(expected.size >= 17)
        for (folder in folders) assertEquals(folder.name, expected, names(File(folder, "strings.xml")))
    }
}
