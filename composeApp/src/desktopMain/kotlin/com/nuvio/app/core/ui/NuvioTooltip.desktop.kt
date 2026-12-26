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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
        var available by remember { mutableStateOf(false) }
        // Layers can change without composition or layout. Check only while a tooltip is requested;
        // publish Boolean changes here so fading an ancestor never invalidates its composition.
        LaunchedEffect(requested) {
            available = false
            if (requested) while (isActive) {
                available = anchor.available()
                withContext(Dispatchers.Default) { delay(16) }
            }
        }
        if (requested && available) {
            Popup(
                alignment = Alignment.BottomCenter,
                offset = IntOffset(0, 28),
                properties = PopupProperties(focusable = false),
            ) {
                Box(Modifier.background(MaterialTheme.colorScheme.inverseSurface, RoundedCornerShape(6.dp)).padding(8.dp)) {
                    Text(label, color = MaterialTheme.colorScheme.inverseOnSurface, style = MaterialTheme.typography.labelMedium)
                }
            }
        }
        this.then(TooltipAnchorElement(anchor)).onFocusChanged { focused = it.hasFocus }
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
