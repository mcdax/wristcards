package de.mcdax.wristcards

import kotlin.math.pow
import kotlin.math.roundToLong

/**
 * Colors, font sizes and decorations from the card HTML and the note type's CSS.
 *
 * The watch renders cards on a black display, so dark colors from white-background templates cannot be
 * used unchanged. Instead of dropping them (they would fall back to the theme's off-white and lose their
 * meaning), they keep their hue and are lifted until they are readable on the effective background.
 *
 * Everything here is plain Kotlin without Android classes: [prepareStyledPage] rewrites the HTML with
 * empty boundary tags and returns the styles by marker id; CardText turns those into Compose spans after
 * Html.fromHtml. That keeps the rules testable in the JVM tests.
 */

/** Style of one marked range; null means "not set by this element". Colors are 0xAARRGGBB. */
internal data class CssTextStyle(
    val color: Long? = null,
    val background: Long? = null,
    val sizeEm: Float? = null,
    val bold: Boolean? = null,
    val italic: Boolean? = null,
    val underline: Boolean? = null,
    val strike: Boolean? = null,
)

/** [html] carries empty boundary tags, [spans] maps a marker id to its style. */
internal data class StyledPage(val html: String, val spans: Map<Int, CssTextStyle>)

/** A style range in final text coordinates; [priority] orders ranges that cover the same text. */
internal data class StyledApplication<T>(val range: IntRange, val value: T, val priority: Int)

/**
 * Outer ranges first, so a nested element overrides the colors, sizes and decorations it inherits.
 * For the same range, lower priorities come first: spans from `Html.fromHtml` (-1), then element styles.
 */
internal fun <T> orderStyleApplications(applications: List<StyledApplication<T>>): List<StyledApplication<T>> =
    applications.sortedWith(
        compareBy<StyledApplication<T>> { it.range.first }
            .thenByDescending { it.range.last }
            .thenBy { it.priority },
    )

/** Html.TagHandler reports the current length without inserting text that affects whitespace folding. */
internal class StyleOffsets(private val styles: Map<Int, CssTextStyle>) {
    private val starts = mutableMapOf<Int, Int>()
    private val ranges = mutableListOf<StyledApplication<CssTextStyle>>()

    fun record(tag: String, offset: Int) {
        if (!tag.startsWith("wcs") && !tag.startsWith("wce")) return
        val id = tag.substring(3).toIntOrNull() ?: return
        if (id !in styles) return
        if (tag[2] == 's') starts[id] = offset
        else add(id, starts.remove(id) ?: return, offset)
    }

    private fun add(id: Int, start: Int, end: Int) {
        if (start < end) ranges += StyledApplication(start until end, styles.getValue(id), id)
    }

    /** Only actually open elements continue across an image, audio or extra separator. */
    fun finishBlock(length: Int): List<StyledApplication<CssTextStyle>> {
        for (entry in starts.entries) {
            add(entry.key, entry.value, length)
            entry.setValue(0)
        }
        return ranges.toList().also { ranges.clear() }
    }
}

/**
 * Compose multiplies overlapping em spans. Emit one size and one foreground/background per run,
 * rechecking inherited and Android font colors whenever the background changes.
 */
internal fun resolveRuns(styles: List<StyledApplication<CssTextStyle>>): List<StyledApplication<CssTextStyle>> {
    val ordered = orderStyleApplications(styles)
    val boundaries = ordered.flatMap { listOf(it.range.first, it.range.last + 1) }.toSortedSet()
    val active = mutableListOf<StyledApplication<CssTextStyle>>()
    var next = 0
    return boundaries.zipWithNext().mapNotNull { (start, end) ->
        active.removeAll { it.range.last < start }
        while (next < ordered.size && ordered[next].range.first == start) active += ordered[next++]
        var color: Long? = null
        var background: Long? = null
        var size: Float? = null
        for (item in active) {
            color = item.value.color ?: color
            background = item.value.background ?: background
            size = item.value.sizeEm ?: size
        }
        if (color == null && background == null && size == null) return@mapNotNull null
        val foreground = when {
            background == null -> color?.let { adaptForeground(it, BLACK) }
            color == null -> defaultTextOn(background)
            else -> adaptForeground(color, background) ?: defaultTextOn(background)
        }
        StyledApplication(start until end, CssTextStyle(foreground, background, size), 0)
    }
}

/** True if two of [ranges] share a character. */
internal fun <T> anyOverlap(ranges: List<StyledApplication<T>>): Boolean =
    ranges.sortedBy { it.range.first }.zipWithNext().any { (a, b) -> b.range.first <= a.range.last }

/** Text without a color of its own on [background]: the theme's text color, or black on a light highlight. */
private fun defaultTextOn(background: Long): Long =
    if (contrastRatio(THEME_TEXT, background) >= contrastRatio(BLACK, background)) THEME_TEXT else BLACK

/**
 * The background to draw behind text, or null. Transparent backgrounds and the near-white "paper" of text pasted
 * from a web page (`background-color: rgb(255, 255, 255)`) are dropped; on the watch they would be white boxes.
 */
internal fun visibleBackground(color: Long, parent: Long = BLACK): Long? {
    if (alphaOf(color) == 0L) return null
    val opaque = compositeOver(color, parent)
    val channels = listOf(opaque shr 16, opaque shr 8, opaque).map { (it and 0xFF) / 255f }
    val chroma = channels.max() - channels.min()
    return if (colorLuminance(opaque) >= PAPER_LUMINANCE && chroma <= PAPER_CHROMA) null else opaque
}

// Bound per-side markup and span work on the watch. Further elements still keep their text.
private const val MAX_STYLES = 256

private const val BLACK = 0xFF000000L

/** The theme's text color (`Theme.text`). */
private const val THEME_TEXT = 0xFFE6E6E6L

/** Backgrounds at least this light and at most this colorful count as paper, not as a highlight. */
private const val PAPER_LUMINANCE = 0.7f
private const val PAPER_CHROMA = 0.12f
/** WCAG AA for normal text. */
private const val MIN_CONTRAST = 4.5f

/** CSS font sizes are relative to Anki's default of 20px. */
private const val BASE_FONT_PX = 20f

/** Below this relative luminance, an uncoloured text is the template's black body text. */
private const val NEAR_BLACK_LUMINANCE = 0.04f

/** Saturation below which a color counts as grey; greys keep their role as secondary text. */
private const val GREY_SATURATION = 0.15f

/** Elements whose background is shown. A page-wide `.card` background would turn the watch white. */
private val INLINE_BACKGROUND_TAGS = setOf(
    "a", "b", "big", "cite", "code", "del", "dfn", "em", "font", "i", "ins", "kbd", "mark",
    "q", "s", "samp", "small", "span", "strike", "strong", "sub", "sup", "tt", "u", "var",
)

private val STYLE_BLOCK = Regex("""<style\b[^>]*>([\s\S]*?)</style>""", RegexOption.IGNORE_CASE)
private val SCRIPT_BLOCK = Regex("""<script\b[^>]*>[\s\S]*?</script>""", RegexOption.IGNORE_CASE)

/** Contents of all `<style>` blocks in [html]. */
internal fun extractStyleBlocks(html: String): String =
    STYLE_BLOCK.findAll(html).joinToString("\n") { it.groupValues[1] }

/**
 * Adds style markers to [html] from [css] (the note type's CSS) and the inline `style` attributes,
 * and removes `<style>`/`<script>` blocks.
 */
internal fun prepareStyledPage(html: String, css: String = "", geography: Boolean = false): StyledPage {
    val rules = cachedRules(appendStyleBlocks(css, html))
    val clean = SCRIPT_BLOCK.replace(STYLE_BLOCK.replace(html, ""), "")
    val spans = LinkedHashMap<Int, CssTextStyle>()
    val out = StringBuilder(clean.length + 64)

    val htmlElement = CssElement("html", null, emptySet())
    val bodyElement = CssElement("body", null, setOf("card", "nightMode", "night_mode"))

    fun register(style: CssTextStyle?): Int? {
        if (style == null || style == CssTextStyle()) return null
        if (spans.size >= MAX_STYLES) return null
        val id = spans.size
        spans[id] = style
        return id
    }

    fun open(id: Int?) {
        if (id != null) out.append("<wcs").append(id).append("/>")
    }

    fun close(id: Int?) {
        if (id != null) out.append("<wce").append(id).append("/>")
    }

    // The page itself can carry colors (`.card { color: … }`); its background is always black.
    val htmlStyle = styleOf(htmlElement, emptyList(), rules, "", "", BLACK, 1f, geography).style
    val bodyStyle = styleOf(bodyElement, listOf(htmlElement), rules, "", "", BLACK, 1f, geography).style
    val htmlMarker = register(htmlStyle)
    val bodyMarker = register(bodyStyle)
    open(htmlMarker)
    open(bodyMarker)

    val stack = ArrayList<OpenElement>()

    fun ancestors(): List<CssElement> = buildList {
        add(htmlElement)
        add(bodyElement)
        stack.forEach { add(it.element) }
    }

    fun closeTo(index: Int) {
        while (stack.size > index) {
            val open = stack.removeAt(stack.lastIndex)
            close(open.marker)
        }
    }

    // Text inside <pre> (or white-space: pre…) keeps its line breaks and spaces through Html.fromHtml.
    val preserved = PreservedText(out)
    // Like a browser, drop the line break that directly follows <pre>.
    var afterPreStart = false

    fun text(start: Int, end: Int) {
        if (start >= end) return
        var from = start
        if (afterPreStart) {
            if (clean.startsWith("\r\n", from)) from += 2 else if (clean[from] == '\n' || clean[from] == '\r') from++
        }
        afterPreStart = false
        val mode = stack.lastOrNull()?.whiteSpace ?: WhiteSpace.NORMAL
        if (mode != WhiteSpace.NORMAL) preserved.append(clean, from, end, mode)
        else if (from < end) {
            preserved.flush()
            out.append(clean, from, end)
            preserved.followNormal(clean, from, end)
        }
    }

    var i = 0
    while (i < clean.length) {
        val lt = clean.indexOf('<', i)
        if (lt < 0) {
            text(i, clean.length)
            break
        }
        text(i, lt)
        afterPreStart = false
        if (clean.startsWith("<!--", lt)) {
            val end = clean.indexOf("-->", lt + 4).let { if (it < 0) clean.length else it + 3 }
            out.append(clean, lt, end)
            i = end
            continue
        }
        if (clean.startsWith("<!", lt) || clean.startsWith("<?", lt)) {
            val end = clean.indexOf('>', lt + 2).let { if (it < 0) clean.length else it + 1 }
            out.append(clean, lt, end)
            i = end
            continue
        }
        val endTag = if (clean.startsWith("</", lt)) END_TAG.matchAt(clean, lt) else null
        if (endTag != null) {
            val tag = endTag.groupValues[1].lowercase()
            if (tag in LINE_BREAKING_TAGS) preserved.newLine()
            val index = stack.indexOfLast { it.element.tag == tag }
            if (index >= 0) closeTo(index) else closeTo(stack.size) // unknown tag: only close what is open
            out.append(clean, lt, endTag.range.last + 1)
            i = endTag.range.last + 1
            continue
        }
        val startTag = START_TAG.matchAt(clean, lt)
        if (startTag == null) {
            // A plain "<" (e.g. a comparison in code) is text.
            text(lt, lt + 1)
            i = lt + 1
            continue
        }
        val tag = startTag.groupValues[1].lowercase()
        val attributes = startTag.groupValues[2]
        val selfClosing = attributes.trimEnd().endsWith("/")
        out.append(clean, lt, startTag.range.last + 1)
        i = startTag.range.last + 1
        if (tag in LINE_BREAKING_TAGS) preserved.newLine()
        if (selfClosing || tag in VOID_TAGS) continue
        val element = CssElement(tag, attribute(attributes, "id"), classes(attributes))
        val parent = stack.lastOrNull()
        val parentBackground = parent?.background ?: BLACK
        val parentSize = parent?.size ?: 1f
        val code = tag in CODE_TAGS || parent?.code == true
        // Html.fromHtml shrinks <small>, <sub> and <sup> on its own; code gets an explicit size against that.
        val htmlShrunk = tag in HTML_SHRINKING_TAGS || parent?.htmlShrunk == true
        val forceSize = code && (tag in HTML_SHRINKING_TAGS || (tag in CODE_TAGS && parent?.htmlShrunk == true))
        val fontColor = if (tag == "font") attribute(attributes, "color") else ""
        val (ownStyle, ownBackground, ownWhiteSpace) = styleOf(
            element, ancestors(), rules, attribute(attributes, "style"), fontColor, parentBackground, parentSize,
            geography, code, forceSize,
        )
        afterPreStart = tag == "pre"
        // The app draws cloze gaps itself (withClozeColors); the template's `.cloze` look does not apply.
        val cloze = "cloze" in element.classes
        val style = if (cloze) null else ownStyle
        val background = if (cloze) parentBackground else ownBackground
        val marker = register(style)
        open(marker)
        val whiteSpace = ownWhiteSpace ?: (if (tag == "pre") WhiteSpace.PRESERVE else parent?.whiteSpace)
        stack += OpenElement(
            element, marker, background, style?.sizeEm ?: parentSize, code, whiteSpace ?: WhiteSpace.NORMAL,
            htmlShrunk,
        )
    }
    closeTo(0)
    close(bodyMarker)
    close(htmlMarker)
    return StyledPage(out.toString(), spans)
}

/** Result of [styleOf]; [whiteSpace] is null when the element does not set it. */
private data class ElementStyle(val style: CssTextStyle?, val background: Long, val whiteSpace: WhiteSpace?)

/**
 * Effective style of [element] and the background of its content. [code]: the element is or lies inside
 * `<pre>`/`<code>`, whose text never gets smaller than the body text. [forceSize]: set the size even when it equals
 * the parent's, because Html.fromHtml shrinks this element (or an ancestor) by itself.
 */
private fun styleOf(
    element: CssElement,
    ancestors: List<CssElement>,
    rules: List<CssRule>,
    inlineStyle: String,
    fontColor: String,
    parentBackground: Long,
    parentSize: Float,
    geography: Boolean,
    code: Boolean = false,
    forceSize: Boolean = false,
): ElementStyle {
    val best = HashMap<String, Candidate>()

    fun consider(declaration: CssDeclaration, inline: Boolean, specificity: Int, order: Int) {
        val name = when (declaration.name) {
            "background", "background-color" -> "background"
            else -> declaration.name
        }
        if (name !in SUPPORTED_PROPERTIES) return
        val candidate = Candidate(declaration.value, declaration.important, inline, specificity, order)
        val old = best[name]
        if (old == null || candidate.beats(old)) best[name] = candidate
    }

    // <font color> is a presentational hint: weaker than every rule of the template, but it nests like CSS.
    if (fontColor.isNotEmpty()) {
        consider(CssDeclaration("color", fontColor, important = false), inline = false, specificity = 0, order = -1)
    }
    rules.forEach { rule ->
        val specificity = rule.selectors.filter { it.matches(element, ancestors) }.maxOfOrNull { it.specificity() }
        if (specificity != null) rule.declarations.forEach { consider(it, inline = false, specificity, rule.order) }
    }
    parseDeclarations(inlineStyle).forEach { consider(it, inline = true, specificity = 0, order = Int.MAX_VALUE) }

    var background = parentBackground
    var ownBackground: Long? = null
    if (element.tag in INLINE_BACKGROUND_TAGS) {
        val parsed = best["background"]?.value?.let { parseBackgroundColor(it) }
        val visible = parsed?.let { visibleBackground(it, parentBackground) }
        if (visible != null) {
            background = visible
            ownBackground = visible
        }
    }

    val page = element.tag == "html" || element.tag == "body" || "card" in element.classes
    val color = best["color"]?.value?.let { parseCssColor(it) }?.let { parsed ->
        // The page's text color suits the template's paper. The watch's theme color replaces it unless it is
        // already readable on black (a night-mode color); lifted grey body text would only dim the whole card.
        if (page) compositeOver(parsed, BLACK).takeIf { contrastRatio(it, BLACK) >= MIN_CONTRAST }
        else adaptForeground(parsed, background)
    }
    // The watch owns the base size. Keep the existing Ultimate Geography layout (formerly <small>).
    val size = when {
        page -> 1f
        geography && ("type" in element.classes || "info" in element.classes) -> 0.8f
        geography && "value" in element.classes -> 1f
        else -> best["font-size"]?.value?.let { parseFontSize(it, parentSize) }
    }.let { if (code && !page) maxOf(CODE_MIN_SIZE, it ?: parentSize) else it }
        ?.takeUnless { it == parentSize && !forceSize }
    val bold = best["font-weight"]?.value?.let { parseBold(it) }
    val italic = best["font-style"]?.value?.let { parseItalic(it) }
    val decoration = best["text-decoration"]?.value?.let { parseDecoration(it) }

    val style = CssTextStyle(
        color = color,
        background = ownBackground,
        sizeEm = size,
        bold = bold,
        italic = italic,
        underline = decoration?.underline,
        strike = decoration?.strike,
    )
    // The page's own white-space would turn the template's indentation into visible lines; only elements count.
    val whiteSpace = if (page) null else best["white-space"]?.value?.let { parseWhiteSpace(it) }
    return ElementStyle(if (style == CssTextStyle()) null else style, background, whiteSpace)
}

/** How an element treats spaces and line breaks of its text (CSS `white-space`). */
internal enum class WhiteSpace {
    /** Spaces and line breaks collapse (normal, nowrap). */
    NORMAL,

    /** Line breaks stay, spaces collapse (pre-line). */
    LINES,

    /** Spaces, tabs and line breaks stay (pre, pre-wrap, break-spaces). Long lines still wrap on the watch. */
    PRESERVE,
}

private fun parseWhiteSpace(value: String): WhiteSpace? = when (value.trim().lowercase()) {
    "normal", "nowrap" -> WhiteSpace.NORMAL
    "pre-line" -> WhiteSpace.LINES
    "pre", "pre-wrap", "break-spaces" -> WhiteSpace.PRESERVE
    else -> null
}

/** Code is shown at least at the body text size: a small code font is hard to read on a watch. */
private const val CODE_MIN_SIZE = 1f

/** Columns per tab stop; narrower than a browser's 8 to fit the watch, alignment stays the same. */
private const val TAB_SIZE = 4

private val CODE_TAGS = setOf("pre", "code")
private val HTML_SHRINKING_TAGS = setOf("small", "sub", "sup")

/** Tags after which preserved text starts a new line (for tab stops and leading spaces). */
private val LINE_BREAKING_TAGS = setOf(
    "br", "div", "p", "pre", "li", "ul", "ol", "tr", "table", "blockquote", "hr",
    "h1", "h2", "h3", "h4", "h5", "h6",
)

private val ENTITY = Regex("""&(#[0-9]{1,7}|#[xX][0-9a-fA-F]{1,6}|[a-zA-Z][a-zA-Z0-9]{1,31});""")

/** Code point of a numeric or whitespace character reference, null for other named references. */
private fun entityCodePoint(name: String): Int? = when {
    name.startsWith("#x") || name.startsWith("#X") -> name.substring(2).toIntOrNull(16)
    name.startsWith("#") -> name.substring(1).toIntOrNull()
    name == "Tab" -> 9
    name == "NewLine" -> 10
    name == "nbsp" -> 0xA0
    else -> null
}

/** Special blocks (images, audio) are marked as U+E010 index U+E011 in the text; see CardText. */
private const val BLOCK_MARKER_START = '\uE010'
private const val BLOCK_MARKER_END = '\uE011'

/**
 * Zero-width character before the indentation of a preserved line. CardText trims whitespace (including
 * no-break spaces) at the edges of a text block; this keeps the first line's indentation.
 */
internal const val INDENT_GUARD = '\u2060'

/**
 * Writes text that keeps its whitespace in a form Html.fromHtml does not collapse: line breaks become `<br>`,
 * tabs become spaces up to the next tab stop, and a run of spaces becomes `&nbsp;`s followed by one normal space.
 * Long lines can still wrap at that last space, so a wrapped line starts with the next word, not with spaces.
 * Indentation at the start of a line is all `&nbsp;`s.
 * [column] and [lastWasSpace] follow the text as Html.fromHtml will show it, across tags and modes.
 */
internal class PreservedText(private val out: StringBuilder) {
    private var column = 0
    private var lastWasSpace = false
    // Spaces not yet written, so a run can end in a normal space. They are written right before the next visible
    // text, even across inline tags (syntax highlighting), and dropped at the end of a line.
    private var pending = 0
    private var pendingAtLineStart = false

    fun newLine() {
        column = 0
        lastWasSpace = false
        pending = 0
    }

    /** Text with normal whitespace: only follows what Html.fromHtml will make of it. */
    fun followNormal(text: CharSequence, start: Int, end: Int) {
        var i = start
        while (i < end) {
            val c = text[i]
            if (c == BLOCK_MARKER_START) {
                // An image or audio ends the line, as in append.
                i = ((i until end).firstOrNull { text[it] == BLOCK_MARKER_END } ?: (end - 1)) + 1
                newLine()
                continue
            }
            if (c in '\uE000'..'\uF8FF') {
                i++
                continue
            }
            val entity = if (c == '&') ENTITY.matchAt(text, i)?.takeIf { it.range.last < end } else null
            val code = entity?.groupValues?.get(1)?.let { entityCodePoint(it) } ?: c.code
            if (code == ' '.code || code == '\n'.code || code == '\r'.code || code == '\t'.code) {
                if (column > 0 && !lastWasSpace) {
                    column++
                    lastWasSpace = true
                }
            } else if (!c.isLowSurrogate()) {
                column++
                lastWasSpace = false
            }
            i = (entity?.range?.last ?: i) + 1
        }
    }

    fun append(text: CharSequence, start: Int, end: Int, mode: WhiteSpace) {
        var i = start
        while (i < end) {
            val c = text[i]
            when {
                c == '\r' -> {
                    if (i + 1 < end && text[i + 1] == '\n') i++
                    lineBreak()
                }
                c == '\n' -> lineBreak()
                c == '\t' -> if (mode == WhiteSpace.LINES) collapsibleSpace() else tab()
                c == ' ' -> if (mode == WhiteSpace.LINES) collapsibleSpace() else space()
                c == '&' -> {
                    val entity = ENTITY.matchAt(text, i)?.takeIf { it.range.last < end }
                    when (entity?.groupValues?.get(1)?.let { entityCodePoint(it) }) {
                        null -> visible(entity?.value ?: "&")
                        9 -> if (mode == WhiteSpace.LINES) collapsibleSpace() else tab()
                        10 -> lineBreak()
                        13 -> Unit // A carriage return reference shows nothing; a line break follows it.
                        32 -> if (mode == WhiteSpace.LINES) collapsibleSpace() else space()
                        0xA0 -> noBreakSpace(entity.value)
                        else -> visible(entity.value)
                    }
                    if (entity != null) i = entity.range.last
                }
                c == BLOCK_MARKER_START -> {
                    // An image or audio becomes a block of its own; the text after it starts a new line.
                    flush()
                    val close = (i until end).firstOrNull { text[it] == BLOCK_MARKER_END } ?: (end - 1)
                    out.append(text, i, close + 1)
                    newLine()
                    i = close
                }
                // Cloze markers and other private-use characters take no column.
                c in '\uE000'..'\uF8FF' -> {
                    flush()
                    out.append(c)
                }
                c == '\u00A0' -> noBreakSpace(c.toString())
                // A plain "<" (no tag): escaped, so the HTML parser cannot take it with the following spaces as a tag.
                c == '<' -> visible("&lt;")
                c.isHighSurrogate() && i + 1 < end && text[i + 1].isLowSurrogate() -> {
                    visible(text.substring(i, i + 2))
                    i++
                }
                else -> visible(c.toString())
            }
            i++
        }
    }

    private fun lineBreak() {
        out.append("<br>")
        newLine()
    }

    private fun tab() {
        repeat(TAB_SIZE - column % TAB_SIZE) { space() }
    }

    private fun space() {
        if (pending == 0) pendingAtLineStart = column == 0
        pending++
        column++
    }

    fun flush() {
        if (pending == 0) return
        when {
            pendingAtLineStart -> {
                out.append(INDENT_GUARD)
                repeat(pending) { out.append("&nbsp;") }
                lastWasSpace = false
            }
            // Html.fromHtml would drop a normal space right after another one.
            lastWasSpace -> {
                repeat(pending) { out.append("&nbsp;") }
                lastWasSpace = false
            }
            else -> {
                repeat(pending - 1) { out.append("&nbsp;") }
                out.append(' ')
                lastWasSpace = true
            }
        }
        pending = 0
    }

    /** pre-line: spaces and tabs collapse like normal text; Html.fromHtml does that for a plain space. */
    private fun collapsibleSpace() {
        flush()
        out.append(' ')
        if (column > 0 && !lastWasSpace) {
            column++
            lastWasSpace = true
        }
    }

    /** A no-break space written by the editor; at the start of a line it is indentation, too. */
    private fun noBreakSpace(text: String) {
        if (column == 0 && pending == 0) out.append(INDENT_GUARD)
        visible(text)
    }

    private fun visible(text: String) {
        flush()
        out.append(text)
        column++
        lastWasSpace = false
    }
}

// --- CSS colors ---

/** A CSS color (`#RGB`, `#RGBA`, `#RRGGBB`, `#RRGGBBAA`, rgb(), hsl(), names) as 0xAARRGGBB. */
internal fun parseCssColor(raw: String): Long? {
    val value = raw.trim()
    if (value.isEmpty()) return null
    val lower = value.lowercase()
    return when {
        lower == "transparent" -> 0x00000000L
        lower == "currentcolor" -> null
        lower.startsWith("#") -> parseHexColor(lower)
        lower.startsWith("rgb(") || lower.startsWith("rgba(") -> parseFunctionColor(lower, hsl = false)
        lower.startsWith("hsl(") || lower.startsWith("hsla(") -> parseFunctionColor(lower, hsl = true)
        else -> CSS_COLOR_NAMES[lower]
    }
}

private fun parseHexColor(value: String): Long? {
    val hex = value.substring(1)
    if (hex.isEmpty() || hex.any { it.digitToIntOrNull(16) == null }) return null
    val full = when (hex.length) {
        3 -> hex.map { "$it$it" }.joinToString("") + "ff"
        4 -> hex.map { "$it$it" }.joinToString("")
        6 -> hex + "ff"
        8 -> hex
        else -> return null
    }
    val number = full.toLongOrNull(16) ?: return null
    return argbFromRgba(number)
}

/** rgb()/hsl() arguments with commas or spaces; alpha as a fourth value or after "/". */
private fun parseFunctionColor(value: String, hsl: Boolean): Long? {
    val inner = value.substringAfter('(').substringBeforeLast(')')
    val parts = inner.replace('/', ' ').replace(',', ' ').trim().split(Regex("\\s+"))
    if (parts.size !in 3..4) return null
    val alpha = if (parts.size == 4) {
        alphaComponent(parts[3]) ?: return null
    } else {
        255L
    }
    return if (hsl) {
        val hue = parts[0].removeSuffix("deg").toFloatOrNull() ?: return null
        val saturation = percentageOrNumber(parts[1]) ?: return null
        val lightness = percentageOrNumber(parts[2]) ?: return null
        val (r, g, b) = hslToRgb((((hue % 360f) + 360f) % 360f), saturation, lightness)
        color(r, g, b, alpha)
    } else {
        val r = channel(parts[0]) ?: return null
        val g = channel(parts[1]) ?: return null
        val b = channel(parts[2]) ?: return null
        argb(alpha, r, g, b)
    }
}

private fun channel(value: String): Long? {
    val number = value.removeSuffix("%").toFloatOrNull() ?: return null
    val channelValue = if (value.endsWith("%")) number / 100f * 255f else number
    return channelValue.roundToLong().coerceIn(0, 255)
}

private fun percentageOrNumber(value: String): Float? {
    val number = value.removeSuffix("%").toFloatOrNull() ?: return null
    return if (value.endsWith("%")) number / 100f else number
}

private fun alphaComponent(value: String): Long? {
    val alpha = percentageOrNumber(value) ?: return null
    return (alpha.coerceIn(0f, 1f) * 255f).roundToLong()
}

private fun color(r: Float, g: Float, b: Float, alpha: Long): Long = argb(
    alpha,
    (r.coerceIn(0f, 1f) * 255f).roundToLong(),
    (g.coerceIn(0f, 1f) * 255f).roundToLong(),
    (b.coerceIn(0f, 1f) * 255f).roundToLong(),
)

private fun argb(alpha: Long, red: Long, green: Long, blue: Long): Long =
    ((alpha and 0xFF) shl 24) or ((red and 0xFF) shl 16) or ((green and 0xFF) shl 8) or (blue and 0xFF)

private fun argbFromRgba(rgba: Long): Long {
    val red = (rgba shr 24) and 0xFF
    val green = (rgba shr 16) and 0xFF
    val blue = (rgba shr 8) and 0xFF
    val alpha = rgba and 0xFF
    return argb(alpha, red, green, blue)
}

private fun alphaOf(color: Long): Long = (color ushr 24) and 0xFF

/** Font sizes as multiples of the body text: px relative to Anki's 20px, clamped for the watch. */
internal fun parseFontSize(raw: String, parent: Float = 1f): Float? {
    val match = FONT_SIZE.find(raw.trim().lowercase()) ?: return null
    val number = match.groupValues[1].toFloatOrNull() ?: return null
    val em = when (match.groupValues[2]) {
        "px" -> number / BASE_FONT_PX
        "pt" -> number * (96f / 72f) / BASE_FONT_PX
        "em" -> number * parent
        "rem", "" -> number
        "%" -> number * parent / 100f
        else -> return null
    }
    return em.coerceIn(0.75f, 1.4f)
}

// --- Readability on the watch's black display ---

/** sRGB relative luminance (0 = black, 1 = white). */
internal fun colorLuminance(color: Long): Float {
    fun linear(channel: Long): Float {
        val value = (channel and 0xFF) / 255f
        return if (value <= 0.04045f) value / 12.92f else ((value + 0.055f) / 1.055f).pow(2.4f)
    }
    return 0.2126f * linear(color shr 16) + 0.7152f * linear(color shr 8) + 0.0722f * linear(color)
}

internal fun contrastRatio(first: Long, second: Long): Float {
    val a = colorLuminance(first)
    val b = colorLuminance(second)
    return (maxOf(a, b) + 0.05f) / (minOf(a, b) + 0.05f)
}

/** [color] over [background], opaque. */
internal fun compositeOver(color: Long, background: Long): Long {
    val alpha = alphaOf(color) / 255f
    if (alpha >= 1f) return color
    fun blend(front: Long, back: Long) = (front * alpha + back * (1f - alpha)).roundToLong()
    return argb(
        255,
        blend((color shr 16) and 0xFF, (background shr 16) and 0xFF),
        blend((color shr 8) and 0xFF, (background shr 8) and 0xFF),
        blend(color and 0xFF, background and 0xFF),
    )
}

/**
 * A text color that can be read on [background]: black template text becomes the theme's text color,
 * muted greys stay secondary, and colored text keeps its hue with more lightness on black.
 * Returns null when the caller should use its own default text color.
 */
internal fun adaptForeground(color: Long, background: Long): Long? {
    val backgroundOpaque = compositeOver(background, BLACK)
    val foreground = compositeOver(color, backgroundOpaque)
    if (contrastRatio(foreground, backgroundOpaque) >= MIN_CONTRAST) return foreground
    val hsl = rgbToHsl(foreground)
    val dark = contrastRatio(0xFFFFFFFFL, backgroundOpaque) >= MIN_CONTRAST
    if (dark && hsl.saturation < GREY_SATURATION && colorLuminance(foreground) < NEAR_BLACK_LUMINANCE) return null
    return adjustLightness(hsl, backgroundOpaque, raise = dark)
}

private fun adjustLightness(hsl: Hsl, background: Long, raise: Boolean): Long? {
    fun contrastAt(lightness: Float): Float = contrastRatio(hslToLong(hsl.hue, hsl.saturation, lightness), background)
    if (raise) {
        if (contrastAt(1f) < MIN_CONTRAST) return null
        var low = hsl.lightness
        var high = 1f
        repeat(24) {
            val middle = (low + high) / 2f
            if (contrastAt(middle) >= MIN_CONTRAST) high = middle else low = middle
        }
        return hslToLong(hsl.hue, hsl.saturation, high)
    }
    if (contrastAt(0f) < MIN_CONTRAST) return null
    var low = 0f
    var high = hsl.lightness
    repeat(24) {
        val middle = (low + high) / 2f
        if (contrastAt(middle) >= MIN_CONTRAST) low = middle else high = middle
    }
    return hslToLong(hsl.hue, hsl.saturation, low)
}

private fun hslToLong(hue: Float, saturation: Float, lightness: Float): Long {
    val (r, g, b) = hslToRgb(hue, saturation, lightness)
    return color(r, g, b, 255)
}

private data class Hsl(val hue: Float, val saturation: Float, val lightness: Float)

private fun rgbToHsl(color: Long): Hsl {
    val r = ((color shr 16) and 0xFF) / 255f
    val g = ((color shr 8) and 0xFF) / 255f
    val b = (color and 0xFF) / 255f
    val max = maxOf(r, g, b)
    val min = minOf(r, g, b)
    val lightness = (max + min) / 2f
    if (max == min) return Hsl(0f, 0f, lightness)
    val delta = max - min
    val saturation = if (lightness > 0.5f) delta / (2f - max - min) else delta / (max + min)
    val hue = when (max) {
        r -> 60f * ((g - b) / delta).let { if (it < 0) it + 6f else it }
        g -> 60f * ((b - r) / delta + 2f)
        else -> 60f * ((r - g) / delta + 4f)
    }
    return Hsl(hue, saturation, lightness)
}

private fun hslToRgb(hue: Float, saturation: Float, lightness: Float): Triple<Float, Float, Float> {
    if (saturation == 0f) return Triple(lightness, lightness, lightness)
    val q = if (lightness < 0.5f) lightness * (1f + saturation) else lightness + saturation - lightness * saturation
    val p = 2f * lightness - q
    fun channel(t: Float): Float {
        val value = when {
            t < 0f -> t + 1f
            t > 1f -> t - 1f
            else -> t
        }
        return when {
            value < 1f / 6f -> p + (q - p) * 6f * value
            value < 1f / 2f -> q
            value < 2f / 3f -> p + (q - p) * (2f / 3f - value) * 6f
            else -> p
        }
    }
    val h = hue / 360f
    return Triple(channel(h + 1f / 3f), channel(h), channel(h - 1f / 3f))
}

// --- CSS rules ---

internal data class CssElement(val tag: String, val id: String?, val classes: Set<String>)

private data class OpenElement(
    val element: CssElement,
    val marker: Int?,
    val background: Long,
    val size: Float,
    val code: Boolean,
    val whiteSpace: WhiteSpace,
    val htmlShrunk: Boolean,
)

private data class CssCompound(val tag: String?, val id: String?, val classes: Set<String>) {
    fun matches(element: CssElement): Boolean =
        (tag == null || tag == element.tag) && (id == null || id == element.id) && element.classes.containsAll(classes)

    fun specificity(): Int = (if (id != null) 100 else 0) + classes.size * 10 + if (tag != null) 1 else 0
}

private data class CssSelector(val compounds: List<CssCompound>, val combinators: List<Char>) {
    fun specificity(): Int = compounds.sumOf { it.specificity() }

    /** Right to left; [ancestors] runs from the outermost to the direct parent. */
    fun matches(element: CssElement, ancestors: List<CssElement>): Boolean {
        if (compounds.isEmpty() || !compounds.last().matches(element)) return false
        if (compounds.size == 1) return true
        var ancestor = ancestors.lastIndex
        for (index in compounds.lastIndex - 1 downTo 0) {
            if (combinators[index] == '>') {
                if (ancestor < 0 || !compounds[index].matches(ancestors[ancestor])) return false
                ancestor--
            } else {
                var found = false
                while (ancestor >= 0) {
                    val candidate = ancestors[ancestor]
                    ancestor--
                    if (compounds[index].matches(candidate)) {
                        found = true
                        break
                    }
                }
                if (!found) return false
            }
        }
        return true
    }
}

private data class CssDeclaration(val name: String, val value: String, val important: Boolean)

private class CssRule(val selectors: List<CssSelector>, val declarations: List<CssDeclaration>, val order: Int)

private data class Candidate(
    val value: String,
    val important: Boolean,
    val inline: Boolean,
    val specificity: Int,
    val order: Int,
) {
    fun beats(other: Candidate): Boolean = when {
        important != other.important -> important
        inline != other.inline -> inline
        specificity != other.specificity -> specificity > other.specificity
        else -> order >= other.order
    }
}

private val SUPPORTED_PROPERTIES = setOf(
    "color", "background", "font-size", "font-weight", "font-style", "text-decoration", "white-space",
)

internal fun appendStyleBlocks(css: String, html: String): String {
    val blocks = extractStyleBlocks(html)
    return if (blocks.isEmpty()) css else css + "\n" + blocks
}

// A note type is shared by many cards, sides and hints. Keep only a few recent sheets.
private val ruleCache = LinkedHashMap<String, List<CssRule>>(8, 0.75f, true)
private fun cachedRules(css: String): List<CssRule> = synchronized(ruleCache) {
    ruleCache.getOrPut(css) { parseCss(css) }.also {
        if (ruleCache.size > 8) ruleCache.remove(ruleCache.keys.first())
    }
}

private val LIGHT_SCHEME = Regex("""prefers-color-scheme\s*:\s*light\b""")

private fun parseCss(css: String): List<CssRule> {
    val rules = mutableListOf<CssRule>()
    var order = 0
    fun parse(text: String) {
        var index = 0
        while (index < text.length) {
            val open = text.indexOf('{', index)
            if (open < 0) return
            val prelude = text.substring(index, open).trim()
            val close = matchingBrace(text, open)
            if (close < 0) return
            val body = text.substring(open + 1, close)
            when {
                prelude.startsWith("@media", ignoreCase = true) -> {
                    val condition = prelude.drop(6).lowercase()
                    // The watch is always dark; only the light-scheme rules must not apply.
                    if (!LIGHT_SCHEME.containsMatchIn(condition)) parse(body)
                }
                prelude.startsWith("@") -> Unit
                else -> {
                    val selectors = prelude.split(',').mapNotNull { parseSelector(it.trim()) }
                    if (selectors.isNotEmpty()) {
                        rules += CssRule(selectors, parseDeclarations(body), order++)
                    }
                }
            }
            index = close + 1
        }
    }
    parse(css.replace(Regex("/\\*[\\s\\S]*?\\*/"), ""))
    return rules
}

private fun matchingBrace(text: String, open: Int): Int {
    var depth = 0
    for (index in open until text.length) {
        when (text[index]) {
            '{' -> depth++
            '}' -> {
                depth--
                if (depth == 0) return index
            }
        }
    }
    return -1
}

private fun parseSelector(text: String): CssSelector? {
    if (text.isEmpty()) return null
    // Pseudo classes, attribute selectors and sibling combinators are more than a card needs.
    if (text.any { it == ':' || it == '[' || it == '+' || it == '~' }) return null
    val tokens = text.replace(">", " > ").trim().split(Regex("\\s+"))
    val compounds = mutableListOf<CssCompound>()
    val combinators = mutableListOf<Char>()
    var expectCompound = true
    for (token in tokens) {
        if (token == ">") {
            if (expectCompound) return null
            combinators += '>'
            expectCompound = true
            continue
        }
        if (!expectCompound) combinators += ' '
        compounds += parseCompound(token) ?: return null
        expectCompound = false
    }
    if (expectCompound || compounds.isEmpty()) return null
    return CssSelector(compounds, combinators)
}

private fun parseCompound(text: String): CssCompound? {
    if (text == "*") return CssCompound(null, null, emptySet())
    var tag: String? = null
    var id: String? = null
    val classes = LinkedHashSet<String>()
    var index = 0
    if (text[index] == '*') {
        index++
    } else if (text[index].isLetter()) {
        val end = text.indexOfFirst { it == '.' || it == '#' }.let { if (it < 0) text.length else it }
        tag = text.substring(0, end).lowercase()
        index = end
    }
    while (index < text.length) {
        val prefix = text[index]
        if (prefix != '.' && prefix != '#') return null
        val end = (index + 1 until text.length).firstOrNull { text[it] == '.' || text[it] == '#' } ?: text.length
        val name = text.substring(index + 1, end)
        if (name.isEmpty()) return null
        if (prefix == '#') id = name else classes += name
        index = end
    }
    if (tag == null && id == null && classes.isEmpty()) return null
    return CssCompound(tag, id, classes)
}

private fun parseDeclarations(text: String): List<CssDeclaration> = text.split(';').mapNotNull { part ->
    val colon = part.indexOf(':')
    if (colon <= 0) return@mapNotNull null
    val name = part.substring(0, colon).trim().lowercase()
    var value = part.substring(colon + 1).trim()
    if (name.isEmpty() || value.isEmpty()) return@mapNotNull null
    var important = false
    if (value.endsWith("!important", ignoreCase = true)) {
        important = true
        value = value.dropLast("!important".length).trim()
    }
    CssDeclaration(name, value, important)
}

private fun parseBold(value: String): Boolean? {
    val lower = value.trim().lowercase()
    return when {
        lower.startsWith("bold") -> true
        lower == "normal" || lower == "lighter" -> false
        else -> lower.toIntOrNull()?.let { it >= 600 }
    }
}

private fun parseItalic(value: String): Boolean? = when (value.trim().lowercase()) {
    "italic", "oblique" -> true
    "normal" -> false
    else -> null
}

private data class Decoration(val underline: Boolean?, val strike: Boolean?)

private fun parseDecoration(value: String): Decoration {
    val lower = value.lowercase()
    if (lower.contains("none")) return Decoration(false, false)
    return Decoration(
        underline = if (lower.contains("underline")) true else null,
        strike = if (lower.contains("line-through")) true else null,
    )
}

private fun parseBackgroundColor(value: String): Long? {
    parseCssColor(value)?.let { return it }
    // Shorthand like "url(...) #fff": use the first token that is a color.
    return value.split(Regex("\\s+")).firstNotNullOfOrNull { parseCssColor(it) }
}

// --- Attributes and tags ---

private val START_TAG = Regex("""<([a-zA-Z][\w:.-]*)((?:"[^"]*"|'[^']*'|[^>"'])*)>""")
private val END_TAG = Regex("""</\s*([a-zA-Z][\w:.-]*)\s*>""")
private val ATTRIBUTE = Regex("""([\w:.-]+)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")
private val FONT_SIZE = Regex("""^(-?\d*\.?\d+)\s*(px|pt|em|rem|%)?$""")

private val VOID_TAGS = setOf(
    "area", "base", "br", "col", "embed", "hr", "img", "input", "link", "meta",
    "param", "source", "track", "wbr",
)

private fun attribute(attributes: String, name: String): String =
    ATTRIBUTE.findAll(attributes).firstOrNull { it.groupValues[1].equals(name, ignoreCase = true) }
        ?.let { it.groupValues[2].ifEmpty { it.groupValues[3].ifEmpty { it.groupValues[4] } } }
        .orEmpty()

private fun classes(attributes: String): Set<String> =
    attribute(attributes, "class").split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()

// --- CSS color names (CSS Color Module Level 4) ---

private val CSS_COLOR_NAMES: Map<String, Long> = mapOf(
    "aliceblue" to 0xFFF0F8FFL, "antiquewhite" to 0xFFFAEBD7L, "aqua" to 0xFF00FFFFL,
    "aquamarine" to 0xFF7FFFD4L, "azure" to 0xFFF0FFFFL, "beige" to 0xFFF5F5DCL,
    "bisque" to 0xFFFFE4C4L, "black" to 0xFF000000L, "blanchedalmond" to 0xFFFFEBCDL,
    "blue" to 0xFF0000FFL, "blueviolet" to 0xFF8A2BE2L, "brown" to 0xFFA52A2AL,
    "burlywood" to 0xFFDEB887L, "cadetblue" to 0xFF5F9EA0L, "chartreuse" to 0xFF7FFF00L,
    "chocolate" to 0xFFD2691EL, "coral" to 0xFFFF7F50L, "cornflowerblue" to 0xFF6495EDL,
    "cornsilk" to 0xFFFFF8DCL, "crimson" to 0xFFDC143CL, "cyan" to 0xFF00FFFFL,
    "darkblue" to 0xFF00008BL, "darkcyan" to 0xFF008B8BL, "darkgoldenrod" to 0xFFB8860BL,
    "darkgray" to 0xFFA9A9A9L, "darkgreen" to 0xFF006400L, "darkgrey" to 0xFFA9A9A9L,
    "darkkhaki" to 0xFFBDB76BL, "darkmagenta" to 0xFF8B008BL, "darkolivegreen" to 0xFF556B2FL,
    "darkorange" to 0xFFFF8C00L, "darkorchid" to 0xFF9932CCL, "darkred" to 0xFF8B0000L,
    "darksalmon" to 0xFFE9967AL, "darkseagreen" to 0xFF8FBC8FL, "darkslateblue" to 0xFF483D8BL,
    "darkslategray" to 0xFF2F4F4FL, "darkslategrey" to 0xFF2F4F4FL, "darkturquoise" to 0xFF00CED1L,
    "darkviolet" to 0xFF9400D3L, "deeppink" to 0xFFFF1493L, "deepskyblue" to 0xFF00BFFFL,
    "dimgray" to 0xFF696969L, "dimgrey" to 0xFF696969L, "dodgerblue" to 0xFF1E90FFL,
    "firebrick" to 0xFFB22222L, "floralwhite" to 0xFFFFFAF0L, "forestgreen" to 0xFF228B22L,
    "fuchsia" to 0xFFFF00FFL, "gainsboro" to 0xFFDCDCDCL, "ghostwhite" to 0xFFF8F8FFL,
    "gold" to 0xFFFFD700L, "goldenrod" to 0xFFDAA520L, "gray" to 0xFF808080L,
    "green" to 0xFF008000L, "greenyellow" to 0xFFADFF2FL, "grey" to 0xFF808080L,
    "honeydew" to 0xFFF0FFF0L, "hotpink" to 0xFFFF69B4L, "indianred" to 0xFFCD5C5CL,
    "indigo" to 0xFF4B0082L, "ivory" to 0xFFFFFFF0L, "khaki" to 0xFFF0E68CL,
    "lavender" to 0xFFE6E6FAL, "lavenderblush" to 0xFFFFF0F5L, "lawngreen" to 0xFF7CFC00L,
    "lemonchiffon" to 0xFFFFFACDL, "lightblue" to 0xFFADD8E6L, "lightcoral" to 0xFFF08080L,
    "lightcyan" to 0xFFE0FFFFL, "lightgoldenrodyellow" to 0xFFFAFAD2L, "lightgray" to 0xFFD3D3D3L,
    "lightgreen" to 0xFF90EE90L, "lightgrey" to 0xFFD3D3D3L, "lightpink" to 0xFFFFB6C1L,
    "lightsalmon" to 0xFFFFA07AL, "lightseagreen" to 0xFF20B2AAL, "lightskyblue" to 0xFF87CEFAL,
    "lightslategray" to 0xFF778899L, "lightslategrey" to 0xFF778899L, "lightsteelblue" to 0xFFB0C4DEL,
    "lightyellow" to 0xFFFFFFE0L, "lime" to 0xFF00FF00L, "limegreen" to 0xFF32CD32L,
    "linen" to 0xFFFAF0E6L, "magenta" to 0xFFFF00FFL, "maroon" to 0xFF800000L,
    "mediumaquamarine" to 0xFF66CDAAL, "mediumblue" to 0xFF0000CDL, "mediumorchid" to 0xFFBA55D3L,
    "mediumpurple" to 0xFF9370DBL, "mediumseagreen" to 0xFF3CB371L, "mediumslateblue" to 0xFF7B68EEL,
    "mediumspringgreen" to 0xFF00FA9AL, "mediumturquoise" to 0xFF48D1CCL, "mediumvioletred" to 0xFFC71585L,
    "midnightblue" to 0xFF191970L, "mintcream" to 0xFFF5FFFAL, "mistyrose" to 0xFFFFE4E1L,
    "moccasin" to 0xFFFFE4B5L, "navajowhite" to 0xFFFFDEADL, "navy" to 0xFF000080L,
    "oldlace" to 0xFFFDF5E6L, "olive" to 0xFF808000L, "olivedrab" to 0xFF6B8E23L,
    "orange" to 0xFFFFA500L, "orangered" to 0xFFFF4500L, "orchid" to 0xFFDA70D6L,
    "palegoldenrod" to 0xFFEEE8AAL, "palegreen" to 0xFF98FB98L, "paleturquoise" to 0xFFAFEEEEL,
    "palevioletred" to 0xFFDB7093L, "papayawhip" to 0xFFFFEFD5L, "peachpuff" to 0xFFFFDAB9L,
    "peru" to 0xFFCD853FL, "pink" to 0xFFFFC0CBL, "plum" to 0xFFDDA0DDL,
    "powderblue" to 0xFFB0E0E6L, "purple" to 0xFF800080L, "rebeccapurple" to 0xFF663399L,
    "red" to 0xFFFF0000L, "rosybrown" to 0xFFBC8F8FL, "royalblue" to 0xFF4169E1L,
    "saddlebrown" to 0xFF8B4513L, "salmon" to 0xFFFA8072L, "sandybrown" to 0xFFF4A460L,
    "seagreen" to 0xFF2E8B57L, "seashell" to 0xFFFFF5EEL, "sienna" to 0xFFA0522DL,
    "silver" to 0xFFC0C0C0L, "skyblue" to 0xFF87CEEBL, "slateblue" to 0xFF6A5ACDL,
    "slategray" to 0xFF708090L, "slategrey" to 0xFF708090L, "snow" to 0xFFFFFAFAL,
    "springgreen" to 0xFF00FF7FL, "steelblue" to 0xFF4682B4L, "tan" to 0xFFD2B48CL,
    "teal" to 0xFF008080L, "thistle" to 0xFFD8BFD8L, "tomato" to 0xFFFF6347L,
    "turquoise" to 0xFF40E0D0L, "violet" to 0xFFEE82EEL, "wheat" to 0xFFF5DEB3L,
    "white" to 0xFFFFFFFFL, "whitesmoke" to 0xFFF5F5F5L, "yellow" to 0xFFFFFF00L,
    "yellowgreen" to 0xFF9ACD32L,
)
