package de.mcdax.wristcards

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Test

/** What is written to the preferences and read back, without Android: a map stands in for the file. */
class SettingsStorageTest {
    @Test fun `someone who updates keeps the bar as it was`() {
        val s = readSettings(MapPreferences("gradeButtons" to "GOOD,AGAIN", "gradeBarHeight" to 41, "gradeTapExtra" to 12))
        assertEquals(GradeStyle.BAR, s.gradeStyle)
        assertEquals(AppSettings(gradeButtons = listOf(Grade.GOOD, Grade.AGAIN), gradeBarHeight = 41, gradeTapExtra = 12), s)
    }

    @Test fun `nothing stored gives the defaults`() = assertEquals(AppSettings(), readSettings(MapPreferences()))

    @Test fun `both styles keep their own values, whichever is chosen`() {
        for (style in GradeStyle.entries) {
            val s = AppSettings(
                gradeStyle = style, gradeBarHeight = 27, gradeTapExtra = 3, roundButtonSize = 51, roundButtonDistance = 17, roundButtonTapExtra = 9,
                gradeBarTransparency = 35, roundButtonTransparency = 60, gradeBarFade = 40,
            )
            assertEquals(s, MapPreferences().also { writeSettings(it, s) }.let(::readSettings))
        }
    }

    @Test fun `what is on the buttons is kept`() {
        val s = AppSettings(showButtonLabels = false, showIntervals = false, showButtonSymbols = false)
        assertEquals(s, MapPreferences().also { writeSettings(it, s) }.let(::readSettings))
    }

    @Test fun `the time at the top is there unless switched off`() {
        assertEquals(true, readSettings(MapPreferences()).showTime)
        val s = AppSettings(showTime = false)
        assertEquals(s, MapPreferences().also { writeSettings(it, s) }.let(::readSettings))
    }

    @Test fun `an unknown style and values out of range are put right`() {
        val s = readSettings(MapPreferences("gradeStyle" to "SQUARE", "roundButtonSize" to 999, "roundButtonDistance" to -5, "roundButtonTapExtra" to 99,
            "gradeBarTransparency" to -1, "gradeBarFade" to 101, "roundButtonTransparency" to 101))
        assertEquals(AppSettings(gradeBarTransparency = 0, gradeBarFade = 100, roundButtonSize = 60, roundButtonDistance = 0, roundButtonTapExtra = 32, roundButtonTransparency = 100), s)
    }
}

private class MapPreferences(vararg entries: Pair<String, Any>) : SharedPreferences, SharedPreferences.Editor {
    private val map = mutableMapOf(*entries)

    @Suppress("UNCHECKED_CAST")
    private fun <T> value(key: String, default: T) = (map[key] ?: default) as T
    private fun set(key: String, value: Any?) = apply { if (value == null) map.remove(key) else map[key] = value }

    override fun getAll(): MutableMap<String, *> = map
    override fun getString(key: String, default: String?) = value(key, default)
    override fun getStringSet(key: String, default: MutableSet<String>?) = value(key, default)
    override fun getInt(key: String, default: Int) = value(key, default)
    override fun getLong(key: String, default: Long) = value(key, default)
    override fun getFloat(key: String, default: Float) = value(key, default)
    override fun getBoolean(key: String, default: Boolean) = value(key, default)
    override fun contains(key: String) = key in map
    override fun edit() = this
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = Unit

    override fun putString(key: String, value: String?) = set(key, value)
    override fun putStringSet(key: String, value: MutableSet<String>?) = set(key, value)
    override fun putInt(key: String, value: Int) = set(key, value)
    override fun putLong(key: String, value: Long) = set(key, value)
    override fun putFloat(key: String, value: Float) = set(key, value)
    override fun putBoolean(key: String, value: Boolean) = set(key, value)
    override fun remove(key: String) = set(key, null)
    override fun clear() = apply { map.clear() }
    override fun commit() = true
    override fun apply() = Unit
}
