package de.mcdax.wristcards

import io.nayuki.qrcodegen.QrCode
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** A QR code as dark and light modules, without the light border. */
internal class QrMatrix(val size: Int, private val dark: BooleanArray) {
    fun dark(x: Int, y: Int): Boolean = dark[y * size + x]
}

/** The smallest code for [text]; low error correction, because larger modules help more on a small display. */
internal fun qrMatrix(text: String): QrMatrix {
    val code = QrCode.encodeText(text, QrCode.Ecc.LOW)
    return QrMatrix(code.size, BooleanArray(code.size * code.size) { code.getModule(it % code.size, it / code.size) })
}

/** Light border a scanner needs around the code, in modules. On a dark display it is what sets the code apart. */
internal const val QR_QUIET_ZONE = 4

/** Smallest module in pixels. */
internal const val QR_MIN_MODULE_PX = 3

/** Share of the display's smaller side the code (with its border) should take. */
private const val QR_SHARE = 0.55f

/** Positions on the display in px. [side]: the code with its border, a multiple of [module]. */
internal data class QrLayout(
    val module: Int,
    val side: Int,
    val codeTop: Int,
    /** Null: no room for the title. */
    val titleTop: Int?,
    val titleWidth: Int,
    val statusTop: Int,
    val statusWidth: Int,
)

/**
 * Places title, code and status line one above the other in the middle of the display. The code is about
 * [QR_SHARE] of the display, in whole pixels per module. If the three do not fit, first the title goes and only then
 * the code gets smaller, never below [QR_MIN_MODULE_PX]. On a [round] display "fits" also means that the
 * code's corners and [titleMinWidth] stay inside the circle; the widths returned are what the circle leaves.
 * [below]: free height to keep under the status line, for something narrow.
 */
internal fun qrLayout(
    width: Int,
    height: Int,
    round: Boolean,
    modules: Int,
    titleHeight: Int,
    titleMinWidth: Int,
    statusHeight: Int,
    gap: Int,
    margin: Int,
    below: Int = 0,
): QrLayout {
    val total = modules + 2 * QR_QUIET_ZONE
    val wanted = max(QR_MIN_MODULE_PX, (min(width, height) * QR_SHARE / total).toInt())

    /** Width inside the margin over the whole band from [top] to [bottom]. */
    fun widthAt(top: Int, bottom: Int): Int {
        if (!round) return width - 2 * margin
        val radius = min(width, height) / 2f - margin
        val far = max(height / 2f - top, bottom - height / 2f)
        return if (far >= radius) 0 else (2 * sqrt(radius * radius - far * far)).toInt()
    }

    fun place(module: Int, title: Boolean): QrLayout {
        val side = module * total
        // With a title the block is centred as a whole. Without one the code itself stays as central as the status
        // line allows, because the corners need the middle of a round display.
        val codeTop = if (title) {
            (height - (titleHeight + gap + side + gap + statusHeight + below)) / 2 + titleHeight + gap
        } else {
            min((height - side) / 2, height - margin - below - statusHeight - gap - side)
        }
        val titleTop = codeTop - gap - titleHeight
        val statusTop = codeTop + side + gap
        return QrLayout(
            module, side, codeTop, titleTop.takeIf { title }, if (title) widthAt(titleTop, titleTop + titleHeight) else 0,
            statusTop, widthAt(statusTop, statusTop + statusHeight),
        )
    }

    fun fits(l: QrLayout): Boolean {
        val top = l.titleTop ?: l.codeTop
        if (top < margin || l.statusTop + statusHeight + below > height - margin) return false
        if (l.titleTop != null && l.titleWidth < titleMinWidth) return false
        val half = l.side / 2f
        return if (round) {
            val reach = max(height / 2f - l.codeTop, l.codeTop + l.side - height / 2f)
            hypot(half, reach) <= min(width, height) / 2f
        } else {
            l.side <= width - 2 * margin
        }
    }

    place(wanted, title = true).let { if (fits(it)) return it }
    for (module in wanted downTo QR_MIN_MODULE_PX) place(module, title = false).let { if (fits(it)) return it }
    return place(QR_MIN_MODULE_PX, title = false)
}
