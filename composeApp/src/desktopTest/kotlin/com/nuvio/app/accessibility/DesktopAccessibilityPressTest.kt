@file:Suppress("INVISIBLE_REFERENCE", "INVISIBLE_MEMBER")

package com.nuvio.app.accessibility

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.platform.PlatformComponent
import androidx.compose.ui.platform.a11y.ComposeAccessible
import androidx.compose.ui.platform.a11y.ComposeSceneAccessibility
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsOwner
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.InternalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.DesktopComposeTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.unit.dp
import com.nuvio.app.AppEnvironment
import com.nuvio.app.features.details.components.DetailActionButtons
import com.nuvio.app.features.home.MetaPreview
import com.nuvio.app.features.home.components.HomeHeroSection
import com.nuvio.app.features.player.MiniPlayerDock
import com.nuvio.app.features.player.MiniPlayerPlaybackState
import com.nuvio.app.features.profiles.NuvioProfile
import com.nuvio.app.features.profiles.ProfilePickerBody
import com.nuvio.app.features.settings.SettingsNavigationRow
import com.nuvio.app.features.settings.TrackingPickerOption
import com.nuvio.app.features.settings.TrackingPickerOptionRow
import com.nuvio.app.features.streams.StreamBadgePlacement
import com.nuvio.app.features.streams.StreamCard
import com.nuvio.app.features.streams.StreamItem
import java.awt.Canvas
import javax.accessibility.Accessible
import javax.accessibility.AccessibleAction
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleRole
import javax.accessibility.AccessibleState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.compose_action_pause
import org.jetbrains.compose.resources.getString
import org.jetbrains.skiko.MainUIDispatcher
import org.junit.After
import org.junit.Rule

@OptIn(InternalComposeUiApi::class, InternalTestApi::class)
class DesktopAccessibilityPressTest {
    @get:Rule
    val compose = createComposeRule()
    private lateinit var bridge: ComposeSceneAccessibility
    private lateinit var owner: SemanticsOwner

    private fun show(content: @Composable () -> Unit) {
        // Match screen startup, including the image loader factory, before any
        // artwork can initialize the shared image loader.
        compose.setContent { AppEnvironment { content() } }
        // Let the window's initial focus placement finish before exercising a
        // scroll or an explicitly unfocused scene.
        compose.mainClock.advanceTimeBy(250)
        compose.waitForIdle()
        val root = compose.onAllNodes(androidx.compose.ui.test.isRoot()).fetchSemanticsNodes().first()
        compose.runOnIdle {
            owner = requireNotNull(root.layoutNode.owner).semanticsOwner
            // The runner is headless. Use the production bridge and semantics owner;
            // only the window's screen position and density come from an empty host.
            bridge = ComposeSceneAccessibility(
                PlatformComponent.Empty, MainUIDispatcher,
                isWindowLevel = true, sceneRoot = { Canvas() },
            )
            bridge.onSemanticsOwnerAppended(owner)
        }
    }

    @After
    fun closeBridge() {
        if (::bridge.isInitialized) compose.runOnIdle { bridge.onSemanticsOwnerRemoved(owner) }
    }

    // Do not query getAccessibleAction() before pressing. The native button peer
    // calls the context as AccessibleAction directly.
    private fun context(label: String, clickable: Boolean = true): AccessibleContext {
        fun find(accessible: Accessible): AccessibleContext? {
            val context = accessible.accessibleContext ?: return null
            val matches = context.accessibleName?.contains(label) == true ||
                context.accessibleDescription?.contains(label) == true
            val hasClick = (accessible as? ComposeAccessible)?.semanticsConfig
                ?.contains(SemanticsActions.OnClick) == true
            if (matches && (!clickable || hasClick)) return context
            for (index in 0 until context.accessibleChildrenCount) {
                val child = context.getAccessibleChild(index) ?: continue
                find(child)?.let { return it }
            }
            return null
        }
        bridge.onSemanticsChange(owner)
        return requireNotNull(find(bridge.sceneAccessibleContext.getAccessibleChild(0))) { "Missing control: $label" }
    }

    @Test
    fun aDirectPressDoesNotRequireAnActionQueryFirst() {
        var presses = 0
        show { Text("Open", Modifier.clickable { presses++ }) }
        compose.runOnIdle {
            assertTrue((context("Open") as AccessibleAction).doAccessibleAction(0))
            assertEquals(1, presses)
        }
    }

    @Test
    fun disabledAndInvalidPressesDoNothing() {
        var presses = 0
        val enabled = mutableStateOf(true)
        show { Column { Text("Open", Modifier.clickable(enabled = enabled.value) { presses++ }) } }
        compose.runOnIdle {
            val control = context("Open") as AccessibleAction
            assertFalse(control.doAccessibleAction(-1))
            assertFalse(control.doAccessibleAction(99))
            enabled.value = false
        }
        compose.runOnIdle {
            assertFalse((context("Open") as AccessibleAction).doAccessibleAction(0))
            assertEquals(0, presses)
        }
    }

    @Test
    fun actionQueriesAlsoWorkBeforeTheActionGetter() {
        show { Text("Open", Modifier.clickable {}) }
        compose.runOnIdle {
            val control = context("Open") as AccessibleAction
            assertEquals(1, control.accessibleActionCount)
            assertEquals(AccessibleAction.CLICK, control.getAccessibleActionDescription(0))
            assertEquals(null, control.getAccessibleActionDescription(-1))
            assertEquals(null, control.getAccessibleActionDescription(99))
        }
    }

    @Test
    fun profilePickerPressSelectsTheProfile() {
        val selected = mutableListOf<Int>()
        show {
            Column {
                ProfilePickerBody(
                    profiles = listOf(NuvioProfile(profileIndex = 1, name = "Guest")),
                    isLoaded = true, isTabletLayout = true, interactionEnabled = true,
                    isEditMode = false, onEditModeChange = {},
                    titleAlpha = { 1f }, titleOffset = { 0f }, manageAlpha = { 1f },
                    onProfileClick = { selected += it.profileIndex }, onAddProfile = {},
                    onHoverChange = { _, _ -> },
                )
            }
        }
        compose.runOnIdle {
            assertTrue((context("Guest") as AccessibleAction).doAccessibleAction(0))
            assertEquals(listOf(1), selected)
        }
    }

    @Test
    fun homePressOpensTheTitleThroughSemantics() {
        val opened = mutableListOf<String>()
        show {
            HomeHeroSection(
                items = listOf(MetaPreview(id = "home-press", type = "movie", name = "Title")),
                onItemClick = { opened += it.id },
            )
        }
        compose.runOnIdle {
            assertTrue((context("Title") as AccessibleAction).doAccessibleAction(0))
            assertEquals(listOf("home-press"), opened)
        }
    }

    @Test
    fun detailsPressPlaysTheTitle() {
        var plays = 0
        show { DetailActionButtons(playLabel = "Play", onPlayClick = { plays++ }) }
        compose.runOnIdle {
            assertTrue((context("Play") as AccessibleAction).doAccessibleAction(0))
            assertEquals(1, plays)
        }
    }

    @Test
    fun sourcePressSelectsTheSource() {
        var selected = 0
        show {
            StreamCard(
                stream = StreamItem(name = "Source", addonName = "Test", addonId = "test"),
                enabled = true, appendInstantServiceToDefaultName = false,
                showFileSizeBadges = false, showAddonLogo = false,
                badgePlacement = StreamBadgePlacement.BOTTOM, onClick = { selected++ },
            )
        }
        compose.runOnIdle {
            assertTrue((context("Source") as AccessibleAction).doAccessibleAction(0))
            assertEquals(1, selected)
        }
    }

    @Test
    fun playerPressPausesPlayback() {
        var pauses = 0
        val pause = runBlocking { getString(Res.string.compose_action_pause) }
        show {
            MiniPlayerDock(
                state = MiniPlayerPlaybackState(title = "Title", isPlaying = true),
                canPlayNextEpisode = false, onTogglePlayback = { pauses++ },
                onSeekForward = {}, onPlayNextEpisode = {}, onClose = {},
            )
        }
        compose.runOnIdle {
            assertTrue((context(pause) as AccessibleAction).doAccessibleAction(0))
            assertEquals(1, pauses)
        }
    }

    @Test
    fun settingsPressOpensThePageTwiceWithoutPointerInput() {
        var opened = 0
        show { SettingsNavigationRow("Playback", null, isTablet = true, onClick = { opened++ }) }
        compose.runOnIdle {
            val control = context("Playback") as AccessibleAction
            assertTrue(control.doAccessibleAction(0))
            assertTrue(control.doAccessibleAction(0))
            assertEquals(2, opened)
        }
    }

    @Test
    fun settingsNameIncludesTheSummaryBeforeCheckingAndEveryLaterStatus() {
        val status = mutableStateOf<String?>(null)
        var opened = 0
        show {
            SettingsNavigationRow(
                title = "Check for updates",
                description = "Version 1.1.39.2 (build 3902)\nPublic feed\nLast checked: Never",
                isTablet = true,
                trailingContent = status.value?.let { label -> { Text(label) } },
                onClick = { opened++ },
            )
        }
        for (label in listOf(null, "Checking for updates", "Up to date", "Update available: 1.1.40.1")) {
            compose.runOnIdle { status.value = label }
            compose.runOnIdle {
                val control = context("Check for updates")
                val name = control.accessibleName.orEmpty()
                for (part in listOfNotNull("Check for updates", "1.1.39.2", "3902", "Public feed", "Last checked: Never", label)) {
                    assertTrue(name.contains(part), "$part missing from $name")
                }
                assertEquals(AccessibleRole.PUSH_BUTTON, control.accessibleRole)
                assertTrue((control as AccessibleAction).doAccessibleAction(0))
            }
        }
        assertEquals(4, opened)
    }

    @Test
    fun systemUpdateRowHasAnExplicitCompleteNameBeforeCheckingAndInEveryLaterState() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        var checked = kotlinx.coroutines.CompletableDeferred<Result<com.nuvio.app.features.updater.AppUpdate>>()
        val controller = com.nuvio.app.features.updater.AppUpdaterController(scope,
            preferences = com.nuvio.app.features.updater.UpdatePreferences(readChannel = { null }, writeChannel = {}, writeIgnoredTag = {}, readAutoDailyCheck = { false }, writeAutoDailyCheck = {}, readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {}, readLastWhatsNewVersion = { "1.1.39.2" }, writeLastWhatsNewVersion = {}, persistDefaults = false),
            updaterEnabled = true, usesForkFeed = true,
            localForkVersion = com.nuvio.app.features.updater.NuvioRoidVersion.parse("1.1.39.2")!!,
            fetchUpdate = { checked.await() }, readIgnoredTag = { null }, readSignatureKind = { null },
            notesArchive = com.nuvio.app.features.updater.ReleaseNotesArchive(read = { null }, write = {}),
        )
        fun assertName(status: String? = null) {
            compose.onNodeWithContentDescription("Check for updates", substring = true).assertExists()
            compose.runOnIdle {
                val control = context("Check for updates")
                val name = control.accessibleName.orEmpty()
                for (part in listOfNotNull("Check for updates", "Version", "Last checked:", status)) {
                    assertTrue(name.contains(part), "$part missing from $name")
                }
                assertEquals(AccessibleRole.PUSH_BUTTON, control.accessibleRole)
            }
        }
        try {
            show {
                androidx.compose.runtime.CompositionLocalProvider(com.nuvio.app.features.updater.LocalAppUpdaterController provides controller) {
                    com.nuvio.app.features.settings.SystemUpdatesSection(true, { controller.checkForUpdates(true, false) }, {})
                }
            }
            assertName("never")
            for (version in listOf("1.1.40.1", "1.1.39.2", null)) {
                checked = kotlinx.coroutines.CompletableDeferred()
                compose.runOnIdle { controller.checkForUpdates(true, false) }
                assertName("Checking…")
                compose.runOnIdle {
                    checked.complete(if (version == null) Result.failure(IllegalStateException("offline")) else Result.success(
                        com.nuvio.app.features.updater.AppUpdate(version, "Update", "Notes", null, "update.dmg", "https://updates.example/update.dmg", 10, "a".repeat(64), version)))
                }
                assertName(when (version) { "1.1.40.1" -> "Update 1.1.40.1 available"; "1.1.39.2" -> "Up to date"; else -> null })
            }
        } finally { runBlocking { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin() } }
    }

    @Test
    fun disabledSettingsRowsStillExposeTheirDescriptionAndTrailingText() {
        show {
            SettingsNavigationRow(
                title = "Playback", description = "Choose how video plays", enabled = false, isTablet = true,
                trailingContent = { Text("Current engine") }, onClick = {},
            )
        }
        compose.runOnIdle {
            val control = context("Playback")
            val name = control.accessibleName.orEmpty()
            assertTrue(name.contains("Choose how video plays"), name)
            assertTrue(name.contains("Current engine"), name)
            assertEquals(AccessibleRole.PUSH_BUTTON, control.accessibleRole)
            assertFalse((control as AccessibleAction).doAccessibleAction(0))
        }
    }

    @Test
    fun selectedSettingsOptionsKeepTheirNameAndExposeSelectionAsState() {
        val selected = mutableStateOf(true)
        var opened = 0
        show {
            TrackingPickerOptionRow(
                option = TrackingPickerOption("current", "Preferred engine", "Use the current playback engine"),
                selected = selected.value, isTablet = true, onClick = { opened++ },
            )
        }
        for (value in listOf(true, false)) {
            compose.runOnIdle { selected.value = value }
            compose.runOnIdle {
                val control = context("Preferred engine")
                val name = control.accessibleName.orEmpty()
                assertTrue(name.contains("Use the current playback engine"), name)
                assertEquals(value, control.accessibleStateSet.contains(AccessibleState.SELECTED))
                assertEquals(AccessibleRole.PUSH_BUTTON, control.accessibleRole)
                assertTrue((control as AccessibleAction).doAccessibleAction(0))
            }
        }
        assertEquals(2, opened)
    }

    @Test
    fun removedControlsCannotBePressedThroughARetainedContext() {
        var presses = 0
        val visible = mutableStateOf(true)
        show { if (visible.value) Text("Open", Modifier.clickable { presses++ }) }
        lateinit var retained: AccessibleAction
        compose.runOnIdle {
            val control = context("Open")
            retained = requireNotNull(control.accessibleAction)
            visible.value = false
        }
        compose.runOnIdle {
            bridge.onSemanticsChange(owner)
            bridge.sceneAccessibleContext.getAccessibleChild(0).accessibleContext.accessibleChildrenCount
            assertFalse(retained.doAccessibleAction(0))
            assertEquals(0, presses)
        }
    }

    @Test
    fun pressesWorkWithAndWithoutSceneFocus() {
        var presses = 0
        show { Text("Open", Modifier.clickable { presses++ }) }
        compose.runOnIdle {
            val focus = (compose as DesktopComposeTestRule).scene.focusManager
            focus.releaseFocus()
            assertFalse(focus.hasFocus)
            assertTrue((context("Open") as AccessibleAction).doAccessibleAction(0))
            assertTrue(focus.takeFocus(FocusDirection.Next))
            assertTrue(focus.hasFocus)
            assertTrue((context("Open") as AccessibleAction).doAccessibleAction(0))
            assertEquals(2, presses)
        }
    }

    @Test
    fun aPressUsesTheLatestCallbackAfterRecomposition() {
        val version = mutableStateOf(1)
        val presses = mutableListOf<Int>()
        show {
            val current = version.value
            Text("Open", Modifier.clickable { presses += current })
        }
        compose.runOnIdle {
            assertTrue((context("Open") as AccessibleAction).doAccessibleAction(0))
            version.value = 2
        }
        compose.runOnIdle {
            assertTrue((context("Open") as AccessibleAction).doAccessibleAction(0))
            assertEquals(listOf(1, 2), presses)
        }
    }

    @Test
    fun textFieldsStillAcceptFocusAndTextThroughTheBridge() {
        val value = mutableStateOf("")
        show {
            OutlinedTextField(
                value = value.value, onValueChange = { value.value = it },
                modifier = Modifier.semantics { contentDescription = "Search" },
            )
        }
        compose.runOnIdle {
            val field = context("Search", clickable = false)
            field.accessibleComponent.requestFocus()
            field.accessibleEditableText.setTextContents("Title")
        }
        compose.runOnIdle { assertEquals("Title", value.value) }
        compose.onNodeWithText("Title").assertExists()
        compose.onNodeWithContentDescription("Search").assertIsFocused()
    }

    @Test
    fun listsStillScrollAndRowsCanBeSelectedThroughTheBridge() {
        val scroll = ScrollState(0)
        val selected = mutableListOf<Int>()
        show {
            Column(Modifier.height(120.dp).verticalScroll(scroll).semantics { contentDescription = "Sources" }) {
                repeat(20) { index ->
                    Text("Source $index", Modifier.height(40.dp).clickable { selected += index })
                }
            }
        }
        compose.runOnIdle {
            val list = context("Sources", clickable = false)
            val bar = list.getAccessibleChild(list.accessibleChildrenCount - 1).accessibleContext
            assertTrue(bar.accessibleValue.setCurrentAccessibleValue(80))
        }
        compose.waitForIdle()
        compose.runOnIdle {
            assertTrue(scroll.value > 0)
            assertTrue((context("Source 3") as AccessibleAction).doAccessibleAction(0))
            assertEquals(listOf(3), selected)
        }
    }

    @Test
    fun pointerClicksStillActivateTheSameControlOnce() {
        var presses = 0
        show { Text("Open", Modifier.clickable { presses++ }) }
        compose.onNodeWithText("Open").performMouseInput { click() }
        compose.runOnIdle { assertEquals(1, presses) }
    }

    @Test
    fun aPressDuringRemovalDoesNothingBeforeBridgeSync() {
        var presses = 0
        val visible = mutableStateOf(true)
        show { if (visible.value) Text("Open", Modifier.clickable { presses++ }) }
        lateinit var retained: AccessibleAction
        compose.runOnIdle {
            retained = requireNotNull(context("Open").accessibleAction)
            visible.value = false
        }
        compose.runOnIdle {
            // The native system can retain a context while a screen is closing,
            // before the bridge has received its next semantics notification.
            assertFalse(retained.doAccessibleAction(0))
            assertEquals(0, presses)
        }
    }

    private fun hitName(label: String): String? {
        val target = context(label) as javax.accessibility.AccessibleComponent
        val b = target.bounds
        val hit = bridge.sceneAccessibleContext.getAccessibleAt(java.awt.Point(b.x + b.width / 2, b.y + b.height / 2))
        return hit?.accessibleContext?.accessibleName ?: hit?.javaClass?.name
    }

    @Test
    fun aPointOnAButtonFindsTheButton() {
        show { Column { Text("Top", Modifier.height(40.dp)); Text("Open", Modifier.clickable { }) } }
        compose.runOnIdle { assertEquals("Open", hitName("Open")) }
    }

    @Test
    fun aPointOnAButtonFindsTheButtonWhileAPopupShows() {
        show {
            Column {
                Text("Top", Modifier.height(40.dp))
                Text("Open", Modifier.clickable { })
                androidx.compose.ui.window.Popup(
                    properties = androidx.compose.ui.window.PopupProperties(focusable = false),
                ) { Text("Tip") }
            }
        }
        compose.runOnIdle {
            compose.onAllNodes(androidx.compose.ui.test.isRoot()).fetchSemanticsNodes().forEach { root ->
                val o = requireNotNull(root.layoutNode.owner).semanticsOwner
                if (o !== owner) bridge.onSemanticsOwnerAppended(o)
            }
            assertEquals("Open", hitName("Open"))
        }
    }

    @Test
    fun aClickableWithoutARoleIsAButton() {
        show { Text("Posters", Modifier.clickable { }) }
        compose.runOnIdle {
            assertEquals(javax.accessibility.AccessibleRole.PUSH_BUTTON, context("Posters").accessibleRole)
        }
    }

    @Test
    fun plainTextStaysText() {
        show { Text("Season 1") }
        compose.runOnIdle {
            assertEquals(javax.accessibility.AccessibleRole.LABEL, context("Season 1", clickable = false).accessibleRole)
        }
    }

    @Test
    fun aButtonDrawnOverAFullWindowBackgroundIsFound() {
        show {
            Box(Modifier.fillMaxSize()) {
                Box(
                    Modifier.fillMaxSize()
                        .background(Color.Black),
                )
                Column {
                    Text("Top", Modifier.height(40.dp))
                    Text("Guest", Modifier.clickable { })
                }
            }
        }
        compose.runOnIdle { assertEquals("Guest", hitName("Guest")) }
    }

    @Test
    fun aHeaderDrawnOverAScrollingListIsFound() {
        show {
            Box(Modifier.fillMaxSize()) {
                Column(Modifier.verticalScroll(ScrollState(0))) {
                    repeat(30) { Text("Row $it", Modifier.height(40.dp).clickable { }) }
                }
                Text(
                    "Back",
                    Modifier.background(Color.Black).height(40.dp).clickable { },
                )
            }
        }
        compose.runOnIdle { assertEquals("Back", hitName("Back")) }
    }
}

