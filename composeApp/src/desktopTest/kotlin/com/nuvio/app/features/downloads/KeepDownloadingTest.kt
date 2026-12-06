package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaVideo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class KeepDownloadingTest {
    private fun show(
        status: String? = null,
        videos: List<MetaVideo> = listOf(episode("1990-01-01")),
    ) = MetaDetails(id = "tt1", type = "series", name = "Show", status = status, videos = videos)

    private fun episode(released: String?, available: Boolean = true, season: Int = 1, number: Int = 1) =
        MetaVideo(id = "tt1:$season:$number", title = "Episode", released = released, available = available, season = season, episode = number)

    @Test
    fun a_show_is_airing_when_its_status_says_continuing_or_it_lists_an_unreleased_episode() {
        assertTrue(show(status = "Continuing").isStillAiring())
        assertTrue(show(status = " continuing ").isStillAiring())
        assertTrue(show(status = "Returning Series").isStillAiring())
        assertTrue(show(status = "Ended", videos = listOf(episode("1990-01-01"), episode("2999-01-01", number = 2))).isStillAiring())
        assertTrue(show(status = "In Production", videos = listOf(episode("2999-06-01"))).isStillAiring())
        assertTrue(show(videos = listOf(episode("2999-01-01", available = false))).isStillAiring())
    }

    @Test
    fun a_finished_show_is_not_airing() {
        assertFalse(show(status = "Ended").isStillAiring())
        assertFalse(show(status = "Canceled").isStillAiring())
        assertFalse(show(status = "Cancelled").isStillAiring())
        assertFalse(show(status = "ENDED").isStillAiring())
        assertFalse(show(status = "In Production").isStillAiring())
        assertFalse(show(status = "Not yet aired").isStillAiring())
        assertFalse(show(status = null).isStillAiring())
        assertFalse(show(status = "Ended", videos = listOf(episode("1990-01-01", available = false))).isStillAiring())
        assertFalse(show(status = "Ended", videos = listOf(episode(released = null, available = false))).isStillAiring())
    }

    @Test
    fun the_offer_and_the_show_page_line_follow_airing_rules_and_downloads() {
        assertTrue(shouldOfferKeepDownloading(stillAiring = true, hasRule = false, declined = false))
        assertFalse(shouldOfferKeepDownloading(stillAiring = false, hasRule = false, declined = false))
        assertFalse(shouldOfferKeepDownloading(stillAiring = true, hasRule = true, declined = false))
        assertFalse(shouldOfferKeepDownloading(stillAiring = true, hasRule = false, declined = true))

        assertTrue(shouldShowNewEpisodesHint(stillAiring = true, hasDownloads = true, hasRule = false))
        assertFalse(shouldShowNewEpisodesHint(stillAiring = true, hasDownloads = false, hasRule = false))
        assertFalse(shouldShowNewEpisodesHint(stillAiring = false, hasDownloads = true, hasRule = false))
        assertFalse(shouldShowNewEpisodesHint(stillAiring = true, hasDownloads = true, hasRule = true))

        val items = listOf(
            testDownload(1, DownloadStatus.Completed),
            testDownload(2, DownloadStatus.Paused, showId = "tt1"),
            testDownload(3, DownloadStatus.Failed, showId = "other"),
        )
        assertTrue(showHasDownloads(items, "tt1"))
        assertTrue(showHasDownloads(listOf(testDownload(1, DownloadStatus.Downloading)), "tt1"))
        assertTrue(showHasDownloads(listOf(testDownload(1, DownloadStatus.Paused)), "tt1"))
        assertFalse(showHasDownloads(listOf(testDownload(1, DownloadStatus.Failed)), "tt1"))
        assertFalse(showHasDownloads(listOf(testDownload(1, DownloadStatus.Completed, showId = "other")), "tt1"))
        assertFalse(showHasDownloads(emptyList(), "tt1"))
    }

    @Test
    fun an_upcoming_special_counts_as_an_unreleased_episode() {
        assertTrue(show(status = "Ended", videos = listOf(episode("1990-01-01"), episode("2999-01-01", season = 0))).isStillAiring())
    }

    @Test
    fun older_saves_load_unchanged_and_a_no_is_remembered_for_that_show() {
        val payloads = MemoryAutoDownloadPayloads()
        val raw = """{"rules":[{"parentMetaType":"series","parentMetaId":"tt1","title":"Show","keepCount":7,"scope":"LatestReleased","ownedEpisodeKeys":["1|1"]}]}"""
        payloads.saved[1] = raw
        val store = AutoDownloadStore(payloads) { 1 }

        val rule = store.currentRules().single()
        assertEquals(raw, payloads.saved[1])
        assertEquals(null, rule.mix)
        assertEquals(testRule(7, AutoDownloadScope.LatestReleased, owned = setOf("1|1")), rule)
        assertEquals(emptySet(), store.declinedKeepDownloading.value)

        assertTrue(store.declineKeepDownloading(1, "series|other"))
        assertEquals(setOf("series|other"), store.declinedKeepDownloading.value)
        assertEquals(rule, store.currentRules().single())

        val written = payloads.saved.getValue(1)
        assertTrue(store.declineKeepDownloading(1, "series|other"))
        assertEquals(written, payloads.saved.getValue(1))

        val restored = AutoDownloadStore(payloads) { 1 }
        assertEquals(rule, restored.currentRules().single())
        assertEquals(setOf("series|other"), restored.declinedKeepDownloading.value)
    }

    @Test
    fun a_failed_save_does_not_remember_the_no_and_another_profile_is_left_alone() {
        val payloads = MemoryAutoDownloadPayloads()
        var active = 1
        val store = AutoDownloadStore(payloads) { active }
        payloads.failSave = true
        assertFailsWith<java.io.IOException> { store.declineKeepDownloading(1, "series|tt1") }
        payloads.failSave = false
        assertEquals(emptySet(), store.declinedKeepDownloading.value)
        assertNull(payloads.saved[1])

        assertTrue(store.declineKeepDownloading(1, "series|tt1"))
        active = 2
        assertFalse(store.declineKeepDownloading(1, "series|tt2"))
        assertNull(payloads.saved[2])
        active = 1
        assertEquals(setOf("series|tt1"), store.currentRules().let { store.declinedKeepDownloading.value })
        assertFalse(store.declineKeepDownloading(1, "  "))
    }

    @Test
    fun saving_a_rule_clears_that_shows_no_and_a_no_does_not_remove_a_rule() {
        val payloads = MemoryAutoDownloadPayloads()
        val store = AutoDownloadStore(payloads) { 1 }
        assertTrue(store.declineKeepDownloading(1, "series|tt1"))
        assertTrue(store.declineKeepDownloading(1, "series|tt2"))
        assertTrue(store.upsert(1, testRule(showId = "tt1").copy(mix = KeepDownloadingLatestReleased)))

        assertEquals(setOf("series|tt2"), store.declinedKeepDownloading.value)
        assertEquals(KeepDownloadingLatestReleased, store.currentRules().single().mix)
        assertTrue(store.declineKeepDownloading(1, "series|tt1"))
        assertEquals(1, store.currentRules().size)
        assertEquals(setOf("series|tt2"), store.declinedKeepDownloading.value)

        val raw = """{"rules":[{"parentMetaType":"series","parentMetaId":"tt1","title":"Show","keepCount":3}],"declinedKeepDownloading":[" series|tt1 ","series|tt2",""]}"""
        payloads.saved[1] = raw
        val reloaded = AutoDownloadStore(payloads) { 1 }
        assertEquals(testRule(), reloaded.currentRules().single())
        assertEquals(setOf("series|tt2"), reloaded.declinedKeepDownloading.value)
        assertEquals(raw, payloads.saved[1])
    }

    @Test
    fun the_latest_released_part_leaves_the_season_download_and_takes_the_next_episode() {
        val rule = testRule().copy(mix = KeepDownloadingLatestReleased)
        val downloaded = (1..8).map { testDownload(it, DownloadStatus.Completed) }
        val before = planAutoDownload(rule, (1..8).map { testEpisode(it) }, { false }, downloaded)
        assertTrue(before.toDownload.isEmpty())

        val after = planAutoDownload(rule, (1..9).map { testEpisode(it) }, { false }, downloaded)
        assertEquals(listOf(9), after.toDownload.map { it.episodeNumber })
        assertEquals(listOf(7, 8, 9), after.window.map { it.episodeNumber })
    }

    @Test
    fun a_released_episode_after_the_season_download_is_picked_up_by_the_next_check() = runTest {
        val downloads = MutableStateFlow(DownloadsUiState((1..8).map { testDownload(it, DownloadStatus.Completed) }))
        val requests = mutableListOf<SeasonBatchRequest>()
        var released = (1..8).map { testEpisode(it) }
        lateinit var engine: AutoDownloadEngine
        val downloader = SeasonBatchDownloader(
            scope = CoroutineScope(StandardTestDispatcher(testScheduler) + SupervisorJob()),
            downloads = downloads,
            fetchStreams = { listOf(testStream("https://example.com/${it.seasonNumber}-${it.episodeNumber}.mp4")) },
            prepareStream = { stream, _ -> stream },
            enqueue = { request, episode, stream ->
                if (stream.playableDirectUrl?.hasPublicDownloadHost() == false) {
                    DownloadEnqueueResult.UnsupportedFormat
                } else {
                    val item = testDownload(
                        episode = episode.episodeNumber,
                        status = DownloadStatus.Downloading,
                        season = episode.seasonNumber,
                        ruleKey = request.autoDownloadRuleKey,
                        id = "new-${episode.seasonNumber}-${episode.episodeNumber}",
                    )
                    downloads.value = DownloadsUiState(downloads.value.items + item)
                    DownloadEnqueueResult.Started
                }
            },
            onFinished = { request, summary -> engine.onBatchFinished(request, summary) },
            discard = { item -> downloads.value = DownloadsUiState(downloads.value.items.filterNot { it.id == item.id }) },
        )
        val store = AutoDownloadStore(MemoryAutoDownloadPayloads()) { 1 }
        engine = AutoDownloadEngine(
            store = store,
            loadEpisodes = { released },
            isWatched = { _, _ -> false },
            downloads = { downloads.value.items },
            seasonDefaults = { SeasonDownloadDefaults() },
            startBatch = { request ->
                requests += request
                downloader.start(request)
            },
            cancelBatch = downloader::cancel,
            nowEpochMs = { currentTime },
            pickRandomEpisode = { it.first() },
        )
        store.upsert(1, testRule().copy(mix = KeepDownloadingLatestReleased))

        engine.runCheck()
        advanceUntilIdle()
        assertTrue(requests.isEmpty())

        released = (1..9).map { testEpisode(it) }
        engine.runCheck()
        advanceUntilIdle()

        val queued = requests.flatMap { request -> request.episodes.map { it.seasonNumber to it.episodeNumber } }
        assertEquals(listOf(1 to 9), queued)
        assertEquals(autoDownloadRuleKey("series", "tt1"), requests.single().autoDownloadRuleKey)

        engine.runCheck()
        advanceUntilIdle()
        assertEquals(1, requests.size)
    }
}
