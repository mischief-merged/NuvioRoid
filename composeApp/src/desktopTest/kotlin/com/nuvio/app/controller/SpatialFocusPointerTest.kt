package com.nuvio.app.controller

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.PlatformKeyboardNavigationHost
import java.awt.Canvas
import java.awt.KeyboardFocusManager
import java.awt.event.KeyEvent
import java.awt.Toolkit
import java.awt.event.MouseEvent
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SpatialFocusPointerTest {
    @get:Rule val compose = createComposeRule()
    private var selected = 0

    @Before fun prepare() {
        ControllerManager.forceDeactivateController()
        ControllerFocusEngine.clearFocus()
        ControllerFocusEngine.deferNavigationToCompose = false
        ControllerManager.updateScreenContext(ControllerScreenContext())
        compose.setContent {
            NuvioTheme {
                PlatformKeyboardNavigationHost()
                Box(Modifier.size(120.dp).background(Color.Gray).testTag("card")
                    .controllerFocusable(id = "pointer-card", zone = ControllerFocusZone.Content,
                        groupKey = "pointer-row", onSelect = { selected++ }))
            }
        }
        compose.runOnIdle {
            assertTrue(ControllerManager.dispatchKeyboardNavigation(ControllerDirection.Right))
            assertEquals("pointer-card", ControllerFocusEngine.focusedNodeId.value)
        }
        assertTrue(hasRing())
        assertCursorHidden(true)
    }

    @After fun reset() {
        ControllerManager.forceDeactivateController()
        ControllerFocusEngine.clearFocus()
    }

    @Test fun mouse_movement_preserves_the_ring_and_its_enter_action() {
        Thread.sleep(200)
        compose.runOnIdle { mouse(MouseEvent.MOUSE_MOVED) }
        assertTrue(hasRing())
        assertCursorHidden(false)
        compose.runOnIdle {
            assertTrue(ControllerManager.isNavigationActive.value, "visible focus lost its active effects and tracking")
            enter()
            assertEquals(1, selected)
        }
    }

    @Test fun a_press_immediately_after_navigation_hides_the_ring_and_releases_enter() {
        compose.runOnIdle {
            ControllerManager.notifyNavigationInput()
            mouse(MouseEvent.MOUSE_PRESSED)
            enter()
            assertFalse(ControllerManager.isNavigationActive.value)
            assertEquals(0, selected)
        }
        assertFalse(hasRing())
        assertCursorHidden(false)
    }

    private fun enter() {
        KeyboardFocusManager.getCurrentKeyboardFocusManager().dispatchEvent(
            KeyEvent(Canvas(), KeyEvent.KEY_PRESSED, System.currentTimeMillis(), 0, KeyEvent.VK_ENTER, '\n'),
        )
    }

    private fun assertCursorHidden(hidden: Boolean) {
        compose.waitForIdle()
        assertEquals(hidden, ControllerManager.isNavigationCursorHidden.value)
    }

    private fun mouse(id: Int) {
        val event = MouseEvent(Canvas(), id, System.currentTimeMillis(), 0, 10, 10,
            if (id == MouseEvent.MOUSE_PRESSED) 1 else 0, false)
        Toolkit.getDefaultToolkit().awtEventListeners.forEach { it.eventDispatched(event) }
    }

    private fun hasRing(): Boolean {
        val pixels = compose.onNodeWithTag("card").captureToImage().toPixelMap()
        return (0 until minOf(8, pixels.width)).any { x ->
            val c = pixels[x, pixels.height / 2]
            c.red > 0.9f && c.green > 0.9f && c.blue > 0.9f
        }
    }
}
