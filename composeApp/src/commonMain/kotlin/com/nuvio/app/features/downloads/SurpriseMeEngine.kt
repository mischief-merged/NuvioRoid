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
    private val scheduleSkipRemoval: (profileId: Int, item: DownloadItem, holdMs: Long) -> Boolean,
    private val cancelSkipRemoval: (profileId: Int, downloadId: String) -> Boolean,
    private val runDueRemovals: (profileId: Int) -> Map<String, AutoDownloadRemovalOutcome>,
    private val deleteScheduledNow: (profileId: Int, downloadId: String) -> AutoDownloadRemovalOutcome?,
    private val pauseDownload: (downloadId: String) -> Unit = {},
    private val resumeDownload: (downloadId: String) -> Unit = {},
    private val deleteIncompleteDownload: (downloadId: String) -> DownloadDeleteResult = { DownloadDeleteResult.Gone },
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
    private val isPublicHost: (String) -> Boolean = String::hasPublicDownloadHost,
    private val skipHoldMs: Long = DeleteAfterWatching.DefaultSkipHoldMs,
    private val fullCheckIntervalMs: Long = DefaultFullCheckIntervalMs,
) {
    private val checkMutex = Mutex()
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
        checkMutex.withLock {
            val profileId = store.profileId()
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

                for (stream in rankedStreams.take(MaxSourcesPerPick)) {
                    if (store.profileId() != profileId || !store.isEnabled(profileId)) return
                    if (connectionHoldReason() != null) {
                        hitConnectionHold = true
                        break
                    }
                    val prepared = try {
                        prepareStream(stream, episode)
                    } catch (error: CancellationException) {
                        throw error
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val directUrl = prepared.playableDirectUrl?.trim()?.takeIf { it.isNotBlank() } ?: continue
                    if (!directUrl.isSupportedDownloadUrl() || !isPublicHost(directUrl)) continue

                    val runtime = episode.runtimeMinutes
                        ?: parseRuntimeMinutes(meta.runtime)?.takeIf { it > 0 }
                        ?: if (episode.movie != null) DefaultMovieRuntimeMinutes else DefaultTripEpisodeRuntimeMinutes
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

                    val downloadId = enqueuePick(profileId, enrichedCandidate, meta, episode, prepared)
                    if (downloadId != null) {
                        queuedDownloadId = downloadId
                        break
                    }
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
    }

    fun watchPick(profileId: Int, pickKey: String): DownloadItem? {
        val pick = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return null
        if (pick.status == SurprisePickStatus.PendingSkip) {
            undoSkip(profileId, pickKey)
        }
        store.markKept(profileId, pickKey)
        val downloadId = pick.downloadId ?: return null
        return downloads().firstOrNull { it.id == downloadId }
    }

    fun onLocalFileOpened(profileId: Int, downloadId: String) {
        val pick = store.currentPicks(profileId).firstOrNull { it.downloadId == downloadId } ?: return
        if (pick.status == SurprisePickStatus.PendingSkip) {
            undoSkip(profileId, pick.pickKey)
        }
        store.markKept(profileId, pick.pickKey)
    }

    fun skipPick(profileId: Int, pickKey: String): SurprisePick? {
        val now = nowEpochMs()
        val dueAt = now + skipHoldMs
        val pending = store.markPendingSkip(profileId, pickKey, dueAtEpochMs = dueAt, nowEpochMs = now) ?: return null
        val item = pending.downloadId?.let { id -> downloads().firstOrNull { it.id == id } }
        if (item != null && item.status == DownloadStatus.Completed && !item.isPlaceholder) {
            scheduleSkipRemoval(profileId, item, skipHoldMs)
        } else if (item != null && item.status == DownloadStatus.Downloading) {
            pauseDownload(item.id)
        }
        return pending
    }

    fun undoSkip(profileId: Int, pickKey: String): Boolean {
        val existing = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return false
        val downloadId = existing.downloadId
        val restored = store.undoPendingSkip(profileId, pickKey) ?: return false
        if (downloadId != null) {
            cancelSkipRemoval(profileId, downloadId)
            val item = downloads().firstOrNull { it.id == downloadId }
            if (item != null && item.status == DownloadStatus.Paused && !item.pausedByConnection && !item.pausedByFreeSpace && item.autoDownloadStop == null) {
                resumeDownload(downloadId)
            }
        }
        return restored.status != SurprisePickStatus.PendingSkip
    }

    suspend fun deleteSkippedNow(profileId: Int, pickKey: String): Boolean {
        val current = store.currentPicks(profileId).firstOrNull { it.pickKey == pickKey } ?: return false
        if (current.status != SurprisePickStatus.PendingSkip) {
            skipPick(profileId, pickKey)
        }
        val item = current.downloadId?.let { id -> downloads().firstOrNull { it.id == id } }
        if (item != null && item.status == DownloadStatus.Completed && !item.isPlaceholder) {
            var outcome = deleteScheduledNow(profileId, item.id)
            if (outcome == null) {
                scheduleSkipRemoval(profileId, item, 0L)
                outcome = deleteScheduledNow(profileId, item.id)
            }
            flushPendingTraktHides(profileId)
            return outcome == AutoDownloadRemovalOutcome.Removed
        }
        if (item != null) {
            val result = deleteIncompleteDownload(item.id)
            if (result != DownloadDeleteResult.Removed && result != DownloadDeleteResult.Gone) return false
        }
        val now = nowEpochMs()
        store.commitSkip(
            profileId = profileId,
            pickKey = current.pickKey,
            identity = current.identity,
            title = current.title,
            nowEpochMs = now,
            queueTraktHide = isTraktConnected(profileId),
        )
        flushPendingTraktHides(profileId)
        return true
    }

    suspend fun processDueSkips(profileId: Int = store.profileId()) {
        checkMutex.withLock {
            processDueSkipsLocked(profileId)
        }
    }

    private suspend fun processDueSkipsLocked(profileId: Int) {
        runDueRemovals(profileId)
        val now = nowEpochMs()
        val duePicks = store.currentPicks(profileId).filter {
            it.status == SurprisePickStatus.PendingSkip && (it.skipDueAtEpochMs ?: 0L) <= now
        }
        for (pick in duePicks) {
            val item = pick.downloadId?.let { id -> downloads().firstOrNull { it.id == id } }
            if (item != null && item.status == DownloadStatus.Completed && !item.isPlaceholder) {
                // Ensure a scheduled removal exists (e.g. if download finished during the short delay).
                scheduleSkipRemoval(profileId, item, 0L)
                runDueRemovals(profileId)
                continue
            }
            if (item != null) {
                val result = deleteIncompleteDownload(item.id)
                if (result != DownloadDeleteResult.Removed && result != DownloadDeleteResult.Gone) continue
            }
            store.commitSkip(
                profileId = profileId,
                pickKey = pick.pickKey,
                identity = pick.identity,
                title = pick.title,
                nowEpochMs = now,
                queueTraktHide = isTraktConnected(profileId),
            )
        }
        flushPendingTraktHides(profileId)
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
                recordRetry(pick.pickKey, now)
                store.removePick(profileId, pick.pickKey)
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
