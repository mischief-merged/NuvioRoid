package com.nuvio.app.core.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.nuvio.app.controller.KeyboardFocus
import com.nuvio.app.features.settings.SettingsSecretTextField
import org.junit.After
import org.junit.Rule
import kotlin.test.Test

class NuvioTooltipTest {
    @get:Rule val compose = createComposeRule()
    @After fun clearFocus() { KeyboardFocus.disarm() }

    @Test fun disabled_button_has_no_hover_tooltip_without_a_tooltip_flag() {
        compose.setContent {
            NuvioTheme {
                IconButton(enabled = false, onClick = {}, modifier = Modifier.testTag("anchor").nuvioTooltip("Action")) { Text("x") }
            }
        }
        hover()
        compose.onNodeWithText("Action").assertDoesNotExist()
    }

    @Test fun disabling_a_hovered_button_dismisses_its_tooltip() {
        val enabled = mutableStateOf(true)
        compose.setContent {
            NuvioTheme {
                IconButton(enabled = enabled.value, onClick = {}, modifier = Modifier.testTag("anchor").nuvioTooltip("Action")) { Text("x") }
            }
        }
        hover()
        compose.onNodeWithText("Action").assertExists()
        compose.runOnIdle { enabled.value = false }
        compose.waitUntil { compose.onAllNodesWithText("Action").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Action").assertDoesNotExist()
        compose.runOnIdle { enabled.value = true }
        compose.waitUntil { compose.onAllNodesWithText("Action").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Action").assertExists()
    }

    @Test fun transparent_button_has_no_tooltip_when_alpha_precedes_the_tooltip() = transparent(false)
    @Test fun transparent_button_has_no_tooltip_when_alpha_follows_the_tooltip() = transparent(true)

    private fun transparent(alphaLast: Boolean) {
        compose.setContent {
            NuvioTheme {
                val opacity = Modifier.graphicsLayer { alpha = 0f }
                IconButton(onClick = {}, modifier = Modifier.testTag("anchor")
                    .then(if (alphaLast) Modifier else opacity).nuvioTooltip("Action")
                    .then(if (alphaLast) opacity else Modifier)) { Text("x") }
            }
        }
        hover()
        compose.onNodeWithText("Action").assertDoesNotExist()
    }

    @Test fun a_transparent_parent_suppresses_hover_and_spatial_tooltips() {
        compose.setContent {
            NuvioTheme {
                Box(Modifier.graphicsLayer { alpha = 0f }) {
                    IconButton(onClick = {}, modifier = Modifier.testTag("anchor").nuvioTooltip("Action", spatialFocus = true)) { Text("x") }
                }
            }
        }
        compose.runOnIdle { KeyboardFocus.arm() }
        hover()
        compose.onNodeWithText("Action").assertDoesNotExist()
    }

    @Test fun fading_a_hovered_parent_to_zero_dismisses_the_tooltip() {
        val opacity = mutableStateOf(1f)
        compose.setContent {
            NuvioTheme {
                Box(Modifier.graphicsLayer { alpha = opacity.value }) {
                    IconButton(onClick = {}, modifier = Modifier.testTag("anchor").nuvioTooltip("Action")) { Text("x") }
                }
            }
        }
        hover()
        compose.onNodeWithText("Action").assertExists()
        compose.runOnIdle { opacity.value = 0f }
        compose.mainClock.advanceTimeBy(100)
        compose.waitUntil { compose.onAllNodesWithText("Action").fetchSemanticsNodes().isEmpty() }
        compose.onNodeWithText("Action").assertDoesNotExist()
    }

    @Test fun a_disabled_parent_suppresses_a_child_tooltip() {
        compose.setContent {
            NuvioTheme { SettingsSecretTextField(value = "secret", onValueChange = {}, label = "Password", enabled = false) }
        }
        val target = compose.onNodeWithContentDescription("Show value")
        target.assertIsNotEnabled()
        target.performMouseInput { enter(center) }
        compose.onNodeWithText("Show value").assertDoesNotExist()
    }

    @Test fun a_disabled_ancestor_suppresses_a_spatially_focused_child() {
        compose.setContent {
            NuvioTheme {
                Box(Modifier.semantics { disabled() }) {
                    IconButton(onClick = {}, modifier = Modifier.testTag("anchor").nuvioTooltip("Action", spatialFocus = true)) { Text("x") }
                }
            }
        }
        compose.runOnIdle { KeyboardFocus.arm() }
        hover()
        compose.onNodeWithText("Action").assertDoesNotExist()
    }

    @Test fun a_disabled_fullscreen_control_has_no_tooltip() {
        compose.setContent {
            NuvioTheme { FullscreenActionButton(enabled = false, modifier = Modifier.size(48.dp).testTag("anchor")) }
        }
        hover()
        compose.onNodeWithText("Fullscreen").assertDoesNotExist()
    }

    private fun hover() {
        compose.onNodeWithTag("anchor").performMouseInput { enter(center) }
    }
}
