package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test

class UndoStepsTest {
    /** The core's side: changes that can only be taken back from the last one, numbered from 1. */
    private class Core {
        val changes = mutableListOf<String>()
        val lastStep get() = changes.size
        fun undo() { changes.removeAt(changes.lastIndex) }
    }

    private val core = Core()
    private val steps = UndoSteps()

    private fun rate(name: String): UndoStep {
        core.changes += name
        return steps.record(core.lastStep)
    }

    private fun undo(step: UndoStep) = steps.undo(step, core.lastStep, core::undo)

    private fun refused(step: UndoStep) {
        val before = core.changes.toList()
        assertThrows(IllegalStateException::class.java) { undo(step) }
        assertEquals(before, core.changes)
    }

    @Test fun `undo takes back the last step once`() {
        val step = rate("rating")
        assertSame(step, steps.current.value)
        undo(step)
        assertEquals(emptyList<String>(), core.changes)
        assertNull(steps.current.value)
        refused(step)
    }

    @Test fun `a stale step reverts neither the rating nor the newer change`() {
        for (newer in listOf("flag", "mark")) {
            val step = rate("rating")
            // As AnkiRepository does it before it writes.
            steps.drop()
            core.changes += newer
            refused(step)
        }
        assertEquals(listOf("rating", "flag", "rating", "mark"), core.changes)
    }

    @Test fun `a change the app did not report is not reverted either`() {
        val step = rate("rating")
        core.changes += "deck options"
        refused(step)
    }

    @Test fun `an older rating cannot be undone past the newer one`() {
        val first = rate("first")
        val second = rate("second")
        refused(first)
        undo(second)
        // Again the core's last step, but the app gave it up with the second rating.
        refused(first)
        assertEquals(listOf("first"), core.changes)
    }

    @Test fun `a sync ends undo, also if the core later uses the same number again`() {
        val step = rate("rating")
        steps.drop()
        core.changes.clear()
        assertNull(steps.current.value)
        val next = rate("rating after the sync")
        assertEquals(step.number, next.number)
        refused(step)
        undo(next)
    }

    @Test fun `a failed undo can be tried again`() {
        val step = rate("rating")
        assertThrows(IllegalArgumentException::class.java) {
            steps.undo(step, core.lastStep) { throw IllegalArgumentException() }
        }
        undo(step)
        assertEquals(emptyList<String>(), core.changes)
    }
}
