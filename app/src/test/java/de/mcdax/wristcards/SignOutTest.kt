package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SignOutTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun deletesTheCollectionWithJournalsAndMediaButNothingElse() {
        val dir = folder.root
        listOf("collection.anki2", "collection.anki2-wal", "collection.anki2-shm", "collection.media.db", "signing-out", "other.txt")
            .forEach { dir.resolve(it).writeText("x") }
        dir.resolve("collection.media/sub").mkdirs()
        dir.resolve("collection.media/image.png").writeText("x")
        dir.resolve("collection.media/sub/sound.mp3").writeText("x")
        assertTrue(deleteCollectionFiles(dir))
        assertEquals(setOf("signing-out", "other.txt"), dir.list()!!.toSet())
    }

    @Test fun nothingToDeleteIsFine() = assertTrue(deleteCollectionFiles(folder.root))

    @Test fun forgetsDecksButKeepsTheOtherSettings() {
        val settings = AppSettings(hideEmptyDecks = true, vibrateOnRate = false)
        assertEquals(settings, settings.copy(pinnedDecks = setOf(1), hiddenDecks = setOf(2), toggledDecks = setOf(3)).withoutDecks())
    }
}
