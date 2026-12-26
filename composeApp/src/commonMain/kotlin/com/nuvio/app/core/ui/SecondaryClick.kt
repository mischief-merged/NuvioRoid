package com.nuvio.app.core.ui

import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.composed
import androidx.compose.ui.input.key.*
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.LocalControllerGroupKey
import com.nuvio.app.isDesktop
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.keyboard_options_hint
import org.jetbrains.compose.resources.stringResource
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

internal fun Modifier.secondaryClick(onClick: (() -> Unit)?): Modifier =
    secondaryClickAt(onClick?.let { action -> { action() } })

internal fun Modifier.keyboardSecondaryAction(onClick: (() -> Unit)?, hint: String? = null, spatialFocusId: String? = null): Modifier {
    if (!isDesktop || onClick == null) return this
    return composed {
        val spatialFocus = if (spatialFocusId != null) {
            val group = LocalControllerGroupKey.current
            val focused by remember(spatialFocusId, group) {
                ControllerFocusEngine.focusedNodeId.map { focusedId ->
                    focusedId == spatialFocusId || focusedId == "$spatialFocusId@$group"
                }.distinctUntilChanged()
            }.collectAsState(initial = false)
            focused
        } else false
        this.nuvioTooltip(hint ?: stringResource(Res.string.keyboard_options_hint), spatialFocus, accessibilityName = false)
            .onPreviewKeyEvent { event ->
                val opensOptions = !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed &&
                    (event.key == Key.Menu || (event.key == Key.F10 && event.isShiftPressed))
                if (!opensOptions) false else {
                    if (event.type == KeyEventType.KeyDown) onClick()
                    true
                }
            }
    }
}

internal expect fun Modifier.secondaryClickAt(onClick: ((Offset) -> Unit)?): Modifier
