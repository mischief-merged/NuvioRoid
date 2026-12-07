package com.nuvio.app.core.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import com.nuvio.app.controller.KeyboardFocus

/** Light band. Clears dark artwork and the app background at 3:1 or better. */
internal val KeyboardFocusLight = Color(0xFFF4F7FB)

/** Dark band. Clears white and light artwork at 3:1 or better. */
internal val KeyboardFocusDark = Color(0xFF0B0C10)

/**
 * Draws the keyboard ring fully inside [shape]. Both bands are filled, not centered strokes,
 * so a clip on the same bounds cannot shave the ring down to an antialiased edge.
 */
internal fun DrawScope.drawKeyboardFocusIndicator(shape: Shape, width: Dp) {
    val band = width.toPx()
    if (band <= 0.5f) return
    when (val outline = shape.createOutline(size, layoutDirection, this)) {
        is Outline.Rounded -> {
            drawRoundBand(outline.roundRect, inset = 0f, band = band, color = KeyboardFocusLight)
            drawRoundBand(outline.roundRect, inset = band, band = band, color = KeyboardFocusDark)
        }
        is Outline.Rectangle -> {
            val rect = outline.rect
            drawRectBand(rect, inset = 0f, band = band, color = KeyboardFocusLight)
            drawRectBand(rect, inset = band, band = band, color = KeyboardFocusDark)
        }
        is Outline.Generic -> {
            drawOutline(outline, KeyboardFocusLight, style = Stroke(width = band * 2f))
            drawOutline(outline, KeyboardFocusDark, style = Stroke(width = band))
        }
    }
}

/** A press disarms the ring and does not consume the pointer, so scroll and click still run. */
internal fun Modifier.disarmKeyboardFocusOnPress(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        KeyboardFocus.disarm()
    }
}

private fun DrawScope.drawRoundBand(rect: RoundRect, inset: Float, band: Float, color: Color) {
    val outer = rect.insetBy(inset) ?: return
    val inner = rect.insetBy(inset + band) ?: return
    val path = Path().apply {
        fillType = PathFillType.EvenOdd
        addRoundRect(outer)
        addRoundRect(inner)
    }
    drawPath(path, color)
}

private fun DrawScope.drawRectBand(rect: Rect, inset: Float, band: Float, color: Color) {
    val outerLeft = rect.left + inset
    val outerTop = rect.top + inset
    val outerRight = rect.right - inset
    val outerBottom = rect.bottom - inset
    val innerLeft = outerLeft + band
    val innerTop = outerTop + band
    val innerRight = outerRight - band
    val innerBottom = outerBottom - band
    if (innerRight <= innerLeft || innerBottom <= innerTop) return
    val path = Path().apply {
        fillType = PathFillType.EvenOdd
        addRect(Rect(outerLeft, outerTop, outerRight, outerBottom))
        addRect(Rect(innerLeft, innerTop, innerRight, innerBottom))
    }
    drawPath(path, color)
}

private fun RoundRect.insetBy(pad: Float): RoundRect? {
    val width = this.width - pad * 2f
    val height = this.height - pad * 2f
    if (width <= 0f || height <= 0f) return null
    return RoundRect(
        left = left + pad,
        top = top + pad,
        right = right - pad,
        bottom = bottom - pad,
        topLeftCornerRadius = topLeftCornerRadius.shrunk(pad),
        topRightCornerRadius = topRightCornerRadius.shrunk(pad),
        bottomRightCornerRadius = bottomRightCornerRadius.shrunk(pad),
        bottomLeftCornerRadius = bottomLeftCornerRadius.shrunk(pad),
    )
}

private fun CornerRadius.shrunk(pad: Float): CornerRadius = CornerRadius(
    x = (x - pad).coerceAtLeast(0f),
    y = (y - pad).coerceAtLeast(0f),
)
