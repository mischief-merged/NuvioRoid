package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import com.nuvio.app.features.debrid.DebridStreamLanguage
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.Test
import kotlin.test.assertEquals

class DownloadProfilesTest {
    private fun source(name: String, bytes: Long) = StreamItem(
        name = name, url = "https://example.test/$bytes.mkv", addonName = "Test", addonId = "test",
        behaviorHints = StreamBehaviorHints(videoSize = bytes),
    )

    @Test
    fun no_limit_at_a_chosen_resolution_prefers_an_encode_over_a_disc_copy() {
        val disc = source("1080p REMUX", 35_000_000_000)
        val encode = source("1080p WEB-DL", 2_000_000_000)
        assertEquals(listOf(encode, disc), rankBatchCandidates(listOf(disc, encode), BatchQuality.P1080, runtimeMinutes = 120))
    }

    private val profileId = 9_916_100
    private val otherId = 9_916_101

    @BeforeTest
    fun use_test_storage() {
        DesktopStorage.setRootDirForTest(Files.createTempDirectory("download-profiles-test"))
    }

    @AfterTest
    fun restore_storage() {
        DesktopStorage.setRootDirForTest(null)
    }

    private val filmSources get() = listOf(
        source("2160p REMUX", 50_000_000_000),
        source("1080p WEB-DL", 10_000_000_000),
        source("720p x265", 1_100_000_000),
        source("1080p x265", 1_800_000_000),
        source("1080p tiny", 500_000_000),
    )

    private fun ranked(profile: DownloadProfile, sources: List<StreamItem> = filmSources, movie: Boolean = true, minutes: Int? = 120) =
        rankBatchCandidates(sources, profile.choices.quality, profile.choices.maxBitrateMbps,
            profile.choices.audioLanguage, minutes, sizePreference = profile.choices.sizePreference,
            movie = movie).map { it.name }

    @Test
    fun built_in_profiles_choose_their_size_and_quality() {
        assertEquals("1080p x265", ranked(DownloadProfile.laptop).first())
        assertEquals("1080p WEB-DL", ranked(DownloadProfile.tv).first())
        assertEquals("2160p REMUX", ranked(DownloadProfile.best).first())
    }

    @Test
    fun laptop_falls_back_to_720_when_only_that_resolution_fits() {
        assertEquals("720p x265", ranked(DownloadProfile.laptop, filmSources.filter { it.name != "1080p x265" }).first())
    }

    @Test
    fun the_closest_above_comes_before_small_and_unknown_sources() {
        val sources = listOf(source("1080p small", 100_000_000), source("1080p far", 30_000_000_000),
            source("1080p near", 2_200_000_000))
        assertEquals(listOf("1080p near", "1080p far", "1080p small"), ranked(DownloadProfile.laptop, sources))
        assertTrue(DownloadProfile.laptop.choices.sizePreference!!.isAbove(2_200_000_000, 120, true))
    }

    @Test
    fun episode_ranges_scale_with_runtime_and_unknown_runtime_has_a_sane_estimate() {
        val size = DownloadProfile.laptop.choices.sizePreference!!
        assertEquals(DownloadSizeRange(300_000_000, 700_000_000), size.range(45, false))
        assertEquals(DownloadSizeRange(600_000_000, 1_400_000_000), size.range(90, false))
        assertEquals(size.range(45, false), size.range(null, false))
        assertEquals(DownloadSizeRange(1_000_000_000, 2_000_000_000), size.range(null, true))
        val sources = listOf(source("1080p disc", 8_000_000_000), source("720p normal", 500_000_000))
        assertEquals("720p normal", ranked(DownloadProfile.laptop, sources, false, 45).first())
    }

    @Test
    fun efficient_encodes_break_ties_inside_the_range() {
        val sources = listOf(source("1080p x264", 1_500_000_000), source("1080p HEVC", 1_500_000_001))
        assertEquals("1080p HEVC", ranked(DownloadProfile.laptop, sources).first())
    }

    @Test
    fun new_profiles_use_laptop_and_legacy_choices_become_custom_without_rewriting_them() {
        assertEquals("laptop", DownloadProfilesRepository.load(profileId).defaultId)
        val payload = "{\"quality\":\"P720\",\"maxBitrateMbps\":8}"
        SeasonDownloadDefaultsStorage.savePayload(profileId, payload)
        val settings = DownloadProfilesRepository.load(profileId)
        assertEquals("custom", settings.defaultId)
        assertEquals(BatchQuality.P720, settings.defaultProfile().choices.quality)
        assertEquals(8, settings.defaultProfile().choices.maxBitrateMbps)
        assertEquals(payload, SeasonDownloadDefaultsStorage.loadPayload(profileId))
        assertEquals("laptop", DownloadProfilesRepository.load(otherId).defaultId)
    }

    @Test
    fun confirm_and_settings_share_the_ask_switch_and_default() {
        val choices = SeasonDownloadChoices(profileId)
        choices.selectProfile("tv")
        choices.dontAskAgain = true
        assertEquals(DownloadProfile.tv.choices, choices.confirm())
        assertFalse(DownloadProfilesRepository.load(profileId).askEachTime)
        assertEquals("tv", DownloadProfilesRepository.load(profileId).defaultId)
        DownloadProfilesRepository.setAsk(profileId, true)
        assertTrue(DownloadProfilesRepository.load(profileId).askEachTime)
    }

    @Test
    fun advanced_choices_are_for_one_download_only() {
        val choices = SeasonDownloadChoices(profileId)
        choices.advanced = true
        choices.quality = BatchQuality.P480
        assertEquals(BatchQuality.P480, choices.confirm().quality)
        assertEquals("laptop", DownloadProfilesRepository.load(profileId).defaultId)
    }

    @Test
    fun unchanged_advanced_choices_keep_each_profiles_ranking() {
        DownloadProfile.builtIns.forEach { profile ->
            val choices = SeasonDownloadChoices(profileId)
            choices.selectProfile(profile.id)
            choices.advanced = true
            val confirmed = choices.confirm()
            assertEquals(profile.choices, confirmed)
            assertEquals(ranked(profile), ranked(profile.copy(choices = confirmed)))
        }
    }

    @Test
    fun changing_only_the_advanced_language_keeps_the_selected_size_and_encode_rules() {
        DownloadProfile.builtIns.forEach { profile ->
            val choices = SeasonDownloadChoices(profileId)
            choices.selectProfile(profile.id)
            choices.advanced = true
            choices.audioLanguage = DebridStreamLanguage.EN
            val confirmed = choices.confirm()
            assertEquals(profile.choices.copy(audioLanguage = DebridStreamLanguage.EN), confirmed)
            assertEquals(ranked(profile), ranked(profile.copy(choices = confirmed)))
        }
        assertEquals(DownloadProfileSettings(), DownloadProfilesRepository.load(profileId))
    }

    @Test
    fun an_advanced_bitrate_limit_uses_the_highest_bitrate_that_fits() {
        val normal = source("1080p WEB-DL", 2_000_000_000)
        val large = source("1080p BluRay", 35_000_000_000)
        val disc = source("1080p REMUX", 34_000_000_000)
        val overLimit = source("1080p WEB-DL", 40_000_000_000)
        val choices = SeasonDownloadChoices(profileId)
        choices.advanced = true
        choices.quality = BatchQuality.P1080
        choices.maxBitrateMbps = 40
        val confirmed = choices.confirm()
        assertEquals(listOf(large, disc, normal), rankBatchCandidates(listOf(normal, disc, overLimit, large),
            confirmed.quality, confirmed.maxBitrateMbps, runtimeMinutes = 120,
            sizePreference = confirmed.sizePreference, movie = true))
    }

    @Test
    fun a_saved_normal_encode_preference_does_not_override_an_explicit_bitrate_limit() {
        val normal = source("1080p WEB-DL", 2_000_000_000)
        val disc = source("1080p REMUX", 35_000_000_000)
        val preferences = listOf(DownloadSizePreference(),
            DownloadSizePreference(filmMinBytes = 1_000_000_000, filmMaxBytes = 36_000_000_000))
        preferences.forEach { preference ->
            assertEquals(listOf(disc, normal), rankBatchCandidates(listOf(normal, disc), BatchQuality.P1080,
                maxBitrateMbps = 40, runtimeMinutes = 120, sizePreference = preference, movie = true))
        }
    }

    @Test
    fun a_profile_resolution_edit_still_filters_to_the_chosen_resolution() {
        val sources = listOf(source("2160p WEB-DL", 1_500_000_000), source("1080p WEB-DL", 1_600_000_000))
        val edited = DownloadProfile.laptop.copy(choices = DownloadProfile.laptop.choices.copy(
            quality = BatchQuality.P1080,
            sizePreference = DownloadProfile.laptop.choices.sizePreference!!.copy(resolutions = emptyList())))
        assertEquals(listOf("1080p WEB-DL"), ranked(edited, sources))
    }

    @Test
    fun changing_only_the_advanced_bitrate_replaces_the_profile_size_rules() {
        val choices = SeasonDownloadChoices(profileId)
        choices.advanced = true
        choices.maxBitrateMbps = 40
        val confirmed = choices.confirm()
        assertEquals("1080p WEB-DL", ranked(DownloadProfile.laptop.copy(choices = confirmed)).first())
        assertEquals(null, confirmed.sizePreference?.range(120, true))
    }

    @Test
    fun an_explicit_advanced_resolution_without_a_limit_prefers_a_normal_encode() {
        val choices = SeasonDownloadChoices(profileId)
        choices.advanced = true
        choices.quality = BatchQuality.P1080
        val confirmed = choices.confirm()
        val disc = source("1080p REMUX", 35_000_000_000)
        val normal = source("1080p WEB-DL", 2_000_000_000)
        assertEquals(listOf(normal, disc), rankBatchCandidates(listOf(disc, normal), confirmed.quality,
            sizePreference = confirmed.sizePreference, runtimeMinutes = 120, movie = true))
    }

    @Test
    fun user_profiles_can_be_saved_duplicated_renamed_deleted_and_built_ins_reset() {
        val created = DownloadProfilesRepository.create(profileId, "Small", DownloadProfile.laptop.choices)
        DownloadProfilesRepository.edit(profileId, created.copy(name = "Smaller", choices = created.choices.copy(maxBitrateMbps = 4)))
        val duplicate = DownloadProfilesRepository.duplicate(profileId, created.id, "Copy")
        assertEquals(4, duplicate.choices.maxBitrateMbps)
        DownloadProfilesRepository.setDefault(profileId, duplicate.id)
        DownloadProfilesRepository.delete(profileId, duplicate.id)
        assertEquals("laptop", DownloadProfilesRepository.load(profileId).defaultId)
        DownloadProfilesRepository.delete(profileId, "laptop")
        DownloadProfilesRepository.edit(profileId, DownloadProfile.laptop.copy(choices = DownloadProfile.laptop.choices.copy(maxBitrateMbps = 4)))
        DownloadProfilesRepository.reset(profileId, "laptop")
        assertEquals(DownloadProfile.laptop, DownloadProfilesRepository.load(profileId).profiles.first { it.id == "laptop" })
        assertEquals("Smaller", DownloadProfilesRepository.load(profileId).profiles.first { it.id == created.id }.name)
    }

    @Test
    fun separate_defaults_fall_back_to_the_shared_default() {
        DownloadProfilesRepository.setDefault(profileId, "tv", DownloadKind.Films)
        DownloadProfilesRepository.setDefault(profileId, "best", DownloadKind.Automatic)
        assertEquals("tv", DownloadProfilesRepository.load(profileId).defaultProfile(DownloadKind.Films).id)
        assertEquals("best", DownloadProfilesRepository.load(profileId).defaultProfile(DownloadKind.Automatic).id)
        assertEquals("laptop", DownloadProfilesRepository.load(profileId).defaultProfile(DownloadKind.Shows).id)
        assertEquals(DownloadProfile.best.choices, DownloadProfilesRepository.choices(profileId, DownloadKind.Automatic))
    }

    @Test
    fun unreadable_profile_data_keeps_the_legacy_fallback() {
        SeasonDownloadDefaultsRepository.save(profileId, SeasonDownloadDefaults(BatchQuality.P720))
        SeasonDownloadDefaultsStorage.saveProfilesPayload(profileId, "broken")
        assertEquals(BatchQuality.P720, DownloadProfilesRepository.choices(profileId).quality)
    }

    @Test
    fun profiles_survive_a_real_store_reload() {
        val created = DownloadProfilesRepository.create(profileId, "Small", DownloadProfile.laptop.choices)
        DownloadProfilesRepository.setDefault(profileId, created.id)
        DownloadProfilesRepository.setAsk(profileId, false)
        DesktopStorage.resetInMemoryStores()
        val restored = DownloadProfilesRepository.load(profileId)
        assertEquals(created, restored.defaultProfile())
        assertFalse(restored.askEachTime)
        assertTrue(Files.exists(DesktopStorage.rootDir.resolve("nuvio_season_download_defaults.properties")))
    }

    @Test
    fun the_movie_request_carries_the_profile_range() {
        val request = MetaDetails(id = "film", type = "movie", name = "Film").movieBatchRequest(DownloadProfile.laptop.choices)
        assertEquals(DownloadProfile.laptop.choices.sizePreference, request.sizePreference)
    }

    @Test
    fun the_automatic_engine_carries_the_profile_range() = runBlocking {
        DownloadProfilesRepository.setDefault(profileId, "tv", DownloadKind.Automatic)
        val store = AutoDownloadStore(MemoryAutoDownloadPayloads()) { profileId }
        store.upsert(profileId, testRule())
        val requests = mutableListOf<SeasonBatchRequest>()
        val engine = AutoDownloadEngine(store, loadEpisodes = { listOf(testEpisode(1)) }, isWatched = { _, _ -> false },
            downloads = { emptyList() }, seasonDefaults = { DownloadProfilesRepository.choices(it, DownloadKind.Automatic) },
            startBatch = { requests += it; SeasonBatchStart.Started }, cancelBatch = { _, _ -> }, nowEpochMs = { 0L })
        engine.runCheck()
        assertEquals(DownloadProfile.tv.choices.sizePreference, requests.single().sizePreference)
    }

    @Test
    fun trip_planning_uses_the_profile_range() = runBlocking {
        val episode = testEpisode(1)
        val normal = source("1080p WEB-DL", 500_000_000)
        val disc = source("1080p REMUX", 8_000_000_000)
        val plan = planTripFill(1, listOf(TripShowCandidate("series", "show", "Show")), emptyList(),
            DownloadProfile.laptop.choices, isEpisodeWatched = { _, _ -> false },
            loadShowMeta = { TripShowMeta("Show", listOf(episode)) }, fetchStreams = { _, _, _ -> listOf(disc, normal) })
        assertEquals(normal, plan.plannedEpisodes.single().selectedStream)
    }

    @Test
    fun returning_from_advanced_restores_the_named_profile() {
        val choices = SeasonDownloadChoices(profileId)
        choices.advanced = true
        choices.quality = BatchQuality.P480
        choices.selectProfile(choices.selectedId)
        assertEquals(DownloadProfile.laptop.choices, choices.confirm())
    }

    @Test
    fun confirming_a_profile_updates_the_shared_default_until_separate_defaults_are_set() {
        val choices = SeasonDownloadChoices(profileId, kind = DownloadKind.Films)
        choices.selectProfile("tv")
        choices.confirm()
        assertEquals("tv", DownloadProfilesRepository.load(profileId).defaultProfile(DownloadKind.Shows).id)
        DownloadProfilesRepository.setDefault(profileId, "laptop", DownloadKind.Films)
        val separate = SeasonDownloadChoices(profileId, kind = DownloadKind.Films)
        separate.selectProfile("best")
        separate.confirm()
        assertEquals("tv", DownloadProfilesRepository.load(profileId).defaultId)
        assertEquals("best", DownloadProfilesRepository.load(profileId).filmDefaultId)
    }

    @Test
    fun a_deleted_profile_cannot_be_reused_by_an_open_chooser_or_editor() {
        val created = DownloadProfilesRepository.create(profileId, "Small", DownloadProfile.laptop.choices)
        val choices = SeasonDownloadChoices(profileId)
        choices.selectProfile(created.id)
        DownloadProfilesRepository.delete(profileId, created.id)
        val replacement = DownloadProfilesRepository.create(profileId, "Other", DownloadProfile.tv.choices)
        assertNotEquals(created.id, replacement.id)
        assertFailsWith<IllegalArgumentException> { choices.confirm() }
        assertFailsWith<IllegalArgumentException> { DownloadProfilesRepository.edit(profileId, created.copy(name = "Changed")) }
    }

    @Test
    fun an_unchanged_first_start_save_keeps_laptop_as_the_default() {
        SeasonDownloadChoices(profileId, saved = SeasonDownloadDefaults()).confirm()
        assertEquals("laptop", DownloadProfilesRepository.load(profileId).defaultId)
        assertEquals(SeasonDownloadDefaults(), SeasonDownloadDefaultsRepository.load(profileId))
    }

    @Test
    fun a_legacy_preference_edit_updates_custom_and_the_old_storage_together() {
        DownloadProfilesRepository.setDefault(profileId, "tv")
        val updated = SeasonDownloadDefaults(BatchQuality.P720, maxBitrateMbps = 8)
        SeasonDownloadDefaultsRepository.save(profileId, updated)
        DesktopStorage.resetInMemoryStores()
        assertEquals(updated, DownloadProfilesRepository.load(profileId).defaultProfile().choices)
        assertEquals(updated, SeasonDownloadDefaultsRepository.load(profileId))
    }

    @Test
    fun no_limit_also_demotes_disc_sized_sources_without_a_disc_label() {
        val large = source("1080p BluRay", 35_000_000_000)
        val normal = source("1080p WEB-DL", 2_000_000_000)
        assertEquals(listOf(normal, large), rankBatchCandidates(listOf(large, normal), BatchQuality.P1080,
            runtimeMinutes = 120, movie = true))
        assertEquals(listOf(normal, large), rankBatchCandidates(listOf(large, normal), BatchQuality.P1080, movie = true))
    }

    @Test
    fun first_start_with_a_prefilled_language_keeps_laptop_and_its_range() {
        val saved = SeasonDownloadDefaults(audioLanguage = DebridStreamLanguage.EN)
        SeasonDownloadChoices(profileId, saved = saved).confirm()
        assertEquals(DownloadProfile.laptop.choices, DownloadProfilesRepository.choices(profileId))
        assertEquals(saved, SeasonDownloadDefaultsRepository.load(profileId))
    }

    @Test
    fun playback_saves_preserve_all_download_defaults_and_profile_edits() {
        DownloadProfilesRepository.setDefault(profileId, "tv")
        DownloadProfilesRepository.setDefault(profileId, "laptop", DownloadKind.Films)
        DownloadProfilesRepository.setDefault(profileId, "best", DownloadKind.Automatic)
        DownloadProfilesRepository.setAsk(profileId, false)
        val before = DownloadProfilesRepository.load(profileId)
        SeasonDownloadDefaultsRepository.savePlaybackChoices(profileId, SeasonDownloadDefaults(BatchQuality.P720, audioLanguage = DebridStreamLanguage.FR))
        DesktopStorage.resetInMemoryStores()
        assertEquals(before, DownloadProfilesRepository.load(profileId))
        assertEquals(BatchQuality.P720, SeasonDownloadDefaultsRepository.load(profileId).quality)
    }

    @Test
    fun playback_saves_snapshot_existing_legacy_download_choices_before_changing_them() {
        SeasonDownloadDefaultsStorage.savePayload(profileId, "{\"quality\":\"P1080\",\"maxBitrateMbps\":8}")
        val before = DownloadProfilesRepository.load(profileId)
        SeasonDownloadDefaultsRepository.savePlaybackChoices(profileId, SeasonDownloadDefaults(BatchQuality.P720))
        assertEquals(before, DownloadProfilesRepository.load(profileId))
    }

    @Test
    fun advanced_best_available_prefers_the_largest_source_of_the_same_resolution() {
        val choices = SeasonDownloadChoices(profileId)
        choices.advanced = true
        choices.quality = BatchQuality.BestAvailable
        val selected = choices.confirm()
        val disc = source("1080p REMUX", 35_000_000_000)
        val normal = source("1080p WEB-DL", 2_000_000_000)
        assertEquals(disc, rankBatchCandidates(listOf(normal, disc), selected.quality,
            sizePreference = selected.sizePreference, runtimeMinutes = 120, movie = true).first())
    }

    @Test
    fun travel_prefers_smaller_sources_for_every_built_in_profile() {
        val sources = listOf(source("2160p REMUX", 50_000_000_000), source("2160p WEB-DL", 12_000_000_000),
            source("1080p WEB-DL", 10_000_000_000), source("1080p x265", 1_800_000_000), source("720p x265", 1_100_000_000))
        listOf(DownloadProfile.laptop to "720p x265", DownloadProfile.tv to "1080p WEB-DL", DownloadProfile.best to "720p x265").forEach { (profile, expected) ->
            assertEquals(expected, rankStreamsByPreferences(sources, profile.choices.quality,
                sizePreference = profile.choices.sizePreference, runtimeMinutes = 120, movie = true, travelMode = true).first().name)
        }
    }
}
