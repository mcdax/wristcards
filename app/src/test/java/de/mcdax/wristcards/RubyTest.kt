package de.mcdax.wristcards

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.unit.em
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RubyTest {
    private fun check(html: String, want: String, vararg readings: String) {
        val page = extractRuby(html)
        assertEquals(want, page.html)
        assertEquals(readings.toList(), page.readings)
    }

    @Test fun `text without ruby stays the same`() = check("<b>漢字</b> [かんじ]", "<b>漢字</b> [かんじ]")

    @Test fun `what the furigana filter writes`() = check(
        "<ruby><rb>日本語</rb><rt>にほんご</rt></ruby>を<ruby><rb>勉強</rb><rt>べんきょう</rt></ruby>します",
        "<ruby><wrs0/>日本語<wre0/></ruby>を<ruby><wrs1/>勉強<wre1/></ruby>します",
        "にほんご", "べんきょう",
    )

    @Test fun `parentheses for browsers without ruby are dropped`() =
        check("<ruby>東京<rp>(</rp><rt>とうきょう</rt><rp>)</rp></ruby>", "<ruby><wrs0/>東京<wre0/></ruby>", "とうきょう")

    @Test fun `several parts in one element, end tags are optional`() {
        val want = "<ruby><wrs0/>漢<wre0/><wrs1/>字<wre1/></ruby>"
        check("<ruby>漢<rt>かん</rt>字<rt>じ</rt></ruby>", want, "かん", "じ")
        check("<ruby>漢<rt>かん<rb>字<rt>じ</ruby>", want, "かん", "じ")
        check("<ruby><rb>漢</rb>\n<rb>字</rb>\n<rt>かん</rt>\n<rt>じ</rt></ruby>", want, "かん", "じ")
        check("<RUBY CLASS=x>漢<RT>かん</RT></RUBY>", "<RUBY CLASS=x><wrs0/>漢<wre0/></RUBY>", "かん")
    }

    @Test fun `one reading for several parts stands above all of them`() =
        check("<ruby><rb>今</rb><rb>日</rb><rt>きょう</rt></ruby>", "<ruby><wrs0/>今日<wre0/></ruby>", "きょう")

    @Test fun `other tags stay complete`() {
        check(
            """<ruby><span class="cloze"><rb>漢字</rb><rt>かんじ</rt></span></ruby>""",
            """<ruby><span class="cloze"><wrs0/>漢字<wre0/></span></ruby>""", "かんじ",
        )
        check(
            """<ruby><b>漢字</b><rt><span class="cloze">かんじ</span></rt></ruby>""",
            """<ruby><wrs0/><b>漢字</b><wre0/></ruby>""", """<span class="cloze">かんじ</span>""",
        )
    }

    @Test fun `nothing is lost where there is no place above`() {
        check("<ruby>漢字<rt></rt></ruby>", "<ruby>漢字</ruby>")
        check("<ruby><rt>かんじ</rt></ruby>", "<ruby>かんじ</ruby>")
        check("<ruby>漢字<rt>かんじ", "<ruby>漢字<rt>かんじ")
        val long = "a reading that explains the word"
        check("<ruby>漢字<rt>$long</rt></ruby>", "<ruby>漢字 ($long)</ruby>")
        check("<ruby>漢<rt>&#x304B;&#x3093;&#x304B;&#x3093;</rt></ruby>", "<ruby><wrs0/>漢<wre0/></ruby>", "&#x304B;&#x3093;&#x304B;&#x3093;")
    }

    @Test fun `an element with an image is left alone`() {
        val html = "<ruby>IMAGE<rt>x</rt></ruby><ruby>漢<rt>かん</rt></ruby>"
        val page = extractRuby(html, isText = { "IMAGE" !in it })
        assertEquals("<ruby>IMAGE<rt>x</rt></ruby><ruby><wrs0/>漢<wre0/></ruby>", page.html)
        assertEquals(listOf("かん"), page.readings)
    }

    @Test fun `of nested elements the inner one counts`() = check(
        "<ruby><ruby>漢<rt>かん</rt></ruby><rt>x</rt></ruby>",
        "<ruby><ruby><wrs0/>漢<wre0/></ruby><rt>x</rt></ruby>", "かん",
    )

    @Test fun `ranges of the marks in the text`() {
        val offsets = RubyOffsets()
        offsets.record("b", 0)
        offsets.record("wrs0", 2)
        offsets.record("wre0", 5)
        offsets.record("wrs1", 6)
        offsets.record("wre1", 6)
        offsets.record("wre7", 9)
        assertEquals(listOf(0 to (2 until 5)), offsets.ranges)
    }

    @Test fun `a reading above a line break is divided without losing anything`() {
        fun cut(reading: String, vararg parts: Int) = splitReading(reading, parts.toList()).map { reading.substring(it) }
        assertEquals(listOf("べんきょう"), cut("べんきょう", 2))
        assertEquals(listOf("べん", "きょう"), cut("べんきょう", 1, 1))
        assertEquals(listOf("かん", "じ"), cut("かんじ", 1, 1))
        assertEquals(listOf("に", "ほんご"), cut("にほんご", 1, 2))
        assertEquals(listOf("い", ""), cut("い", 1, 1))
        assertEquals(listOf("", "😀"), cut("😀", 1, 1))
        for (reading in listOf("", "ん", "ょょょ", "abcdefghijkl")) for (parts in listOf(listOf(1, 1), listOf(1, 3), listOf(2, 1, 2))) {
            val pieces = cut(reading, *parts.toIntArray())
            assertEquals(parts.size, pieces.size)
            assertEquals(reading, pieces.joinToString(""))
        }
    }

    private fun ruby(text: String, at: IntRange, size: Float? = null): AnnotatedString {
        val b = AnnotatedString.Builder(text)
        b.addStringAnnotation(RUBY_TAG, "0", at.first, at.last + 1)
        if (size != null) b.addStyle(SpanStyle(fontSize = size.em), at.first, at.last + 1)
        return b.toAnnotatedString()
    }

    @Test fun `only lines with readings get higher, by the size of their text`() {
        val lines = ruby("漢字を\nkanji", 0..1).withLineStyles()
        assertEquals("漢字をkanji", lines.text)
        assertEquals(2, lines.paragraphStyles.size)
        val normal = lines.paragraphStyles[0].item.lineHeight
        assertTrue(normal.isEm && normal.value > 1.5f)
        assertFalse(lines.paragraphStyles[1].item.lineHeight.isEm)
        val large = ruby("漢字", 0..1, size = 1.4f).withLineStyles().paragraphStyles.single().item.lineHeight
        assertEquals(normal.value * 1.4f, large.value, 0.001f)
    }

    @Test fun `short cards with readings stay centered, lists do not`() {
        assertTrue(ruby("漢字", 0..1).withLineStyles().isShort())
        assertTrue(AnnotatedString("Lisbon").withLineStyles().isShort())
        assertFalse(ruby("漢字\nkanji", 0..1).withLineStyles().isShort())
        assertFalse(ruby("• 漢字", 2..3).withLineStyles().isShort())
        assertFalse(AnnotatedString("• one").withLineStyles().isShort())
        assertFalse(AnnotatedString("one\ntwo").withLineStyles().isShort())
        assertFalse(AnnotatedString("x".repeat(60)).withLineStyles().isShort())
    }
}
