package de.mcdax.wristcards

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.wear.compose.material3.LocalTextStyle
import androidx.wear.compose.material3.Text

/** Font size of a reading, relative to the text below it. Browsers take half, which is hard to read on a watch. */
private const val READING_SIZE = 0.6f

/** A reading may push the characters below it apart until they are this wide, in units of their font size. */
private const val MAX_BASE_WIDTH = 7f

/**
 * A text of a card. Compose has no ruby, so the [readings] are drawn above the ranges annotated with [RUBY_TAG];
 * the lines are already high enough for that (withLineStyles). The text itself stays the text without readings.
 */
@Composable
internal fun RubyText(
    text: AnnotatedString,
    readings: List<AnnotatedString>,
    color: Color,
    fontSize: TextUnit,
    modifier: Modifier = Modifier,
    lineHeight: TextUnit = TextUnit.Unspecified,
    textAlign: TextAlign? = null,
) {
    if (readings.isEmpty() || !text.hasStringAnnotations(RUBY_TAG, 0, text.length)) {
        Text(text, modifier, color = color, fontSize = fontSize, lineHeight = lineHeight, textAlign = textAlign)
        return
    }
    val density = LocalDensity.current
    val measurer = rememberTextMeasurer()
    val style = LocalTextStyle.current.merge(TextStyle(color = color, fontSize = fontSize))
    val spaced = remember(text, readings, style, density, measurer) { spaceForReadings(text, readings, style, density, measurer) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        spaced,
        // Last, inside a padding of the caller: the positions are those of the text.
        modifier.drawWithCache {
            val placed = layout?.let { placeReadings(it, readings, style, density, measurer) }.orEmpty()
            onDrawWithContent {
                drawContent()
                placed.forEach { (reading, at) -> drawText(reading, topLeft = at) }
            }
        },
        color = color,
        fontSize = fontSize,
        lineHeight = lineHeight,
        textAlign = textAlign,
        onTextLayout = { layout = it },
    )
}

private fun readingStyle(style: TextStyle, size: Float, color: Color = style.color) =
    style.copy(color = color, fontSize = style.fontSize * (READING_SIZE * size), letterSpacing = 0.sp, lineHeight = TextUnit.Unspecified)

/** The marked ranges by the index of their reading. A line break in the text makes two ranges out of one. */
private fun rubyRanges(text: AnnotatedString): Map<Int, List<IntRange>> =
    text.getStringAnnotations(RUBY_TAG, 0, text.length).groupBy({ it.item.toInt() }, { it.start until it.end })

/** Moves the characters below a reading apart if it is wider than they are, so neighbouring readings stay apart. */
private fun spaceForReadings(
    text: AnnotatedString,
    readings: List<AnnotatedString>,
    style: TextStyle,
    density: Density,
    measurer: TextMeasurer,
): AnnotatedString {
    val out = AnnotatedString.Builder(text)
    for ((id, ranges) in rubyRanges(text)) {
        val reading = readings.getOrNull(id) ?: continue
        val size = text.sizeAt(ranges.first().first)
        val em = with(density) { style.fontSize.toPx() } * size
        val bases = ranges.map { text.subSequence(it.first, it.last + 1) }
        val width = bases.sumOf { measurer.measure(it, style, softWrap = false).size.width }
        val wanted = measurer.measure(reading, readingStyle(style, size), softWrap = false).size.width + 0.15f * em
        val missing = minOf(wanted, MAX_BASE_WIDTH * em) - width
        if (missing <= 0) continue
        val spacing = SpanStyle(letterSpacing = with(density) { (missing / bases.sumOf { it.text.codePointCount(0, it.length) }).toSp() })
        ranges.forEach { out.addStyle(spacing, it.first, it.last + 1) }
    }
    return out.toAnnotatedString()
}

/** The readings with their positions in the text's [layout]; one above a line break is divided between the lines. */
private fun placeReadings(
    layout: TextLayoutResult,
    readings: List<AnnotatedString>,
    style: TextStyle,
    density: Density,
    measurer: TextMeasurer,
): List<Pair<TextLayoutResult, Offset>> {
    val text = layout.layoutInput.text
    val out = mutableListOf<Pair<TextLayoutResult, Offset>>()
    for ((id, ranges) in rubyRanges(text)) {
        val reading = readings.getOrNull(id) ?: continue
        val start = ranges.first().first
        val size = text.sizeAt(start)
        val em = with(density) { style.fontSize.toPx() } * size
        val color = text.spanStyles.lastOrNull { it.start <= start && start < it.end && it.item.color.isSpecified }
            ?.item?.color ?: style.color
        val readingStyle = readingStyle(style, size, color)
        val lines = ranges.flatten().groupBy { layout.getLineForOffset(it) }.toList()
        val cuts = splitReading(reading.text, lines.map { it.second.size })
        for ((part, cut) in lines.zip(cuts)) {
            if (cut.isEmpty()) continue
            val (line, offsets) = part
            val own = reading.subSequence(cut.first, cut.last + 1)
            // Android counts half of the letter spacing at the end of a span to the next character, so the left edge in
            // the layout can be too far left. The right one fits, and the characters alone show how wide they are.
            val base = measurer.measure(text.subSequence(offsets.first(), offsets.last() + 1), style, softWrap = false)
            val width = base.getBoundingBox(offsets.size - 1).right - base.getBoundingBox(0).left
            var measured = measurer.measure(own, readingStyle, softWrap = false)
            // Only as wide as the characters may become, or it would cover the reading next to it.
            val room = minOf(layout.size.width.toFloat(), maxOf(width, MAX_BASE_WIDTH * em))
            if (measured.size.width > room) {
                val smaller = readingStyle.fontSize * (room / measured.size.width)
                measured = measurer.measure(own, readingStyle.copy(fontSize = smaller), softWrap = false)
            }
            val center = layout.getBoundingBox(offsets.last()).right - width / 2f
            val x = (center - measured.size.width / 2f).coerceIn(0f, (layout.size.width - measured.size.width).coerceAtLeast(0).toFloat())
            // Just above the characters: a full-width one reaches 0.88 em above the baseline and 0.12 em below it.
            val y = layout.getLineBaseline(line) - 0.92f * em - 0.12f * READING_SIZE * em - measured.firstBaseline
            out += measured to Offset(x, y)
        }
    }
    return out
}
