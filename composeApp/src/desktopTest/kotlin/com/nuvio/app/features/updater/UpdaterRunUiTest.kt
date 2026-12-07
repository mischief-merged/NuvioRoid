package com.nuvio.app.features.updater

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.input.key.Key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import kotlinx.coroutines.cancelAndJoin
import com.nuvio.app.core.ui.NuvioTheme
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

class UpdaterRunUiTest {
    @get:Rule val compose = createComposeRule()
    private val update = AppUpdate("1.1.40.1", "Update", "## Fixed\n- Read [FORK.md](https://example.test).", null, "update.dmg", "https://updates.example/update.dmg", 10)

    @Test fun `deferred details explain the wait and keep a working restart button`() {
        var clicks = 0
        compose.setContent { NuvioTheme { UpdateDetailsSheet(AppUpdaterUiState(downloadedUpdatePath = "/test/update.dmg", deferredInstallReason = InstallBlockReason.VIDEO_PLAYING), update, { clicks++ }, {}) } }
        compose.onNodeWithText("Restart to update").performClick()
        assertEquals(1, clicks)
        compose.onNodeWithText("waiting until the video stops", substring = true).assertExists()
    }

    @Test fun `banner actions have explicit accessible names and button roles`() {
        compose.setContent { NuvioTheme { AppUpdateBanner(AppUpdaterUiState(isUpdateAvailable = true), update, {}, {}, {}, {}) } }
        for (name in listOf("Update details", "Download update", "Close")) {
            compose.onNodeWithContentDescription(name).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }
    }

    @Test fun `banner names and roles survive every download and install state`() {
        val state = mutableStateOf(AppUpdaterUiState(isUpdateAvailable = true))
        compose.setContent { NuvioTheme { AppUpdateBanner(state.value, update, {}, {}, {}, {}) } }
        for (next in listOf(
            AppUpdaterUiState(isUpdateAvailable = true),
            AppUpdaterUiState(isDownloading = true),
            AppUpdaterUiState(isDownloading = true, downloadProgress = 0.5f),
            AppUpdaterUiState(isVerifying = true),
            AppUpdaterUiState(downloadedUpdatePath = "/test/update.dmg"),
            AppUpdaterUiState(downloadedUpdatePath = "/test/update.dmg", deferredInstallReason = InstallBlockReason.DOWNLOAD_ACTIVE),
            AppUpdaterUiState(isInstalling = true),
            AppUpdaterUiState(isUpdateAvailable = true, errorMessage = "Try again"),
        )) {
            compose.runOnIdle { state.value = next }
            val names = mutableListOf("Update details")
            if (!next.isBusy) names += "Close"
            else compose.onNodeWithContentDescription("Close").assertDoesNotExist()
            if (next.isDownloading || next.isVerifying) names += "Cancel download"
            if (!next.isDownloading && !next.isVerifying && !next.isInstalling) names += if (next.downloadedUpdatePath == null) "Download update" else "Restart to update"
            for (name in names) compose.onNodeWithContentDescription(name).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }
    }

    @Test fun `sheet buttons stay named through progress deferred refusal and install`() {
        val state = mutableStateOf(AppUpdaterUiState())
        compose.setContent { NuvioTheme { UpdateDetailsSheet(state.value, update, {}, {}) } }
        for (next in listOf(AppUpdaterUiState(), AppUpdaterUiState(isDownloading = true), AppUpdaterUiState(isVerifying = true), AppUpdaterUiState(downloadedUpdatePath = "/test/image.dmg"), AppUpdaterUiState(downloadedUpdatePath = "/test/image.dmg", deferredInstallReason = InstallBlockReason.VIDEO_AND_DOWNLOAD), AppUpdaterUiState(isInstalling = true), AppUpdaterUiState(errorMessage = "Try again"))) {
            compose.runOnIdle { state.value = next }
            val names = mutableListOf("Close")
            if (next.isDownloading || next.isVerifying) names += "Cancel download"
            if (!next.isDownloading && !next.isVerifying && !next.isInstalling) names += if (next.downloadedUpdatePath == null) "Download update" else "Restart to update"
            for (name in names) compose.onNodeWithContentDescription(name).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }
    }

    @Test fun `tab moves from banner details to primary action then dismiss`() {
        compose.setContent { NuvioTheme { AppUpdateBanner(AppUpdaterUiState(isUpdateAvailable = true), update, {}, {}, {}, {}) } }
        val details = compose.onNodeWithContentDescription("Update details")
        details.performSemanticsAction(SemanticsActions.RequestFocus)
        details.assertIsFocused().performKeyInput { keyDown(Key.Tab); keyUp(Key.Tab) }
        val primary = compose.onNodeWithContentDescription("Download update")
        primary.assertIsFocused().performKeyInput { keyDown(Key.Tab); keyUp(Key.Tab) }
        compose.onNodeWithContentDescription("Close").assertIsFocused()
    }

    @Test fun `real release details show changes without manual install instructions`() {
        val notes = javaClass.getResource("/updater/release-1.1.39.2.md")!!.readText()
        compose.setContent { NuvioTheme { UpdateDetailsSheet(AppUpdaterUiState(), update.copy(notes = notes), {}, {}) } }
        compose.onNodeWithText("Surprise me", substring = true).assertExists()
        compose.onNodeWithText("Install (macOS", substring = true).assertDoesNotExist()
        compose.onNodeWithText("does not update itself", substring = true).assertDoesNotExist()
        compose.onNodeWithText("blocks the first launch", substring = true).assertDoesNotExist()
    }

    @Test fun `sheet primary action precedes dismiss in keyboard focus order`() {
        compose.setContent { NuvioTheme { UpdateDetailsSheet(AppUpdaterUiState(), update, {}, {}) } }
        val primary = compose.onNodeWithContentDescription("Download update")
        primary.performSemanticsAction(SemanticsActions.RequestFocus)
        primary.assertIsFocused().performKeyInput { keyDown(Key.Tab); keyUp(Key.Tab) }
        compose.onNodeWithContentDescription("Close").assertIsFocused()
    }

    @Test fun `new version sheet buttons have accessible names and roles`() {
        compose.setContent { NuvioTheme { WhatsNewSheet("1.1.40.1", emptyList(), {}) } }
        for (name in listOf("Close", "Got it")) {
            compose.onNodeWithContentDescription(name).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
        }
    }

    @Test fun `closing a busy details sheet keeps cancellation and the ready banner reachable`() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        val downloaded = kotlinx.coroutines.CompletableDeferred<Unit>()
        val verified = kotlinx.coroutines.CompletableDeferred<Unit>()
        val controller = AppUpdaterController(scope,
            preferences = UpdatePreferences(readChannel = { null }, writeChannel = {}, writeIgnoredTag = {}, readAutoDailyCheck = { false }, writeAutoDailyCheck = {}, readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {}, readLastWhatsNewVersion = { "1.1.39.2" }, writeLastWhatsNewVersion = {}, persistDefaults = false),
            updaterEnabled = true, usesForkFeed = true, localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!,
            fetchUpdate = { Result.success(update) }, readIgnoredTag = { null },
            downloadAsset = { _, _, _ -> downloaded.await(); Result.success("/test/update.dmg") },
            verifyAsset = { _, _ -> verified.await(); Result.success(Unit) },
            discardAsset = {}, readSignatureKind = { null },
            notesArchive = ReleaseNotesArchive(read = { null }, write = {}),
        )
        try {
            controller.checkForUpdates(true, false)
            controller.downloadUpdate()
            compose.setContent { NuvioTheme { AppUpdaterHost(controller, canShowWhatsNew = false) {} } }
            compose.onNodeWithContentDescription("Cancel download").assertExists()
            compose.onNodeWithContentDescription("Close").assertDoesNotExist()
            compose.onNodeWithContentDescription("Update details").performClick()
            compose.onNodeWithContentDescription("Close").performClick()
            compose.onNodeWithContentDescription("Cancel download").assertExists()
            compose.runOnIdle { downloaded.complete(Unit) }
            compose.onNodeWithContentDescription("Close").assertDoesNotExist()
            compose.onNodeWithContentDescription("Cancel download").assertExists()
            compose.runOnIdle { verified.complete(Unit) }
            compose.onNodeWithContentDescription("Restart to update").assertExists()
            compose.onNodeWithContentDescription("Close").performClick()
            compose.mainClock.advanceTimeBy(400)
            compose.onNodeWithContentDescription("Restart to update").assertDoesNotExist()
            compose.runOnIdle { controller.showBannerIfUpdateAvailable() }
            compose.onNodeWithContentDescription("Restart to update").assertExists()
        } finally {
            kotlinx.coroutines.runBlocking { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin() }
        }
    }

    @Test fun `closing cancelled details clears the message while keeping the banner available`() {
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        val controller = AppUpdaterController(scope,
            preferences = UpdatePreferences(readChannel = { null }, writeChannel = {}, writeIgnoredTag = {}, readAutoDailyCheck = { false }, writeAutoDailyCheck = {}, readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {}, readLastWhatsNewVersion = { "1.1.39.2" }, writeLastWhatsNewVersion = {}, persistDefaults = false),
            updaterEnabled = true, usesForkFeed = true, localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!,
            fetchUpdate = { Result.success(update) }, readIgnoredTag = { null }, readSignatureKind = { null },
            downloadAsset = { _, _, _ -> kotlinx.coroutines.CompletableDeferred<Unit>().await(); Result.success("/test/update.dmg") },
            notesArchive = ReleaseNotesArchive(read = { null }, write = {}),
        )
        try {
            controller.checkForUpdates(true, false)
            controller.downloadUpdate()
            controller.cancelDownload()
            compose.setContent { NuvioTheme { AppUpdaterHost(controller, canShowWhatsNew = false) {} } }
            compose.onNodeWithContentDescription("Update details").performClick()
            compose.onAllNodesWithContentDescription("Close").onLast().performClick()
            compose.runOnIdle {
                kotlin.test.assertFalse(controller.uiState.value.downloadCancelled)
                kotlin.test.assertTrue(controller.uiState.value.showDialog)
            }
            compose.onNodeWithContentDescription("Update details").performClick()
            compose.onNodeWithText("The update download was cancelled.", substring = true).assertDoesNotExist()
        } finally { kotlinx.coroutines.runBlocking { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin() } }
    }

    @Test fun `details say download before an image is staged`() {
        var clicks = 0
        compose.setContent { NuvioTheme { UpdateDetailsSheet(AppUpdaterUiState(), update, { clicks++ }, {}) } }
        compose.onNodeWithText("Download update").performClick()
        assertEquals(1, clicks)
        compose.onNodeWithText("Read FORK.md.").assertExists()
    }

    @Test fun `details say restart only after an image is verified`() {
        compose.setContent { NuvioTheme { UpdateDetailsSheet(AppUpdaterUiState(downloadedUpdatePath = "/test/update.dmg"), update, {}, {}) } }
        compose.onNodeWithText("Restart to update").assertExists()
    }

    @Test fun `banner says download and starts that action`() {
        var clicks = 0
        compose.setContent { NuvioTheme { AppUpdateBanner(AppUpdaterUiState(isUpdateAvailable = true), update, { clicks++ }, {}, {}, {}) } }
        compose.onNodeWithText("Download update").performClick()
        assertEquals(1, clicks)
    }

    @Test fun `banner says restart for a verified image`() {
        compose.setContent { NuvioTheme { AppUpdateBanner(AppUpdaterUiState(downloadedUpdatePath = "/test/update.dmg"), update, {}, {}, {}, {}) } }
        compose.onNodeWithText("Restart to update").assertExists()
    }

    @Test fun `banner offers cancellation during a download`() {
        var cancels = 0
        compose.setContent { NuvioTheme { AppUpdateBanner(AppUpdaterUiState(isDownloading = true, downloadProgress = 0.5f), update, {}, {}, {}, {}, { cancels++ }) } }
        compose.onNodeWithText("Cancel download").performClick()
        assertEquals(1, cancels)
    }

    @Test fun `details show progress and offer cancellation during a download`() {
        var cancels = 0
        compose.setContent { NuvioTheme { UpdateDetailsSheet(AppUpdaterUiState(isDownloading = true, downloadProgress = 0.5f), update, {}, {}, { cancels++ }) } }
        compose.onNodeWithText("Cancel download").performClick()
        assertEquals(1, cancels)
        compose.onNodeWithText("50", substring = true).assertExists()
    }
}
