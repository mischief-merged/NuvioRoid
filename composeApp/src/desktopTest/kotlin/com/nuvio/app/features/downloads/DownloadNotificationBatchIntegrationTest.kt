package com.nuvio.app.features.downloads

import kotlin.test.Test

/** The batch integration runs through the app worker, queue and repositories. */
class DownloadNotificationBatchIntegrationTest {
    @Test fun actualBatchCallbacksWaitForExistingDownloads() {
        val integration = DownloadNotificationWorkerTest()
        integration.setup()
        try { integration.actualSeasonWiringWaitsForExistingEpisodesAndPostsOnceAfterResume() }
        finally { integration.cleanup() }
    }
}
