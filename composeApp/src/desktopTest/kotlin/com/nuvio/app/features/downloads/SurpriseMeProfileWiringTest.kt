package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.WantedContent
import com.nuvio.app.features.trakt.TraktHideRecommendationResult
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Surprise me uses the same profile ranking and oversize guard as an automatic download.
 * These tests call those functions, and the real repository, rather than a stand-in enqueue.
 */
class SurpriseMeProfileWiringTest {
    private val rankProfileId = 159_220
    private val videoId = "tt159rank"
    private lateinit var root: Path

    private val realBackend = DownloadsRepository.backend
    private val realHold = DownloadsRepository.connectionHold
    private val realLimits = DownloadsRepository.autoDownloadLimits
    private val realFreeSpace = DownloadsRepository.freeSpaceHold
    private val realTrip = DownloadsRepository.onProfileReadyForTrip
    private val realBlocked = DownloadsRepository.onStorageLimitBlocked

    @BeforeTest
    fun use_a_temporary_profile_store() {
        root = Files.createTempDirectory("surprise-profile-wiring")
        DesktopStorage.setRootDirForTest(root)
        MetaDetailsRepository.clear()
    }

    @AfterTest
    fun restore_stores() {
        MetaDetailsRepository.clear()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
        DownloadsRepository.connectionHold = realHold
        DownloadsRepository.autoDownloadLimits = realLimits
        DownloadsRepository.freeSpaceHold = realFreeSpace
        DownloadsRepository.onProfileReadyForTrip = realTrip
        DownloadsRepository.onStorageLimitBlocked = realBlocked
        DesktopStorage.setRootDirForTest(null)
        root.toFile().deleteRecursively()
    }

    @Test
    fun the_automatic_profile_ranks_the_source_and_a_legacy_choice_keeps_its_order() = runBlocking {
        val huge = source("2160p REMUX", 20_000_000_000L, "https://cdn.example.com/huge.mkv")
        val mid = source("1080p WEB-DL", 12_000_000_000L, "https://cdn.example.com/mid.mkv")
        val fit = source("1080p x265", 1_500_000_000L, "https://cdn.example.com/fit.mkv")
        rememberStreams(listOf(huge, mid, fit))
        val episode = movieEpisode()
        val wanted = WantedContent(title = "Profile Film", year = 2024)

        // No profile has been chosen. The saved legacy choice is still the automatic profile, and it
        // has no size range, so the old highest-resolution order is kept.
        SeasonDownloadDefaultsRepository.save(rankProfileId, SeasonDownloadDefaults())
        assertNull(surpriseSeasonDefaults(rankProfileId).sizePreference)
        assertEquals(huge.url, fetchSurpriseStreams(episode, surpriseSeasonDefaults(rankProfileId), wanted).first().url)

        // Laptop is the automatic profile. A new profile that wants the large source is not selected,
        // and the legacy choice is still Best available. Laptop's range wins.
        val hugeProfile = DownloadProfilesRepository.create(rankProfileId, "Huge", DownloadProfile.best.choices)
        DownloadProfilesRepository.setDefault(rankProfileId, "laptop", DownloadKind.Automatic)
        assertEquals(BatchQuality.BestAvailable, SeasonDownloadDefaultsRepository.load(rankProfileId).quality)
        assertEquals(DownloadProfile.laptop.choices.sizePreference, surpriseSeasonDefaults(rankProfileId).sizePreference)
        assertEquals(fit.url, fetchSurpriseStreams(episode, surpriseSeasonDefaults(rankProfileId), wanted).first().url)

        // The separate automatic profile is the one that was set, not Laptop and not the legacy choice.
        DownloadProfilesRepository.setDefault(rankProfileId, hugeProfile.id, DownloadKind.Automatic)
        assertEquals(hugeProfile.choices.sizePreference, surpriseSeasonDefaults(rankProfileId).sizePreference)
        assertEquals(huge.url, fetchSurpriseStreams(episode, surpriseSeasonDefaults(rankProfileId), wanted).first().url)
    }

    @Test
    fun an_oversized_announcement_is_rejected_and_the_next_source_replaces_it() = runBlocking {
        val backend = AnnouncingBackend()
        val profileId = ProfileRepository.activeProfileId
        val hugeUrl = "https://cdn.example.com/huge.mkv"
        val fitUrl = "https://cdn.example.com/fits.mkv"
        val announced = 30_000_000_000L
        backend.onStart = { url, progress, _ ->
            progress(0L, if (url == hugeUrl) announced else 1_500_000_000L)
        }
        installRepository(backend)
        val capped = DownloadProfile.laptop.choices.copy(maxBitrateMbps = 10)
        val profile = DownloadProfilesRepository.create(profileId, "Capped", capped)
        DownloadProfilesRepository.setDefault(profileId, profile.id, DownloadKind.Automatic)
        assertEquals(10, surpriseSeasonDefaults(profileId).maxBitrateMbps)

        val seenChoices = mutableListOf<SeasonDownloadDefaults>()
        val engine = engine(
            profileId = profileId,
            streams = listOf(
                claimed("1080p", "[💾 2 GB] Film.2024.1080p.mkv\nfirst listing", hugeUrl),
                claimed("1080p", "[💾 1.5 GB] Film.2024.1080p.mkv\nsecond listing", fitUrl),
            ),
            onChoices = { seenChoices += it },
        )
        engine.runCheck()

        assertEquals(capped.sizePreference, seenChoices.single().sizePreference)
        assertEquals(listOf(hugeUrl, fitUrl), backend.started)
        assertEquals(listOf(hugeUrl), backend.cancelled)
        val item = DownloadsRepository.uiState.value.items.single()
        assertEquals(DownloadStatus.Downloading, item.status)
        assertEquals(fitUrl, item.sourceUrl)
        assertTrue(item.surprisePick)
        assertTrue(item.stopIfFarTooLarge)
        assertEquals(10, item.maxBitrateMbps)
        assertEquals(100, item.knownRuntimeMinutes)
        assertTrue(sourceUrlKey(hugeUrl) in item.triedSources)
        assertFalse(item.rejectedAsTooLarge)
        assertEquals(item.id, engineStore.currentPicks(profileId).single().downloadId)

        backend.started.clear()
        engine.runCheck()
        assertEquals(emptyList(), backend.started)
        assertEquals(item.id, DownloadsRepository.uiState.value.items.single().id)
    }

    @Test
    fun a_later_check_does_not_start_a_source_the_guard_already_rejected() = runBlocking {
        val backend = AnnouncingBackend()
        val profileId = ProfileRepository.activeProfileId
        val firstUrl = "https://cdn.example.com/first.mkv"
        val secondUrl = "https://cdn.example.com/second.mkv"
        backend.onStart = { _, progress, _ -> progress(0L, 30_000_000_000L) }
        installRepository(backend)
        DownloadProfilesRepository.setDefault(profileId, "laptop", DownloadKind.Automatic)
        var now = 1_000_000_000L
        val engine = engine(
            profileId = profileId,
            streams = listOf(
                claimed("1080p", "[💾 2 GB] Film.2024.1080p.mkv\nfirst listing", firstUrl),
                claimed("1080p", "[💾 2 GB] Film.2024.1080p.mkv\nsecond listing", secondUrl),
            ),
            nowEpochMs = { now },
        )
        engine.runCheck()

        val failed = DownloadsRepository.uiState.value.items.single()
        assertEquals(DownloadStatus.Failed, failed.status)
        assertTrue(failed.rejectedAsTooLarge)
        assertTrue(failed.stopIfFarTooLarge)
        assertTrue(sourceUrlKey(firstUrl) in failed.triedSources)
        assertTrue(sourceUrlKey(secondUrl) in failed.triedSources)
        assertEquals(listOf(firstUrl, secondUrl), backend.started)
        assertTrue(engineStore.currentPicks(profileId).isEmpty())

        now += 3_600_000L + 1L
        backend.started.clear()
        backend.cancelled.clear()
        engine.runCheck()

        assertEquals(emptyList(), backend.started)
        assertEquals(emptyList(), backend.cancelled)
        val still = DownloadsRepository.uiState.value.items.single()
        assertEquals(failed.id, still.id)
        assertTrue(still.rejectedAsTooLarge)
        assertTrue(engineStore.currentPicks(profileId).isEmpty())
    }

    private lateinit var engineStore: SurpriseMeStore

    private fun installRepository(backend: AnnouncingBackend) {
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
        DownloadsRepository.connectionHold = ConnectionHold()
        DownloadsRepository.freeSpaceHold = FreeSpaceHold(loadFloorGb = { null }, saveFloorGb = { _, _ -> })
        DownloadsRepository.onProfileReadyForTrip = {}
        DownloadsRepository.onStorageLimitBlocked = {}
        DownloadsRepository.autoDownloadLimits = object : AutoDownloadLimits {
            override fun storageLimitBytes(): Long? = null
            override val minFreeBytes: Long = 0L
        }
        DownloadsRepository.ensureLoaded()
    }

    private fun engine(
        profileId: Int,
        streams: List<StreamItem>,
        onChoices: (SeasonDownloadDefaults) -> Unit = {},
        nowEpochMs: () -> Long = { 1_000_000_000L },
    ): SurpriseMeEngine {
        val payloads = object : SurpriseMePayloads {
            val saved = mutableMapOf<Int, String>()
            override fun load(profileId: Int): String? = saved[profileId]
            override fun save(profileId: Int, payload: String) { saved[profileId] = payload }
            override fun saveUnreadable(profileId: Int, payload: String) = Unit
        }
        engineStore = SurpriseMeStore(payloads) { profileId }
        engineStore.setEnabled(profileId, true)
        return SurpriseMeEngine(
            store = engineStore,
            isTraktConnected = { false },
            loadTraktRecommendations = { emptyList() },
            loadFallbackCandidates = {
                listOf(
                    SurpriseCandidate(
                        identity = SurprisePickIdentity("movie", "tt159size"),
                        title = "Sized Film",
                        reason = SurprisePickReason(SurprisePickSource.Library),
                    ),
                )
            },
            loadDetails = { _, _ ->
                MetaDetails(
                    id = "tt159size",
                    type = "movie",
                    name = "Sized Film",
                    releaseInfo = "2024",
                    runtime = "100 min",
                )
            },
            todayIsoDate = { "2026-12-05" },
            nowEpochMs = nowEpochMs,
            downloads = { DownloadsRepository.uiState.value.items },
            seasonDefaults = ::surpriseSeasonDefaults,
            fetchStreams = { _, defaults, _ ->
                onChoices(defaults)
                streams
            },
            prepareStream = { stream, _ -> stream },
            enqueuePick = ::enqueueSurpriseFromProfile,
            hideOnTrakt = { _, _, _ -> TraktHideRecommendationResult.Hidden },
            scheduleSkipRemoval = { _, _, _, _, _, _ -> false },
            cancelSkipRemoval = { _, _ -> false },
            runDueRemovals = { emptyMap() },
            deleteScheduledNow = { _, _ -> null },
        )
    }

    private fun rememberStreams(streams: List<StreamItem>) {
        MetaDetailsRepository.putCachedMetaForTest(
            MetaDetails(
                id = videoId,
                type = "movie",
                name = "Profile Film",
                releaseInfo = "2024",
                videos = listOf(MetaVideo(id = videoId, title = "Profile Film", streams = streams)),
            ),
        )
    }

    private fun movieEpisode() = SeasonBatchEpisode(
        videoId = videoId,
        seasonNumber = 0,
        episodeNumber = 1,
        title = null,
        thumbnail = null,
        runtimeMinutes = 120,
        movie = SeasonBatchMovie(metaId = videoId, metaType = "movie", title = "Profile Film"),
    )

    private fun source(name: String, bytes: Long, url: String) = StreamItem(
        name = name,
        url = url,
        addonName = "Test",
        addonId = "test",
        behaviorHints = StreamBehaviorHints(videoSize = bytes),
    )

    private fun claimed(name: String, description: String, url: String) = StreamItem(
        name = name,
        description = description,
        url = url,
        addonName = "Addon",
        addonId = "addon:1",
    )

    private class AnnouncingBackend : DownloadsBackend {
        var payload: String? = null
        val started = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        var onStart: (url: String, progress: (Long, Long?) -> Unit, success: (String, Long?) -> Unit) -> Unit = { _, _, _ -> }

        override fun loadPayload(): String? = payload
        override fun savePayload(payload: String) { this.payload = payload }
        override fun restoreItem(item: DownloadItem): DownloadItem = item

        override fun start(
            request: DownloadPlatformRequest,
            onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
            onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
            onFailure: (message: String) -> Unit,
            onPaused: () -> Unit,
        ): DownloadsTaskHandle {
            started += request.item.sourceUrl
            onStart(request.item.sourceUrl, onProgress, onSuccess)
            return object : DownloadsTaskHandle {
                override fun cancel() { cancelled += request.item.sourceUrl }
            }
        }

        override fun removeFile(localFileUri: String?): Boolean = true
        override fun removePartialFile(destinationFileName: String): Boolean = true
        override fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? = null
        override fun inspectFile(localFileUri: String): DownloadedFileFacts = DownloadedFileFacts(exists = false)
        override fun trashFile(localFileUri: String): Boolean = true
    }
}
