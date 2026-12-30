package com.nuvio.app.features.details

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performMouseInput
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadStatus
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.details.components.SeasonAlwaysKeepShowTag
import com.nuvio.app.features.details.components.SeasonDownloadButton
import com.nuvio.app.features.downloads.autoDownloadRuleKey
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import nuvio.composeapp.generated.resources.downloads_always_keep_show
import nuvio.composeapp.generated.resources.downloads_stop_always_keep_show
import com.nuvio.app.features.downloads.AutoDownloadController
import com.nuvio.app.features.downloads.AutoDownloadRemoval
import com.nuvio.app.features.downloads.AutoDownloadRule
import com.nuvio.app.features.downloads.AutoDownloadScope
import com.nuvio.app.features.downloads.AutoDownloadStatus
import com.nuvio.app.features.downloads.SeasonBatchProgress
import com.nuvio.app.features.downloads.seasonBatchKey
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.download_profile_advanced
import androidx.compose.ui.test.hasText
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_season_button
import nuvio.composeapp.generated.resources.downloads_season_dialog_title
import nuvio.composeapp.generated.resources.downloads_season_quality_1080
import nuvio.composeapp.generated.resources.downloads_season_quality_any
import nuvio.composeapp.generated.resources.downloads_auto_button
import nuvio.composeapp.generated.resources.downloads_auto_button_off
import nuvio.composeapp.generated.resources.downloads_auto_button_on
import nuvio.composeapp.generated.resources.downloads_auto_turn_off
import nuvio.composeapp.generated.resources.action_save
import nuvio.composeapp.generated.resources.downloads_season_audio_language
import nuvio.composeapp.generated.resources.downloads_season_start
import nuvio.composeapp.generated.resources.downloads_season_audio_language_any
import nuvio.composeapp.generated.resources.downloads_season_bitrate_no_limit
import nuvio.composeapp.generated.resources.downloads_season_bitrate_value
import nuvio.composeapp.generated.resources.downloads_season_max_bitrate
import nuvio.composeapp.generated.resources.downloads_season_quality_heading
import nuvio.composeapp.generated.resources.downloads_season_stop
import nuvio.composeapp.generated.resources.episodes_season
import nuvio.composeapp.generated.resources.episodes_specials
import nuvio.composeapp.generated.resources.downloads_auto_turn_on
import nuvio.composeapp.generated.resources.downloads_season_icon_adding
import nuvio.composeapp.generated.resources.downloads_season_icon_all_downloaded
import nuvio.composeapp.generated.resources.downloads_season_icon_auto_on_suffix
import nuvio.composeapp.generated.resources.downloads_season_icon_name
import nuvio.composeapp.generated.resources.downloads_season_icon_none_released
import nuvio.composeapp.generated.resources.downloads_season_icon_state_adding
import nuvio.composeapp.generated.resources.downloads_season_icon_state_all_downloaded
import nuvio.composeapp.generated.resources.downloads_season_menu_download
import nuvio.composeapp.generated.resources.downloads_season_menu_stop
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class SeasonDownloadButtonTest {
    @get:Rule
    val compose = createComposeRule()

    private val running = MutableStateFlow(emptyMap<String, SeasonBatchProgress>())
    private val stopped = mutableListOf<Pair<String, Int>>()

    private val show = MetaDetails(
        id = "button-test",
        type = "series",
        name = "Show",
        videos = listOf(
            MetaVideo(id = "button-test:1:1", title = "One", released = "2020-01-01T00:00:00Z", season = 1, episode = 1),
        ),
    )

    private val season1 get() = text(Res.string.episodes_season, 1)

    private val dialogTitle get() = text(Res.string.downloads_season_dialog_title, season1)

    /** The control's stable accessible name. */
    private val buttonName get() = text(Res.string.downloads_season_icon_name, season1)

    /** The menu's first entry while nothing is being added. */
    private val downloadEntry get() = text(Res.string.downloads_season_menu_download, season1)

    private fun isButton() = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button)

    private fun isRadioButton() = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)

    @Test
    fun the_idle_button_is_a_named_button_that_opens_a_menu_of_two_named_buttons() {
        showButton()

        pageButton(buttonName)
            .assertIsDisplayed()
            .assert(isButton())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_auto_button_off)))
            .assertHasClickAction()
            .performClick()

        compose.onNodeWithContentDescription(downloadEntry).assert(isButton()).assertHasClickAction()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_button)).assert(isButton()).assertHasClickAction()
        compose.onNodeWithText(downloadEntry).performClick()
        compose.onNodeWithText(dialogTitle).assertIsDisplayed()
        assertEquals(emptyList(), stopped)
    }

    @Test
    fun the_first_menu_entry_names_the_season() {
        showButton()
        pageButton(buttonName).performClick()

        val download = compose.onNodeWithContentDescription(downloadEntry)
        val autoDownload = compose.onNodeWithContentDescription(text(Res.string.downloads_auto_button))
        assertEquals(text(Res.string.downloads_season_menu_download, season1), downloadEntry)
        assertTrue(download.fetchSemanticsNode().boundsInRoot.bottom <= autoDownload.fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    fun while_a_season_is_being_added_the_state_says_how_far_and_the_button_still_opens_the_menu() {
        running.value = mapOf(seasonBatchKey("button-test", 1) to SeasonBatchProgress(total = 8, finished = 3))
        showButton()
        val stopLabel = text(Res.string.downloads_season_menu_stop, season1, 3, 8)

        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.ProgressBarRangeInfo), useUnmergedTree = true).assertExists()
        pageButton(buttonName)
            .assert(isButton())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_season_icon_state_adding, text(Res.string.downloads_auto_button_off), 3, 8)))
            .performClick()

        assertEquals(emptyList(), stopped)
        compose.onNodeWithContentDescription(stopLabel).assert(isButton()).assertHasClickAction()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_button)).assert(isButton()).assertHasClickAction()
        compose.onNodeWithText(downloadEntry).assertDoesNotExist()
    }

    @Test
    fun stop_is_the_first_entry_of_the_menu_while_a_season_is_being_added() {
        running.value = mapOf(seasonBatchKey("button-test", 1) to SeasonBatchProgress(total = 8, finished = 3))
        showButton()
        pageButton(buttonName).performClick()

        val stop = compose.onNodeWithContentDescription(text(Res.string.downloads_season_menu_stop, season1, 3, 8))
        val autoDownload = compose.onNodeWithContentDescription(text(Res.string.downloads_auto_button))
        assertTrue(stop.fetchSemanticsNode().boundsInRoot.bottom <= autoDownload.fetchSemanticsNode().boundsInRoot.top)
        stop.performClick()

        assertEquals(listOf("button-test" to 1), stopped)
        compose.onNodeWithText(dialogTitle).assertDoesNotExist()
    }

    @Test
    fun the_automatic_download_rule_can_be_opened_and_changed_while_a_season_is_being_added() {
        autoDownloads.rules.value = listOf(AutoDownloadRule("series", "button-test", "Show"))
        running.value = mapOf(seasonBatchKey("button-test", 1) to SeasonBatchProgress(total = 2, finished = 0))
        showButton()

        pageButton(buttonName)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_season_icon_state_adding, text(Res.string.downloads_auto_button_on), 0, 2)))
            .performClick()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_button_on)).performClick()

        compose.onNodeWithText(text(Res.string.downloads_auto_turn_off)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.action_save)).performClick()
        assertEquals(1, autoDownloads.saves)
        assertEquals(emptyList(), stopped)
    }

    @Test
    fun a_menu_that_was_open_when_the_season_started_stops_it_and_does_not_open_the_dialog() {
        showButton()
        pageButton(buttonName).performClick()

        compose.runOnIdle { running.value = mapOf(seasonBatchKey("button-test", 1) to SeasonBatchProgress(total = 8, finished = 1)) }
        val stopLabel = text(Res.string.downloads_season_menu_stop, season1, 1, 8)
        compose.onNode(hasContentDescription(stopLabel) and hasAnyAncestor(isPopup())).assert(isButton()).performClick()

        assertEquals(listOf("button-test" to 1), stopped)
        compose.onNodeWithText(dialogTitle).assertDoesNotExist()
    }

    @Test
    fun a_show_with_automatic_downloads_says_so_in_the_state_and_in_the_menu() {
        autoDownloads.rules.value = listOf(AutoDownloadRule("series", "button-test", "Show"))
        showButton()

        pageButton(buttonName)
            .assert(isButton())
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_auto_button_on)))
            .performClick()

        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_button_on)).assert(isButton()).performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_off)).assertIsDisplayed()
    }

    @Test
    fun turning_automatic_downloads_on_changes_the_state_at_once_and_keeps_the_name() {
        showButton()
        pageButton(buttonName).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_auto_button_off)))

        compose.runOnIdle { autoDownloads.rules.value = listOf(AutoDownloadRule("series", "button-test", "Show")) }

        pageButton(buttonName).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_auto_button_on)))
    }

    @Test
    fun the_menu_is_opened_and_used_with_the_keyboard() {
        showButton()

        pageButton(buttonName).requestFocus().performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithContentDescription(downloadEntry).requestFocus().performKeyInput { pressKey(Key.Enter) }

        compose.onNodeWithText(dialogTitle).assertIsDisplayed()
    }

    @Test
    fun space_also_opens_the_menu() {
        showButton()

        pageButton(buttonName).requestFocus().performKeyInput { pressKey(Key.Spacebar) }

        compose.onNodeWithContentDescription(downloadEntry).assertIsDisplayed()
    }

    @Test
    fun hovering_shows_the_tooltip_and_does_not_open_the_menu() {
        showButton()

        pageButton(buttonName).performMouseInput { enter(center) }
        compose.mainClock.advanceTimeBy(600)

        compose.onNodeWithText(buttonName).assertIsDisplayed()
        compose.onNodeWithContentDescription(downloadEntry).assertDoesNotExist()
    }

    @Test
    fun the_progress_follows_the_batch_and_the_button_returns_to_idle_when_it_ends() {
        running.value = mapOf(seasonBatchKey("button-test", 1) to SeasonBatchProgress(total = 8, finished = 3))
        showButton()

        compose.runOnIdle { running.value = mapOf(seasonBatchKey("button-test", 1) to SeasonBatchProgress(total = 8, finished = 4)) }
        pageButton(buttonName).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_season_icon_state_adding, text(Res.string.downloads_auto_button_off), 4, 8)))

        compose.runOnIdle { running.value = emptyMap() }
        pageButton(buttonName).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_auto_button_off)))
    }

    @Test
    fun a_batch_of_another_season_does_not_change_the_button() {
        running.value = mapOf(seasonBatchKey("button-test", 2) to SeasonBatchProgress(total = 8, finished = 3))
        showButton()

        pageButton(buttonName).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_auto_button_off)))
    }

    @Test
    fun the_button_is_operated_with_the_keyboard() {
        running.value = mapOf(seasonBatchKey("button-test", 1) to SeasonBatchProgress(total = 8, finished = 3))
        showButton()

        pageButton(buttonName)
            .requestFocus()
            .performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithContentDescription(text(Res.string.downloads_season_menu_stop, season1, 3, 8)).requestFocus().performKeyInput { pressKey(Key.Enter) }

        assertEquals(listOf("button-test" to 1), stopped)
    }

    @Test
    fun a_season_whose_released_episodes_are_all_downloaded_says_so() {
        downloads.value = listOf(download(season = 1, episode = 1, DownloadStatus.Completed))
        showButton()

        pageButton(buttonName).assert(
            SemanticsMatcher.expectValue(
                SemanticsProperties.StateDescription,
                text(Res.string.downloads_season_icon_state_all_downloaded, text(Res.string.downloads_auto_button_off)),
            ),
        )
    }

    @Test
    fun an_unfinished_download_does_not_count_as_downloaded() {
        downloads.value = listOf(download(season = 1, episode = 1, DownloadStatus.Downloading))
        showButton()

        pageButton(buttonName).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.downloads_auto_button_off)))
    }

    @Test
    fun with_nothing_released_the_button_stays_usable_and_only_the_download_entry_is_disabled() {
        showButton(
            MetaDetails(
                id = "button-test",
                type = "series",
                name = "Show",
                videos = listOf(
                    MetaVideo(id = "button-test:1:1", title = "One", released = "2999-01-01T00:00:00Z", season = 1, episode = 1),
                ),
            ),
        )

        pageButton(buttonName).assertIsEnabled().performClick()

        compose.onNodeWithContentDescription(downloadEntry).assertIsNotEnabled()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_button)).assertIsEnabled().performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_on)).assertIsDisplayed()
    }

    @Test
    fun the_name_follows_the_season() {
        var season by mutableStateOf(1)
        compose.setContent {
            NuvioTheme {
                SeasonDownloadButton(
                    meta = show,
                    seasonNumber = season,
                    profileId = 9_900_009,
                    running = running,
                    cancelBatch = { id, number -> stopped += id to number },
                    autoDownloads = autoDownloads,
                    showDownloads = downloads,
                )
            }
        }
        pageButton(buttonName).assertExists()

        compose.runOnIdle { season = 0 }

        pageButton(text(Res.string.downloads_season_icon_name, text(Res.string.episodes_specials))).assertExists()
        pageButton(buttonName).assertDoesNotExist()
    }

    @Test
    fun the_tooltip_texts_cover_every_state() {
        assertEquals("Download options for Season 1", text(Res.string.downloads_season_icon_name, season1))
        assertEquals("Adding Season 1 · 3 of 8", text(Res.string.downloads_season_icon_adding, season1, 3, 8))
        assertEquals("Season 1 · All released episodes downloaded", text(Res.string.downloads_season_icon_all_downloaded, season1))
        assertEquals("Season 1 · No episodes released yet", text(Res.string.downloads_season_icon_none_released, season1))
        assertEquals("Download options for Season 1 · Auto-download on", text(Res.string.downloads_season_icon_auto_on_suffix, text(Res.string.downloads_season_icon_name, season1)))
        assertEquals("Stop downloading Season 1 (3/8)", text(Res.string.downloads_season_menu_stop, season1, 3, 8))
    }

    @Test
    fun the_three_choices_are_buttons_named_by_their_title_with_the_current_value_as_state() {
        showButton()
        openSeasonDialog()

        mapOf(
            Res.string.downloads_season_quality_heading to text(Res.string.downloads_season_quality_any),
            Res.string.downloads_season_max_bitrate to text(Res.string.downloads_season_bitrate_no_limit),
            Res.string.downloads_season_audio_language to text(Res.string.downloads_season_audio_language_any),
        ).forEach { (title, value) ->
            compose.onNodeWithContentDescription(text(title))
                .assert(isButton())
                .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, value))
                .assertHasClickAction()
        }
    }

    @Test
    fun a_choice_is_opened_with_the_keyboard_and_its_options_are_named_radio_buttons_of_one_group() {
        showButton()
        openSeasonDialog()

        compose.onNodeWithContentDescription(text(Res.string.downloads_season_max_bitrate))
            .requestFocus()
            .performKeyInput { pressKey(Key.Enter) }

        val noLimit = text(Res.string.downloads_season_bitrate_no_limit)
        compose.onNode(hasContentDescription(noLimit) and isRadioButton())
            .assert(hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup)))
            .assertIsSelected()
        val tenMbps = text(Res.string.downloads_season_bitrate_value, 10)
        compose.onNode(hasContentDescription(tenMbps) and isRadioButton())
            .assertIsNotSelected()
            .requestFocus()
            .performKeyInput { pressKey(Key.Enter) }

        compose.onNodeWithContentDescription(text(Res.string.downloads_season_max_bitrate))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, tenMbps))
    }

    @Test
    fun the_quality_options_are_named_radio_buttons_too() {
        showButton()
        openSeasonDialog()
        compose.onNodeWithContentDescription(text(Res.string.downloads_season_quality_heading)).performClick()

        compose.onNode(hasContentDescription(text(Res.string.downloads_season_quality_any)) and isRadioButton()).assertIsSelected()
        compose.onNode(hasContentDescription(text(Res.string.downloads_season_quality_1080)) and isRadioButton()).assertIsNotSelected()
    }

    @Test
    fun the_menu_has_always_keep_this_show_after_auto_download_and_it_toggles_for_the_profile() {
        showButton()
        val showKey = autoDownloadRuleKey("series", "button-test")

        pageButton(buttonName).performClick()
        val autoTop = compose.onNodeWithText(text(Res.string.downloads_auto_button)).fetchSemanticsNode().boundsInRoot.top
        val keep = compose.onNodeWithTag(SeasonAlwaysKeepShowTag)
        assertTrue(keep.fetchSemanticsNode().boundsInRoot.top > autoTop, "it comes after Auto-download")
        keep.assert(isButton()).assertTextEquals(text(Res.string.downloads_always_keep_show)).performClick()
        compose.waitForIdle()
        assertEquals(listOf(Triple(9_900_009, showKey, true)), autoDownloads.keepChanges)

        pageButton(buttonName).performClick()
        compose.onNodeWithTag(SeasonAlwaysKeepShowTag)
            .assertTextEquals(text(Res.string.downloads_stop_always_keep_show))
            .performClick()
        compose.waitForIdle()
        assertEquals(Triple(9_900_009, showKey, false), autoDownloads.keepChanges.last())
        assertTrue(showKey !in autoDownloads.keptShowKeys.value)
    }

    /** The control on the page, found by its accessible name. */
    private fun pageButton(name: String) = compose.onNodeWithContentDescription(name)

    private fun openSeasonDialog() {
        pageButton(buttonName).performClick()
        compose.onNodeWithText(downloadEntry).performClick()
        compose.waitUntil { compose.onAllNodes(hasText(text(Res.string.download_profile_advanced))).fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText(text(Res.string.download_profile_advanced)).performClick()
    }

    private class FakeAutoDownloads : AutoDownloadController {
        override val rules = MutableStateFlow(emptyList<AutoDownloadRule>())
        override val statuses = MutableStateFlow(emptyMap<String, AutoDownloadStatus>())
        override val storageLimitGb = MutableStateFlow<Int?>(50)
        override val removals = MutableStateFlow(emptyList<AutoDownloadRemoval>())
        override val usesSystemTrash = true
        override val keptShowKeys = MutableStateFlow<Set<String>>(emptySet())
        val keepChanges = mutableListOf<Triple<Int, String, Boolean>>()

        override fun setShowKept(profileId: Int, showKey: String, kept: Boolean) {
            keepChanges += Triple(profileId, showKey, kept)
            keptShowKeys.value = if (kept) keptShowKeys.value + showKey else keptShowKeys.value - showKey
        }

        override fun keepDownload(profileId: Int, downloadId: String) = Unit

        override fun deleteDownloadNow(profileId: Int, downloadId: String) = Unit

        override fun setStorageLimit(profileId: Int, limitGb: Int?) = Unit

        var saves = 0

        override fun save(profileId: Int, meta: MetaDetails, keepCount: Int, scope: AutoDownloadScope, deleteAfterWatching: Boolean) {
            saves++
        }

        override fun turnOff(profileId: Int, ruleKey: String) = Unit

        override fun checkNow() = Unit
    }

    private val autoDownloads = FakeAutoDownloads()

    private val downloads = MutableStateFlow(emptyList<DownloadItem>())

    private fun download(season: Int, episode: Int, status: DownloadStatus) = DownloadItem(
        id = "button-test-$season-$episode",
        contentType = "series",
        parentMetaId = "button-test",
        parentMetaType = "series",
        videoId = "button-test:$season:$episode",
        title = "Show",
        seasonNumber = season,
        episodeNumber = episode,
        streamTitle = "Source",
        providerName = "Provider",
        sourceUrl = "https://example.invalid/file.mkv",
        fileName = "file.mkv",
        status = status,
        createdAtEpochMs = 0L,
        updatedAtEpochMs = 0L,
    )

    private fun showButton(meta: MetaDetails = show) {
        compose.setContent {
            NuvioTheme {
                SeasonDownloadButton(
                    meta = meta,
                    seasonNumber = 1,
                    profileId = 9_900_009,
                    running = running,
                    cancelBatch = { id, season -> stopped += id to season },
                    autoDownloads = autoDownloads,
                    showDownloads = downloads,
                )
            }
        }
    }

    private fun text(resource: StringResource, vararg arguments: Any): String =
        runBlocking { getString(resource, *arguments) }
}
