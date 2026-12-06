package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.parseRuntimeMinutes
import com.nuvio.app.features.details.wantedContent
import com.nuvio.app.features.home.isUnreleased
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.WantedContent
import com.nuvio.app.features.trakt.TraktHideRecommendationResult
import com.nuvio.app.features.trakt.TraktRecommendationItem
import com.nuvio.app.features.trakt.extractTraktYear
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal data class SurpriseCandidate(
    val identity: SurprisePickIdentity,
    val title: String,
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val releaseInfo: String? = null,
    val releasedDate: String? = null,
    val runtimeMinutes: Int? = null,
    val reason: SurprisePickReason,
)

internal class SurpriseMeEngine(
    private val store: SurpriseMeStore,
    private val isTraktConnected: (profileId: Int) -> Boolean,
    /** Null on network/API failure; empty when Trakt returned no recommendations. */
    private val loadTraktRecommendations: suspend (profileId: Int) -> List<TraktRecommendationItem>?,
    private val loadFallbackCandidates: (profileId: Int) -> List<SurpriseCandidate>,
    private val loadDetails: suspend (type: String, id: String) -> MetaDetails?,
    private val todayIsoDate: () -> String,
    private val nowEpochMs: () -> Long,
    private val downloads: () -> List<DownloadItem>,
    private val seasonDefaults: (profileId: Int) -> SeasonDownloadDefaults,
    private val fetchStreams: suspend (SeasonBatchEpisode, SeasonDownloadDefaults, WantedContent) -> List<StreamItem>,
    private val prepareStream: suspend (StreamItem, SeasonBatchEpisode) -> StreamItem?,
    private val enqueuePick: (
        profileId: Int,
        candidate: SurpriseCandidate,
        meta: MetaDetails,
        episode: SeasonBatchEpisode,
        stream: StreamItem,
    ) -> String?,
    private val hideOnTrakt: suspend (
        profileId: Int,
        contentType: String,
        pathId: String,
    ) -> TraktHideRecommendationResult,
    private val scheduleSkipRemoval: (
        profileId: Int,
        item: DownloadItem,
        holdMs: Long,
        preserveKeep: Boolean,
        afterCancelEpoch: Long?,
        keptAtDecision: Boolean?,
    ) -> Boolean,
    private val cancelSkipRemoval: (profileId: Int, downloadId: String) -> Boolean,
    private val runDueRemovals: (profileId: Int) -> Map<String, AutoDownloadRemovalOutcome>,
    private val deleteScheduledNow: (profileId: Int, downloadId: String) -> AutoDownloadRemovalOutcome?,
    private val pauseDownload: (downloadId: String) -> Unit = {},
    private val resumeDownload: (downloadId: String) -> Unit = {},
    private val deleteIncompleteDownload: (downloadId: String, stillWanted: () -> Boolean) -> DownloadDeleteResult = { _, _ -> DownloadDeleteResult.Gone },
    private val hasAutoDownloadRule: (type: String, id: String) -> Boolean = { _, _ -> false },
    private val isTitleWatched: (SurprisePickIdentity) -> Boolean = { false },
    private val isTitleStarted: (SurprisePickIdentity) -> Boolean = { false },
    private val isEpisodeWatched: (SurprisePickIdentity, SeasonBatchEpisode) -> Boolean = { _, _ -> false },
    private val isDownloadFinished: (DownloadItem) -> Boolean = { false },
    private val autoStorageLimitBytes: () -> Long? = { null },
    private val totalStorageLimitBytes: () -> Long? = { null },
    private val autoDownloadBytes: () -> Long = { 0L },
    private val allDownloadBytes: () -> Long = { 0L },
    private val minFreeBytes: Long = SavedAutoDownloadLimits.MinFreeBytes,
    private val userFreeSpaceFloorBytes: () -> Long = { 0L },
    private val destinationFreeBytes: (parentMetaId: String, isEpisode: Boolean) -> Long? = { _, _ -> null },
    private val connectionHoldReason: () -> LimitedConnectionReason? = { null },
    private val keepDownload: (profileId: Int, downloadId: String) -> Unit = { _, _ -> },
    private val isDownloadKept: (profileId: Int, downloadId: String) -> Boolean = { _, _ -> false },
    private val currentCancelEpoch: () -> Long = { 0L },
    private val wasRemovalCancelledAfter: (profileId: Int, downloadId: String, afterEpoch: Long) -> Boolean = { _, _, _ -> false },
    private val isPublicHost: (String) -> Boolean = String::hasPublicDownloadHost,
    private val skipHoldMs: Long = DeleteAfterWatching.DefaultSkipHoldMs,
    private val fullCheckIntervalMs: Long = DefaultFullCheckIntervalMs,
) {
    private val checkMutex = Mutex()
    private val hideMutex = Mutex()
    private val lock = SynchronizedObject()

    private var stateProfileId: Int? = null
    private var lastFullCheckEpochMs: Long? = null
    private val retriesByKey = mutableMapOf<String, RetryState>()

    private val _status = MutableStateFlow(SurpriseMeStatus.Idle)
    val status: StateFlow<SurpriseMeStatus> = _status.asStateFlow()

    fun useProfile(profileId: Int) {
        synchronized(lock) {
            if (stateProfileId == profileId) return
            stateProfileId = profileId
            lastFullCheckEpochMs = null
            retriesByKey.clear()
            _status.value = SurpriseMeStatus.Idle
        }
    }

    fun isFullCheckDue(): Boolean = synchronized(lock) {
        val last = lastFullCheckEpochMs
        last == null || nowEpochMs() - last >= fullCheckIntervalMs
    }

    suspend fun runCheck(ignoreWaiting: Boolean = false) {
        var profileId = store.profileId()
        try {
            checkMutex.withLock {
            profileId = store.profileId()
            useProfile(profileId)
            synchronized(lock) { lastFullCheckEpochMs = nowEpochMs() }

            processDueSkipsLocked(profileId)
            reconcilePicks(profileId)

            if (!store.isEnabled(profileId)) {
                _status.value = SurpriseMeStatus.Idle
                return
            }

            _status.value = SurpriseMeStatus.Checking
            resumeStoppedDownloads(profileId)

            val currentPicks = store.currentPicks(profileId)
            val targetCount = store.targetCount(profileId)
            var slotsNeeded = (targetCount - currentPicks.size).coerceAtLeast(0)
            if (slotsNeeded == 0) {
                _status.value = SurpriseMeStatus.UpToDate
                return
            }

            if (connectionHoldReason() != null) {
                _status.value = SurpriseMeStatus.WaitingForConnection
                return
            }
            if (isStorageLimitReached()) {
                _status.value = SurpriseMeStatus.StorageLimitReached
                return
            }
            if (isDestinationBelowFreeFloor(parentMetaId = "", isEpisode = false, requiredBytes = 0L)) {
                _status.value = SurpriseMeStatus.LowDiskSpace
                return
            }

            val traktConnected = isTraktConnected(profileId)
            val candidates = if (traktConnected) {
                val recs = try {
                    loadTraktRecommendations(profileId)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    null
                }
                if (store.profileId() != profileId || !store.isEnabled(profileId)) return
                if (recs == null) {
                    _status.value = SurpriseMeStatus.CouldNotCheck
                    return
                }
                recs.map { it.toSurpriseCandidate() }
            } else {
                loadFallbackCandidates(profileId)
            }

            val now = nowEpochMs()
            val choices = seasonDefaults(profileId)
            var hitStorageLimit = false
            var hitLowSpace = false
            var hitConnectionHold = false

            for (candidate in candidates) {
                if (slotsNeeded <= 0) break
                if (store.profileId() != profileId || !store.isEnabled(profileId)) return
                if (connectionHoldReason() != null) {
                    hitConnectionHold = true
                    break
                }
                if (isStorageLimitReached()) {
                    hitStorageLimit = true
                    break
                }

                val pickKey = candidate.identity.pickKey
                if (!ignoreWaiting && isWaitingRetry(pickKey, now)) continue
                if (isExcluded(profileId, candidate, checkStarted = !traktConnected)) continue

                val meta = try {
                    loadDetails(candidate.identity.normalizedType, candidate.identity.contentId)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    null
                }
                if (store.profileId() != profileId || !store.isEnabled(profileId)) return
                if (meta == null) {
                    recordRetry(pickKey, now)
                    continue
                }

                val enrichedIdentity = mergeIdentity(candidate.identity, meta)
                val enrichedCandidate = candidate.copy(identity = enrichedIdentity)
                if (isExcluded(profileId, enrichedCandidate, checkStarted = !traktConnected)) continue

                val episodeAndWanted = buildEpisodeAndWanted(enrichedCandidate, meta) ?: continue
                val (episode, wanted) = episodeAndWanted

                val rankedStreams = try {
                    fetchStreams(episode, choices, wanted)
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Throwable) {
                    emptyList()
                }
                if (store.profileId() != profileId || !store.isEnabled(profileId)) return
                if (rankedStreams.isEmpty()) {
                    recordRetry(pickKey, now)
                    continue
                }

                var queuedDownloadId: String? = null
                var blockedByStorage = false
                var blockedByDisk = false
                var considered = 0

                for (stream in rankedStreams) {
                    if (considered >= MaxSourcesPerPick) break
                    if (store.profileId() != profileId || !store.isEnabled(profileId)) return
                    if (connectionHoldReason() != null) {
                        hitConnectionHold = true
                        break
                    }
                    // A source the guard already rejected is not started again. A transient failure
                    // stays retryable: only an oversized row, and sources it replaced, are skipped.
                    val skipped = oversizedSurpriseSources(enrichedIdentity)
                    if (stream.wasTried(skipped)) continue
                    considered++
                    val prepared = try {
                        prepareStream(stream, episode)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val directUrl = prepared.playableDirectUrl?.trim()?.takeIf { it.isNotBlank() } ?: continue
                    if (!directUrl.isSupportedDownloadUrl() || !isPublicHost(directUrl)) continue
                    if (prepared.wasTried(skipped)) continue

                    val runtime = surpriseRuntimeMinutes(episode, meta.runtime)
                    val estimatedBytes = usableSizeClaim(
                        stream = prepared,
                        isEpisode = episode.movie == null,
                        runtimeMinutes = runtime,
                    ) ?: estimateEpisodeBytes(
                        stream = prepared,
                        quality = choices.quality,
                        maxBitrateMbps = choices.maxBitrateMbps,
                        runtimeMinutes = runtime,
                    ).first

                    if (wouldExceedStorageLimit(estimatedBytes)) {
                        blockedByStorage = true
                        continue
                    }
                    if (isDestinationBelowFreeFloor(meta.id, episode.movie == null, estimatedBytes)) {
                        blockedByDisk = true
                        continue
                    }
                    if (isAlreadyInDownloads(enrichedIdentity, downloads())) {
                        break
                    }
                    // Preparation can suspend. The switch may have been turned off while it ran.
                    if (store.profileId() != profileId || !store.isEnabled(profileId)) return

                    val downloadId = enqueuePick(profileId, enrichedCandidate, meta, episode, prepared)
                    if (downloadId == null) continue
                    val queued = downloads().firstOrNull { it.id == downloadId }
                    // The transfer already announced a far larger file. The next source replaces that row.
                    if (queued != null && queued.rejectedAsTooLarge && queued.isReplaceableFailedSurprise()) continue
                    queuedDownloadId = downloadId
                    break
                }

                if (hitConnectionHold) break

                if (queuedDownloadId != null) {
                    clearRetry(pickKey)
                    val pick = SurprisePick(
                        identity = enrichedIdentity,
                        title = meta.name.ifBlank { candidate.title },
                        poster = meta.poster ?: candidate.poster,
                        background = meta.background ?: candidate.background,
                        logo = meta.logo ?: candidate.logo,
                        reason = candidate.reason,
                        downloadId = queuedDownloadId,
                        episodeVideoId = episode.videoId.takeIf { episode.movie == null },
                        seasonNumber = episode.seasonNumber.takeIf { episode.movie == null },
                        episodeNumber = episode.episodeNumber.takeIf { episode.movie == null },
                        status = SurprisePickStatus.Active,
                        createdAtEpochMs = nowEpochMs(),
                    )
                    store.upsertPick(profileId, pick)
                    slotsNeeded--
                } else {
                    if (blockedByStorage) {
                        hitStorageLimit = true
                        break
                    }
                    if (blockedByDisk) {
                        hitLowSpace = true
                        break
                    }
                    recordRetry(pickKey, now)
                }
            }

            _status.value = when {
                hitConnectionHold -> SurpriseMeStatus.WaitingForConnection
                hitStorageLimit -> SurpriseMeStatus.StorageLimitReached
                hitLowSpace -> SurpriseMeStatus.LowDiskSpace
                slotsNeeded > 0 && store.currentPicks(profileId).isEmpty() -> SurpriseMeStatus.NoPicksAvailable
                else -> SurpriseMeStatus.UpToDate
            }
            }
        } finally {
            // Hides wait on the network. A skip that comes due must not wait behind them.
            flushPendingTraktHides(profileId)
        }
    }

    fun watchPick(profileId: Int, pickKey: String): DownloadItem? {
        val pick = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return null
        if (pick.status == SurprisePickStatus.PendingSkip) {
            undoSkip(profileId, pickKey)
        }
        store.markKept(profileId, pickKey)
        val downloadId = pick.downloadId ?: return null
        keepDownload(profileId, downloadId)
        return downloads().firstOrNull { it.id == downloadId }
    }

    fun onLocalFileOpened(profileId: Int, downloadId: String) {
        val pick = store.currentPicks(profileId).firstOrNull { it.downloadId == downloadId } ?: return
        if (pick.status == SurprisePickStatus.PendingSkip) {
            undoSkip(profileId, pick.pickKey)
        }
        store.markKept(profileId, pick.pickKey)
        keepDownload(profileId, downloadId)
    }

    /** Playing the file keeps it, including after the pick itself has already left the list. */
    fun keepDownloadedFile(profileId: Int, downloadId: String) {
        onLocalFileOpened(profileId, downloadId)
        keepDownload(profileId, downloadId)
    }

    /** Keep on the download row cancels a pending skip. It does not schedule the file for removal. */
    fun onDownloadKept(profileId: Int, downloadId: String) {
        val pick = store.currentPicks(profileId).firstOrNull { it.downloadId == downloadId } ?: return
        // Signal first. The pick save is the slow part, and a due removal must already see the cancel.
        cancelSkipRemoval(profileId, downloadId)
        if (pick.status == SurprisePickStatus.PendingSkip) {
            store.undoPendingSkip(profileId, pick.pickKey)
        }
        store.markKept(profileId, pick.pickKey)
    }

    fun skipPick(profileId: Int, pickKey: String): SurprisePick? {
        val cancelEpoch = currentCancelEpoch()
        val keptAtDecision = store.currentPicks(profileId)
            .firstOrNull { it.pickKey == pickKey }
            ?.downloadId
            ?.let { isDownloadKept(profileId, it) } == true
        val now = nowEpochMs()
        val dueAt = now + skipHoldMs
        val pending = store.markPendingSkip(
            profileId,
            pickKey,
            dueAtEpochMs = dueAt,
            nowEpochMs = now,
            cancelEpoch = cancelEpoch,
        ) ?: return null
        val item = pending.downloadId?.let { id -> downloads().firstOrNull { it.id == id } }
        if (item != null && !item.isPlaceholder) {
            // The epoch and the kept flag are from before Pending was published. A Keep or
            // Undo that finishes before this schedule returns must not be cleared by it.
            // An unfinished file has nothing to schedule yet; the same call still clears an
            // earlier Keep, and only then is a running transfer paused.
            val scheduled = scheduleSkipRemoval(profileId, item, skipHoldMs, false, cancelEpoch, keptAtDecision)
            if (!scheduled) {
                adoptNewerSkipIntent(profileId, pickKey, item.id, cancelEpoch)
            } else if (item.status == DownloadStatus.Downloading) {
                pauseDownload(item.id)
            }
        } else if (item != null && item.status == DownloadStatus.Downloading) {
            pauseDownload(item.id)
        }
        val live = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return pending
        return live.takeIf { it.status == SurprisePickStatus.PendingSkip }
    }

    /** Keep or Undo won after Pending was published. Drop that pending skip instead of scheduling it. */
    private fun adoptNewerSkipIntent(profileId: Int, pickKey: String, downloadId: String, cancelEpoch: Long) {
        val current = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return
        if (current.status != SurprisePickStatus.PendingSkip) return
        if (isDownloadKept(profileId, downloadId)) {
            onDownloadKept(profileId, downloadId)
        } else if (wasRemovalCancelledAfter(profileId, downloadId, cancelEpoch)) {
            store.undoPendingSkip(profileId, pickKey)
        }
    }

    fun undoSkip(profileId: Int, pickKey: String): Boolean {
        val existing = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return false
        val downloadId = existing.downloadId
        // The cancel epoch is visible before this returns, including while its own list save
        // is still writing. The restored pick is saved only after that, so a due removal
        // cannot trash the file during the pick save.
        if (downloadId != null) {
            cancelSkipRemoval(profileId, downloadId)
        }
        val restored = store.undoPendingSkip(profileId, pickKey) ?: return false
        if (downloadId != null) {
            val item = downloads().firstOrNull { it.id == downloadId }
            if (item != null && item.status == DownloadStatus.Paused && !item.pausedByConnection && !item.pausedByFreeSpace && item.autoDownloadStop == null) {
                resumeDownload(downloadId)
            }
        }
        return restored.status != SurprisePickStatus.PendingSkip
    }

    suspend fun deleteSkippedNow(profileId: Int, pickKey: String): Boolean {
        val removed = checkMutex.withLock {
            deleteSkippedNowLocked(profileId, pickKey)
        }
        flushPendingTraktHides(profileId)
        return removed
    }

    private fun deleteSkippedNowLocked(profileId: Int, pickKey: String): Boolean {
        val current = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return false
        if (current.status != SurprisePickStatus.PendingSkip) {
            skipPick(profileId, pickKey)
        }
        val pending = livePendingSkip(profileId, pickKey) ?: return false
        val item = pending.downloadId?.let { id -> downloads().firstOrNull { it.id == id } }
        val epoch = pending.skipCancelEpoch
        if (item != null && skipWasWithdrawn(profileId, pickKey, item.id, epoch)) return false
        if (item != null && item.status == DownloadStatus.Completed && !item.isPlaceholder) {
            var outcome = deleteScheduledNow(profileId, item.id)
            if (outcome == null) {
                if (skipWasWithdrawn(profileId, pickKey, item.id, epoch)) return false
                val scheduled = scheduleSkipRemoval(profileId, item, 0L, true, epoch, null)
                if (!scheduled || skipWasWithdrawn(profileId, pickKey, item.id, epoch)) {
                    if (scheduled) cancelSkipRemoval(profileId, item.id)
                    return false
                }
                outcome = deleteScheduledNow(profileId, item.id)
            }
            return outcome == AutoDownloadRemovalOutcome.Removed
        }
        if (item != null) {
            val result = deleteIncompleteDownload(item.id) {
                skipStillWanted(profileId, pickKey, item.id, epoch)
            }
            if (result != DownloadDeleteResult.Removed && result != DownloadDeleteResult.Gone) return false
        }
        if (livePendingSkip(profileId, pickKey) == null) return false
        val now = nowEpochMs()
        store.commitSkip(
            profileId = profileId,
            pickKey = pending.pickKey,
            identity = pending.identity,
            title = pending.title,
            nowEpochMs = now,
            queueTraktHide = isTraktConnected(profileId),
        )
        return true
    }

    suspend fun processDueSkips(profileId: Int = store.profileId()) {
        checkMutex.withLock {
            processDueSkipsLocked(profileId)
        }
        flushPendingTraktHides(profileId)
    }

    private suspend fun processDueSkipsLocked(profileId: Int) {
        // A removal can already be due. Drop it when Keep or Undo has won before the file is touched.
        releaseWithdrawnSkips(profileId)
        runDueRemovals(profileId)
        val now = nowEpochMs()
        val duePicks = store.currentPicks(profileId).filter {
            it.status == SurprisePickStatus.PendingSkip && (it.skipDueAtEpochMs ?: 0L) <= now
        }
        for (pick in duePicks) {
            val current = livePendingSkip(profileId, pick.pickKey) ?: continue
            val item = current.downloadId?.let { id -> downloads().firstOrNull { it.id == id } }
            if (item != null && item.status == DownloadStatus.Completed && !item.isPlaceholder) {
                // The download may have finished during the short delay. Recreate the removal only
                // when Keep and Undo have not already won. The epoch is the one from Skip, so an
                // Undo that already happened is still newer and is not cleared.
                val epoch = current.skipCancelEpoch
                if (skipWasWithdrawn(profileId, pick.pickKey, item.id, epoch)) continue
                val scheduled = scheduleSkipRemoval(profileId, item, 0L, true, epoch, null)
                if (!scheduled || skipWasWithdrawn(profileId, pick.pickKey, item.id, epoch)) {
                    if (scheduled) cancelSkipRemoval(profileId, item.id)
                    continue
                }
                runDueRemovals(profileId)
                skipWasWithdrawn(profileId, pick.pickKey, item.id, epoch)
                continue
            }
            if (item != null) {
                val epoch = current.skipCancelEpoch
                if (skipWasWithdrawn(profileId, pick.pickKey, item.id, epoch)) continue
                val result = deleteIncompleteDownload(item.id) {
                    skipStillWanted(profileId, pick.pickKey, item.id, epoch)
                }
                if (result != DownloadDeleteResult.Removed && result != DownloadDeleteResult.Gone) continue
            }
            val still = livePendingSkip(profileId, pick.pickKey) ?: continue
            store.commitSkip(
                profileId = profileId,
                pickKey = still.pickKey,
                identity = still.identity,
                title = still.title,
                nowEpochMs = now,
                queueTraktHide = isTraktConnected(profileId),
            )
        }
    }

    /** Cancels removals for pending skips that Keep or Undo has already withdrawn. */
    private fun releaseWithdrawnSkips(profileId: Int) {
        val pending = store.currentPicks(profileId).filter { it.status == SurprisePickStatus.PendingSkip }
        for (pick in pending) {
            val downloadId = pick.downloadId ?: continue
            skipWasWithdrawn(profileId, pick.pickKey, downloadId, pick.skipCancelEpoch)
        }
    }

    /**
     * The skip is still what the user wants. Keep or Undo drops it. A kept download is remembered
     * on the pick so a later pass does not schedule the removal again.
     */
    private fun livePendingSkip(profileId: Int, pickKey: String): SurprisePick? {
        val pick = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return null
        if (pick.status != SurprisePickStatus.PendingSkip) return null
        val downloadId = pick.downloadId
        if (downloadId != null && isDownloadKept(profileId, downloadId)) {
            cancelSkipRemoval(profileId, downloadId)
            store.undoPendingSkip(profileId, pickKey)
            store.markKept(profileId, pickKey)
            return null
        }
        return store.currentPicks(profileId).firstOrNull {
            it.pickKey == pickKey && it.status == SurprisePickStatus.PendingSkip
        }
    }

    /**
     * Keep or Undo has already won. A kept download is remembered on the pick. A cancellation
     * newer than the Skip drops the pending skip so a later pass does not schedule it again.
     */
    private fun skipWasWithdrawn(profileId: Int, pickKey: String, downloadId: String, epoch: Long): Boolean {
        if (livePendingSkip(profileId, pickKey) == null) return true
        if (!wasRemovalCancelledAfter(profileId, downloadId, epoch)) return false
        cancelSkipRemoval(profileId, downloadId)
        store.undoPendingSkip(profileId, pickKey)
        return true
    }

    private fun skipStillWanted(profileId: Int, pickKey: String, downloadId: String, capturedEpoch: Long): Boolean {
        val pick = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey }
        return pick?.status == SurprisePickStatus.PendingSkip &&
            !isDownloadKept(profileId, downloadId) &&
            !wasRemovalCancelledAfter(profileId, downloadId, capturedEpoch)
    }

    fun commitSkipFromRemoval(profileId: Int, item: DownloadItem) {
        val pick = store.currentPicks(profileId).firstOrNull { it.downloadId == item.id }
        val identity = pick?.identity ?: SurprisePickIdentity(
            contentType = item.parentMetaType,
            contentId = item.parentMetaId,
        )
        store.commitSkip(
            profileId = profileId,
            pickKey = pick?.pickKey,
            identity = identity,
            title = pick?.title ?: item.title,
            nowEpochMs = nowEpochMs(),
            queueTraktHide = isTraktConnected(profileId),
        )
    }

    fun onLocalPlaybackCompleted(profileId: Int, item: DownloadItem) {
        if (!item.surprisePick) return
        val pick = store.currentPicks(profileId).firstOrNull { it.downloadId == item.id }
            ?: store.currentPicks(profileId).firstOrNull { it.identity.matchesId(item.parentMetaType, item.parentMetaId) }
        val identity = pick?.identity ?: SurprisePickIdentity(
            contentType = item.parentMetaType,
            contentId = item.parentMetaId,
        )
        val offer = buildAutoDownloadOfferIfEligible(item, pick)
        store.markFinished(
            profileId = profileId,
            pickKey = pick?.pickKey,
            identity = identity,
            offer = offer,
        )
    }

    fun onDeletedByUser(profileId: Int, item: DownloadItem) {
        if (!item.surprisePick) return
        val pick = store.currentPicks(profileId).firstOrNull { it.downloadId == item.id }
        val identity = pick?.identity ?: SurprisePickIdentity(
            contentType = item.parentMetaType,
            contentId = item.parentMetaId,
        )
        if (pick?.status == SurprisePickStatus.PendingSkip) {
            cancelSkipRemoval(profileId, item.id)
        }
        store.recordLocallySkippedWithoutTrakt(
            profileId = profileId,
            pickKey = pick?.pickKey,
            identity = identity,
            title = pick?.title ?: item.title,
            nowEpochMs = nowEpochMs(),
        )
    }

    fun onSkipRestoredFromTrash(profileId: Int, item: DownloadItem?) {
        if (item == null || !item.surprisePick) return
        val identity = SurprisePickIdentity(
            contentType = item.parentMetaType,
            contentId = item.parentMetaId,
        )
        store.removeSkippedByIdentity(profileId, identity)
    }

    suspend fun flushPendingTraktHides(profileId: Int = store.profileId()) {
        hideMutex.withLock {
            flushPendingTraktHidesLocked(profileId)
        }
    }

    private suspend fun flushPendingTraktHidesLocked(profileId: Int) {
        if (!isTraktConnected(profileId)) return
        val now = nowEpochMs()
        val due = store.pendingTraktHides(profileId).filter { it.nextAttemptEpochMs <= now }
        for (entry in due) {
            if (!isTraktConnected(profileId)) return
            val pathId = entry.identity.traktHidePathId()
            if (pathId == null) {
                store.markTraktHideDelivered(profileId, entry.identity)
                continue
            }
            when (val result = hideOnTrakt(profileId, entry.identity.normalizedType, pathId)) {
                TraktHideRecommendationResult.Hidden -> {
                    store.markTraktHideDelivered(profileId, entry.identity)
                }
                TraktHideRecommendationResult.NotConnected -> return
                is TraktHideRecommendationResult.RetryLater -> {
                    val nextAttempts = entry.attempts + 1
                    val delayMs = result.retryAfterMs ?: traktHideRetryDelayMs(nextAttempts)
                    store.rescheduleTraktHide(
                        profileId = profileId,
                        identity = entry.identity,
                        nextAttemptEpochMs = now + delayMs,
                        attempts = nextAttempts,
                    )
                }
            }
        }
    }

    private fun reconcilePicks(profileId: Int) {
        val itemsById = downloads().associateBy { it.id }
        val now = nowEpochMs()
        for (pick in store.currentPicks(profileId)) {
            if (pick.status == SurprisePickStatus.PendingSkip) continue
            val item = pick.downloadId?.let { itemsById[it] }
            if (item == null) {
                store.removePick(profileId, pick.pickKey)
                continue
            }
            if (item.status == DownloadStatus.Failed || item.isPlaceholder) {
                val canReplace = item.status == DownloadStatus.Failed &&
                    item.surprisePick &&
                    !item.hasTripPartial &&
                    item.localFileUri == null
                // A partial stays with its pick. Replacing it would drop bytes the user already has.
                if (canReplace || item.isPlaceholder) {
                    recordRetry(pick.pickKey, now)
                    store.removePick(profileId, pick.pickKey)
                }
                continue
            }
            if (item.status == DownloadStatus.Completed && isDownloadFinished(item)) {
                val offer = buildAutoDownloadOfferIfEligible(item, pick)
                store.markFinished(
                    profileId = profileId,
                    pickKey = pick.pickKey,
                    identity = pick.identity,
                    offer = offer,
                )
            }
        }
    }

    private fun buildAutoDownloadOfferIfEligible(
        item: DownloadItem,
        pick: SurprisePick?,
    ): SurpriseSeriesAutoDownloadOffer? {
        if (!item.isEpisode) return null
        val season = item.seasonNumber ?: return null
        val episode = item.episodeNumber ?: return null
        if (hasAutoDownloadRule(item.parentMetaType, item.parentMetaId)) return null
        return SurpriseSeriesAutoDownloadOffer(
            parentMetaType = item.parentMetaType,
            parentMetaId = item.parentMetaId,
            title = pick?.title ?: item.title,
            logo = pick?.logo ?: item.logo,
            poster = pick?.poster ?: item.poster,
            background = pick?.background ?: item.background,
            seasonNumber = season,
            episodeNumber = episode,
            offeredAtEpochMs = nowEpochMs(),
        )
    }

    private fun isExcluded(
        profileId: Int,
        candidate: SurpriseCandidate,
        checkStarted: Boolean,
    ): Boolean {
        val identity = candidate.identity
        if (store.isSkippedOrFinished(profileId, identity)) return true
        if (store.currentPicks(profileId).any { it.identity.matches(identity) }) return true
        if (identity.allCandidateIds().any { id -> hasAutoDownloadRule(identity.normalizedType, id) }) return true
        if (isAlreadyInDownloads(identity, downloads())) return true
        if (isTitleWatched(identity)) return true
        if (checkStarted && isTitleStarted(identity)) return true
        return false
    }

    /**
     * Sources a surprise download must not start again. An oversized row contributes every source it
     * tried. A later row contributes only the sources it replaced, so its own source can still be
     * retried after a transient failure.
     */
    private fun oversizedSurpriseSources(identity: SurprisePickIdentity): Set<String> =
        downloads().filter { item ->
            item.surprisePick && (
                identity.matchesId(item.parentMetaType, item.parentMetaId) ||
                    identity.matchesId(null, item.videoId)
                )
        }.flatMap { item ->
            if (item.rejectedAsTooLarge) {
                item.triedSources + item.sourceIdentityKeys
            } else {
                item.triedSources.filterNot { it in item.sourceIdentityKeys }
            }
        }.toSet()

    private fun isAlreadyInDownloads(
        identity: SurprisePickIdentity,
        items: List<DownloadItem>,
    ): Boolean = items.any { item ->
        if (item.status == DownloadStatus.Failed || item.isPlaceholder) return@any false
        identity.matchesId(item.parentMetaType, item.parentMetaId) ||
            identity.matchesId(null, item.videoId)
    }

    private fun mergeIdentity(base: SurprisePickIdentity, meta: MetaDetails): SurprisePickIdentity {
        val metaId = meta.id.trim()
        val imdb = base.imdbId
            ?: meta.imdbId?.trim()?.takeIf { it.isNotEmpty() }
            ?: metaId.takeIf { it.startsWith("tt", ignoreCase = true) }
        val tmdb = base.tmdbId ?: metaId.takeIf { it.startsWith("tmdb:", ignoreCase = true) }
            ?.substringAfter(':')?.toIntOrNull()
        return base.copy(
            imdbId = imdb,
            tmdbId = tmdb,
        )
    }

    private fun buildEpisodeAndWanted(
        candidate: SurpriseCandidate,
        meta: MetaDetails,
    ): Pair<SeasonBatchEpisode, WantedContent>? {
        val today = todayIsoDate()
        val now = nowEpochMs()
        if (candidate.identity.normalizedType == "movie") {
            val preview = com.nuvio.app.features.home.MetaPreview(
                id = meta.id,
                type = meta.type,
                name = meta.name,
                poster = meta.poster,
                banner = meta.background,
                logo = meta.logo,
                releaseInfo = meta.releaseInfo ?: candidate.releaseInfo,
                rawReleaseDate = candidate.releasedDate,
            )
            if (preview.isUnreleased(today, now)) return null
            val runtime = parseRuntimeMinutes(meta.runtime)?.takeIf { it > 0 } ?: candidate.runtimeMinutes
            val episode = SeasonBatchEpisode(
                videoId = meta.id,
                seasonNumber = MovieBatchSeasonNumber,
                episodeNumber = 1,
                title = null,
                thumbnail = null,
                runtimeMinutes = runtime,
                movie = SeasonBatchMovie(
                    metaId = meta.id,
                    metaType = meta.type,
                    title = meta.name.ifBlank { candidate.title },
                    logo = meta.logo ?: candidate.logo,
                    poster = meta.poster ?: candidate.poster,
                    background = meta.background ?: candidate.background,
                ),
            )
            val wanted = WantedContent(
                title = meta.name.ifBlank { candidate.title },
                year = extractTraktYear(meta.releaseInfo ?: candidate.releaseInfo ?: candidate.releasedDate),
            )
            return episode to wanted
        }

        val releasedEpisodes = meta.releasedBatchEpisodes(today)
            .filter { it.seasonNumber > 0 }
            .distinctBy { it.autoDownloadKey }
            .sortedWith(compareBy({ it.seasonNumber }, { it.episodeNumber }))
        val firstUnwatched = releasedEpisodes.firstOrNull { ep ->
            !isEpisodeWatched(candidate.identity, ep)
        } ?: return null
        val wanted = meta.wantedContent(firstUnwatched.seasonNumber, firstUnwatched.episodeNumber)
        return firstUnwatched to wanted
    }

    private fun resumeStoppedDownloads(profileId: Int) {
        val currentPickIds = store.currentPicks(profileId).mapNotNullTo(mutableSetOf()) { it.downloadId }
        downloads()
            .filter {
                (it.surprisePick || it.id in currentPickIds) &&
                    it.status == DownloadStatus.Paused &&
                    it.autoDownloadStop != null &&
                    !it.pausedByFolder &&
                    !it.pausedByConnection &&
                    !it.pausedByFreeSpace
            }
            .sortedWith(compareBy<DownloadItem> { it.createdAtEpochMs }.thenBy { it.id })
            .forEach { item ->
                val required = maxOf(item.totalBytes ?: item.waitingSizeBytes ?: item.expectedSizeBytes ?: 0L, item.downloadedBytes)
                when (item.autoDownloadStop) {
                    AutoDownloadStop.TotalStorageLimit -> if (wouldExceedTotalLimit(required, exceptDownloadId = item.id)) return@forEach
                    AutoDownloadStop.StorageLimit -> if (wouldExceedAutoLimit(required, exceptDownloadId = item.id)) return@forEach
                    AutoDownloadStop.LowDiskSpace -> if (isDestinationBelowFreeFloor(item.parentMetaId, item.isEpisode, (required - item.downloadedBytes).coerceAtLeast(0L))) return@forEach
                    null -> return@forEach
                }
                resumeDownload(item.id)
            }
    }

    private fun isStorageLimitReached(): Boolean {
        val autoLimit = autoStorageLimitBytes()
        if (autoLimit != null && autoDownloadBytes() >= autoLimit) return true
        val totalLimit = totalStorageLimitBytes()
        if (totalLimit != null && allDownloadBytes() >= totalLimit) return true
        return false
    }

    private fun wouldExceedStorageLimit(bytes: Long): Boolean =
        wouldExceedAutoLimit(bytes) || wouldExceedTotalLimit(bytes)

    private fun wouldExceedAutoLimit(bytes: Long, exceptDownloadId: String? = null): Boolean {
        val limit = autoStorageLimitBytes() ?: return false
        val used = if (exceptDownloadId == null) autoDownloadBytes() else {
            val item = downloads().firstOrNull { it.id == exceptDownloadId }
            (autoDownloadBytes() - (item?.downloadedBytes ?: 0L)).coerceAtLeast(0L)
        }
        return used >= limit || used + bytes > limit
    }

    private fun wouldExceedTotalLimit(bytes: Long, exceptDownloadId: String? = null): Boolean {
        val limit = totalStorageLimitBytes() ?: return false
        val used = if (exceptDownloadId == null) allDownloadBytes() else {
            val item = downloads().firstOrNull { it.id == exceptDownloadId }
            (allDownloadBytes() - (item?.downloadedBytes ?: 0L)).coerceAtLeast(0L)
        }
        return used >= limit || used + bytes > limit
    }

    private fun isDestinationBelowFreeFloor(
        parentMetaId: String,
        isEpisode: Boolean,
        requiredBytes: Long,
    ): Boolean {
        val free = destinationFreeBytes(parentMetaId, isEpisode) ?: return false
        val floor = maxOf(minFreeBytes, userFreeSpaceFloorBytes().coerceAtLeast(0L))
        if (floor <= 0L) return false
        return free - requiredBytes.coerceAtLeast(0L) < floor
    }

    private fun isWaitingRetry(pickKey: String, now: Long): Boolean =
        synchronized(lock) { (retriesByKey[pickKey]?.notBeforeEpochMs ?: 0L) > now }

    private fun recordRetry(pickKey: String, now: Long) {
        synchronized(lock) {
            val attempts = (retriesByKey[pickKey]?.attempts ?: 0) + 1
            retriesByKey[pickKey] = RetryState(attempts, now + autoDownloadRetryDelayMs(attempts))
        }
    }

    private fun clearRetry(pickKey: String) {
        synchronized(lock) { retriesByKey.remove(pickKey) }
    }

    private class RetryState(val attempts: Int, val notBeforeEpochMs: Long)

    companion object {
        const val MaxSourcesPerPick = 5
        const val DefaultMovieRuntimeMinutes = 120
        const val DefaultFullCheckIntervalMs = 6L * 60 * 60 * 1000
    }
}

private fun TraktRecommendationItem.toSurpriseCandidate(): SurpriseCandidate {
    val detail = favoritedBy.firstOrNull()?.let { it }
        ?: genres.take(2).takeIf { it.isNotEmpty() }?.joinToString(", ")
    return SurpriseCandidate(
        identity = SurprisePickIdentity(
            contentType = contentType,
            contentId = contentId,
            imdbId = ids.imdb,
            tmdbId = ids.tmdb,
            traktId = ids.trakt,
            slug = ids.slug,
        ),
        title = title,
        poster = poster,
        background = banner,
        logo = logo,
        releaseInfo = year?.toString() ?: released?.take(4),
        releasedDate = released,
        runtimeMinutes = runtimeMinutes,
        reason = SurprisePickReason(
            source = SurprisePickSource.TraktRecommendations,
            detail = detail,
        ),
    )
}

internal fun traktHideRetryDelayMs(attempts: Int): Long = when (attempts) {
    1 -> 5L * 60 * 1000
    2 -> 15L * 60 * 1000
    3 -> 60L * 60 * 1000
    else -> 6L * 60 * 60 * 1000
}
