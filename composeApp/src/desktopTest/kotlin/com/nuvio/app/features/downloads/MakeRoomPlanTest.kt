package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MakeRoomPlanTest {
    private val dayMs = 24L * 60 * 60 * 1_000L
    private val now = 1_800_000_000_000L

    private fun episode(id: String, episode: Int, bytes: Long, ruleKey: String? = null, showId: String = "tt1") =
        testDownload(episode, DownloadStatus.Completed, showId = showId, ruleKey = ruleKey, id = id)
            .copy(downloadedBytes = bytes, totalBytes = bytes, localFileUri = "file:/d/$id.mkv", fileName = "$id.mkv")

    private fun snapshot(items: List<DownloadItem>, totalLimit: Long? = null, autoLimit: Long? = null) = MakeRoomSnapshot(
        items = items,
        allDownloadBytes = items.sumOf { maxOf(it.downloadedBytes, it.totalBytes ?: 0L) },
        autoDownloadBytes = items.filter { it.autoDownloadRuleKey != null }.sumOf { it.downloadedBytes },
        totalLimitBytes = totalLimit,
        autoLimitBytes = autoLimit,
    )

    private fun plan(
        items: List<DownloadItem>,
        watchedDaysAgo: Map<String, Long?>,
        totalLimit: Long? = null,
        autoLimit: Long? = null,
        protected: Set<String> = emptySet(),
        keptShows: Set<String> = emptySet(),
        playing: Set<String> = emptySet(),
    ): MakeRoomPlan {
        val candidates = makeRoomCandidates(
            items = items,
            isProtected = { it.id in protected || it.showKey in keptShows },
            watchStatusOf = { item ->
                if (!watchedDaysAgo.containsKey(item.id)) {
                    DownloadWatchStatus(isWatched = false, watchedAtEpochMs = null)
                } else {
                    DownloadWatchStatus(isWatched = true, watchedAtEpochMs = watchedDaysAgo[item.id]?.let { now - it * dayMs })
                }
            },
            isPlaying = { it.id in playing },
        )
        return makeRoomPlan(snapshot(items, totalLimit, autoLimit), candidates)
    }

    @Test
    fun removes_oldest_watched_first_and_stops_once_under_the_limit() {
        val items = listOf(
            episode("recent", 3, 300L),
            episode("old", 1, 400L),
            episode("mid", 2, 500L),
            episode("unknown", 4, 200L),
        )
        // 1,400 used against 900: 500 over. Oldest (400) is not enough, the next (500) is.
        val result = plan(
            items,
            watchedDaysAgo = mapOf("recent" to 1L, "old" to 30L, "mid" to 10L, "unknown" to null),
            totalLimit = 900L,
        )
        assertEquals(listOf("old", "mid"), result.candidates.map { it.item.id })
        assertEquals(500L, result.bytesNeeded)
        assertEquals(1_400L, result.bytesFreeable)
        assertEquals(900L, result.bytesToFree)
        assertNull(result.blockedReason)
        assertEquals(now - 30 * dayMs, result.candidates.first().watchedAtEpochMs)
    }

    @Test
    fun a_download_watched_at_an_unknown_time_goes_after_dated_ones() {
        val items = listOf(episode("unknown", 1, 500L), episode("dated", 2, 500L))
        val result = plan(items, mapOf("unknown" to null, "dated" to 2L), totalLimit = 999L)
        assertEquals(listOf("dated"), result.candidates.map { it.item.id })
    }

    @Test
    fun skips_kept_always_kept_unwatched_playing_and_placeholder_downloads() {
        val placeholder = episode("placeholder", 5, 100L).copy(framesCheck = DownloadFramesCheck.NotTheRealVideo)
        val kept = episode("kept", 1, 100L)
        val otherShow = episode("other-show", 2, 100L, showId = "tt-kept")
        val unwatched = episode("unwatched", 3, 100L)
        val playing = episode("playing", 4, 100L)
        val paused = testDownload(7, DownloadStatus.Paused, id = "paused").copy(downloadedBytes = 100L, totalBytes = 200L)
        val allowed = episode("allowed", 6, 100L)
        val items = listOf(placeholder, kept, otherShow, unwatched, playing, paused, allowed)
        val result = plan(
            items,
            watchedDaysAgo = mapOf(
                "placeholder" to 90L, "kept" to 90L, "other-show" to 90L, "playing" to 90L, "paused" to 90L, "allowed" to 1L,
            ),
            // 800 used: only the one allowed download (100) can bring it to 700, under 750.
            totalLimit = 750L,
            protected = setOf("kept"),
            keptShows = setOf(otherShow.showKey),
            playing = setOf("playing"),
        )
        assertEquals(listOf("allowed"), result.candidates.map { it.item.id })
        assertEquals(100L, result.bytesFreeable)
    }

    @Test
    fun under_the_limit_nothing_is_needed_and_nothing_is_blocked() {
        val items = listOf(episode("a", 1, 300L), episode("b", 2, 300L))
        val result = plan(items, mapOf("a" to 10L, "b" to 5L), totalLimit = 1_000L)
        assertTrue(result.candidates.isEmpty())
        assertEquals(0L, result.bytesNeeded)
        assertNull(result.blockedReason)
    }

    @Test
    fun without_any_limit_the_plan_is_empty() {
        val items = listOf(episode("a", 1, 300L))
        assertEquals(MakeRoomPlan.Nothing, plan(items, mapOf("a" to 10L)))
    }

    @Test
    fun over_the_limit_with_only_unwatched_or_kept_downloads_is_blocked_with_nothing_watched() {
        val items = listOf(episode("unwatched", 1, 600L), episode("kept", 2, 600L))
        val result = plan(items, mapOf("kept" to 10L), totalLimit = 1_000L, protected = setOf("kept"))
        assertTrue(result.candidates.isEmpty())
        assertEquals(200L, result.bytesNeeded)
        assertEquals(MakeRoomBlockedReason.NothingWatched, result.blockedReason)
    }

    @Test
    fun over_the_limit_when_every_watched_download_together_is_not_enough_is_blocked_with_not_enough() {
        val items = listOf(episode("unwatched", 1, 1_500L), episode("watched", 2, 100L))
        val result = plan(items, mapOf("watched" to 10L), totalLimit = 1_000L)
        assertTrue(result.candidates.isEmpty())
        assertEquals(MakeRoomBlockedReason.NotEnough, result.blockedReason)
    }

    @Test
    fun an_automatic_download_limit_alone_only_removes_automatic_downloads() {
        val manual = episode("manual", 1, 400L)
        val auto = episode("auto", 2, 400L, ruleKey = "rule")
        val result = plan(listOf(manual, auto), mapOf("manual" to 30L, "auto" to 5L), autoLimit = 300L)
        assertEquals(listOf("auto"), result.candidates.map { it.item.id })
    }

    @Test
    fun an_automatic_download_limit_with_only_manual_watched_downloads_is_blocked_with_nothing_watched() {
        val manual = episode("manual", 1, 400L)
        val auto = episode("auto", 2, 400L, ruleKey = "rule")
        val result = plan(listOf(manual, auto), mapOf("manual" to 30L), autoLimit = 300L)
        assertTrue(result.candidates.isEmpty())
        assertEquals(MakeRoomBlockedReason.NothingWatched, result.blockedReason)
    }

    @Test
    fun watched_ago_uses_days_then_weeks_then_months() {
        assertEquals(WatchedAgo.Unknown, watchedAgo(null, now))
        assertEquals(WatchedAgo.Today, watchedAgo(now - 3_600_000L, now))
        assertEquals(WatchedAgo.Days(1), watchedAgo(now - dayMs, now))
        assertEquals(WatchedAgo.Days(13), watchedAgo(now - 13 * dayMs, now))
        assertEquals(WatchedAgo.Weeks(3), watchedAgo(now - 21 * dayMs, now))
        assertEquals(WatchedAgo.Months(2), watchedAgo(now - 65 * dayMs, now))
    }
}
