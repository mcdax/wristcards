package de.mcdax.wristcards

import androidx.compose.foundation.BorderStroke
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.GraphicsLayerScope
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.addOutline
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.painter.Painter
import androidx.wear.compose.foundation.lazy.TransformingLazyColumnItemScrollProgress
import androidx.wear.compose.material3.lazy.TransformationSpec
import androidx.wear.compose.material3.lazy.TransformedContainerPainterScope

/*
 * Lists on displays that are not round (square Wear OS watches, upright Android watches): there is no round edge
 * to keep items away from, so they behave like a plain list: no shrinking, fading or narrowing towards the top
 * and bottom. RoundList uses this spec there instead of Wear's, so every item helper (itemModifier,
 * itemTransformation, textItemModifier, transformedBackground, transformedContent) and the Material components
 * that take an itemTransformation() draw items unchanged.
 */

/**
 * Transformation that leaves every item as it is. Wear has the same thing for "reduce motion", but internal; its
 * container painter also does not clip to the shape (Wear clips elsewhere for its own one), so this one does:
 * buttons and deck rows keep their rounded corners.
 */
internal object FlatTransformationSpec : TransformationSpec {
    override fun getTransformedHeight(measuredHeight: Int, scrollProgress: TransformingLazyColumnItemScrollProgress): Int =
        measuredHeight

    override fun GraphicsLayerScope.applyContentTransformation(scrollProgress: TransformingLazyColumnItemScrollProgress) {}

    override fun GraphicsLayerScope.applyContainerTransformation(scrollProgress: TransformingLazyColumnItemScrollProgress) {}

    override fun TransformedContainerPainterScope.createTransformedContainerPainter(
        painter: Painter,
        shape: Shape,
        border: BorderStroke?,
    ): Painter = ShapedPainter(painter, shape, border)
}

/** [painter] clipped to [shape], with an optional [border], at the item's full size. */
private class ShapedPainter(private val painter: Painter, private val shape: Shape, private val border: BorderStroke?) : Painter() {
    override val intrinsicSize: Size get() = Size.Unspecified

    private var lastSize = Size.Unspecified
    private val path = Path()

    override fun DrawScope.onDraw() {
        val outline = shape.createOutline(size, layoutDirection, this)
        if (size != lastSize) {
            path.reset()
            path.addOutline(outline)
            lastSize = size
        }
        clipPath(path) {
            with(painter) { draw(size) }
            border?.let { drawOutline(outline, it.brush, style = Stroke(it.width.toPx())) }
        }
    }
}
