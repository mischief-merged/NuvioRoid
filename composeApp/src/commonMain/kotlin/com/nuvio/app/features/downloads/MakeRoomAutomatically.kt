package com.nuvio.app.features.downloads

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex

/**
 * When enabled (off by default) and downloads are over or waiting on a storage limit, moves
 * watched completed downloads to the Trash oldest-watched first until there is room.
 *
 * Never touches unwatched titles, mid-rewatch titles, titles marked Keep, titles of a show that
 * is always kept, playing titles,
 * downloading/paused/failed items, flagged placeholders, moving items, or unplugged locations.
 */
internal class MakeRoomAutomatically(
    private val store: AutoDownloadStore,
    private val downloads: () -> List<DownloadItem>,
    private val allDownloadBytes: () -> Long,
    private val autoDownloadBytes: () -> Long,
    private val totalStorageLimitBytes: () -> Long?,
    private val autoStorageLimitBytes: () -> Long?,
    private val watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    private val isPlaying: (DownloadItem) -> Boolean,
    private val isConnected: (DownloadItem) -> Boolean = { true },
    private val isBusyOrMoving: (DownloadItem) -> Boolean = { false },
    private val usesSystemTrash: () -> Boolean = { true },
    private val hasRuleWaitingForStorage: () -> Boolean = { false },
    private val isExclusivelyCleanable: (DownloadItem, List<DownloadItem>) -> Boolean =
        DownloadsRepository::canCleanUpWatchedExclusively,
    private val removeDownload: (
        profileId: Int,
        downloadId: String,
        stillWanted: () -> Boolean,
        onCommitted: (DownloadItem, TrashedWatchedFile?) -> Boolean,
    ) -> DownloadsRepository.RemovedWatchedDownload = { profileId, id, stillWanted, onCommitted ->
        DownloadsRepository.cleanUpWatchedDownload(
            downloadId = id,
            allowHoldingWhenNoSystemTrash = false,
            expectedProfileId = profileId,
            stillWanted = stillWanted,
            onCommitted = onCommitted,
        )
    },
    private val resumeWaiting: () -> Unit = DownloadsRepository::resumeWaitingForStorageLimit,
    private val resumeDownload: (String) -> Unit = DownloadsRepository::resumeDownload,
    private val nowEpochMs: () -> Long = { DownloadsClock.nowEpochMs() },
) {
    private val mutex = Mutex()
    private val dirtyLock = SynchronizedObject()
    private var dirty = false

    /** Serialized pass: concurrent triggers coalesce instead of running in parallel. */
    suspend fun runIfNeeded(profileId: Int): Int {
        synchronized(dirtyLock) { dirty = true }
        if (!mutex.tryLock()) return 0
        var totalMoved = 0
        try {
            while (true) {
                synchronized(dirtyLock) { dirty = false }
                totalMoved += runOnce(profileId)
                val runAgain = synchronized(dirtyLock) { dirty }
                if (!runAgain) break
            }
        } finally {
            mutex.unlock()
        }
        return totalMoved
    }

    private val _blocked = MutableStateFlow<MakeRoomBlocked?>(null)

    /** Why the last pass could not move anything while over a limit, so the storage area can say so. */
    val blocked: StateFlow<MakeRoomBlocked?> = _blocked.asStateFlow()

    fun clearBlocked() {
        _blocked.value = null
    }

    /**
     * What a pass would move right now, whether or not make room is on. Reads only: nothing is
     * resumed or moved. Used to show the user what turning it on would do before they do it.
     */
    fun plan(profileId: Int): MakeRoomPlan {
        if (totalStorageLimitBytes() == null && autoStorageLimitBytes() == null) return MakeRoomPlan.Nothing
        val current = snapshot()
        return makeRoomPlan(
            snapshot = current,
            candidates = candidatesFrom(profileId, current.items),
            isConnected = isConnected,
            isBusyOrMoving = isBusyOrMoving,
        )
    }

    /** Direct synchronous pass for unit tests or callers already holding serialization. */
    fun runOnce(profileId: Int): Int {
        if (!store.isMakeRoomEnabled(profileId) || !usesSystemTrash()) {
            _blocked.value = null
            return 0
        }
        if (totalStorageLimitBytes() == null && autoStorageLimitBytes() == null) {
            _blocked.value = null
            return 0
        }

        // Start anything that already fits before moving any watched file to the Trash.
        resumeAllFittingWaitingDownloads()

        val initialItems = downloads()
        val candidates = candidatesFrom(profileId, initialItems)
        // The same plan the preview shows; only its reason is kept, to explain a pass that moves nothing.
        val blockedReason = makeRoomPlan(snapshot(), candidates, isConnected, isBusyOrMoving).blockedReason
        _blocked.value = blockedReason?.let { MakeRoomBlocked(profileId, it) }
        if (candidates.isEmpty()) return 0

        var movedCount = 0
        for (index in candidates.indices) {
            if (!store.isMakeRoomEnabled(profileId) || !usesSystemTrash()) break
            val remaining = candidates.subList(index, candidates.size)
            val need = makeRoomNeed(snapshot(), remaining, alreadyMovedAny = movedCount > 0, isConnected, isBusyOrMoving)
            if (!need.needAll && !need.needAuto) break

            val candidate = candidates[index]
            val item = candidate.item
            // If only the automatic-download limit needs room, manual downloads cannot help free auto budget.
            if (!need.needAll && !item.isAutoOrTripItem()) continue

            val stillWanted = {
                store.isMakeRoomEnabled(profileId) &&
                    !isPlaying(item) &&
                    !store.isProtected(profileId, item) &&
                    watchStatusOf(item).isWatched
            }
            val commitUndo: (DownloadItem, TrashedWatchedFile?) -> Boolean = { removedItem, trashed ->
                if (trashed == null || !trashed.canRestore) {
                    false
                } else {
                    val ruleKey = removedItem.autoDownloadRuleKey
                    val season = removedItem.seasonNumber
                    val episode = removedItem.episodeNumber
                    store.commitWatchedRemoval(
                        profileId = profileId,
                        deleted = AutoDownloadDeleted(
                            title = removedItem.title,
                            seasonNumber = season,
                            episodeNumber = episode,
                            atEpochMs = nowEpochMs(),
                            downloadId = removedItem.id,
                            reason = DeletedDownloadReason.MadeRoom,
                            restorableItem = removedItem,
                            trashed = trashed,
                        ),
                        ruleKey = ruleKey,
                        ownedEpisodeKey = if (ruleKey != null && season != null && episode != null) {
                            autoDownloadEpisodeKey(season, episode)
                        } else {
                            null
                        },
                        droppedDownloadId = removedItem.id,
                    )
                }
            }
            val removed = removeDownload(profileId, item.id, stillWanted, commitUndo)
            if (removed.outcome.result == AutoDownloadRemovalResult.Removed) {
                movedCount++
                // Resume any waiting downloads that now fit so live byte counts reflect them before the next check.
                resumeAllFittingWaitingDownloads()
            }
        }
        if (movedCount > 0) _blocked.value = null

        return movedCount
    }

    private fun snapshot(): MakeRoomSnapshot = MakeRoomSnapshot(
        items = downloads(),
        allDownloadBytes = allDownloadBytes(),
        autoDownloadBytes = autoDownloadBytes(),
        totalLimitBytes = totalStorageLimitBytes(),
        autoLimitBytes = autoStorageLimitBytes(),
        ruleWaitingForStorage = hasRuleWaitingForStorage(),
    )

    private fun candidatesFrom(profileId: Int, items: List<DownloadItem>): List<CleanableWatchedDownload> =
        makeRoomCandidates(
            items = items,
            isProtected = { store.isProtected(profileId, it) },
            watchStatusOf = watchStatusOf,
            isPlaying = isPlaying,
            isConnected = isConnected,
            isBusyOrMoving = isBusyOrMoving,
            isExclusivelyCleanable = isExclusivelyCleanable,
        )

    private fun resumeAllFittingWaitingDownloads() {
        resumeWaiting()
        val totalLimit = totalStorageLimitBytes()
        val autoLimit = autoStorageLimitBytes()
        val waitingAuto = downloads()
            .filter {
                it.status == DownloadStatus.Paused &&
                    it.autoDownloadStop == AutoDownloadStop.StorageLimit &&
                    it.isAutoOrTripItem() &&
                    !it.pausedByFolder &&
                    !it.pausedByConnection &&
                    !it.pausedByFreeSpace &&
                    isConnected(it) &&
                    !isBusyOrMoving(it)
            }
            .sortedWith(compareBy<DownloadItem> { it.createdAtEpochMs }.thenBy { it.id })
        for (candidate in waitingAuto) {
            val req = candidate.requiredBytes()
            val usedAllWithout = (allDownloadBytes() - candidate.countedInAllBytes()).coerceAtLeast(0L)
            val usedAutoWithout = (autoDownloadBytes() - candidate.countedInAutoBytes()).coerceAtLeast(0L)
            val fitsTotal = totalLimit == null || (usedAllWithout < totalLimit && usedAllWithout + req <= totalLimit)
            val fitsAuto = autoLimit == null || (usedAutoWithout < autoLimit && usedAutoWithout + req <= autoLimit)
            if (fitsTotal && fitsAuto) {
                resumeDownload(candidate.id)
            }
        }
    }
}

private fun DownloadItem.isAutoOrTripItem(): Boolean = autoDownloadRuleKey != null || tripFill || surprisePick

private fun DownloadItem.requiredBytes(): Long =
    maxOf(totalBytes ?: waitingSizeBytes ?: expectedSizeBytes ?: 0L, downloadedBytes)

private fun DownloadItem.countedInAllBytes(): Long = downloadedBytes

private fun DownloadItem.countedInAutoBytes(): Long =
    if (isAutoOrTripItem()) {
        if (tripFill && status == DownloadStatus.Paused && pausedByConnection) requiredBytes() else downloadedBytes
    } else {
        0L
    }

/** Everything a make-room decision reads, taken at one moment so the decision can also be previewed. */
internal data class MakeRoomSnapshot(
    val items: List<DownloadItem>,
    val allDownloadBytes: Long,
    val autoDownloadBytes: Long,
    val totalLimitBytes: Long?,
    val autoLimitBytes: Long?,
    val ruleWaitingForStorage: Boolean = false,
)

/** Why make room cannot help while over a limit. */
internal enum class MakeRoomBlockedReason {
    /** Every download that would count is unwatched, kept, playing or otherwise off limits. */
    NothingWatched,

    /** Watched downloads exist, but moving all of them would still not make enough room. */
    NotEnough,
}

internal data class MakeRoomBlocked(val profileId: Int, val reason: MakeRoomBlockedReason)

/**
 * What make room would move right now, in removal order.
 * [bytesNeeded] is how far the downloads are over the tighter limit; [bytesFreeable] is the size of
 * every watched download it may ever move. [blockedReason] is set only when over a limit and
 * nothing can be moved.
 */
internal data class MakeRoomPlan(
    val candidates: List<CleanableWatchedDownload>,
    val bytesNeeded: Long,
    val bytesFreeable: Long,
    val blockedReason: MakeRoomBlockedReason?,
) {
    val bytesToFree: Long get() = candidates.sumOf { it.sizeBytes }

    companion object {
        val Nothing = MakeRoomPlan(emptyList(), bytesNeeded = 0L, bytesFreeable = 0L, blockedReason = null)
    }
}

/**
 * Watched completed downloads make room may move, oldest watched first. Leaves out unwatched,
 * mid-rewatch, kept and always-kept-show titles, playing, downloading, paused, failed, placeholder,
 * unchecked, moving, unplugged and shared-file items.
 */
internal fun makeRoomCandidates(
    items: List<DownloadItem>,
    isProtected: (DownloadItem) -> Boolean,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    isPlaying: (DownloadItem) -> Boolean,
    isConnected: (DownloadItem) -> Boolean = { true },
    isBusyOrMoving: (DownloadItem) -> Boolean = { false },
    isExclusivelyCleanable: (DownloadItem, List<DownloadItem>) -> Boolean = { _, _ -> true },
): List<CleanableWatchedDownload> =
    items
        .mapNotNull { item ->
            if (item.status != DownloadStatus.Completed || item.isPlaceholder || item.awaitingCheck) return@mapNotNull null
            if (!isConnected(item) || isBusyOrMoving(item) || isPlaying(item)) return@mapNotNull null
            if (isProtected(item)) return@mapNotNull null
            if (!isExclusivelyCleanable(item, items)) return@mapNotNull null
            val watch = watchStatusOf(item)
            if (!watch.isWatched) return@mapNotNull null
            CleanableWatchedDownload(
                item = item,
                sizeBytes = maxOf(item.downloadedBytes, item.totalBytes ?: 0L),
                watchedAtEpochMs = watch.watchedAtEpochMs,
            )
        }
        .sortedWith(
            compareBy<CleanableWatchedDownload> { it.watchedAtEpochMs ?: Long.MAX_VALUE }
                .thenBy { it.item.updatedAtEpochMs }
                .thenBy { it.item.id },
        )

/**
 * Whether moving more of [remainingCandidates] is needed and would help, for the combined limit
 * ([needAll]) and the automatic-download limit ([needAuto]). [overAll] and [overAuto] say whether
 * each limit is over or holding something back at all, whether or not moving helps.
 */
internal data class MakeRoomNeed(
    val needAll: Boolean,
    val needAuto: Boolean,
    val overAll: Boolean = false,
    val overAuto: Boolean = false,
    val bytesOver: Long = 0L,
)

internal fun makeRoomNeed(
    snapshot: MakeRoomSnapshot,
    remainingCandidates: List<CleanableWatchedDownload>,
    alreadyMovedAny: Boolean = false,
    isConnected: (DownloadItem) -> Boolean = { true },
    isBusyOrMoving: (DownloadItem) -> Boolean = { false },
): MakeRoomNeed {
    val totalLimit = snapshot.totalLimitBytes
    val autoLimit = snapshot.autoLimitBytes
    if (totalLimit == null && autoLimit == null) return MakeRoomNeed(needAll = false, needAuto = false)

    val liveItems = snapshot.items
    val liveIds = liveItems.mapTo(HashSet()) { it.id }
    val activeCleanable = remainingCandidates.filter { it.item.id in liveIds }
    val freeableAll = activeCleanable.sumOf { it.sizeBytes }
    val freeableAuto = activeCleanable.filter { it.item.isAutoOrTripItem() }.sumOf { it.sizeBytes }

    val usedAll = snapshot.allDownloadBytes
    val usedAuto = snapshot.autoDownloadBytes
    val pausedTripReservation = liveItems
        .filter { it.tripFill && it.status == DownloadStatus.Paused && it.pausedByConnection && isConnected(it) }
        .sumOf { (it.requiredBytes() - it.downloadedBytes).coerceAtLeast(0L) }
    val onDiskOrRunningAuto = (usedAuto - pausedTripReservation).coerceAtLeast(0L)
    val ruleWaiting = snapshot.ruleWaitingForStorage

    val waitingItems = waitingForStorage(liveItems, isConnected, isBusyOrMoving)

    var waitingNeedsAll = false
    var waitingNeedsAuto = false
    var waitingBlockedByTotal = false
    var waitingBlockedByAuto = false
    for (waiting in waitingItems) {
        val req = waiting.requiredBytes()
        val countedAll = waiting.countedInAllBytes()
        val countedAuto = waiting.countedInAutoBytes()
        val usedAllWithout = (usedAll - countedAll).coerceAtLeast(0L)
        val usedAutoWithout = (usedAuto - countedAuto).coerceAtLeast(0L)

        val blockedByTotal = totalLimit != null && (usedAllWithout >= totalLimit || usedAllWithout + req > totalLimit)
        val blockedByAuto = waiting.isAutoOrTripItem() && autoLimit != null &&
            (usedAutoWithout >= autoLimit || usedAutoWithout + req > autoLimit)
        if (!blockedByTotal && !blockedByAuto) continue
        if (blockedByTotal) waitingBlockedByTotal = true
        if (blockedByAuto) waitingBlockedByAuto = true

        val minAllAfterCleanup = (usedAllWithout - freeableAll).coerceAtLeast(0L)
        val minAutoAfterCleanup = (usedAutoWithout - freeableAuto).coerceAtLeast(0L)
        val canFitTotal = totalLimit == null || (minAllAfterCleanup < totalLimit && minAllAfterCleanup + req <= totalLimit)
        val canFitAuto = !waiting.isAutoOrTripItem() || autoLimit == null ||
            (minAutoAfterCleanup < autoLimit && minAutoAfterCleanup + req <= autoLimit)

        if (canFitTotal && canFitAuto) {
            if (blockedByTotal) waitingNeedsAll = true
            if (blockedByAuto) waitingNeedsAuto = true
        }
    }

    val minAllAfterCleanup = (usedAll - freeableAll).coerceAtLeast(0L)
    val minAutoAfterCleanup = (onDiskOrRunningAuto - freeableAuto).coerceAtLeast(0L)
    val needAll = totalLimit != null && freeableAll > 0L && (
        (usedAll > totalLimit && minAllAfterCleanup <= totalLimit) ||
            (!alreadyMovedAny && ruleWaiting && usedAll >= totalLimit && minAllAfterCleanup < totalLimit) ||
            waitingNeedsAll
        )
    val needAuto = autoLimit != null && freeableAuto > 0L && (
        (onDiskOrRunningAuto > autoLimit && minAutoAfterCleanup <= autoLimit) ||
            (!alreadyMovedAny && ruleWaiting && onDiskOrRunningAuto >= autoLimit && minAutoAfterCleanup < autoLimit) ||
            waitingNeedsAuto
        )
    val overAll = totalLimit != null && (
        usedAll > totalLimit || (!alreadyMovedAny && ruleWaiting && usedAll >= totalLimit) || waitingBlockedByTotal
        )
    val overAuto = autoLimit != null && (
        onDiskOrRunningAuto > autoLimit || (!alreadyMovedAny && ruleWaiting && onDiskOrRunningAuto >= autoLimit) ||
            waitingBlockedByAuto
        )
    val bytesOver = maxOf(
        if (totalLimit != null) usedAll - totalLimit else 0L,
        if (autoLimit != null) onDiskOrRunningAuto - autoLimit else 0L,
        0L,
    )
    return MakeRoomNeed(needAll = needAll, needAuto = needAuto, overAll = overAll, overAuto = overAuto, bytesOver = bytesOver)
}

private fun waitingForStorage(
    items: List<DownloadItem>,
    isConnected: (DownloadItem) -> Boolean,
    isBusyOrMoving: (DownloadItem) -> Boolean,
): List<DownloadItem> = items
    .filter {
        it.status == DownloadStatus.Paused &&
            (it.autoDownloadStop == AutoDownloadStop.TotalStorageLimit || it.autoDownloadStop == AutoDownloadStop.StorageLimit) &&
            !it.pausedByFolder &&
            !it.pausedByConnection &&
            !it.pausedByFreeSpace &&
            isConnected(it) &&
            !isBusyOrMoving(it)
    }
    .sortedWith(compareBy<DownloadItem> { it.createdAtEpochMs }.thenBy { it.id })

/**
 * Plays a make-room pass forward on [snapshot] without touching anything: the same choice, item by
 * item, as [MakeRoomAutomatically.runOnce], assuming each move succeeds and waiting downloads that
 * then fit start.
 */
internal fun makeRoomPlan(
    snapshot: MakeRoomSnapshot,
    candidates: List<CleanableWatchedDownload>,
    isConnected: (DownloadItem) -> Boolean = { true },
    isBusyOrMoving: (DownloadItem) -> Boolean = { false },
): MakeRoomPlan {
    if (snapshot.totalLimitBytes == null && snapshot.autoLimitBytes == null) return MakeRoomPlan.Nothing
    // A pass starts anything that already fits before it looks at what to move.
    var current = snapshot.withFittingWaitingStarted(isConnected, isBusyOrMoving)
    val initial = makeRoomNeed(current, candidates, alreadyMovedAny = false, isConnected, isBusyOrMoving)
    val chosen = mutableListOf<CleanableWatchedDownload>()
    for (index in candidates.indices) {
        val remaining = candidates.subList(index, candidates.size)
        val need = makeRoomNeed(current, remaining, alreadyMovedAny = chosen.isNotEmpty(), isConnected, isBusyOrMoving)
        if (!need.needAll && !need.needAuto) break
        val candidate = candidates[index]
        if (!need.needAll && !candidate.item.isAutoOrTripItem()) continue
        chosen += candidate
        current = current.copy(
            items = current.items.filterNot { it.id == candidate.item.id },
            allDownloadBytes = (current.allDownloadBytes - candidate.sizeBytes).coerceAtLeast(0L),
            autoDownloadBytes = (current.autoDownloadBytes - candidate.item.countedInAutoBytes()).coerceAtLeast(0L),
        ).withFittingWaitingStarted(isConnected, isBusyOrMoving)
    }
    val blockedReason = if (chosen.isEmpty() && (initial.overAll || initial.overAuto)) {
        val helpful = if (initial.overAll) candidates else candidates.filter { it.item.isAutoOrTripItem() }
        if (helpful.isEmpty()) MakeRoomBlockedReason.NothingWatched else MakeRoomBlockedReason.NotEnough
    } else {
        null
    }
    return MakeRoomPlan(
        candidates = chosen,
        bytesNeeded = initial.bytesOver,
        bytesFreeable = candidates.sumOf { it.sizeBytes },
        blockedReason = blockedReason,
    )
}

/** The snapshot after every waiting download that fits under both limits has started, oldest first. */
private fun MakeRoomSnapshot.withFittingWaitingStarted(
    isConnected: (DownloadItem) -> Boolean,
    isBusyOrMoving: (DownloadItem) -> Boolean,
): MakeRoomSnapshot {
    var result = this
    for (waiting in waitingForStorage(items, isConnected, isBusyOrMoving)) {
        val req = waiting.requiredBytes()
        val usedAllWithout = (result.allDownloadBytes - waiting.countedInAllBytes()).coerceAtLeast(0L)
        val usedAutoWithout = (result.autoDownloadBytes - waiting.countedInAutoBytes()).coerceAtLeast(0L)
        val total = result.totalLimitBytes
        val auto = result.autoLimitBytes
        val fitsTotal = total == null || (usedAllWithout < total && usedAllWithout + req <= total)
        val fitsAuto = !waiting.isAutoOrTripItem() || auto == null || (usedAutoWithout < auto && usedAutoWithout + req <= auto)
        if (!fitsTotal || !fitsAuto) continue
        // A running transfer counts its full size against the limits.
        result = result.copy(
            items = result.items.map { if (it.id == waiting.id) it.copy(status = DownloadStatus.Downloading) else it },
            allDownloadBytes = usedAllWithout + req,
            autoDownloadBytes = if (waiting.isAutoOrTripItem()) usedAutoWithout + req else result.autoDownloadBytes,
        )
    }
    return result
}
