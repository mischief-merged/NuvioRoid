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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import com.nuvio.app.controller.KeyboardFocus
import com.nuvio.app.isDesktop

/** Shows the label without changing layout or taking focus; names are added only where needed. */
internal fun Modifier.nuvioTooltip(label: String, spatialFocus: Boolean = false, accessibilityName: Boolean = false, enabled: Boolean = true): Modifier {
    if (!isDesktop || !enabled || label.isBlank()) return this
    return composed {
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        var focused by remember { mutableStateOf(false) }
        if (hovered || ((focused || spatialFocus) && KeyboardFocus.armed)) {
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
        this.onFocusChanged { focused = it.hasFocus }
            .hoverable(interaction)
            .then(if (accessibilityName) Modifier.semantics { contentDescription = label } else Modifier)
    }
}
