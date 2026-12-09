package com.nuvio.app.features.watched

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class WatchedBadgeRefetchTest {
    private fun entry(video: String, positionMs: Long, completed: Boolean = false) = WatchProgressEntry(
        contentType = "series", parentMetaId = "badge-show", parentMetaType = "series", videoId = video,
        title = "Show", seasonNumber = 1, episodeNumber = 1, lastPositionMs = positionMs, durationMs = 3_600_000,
        lastUpdatedEpochMs = positionMs, isCompleted = completed,
    )

    @Test
    fun playback_progress_alone_does_not_change_what_the_badge_check_depends_on() {
        val before = watchedBadgeProgressKey(listOf(entry("a", 60_000), entry("b", 0, completed = true)))
        val later = watchedBadgeProgressKey(listOf(entry("a", 120_000), entry("b", 0, completed = true)))
        assertEquals(before, later)
        val finished = watchedBadgeProgressKey(listOf(entry("a", 3_599_000), entry("b", 0, completed = true)))
        assertNotEquals(before, finished)
    }

    @Test
    fun a_second_badge_check_reuses_the_details_it_already_fetched() = runBlocking {
        val id = "badge-refetch-show"
        val root = Files.createTempDirectory("badge-refetch")
        val originalLoader = MetaDetailsRepository.loadMetaForTest
        val calls = AtomicInteger()
        DesktopStorage.setRootDirForTest(root)
        try {
            MetaDetailsRepository.removeCachedMetaForTest("series", id)
            MetaDetailsRepository.loadMetaForTest = { _, requested ->
                if (requested == id) calls.incrementAndGet()
                MetaDetails(requested, "series", "Show", videos = listOf(
                    MetaVideo("$requested:1:1", "Pilot", released = "2020-01-01", season = 1, episode = 1),
                    MetaVideo("$requested:1:2", "Two", released = "2020-01-08", season = 1, episode = 2),
                ))
            }
            val watched = listOf(WatchedItem(id, "series", "Show", season = 1, episode = 1, markedAtEpochMs = 1))
            resolveWatchedBadgesBulk(watched, emptyList(), todayIsoDate = "2026-01-01")
            resolveWatchedBadgesBulk(watched, emptyList(), todayIsoDate = "2026-01-01")
            assertEquals(1, calls.get())
        } finally {
            MetaDetailsRepository.removeCachedMetaForTest("series", id)
            MetaDetailsRepository.loadMetaForTest = originalLoader
            DesktopStorage.setRootDirForTest(null)
        }
    }
}
