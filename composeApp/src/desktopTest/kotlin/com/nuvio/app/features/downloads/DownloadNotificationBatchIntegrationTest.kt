package com.nuvio.app.features.downloads

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadNotificationBatchIntegrationTest {
    @Test fun actualBatchCallbacksProduceOneSummaryWithLookupFailures() = runTest {
        val episodes = (1..3).map { SeasonBatchEpisode("show:1:$it", 1, it, "Episode $it", null) }
        val request = SeasonBatchRequest("series", "show", "series", "The Show", null, null, null,
            1, episodes, BatchQuality.BestAvailable, notificationRunId = "run")
        val policy = DownloadNotificationDecisions()
        val notices = mutableListOf<DownloadNotice>()
        var starts = 0
        var finishes = 0
        val downloader = SeasonBatchDownloader(
            scope = this,
            downloads = MutableStateFlow(DownloadsUiState()),
            fetchStreams = { emptyList() },
            prepareStream = { stream, _ -> stream },
            enqueue = { _, _, _ -> error("No stream should be queued") },
            onStarted = { starts++; policy.begin(it.notificationRunId, it) },
            onFinished = { run, summary ->
                finishes++
                policy.finish(run.notificationRunId, run, summary)
                notices += policy.observe(emptyList(), emptySet(), DownloadNotificationContext())
            },
        )
        assertEquals(SeasonBatchStart.Started, downloader.start(request))
        assertEquals(SeasonBatchStart.AlreadyRunning, downloader.start(request))
        advanceUntilIdle()
        assertEquals(1, starts)
        assertEquals(1, finishes)
        assertEquals(listOf<DownloadNotice>(DownloadNotice.Season("The Show", 1, 3, 3)), notices)
        assertTrue(policy.observe(emptyList(), emptySet(), DownloadNotificationContext()).isEmpty())
    }
}
