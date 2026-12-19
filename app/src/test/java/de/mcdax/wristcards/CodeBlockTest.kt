package de.mcdax.wristcards

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeBlockTest {
    /**
     * The text Html.fromHtml makes of [html], with `&nbsp;` shown as a space: `<br>` is a line break, other tags
     * vanish, and a space or line break in the source is dropped after another one or at the start.
     */
    private fun shown(html: String): String {
        val out = StringBuilder()
        val tokens = Regex("""<br\s*/?>|<[^>]*>|&nbsp;|&amp;|&lt;|&gt;|&quot;|[\s\S]""", RegexOption.IGNORE_CASE)
        for (token in tokens.findAll(html).map { it.value }) {
            when {
                token.startsWith("<br", ignoreCase = true) -> out.append('\n')
                token.startsWith("<") -> Unit
                token == "&nbsp;" -> out.append('\u00A0')
                token == "&amp;" -> out.append('&')
                token == "&lt;" -> out.append('<')
                token == "&gt;" -> out.append('>')
                token == "&quot;" -> out.append('"')
                token == " " || token == "\n" -> if (out.isNotEmpty() && out.last() != ' ' && out.last() != '\n') out.append(' ')
                else -> out.append(token)
            }
        }
        // Image and audio markers become blocks of their own; the indentation guard has no width.
        return out.toString().replace('\u00A0', ' ').replace(Regex("\uE010\\d+\uE011"), "|").replace("$INDENT_GUARD", "")
    }

    private fun shownPage(html: String, css: String = "") = shown(prepareStyledPage(html, css).html)

    private fun sizes(html: String, css: String = "") = prepareStyledPage(html, css).spans.values.mapNotNull { it.sizeEm }

    // --- Size ---

    @Test fun `a small code block is shown at the body text size`() {
        // 14px would be 0.7, clamped to 0.75: too small on the watch.
        assertEquals(emptyList<Float>(), sizes("""<pre style="font-size:14px">int x;</pre>"""))
        assertEquals(emptyList<Float>(), sizes("""<code style="font-size:0.95em">x</code>"""))
        assertEquals(emptyList<Float>(), sizes("<pre>x</pre>", "pre { font-size: 12px }"))
    }

    @Test fun `code in small text grows back to the body text size`() {
        assertEquals(listOf(0.75f, 1f), sizes("""<div style="font-size:14px">a <code>b</code></div>"""))
    }

    @Test fun `elements inside a code block do not shrink it`() {
        assertEquals(emptyList<Float>(), sizes("""<pre><span style="font-size:10px">x</span></pre>"""))
        assertEquals(emptyList<Float>(), sizes("""<pre style="font-size:14px"><code style="font-size:80%">x</code></pre>"""))
    }

    @Test fun `large code keeps its size up to the usual limit`() {
        assertEquals(listOf(1.2f), sizes("""<pre style="font-size:24px">x</pre>"""))
        assertEquals(listOf(1.4f), sizes("""<code style="font-size:40px">x</code>"""))
    }

    @Test fun `text outside code keeps its small size`() {
        assertEquals(listOf(0.75f), sizes("""<span style="font-size:14px">x</span>"""))
    }

    @Test fun `inline code keeps its background`() {
        val style = prepareStyledPage("""<code style="background-color:#333">x</code>""").spans.values.single()
        assertEquals(0xFF333333L, style.background)
    }

    // --- Whitespace ---

    @Test fun `line breaks and aligned columns in a code block stay`() {
        val code = "main.cpp    #include \"display.h\"\ndisplay.cpp #include \"display.h\"\ndisplay.h   #include \"gpio.h\""
        assertEquals(code, shownPage("""<pre style="font-size:14px">$code</pre>"""))
    }

    @Test fun `without the fix the lines run together`() {
        // What Html.fromHtml made of the same block before: one line, single spaces.
        assertEquals("a b c", shown("<pre>a    b\nc</pre>"))
        assertEquals("a    b\nc", shownPage("<pre>a    b\nc</pre>"))
    }

    @Test fun `the line break right after the pre tag is dropped`() {
        assertEquals("x\ny", shownPage("<pre>\nx\ny</pre>"))
        assertEquals("x", shownPage("<pre>\r\nx</pre>"))
    }

    @Test fun `windows and old mac line endings become one line break`() {
        assertEquals("a\nb\nc", shownPage("<pre>a\r\nb\rc</pre>"))
    }

    @Test fun `empty lines stay`() {
        assertEquals("a\n\nb", shownPage("<pre>a\n\nb</pre>"))
    }

    @Test fun `leading spaces of a line stay`() {
        assertEquals("if (x) {\n    y();\n}", shownPage("<pre>if (x) {\n    y();\n}</pre>"))
        assertEquals("a\n b", shownPage("<pre>a\n b</pre>"))
    }

    @Test fun `tabs go to the next tab stop`() {
        assertEquals("ab  c\n    d", shownPage("<pre>ab\tc\n\td</pre>"))
        assertEquals("ab  c", shownPage("<pre>ab&#9;c</pre>"))
        // Entities and tags take one column or none.
        assertEquals("&b  c", shownPage("<pre>&amp;b\tc</pre>"))
        assertEquals("ab  c", shownPage("<pre><b>a</b>b\tc</pre>"))
    }

    @Test fun `existing non-breaking spaces stay`() {
        assertEquals("a  b", shownPage("<pre>a&nbsp; b</pre>"))
    }

    @Test fun `spaces split by tags stay`() {
        assertEquals("a  b", shownPage("<pre>a <b> b</b></pre>"))
        assertEquals("int x;\nint y;", shownPage("<pre><code class=\"cpp\"><span>int</span> x;\n<span>int</span> y;</code></pre>"))
    }

    @Test fun `a long line keeps normal spaces so it can wrap`() {
        val html = prepareStyledPage("<pre>" + "word ".repeat(40) + "</pre>").html
        assertTrue(html.contains("word word"))
    }

    @Test fun `a wrapped line starts with the next word`() {
        // The only break opportunity in a run of spaces is its last one.
        assertEquals("<pre>main.cpp&nbsp;&nbsp;&nbsp; #include</pre>", prepareStyledPage("<pre>main.cpp    #include</pre>").html)
        assertEquals("<pre>a&nbsp;&nbsp; b</pre>", prepareStyledPage("<pre>a\tb</pre>").html)
        // Also when a tag (syntax highlighting) splits the run; spaces at the end of a line are dropped.
        assertEquals("<pre>a<b>&nbsp;&nbsp;&nbsp; b</b></pre>", prepareStyledPage("<pre>a <b>   b</b></pre>").html)
        assertEquals("<pre>a<br>b</pre>", prepareStyledPage("<pre>a  \nb  </pre>").html)
        assertEquals("<pre>if (a&nbsp; &lt; b)</pre>", prepareStyledPage("<pre>if (a  < b)</pre>").html)
        assertEquals("<pre>a&lt;&nbsp; b</pre>", prepareStyledPage("<pre>a<\tb</pre>").html)
        // Outside code a plain "<" stays as it was.
        assertEquals("<p>a < b</p>", prepareStyledPage("<p>a < b</p>").html)
    }

    @Test fun `css white-space pre and pre-line`() {
        assertEquals("a  b\nc", shownPage("<div style=\"white-space: pre-wrap\">a  b\nc</div>"))
        assertEquals("a b\nc", shownPage("<span class=\"x\">a  b\nc</span>", ".x { white-space: pre-line }"))
        assertEquals("a b c", shownPage("<pre style=\"white-space: normal\">a  b\nc</pre>"))
    }

    @Test fun `white-space of the page itself is ignored`() {
        val html = "<div>\n  <div>a</div>\n</div>"
        assertEquals(html, prepareStyledPage(html, ".card { white-space: pre-wrap }").html)
    }

    @Test fun `pages without a code block are unchanged`() {
        val html = "<div>a  \n  b</div>\t<code>x  y</code> <span style=\"color:red\"> c\n</span>"
        val page = prepareStyledPage(html)
        assertEquals(html, page.html.replace(Regex("""<wc[se]\d+/>"""), ""))
        assertNull(page.spans.values.firstNotNullOfOrNull { it.sizeEm })
    }

    @Test fun `code inside html size tags keeps the body text size`() {
        assertEquals(listOf(1f), sizes("<pre><small>x</small></pre>"))
        assertEquals(listOf(1f), sizes("<small><code>x</code></small>"))
        assertEquals(listOf(1f), sizes("<sup><span><code>x</code></span></sup>"))
        assertEquals(emptyList<Float>(), sizes("<small>x</small>"))
    }

    @Test fun `the indentation of the first line survives trimming`() {
        // CardText trims whitespace at the edges of a text block, no-break spaces included.
        val html = prepareStyledPage("<pre>    x\n  y</pre>").html
        assertTrue(html.startsWith("<pre>$INDENT_GUARD&nbsp;"))
        assertFalse(INDENT_GUARD.isWhitespace())
        assertEquals("    x\n  y", shown(html))
        // The editor writes indentation as no-break spaces.
        assertTrue(prepareStyledPage("<pre>&nbsp;&nbsp;return x;</pre>").html.startsWith("<pre>$INDENT_GUARD&nbsp;&nbsp;"))
        assertTrue(prepareStyledPage("<pre>&#160;x</pre>").html.startsWith("<pre>$INDENT_GUARD&#160;"))
        assertTrue(prepareStyledPage("<pre>\u00A0x</pre>").html.startsWith("<pre>$INDENT_GUARD\u00A0"))
        assertEquals("<p>&nbsp;x</p>", prepareStyledPage("<p>&nbsp;x</p>").html)
    }

    @Test fun `normal text inside a code block counts for tab stops`() {
        assertEquals("abc x", shownPage("<pre>a<span style=\"white-space:normal\">bc</span>\tx</pre>"))
        assertEquals("<   x", shownPage("<pre><span style=\"white-space:normal\">&lt;</span>\tx</pre>"))
        assertEquals("a b c   x", shownPage("<pre>a<span style=\"white-space:normal\"> b \n c</span>\tx</pre>"))
    }

    @Test fun `pre-line collapses tabs and spaces`() {
        assertEquals("a b\nc", shownPage("<div style=\"white-space:pre-line\">a\t\t b\nc</div>"))
        assertEquals("a b\nc", shownPage("<div style=\"white-space:pre-line\">a&#9; b&#10;c</div>"))
    }

    @Test fun `numeric whitespace references`() {
        assertEquals("a  b", shownPage("<pre>a&#32; b</pre>"))
        assertEquals("a   b", shownPage("<pre>a&#009;b</pre>"))
        assertEquals("a\nb", shownPage("<pre>a&#00010;b</pre>"))
        assertEquals("a\nb", shownPage("<pre>a&#13;&#10;b</pre>"))
        assertEquals("a\nb", shownPage("<pre>a&#x0A;b</pre>"))
    }

    @Test fun `an image inside a code block starts a new line`() {
        assertEquals("ab|ab  c", shownPage("<pre>ab\uE0100\uE011ab\tc</pre>"))
        val html = prepareStyledPage("x\uE0100\uE011<span style=\"white-space:pre-wrap\">    y</span>").html
        assertTrue(html, html.contains("\uE011<span style=\"white-space:pre-wrap\">$INDENT_GUARD&nbsp;"))
    }

    @Test fun `block edges keep the first line's indentation but not lines of indentation alone`() {
        val g = INDENT_GUARD
        assertEquals(0..3, visibleEdges("$g\u00A0 x\n"))
        assertEquals(3..3, visibleEdges("\n  x  "))
        // Indentation before an image, or of the template after the last line: nothing to show.
        assertNull(visibleEdges("\n$g\u00A0 \u00A0 "))
        assertEquals(5..7, visibleEdges("$g\u00A0 \n\n$g\u00A0x\n$g\u00A0 "))
        // Without code blocks, the edges are where they always were.
        assertEquals(2..4, visibleEdges("\u00A0 a b \n"))
    }
}
