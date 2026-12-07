package com.nuvio.app.features.downloads

import kotlinx.serialization.Serializable

@Serializable
internal enum class DownloadHoldReason { Hotspot, LowData, SlowNetwork, BlockedNetwork, StorageLimit, DiskSpace, FolderMissing, SourceFailure }

internal data class DownloadNotificationContext(
    val enabled: Boolean = true,
    val frontmostDownloads: Boolean = false,
    val fullScreenVideo: Boolean = false,
) {
    val allowsNotification: Boolean get() = enabled && !frontmostDownloads && !fullScreenVideo
}

internal fun downloadNotificationContext(
    enabled: Boolean, screen: DownloadNotificationScreen, frontmost: Boolean, windowFullscreen: Boolean,
) = DownloadNotificationContext(enabled, frontmostDownloads = frontmost && screen.downloads,
    fullScreenVideo = screen.fullScreenVideo || (screen.playback && windowFullscreen))

internal sealed interface DownloadNotice {
    data class Held(val reason: DownloadHoldReason) : DownloadNotice
    data class Season(val title: String, val season: Int, val episodes: Int, val failed: Int, val movies: Boolean = false) : DownloadNotice
}

@Serializable
internal data class DownloadNotificationState(
    val held: Set<DownloadHoldReason> = emptySet(),
    val finishedRuns: Set<String> = emptySet(),
    val batches: Map<String, DownloadNotificationBatch> = emptyMap(),
)

@Serializable
internal enum class NotificationEpisodeOutcome { Pending, Completed, Failed }

@Serializable
internal data class DownloadNotificationBatch(
    val title: String,
    val season: Int,
    val movies: Boolean,
    val outcomes: Map<String, NotificationEpisodeOutcome>,
    val runnerFinished: Boolean = false,
)

/** Owned by one worker. Persist state before delivering its returned events. */
internal class DownloadNotificationDecisions(var state: DownloadNotificationState = DownloadNotificationState()) {
    fun holds(reasons: Set<DownloadHoldReason>, context: DownloadNotificationContext = DownloadNotificationContext()): List<DownloadNotice> {
        val fresh = reasons - state.held
        state = state.copy(held = reasons)
        return if (context.allowsNotification) fresh.map(DownloadNotice::Held) else emptyList()
    }

    fun season(id: String, request: SeasonBatchRequest, summary: SeasonBatchSummary, context: DownloadNotificationContext = DownloadNotificationContext()): List<DownloadNotice> {
        begin(id, request)
        finish(id, request, summary)
        if (state.batches[id]?.outcomes?.values?.any { it == NotificationEpisodeOutcome.Pending } == true) return emptyList()
        return observe(emptyList(), emptySet(), context)
    }

    fun begin(id: String, request: SeasonBatchRequest) {
        if (!eligible(request) || id in state.finishedRuns || id in state.batches) return
        val batch = DownloadNotificationBatch(request.title, request.seasonNumber, request.isMovieSet,
            request.episodes.associate { request.titleKey(it) to NotificationEpisodeOutcome.Pending })
        state = state.copy(batches = state.batches + (id to batch))
    }

    fun finish(id: String, request: SeasonBatchRequest, summary: SeasonBatchSummary) {
        val batch = state.batches[id] ?: return
        if (summary.wasCancelled || summary.results.values.any { it == SeasonBatchEpisodeResult.Cancelled }) {
            finishRun(id)
            return
        }
        val outcomes = batch.outcomes.toMutableMap()
        summary.results.forEach { (episode, result) ->
            val key = request.titleKey(episode)
            if (key in outcomes) outcomes[key] = when (result) {
                SeasonBatchEpisodeResult.Completed -> NotificationEpisodeOutcome.Completed
                SeasonBatchEpisodeResult.AlreadyDownloaded -> NotificationEpisodeOutcome.Pending
                SeasonBatchEpisodeResult.Failed, SeasonBatchEpisodeResult.NoMatchingSource -> NotificationEpisodeOutcome.Failed
                else -> NotificationEpisodeOutcome.Pending
            }
        }
        state = state.copy(batches = state.batches + (id to batch.copy(outcomes = outcomes, runnerFinished = true)))
    }

    /** Also follows downloads resumed after a hold, and saved batches after a restart. */
    fun observe(items: List<DownloadItem>, checkingIds: Set<String>, context: DownloadNotificationContext): List<DownloadNotice> {
        val notices = mutableListOf<DownloadNotice>()
        state.batches.toMap().forEach { (id, batch) ->
            if (!batch.runnerFinished) return@forEach
            var removed = false
            val outcomes = batch.outcomes.mapValues { (key, result) ->
                if (result != NotificationEpisodeOutcome.Pending) return@mapValues result
                val item = items.filter { it.logicalContentKey == key }.maxByOrNull { it.createdAtEpochMs }
                when {
                    item == null -> { removed = true; result }
                    item.id in checkingIds || item.awaitingCheck -> result
                    item.isPlayable -> NotificationEpisodeOutcome.Completed
                    item.status == DownloadStatus.Failed || item.isPlaceholder -> NotificationEpisodeOutcome.Failed
                    else -> result
                }
            }
            if (removed) {
                // Removing an episode cancels the original request's completion alert.
                finishRun(id)
            } else if (outcomes.values.none { it == NotificationEpisodeOutcome.Pending }) {
                finishRun(id)
                if (context.allowsNotification) notices += DownloadNotice.Season(batch.title, batch.season, outcomes.size,
                    outcomes.values.count { it == NotificationEpisodeOutcome.Failed }, batch.movies)
            } else {
                state = state.copy(batches = state.batches + (id to batch.copy(outcomes = outcomes)))
            }
        }
        return notices
    }

    /** A running batch cannot resume its source lookups across process exit; follow the items it queued. */
    fun restore() {
        state = state.copy(batches = state.batches.mapValues { (_, batch) -> batch.copy(runnerFinished = true) })
    }

    private fun finishRun(id: String) {
        state = state.copy(finishedRuns = (state.finishedRuns + id).toList().takeLast(256).toSet(), batches = state.batches - id)
    }
    private fun eligible(request: SeasonBatchRequest) = request.episodes.distinctBy { request.titleKey(it) }.size > 1 &&
        request.autoDownloadRuleKey == null && !request.replacesBadSource
}

/** Only typed reasons leave the download system; raw errors and source metadata never do. */
internal fun downloadHoldReasons(
    items: List<DownloadItem>,
    connection: ConnectionHoldState,
    folders: DownloadFolderState,
    busyTitles: Set<String> = emptySet(),
): Set<DownloadHoldReason> {
    val recovering = items.filter { it.isPlayable || it.status == DownloadStatus.Downloading || it.status == DownloadStatus.Paused }
        .mapTo(mutableSetOf()) { it.logicalContentKey }
    val awaitingReplacement = items.filter { it.hasBadSource && !it.noWorkingSourceFound && it.autoDownloadRuleKey == null }
        .mapTo(mutableSetOf()) { it.logicalContentKey }
    return items.mapNotNull { item ->
        when {
            item.status == DownloadStatus.Paused -> when {
                item.pausedByFolder && item.id !in folders.movingIds -> DownloadHoldReason.FolderMissing
                item.pausedByConnection -> when (connection.holdReasonFor(item.autoDownloadRuleKey != null || item.surprisePick)) {
                    LimitedConnectionReason.Hotspot -> DownloadHoldReason.Hotspot
                    LimitedConnectionReason.LowDataMode -> DownloadHoldReason.LowData
                    LimitedConnectionReason.SlowConnection -> DownloadHoldReason.SlowNetwork
                    LimitedConnectionReason.NetworkBlocksDownloads -> DownloadHoldReason.BlockedNetwork
                    // Travel mode and network checks are deliberate or temporary waits.
                    else -> null
                }
                item.pausedByFreeSpace || item.autoDownloadStop == AutoDownloadStop.LowDiskSpace -> DownloadHoldReason.DiskSpace
                item.autoDownloadStop == AutoDownloadStop.StorageLimit || item.autoDownloadStop == AutoDownloadStop.TotalStorageLimit -> DownloadHoldReason.StorageLimit
                else -> null
            }
            (item.status == DownloadStatus.Failed || item.isPlaceholder) && item.logicalContentKey in recovering -> null
            item.status == DownloadStatus.Failed && item.failureKind == DownloadFailureKind.NotEnoughSpace -> DownloadHoldReason.DiskSpace
            (item.status == DownloadStatus.Failed || item.isPlaceholder) && item.logicalContentKey in awaitingReplacement -> null
            (item.status == DownloadStatus.Failed || item.isPlaceholder) && item.logicalContentKey !in busyTitles -> DownloadHoldReason.SourceFailure
            else -> null
        }
    }.toSet()
}

internal fun safeDownloadNotificationTitle(title: String): String? = title.trim()
    .takeIf { it.isNotEmpty() && it.none { ch -> ch.isISOControl() || ch in "/\\@" } &&
        !Regex("(?i)([a-z][a-z0-9+.-]*://|(?:https?|ftp|file|mailto|magnet):|www\\.)").containsMatchIn(it) }
    ?.take(120)
