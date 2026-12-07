package com.nuvio.app.core.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.moveTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.features.settings.SettingsNavigationRow
import java.io.File
import org.junit.After
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Keyboard focus is a light band with a dark band beside it, so it stays visible on dark
 * artwork and on the dark app background. Hover and a mouse click do not draw it.
 */
class KeyboardFocusIndicatorTest {
    @get:Rule
    val compose = createComposeRule()

    @After
    fun resetNavigation() {
        ControllerManager.forceDeactivateController()
    }

    @Test
    fun the_chosen_ring_colors_clear_dark_artwork_and_the_app_background() {
        val light = Color(0xFFF4F7FB)
        val dark = Color(0xFF0B0C10)
        val darkArtwork = Color(0xFF111111)
        val appBackground = Color(0xFF0D0D0D)
        assertTrue(contrastRatio(light, darkArtwork) >= 3f)
        assertTrue(contrastRatio(light, appBackground) >= 3f)
        assertTrue(contrastRatio(light, Color.Black) >= 3f)
        assertTrue(contrastRatio(dark, Color.White) >= 3f)
    }

    @Test
    fun a_focused_target_draws_the_ring_and_hover_or_rest_do_not() {
        compose.setContent {
            NuvioTheme {
                Box(
                    Modifier
                        .size(120.dp)
                        .background(Color(0xFF808080))
                        .nuvioFocusBorder(RectangleShape)
                        .focusable()
                        .testTag("focus"),
                )
            }
        }

        assertFalse(edgeOf("focus").hasBrightFocusEdge(), "unfocused")

        compose.onNodeWithTag("focus").performMouseInput { moveTo(center) }
        compose.waitForIdle()
        assertFalse(edgeOf("focus").hasBrightFocusEdge(), "hover")

        ControllerManager.notifyNavigationInput()
        compose.onNodeWithTag("focus").requestFocus()
        compose.waitForIdle()
        assertTrue(edgeOf("focus").showsTwoToneFocusRing(), "keyboard focus")
    }

    @Test
    fun a_mouse_click_does_not_leave_the_ring() {
        compose.setContent {
            NuvioTheme {
                Box(
                    Modifier
                        .size(120.dp)
                        .background(Color(0xFF808080))
                        .nuvioFocusBorder(RectangleShape)
                        .focusable()
                        .testTag("focus"),
                )
            }
        }
        ControllerManager.notifyNavigationInput()
        compose.onNodeWithTag("focus").requestFocus()
        compose.waitForIdle()
        assertTrue(edgeOf("focus").hasBrightFocusEdge())

        compose.onNodeWithTag("focus").performMouseInput { click() }
        compose.waitForIdle()
        assertFalse(edgeOf("focus").hasBrightFocusEdge(), "click left a ring")
    }

    @Test
    fun a_poster_card_draws_the_ring_when_the_keyboard_focuses_it() {
        compose.setContent {
            NuvioTheme {
                NuvioPosterCard(
                    title = "North",
                    imageUrl = null,
                    onClick = {},
                    modifier = Modifier.testTag("card"),
                )
            }
        }
        ControllerManager.notifyNavigationInput()
        compose.onNode(hasClickAction()).requestFocus()
        compose.waitForIdle()
        assertTrue(edgeOf("card").showsTwoToneFocusRing(), "poster card")
    }

    @Test
    fun a_settings_row_draws_the_ring_when_the_keyboard_focuses_it() {
        compose.setContent {
            NuvioTheme {
                Box(Modifier.background(Color(0xFF808080)).testTag("row")) {
                    SettingsNavigationRow(
                        title = "Playback",
                        description = "Choose how titles play",
                        isTablet = false,
                        onClick = {},
                    )
                }
            }
        }
        ControllerManager.notifyNavigationInput()
        compose.onNode(hasClickAction()).requestFocus()
        compose.waitForIdle()
        assertTrue(edgeOf("row").showsTwoToneFocusRing(), "settings row")
    }

    private fun edgeOf(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()
}

class PlayerKeyboardFocusTest {
    @Test
    fun play_pause_and_the_other_action_buttons_keep_a_keyboard_outline() {
        val css = readPlayerFile("controls.css")
        assertFalse(
            Regex("""button\.action:focus-visible\s*\{[^}]*outline:\s*none""")
                .containsMatchIn(css),
        )
        assertTrue(css.contains("#f4f7fb"))
        assertTrue(css.contains("#0b0c10"))
    }

    @Test
    fun the_volume_slider_keeps_a_keyboard_outline() {
        val css = readPlayerFile("controls.css")
        assertFalse(
            Regex("""\.volume-slider:focus-visible\s*\{[^}]*outline:\s*none""")
                .containsMatchIn(css),
        )
    }

    @Test
    fun hidden_player_chrome_comes_back_when_a_control_takes_keyboard_focus() {
        val css = readPlayerFile("controls.css")
        val script = readPlayerFile("controls.js")
        assertTrue(css.contains("chrome-hidden:has(button:focus-visible"))
        assertTrue(script.contains("focusVisible: true"))
        assertTrue(script.contains("revealChromeForKeyboardFocus"))
    }
}

private fun PixelMap.showsTwoToneFocusRing(): Boolean {
    val samples = listOf(height / 2, height / 5, height / 3, (height * 0.7f).toInt())
    return samples.any { y -> rowShowsTwoToneRing(y.coerceIn(0, height - 1)) }
}

private fun PixelMap.hasBrightFocusEdge(): Boolean {
    val samples = listOf(height / 2, height / 5, height / 3)
    return samples.any { y ->
        val yy = y.coerceIn(0, height - 1)
        (0 until minOf(width, 18)).any { x -> isLightFocusRing(this[x, yy]) }
    }
}

private fun PixelMap.rowShowsTwoToneRing(y: Int): Boolean {
    var lightAt = -1
    val limit = minOf(width, 48)
    for (x in 0 until limit) {
        val color = this[x, y]
        if (lightAt < 0 && isLightFocusRing(color)) {
            lightAt = x
        } else if (lightAt >= 0 && x > lightAt && isDarkFocusRing(color)) {
            return true
        }
    }
    return false
}

private fun isLightFocusRing(color: Color): Boolean =
    color.alpha > 0.6f && color.red > 0.90f && color.green > 0.90f && color.blue > 0.92f

private fun isDarkFocusRing(color: Color): Boolean =
    color.alpha > 0.6f && color.red < 0.08f && color.green < 0.08f && color.blue < 0.10f

private fun readPlayerFile(name: String): String {
    val relative = "src/desktopMain/resources/player-ui/$name"
    val candidates = listOf(File(relative), File("composeApp/$relative"))
    candidates.firstOrNull { it.isFile }?.let { return it.readText() }
    val stream = PlayerKeyboardFocusTest::class.java.classLoader.getResourceAsStream("player-ui/$name")
    return stream?.bufferedReader()?.use { it.readText() }
        ?: error("Missing player-ui/$name from ${File(".").absolutePath}")
}
