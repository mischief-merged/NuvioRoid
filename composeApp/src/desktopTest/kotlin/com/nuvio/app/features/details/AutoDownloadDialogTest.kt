package com.nuvio.app.features.details

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.performScrollTo
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.downloads.assertDownloadsFocusRing
import com.nuvio.app.features.details.components.AutoDownloadDialog
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.details.components.SeasonDownloadButton
import com.nuvio.app.features.downloads.AutoDownloadMix
import com.nuvio.app.features.downloads.AutoDownloadController
import com.nuvio.app.features.downloads.AutoDownloadRemoval
import com.nuvio.app.features.downloads.AutoDownloadRule
import com.nuvio.app.features.downloads.AutoDownloadScope
import com.nuvio.app.features.downloads.AutoDownloadStatus
import com.nuvio.app.features.downloads.DownloadKind
import com.nuvio.app.features.downloads.DownloadProfile
import com.nuvio.app.features.downloads.DownloadProfilesRepository
import com.nuvio.app.features.downloads.SeasonBatchStart
import java.nio.file.Files
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.downloads_auto_mix
import nuvio.composeapp.generated.resources.downloads_auto_random
import nuvio.composeapp.generated.resources.downloads_auto_part_count
import nuvio.composeapp.generated.resources.downloads_auto_more
import nuvio.composeapp.generated.resources.downloads_auto_fewer
import nuvio.composeapp.generated.resources.downloads_auto_shuffle
import nuvio.composeapp.generated.resources.downloads_auto_shuffle_saved
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.action_cancel
import nuvio.composeapp.generated.resources.action_save
import nuvio.composeapp.generated.resources.downloads_auto_button
import nuvio.composeapp.generated.resources.downloads_auto_button_on
import nuvio.composeapp.generated.resources.downloads_auto_delete_after
import nuvio.composeapp.generated.resources.downloads_auto_delete_no_trash_note
import nuvio.composeapp.generated.resources.downloads_auto_delete_note
import nuvio.composeapp.generated.resources.download_profile_laptop
import nuvio.composeapp.generated.resources.download_profile_tv
import nuvio.composeapp.generated.resources.downloads_auto_choices_note
import nuvio.composeapp.generated.resources.downloads_auto_dialog_title
import nuvio.composeapp.generated.resources.downloads_auto_keep_heading
import nuvio.composeapp.generated.resources.downloads_auto_keep_option
import nuvio.composeapp.generated.resources.downloads_auto_scope_heading
import nuvio.composeapp.generated.resources.downloads_auto_scope_latest
import nuvio.composeapp.generated.resources.downloads_auto_scope_next
import nuvio.composeapp.generated.resources.downloads_auto_turn_off
import nuvio.composeapp.generated.resources.downloads_auto_turn_on
import nuvio.composeapp.generated.resources.downloads_season_icon_name
import nuvio.composeapp.generated.resources.downloads_season_menu_download
import nuvio.composeapp.generated.resources.episodes_season
import nuvio.composeapp.generated.resources.downloads_season_button
import nuvio.composeapp.generated.resources.downloads_season_start
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import com.nuvio.app.features.details.components.AutoDownloadShowKeptNoteTag
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class AutoDownloadDialogTest {
    @get:Rule
    val compose = createComposeRule()

    private class FakeController : AutoDownloadController {
        override val rules = MutableStateFlow(emptyList<AutoDownloadRule>())
        override val statuses = MutableStateFlow(emptyMap<String, AutoDownloadStatus>())
        override val storageLimitGb = MutableStateFlow<Int?>(50)
        override val removals = MutableStateFlow(emptyList<AutoDownloadRemoval>())
        override var usesSystemTrash = true
        val saved = mutableListOf<Triple<String, Int, AutoDownloadScope>>()
        val turnedOff = mutableListOf<String>()
        val profiles = mutableListOf<Int>()

        val savedMixes = mutableListOf<AutoDownloadMix>()
        val shuffled = mutableListOf<Boolean>()
        override fun saveMix(profileId: Int, meta: MetaDetails, mix: AutoDownloadMix, deleteAfterWatching: Boolean, shuffle: Boolean) {
            profiles += profileId
            savedMixes += mix
            shuffled += shuffle
            savedDeleteAfterWatching += deleteAfterWatching
        }

        val savedDeleteAfterWatching = mutableListOf<Boolean>()

        override fun save(profileId: Int, meta: MetaDetails, keepCount: Int, scope: AutoDownloadScope, deleteAfterWatching: Boolean) {
            profiles += profileId
            saved += Triple(meta.id, keepCount, scope)
            savedDeleteAfterWatching += deleteAfterWatching
        }

        override fun keepDownload(profileId: Int, downloadId: String) = Unit

        override fun deleteDownloadNow(profileId: Int, downloadId: String) = Unit

        override fun turnOff(profileId: Int, ruleKey: String) {
            profiles += profileId
            turnedOff += ruleKey
        }

        override fun setStorageLimit(profileId: Int, limitGb: Int?) = Unit

        override fun checkNow() = Unit

        override val keptShowKeys = MutableStateFlow<Set<String>>(emptySet())
    }

    private val controller = FakeController()
    private val profile = 9_900_005
    private val otherProfile = 9_900_006
    private var shownProfile by mutableIntStateOf(profile)

    private val show = MetaDetails(
        id = "auto-dialog-test",
        type = "series",
        name = "Show",
        videos = listOf(
            MetaVideo(id = "auto-dialog-test:1:1", title = "One", released = "2020-01-01T00:00:00Z", season = 1, episode = 1),
        ),
    )

    private val existingRule = AutoDownloadRule(
        parentMetaType = "series",
        parentMetaId = "auto-dialog-test",
        title = "Show",
        keepCount = 10,
        scope = AutoDownloadScope.LatestReleased,
    )

    @org.junit.After
    fun resetKeyboardFocus() { com.nuvio.app.controller.ControllerManager.forceDeactivateController() }

    @Test
    fun a_kept_show_with_delete_after_watching_says_it_is_never_removed_automatically() {
        controller.keptShowKeys.value = setOf(existingRule.key)
        compose.setContent { NuvioTheme {
            AutoDownloadDialog(show, existingRule.copy(deleteAfterWatching = true), profile, controller, onDismiss = {})
        } }
        compose.onNodeWithTag(AutoDownloadShowKeptNoteTag).performScrollTo().assertIsDisplayed()

        // Without delete after watching there is nothing to explain.
        deleteSwitch().performScrollTo().performClick()
        compose.onAllNodesWithTag(AutoDownloadShowKeptNoteTag).assertCountEquals(0)
    }

    @Test
    fun a_show_that_is_not_kept_has_no_kept_note() {
        compose.setContent { NuvioTheme {
            AutoDownloadDialog(show, existingRule.copy(deleteAfterWatching = true), profile, controller, onDismiss = {})
        } }
        compose.onAllNodesWithTag(AutoDownloadShowKeptNoteTag).assertCountEquals(0)
    }

    @Test
    fun the_mix_action_draws_the_shared_focus_ring() {
        compose.setContent { NuvioTheme {
            AutoDownloadDialog(show, existingRule, profile, controller, onDismiss = {})
        } }
        compose.onNodeWithText(text(Res.string.downloads_auto_mix)).performScrollTo().assertDownloadsFocusRing()
    }

    @Test
    fun mix_counters_and_shuffle_draw_the_shared_focus_ring() {
        compose.setContent { NuvioTheme {
            AutoDownloadDialog(show, existingRule.copy(mix = AutoDownloadMix(1, 2, 3)),
                profile, controller, onDismiss = {})
        } }
        listOf(Res.string.downloads_auto_scope_next, Res.string.downloads_auto_scope_latest,
            Res.string.downloads_auto_random).forEach { part ->
            listOf(Res.string.downloads_auto_fewer, Res.string.downloads_auto_more).forEach {
                compose.onNodeWithContentDescription(text(it, text(part))).performScrollTo().assertDownloadsFocusRing()
            }
        }
        compose.onNodeWithText(text(Res.string.downloads_auto_shuffle)).performScrollTo().assertDownloadsFocusRing()
    }

    @Test
    fun a_mix_saves_three_counts_up_to_twenty_for_the_original_profile() {
        controller.rules.value = listOf(existingRule.copy(mix = AutoDownloadMix(1, 19, 9)))
        showButton()
        openDialog(Res.string.downloads_auto_button_on)
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_more, text(Res.string.downloads_auto_scope_latest))).performClick()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_more, text(Res.string.downloads_auto_scope_latest))).assertIsNotEnabled()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_more, text(Res.string.downloads_auto_random))).performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_shuffle)).performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_shuffle_saved)).assertIsNotEnabled()
        compose.runOnIdle { shownProfile = otherProfile }
        compose.onNodeWithText(text(Res.string.action_save)).performClick()
        assertEquals(listOf(AutoDownloadMix(1, 20, 10)), controller.savedMixes)
        assertEquals(listOf(true), controller.shuffled)
        assertEquals(listOf(profile), controller.profiles)
    }

    @Test
    fun zero_turns_parts_off_and_an_empty_mix_cannot_be_saved() {
        controller.rules.value = listOf(existingRule.copy(mix = AutoDownloadMix(nextUnwatched = 1)))
        showButton()
        openDialog(Res.string.downloads_auto_button_on)
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_fewer, text(Res.string.downloads_auto_scope_next))).performClick()
        compose.onNodeWithText(text(Res.string.action_save)).assertIsNotEnabled()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_fewer, text(Res.string.downloads_auto_scope_next))).assertIsNotEnabled()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_more, text(Res.string.downloads_auto_random))).performClick()
        compose.onNodeWithText(text(Res.string.action_save)).performClick()
        assertEquals(listOf(AutoDownloadMix(randomRewatch = 1)), controller.savedMixes)
    }

    @Test
    fun switching_to_a_mix_and_cancelling_saves_nothing() {
        showButton()
        openDialog(Res.string.downloads_auto_button)
        compose.onNodeWithText(text(Res.string.downloads_auto_mix)).performScrollTo().performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_part_count, text(Res.string.downloads_auto_scope_next), 3)).assertExists()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_more, text(Res.string.downloads_auto_random))).performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_shuffle)).performClick()
        compose.onNodeWithText(text(Res.string.action_cancel)).performClick()
        assertEquals(emptyList(), controller.savedMixes)
        assertEquals(emptyList(), controller.shuffled)
        assertEquals(emptyList(), controller.saved)
    }

    @Test
    fun the_download_button_opens_a_menu_with_download_season_and_auto_download() {
        showButton()

        compose.onNodeWithContentDescription(buttonName).performClick()

        compose.onNodeWithText(text(Res.string.downloads_season_menu_download, text(Res.string.episodes_season, 1))).assertIsDisplayed()
        compose.onNodeWithText(text(Res.string.downloads_auto_button)).assertIsDisplayed()
    }

    @Test
    fun the_dialog_has_headings_and_starts_from_the_default_choices() {
        showButton()

        openDialog(Res.string.downloads_auto_button)

        compose.onNodeWithText(text(Res.string.downloads_auto_dialog_title, "Show")).assertIsDisplayed()
        compose.onNode(hasText(text(Res.string.downloads_auto_keep_heading)) and isHeading()).assertIsDisplayed()
        compose.onNode(hasText(text(Res.string.downloads_auto_scope_heading)) and isHeading()).assertExists()
        compose.onNodeWithText(episodes(AutoDownloadRule.DefaultKeepCount)).assertIsSelected()
        compose.onNodeWithText(text(Res.string.downloads_auto_scope_next)).assertIsSelected()
    }

    @Test
    fun turning_it_on_saves_the_chosen_count_and_episodes() {
        showButton()
        openDialog(Res.string.downloads_auto_button)

        compose.onNodeWithText(episodes(5)).performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_scope_latest)).performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_on)).performClick()

        assertEquals(listOf(Triple("auto-dialog-test", 5, AutoDownloadScope.LatestReleased)), controller.saved)
        compose.onNodeWithText(text(Res.string.downloads_auto_dialog_title, "Show")).assertDoesNotExist()
    }

    @Test
    fun the_dialog_itself_says_nothing_about_the_result_the_controller_does_once_it_knows() {
        NuvioToastController.dismiss()
        showButton()
        openDialog(Res.string.downloads_auto_button)

        compose.onNodeWithText(text(Res.string.downloads_auto_turn_on)).performClick()

        assertEquals(1, controller.saved.size)
        assertEquals(null, NuvioToastController.currentToast.value)
    }

    @Test
    fun deleting_after_watching_is_off_until_it_is_ticked() {
        showButton()
        openDialog(Res.string.downloads_auto_button)

        deleteSwitch().assertIsOff()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_on)).performClick()

        assertEquals(listOf(false), controller.savedDeleteAfterWatching)
    }

    @Test
    fun ticking_delete_after_watching_saves_it_and_it_is_ticked_when_the_dialog_reopens() {
        showButton()
        openDialog(Res.string.downloads_auto_button)

        deleteSwitch().performScrollTo().assertHasClickAction().performClick()
        deleteSwitch().assertIsOn()
        compose.onNodeWithText(text(Res.string.downloads_auto_delete_note), substring = true).assertExists()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_on)).performClick()

        assertEquals(listOf(true), controller.savedDeleteAfterWatching)
        compose.runOnIdle { controller.rules.value = listOf(existingRule.copy(deleteAfterWatching = true)) }
        openDialog(Res.string.downloads_auto_button_on)
        deleteSwitch().assertIsOn()
    }

    @Test
    fun the_delete_option_is_one_switch_named_by_its_title_that_is_off_or_on() {
        showButton()
        openDialog(Res.string.downloads_auto_button)

        compose.onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)).assertCountEquals(1)
        deleteSwitch().performScrollTo().assertIsDisplayed().assertIsOff().assertHasClickAction()
        deleteSwitch().performSemanticsAction(SemanticsActions.OnClick)
        deleteSwitch().assertIsOn()
        deleteSwitch().performClick()
        deleteSwitch().assertIsOff()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_on)).performClick()

        assertEquals(listOf(false), controller.savedDeleteAfterWatching)
    }

    @Test
    fun the_options_are_named_radio_buttons_of_two_groups_and_are_chosen_with_the_keyboard() {
        showButton()
        openDialog(Res.string.downloads_auto_button)
        val radioButton = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
        val inGroup = hasAnyAncestor(SemanticsMatcher.keyIsDefined(SemanticsProperties.SelectableGroup))

        (AutoDownloadRule.keepCountOptions.map(::episodes) + text(Res.string.downloads_auto_scope_next) + text(Res.string.downloads_auto_scope_latest))
            .forEach { name -> compose.onNodeWithContentDescription(name).assert(radioButton).assert(inGroup) }
        compose.onNodeWithContentDescription(episodes(10)).requestFocus().performKeyInput { pressKey(Key.Enter) }
        compose.onNodeWithContentDescription(episodes(10)).assertIsSelected()
        compose.onNodeWithContentDescription(episodes(AutoDownloadRule.DefaultKeepCount)).assertIsNotSelected()
    }

    @Test
    fun the_dialog_says_so_when_this_computer_has_no_trash() {
        controller.usesSystemTrash = false
        showButton()
        openDialog(Res.string.downloads_auto_button)

        compose.onNodeWithText(text(Res.string.downloads_auto_delete_no_trash_note)).assertExists()
    }

    @Test
    fun the_dialog_does_not_mention_a_missing_trash_when_there_is_one() {
        showButton()
        openDialog(Res.string.downloads_auto_button)

        compose.onNodeWithText(text(Res.string.downloads_auto_delete_no_trash_note)).assertDoesNotExist()
    }

    @Test
    fun cancel_changes_nothing() {
        showButton()
        openDialog(Res.string.downloads_auto_button)

        compose.onNodeWithText(episodes(1)).performClick()
        compose.onNodeWithText(text(Res.string.action_cancel)).performClick()

        assertEquals(emptyList(), controller.saved)
        assertEquals(emptyList(), controller.turnedOff)
        compose.onNodeWithText(text(Res.string.downloads_auto_dialog_title, "Show")).assertDoesNotExist()
    }

    @Test
    fun a_show_with_a_rule_says_so_in_the_menu_and_opens_with_its_choices() {
        controller.rules.value = listOf(existingRule)
        showButton()

        openDialog(Res.string.downloads_auto_button_on)

        compose.onNodeWithText(episodes(10)).assertIsSelected()
        compose.onNodeWithText(text(Res.string.downloads_auto_scope_latest)).assertIsSelected()
        compose.onNodeWithText(episodes(2)).performClick()
        compose.onNodeWithText(text(Res.string.action_save)).performClick()
        assertEquals(listOf(Triple("auto-dialog-test", 2, AutoDownloadScope.LatestReleased)), controller.saved)
    }

    @Test
    fun seven_episodes_can_be_chosen_and_a_rule_that_keeps_seven_opens_with_seven() {
        showButton()
        openDialog(Res.string.downloads_auto_button)
        compose.onNodeWithContentDescription(episodes(7)).performClick()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_on)).performClick()
        assertEquals(listOf(Triple("auto-dialog-test", 7, AutoDownloadScope.NextUnwatched)), controller.saved)

        compose.runOnIdle { controller.rules.value = listOf(existingRule.copy(keepCount = 7, scope = AutoDownloadScope.NextUnwatched)) }
        openDialog(Res.string.downloads_auto_button_on)
        compose.onNodeWithContentDescription(episodes(7)).assertIsSelected()
        compose.onNodeWithContentDescription(text(Res.string.downloads_auto_scope_next)).assertIsSelected()
    }

    @Test
    fun turn_off_removes_the_rule_of_the_show() {
        controller.rules.value = listOf(existingRule)
        showButton()
        openDialog(Res.string.downloads_auto_button_on)

        compose.onNodeWithText(text(Res.string.downloads_auto_turn_off)).performClick()

        assertEquals(listOf(existingRule.key), controller.turnedOff)
        assertEquals(emptyList(), controller.saved)
    }

    @Test
    fun a_profile_switch_while_the_dialog_is_open_keeps_the_change_with_the_profile_it_was_opened_for() {
        showButton()
        openDialog(Res.string.downloads_auto_button)

        compose.runOnIdle { shownProfile = otherProfile }
        compose.waitForIdle()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_on)).performClick()

        assertEquals(listOf(profile), controller.profiles)
    }

    @Test
    fun turn_off_is_for_the_profile_the_dialog_was_opened_for() {
        controller.rules.value = listOf(existingRule)
        showButton()
        openDialog(Res.string.downloads_auto_button_on)

        compose.runOnIdle { shownProfile = otherProfile }
        compose.waitForIdle()
        compose.onNodeWithText(text(Res.string.downloads_auto_turn_off)).performClick()

        assertEquals(listOf(profile), controller.profiles)
    }

    @Test
    fun the_note_names_the_auto_download_profile_and_falls_back_to_the_default() {
        DesktopStorage.setRootDirForTest(Files.createTempDirectory("auto-download-note"))
        try {
            showButton()
            openDialog(Res.string.downloads_auto_button)
            assertChoicesNote(text(Res.string.download_profile_laptop))

            compose.onNodeWithText(text(Res.string.action_cancel)).performClick()
            val named = DownloadProfilesRepository.create(profile, "Train", DownloadProfile.laptop.choices)
            DownloadProfilesRepository.setDefault(profile, named.id, DownloadKind.Automatic)
            openDialog(Res.string.downloads_auto_button)
            assertChoicesNote("Train")

            compose.onNodeWithText(text(Res.string.action_cancel)).performClick()
            DownloadProfilesRepository.setDefault(profile, null, DownloadKind.Automatic)
            DownloadProfilesRepository.setDefault(profile, "tv")
            openDialog(Res.string.downloads_auto_button)
            assertChoicesNote(text(Res.string.download_profile_tv))
        } finally {
            DesktopStorage.setRootDirForTest(null)
        }
    }

    private fun assertChoicesNote(profileName: String) {
        val note = text(Res.string.downloads_auto_choices_note, profileName)
        assertEquals("Uses the $profileName profile. Change it in Settings, Media, Downloads.", note)
        compose.waitUntil(5_000) {
            compose.onAllNodes(hasText(note)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(note).performScrollTo().assertIsDisplayed()
    }

    private fun showButton() {
        compose.setContent {
            NuvioTheme {
                SeasonDownloadButton(
                    meta = show,
                    seasonNumber = 1,
                    profileId = shownProfile,
                    startBatch = { SeasonBatchStart.Started },
                    autoDownloads = controller,
                )
            }
        }
    }

    private val buttonName get() = text(Res.string.downloads_season_icon_name, text(Res.string.episodes_season, 1))

    private fun openDialog(menuItem: StringResource) {
        // The button keeps one name whether or not the show has a rule.
        compose.onNodeWithContentDescription(buttonName).performClick()
        compose.onNodeWithText(text(menuItem)).performClick()
    }

    private fun deleteSwitch() = compose.onNode(
        hasContentDescription(text(Res.string.downloads_auto_delete_after)) and
            SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch),
    )

    private fun isHeading() = SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading)

    private fun episodes(count: Int): String =
        runBlocking { getPluralString(Res.plurals.downloads_auto_keep_option, count, count) }

    private fun text(resource: StringResource, vararg arguments: Any): String =
        runBlocking { getString(resource, *arguments) }
}
