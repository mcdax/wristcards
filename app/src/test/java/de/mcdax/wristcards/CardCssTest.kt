package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CardCssTest {
    private val black = 0xFF000000L
    private val white = 0xFFFFFFFFL
    private val yellow = 0xFFFFFF00L
    private val themeText = 0xFFE6E6E6L

    @Test fun `short hex colors are expanded`() {
        assertEquals(0xFFFF0000L, parseCssColor("#f00"))
        assertEquals(0xFF11AA66L, parseCssColor("#1a6"))
        assertEquals(0x88FF0000L, parseCssColor("#f008"))
    }

    @Test fun `hex colors with alpha`() {
        assertEquals(0xFFFF0000L, parseCssColor("#ff0000"))
        assertEquals(0x80FF0000L, parseCssColor("#ff000080"))
    }

    @Test fun `rgb and rgba, commas or spaces`() {
        assertEquals(0xFF0055FFL, parseCssColor("rgb(0, 85, 255)"))
        assertEquals(0xFF0055FFL, parseCssColor("rgb(0 85 255)"))
        assertEquals(0xFF0055FFL, parseCssColor("rgb(0 85 255 / 100%)"))
        assertEquals(0x800055FFL, parseCssColor("rgba(0, 85, 255, 0.5)"))
        assertEquals(0x800055FFL, parseCssColor("rgb(0 85 255 / 50%)"))
        assertEquals(0xFFFF0000L, parseCssColor("rgb(100%, 0%, 0%)"))
    }

    @Test fun `hsl and named colors`() {
        assertEquals(0xFFFF0000L, parseCssColor("hsl(0, 100%, 50%)"))
        assertEquals(0xFF0080FFL, parseCssColor("hsl(210, 100%, 50%)"))
        assertEquals(0x80FF0000L, parseCssColor("hsla(0, 100%, 50%, 0.5)"))
        assertEquals(0xFFFFA500L, parseCssColor("orange"))
        assertEquals(0xFF663399L, parseCssColor("rebeccapurple"))
        assertEquals(0x00000000L, parseCssColor("transparent"))
    }

    @Test fun `unknown colors are ignored`() {
        assertNull(parseCssColor(""))
        assertNull(parseCssColor("var(--accent)"))
        assertNull(parseCssColor("rgb(1, 2)"))
        assertNull(parseCssColor("#12345"))
    }

    @Test fun `readable colors stay`() {
        assertEquals(0xFF999999L, adaptForeground(0xFF999999L, black))
        assertEquals(0xFFFF0000L, adaptForeground(0xFFFF0000L, black))
        assertEquals(0xFF000000L, adaptForeground(0xFF000000L, yellow))
    }

    @Test fun `black body text becomes the theme text color`() {
        assertNull(adaptForeground(0xFF000000L, black))
        assertNull(adaptForeground(0xFF222222L, black))
    }

    @Test fun `muted grey is lifted but stays dimmer than light grey`() {
        val grey = adaptForeground(0xFF666666L, black)
        assertNotNull(grey)
        assertTrue(contrastRatio(grey!!, black) >= 4.5f)
        assertTrue(colorLuminance(grey) < colorLuminance(0xFF999999L))
        assertTrue(colorLuminance(grey) < colorLuminance(themeText))
        assertNotEquals(themeText, grey)
    }

    @Test fun `dark saturated colors keep their hue`() {
        val blue = adaptForeground(0xFF0000FFL, black)!!
        assertTrue(contrastRatio(blue, black) >= 4.5f)
        assertEquals(240f, hueOf(blue)!!, 3f)

        val red = adaptForeground(0xFFCC0000L, black)!!
        assertTrue(contrastRatio(red, black) >= 4.5f)
        assertEquals(0f, hueOf(red)!!, 3f)

        val green = adaptForeground(0xFF008000L, black)!!
        assertTrue(contrastRatio(green, black) >= 4.5f)
        assertEquals(120f, hueOf(green)!!, 3f)
    }

    @Test fun `light grey on a light background is darkened`() {
        val grey = adaptForeground(0xFF999999L, white)!!
        assertTrue(contrastRatio(grey, white) >= 4.5f)
        assertTrue(colorLuminance(grey) < colorLuminance(0xFF999999L))
    }

    @Test fun `style ranges are applied outer before inner`() {
        val outer = StyledApplication(0 until 10, "outer", 0)
        val longer = StyledApplication(2 until 9, "longer", 5)
        val htmlSpan = StyledApplication(2 until 8, "html", -1)
        val inner = StyledApplication(2 until 8, "inner", 1)
        val ordered = orderStyleApplications(listOf(inner, longer, outer, htmlSpan))
        assertEquals(listOf("outer", "longer", "html", "inner"), ordered.map { it.value })
    }

    @Test fun `font sizes are relative to twenty pixels and clamped`() {
        assertEquals(1.2f, parseFontSize("24px")!!, 0.001f)
        assertEquals(0.8f, parseFontSize("16px")!!, 0.001f)
        assertEquals(0.75f, parseFontSize("15px")!!, 0.001f)
        assertEquals(1.2f, parseFontSize("1.2em")!!, 0.001f)
        assertEquals(1.2f, parseFontSize("120%")!!, 0.001f)
        assertEquals(0.75f, parseFontSize("8px")!!, 0.001f)
        assertEquals(1.4f, parseFontSize("40px")!!, 0.001f)
        assertNull(parseFontSize("large"))
    }

    @Test fun `inline style on a div without a space after the semicolon`() {
        val page = prepareStyledPage("""<div style="font-size:16px;color:#666">Subtitle</div>""")
        val style = page.spans.values.single()
        assertEquals(0.8f, style.sizeEm!!, 0.001f)
        assertTrue(contrastRatio(style.color!!, black) >= 4.5f)
        assertEquals("Subtitle", textOf(page))
    }

    @Test fun `rgb color on a span`() {
        val page = prepareStyledPage("""<span style="color: rgb(0, 85, 255)">blue</span>""")
        val color = page.spans.values.single().color!!
        assertTrue(contrastRatio(color, black) >= 4.5f)
        assertTrue(((color shr 16) and 0xFF) < (color and 0xFF))
    }

    @Test fun `class rules and night mode`() {
        val css = """
            .word { color: #0000ff; }
            .nightMode .word { color: #00ff00; }
        """
        val page = prepareStyledPage("""<div class="word">text</div>""", css)
        val color = page.spans.values.single().color!!
        assertTrue(((color shr 8) and 0xFF) > ((color shr 16) and 0xFF))
        assertTrue(((color shr 8) and 0xFF) > (color and 0xFF))
    }

    @Test fun `id beats class, important beats id, inline beats normal id`() {
        val byId = prepareStyledPage(
            """<div id="y" class="x">t</div>""",
            "#y { color: #0000ff } .x { color: #00ff00 }",
        ).spans.values.single().color!!
        assertTrue((byId and 0xFF) > ((byId shr 8) and 0xFF))

        val byImportant = prepareStyledPage(
            """<div id="y" class="x">t</div>""",
            "#y { color: #0000ff } .x { color: #00ff00 !important }",
        ).spans.values.single().color!!
        assertTrue(((byImportant shr 8) and 0xFF) > (byImportant and 0xFF))

        val byInline = prepareStyledPage(
            """<div id="y" style="color:#00ff00">t</div>""",
            "#y { color: #0000ff }",
        ).spans.values.single().color!!
        assertTrue(((byInline shr 8) and 0xFF) > (byInline and 0xFF))
    }

    @Test fun `descendant and child selectors`() {
        val descendant = prepareStyledPage(
            """<div class="outer"><p><span>x</span></p></div>""",
            ".outer span { color: #00ff00 }",
        )
        assertTrue(descendant.spans.isNotEmpty())

        val child = prepareStyledPage(
            """<div class="outer"><p><span>x</span></p></div>""",
            ".outer > span { color: #00ff00 }",
        )
        assertTrue(child.spans.isEmpty())
    }

    @Test fun `dark media query applies, light does not`() {
        val dark = prepareStyledPage(
            """<span class="x">t</span>""",
            "@media (prefers-color-scheme: dark) { .x { color: #00ff00 } }",
        )
        assertTrue(dark.spans.isNotEmpty())

        val light = prepareStyledPage(
            """<span class="x">t</span>""",
            "@media (prefers-color-scheme: light) { .x { color: #00ff00 } }",
        )
        assertTrue(light.spans.isEmpty())
    }

    @Test fun `style blocks are used and removed`() {
        val html = """<style>.x { color: #00ff00 }</style><span class="x">t</span>"""
        assertEquals(".x { color: #00ff00 }", extractStyleBlocks(html).trim())
        val page = prepareStyledPage(html)
        assertTrue(page.spans.isNotEmpty())
        assertEquals("""<span class="x">t</span>""", visible(page))
    }

    @Test fun `inline background on a span is kept, on a div ignored`() {
        val span = prepareStyledPage("""<span style="background-color:#ffff00;color:#000">x</span>""")
            .spans.values.single()
        assertEquals(yellow, span.background)
        assertEquals(black, span.color)

        val div = prepareStyledPage("""<div style="background-color:#ffff00">x</div>""")
        assertTrue(div.spans.isEmpty())
    }

    @Test fun `default Anki CSS keeps the black background`() {
        val css = ".card { font-family: arial; font-size: 20px; text-align: center; color: black; background-color: white; }"
        val page = prepareStyledPage("""<div>text</div>""", css)
        assertTrue(page.spans.isEmpty())
        assertEquals("text", textOf(page))
    }

    @Test fun `nested colors give one style per element`() {
        val page = prepareStyledPage(
            """<div style="color:#00ff00">a<span style="color:#0000ff">b</span></div>""",
        )
        assertEquals(2, page.spans.size)
    }

    @Test fun `weight, italics and decorations`() {
        val style = prepareStyledPage(
            """<span style="font-weight:700;font-style:italic;text-decoration:underline line-through">x</span>""",
        ).spans.values.single()
        assertEquals(true, style.bold)
        assertEquals(true, style.italic)
        assertEquals(true, style.underline)
        assertEquals(true, style.strike)
    }

    @Test fun `text decoration none removes a decoration`() {
        val style = prepareStyledPage("""<span style="text-decoration:none">x</span>""")
            .spans.values.single()
        assertEquals(false, style.underline)
        assertEquals(false, style.strike)
    }

    @Test fun `universal selector and unsupported selectors`() {
        val universal = prepareStyledPage("""<span>x</span>""", "* { color: #00ff00 }")
        assertTrue(universal.spans.isNotEmpty())
        val hover = prepareStyledPage("""<span class="x">x</span>""", ".x:hover { color: #00ff00 }")
        assertTrue(hover.spans.isEmpty())
    }


    @Test fun `template sizes do not scale the watch and nested sizes are effective`() {
        val page = prepareStyledPage(
            """<div class="card"><div style="font-size:80%">a<b style="font-size:80%">b</b>""" +
                """<i style="font-size:24px">c</i><u style="font-size:125%">d</u></div></div>""",
            "html {font-size:28px} body {font-size:120%} .card {font-size:16px}",
        )
        assertEquals(listOf(0.8f, 0.75f, 1.2f, 1f), page.spans.values.map { it.sizeEm })
        assertEquals(1.4f, parseFontSize("130%", 1.2f)!!, 0.001f)
        assertEquals(1f, parseFontSize("1rem", 0.8f)!!, 0.001f)
    }

    @Test fun `geography retains watch sizes instead of applying another small factor`() {
        val page = prepareStyledPage(
            """<div class="type">Capital</div><div class="value">Lima</div><div class="info">Peru</div>""",
            ".type {font-size:70%} .value {font-size:150%} .info {font-size:90%}", geography = true,
        )
        assertEquals(listOf(0.8f, 0.8f), page.spans.values.map { it.sizeEm })
    }

    @Test fun `style boundaries add no characters to whitespace or private use text`() {
        for (html in listOf(
            "<div><div>A</div><div>B</div></div><div>C</div>",
            "a<div></div>b", "foo <span> bar</span>", "\n    <div>  A\n</div>", "a\uE100\uE2FFb",
        )) {
            assertEquals(html, prepareStyledPage(html).html)
            val page = prepareStyledPage(html, "* {color:red}")
            assertEquals(html, visible(page))
            assertEquals(2 * page.spans.size, marker.findAll(page.html).count())
        }
    }

    @Test fun `nested callbacks across images ignore missing starts and produce disjoint sizes`() {
        val offsets = StyleOffsets(mapOf(0 to CssTextStyle(sizeEm = 0.8f), 1 to CssTextStyle(sizeEm = 1.2f)))
        offsets.record("wce1", 1)
        offsets.record("wcs0", 2)
        offsets.record("wcs1", 3)
        offsets.record("wce1", 5)
        val runs = resolveRuns(offsets.finishBlock(6))
        assertEquals(listOf(2..2, 3..4, 5..5), runs.map { it.range })
        assertEquals(listOf(0.8f, 1.2f, 0.8f), runs.map { it.value.sizeEm })
        offsets.record("wce0", 4)
        assertEquals(0..3, offsets.finishBlock(8).single().range)
    }

    @Test fun `background adapts both default and inherited text and preserves black font tags`() {
        val highlight = prepareStyledPage("""<span style="background-color:rgb(255,255,0)">x</span>""")
            .spans.values.single()
        for (base in listOf(null, white, 0xFF00FF00L)) {
            val runs = resolveRuns(listOf(
                StyledApplication(0..5, CssTextStyle(color = base), 0),
                StyledApplication(1..4, highlight, 1),
                StyledApplication(2..3, CssTextStyle(color = black), -1),
            ))
            val inner = runs.filter { it.value.background == yellow }
            assertEquals(3, inner.size)
            assertTrue(inner.all { contrastRatio(it.value.color!!, yellow) >= 4.5f })
            assertEquals(black, inner[1].value.color)
        }
    }

    @Test fun `white paper of pasted text is not drawn as a box, highlights and code backgrounds are`() {
        assertNull(visibleBackground(white))
        assertNull(visibleBackground(0xFFF4F4F4L))
        assertNull(visibleBackground(0x00FFFF00L))
        assertEquals(yellow, visibleBackground(yellow))
        assertEquals(0xFF272822L, visibleBackground(0xFF272822L))
        val pasted = prepareStyledPage(
            """<span style="background-color: rgb(255, 255, 255); color: rgb(34, 34, 34);">pasted</span>""",
        )
        assertTrue(pasted.spans.isEmpty())
    }

    @Test fun `grey template body text gives way to the theme, night mode colors stay`() {
        assertTrue(prepareStyledPage("<div>text</div>", ".card { color: #555 }").spans.isEmpty())
        assertTrue(prepareStyledPage("<div>text</div>", "html { color: navy }").spans.isEmpty())
        val night = prepareStyledPage("<div>text</div>", ".nightMode.card { color: #FFFAFA }").spans.values.single()
        assertEquals(0xFFFFFAFAL, night.color)
        // Inside the card, grey stays secondary text.
        assertNotNull(prepareStyledPage("""<span class="x">t</span>""", ".x { color: #555 }").spans.values.single().color)
    }

    @Test fun `cloze gaps keep the app's own look`() {
        val page = prepareStyledPage(
            """<span class="cloze" data-ordinal="1">gap</span>""",
            ".cloze { font-weight: bold; color: blue; } .nightMode .cloze { color: lightblue; }",
        )
        assertTrue(page.spans.isEmpty())
        val inner = prepareStyledPage("""<span class="cloze"><span style="color:#0f0">x</span></span>""")
        assertEquals(1, inner.spans.size)
    }

    @Test fun `font color inside a colored span of the same length wins`() {
        val page = prepareStyledPage("""<span style="color:#0000ff"><font color="#ff0000">x</font></span>""")
        val runs = resolveRuns(page.spans.map { (id, style) -> StyledApplication(0..0, style, id) })
        val color = runs.single().value.color!!
        assertTrue(((color shr 16) and 0xFF) > (color and 0xFF))
        // A template rule beats the presentational <font color>.
        val ruled = prepareStyledPage("""<font class="g" color="#ff0000">x</font>""", ".g { color: #00ff00 }")
        assertEquals(0xFF00FF00L, ruled.spans.values.single().color)
    }

    @Test fun `default text on a light highlight is black, on a dark one the theme color`() {
        fun on(background: Long) = resolveRuns(
            listOf(StyledApplication(0..1, CssTextStyle(background = background), 0)),
        ).single().value.color
        assertEquals(black, on(yellow))
        assertEquals(themeText, on(0xFF272822L))
    }

    @Test fun `overlap of style ranges`() {
        fun at(range: IntRange) = StyledApplication(range, Unit, -1)
        assertTrue(!anyOverlap(listOf(at(4..6), at(0..1), at(2..3))))
        assertTrue(anyOverlap(listOf(at(0..3), at(3..4))))
        assertTrue(anyOverlap(listOf(at(0..9), at(2..3))))
    }

    @Test fun `compact light query is skipped`() {
        assertTrue(prepareStyledPage("<b>x</b>", "@media(prefers-color-scheme:light){b{color:red}}").spans.isEmpty())
    }

    // --- Helpers ---

    private val marker = Regex("""<wc[se]\d+/>""")
    private fun visible(page: StyledPage): String = marker.replace(page.html, "")

    private fun textOf(page: StyledPage): String =
        visible(page).replace(Regex("<[^>]+>"), "").trim()

    private fun hueOf(color: Long): Float? {
        val r = ((color shr 16) and 0xFF) / 255f
        val g = ((color shr 8) and 0xFF) / 255f
        val b = (color and 0xFF) / 255f
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        if (max == min) return null
        val delta = max - min
        return when (max) {
            r -> 60f * (((g - b) / delta + 6f) % 6f)
            g -> 60f * ((b - r) / delta + 2f)
            else -> 60f * ((r - g) / delta + 4f)
        }
    }
}
