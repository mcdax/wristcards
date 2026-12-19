package de.mcdax.wristcards

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureNanoTime

class StyleTimingTest {
    /** The first version searched each end tag from its start to the page end: 5 s for this page on a desktop. */
    @Test fun `tags are scanned in linear time`() {
        val html = "<br>".repeat(20_000) + "</div>"
        prepareStyledPage(html)
        val ms = measureNanoTime { prepareStyledPage(html) } / 1e6
        assertTrue("took $ms ms", ms < 1000)
    }

    @Test fun timing() {
        val geo = """<div><div class="value value--top">Sri Lanka</div><div class="info">Island country</div>
            <hr><div class="type">Capital</div><div class="value">?</div></div>"""
        val css = ".card {font-size:16px} .type {font-size:70%;color:#333} .info {font-size:90%} .value {font-size:150%}"
        val board = """<div id="text">Answer</div><div id="extra">Extra</div>""" + "<div><b>Hint</b></div>".repeat(12)
        val large = "html {font-size:28px} #extra {color:magenta}" +
            (1..245).joinToString("") { ".hint$it {color:#333;font-size:80%;background-color:white}" }
        fun time(name: String, html: String, sheet: String, n: Int) {
            if (n > 1) repeat(100) { prepareStyledPage(html, sheet) }
            val ns = measureNanoTime { repeat(n) { check(prepareStyledPage(html, sheet).html.isNotEmpty()) } }
            println("timing: $name ${sheet.length} bytes ${ns / n / 1e6} ms")
        }
        time("UG", geo, css, 1000)
        time("Board", board, large, 300)
        time("br5000", "<br>".repeat(5000), "", 1)
        time("br20000", "<br>".repeat(20000), "", 1)
    }
}
