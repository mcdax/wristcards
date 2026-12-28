package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

class QrCodeTest {
    @Test
    fun `a real address gives 41 modules`() {
        val session = SetupSession(ByteArray(32) { it.toByte() }, ByteArray(32) { (it * 7).toByte() })
        assertEquals(41, qrMatrix(setupUrl(BuildConfig.SETUP_PAGE_ORIGIN, "zzzz", session)).size)
    }

    @Test
    fun `finder patterns are dark on light`() {
        val m = qrMatrix("https://example.org/")
        val finder = listOf("#######", "#.....#", "#.###.#", "#.###.#", "#.###.#", "#.....#", "#######")
        for ((dx, dy) in listOf(0 to 0, m.size - 7 to 0, 0 to m.size - 7)) {
            assertEquals(finder, (0 until 7).map { y -> (0 until 7).joinToString("") { x -> if (m.dark(dx + x, dy + y)) "#" else "." } })
        }
        assertTrue("light separator", (0 until 8).none { m.dark(7, it) })
    }

    /** Display in px with the density the emulators have; heights and widths of the texts as at that density. */
    private fun layout(widthDp: Int, heightDp: Int, round: Boolean, modules: Int = 41, font: Float = 1f): QrLayout {
        fun px(dp: Float) = (dp * 2).toInt()
        return qrLayout(
            widthDp * 2, heightDp * 2, round, modules, titleHeight = px(17 * font), titleMinWidth = px(90f), statusHeight = px(16 * font),
            gap = px(4f), margin = px(4f), below = px(BELOW),
        )
    }

    private fun check(l: QrLayout, widthDp: Int, heightDp: Int, round: Boolean, modules: Int = 41, font: Float = 1f) {
        val name = "$widthDp×$heightDp round=$round modules=$modules font=$font: $l"
        assertTrue(name, l.module >= QR_MIN_MODULE_PX)
        assertEquals(name, (modules + 8) * l.module, l.side)
        assertTrue(name, (l.titleTop ?: l.codeTop) >= 0)
        assertTrue(name, l.statusTop >= l.codeTop + l.side)
        assertTrue(name, l.statusTop + 32 * font + 2 * BELOW <= heightDp * 2)
        assertTrue(name, l.statusWidth > 0)
        if (round) {
            val reach = maxOf(heightDp - l.codeTop, l.codeTop + l.side - heightDp).toDouble()
            assertTrue(name, hypot(l.side / 2.0, reach) <= widthDp)
        }
    }

    @Test
    fun `fits every display`() {
        for ((w, h, round) in listOf(Triple(192, 192, true), Triple(227, 227, true), Triple(192, 192, false), Triple(201, 238, false))) {
            for (modules in listOf(41, 45)) for (font in listOf(1f, 1.3f)) check(layout(w, h, round, modules, font), w, h, round, modules, font)
        }
    }

    @Test
    fun `modules grow with the display, the title stays at the normal font`() {
        assertEquals(4, layout(192, 192, round = true).module)
        assertEquals(5, layout(227, 227, round = true).module)
        assertNotNull(layout(192, 192, round = true).titleTop)
        assertNotNull(layout(227, 227, round = true).titleTop)
        assertNotNull(layout(201, 238, round = false).titleTop)
    }

    @Test
    fun `the title goes before the code gets smaller`() {
        val l = layout(192, 192, round = true, font = 2f)
        assertNull(l.titleTop)
        assertTrue("$l", l.module >= QR_MIN_MODULE_PX)
    }

    private companion object {
        /** Room for the arrow under the status line, in dp. */
        const val BELOW = 7f
    }
}
