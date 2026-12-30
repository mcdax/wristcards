package de.mcdax.wristcards

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * A step of the core's undo history that the app made: a rating, bury or suspend. The object itself stands for the
 * step, not its [number]: the core counts from the start again when the collection is reopened.
 */
class UndoStep(val number: Int)

/**
 * The one step undo may take back: the last rating, bury or suspend, until something else changes the collection or
 * the core forgets its history. Written only under the lock of [AnkiRepository].
 */
class UndoSteps {
    private val _current = MutableStateFlow<UndoStep?>(null)

    /** null: nothing to undo. */
    val current: StateFlow<UndoStep?> get() = _current

    /** The core's last step, [number], is the app's own and can be undone. */
    fun record(number: Int) = UndoStep(number).also { _current.value = it }

    fun drop() {
        _current.value = null
    }

    /** Calls [revert] only if [step] is still the last one, for the app and for the core, whose last step is [coreStep]. */
    fun undo(step: UndoStep, coreStep: Int, revert: () -> Unit) {
        check(step === _current.value && step.number == coreStep) { "Nothing to undo" }
        revert()
        drop()
    }
}
