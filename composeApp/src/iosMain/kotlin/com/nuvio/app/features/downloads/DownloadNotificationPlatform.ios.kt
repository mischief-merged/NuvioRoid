package com.nuvio.app.features.downloads

internal actual object DownloadNotificationPlatform {
    actual fun batchStarted(request: SeasonBatchRequest) = Unit
    actual fun batchFinished(request: SeasonBatchRequest, summary: SeasonBatchSummary) = Unit
}
