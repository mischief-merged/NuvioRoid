package com.nuvio.app.features.player

import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.addons.AddonRepository
import com.nuvio.app.features.addons.enabledAddons
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DirectDebridPlayableResult
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.debrid.toastMessage
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.downloads.DownloadItem
import com.nuvio.app.features.downloads.DownloadsRepository
import com.nuvio.app.features.player.skip.NextEpisodeInfo
import com.nuvio.app.features.player.skip.PlayerNextEpisodeRules
import com.nuvio.app.features.streams.StreamAutoPlayMode
import com.nuvio.app.features.streams.StreamAutoPlayPolicy
import com.nuvio.app.features.streams.StreamAutoPlaySelector
import com.nuvio.app.features.streams.StreamAutoPlaySource
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.usenet.UsenetPlayback
import com.nuvio.app.features.watching.domain.isShortPlaceholderDuration
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal fun PlayerScreenRuntime.isAtNextEpisodeThreshold(): Boolean {
    if (playbackSnapshotKey != activePlaybackKey || playbackSnapshot.isLoading ||
        !initialSeekApplied || isScrubbingTimeline || errorMessage != null ||
        isShortPlaceholderDuration(playbackSnapshot.durationMs)
    ) return false
    // Preload: trigger source fetch before the button appears
    if (playerSettingsUiState.preloadNextEpisodeSources && !nextEpisodePreloadTriggered && nextEpisodeInfo != null && !isNetworkOffline()) {
        val preloadLeadMs = maxOf(playerSettingsUiState.streamAutoPlayTimeoutSeconds.toLong() * 1_000L, 10_000L)
            .coerceAtMost(30_000L)
        val shouldPreloadByCard = PlayerNextEpisodeRules.shouldShowNextEpisodeCard(
            positionMs = playbackSnapshot.positionMs + preloadLeadMs,
            durationMs = playbackSnapshot.durationMs,
            skipIntervals = skipIntervals,
            thresholdMode = playerSettingsUiState.nextEpisodeThresholdMode,
            thresholdPercent = playerSettingsUiState.nextEpisodeThresholdPercent,
            thresholdMinutesBeforeEnd = playerSettingsUiState.nextEpisodeThresholdMinutesBeforeEnd,
        )
        val shouldPreloadByEnd = playbackSnapshot.durationMs > 0L &&
            (playbackSnapshot.durationMs - playbackSnapshot.positionMs) <= preloadLeadMs
        val postCreditsSkipStartMs = PlayerNextEpisodeRules.postCreditsSkipStartMs(
            skipIntervals = skipIntervals,
            durationMs = playbackSnapshot.durationMs,
        )
        val shouldPreloadByPostCreditsSkip = postCreditsSkipStartMs != null &&
            playbackSnapshot.positionMs + preloadLeadMs >= postCreditsSkipStartMs
        if (shouldPreloadByCard || shouldPreloadByEnd || shouldPreloadByPostCreditsSkip) {
            preloadNextEpisodeSources()
        }
    }
    return playbackSnapshot.isEnded || PlayerNextEpisodeRules.shouldShowNextEpisodeCard(
        positionMs = playbackSnapshot.positionMs,
        durationMs = playbackSnapshot.durationMs,
        skipIntervals = skipIntervals,
        thresholdMode = playerSettingsUiState.nextEpisodeThresholdMode,
        thresholdPercent = playerSettingsUiState.nextEpisodeThresholdPercent,
        thresholdMinutesBeforeEnd = playerSettingsUiState.nextEpisodeThresholdMinutesBeforeEnd,
    )
}

internal fun PlayerScreenRuntime.cancelNextEpisodeAutoPlay() {
    val (autoPlay, pending) = synchronized(episodeSwitchLock) {
        val autoPlay = nextEpisodeAutoPlayJob
        val pending = downloadedEpisodeSwitch
        nextEpisodeAutoPlayJob = null
        downloadedEpisodeSwitch = null
        nextEpisodeAutoPlayAutomatic = false
        nextEpisodeAutoPlaySearching = false
        nextEpisodeAutoPlaySourceName = null
        nextEpisodeAutoPlayCountdown = null
        nextEpisodeAutoPlayTarget = null
        autoPlay to pending
    }
    autoPlay?.cancel()
    if (pending != null && pending.job !== autoPlay) pending.job.cancel()
}

internal fun CoroutineScope.launchPlayerNextEpisodeAutoPlay(
    previousJob: Job?,
    nextEpisodeInfo: NextEpisodeInfo?,
    allEpisodes: List<MetaVideo>,
    parentMetaId: String,
    parentMetaType: String,
    contentType: String?,
    settings: PlayerSettingsUiState,
    currentStreamBingeGroup: String?,
    onDownloadedEpisodeSelected: (DownloadItem, MetaVideo) -> Unit,
    /** The source auto-play picked, the episode, and the sources tried before the source. */
    onEpisodeStreamSelected: (StreamItem, MetaVideo, PlayerSourceFallbackTried) -> Unit,
    onManualSelectionRequired: (MetaVideo) -> Unit,
    onSearchingChanged: (Boolean) -> Unit,
    onSourceNameChanged: (String?) -> Unit,
    onCountdownChanged: (Int?) -> Unit,
    onNextEpisodeCardVisibleChanged: (Boolean) -> Unit,
    isOffline: () -> Boolean = ::isNetworkOffline,
    findDownloadedEpisode: (MetaVideo) -> DownloadItem? = { video ->
        DownloadsRepository.findCachedPlayableDownload(parentMetaId, video.season, video.episode, video.id)
    },
    verifyDownloadedEpisode: suspend (DownloadItem) -> Boolean = { item ->
        DownloadsRepository.verifyCompletedDownload(item.id)
    },
    onDownloadVerificationJob: (Job) -> Unit = {},
    onOfflineDownloadDeclined: () -> Unit = {},
): Job? {
    val nextVideoId = nextEpisodeInfo?.videoId ?: return null
    val nextVideo = allEpisodes.firstOrNull { video -> video.id == nextVideoId } ?: return null
    if (nextEpisodeInfo.hasAired != true) return null

    val hasDownload = findDownloadedEpisode(nextVideo) != null
    // Offline with nothing saved: there is no network search to start, and no file to check.
    if (!hasDownload && isOffline()) return null

    previousJob?.cancel()
    // A saved file is checked before it is chosen. Searching starts only once that file is ruled out.
    if (!hasDownload) {
        onSearchingChanged(true)
        onSourceNameChanged(null)
        onCountdownChanged(null)
    }

    val type = contentType ?: parentMetaType
    val shouldAutoSelectInManualMode =
        settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL &&
            (
                settings.streamAutoPlayNextEpisodeEnabled ||
                    settings.streamAutoPlayPreferBingeGroup
                )

    val bingeGroupOnlyManualMode = isNextEpisodeBingeGroupOnly(settings)

    val effectiveMode = if (shouldAutoSelectInManualMode) {
        StreamAutoPlayMode.FIRST_STREAM
    } else {
        settings.streamAutoPlayMode
    }
    val effectiveSource = if (shouldAutoSelectInManualMode) {
        StreamAutoPlaySource.ALL_SOURCES
    } else {
        settings.streamAutoPlaySource
    }
    val effectiveSelectedAddons = if (shouldAutoSelectInManualMode) {
        emptySet()
    } else {
        settings.streamAutoPlaySelectedAddons
    }
    val effectiveSelectedPlugins = if (shouldAutoSelectInManualMode) {
        emptySet()
    } else {
        settings.streamAutoPlaySelectedPlugins
    }
    val effectiveRegex = if (shouldAutoSelectInManualMode) {
        ""
    } else {
        settings.streamAutoPlayRegex
    }
    val preferredBingeGroup = if (settings.streamAutoPlayPreferBingeGroup) {
        currentStreamBingeGroup
    } else {
        null
    }

    val job = launch(start = CoroutineStart.LAZY) {
        if (hasDownload) {
            val verified = withContext(Dispatchers.IO) {
                val candidate = findDownloadedEpisode(nextVideo)
                if (candidate != null && verifyDownloadedEpisode(candidate)) candidate else null
            }
            if (verified != null) {
                onDownloadedEpisodeSelected(verified, nextVideo)
                return@launch
            }
            if (isOffline()) {
                if (isActive) onOfflineDownloadDeclined()
                return@launch
            }
            onSearchingChanged(true)
            onSourceNameChanged(null)
            onCountdownChanged(null)
        }

        // Connectivity may have dropped between the request and the actual search.
        if (isOffline()) {
            onSearchingChanged(false)
            return@launch
        }

        PlayerStreamsRepository.loadEpisodeStreams(
            type = type,
            parentMetaId = parentMetaId,
            videoId = nextVideo.id,
            season = nextVideo.season,
            episode = nextVideo.episode,
        )

        if (effectiveMode == StreamAutoPlayMode.MANUAL) {
            onSearchingChanged(false)
            onNextEpisodeCardVisibleChanged(false)
            onManualSelectionRequired(nextVideo)
            return@launch
        }

        val installedAddonNames = AddonRepository.uiState.value.addons
            .enabledAddons()
            .map { it.displayTitle }
            .toSet() + UsenetPlayback.autoPlayAddonNames()
        val debridSettings = DebridSettingsRepository.snapshot()

        val timeoutSeconds = settings.streamAutoPlayTimeoutSeconds
        var autoSelectTriggered = false
        var selectedStream: StreamItem? = null
        val autoSelectSettled = CompletableDeferred<Unit>()

        fun settleAutoSelect() {
            if (!autoSelectSettled.isCompleted) {
                autoSelectSettled.complete(Unit)
            }
        }

        fun selectStream(stream: StreamItem) {
            autoSelectTriggered = true
            selectedStream = stream
            settleAutoSelect()
        }

        fun finishWithoutSelection() {
            autoSelectTriggered = true
            settleAutoSelect()
        }

        val autoPlayPreferences = StreamAutoPlayPolicy.preferencesFor(effectiveMode)
        val autoPlayRuntimeMinutes = nextVideo.runtime
        val autoPlayWanted = if (effectiveMode == StreamAutoPlayMode.PREFERRED) {
            MetaDetailsRepository.wantedContentFor(parentMetaId, nextVideo.season, nextVideo.episode)
        } else {
            null
        }

        fun trySelectStream(streams: List<StreamItem>): StreamItem? =
            StreamAutoPlaySelector.selectAutoPlayStream(
                streams = streams,
                mode = effectiveMode,
                regexPattern = effectiveRegex,
                source = effectiveSource,
                installedAddonNames = installedAddonNames,
                selectedAddons = effectiveSelectedAddons,
                selectedPlugins = effectiveSelectedPlugins,
                preferredBingeGroup = preferredBingeGroup,
                preferBingeGroupInSelection = settings.streamAutoPlayPreferBingeGroup,
                bingeGroupOnly = bingeGroupOnlyManualMode,
                debridEnabled = debridSettings.canResolvePlayableLinks,
                activeResolverProviderId = debridSettings.activeResolverProviderId,
                preferences = autoPlayPreferences,
                runtimeMinutes = autoPlayRuntimeMinutes,
                wanted = autoPlayWanted,
            )

        fun tryBingeGroupOnly(streams: List<StreamItem>): StreamItem? {
            if (preferredBingeGroup == null || !settings.streamAutoPlayPreferBingeGroup) return null
            return StreamAutoPlaySelector.selectAutoPlayStream(
                streams = streams,
                mode = effectiveMode,
                regexPattern = effectiveRegex,
                source = effectiveSource,
                installedAddonNames = installedAddonNames,
                selectedAddons = effectiveSelectedAddons,
                selectedPlugins = effectiveSelectedPlugins,
                preferredBingeGroup = preferredBingeGroup,
                preferBingeGroupInSelection = true,
                bingeGroupOnly = true,
                debridEnabled = debridSettings.canResolvePlayableLinks,
                activeResolverProviderId = debridSettings.activeResolverProviderId,
            )
        }

        val selectionCoordinator = NextEpisodeStreamSelectionCoordinator(
            selectAfterDelay = ::trySelectStream,
            selectPreferred = ::tryBingeGroupOnly,
        )

        fun applySelectionDecision(decision: NextEpisodeStreamSelectionDecision) {
            if (autoSelectTriggered) return
            when (decision) {
                is NextEpisodeStreamSelectionDecision.Selected -> selectStream(decision.stream)
                NextEpisodeStreamSelectionDecision.ManualSelection -> finishWithoutSelection()
                NextEpisodeStreamSelectionDecision.Waiting -> Unit
            }
        }

        val innerJob = launch {
            PlayerStreamsRepository.episodeStreamsState.collectLatest { state ->
                applySelectionDecision(selectionCoordinator.onStreamsChanged(state))
            }
        }

        val timeoutMs = timeoutSeconds * 1_000L
        val isBoundedTimeout = timeoutSeconds in 1..30

        if (isBoundedTimeout) {
            withTimeoutOrNull(timeoutMs) { autoSelectSettled.await() }
        }
        applySelectionDecision(
            selectionCoordinator.onSelectionDelayElapsed(PlayerStreamsRepository.episodeStreamsState.value),
        )
        val completed = withTimeoutOrNull(NEXT_EPISODE_HARD_TIMEOUT_MS) { autoSelectSettled.await() }
        innerJob.cancel()
        if (completed == null && !autoSelectTriggered) {
            val allStreams = PlayerStreamsRepository.episodeStreamsState.value.groups.flatMap { it.streams }
            trySelectStream(allStreams)?.let(::selectStream) ?: finishWithoutSelection()
        }

        // A debrid result that cannot be played (expired, no longer cached, a failed resolve) moves
        // on to the next source auto selection would pick when falling back is on, the way the
        // stream screen does. Only the last failure is shown.
        val resolveRun = selectedStream?.let { stream ->
            resolveWithSourceFallback<StreamItem, DirectDebridPlayableResult>(
                first = stream,
                maxSources = if (settings.streamAutoPlayFallbackActive) settings.streamAutoPlayFallbackMaxSources else 0,
                resolve = { candidate ->
                    SubtitleStartupCoordinator.prefetchForStream(
                        StartupSubtitleRequest(
                            type = type,
                            videoId = nextVideo.id,
                            parentMetaId = parentMetaId,
                            settings = settings,
                            streamExternalSubtitles = candidate.externalSubtitles,
                            videoHash = candidate.behaviorHints.videoHash,
                            videoSizeBytes = candidate.behaviorHints.videoSize,
                            filename = candidate.behaviorHints.filename,
                        ),
                    )
                    when (
                        val result = DirectDebridPlaybackResolver.resolveToPlayableStream(
                            candidate,
                            nextVideo.season,
                            nextVideo.episode,
                        )
                    ) {
                        is DirectDebridPlayableResult.Success -> PlayerSourceResolveAttempt.Resolved(result.stream)
                        else -> PlayerSourceResolveAttempt.Failed(result)
                    }
                },
                nextCandidate = { failed, triedKeys ->
                    nextEpisodeFallbackCandidate(
                        streams = PlayerStreamsRepository.episodeStreamsState.value.groups.flatMap { it.streams },
                        settings = settings,
                        triedKeys = triedKeys,
                        failedAddonId = failed.addonId,
                        failedInfoHash = failed.p2pInfoHash,
                        preferredBingeGroup = preferredBingeGroup,
                        bingeGroupOnly = bingeGroupOnlyManualMode,
                        preferences = autoPlayPreferences,
                        runtimeMinutes = autoPlayRuntimeMinutes,
                        wanted = autoPlayWanted,
                        installedAddonNames = installedAddonNames,
                        debridEnabled = debridSettings.canResolvePlayableLinks,
                        activeResolverProviderId = debridSettings.activeResolverProviderId,
                    )
                },
            )
        }
        resolveRun?.failure?.let { result ->
            result.toastMessage()?.let { NuvioToastController.show(it) }
            PlayerStreamsRepository.loadEpisodeStreams(
                type = type,
                parentMetaId = parentMetaId,
                videoId = nextVideo.id,
                season = nextVideo.season,
                episode = nextVideo.episode,
                forceRefresh = true,
            )
        }
        val selected = resolveRun?.resolved
        onSearchingChanged(false)
        if (selected != null) {
            onSourceNameChanged((selected.name?.takeIf { it.isNotBlank() } ?: selected.addonName).trim())
            for (i in 3 downTo 1) {
                onCountdownChanged(i)
                delay(1000)
            }
            onEpisodeStreamSelected(selected, nextVideo, resolveRun.tried)
            onNextEpisodeCardVisibleChanged(false)
            onCountdownChanged(null)
            onSourceNameChanged(null)
        } else {
            onManualSelectionRequired(nextVideo)
            onNextEpisodeCardVisibleChanged(false)
        }
    }
    if (hasDownload) onDownloadVerificationJob(job)
    job.start()
    return job
}

internal fun isNextEpisodeBingeGroupOnly(settings: PlayerSettingsUiState): Boolean {
    val shouldAutoSelectInManualMode =
        settings.streamAutoPlayMode == StreamAutoPlayMode.MANUAL &&
            (settings.streamAutoPlayNextEpisodeEnabled || settings.streamAutoPlayPreferBingeGroup)
    return shouldAutoSelectInManualMode &&
        (!settings.streamAutoPlayNextEpisodeEnabled || !settings.streamAutoPlayNextEpisodeFallbackEnabled) &&
        settings.streamAutoPlayPreferBingeGroup
}

/**
 * Picks the next fallback source when resolving the next episode's selected stream fails.
 * When [bingeGroupOnly] is true (Manual mode with binge-group preference and fallback off),
 * only untried streams in [preferredBingeGroup] are eligible so fallback never escapes to another group.
 */
internal fun nextEpisodeFallbackCandidate(
    streams: List<StreamItem>,
    settings: PlayerSettingsUiState,
    triedKeys: Set<String>,
    failedAddonId: String? = null,
    failedInfoHash: String? = null,
    preferredBingeGroup: String? = null,
    bingeGroupOnly: Boolean = false,
    preferences: com.nuvio.app.features.downloads.SeasonDownloadDefaults = StreamAutoPlayPolicy.preferencesFor(settings.streamAutoPlayMode),
    runtimeMinutes: Int? = null,
    wanted: com.nuvio.app.features.streams.WantedContent? = null,
    installedAddonNames: Set<String> = AddonRepository.uiState.value.addons.enabledAddons().map { it.displayTitle }.toSet(),
    debridEnabled: Boolean = DebridSettingsRepository.snapshot().canResolvePlayableLinks,
    activeResolverProviderId: String? = DebridSettingsRepository.snapshot().activeResolverProviderId,
): StreamItem? {
    val targetBingeGroup = preferredBingeGroup?.trim().orEmpty()
    if (bingeGroupOnly) {
        if (targetBingeGroup.isEmpty()) return null
        val bingeGroupStreams = streams.filter { it.behaviorHints.bingeGroup == targetBingeGroup }
        if (bingeGroupStreams.isEmpty()) return null
        return nextSourceFallbackCandidate(
            streams = bingeGroupStreams,
            settings = settings,
            triedKeys = triedKeys,
            failedAddonId = failedAddonId,
            failedInfoHash = failedInfoHash,
            preferences = preferences,
            runtimeMinutes = runtimeMinutes,
            wanted = wanted,
            installedAddonNames = installedAddonNames,
            debridEnabled = debridEnabled,
            activeResolverProviderId = activeResolverProviderId,
        )
    }
    if (settings.streamAutoPlayPreferBingeGroup && targetBingeGroup.isNotEmpty()) {
        val bingeGroupStreams = streams.filter { it.behaviorHints.bingeGroup == targetBingeGroup }
        if (bingeGroupStreams.isNotEmpty()) {
            nextSourceFallbackCandidate(
                streams = bingeGroupStreams,
                settings = settings,
                triedKeys = triedKeys,
                failedAddonId = failedAddonId,
                failedInfoHash = failedInfoHash,
                preferences = preferences,
                runtimeMinutes = runtimeMinutes,
                wanted = wanted,
                installedAddonNames = installedAddonNames,
                debridEnabled = debridEnabled,
                activeResolverProviderId = activeResolverProviderId,
            )?.let { return it }
        }
    }
    return nextSourceFallbackCandidate(
        streams = streams,
        settings = settings,
        triedKeys = triedKeys,
        failedAddonId = failedAddonId,
        failedInfoHash = failedInfoHash,
        preferences = preferences,
        runtimeMinutes = runtimeMinutes,
        wanted = wanted,
        installedAddonNames = installedAddonNames,
        debridEnabled = debridEnabled,
        activeResolverProviderId = activeResolverProviderId,
    )
}

internal fun PlayerScreenRuntime.preloadNextEpisodeSources() {
    if (nextEpisodePreloadTriggered) return
    val nextEp = nextEpisodeInfo ?: return
    if (nextEp.hasAired != true) return
    val type = contentType ?: return
    // Offline: preloading streams is a network search; retry once connectivity returns.
    if (isNetworkOffline()) return

    nextEpisodePreloadTriggered = true
    nextEpisodePreloadJob?.cancel()
    nextEpisodePreloadJob = scope.launch {
        PlayerStreamsRepository.loadEpisodeStreams(
            type = type,
            parentMetaId = parentMetaId,
            videoId = nextEp.videoId,
            season = nextEp.season,
            episode = nextEp.episode
        )
    }
}

internal fun PlayerScreenRuntime.cancelNextEpisodePreload() {
    nextEpisodePreloadJob?.cancel()
    nextEpisodePreloadJob = null
    nextEpisodePreloadTriggered = false
}
