package com.nuvio.app.features.downloads

import com.nuvio.app.core.storage.DesktopStorage
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DownloadSizeTargetsTest {
    private val profile = 9_916_103
    @BeforeTest fun use_test_storage() { DesktopStorage.setRootDirForTest(Files.createTempDirectory("download-size-target-test")) }
    @AfterTest fun restore_storage() { DesktopStorage.setRootDirForTest(null) }

    @Test fun late_sizes_and_bytes_received_can_exceed_the_saved_target() {
        val target = DownloadSizeTarget(2_000_000_000)
        val item = testDownload(1, DownloadStatus.Downloading).copy(totalBytes = null)
        assertFalse(target.isExceededBy(item))
        assertTrue(target.isExceededBy(item.copy(totalBytes = 2_200_000_000)))
        assertTrue(target.isExceededBy(item.copy(downloadedBytes = 2_200_000_000)))
        assertFalse(target.isExceededBy(item.copy(totalBytes = 2_000_000_000)))
    }

    @Test fun the_target_survives_a_real_storage_reload_and_default_changes(): Unit = runBlocking {
        val store = DownloadSizeTargetStore()
        assertTrue(store.record(profile, "download", DownloadSizeTarget(2_000_000_000)))
        DownloadProfilesRepository.setDefault(profile, "best")
        DesktopStorage.resetInMemoryStores()
        val reloaded = DownloadSizeTargetStore()
        assertEquals(DownloadSizeTarget(2_000_000_000), reloaded.load(profile)["download"])
        assertTrue(reloaded.load(profile + 1).isEmpty())
    }

    @Test fun separate_downloads_keep_their_own_limits(): Unit = runBlocking {
        val store = DownloadSizeTargetStore()
        store.record(profile, "first", DownloadSizeTarget(2_000_000_000))
        store.record(profile, "second", DownloadSizeTarget(15_000_000_000))
        assertEquals(2, DownloadSizeTargetStore().load(profile).size)
    }

    @Test fun a_known_transfer_size_takes_precedence_over_an_addon_estimate() {
        val item = testDownload(1, DownloadStatus.Downloading).copy(totalBytes = 1_500_000_000, expectedSizeBytes = 3_000_000_000)
        assertFalse(DownloadSizeTarget(2_000_000_000).isExceededBy(item))
    }

    @Test fun the_ranked_source_size_warns_before_the_transfer_reports_its_length() {
        val item = testDownload(1, DownloadStatus.Downloading).copy(totalBytes = null,
            expectedSizeBytes = null, sourceFileSizeBytes = 3_000_000_000)
        val target = DownloadSizeTarget(2_000_000_000)
        assertTrue(target.isExceededBy(item))
        assertFalse(target.isExceededBy(item.copy(totalBytes = 1_500_000_000)))
        assertFalse(target.isExceededBy(item.copy(status = DownloadStatus.Completed, downloadedBytes = 1_500_000_000)))
    }

    @Test fun independent_store_instances_do_not_overwrite_each_others_records(): Unit = runBlocking {
        val first = DownloadSizeTargetStore()
        val second = DownloadSizeTargetStore()
        first.record(profile, "one", DownloadSizeTarget(10))
        second.record(profile, "two", DownloadSizeTarget(20))
        first.record(profile, "three", DownloadSizeTarget(30))
        assertEquals(setOf("one", "two", "three"), second.load(profile).keys)
    }

    @Test fun the_batch_records_the_new_download_beside_a_bad_completed_copy(): Unit = runBlocking {
        val episode = testEpisode(1)
        val old = testDownload(1, DownloadStatus.Completed, id = "old").copy(failureKind = DownloadFailureKind.BadFile)
        val completed = testDownload(1, DownloadStatus.Completed, id = "new").copy(totalBytes = 800_000_000, downloadedBytes = 800_000_000)
        val downloads = MutableStateFlow(DownloadsUiState(listOf(old)))
        val finished = CompletableDeferred<Unit>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val batch = SeasonBatchDownloader(scope, downloads,
                fetchStreams = { listOf(testStream("https://example.test/episode.mkv")) }, prepareStream = { stream, _ -> stream },
                enqueue = { _, _, _ -> downloads.value = DownloadsUiState(listOf(old, completed)); DownloadEnqueueResult.Started },
                onQueued = SeasonBatchDownloads::recordSizeTarget, onFinished = { _, _ -> finished.complete(Unit) })
            batch.start(SeasonBatchRequest("series", "tt1", "series", "Show", null, null, null, 1, listOf(episode), BatchQuality.BestAvailable,
                sizePreference = DownloadProfile.laptop.choices.sizePreference, appProfileId = profile))
            withTimeout(5_000) { finished.await() }
            assertEquals(setOf("new"), DownloadSizeTargetStore().load(profile).keys)
        } finally { scope.cancel() }
    }

    @Test fun the_trip_runner_records_the_selected_range_for_its_owned_download(): Unit = runBlocking {
        val episode = testEpisode(1)
        val show = TripShowCandidate("series", "tt1", "Show")
        val plan = planTripFill(1, listOf(show), emptyList(), DownloadProfile.laptop.choices,
            isEpisodeWatched = { _, _ -> false }, loadShowMeta = { TripShowMeta("Show", listOf(episode)) },
            fetchStreams = { _, _, _ -> listOf(testStream("https://example.test/episode.mkv")) }).copy(profileId = profile)
        val completed = testDownload(1, DownloadStatus.Completed, id = "trip").copy(totalBytes = 800_000_000, downloadedBytes = 800_000_000)
        val downloads = MutableStateFlow(DownloadsUiState())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val runner = TripFillRunner(scope, downloads, prepareStream = { stream, _ -> stream },
                enqueue = { _, _, _ -> DownloadEnqueueResult.MissingUrl },
                enqueueOwned = { _, _, _, _, _ -> downloads.value = DownloadsUiState(listOf(completed)); completed.id },
                currentProfileId = { profile }, onQueued = ::recordTripDownloadSizeTarget)
            assertTrue(runner.start(plan))
            withTimeout(5_000) { runner.state.first { !it.isRunning && it.doneSummary != null } }
            assertEquals(DownloadSizeTarget(700_000_000), DownloadSizeTargetStore().load(profile)[completed.id])
        } finally { scope.cancel() }
    }

    @Test fun unreadable_metadata_is_not_overwritten_by_a_new_record(): Unit = runBlocking {
        var payload = "unreadable"
        val store = DownloadSizeTargetStore(loadPayload = { payload }, savePayload = { _, value -> payload = value })
        assertFalse(store.record(profile, "new", DownloadSizeTarget(10)))
        assertEquals("unreadable", payload)
    }

    @Test fun a_failed_metadata_write_is_reported_without_throwing(): Unit = runBlocking {
        val store = DownloadSizeTargetStore(loadPayload = { null }, savePayload = { _, _ -> error("Cannot write") })
        assertFalse(store.record(profile, "new", DownloadSizeTarget(10)))
    }
}
