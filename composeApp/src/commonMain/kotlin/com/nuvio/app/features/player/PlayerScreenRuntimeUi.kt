package com.nuvio.app.features.player

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import co.touchlab.kermit.Logger
import com.nuvio.app.core.format.formatReleaseDateForDisplay
import com.nuvio.app.core.network.NetworkStatusRepository
import com.nuvio.app.core.ui.AppPresenceState
import com.nuvio.app.core.ui.PresenceSnapshot
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.core.ui.themePalette
import com.nuvio.app.features.debrid.DebridSettingsRepository
import com.nuvio.app.features.debrid.DirectDebridPlaybackResolver
import com.nuvio.app.features.details.MetaDetailsRepository
import com.nuvio.app.features.details.MetaVideo
import com.nuvio.app.features.downloads.OfflineDownloadIndex
import com.nuvio.app.features.downloads.rememberOfflineDownloadIndex
import com.nuvio.app.features.details.numberedEpisodesInViewingOrder
import com.nuvio.app.features.p2p.P2pSettingsRepository
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.LocalFold
import com.nuvio.app.features.p2p.P2pStreamingState
import com.nuvio.app.controller.ControllerDirection
import com.nuvio.app.controller.ControllerEvent
import com.nuvio.app.controller.XboxButton
import com.nuvio.app.controller.audio.ControllerSoundPlayer
import com.nuvio.app.core.ui.PlatformModalBackHandler
import com.nuvio.app.core.ui.dispatchPlatformLocalBack
import com.nuvio.app.core.ui.dispatchPlatformModalBack
import com.nuvio.app.core.ui.hasOpenPlatformModal
import com.nuvio.app.features.party.PartyRepository
import com.nuvio.app.features.p2p.formatP2pMegabytes
import com.nuvio.app.features.player.skip.MediaTrackCommand
import com.nuvio.app.features.player.skip.MediaTrackResolution
import com.nuvio.app.features.player.skip.resolveMediaTrackCommand
import com.nuvio.app.features.p2p.formatP2pSpeed
import com.nuvio.app.features.player.skip.SkipIntroRepository
import com.nuvio.app.features.streams.AddonStreamGroup
import com.nuvio.app.features.streams.StreamBadgeSettingsRepository
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.streams.isSelectableForPlayback
import com.nuvio.app.features.watchprogress.buildPlaybackVideoId
import com.nuvio.app.features.watching.application.WatchingState
import com.nuvio.app.features.autosync.AutoSyncState
import com.nuvio.app.features.autosync.AutoSyncSyncedSubtitle
import com.nuvio.app.isDesktop
import com.nuvio.app.features.player.skip.creditsStartSeconds
import com.nuvio.app.features.player.skip.internalSkipAction
import com.nuvio.app.features.tracking.TrackingScrobbleCoordinator
import com.nuvio.app.features.servers.ServerStreams
import com.nuvio.app.features.streams.streamAddonInstanceId
import com.nuvio.app.features.tracking.TrackingScrobbleAction
import com.nuvio.app.features.usenet.UsenetPlayback
import com.nuvio.app.isIos
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource

private val playerControlsLog = Logger.withTag("PlayerControls")

private const val AUDIO_DRM_ERROR_PREFIX = "[audio-drm] "

@Composable
internal fun PlayerScreenRuntime.BindPlayerSessionBridge() {
    val runtime = this
    val systemBackRegistration = args.onSystemBackHandlerChanged
    DisposableEffect(runtime, systemBackRegistration) {
        systemBackRegistration {
            if (!runtime.dismissOpenPlayerOverlay()) {
                runtime.requestBack()
            }
        }
        onDispose { systemBackRegistration(null) }
    }
    val playerInPicture = rememberIsInPictureInPicture()
    val ownsInput = playerOwnsControllerInput(
        isMinimized = args.isMinimized,
        isInPictureInPicture = playerInPicture,
    )
    // Leaving the full player drops popups that would otherwise keep Escape for a hidden surface.
    LaunchedEffect(ownsInput) {
        if (!ownsInput) closeModalsForMiniPlayer()
    }
    if (ownsInput && (nativeControlsModalOpen || playerControlsPendingP2pSwitch != null)) {
        PlatformModalBackHandler(
            dismissOnBackPress = true,
            onDismiss = { dismissNativeControlsModal() },
        )
    }
    val controlsRegistration = args.onSessionControlsChanged
    val nextEpisodeAction = if (
        nextEpisodeInfo?.hasAired == true &&
        !nextEpisodeAutoPlaySearching &&
        nextEpisodeAutoPlayCountdown == null
    ) {
        {
            if (!partyBlocksControl()) playNextEpisode()
        }
    } else {
        null
    }
    val latestNextEpisodeAction = rememberUpdatedState(nextEpisodeAction)
    val sessionControls = remember(runtime) {
        PlayerSessionControls(
            togglePlayback = { runtime.togglePlayback() },
            resumePlayback = {
                if (!runtime.playbackSnapshot.isPlaying) {
                    runtime.togglePlayback()
                }
            },
            seekForward = { runtime.seekBy(10_000L) },
            playNextEpisode = { latestNextEpisodeAction.value?.invoke() },
            requestClose = { onClosed -> runtime.requestClose(afterClosed = onClosed) },
            requestBack = {
                if (!runtime.dismissOpenPlayerOverlay()) {
                    runtime.requestBack()
                }
            },
        )
    }
    SideEffect {
        controlsRegistration?.invoke(sessionControls)
    }
    DisposableEffect(runtime, controlsRegistration) {
        controlsRegistration?.invoke(sessionControls)
        onDispose { controlsRegistration?.invoke(null) }
    }
    val onSessionStateChanged = args.onSessionStateChanged
    if (onSessionStateChanged != null) {
        val latestOnSessionStateChanged = rememberUpdatedState(onSessionStateChanged)
        val sessionState by remember(runtime) {
            derivedStateOf {
                val positionMs = runtime.scrubbingPositionMs ?: runtime.playbackSnapshot.positionMs
                val quantizationStepMs = if (runtime.args.isMinimized) 1_000L else 250L
                val quantizedPositionMs = (positionMs / quantizationStepMs) * quantizationStepMs
                MiniPlayerPlaybackState(
                    title = runtime.title,
                    seasonNumber = runtime.activeSeasonNumber,
                    episodeNumber = runtime.activeEpisodeNumber,
                    episodeTitle = runtime.activeEpisodeTitle,
                    videoId = runtime.activeVideoId,
                    parentMetaId = runtime.parentMetaId,
                    parentMetaType = runtime.parentMetaType,
                    sourceUrl = runtime.activeSourceUrl,
                    isPlaying = runtime.playbackSnapshot.isPlaying,
                    isLoading = runtime.playbackSnapshot.isLoading,
                    positionMs = quantizedPositionMs,
                    durationMs = runtime.playbackSnapshot.durationMs,
                    nextEpisodePlayable = runtime.nextEpisodeInfo?.hasAired == true &&
                        !runtime.nextEpisodeAutoPlaySearching &&
                        runtime.nextEpisodeAutoPlayCountdown == null,
                    hasError = runtime.errorMessage != null,
                )
            }
        }
        LaunchedEffect(sessionState) {
            latestOnSessionStateChanged.value(sessionState)
        }
    }
}

@Composable
internal fun PlayerScreenRuntime.RenderPlayerRuntimeUi(
    partyPanelWidth: Dp,
    partyPanelInset: Dp,
    dockPartyPanel: Boolean,
) {
    val audioUnavailableHint = org.jetbrains.compose.resources.stringResource(
        nuvio.composeapp.generated.resources.Res.string.compose_player_audio_unavailable_hint,
    )
    val runtime = this
    val playbackSnapshot = if (isDesktop) playbackChromeSample else this.playbackSnapshot
    BindPlayerSessionBridge()
    val isInPip = rememberIsInPictureInPicture()
    val isMinimized = args.isMinimized
    val wasMinimized = remember { mutableStateOf(isMinimized) }
    LaunchedEffect(isMinimized) {
        if (wasMinimized.value && !isMinimized && !playerControlsLocked) {
            controlsVisible = true
            controlsActivityTick += 1
        }
        wasMinimized.value = isMinimized
    }
    val displayedPositionMs = scrubbingPositionMs ?: playbackSnapshot.positionMs
    val seasonNumber = activeSeasonNumber
    val episodeNumber = activeEpisodeNumber
    val episodeTitle = activeEpisodeTitle
    val isEpisode = seasonNumber != null && episodeNumber != null

    LaunchedEffect(runtime.title, activeStreamTitle, runtime.poster, runtime.background, seasonNumber, episodeNumber, episodeTitle, playbackSnapshot.isPlaying) {
        val episodeLabel = if (isEpisode) {
            val base = "S${seasonNumber}E${episodeNumber}"
            if (!episodeTitle.isNullOrBlank()) "$base - $episodeTitle" else base
        } else {
            null
        }
        val artworkUrl = runtime.poster?.takeIf { it.isNotBlank() }
            ?: runtime.background?.takeIf { it.isNotBlank() }
        AppPresenceState.publish(
            PresenceSnapshot.Player(
                title = runtime.title.ifBlank { activeStreamTitle },
                episodeLabel = episodeLabel,
                posterUrl = artworkUrl,
                isPlaying = playbackSnapshot.isPlaying,
                positionMs = runtime.playbackSnapshot.positionMs,
                durationMs = runtime.playbackSnapshot.durationMs,
            ),
        )
    }

    val currentGestureFeedback = liveGestureFeedback ?: gestureFeedback
    val isP2pPlaybackActive = activeTorrentInfoHash != null
    val p2pConnecting = p2pStreamingState as? P2pStreamingState.Connecting
    val p2pStats = p2pStreamingState as? P2pStreamingState.Streaming
    val p2pPeerInfo = p2pStats?.let { stats ->
        org.jetbrains.compose.resources.stringResource(
            nuvio.composeapp.generated.resources.Res.string.player_torrent_peer_info,
            stats.seeds,
            stats.peers,
        )
    }
    val p2pDownloadSpeed = p2pStats?.let { formatP2pSpeed(it.downloadSpeed) }
    val p2pLoadingBytes = p2pStats?.let { maxOf(it.downloadedBytes, it.deliveredBytes) } ?: 0L
    val connectingPeerInfo = p2pConnecting?.let { state ->
        org.jetbrains.compose.resources.stringResource(
            nuvio.composeapp.generated.resources.Res.string.player_torrent_peer_info,
            state.seeds,
            state.peers,
        )
    }
    val p2pInitialLoadingMessage = when {
        !isP2pPlaybackActive || initialLoadCompleted -> null
        p2pConnecting != null -> {
            if (p2pSettingsUiState.hideTorrentStats) {
                p2pConnectingPhaseLabel(p2pConnecting.phase)
            } else {
                org.jetbrains.compose.resources.stringResource(
                    nuvio.composeapp.generated.resources.Res.string.player_torrent_connecting_status,
                    p2pConnectingPhaseLabel(p2pConnecting.phase),
                    connectingPeerInfo.orEmpty(),
                    formatP2pSpeed(p2pConnecting.downloadSpeed),
                )
            }
        }
        p2pStats != null -> {
            if (p2pSettingsUiState.hideTorrentStats) {
                null
            } else {
                org.jetbrains.compose.resources.stringResource(
                    nuvio.composeapp.generated.resources.Res.string.player_torrent_loading_status,
                    formatP2pMegabytes(p2pLoadingBytes),
                    p2pPeerInfo.orEmpty(),
                    p2pDownloadSpeed.orEmpty(),
                )
            }
        }
        else -> org.jetbrains.compose.resources.stringResource(
            nuvio.composeapp.generated.resources.Res.string.player_torrent_starting_engine,
        )
    }
    val bufferedAheadMs by remember(runtime) {
        derivedStateOf {
            if (runtime.activeTorrentInfoHash != null &&
                (!runtime.initialLoadCompleted || runtime.playbackChromeSnapshot.isLoading)
            ) {
                val sample = runtime.playbackSnapshot
                (sample.bufferedPositionMs - sample.positionMs).coerceAtLeast(0L)
            } else 0L
        }
    }
    val p2pInitialLoadingProgress = when {
        !isP2pPlaybackActive || initialLoadCompleted || p2pStats == null -> null
        else -> p2pInitialLoadingProgress(
            bufferedAheadMs = bufferedAheadMs,
            downloadedBytes = p2pStats.downloadedBytes,
            deliveredBytes = p2pStats.deliveredBytes,
        )
    }
    val showP2pRebufferStats = isP2pPlaybackActive &&
        initialLoadCompleted &&
        playbackSnapshot.isLoading &&
        p2pStats != null &&
        !p2pSettingsUiState.hideTorrentStats
    val p2pRebufferMessage = when {
        !showP2pRebufferStats -> null
        else -> {
            val bufferedSeconds = (bufferedAheadMs / 1000L)
                .coerceAtLeast(0L)
            "${bufferedSeconds}s buffered · ${p2pPeerInfo.orEmpty()} · ${p2pDownloadSpeed.orEmpty()}"
        }
    }
    val p2pRebufferProgress = when {
        !showP2pRebufferStats -> null
        else -> {
            val bufferedSeconds = (bufferedAheadMs / 1000f)
                .coerceAtLeast(0f)
            (bufferedSeconds / 10f).coerceIn(0f, 1f)
        }
    }
    val playerSurfaceSourceUrl = rememberReadyPlayerSource(
        if (isP2pPlaybackActive) p2pResolvedSourceUrl else activeSourceUrl,
    )
    val initialPositionRequestKey = currentInitialPositionRequestKey()
    val currentPlayerSurfaceSource = playerSurfaceSourceUrl?.let { sourceUrl ->
        PlayerSurfaceSource(
            sourceUrl = sourceUrl,
            sourceAudioUrl = activeSourceAudioUrl,
            sourceHeaders = activeSourceHeaders,
            sourceResponseHeaders = activeSourceResponseHeaders,
            clearKeys = activeStream?.behaviorHints?.clearKeys,
            externalSubtitles = externalSubtitles,
            streamType = activeStreamType,
            initialPositionMs = activeInitialPositionMs.takeIf { it > 0L },
            initialProgressFraction = activeInitialProgressFraction,
            initialPositionRequestKey = initialPositionRequestKey,
        )
    }
    val renderPlayerSurface = shouldRenderPlayerSurface(
        hasCurrentSource = currentPlayerSurfaceSource != null,
        hasLifecycleController = playerLifecycleController != null,
        releaseInFlight = playerReleaseSurfaceRetention.inFlight,
        desktop = isDesktop,
    )
    // The loading screen also covers the time a replacement for a failed source is looked up.
    val openingOverlayWanted = playerSettingsUiState.showLoadingOverlay &&
        (!initialLoadCompleted || sourceFailoverTryingName != null) &&
        errorMessage == null
    val sourceFailoverMessage = sourceFailoverLoadingMessage()
    val episodeText = if (seasonNumber != null && episodeNumber != null && !episodeTitle.isNullOrBlank()) {
        stringResource(
            Res.string.compose_player_episode_title_format,
            seasonNumber,
            episodeNumber,
            episodeTitle.orEmpty(),
        )
    } else {
        ""
    }
    val allFilterLabel = stringResource(Res.string.collections_tab_all)
    val playingLabel = stringResource(Res.string.compose_player_playing)
    val offlineIndex = rememberOfflineDownloadIndex()
    val networkStatus by NetworkStatusRepository.uiState.collectAsStateWithLifecycle()
    val isOffline = networkStatus.isNoInternet
    val isPlayingLocalDownload = activeSourceUrl.startsWith("file:")
    val canStreamSources = !isOffline && activeVideoId != null
    val effectiveSourcesLabel = stringResource(
        if (isPlayingLocalDownload && canStreamSources) Res.string.stream_instead else Res.string.compose_player_sources,
    )
    val availableOfflineLabel = stringResource(Res.string.available_offline)
    val sourceFilters = buildPlayerControlFilters(
        allLabel = allFilterLabel,
        selectedFilter = null,
    )
    val sourceItems = buildPlayerControlSourceItems()
    val episodeItems = buildPlayerControlEpisodeItems(offlineIndex = offlineIndex, isOffline = isOffline)
    val episodeSeasons = buildPlayerControlSeasonItems(episodeItems)
    val episodeStreamFilters = buildPlayerControlEpisodeStreamFilters(
        allLabel = allFilterLabel,
        selectedFilter = null,
    )
    val episodeStreamItems = buildPlayerControlEpisodeStreamItems()
    val playerControlAddonSubtitles = buildPlayerControlAddonSubtitleItems()
    val playerControlSubtitleSelection = buildPlayerControlSubtitleSelection()
    val playerControlAutoSyncCues = buildPlayerControlSubtitleCueItems()
    val themeColors = MaterialTheme.nuvio.colors
    val selectedEpisodeLabel = episodeStreamsPanelState.selectedEpisode?.let { selected ->
        val selectedCode = selected.playerControlsEpisodeCode()
        buildString {
            append(selectedCode)
            if (selected.title.isNotBlank()) {
                if (isNotEmpty()) append(" • ")
                append(selected.title)
            }
        }
    }.orEmpty()
    val nativeSkipInterval = activeSkipInterval.takeIf {
        initialLoadCompleted && !pausedOverlayVisible && !skipIntervalDismissed
    }
    val nativeSkipAction = nativeSkipInterval?.internalSkipAction(skipIntervals, playbackSnapshot.durationMs)
    val episodeCard = episodeCardState
    val nextEpisodeForControls = episodeCard?.episode
    val isNextEpisodeAvailableOffline = nextEpisodeForControls?.let { info ->
        offlineIndex.hasFor(parentMetaId, info.season, info.episode, info.videoId)
    } == true
    val canPlayNextEpisode = nextEpisodeForControls?.hasAired == true && (!isOffline || isNextEpisodeAvailableOffline)
    val nextEpisodeStatus = when {
        nextEpisodeForControls == null -> ""
        stillWatchingCountdown != null ->
            stringResource(Res.string.player_still_watching_countdown, stillWatchingCountdown ?: 0)
        !nextEpisodeForControls.hasAired && !nextEpisodeForControls.unairedMessage.isNullOrBlank() ->
            nextEpisodeForControls.unairedMessage.orEmpty()
        nextEpisodeAutoPlaySearching -> stringResource(Res.string.player_next_episode_finding_source)
        !nextEpisodeAutoPlaySourceName.isNullOrBlank() && nextEpisodeAutoPlayCountdown != null ->
            stringResource(
                Res.string.player_next_episode_playing_via_countdown,
                nextEpisodeAutoPlaySourceName.orEmpty(),
                nextEpisodeAutoPlayCountdown ?: 0,
            )
        else -> ""
    }
    val partyControls = if (isDesktop) rememberPartyControlsState() else PlayerControlPartyState()
    val playerBadges = if (isDesktop) rememberPlayerBadges() else emptyList()
    val installedSubtitleFonts = remember(showSubtitleModal, subtitleFontsRevision) { if (isDesktop) SubtitleFonts.installed() else emptyList() }
    if (isDesktop) {
        val importSubtitleFont = rememberSubtitleFontImporter { result ->
            subtitleFontImportFailed = result.isFailure
            result.getOrNull()?.let {
                subtitleFontsRevision++
                updateActiveSubtitleStyle { style -> style.copy(appearance = style.appearance.copy(fontId = it.id)) }
            }
        }
        LaunchedEffect(subtitleFontImportToken) {
            if (subtitleFontImportToken > 0) importSubtitleFont()
        }
    }
    val subtitleFontItems = BuiltInSubtitleFonts.map {
        PlayerControlSubtitleFont(it, subtitleFontLabel(it, installedSubtitleFonts))
    } + installedSubtitleFonts.map { PlayerControlSubtitleFont(it.id, it.name) }
    val streamInfoSections = if (isDesktop) {
        rememberStreamInfoSections(
            addonName = activeProviderName,
            addonLogo = activeAddonLogo,
            streamName = activeStreamTitle,
            streamDescription = activeStreamSubtitle,
            playbackEngine = playerController?.playbackEngine,
            serverPlayback = serverPlaybackSummary(),
            mediaInfo = streamMediaInfo,
            audioTrack = audioTracks.firstOrNull { it.index == selectedAudioIndex },
            subtitleTrack = subtitleTracks.firstOrNull { it.index == selectedSubtitleIndex }.takeIf { !useCustomSubtitles },
            addonSubtitle = selectedAddonSubtitle.takeIf { useCustomSubtitles },
        )
    } else emptyList()
    val controlChapters = chapters.mapIndexed { index, chapter ->
        PlayerControlChapter(
            startMs = chapter.startMs,
            title = chapter.title ?: stringResource(Res.string.compose_player_chapter_number, index + 1),
        )
    }
    val sleepTimerStopAfterText = stringResource(Res.string.player_sleep_timer_stop_after)
    val sleepTimerClockLabel = sleepTimerRemainingLabel.ifBlank {
        if (sleepTimer.stopAfterEpisode) sleepTimerStopAfterText else ""
    }
    captionReplayNoCaptionsText = stringResource(Res.string.player_replay_no_captions)
    val playerControlsState = PlayerControlsState(
        chapters = controlChapters,
        chapterTitleEnabled = playerSettingsUiState.chapterTitleEnabled,
        chaptersLabel = stringResource(Res.string.compose_player_chapters),
        chaptersPanelTitle = stringResource(Res.string.compose_player_panel_chapters, chapters.size),
        chapterRemainingTemplate = stringResource(Res.string.compose_player_chapter_remaining, "{time}"),
        autoSyncedLabel = stringResource(Res.string.autosync_label_synced),
        subtitleSyncState = playerControlSubtitleSelection.syncState,
        subtitleSyncStateLabel = playerControlSubtitleSelection.syncStateLabel,
        subtitleSyncStatusTitle = stringResource(Res.string.autosync_status_title),
        streamInfoLabel = stringResource(Res.string.cd_stream_info),
        streamInfoSections = streamInfoSections,
        shortcutsLabel = stringResource(Res.string.player_shortcuts_button),
        shortcutsGroupPlaybackLabel = stringResource(Res.string.player_shortcut_group_playback),
        shortcutsGroupNavigationLabel = stringResource(Res.string.player_shortcut_group_navigation),
        shortcutsItems = if (isDesktop) {
            listOf(
                PlayerControlShortcutItem("Space / K", stringResource(Res.string.player_shortcut_play_pause), "playback"),
                PlayerControlShortcutItem("Left / Right", stringResource(Res.string.player_shortcut_seek_back_forward), "playback"),
                PlayerControlShortcutItem("R", stringResource(Res.string.player_shortcut_replay_captions), "playback"),
                PlayerControlShortcutItem("Up / Down", stringResource(Res.string.player_shortcut_volume_up_down), "playback"),
                PlayerControlShortcutItem("M", stringResource(Res.string.player_shortcut_mute), "playback"),
                PlayerControlShortcutItem("F", stringResource(Res.string.player_shortcut_fullscreen), "navigation"),
                PlayerControlShortcutItem("Esc", stringResource(Res.string.player_shortcut_exit_fullscreen), "navigation"),
                PlayerControlShortcutItem("S", stringResource(Res.string.player_shortcut_skip_intro), "playback"),
                PlayerControlShortcutItem("N", stringResource(Res.string.player_shortcut_next_episode), "navigation"),
                PlayerControlShortcutItem("?", stringResource(Res.string.player_shortcut_help), "navigation"),
                PlayerControlShortcutItem("C", stringResource(Res.string.player_shortcut_subtitles), "navigation"),
                PlayerControlShortcutItem("A", stringResource(Res.string.player_shortcut_audio), "navigation"),
                PlayerControlShortcutItem("`", stringResource(Res.string.player_shortcut_speed), "playback"),
                PlayerControlShortcutItem("/", stringResource(Res.string.player_shortcut_speed_reset), "playback"),
                PlayerControlShortcutItem("E", stringResource(Res.string.player_shortcut_episodes), "navigation"),
                PlayerControlShortcutItem("Q", stringResource(Res.string.player_shortcut_sources), "navigation"),
                PlayerControlShortcutItem("P", stringResource(Res.string.player_shortcut_pip), "navigation"),
            ).filter { it.keys != "R" || canReplayCaptions }
        } else {
            emptyList()
        },
        title = title,
        episodeText = episodeText,
        streamTitle = activeStreamTitle,
        providerName = activeProviderName,
        pauseOverlayEnabled = playerSettingsUiState.pauseOverlayEnabled && stillWatchingCountdown == null,
        pauseOverlayWatchingLabel = stringResource(Res.string.compose_player_youre_watching),
        pauseOverlayLogo = logo,
        pauseOverlayEpisodeInfo = if (seasonNumber != null && episodeNumber != null) {
            stringResource(Res.string.compose_player_episode_code_full, seasonNumber, episodeNumber)
        } else {
            activeProviderName
        },
        pauseOverlayEpisodeTitle = activeEpisodeTitle.orEmpty(),
        pauseOverlayDescription = (activePauseDescription ?: activeStreamSubtitle).orEmpty(),
        resizeModeLabel = stringResource(resizeMode.labelRes),
        playbackSpeedLabel = formatPlaybackSpeedLabel(playbackSnapshot.playbackSpeed),
        holdToSpeedEnabled = playerSettingsUiState.holdToSpeedEnabled && !partyControls.synced,
        holdToSpeedValue = playerSettingsUiState.holdToSpeedValue,
        subtitlesLabel = stringResource(Res.string.compose_player_subs),
        audioLabel = stringResource(Res.string.compose_player_audio),
        sourcesLabel = effectiveSourcesLabel,
        availableOfflineLabel = availableOfflineLabel,
        episodesLabel = stringResource(Res.string.compose_player_episodes),
        externalPlayerLabel = stringResource(Res.string.streams_open_external_player),
        playLabel = stringResource(Res.string.detail_btn_play),
        pauseLabel = stringResource(Res.string.compose_action_pause),
        closeLabel = stringResource(Res.string.compose_player_close),
        minimizeLabel = if (args.onMinimize != null) stringResource(Res.string.compose_player_minimize) else "",
        isInMiniPlayer = isMinimized,
        mutedLabel = stringResource(Res.string.compose_player_muted),
        muteLabel = stringResource(Res.string.compose_player_mute),
        unmuteLabel = stringResource(Res.string.compose_player_unmute),
        showRemainingTimeLabel = stringResource(Res.string.compose_player_show_remaining_time),
        showElapsedTimeLabel = stringResource(Res.string.compose_player_show_elapsed_time),
        volumeLevelLabelFormat = stringResource(Res.string.compose_player_volume_level, "%s"),
        lockLabel = stringResource(Res.string.compose_player_lock_controls),
        unlockLabel = stringResource(Res.string.compose_player_unlock_controls),
        submitIntroLabel = stringResource(Res.string.submit_intro_action),
        videoSettingsLabel = stringResource(Res.string.player_action_video_settings),
        tapToUnlockLabel = stringResource(Res.string.compose_player_tap_to_unlock),
        pipLabel = stringResource(Res.string.compose_player_picture_in_picture),
        pipPlaceholderTitle = stringResource(Res.string.compose_player_pip_placeholder_title),
        pipRestoreLabel = stringResource(Res.string.compose_player_pip_restore),
        pipWindowTitle = stringResource(Res.string.compose_player_pip_window_title),
        playbackErrorTitle = stringResource(Res.string.compose_player_playback_error),
        playbackErrorMessage = errorMessage.orEmpty(),
        playbackErrorActionLabel = stringResource(Res.string.compose_player_go_back),
        sourcesPanelTitle = stringResource(
            if (isPlayingLocalDownload && canStreamSources) Res.string.stream_instead else Res.string.compose_player_panel_sources,
        ),
        episodesPanelTitle = stringResource(Res.string.compose_player_panel_episodes),
        streamsPanelTitle = stringResource(Res.string.compose_player_panel_streams),
        allFilterLabel = allFilterLabel,
        reloadLabel = stringResource(Res.string.compose_action_reload),
        backLabel = stringResource(Res.string.action_back),
        panelCloseLabel = stringResource(Res.string.action_close),
        cancelLabel = stringResource(Res.string.action_cancel),
        playingLabel = playingLabel,
        noStreamsLabel = stringResource(Res.string.compose_player_no_streams_found),
        noEpisodesLabel = stringResource(Res.string.compose_player_no_episodes_available),
        submitIntroPanelTitle = stringResource(Res.string.submit_intro_title),
        submitIntroSegmentTypeLabel = stringResource(Res.string.submit_intro_segment_type_label),
        submitIntroSegmentIntroLabel = stringResource(Res.string.submit_intro_segment_intro),
        submitIntroSegmentRecapLabel = stringResource(Res.string.submit_intro_segment_recap),
        submitIntroSegmentOutroLabel = stringResource(Res.string.submit_intro_segment_outro),
        submitIntroStartTimeLabel = stringResource(Res.string.submit_intro_start_time_label),
        submitIntroEndTimeLabel = stringResource(Res.string.submit_intro_end_time_label),
        submitIntroCaptureLabel = stringResource(Res.string.submit_intro_capture_button),
        submitIntroSubmitLabel = stringResource(Res.string.submit_intro_button_submit),
        p2pConsentTitle = stringResource(Res.string.p2p_consent_title),
        p2pConsentBody = stringResource(Res.string.p2p_consent_body),
        p2pConsentEnableLabel = stringResource(Res.string.p2p_consent_enable),
        p2pConsentCancelLabel = stringResource(Res.string.p2p_consent_cancel),
        speedPanelTitle = stringResource(Res.string.compose_player_speed),
        audioTracksPanelTitle = stringResource(Res.string.compose_player_audio_tracks),
        noAudioTracksLabel = stringResource(Res.string.compose_player_no_audio_tracks_available),
        subtitlesPanelTitle = stringResource(Res.string.compose_player_subtitles),
        subtitleLanguagesLabel = stringResource(Res.string.compose_player_languages),
        subtitleBuiltInTabLabel = stringResource(Res.string.compose_player_built_in),
        subtitleAddonsTabLabel = stringResource(Res.string.addon_title),
        subtitleStyleTabLabel = stringResource(Res.string.compose_player_style),
        customSubtitleStyleLabel = stringResource(Res.string.subtitle_customize_ass),
        forcedLabel = stringResource(Res.string.settings_playback_option_forced),
        noneLabel = stringResource(Res.string.compose_player_none),
        noSubtitlesLabel = stringResource(Res.string.compose_player_no_subtitles_found),
        subtitleDelayLabel = stringResource(Res.string.compose_player_subtitle_delay),
        resetLabel = stringResource(Res.string.compose_player_reset),
        autoSyncLabel = stringResource(Res.string.compose_player_auto_sync),
        reloadSmallLabel = stringResource(Res.string.compose_player_reload),
        captureLineLabel = stringResource(Res.string.compose_player_capture_line),
        selectAddonSubtitleFirstLabel = stringResource(Res.string.compose_player_select_addon_subtitle_first),
        loadingSubtitleLinesLabel = stringResource(Res.string.compose_player_loading_lines),
        fontSizeLabel = stringResource(Res.string.compose_player_font_size),
        outlineLabel = stringResource(Res.string.compose_player_outline),
        boldLabel = stringResource(Res.string.compose_player_bold),
        bottomOffsetLabel = stringResource(Res.string.compose_player_bottom_offset),
        colorLabel = stringResource(Res.string.compose_player_color),
        textOpacityLabel = stringResource(Res.string.compose_player_text_opacity),
        outlineColorLabel = stringResource(Res.string.compose_player_outline_color),
        fontLabel = stringResource(Res.string.subtitle_font),
        backgroundColorLabel = stringResource(Res.string.settings_playback_subtitle_background_color),
        backgroundOpacityLabel = stringResource(Res.string.subtitle_background_opacity),
        fontImportLabel = stringResource(Res.string.subtitle_font_import),
        fontImportHint = stringResource(Res.string.subtitle_font_import_hint),
        fontImportError = stringResource(Res.string.subtitle_font_import_error),
        doneLabel = stringResource(Res.string.action_done),
        fontRemoveLabel = stringResource(Res.string.subtitle_font_remove, "{name}"),
        subtitleFontImportFailed = subtitleFontImportFailed,
        shadowLabel = stringResource(Res.string.subtitle_shadow),
        shadowOpacityLabel = stringResource(Res.string.subtitle_shadow_opacity),
        shadowSizeLabel = stringResource(Res.string.subtitle_shadow_size),
        subtitleFonts = if (isDesktop) subtitleFontItems else emptyList(),
        noSubtitleLinesFoundLabel = stringResource(Res.string.compose_player_no_subtitle_lines_found),
        resetDefaultsLabel = stringResource(Res.string.subtitle_reset_appearance),
        onLabel = stringResource(Res.string.compose_action_on),
        offLabel = stringResource(Res.string.compose_action_off),
        theme = PlayerControlsTheme(
            themeAccentColor = themeColors.accent.toCssColorString(),
            themeAccentGradientColors = MaterialTheme.themePalette.accentGradient
                .takeIf { it.size > 1 }
                .orEmpty()
                .map { it.toCssColorString() },
            themeAccentStrongColor = themeColors.accentStrong.toCssColorString(),
            themeOnAccentColor = themeColors.onAccent.toCssColorString(),
            themeFocusColor = themeColors.focusRing.toCssColorString(),
            themeSelectedSurfaceColor = themeColors.accent.copy(alpha = 0.24f).toCssColorString(),
            themeSelectedSurfaceHoverColor = themeColors.accent.copy(alpha = 0.34f).toCssColorString(),
            themeSelectedRingColor = themeColors.accent.copy(alpha = 0.35f).toCssColorString(),
            themeTimelineFillColor = themeColors.playerTimelineFill.toCssColorString(),
            themeTimelineTrackColor = themeColors.playerTimelineTrack.toCssColorString(),
            themeBufferingColor = themeColors.playerBuffering.toCssColorString(),
            themeBufferingTrackColor = themeColors.playerBuffering.copy(alpha = 0.35f).toCssColorString(),
            themeControlForegroundColor = themeColors.playerControlsForeground.toCssColorString(),
            themeSurfaceElevatedColor = themeColors.surfaceElevated.toCssColorString(),
            themeSurfaceCardColor = themeColors.surfaceCard.toCssColorString(),
            themeSurfacePopoverColor = themeColors.surfacePopover.toCssColorString(),
            themeTextPrimaryColor = themeColors.textPrimary.toCssColorString(),
            themeTextSecondaryColor = themeColors.textSecondary.toCssColorString(),
            themeTextMutedColor = themeColors.textMuted.toCssColorString(),
            themeBorderDefaultColor = themeColors.borderDefault.toCssColorString(),
            themeDangerColor = themeColors.danger.toCssColorString(),
        ),
        isPlaying = playbackSnapshot.isPlaying,
        isLoading = playbackSnapshot.isLoading,
        isLocked = playerControlsLocked,
        lockedOverlayVisible = lockedOverlayVisible,
        controlsVisible = controlsVisible && !playerControlsLocked,
        parentalWarnings = parentalWarnings,
        showParentalGuide = showParentalGuide,
        showSubmitIntro = isSeries &&
            playerSettingsUiState.introSubmitEnabled &&
            playerSettingsUiState.introDbApiKey.isNotBlank() &&
            !activeSubmitIntroImdbId().isNullOrBlank(),
        showVideoSettings = isIos,
        showSources = canStreamSources,
        showEpisodes = isSeries,
        showExternalPlayer = if (isDesktop) canOpenExternalPlayer() else args.onOpenInExternalPlayer != null,
        durationMs = playbackSnapshot.durationMs,
        positionMs = displayedPositionMs,
        bufferedPositionMs = playbackSnapshot.bufferedPositionMs.coerceAtLeast(0L),
        sourceIsLoading = sourceStreamsState.isAnyLoading,
        sourceFilters = sourceFilters,
        sourceItems = sourceItems,
        episodeItems = episodeItems,
        episodeSeasons = episodeSeasons,
        episodeStreamsVisible = episodeStreamsPanelState.showStreams,
        episodeStreamsIsLoading = episodeStreamsRepoState.isAnyLoading,
        selectedEpisodeLabel = selectedEpisodeLabel,
        episodeStreamFilters = episodeStreamFilters,
        episodeStreamItems = episodeStreamItems,
        blurUnwatchedEpisodes = metaScreenSettingsUiState.blurUnwatchedEpisodes,
        submitIntroSegmentType = submitIntroSegmentType,
        submitIntroContentKey = activeSubmitIntroContentKey(),
        submitIntroStartTime = submitIntroStartTimeStr,
        submitIntroEndTime = submitIntroEndTimeStr,
        isSubmitIntroSubmitting = isSubmitIntroSubmitting,
        submitIntroStatusMessage = submitIntroStatusMessage.orEmpty(),
        showP2pConsent = playerControlsPendingP2pSwitch != null,
        subtitleActiveTab = activeSubtitleTab.name,
        subtitleLanguageItems = playerControlSubtitleSelection.languages,
        subtitleOptionItems = playerControlSubtitleSelection.options,
        selectedSubtitleLanguageKey = playerControlSubtitleSelection.selectedLanguageKey,
        selectedSubtitleOptionId = playerControlSubtitleSelection.selectedOptionId,
        addonSubtitleItems = playerControlAddonSubtitles,
        isLoadingAddonSubtitles = isLoadingAddonSubtitles,
        selectedAddonSubtitleId = selectedAddonSubtitleId.orEmpty(),
        useCustomSubtitles = useCustomSubtitles,
        showCustomSubtitleStyleToggle = isAssSubtitleStyleActive && playerController?.supportsAssStyleCustomization == true,
        customSubtitleStylingEnabled = activeSubtitleStyle.appearance.customizeAss,
        subtitleStyle = activeSubtitleStyle,
        subtitleDelayMs = subtitleDelayMs,
        hasSelectedAddonSubtitle = selectedAddonSubtitle != null,
        subtitleAutoSyncCapturedPositionMs = subtitleAutoSyncState.capturedPositionMs ?: -1L,
        subtitleAutoSyncCues = playerControlAutoSyncCues,
        subtitleAutoSyncIsLoading = subtitleAutoSyncState.isLoading,
        subtitleAutoSyncErrorMessage = subtitleAutoSyncState.errorMessage.orEmpty(),
        closeModalsToken = playerControlsCloseModalsToken,
        modalNavigationAction = playerControlsModalNavigationAction,
        modalNavigationToken = playerControlsModalNavigationToken,
        submitIntroSuccessToken = playerControlsSubmitIntroSuccessToken,
        notificationMessage = playerNotificationMessage,
        notificationToken = playerNotificationToken,
        party = partyControls,
        badges = playerBadges,
        showOpeningOverlay = openingOverlayWanted,
        openingArtwork = background ?: poster,
        openingLogo = logo,
        openingTitle = title,
        openingMessage = if (playerSettingsUiState.showPlayerLoadingStatus) {
            sourceFailoverMessage ?: p2pInitialLoadingMessage ?: playerLoadingStatusMessage(
                showStatus = true,
                controllerReady = playerController != null,
                snapshot = playbackSnapshot,
            )
        } else null,
        openingProgress = p2pInitialLoadingProgress,
        skipPromptVisible = nativeSkipInterval != null && !playerControlsLocked,
        skipPromptLabel = if (nativeSkipAction?.skipsToPostCredits == true) {
            stringResource(Res.string.player_skip_to_post_credits)
        } else {
            skipPromptLabel(nativeSkipInterval?.type)
        },
        skipPromptStartMs = ((nativeSkipInterval?.startTime ?: 0.0) * 1000).toLong().coerceAtLeast(0L),
        skipPromptEndMs = nativeSkipAction?.targetMs?.coerceAtLeast(0L) ?: 0L,
        skipPromptDismissed = skipIntervalDismissed,
        nextEpisodeVisible = nextEpisodeForControls != null &&
            (!playerControlsLocked || stillWatchingCountdown != null) &&
            (!isOffline || isNextEpisodeAvailableOffline),
        nextEpisodeHeaderLabel = stringResource(
            when {
                stillWatchingCountdown != null -> Res.string.player_still_watching_title
                episodeCard?.isPrevious == true -> Res.string.player_previous_episode
                else -> Res.string.player_next_episode
            },
        ),
        nextEpisodeTitle = nextEpisodeForControls?.let {
            stringResource(
                Res.string.compose_player_episode_title_format,
                it.season,
                it.episode,
                it.title,
            )
        }.orEmpty(),
        nextEpisodeThumbnail = nextEpisodeForControls?.thumbnail.orEmpty(),
        nextEpisodeThumbnailBlurred = metaScreenSettingsUiState.blurUnwatchedEpisodes && nextEpisodeForControls?.isWatched == false,
        nextEpisodeStatus = nextEpisodeStatus,
        nextEpisodeActionLabel = if (nextEpisodeForControls?.hasAired == true) {
            stringResource(Res.string.detail_btn_play)
        } else {
            stringResource(Res.string.player_next_episode_unaired)
        },
        nextEpisodePlayable = canPlayNextEpisode,
        sleepTimerLabel = stringResource(Res.string.player_sleep_timer),
        sleepTimerPanelTitle = stringResource(Res.string.player_sleep_timer),
        sleepTimerOffLabel = stringResource(Res.string.player_sleep_timer_off),
        sleepTimer15Label = stringResource(Res.string.player_sleep_timer_15),
        sleepTimer30Label = stringResource(Res.string.player_sleep_timer_30),
        sleepTimer45Label = stringResource(Res.string.player_sleep_timer_45),
        sleepTimer60Label = stringResource(Res.string.player_sleep_timer_60),
        sleepTimer90Label = stringResource(Res.string.player_sleep_timer_90),
        sleepTimerEndLabel = stringResource(Res.string.player_sleep_timer_end),
        sleepTimerStopAfterLabel = sleepTimerStopAfterText,
        sleepTimerShortcutLabel = stringResource(Res.string.player_sleep_timer_shortcut),
        sleepTimerOption = sleepTimer.option.wire,
        sleepTimerStopAfter = sleepTimer.stopAfterEpisode,
        sleepTimerRemainingLabel = sleepTimerClockLabel,
        sleepTimerFading = sleepTimer.phase == SleepTimerPhase.Fading,
        sleepTimerActive = sleepTimer.phase != SleepTimerPhase.Idle || sleepTimer.stopAfterEpisode,
        seekBackLabel = stringResource(Res.string.compose_player_seek_back_10),
        replayCaptionsLabel = stringResource(Res.string.player_replay_with_captions),
        canReplayCaptions = canReplayCaptions,
        subtitleDisplay = PlayerControlSubtitleDisplay(subtitlesVisible, subtitleMenuReadyToken),
        nextEpisodeExitLabel = if (stillWatchingCountdown != null) {
            stringResource(Res.string.player_still_watching_exit)
        } else {
            ""
        },
    )
    val gestureCallbacks = rememberSurfaceGestureCallbacks()
    val fold = LocalFold.current?.takeIf { !isInPip }
    val videoModifier = if (fold != null) Modifier.fillMaxWidth().height(fold.top) else Modifier.fillMaxSize()
    val panelModifier = if (fold != null) Modifier.fillMaxSize().padding(top = fold.bottom) else Modifier.fillMaxSize()
    val playbackGesturesEnabled = !isDesktop && !isInPip && initialLoadCompleted && errorMessage == null
    val enableSurfaceGestures = !isDesktop && !isInPip

    BindAutoSyncRuntimeEffects() // AutoSync hook

    Box(
        modifier = Modifier
            .fillMaxSize()
            .padding(end = partyPanelInset)
            .clipToBounds()
            .onSizeChanged { layoutSize = it }
            .then(
                if (enableSurfaceGestures) {
                    Modifier
                        .playerSurfaceTapGestures(
                            layoutSize = layoutSize,
                            playbackGesturesEnabled = playbackGesturesEnabled,
                            playerControlsLockedState = gestureCallbacks.playerControlsLocked,
                            onSurfaceTap = gestureCallbacks.onSurfaceTap,
                            onSurfaceDoubleTap = gestureCallbacks.onSurfaceDoubleTap,
                            activateHoldToSpeedState = gestureCallbacks.activateHoldToSpeed,
                            deactivateHoldToSpeedState = gestureCallbacks.deactivateHoldToSpeed,
                            revealLockedOverlayState = gestureCallbacks.revealLockedOverlay,
                        )
                        .playerSurfaceDragGestures(
                            gestureController = gestureController,
                            layoutSize = layoutSize,
                            playbackGesturesEnabled = playbackGesturesEnabled,
                            sideGestureSystemEdgeExclusionPx = sideGestureSystemEdgeExclusionPx,
                            horizontalSeekSystemEdgeExclusionPx = horizontalSeekSystemEdgeExclusionPx,
                            playerControlsLockedState = gestureCallbacks.playerControlsLocked,
                            touchGesturesEnabledState = gestureCallbacks.touchGesturesEnabled,
                            isHoldToSpeedGestureActiveState = gestureCallbacks.isHoldToSpeedGestureActive,
                            currentPositionMsState = gestureCallbacks.currentPositionMs,
                            currentDurationMsState = gestureCallbacks.currentDurationMs,
                            deactivateHoldToSpeedState = gestureCallbacks.deactivateHoldToSpeed,
                            showHorizontalSeekPreviewState = gestureCallbacks.showHorizontalSeekPreview,
                            showBrightnessFeedbackState = gestureCallbacks.showBrightnessFeedback,
                            showVolumeFeedbackState = gestureCallbacks.showVolumeFeedback,
                            clearLiveGestureFeedbackState = gestureCallbacks.clearLiveGestureFeedback,
                            revealLockedOverlayState = gestureCallbacks.revealLockedOverlay,
                            commitHorizontalSeekState = gestureCallbacks.commitHorizontalSeek,
                        )
                } else {
                    Modifier
                }
            ),
    ) {
        val playbackKey = activePlaybackKey
        val sourcePlaybackKey = playbackKey.copy(playbackEngine = null)

        val resolvedAutoEngineState = remember(sourcePlaybackKey) {
            mutableStateOf<AndroidPlaybackEngine?>(null)
        }
        if (!initialLoadCompleted || resolvedAutoEngineState.value == null) {
            resolvedAutoEngineState.value = resolveAutoPlaybackEngine(
                playbackEngineSetting = playerSettingsUiState.androidPlaybackEngine,
                videoId = activeVideoId,
                streamFilename = activeTorrentFilename ?: activeStreamFilename,
                streamName = activeStreamTitle,
                streamDescription = activeStreamSubtitle,
                contentTitle = title,
                genres = playerMeta?.genres.orEmpty(),
                country = playerMeta?.country,
            )
        }
        val resolvedAutoEngine = resolvedAutoEngineState.value

        var trackersPrepared by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            val media = currentTrackingMedia()
            if (media.hasResolvableIdentity) {
                TrackingScrobbleCoordinator.preparePlayback(
                    media = media,
                    progressPercent = ((initialProgressFraction ?: 0f) * 100f).toDouble(),
                )
            }
            trackersPrepared = true
        }

        if (renderPlayerSurface && trackersPrepared) {
            val surfaceSource = currentPlayerSurfaceSource
            val sourceAvailable = surfaceSource != null
            // Resume and track effects identify a torrent by its logical URL, even after it resolves to HTTP.
            val controllerSourceUrl = activeSourceUrl.takeIf { sourceAvailable }
            androidx.compose.runtime.CompositionLocalProvider(
                LocalStartupSubtitlePlan provides startupSubtitleSelection,
            ) {
                PlatformPlayerSurface(
                    sourceUrl = surfaceSource?.sourceUrl.orEmpty(),
                sourceAvailable = sourceAvailable,
                sourceAudioUrl = surfaceSource?.sourceAudioUrl,
                sourceHeaders = surfaceSource?.sourceHeaders.orEmpty(),
                sourceResponseHeaders = surfaceSource?.sourceResponseHeaders.orEmpty(),
                clearKeys = surfaceSource?.clearKeys,
                externalSubtitles = surfaceSource?.externalSubtitles.orEmpty(),
                streamType = surfaceSource?.streamType,
                modifier = videoModifier,
                playWhenReady = shouldPlay && sourceAvailable,
                initialPositionMs = surfaceSource?.initialPositionMs,
                initialProgressFraction = surfaceSource?.initialProgressFraction,
                initialPositionRequestKey = surfaceSource?.initialPositionRequestKey,
                resizeMode = if (partyPanelInset > 0.dp) PlayerResizeMode.Fit else resizeMode,
                playbackEngine = playbackEngineOverride ?: resolvedAutoEngine,
                useNativeController = true,
                playerControlsState = playerControlsState,
                onPlayerControlsAction = { action -> handlePlayerControlsAction(action) },
                onPlayerControlsEvent = { type, value -> handlePlayerControlsEvent(type, value) },
                onPlayerControlsScrubChange = { positionMs ->
                    handlePlayerControlsScrubChange(positionMs)
                    true
                },
                onPlayerControlsScrubFinished = { positionMs ->
                    handlePlayerControlsScrubFinished(positionMs)
                    true
                },
                onInitialPositionHandled = { key, handled ->
                    if (key == currentInitialPositionRequestKey()) {
                        initialSeekApplied = handled
                    }
                },
                onControllerReady = { controller ->
                    playerController = controller.takeIf { sourceAvailable }
                    playerLifecycleController = controller
                    playerControllerSourceUrl = controllerSourceUrl
                },
                onSnapshot = { snapshot ->
                    if (!updatePlaybackSnapshot(snapshot)) return@PlatformPlayerSurface
                    refreshAudioTracksIfChanged()
                    if (!snapshot.isLoading) {
                        initialLoadCompleted = true
                        announceSourceFailoverIfPending()
                    }
                    if (snapshot.isPlaying && !snapshot.isLoading) UsenetPlayback.onFirstFrame(activeSourceUrl)
                    checkForPlaceholderSource(snapshot)
                    if (snapshot.isEnded) {
                        shouldPlay = false
                        controlsVisible = !playerControlsLocked
                    }
                },
                onError = { message ->
                    if (message != null) endCaptionReplay(restore = true)
                    if (message != null && tryRefreshExpiredLinkAfterError(message)) {
                        return@PlatformPlayerSurface
                    }
                    if (message != null && tryNextUsenetReleaseAfterError(message)) {
                        return@PlatformPlayerSurface
                    }
                    if (message != null && tryFallbackToNextSourceAfterError(message)) {
                        return@PlatformPlayerSurface
                    }
                    if (message != null && !isDesktop && maybeFailoverPlaybackEngine(resolvedAutoEngine)) {
                        return@PlatformPlayerSurface
                    }
                    val audioDrmError = message?.startsWith(AUDIO_DRM_ERROR_PREFIX) == true
                    val displayMessage = message?.removePrefix(AUDIO_DRM_ERROR_PREFIX)
                    audioOnlyFallbackAvailable = audioDrmError
                    errorMessage = if (audioDrmError && displayMessage != null) {
                        "$displayMessage\n\n$audioUnavailableHint"
                    } else {
                        message
                    }
                    if (message != null) {
                        emitAddonPlayerEvent(com.nuvio.app.features.addons.AddonPlayerAction.STOP)
                        scrubbingPositionMs = null
                        controlsVisible = !playerControlsLocked
                        removeFailedStreamFromCache()
                    }
                },
            )
            }
        }

        AnimatedVisibility(
            visible = (!isDesktop || playerSurfaceSourceUrl == null) && playerSettingsUiState.pauseOverlayEnabled && pausedOverlayVisible && !controlsVisible && !playerControlsLocked && !isInPip && !isMinimized && fold == null,
            enter = fadeIn(animationSpec = tween(durationMillis = 220)),
            exit = fadeOut(animationSpec = tween(durationMillis = 180)),
        ) {
            PauseMetadataOverlay(
                title = title,
                logo = logo,
                isEpisode = isEpisode,
                seasonNumber = activeSeasonNumber,
                episodeNumber = activeEpisodeNumber,
                episodeTitle = activeEpisodeTitle,
                pauseDescription = activePauseDescription ?: activeStreamSubtitle,
                providerName = activeProviderName,
                metrics = metrics,
                horizontalSafePadding = horizontalSafePadding,
                modifier = Modifier.fillMaxSize(),
            )
        }

        if (!isDesktop && !isMinimized) {
            RenderPlayerControls(
                displayedPositionMs = displayedPositionMs,
                isEpisode = isEpisode,
                folded = fold != null,
                modifier = panelModifier,
            )
        }
        if (!isMinimized) {
            Box(modifier = videoModifier) {
                RenderPlaybackOverlays(
                    runtime = runtime,
                    displayedPositionMs = displayedPositionMs,
                    currentGestureFeedback = currentGestureFeedback,
                    p2pInitialLoadingMessage = p2pInitialLoadingMessage,
                    p2pInitialLoadingProgress = p2pInitialLoadingProgress,
                    showP2pRebufferStats = showP2pRebufferStats,
                    p2pRebufferMessage = p2pRebufferMessage,
                    p2pRebufferProgress = p2pRebufferProgress,
                    suppressOpeningOverlay = isDesktop && playerSurfaceSourceUrl != null,
                    folded = fold != null,
                )
            }
        }
    }
    if (!isMinimized) {
        Box(modifier = panelModifier) {
            if (!isDesktop) {
                RenderParty(
                    runtime = runtime,
                    panelWidth = partyPanelWidth,
                    modal = !dockPartyPanel,
                    panelVisible = showPartyPanel && !isInPip,
                )
            }
            RenderPlayerModals()
        }
    }
}

@Composable
private fun p2pConnectingPhaseLabel(phase: String): String = when (phase) {
    "add_magnet" -> org.jetbrains.compose.resources.stringResource(
        nuvio.composeapp.generated.resources.Res.string.player_torrent_fetching_metadata,
    )
    "prepare_stream", "attach_route" -> org.jetbrains.compose.resources.stringResource(
        nuvio.composeapp.generated.resources.Res.string.player_torrent_preparing_stream,
    )
    else -> org.jetbrains.compose.resources.stringResource(
        nuvio.composeapp.generated.resources.Res.string.player_torrent_starting_engine,
    )
}

private val PlayerScreenRuntime.activeAddonLogo: String?
    get() = addonsUiState.addons.firstNotNullOfOrNull { addon ->
        addon.manifest?.takeIf { addon.streamAddonInstanceId(it.id) == activeProviderAddonId }?.logoUrl
    }

private fun PlayerScreenRuntime.currentInitialPositionRequestKey(): String? {
    val positionMs = activeInitialPositionMs.takeIf { it > 0L }
    val start = positionMs?.toString()
        ?: activeInitialProgressFraction?.takeIf { it > 0f }?.let { "f$it" }
        ?: return null
    return "$activePlaybackIdentity:${activeVideoId.orEmpty()}:$start"
}

@Composable
private fun PlayerScreenRuntime.RenderPlayerControls(
    displayedPositionMs: Long,
    isEpisode: Boolean,
    folded: Boolean,
    modifier: Modifier,
) {
    val isInPip = rememberIsInPictureInPicture()
    val partyState by PartyRepository.state.collectAsStateWithLifecycle()
    val partyActive = partyState.party != null
    val playerBadges = if (isDesktop) emptyList() else rememberPlayerBadges()
    val offlineIndex = rememberOfflineDownloadIndex()
    val networkStatus by NetworkStatusRepository.uiState.collectAsStateWithLifecycle()
    val isOffline = networkStatus.isNoInternet
    val canStreamSources = !isOffline && activeVideoId != null
    val effectiveSourcesLabel = stringResource(
        if (activeSourceUrl.startsWith("file:") && canStreamSources) Res.string.stream_instead else Res.string.compose_player_sources,
    )
    val isNextEpisodeAvailableOffline = nextEpisodeInfo?.let { info ->
        offlineIndex.hasFor(parentMetaId, info.season, info.episode, info.videoId)
    } == true
    val canPlayNextEpisode = nextEpisodeInfo?.hasAired == true && (!isOffline || isNextEpisodeAvailableOffline)
    LaunchedEffect(folded) {
        if (folded) {
            controlsVisible = true
            showParentalGuide = false
        }
    }
    AnimatedVisibility(
        visible = (controlsVisible || folded || showParentalGuide) && !playerControlsLocked && !isInPip &&
            !(folded && isPanelOpen),
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        PlayerControlsShell(
            title = title,
            streamTitle = activeStreamTitle,
            providerName = activeProviderName,
            seasonNumber = activeSeasonNumber,
            episodeNumber = activeEpisodeNumber,
            episodeTitle = activeEpisodeTitle,
            playbackSnapshot = playbackSnapshot,
            displayedPositionMs = displayedPositionMs,
            metrics = metrics,
            resizeMode = resizeMode,
            isLocked = playerControlsLocked,
            useLegacyLayout = playerSettingsUiState.useLegacyPlayerLayout,
            showRemainingTime = showRemainingTime,
            onRuntimeClick = { showRemainingTime = !showRemainingTime },
            releaseInfo = metaUiState.meta?.takeIf { it.id == parentMetaId }?.releaseInfo,
            badges = playerBadges,
            // The title details stay hidden for the whole segment, so the skip button returning with the controls does not cover them.
            hideDetails = activeSkipInterval != null,
            onNextEpisodeClick = if (canPlayNextEpisode && !nextEpisodeAutoPlaySearching && nextEpisodeAutoPlayCountdown == null) {
                {
                    if (!partyBlocksControl()) playNextEpisode()
                }
            } else null,
            onInteraction = { controlsActivityTick += 1 },
            showPlaybackControls = controlsVisible,
            onLockToggle = {
                if (playerControlsLocked) unlockPlayerControls() else lockPlayerControls()
            },
            onBack = { requestBack() },
            onOpenShow = if (isDesktop) {
                { requestBack(PlayerExitTarget.Show(type = parentMetaType, id = parentMetaId, title = title)) }
            } else {
                null
            },
            onOpenEpisode = if (isDesktop && activeSeasonNumber != null && activeEpisodeNumber != null) {
                {
                    requestBack(
                        PlayerExitTarget.Episode(
                            type = parentMetaType,
                            id = parentMetaId,
                            title = title,
                            videoId = activeVideoId,
                            seasonNumber = activeSeasonNumber,
                            episodeNumber = activeEpisodeNumber,
                        ),
                    )
                }
            } else {
                null
            },
            onPartyClick = if (PartyRepository.available.collectAsStateWithLifecycle().value) {
                { openPartyPanel() }
            } else {
                null
            },
            partyActive = partyActive,
            onTogglePlayback = { togglePlayback() },
            onSeekBack = { seekBy(-10_000L) },
            onSeekForward = { seekBy(10_000L) },
            onReplayWithCaptions = { replayMissedLineWithCaptions() },
            showCaptionReplay = canReplayCaptions,
            onResizeModeClick = { cycleResizeMode() },
            onSpeedClick = { cyclePlaybackSpeed() },
            onSubtitleClick = {
                endCaptionReplay(restore = true)
                refreshTracks()
                showSubtitleModal = true
            },
            onSubtitleLongClick = { toggleSubtitlesFromControls() },
            onAudioClick = {
                refreshTracks()
                showAudioModal = true
            },
            onVideoSettingsClick = if (isIos) {
                {
                    showVideoSettingsModal = true
                    controlsVisible = true
                }
            } else {
                null
            },
            onSourcesClick = if (canStreamSources) { { openSourcesPanel() } } else null,
            sourcesLabel = effectiveSourcesLabel,
            onEpisodesClick = if (isSeries) { { openEpisodesPanel() } } else null,
            chapters = chapters,
            onChaptersClick = if (chapters.isNotEmpty()) { { openChaptersPanel() } } else null,
            onOpenInExternalPlayer = args.onOpenInExternalPlayer
                // External players cannot be handed ClearKey keys.
                ?.takeUnless { ServerStreams.isServerSourceId(activeProviderAddonId) || activeStream?.behaviorHints?.clearKeys != null }
                ?.let { openExternal ->
                {
                    val loadedSubtitles = addonSubtitles
                        .takeIf { it.isNotEmpty() }
                        ?.map { sub ->
                            SubtitleInput(
                                url = sub.url,
                                name = buildString {
                                    if (!sub.addonName.isNullOrBlank()) append("[${sub.addonName}] ")
                                    append(sub.display)
                                },
                                lang = sub.language,
                            )
                        }
                    PlayerStreamsRepository.pauseSearchForPlayback()
                    openExternal(
                        ExternalPlayerPlaybackRequest(
                            sourceUrl = activeSourceUrl,
                            title = title,
                            streamTitle = activeStreamTitle,
                            sourceHeaders = activeSourceHeaders,
                            resumePositionMs = playbackSnapshot.positionMs,
                            durationMs = playbackSnapshot.durationMs.takeIf { it > 0L },
                            playbackSession = playbackSession,
                            subtitles = loadedSubtitles,
                            season = activeSeasonNumber,
                            episode = activeEpisodeNumber,
                            episodeTitle = activeEpisodeTitle,
                            contentEndSeconds = contentEndMarkerIntervals().creditsStartSeconds(),
                        ),
                    )
                }
            },
            onSubmitIntroClick = if (
                isSeries &&
                playerSettingsUiState.introSubmitEnabled &&
                playerSettingsUiState.introDbApiKey.isNotBlank()
            ) {
                { showSubmitIntroModal = true }
            } else {
                null
            },
            onSwitchEngineClick = if (playerController?.playbackEngine != null) {
                { showSwitchEngineConfirm = true }
            } else {
                null
            },
            onStreamInfoClick = { openStreamInfo() },
            parentalWarnings = parentalWarnings,
            showParentalGuide = showParentalGuide,
            onParentalGuideAnimationComplete = { showParentalGuide = false },
            onScrubChange = { positionMs ->
                isScrubbingTimeline = true
                scrubbingPositionMs = positionMs
            },
            onScrubFinished = { positionMs -> finishTimelineSeek(positionMs) },
            horizontalSafePadding = horizontalSafePadding,
            modifier = modifier,
            foldLayout = folded,
            gestureController = gestureController,
            onWake = {
                controlsVisible = true
                controlsActivityTick += 1
            },
        )
    }
    AnimatedVisibility(
        visible = folded && playerControlsLocked && !isInPip,
        enter = fadeIn(),
        exit = fadeOut(),
    ) {
        FoldLockedControls(
            onUnlock = { unlockPlayerControls() },
            modifier = modifier,
        )
    }
}

internal fun releasePlayerBeforeNavigation(
    releasePlayer: (
        onReleased: () -> Unit,
        onReleaseFailed: (String) -> Unit,
    ) -> Unit,
    navigateBack: () -> Unit,
    onReleaseFailed: (String) -> Unit = {},
) {
    releasePlayer(navigateBack, onReleaseFailed)
}

internal fun releaseRetainedPlayerBeforeNavigation(
    controller: PlayerEngineController?,
    navigateBack: () -> Unit,
    onReleaseFailed: (String) -> Unit = {},
) {
    if (controller == null) {
        navigateBack()
    } else {
        controller.releaseBeforeNavigation(navigateBack, onReleaseFailed)
    }
}

internal fun PlayerScreenRuntime.shouldMinimizeOnBack(): Boolean =
    shouldMinimizePlayerOnBack(
        miniPlayerSupported = args.onMinimize != null,
        hasError = errorMessage != null,
        isEnded = playbackSnapshot.isEnded,
        isPlaying = playbackSnapshot.isPlaying,
        shouldPlay = shouldPlay,
        initialLoadCompleted = initialLoadCompleted,
    )

/** True while this player is the full-screen surface, so it may take keyboard and gamepad input. */
internal fun playerOwnsControllerInput(isMinimized: Boolean, isInPictureInPicture: Boolean): Boolean =
    !isMinimized && !isInPictureInPicture

internal fun PlayerScreenRuntime.closeModalsForMiniPlayer() {
    controlsVisible = false
    playerControlsCloseModalsToken += 1
    nativeControlsModalOpen = false
    playerControlsPendingP2pSwitch = null
    pendingP2pSwitch = null
    showSourcesPanel = false
    showEpisodesPanel = false
    showChaptersPanel = false
    showAudioModal = false
    showSubtitleModal = false
    showVideoSettingsModal = false
    showStreamInfo = false
    showSubmitIntroModal = false
    showSwitchEngineConfirm = false
    showPartyPanel = false
}

internal fun PlayerScreenRuntime.requestMinimize(exitTarget: PlayerExitTarget? = null) {
    val minimize = args.onMinimize
    if (minimize == null || errorMessage != null || playbackSnapshot.isEnded) {
        requestClose(exitTarget)
        return
    }
    flushWatchProgress(TrackingScrobbleAction.START)
    closeModalsForMiniPlayer()
    args.onExitTarget(exitTarget)
    minimize()
}

internal fun PlayerScreenRuntime.requestClose(
    exitTarget: PlayerExitTarget? = null,
    afterClosed: (() -> Unit)? = null,
) {
    endCaptionReplay(restore = true)
    cancelSourceFailoverOnExit()
    seekProgressSyncJob?.cancel()
    seekProgressSyncJob = null
    flushWatchProgress()
    val exitingController = playerLifecycleController
    args.onBack { afterRelease, releaseFailed ->
        // Only a request the Back guard accepted gets here, so a duplicate request that is turned
        // away cannot replace the target of the exit that is already under way.
        args.onExitTarget(exitTarget)
        val releaseAttemptId = playerReleaseSurfaceRetention.begin()
        try {
            releaseRetainedPlayerBeforeNavigation(
                controller = exitingController,
                navigateBack = {
                    if (!playerReleaseSurfaceRetention.finish(releaseAttemptId)) {
                        return@releaseRetainedPlayerBeforeNavigation
                    }
                    if (playerLifecycleController === exitingController) {
                        playerLifecycleController = null
                    }
                    if (playerController === exitingController) {
                        playerController = null
                    }
                    closedWatchProgressFlushed = true
                    afterRelease()
                    afterClosed?.invoke()
                },
                onReleaseFailed = { message ->
                    if (!playerReleaseSurfaceRetention.finish(releaseAttemptId)) {
                        return@releaseRetainedPlayerBeforeNavigation
                    }
                    errorMessage = message
                    args.onSessionCloseFailed?.invoke()
                    releaseFailed(message)
                },
            )
        } catch (failure: Throwable) {
            playerReleaseSurfaceRetention.finish(releaseAttemptId)
            throw failure
        }
    }
}

internal fun PlayerScreenRuntime.requestBack(exitTarget: PlayerExitTarget? = null) {
    if (shouldMinimizeOnBack()) {
        requestMinimize(exitTarget)
        return
    }
    requestClose(exitTarget)
}

internal fun PlayerScreenRuntime.handlePlayerControlsAction(action: PlayerControlsAction): Boolean {
    playerControlsLog.d { "action=$action ${playerControlLogContext()}" }
    when (action) {
        PlayerControlsAction.ToggleChrome -> {
            if (playerControlsLocked) {
                revealLockedOverlay()
            } else {
                controlsVisible = !controlsVisible
            }
        }
        PlayerControlsAction.RevealLockedOverlay -> revealLockedOverlay()
        PlayerControlsAction.Back -> requestBack()
        PlayerControlsAction.Minimize -> requestMinimize()
        PlayerControlsAction.Close -> requestClose()
        PlayerControlsAction.TogglePlayback -> return toggleFromNativeControls()
        PlayerControlsAction.KeyboardTogglePlayback -> return toggleFromNativeControls(revealControls = false)
        PlayerControlsAction.SeekBack -> return seekFromNativeControls(-10_000L)
        PlayerControlsAction.KeyboardSeekBack -> return seekFromNativeControls(-10_000L, revealControls = false)
        PlayerControlsAction.SeekForward -> return seekFromNativeControls(10_000L)
        PlayerControlsAction.KeyboardSeekForward -> return seekFromNativeControls(10_000L, revealControls = false)
        PlayerControlsAction.KeyboardVolumeDown,
        PlayerControlsAction.KeyboardVolumeUp -> {
            return false
        }
        PlayerControlsAction.ResizeMode -> cycleResizeMode()
        PlayerControlsAction.Speed -> cyclePlaybackSpeed()
        PlayerControlsAction.Subtitles -> {
            endCaptionReplay(restore = true)
            refreshTracks()
            showSubtitleModal = true
        }
        PlayerControlsAction.Audio -> {
            refreshTracks()
            showAudioModal = true
        }
        PlayerControlsAction.Sources -> {
            prepareSourcesForPlayerControls()
        }
        PlayerControlsAction.Episodes -> {
            prepareEpisodesForPlayerControls()
        }
        PlayerControlsAction.OpenExternalPlayer -> openInExternalPlayer()
        PlayerControlsAction.SubmitIntro -> {
            submitIntroStatusMessage = null
        }
        PlayerControlsAction.LockToggle -> {
            if (playerControlsLocked) unlockPlayerControls() else lockPlayerControls()
        }
        PlayerControlsAction.VideoSettings -> {
            if (isIos) {
                showVideoSettingsModal = true
                controlsVisible = true
            }
        }
        PlayerControlsAction.PictureInPicture -> {
            togglePlayerPictureInPicture()
        }
        PlayerControlsAction.DoubleTapSeekBack -> {
            prepareDoubleTapSeekForNativeFallback(PlayerSeekDirection.Backward)
            return false
        }
        PlayerControlsAction.DoubleTapSeekForward -> {
            prepareDoubleTapSeekForNativeFallback(PlayerSeekDirection.Forward)
            return false
        }
        PlayerControlsAction.ReplayWithCaptions -> {
            if (!canReplayCaptions) return false
            replayMissedLineWithCaptions()
            return true
        }
    }
    return true
}

/** One step when a saved episode cannot be played. A party seek already happened inside the first call. */
private fun PlayerScreenRuntime.seekAfterDeclinedDownload(offsetMs: Long) {
    if (!seekFromNativeControls(offsetMs, revealControls = false)) {
        playerController?.seekBy(offsetMs)
    }
}

private fun PlayerScreenRuntime.selectBuiltInSubtitleFromControls(index: Int) {
    val wasCustom = useCustomSubtitles
    playerControlsLog.d {
        "selectBuiltInSubtitleTrack index=$index wasCustom=$wasCustom tracks=${availableSubtitleTracks.size} ${playerControlLogContext()}"
    }
    // A server source lists its own subtitle tracks, which the server switches.
    if (serverSubtitleTracks.isNotEmpty() && index >= 0) {
        selectServerSubtitleTrack(index)
        return
    }
    isUserExplicitSubtitleSelection = true
    preferredSubtitleSelectionApplied = true
    if (index >= 0 && subtitleTracks.none { it.index == index }) {
        playerController?.getSubtitleTracks()?.let { refreshed ->
            if (refreshed.isNotEmpty()) subtitleTracks = refreshed
        }
    }
    selectedSubtitleIndex = index
    selectedAddonSubtitleId = null
    useCustomSubtitles = false
    subtitlesVisible = index >= 0
    playerController?.setSubtitleVisible(subtitlesVisible)
    persistInternalSubtitlePreference(subtitleTracks.firstOrNull { it.index == index })
    if (wasCustom) {
        playerController?.clearExternalSubtitleAndSelect(index)
    } else {
        playerController?.selectSubtitleTrack(index)
    }
    if (hasBurnedInServerSubtitle) clearServerSubtitleTrack()
}

private fun PlayerScreenRuntime.selectAddonSubtitleFromControls(index: Int) {
    val addon = visibleAddonSubtitles.getOrNull(index) ?: return
    playerControlsLog.d {
        "selectAddonSubtitle index=$index addonId=${addon.id} language=${addon.language} ${playerControlLogContext()}"
    }
    isUserExplicitSubtitleSelection = true
    selectedAddonSubtitleId = addon.selectionKey
    selectedSubtitleIndex = -1
    useCustomSubtitles = true
    preferredSubtitleSelectionApplied = true
    subtitlesVisible = true
    playerController?.setSubtitleVisible(true)
    persistAddonSubtitlePreference(addon)
    attachSelectedAddonSubtitleWithAutoSync(addon.url)
    if (hasBurnedInServerSubtitle) clearServerSubtitleTrack()
}

private fun PlayerScreenRuntime.applyRuntimeSubtitleToggle() {
    val trackSelected = selectedSubtitleIndex >= 0 || !selectedAddonSubtitleId.isNullOrBlank()
    when (
        nextSubtitleToggle(
            replayActive = captionReplayWindow != null,
            visible = subtitlesVisible,
            trackSelected = trackSelected,
        )
    ) {
        SubtitleToggle.Hide -> {
            if (captionReplayWindow != null) endCaptionReplay(restore = true)
            subtitlesVisible = false
            playerController?.setSubtitleVisible(false)
        }
        SubtitleToggle.Show -> {
            if (captionReplayWindow != null) endCaptionReplay(restore = true)
            subtitlesVisible = true
            playerController?.setSubtitleVisible(true)
        }
        SubtitleToggle.SelectTrack -> {
            when (
                val option = firstSubtitleToggleSelection(
                    tracks = subtitleTracks,
                    addons = visibleAddonSubtitles,
                    preferredLanguages = preferredSubtitleTargetsForSettings(playerSettingsUiState),
                    showOnlyPreferredLanguages = subtitleStyle.showOnlyPreferredLanguages,
                )
            ) {
                is SubtitleSelectionOption.BuiltIn -> selectBuiltInSubtitleFromControls(option.track.index)
                is SubtitleSelectionOption.Addon ->
                    selectAddonSubtitleFromControls(visibleAddonSubtitles.indexOf(option.subtitle))
                null -> Unit
            }
        }
    }
}

internal fun PlayerScreenRuntime.handlePlayerControlsEvent(type: String, value: Double): Boolean {
    if (type.shouldLogPlayerControlsEvent()) {
        playerControlsLog.d { "event type=$type value=$value ${playerControlLogContext()}" }
    }
    captionReplayBeforeSubtitleEvent(type)
    when (type) {
        "subtitleMenuOpened" -> subtitleMenuReadyToken += 1
        "playbackStopped" -> endCaptionReplay(restore = true)
        "replaySeekCancelled" -> cancelCaptionReplaySeek(value.toLong())
        "tracksChanged" -> refreshTracks()
        "cursorActivity" -> {
            if (!playerControlsLocked && !args.isMinimized) {
                controlsVisible = true
                controlsActivityTick += 1
            }
        }
        "restoreMiniPlayer" -> {
            args.onRestoreMiniPlayer?.invoke()
        }
        "hideChrome" -> {
            controlsVisible = false
        }
        "keepChromeVisible" -> {
            controlsVisible = true
            controlsActivityTick += 1
        }
        "chromeInteraction" -> {
            if (value >= 0.5) {
                controlsVisible = true
                controlsActivityTick += 1
            }
        }
        "mediaPlay" -> applyNativePlaybackState(play = true)
        "mediaPause" -> applyNativePlaybackState(play = false)
        "mediaNext",
        "mediaPrevious" -> {
            val command = if (type == "mediaNext") MediaTrackCommand.NEXT else MediaTrackCommand.PREVIOUS
            when (
                resolveMediaTrackCommand(
                    command = command,
                    isSeries = isSeries,
                    hasPlayableNextEpisode = nextEpisodeInfo?.hasAired == true,
                    hasPlayablePreviousEpisode = resolvePlayablePreviousEpisode() != null,
                    isEpisodeSwitchInProgress = nextEpisodeAutoPlaySearching || nextEpisodeAutoPlayCountdown != null,
                )
            ) {
                MediaTrackResolution.SWITCH_NEXT_EPISODE -> {
                    if (!partyBlocksControl() && !playNextEpisode(onNoEpisodeSwitch = { seekAfterDeclinedDownload(10_000L) })) {
                        return seekFromNativeControls(10_000L, revealControls = false)
                    }
                }
                MediaTrackResolution.SWITCH_PREVIOUS_EPISODE -> {
                    if (!partyBlocksControl() && !playPreviousEpisode(onNoEpisodeSwitch = { seekAfterDeclinedDownload(-10_000L) })) {
                        return seekFromNativeControls(-10_000L, revealControls = false)
                    }
                }
                MediaTrackResolution.IGNORE_WHILE_SWITCHING -> Unit
                MediaTrackResolution.SEEK_FORWARD -> return seekFromNativeControls(10_000L, revealControls = false)
                MediaTrackResolution.SEEK_BACKWARD -> return seekFromNativeControls(-10_000L, revealControls = false)
            }
        }
        "setPlaybackState",
        "setPlaybackStateQuiet" -> {
            applyNativePlaybackState(play = value >= 0.5)
            if (type == "setPlaybackState") {
                controlsVisible = true
            }
        }
        "setPlaybackSpeed" -> {
            if (!isPartySynced) return false
            selectPlaybackSpeed(value.toFloat())
        }
        "streamInfo" -> refreshStreamInfo()
        "selectChapter" -> {
            selectChapter(value.toInt())
        }
        "reloadSources" -> {
            prepareSourcesForPlayerControls(forceRefresh = true)
        }
        "selectSource" -> {
            val streams = sourceStreamsState.groups.flatMap { it.streams }
            val stream = streams.getOrNull(value.toInt()) ?: return true
            if (requestP2pConsentForPlayerControls(stream = stream, episode = null)) return true
            switchToSource(stream)
            playerControlsCloseModalsToken += 1
        }
        "selectEpisode" -> {
            val episode = playerMetaVideos.getOrNull(value.toInt()) ?: return true
            if (selectDownloadedEpisodeForPlayback(
                    parentMetaId = parentMetaId,
                    episode = episode,
                    onDownloadedEpisodeSelected = { item, video -> switchToDownloadedEpisode(item, video) },
                )
            ) {
                playerControlsCloseModalsToken += 1
            } else if (!NetworkStatusRepository.uiState.value.isNoInternet) {
                requestEpisodeStreamsForPlayerControls(episode)
            }
        }
        "selectEpisodeStream" -> {
            val episode = episodeStreamsPanelState.selectedEpisode ?: return true
            val stream = episodeStreamsRepoState.groups.flatMap { it.streams }.getOrNull(value.toInt()) ?: return true
            if (requestP2pConsentForPlayerControls(stream = stream, episode = episode)) return true
            switchToEpisodeStream(stream, episode)
            playerControlsCloseModalsToken += 1
        }
        "backToEpisodes" -> {
            episodeStreamsPanelState = EpisodeStreamsPanelState()
            PlayerStreamsRepository.clearEpisodeStreams()
        }
        "reloadEpisodeStreams" -> {
            episodeStreamsPanelState.selectedEpisode?.let { requestEpisodeStreamsForPlayerControls(it, forceRefresh = true) }
        }
        "submitIntroSegment" -> {
            submitIntroSegmentType = when (value.toInt()) {
                1 -> "recap"
                2 -> "outro"
                else -> "intro"
            }
            submitIntroStatusMessage = null
        }
        "submitIntroStart" -> {
            val seconds = value.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            submitIntroStartTimeSec = seconds
            submitIntroStartTimeStr = formatPlayerControlsSeconds(seconds)
            submitIntroStatusMessage = null
        }
        "submitIntroEnd" -> {
            val seconds = value.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
            submitIntroEndTimeSec = seconds
            submitIntroEndTimeStr = formatPlayerControlsSeconds(seconds)
            submitIntroStatusMessage = null
        }
        "submitIntroCommit" -> submitIntroFromPlayerControls()
        "skipInterval" -> activeSkipInterval?.let { skipInterval(it) }
        "playNextEpisode" -> {
            if (stillWatchingCountdown != null) {
                if (!partyBlocksControl()) onStillWatchingContinue()
            } else if (nextEpisodeInfo?.hasAired == true && !nextEpisodeAutoPlaySearching && nextEpisodeAutoPlayCountdown == null) {
                if (!partyBlocksControl()) playNextEpisode()
            }
        }
        "sleepTimerOption" -> {
            val option = sleepTimerOptionFromControl(value) ?: return true
            selectSleepTimerOption(option)
        }
        "toggleStopAfterEpisode" -> toggleStopAfterThisEpisode()
        "exitStillWatching" -> exitFromStillWatching()
        "dismissNextEpisode" -> {
            if (stillWatchingCountdown != null) {
                exitFromStillWatching()
            } else {
                cancelNextEpisodeAutoPlay()
                nextEpisodeCardDismissed = true
                showNextEpisodeCard = false
            }
        }
        "enableP2pForPlayerControls" -> enableP2pForPlayerControls()
        "cancelP2pForPlayerControls" -> {
            playerControlsPendingP2pSwitch = null
        }
        "subtitleTab" -> {
            activeSubtitleTab = when (value.toInt()) {
                1 -> SubtitleTab.Addons
                2 -> SubtitleTab.Style
                else -> SubtitleTab.BuiltIn
            }
        }
        "selectBuiltInSubtitleTrack" -> selectBuiltInSubtitleFromControls(value.toInt())
        "toggleSubtitles" -> applyRuntimeSubtitleToggle()
        "selectAudioTrack" -> {
            // The controls webview sends the track id (trackIdValue); map it back
            // to the logical index that selectAudioTrack() expects (falling back to
            // treating the value as an index if no id matches).
            val requestedId = value.toInt()
            val index = audioTracks.firstOrNull { it.id == requestedId.toString() }?.index
                ?: audioTracks.firstOrNull { it.index == requestedId }?.index
                ?: requestedId
            playerControlsLog.d {
                "selectAudioTrack id=$requestedId index=$index tracks=${audioTracks.size} ${playerControlLogContext()}"
            }
            selectedAudioIndex = index
            persistAudioPreference(audioTracks.firstOrNull { it.index == index })
            playerController?.selectAudioTrack(index)
        }
        "selectAddonSubtitle" -> selectAddonSubtitleFromControls(value.toInt())
        "subtitleVisibility" -> {
            val visible = value != 0.0
            subtitlesVisible = visible
            playerController?.setSubtitleVisible(visible)
        }
        "subtitleDelayDelta" -> setSubtitleDelay((subtitleDelayMs + value.toInt()).coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS))
        "subtitleDelayReset" -> setSubtitleDelay(0)
        "subtitleAutoSyncCapture" -> captureSubtitleAutoSyncTime()
        "subtitleAutoSyncReload" -> loadSubtitleAutoSyncCues(force = true)
        "subtitleAutoSyncCue" -> {
            val cue = playerControlsNearestSubtitleCues().getOrNull(value.toInt()) ?: return true
            applySubtitleAutoSyncCue(cue)
        }
        "subtitleCustomStyleToggle" -> {
            if (isAssSubtitleStyleActive && playerController?.supportsAssStyleCustomization == true) {
                val assStyle = playerSettingsUiState.assSubtitleStyle
                PlayerSettingsRepository.setAssSubtitleStyle(
                    assStyle.copy(appearance = assStyle.appearance.copy(customizeAss = !assStyle.appearance.customizeAss)),
                )
            }
        }
        "subtitleFontSizeDelta" -> {
            updateActiveSubtitleStyle { style ->
                style.copy(fontSizeSp = (style.fontSizeSp + value.toInt()).coerceIn(subtitleFontSizeRangeSp))
            }
        }
        "subtitleOutlineToggle" -> {
            updateActiveSubtitleStyle { style -> style.copy(outlineEnabled = !style.outlineEnabled) }
        }
        "subtitleBoldToggle" -> {
            updateActiveSubtitleStyle { style -> style.copy(bold = !style.bold) }
        }
        "subtitleBottomOffsetDelta" -> {
            updateActiveSubtitleStyle { style ->
                style.copy(bottomOffset = (style.bottomOffset + value.toInt()).coerceIn(0, 200))
            }
        }
        "subtitleTextColor" -> {
            SubtitleColorSwatches.getOrNull(value.toInt())?.let { color ->
                updateActiveSubtitleStyle { style -> style.copy(textColor = color.copy(alpha = style.textColor.alpha)) }
            }
        }
        "subtitleOutlineColor" -> {
            SubtitleColorSwatches.getOrNull(value.toInt())?.let { color ->
                updateActiveSubtitleStyle { style -> style.copy(outlineColor = color) }
            }
        }
        "subtitleBackgroundColor" -> {
            SubtitleColorSwatches.getOrNull(value.toInt())?.let { color ->
                updateActiveSubtitleStyle { style -> style.copy(backgroundColor = color.copy(alpha = style.backgroundColor.alpha)) }
            }
        }
        "subtitleBackgroundOpacity" -> {
            val alpha = (value.toFloat() / 100f).coerceIn(0f, 1f)
            updateActiveSubtitleStyle { style -> style.copy(backgroundColor = style.backgroundColor.copy(alpha = alpha)) }
        }
        "subtitleFontImport" -> {
            subtitleFontImportFailed = false
            subtitleFontImportToken++
        }
        "subtitleFontRemove" -> {
            val fonts = SubtitleFonts.installed()
            fonts.getOrNull(value.toInt() - BuiltInSubtitleFonts.size)?.let { font ->
                SubtitleFonts.remove(font.id)
                subtitleFontsRevision++
                if (subtitleStyle.appearance.fontId == font.id) {
                    PlayerSettingsRepository.setSubtitleStyle(subtitleStyle.copy(appearance = subtitleStyle.appearance.copy(fontId = "default")))
                }
                val assStyle = playerSettingsUiState.assSubtitleStyle
                if (assStyle.appearance.fontId == font.id) {
                    PlayerSettingsRepository.setAssSubtitleStyle(assStyle.copy(appearance = assStyle.appearance.copy(fontId = "default")))
                }
            }
        }
        "subtitleTextOpacity" -> {
            val alpha = (value.toFloat() / 100f).coerceIn(0f, 1f)
            updateActiveSubtitleStyle { style -> style.copy(textColor = style.textColor.copy(alpha = alpha)) }
        }
        "subtitleFont" -> {
            val fonts = BuiltInSubtitleFonts + SubtitleFonts.installed().map { it.id }
            fonts.getOrNull(value.toInt())?.let { id ->
                updateActiveSubtitleStyle { style -> style.copy(appearance = style.appearance.copy(fontId = id)) }
            }
        }
        "subtitleShadowToggle" -> {
            updateActiveSubtitleStyle { style ->
                val appearance = style.appearance
                style.copy(appearance = appearance.copy(shadowEnabled = !appearance.shadowEnabled))
            }
        }
        "subtitleShadowOpacityDelta" -> {
            updateActiveSubtitleStyle { style ->
                val appearance = style.appearance
                style.copy(appearance = appearance.copy(shadowOpacity = (appearance.shadowOpacity + value.toInt()).coerceIn(0, 100)))
            }
        }
        "subtitleShadowSizeDelta" -> {
            updateActiveSubtitleStyle { style ->
                val appearance = style.appearance
                style.copy(appearance = appearance.copy(shadowSize = (appearance.shadowSize + value.toInt()).coerceIn(1, 8)))
            }
        }
        "subtitleStyleReset" -> updateActiveSubtitleStyle(SubtitleStyleState::resetAppearance)
        "parentalGuideComplete" -> {
            showParentalGuide = false
        }
        "nativeModalState" -> {
            if (playerOwnsControllerInput(args.isMinimized, pictureInPictureActive)) {
                nativeControlsModalOpen = value >= 0.5
            }
        }
        else -> return handlePartyControlsEvent(type, value)
    }
    return true
}

private fun PlayerScreenRuntime.updateActiveSubtitleStyle(
    transform: (SubtitleStyleState) -> SubtitleStyleState,
) {
    val updated = transform(activeSubtitleStyle)
    if (isAssSubtitleStyleActive) {
        PlayerSettingsRepository.setAssSubtitleStyle(updated)
    } else {
        PlayerSettingsRepository.setSubtitleStyle(updated)
    }
}

private const val PLAYER_VOLUME_STEP = 0.05f

/**
 * Executes keyboard/gamepad player commands. Registered through [PlayerControllerBridge] while the
 * player is on screen so the desktop key dispatcher and the spatial focus engine can drive playback.
 */
internal fun PlayerScreenRuntime.handlePlayerControllerCommand(command: PlayerCommand): Boolean =
    when (command) {
        PlayerCommand.SeekBack -> seekPlayerBy(-10_000L)
        PlayerCommand.SeekForward -> seekPlayerBy(10_000L)
        PlayerCommand.VolumeUp -> adjustPlayerVolume(PLAYER_VOLUME_STEP)
        PlayerCommand.VolumeDown -> adjustPlayerVolume(-PLAYER_VOLUME_STEP)
        PlayerCommand.TogglePlayback -> {
            // Updates shouldPlay, which drives playWhenReady on every platform.
            toggleFromNativeControls()
            true
        }
        PlayerCommand.ToggleChrome -> {
            controlsVisible = !controlsVisible
            true
        }
        PlayerCommand.Back -> {
            if (!dismissOpenPlayerOverlay()) {
                requestBack()
            }
            true
        }
        PlayerCommand.Subtitles -> {
            endCaptionReplay(restore = true)
            refreshTracks()
            showAudioModal = false
            showSourcesPanel = false
            showEpisodesPanel = false
            showChaptersPanel = false
            showSubtitleModal = true
            true
        }
        PlayerCommand.Audio -> {
            refreshTracks()
            showSubtitleModal = false
            showSourcesPanel = false
            showEpisodesPanel = false
            showChaptersPanel = false
            showAudioModal = true
            true
        }
        PlayerCommand.Episodes -> {
            if (!isSeries) return false
            showAudioModal = false
            showSubtitleModal = false
            openEpisodesPanel()
            true
        }
        PlayerCommand.Sources -> {
            if (activeVideoId == null) return false
            showAudioModal = false
            showSubtitleModal = false
            openSourcesPanel()
            true
        }
        PlayerCommand.NativeModalUp -> dispatchNativeModalNavigation("up")
        PlayerCommand.NativeModalDown -> dispatchNativeModalNavigation("down")
        PlayerCommand.NativeModalLeft -> dispatchNativeModalNavigation("left")
        PlayerCommand.NativeModalRight -> dispatchNativeModalNavigation("right")
        PlayerCommand.NativeModalSelect -> dispatchNativeModalNavigation("select")
        PlayerCommand.ReplayWithCaptions -> {
            if (!canReplayCaptions) return false
            replayMissedLineWithCaptions()
            true
        }
    }

private fun PlayerScreenRuntime.dispatchNativeModalNavigation(action: String): Boolean {
    if (!nativeControlsModalOpen && playerControlsPendingP2pSwitch == null) return false
    playerControlsModalNavigationAction = action
    playerControlsModalNavigationToken += 1
    return true
}

internal fun PlayerScreenRuntime.dismissNativeControlsModal() {
    nativeControlsModalOpen = false
    playerControlsPendingP2pSwitch = null
    playerControlsCloseModalsToken += 1
}

/**
 * True while any Compose or embedded native player overlay owns focus, so keyboard arrows/Enter
 * and gamepad D-pad/A operate the overlay instead of seeking or toggling playback underneath it.
 */
internal val PlayerScreenRuntime.hasOpenPlayerOverlay: Boolean
    get() = isPanelOpen ||
        showChaptersPanel ||
        showSwitchEngineConfirm ||
        pendingP2pSwitch != null ||
        playerControlsPendingP2pSwitch != null ||
        nativeControlsModalOpen

/**
 * Translates a controller event while the player is active.
 * - When an embedded native popup (audio, subtitles, speed, P2P consent, etc.) is open, D-pad
 *   navigation and A/Select are forwarded into the native controls WebView while B/Back closes it.
 * - When a Compose player modal, dialog, or side panel is open, directional navigation and
 *   A/Select yield (`false`) so Compose focus operates the overlay while B/Back dismisses it.
 */
internal fun PlayerScreenRuntime.handlePlayerControllerEvent(
    event: ControllerEvent,
    modalOpen: Boolean = hasOpenPlatformModal(),
    dispatch: (PlayerCommand) -> Boolean = PlayerControllerBridge::dispatch,
    onNavigateHandled: () -> Unit = ControllerSoundPlayer::playNavigate,
): Boolean {
    val composePanelOrDialogOpen = isPanelOpen ||
        showChaptersPanel ||
        showSwitchEngineConfirm ||
        pendingP2pSwitch != null
    val nativeModalOpen = (nativeControlsModalOpen || playerControlsPendingP2pSwitch != null) && !composePanelOrDialogOpen
    val composeOverlayOpen = composePanelOrDialogOpen || (modalOpen && !nativeModalOpen)
    val anyOverlayOpen = nativeModalOpen || composeOverlayOpen
    return when (event) {
        is ControllerEvent.Navigate -> {
            if (composeOverlayOpen) return false
            val command = if (nativeModalOpen) {
                when (event.direction) {
                    ControllerDirection.Left -> PlayerCommand.NativeModalLeft
                    ControllerDirection.Right -> PlayerCommand.NativeModalRight
                    ControllerDirection.Up -> PlayerCommand.NativeModalUp
                    ControllerDirection.Down -> PlayerCommand.NativeModalDown
                }
            } else {
                when (event.direction) {
                    ControllerDirection.Left -> PlayerCommand.SeekBack
                    ControllerDirection.Right -> PlayerCommand.SeekForward
                    ControllerDirection.Up -> PlayerCommand.VolumeUp
                    ControllerDirection.Down -> PlayerCommand.VolumeDown
                }
            }
            val handled = dispatch(command)
            if (handled) onNavigateHandled()
            handled
        }
        is ControllerEvent.ButtonPressed -> when (event.button) {
            XboxButton.B -> dispatch(PlayerCommand.Back)
            XboxButton.A -> when {
                composeOverlayOpen -> false
                nativeModalOpen -> dispatch(PlayerCommand.NativeModalSelect)
                else -> dispatch(PlayerCommand.TogglePlayback)
            }
            XboxButton.X -> if (anyOverlayOpen) false else dispatch(PlayerCommand.Audio)
            XboxButton.Y -> if (anyOverlayOpen) false else dispatch(PlayerCommand.Subtitles)
            XboxButton.LB, XboxButton.LT -> if (anyOverlayOpen) false else dispatch(PlayerCommand.SeekBack)
            XboxButton.RB, XboxButton.RT -> if (anyOverlayOpen) false else dispatch(PlayerCommand.SeekForward)
            XboxButton.Menu -> if (anyOverlayOpen) false else dispatch(PlayerCommand.Episodes)
            XboxButton.View -> if (anyOverlayOpen) false else dispatch(PlayerCommand.Sources)
            else -> false
        }
        else -> false
    }
}

/**
 * Dismisses any open player modal, dialog, or side panel before exiting playback.
 * Priority: Compose modal dialogs -> embedded native controls popups -> page-level handlers
 * (such as NextEpisodeCard or side panels) -> runtime overlay flags.
 * Returns true if an overlay was dismissed (so the Back press is consumed).
 *
 * The session back handler is registered as a local back handler and calls this function.
 * Only the outermost call may dispatch that handler. A nested call still closes the flags,
 * and it does not invoke the handler again.
 */
internal fun PlayerScreenRuntime.dismissOpenPlayerOverlay(): Boolean {
    val includeLocalHandlers = overlayDismissDepth == 0
    overlayDismissDepth += 1
    try {
        return dismissOpenPlayerOverlayNow(includeLocalHandlers)
    } finally {
        overlayDismissDepth -= 1
    }
}

private fun PlayerScreenRuntime.dismissOpenPlayerOverlayNow(includeLocalHandlers: Boolean): Boolean {
    if (dispatchPlatformModalBack()) return true
    if (nativeControlsModalOpen || playerControlsPendingP2pSwitch != null) {
        dismissNativeControlsModal()
        return true
    }
    if (includeLocalHandlers && dispatchPlatformLocalBack()) return true
    if (showSwitchEngineConfirm) {
        showSwitchEngineConfirm = false
        return true
    }
    if (pendingP2pSwitch != null) {
        pendingP2pSwitch = null
        return true
    }
    if (showSubmitIntroModal) {
        showSubmitIntroModal = false
        return true
    }
    if (showAudioModal) {
        showAudioModal = false
        return true
    }
    if (showSubtitleModal) {
        showSubtitleModal = false
        return true
    }
    if (showVideoSettingsModal) {
        showVideoSettingsModal = false
        return true
    }
    if (showStreamInfo) {
        showStreamInfo = false
        return true
    }
    if (showPartyPanel) {
        showPartyPanel = false
        return true
    }
    if (showSourcesPanel) {
        showSourcesPanel = false
        PlayerStreamsRepository.stopSourcesLoading()
        controlsVisible = true
        return true
    }
    if (showEpisodesPanel) {
        showEpisodesPanel = false
        episodeStreamsPanelState = EpisodeStreamsPanelState()
        PlayerStreamsRepository.clearEpisodeStreams()
        controlsVisible = true
        return true
    }
    if (showChaptersPanel) {
        showChaptersPanel = false
        controlsVisible = true
        return true
    }
    if (showNextEpisodeCard) {
        showNextEpisodeCard = false
        nextEpisodeCardDismissed = true
        cancelNextEpisodeAutoPlay()
        return true
    }
    return false
}

/** Seeks through the current engine, showing the same +/-10s feedback as the keyboard shortcut. */
internal fun PlayerScreenRuntime.seekPlayerBy(offsetMs: Long): Boolean {
    if (isPartySynced) {
        seekBy(offsetMs)
        return true
    }
    val controller = playerController ?: return false
    seekFromNativeControls(offsetMs)
    seekByWithNote(controller, offsetMs)
    return true
}

private fun PlayerScreenRuntime.adjustPlayerVolume(delta: Float): Boolean {
    gestureController?.let { controller ->
        val current = controller.currentVolume()?.fraction ?: 1f
        controller.setVolume((current + delta).coerceIn(0f, 1f))
        return true
    }
    return playerController?.adjustVolumeBy(delta) ?: false
}

private fun PlayerScreenRuntime.requestP2pConsentForPlayerControls(
    stream: StreamItem,
    episode: MetaVideo?,
): Boolean {    val shouldRequestConsent = shouldRequestP2pConsentForPlayerControls(
        isP2pStream = isP2pStream(stream),
        shouldResolveToPlayableStream = DirectDebridPlaybackResolver.shouldResolveToPlayableStream(stream),
        p2pSettingsVisible = P2pSettingsRepository.isVisible,
        p2pEnabled = P2pSettingsRepository.uiState.value.p2pEnabled,
    )
    if (!shouldRequestConsent) return false
    playerControlsPendingP2pSwitch = PendingPlayerP2pSwitch(
        stream = stream,
        episode = episode,
        isAutoPlay = false,
    )
    return true
}

internal fun shouldRequestP2pConsentForPlayerControls(
    isP2pStream: Boolean,
    shouldResolveToPlayableStream: Boolean,
    p2pSettingsVisible: Boolean,
    p2pEnabled: Boolean,
): Boolean =
    isP2pStream &&
        !shouldResolveToPlayableStream &&
        p2pSettingsVisible &&
        !p2pEnabled

private fun PlayerScreenRuntime.enableP2pForPlayerControls() {
    val pending = playerControlsPendingP2pSwitch ?: return
    playerControlsPendingP2pSwitch = null
    P2pSettingsRepository.setP2pEnabled(true)
    val episode = pending.episode
    if (episode != null) {
        switchToP2pEpisodeStream(pending.stream, episode, pending.isAutoPlay)
    } else {
        switchToP2pSourceStream(pending.stream)
    }
    playerControlsCloseModalsToken += 1
}

private fun PlayerScreenRuntime.prepareSourcesForPlayerControls(forceRefresh: Boolean = false) {
    val vid = activeVideoId
    if (vid == null) {
        return
    }
    val requestType = contentType ?: parentMetaType
    PlayerStreamsRepository.loadSources(
        type = requestType,
        videoId = vid,
        season = activeSeasonNumber,
        episode = activeEpisodeNumber,
        forceRefresh = forceRefresh,
    )
}

private fun Color.toCssColorString(): String {
    val redInt = (red * 255f).roundToInt().coerceIn(0, 255)
    val greenInt = (green * 255f).roundToInt().coerceIn(0, 255)
    val blueInt = (blue * 255f).roundToInt().coerceIn(0, 255)
    val alphaValue = alpha.coerceIn(0f, 1f)
    return "rgba($redInt, $greenInt, $blueInt, ${alphaValue.toCssAlphaString()})"
}

private fun Float.toCssAlphaString(): String {
    val rounded = (this * 1000f).roundToInt() / 1000f
    return rounded.toString().trimEnd('0').trimEnd('.').ifEmpty { "0" }
}

private fun PlayerScreenRuntime.prepareEpisodesForPlayerControls() {
    if (!isSeries) return
    if (playerMetaVideos.isEmpty()) {
        scope.launch {
            playerMetaVideos = loadPlayerMetaVideos(parentMetaType, parentMetaId)
        }
    }
}

private fun PlayerScreenRuntime.requestEpisodeStreamsForPlayerControls(
    episode: MetaVideo,
    forceRefresh: Boolean = false,
) {
    PlayerStreamsRepository.loadEpisodeStreams(
        type = contentType ?: parentMetaType,
        videoId = episode.id,
        season = episode.season,
        episode = episode.episode,
        forceRefresh = forceRefresh,
    )
    episodeStreamsPanelState = EpisodeStreamsPanelState(showStreams = true, selectedEpisode = episode)
}

private fun PlayerScreenRuntime.submitIntroFromPlayerControls() {
    if (isSubmitIntroSubmitting) return
    val imdbId = activeSubmitIntroImdbId()
    val season = activeSeasonNumber
    val episode = activeEpisodeNumber
    val start = submitIntroStartTimeSec
    val end = submitIntroEndTimeSec
    if (imdbId.isNullOrBlank() || season == null || episode == null || start == null || end == null || end <= start) {
        submitIntroStatusMessage = "Check the start and end times."
        return
    }
    isSubmitIntroSubmitting = true
    submitIntroStatusMessage = null
    scope.launch {
        val result = SkipIntroRepository.submitIntro(
            imdbId = imdbId,
            season = season,
            episode = episode,
            startSec = start,
            endSec = end,
            segmentType = submitIntroSegmentType,
        )
        isSubmitIntroSubmitting = false
        if (result) {
            submitIntroStartTimeSec = 0.0
            submitIntroEndTimeSec = 0.0
            submitIntroStartTimeStr = "00:00"
            submitIntroEndTimeStr = "00:00"
            submitIntroSegmentType = "intro"
            submitIntroStatusMessage = null
            playerControlsCloseModalsToken += 1
            playerControlsSubmitIntroSuccessToken += 1
        } else {
            submitIntroStatusMessage = "Unable to submit timestamps."
        }
    }
}

private fun PlayerScreenRuntime.activeSubmitIntroContentKey(): String {
    val imdbId = activeSubmitIntroImdbId()?.takeIf { it.isNotBlank() } ?: return ""
    return "$imdbId:$activeSeasonNumber:$activeEpisodeNumber"
}

private fun PlayerScreenRuntime.activeSubmitIntroImdbId(): String? =
    activeVideoId?.split(":")?.firstOrNull()?.takeIf { it.startsWith("tt") }
        ?: parentMetaId.takeIf { it.startsWith("tt") }
        ?: metaUiState.meta?.id?.takeIf { it.startsWith("tt") }

@Composable
private fun skipPromptLabel(type: String?): String =
    when (type?.lowercase()) {
        "intro", "op", "mixed-op" -> stringResource(Res.string.player_skip_intro)
        "movie-credits" -> stringResource(Res.string.player_skip_movie_credits)
        "outro", "ed", "mixed-ed", "credits" -> stringResource(Res.string.player_skip_outro)
        "recap" -> stringResource(Res.string.player_skip_recap)
        else -> stringResource(Res.string.player_skip)
    }

private fun formatPlayerControlsSeconds(seconds: Double): String {
    val totalSeconds = seconds
        .takeIf { it.isFinite() && it >= 0.0 }
        ?.toLong()
        ?: 0L
    val minutes = totalSeconds / 60L
    val remainder = totalSeconds % 60L
    return "${minutes.toString().padStart(2, '0')}:${remainder.toString().padStart(2, '0')}"
}

private fun PlayerScreenRuntime.handlePlayerControlsScrubChange(positionMs: Long) {
    playerControlsLog.d { "scrubChange positionMs=$positionMs ${playerControlLogContext()}" }
    isScrubbingTimeline = true
    scrubbingPositionMs = positionMs
}

private fun PlayerScreenRuntime.handlePlayerControlsScrubFinished(positionMs: Long) {
    playerControlsLog.d { "scrubFinished positionMs=$positionMs controller=${playerController != null} ${playerControlLogContext()}" }
    finishTimelineSeek(positionMs)
}

private fun PlayerScreenRuntime.playerControlLogContext(): String =
    "video=${activeVideoId ?: "none"} s=${activeSeasonNumber ?: "-"} e=${activeEpisodeNumber ?: "-"} " +
        "pos=${playbackSnapshot.positionMs} duration=${playbackSnapshot.durationMs} " +
        "speed=${playbackSnapshot.playbackSpeed} controller=${playerController != null}"

private fun String.shouldLogPlayerControlsEvent(): Boolean {
    val normalized = lowercase()
    return normalized.contains("audio") ||
        normalized.contains("subtitle") ||
        normalized.contains("speed") ||
        normalized.contains("scrub") ||
        normalized.contains("seek") ||
        normalized.contains("episode") ||
        normalized == "resize" ||
        normalized == "toggle"
}

private fun PlayerScreenRuntime.canOpenExternalPlayer(): Boolean =
    args.onOpenInExternalPlayer != null &&
        !ServerStreams.isServerSourceId(activeProviderAddonId) &&
        activeStream?.behaviorHints?.clearKeys == null &&
        (!isDesktop || (
            !isPartySynced && activeTorrentInfoHash == null && activeSourceAudioUrl.isNullOrBlank() &&
                activeStream?.serverTarget == null && playerSettingsUiState.canOpenExternally(activeSourceHeaders)
            ))

private fun PlayerScreenRuntime.openInExternalPlayer() {
    val openExternal = args.onOpenInExternalPlayer ?: return
    if (!canOpenExternalPlayer() || externalLaunchJob?.isActive == true) return
    val subtitles = when {
        !isDesktop -> addonSubtitles
        !playerSettingsUiState.externalPlayerForwardSubtitles -> emptyList()
        selectedAddonSubtitle != null -> listOfNotNull(selectedAddonSubtitle)
        else -> addonSubtitles.filter { subtitle ->
            preferredSubtitleTargetsForSettings(playerSettingsUiState).any { language ->
                languageMatchesPreference(subtitle.language, language)
            }
        }
    }.map { sub ->
        SubtitleInput(
            url = sub.url,
            name = buildString {
                if (!sub.addonName.isNullOrBlank()) append("[${sub.addonName}] ")
                append(sub.display)
            },
            lang = sub.language,
        )
    }.ifEmpty { null }
    val request = ExternalPlayerPlaybackRequest(
        sourceUrl = activeSourceUrl,
        title = title,
        streamTitle = activeStreamTitle,
        sourceHeaders = activeSourceHeaders,
        resumePositionMs = playbackSnapshot.positionMs,
        durationMs = playbackSnapshot.durationMs.takeIf { it > 0L },
        playbackSession = playbackSession,
        subtitles = subtitles,
        season = activeSeasonNumber,
        episode = activeEpisodeNumber,
        episodeTitle = activeEpisodeTitle,
        contentEndSeconds = contentEndMarkerIntervals().creditsStartSeconds(),
    )
    if (!isDesktop) {
        openExternal(request)
        return
    }
    externalLaunchJob = scope.launch {
        val cached = subtitles?.let { SubtitleCacheProvider.cacheForExternalPlayer(it) }
        if (activeSourceUrl != request.sourceUrl || !canOpenExternalPlayer()) return@launch
        val current = request.copy(subtitles = cached, resumePositionMs = playbackSnapshot.positionMs)
        if (openExternal(current)) requestBack()
    }
}

private fun PlayerScreenRuntime.buildPlayerControlFilters(
    groups: List<AddonStreamGroup> = sourceStreamsState.groups,
    allLabel: String,
    selectedFilter: String?,
): List<PlayerControlFilterItem> {
    if (groups.size <= 1) return emptyList()
    return buildList {
        add(PlayerControlFilterItem(id = "", label = allLabel, isSelected = selectedFilter == null))
        groups.distinctBy { it.addonId }.forEach { group ->
            add(
                PlayerControlFilterItem(
                    id = group.addonId,
                    label = group.addonName,
                    isSelected = selectedFilter == group.addonId,
                    isLoading = group.isLoading,
                    hasError = group.error != null,
                ),
            )
        }
    }
}

private fun PlayerScreenRuntime.buildPlayerControlEpisodeStreamFilters(
    allLabel: String,
    selectedFilter: String?,
): List<PlayerControlFilterItem> =
    buildPlayerControlFilters(
        groups = episodeStreamsRepoState.groups,
        allLabel = allLabel,
        selectedFilter = selectedFilter,
    )

@Composable
private fun PlayerScreenRuntime.buildPlayerControlSourceItems(): List<PlayerControlSourceItem> {
    val canResolveDebrid = DebridSettingsRepository.uiState.value.canResolvePlayableLinks
    val streamBadgeState = StreamBadgeSettingsRepository.uiState.value
    val showFileSizeBadges = streamBadgeState.showFileSizeBadges
    val showAddonLogo = streamBadgeState.showAddonLogo
    val badgePlacement = streamBadgeState.badgePlacement.name
    return sourceStreamsState.groups.flatMap { group ->
        group.streams.map { stream -> group.addonId to stream }
    }.mapIndexed { index, (filterId, stream) ->
        PlayerControlSourceItem(
            index = index,
            filterId = filterId,
            label = stream.streamLabel,
            subtitle = stream.streamSubtitle.orEmpty(),
            addonName = stream.addonName,
            addonLogo = stream.addonLogo.orEmpty(),
            showAddonLogo = showAddonLogo,
            isCurrent = isCurrentPlayerControlStream(stream),
            isEnabled = stream.isSelectableForPlayback(canResolveDebrid),
            badges = stream.badges.map {
                PlayerControlSourceBadgeItem(
                    name = it.name,
                    imageURL = it.imageURL,
                    tagColor = it.tagColor,
                    tagStyle = it.tagStyle,
                    borderColor = it.borderColor,
                )
            },
            formattedSize = if (showFileSizeBadges) formatStreamVideoSize(stream.behaviorHints.videoSize) else "",
            badgePlacement = badgePlacement,
        )
    }
}

@Composable
private fun PlayerScreenRuntime.buildPlayerControlEpisodeStreamItems(): List<PlayerControlSourceItem> {
    val canResolveDebrid = DebridSettingsRepository.uiState.value.canResolvePlayableLinks
    val streamBadgeState = StreamBadgeSettingsRepository.uiState.value
    val showFileSizeBadges = streamBadgeState.showFileSizeBadges
    val showAddonLogo = streamBadgeState.showAddonLogo
    val badgePlacement = streamBadgeState.badgePlacement.name
    return episodeStreamsRepoState.groups.flatMap { group ->
        group.streams.map { stream -> group.addonId to stream }
    }.mapIndexed { index, (filterId, stream) ->
        PlayerControlSourceItem(
            index = index,
            filterId = filterId,
            label = stream.streamLabel,
            subtitle = stream.streamSubtitle.orEmpty(),
            addonName = stream.addonName,
            addonLogo = stream.addonLogo.orEmpty(),
            showAddonLogo = showAddonLogo,
            isCurrent = false,
            isEnabled = stream.isSelectableForPlayback(canResolveDebrid),
            badges = stream.badges.map {
                PlayerControlSourceBadgeItem(
                    name = it.name,
                    imageURL = it.imageURL,
                    tagColor = it.tagColor,
                    tagStyle = it.tagStyle,
                    borderColor = it.borderColor,
                )
            },
            formattedSize = if (showFileSizeBadges) formatStreamVideoSize(stream.behaviorHints.videoSize) else "",
            badgePlacement = badgePlacement,
        )
    }
}

@Composable
private fun formatStreamVideoSize(bytes: Long?): String {
    if (bytes == null || bytes <= 0L) return ""
    val gib = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
    val sizeLabel = if (gib >= 1.0) {
        val roundedGiB = kotlin.math.round(gib * 10.0) / 10.0
        "$roundedGiB ${stringResource(Res.string.unit_bytes_gb)}"
    } else {
        val mib = bytes.toDouble() / (1024.0 * 1024.0)
        "${kotlin.math.round(mib).toInt()} ${stringResource(Res.string.unit_bytes_mb)}"
    }
    return stringResource(Res.string.streams_size, sizeLabel)
}

private fun PlayerScreenRuntime.isCurrentPlayerControlStream(stream: StreamItem): Boolean {
    val activeKey = activeSourceIdentityKey
    val streamKey = stream.playerSourceIdentityKey()
    if (activeKey != null) {
        return streamKey == activeKey
    }
    val directUrl = stream.playableDirectUrl
    if (directUrl != null && directUrl == activeSourceUrl) return true
    val infoHash = stream.p2pInfoHash
    if (infoHash != null && infoHash == activeTorrentInfoHash) return true
    return false
}

@Composable
private fun PlayerScreenRuntime.buildPlayerControlAddonSubtitleItems(): List<PlayerControlAddonSubtitleItem> =
    visibleAddonSubtitles.mapIndexed { index, subtitle ->
        PlayerControlAddonSubtitleItem(
            index = index,
            id = subtitle.id,
            display = subtitle.display,
            language = subtitle.language,
            languageLabel = languageLabelForCode(subtitle.language),
            addonName = subtitle.addonName.orEmpty(),
            isSelected = subtitle.id == selectedAddonSubtitleId || subtitle.url == selectedAddonSubtitleId,
        )
    }

private data class PlayerControlSubtitleSelection(
    val languages: List<PlayerControlSubtitleLanguageItem>,
    val options: List<PlayerControlSubtitleOptionItem>,
    val selectedLanguageKey: String,
    val selectedOptionId: String,
    val syncState: String,
    val syncStateLabel: String,
)

private fun autoSyncStatusLabel(state: AutoSyncState): StringResource = when (state) {
    AutoSyncState.SYNCED -> Res.string.autosync_status_synced
    AutoSyncState.NOT_NEEDED -> Res.string.autosync_status_not_needed
    AutoSyncState.IN_PROGRESS -> Res.string.autosync_status_in_progress
    AutoSyncState.NO_FIT -> Res.string.autosync_status_no_fit
    AutoSyncState.NO_REFERENCE -> Res.string.autosync_status_no_reference
    AutoSyncState.FAILED -> Res.string.autosync_status_failed
    AutoSyncState.DISABLED -> Res.string.autosync_status_disabled
}

@Composable
private fun PlayerScreenRuntime.buildPlayerControlSubtitleSelection(): PlayerControlSubtitleSelection {
    val autoSync by AutoSyncSyncedSubtitle.status.collectAsState()
    val tracks = availableSubtitleTracks
    val selectedIndex = activeSubtitleIndex
    val selectedAddon = selectedAddonSubtitle
    val syncState = autoSync?.takeIf { it.url == selectedAddon?.url }?.state
    val syncStateLabel = syncState?.let { stringResource(autoSyncStatusLabel(it)) }.orEmpty()
    var selectedLanguageKey = "__off__"
    var selectedOptionId = ""
    if (selectedAddon != null || selectedIndex != -1) {
        selectedLanguageKey = selectedSubtitleLanguageKey(
            subtitleTracks = tracks,
            selectedSubtitleIndex = selectedIndex,
            selectedAddonSubtitle = selectedAddon,
        )
        selectedOptionId = selectedSubtitleOptionId(
            subtitleTracks = tracks,
            selectedSubtitleIndex = selectedIndex,
            selectedAddonSubtitle = selectedAddon,
        ).orEmpty()
    }
    val preferredLanguages = preferredSubtitleTargetsForSettings(playerSettingsUiState)
    val languageItems = buildSubtitleLanguageItems(
        subtitleTracks = tracks,
        addonSubtitles = visibleAddonSubtitles,
        preferredLanguages = preferredLanguages,
        showOnlyPreferredLanguages = subtitleStyle.showOnlyPreferredLanguages && preferredLanguages.isNotEmpty(),
        selectedLanguageKey = selectedLanguageKey,
    )
    val noneLabel = stringResource(Res.string.compose_player_none)
    val unknownLabel = stringResource(Res.string.subtitle_language_unknown)
    val builtInLabel = stringResource(Res.string.compose_player_built_in)
    val addonLabel = stringResource(Res.string.addon_title)
    val forcedLabel = stringResource(Res.string.settings_playback_option_forced)
    val languages = languageItems.map { item ->
        PlayerControlSubtitleLanguageItem(
            key = item.key,
            label = when (item.key) {
                SubtitleOffLanguageKey -> noneLabel
                SubtitleUnknownLanguageKey -> unknownLabel
                else -> languageLabelForCode(item.key)
            },
            count = item.count,
            isSelected = item.key == selectedLanguageKey,
        )
    }
    val options = languageItems.flatMap { language ->
        buildSubtitleSelectionOptions(
            languageKey = language.key,
            subtitleTracks = tracks,
            addonSubtitles = visibleAddonSubtitles,
        ).map { option ->
            when (option) {
                is SubtitleSelectionOption.BuiltIn -> PlayerControlSubtitleOptionItem(
                    id = option.id,
                    languageKey = language.key,
                    kind = "builtIn",
                    index = option.track.index,
                    sourceLabel = builtInLabel,
                    title = localizedTrackDisplayName(
                        option.track.label,
                        option.track.language,
                        option.track.index,
                    ),
                    metadata = forcedLabel.takeIf { option.track.isForced }.orEmpty(),
                    formatBadge = option.track.formatBadge?.label.orEmpty(),
                    isSelected = option.id == selectedOptionId,
                )

                is SubtitleSelectionOption.Addon -> {
                    val title = option.subtitle.title ?: languageLabelForCode(option.subtitle.language)
                    PlayerControlSubtitleOptionItem(
                        id = option.id,
                        languageKey = language.key,
                        kind = "addon",
                        index = visibleAddonSubtitles.indexOf(option.subtitle).coerceAtLeast(0),
                        sourceLabel = option.subtitle.addonName ?: addonLabel,
                        title = title,
                        metadata = (option.subtitle.label ?: option.subtitle.display).takeIf {
                            it.isNotBlank() && it != title
                        }.orEmpty(),
                        formatBadge = option.subtitle.formatBadge?.label.orEmpty(),
                        isSelected = option.id == selectedOptionId,
                        isAutoSynced = option.id == selectedOptionId && syncState == AutoSyncState.SYNCED,
                    )
                }
            }
        }
    }
    return PlayerControlSubtitleSelection(
        languages = languages,
        options = options,
        selectedLanguageKey = selectedLanguageKey,
        selectedOptionId = selectedOptionId,
        syncState = syncState?.name?.lowercase().orEmpty(),
        syncStateLabel = syncStateLabel,
    )
}

private fun PlayerScreenRuntime.buildPlayerControlSubtitleCueItems(): List<PlayerControlSubtitleCueItem> =
    playerControlsNearestSubtitleCues().mapIndexed { index, cue ->
        PlayerControlSubtitleCueItem(
            index = index,
            timeMs = cue.startTimeMs,
            timeLabel = formatPlayerControlsCueTimestamp(cue.startTimeMs),
            text = cue.text,
        )
    }

private fun PlayerScreenRuntime.playerControlsNearestSubtitleCues(): List<SubtitleSyncCue> {
    val capturedPositionMs = subtitleAutoSyncState.capturedPositionMs ?: return emptyList()
    return subtitleAutoSyncState.cues
        .sortedBy { abs(it.startTimeMs - capturedPositionMs) }
        .take(5)
}

private fun formatPlayerControlsCueTimestamp(timeMs: Long): String {
    val totalSeconds = (timeMs / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return "${minutes}:${seconds.toString().padStart(2, '0')}"
}

@Composable
private fun PlayerScreenRuntime.buildPlayerControlEpisodeItems(
    offlineIndex: OfflineDownloadIndex,
    isOffline: Boolean,
): List<PlayerControlEpisodeItem> {
    if (playerMetaVideos.isEmpty()) return emptyList()
    val items = mutableListOf<PlayerControlEpisodeItem>()
    // byVideoId is a computed property that regroups every progress entry, so read it once.
    val progressByVideoId = watchProgressUiState.byVideoId
    // Addons can send a season's episodes out of order, so list them in viewing order. Each item
    // keeps its index in playerMetaVideos, which "selectEpisode" uses to find the episode.
    for ((index, video) in playerMetaVideos.numberedEpisodesInViewingOrder()) {
        val episodeVideoId = buildPlaybackVideoId(
            parentMetaId = parentMetaId,
            seasonNumber = video.season,
            episodeNumber = video.episode,
            fallbackVideoId = video.id,
        )
        val isWatched = progressByVideoId[episodeVideoId]?.isEffectivelyCompleted == true ||
            WatchingState.isEpisodeWatched(
                watchedKeys = watchedUiState.watchedKeys,
                metaType = parentMetaType,
                metaId = parentMetaId,
                episode = video,
            )
        val isAvailableOffline = offlineIndex.hasFor(
            parentMetaId = parentMetaId,
            seasonNumber = video.season,
            episodeNumber = video.episode,
            videoId = video.id,
        )
        items.add(
            PlayerControlEpisodeItem(
                index = index,
                id = video.id,
                title = video.title,
                code = video.playerControlsEpisodeCode(),
                overview = video.overview.orEmpty(),
                thumbnail = video.thumbnail.orEmpty(),
                released = video.released
                    ?.takeIf { it.isNotBlank() }
                    ?.let(::formatReleaseDateForDisplay)
                    .orEmpty(),
                season = video.season?.coerceAtLeast(0) ?: 0,
                episode = video.episode ?: 0,
                isCurrent = video.season == activeSeasonNumber && video.episode == activeEpisodeNumber,
                isWatched = isWatched,
                isAvailableOffline = isAvailableOffline,
                isEnabled = !isOffline || isAvailableOffline,
            ),
        )
    }
    return items
}

@Composable
private fun PlayerScreenRuntime.buildPlayerControlSeasonItems(
    episodes: List<PlayerControlEpisodeItem>,
): List<PlayerControlSeasonItem> {
    val availableSeasons = episodes
        .map { it.season }
        .distinct()
        .let { seasons ->
            seasons.filter { it > 0 }.sorted() + seasons.filter { it == 0 }
        }
    val items = mutableListOf<PlayerControlSeasonItem>()
    for (season in availableSeasons) {
        val label = if (season == 0) {
            stringResource(Res.string.episodes_specials)
        } else {
            stringResource(Res.string.episodes_season, season)
        }
        items.add(
            PlayerControlSeasonItem(
                season = season,
                label = label,
                isSelected = activeSeasonNumber == season,
            ),
        )
    }
    return items
}

@Composable
private fun MetaVideo.playerControlsEpisodeCode(): String =
    when {
        season != null && episode != null -> stringResource(Res.string.compose_player_episode_code_full, season, episode)
        episode != null -> stringResource(Res.string.compose_player_episode_code_episode_only, episode)
        else -> ""
    }

@Composable
private fun BoxScope.RenderPlaybackOverlays(
    runtime: PlayerScreenRuntime,
    displayedPositionMs: Long,
    currentGestureFeedback: GestureFeedbackState?,
    p2pInitialLoadingMessage: String?,
    p2pInitialLoadingProgress: Float?,
    showP2pRebufferStats: Boolean,
    p2pRebufferMessage: String?,
    p2pRebufferProgress: Float?,
    suppressOpeningOverlay: Boolean,
    folded: Boolean,
) {
    runtime.run {
        val playbackSnapshot = if (isDesktop) playbackChromeSample else this.playbackSnapshot
        PlayerPlaybackOverlays(
            playerControlsLocked = playerControlsLocked,
            useLegacyLayout = isDesktop || playerSettingsUiState.useLegacyPlayerLayout,
            lockedOverlayVisible = lockedOverlayVisible && !folded,
            showRemainingTime = showRemainingTime,
            playbackSnapshot = playbackSnapshot,
            displayedPositionMs = displayedPositionMs,
            metrics = metrics,
            horizontalSafePadding = horizontalSafePadding,
            onUnlock = { unlockPlayerControls() },
            showOpeningOverlay = playerSettingsUiState.showLoadingOverlay &&
                (!initialLoadCompleted || sourceFailoverTryingName != null) &&
                errorMessage == null &&
                !suppressOpeningOverlay,
            backdropArtwork = background ?: poster,
            logo = logo,
            title = title,
            onBackWithProgress = { requestBack() },
            openingLoadingMessage = if (playerSettingsUiState.showPlayerLoadingStatus) {
                sourceFailoverLoadingMessage() ?: p2pInitialLoadingMessage ?: playerLoadingStatusMessage(
                    showStatus = true,
                    controllerReady = playerController != null,
                    snapshot = playbackSnapshot,
                )
            } else null,
            p2pInitialLoadingProgress = p2pInitialLoadingProgress,
            announceOpeningMessage = sourceFailoverTryingName != null,
            showP2pRebufferStats = showP2pRebufferStats,
            p2pRebufferMessage = p2pRebufferMessage,
            p2pRebufferProgress = p2pRebufferProgress,
            currentGestureFeedback = currentGestureFeedback,
            renderedGestureFeedback = renderedGestureFeedback,
            initialLoadCompleted = initialLoadCompleted,
            pausedOverlayVisible = pausedOverlayVisible,
            activeSkipInterval = activeSkipInterval.takeUnless { isDesktop },
            skipsToPostCredits = activeSkipInterval?.internalSkipAction(skipIntervals, playbackSnapshot.durationMs)?.skipsToPostCredits == true,
            skipIntervalDismissed = skipIntervalDismissed,
            controlsVisible = controlsVisible,
            onSkipInterval = { interval -> skipInterval(interval) },
            onDismissSkipInterval = { skipIntervalDismissed = true },
            sliderEdgePadding = sliderEdgePadding,
            overlayBottomPadding = overlayBottomPadding,
            isSeries = isSeries && !isDesktop,
            nextEpisodeInfo = nextEpisodeInfo,
            showNextEpisodeCard = showNextEpisodeCard && !isDesktop,
            nextEpisodeAutoPlaySearching = nextEpisodeAutoPlaySearching,
            nextEpisodeAutoPlaySourceName = nextEpisodeAutoPlaySourceName,
            nextEpisodeAutoPlayCountdown = nextEpisodeAutoPlayCountdown,
            blurUnwatchedEpisodes = metaScreenSettingsUiState.blurUnwatchedEpisodes,
            onPlayNextEpisode = {
                if (!partyBlocksControl()) playNextEpisode()
            },
            onDismissNextEpisode = {
                cancelNextEpisodeAutoPlay()
                nextEpisodeCardDismissed = true
                showNextEpisodeCard = false
            },
            stillWatchingCountdown = stillWatchingCountdown,
            onContinueStillWatching = { if (!partyBlocksControl()) onStillWatchingContinue() },
            onExitStillWatching = { exitFromStillWatching() },
            errorMessage = errorMessage,
            onPlayWithoutAudio = if (audioOnlyFallbackAvailable) {
                {
                    playerController?.playWithoutAudio()
                    errorMessage = null
                    audioOnlyFallbackAvailable = false
                }
            } else {
                null
            },
            onDismissError = { requestBack() },
            timelineSnapshot = if (isDesktop) { { runtime.playbackSnapshot } } else null,
        )
    }
}

@Composable
internal fun PlayerScreenRuntime.RenderPlayerModals() {
    // These time displays own their fast subscription only while they are open.
    val displayedPositionMs = if (!isDesktop || showChaptersPanel || showSubmitIntroModal) {
        scrubbingPositionMs ?: playbackSnapshot.positionMs
    } else 0L
    PlayerChaptersPanel(
        visible = showChaptersPanel && chapters.isNotEmpty(),
        chapters = chapters,
        positionMs = displayedPositionMs,
        durationMs = playbackChromeSnapshot.durationMs,
        onChapterSelected = { selectChapter(it) },
        onDismiss = {
            showChaptersPanel = false
            controlsVisible = true
        },
    )
    PlayerScreenModalHosts(
        pendingP2pSwitch = pendingP2pSwitch,
        onPendingP2pSwitchChanged = { pendingP2pSwitch = it },
        onP2pEpisodeStreamSelected = { stream, episode, isAutoPlay ->
            switchToP2pEpisodeStream(stream, episode, isAutoPlay)
        },
        onP2pSourceStreamSelected = { stream -> switchToP2pSourceStream(stream) },
        onNextEpisodeAutoPlaySearchingChanged = { nextEpisodeAutoPlaySearching = it },
        onNextEpisodeAutoPlayCountdownChanged = { nextEpisodeAutoPlayCountdown = it },
        onNextEpisodeAutoPlaySourceNameChanged = { nextEpisodeAutoPlaySourceName = it },
        showAudioModal = showAudioModal,
        audioTracks = serverAudioTracks.ifEmpty { audioTracks },
        selectedAudioIndex = serverAudioTracks.firstOrNull { it.isSelected }?.index ?: selectedAudioIndex,
        onAudioTrackSelected = { index ->
            if (serverAudioTracks.isNotEmpty()) {
                selectServerAudioTrack(index)
            } else {
                selectedAudioIndex = index
                persistAudioPreference(audioTracks.firstOrNull { it.index == index })
                playerController?.selectAudioTrack(index)
            }
            scope.launch {
                kotlinx.coroutines.delay(200)
                showAudioModal = false
            }
        },
        onAudioModalDismissed = { showAudioModal = false },
        showAudioDelay = playerController?.supportsAudioDelay == true,
        supportsAssStyleCustomization = isAssSubtitleStyleActive && playerController?.supportsAssStyleCustomization == true,
        audioDelayMs = audioDelayMs,
        onAudioDelayChanged = { delayMs -> setAudioDelay(delayMs) },
        showAudioAmplification = playerController?.supportsAudioAmplification == true,
        audioAmplificationDb = audioAmplificationDb,
        keepAudioAmplification = playerSettingsUiState.persistAudioAmplification,
        onAudioAmplificationChanged = { db -> setAudioAmplification(db) },
        onKeepAudioAmplificationChanged = { keep -> setKeepAudioAmplification(keep) },
        showCenterMix = centerMixAvailable,
        centerMixLevelDb = centerMixLevelDb,
        onCenterMixLevelChanged = { db -> setCenterMixLevel(db) },
        showNightMode = playerController?.supportsNightMode == true,
        nightMode = playerSettingsUiState.nightMode,
        onNightModeChanged = { mode -> setNightMode(mode) },
        showSubtitleModal = showSubtitleModal,
        subtitleSelectionOwnedByApp = subtitleSelectionOwnedByApp && serverSubtitleTracks.isEmpty(),
        subtitleTracks = availableSubtitleTracks,
        selectedSubtitleIndex = activeSubtitleIndex,
        addonSubtitles = visibleAddonSubtitles,
        selectedAddonSubtitleId = selectedAddonSubtitleId,
        isLoadingAddonSubtitles = isLoadingAddonSubtitles,
        subtitleStyle = activeSubtitleStyle,
        subtitleDelayMs = subtitleDelayMs,
        selectedAddonSubtitle = selectedAddonSubtitle,
        subtitleAutoSyncState = subtitleAutoSyncState,
        onBuiltInSubtitleTrackSelected = { index ->
            endCaptionReplay(restore = false)
            if (serverSubtitleTracks.isNotEmpty() && index >= 0) {
                selectServerSubtitleTrack(index)
            } else {
                val wasCustom = useCustomSubtitles
                isUserExplicitSubtitleSelection = true
                preferredSubtitleSelectionApplied = true
                selectedSubtitleIndex = index
                selectedAddonSubtitleId = null
                useCustomSubtitles = false
                subtitlesVisible = index >= 0
                playerController?.setSubtitleVisible(subtitlesVisible)
                persistInternalSubtitlePreference(subtitleTracks.firstOrNull { it.index == index })
                if (wasCustom) {
                    playerController?.clearExternalSubtitleAndSelect(index)
                } else {
                    playerController?.selectSubtitleTrack(index)
                }
                if (hasBurnedInServerSubtitle) clearServerSubtitleTrack()
            }
        },
        onAddonSubtitleSelected = { addon ->
            endCaptionReplay(restore = false)
            isUserExplicitSubtitleSelection = true
            selectedAddonSubtitleId = addon.selectionKey
            selectedSubtitleIndex = -1
            useCustomSubtitles = true
            preferredSubtitleSelectionApplied = true
            subtitlesVisible = true
            playerController?.setSubtitleVisible(true)
            persistAddonSubtitlePreference(addon)
            attachSelectedAddonSubtitleWithAutoSync(addon.url) // AutoSync hook
            if (hasBurnedInServerSubtitle) clearServerSubtitleTrack()
        },
        onAddonSubtitleLongPress = { addon -> openSubtitleSyncPanel(addon) },
        onSubtitleStyleChanged = { style ->
            endCaptionReplay(restore = true)
            if (isAssSubtitleStyleActive) {
                PlayerSettingsRepository.setAssSubtitleStyle(style)
            } else {
                PlayerSettingsRepository.setSubtitleStyle(style)
            }
        },
        onSubtitleDelayChanged = { delayMs ->
            endCaptionReplay(restore = true)
            setSubtitleDelay(delayMs)
        },
        onSubtitleDelayReset = {
            endCaptionReplay(restore = true)
            setSubtitleDelay(0)
        },
        onAutoSyncCapture = { captureSubtitleAutoSyncTime() },
        onAutoSyncCueSelected = { cue -> applySubtitleAutoSyncCue(cue) },
        onAutoSyncReload = { loadSubtitleAutoSyncCues(force = true) },
        onSubtitleModalDismissed = {
            subtitleSyncPanel = null
            showSubtitleModal = false
        },
        showVideoSettingsModal = showVideoSettingsModal,
        playerSettings = playerSettingsUiState,
        onVideoSettingsChanged = {
            playerController?.configureIosVideoOutput(PlayerSettingsRepository.uiState.value)
        },
        onVideoSettingsModalDismissed = { showVideoSettingsModal = false },
        showSourcesPanel = showSourcesPanel,
        sourceStreamsState = sourceStreamsState,
        contentTitle = title,
        activeEpisodeTitle = activeEpisodeTitle,
        currentStream = PlayerCurrentStream(
            url = activeSourceUrl,
            name = activeStreamTitle,
            description = activeStreamSubtitle,
            addonId = activeProviderAddonId,
            infoHash = activeStream?.p2pInfoHash ?: activeTorrentInfoHash,
            fileIdx = activeStream?.p2pFileIdx ?: activeTorrentFileIdx,
            filename = activeSourceFilename,
        ),
        onSourceFilterSelected = PlayerStreamsRepository::selectSourceFilter,
        onSourceStreamSelected = { stream -> switchToSource(stream) },
        onReloadSources = {
            val vid = activeVideoId
            if (vid != null) {
                PlayerStreamsRepository.loadSources(
                    type = contentType ?: parentMetaType,
                    parentMetaId = parentMetaId,
                    videoId = vid,
                    season = activeSeasonNumber,
                    episode = activeEpisodeNumber,
                    forceRefresh = true,
                )
            }
        },
        onSourcesPanelDismissed = {
            showSourcesPanel = false
            PlayerStreamsRepository.stopSourcesLoading()
            controlsVisible = true
        },
        isSeries = isSeries,
        showEpisodesPanel = showEpisodesPanel,
        allEpisodes = playerMetaVideos,
        parentMetaType = parentMetaType,
        parentMetaId = parentMetaId,
        activeSeasonNumber = activeSeasonNumber,
        activeEpisodeNumber = activeEpisodeNumber,
        watchProgressByVideoId = watchProgressUiState.byVideoIdForContent(parentMetaId),
        watchedKeys = watchedUiState.watchedKeys,
        blurUnwatchedEpisodes = metaScreenSettingsUiState.blurUnwatchedEpisodes,
        episodeStreamsPanelState = episodeStreamsPanelState,
        episodeStreamsRepoState = episodeStreamsRepoState,
        onEpisodeSelectedForDownload = { episode ->
            selectDownloadedEpisodeForPlayback(
                parentMetaId = parentMetaId,
                episode = episode,
                onDownloadedEpisodeSelected = { item, video -> switchToDownloadedEpisode(item, video) },
            )
        },
        onEpisodeStreamsRequested = { episode ->
            PlayerStreamsRepository.loadEpisodeStreams(
                type = contentType ?: parentMetaType,
                parentMetaId = parentMetaId,
                videoId = episode.id,
                season = episode.season,
                episode = episode.episode,
            )
            episodeStreamsPanelState = EpisodeStreamsPanelState(showStreams = true, selectedEpisode = episode)
        },
        onEpisodeStreamFilterSelected = PlayerStreamsRepository::selectEpisodeStreamsFilter,
        onEpisodeStreamSelected = { stream, episode -> switchToEpisodeStream(stream, episode) },
        onBackToEpisodes = {
            episodeStreamsPanelState = EpisodeStreamsPanelState()
            PlayerStreamsRepository.clearEpisodeStreams()
        },
        onReloadEpisodeStreams = {
            val episode = episodeStreamsPanelState.selectedEpisode
            if (episode != null) {
                PlayerStreamsRepository.loadEpisodeStreams(
                    type = contentType ?: parentMetaType,
                    parentMetaId = parentMetaId,
                    videoId = episode.id,
                    season = episode.season,
                    episode = episode.episode,
                    forceRefresh = true,
                )
            }
        },
        onEpisodesPanelDismissed = {
            showEpisodesPanel = false
            episodeStreamsPanelState = EpisodeStreamsPanelState()
            PlayerStreamsRepository.clearEpisodeStreams()
            controlsVisible = true
        },
        showSubmitIntroModal = showSubmitIntroModal,
        activeVideoId = activeVideoId,
        metaUiState = metaUiState,
        displayedPositionMs = displayedPositionMs,
        submitIntroSegmentType = submitIntroSegmentType,
        onSubmitIntroSegmentTypeChanged = { submitIntroSegmentType = it },
        submitIntroStartTimeStr = submitIntroStartTimeStr,
        onSubmitIntroStartTimeChanged = { submitIntroStartTimeStr = it },
        submitIntroEndTimeStr = submitIntroEndTimeStr,
        onSubmitIntroEndTimeChanged = { submitIntroEndTimeStr = it },
        onSubmitIntroDismissed = { showSubmitIntroModal = false },
        onSubmitIntroSuccess = {
            submitIntroStartTimeSec = 0.0
            submitIntroEndTimeSec = 0.0
            submitIntroStatusMessage = null
            submitIntroStartTimeStr = "00:00"
            submitIntroEndTimeStr = "00:00"
            submitIntroSegmentType = "intro"
            showSubmitIntroModal = false
        },
    )
    LaunchedEffect(showSubtitleModal) {
        if (!showSubtitleModal) subtitleSyncPanel = null
    }
    SubtitleSyncPanel(
        panel = subtitleSyncPanel.takeIf { showSubtitleModal },
        positionMs = displayedPositionMs,
        userDelayMs = subtitleDelayMs,
        onAction = { action -> applySubtitleSyncAction(action) },
        onDismiss = { subtitleSyncPanel = null },
    )
    StreamInfoOverlay(
        visible = showStreamInfo,
        addonName = activeProviderName,
        addonLogo = activeAddonLogo,
        streamName = activeStreamTitle,
        streamDescription = activeStreamSubtitle,
        playbackEngine = playerController?.playbackEngine,
        serverPlayback = serverPlaybackSummary(),
        mediaInfo = streamMediaInfo,
        audioTrack = audioTracks.firstOrNull { it.index == selectedAudioIndex },
        subtitleTrack = subtitleTracks.firstOrNull { it.index == selectedSubtitleIndex }.takeIf { !useCustomSubtitles },
        addonSubtitle = selectedAddonSubtitle.takeIf { useCustomSubtitles },
        onDismiss = { showStreamInfo = false },
    )
    val switchEngineTarget = playerController?.playbackEngine?.switchTarget
    if (switchEngineTarget != null) {
        NuvioStatusModal(
            isVisible = showSwitchEngineConfirm,
            title = stringResource(Res.string.player_engine_switch_title, switchEngineTarget.label),
            message = stringResource(Res.string.player_engine_switch_message),
            confirmText = stringResource(Res.string.action_switch),
            dismissText = stringResource(Res.string.action_cancel),
            onConfirm = {
                showSwitchEngineConfirm = false
                switchPlaybackEngine()
            },
            onDismiss = { showSwitchEngineConfirm = false },
        )
    }
}
