package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.trakt.TraktExternalIds
import com.nuvio.app.features.trakt.TraktHideRecommendationResult
import com.nuvio.app.features.trakt.TraktRecommendationItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SurpriseMeEngineTest {
    private class MemorySurprisePayloads : SurpriseMePayloads {
        val saved = mutableMapOf<Int, String>()
        val unreadable = mutableMapOf<Int, String>()

        /** Runs once, after this save has been written and before the caller publishes it. */
        var onSave: (() -> Unit)? = null

        override fun load(profileId: Int): String? = saved[profileId]
        override fun save(profileId: Int, payload: String) {
            saved[profileId] = payload
            val hook = onSave
            onSave = null
            hook?.invoke()
        }

        override fun saveUnreadable(profileId: Int, payload: String) {
            unreadable[profileId] = payload
        }
    }

    private val surprisePayloads = MemorySurprisePayloads()
    private val autoPayloads = MemoryAutoDownloadPayloads()
    @Volatile
    private var activeProfile = 1
    @Volatile
    private var now = 1_000_000_000L
    private var todayIso = "2026-12-05"

    private var traktConnected = false
    private var traktRecommendations: List<TraktRecommendationItem>? = emptyList()
    private var fallbackCandidates: List<SurpriseCandidate> = emptyList()
    private val detailsById = mutableMapOf<String, MetaDetails>()
    private val streamsByVideoId = mutableMapOf<String, List<StreamItem>>()
    private val items = mutableListOf<DownloadItem>()
    private val autoRules = mutableSetOf<String>()
    private val watchedIdentities = mutableSetOf<String>()
    private val startedIdentities = mutableSetOf<String>()
    private val watchedEpisodes = mutableSetOf<String>()
    private val finishedDownloadIds = mutableSetOf<String>()
    private val trashedDownloadIds = mutableListOf<String>()
    private val hideCalls = mutableListOf<Pair<String, String>>()
    private var nextHideResult: TraktHideRecommendationResult = TraktHideRecommendationResult.Hidden
    private var hideGate: CompletableDeferred<Unit>? = null
    private var hideEntered: CompletableDeferred<Unit>? = null
    private var disableOnPrepare = false
    private var undoBeforeEnsure = false
    private enum class InitialSkipRace { Keep, Undo }
    private var raceBeforeInitialSchedule: InitialSkipRace? = null
    private var autoLimitBytes: Long? = null
    private var totalLimitBytes: Long? = null
    private var freeBytes: Long? = 100L * BytesPerGigabyte
    private var userFloorBytes: Long = 0L
    private var holdReason: LimitedConnectionReason? = null
    private var idSeq = 0

    private lateinit var autoStore: AutoDownloadStore
    private lateinit var deleteAfterWatching: DeleteAfterWatching
    private lateinit var surpriseStore: SurpriseMeStore
    private lateinit var engine: SurpriseMeEngine

    @BeforeTest
    fun set_up() {
        createStack()
    }

    @AfterTest
    fun tear_down() {
        DownloadsRepository.clearLocalState()
    }

    private fun createStack() {
        autoStore = AutoDownloadStore(autoPayloads, nowEpochMs = { now }) { activeProfile }
        surpriseStore = SurpriseMeStore(surprisePayloads) { activeProfile }
        deleteAfterWatching = DeleteAfterWatching(
            store = autoStore,
            downloads = { items.toList() },
            isWatchedToTheEnd = { it.id in finishedDownloadIds },
            isInPlayer = { false },
            hasLaterEpisode = { _, _ -> true },
            removeDownload = { downloadId, _, stillWanted ->
                if (!stillWanted()) {
                    AutoDownloadRemovalResult.Changed
                } else {
                    trashedDownloadIds += downloadId
                    items.removeAll { it.id == downloadId }
                    AutoDownloadRemovalResult.Removed
                }
            },
            nowEpochMs = { now },
            onSkipCommitted = { profileId, item ->
                engine.commitSkipFromRemoval(profileId, item)
            },
        )
        engine = SurpriseMeEngine(
            store = surpriseStore,
            isTraktConnected = { traktConnected },
            loadTraktRecommendations = { traktRecommendations },
            loadFallbackCandidates = { fallbackCandidates },
            loadDetails = { type, id -> detailsById["$type|$id"] },
            todayIsoDate = { todayIso },
            nowEpochMs = { now },
            downloads = { items.toList() },
            seasonDefaults = { SeasonDownloadDefaults() },
            fetchStreams = { episode, _, _ -> streamsByVideoId[episode.videoId].orEmpty() },
            prepareStream = { stream, _ ->
                if (disableOnPrepare) surpriseStore.setEnabled(activeProfile, false)
                stream
            },
            enqueuePick = { _, candidate, meta, episode, stream ->
                val downloadId = "dl-${++idSeq}"
                val isMovie = episode.movie != null
                items += DownloadItem(
                    id = downloadId,
                    contentType = meta.type,
                    parentMetaId = meta.id,
                    parentMetaType = meta.type,
                    videoId = episode.videoId,
                    title = meta.name.ifBlank { candidate.title },
                    seasonNumber = episode.seasonNumber.takeIf { !isMovie },
                    episodeNumber = episode.episodeNumber.takeIf { !isMovie },
                    episodeTitle = episode.title,
                    streamTitle = stream.streamLabel,
                    providerName = stream.addonName,
                    sourceUrl = stream.playableDirectUrl.orEmpty(),
                    localFileUri = "file:/downloads/$downloadId.mp4",
                    fileName = "$downloadId.mp4",
                    status = DownloadStatus.Completed,
                    downloadedBytes = stream.behaviorHints.videoSize ?: 1_000_000_000L,
                    totalBytes = stream.behaviorHints.videoSize ?: 1_000_000_000L,
                    createdAtEpochMs = now,
                    updatedAtEpochMs = now,
                    surprisePick = true,
                )
                downloadId
            },
            hideOnTrakt = { _, contentType, pathId ->
                hideCalls += contentType to pathId
                hideEntered?.complete(Unit)
                hideGate?.await()
                nextHideResult
            },
            scheduleSkipRemoval = { profileId, item, holdMs, preserveKeep, afterCancelEpoch, keptAtDecision ->
                if (!preserveKeep) {
                    when (raceBeforeInitialSchedule) {
                        InitialSkipRace.Keep -> {
                            raceBeforeInitialSchedule = null
                            deleteAfterWatching.keep(profileId, item.id)
                            engine.onDownloadKept(profileId, item.id)
                        }
                        InitialSkipRace.Undo -> {
                            raceBeforeInitialSchedule = null
                            val pickKey = surpriseStore.currentPicks(profileId).firstOrNull { it.downloadId == item.id }?.pickKey
                            if (pickKey != null) engine.undoSkip(profileId, pickKey)
                        }
                        null -> Unit
                    }
                }
                if (preserveKeep && undoBeforeEnsure) {
                    undoBeforeEnsure = false
                    val pickKey = surpriseStore.currentPicks(profileId).firstOrNull { it.downloadId == item.id }?.pickKey
                    if (pickKey != null) engine.undoSkip(profileId, pickKey)
                }
                deleteAfterWatching.scheduleSkipRemoval(
                    profileId,
                    item,
                    holdMs,
                    preserveKeep,
                    afterCancelEpoch,
                    keptAtDecision,
                )
            },
            cancelSkipRemoval = { profileId, downloadId ->
                deleteAfterWatching.cancelSkipRemoval(profileId, downloadId)
            },
            runDueRemovals = { profileId ->
                deleteAfterWatching.runDue(profileId)
            },
            deleteScheduledNow = { profileId, downloadId ->
                deleteAfterWatching.deleteNow(profileId, downloadId)
            },
            pauseDownload = { id ->
                val idx = items.indexOfFirst { it.id == id }
                if (idx >= 0) items[idx] = items[idx].copy(status = DownloadStatus.Paused)
            },
            resumeDownload = { id ->
                val idx = items.indexOfFirst { it.id == id }
                if (idx >= 0) items[idx] = items[idx].copy(status = DownloadStatus.Downloading)
            },
            deleteIncompleteDownload = { id, stillWanted ->
                if (!stillWanted()) {
                    DownloadDeleteResult.NotMoved
                } else {
                    items.removeAll { it.id == id }
                    DownloadDeleteResult.Removed
                }
            },
            hasAutoDownloadRule = { type, id -> autoDownloadRuleKey(type, id) in autoRules },
            isTitleWatched = { identity -> identity.allCandidateIds().any { it in watchedIdentities } },
            isTitleStarted = { identity -> identity.allCandidateIds().any { it in startedIdentities } },
            isEpisodeWatched = { identity, ep ->
                identity.allCandidateIds().any { "${it}|${ep.seasonNumber}|${ep.episodeNumber}" in watchedEpisodes }
            },
            isDownloadFinished = { it.id in finishedDownloadIds },
            autoStorageLimitBytes = { autoLimitBytes },
            totalStorageLimitBytes = { totalLimitBytes },
            autoDownloadBytes = {
                items.filter { it.autoDownloadRuleKey != null || it.tripFill || it.surprisePick }
                    .sumOf { maxOf(it.downloadedBytes, it.totalBytes ?: 0L) }
            },
            allDownloadBytes = { items.sumOf { maxOf(it.downloadedBytes, it.totalBytes ?: 0L) } },
            userFreeSpaceFloorBytes = { userFloorBytes },
            destinationFreeBytes = { _, _ -> freeBytes },
            connectionHoldReason = { holdReason },
            keepDownload = { profileId, downloadId -> deleteAfterWatching.keep(profileId, downloadId) },
            isDownloadKept = { profileId, downloadId ->
                autoStore.isKept(profileId, downloadId) || autoStore.hasPendingKeep(profileId, downloadId)
            },
            currentCancelEpoch = { autoStore.currentCancelEpoch() },
            wasRemovalCancelledAfter = { profileId, downloadId, afterEpoch ->
                autoStore.wasRemovalCancelledAfter(profileId, downloadId, afterEpoch)
            },
        )
    }

    private fun registerMovie(id: String, title: String, sizeBytes: Long = 1_000_000_000L, released: String = "2024-01-10") {
        detailsById["movie|$id"] = MetaDetails(
            id = id,
            type = "movie",
            name = title,
            releaseInfo = released.take(4),
            runtime = "120 min",
        )
        streamsByVideoId[id] = listOf(
            StreamItem(
                name = "1080p",
                url = "https://cdn.example.com/$id.mp4",
                addonName = "Addon",
                addonId = "addon:1",
                behaviorHints = StreamBehaviorHints(videoSize = sizeBytes),
            ),
        )
    }

    private fun registerSeries(id: String, title: String, episodes: List<Pair<Int, Int>>, sizeBytes: Long = 500_000_000L) {
        detailsById["series|$id"] = MetaDetails(
            id = id,
            type = "series",
            name = title,
            videos = episodes.map { (season, episode) ->
                val videoId = "$id:$season:$episode"
                streamsByVideoId[videoId] = listOf(
                    StreamItem(
                        name = "1080p",
                        url = "https://cdn.example.com/$id-s${season}e${episode}.mp4",
                        addonName = "Addon",
                        addonId = "addon:1",
                        behaviorHints = StreamBehaviorHints(videoSize = sizeBytes),
                    ),
                )
                MetaVideo(
                    id = videoId,
                    title = "Episode $episode",
                    season = season,
                    episode = episode,
                    released = "2024-01-10",
                )
            },
        )
    }

    @Test
    fun off_by_default_count_5_persists_per_profile_and_loads_legacy_auto_download_data_unchanged() = runBlocking {
        autoPayloads.saved[1] = """{"deleteAfterWatchingMode":"Off","storageLimitGb":25,"rules":[{"parentMetaType":"series","parentMetaId":"tt1","title":"Show","keepCount":3,"scope":"NextUnwatched"}]}"""
        createStack()

        assertEquals(1, autoStore.profileId())
        assertEquals(DeleteAfterWatchingMode.Off, autoStore.deleteAfterWatchingMode.value)
        assertEquals(25, autoStore.storageLimitGb.value)
        assertEquals(1, autoStore.rules.value.size)
        assertFalse(surpriseStore.isEnabled(1))
        assertEquals(5, surpriseStore.targetCount(1))

        assertTrue(surpriseStore.setEnabled(1, true))
        assertTrue(surpriseStore.setTargetCount(1, 3))
        activeProfile = 2
        assertFalse(surpriseStore.isEnabled(2))
        assertEquals(5, surpriseStore.targetCount(2))
        activeProfile = 1
        assertTrue(surpriseStore.isEnabled(1))
        assertEquals(3, surpriseStore.targetCount(1))
    }

    @Test
    fun trakt_picks_download_whole_film_and_first_unwatched_regular_episode_with_exclusions() = runBlocking {
        traktConnected = true
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 5)

        registerMovie("tt10", "Watched Film")
        watchedIdentities += "tt10"

        registerMovie("tt11", "Downloaded Film")
        items += DownloadItem(
            id = "manual-11",
            contentType = "movie",
            parentMetaId = "tt11",
            parentMetaType = "movie",
            videoId = "tt11",
            title = "Downloaded Film",
            streamTitle = "1080p",
            providerName = "Addon",
            sourceUrl = "https://cdn.example.com/tt11.mp4",
            fileName = "tt11.mp4",
            status = DownloadStatus.Completed,
            downloadedBytes = 100L,
            createdAtEpochMs = 1L,
            updatedAtEpochMs = 1L,
        )

        registerMovie("tt12", "Fresh Film")
        registerSeries("tt20", "Fresh Show", episodes = listOf(0 to 1, 1 to 1, 1 to 2, 1 to 3))
        watchedEpisodes += "tt20|1|1"

        registerSeries("tt21", "Ruled Show", episodes = listOf(1 to 1))
        autoRules += autoDownloadRuleKey("series", "tt21")

        traktRecommendations = listOf(
            TraktRecommendationItem("movie", "tt10", "Watched Film", ids = TraktExternalIds(trakt = 10, imdb = "tt10")),
            TraktRecommendationItem("movie", "tt11", "Downloaded Film", ids = TraktExternalIds(trakt = 11, imdb = "tt11")),
            TraktRecommendationItem("movie", "tt12", "Fresh Film", ids = TraktExternalIds(trakt = 12, imdb = "tt12")),
            TraktRecommendationItem("series", "tt21", "Ruled Show", ids = TraktExternalIds(trakt = 21, imdb = "tt21")),
            TraktRecommendationItem("series", "tt20", "Fresh Show", ids = TraktExternalIds(trakt = 20, imdb = "tt20"), genres = listOf("drama")),
        )

        engine.runCheck()

        val picks = surpriseStore.currentPicks(1)
        assertEquals(listOf("movie|tt12", "series|tt20"), picks.map { it.pickKey })
        assertEquals(SurprisePickSource.TraktRecommendations, picks[0].reason.source)
        assertNull(picks[0].seasonNumber)
        assertEquals(1, picks[1].seasonNumber)
        assertEquals(2, picks[1].episodeNumber)
        assertEquals("drama", picks[1].reason.detail)
        assertTrue(items.any { it.parentMetaId == "tt12" && !it.isEpisode && it.surprisePick })
        assertTrue(items.any { it.parentMetaId == "tt20" && it.seasonNumber == 1 && it.episodeNumber == 2 && it.surprisePick })
    }

    @Test
    fun fallback_uses_watchlist_and_library_titles_not_yet_started() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 5)

        registerMovie("tt30", "Started Film")
        startedIdentities += "tt30"
        registerMovie("tt31", "Watchlist Film")
        registerSeries("tt32", "Library Show", episodes = listOf(1 to 1, 1 to 2))

        fallbackCandidates = listOf(
            SurpriseCandidate(SurprisePickIdentity("movie", "tt30"), "Started Film", reason = SurprisePickReason(SurprisePickSource.Watchlist)),
            SurpriseCandidate(SurprisePickIdentity("movie", "tt31"), "Watchlist Film", reason = SurprisePickReason(SurprisePickSource.Watchlist)),
            SurpriseCandidate(SurprisePickIdentity("series", "tt32"), "Library Show", reason = SurprisePickReason(SurprisePickSource.Library)),
        )

        engine.runCheck()

        val picks = surpriseStore.currentPicks(1)
        assertEquals(listOf("movie|tt31", "series|tt32"), picks.map { it.pickKey })
        assertEquals(SurprisePickSource.Watchlist, picks[0].reason.source)
        assertEquals(SurprisePickSource.Library, picks[1].reason.source)
        assertEquals(1, picks[1].seasonNumber)
        assertEquals(1, picks[1].episodeNumber)
    }

    @Test
    fun skip_schedules_removal_with_delay_supports_undo_and_never_returns_even_without_trakt() = runBlocking {
        traktConnected = false
        autoStore.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.Off)
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)

        registerMovie("tt40", "First Pick")
        registerMovie("tt41", "Second Pick")
        fallbackCandidates = listOf(
            SurpriseCandidate(SurprisePickIdentity("movie", "tt40", tmdbId = 400), "First Pick", reason = SurprisePickReason(SurprisePickSource.Library)),
            SurpriseCandidate(SurprisePickIdentity("movie", "tt41"), "Second Pick", reason = SurprisePickReason(SurprisePickSource.Library)),
        )

        engine.runCheck()
        val firstPick = surpriseStore.currentPicks(1).single()
        assertEquals("movie|tt40", firstPick.pickKey)

        // Skip and undo before delay expires -> stays, not skipped, no Trakt call.
        assertNotNull(engine.skipPick(1, firstPick.pickKey))
        assertEquals(SurprisePickStatus.PendingSkip, surpriseStore.currentPicks(1).single().status)
        assertTrue(autoStore.removals(1).any { it.downloadId == firstPick.downloadId && it.isSurpriseSkip })

        assertTrue(engine.undoSkip(1, firstPick.pickKey))
        assertEquals(SurprisePickStatus.Active, surpriseStore.currentPicks(1).single().status)
        assertTrue(autoStore.removals(1).isEmpty())
        assertTrue(hideCalls.isEmpty())

        // Skip again and let delay pass -> trashed via DeleteAfterWatching, never comes back, slot refills with Second Pick.
        assertNotNull(engine.skipPick(1, firstPick.pickKey))
        now += DeleteAfterWatching.DefaultSkipHoldMs - 1L
        engine.processDueSkips(1)
        assertEquals(1, surpriseStore.currentPicks(1).size)
        assertTrue(trashedDownloadIds.isEmpty())

        now += 2L
        engine.processDueSkips(1)
        assertEquals(listOf(firstPick.downloadId!!), trashedDownloadIds)
        assertEquals(DeletedDownloadReason.Skipped, autoStore.recentlyDeleted.value.single().reason)
        assertTrue(surpriseStore.currentPicks(1).isEmpty())
        assertTrue(surpriseStore.isSkipped(1, SurprisePickIdentity("movie", "tmdb:400")))
        assertTrue(hideCalls.isEmpty())

        // Next check refills with Second Pick and never picks First Pick (even under TMDB alias).
        fallbackCandidates = listOf(
            SurpriseCandidate(SurprisePickIdentity("movie", "tmdb:400", tmdbId = 400), "First Pick", reason = SurprisePickReason(SurprisePickSource.Library)),
            SurpriseCandidate(SurprisePickIdentity("movie", "tt41"), "Second Pick", reason = SurprisePickReason(SurprisePickSource.Library)),
        )
        engine.runCheck()
        assertEquals(listOf("movie|tt41"), surpriseStore.currentPicks(1).map { it.pickKey })
    }

    @Test
    fun trakt_hide_failure_never_blocks_skip_and_is_retried_later() = runBlocking {
        traktConnected = true
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)

        registerMovie("tt50", "Skip With Trakt Error")
        registerMovie("tt51", "Replacement")
        traktRecommendations = listOf(
            TraktRecommendationItem("movie", "tt50", "Skip With Trakt Error", ids = TraktExternalIds(trakt = 505, imdb = "tt50")),
            TraktRecommendationItem("movie", "tt51", "Replacement", ids = TraktExternalIds(trakt = 515, imdb = "tt51")),
        )

        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        nextHideResult = TraktHideRecommendationResult.RetryLater(retryAfterMs = 60_000L, maybeDelivered = false)

        engine.skipPick(1, pick.pickKey)
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)

        // Local skip and Trash succeeded despite Trakt failure; hide is queued for retry.
        assertEquals(listOf(pick.downloadId!!), trashedDownloadIds)
        assertEquals(listOf("movie" to "505"), hideCalls)
        assertTrue(surpriseStore.isSkipped(1, pick.identity))
        assertEquals(1, surpriseStore.pendingTraktHides(1).size)

        // Retry before Retry-After does not call Trakt yet; after Retry-After, succeeds and clears queue.
        engine.flushPendingTraktHides(1)
        assertEquals(1, hideCalls.size)

        now += 60_001L
        nextHideResult = TraktHideRecommendationResult.Hidden
        engine.flushPendingTraktHides(1)
        assertEquals(2, hideCalls.size)
        assertTrue(surpriseStore.pendingTraktHides(1).isEmpty())

        // Even if Trakt still returned tt50 before its backend updated, local never-again blocks it.
        engine.runCheck()
        assertEquals(listOf("movie|tt51"), surpriseStore.currentPicks(1).map { it.pickKey })
    }

    @Test
    fun watch_keeps_pick_finishing_film_frees_slot_and_finishing_show_offers_auto_download() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 2)

        registerMovie("tt60", "Film A")
        registerSeries("tt61", "Show B", episodes = listOf(1 to 1, 1 to 2))
        registerMovie("tt62", "Film C")
        fallbackCandidates = listOf(
            SurpriseCandidate(SurprisePickIdentity("movie", "tt60"), "Film A", reason = SurprisePickReason(SurprisePickSource.Library)),
            SurpriseCandidate(SurprisePickIdentity("series", "tt61"), "Show B", reason = SurprisePickReason(SurprisePickSource.Library)),
            SurpriseCandidate(SurprisePickIdentity("movie", "tt62"), "Film C", reason = SurprisePickReason(SurprisePickSource.Library)),
        )

        engine.runCheck()
        assertEquals(2, surpriseStore.currentPicks(1).size)

        val filmPick = surpriseStore.currentPicks(1).first { it.pickKey == "movie|tt60" }
        val showPick = surpriseStore.currentPicks(1).first { it.pickKey == "series|tt61" }
        assertNotNull(engine.watchPick(1, filmPick.pickKey))
        assertEquals(SurprisePickStatus.Kept, surpriseStore.currentPicks(1).first { it.pickKey == filmPick.pickKey }.status)

        // While only started (not finished), Film A still occupies its slot.
        engine.runCheck()
        assertEquals(listOf("movie|tt60", "series|tt61"), surpriseStore.currentPicks(1).map { it.pickKey })

        // Finish Film A -> frees slot -> next check refills with Film C.
        val filmItem = items.first { it.id == filmPick.downloadId }
        watchedIdentities += "tt60"
        finishedDownloadIds += filmItem.id
        engine.onLocalPlaybackCompleted(1, filmItem)
        engine.runCheck()
        assertEquals(listOf("series|tt61", "movie|tt62"), surpriseStore.currentPicks(1).map { it.pickKey })

        // Finish Show B's first episode -> frees slot and offers an Auto-download rule.
        val showItem = items.first { it.id == showPick.downloadId }
        finishedDownloadIds += showItem.id
        engine.onLocalPlaybackCompleted(1, showItem)
        val offer = assertNotNull(surpriseStore.autoDownloadOffer.value)
        assertEquals("tt61", offer.parentMetaId)
        assertEquals(1, offer.seasonNumber)
        assertEquals(1, offer.episodeNumber)
        assertEquals(listOf("movie|tt62"), surpriseStore.currentPicks(1).map { it.pickKey })
    }

    @Test
    fun respects_storage_limit_free_space_floor_and_connection_hold_then_resumes() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 3)

        registerMovie("tt70", "One", sizeBytes = 600_000_000L)
        registerMovie("tt71", "Two", sizeBytes = 600_000_000L)
        fallbackCandidates = listOf(
            SurpriseCandidate(SurprisePickIdentity("movie", "tt70"), "One", reason = SurprisePickReason(SurprisePickSource.Library)),
            SurpriseCandidate(SurprisePickIdentity("movie", "tt71"), "Two", reason = SurprisePickReason(SurprisePickSource.Library)),
        )

        // Connection hold (hotspot / Low Data Mode) blocks picking.
        holdReason = LimitedConnectionReason.Hotspot
        engine.runCheck()
        assertEquals(SurpriseMeStatus.WaitingForConnection, engine.status.value)
        assertTrue(surpriseStore.currentPicks(1).isEmpty())

        // Lift hold, but storage limit is 1 GB: only One (600 MB) fits, Two (600 MB) hits limit.
        holdReason = null
        autoLimitBytes = 1_000_000_000L
        engine.runCheck()
        assertEquals(listOf("movie|tt70"), surpriseStore.currentPicks(1).map { it.pickKey })
        assertEquals(SurpriseMeStatus.StorageLimitReached, engine.status.value)

        // Raise storage limit to 2 GB, but free space is below the 10 GB floor + 600 MB -> LowDiskSpace.
        autoLimitBytes = 2_000_000_000L
        freeBytes = 10L * BytesPerGigabyte + 100_000_000L
        engine.runCheck()
        assertEquals(listOf("movie|tt70"), surpriseStore.currentPicks(1).map { it.pickKey })
        assertEquals(SurpriseMeStatus.LowDiskSpace, engine.status.value)

        // Free space returns -> Two is downloaded.
        freeBytes = 30L * BytesPerGigabyte
        engine.runCheck()
        assertEquals(listOf("movie|tt70", "movie|tt71"), surpriseStore.currentPicks(1).map { it.pickKey })
    }

    @Test
    fun keep_or_undo_stops_a_due_skip_and_watching_protects_the_file() = runBlocking {
        autoStore.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.AllDownloads)
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie("tt80", "Kept Film")
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", "tt80"),
                "Kept Film",
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        val downloadId = pick.downloadId!!

        assertNotNull(engine.skipPick(1, pick.pickKey))
        deleteAfterWatching.keep(1, downloadId)
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)

        assertTrue(trashedDownloadIds.isEmpty())
        assertTrue(autoStore.isKept(1, downloadId))
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        assertEquals(SurprisePickStatus.Kept, surpriseStore.currentPicks(1).single().status)
        assertTrue(items.any { it.id == downloadId })

        // The file finishes during the hold, so the due pass has to create the removal.
        // Undo during that create must win, and the kept flag from before the skip stays cleared
        // only by an explicit skip of a finished file.
        autoStore.undoKeep(1, downloadId)
        val downloadingIndex = items.indexOfFirst { it.id == downloadId }
        items[downloadingIndex] = items[downloadingIndex].copy(status = DownloadStatus.Downloading)
        assertNotNull(engine.skipPick(1, pick.pickKey))
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        items[downloadingIndex] = items[downloadingIndex].copy(status = DownloadStatus.Completed)
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        undoBeforeEnsure = true
        engine.processDueSkips(1)
        assertTrue(trashedDownloadIds.isEmpty())
        assertTrue(surpriseStore.currentPicks(1).single().status != SurprisePickStatus.PendingSkip)
        assertTrue(items.any { it.id == downloadId })
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })

        engine.watchPick(1, pick.pickKey)
        assertTrue(autoStore.isKept(1, downloadId))
        val item = items.first { it.id == downloadId }
        finishedDownloadIds += downloadId
        assertFalse(deleteAfterWatching.onLocalPlaybackCompleted(1, item))
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        engine.onLocalPlaybackCompleted(1, item)
        assertTrue(items.any { it.id == downloadId })
        assertTrue(surpriseStore.currentPicks(1).isEmpty())
    }

    @Test
    fun turning_the_mode_off_during_preparation_does_not_start_the_download() = runBlocking {
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie("tt90", "Late Off")
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", "tt90"),
                "Late Off",
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        disableOnPrepare = true
        engine.runCheck()
        assertFalse(surpriseStore.isEnabled(1))
        assertTrue(items.isEmpty())
        assertTrue(surpriseStore.currentPicks(1).isEmpty())
    }

    @Test
    fun a_slow_hide_does_not_block_the_next_skip_removal() = runBlocking {
        traktConnected = true
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 2)
        registerMovie("tt91", "First Hide")
        registerMovie("tt92", "Second Hide")
        traktRecommendations = listOf(
            TraktRecommendationItem("movie", "tt91", "First Hide", ids = TraktExternalIds(trakt = 91, imdb = "tt91")),
            TraktRecommendationItem("movie", "tt92", "Second Hide", ids = TraktExternalIds(trakt = 92, imdb = "tt92")),
        )
        engine.runCheck()
        val first = surpriseStore.currentPicks(1).first { it.pickKey == "movie|tt91" }
        val second = surpriseStore.currentPicks(1).first { it.pickKey == "movie|tt92" }

        assertNotNull(engine.skipPick(1, first.pickKey))
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        hideGate = CompletableDeferred()
        hideEntered = CompletableDeferred()
        val flushing = launch { engine.processDueSkips(1) }
        withTimeout(5_000) { hideEntered!!.await() }
        assertEquals(listOf(first.downloadId), trashedDownloadIds)

        assertNotNull(engine.skipPick(1, second.pickKey))
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        val secondPass = launch { engine.processDueSkips(1) }
        withTimeout(5_000) {
            while (second.downloadId !in trashedDownloadIds) yield()
        }
        assertEquals(listOf(first.downloadId, second.downloadId), trashedDownloadIds)
        hideGate!!.complete(Unit)
        flushing.join()
        secondPass.join()
    }

    @Test
    fun a_cancelled_removal_is_not_created_again_when_the_skip_comes_due() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie("tt93", "Undo Film")
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", "tt93"),
                "Undo Film",
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        val downloadId = pick.downloadId!!
        assertNotNull(engine.skipPick(1, pick.pickKey))
        assertTrue(autoStore.removals(1).any { it.downloadId == downloadId })
        assertTrue(autoStore.cancelRemovals(1, setOf(downloadId)))
        assertEquals(SurprisePickStatus.PendingSkip, surpriseStore.currentPicks(1).single().status)

        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)

        assertTrue(trashedDownloadIds.isEmpty())
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        assertTrue(items.any { it.id == downloadId })
        assertTrue(surpriseStore.currentPicks(1).single().status != SurprisePickStatus.PendingSkip)
    }

    @Test
    fun an_incomplete_skip_is_not_deleted_after_undo() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie("tt94", "Still Downloading")
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", "tt94"),
                "Still Downloading",
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        val downloadId = pick.downloadId!!
        val index = items.indexOfFirst { it.id == downloadId }
        items[index] = items[index].copy(status = DownloadStatus.Downloading, localFileUri = null)
        assertNotNull(engine.skipPick(1, pick.pickKey))
        assertEquals(DownloadStatus.Paused, items.first { it.id == downloadId }.status)
        autoStore.cancelRemovals(1, setOf(downloadId))
        assertEquals(SurprisePickStatus.PendingSkip, surpriseStore.currentPicks(1).single().status)

        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)

        assertTrue(items.any { it.id == downloadId })
        assertTrue(surpriseStore.currentPicks(1).single().status != SurprisePickStatus.PendingSkip)
    }

    @Test
    fun an_explicit_skip_still_overrides_keep() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie("tt95", "Skip After Keep")
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", "tt95"),
                "Skip After Keep",
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        val downloadId = pick.downloadId!!
        deleteAfterWatching.keep(1, downloadId)
        assertTrue(autoStore.isKept(1, downloadId))

        assertNotNull(engine.skipPick(1, pick.pickKey))
        assertFalse(autoStore.isKept(1, downloadId))
        assertTrue(autoStore.removals(1).any { it.downloadId == downloadId })

        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)
        assertEquals(listOf(downloadId), trashedDownloadIds)
    }

    @Test
    fun keep_or_undo_during_the_initial_skip_schedule_is_not_cleared() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie("tt96", "Race Film")
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", "tt96"),
                "Race Film",
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        val downloadId = pick.downloadId!!

        raceBeforeInitialSchedule = InitialSkipRace.Keep
        assertNull(engine.skipPick(1, pick.pickKey))
        assertTrue(autoStore.isKept(1, downloadId))
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        assertEquals(SurprisePickStatus.Kept, surpriseStore.currentPicks(1).single().status)
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)
        assertTrue(trashedDownloadIds.isEmpty())
        assertTrue(items.any { it.id == downloadId })

        autoStore.undoKeep(1, downloadId)
        val epoch = autoStore.currentCancelEpoch()
        raceBeforeInitialSchedule = InitialSkipRace.Undo
        assertNull(engine.skipPick(1, pick.pickKey))
        assertTrue(autoStore.wasRemovalCancelledAfter(1, downloadId, epoch))
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        assertTrue(surpriseStore.currentPicks(1).single().status != SurprisePickStatus.PendingSkip)
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)
        assertTrue(trashedDownloadIds.isEmpty())
        assertTrue(items.any { it.id == downloadId })
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
    }

    @Test
    fun undo_during_the_restored_pick_save_does_not_trash_a_due_file() = runBlocking {
        val downloadId = prepareDueSkip("tt97", "Undo During Save")
        var ranDuringSave = false
        surprisePayloads.onSave = {
            ranDuringSave = true
            deleteAfterWatching.runDue(1)
        }

        val pickKey = surpriseStore.currentPicks(1).single().pickKey
        assertTrue(engine.undoSkip(1, pickKey))

        assertTrue(ranDuringSave, "the restored pick was saved")
        assertTrue(trashedDownloadIds.isEmpty())
        assertTrue(items.any { it.id == downloadId })
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        assertTrue(surpriseStore.currentPicks(1).single().status != SurprisePickStatus.PendingSkip)
    }

    @Test
    fun a_due_removal_during_cancel_save_does_not_trash_the_file() = runBlocking {
        val downloadId = prepareDueSkip("tt98", "Cancel During Save")
        var ranDuringSave = false
        autoPayloads.onSave = {
            ranDuringSave = true
            deleteAfterWatching.runDue(1)
        }

        val pickKey = surpriseStore.currentPicks(1).single().pickKey
        assertTrue(engine.undoSkip(1, pickKey))

        assertTrue(ranDuringSave, "cancellation was saved")
        assertTrue(trashedDownloadIds.isEmpty())
        assertTrue(items.any { it.id == downloadId })
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        assertTrue(surpriseStore.currentPicks(1).single().status != SurprisePickStatus.PendingSkip)
    }

    @Test
    fun an_explicit_skip_overrides_keep_on_an_unfinished_pick() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie("tt99", "Skip While Downloading")
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", "tt99"),
                "Skip While Downloading",
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        val downloadId = pick.downloadId!!
        val index = items.indexOfFirst { it.id == downloadId }
        items[index] = items[index].copy(status = DownloadStatus.Downloading, localFileUri = null)
        deleteAfterWatching.keep(1, downloadId)
        assertTrue(autoStore.isKept(1, downloadId))

        assertNotNull(engine.skipPick(1, pick.pickKey))
        assertFalse(autoStore.isKept(1, downloadId))
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })
        assertEquals(DownloadStatus.Paused, items.first { it.id == downloadId }.status)
        assertEquals(SurprisePickStatus.PendingSkip, surpriseStore.currentPicks(1).single().status)

        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)
        assertTrue(items.none { it.id == downloadId })
        assertTrue(surpriseStore.currentPicks(1).none { it.status == SurprisePickStatus.PendingSkip || it.status == SurprisePickStatus.Kept })
    }

    @Test
    fun keep_during_an_unfinished_skip_is_not_cleared_or_paused() = runBlocking {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie("tt100", "Keep While Downloading")
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", "tt100"),
                "Keep While Downloading",
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        val downloadId = pick.downloadId!!
        val index = items.indexOfFirst { it.id == downloadId }
        items[index] = items[index].copy(status = DownloadStatus.Downloading, localFileUri = null)

        raceBeforeInitialSchedule = InitialSkipRace.Keep
        assertNull(engine.skipPick(1, pick.pickKey))
        assertTrue(autoStore.isKept(1, downloadId))
        assertEquals(DownloadStatus.Downloading, items.first { it.id == downloadId }.status)
        assertEquals(SurprisePickStatus.Kept, surpriseStore.currentPicks(1).single().status)
        assertTrue(autoStore.removals(1).none { it.downloadId == downloadId })

        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(1)
        assertTrue(items.any { it.id == downloadId })
        assertTrue(trashedDownloadIds.isEmpty())
    }

    private suspend fun prepareDueSkip(id: String, title: String): String {
        traktConnected = false
        surpriseStore.setEnabled(1, true)
        surpriseStore.setTargetCount(1, 1)
        registerMovie(id, title)
        fallbackCandidates = listOf(
            SurpriseCandidate(
                SurprisePickIdentity("movie", id),
                title,
                reason = SurprisePickReason(SurprisePickSource.Library),
            ),
        )
        engine.runCheck()
        val pick = surpriseStore.currentPicks(1).single()
        val downloadId = pick.downloadId!!
        assertNotNull(engine.skipPick(1, pick.pickKey))
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        assertTrue(autoStore.removals(1).any { it.downloadId == downloadId && it.dueAtEpochMs <= now })
        return downloadId
    }
}
