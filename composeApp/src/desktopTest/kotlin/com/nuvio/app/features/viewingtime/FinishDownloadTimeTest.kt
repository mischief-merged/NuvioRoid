package com.nuvio.app.features.viewingtime

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.downloads.cachedFinishRuntimeMinutes
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadStatus
import com.nuvio.app.features.downloads.DownloadedFileFacts
import com.nuvio.app.features.downloads.inspectDownloadedFile
import com.nuvio.app.features.downloads.loadFinishDownloadDurations
import com.nuvio.app.features.downloads.mp4File
import com.nuvio.app.features.downloads.remainingDownloadTimeMs
import com.nuvio.app.features.watchprogress.WatchProgressEntry
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class FinishDownloadTimeTest {
    private val minute = 60_000L
    private val item = DownloadItem(
        id = "film", contentType = "movie", parentMetaId = "film", parentMetaType = "movie",
        videoId = "film", title = "Film", streamTitle = "Video", providerName = "Source",
        sourceUrl = "https://example.com/video", fileName = "film.mp4", status = DownloadStatus.Completed,
        createdAtEpochMs = 1, updatedAtEpochMs = 1,
    )
    private fun progress(position: Long, duration: Long) = WatchProgressEntry(
        contentType = "movie", parentMetaId = "film", parentMetaType = "movie", videoId = "film", title = "Film",
        lastPositionMs = position, durationMs = duration, lastUpdatedEpochMs = 1,
    )

    @Test
    fun downloaded_file_length_wins_and_position_is_subtracted() {
        val state = WatchProgressUiState(entries = listOf(progress(20 * minute, 100 * minute)))
        assertEquals(25 * minute, remainingDownloadTimeMs(item, state, 45 * minute, 120))
        assertEquals(100 * minute, remainingDownloadTimeMs(item, state, null, 120))
        assertEquals(80 * minute, remainingDownloadTimeMs(item, state, null, null))
    }

    @Test
    fun progress_synced_as_a_percentage_is_subtracted() {
        val synced = progress(0, 0).copy(progressPercent = 75f)
        val state = WatchProgressUiState(entries = listOf(synced))
        assertEquals(15 * minute, remainingDownloadTimeMs(item, state, 60 * minute, null))
        assertEquals(30 * minute, remainingDownloadTimeMs(item, state, null, 120))
    }

    @Test
    fun a_watched_title_has_its_whole_length_left() {
        val nearTheEnd = WatchProgressUiState(entries = listOf(progress(115 * minute, 120 * minute)))
        assertEquals(120 * minute, remainingDownloadTimeMs(item, nearTheEnd, 120 * minute, null))
        val marked = WatchProgressUiState(entries = listOf(progress(10 * minute, 120 * minute).copy(isCompleted = true)))
        assertEquals(120 * minute, remainingDownloadTimeMs(item, marked, null, 120))
    }

    @Test
    fun progress_from_another_episode_is_not_subtracted() {
        val episode = item.copy(parentMetaId = "show", videoId = "show:1:2", seasonNumber = 1, episodeNumber = 2)
        val other = progress(20 * minute, 100 * minute).copy(parentMetaId = "show", videoId = "show:1:1", seasonNumber = 1, episodeNumber = 1)
        assertEquals(45 * minute, remainingDownloadTimeMs(episode, WatchProgressUiState(entries = listOf(other)), null, 45))
    }

    @Test
    fun unwatched_download_uses_metadata_and_missing_length_stays_unknown() {
        assertEquals(30 * minute, remainingDownloadTimeMs(item, WatchProgressUiState(), null, 30))
        assertNull(remainingDownloadTimeMs(item, WatchProgressUiState(entries = listOf(progress(minute, 0))), null, 0))
    }

    @Test
    fun reads_a_real_file_off_the_calling_thread_and_prefers_its_length() = runBlocking {
        val file = Files.createTempFile("viewing-time-", ".mp4").toFile()
        try {
            file.writeBytes(mp4File(durationSeconds = 45 * 60))
            val downloaded = item.copy(localFileUri = file.toURI().toString())
            val caller = Thread.currentThread()
            val durations = loadFinishDownloadDurations(listOf(downloaded), inspect = {
                assertNotEquals(caller, Thread.currentThread())
                inspectDownloadedFile(it.localFileUri!!)
            }, episodeRuntime = { null })
            assertEquals(45 * minute, durations[item.id])
            assertEquals(25 * minute, remainingDownloadTimeMs(downloaded,
                WatchProgressUiState(entries = listOf(progress(20 * minute, 100 * minute))), durations[item.id], 120))
        } finally {
            file.delete()
        }
    }

    @Test
    fun one_unreadable_file_does_not_hide_other_lengths() = runBlocking {
        val durations = loadFinishDownloadDurations(listOf(item, item.copy(id = "other")), inspect = {
            if (it.id == "film") error("Unreadable file") else DownloadedFileFacts(exists = true, durationMs = 30 * minute)
        }, episodeRuntime = { null })
        assertNull(durations["film"])
        assertEquals(30 * minute, durations["other"])
    }

    @Test
    fun missing_or_bad_file_duration_falls_back_to_saved_episode_runtime() = runBlocking {
        val durations = loadFinishDownloadDurations(listOf(item), inspect = {
            DownloadedFileFacts(exists = false, durationMs = 120 * minute)
        }, episodeRuntime = { 30 })
        assertEquals(30 * minute, durations[item.id])
    }

    @Test
    fun a_known_file_length_does_not_depend_on_the_episode_sidecar() = runBlocking {
        val durations = loadFinishDownloadDurations(listOf(item), inspect = {
            DownloadedFileFacts(exists = true, durationMs = 45 * minute)
        }, episodeRuntime = { error("Unreadable episode list") })
        assertEquals(45 * minute, durations[item.id])
    }

    @Test
    fun a_failed_file_inspection_still_allows_a_saved_episode_length() = runBlocking {
        val durations = loadFinishDownloadDurations(listOf(item), inspect = { error("Unreadable file") }, episodeRuntime = { 30 })
        assertEquals(30 * minute, durations[item.id])
    }

    @Test
    fun cached_runtime_lookup_never_runs_a_metadata_loader() {
        val originalLoader = MetaDetailsRepository.loadMetaForTest
        val id = "viewing-runtime-film"
        var calls = 0
        try {
            MetaDetailsRepository.loadMetaForTest = { _, _ -> calls++; error("Unexpected lookup") }
            MetaDetailsRepository.putCachedMetaForTest(MetaDetails(id, "movie", "Film", runtime = "60 min"))
            assertEquals(60, cachedFinishRuntimeMinutes(item.copy(parentMetaId = id, videoId = id)))
            assertEquals(30, cachedFinishRuntimeMinutes(item.copy(parentMetaId = id, videoId = id, knownRuntimeMinutes = 30)))
            assertNull(MetaDetailsRepository.peekForRuntime("movie", "missing-viewing-runtime"))
            assertEquals(0, calls)
        } finally {
            MetaDetailsRepository.removeCachedMetaForTest("movie", id)
            MetaDetailsRepository.loadMetaForTest = originalLoader
        }
    }

    @Test
    fun a_stalled_drive_costs_one_wait_and_does_not_hide_other_lengths() = runBlocking {
        val release = java.util.concurrent.CountDownLatch(1)
        val asked = java.util.Collections.synchronizedList(mutableListOf<String>())
        val stuck = listOf("stuck-1", "stuck-2", "stuck-3", "stuck-4", "stuck-5").map { item.copy(id = it) }
        val healthy = item.copy(id = "healthy")
        try {
            val started = System.nanoTime()
            val durations = kotlinx.coroutines.withTimeout(10_000L) {
                loadFinishDownloadDurations(
                    stuck + healthy,
                    inspect = {
                        asked += it.id
                        if (it.id == "healthy") DownloadedFileFacts(exists = true, durationMs = 30 * minute)
                        else { release.await(); null }
                    },
                    episodeRuntime = { null },
                    locationIdOf = { if (it.id == "healthy") "local" else "network" },
                    readTimeoutMs = 300L,
                )
            }
            val tookMs = (System.nanoTime() - started) / 1_000_000
            assertEquals(30 * minute, durations["healthy"])
            stuck.forEach { assertNull(durations[it.id]) }
            assertEquals(listOf("stuck-1", "healthy"), asked.toList(), "Only the first file of a stalled folder is tried")
            kotlin.test.assertTrue(tookMs < 3_000L, "Took $tookMs ms")
        } finally {
            release.countDown()
        }
    }

    @Test
    fun a_disconnected_folder_and_files_being_moved_are_not_read() = runBlocking {
        val away = item.copy(id = "away")
        val moving = item.copy(id = "moving")
        val here = item.copy(id = "here")
        val asked = mutableListOf<String>()
        val durations = loadFinishDownloadDurations(
            listOf(away, moving, here),
            inspect = { asked += it.id; DownloadedFileFacts(exists = true, durationMs = 30 * minute) },
            episodeRuntime = { null },
            folderState = com.nuvio.app.features.downloads.DownloadFolderState(
                locations = listOf(
                    com.nuvio.app.features.downloads.DownloadLocationInfo(
                        id = "ext", path = "/Volumes/ext", name = "ext", isDefault = false, isAppFolder = false,
                        availability = com.nuvio.app.features.downloads.FolderAvailability.NotConnected,
                        itemCount = 1, totalBytes = 0L, freeBytes = null,
                    ),
                ),
                movingIds = setOf("moving"),
            ),
            locationIdOf = { if (it.id == "away") "ext" else "local" },
        )
        assertNull(durations["away"])
        assertNull(durations["moving"])
        assertEquals(30 * minute, durations["here"])
        assertEquals(listOf("here"), asked)
    }

    @Test
    fun cancellation_is_not_swallowed() {
        assertFailsWith<CancellationException> {
            runBlocking { loadFinishDownloadDurations(listOf(item), inspect = { throw CancellationException() }) }
        }
    }
}
