package com.nuvio.app.features.downloads

import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.details.MetaDetails
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_auto_no_rules
import nuvio.composeapp.generated.resources.downloads_auto_recent_heading
import nuvio.composeapp.generated.resources.downloads_auto_recent_row
import nuvio.composeapp.generated.resources.downloads_auto_recent_today
import nuvio.composeapp.generated.resources.downloads_clear_failed
import nuvio.composeapp.generated.resources.downloads_downloading_empty
import nuvio.composeapp.generated.resources.downloads_empty_title
import nuvio.composeapp.generated.resources.downloads_library_empty
import nuvio.composeapp.generated.resources.downloads_recent_empty
import nuvio.composeapp.generated.resources.downloads_section_active
import nuvio.composeapp.generated.resources.downloads_section_movies
import nuvio.composeapp.generated.resources.downloads_tab_downloading
import nuvio.composeapp.generated.resources.downloads_tab_library
import nuvio.composeapp.generated.resources.downloads_tab_with_count
import nuvio.composeapp.generated.resources.downloads_trip_ready_button
import nuvio.composeapp.generated.resources.downloads_trip_ready_title
import nuvio.composeapp.generated.resources.travel_mode_off
import nuvio.composeapp.generated.resources.travel_mode_on
import nuvio.composeapp.generated.resources.travel_mode_title
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

/** The parts of the Downloads screen and the menu of its header, over the real repository and an in-memory store. */
@OptIn(ExperimentalTestApi::class)
class DownloadsSectionsTest {
    @get:Rule
    val compose = createComposeRule()

    private val backend = DownloadsScreenTest.FakeBackend()
    private val realBackend = DownloadsRepository.backend
    private val connection = ConnectionHold()

    private fun clearBatchRuns() {
        SeasonDownloadDefaultsStorage.saveBatchRunsPayload(com.nuvio.app.features.profiles.ProfileRepository.activeProfileId, "")
    }

    @Before
    fun use_an_in_memory_store() {
        NuvioToastController.dismiss()
        clearBatchRuns()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
    }

    @After
    fun restore_the_real_repository() {
        NuvioToastController.dismiss()
        clearBatchRuns()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
    }

    private fun text(resource: StringResource, vararg arguments: Any) = runBlocking { getString(resource, *arguments) }

    private fun movie(id: String, status: String, title: String, extra: String = "") =
        """{"id":"$id","contentType":"movie","parentMetaType":"movie","videoId":"tt$id","parentMetaId":"tt$id","title":"$title",""" +
            """"streamTitle":"1080p","providerName":"Addon","sourceUrl":"https://example.com/$id.mkv","fileName":"$id.mkv",""" +
            """"status":"$status","createdAtEpochMs":1,"updatedAtEpochMs":1$extra}"""

    private fun paused(id: String = "p", title: String = "Waiting film") =
        movie(id, "Paused", title, ""","downloadedBytes":5,"totalBytes":100""")

    private fun failed(id: String = "f", title: String = "Broken film") =
        movie(id, "Failed", title, ""","failureKind":"Other","errorMessage":"Connection lost"""")

    private fun finished(id: String = "c", title: String = "Finished film") =
        movie(id, "Completed", title, ""","localFileUri":"file:/$id.mkv","downloadedBytes":100,"totalBytes":100""")

    private class RecentController(deleted: List<AutoDownloadDeleted>) : AutoDownloadController {
        override val rules = MutableStateFlow(emptyList<AutoDownloadRule>())
        override val statuses = MutableStateFlow(emptyMap<String, AutoDownloadStatus>())
        override val storageLimitGb = MutableStateFlow<Int?>(null)
        override val removals = MutableStateFlow(emptyList<AutoDownloadRemoval>())
        override val recentlyDeleted = MutableStateFlow(deleted)
        override val usesSystemTrash = true
        override val supportsWatchedCleanup = false
        override fun save(profileId: Int, meta: MetaDetails, keepCount: Int, scope: AutoDownloadScope, deleteAfterWatching: Boolean) = Unit
        override fun turnOff(profileId: Int, ruleKey: String) = Unit
        override fun setStorageLimit(profileId: Int, limitGb: Int?) = Unit
        override fun keepDownload(profileId: Int, downloadId: String) = Unit
        override fun deleteDownloadNow(profileId: Int, downloadId: String) = Unit
        override fun checkNow() = Unit
    }

    private fun show(vararg items: String, autoDownloads: AutoDownloadController? = null) {
        backend.payload = """{"items":[${items.joinToString(",")}]}"""
        compose.setContent {
            NuvioTheme {
                DownloadsScreenContent(
                    onBack = {},
                    onOpenDownload = {},
                    showAutoDownloads = autoDownloads != null,
                    autoDownloads = autoDownloads,
                    surpriseMe = null,
                    folders = NoDownloadFolders,
                    connectionHold = connection,
                )
            }
        }
        compose.waitForIdle()
    }

    private fun isTab() = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab)

    @Test
    fun with_something_not_yet_downloaded_the_screen_opens_on_downloading() {
        show(paused(), finished())

        compose.downloadsSectionTab(DownloadsSection.Downloading).assertIsSelected()
        compose.downloadsSectionTab(DownloadsSection.Library).assertIsNotSelected()
        compose.onNodeWithText("Waiting film").assertIsDisplayed()
        compose.onAllNodesWithText("Finished film").assertCountEquals(0)
    }

    @Test
    fun with_only_finished_downloads_the_screen_opens_on_the_library() {
        show(finished())

        compose.downloadsSectionTab(DownloadsSection.Library).assertIsSelected()
        compose.downloadsSectionTab(DownloadsSection.Downloading).assertIsNotSelected()
        compose.onNodeWithText("Finished film").assertIsDisplayed()
    }

    @Test
    fun with_no_downloads_the_library_says_how_to_get_one() {
        show()

        compose.downloadsSectionTab(DownloadsSection.Library).assertIsSelected()
        compose.onNodeWithText(text(Res.string.downloads_empty_title)).assertIsDisplayed()
    }

    @Test
    fun each_section_is_a_tab_that_can_be_pressed_and_says_how_much_is_in_it() {
        show(paused("p1", "Waiting film"), paused("p2", "Other film"), finished())

        compose.downloadsSectionTab(DownloadsSection.Downloading)
            .assert(isTab())
            .assertHasClickAction()
            .assertTextEquals(text(Res.string.downloads_tab_with_count, text(Res.string.downloads_tab_downloading), 2))
        compose.downloadsSectionTab(DownloadsSection.Library)
            .assert(isTab())
            .assertHasClickAction()
            .assertTextEquals(text(Res.string.downloads_tab_with_count, text(Res.string.downloads_tab_library), 1))
    }

    @Test
    fun choosing_a_section_shows_its_rows_and_no_others() {
        show(paused(), finished())

        compose.onNodeWithText(text(Res.string.downloads_section_active)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_section_movies)).assertDoesNotExist()

        compose.openDownloadsSection(DownloadsSection.Library)

        compose.downloadsSectionTab(DownloadsSection.Library).assertIsSelected()
        compose.onNodeWithText(text(Res.string.downloads_section_movies)).assertIsDisplayed()
        compose.onNodeWithText("Finished film").assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_section_active)).assertDoesNotExist()
        compose.onAllNodesWithText("Waiting film").assertCountEquals(0)

        compose.openDownloadsSection(DownloadsSection.Downloading)

        compose.onNodeWithText("Waiting film").assertIsDisplayed()
        compose.onAllNodesWithText("Finished film").assertCountEquals(0)
    }

    @Test
    fun the_library_says_so_when_nothing_has_finished() {
        show(paused())

        compose.openDownloadsSection(DownloadsSection.Library)

        compose.onNodeWithText(text(Res.string.downloads_library_empty)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_empty_title)).assertDoesNotExist()
    }

    @Test
    fun downloading_says_so_when_nothing_is_downloading() {
        show(finished())

        compose.openDownloadsSection(DownloadsSection.Downloading)

        compose.onNodeWithText(text(Res.string.downloads_downloading_empty)).assertIsDisplayed()
        compose.onAllNodesWithText("Finished film").assertCountEquals(0)
    }

    @Test
    fun a_section_that_empties_stays_on_screen() {
        show(failed(), finished())
        compose.downloadsSectionTab(DownloadsSection.Downloading).assertIsSelected()

        compose.onNodeWithText(text(Res.string.downloads_clear_failed)).performClick()
        compose.waitUntil(5_000) { DownloadsRepository.uiState.value.activeItems.isEmpty() }
        compose.waitForIdle()

        compose.downloadsSectionTab(DownloadsSection.Downloading).assertIsSelected()
        compose.onNodeWithText(text(Res.string.downloads_downloading_empty)).assertIsDisplayed()
        compose.onAllNodesWithText("Finished film").assertCountEquals(0)
    }

    @Test
    fun without_automatic_downloads_there_are_only_the_two_sections() {
        show(finished())

        compose.downloadsSectionTab(DownloadsSection.AutoDownload).assertDoesNotExist()
        compose.downloadsSectionTab(DownloadsSection.RecentlyDeleted).assertDoesNotExist()
    }

    @Test
    fun recently_deleted_rows_are_composed_only_in_their_section() {
        val deleted = AutoDownloadDeleted("Gone show", 1, 2, atEpochMs = DownloadsClock.nowEpochMs())
        val row = text(Res.string.downloads_auto_recent_row, "Gone show", 1, 2, text(Res.string.downloads_auto_recent_today))
        show(paused(), finished(), autoDownloads = RecentController(listOf(deleted)))

        compose.downloadsSectionTab(DownloadsSection.RecentlyDeleted)
            .assertTextEquals(text(Res.string.downloads_tab_with_count, text(Res.string.downloads_auto_recent_heading), 1))
        listOf(DownloadsSection.Downloading, DownloadsSection.Library, DownloadsSection.AutoDownload).forEach { section ->
            compose.openDownloadsSection(section)
            compose.onAllNodesWithText(row).assertCountEquals(0)
            compose.onAllNodesWithText("Gone show", substring = true).assertCountEquals(0)
        }

        compose.openDownloadsSection(DownloadsSection.RecentlyDeleted)

        compose.onNodeWithText(row).assertIsDisplayed()
        compose.onAllNodesWithText("Waiting film").assertCountEquals(0)
        compose.onAllNodesWithText("Finished film").assertCountEquals(0)
    }

    @Test
    fun the_automatic_sections_say_so_when_they_are_empty() {
        show(finished(), autoDownloads = RecentController(emptyList()))

        compose.downloadsSectionTab(DownloadsSection.RecentlyDeleted).assertTextEquals(text(Res.string.downloads_auto_recent_heading))
        compose.openDownloadsSection(DownloadsSection.AutoDownload)
        compose.onNodeWithText(text(Res.string.downloads_auto_no_rules)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_recent_empty)).assertDoesNotExist()

        compose.openDownloadsSection(DownloadsSection.RecentlyDeleted)
        compose.onNodeWithText(text(Res.string.downloads_recent_empty)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_auto_no_rules)).assertDoesNotExist()
    }

    @Test
    fun trip_ready_is_in_the_menu_of_the_header_and_opens_from_it() {
        show(finished())
        compose.onNodeWithText(text(Res.string.downloads_trip_ready_button)).assertDoesNotExist()

        compose.openDownloadsMenu()
        compose.onNodeWithText(text(Res.string.downloads_trip_ready_button)).assertIsDisplayed().assertHasClickAction().performClick()

        compose.onNodeWithText(text(Res.string.downloads_trip_ready_title)).assertIsDisplayed()
        compose.downloadsSectionTab(DownloadsSection.Library).assertDoesNotExist()
    }

    @Test
    fun the_travel_mode_control_is_as_wide_off_as_on() {
        show(finished())
        val control = compose.onNodeWithTag(DownloadsTravelModeTag)
        // The label is the same off and on; the state is the selection and what is read out for it.
        control.assertTextEquals(text(Res.string.travel_mode_title))
        control.assertIsNotSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.travel_mode_off)))
        val off = control.fetchSemanticsNode().boundsInRoot

        control.performClick()
        compose.waitUntil(5_000) { connection.state.value.travel.enabled }
        compose.waitForIdle()

        control.assertTextEquals(text(Res.string.travel_mode_title))
        control.assertIsSelected()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, text(Res.string.travel_mode_on)))
        val on = control.fetchSemanticsNode().boundsInRoot
        assertEquals(off.width, on.width)
        assertEquals(off.left, on.left)
        // What travel mode says is under the sections, so they stay where they were.
        compose.downloadsSectionTab(DownloadsSection.Library).assertIsDisplayed().assertIsSelected()
    }

    @Test
    fun turning_travel_mode_on_does_not_move_the_sections() {
        show(finished())
        val before = compose.downloadsSectionTab(DownloadsSection.Library).fetchSemanticsNode().boundsInRoot

        compose.onNodeWithTag(DownloadsTravelModeTag).assertIsNotSelected().performClick()
        compose.waitUntil(5_000) { connection.state.value.travel.enabled }
        compose.waitForIdle()

        assertEquals(before, compose.downloadsSectionTab(DownloadsSection.Library).fetchSemanticsNode().boundsInRoot)
    }
}
