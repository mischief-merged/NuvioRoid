package com.nuvio.app.features.player.desktop

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyShortcut
import androidx.compose.ui.window.FrameWindowScope
import androidx.compose.ui.window.MenuBar
import com.nuvio.app.core.ui.DesktopMenuActions
import com.nuvio.app.core.ui.DesktopMenuCommand
import java.awt.Desktop
import javax.swing.SwingUtilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.stringResource

private val applicationMenuDispatcher = Dispatchers.IO.limitedParallelism(1)

internal val desktopNavigationShortcuts = mapOf(
    DesktopMenuCommand.Search to KeyShortcut(Key.F, meta = true),
    DesktopMenuCommand.Back to KeyShortcut(Key.LeftBracket, meta = true),
)

/** AppKit supplies the app menu, including Hide and Quit. Its quit handler stays in Main. */
@Composable
internal fun FrameWindowScope.MacosAppMenuBar(
    onCloseRequest: () -> Unit,
    onMinimizeRequest: () -> Unit,
    onZoomRequest: () -> Unit,
    fullscreen: Boolean,
) {
    if (DesktopHostOs.current != DesktopHostOs.MACOS) return
    DisposableEffect(Unit) {
        val desktop = applicationDesktop()
        if (desktop?.isSupported(Desktop.Action.APP_ABOUT) == true) {
            desktop.setAboutHandler {
                SwingUtilities.invokeLater { DesktopMenuActions.invoke(DesktopMenuCommand.About) }
            }
        }
        if (desktop?.isSupported(Desktop.Action.APP_PREFERENCES) == true) {
            desktop.setPreferencesHandler {
                SwingUtilities.invokeLater { DesktopMenuActions.invoke(DesktopMenuCommand.Settings) }
            }
        }
        onDispose {
            if (desktop?.isSupported(Desktop.Action.APP_ABOUT) == true) desktop.setAboutHandler(null)
            if (desktop?.isSupported(Desktop.Action.APP_PREFERENCES) == true) desktop.setPreferencesHandler(null)
        }
    }

    val settingsTitle = stringResource(Res.string.navigation_settings_menu)
    val aboutEnabled = DesktopMenuActions.enabled(DesktopMenuCommand.About)
    val settingsEnabled = DesktopMenuActions.enabled(DesktopMenuCommand.Settings)
    LaunchedEffect(settingsTitle, aboutEnabled, settingsEnabled) {
        withContext(applicationMenuDispatcher) {
            try {
                NativePlayerBridge.ensureLoaded()
                ensureActive()
                NativePlayerBridge.updateApplicationMenu(settingsTitle, aboutEnabled, settingsEnabled)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                System.err.println("The application menu could not refresh: ${error.message}")
            }
        }
    }
    MenuBar {
        Menu(stringResource(Res.string.window_menu_file)) {
            Item(
                text = stringResource(Res.string.window_menu_close),
                shortcut = KeyShortcut(Key.W, meta = true),
                onClick = onCloseRequest,
            )
        }
        Menu(stringResource(Res.string.navigation_go_menu)) {
            val commands = listOf(
                DesktopMenuCommand.Home to stringResource(Res.string.compose_nav_home),
                DesktopMenuCommand.Search to stringResource(Res.string.compose_nav_search),
                DesktopMenuCommand.Library to stringResource(Res.string.compose_nav_library),
                DesktopMenuCommand.Downloads to stringResource(Res.string.compose_settings_root_downloads_title),
                DesktopMenuCommand.Profiles to stringResource(Res.string.navigation_profiles),
                DesktopMenuCommand.Back to stringResource(Res.string.action_back),
            )
            commands.forEach { (command, label) ->
                Item(
                    text = label,
                    enabled = DesktopMenuActions.enabled(command),
                    shortcut = desktopNavigationShortcuts[command],
                    onClick = { DesktopMenuActions.invoke(command) },
                )
            }
        }
        Menu(stringResource(Res.string.navigation_view_menu)) {
            Item(
                text = stringResource(if (fullscreen) Res.string.navigation_exit_full_screen else Res.string.navigation_enter_full_screen),
                shortcut = KeyShortcut(Key.F, meta = true, ctrl = true),
                onClick = { toggleDesktopAppFullscreen(window) },
            )
        }
        Menu(stringResource(Res.string.window_menu_window)) {
            Item(
                text = stringResource(Res.string.window_menu_minimize),
                enabled = !fullscreen,
                shortcut = KeyShortcut(Key.M, meta = true),
                onClick = onMinimizeRequest,
            )
            Item(
                text = stringResource(Res.string.navigation_zoom_menu),
                enabled = !fullscreen,
                onClick = onZoomRequest,
            )
        }
    }
}

internal fun applicationDesktop(
    supported: () -> Boolean = Desktop::isDesktopSupported,
    desktop: () -> Desktop = Desktop::getDesktop,
): Desktop? = if (supported()) desktop() else null
