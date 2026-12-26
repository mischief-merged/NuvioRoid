package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.runtimeMinutesFor
import com.nuvio.app.features.viewingtime.preferredWatchDurationMs
import com.nuvio.app.features.viewingtime.remainingWatchTimeMs
import com.nuvio.app.features.watchprogress.WatchProgressUiState
import kotlinx.coroutines.CancellationException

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

/**
 * Only reads local facts. A missing, unreadable or disconnected file contributes no duration.
 *
 * A folder that is not connected, or whose files are being moved, is not read at all. Each read is
 * bounded, and the first one that does not answer in time ends the reading of that folder, so a
 * stalled drive costs one wait and never hides the lengths of files in healthy folders.
 */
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
    folderState: DownloadFolderState = DownloadFolders.controller.state.value,
    locationIdOf: (DownloadItem) -> String = DownloadFolders.controller::locationIdOf,
    readTimeoutMs: Long = SidecarIo.ReadTimeoutMs,
): Map<String, Long?> {
    val stalledLocations = mutableSetOf<String>()
    return items.associate { item ->
        val locationId = locationIdOf(item)
        val availability = folderState.location(locationId)?.availability ?: FolderAvailability.Available
        if (item.id in folderState.movingIds || availability != FolderAvailability.Available || locationId in stalledLocations) {
            return@associate item.id to null
        }
        val file = boundedFinishFact(readTimeoutMs) { inspect(item)?.takeIf { it.exists }?.durationMs }
        if (file.stalled) {
            stalledLocations += locationId
            return@associate item.id to null
        }
        val fileMs = file.value?.takeIf { it > 0L }
        if (fileMs != null) return@associate item.id to fileMs
        val saved = boundedFinishFact(readTimeoutMs) { episodeRuntime(item) }
        if (saved.stalled) stalledLocations += locationId
        item.id to saved.value?.takeIf { it > 0 }?.times(60_000L)
    }
}

private class FinishFact<T>(val value: T?, val stalled: Boolean)

/** Runs one blocking read off the calling thread and gives up waiting after [timeoutMs]. */
private suspend fun <T> boundedFinishFact(timeoutMs: Long, read: () -> T): FinishFact<T> {
    val outcome = SidecarIo.read(timeoutMs) { runCatching(read) } ?: return FinishFact(null, stalled = true)
    (outcome.exceptionOrNull() as? CancellationException)?.let { throw it }
    return FinishFact(outcome.getOrNull(), stalled = false)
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
