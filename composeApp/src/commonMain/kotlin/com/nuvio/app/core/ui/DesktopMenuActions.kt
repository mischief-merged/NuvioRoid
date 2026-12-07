package com.nuvio.app.core.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.controller.ControllerEvent
import com.nuvio.app.controller.ControllerFocusEngine
import com.nuvio.app.controller.XboxButton

internal enum class DesktopMenuCommand { About, Settings, Home, Search, Library, Downloads, Back, Profiles }

internal fun desktopMenuCommandEnabled(
    command: DesktopMenuCommand,
    hasAction: Boolean,
    shellAvailable: Boolean,
    modalOpen: Boolean,
    canGoBack: Boolean,
    localBack: Boolean,
): Boolean = hasAction && when (command) {
    DesktopMenuCommand.Back -> canGoBack || localBack || modalOpen
    else -> shellAvailable && !modalOpen
}

/** Only the visible, signed-in app shell publishes actions. The gate has none. */
internal object DesktopMenuActions {
    var isProfileSwitching by mutableStateOf<() -> Boolean>({ false })
    var actions by mutableStateOf<Map<DesktopMenuCommand, () -> Unit>>(emptyMap())
    var shellAvailable by mutableStateOf(false)
    var canGoBack by mutableStateOf(false)
    var platformModalOpen by mutableStateOf(false)
    var spatialModalOpen by mutableStateOf(false)
    var localBack by mutableStateOf(false)

    fun enabled(command: DesktopMenuCommand): Boolean = !isProfileSwitching() && desktopMenuCommandEnabled(
        command, command in actions, shellAvailable, platformModalOpen || spatialModalOpen, canGoBack, localBack,
    )

    fun invoke(command: DesktopMenuCommand) {
        if (enabled(command)) actions[command]?.invoke()
    }
}

internal fun dispatchDesktopMenuBack(navigateBack: () -> Unit) {
    if (dispatchPlatformModalBack()) return
    if (ControllerFocusEngine.isModalOverlayActive) {
        ControllerFocusEngine.handleEvent(
            ControllerEvent.ButtonPressed(XboxButton.B),
        )
        return
    }
    if (!dispatchPlatformLocalBack()) navigateBack()
}
