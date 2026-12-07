package com.nuvio.app.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.nuvio.app.AppScreenTab
import com.nuvio.app.DesktopHoverSidebar
import com.nuvio.app.controller.KeyboardFocus
import com.nuvio.app.controller.ControllerManager
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.nuvioTooltip
import com.nuvio.app.features.details.components.CommentDetailSheet
import com.nuvio.app.features.trakt.TraktCommentReview
import com.nuvio.app.features.details.components.DetailIconAction
import com.nuvio.app.features.details.components.ExpandableDescription
import com.nuvio.app.features.settings.SettingsSecretTextField
import org.junit.After
import org.junit.Rule
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class NavigationFocusTest {
    @get:Rule val compose = createComposeRule()
    @After fun clear() { ControllerManager.forceDeactivateController(); KeyboardFocus.disarm() }

    @Test fun an_icon_tooltip_appears_on_hover_and_keyboard_focus_with_a_name() {
        compose.setContent {
            NuvioTheme {
                Box(Modifier.size(240.dp)) {
                    IconButton(onClick = {}, modifier = Modifier.testTag("target").nuvioTooltip("Downloads", accessibilityName = true)) { Text("↓") }
                }
            }
        }
        val target = compose.onNodeWithTag("target")
        target.assertContentDescriptionEquals("Downloads")
        compose.onNodeWithText("Downloads").assertDoesNotExist()
        target.performMouseInput { enter(center) }
        compose.onNodeWithText("Downloads").assertIsDisplayed()
        target.performMouseInput { exit() }
        compose.onNodeWithText("Downloads").assertDoesNotExist()
        ControllerManager.notifyNavigationInput()
        target.requestFocus()
        compose.onNodeWithText("Downloads").assertIsDisplayed()
    }

    @Test fun the_sidebar_downloads_entry_activates_the_existing_route_hook() {
        var opened = 0
        compose.setContent {
            NuvioTheme {
                DesktopHoverSidebar(
                    selectedTab = AppScreenTab.Home, onTabSelected = {}, onProfileSelected = {}, onAddProfileRequested = {},
                    onDownloadsClick = { opened++ }, modifier = Modifier.size(240.dp, 800.dp),
                )
            }
        }
        compose.onNodeWithContentDescription("Downloads").performClick()
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun list_pickers_open_from_both_keyboard_options_keys() {
        var opened = 0
        compose.setContent {
            NuvioTheme {
                DetailIconAction(label = "Save", icon = Icons.Default.Add, active = false, progress = 1f,
                    onClick = {}, onLongClick = { opened++ }, size = 52.dp)
            }
        }
        val save = compose.onNodeWithContentDescription("Save")
        save.requestFocus()
        save.performKeyInput { pressKey(Key.Menu) }
        save.performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.F10); keyUp(Key.ShiftLeft) }
        compose.runOnIdle { assertEquals(2, opened) }
    }

    @Test fun the_description_expander_draws_the_ring_and_expands_with_enter() {
        compose.setContent {
            NuvioTheme {
                ExpandableDescription(text = "A long description. ".repeat(30), collapsedMaxLines = 1,
                    modifier = Modifier.width(240.dp).testTag("description"))
            }
        }
        ControllerManager.notifyNavigationInput()
        val target = compose.onNodeWithTag("description")
        target.requestFocus()
        target.assertSharedRing()
        target.performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithText("Show Less").assertExists()
    }

    @Test fun comment_paging_draws_the_shared_ring_and_accepts_enter() {
        var next = 0
        compose.setContent {
            NuvioTheme {
                CommentDetailSheet(
                    comment = TraktCommentReview(id = 1, authorDisplayName = "Family", comment = "A short review."),
                    currentIndex = 1, totalCount = 3, canGoBack = true, canGoForward = true,
                    onPrevious = {}, onNext = { next++ }, onDismiss = {},
                )
            }
        }
        ControllerManager.notifyNavigationInput()
        val target = compose.onNodeWithContentDescription("Next")
        target.requestFocus()
        target.assertSharedRing()
        target.performKeyInput { pressKey(Key.Enter) }
        compose.runOnIdle { assertEquals(1, next) }
    }

    @Test fun a_secret_field_draws_the_shared_ring() {
        compose.setContent {
            NuvioTheme { SettingsSecretTextField(value = "", onValueChange = {}, label = "Password", modifier = Modifier.width(320.dp)) }
        }
        ControllerManager.notifyNavigationInput()
        val target = compose.onNode(hasSetTextAction())
        target.requestFocus()
        target.assertSharedRing()
    }
}

internal fun SemanticsNodeInteraction.assertSharedRing() {
    val pixels = captureToImage().toPixelMap()
    val y = pixels.height / 2
    var light = false
    var darkAfterLight = false
    for (x in 0 until minOf(pixels.width, 40)) {
        val c = pixels[x, y]
        if (c.alpha > 0.6f && c.red > 0.9f && c.green > 0.9f && c.blue > 0.92f) light = true
        if (light && c.alpha > 0.6f && c.red < 0.08f && c.green < 0.08f && c.blue < 0.1f) darkAfterLight = true
    }
    assertTrue(light && darkAfterLight, "the shared light and dark focus bands were not drawn")
}
