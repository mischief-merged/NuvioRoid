package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamItem
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_error_too_large_bitrate_film
import nuvio.composeapp.generated.resources.downloads_error_too_large_size
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getString
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A transfer whose server announces a file far larger than the source that was chosen. */
class OversizeDownloadsTest {
    private class FakeBackend : DownloadsBackend {
        var payload: String? = null
        val files = mutableMapOf<String, DownloadedFileFacts>()
        val started = CopyOnWriteArrayList<String>()
        val cancelled = CopyOnWriteArrayList<String>()
        val partialsRemoved = CopyOnWriteArrayList<String>()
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
        override fun removePartialFile(destinationFileName: String): Boolean {
            partialsRemoved += destinationFileName
            return true
        }
        override fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? = null
        override fun inspectFile(localFileUri: String): DownloadedFileFacts =
            files[localFileUri] ?: DownloadedFileFacts(exists = false)
        override fun trashFile(localFileUri: String): Boolean = true
    }

    private val backend = FakeBackend()
    private val realBackend = DownloadsRepository.backend
    private val realRuntimeLookup = downloadRuntimeLookup
    private val claim = "[💾 8.5 GB] Movie.2024.1080p.mkv"
    private val listed = 8_500_000_000L
    private val huge = 31_600_000_000L

    @BeforeTest
    fun use_an_in_memory_store() {
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
        downloadRuntimeLookup = { null }
    }

    @AfterTest
    fun restore_the_real_repository() {
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
        downloadRuntimeLookup = realRuntimeLookup
    }

    private fun text(resource: StringResource, vararg arguments: Any) = runBlocking { getString(resource, *arguments) }

    private fun only() = DownloadsRepository.uiState.value.items.single()

    private fun stream(url: String, description: String? = claim) = StreamItem(
        name = "1080p", description = description, url = url, addonName = "A", addonId = "a",
    )

    private fun enqueue(
        stream: StreamItem,
        stopIfFarTooLarge: Boolean = true,
        maxBitrateMbps: Int? = null,
        knownRuntimeMinutes: Int? = null,
    ) {
        DownloadsRepository.ensureLoaded()
        DownloadsRepository.enqueueFromStream(
            contentType = "movie", videoId = "tt1", parentMetaId = "tt1", parentMetaType = "movie", title = "Some Title",
            logo = null, poster = null, background = null, seasonNumber = null, episodeNumber = null, episodeTitle = null,
            episodeThumbnail = null, stream = stream,
            stopIfFarTooLarge = stopIfFarTooLarge, maxBitrateMbps = maxBitrateMbps, knownRuntimeMinutes = knownRuntimeMinutes,
        )
    }

    @Test
    fun a_total_far_above_the_stated_size_ends_the_transfer_and_fails_the_source() {
        backend.onStart = { _, progress, _ -> progress(0L, huge) }

        enqueue(stream("https://example.com/a.mkv"))

        assertEquals(DownloadStatus.Failed, only().status)
        assertEquals(DownloadFailureKind.BadFile, only().failureKind)
        assertTrue(only().rejectedAsTooLarge)
        assertTrue(only().needsAnotherSource)
        assertEquals("Too large: 31.6 GB arrived, the source said 8.5 GB", only().errorMessage)
        assertEquals(text(Res.string.downloads_error_too_large_size, "31.6 GB", "8.5 GB"), only().errorMessage)
        assertEquals(listOf("https://example.com/a.mkv"), backend.cancelled)
        assertTrue(backend.partialsRemoved.isNotEmpty())
        assertNull(only().localFileUri)
        assertEquals(0L, only().downloadedBytes)
        assertEquals(1, backend.started.size)
    }

    @Test
    fun a_total_far_above_the_bitrate_limit_ends_the_transfer_when_the_runtime_is_known() {
        backend.onStart = { _, progress, _ -> progress(0L, huge) }

        enqueue(stream("https://example.com/a.mkv", description = null), maxBitrateMbps = 10, knownRuntimeMinutes = 120)

        assertEquals(DownloadStatus.Failed, only().status)
        assertEquals(DownloadFailureKind.BadFile, only().failureKind)
        assertTrue(only().rejectedAsTooLarge)
        assertEquals(
            "Too large: 31.6 GB arrived, over 10 Mbps for a film of about 2 hours",
            only().errorMessage,
        )
        assertEquals(
            text(Res.string.downloads_error_too_large_bitrate_film, "31.6 GB", 10, "2 hours"),
            only().errorMessage,
        )
        assertEquals(listOf("https://example.com/a.mkv"), backend.cancelled)
        assertTrue(backend.partialsRemoved.isNotEmpty())
    }

    @Test
    fun an_unknown_runtime_does_not_apply_the_bitrate_limit() {
        backend.onStart = { _, progress, _ -> progress(0L, huge) }

        enqueue(stream("https://example.com/a.mkv", description = null), maxBitrateMbps = 10, knownRuntimeMinutes = null)

        assertEquals(DownloadStatus.Downloading, only().status)
        assertEquals(huge, only().totalBytes)
        assertEquals(emptyList(), backend.cancelled)
    }

    @Test
    fun a_total_within_tolerance_of_the_claim_goes_on() {
        val exactlyAQuarterOver = (listed.toDouble() * OversizeTolerance).toLong()
        val asGib = (8.5 * 1024.0 * 1024.0 * 1024.0).toLong()
        backend.onStart = { _, progress, _ -> progress(0L, exactlyAQuarterOver) }
        enqueue(stream("https://example.com/quarter.mkv"))
        assertEquals(DownloadStatus.Downloading, only().status)
        assertEquals(exactlyAQuarterOver, only().totalBytes)
        assertEquals(emptyList(), backend.cancelled)

        // Clearing the list stops the transfer that was left running. That stop is not the size check.
        DownloadsRepository.clearLocalState()
        backend.cancelled.clear()
        backend.payload = null
        backend.onStart = { _, progress, _ -> progress(0L, asGib) }
        enqueue(stream("https://example.com/gib.mkv"))
        assertEquals(DownloadStatus.Downloading, only().status)
        assertEquals(emptyList(), backend.cancelled)
    }

    @Test
    fun a_source_the_user_picked_is_not_stopped_and_the_row_is_given_the_real_size() {
        backend.onStart = { _, progress, _ -> progress(0L, huge) }

        enqueue(stream("https://example.com/picked.mkv"), stopIfFarTooLarge = false)

        assertEquals(DownloadStatus.Downloading, only().status)
        assertEquals(huge, only().totalBytes)
        assertEquals(0L, only().downloadedBytes)
        assertFalse(only().rejectedAsTooLarge)
        assertEquals(emptyList(), backend.cancelled)
        assertEquals(emptyList(), backend.partialsRemoved)
    }

    @Test
    fun the_next_source_is_tried_and_the_first_is_marked_tried() = runBlocking {
        backend.onStart = { url, progress, success ->
            if (url.contains("huge")) {
                progress(0L, huge)
            } else {
                progress(0L, listed)
                val film = "file:/downloads/film.mkv"
                // A file the size check let through still has to be a video of that size, or the finish check fails it.
                backend.files[film] = DownloadedFileFacts(
                    exists = true, sizeBytes = listed, isVideoContainer = true, durationMs = 120L * 60L * 1000L,
                )
                success(film, listed)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val finished = CompletableDeferred<SeasonBatchSummary>()
        val episode = SeasonBatchEpisode("tt9:1:1", 1, 1, "Pilot", null, runtimeMinutes = 120)
        val request = SeasonBatchRequest(
            contentType = "series", parentMetaId = "tt9", parentMetaType = "series", title = "Show",
            logo = null, poster = null, background = null, seasonNumber = 1, episodes = listOf(episode),
            quality = BatchQuality.BestAvailable, maxBitrateMbps = 10,
        )
        DownloadsRepository.ensureLoaded()
        try {
            SeasonBatchDownloader(
                scope = scope,
                downloads = DownloadsRepository.uiState,
                fetchStreams = {
                    listOf(
                        // Different listings: the same label and description are one source.
                        stream("https://example.com/huge.mkv", description = "$claim\nfirst listing"),
                        stream("https://example.com/fits.mkv", description = "$claim\nsecond listing"),
                    )
                },
                prepareStream = { candidate, _ -> candidate },
                enqueue = { req, ep, candidate -> SeasonBatchDownloads.enqueueEpisode(req, ep, candidate) },
                onFinished = { _, summary -> finished.complete(summary) },
            ).start(request)
            val summary = withTimeout(30_000) { finished.await() }

            assertEquals(1, summary.count(SeasonBatchEpisodeResult.Completed), summary.results.toString())
            assertEquals(listOf("https://example.com/huge.mkv", "https://example.com/fits.mkv"), backend.started)
            assertEquals(DownloadStatus.Completed, only().status)
            assertTrue(sourceUrlKey("https://example.com/huge.mkv") in only().triedSources)
            assertFalse(only().rejectedAsTooLarge)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun when_no_source_fits_the_row_can_download_the_last_one_anyway() = runBlocking {
        backend.onStart = { _, progress, _ -> progress(0L, huge) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val finished = CompletableDeferred<SeasonBatchSummary>()
        val episode = SeasonBatchEpisode("tt8", 0, 1, null, null, runtimeMinutes = 120, movie = SeasonBatchMovie(
            metaId = "tt8", metaType = "movie", title = "Some Title",
        ))
        val request = SeasonBatchRequest(
            contentType = "movie", parentMetaId = "tt8", parentMetaType = "movie", title = "Some Title",
            logo = null, poster = null, background = null, seasonNumber = 0, episodes = listOf(episode),
            quality = BatchQuality.BestAvailable, maxBitrateMbps = 10,
        )
        DownloadsRepository.ensureLoaded()
        try {
            SeasonBatchDownloader(
                scope = scope,
                downloads = DownloadsRepository.uiState,
                fetchStreams = {
                    listOf(
                        stream("https://example.com/first.mkv", description = "$claim\nfirst listing"),
                        stream("https://example.com/second.mkv", description = "$claim\nsecond listing"),
                    )
                },
                prepareStream = { candidate, _ -> candidate },
                enqueue = { req, ep, candidate -> SeasonBatchDownloads.enqueueEpisode(req, ep, candidate) },
                onFinished = { _, summary -> finished.complete(summary) },
            ).start(request)
            val summary = withTimeout(30_000) { finished.await() }

            assertEquals(1, summary.count(SeasonBatchEpisodeResult.Failed), summary.results.toString())
            val failed = only()
            assertEquals(DownloadStatus.Failed, failed.status)
            assertTrue(failed.rejectedAsTooLarge)
            assertTrue(failed.needsAnotherSource)
            assertTrue(sourceUrlKey("https://example.com/first.mkv") in failed.triedSources)
            assertTrue(sourceUrlKey("https://example.com/second.mkv") in failed.triedSources)
            DownloadsRepository.markNoWorkingSourceFound(failed.logicalContentKey)
            assertTrue(only().noWorkingSourceFound)

            DownloadsRepository.acceptOversizedDownload(failed.id)

            assertEquals(DownloadStatus.Downloading, only().status)
            assertEquals(huge, only().totalBytes)
            assertFalse(only().stopIfFarTooLarge)
            assertFalse(only().rejectedAsTooLarge)
            assertFalse(only().noWorkingSourceFound)
        } finally {
            scope.cancel()
        }
    }

    // A listed size is rounded. "0.1 GB" can stand for anything up to 0.15 GB, and the quarter
    // sits on that top, so 140 MB is still the file the listing named.

    private fun keepsTheAnnouncedFile(description: String, announced: Long) {
        backend.onStart = { _, progress, _ -> progress(0L, announced) }
        enqueue(stream("https://example.com/listed.mkv", description = description))
        assertEquals(DownloadStatus.Downloading, only().status, only().errorMessage)
        assertEquals(announced, only().totalBytes)
        assertEquals(emptyList(), backend.cancelled)
        assertFalse(only().rejectedAsTooLarge)
    }

    @Test
    fun a_tenth_of_a_gigabyte_allows_a_hundred_and_forty_megabytes() {
        keepsTheAnnouncedFile("[💾 0.1 GB] Short.mkv", 140_000_000L)
    }

    @Test
    fun a_hundredth_of_a_gigabyte_allows_fourteen_megabytes() {
        keepsTheAnnouncedFile("[💾 0.01 GB] Short.mkv", 14_000_000L)
    }

    @Test
    fun one_decimal_megabytes_are_judged_from_the_top_of_that_rounding() {
        // 1.5 MB can stand for 1.55 MB. A quarter over that is still this file.
        keepsTheAnnouncedFile("[💾 1.5 MB] Short.mkv", 1_900_000L)
    }

    @Test
    fun two_decimal_megabytes_are_judged_from_the_top_of_that_rounding() {
        // 10.25 MB can stand for 10.255 MB. A quarter over that is still this file.
        keepsTheAnnouncedFile("[💾 10.25 MB] Short.mkv", 12_815_000L)
    }

    @Test
    fun a_tenth_of_a_gigabyte_allows_the_quarter_over_its_rounding_top() {
        keepsTheAnnouncedFile("[💾 0.1 GB] Short.mkv", 187_500_000L)
    }

    @Test
    fun a_tenth_of_a_gigabyte_stops_one_byte_past_that_quarter() {
        val past = 187_500_001L
        backend.onStart = { _, progress, _ -> progress(0L, past) }
        enqueue(stream("https://example.com/past.mkv", description = "[💾 0.1 GB] Short.mkv"))
        assertEquals(DownloadStatus.Failed, only().status)
        assertTrue(only().rejectedAsTooLarge)
        assertEquals(listOf("https://example.com/past.mkv"), backend.cancelled)
    }

    @Test
    fun two_decimals_on_a_tenth_of_a_gigabyte_still_stop_a_hundred_and_forty_megabytes() {
        backend.onStart = { _, progress, _ -> progress(0L, 140_000_000L) }
        enqueue(stream("https://example.com/precise.mkv", description = "[💾 0.10 GB] Short.mkv"))
        assertEquals(DownloadStatus.Failed, only().status)
        assertTrue(only().rejectedAsTooLarge)
        assertEquals(listOf("https://example.com/precise.mkv"), backend.cancelled)
    }

    @Test
    fun a_hundred_megabytes_written_as_megabytes_still_stops_a_hundred_and_forty() {
        backend.onStart = { _, progress, _ -> progress(0L, 140_000_000L) }
        enqueue(stream("https://example.com/mb.mkv", description = "[💾 100 MB] Short.mkv"))
        assertEquals(DownloadStatus.Failed, only().status)
        assertTrue(only().rejectedAsTooLarge)
        assertEquals(listOf("https://example.com/mb.mkv"), backend.cancelled)
    }
}
