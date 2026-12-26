package de.mcdax.wristcards

/**
 * Ruby (furigana): `<ruby>漢字<rt>かんじ</rt></ruby>`, which Anki's `{{furigana:Field}}` writes for `漢字[かんじ]`.
 *
 * Html.fromHtml does not know the tags and would put the reading behind the characters like normal text.
 * [extractRuby] takes the readings out before that and marks what they belong to; CardText turns the marks into
 * annotations, RubyText.kt draws the readings above. Plain Kotlin without Android classes, for the JVM tests.
 */

/** [html] without the readings; the text between the tags `wrsN` and `wreN` has the reading `readings[N]` (HTML). */
internal data class RubyPage(val html: String, val readings: List<String>)

private val RUBY_OPEN = Regex("""<ruby\b[^>]*>""", RegexOption.IGNORE_CASE)
private val RUBY_CLOSE = Regex("""</ruby\s*>""", RegexOption.IGNORE_CASE)
private val RUBY_PART = Regex("""<(/?)(rb|rt|rp|rtc)\b[^>]*>""", RegexOption.IGNORE_CASE)
private val ANY_TAG = Regex("<[^>]*>")
private val ENTITY = Regex("""&#?\w+;""")

/** Longer ones are explanations rather than readings and stay in the text, in parentheses. */
internal const val MAX_READING = 24

/**
 * Takes the readings out of every `<ruby>` element. An element is left alone if there is nothing to put a reading
 * above (no text, or something else than text: [isText] is false for a part with the placeholder of an image).
 */
internal fun extractRuby(html: String, isText: (String) -> Boolean = { true }): RubyPage {
    val readings = mutableListOf<String>()
    val out = StringBuilder()
    var pos = 0
    while (true) {
        var open = RUBY_OPEN.find(html, pos) ?: break
        val close = RUBY_CLOSE.find(html, open.range.last + 1) ?: break
        // Nested or not closed: the innermost one counts.
        while (true) {
            val inner = RUBY_OPEN.find(html, open.range.last + 1) ?: break
            if (inner.range.first > close.range.first) break
            open = inner
        }
        val content = html.substring(open.range.last + 1, close.range.first)
        out.append(html, pos, open.range.last + 1)
        out.append(if (isText(content)) markReadings(content, readings) else content)
        out.append(close.value)
        pos = close.range.last + 1
    }
    out.append(html, pos, html.length)
    return RubyPage(out.toString(), readings)
}

/** The content of one `<ruby>` without `<rt>` and `<rp>`; adds the readings to [readings]. End tags are optional. */
private fun markReadings(content: String, readings: MutableList<String>): String {
    val out = StringBuilder()
    val bases = mutableListOf<String>()
    val texts = mutableListOf<String>()

    fun put(base: String, reading: String) {
        val length = reading.replace(ANY_TAG, "").replace(ENTITY, "x").trim().length
        when {
            length == 0 -> out.append(base)
            base.isBlankHtml() -> out.append(base).append(reading)
            length > MAX_READING -> out.append(base).append(" (").append(reading).append(')')
            else -> {
                val id = readings.size
                readings += reading
                out.append("<wrs").append(id).append("/>").append(base).append("<wre").append(id).append("/>")
            }
        }
    }

    fun flush() {
        if (bases.size == texts.size) {
            // Also `<rb>東<rb>京<rt>とう<rt>きょう`: the first reading belongs to the first part, and so on.
            bases.indices.forEach { put(bases[it], texts[it]) }
        } else {
            put(bases.joinToString(""), texts.joinToString(""))
        }
        bases.clear()
        texts.clear()
    }

    var part = "rb"
    var pos = 0
    fun take(end: Int) {
        val text = content.substring(pos, end)
        when (part) {
            "rb" -> when {
                // Spaces and line breaks between the tags are no text of their own, but other tags must stay complete.
                text.isBlankHtml() -> if ('<' in text || (bases.isEmpty() && texts.isEmpty())) {
                    flush()
                    out.append(text)
                }
                else -> {
                    if (texts.isNotEmpty()) flush()
                    bases += text
                }
            }
            "rt" -> texts += text
            else -> Unit // rp: parentheses for browsers without ruby
        }
    }
    for (tag in RUBY_PART.findAll(content)) {
        take(tag.range.first)
        pos = tag.range.last + 1
        val name = tag.groupValues[2].lowercase()
        part = if (tag.groupValues[1].isEmpty() && name != "rtc") name else "rb"
    }
    take(content.length)
    flush()
    return out.toString()
}

private fun String.isBlankHtml(): Boolean = replace(ANY_TAG, "").replace("&nbsp;", " ").isBlank()

/** Collects where the marks of [extractRuby] ended up in the text, as Html.TagHandler reports them. */
internal class RubyOffsets {
    private val starts = mutableMapOf<Int, Int>()
    private val found = mutableListOf<Pair<Int, IntRange>>()

    /** Readings by id with the text range they stand above. */
    val ranges: List<Pair<Int, IntRange>> get() = found

    fun record(tag: String, offset: Int) {
        if (!tag.startsWith("wrs") && !tag.startsWith("wre")) return
        val id = tag.substring(3).toIntOrNull() ?: return
        if (tag[2] == 's') {
            starts[id] = offset
        } else {
            val start = starts.remove(id) ?: return
            if (start < offset) found += id to (start until offset)
        }
    }
}

/** Characters that belong to the one before them: small kana, the long vowel mark and ん. */
private const val NOT_FIRST = "ゃゅょぁぃぅぇぉっんャュョァィゥェォッンー"

/**
 * Where to cut [reading] if the text below it is broken into lines with [parts] characters each: every line gets its
 * share, together they are the whole reading. べんきょう above two lines becomes べん and きょう, not べんき and ょう.
 */
internal fun splitReading(reading: String, parts: List<Int>): List<IntRange> {
    val total = parts.sum().coerceAtLeast(1)
    var characters = 0
    var from = 0
    return parts.mapIndexed { index, part ->
        characters += part
        var to = if (index == parts.lastIndex) reading.length else (reading.length * characters + total / 2) / total
        while (to > from + 1 && to < reading.length && reading[to] in NOT_FIRST) to--
        if (to > from && to < reading.length && reading[to].isLowSurrogate()) to-- // never through an emoji
        (from until to.coerceAtLeast(from)).also { from = it.last + 1 }
    }
}
