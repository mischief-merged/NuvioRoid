package com.nuvio.app.features.updater

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nuvio.app.core.ui.NuvioTheme
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

class UpdaterRunUiTest {
    @get:Rule val compose = createComposeRule()
    private val update = AppUpdate("1.1.40.1", "Update", "## Fixed\n- Read [FORK.md](https://example.test).", null, "update.dmg", "https://updates.example/update.dmg", 10)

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
