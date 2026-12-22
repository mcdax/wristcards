package de.mcdax.wristcards

import android.content.Context
import android.content.Intent

/** The debug build's test hooks for "Set up on phone" (app/src/debug); a release has none. */
internal object SetupDebug {
    val config: SetupConfig? get() = null
    val preview: SetupState? get() = null
    fun start(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") intent: Intent?) = Unit
    fun codeShown(@Suppress("UNUSED_PARAMETER") context: Context, @Suppress("UNUSED_PARAMETER") url: String?) = Unit
}
