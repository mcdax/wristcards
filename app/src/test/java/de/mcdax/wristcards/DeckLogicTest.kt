package de.mcdax.wristcards

import anki.decks.DeckTreeNode
import org.junit.Assert.assertEquals
import org.junit.Test

class DeckLogicTest {
    private fun deck(id: Long, level: Int, name: String, new: Int = 0, learn: Int = 0, review: Int = 0) =
        DeckTreeNode.newBuilder().setDeckId(id).setLevel(level).setName(name)
            .setNewCount(new).setLearnCount(learn).setReviewCount(review).build()

    // Pre-order like AnkiRepository.decks(): A (with A1, A2), B
    private val decks = listOf(
        deck(1, 1, "A", 2, 1, 10),
        deck(11, 2, "A1", 1, 0, 4),
        deck(12, 2, "A2", 1, 1, 6),
        deck(2, 1, "B", 0, 0, 0),
    )

    @Test fun `all visible in tree order`() {
        assertEquals(listOf("A", "A1", "A2", "B"), arrangeDecks(decks, AppSettings()).map { it.deck.name })
    }

    @Test fun `hidden parent deck takes its subdecks along`() {
        val s = AppSettings(hiddenDecks = setOf(1L))
        assertEquals(listOf("B"), arrangeDecks(decks, s).map { it.deck.name })
    }

    @Test fun `hide empty decks`() {
        val s = AppSettings(hideEmptyDecks = true)
        assertEquals(listOf("A", "A1", "A2"), arrangeDecks(decks, s).map { it.deck.name })
    }

    @Test fun `collapsed shows only the parent deck`() {
        val s = AppSettings(collapseSubdecks = true)
        val entries = arrangeDecks(decks, s)
        assertEquals(listOf("A", "B"), entries.map { it.deck.name })
        assertEquals(true, entries.first().collapsed)
    }

    private fun rows(s: AppSettings, of: List<DeckTreeNode> = decks) = arrangeDecks(of, s).map { "${it.level} ${it.deck.name}" }

    @Test fun `a pinned subdeck is at the top and no longer below its parent`() {
        assertEquals(listOf("1 A2", "1 A", "2 A1", "1 B"), rows(AppSettings(pinnedDecks = setOf(12L))))
    }

    @Test fun `a pinned deck takes its subdecks to the top`() {
        assertEquals(listOf("1 A", "2 A1", "2 A2", "1 B"), rows(AppSettings(pinnedDecks = setOf(1L))))
        assertEquals(listOf("1 B", "1 A", "2 A1", "2 A2"), rows(AppSettings(pinnedDecks = setOf(2L))))
        // Collapsed as anywhere else, with its arrow.
        val collapsed = arrangeDecks(decks, AppSettings(pinnedDecks = setOf(1L), collapseSubdecks = true))
        assertEquals(listOf("A", "B"), collapsed.map { it.deck.name })
        assertEquals(true, collapsed.first().hasChildren)
    }

    @Test fun `a deck and its subdeck both pinned are two rows at the top`() {
        assertEquals(listOf("1 A", "2 A1", "1 A2", "1 B"), rows(AppSettings(pinnedDecks = setOf(1L, 12L))))
    }

    @Test fun `subdecks below a pinned subdeck move along and keep their order`() {
        val deep = listOf(deck(1, 1, "A"), deck(11, 2, "A1"), deck(111, 3, "A1a"), deck(12, 2, "A2"), deck(2, 1, "B"))
        assertEquals(listOf("1 A1", "2 A1a", "1 A", "2 A2", "1 B"), rows(AppSettings(pinnedDecks = setOf(11L)), deep))
    }

    @Test fun `no arrow on a deck whose subdecks are all pinned`() {
        val a = arrangeDecks(decks, AppSettings(pinnedDecks = setOf(11L, 12L))).single { it.deck.name == "A" }
        assertEquals(false, a.hasChildren)
    }

    @Test fun `a pinned deck stays with nothing to do, a hidden one does not`() {
        assertEquals(listOf("1 B", "1 A", "2 A1", "2 A2"), rows(AppSettings(pinnedDecks = setOf(2L), hideEmptyDecks = true)))
        assertEquals(listOf("1 B"), rows(AppSettings(pinnedDecks = setOf(12L), hiddenDecks = setOf(1L))))
    }

    @Test fun `every deck is in the list exactly once, whatever is pinned`() {
        for (bits in 0 until 16) {
            val pinned = decks.map { it.deckId }.filterIndexed { n, _ -> bits shr n and 1 == 1 }.toSet()
            val ids = arrangeDecks(decks, AppSettings(pinnedDecks = pinned)).map { it.deck.deckId }
            assertEquals("$pinned", decks.map { it.deckId }, ids.sorted().sortedBy { id -> decks.indexOfFirst { it.deckId == id } })
        }
    }

    @Test fun `watch face counts visible parent decks`() {
        assertEquals(DueCounts(2, 1, 10), visibleDueCounts(decks, emptySet()))
    }

    @Test fun `watch face subtracts hidden subdeck`() {
        assertEquals(DueCounts(1, 1, 6), visibleDueCounts(decks, setOf(11L)))
    }

    @Test fun `watch face without hidden parent deck`() {
        assertEquals(DueCounts(0, 0, 0), visibleDueCounts(decks, setOf(1L)))
    }

    @Test fun `watch face never negative`() {
        val capped = listOf(deck(1, 1, "A", 0, 0, 3), deck(11, 2, "A1", 0, 0, 5))
        assertEquals(DueCounts(0, 0, 0), visibleDueCounts(capped, setOf(11L)))
    }

    @Test fun `hidden decks and descendants never trigger a due refresh`() {
        assertEquals(setOf(1L, 11L, 12L), hiddenDeckIds(decks, setOf(1L)))
        assertEquals(setOf(11L), hiddenDeckIds(decks, setOf(11L)))
        assertEquals(emptySet<Long>(), hiddenDeckIds(decks, emptySet()))
    }
}
