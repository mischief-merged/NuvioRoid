package com.nuvio.app.features.downloads

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import com.nuvio.app.features.profiles.ProfileRepository
import androidx.compose.ui.test.hasText
import com.nuvio.app.core.storage.DesktopStorage
import java.nio.file.Files
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performClick
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.details.components.DownloadChoicesDialog
import com.nuvio.app.features.debrid.DebridStreamLanguage
import com.nuvio.app.features.settings.DownloadSettingsContent
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DownloadProfilesUiTest {
    @get:Rule val compose = createComposeRule()
    private val profile = 9_916_102

    @Before fun use_test_storage() {
        DesktopStorage.setRootDirForTest(Files.createTempDirectory("download-profile-screen-test"))
    }
    @After fun restore_storage() { DesktopStorage.setRootDirForTest(null) }

    @Test fun chooser_shows_sizes_and_saves_dont_ask_again() {
        val choices = SeasonDownloadChoices(profile)
        var confirmed: SeasonDownloadDefaults? = null
        compose.setContent {
            NuvioTheme {
                DownloadChoicesDialog(choices, "Choose download", "Choose a profile", { confirmed = it }, {}, movie = true)
            }
        }
        compose.onNodeWithText("Laptop").assertIsDisplayed()
        compose.onNodeWithText("About 1.0 GB to 2.0 GB").assertIsDisplayed()
        compose.onNodeWithText("TV").performClick()
        compose.onNodeWithText("Don't ask again").performScrollTo().performClick()
        compose.onNodeWithText("Download").performClick()
        compose.waitUntil { confirmed != null }
        assertEquals(DownloadProfile.tv.choices, confirmed)
        assertFalse(DownloadProfilesRepository.load(profile).askEachTime)
    }

    @Test fun settings_switch_changes_the_same_ask_preference() {
        compose.setContent { NuvioTheme { DownloadSettingsContent(profileId = profile, isTablet = true) } }
        compose.waitUntil { compose.onAllNodes(androidx.compose.ui.test.hasText("Ask which profile each time")).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Ask which profile each time").performClick()
        compose.waitUntil { !DownloadProfilesRepository.load(profile).askEachTime }
    }

    @Test fun opening_advanced_and_downloading_keeps_the_selected_profile() {
        val choices = SeasonDownloadChoices(profile)
        choices.selectProfile("tv")
        var confirmed: SeasonDownloadDefaults? = null
        compose.setContent {
            NuvioTheme { DownloadChoicesDialog(choices, "Choose download", "Choose a profile", { confirmed = it }, {}) }
        }
        compose.onNodeWithText("Advanced").performScrollTo().performClick()
        compose.onNodeWithText("Download").performClick()
        compose.waitUntil { confirmed != null }
        assertEquals(DownloadProfile.tv.choices, confirmed)
    }

    @Test fun changing_only_the_language_in_advanced_keeps_the_laptop_size_range() {
        val choices = SeasonDownloadChoices(profile)
        var confirmed: SeasonDownloadDefaults? = null
        compose.setContent {
            NuvioTheme { DownloadChoicesDialog(choices, "Choose download", "Choose a profile", { confirmed = it }, {}) }
        }
        compose.onNodeWithText("Advanced").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Download audio language").performClick()
        compose.onNodeWithText(DebridStreamLanguage.EN.label).performScrollTo().performClick()
        compose.onNodeWithText("Download").performClick()
        compose.waitUntil { confirmed != null }
        assertEquals(DownloadProfile.laptop.choices.copy(audioLanguage = DebridStreamLanguage.EN), confirmed)
    }

    @Test fun explicitly_picking_best_available_in_advanced_clears_the_laptop_size_range() {
        val choices = SeasonDownloadChoices(profile)
        var confirmed: SeasonDownloadDefaults? = null
        compose.setContent {
            NuvioTheme { DownloadChoicesDialog(choices, "Choose download", "Choose a profile", { confirmed = it }, {}) }
        }
        compose.onNodeWithText("Advanced").performScrollTo().performClick()
        compose.onNodeWithContentDescription("Quality").performClick()
        compose.onAllNodesWithText("Best available").onLast().performClick()
        compose.onNodeWithText("Download").performClick()
        compose.waitUntil { confirmed != null }
        assertEquals(DownloadProfile.best.choices, confirmed)
    }

    @Test fun a_closest_larger_source_is_marked_in_the_profile_row() {
        compose.setContent {
            NuvioTheme {
                DownloadProfileRows(listOf(DownloadProfile.laptop), "laptop", {}, movie = true,
                    previewSizes = mapOf("laptop" to 2_200_000_000))
            }
        }
        compose.onNodeWithText("About 2.2 GB · Above size range").assertIsDisplayed()
    }

    @Test fun a_download_row_marks_a_late_size_even_when_the_chooser_was_skipped() {
        val realBackend = DownloadsRepository.backend
        val backend = DownloadsScreenTest.FakeBackend()
        val owner = ProfileRepository.activeProfileId
        DownloadProfilesRepository.setAsk(owner, false)
        val original = testDownload(1, DownloadStatus.Downloading, id = "late-size").copy(totalBytes = null)
        backend.payload = "{\"items\":" + Json.encodeToString(listOf(original)) + "}"
        runBlocking { DownloadSizeTargets.record(owner, original.id, DownloadSizeTarget(700_000_000)) }
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
        try {
            compose.setContent { NuvioTheme { DownloadsScreenContent({}, {}, showAutoDownloads = false) } }
            compose.waitUntil(5_000) { backend.progress.containsKey(original.id) }
            compose.waitForIdle()
            compose.onNodeWithText("Above size range").assertDoesNotExist()
            backend.progress.getValue(original.id)(10, 800_000_000)
            compose.waitUntil(5_000) { compose.onAllNodes(hasText("Above size range")).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Above size range").assertIsDisplayed()
        } finally {
            DownloadsRepository.clearLocalState()
            DownloadsRepository.backend = realBackend
        }
    }
}
