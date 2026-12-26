package com.nuvio.app.core.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.onNodeWithText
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
import com.nuvio.app.features.details.components.DetailActionButtons
import com.nuvio.app.features.details.components.DetailSecondaryAction
import com.nuvio.app.features.settings.SettingsNavigationRow
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Keyboard focus is a band in the theme accent with a dark band inside it, so it stays visible on
 * light artwork as well as on dark artwork and the dark app background. Hover and a mouse click
 * do not draw it.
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
        val light = KeyboardFocusLight
        val dark = KeyboardFocusDark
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
    fun the_outer_band_follows_the_theme_accent_and_keeps_the_dark_band_inside() {
        compose.setContent {
            NuvioTheme(appTheme = AppTheme.JADE) {
                Box(
                    Modifier
                        .size(120.dp)
                        .background(Color.White)
                        .nuvioFocusBorder(RectangleShape)
                        .focusable()
                        .testTag("focus"),
                )
            }
        }
        ControllerManager.notifyNavigationInput()
        compose.onNodeWithTag("focus").requestFocus()
        compose.waitForIdle()

        val pixels = edgeOf("focus")
        val y = pixels.height / 2
        val outer = pixels[0, y]
        assertTrue(outer.green > outer.red + 0.2f && outer.green > outer.blue + 0.2f, "accent band: $outer")
        assertTrue(pixels.rowShowsTwoToneRing(y), "dark band inside the accent on a white background")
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

    @Test
    fun the_stream_instead_button_draws_the_ring_when_the_keyboard_focuses_it() {
        compose.setContent {
            NuvioTheme {
                DetailActionButtons(
                    modifier = Modifier.width(480.dp),
                    streamInsteadAction = DetailSecondaryAction(
                        label = "Stream instead",
                        icon = Icons.Filled.PlayArrow,
                    ),
                )
            }
        }
        ControllerManager.notifyNavigationInput()
        compose.onNodeWithText("Stream instead").requestFocus()
        compose.waitForIdle()
        val pixels = compose.onNodeWithText("Stream instead").captureToImage().toPixelMap()
        assertTrue(pixels.showsTwoToneFocusRing(), "stream instead")
    }

    @Test
    fun a_stable_ring_is_not_rebuilt_when_the_same_target_draws_again() {
        val shape = RoundedCornerShape(12.dp)
        var roundedOnce = 0
        var roundedTwice = 0
        var rectOnce = 0
        var rectTwice = 0
        var wider = 0
        compose.setContent {
            Canvas(
                Modifier
                    .size(137.dp)
                    .testTag("ring"),
            ) {
                // One draw pass calls the indicator twice with the same geometry, then once
                // with a different band. A second screenshot does not draw again.
                keyboardFocusRingBuilds = 0
                drawKeyboardFocusIndicator(shape, 3.dp)
                roundedOnce = keyboardFocusRingBuilds
                drawKeyboardFocusIndicator(RoundedCornerShape(12.dp), 3.dp)
                roundedTwice = keyboardFocusRingBuilds
                drawKeyboardFocusIndicator(RectangleShape, 3.dp)
                rectOnce = keyboardFocusRingBuilds
                drawKeyboardFocusIndicator(RectangleShape, 3.dp)
                rectTwice = keyboardFocusRingBuilds
                drawKeyboardFocusIndicator(RectangleShape, 5.dp)
                wider = keyboardFocusRingBuilds
            }
        }
        compose.onNodeWithTag("ring").captureToImage()
        assertTrue(roundedOnce > 0, "the ring was not drawn")
        assertEquals(roundedOnce, roundedTwice, "the same rounded ring was rebuilt")
        assertTrue(rectOnce > roundedTwice, "the rectangle ring was not drawn")
        assertEquals(rectOnce, rectTwice, "the same rectangle ring was rebuilt")
        assertTrue(wider > rectTwice, "a wider band must build a new ring")
    }

    private fun edgeOf(tag: String): PixelMap =
        compose.onNodeWithTag(tag).captureToImage().toPixelMap()
}

class PlayerKeyboardFocusTest {
    companion object { private val probe by lazy { runCatching { playerFocusFacts() } } }
    private val facts get() = probe.getOrThrow()

    @Test
    fun every_access_transition_matches_visible_dom_controls() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        val checks = facts.filterKeys { it.startsWith("access-") }
        assertTrue(checks.size >= 20, "$facts")
        checks.forEach { (name, result) ->
            assertEquals("ok", result, "$name: $facts")
            assertEquals("ok", facts[name.replaceFirst("access-", "tabs-")], "$name native Tab: $facts")
            assertEquals("ok", facts[name.replaceFirst("access-", "clicks-")], "$name native click: $facts")
        }
        assertEquals("ok", facts["skip-timeout"], "$facts")
        assertEquals("yes", facts["skip-timeout-restored"], "$facts")
    }

    @Test
    fun blocked_shortcuts_and_nested_focus_use_the_same_access_boundary() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        assertEquals("0", facts["lock-shortcuts"], "$facts")
        assertEquals("0", facts["opening-shortcuts"], "$facts")
        assertEquals("shortcutsCloseButton", facts["immediate-modal-tab"], "$facts")
        assertEquals("visible", facts["confirm-tab"], "$facts")
        assertEquals("confirmOpener", facts["confirm-return"], "$facts")
        assertEquals("end", facts["confirm-rebuilt-return"], "$facts")
        assertEquals("confirmPointerOpener", facts["confirm-pointer-return"], "$facts")
        assertEquals("visible", facts["font-tab"], "$facts")
        assertEquals("1", facts["font-import"], "$facts")
        assertEquals("subtitleFontRow", facts["font-return"], "$facts")
    }

    @Test
    fun real_keyboard_and_pointer_input_draw_both_bands_only_for_keyboard_focus() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        listOf("time-click", "chat-click", "button-click").forEach { assertEquals("PLAIN", facts[it], "$it: $facts") }
        listOf("time-tab", "play-key", "slider-key", "seek-key").forEach { assertEquals("RING", facts[it], "$it: $facts") }
        assertEquals("shown", facts["tooltip-key"], "$facts")
    }

    @Test
    fun idle_buttons_and_ranges_release_the_native_hold_and_really_hide() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        listOf("button-hold", "slider-hold", "seek-hold").forEach { assertEquals("released", facts[it], "$it: $facts") }
        listOf("button-idle", "slider-idle", "seek-idle").forEach { assertEquals("hidden", facts[it], "$it: $facts") }
        listOf("button-idle-focus", "slider-idle-focus", "seek-idle-focus").forEach { assertEquals("playerRoot", facts[it], "$facts") }
        assertEquals("hidden", facts["chrome-before"], "$facts")
        assertEquals("shown", facts["chrome-after"], "$facts")
    }

    @Test
    fun range_arrows_adjust_in_place_and_publish_the_slider_action() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        listOf("slider", "seek").forEach {
            assertEquals("adjusted-in-place", facts["$it-arrows"], "$facts")
            assertEquals("4", facts["$it-bridge"], "$facts")
        }
        assertEquals("volumeSlider", facts["slider-before-idle-focus"], "$facts")
        assertEquals("seek", facts["seek-before-idle-focus"], "$facts")
    }

    @Test
    fun overlays_confine_forward_and_reverse_tabs_and_restore_the_hud() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        listOf("modal-tab", "info-tab", "error-tab", "lock-tab").forEach {
            assertEquals("visible", facts[it], "$it: $facts")
        }
        listOf("overlay-restored", "lock-restored", "modal-restored", "error-restored").forEach {
            assertEquals("yes", facts[it], "$it: $facts")
        }
    }

    @Test
    fun prompts_opening_lock_and_modal_focus_do_not_reveal_the_hud() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        listOf("skip-focus", "next-focus", "opening-focus", "lock-focus", "modal-focus").forEach {
            assertEquals("hidden", facts[it], "$it: $facts")
        }
        assertEquals("0", facts["nonhud-toggle"], "$facts")
        assertEquals("0", facts["nonhud-hold"], "$facts")
    }

    @Test
    fun error_and_modal_scrims_keep_the_underlying_chrome_hidden() {
        if (!System.getProperty("os.name").contains("Mac", ignoreCase = true)) return
        assertEquals("RING", facts["error-ring"], "$facts")
        assertEquals("RING", facts["modal-ring"], "$facts")
        assertEquals("hidden", facts["error-chrome"], "$facts")
        assertEquals("hidden", facts["modal-header"], "$facts")
    }

}

private fun playerFocusFacts(): Map<String, String> {
    val here = File("").absoluteFile
    val app = if (File(here, "src/desktopMain/native/macos").isDirectory) here else File(here, "composeApp")
    val page = File(app, "src/desktopMain/resources/player-ui")
    val source = File(app, "src/desktopTest/native/PlayerKeyboardFocusProbe.mm")
    val directory = Files.createTempDirectory("player-focus-").toFile()
    try {
    val bundle = File(directory, "FocusCheck.app")
    val contents = File(bundle, "Contents").apply { mkdirs() }
    val binary = File(contents, "MacOS/focus-check").apply { parentFile.mkdirs() }
    File(contents, "Info.plist").writeText("""
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0"><dict>
        <key>CFBundleExecutable</key><string>focus-check</string>
        <key>CFBundleIdentifier</key><string>com.nuvio.focuscheck</string>
        <key>CFBundleName</key><string>Focus check</string>
        <key>CFBundlePackageType</key><string>APPL</string>
        </dict></plist>
    """.trimIndent())
    val compile = ProcessBuilder(
        listOf(
            "xcrun", "clang++", "-std=c++17", "-fobjc-arc", "-Wno-deprecated-declarations",
            source.absolutePath,
            "-framework", "Cocoa",
            "-framework", "WebKit",
            "-o", binary.absolutePath,
        ),
    ).redirectErrorStream(true).start()
    val compileLog = compile.inputStream.bufferedReader().readText()
    assertTrue(compile.waitFor(60, TimeUnit.SECONDS), compileLog)
    assertEquals(0, compile.exitValue(), compileLog)
    val log = File(directory, "result.txt")
    val run = ProcessBuilder(listOf("/usr/bin/open", "-n", "-W", "--stdout", log.absolutePath,
        "--stderr", log.absolutePath, bundle.absolutePath, "--args", page.absolutePath, File(source.parentFile, "PlayerAccessTransitions.js").absolutePath))
        .redirectErrorStream(true).start()
    assertTrue(run.waitFor(180, TimeUnit.SECONDS), "The focus check did not finish")
    val output = log.takeIf { it.isFile }?.readText().orEmpty() + run.inputStream.bufferedReader().readText()
    assertEquals(0, run.exitValue(), output)
    assertTrue(output.contains("probe-complete=yes"), output)
    return output.lineSequence()
        .map { it.trim() }
        .filter { it.contains('=') }
        .associate { line ->
            val parts = line.split('=', limit = 2)
            parts[0] to parts[1]
        }
    } finally {
        assertTrue(directory.deleteRecursively() || !directory.exists(), "The focus check left temporary files")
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

/** The outer band: the theme accent, or the light band, which is far brighter than the test backgrounds. */
private fun isLightFocusRing(color: Color): Boolean =
    color.alpha > 0.6f && color.luminance() >= 0.35f

private fun isDarkFocusRing(color: Color): Boolean =
    color.alpha > 0.6f && color.red < 0.08f && color.green < 0.08f && color.blue < 0.10f
