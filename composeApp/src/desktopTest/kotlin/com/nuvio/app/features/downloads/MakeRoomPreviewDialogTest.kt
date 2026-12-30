package com.nuvio.app.features.downloads

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.settings.MakeRoomAutomaticallySetting
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.downloads_storage_make_room_nothing_watched
import nuvio.composeapp.generated.resources.settings_make_room_confirm_body
import nuvio.composeapp.generated.resources.settings_make_room_confirm_episode
import nuvio.composeapp.generated.resources.settings_make_room_confirm_more
import nuvio.composeapp.generated.resources.settings_make_room_confirm_nothing_needed
import nuvio.composeapp.generated.resources.settings_make_room_confirm_nothing_watched
import nuvio.composeapp.generated.resources.settings_make_room_confirm_now
import nuvio.composeapp.generated.resources.settings_make_room_confirm_row
import nuvio.composeapp.generated.resources.settings_make_room_confirm_title
import nuvio.composeapp.generated.resources.settings_make_room_confirm_total
import nuvio.composeapp.generated.resources.settings_make_room_confirm_turn_on
import nuvio.composeapp.generated.resources.settings_make_room_title
import nuvio.composeapp.generated.resources.settings_make_room_watched_weeks_ago
import org.jetbrains.compose.resources.PluralStringResource
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

class MakeRoomPreviewDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private val dayMs = 24L * 60 * 60 * 1_000L
    private val now = 1_800_000_000_000L

    private fun text(resource: StringResource, vararg arguments: Any) = runBlocking { getString(resource, *arguments) }
    private fun plural(resource: PluralStringResource, quantity: Int) = runBlocking { getPluralString(resource, quantity, quantity) }

    private inner class FakeController(on: Boolean, private val plan: MakeRoomPlan) : AutoDownloadController {
        val toggled = mutableListOf<Pair<Int, Boolean>>()
        val previewedFor = mutableListOf<Int>()
        override val rules = MutableStateFlow(emptyList<AutoDownloadRule>())
        override val statuses = MutableStateFlow(emptyMap<String, AutoDownloadStatus>())
        override val storageLimitGb = MutableStateFlow<Int?>(null)
        override val makeRoomAutomatically = MutableStateFlow(on)
        override val removals = MutableStateFlow(emptyList<AutoDownloadRemoval>())
        override val usesSystemTrash = true

        override suspend fun previewMakeRoom(profileId: Int): MakeRoomPlan {
            previewedFor += profileId
            return plan
        }

        override fun setMakeRoomAutomatically(profileId: Int, enabled: Boolean) {
            toggled += profileId to enabled
            makeRoomAutomatically.value = enabled
        }

        override fun save(profileId: Int, meta: MetaDetails, keepCount: Int, scope: AutoDownloadScope, deleteAfterWatching: Boolean) = Unit
        override fun turnOff(profileId: Int, ruleKey: String) = Unit
        override fun setStorageLimit(profileId: Int, limitGb: Int?) = Unit
        override fun keepDownload(profileId: Int, downloadId: String) = Unit
        override fun deleteDownloadNow(profileId: Int, downloadId: String) = Unit
        override fun checkNow() = Unit
    }

    private fun candidate(episode: Int, bytes: Long, watchedDaysAgo: Long) = CleanableWatchedDownload(
        item = testDownload(episode, DownloadStatus.Completed).copy(title = "Silo", downloadedBytes = bytes, totalBytes = bytes),
        sizeBytes = bytes,
        watchedAtEpochMs = now - watchedDaysAgo * dayMs,
    )

    private fun show(controller: FakeController) {
        compose.setContent {
            NuvioTheme {
                MakeRoomAutomaticallySetting(isTablet = false, controller = controller, profileId = 5, nowEpochMs = { now })
            }
        }
    }

    @Test
    fun switching_on_lists_what_would_move_and_cancel_leaves_it_off_while_turn_on_enables_it() {
        val candidates = (1..10).map { candidate(episode = it, bytes = it * 100_000_000L, watchedDaysAgo = 21L) }
        val plan = MakeRoomPlan(candidates, bytesNeeded = 5_000_000_000L, bytesFreeable = 6_000_000_000L, blockedReason = null)
        val controller = FakeController(on = false, plan = plan)
        show(controller)

        compose.onNode(isToggleable()).assertIsOff()
        compose.onNodeWithText(text(Res.string.settings_make_room_title)).performClick()

        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_title)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_body)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_now)).assertIsDisplayed()
        val weeks = plural(Res.plurals.settings_make_room_watched_weeks_ago, 3)
        fun row(episode: Int) = text(
            Res.string.settings_make_room_confirm_row,
            text(Res.string.settings_make_room_confirm_episode, "Silo", 1, episode),
            formatBytes(episode * 100_000_000L),
            weeks,
        )
        (1..8).forEach { compose.onNodeWithText(row(it)).assertExists() }
        compose.onNodeWithText(row(9)).assertDoesNotExist()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_more, 2)).assertExists()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_total, formatBytes(plan.bytesToFree))).assertExists()
        assertEquals(listOf(5), controller.previewedFor)
        // Asking does not turn anything on.
        assertEquals(emptyList(), controller.toggled)

        compose.onNodeWithText(text(Res.string.action_cancel)).performClick()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_title)).assertDoesNotExist()
        assertEquals(emptyList(), controller.toggled)
        compose.onNode(isToggleable()).assertIsOff()

        compose.onNodeWithText(text(Res.string.settings_make_room_title)).performClick()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_turn_on)).performClick()
        assertEquals(listOf(5 to true), controller.toggled)
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_title)).assertDoesNotExist()
        compose.onNode(isToggleable()).assertIsOn()
    }

    @Test
    fun turning_off_needs_no_question() {
        val controller = FakeController(on = true, plan = MakeRoomPlan.Nothing)
        show(controller)

        compose.onNode(isToggleable()).assertIsOn()
        compose.onNodeWithText(text(Res.string.settings_make_room_title)).performClick()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_title)).assertDoesNotExist()
        assertEquals(listOf(5 to false), controller.toggled)
        assertEquals(emptyList(), controller.previewedFor)
        compose.onNode(isToggleable()).assertIsOff()
    }

    @Test
    fun under_the_limit_the_question_says_nothing_would_be_removed() {
        val controller = FakeController(on = false, plan = MakeRoomPlan.Nothing)
        show(controller)
        compose.onNodeWithText(text(Res.string.settings_make_room_title)).performClick()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_nothing_needed)).assertIsDisplayed()
    }

    @Test
    fun over_the_limit_with_nothing_watched_the_question_says_nothing_can_be_removed() {
        val plan = MakeRoomPlan(emptyList(), bytesNeeded = 100L, bytesFreeable = 0L, blockedReason = MakeRoomBlockedReason.NothingWatched)
        val controller = FakeController(on = false, plan = plan)
        show(controller)
        compose.onNodeWithText(text(Res.string.settings_make_room_title)).performClick()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_nothing_watched)).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.settings_make_room_confirm_turn_on)).performClick()
        assertEquals(listOf(5 to true), controller.toggled)
    }

    @Test
    fun the_storage_area_says_why_make_room_could_not_help() {
        val state = DownloadFolderState(usageMeasured = true)
        compose.setContent {
            NuvioTheme {
                DownloadStorageSummary(
                    state = state,
                    autoLimitGb = null,
                    onManageLocations = null,
                    totalLimitGb = 10,
                    makeRoomBlocked = MakeRoomBlockedReason.NothingWatched,
                )
            }
        }
        compose.onNodeWithText(text(Res.string.downloads_storage_make_room_nothing_watched)).assertIsDisplayed()
    }

    @Test
    fun the_storage_area_has_no_make_room_line_when_nothing_is_blocked() {
        compose.setContent {
            NuvioTheme {
                DownloadStorageSummary(DownloadFolderState(usageMeasured = true), autoLimitGb = null, onManageLocations = null, totalLimitGb = 10)
            }
        }
        compose.onNodeWithText(text(Res.string.downloads_storage_make_room_nothing_watched)).assertDoesNotExist()
    }
}
