@file:Suppress("INVISIBLE_MEMBER", "INVISIBLE_REFERENCE")

package com.nuvio.app.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.window.PopupPositionProvider
import kotlin.math.roundToInt
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.requireLayoutNode
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.nuvio.app.controller.KeyboardFocus
import com.nuvio.app.controller.rememberIsControllerNavigationActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

/** Shows the label without changing layout or taking focus; names are added only where needed. */
internal actual fun Modifier.nuvioTooltip(label: String, spatialFocus: Boolean, accessibilityName: Boolean): Modifier {
    if (label.isBlank()) return this
    return composed {
        val interaction = remember { MutableInteractionSource() }
        val pointerOver by interaction.collectIsHoveredAsState()
        // A pointer left resting on a control does not keep its label up while a controller moves focus.
        val hovered = pointerOver && !rememberIsControllerNavigationActive()
        var focused by remember { mutableStateOf(false) }
        val anchor = remember { TooltipAnchorNode() }
        val requested = hovered || ((focused || spatialFocus) && KeyboardFocus.armed)
        val host = LocalTooltipHost.current
        val owner = remember { Any() }
        // The label is drawn by the window's tooltip layer, under this control. Emitting a popup
        // here would add a child to the parent layout, shifting its siblings and centring the
        // label on the parent instead of the control.
        // Without a window layer (some tests), the label is drawn in place under the control.
        val inline = remember { TooltipHostState() }
        val target = host ?: inline
        LaunchedEffect(requested, label, target) {
            if (requested) {
                val host = target
                try {
                    while (isActive) {
                        val bounds = anchor.boundsInWindow()
                        if (bounds != null) host.show(owner, label, bounds) else host.hide(owner)
                        withContext(Dispatchers.Default) { delay(16) }
                    }
                } finally {
                    host.hide(owner)
                }
            }
        }
        if (host == null) inline.Layer()
        this.then(TooltipAnchorElement(anchor)).onGloballyPositioned { anchor.coordinates = it }.onFocusChanged { focused = it.hasFocus }
            .hoverable(interaction)
            .then(if (accessibilityName) Modifier.semantics { contentDescription = label } else Modifier)
    }
}

private data class TooltipAnchorElement(val anchor: TooltipAnchorNode) : ModifierNodeElement<TooltipAnchorNode>() {
    override fun create() = anchor
    override fun update(node: TooltipAnchorNode) {}
    override fun InspectorInfo.inspectableProperties() { name = "tooltipAnchor" }
}

private class TooltipAnchorNode : Modifier.Node() {
    /** Updated on each layout pass without causing composition. */
    var coordinates: LayoutCoordinates? = null

    /** Where the control is in the window, or null while it may not show a label. */
    fun boundsInWindow(): Rect? {
        if (!available()) return null
        return coordinates?.takeIf { it.isAttached }?.boundsInWindow()
    }

    // The pinned UI version has no public API for reading a control's semantics and layer opacity.
    // Keep this bridge here, including inner layers and ancestors regardless of modifier order.
    fun available(): Boolean {
        if (!isAttached) return false
        var layout = requireLayoutNode()
        if (!layout.isPlaced || layout.innerCoordinator.isTransparent()) return false
        while (true) {
            val semantics = layout.semanticsConfiguration
            if (semantics != null && (semantics.contains(SemanticsProperties.Disabled) ||
                    semantics.contains(SemanticsProperties.HideFromAccessibility))) return false
            layout = layout.parent ?: break
        }
        return true
    }
}

private data class TooltipRequest(val owner: Any, val label: String, val bounds: Rect)

/** One tooltip at a time for a window, drawn above everything and placed under its control. */
internal class TooltipHostState {
    private var request by mutableStateOf<TooltipRequest?>(null)

    fun show(owner: Any, label: String, bounds: Rect) {
        val next = TooltipRequest(owner, label, bounds)
        if (request != next) request = next
    }

    fun hide(owner: Any) {
        if (request?.owner === owner) request = null
    }

    @Composable
    fun Layer() {
        val current = request ?: return
        val gap = with(LocalDensity.current) { 8.dp.roundToPx() }
        Popup(
            popupPositionProvider = object : PopupPositionProvider {
                override fun calculatePosition(
                    anchorBounds: IntRect,
                    windowSize: IntSize,
                    layoutDirection: LayoutDirection,
                    popupContentSize: IntSize,
                ): IntOffset {
                    val bounds = current.bounds
                    val x = (bounds.center.x - popupContentSize.width / 2f).roundToInt()
                        .coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0))
                    val below = bounds.bottom.roundToInt() + gap
                    val y = if (below + popupContentSize.height <= windowSize.height) below
                        else (bounds.top.roundToInt() - gap - popupContentSize.height).coerceAtLeast(0)
                    return IntOffset(x, y)
                }
            },
            properties = PopupProperties(focusable = false),
        ) {
            Box(Modifier.background(MaterialTheme.colorScheme.inverseSurface, RoundedCornerShape(6.dp)).padding(8.dp)) {
                Text(current.label, color = MaterialTheme.colorScheme.inverseOnSurface, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

internal val LocalTooltipHost = staticCompositionLocalOf<TooltipHostState?> { null }

/** Gives [content] a tooltip layer; place once at the root of a window. */
@Composable
internal fun ProvideTooltipHost(content: @Composable () -> Unit) {
    val host = remember { TooltipHostState() }
    CompositionLocalProvider(LocalTooltipHost provides host) {
        content()
        host.Layer()
    }
}
