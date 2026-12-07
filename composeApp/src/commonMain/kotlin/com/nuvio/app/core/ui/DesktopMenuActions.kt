package com.nuvio.app.core.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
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
    var isProfileSwitching: () -> Boolean = { false }
    var profileSwitching by mutableStateOf(false)
    var actions by mutableStateOf<Map<DesktopMenuCommand, () -> Unit>>(emptyMap())
    var shellAvailable by mutableStateOf(false)
    var canGoBack by mutableStateOf(false)
    var platformModalOpen by mutableStateOf(false)
    var spatialModalOpen by mutableStateOf(false)
    var localBack by mutableStateOf(false)

    fun enabled(command: DesktopMenuCommand): Boolean = !profileSwitching && !isProfileSwitching() && desktopMenuCommandEnabled(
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

private class MenuCallbacks(
    var command: (DesktopMenuCommand) -> Unit,
    var switching: () -> Boolean,
)

/** Publish availability as values; callback replacement must not invalidate the menu. */
@Composable
internal fun DesktopMenuActionHost(
    isProfileSwitching: () -> Boolean,
    shellAvailable: Boolean,
    canGoBack: Boolean,
    onCommand: (DesktopMenuCommand) -> Unit,
) {
    val callbacks = remember { MenuCallbacks(onCommand, isProfileSwitching) }
    val switching = isProfileSwitching()
    DisposableEffect(Unit) {
        val actions = DesktopMenuCommand.entries.associateWith { command -> { callbacks.command(command) } }
        DesktopMenuActions.actions = actions
        DesktopMenuActions.isProfileSwitching = { callbacks.switching() }
        onDispose {
            if (DesktopMenuActions.actions === actions) {
                DesktopMenuActions.actions = emptyMap()
                DesktopMenuActions.isProfileSwitching = { false }
                DesktopMenuActions.profileSwitching = false
                DesktopMenuActions.shellAvailable = false
                DesktopMenuActions.canGoBack = false
            }
        }
    }
    SideEffect {
        callbacks.command = onCommand
        callbacks.switching = isProfileSwitching
        DesktopMenuActions.profileSwitching = switching
        DesktopMenuActions.shellAvailable = shellAvailable
        DesktopMenuActions.canGoBack = canGoBack
    }
}
