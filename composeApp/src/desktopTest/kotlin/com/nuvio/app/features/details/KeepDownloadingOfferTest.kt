package com.nuvio.app.features.details

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nuvio.app.core.storage.DesktopStorage
import java.nio.file.Files
import org.junit.Before
import org.junit.After
import com.nuvio.app.features.downloads.DownloadProfile
import com.nuvio.app.features.downloads.DownloadProfilesRepository
import com.nuvio.app.features.downloads.DownloadKind
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.details.components.SeasonDownloadButton
import com.nuvio.app.features.details.components.SeasonNewEpisodesHint
import androidx.compose.foundation.layout.Column
import com.nuvio.app.features.downloads.AutoDownloadController
import com.nuvio.app.features.downloads.AutoDownloadMix
import com.nuvio.app.features.downloads.AutoDownloadRemoval
import com.nuvio.app.features.downloads.AutoDownloadRule
import com.nuvio.app.features.downloads.AutoDownloadScope
import com.nuvio.app.features.downloads.AutoDownloadStatus
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadStatus
import com.nuvio.app.features.downloads.KeepDownloadingLatestReleased
import com.nuvio.app.features.downloads.SeasonBatchRequest
import com.nuvio.app.features.downloads.SeasonBatchStart
import com.nuvio.app.features.downloads.autoDownloadRuleKey
import com.nuvio.app.features.downloads.testDownload
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.downloads_auto_turn_on
import nuvio.composeapp.generated.resources.downloads_season_icon_name
import nuvio.composeapp.generated.resources.downloads_season_menu_download
import nuvio.composeapp.generated.resources.downloads_season_button
import nuvio.composeapp.generated.resources.downloads_season_dialog_title
import nuvio.composeapp.generated.resources.downloads_season_keep_new
import nuvio.composeapp.generated.resources.downloads_season_not_automatic
import nuvio.composeapp.generated.resources.downloads_season_start
import nuvio.composeapp.generated.resources.episodes_season
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class KeepDownloadingOfferTest {
    @get:Rule
    val compose = createComposeRule()

    @Before fun use_test_storage() {
        DesktopStorage.setRootDirForTest(Files.createTempDirectory("keep-downloading-profiles-test"))
    }

    @After fun restore_storage() { DesktopStorage.setRootDirForTest(null) }

    private val profileId = 9_900_158
    private val autoDownloads = FakeAutoDownloads()
    private val requests = mutableListOf<SeasonBatchRequest>()
    private val downloads = MutableStateFlow(emptyList<DownloadItem>())

    private val released = MetaVideo(id = "show:1:1", title = "One", released = "2020-01-01T00:00:00Z", season = 1, episode = 1)
    private val unreleased = MetaVideo(id = "show:1:2", title = "Two", released = "2999-01-01T00:00:00Z", season = 1, episode = 2)

    private fun show(status: String? = null, videos: List<MetaVideo> = listOf(released)) = MetaDetails(
        id = "show",
        type = "series",
        name = "Show",
        status = status,
        videos = videos,
    )

    private val keepLabel get() = text(Res.string.downloads_season_keep_new)
    private val hint get() = text(Res.string.downloads_season_not_automatic)
    private val dialogTitle get() = text(Res.string.downloads_season_dialog_title, text(Res.string.episodes_season, 1))
    private val buttonName get() = text(Res.string.downloads_season_icon_name, text(Res.string.episodes_season, 1))
    private val downloadEntry get() = text(Res.string.downloads_season_menu_download, text(Res.string.episodes_season, 1))

    @Test
    fun the_offer_is_shown_for_an_airing_show_without_a_rule_and_starts_unchecked() {
        showButton(show(status = "Continuing"))
        openDialog()

        compose.onNodeWithText(keepLabel).assertIsDisplayed()
        compose.onNodeWithContentDescription(keepLabel)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox))
            .assertIsNotSelected()
    }

    @Test
    fun the_offer_is_shown_when_the_details_list_an_unreleased_episode() {
        showButton(show(status = "Ended", videos = listOf(released, unreleased)))
        openDialog()

        compose.onNodeWithText(keepLabel).assertIsDisplayed()
    }

    @Test
    fun a_finished_show_is_not_asked() {
        showButton(show(status = "Ended"))
        openDialog()

        compose.onNodeWithText(dialogTitle).assertIsDisplayed()
        compose.onNodeWithText(keepLabel).assertDoesNotExist()
    }

    @Test
    fun a_show_that_already_has_a_rule_is_not_asked() {
        autoDownloads.rules.value = listOf(AutoDownloadRule("series", "show", "Show"))
        showButton(show(status = "Returning Series"))
        compose.onNodeWithContentDescription(buttonName).performClick()
        compose.onNodeWithText(downloadEntry).performClick()

        compose.onNodeWithText(keepLabel).assertDoesNotExist()
        assertTrue(autoDownloads.mixes.isEmpty())
    }

    @Test
    fun choosing_it_creates_the_latest_released_rule_and_still_downloads_the_season() {
        showButton(show(status = "Continuing"))
        openDialog()
        compose.onNodeWithText(keepLabel).performClick()
        compose.onNodeWithContentDescription(keepLabel).assertIsSelected()
        compose.onNodeWithText(text(Res.string.downloads_season_button)).performClick()
        compose.waitUntil { autoDownloads.mixes.isNotEmpty() }

        assertEquals(listOf(KeepDownloadingLatestReleased), autoDownloads.mixes)
        assertEquals(listOf(false), autoDownloads.deleteAfterWatching)
        assertEquals(listOf(false), autoDownloads.shuffles)
        assertEquals(listOf(profileId), autoDownloads.profileIds)
        assertTrue(autoDownloads.declines.isEmpty())
        assertEquals(1, requests.size)
        assertEquals(1, requests.single().episodes.size)
        assertEquals(DownloadProfile.laptop.choices.sizePreference, requests.single().sizePreference)
        assertEquals(listOf("batch", "rule"), autoDownloads.events)
    }

    @Test
    fun declining_creates_no_rule_and_is_remembered_for_that_show() {
        downloads.value = listOf(testDownload(1, DownloadStatus.Completed, showId = "show"))
        showButton(show(status = "Continuing"))
        openDialog()
        compose.onNodeWithText(text(Res.string.downloads_season_button)).performClick()
        compose.waitUntil { requests.isNotEmpty() }

        assertTrue(autoDownloads.mixes.isEmpty())
        assertEquals(listOf(autoDownloadRuleKey("series", "show")), autoDownloads.declines)
        assertEquals(listOf(profileId), autoDownloads.profileIds)
        assertEquals(1, requests.size)
        compose.onNodeWithText(hint).assertIsDisplayed()

        openDialog()
        compose.onNodeWithText(keepLabel).assertDoesNotExist()
    }

    @Test
    fun cancelling_the_season_download_does_not_remember_a_no() {
        showButton(show(status = "Continuing"))
        openDialog()
        compose.onNodeWithText(text(Res.string.action_cancel)).performClick()

        assertTrue(autoDownloads.declines.isEmpty())
        assertTrue(autoDownloads.mixes.isEmpty())
        assertTrue(requests.isEmpty())

        openDialog()
        compose.onNodeWithText(keepLabel).assertIsDisplayed()
    }

    @Test
    fun the_show_page_line_offers_turn_on_when_there_are_downloads_and_no_rule() {
        downloads.value = listOf(testDownload(1, DownloadStatus.Completed, showId = "show"))
        showButton(show(status = "Continuing"))

        compose.onNodeWithText(hint).assertIsDisplayed()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_turn_on)).performClick()

        assertEquals(listOf(KeepDownloadingLatestReleased), autoDownloads.mixes)
        assertEquals(listOf(false), autoDownloads.deleteAfterWatching)
        assertTrue(requests.isEmpty())
        compose.onNodeWithText(hint).assertDoesNotExist()
    }

    @Test
    fun the_line_is_hidden_for_a_finished_show_a_show_with_no_downloads_and_a_show_with_a_rule() {
        downloads.value = listOf(testDownload(1, DownloadStatus.Completed, showId = "show"))
        showButton(show(status = "Ended"))
        compose.onNodeWithText(hint).assertDoesNotExist()

        downloads.value = emptyList()
        showButton(show(status = "Continuing"))
        compose.onNodeWithText(hint).assertDoesNotExist()

        downloads.value = listOf(testDownload(1, DownloadStatus.Paused, showId = "show"))
        autoDownloads.rules.value = listOf(AutoDownloadRule("series", "show", "Show"))
        showButton(show(status = "Continuing"))
        compose.onNodeWithText(hint).assertDoesNotExist()
    }

    @Test
    fun skipping_profile_questions_still_offers_new_episodes_and_uses_the_show_default() {
        DownloadProfilesRepository.confirm(profileId, "tv", false, DownloadKind.Shows)
        DownloadProfilesRepository.setAsk(profileId, false)
        showButton(show(status = "Continuing"))
        openDialog()

        compose.onNodeWithText("TV").assertIsDisplayed()
        compose.onNodeWithText("Advanced").assertDoesNotExist()
        compose.onNodeWithText("Don't ask again").assertDoesNotExist()
        compose.onNodeWithText(keepLabel).performClick()
        compose.onNodeWithText(text(Res.string.downloads_season_button)).performClick()
        compose.waitUntil { autoDownloads.mixes.isNotEmpty() }

        assertEquals(DownloadProfile.tv.choices.sizePreference, requests.single().sizePreference)
        assertEquals(listOf("batch", "rule"), autoDownloads.events)
        assertEquals(false, DownloadProfilesRepository.load(profileId).askEachTime)
    }

    @Test
    fun skipping_profile_questions_can_cancel_or_decline_the_new_episode_offer() {
        DownloadProfilesRepository.setAsk(profileId, false)
        showButton(show(status = "Continuing"))
        openDialog()
        compose.onNodeWithText(text(Res.string.action_cancel)).performClick()
        assertTrue(requests.isEmpty())
        assertTrue(autoDownloads.declines.isEmpty())

        openDialog()
        compose.onNodeWithText(text(Res.string.downloads_season_button)).performClick()
        compose.waitUntil { autoDownloads.declines.isNotEmpty() }
        assertEquals(DownloadProfile.laptop.choices.sizePreference, requests.single().sizePreference)
        assertEquals(false, DownloadProfilesRepository.load(profileId).askEachTime)

        compose.onNodeWithContentDescription(buttonName).performClick()
        compose.onNodeWithText(downloadEntry).performClick()
        compose.waitUntil { requests.size == 2 }
        compose.onNodeWithText(dialogTitle).assertDoesNotExist()
        assertEquals(1, autoDownloads.declines.size)
    }

    private fun openDialog() {
        compose.onNodeWithContentDescription(buttonName).performClick()
        compose.onNodeWithText(downloadEntry).performClick()
        compose.waitUntil { compose.onAllNodes(hasText(dialogTitle)).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun showButton(meta: MetaDetails) {
        compose.setContent {
            NuvioTheme {
                // The button sits in the hero and the line under the Seasons strip; both are shown here.
                Column {
                    SeasonDownloadButton(
                        meta = meta,
                        seasonNumber = 1,
                        profileId = profileId,
                        startBatch = { request ->
                            autoDownloads.events += "batch"
                            requests += request
                            SeasonBatchStart.Started
                        },
                        autoDownloads = autoDownloads,
                        showDownloads = downloads,
                    )
                    SeasonNewEpisodesHint(
                        meta = meta,
                        profileId = profileId,
                        autoDownloads = autoDownloads,
                        showDownloads = downloads,
                    )
                }
            }
        }
    }

    private class FakeAutoDownloads : AutoDownloadController {
        override val rules = MutableStateFlow(emptyList<AutoDownloadRule>())
        override val statuses = MutableStateFlow(emptyMap<String, AutoDownloadStatus>())
        override val storageLimitGb = MutableStateFlow<Int?>(50)
        override val removals = MutableStateFlow(emptyList<AutoDownloadRemoval>())
        override val declinedKeepDownloading = MutableStateFlow(emptySet<String>())
        override val usesSystemTrash = true
        val events = mutableListOf<String>()
        val mixes = mutableListOf<AutoDownloadMix>()
        val declines = mutableListOf<String>()
        val profileIds = mutableListOf<Int>()
        val deleteAfterWatching = mutableListOf<Boolean>()
        val shuffles = mutableListOf<Boolean>()

        override fun keepDownload(profileId: Int, downloadId: String) = Unit

        override fun deleteDownloadNow(profileId: Int, downloadId: String) = Unit

        override fun setStorageLimit(profileId: Int, limitGb: Int?) = Unit

        override fun save(profileId: Int, meta: MetaDetails, keepCount: Int, scope: AutoDownloadScope, deleteAfterWatching: Boolean) = Unit

        override fun saveMix(profileId: Int, meta: MetaDetails, mix: AutoDownloadMix, deleteAfterWatching: Boolean, shuffle: Boolean) {
            events += "rule"
            this.profileIds += profileId
            mixes += mix
            this.deleteAfterWatching += deleteAfterWatching
            shuffles += shuffle
            val key = autoDownloadRuleKey(meta.type, meta.id)
            declinedKeepDownloading.value = declinedKeepDownloading.value - key
            rules.value = listOf(
                AutoDownloadRule(meta.type, meta.id, meta.name, mix = mix, deleteAfterWatching = deleteAfterWatching),
            )
        }

        override fun declineKeepDownloading(profileId: Int, ruleKey: String) {
            profileIds += profileId
            declines += ruleKey
            declinedKeepDownloading.value = declinedKeepDownloading.value + ruleKey
        }

        override fun turnOff(profileId: Int, ruleKey: String) = Unit

        override fun checkNow() = Unit
    }

    private fun text(resource: StringResource, vararg arguments: Any): String =
        runBlocking { getString(resource, *arguments) }
}
