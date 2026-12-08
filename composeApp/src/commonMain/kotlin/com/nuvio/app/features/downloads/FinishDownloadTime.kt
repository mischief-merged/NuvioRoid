package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.runtimeMinutesFor
import com.nuvio.app.features.viewingtime.preferredWatchDurationMs
import com.nuvio.app.features.viewingtime.remainingWatchTimeMs
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal fun cachedFinishRuntimeMinutes(item: DownloadItem): Int? =
    item.knownRuntimeMinutes?.takeIf { it > 0 } ?: MetaDetailsRepository.peekForRuntime(item.parentMetaType, item.parentMetaId)
        ?.runtimeMinutesFor(item.videoId, item.seasonNumber, item.episodeNumber)

internal fun nextDownloadToWatch(
    episodes: List<DownloadItem>,
    isWatched: (DownloadItem) -> Boolean,
): DownloadItem? {
    val ordered = episodes.sortedForSeriesDownloads()
    return ordered.firstOrNull { !isWatched(it) } ?: ordered.firstOrNull()
}

/** Only reads local facts. A missing, unreadable or disconnected file contributes no duration. */
internal suspend fun loadFinishDownloadDurations(
    items: List<DownloadItem>,
    inspect: (DownloadItem) -> DownloadedFileFacts? = DownloadsRepository::inspectCompletedDownload,
    episodeRuntime: (DownloadItem) -> Int? = { item ->
        item.localFileUri?.takeIf { item.isEpisode }?.let { uri ->
            EpisodeListSidecar.read(uri)?.episodes?.firstOrNull {
                it.season == item.seasonNumber && it.episode == item.episodeNumber
            }?.runtime
        }
    },
): Map<String, Long?> = withContext(Dispatchers.IO) {
    items.associate { item ->
        val fileMs = readFinishFact { inspect(item)?.takeIf { it.exists }?.durationMs }?.takeIf { it > 0L }
        val duration = fileMs ?: readFinishFact { episodeRuntime(item) }?.takeIf { it > 0 }?.times(60_000L)
        item.id to duration
    }
}

internal fun remainingDownloadTimeMs(
    item: DownloadItem,
    progress: WatchProgressUiState,
    localDurationMs: Long?,
    metadataMinutes: Int?,
): Long? {
    val entry = progress.progressForVideo(item.videoId, item.parentMetaId, item.seasonNumber, item.episodeNumber)
    val duration = preferredWatchDurationMs(localDurationMs, metadataMinutes?.takeIf { it > 0 }?.times(60_000L), entry?.durationMs)
    // A watched title starts over, so its whole length is left. Progress synced as a percentage
    // only carries no position, so it is worked out from the length.
    val position = when {
        entry == null || entry.isEffectivelyCompleted -> 0L
        duration != null && duration > 0L -> entry.resolveResumePosition(duration)
        else -> entry.lastPositionMs
    }
    return remainingWatchTimeMs(duration, position)
}

private fun <T> readFinishFact(read: () -> T): T? = try {
    read()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
