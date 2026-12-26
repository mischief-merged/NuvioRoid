package com.nuvio.app.core.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import com.nuvio.app.controller.ControllerManager

/** Light band. Clears dark artwork and the app background at 3:1 or better. */
internal val KeyboardFocusLight = Color(0xFFF4F7FB)

private val KeyboardFocusLightBrush = SolidColor(KeyboardFocusLight)

/** Dark band. Clears white and light artwork at 3:1 or better. */
internal val KeyboardFocusDark = Color(0xFF0B0C10)

/** Counts path builds so a redraw of an unchanged ring can be checked. */
internal var keyboardFocusRingBuilds: Int = 0

private const val FocusRingCacheCapacity = 32

/**
 * Draws the keyboard ring fully inside [shape]: an outer band in [outer] (the theme accent, or the
 * light band) and a dark band inside it. The theme accent alone can sit close to light artwork, so
 * the dark band keeps the ring visible there. Both bands are filled, not centered strokes,
 * so a clip on the same bounds cannot shave the ring down to an antialiased edge.
 *
 * Rounded and rectangular paths are cached by shape, size, density, and band width.
 * A focus-scale animation changes size, so those frames miss. An unchanged redraw hits.
 * The cache is only touched while a focused ring is drawn, and it keeps the newest 32 entries.
 */
internal fun DrawScope.drawKeyboardFocusIndicator(
    shape: Shape,
    width: Dp,
    outer: Brush = KeyboardFocusLightBrush,
) {
    val band = width.toPx()
    if (band <= 0.5f) return
    val key = FocusRingKey(
        shape = shape,
        widthBits = size.width.toRawBits(),
        heightBits = size.height.toRawBits(),
        densityBits = density.toRawBits(),
        fontScaleBits = fontScale.toRawBits(),
        direction = layoutDirection,
        bandBits = band.toRawBits(),
    )
    val cached = focusRingPaths.get(key)
    if (cached != null) {
        drawPath(cached.light, outer)
        drawPath(cached.dark, KeyboardFocusDark)
        return
    }
    when (val outline = shape.createOutline(size, layoutDirection, this)) {
        is Outline.Rounded -> drawBuiltBands(
            key,
            outer,
            light = roundBandPath(outline.roundRect, inset = 0f, band = band),
            dark = roundBandPath(outline.roundRect, inset = band, band = band),
        )
        is Outline.Rectangle -> drawBuiltBands(
            key,
            outer,
            light = rectBandPath(outline.rect, inset = 0f, band = band),
            dark = rectBandPath(outline.rect, inset = band, band = band),
        )
        is Outline.Generic -> {
            drawOutline(outline, outer, style = Stroke(width = band * 2f))
            drawOutline(outline, KeyboardFocusDark, style = Stroke(width = band))
        }
    }
}

private fun DrawScope.drawBuiltBands(key: FocusRingKey, outer: Brush, light: Path?, dark: Path?) {
    if (light != null && dark != null) {
        focusRingPaths.put(key, FocusRingPaths(light, dark))
    }
    if (light != null) drawPath(light, outer)
    if (dark != null) drawPath(dark, KeyboardFocusDark)
}

/** A press disarms the ring and does not consume the pointer, so scroll and click still run. */
internal fun Modifier.disarmKeyboardFocusOnPress(): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        ControllerManager.forceDeactivateController()
    }
}

private fun roundBandPath(rect: RoundRect, inset: Float, band: Float): Path? {
    val outer = rect.insetBy(inset) ?: return null
    val inner = rect.insetBy(inset + band) ?: return null
    keyboardFocusRingBuilds += 1
    return Path().apply {
        fillType = PathFillType.EvenOdd
        addRoundRect(outer)
        addRoundRect(inner)
    }
}

private fun rectBandPath(rect: Rect, inset: Float, band: Float): Path? {
    val outerLeft = rect.left + inset
    val outerTop = rect.top + inset
    val outerRight = rect.right - inset
    val outerBottom = rect.bottom - inset
    val innerLeft = outerLeft + band
    val innerTop = outerTop + band
    val innerRight = outerRight - band
    val innerBottom = outerBottom - band
    if (innerRight <= innerLeft || innerBottom <= innerTop) return null
    keyboardFocusRingBuilds += 1
    return Path().apply {
        fillType = PathFillType.EvenOdd
        addRect(Rect(outerLeft, outerTop, outerRight, outerBottom))
        addRect(Rect(innerLeft, innerTop, innerRight, innerBottom))
    }
}

private data class FocusRingKey(
    val shape: Shape,
    val widthBits: Int,
    val heightBits: Int,
    val densityBits: Int,
    val fontScaleBits: Int,
    val direction: LayoutDirection,
    val bandBits: Int,
)

private class FocusRingPaths(val light: Path, val dark: Path)

/**
 * Draw runs on the UI thread. The map is not locked.
 * Recent keys stay at the end so a full list of focused shapes evicts the oldest.
 */
private object FocusRingPathCache {
    private val paths = HashMap<FocusRingKey, FocusRingPaths>(FocusRingCacheCapacity)
    private val recent = ArrayList<FocusRingKey>(FocusRingCacheCapacity)

    fun get(key: FocusRingKey): FocusRingPaths? {
        val found = paths[key] ?: return null
        touch(key)
        return found
    }

    fun put(key: FocusRingKey, value: FocusRingPaths) {
        if (paths.put(key, value) != null) {
            touch(key)
            return
        }
        recent.add(key)
        while (recent.size > FocusRingCacheCapacity) {
            paths.remove(recent.removeAt(0))
        }
    }

    private fun touch(key: FocusRingKey) {
        val index = recent.indexOf(key)
        if (index >= 0 && index != recent.lastIndex) {
            recent.removeAt(index)
            recent.add(key)
        }
    }
}

private val focusRingPaths = FocusRingPathCache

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
