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
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NavigationKeyboardTest {
    @get:Rule val compose = createComposeRule()

    @OptIn(ExperimentalTestApi::class)
    @Test fun poster_options_open_with_the_menu_key() {
        var opened = 0
        compose.setContent {
            NuvioTheme { NuvioPosterCard(title = "North", imageUrl = null, onClick = {}, onLongClick = { opened++ }) }
        }
        compose.onNode(hasClickAction()).requestFocus()
        compose.onNode(hasClickAction()).performKeyInput { pressKey(Key.Menu) }
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun manual_play_opens_with_shift_f10() {
        var opened = 0
        compose.setContent {
            NuvioTheme { DetailActionButtons(modifier = Modifier.width(480.dp), onPlayLongClick = { opened++ }) }
        }
        compose.onNodeWithText("Play").requestFocus()
        compose.onNodeWithText("Play").performKeyInput { keyDown(Key.ShiftLeft); pressKey(Key.F10); keyUp(Key.ShiftLeft) }
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun navigation_has_direct_downloads_and_profiles() {
        val tabs = source("commonMain/kotlin/com/nuvio/app/MainTabsDestination.kt")
        val sidebar = source("commonMain/kotlin/com/nuvio/app/AppShellComponents.kt")
        assertTrue(tabs.contains("onDownloadsClick = onDownloadsClick"))
        assertTrue(tabs.contains("onClick = onProfilesClick"))
        assertTrue(sidebar.contains("sidebar_downloads"))
    }

    @Test fun native_menu_has_navigation_and_enabled_states() {
        val menu = source("desktopMain/kotlin/com/nuvio/app/features/player/desktop/DesktopAppMenuBar.kt")
        assertTrue(menu.contains("DesktopMenuCommand.Back"))
        assertTrue(menu.contains("enabled ="))
        assertTrue(menu.contains("DesktopMenuCommand.Profiles"))
    }

    @Test fun hidden_navigation_labels_have_tooltips() {
        assertTrue(source("commonMain/kotlin/com/nuvio/app/core/ui/jelly/JellyTabs.kt").contains("nuvioTooltip(item.label,"))
        assertTrue(source("commonMain/kotlin/com/nuvio/app/AppShellComponents.kt").contains("nuvioTooltip(label,"))
    }

    @Test fun description_and_comment_paging_use_the_shared_ring() {
        assertTrue(source("commonMain/kotlin/com/nuvio/app/features/details/components/ExpandableDescription.kt").contains("nuvioFocusBorder"))
        assertTrue(source("commonMain/kotlin/com/nuvio/app/features/details/components/CommentDetailSheet.kt").contains("nuvioFocusBorder"))
    }
}

private fun source(path: String): String {
    val relative = "src/$path"
    return listOf(File(relative), File("composeApp/$relative")).first { it.isFile }.readText()
}
