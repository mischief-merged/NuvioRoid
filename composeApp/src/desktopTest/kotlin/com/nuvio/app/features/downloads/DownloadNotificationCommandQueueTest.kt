package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DownloadNotificationCommandQueueTest {
    private val request = SeasonBatchRequest(
        "series", "show", "series", "The Show", null, null, null, 1,
        listOf(SeasonBatchEpisode("show:1:1", 1, 1, "Episode 1", null)), BatchQuality.BestAvailable,
    )
    private val summary = SeasonBatchSummary(emptyMap(), wasCancelled = false)

    @Test fun batchCallbacksWithoutAWorkerDoNotKeepRequests() {
        repeat(1_000) {
            DownloadNotificationPlatform.batchStarted(request)
            DownloadNotificationPlatform.batchFinished(request, summary)
        }
        val commands = DownloadNotificationPlatform.commandQueue.start()
        try {
            assertTrue(commands.tryReceive().isFailure)
            DownloadNotificationPlatform.batchStarted(request)
            DownloadNotificationPlatform.batchFinished(request, summary)
            assertEquals(DownloadNotificationCommand.Started(request), commands.tryReceive().getOrThrow())
            assertEquals(DownloadNotificationCommand.Finished(request, summary), commands.tryReceive().getOrThrow())
            assertTrue(commands.tryReceive().isFailure)
        } finally {
            DownloadNotificationPlatform.commandQueue.stop(commands)
        }
    }

    @Test fun stoppingDiscardsPendingRequestsAndLateSendsBeforeRestart() {
        val queue = DownloadNotificationPlatform.commandQueue
        val old = queue.start()
        try {
            DownloadNotificationPlatform.batchStarted(request)
        } finally {
            queue.stop(old)
        }
        DownloadNotificationPlatform.batchFinished(request, summary)
        assertTrue(old.trySend(DownloadNotificationCommand.Started(request)).isFailure)
        assertTrue(old.tryReceive().isFailure)
        val restarted = queue.start()
        try {
            // A late finalizer from the old worker cannot detach the replacement.
            queue.stop(old)
            assertTrue(restarted.tryReceive().isFailure)
            DownloadNotificationPlatform.batchStarted(request)
            assertEquals(DownloadNotificationCommand.Started(request), restarted.tryReceive().getOrThrow())
        } finally {
            queue.stop(restarted)
        }
    }

    @Test fun aSecondWorkerCannotReplaceTheActiveQueue() {
        val queue = DownloadNotificationCommandQueue()
        val commands = queue.start()
        try {
            assertFailsWith<IllegalStateException> { queue.start() }
            queue.send(DownloadNotificationCommand.Observe)
            assertEquals(DownloadNotificationCommand.Observe, commands.tryReceive().getOrThrow())
        } finally {
            queue.stop(commands)
        }
    }
}
