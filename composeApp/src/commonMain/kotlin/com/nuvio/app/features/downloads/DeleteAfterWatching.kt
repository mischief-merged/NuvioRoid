package com.nuvio.app.features.downloads

/** What happened to a removal that was asked for or was due. */
internal enum class AutoDownloadRemovalOutcome {
    Removed,

    /** The episode is open in the player. The removal stays scheduled. */
    Playing,

    /** No later episode of the show is known to be released. The removal stays scheduled. */
    LastEpisode,

    /** The file could not be moved out of the downloads folder. The removal stays scheduled. */
    NotMoved,

    /** The file is on a location that is not connected. The removal stays scheduled and nothing is touched. */
    NotReachable,

    /** A move has the item. The removal stays scheduled. */
    Moving,

    /** The removal no longer applies and was dropped. */
    Cancelled,
}

/**
 * Schedules removal only after local playback finishes, with a stored due time that survives sleep
 * and restart. The profile setting controls eligibility; automatic downloads also need their rule's
 * switch. Keep always wins. Rule downloads wait for a later released episode, except random rewatches.
 * Manual downloads do not wait. Every removal uses the same guarded Trash step and records a note for a week.
 */
internal class DeleteAfterWatching(
    private val store: AutoDownloadStore,
    private val downloads: () -> List<DownloadItem>,
    /** The playback progress of the episode is still at its end. */
    private val isWatchedToTheEnd: (DownloadItem) -> Boolean,
    private val isInPlayer: (DownloadItem) -> Boolean,
    /** Whether an episode after this one is released, or null when the episodes are not known. */
    private val hasLaterEpisode: (AutoDownloadRule, DownloadItem) -> Boolean?,
    /**
     * The step that moves the file away and drops the download. It checks the download once more
     * and asks stillWanted at the last moment before it touches the file.
     */
    private val removeDownload: (downloadId: String, ruleKey: String?, stillWanted: () -> Boolean) -> AutoDownloadRemovalResult,
    private val nowEpochMs: () -> Long,
    private val holdMs: Long = DefaultHoldMs,
    private val removeDownloadWithUndo: (
        (
            downloadId: String,
            ruleKey: String?,
            expectedProfileId: Int?,
            stillWanted: () -> Boolean,
            onCommitted: (DownloadItem, TrashedWatchedFile?) -> Boolean,
        ) -> WatchedTrashOutcome
    )? = null,
    private val usesUndoableTrash: () -> Boolean = { true },
    private val onSkipCommitted: ((profileId: Int, item: DownloadItem) -> Unit)? = null,
) {
    /** True when a removal was scheduled for [item]. */
    fun onLocalPlaybackCompleted(
        profileId: Int,
        item: DownloadItem,
        afterCancelEpoch: Long? = null,
    ): Boolean {
        if (item.status != DownloadStatus.Completed || item.isPlaceholder) return false
        // Completion is a new turn even when delete after watching is off or this was a manual copy.
        return store.completePlayback(
            profileId = profileId,
            item = item,
            dueAtEpochMs = nowEpochMs() + holdMs,
            afterCancelEpoch = afterCancelEpoch,
        )
    }

    /**
     * Schedules a skipped Surprise me download for removal after [skipHoldMs].
     * [preserveKeep] refuses the schedule when Keep or a cancellation newer than [afterCancelEpoch]
     * has already won, and does not clear them. An explicit skip passes [keptAtDecision] so a
     * Keep that appears after Skip was chosen is left in place as well.
     * A file that is not finished yet has no removal to schedule. An explicit skip of that file
     * still uses the same rule, and clears an earlier Keep only when the skip still stands.
     */
    fun scheduleSkipRemoval(
        profileId: Int,
        item: DownloadItem,
        skipHoldMs: Long = DefaultSkipHoldMs,
        preserveKeep: Boolean = false,
        afterCancelEpoch: Long? = null,
        keptAtDecision: Boolean? = null,
    ): Boolean {
        if (item.isPlaceholder) return false
        // An always-kept show is never trashed by a skip, finished or not. Surprise me then
        // sees the download as kept and keeps the pick instead.
        if (store.isShowKept(profileId, item.showKey)) return false
        if (item.status != DownloadStatus.Completed) {
            if (preserveKeep) return false
            return store.releaseKeptForExplicitSkip(
                profileId = profileId,
                downloadId = item.id,
                afterCancelEpoch = afterCancelEpoch,
                keptAtDecision = keptAtDecision,
            )
        }
        return store.scheduleSkipRemoval(
            profileId = profileId,
            removal = AutoDownloadRemoval(
                downloadId = item.id,
                ruleKey = item.autoDownloadRuleKey,
                dueAtEpochMs = nowEpochMs() + skipHoldMs,
                isSurpriseSkip = true,
            ),
            preserveKeep = preserveKeep,
            afterCancelEpoch = afterCancelEpoch,
            keptAtDecision = keptAtDecision,
        )
    }

    fun cancelSkipRemoval(profileId: Int, downloadId: String): Boolean =
        store.cancelRemovals(profileId, setOf(downloadId))

    fun keep(profileId: Int, downloadId: String): Boolean =
        store.keep(profileId, downloadId)

    /**
     * Turns "Always keep this show" on or off. Turning it on cancels what is already scheduled
     * for the show's current downloads; later downloads of the show are covered by the same key.
     */
    fun setShowKept(profileId: Int, showKey: String, kept: Boolean): Boolean {
        val key = showKey.trim()
        val ids = if (kept) downloads().filter { it.showKey == key }.mapTo(mutableSetOf()) { it.id } else emptySet()
        return store.setShowKept(profileId, key, kept, ids)
    }

    fun undoKeep(profileId: Int, downloadId: String) {
        store.undoKeep(profileId, downloadId, nowEpochMs, holdMs)
    }

    /** Cancels scheduled or kept-aside removals for downloads matching unwatched or cleared content. */
    fun cancelForContent(
        profileId: Int,
        parentMetaId: String,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        videoId: String? = null,
        onlyNonEpisode: Boolean = false,
    ): Boolean = cancelForContent(
        profileId = profileId,
        parentMetaIds = listOf(parentMetaId),
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        videoId = videoId,
        onlyNonEpisode = onlyNonEpisode,
    )

    /** Cancels scheduled or kept-aside removals for downloads matching any alias of unwatched or cleared content. */
    fun cancelForContent(
        profileId: Int,
        parentMetaIds: Collection<String>,
        seasonNumber: Int? = null,
        episodeNumber: Int? = null,
        videoId: String? = null,
        onlyNonEpisode: Boolean = false,
    ): Boolean {
        val normalizedParents = parentMetaIds
            .map { it.trim() }
            .filterTo(linkedSetOf()) { it.isNotEmpty() }
        val normalizedVideoId = videoId?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedParents.isEmpty() && normalizedVideoId == null) return false
        val matchingIds = downloads().mapNotNullTo(mutableSetOf()) { item ->
            val itemParent = item.parentMetaId.trim()
            val matches = when {
                onlyNonEpisode ->
                    normalizedParents.isNotEmpty() &&
                        itemParent in normalizedParents &&
                        item.seasonNumber == null &&
                        item.episodeNumber == null
                seasonNumber != null && episodeNumber != null ->
                    (normalizedParents.isNotEmpty() &&
                        itemParent in normalizedParents &&
                        item.seasonNumber == seasonNumber &&
                        item.episodeNumber == episodeNumber) ||
                        (normalizedVideoId != null && item.videoId.trim() == normalizedVideoId)
                normalizedVideoId != null ->
                    item.videoId.trim() == normalizedVideoId &&
                        (normalizedParents.isEmpty() || itemParent in normalizedParents)
                else ->
                    normalizedParents.isNotEmpty() && itemParent in normalizedParents
            }
            item.id.takeIf { matches }
        }
        if (matchingIds.isEmpty()) return false
        return store.cancelRemovals(profileId, matchingIds)
    }

    /** Removes the download now, at the user's request. Null when no removal is scheduled for it. */
    fun deleteNow(profileId: Int, downloadId: String): AutoDownloadRemovalOutcome? =
        store.withScheduledRemoval(profileId, downloadId) { scheduled ->
            process(profileId, scheduled, askedByUser = true)
        }

    /** Handles every removal whose time has come. */
    fun runDue(profileId: Int): Map<String, AutoDownloadRemovalOutcome> {
        val now = nowEpochMs()
        return store.mapDueScheduledRemovals(profileId, now) { scheduled ->
            process(profileId, scheduled, askedByUser = false)
        }
    }

    private fun process(profileId: Int, scheduled: ScheduledAutoDownloadRemoval, askedByUser: Boolean): AutoDownloadRemovalOutcome {
        val removal = scheduled.removal
        val item = downloads().firstOrNull { it.id == removal.downloadId }
        val rule = removal.ruleKey?.let { store.rule(profileId, it) }
        if (
            item == null ||
            !store.allowsRemoval(profileId, removal) ||
            item.autoDownloadRuleKey != removal.ruleKey ||
            item.status != DownloadStatus.Completed ||
            // A file marked as not the real video is the user's to remove, never removed by this.
            item.isPlaceholder ||
            // Keep on the download or on its whole show, or a Keep still on its way.
            store.isProtected(profileId, item) ||
            // The epoch is recorded before the removal list is saved. A due pass that still
            // sees this row must not move the file.
            store.wasRemovalCancelledAfter(profileId, item.id, 0L)
        ) {
            return cancel(profileId, scheduled)
        }
        if (isInPlayer(item)) return AutoDownloadRemovalOutcome.Playing
        if (!askedByUser && !removal.isSurpriseSkip) {
            if (!isWatchedToTheEnd(item)) return cancel(profileId, scheduled)
            if (rule != null && !removal.randomRewatch && hasLaterEpisode(rule, item) != true) return AutoDownloadRemovalOutcome.LastEpisode
        }
        // Things may change while this runs: the episode is opened, Keep, a new time after a rewatch,
        // the option turned off, another profile. All of that is asked again right before the file
        // is touched. A cancellation that has not published yet is visible through its epoch.
        val stillWanted = {
            !store.wasRemovalCancelledAfter(profileId, item.id, 0L) &&
                !isInPlayer(item) &&
                removal in store.removals(profileId) &&
                !store.isProtected(profileId, item) &&
                store.allowsRemoval(profileId, removal) &&
                (askedByUser || removal.isSurpriseSkip || isWatchedToTheEnd(item))
        }
        val commitDeleted: (DownloadItem, TrashedWatchedFile?) -> Boolean = { removedItem, trashed ->
            // The rule must know it had this episode, so that it does not fetch it again.
            val season = removedItem.seasonNumber
            val episode = removedItem.episodeNumber
            val deletedReason = if (removal.isSurpriseSkip) {
                DeletedDownloadReason.Skipped
            } else {
                DeletedDownloadReason.AfterWatching
            }
            val deleted = if (trashed != null) {
                AutoDownloadDeleted(
                    title = removedItem.title,
                    seasonNumber = season,
                    episodeNumber = episode,
                    atEpochMs = nowEpochMs(),
                    downloadId = removedItem.id,
                    reason = deletedReason,
                    restorableItem = removedItem,
                    trashed = trashed,
                )
            } else {
                AutoDownloadDeleted(
                    title = removedItem.title,
                    seasonNumber = season,
                    episodeNumber = episode,
                    atEpochMs = nowEpochMs(),
                    reason = deletedReason,
                )
            }
            store.commitWatchedRemoval(
                profileId = profileId,
                deleted = deleted,
                ruleKey = removal.ruleKey,
                ownedEpisodeKey = if (removal.ruleKey != null && season != null && episode != null) {
                    autoDownloadEpisodeKey(season, episode)
                } else {
                    null
                },
                droppedDownloadId = null,
                droppedRemoval = removal,
            )
        }
        val outcome = if (removeDownloadWithUndo != null && usesUndoableTrash()) {
            removeDownloadWithUndo.invoke(item.id, removal.ruleKey, profileId, stillWanted, commitDeleted)
        } else {
            val result = removeDownload(item.id, removal.ruleKey, stillWanted)
            if (result == AutoDownloadRemovalResult.Removed && !commitDeleted(item, null)) {
                WatchedTrashOutcome(AutoDownloadRemovalResult.NotMoved)
            } else {
                WatchedTrashOutcome(result)
            }
        }
        if (outcome.result == AutoDownloadRemovalResult.Removed && removal.isSurpriseSkip) {
            onSkipCommitted?.invoke(profileId, item)
        }
        return when (outcome.result) {
            AutoDownloadRemovalResult.Removed -> AutoDownloadRemovalOutcome.Removed
            AutoDownloadRemovalResult.Changed -> cancel(profileId, scheduled)
            AutoDownloadRemovalResult.NotMoved -> AutoDownloadRemovalOutcome.NotMoved
            AutoDownloadRemovalResult.NotReachable -> AutoDownloadRemovalOutcome.NotReachable
            AutoDownloadRemovalResult.Busy -> AutoDownloadRemovalOutcome.Moving
        }
    }

    private fun cancel(profileId: Int, scheduled: ScheduledAutoDownloadRemoval): AutoDownloadRemovalOutcome {
        store.cancelRemoval(profileId, scheduled)
        return AutoDownloadRemovalOutcome.Cancelled
    }

    companion object {
        const val DefaultHoldMs = 24L * 60 * 60 * 1000
        const val DefaultSkipHoldMs = 15_000L
    }
}

/** Whether [episodes] has a regular episode after the one [item] is. Null when it is not an episode. */
internal fun hasLaterReleasedEpisode(item: DownloadItem, episodes: List<SeasonBatchEpisode>): Boolean? {
    val season = item.seasonNumber ?: return null
    val episode = item.episodeNumber ?: return null
    return episodes.any {
        it.seasonNumber > 0 && (it.seasonNumber > season || (it.seasonNumber == season && it.episodeNumber > episode))
    }
}

private const val MillisPerHour = 3_600_000L

/** The whole hours until [dueAtEpochMs], rounded to the nearest. 0 means less than half an hour; never negative. */
internal fun removalHoursLeft(dueAtEpochMs: Long, nowEpochMs: Long): Int =
    ((dueAtEpochMs - nowEpochMs + MillisPerHour / 2) / MillisPerHour).coerceAtLeast(0L).toInt()

/**
 * The removed downloads shown to the user, newest first: every entry that can still be undone
 * from the Trash, plus up to [max] non-undoable history entries from the last week.
 */
internal fun recentlyDeletedShown(entries: List<AutoDownloadDeleted>, nowEpochMs: Long, max: Int = 5): List<AutoDownloadDeleted> {
    val keptNonUndo = entries
        .withIndex()
        .filter { (_, entry) -> !entry.canUndo && nowEpochMs - entry.atEpochMs < AutoDownloadStore.RecentlyDeletedMs }
        .sortedWith(compareByDescending<IndexedValue<AutoDownloadDeleted>> { it.value.atEpochMs }.thenByDescending { it.index })
        .take(max)
        .mapTo(HashSet()) { it.index }
    return entries
        .withIndex()
        .filter { (index, entry) -> entry.canUndo || index in keptNonUndo }
        .sortedWith(compareByDescending<IndexedValue<AutoDownloadDeleted>> { it.value.atEpochMs }.thenByDescending { it.index })
        .map { it.value }
}

/** How many whole days ago [entry] was removed. */
internal fun daysSinceDeleted(entry: AutoDownloadDeleted, nowEpochMs: Long): Int =
    ((nowEpochMs - entry.atEpochMs) / (24 * MillisPerHour)).coerceAtLeast(0L).toInt()
