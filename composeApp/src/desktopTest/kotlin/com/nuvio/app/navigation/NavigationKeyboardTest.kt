package com.nuvio.app.navigation

import androidx.compose.foundation.layout.width
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.NuvioPosterCard
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.details.components.DetailActionButtons
import org.junit.Rule
import com.nuvio.app.core.ui.PlatformKeyboardNavigationHost
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import javax.swing.SwingUtilities
import kotlin.test.Test
import kotlin.test.assertEquals

class NavigationKeyboardTest {
    @get:Rule(order = 0) val state = NavigationTestState()
    @get:Rule(order = 1) val compose = createComposeRule()
    private val originalManager = KeyboardFocusManager.getCurrentKeyboardFocusManager()
    private val manager = SceneKeyboardFocusManager()
    private val mounted = androidx.compose.runtime.mutableStateOf(true)

    @org.junit.Before fun installScenePeer() {
        KeyboardFocusManager.setCurrentKeyboardFocusManager(manager)
    }

    @org.junit.After fun removeScenePeer() {
        try {
            compose.runOnIdle { mounted.value = false }
            compose.waitForIdle()
        } finally {
            KeyboardFocusManager.setCurrentKeyboardFocusManager(originalManager)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun poster_options_open_with_the_menu_key() {
        var opened = 0
        compose.setContent {
            if (mounted.value) {
                PlatformKeyboardNavigationHost()
                com.nuvio.app.controller.ControllerNavigationHost(
                    currentRoute = com.nuvio.app.navigation.TabsRoute,
                    selectedTab = com.nuvio.app.AppScreenTab.Home,
                    onBack = { false },
                )
                androidx.compose.runtime.CompositionLocalProvider(com.nuvio.app.controller.LocalControllerGroupKey provides "keyboard_poster") {
                    NuvioTheme { NuvioPosterCard(title = "North", imageUrl = null, onClick = {}, onLongClick = { opened++ }) }
                }
            }
        }
        compose.runOnIdle {
            com.nuvio.app.controller.ControllerManager.notifyNavigationInput()
            kotlin.test.assertTrue(com.nuvio.app.controller.ControllerFocusEngine.focusFirstInGroup("keyboard_poster"))
        }
        dispatchBeforeCompose(KeyEvent.VK_CONTEXT_MENU) {
            compose.onNode(hasClickAction()).performKeyInput { pressKey(Key.Menu) }
        }
        compose.runOnIdle {
            assertEquals(1, opened)
            kotlin.test.assertFalse(manager.reachedScene, "Spatial options must consume the event before Compose fallback")
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun manual_play_opens_with_shift_f10() {
        var opened = 0
        compose.setContent {
            if (mounted.value) {
                PlatformKeyboardNavigationHost()
                NuvioTheme { DetailActionButtons(modifier = Modifier.width(480.dp), onPlayLongClick = { opened++ }) }
            }
        }
        compose.onNodeWithText("Play").requestFocus()
        dispatchBeforeCompose(KeyEvent.VK_F10, KeyEvent.SHIFT_DOWN_MASK) {
            compose.onNodeWithText("Play").performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.F10); keyUp(Key.ShiftLeft) }
        }
        compose.runOnIdle { assertEquals(1, opened) }
    }

}

// The headless scene has no AWT input component. Deliver through the installed dispatcher
// first, then forward only events that reach dispatchKeyEvent, as the desktop peer does.
private fun dispatchBeforeCompose(code: Int, modifiers: Int = 0, deliver: () -> Unit) {
    val event = KeyEvent(java.awt.Canvas(), KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, code, KeyEvent.CHAR_UNDEFINED)
    val manager = KeyboardFocusManager.getCurrentKeyboardFocusManager() as SceneKeyboardFocusManager
    manager.reachedScene = false
    SwingUtilities.invokeAndWait { manager.dispatchEvent(event) }
    if (manager.reachedScene) deliver()
}

private class SceneKeyboardFocusManager : java.awt.DefaultKeyboardFocusManager() {
    var reachedScene = false
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        reachedScene = true
        return false
    }
}
