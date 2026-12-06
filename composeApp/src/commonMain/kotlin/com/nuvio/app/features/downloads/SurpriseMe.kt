package com.nuvio.app.features.downloads

import com.nuvio.app.core.build.AppFeaturePolicy
import com.nuvio.app.core.network.NetworkStatusRepository
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.parseRuntimeMinutes
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.WantedContent
import com.nuvio.app.features.library.LibraryRepository
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tracking.TrackingLibraryTabKind
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingProviderRegistry
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktConnectionMode
import com.nuvio.app.features.trakt.TraktRecommendationsRepository
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.CurrentDateProvider
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.isDesktop
import kotlinx.atomicfu.atomic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.downloads_surprise_skipped_toast
import nuvio.composeapp.generated.resources.downloads_undo
import org.jetbrains.compose.resources.getString

internal object SurpriseMe : SurpriseMeController {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val started = atomic(false)

    private val store = SurpriseMeStore(PlatformSurpriseMePayloads) { ProfileRepository.activeProfileId }

    private val engine = SurpriseMeEngine(
        store = store,
        isTraktConnected = ::isTraktConnectedForProfile,
        loadTraktRecommendations = { profileId ->
            TraktRecommendationsRepository.fetchRecommendations(profileId = profileId)
        },
        loadFallbackCandidates = { loadLibraryAndWatchlistCandidates() },
        loadDetails = { type, id ->
            MetaDetailsRepository.fetch(type, id, cacheResult = false, useCached = false)
        },
        todayIsoDate = { CurrentDateProvider.todayIsoDate() },
        nowEpochMs = { DownloadsClock.nowEpochMs() },
        downloads = { DownloadsRepository.uiState.value.items },
        seasonDefaults = ::surpriseSeasonDefaults,
        fetchStreams = ::fetchSurpriseStreams,
        prepareStream = SeasonBatchDownloads::prepareStream,
        enqueuePick = ::enqueueSurpriseFromProfile,
        hideOnTrakt = { profileId, contentType, pathId ->
            TraktRecommendationsRepository.hideRecommendation(profileId, contentType, pathId)
        },
        scheduleSkipRemoval = { profileId, item, holdMs, preserveKeep, afterCancelEpoch, keptAtDecision ->
            AutoDownloads.scheduleSurpriseSkipRemoval(
                profileId,
                item,
                holdMs,
                preserveKeep,
                afterCancelEpoch,
                keptAtDecision,
            )
        },
        cancelSkipRemoval = { profileId, downloadId ->
            AutoDownloads.cancelSurpriseSkipRemoval(profileId, downloadId)
        },
        runDueRemovals = { profileId ->
            AutoDownloads.runDueRemovalsNow(profileId)
        },
        deleteScheduledNow = { profileId, downloadId ->
            AutoDownloads.deleteScheduledNow(profileId, downloadId)
        },
        pauseDownload = DownloadsRepository::pauseDownload,
        resumeDownload = DownloadsRepository::resumeDownload,
        deleteIncompleteDownload = { downloadId, stillWanted ->
            DownloadsRepository.deleteDownload(
                downloadId,
                stillWanted,
                restoreFileIfUnwanted = true,
            )
        },
        hasAutoDownloadRule = { type, id ->
            val key = autoDownloadRuleKey(type, id)
            AutoDownloads.rules.value.any { it.key == key }
        },
        isTitleWatched = ::isTitleWatchedForSurprise,
        isTitleStarted = ::isTitleStartedForSurprise,
        isEpisodeWatched = ::isEpisodeWatchedForSurprise,
        isDownloadFinished = { item ->
            WatchProgressRepository.ensureLoaded()
            WatchedRepository.ensureLoaded()
            item.watchStatus(WatchProgressRepository.uiState.value).isWatched
        },
        autoStorageLimitBytes = AutoDownloads::storageLimitBytes,
        totalStorageLimitBytes = AutoDownloads::totalStorageLimitBytes,
        autoDownloadBytes = { DownloadsRepository.autoDownloadBytes() },
        allDownloadBytes = { DownloadsRepository.allDownloadBytes() },
        minFreeBytes = SavedAutoDownloadLimits.MinFreeBytes,
        userFreeSpaceFloorBytes = { FreeSpaceFloors.hold.floorBytes ?: 0L },
        destinationFreeBytes = { parentMetaId, isEpisode ->
            val (locationId, free) = DownloadsRepository.surpriseDestination(parentMetaId, isEpisode)
            free ?: FreeSpaceFloors.hold.state.value.locationFreeBytes[normalizeFloorLocationId(locationId)]
        },
        connectionHoldReason = { LimitedConnections.hold.holdReasonFor(automatic = true) },
        keepDownload = { profileId, downloadId ->
            AutoDownloads.rememberKeep(profileId, downloadId)
        },
        isDownloadKept = { profileId, downloadId ->
            AutoDownloads.isDownloadKept(profileId, downloadId)
        },
        currentCancelEpoch = { AutoDownloads.removalCancelEpoch() },
        wasRemovalCancelledAfter = { profileId, downloadId, afterEpoch ->
            AutoDownloads.wasRemovalCancelledAfter(profileId, downloadId, afterEpoch)
        },
    )

    val isAvailable: Boolean get() = isDesktop && AppFeaturePolicy.downloadsEnabled

    override val enabled: StateFlow<Boolean> get() = store.enabled
    override val targetCount: StateFlow<Int> get() = store.targetCount
    override val picks: StateFlow<List<SurprisePick>> get() = store.picks
    override val status: StateFlow<SurpriseMeStatus> get() = engine.status
    override val autoDownloadOffer: StateFlow<SurpriseSeriesAutoDownloadOffer?> get() = store.autoDownloadOffer

    fun start() {
        if (!isAvailable || !started.compareAndSet(expect = false, update = true)) return
        AutoDownloads.onSurpriseSkipCommitted = { profileId, item ->
            onSkipRemovalCommitted(profileId, item)
        }
        scope.launch {
            delay(StartupDelayMs)
            while (true) {
                runCatching {
                    val profile = store.profileId()
                    engine.processDueSkips(profile)
                    if (engine.isFullCheckDue()) {
                        checkSafely()
                    }
                }
                delay(PollIntervalMs)
            }
        }
        scope.launch {
            NetworkStatusRepository.uiState
                .map { it.condition }
                .internetReturns()
                .collect {
                    runCatching { engine.flushPendingTraktHides(store.profileId()) }
                    checkSafely(ignoreWaiting = true)
                }
        }
        scope.launch {
            LimitedConnections.hold.state
                .map { it.holdReasonFor(automatic = true) == null }
                .distinctUntilChanged()
                .collect { canRun ->
                    if (canRun && store.isEnabled(store.profileId())) {
                        checkSafely(ignoreWaiting = true)
                    }
                }
        }
    }

    fun onProfileChanged() {
        if (!started.value) return
        scope.launch {
            runCatching {
                val profileId = store.profileId()
                engine.useProfile(profileId)
                engine.processDueSkips(profileId)
            }
        }
    }

    override fun setEnabled(profileId: Int, enabled: Boolean) {
        if (!isAvailable) return
        scope.launch {
            if (store.setEnabled(profileId, enabled) && enabled) {
                checkSafely(ignoreWaiting = true)
            }
        }
    }

    override fun setTargetCount(profileId: Int, count: Int) {
        if (!isAvailable) return
        scope.launch {
            if (store.setTargetCount(profileId, count) && store.isEnabled(profileId)) {
                checkSafely(ignoreWaiting = true)
            }
        }
    }

    override fun checkNow() {
        if (!isAvailable) return
        scope.launch { checkSafely(ignoreWaiting = true) }
    }

    override fun watchPick(profileId: Int, pickKey: String) {
        if (!isAvailable) return
        scope.launch {
            runCatching { engine.watchPick(profileId, pickKey) }
        }
    }

    override fun skipPick(profileId: Int, pickKey: String) {
        if (!isAvailable) return
        scope.launch {
            val pending = runCatching { engine.skipPick(profileId, pickKey) }.getOrNull() ?: return@launch
            NuvioToastController.show(
                message = getString(Res.string.downloads_surprise_skipped_toast, pending.title),
                durationMillis = SkipToastDurationMs,
                actionLabel = getString(Res.string.downloads_undo),
                onAction = { undoSkip(profileId, pickKey) },
            )
            val delayMs = ((pending.skipDueAtEpochMs ?: 0L) - DownloadsClock.nowEpochMs()).coerceAtLeast(0L) + 100L
            delay(delayMs)
            runCatching { engine.processDueSkips(profileId) }
            if (store.isEnabled(profileId)) {
                checkSafely()
            }
        }
    }

    override fun undoSkip(profileId: Int, pickKey: String) {
        if (!isAvailable) return
        scope.launch {
            runCatching { engine.undoSkip(profileId, pickKey) }
        }
    }

    override fun deleteSkippedNow(profileId: Int, pickKey: String) {
        if (!isAvailable) return
        scope.launch {
            val removed = runCatching { engine.deleteSkippedNow(profileId, pickKey) }.getOrDefault(false)
            if (removed && store.isEnabled(profileId)) {
                checkSafely()
            }
        }
    }

    override fun dismissAutoDownloadOffer(profileId: Int) {
        scope.launch {
            runCatching { store.setAutoDownloadOffer(profileId, null) }
        }
    }

    fun keepDownloadedFile(profileId: Int, downloadId: String) {
        runCatching { engine.keepDownloadedFile(profileId, downloadId) }
    }

    fun onDownloadKept(profileId: Int, downloadId: String) {
        runCatching { engine.onDownloadKept(profileId, downloadId) }
    }

    fun onLocalFileOpened(localFileUri: String) {
        if (!started.value) return
        val item = DownloadsRepository.findCompletedDownloadByLocalFile(localFileUri) ?: return
        if (!item.surprisePick) return
        val profileId = ProfileRepository.activeProfileId
        scope.launch {
            runCatching { engine.onLocalFileOpened(profileId, item.id) }
        }
    }

    fun onLocalPlaybackCompleted(profileId: Int, item: DownloadItem) {
        if (!started.value || !item.surprisePick) return
        scope.launch {
            runCatching { engine.onLocalPlaybackCompleted(profileId, item) }
            delay(PlaybackRefillDelayMs)
            if (store.isEnabled(profileId)) {
                checkSafely()
            }
        }
    }

    fun onDeletedByUser(item: DownloadItem) {
        if (!item.surprisePick) return
        val profileId = ProfileRepository.activeProfileId
        runCatching { engine.onDeletedByUser(profileId, item) }
    }

    fun onSkipRestoredFromTrash(profileId: Int, item: DownloadItem?) {
        if (item == null || !item.surprisePick) return
        runCatching { engine.onSkipRestoredFromTrash(profileId, item) }
    }

    private fun onSkipRemovalCommitted(profileId: Int, item: DownloadItem) {
        engine.commitSkipFromRemoval(profileId, item)
        scope.launch {
            runCatching { engine.flushPendingTraktHides(profileId) }
            if (store.isEnabled(profileId)) {
                checkSafely()
            }
        }
    }

    private suspend fun checkSafely(ignoreWaiting: Boolean = false) {
        try {
            engine.runCheck(ignoreWaiting = ignoreWaiting)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Throwable) {
        }
    }

    private fun isTraktConnectedForProfile(profileId: Int): Boolean {
        TraktAuthRepository.ensureLoaded(profileId)
        return TraktAuthRepository.snapshot(profileId).mode == TraktConnectionMode.CONNECTED
    }

    private fun loadLibraryAndWatchlistCandidates(): List<SurpriseCandidate> {
        LibraryRepository.ensureLoaded()
        val collected = mutableListOf<SurpriseCandidate>()
        TrackingProviderRegistry.connectedLibraryProviders()
            .filter { it.providerId != TrackingProviderId.TRAKT }
            .forEach { provider ->
                val snapshot = provider.snapshot()
                val watchlistKeys = snapshot.tabs
                    .filter { it.kind == TrackingLibraryTabKind.WATCHLIST }
                    .mapTo(mutableSetOf()) { it.key }
                snapshot.items.forEach { item ->
                    val source = if (item.listKeys.any { it in watchlistKeys }) {
                        SurprisePickSource.Watchlist
                    } else {
                        SurprisePickSource.Library
                    }
                    collected += item.toSurpriseCandidate(source)
                }
            }
        LibraryRepository.uiState.value.items.forEach { item ->
            collected += item.toSurpriseCandidate(SurprisePickSource.Library)
        }
        val deduplicated = mutableListOf<SurpriseCandidate>()
        for (candidate in collected) {
            val existingIndex = deduplicated.indexOfFirst { it.identity.matches(candidate.identity) }
            if (existingIndex < 0) {
                deduplicated += candidate
            } else if (
                deduplicated[existingIndex].reason.source != SurprisePickSource.Watchlist &&
                candidate.reason.source == SurprisePickSource.Watchlist
            ) {
                deduplicated[existingIndex] = candidate
            }
        }
        // Prefer watchlist items ahead of general library items.
        return deduplicated.sortedBy { if (it.reason.source == SurprisePickSource.Watchlist) 0 else 1 }
    }

    private fun com.nuvio.app.features.library.LibraryItem.toSurpriseCandidate(
        source: SurprisePickSource,
    ): SurpriseCandidate = SurpriseCandidate(
        identity = SurprisePickIdentity(
            contentType = type,
            contentId = id,
            imdbId = imdbId ?: id.takeIf { it.startsWith("tt", ignoreCase = true) },
            tmdbId = tmdbId,
            traktId = traktId,
        ),
        title = name,
        poster = poster,
        background = banner,
        logo = logo,
        releaseInfo = releaseInfo,
        reason = SurprisePickReason(source = source),
    )

    private fun isTitleWatchedForSurprise(identity: SurprisePickIdentity): Boolean {
        WatchedRepository.ensureLoaded()
        WatchProgressRepository.ensureLoaded()
        val ids = identity.allCandidateIds()
        if (identity.normalizedType == "movie") {
            return ids.any { id ->
                WatchedRepository.isWatched(id, "movie") ||
                    WatchProgressRepository.progressForVideo(videoId = id, parentMetaId = id)?.isEffectivelyCompleted == true
            }
        }
        return ids.any { id ->
            WatchedRepository.isFullyWatchedSeries(id, "series") ||
                WatchedRepository.isWatched(id, "series")
        }
    }

    private fun isTitleStartedForSurprise(identity: SurprisePickIdentity): Boolean {
        if (isTitleWatchedForSurprise(identity)) return true
        val progressEntries = WatchProgressRepository.uiState.value.entries
        if (progressEntries.any { entry ->
                (entry.lastPositionMs > 0L || (entry.progressPercent ?: 0f) > 0f || entry.isEffectivelyCompleted) &&
                    (identity.matchesId(entry.parentMetaType, entry.parentMetaId) || identity.matchesId(null, entry.videoId))
            }
        ) {
            return true
        }
        val watchedItems = WatchedRepository.uiState.value.items
        return watchedItems.any { watched ->
            identity.matchesId(watched.type, watched.id)
        }
    }

    private fun isEpisodeWatchedForSurprise(
        identity: SurprisePickIdentity,
        episode: SeasonBatchEpisode,
    ): Boolean {
        WatchedRepository.ensureLoaded()
        WatchProgressRepository.ensureLoaded()
        return identity.allCandidateIds().any { id ->
            WatchedRepository.isWatched(id, "series", episode.seasonNumber, episode.episodeNumber) ||
                WatchProgressRepository.isEpisodeLocallyFinished(id, episode.seasonNumber, episode.episodeNumber) ||
                WatchProgressRepository.progressForVideo(
                    videoId = episode.videoId,
                    parentMetaId = id,
                    seasonNumber = episode.seasonNumber,
                    episodeNumber = episode.episodeNumber,
                )?.isEffectivelyCompleted == true
        }
    }

    private const val StartupDelayMs = 60_000L
    private const val PollIntervalMs = 10L * 60 * 1000
    private const val SkipToastDurationMs = 10_000L
    private const val PlaybackRefillDelayMs = 5_000L
}

/** The automatic-download profile, including a separate one. Older saved choices stay that profile until one is set. */
internal fun surpriseSeasonDefaults(profileId: Int): SeasonDownloadDefaults =
    DownloadProfilesRepository.choices(profileId, DownloadKind.Automatic)

/**
 * The running time Surprise me already uses for its size estimate. The oversize guard has to use the
 * same figure, or a bitrate limit would judge a different film from the one the estimate allowed.
 */
internal fun surpriseRuntimeMinutes(episode: SeasonBatchEpisode, metaRuntime: String?): Int =
    episode.runtimeMinutes?.takeIf { it > 0 }
        ?: parseRuntimeMinutes(metaRuntime)?.takeIf { it > 0 }
        ?: if (episode.movie != null) SurpriseMeEngine.DefaultMovieRuntimeMinutes else DefaultTripEpisodeRuntimeMinutes

/** Ranks with the automatic profile's size range. A legacy choice with no range keeps its old order. */
internal suspend fun fetchSurpriseStreams(
    episode: SeasonBatchEpisode,
    defaults: SeasonDownloadDefaults,
    wanted: WantedContent,
): List<StreamItem> = SeasonBatchDownloads.fetchStreamsForEpisode(
    episode = episode,
    quality = defaults.quality,
    maxBitrateMbps = defaults.maxBitrateMbps,
    audioLanguage = defaults.audioLanguage,
    wanted = wanted,
    sizePreference = defaults.sizePreference,
)

/** Queues one surprise source with the same oversize guard an automatic download uses. */
internal fun enqueueSurpriseFromProfile(
    profileId: Int,
    candidate: SurpriseCandidate,
    meta: MetaDetails,
    episode: SeasonBatchEpisode,
    stream: StreamItem,
): String? {
    val movie = episode.movie
    val choices = surpriseSeasonDefaults(profileId)
    return DownloadsRepository.enqueueSurprisePick(
        contentType = movie?.metaType ?: meta.type,
        videoId = episode.videoId,
        parentMetaId = movie?.metaId ?: meta.id,
        parentMetaType = movie?.metaType ?: meta.type,
        title = movie?.title ?: meta.name.ifBlank { candidate.title },
        logo = movie?.logo ?: meta.logo ?: candidate.logo,
        poster = movie?.poster ?: meta.poster ?: candidate.poster,
        background = movie?.background ?: meta.background ?: candidate.background,
        seasonNumber = episode.seasonNumber.takeIf { movie == null },
        episodeNumber = episode.episodeNumber.takeIf { movie == null },
        episodeTitle = episode.title,
        episodeThumbnail = episode.thumbnail,
        stream = stream,
        profileId = profileId,
        stopIfFarTooLarge = true,
        maxBitrateMbps = choices.maxBitrateMbps,
        knownRuntimeMinutes = surpriseRuntimeMinutes(episode, meta.runtime),
    )
}
