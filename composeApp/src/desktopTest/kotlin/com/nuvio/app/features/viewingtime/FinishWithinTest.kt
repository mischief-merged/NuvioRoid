package com.nuvio.app.features.viewingtime

import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadStatus
import com.nuvio.app.features.downloads.nextDownloadToWatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class FinishWithinTest {
    private val minute = 60_000L

    @Test
    fun partly_watched_uses_duration_minus_position() {
        assertEquals(42 * minute, remainingWatchTimeMs(100 * minute, 58 * minute))
    }

    @Test
    fun unwatched_uses_the_full_runtime() {
        assertEquals(60 * minute, remainingWatchTimeMs(60 * minute))
    }

    @Test
    fun invalid_durations_are_unknown_even_with_progress() {
        listOf(null, 0L, -1L, Long.MIN_VALUE).forEach {
            assertNull(remainingWatchTimeMs(it, 10 * minute))
        }
    }

    @Test
    fun positions_are_clamped_without_overflow() {
        assertEquals(30 * minute, remainingWatchTimeMs(30 * minute, Long.MIN_VALUE))
        assertEquals(0L, remainingWatchTimeMs(30 * minute, Long.MAX_VALUE))
        assertEquals(0L, remainingWatchTimeMs(30 * minute, 30 * minute))
    }

    @Test
    fun file_duration_is_preferred_then_metadata_then_progress() {
        assertEquals(40 * minute, preferredWatchDurationMs(40 * minute, 60 * minute, 90 * minute))
        assertEquals(60 * minute, preferredWatchDurationMs(0, 60 * minute, 90 * minute))
        assertEquals(90 * minute, preferredWatchDurationMs(-1, null, 90 * minute))
        assertNull(preferredWatchDurationMs(0, -1, null))
    }

    @Test
    fun boundaries_include_exactly_30_60_and_120_minutes() {
        listOf(30, 60, 120).forEach { minutes ->
            val limit = minutes * minute
            assertEquals(listOf(limit - 1, limit, 0L), finishWithin(listOf(limit - 1, limit, limit + 1, 0L), minutes) { it })
        }
    }

    @Test
    fun unknown_lengths_follow_fits_and_keep_their_order() {
        val lengths = mapOf("unknown one" to null, "fits one" to minute, "long" to 121 * minute, "fits two" to 30 * minute, "unknown two" to null)
        assertEquals(listOf("fits one", "fits two", "unknown one", "unknown two"), finishWithin(lengths.keys.toList(), 30) { lengths[it] })
    }

    @Test
    fun off_preserves_every_item_and_its_order() {
        val items = listOf<Long?>(null, 121 * minute, minute, 0L)
        assertEquals(items, finishWithin(items, null) { it })
    }

    @Test
    fun show_uses_next_unwatched_episode_in_episode_order() {
        val episodes = listOf(episode(3), episode(1), episode(2))
        assertEquals("episode2", nextDownloadToWatch(episodes) { it.episodeNumber == 1 }?.id)
        assertNull(nextDownloadToWatch(emptyList()) { false })
    }

    private fun episode(number: Int) = DownloadItem(
        id = "episode$number", contentType = "series", parentMetaId = "show", parentMetaType = "series",
        videoId = "show:1:$number", title = "Show", seasonNumber = 1, episodeNumber = number,
        streamTitle = "Video", providerName = "Source", sourceUrl = "https://example.com/video",
        fileName = "$number.mp4", status = DownloadStatus.Completed, createdAtEpochMs = 1, updatedAtEpochMs = 1,
    )
}
