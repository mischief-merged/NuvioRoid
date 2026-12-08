package com.nuvio.app.features.downloads

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.details.MetaDetails
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SurpriseMeSectionTest {
    @org.junit.After
    fun resetKeyboardFocus() { com.nuvio.app.controller.ControllerManager.forceDeactivateController() }

    @get:Rule
    val compose = createComposeRule()

    private class FakeSurpriseController : SurpriseMeController {
        override val enabled = MutableStateFlow(false)
        override val targetCount = MutableStateFlow(SurpriseMeDefaults.DefaultCount)
        override val picks = MutableStateFlow<List<SurprisePick>>(emptyList())
        override val status = MutableStateFlow(SurpriseMeStatus.Idle)
        override val autoDownloadOffer = MutableStateFlow<SurpriseSeriesAutoDownloadOffer?>(null)

        var checks = 0
        val watchedKeys = mutableListOf<String>()
        val skippedKeys = mutableListOf<String>()
        val undoneKeys = mutableListOf<String>()
        val dismissedOffers = mutableListOf<Int>()

        override fun setEnabled(profileId: Int, enabled: Boolean) {
            this.enabled.value = enabled
        }

        override fun setTargetCount(profileId: Int, count: Int) {
            targetCount.value = count
        }

        override fun checkNow() {
            checks++
        }

        override fun watchPick(profileId: Int, pickKey: String) {
            watchedKeys += pickKey
        }

        override fun skipPick(profileId: Int, pickKey: String) {
            skippedKeys += pickKey
            picks.value = picks.value.map {
                if (it.pickKey == pickKey) it.copy(status = SurprisePickStatus.PendingSkip) else it
            }
        }

        override fun undoSkip(profileId: Int, pickKey: String) {
            undoneKeys += pickKey
            picks.value = picks.value.map {
                if (it.pickKey == pickKey) it.copy(status = SurprisePickStatus.Active) else it
            }
        }

        override fun deleteSkippedNow(profileId: Int, pickKey: String) = Unit

        override fun dismissAutoDownloadOffer(profileId: Int) {
            dismissedOffers += profileId
            autoDownloadOffer.value = null
        }
    }

    private class FakeAutoController : AutoDownloadController {
        override val rules = MutableStateFlow(emptyList<AutoDownloadRule>())
        override val statuses = MutableStateFlow(emptyMap<String, AutoDownloadStatus>())
        override val storageLimitGb = MutableStateFlow<Int?>(50)
        override val removals = MutableStateFlow(emptyList<AutoDownloadRemoval>())
        override val usesSystemTrash = true
        val savedRules = mutableListOf<String>()

        override fun save(profileId: Int, meta: MetaDetails, keepCount: Int, scope: AutoDownloadScope, deleteAfterWatching: Boolean) {
            savedRules += meta.id
        }

        override fun turnOff(profileId: Int, ruleKey: String) = Unit
        override fun setStorageLimit(profileId: Int, limitGb: Int?) = Unit
        override fun keepDownload(profileId: Int, downloadId: String) = Unit
        override fun deleteDownloadNow(profileId: Int, downloadId: String) = Unit
        override fun checkNow() = Unit
    }

    @Test
    fun switch_count_watch_skip_undo_and_series_auto_download_offer_work() = runBlocking {
        val surprise = FakeSurpriseController()
        val auto = FakeAutoController()
        val opened = mutableListOf<String>()

        val movieItem = DownloadItem(
            id = "dl-m1",
            contentType = "movie",
            parentMetaId = "tt100",
            parentMetaType = "movie",
            videoId = "tt100",
            title = "Arrival",
            streamTitle = "1080p",
            providerName = "Addon",
            sourceUrl = "https://example.com/m1.mp4",
            localFileUri = "file:/downloads/m1.mp4",
            fileName = "m1.mp4",
            status = DownloadStatus.Completed,
            downloadedBytes = 1_000_000_000L,
            totalBytes = 1_000_000_000L,
            createdAtEpochMs = 1L,
            updatedAtEpochMs = 1L,
            surprisePick = true,
        )
        val downloadsFlow = MutableStateFlow(DownloadsUiState(items = listOf(movieItem)))

        surprise.picks.value = listOf(
            SurprisePick(
                identity = SurprisePickIdentity("movie", "tt100"),
                title = "Arrival",
                reason = SurprisePickReason(SurprisePickSource.TraktRecommendations),
                downloadId = "dl-m1",
            ),
        )
        surprise.autoDownloadOffer.value = SurpriseSeriesAutoDownloadOffer(
            parentMetaType = "series",
            parentMetaId = "tt200",
            title = "Severance",
            seasonNumber = 1,
            episodeNumber = 1,
            offeredAtEpochMs = 10L,
        )

        compose.setContent {
            NuvioTheme {
                SurpriseMeSection(
                    controller = surprise,
                    autoDownloads = auto,
                    profileId = 1,
                    downloads = downloadsFlow,
                    onOpenDownload = { opened += it.id },
                )
            }
        }

        // Switch starts off, count starts at 5 picks.
        val defaultCountLabel = getPluralString(Res.plurals.downloads_surprise_count_option, 5, 5)
        compose.onNodeWithText(defaultCountLabel).assertIsDisplayed()
        compose.onNode(
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch),
        ).performClick()
        assertTrue(surprise.enabled.value)

        // Change count to 3 picks.
        compose.onNodeWithText(getString(Res.string.downloads_surprise_change_count)).activateWithDownloadsRing()
        val threeLabel = getPluralString(Res.plurals.downloads_surprise_count_option, 3, 3)
        compose.onNode(hasAnyAncestor(isDialog()) and hasText(threeLabel)).activateWithDownloadsRing()
        assertEquals(3, surprise.targetCount.value)

        // Pick displays title, reason, and Watch + Skip actions.
        compose.onNodeWithText("Arrival").assertIsDisplayed()
        compose.onNodeWithText(getString(Res.string.downloads_surprise_reason_trakt)).assertIsDisplayed()

        compose.onNodeWithContentDescription(getString(Res.string.downloads_surprise_watch_description, "Arrival")).activateWithDownloadsRing()
        assertEquals(listOf("movie|tt100"), surprise.watchedKeys)
        assertEquals(listOf("dl-m1"), opened)

        compose.onNodeWithContentDescription(getString(Res.string.downloads_surprise_skip_description, "Arrival")).activateWithDownloadsRing()
        assertEquals(listOf("movie|tt100"), surprise.skippedKeys)
        compose.onNodeWithText(getString(Res.string.downloads_surprise_pick_removing_soon)).assertIsDisplayed()

        compose.onNodeWithContentDescription(getString(Res.string.downloads_surprise_undo_description, "Arrival")).activateWithDownloadsRing()
        assertEquals(listOf("movie|tt100"), surprise.undoneKeys)

        // Auto-download offer opens AutoDownloadDialog and saves rule.
        compose.onNodeWithText(getString(Res.string.downloads_surprise_offer_auto_title, "Severance")).assertIsDisplayed()
        compose.onNodeWithText(getString(Res.string.downloads_surprise_offer_auto_action)).activateWithDownloadsRing()
        compose.onNodeWithText(getString(Res.string.downloads_auto_dialog_title, "Severance")).assertIsDisplayed()
        compose.onNodeWithText(getString(Res.string.downloads_auto_turn_on)).activateWithDownloadsRing()
        assertEquals(listOf("tt200"), auto.savedRules)
    }
}
