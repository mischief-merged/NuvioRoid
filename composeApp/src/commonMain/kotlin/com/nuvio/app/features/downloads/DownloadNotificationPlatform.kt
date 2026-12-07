package com.nuvio.app.features.downloads

import kotlinx.coroutines.flow.MutableStateFlow

internal data class DownloadNotificationScreen(val downloads: Boolean = false, val fullScreenVideo: Boolean = false, val playback: Boolean = false)

internal object DownloadNotificationVisibility {
    val screen = MutableStateFlow(DownloadNotificationScreen())
    val windowFullscreen = MutableStateFlow(false)
}

internal expect object DownloadNotificationPlatform {
    fun batchStarted(request: SeasonBatchRequest)
    fun batchFinished(request: SeasonBatchRequest, summary: SeasonBatchSummary)
}
