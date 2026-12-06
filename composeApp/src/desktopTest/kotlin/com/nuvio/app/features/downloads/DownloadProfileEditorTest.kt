package com.nuvio.app.features.downloads

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.ui.NuvioTheme
import com.nuvio.app.features.debrid.DebridStreamLanguage
import com.nuvio.app.features.settings.DownloadSettingsContent
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import java.nio.file.Files
import org.junit.After
import org.junit.Before
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadProfileEditorTest {
    @get:Rule val compose = createComposeRule()
    private val owner = 9_916_104

    @Before fun use_test_storage() {
        DesktopStorage.setRootDirForTest(Files.createTempDirectory("download-profile-editor-test"))
    }

    @After fun restore_storage() { DesktopStorage.setRootDirForTest(null) }

    private fun showSettings() {
        compose.setContent {
            NuvioTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DownloadSettingsContent(owner, isTablet = true)
                }
            }
        }
        compose.waitUntil { compose.onAllNodesWithText("Ask which profile each time").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun edit(index: Int) {
        compose.onAllNodesWithText("Edit")[index].performScrollTo().performClick()
        compose.onNodeWithText("Edit profile").assertIsDisplayed()
    }

    private fun pickQuality(label: String) {
        compose.onNodeWithContentDescription("Quality").performScrollTo().performClick()
        compose.onNodeWithContentDescription(label).performClick()
    }

    private fun save() {
        compose.onNodeWithText("Save").performClick()
        compose.waitUntil { compose.onAllNodes(isDialog()).fetchSemanticsNodes().isEmpty() }
        compose.waitForIdle()
        DesktopStorage.resetInMemoryStores()
    }

    private fun saved(id: String) = DownloadProfilesRepository.load(owner).profiles.first { it.id == id }.choices

    private fun source(name: String, bytes: Long) = StreamItem(
        name = name, url = "https://example.test/$bytes.mkv", addonName = "Test", addonId = "test",
        behaviorHints = StreamBehaviorHints(videoSize = bytes),
    )

    private fun rank(choices: SeasonDownloadDefaults, vararg sources: StreamItem) =
        rankBatchCandidates(sources.toList(), choices.quality, choices.maxBitrateMbps, choices.audioLanguage,
            runtimeMinutes = 120, sizePreference = choices.sizePreference, movie = true)

    private val legacyPayload = "{\"quality\":\"P1080\"}"

    private fun migrateLegacy(): SeasonDownloadDefaults {
        SeasonDownloadDefaultsStorage.savePayload(owner, legacyPayload)
        val settings = DownloadProfilesRepository.load(owner)
        assertEquals("custom", settings.defaultId)
        assertEquals(null, settings.defaultProfile().choices.sizePreference)
        return settings.defaultProfile().choices
    }

    @Test fun saving_migrated_custom_twice_keeps_the_old_choices_and_source_order() {
        val original = migrateLegacy()
        val disc = source("1080p REMUX", 35_000_000_000)
        val normal = source("1080p WEB-DL", 2_000_000_000)
        showSettings()
        repeat(2) {
            edit(3)
            save()
            assertEquals(listOf(disc, normal), rank(saved("custom"), disc, normal))
            assertEquals(original, saved("custom"))
            assertEquals("custom", DownloadProfilesRepository.load(owner).defaultId)
            assertEquals(legacyPayload, SeasonDownloadDefaultsStorage.loadPayload(owner))
        }
    }

    @Test fun renaming_migrated_custom_does_not_add_size_or_encode_rules() {
        val original = migrateLegacy()
        showSettings()
        edit(3)
        compose.onNodeWithText("Name").performTextReplacement("My choice")
        save()
        assertEquals(original, saved("custom"))
        assertEquals("My choice", DownloadProfilesRepository.load(owner).defaultProfile().name)
    }

    @Test fun changing_a_migrated_profiles_language_does_not_add_size_or_encode_rules() {
        val original = migrateLegacy()
        showSettings()
        edit(3)
        compose.onNodeWithContentDescription("Download audio language").performScrollTo().performClick()
        compose.onNodeWithText(DebridStreamLanguage.EN.label).performScrollTo().performClick()
        save()
        assertEquals(original.copy(audioLanguage = DebridStreamLanguage.EN), saved("custom"))
        assertEquals(legacyPayload, SeasonDownloadDefaultsStorage.loadPayload(owner))
    }

    private fun savedPreference() = SeasonDownloadDefaults(BatchQuality.P1080, sizePreference = DownloadSizePreference(
        filmMinBytes = 1_000_000_007, filmMaxBytes = 36_000_000_000,
        episodeMinBytes = 300_000_007, episodeMaxBytes = 700_000_007,
        preferNormalEncode = false, resolutions = listOf(1080),
    ))

    @Test fun saving_a_profile_preserves_unexposed_flags_and_exact_byte_values() {
        val original = savedPreference()
        val profile = DownloadProfilesRepository.create(owner, "My choice", original)
        showSettings()
        edit(3)
        save()
        assertEquals(original, saved(profile.id))
    }

    @Test fun editing_one_size_bound_keeps_other_values_and_the_existing_encode_rule() {
        val original = savedPreference()
        val profile = DownloadProfilesRepository.create(owner, "My choice", original)
        showSettings()
        edit(3)
        compose.onNodeWithText("Film size to (GB)").performScrollTo().performTextReplacement("40")
        save()
        assertEquals(original.copy(sizePreference = original.sizePreference!!.copy(filmMaxBytes = 40_000_000_000)), saved(profile.id))
    }

    @Test fun adding_a_size_range_to_migrated_custom_does_not_add_an_unselected_encode_rule() {
        val original = migrateLegacy()
        showSettings()
        edit(3)
        compose.onNodeWithText("Film size from (GB)").performScrollTo().performTextReplacement("1")
        compose.onNodeWithText("Film size to (GB)").performScrollTo().performTextReplacement("2")
        save()
        val expected = original.copy(sizePreference = DownloadSizePreference(
            filmMinBytes = 1_000_000_000, filmMaxBytes = 2_000_000_000, preferNormalEncode = false))
        assertEquals(expected, saved("custom"))
        val disc = source("1080p REMUX", 35_000_000_000)
        val normal = source("1080p WEB-DL", 2_000_000_000)
        assertEquals(listOf(normal, disc), rank(saved("custom"), disc, normal))
    }

    @Test fun the_largest_source_switch_still_changes_the_encode_preference_when_requested() {
        migrateLegacy()
        val disc = source("1080p REMUX", 35_000_000_000)
        val normal = source("1080p WEB-DL", 2_000_000_000)
        showSettings()
        edit(3)
        compose.onNodeWithText("Prefer largest source").performScrollTo().performClick()
        save()
        assertEquals(listOf(disc, normal), rank(saved("custom"), normal, disc))
        edit(3)
        compose.onNodeWithText("Prefer largest source").performScrollTo().performClick()
        save()
        assertEquals(listOf(normal, disc), rank(saved("custom"), disc, normal))
    }

    @Test fun undoing_encode_changes_before_saving_keeps_the_absent_preference() {
        val original = migrateLegacy()
        showSettings()
        edit(3)
        listOf("Prefer efficient encodes", "Prefer largest source").forEach { label ->
            repeat(2) { compose.onNodeWithText(label).performScrollTo().performClick() }
        }
        save()
        assertEquals(original, saved("custom"))
    }

    @Test fun confirming_laptops_current_quality_keeps_its_saved_choices_and_ranking() {
        showSettings()
        edit(0)
        pickQuality("Best available")
        save()
        val choices = saved("laptop")
        val normal = source("1080p x265", 1_800_000_000)
        val high = source("2160p x265", 1_500_000_000)
        val low = source("480p x265", 1_600_000_000)
        val above = source("1080p x265", 2_200_000_000)
        assertEquals(listOf(normal), rank(choices, high, low, normal))
        assertEquals(listOf(above), rank(choices, low, above))
        assertEquals(DownloadProfile.laptop.choices, choices)
    }

    @Test fun confirming_tvs_current_quality_keeps_its_saved_choices_and_ranking() {
        showSettings()
        edit(1)
        pickQuality("Best available")
        save()
        val choices = saved("tv")
        val low = source("720p WEB-DL", 10_000_000_000)
        val above = source("1080p WEB-DL", 16_000_000_000)
        val high = source("2160p WEB-DL", 12_000_000_000)
        assertEquals(listOf(above), rank(choices, low, above))
        assertEquals(listOf(high, above), rank(choices, low, above, high))
        assertEquals(DownloadProfile.tv.choices, choices)
    }

    @Test fun confirming_a_user_profiles_current_quality_keeps_its_resolution_list() {
        val choices = DownloadProfile.laptop.choices.copy(sizePreference =
            DownloadProfile.laptop.choices.sizePreference!!.copy(resolutions = listOf(720)))
        val profile = DownloadProfilesRepository.create(owner, "Small", choices)
        showSettings()
        edit(3)
        pickQuality("Best available")
        save()
        assertEquals(choices, saved(profile.id))
    }

    @Test fun changing_quality_can_choose_a_resolution_outside_the_original_profile() {
        showSettings()
        edit(0)
        pickQuality("480p")
        save()
        val choices = saved("laptop")
        val low = source("480p WEB-DL", 1_500_000_000)
        val normal = source("1080p WEB-DL", 1_600_000_000)
        assertEquals(BatchQuality.P480, choices.quality)
        assertEquals(listOf(low), rank(choices, normal, low))
    }

    @Test fun changing_from_a_specific_resolution_to_best_available_allows_all_resolutions() {
        showSettings()
        edit(0)
        pickQuality("480p")
        save()
        edit(0)
        pickQuality("Best available")
        save()
        val choices = saved("laptop")
        val high = source("2160p WEB-DL", 1_500_000_000)
        val normal = source("1080p WEB-DL", 1_600_000_000)
        assertEquals(BatchQuality.BestAvailable, choices.quality)
        assertEquals(listOf(high, normal), rank(choices, normal, high))
    }

    @Test fun a_new_profile_is_named_as_new_until_it_has_been_saved() {
        showSettings()
        compose.onNodeWithText("New profile").performScrollTo().performClick()
        compose.onNode(hasText("New profile") and hasAnyAncestor(isDialog())).assertIsDisplayed()
        compose.onNodeWithText("Edit profile").assertDoesNotExist()
        compose.onNodeWithText("Name").performTextReplacement("Small")
        save()
        assertEquals("Small", DownloadProfilesRepository.load(owner).profiles.last().name)
        edit(3)
    }
}
