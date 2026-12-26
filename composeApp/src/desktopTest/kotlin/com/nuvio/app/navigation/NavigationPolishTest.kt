package com.nuvio.app.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import com.nuvio.app.core.ui.*
import com.nuvio.app.features.details.components.CommentDetailSheet
import com.nuvio.app.features.details.components.DetailIconAction
import com.nuvio.app.features.downloads.*
import com.nuvio.app.features.trakt.TraktCommentReview
import org.junit.Rule
import kotlin.test.*

class NavigationPolishTest {
    @get:Rule(order = 0) val state = NavigationTestState()
    @get:Rule(order = 1) val compose = createComposeRule()

    @Test fun action_click_returns_the_visible_pill_to_the_selected_screen() = checkPill(false)
    @Test fun action_drag_returns_the_visible_pill_to_the_selected_screen() = checkPill(true)
    @Test fun action_spatial_activation_returns_the_visible_pill_to_the_selected_screen() = checkPill(false, spatial = true)

    private fun checkPill(drag: Boolean, spatial: Boolean = false) {
        var opened = 0
        compose.setContent {
            NuvioTheme {
                DesktopNavigationBar(
                    items = listOf("Home", "Search", "Library", "Settings", "Downloads", "Profiles").mapIndexed { i, label ->
                        FloatingNavigationItem(label = label, icon = Icons.Default.Home, selected = i == 0, selectsTab = i < 4,
                            onClick = { opened++ })
                    },
                    modifier = Modifier.width(800.dp).testTag("bar"),
                    isHeroEnabled = true,
                    navBarStyle = com.nuvio.app.features.settings.NavBarStyle.COMPACT,
                )
            }
        }
        compose.waitForIdle()

        if (spatial) {
            compose.runOnIdle {
                com.nuvio.app.controller.ControllerManager.notifyNavigationInput()
                assertTrue(com.nuvio.app.controller.ControllerFocusEngine.focusNavigationItem("top_nav_downloads"))
                assertTrue(com.nuvio.app.controller.ControllerManager.dispatchKeyboardSelect())
            }
        } else if (drag) {
            val home = compose.onNodeWithContentDescription("Home").fetchSemanticsNode().boundsInRoot.center
            val downloads = compose.onNodeWithContentDescription("Downloads").fetchSemanticsNode().boundsInRoot.center
            compose.onRoot().performTouchInput { swipe(home, downloads, 400) }
        } else compose.onNodeWithContentDescription("Downloads").performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Home").assertIsSelected()
        fun brightPixels(label: String): Int {
            val pixels = compose.onNodeWithContentDescription(label).captureToImage().toPixelMap()
            var bright = 0
            for (y in (pixels.height / 2 - 10).coerceAtLeast(0)..(pixels.height / 2 + 10).coerceAtMost(pixels.height - 1))
                for (x in (pixels.width / 2 - 10).coerceAtLeast(0)..(pixels.width / 2 + 10).coerceAtMost(pixels.width - 1)) {
                    val pixel = pixels[x, y]
                    if (pixel.red > 0.85f && pixel.green > 0.85f && pixel.blue > 0.85f) bright++
                }
            return bright
        }
        val home = brightPixels("Home")
        val downloads = brightPixels("Downloads")
        assertTrue(home > downloads + 10, "Home must carry the active icon highlight: Home=$home, Downloads=$downloads")
        compose.runOnIdle { assertEquals(1, opened) }
    }

    @Test fun downloading_button_names_its_pause_action() = checkTransfer(DownloadStatus.Downloading, "Pause")
    @Test fun paused_button_names_its_resume_action() = checkTransfer(DownloadStatus.Paused, "Resume")
    @Test fun failed_button_names_its_retry_action() = checkTransfer(DownloadStatus.Failed, "Retry")

    private fun checkTransfer(status: DownloadStatus, label: String) {
        var toggles = 0
        compose.setContent {
            NuvioTheme {
                ActiveDownloadRow(
                    item = DownloadItem(id = "one", contentType = "movie", parentMetaId = "one", parentMetaType = "movie",
                        videoId = "one", title = "Film", streamTitle = "Video", providerName = "Source", sourceUrl = "",
                        fileName = "film.mkv", status = status, totalBytes = 100, downloadedBytes = 20,
                        createdAtEpochMs = 0, updatedAtEpochMs = 0),
                    speedBytesPerSecond = null, inShowPage = false, onToggle = { toggles++ }, onOpenActions = {},
                )
            }
        }
        compose.onNodeWithContentDescription(label).performMouseInput { enter(center) }
        compose.onNodeWithText(label).assertExists()
        compose.onNodeWithContentDescription(label).performClick()
        compose.runOnIdle { assertEquals(1, toggles) }
    }

    @Test fun library_button_keeps_its_primary_label_with_a_list_picker() {
        compose.setContent {
            NuvioTheme {
                DetailIconAction(label = "Add to Library", icon = Icons.Default.Add, active = false, progress = 1f,
                    onClick = {}, onLongClick = {}, size = 52.dp)
            }
        }
        compose.onNodeWithContentDescription("Add to Library").performMouseInput { enter(center) }
        compose.onNode(hasText("Add to Library", substring = true)).assertExists()
    }

    @Test fun disabled_comment_paging_has_no_tooltip() {
        compose.setContent {
            NuvioTheme {
                CommentDetailSheet(comment = TraktCommentReview(id = 1, authorDisplayName = "Family", comment = "Review"),
                    currentIndex = 0, totalCount = 1, canGoBack = false, canGoForward = false,
                    onPrevious = {}, onNext = {}, onDismiss = {})
            }
        }
        compose.onNodeWithContentDescription("Previous").performMouseInput { enter(center) }
        compose.onNodeWithText("Previous").assertDoesNotExist()
        compose.onNodeWithContentDescription("Next").performMouseInput { moveTo(center) }
        compose.onNodeWithText("Next").assertDoesNotExist()
    }

    @Test fun an_invisible_trailer_control_has_no_tooltip() {
        compose.setContent {
            NuvioTheme {
                com.nuvio.app.features.details.components.DesktopDetailHero(
                    meta = com.nuvio.app.features.details.MetaDetails(id = "one", type = "movie", name = "Film"),
                    showOverallRatings = false, isMdbListActive = false, ratingOrder = emptyList(), playButtonLabel = "Play", isPrimaryPlayEnabled = true,
                    isSaved = false, isWatched = false, onHeightChanged = {}, heroTrailerSourceUrl = "trailer",
                    heroTrailerReady = false, heroTrailerMuted = true, onHeroTrailerMuteToggle = {},
                    onPlayClick = {}, onPlayLongClick = null, onShuffleClick = null, shuffleEnabled = false,
                    onWatchedClick = {}, onSaveClick = {}, onSaveLongClick = null,
                )
            }
        }
        compose.onNodeWithContentDescription("Unmute").performMouseInput { enter(center) }
        compose.onNodeWithText("Unmute").assertDoesNotExist()
    }

    @OptIn(androidx.compose.runtime.InternalComposeTracingApi::class)
    @Test fun trailer_fade_does_not_recompose_hero_content_each_frame() {
        val ready = mutableStateOf(false)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        androidx.compose.runtime.Composer.setTracer(object : androidx.compose.runtime.CompositionTracer {
            override fun isTraceInProgress() = true
            override fun traceEventStart(key: Int, dirty1: Int, dirty2: Int, info: String) {
                if (info.contains("DesktopDetailHero")) events += info
            }
            override fun traceEventEnd() {}
        })
        try {
            compose.setContent {
                NuvioTheme {
                    com.nuvio.app.features.details.components.DesktopDetailHero(
                        meta = com.nuvio.app.features.details.MetaDetails(id = "one", type = "movie", name = "Film"),
                        showOverallRatings = false, isMdbListActive = false, ratingOrder = emptyList(), playButtonLabel = "Play", isPrimaryPlayEnabled = true,
                        isSaved = false, isWatched = false, onHeightChanged = {}, heroTrailerSourceUrl = "trailer",
                        heroTrailerReady = ready.value, heroTrailerMuted = true, onHeroTrailerMuteToggle = {},
                        onPlayClick = {}, onPlayLongClick = null, onShuffleClick = null, shuffleEnabled = false,
                        onWatchedClick = {}, onSaveClick = {}, onSaveLongClick = null,
                    )
                }
            }
            compose.waitForIdle()
            assertTrue(events.isNotEmpty(), "The trace must observe the production hero")
            compose.mainClock.autoAdvance = false
            compose.runOnIdle { ready.value = true }
            compose.mainClock.advanceTimeBy(64)
            compose.waitForIdle()
            events.clear()
            repeat(6) { compose.mainClock.advanceTimeByFrame(); compose.waitForIdle() }
            assertTrue(events.isEmpty(), "Fade frames recomposed hero content: $events")
        } finally {
            androidx.compose.runtime.Composer.setTracer(null)
            compose.mainClock.autoAdvance = true
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun collapsing_secondary_actions_stop_showing_tooltips_before_unmounting() {
        compose.setContent {
            NuvioTheme {
                com.nuvio.app.features.details.components.DetailActionButtons(
                    modifier = Modifier.width(480.dp),
                    secondaryActions = listOf(com.nuvio.app.features.details.components.DetailSecondaryAction(
                        label = "Save", icon = Icons.Default.Add,
                    )),
                )
            }
        }
        compose.onNodeWithContentDescription("More actions").performClick()
        compose.waitForIdle()
        compose.runOnIdle { com.nuvio.app.controller.KeyboardFocus.arm() }
        compose.onNodeWithContentDescription("Save").requestFocus()
        compose.onNodeWithText("Save").assertExists()
        compose.mainClock.autoAdvance = false
        try {
            compose.onNodeWithContentDescription("More actions").performClick()
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithContentDescription("Save").assertExists().assertIsNotEnabled()
                .performMouseInput { enter(center) }
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("Save").assertDoesNotExist()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    @Test fun compact_navigation_exposes_hidden_labels_on_hover_and_spatial_focus() {
        compose.setContent {
            NuvioTheme {
                DesktopNavigationBar(
                    items = listOf("Home", "Search", "Library", "Settings", "Downloads", "Profiles").mapIndexed { index, label ->
                        FloatingNavigationItem(label = label, icon = Icons.Default.Home, selected = index == 0, onClick = {})
                    },
                    navBarStyle = com.nuvio.app.features.settings.NavBarStyle.COMPACT,
                    modifier = Modifier.width(600.dp),
                )
            }
        }
        val downloads = compose.onNodeWithContentDescription("Downloads")
        downloads.performMouseInput { enter(center) }
        compose.onNodeWithText("Downloads").assertExists()
        downloads.performMouseInput { exit() }
        com.nuvio.app.controller.ControllerManager.notifyNavigationInput()
        compose.runOnIdle {
            assertTrue(com.nuvio.app.controller.ControllerFocusEngine.focusNavigationItem("top_nav_downloads"))
        }
        compose.onNodeWithText("Downloads").assertExists()
    }

    @Test fun menu_availability_tracks_the_production_host_and_clears_on_gate_disposal() {
        val mounted = mutableStateOf(false)
        val player = mutableStateOf(false)
        val history = mutableStateOf(false)
        val busy = mutableStateOf(false)
        var called = 0
        compose.setContent {
            if (mounted.value) DesktopMenuActionHost({ busy.value }, !player.value, history.value) { called++ }
        }
        compose.runOnIdle { assertFalse(DesktopMenuActions.enabled(DesktopMenuCommand.Downloads)); mounted.value = true }
        compose.runOnIdle {
            assertTrue(DesktopMenuActions.enabled(DesktopMenuCommand.Downloads))
            assertFalse(DesktopMenuActions.enabled(DesktopMenuCommand.Back))
            player.value = true
            history.value = true
        }
        compose.runOnIdle {
            assertFalse(DesktopMenuActions.enabled(DesktopMenuCommand.Downloads))
            assertTrue(DesktopMenuActions.enabled(DesktopMenuCommand.Back))
            player.value = false
            DesktopMenuActions.platformModalOpen = true
        }
        compose.runOnIdle {
            assertFalse(DesktopMenuActions.enabled(DesktopMenuCommand.Downloads))
            assertTrue(DesktopMenuActions.enabled(DesktopMenuCommand.Back))
            DesktopMenuActions.invoke(DesktopMenuCommand.Downloads)
            assertEquals(0, called)
            DesktopMenuActions.platformModalOpen = false
            busy.value = true
            DesktopMenuActions.invoke(DesktopMenuCommand.Back)
            assertEquals(0, called)
        }
        compose.runOnIdle { assertFalse(DesktopMenuActions.enabled(DesktopMenuCommand.Back)); mounted.value = false }
        compose.runOnIdle {
            assertTrue(DesktopMenuActions.actions.isEmpty())
            assertFalse(DesktopMenuActions.enabled(DesktopMenuCommand.Back))
        }
    }

    @Test fun menu_publication_keeps_callbacks_stable_and_reads_the_latest_state() {
        val version = mutableIntStateOf(0)
        val switching = mutableStateOf(false)
        var calledVersion = -1
        compose.setContent {
            val current = version.intValue
            DesktopMenuActionHost(isProfileSwitching = { switching.value || current < 0 }, shellAvailable = true, canGoBack = false) {
                calledVersion = current
            }
        }
        compose.waitForIdle()
        val original = DesktopMenuActions.actions
        val provider = DesktopMenuActions.isProfileSwitching
        var invalidations = 0
        val observer = androidx.compose.runtime.snapshots.SnapshotStateObserver { it() }
        observer.start()
        observer.observeReads(Unit, { invalidations++ }) { DesktopMenuActions.enabled(DesktopMenuCommand.Downloads) }
        compose.runOnIdle { version.intValue++ }
        compose.runOnIdle {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            assertEquals(0, invalidations, "Replacing an equivalent callback must not invalidate menu availability")
            observer.stop()
            observer.clear()
            assertSame(original, DesktopMenuActions.actions)
            assertSame(provider, DesktopMenuActions.isProfileSwitching)
            DesktopMenuActions.invoke(DesktopMenuCommand.Downloads)
            assertEquals(1, calledVersion)
            switching.value = true
            DesktopMenuActions.invoke(DesktopMenuCommand.Downloads)
            assertEquals(1, calledVersion)
        }
    }
}
