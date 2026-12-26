package com.nuvio.app.features.player.desktop

import kotlinx.coroutines.withContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.withPermit

import nuvio.composeapp.generated.resources.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.IntSize
import co.touchlab.kermit.Logger
import com.nuvio.app.features.player.PlayerControlAddonSubtitleItem
import com.nuvio.app.features.player.PlayerControlEpisodeItem
import com.nuvio.app.features.player.PlayerControlFilterItem
import com.nuvio.app.features.player.PlayerControlPartyState
import com.nuvio.app.features.player.PlayerControlSeasonItem
import com.nuvio.app.features.player.PlayerControlShortcutItem
import com.nuvio.app.features.player.PlayerControlSourceItem
import com.nuvio.app.features.player.PlayerControlSubtitleCueItem
import com.nuvio.app.features.player.PlayerControlSubtitleLanguageItem
import com.nuvio.app.features.player.PlayerControlSubtitleOptionItem
import com.nuvio.app.features.player.AudioTrack
import com.nuvio.app.features.player.ParentalWarning
import com.nuvio.app.features.player.PlayerControlsAction
import com.nuvio.app.features.player.PlayerControlsState
import com.nuvio.app.features.player.PlayerChapter
import com.nuvio.app.features.player.PlayerSettingsRepository
import com.nuvio.app.features.player.MpvErrorLog
import com.nuvio.app.features.player.PlayerEngineController
import com.nuvio.app.features.player.PlayerSubtitleAttachment
import com.nuvio.app.features.player.PlayerMediaInfo
import com.nuvio.app.features.player.mpvHttpStatusCode
import com.nuvio.app.features.player.mpvMediaInfo
import com.nuvio.app.features.player.PlayerNowPlayingInfo
import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.player.PlayerResizeMode
import com.nuvio.app.features.player.SUBTITLE_DELAY_MAX_MS
import com.nuvio.app.features.player.findPreferredAudioTrackIndex
import com.nuvio.app.features.player.SUBTITLE_DELAY_MIN_MS
import com.nuvio.app.features.player.StartupSubtitleSelection
import com.nuvio.app.features.player.SubtitleColorSwatches
import com.nuvio.app.features.player.SubtitleFontResolver
import com.nuvio.app.features.player.SubtitleLocalFilePlatform
import com.nuvio.app.features.player.SubtitleOutlineColorSwatches
import com.nuvio.app.features.player.SubtitleStartupCoordinator
import com.nuvio.app.features.player.SubtitleStyleState
import com.nuvio.app.features.player.SubtitleTrack
import com.nuvio.app.features.player.inferForcedSubtitleTrack
import com.nuvio.app.features.player.isLocalSubtitleUri
import com.nuvio.app.features.player.resumeStartFraction
import com.nuvio.app.features.player.subtitleFormatBadgeForCodec
import com.nuvio.app.features.player.toStorageHexString
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import com.nuvio.app.features.streams.StreamSubtitle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.awt.Component
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import javax.swing.SwingUtilities
import kotlin.concurrent.Volatile
import kotlin.math.roundToInt

/**
 * Player-basics tests inject seek and controls lambdas. Production passes none,
 * so the real backend is used unchanged.
 */
private fun NativePlayerBackend.withTestCommandOverrides(
    seekByOverride: ((Long, Long) -> Unit)?,
    updateControlsOverride: ((Long, String) -> Unit)?,
): NativePlayerBackend {
    if (seekByOverride == null && updateControlsOverride == null) return this
    val delegate = this
    return object : NativePlayerBackend by delegate {
        override fun seekBy(handle: Long, offsetMs: Long) {
            val seek = seekByOverride
            if (seek != null) seek(handle, offsetMs) else delegate.seekBy(handle, offsetMs)
        }

        override fun updateControls(handle: Long, controlsJson: String) {
            val update = updateControlsOverride
            if (update != null) update(handle, controlsJson) else delegate.updateControls(handle, controlsJson)
        }
    }
}

internal typealias NativePlayerCreate = (
    Long,
    String,
    Array<String>,
    String,
    Boolean,
    Long,
    Float,
    String,
    Int,
    Boolean,
    Boolean,
    NativePlayerEventSink,
) -> Long

internal interface NativeSubtitleBridgeOps {
    fun configureStartupSubtitles(
        handle: Long,
        urls: Array<String>,
        titles: Array<String>,
        languages: Array<String>,
        selectedIndex: Int,
        disableAutoSelect: Boolean,
    )
    fun addSubtitleTrack(
        handle: Long,
        url: String,
        title: String,
        language: String,
        select: Boolean,
    )
    fun clearExternalSubtitles(handle: Long)
    fun clearExternalSubtitlesAndSelect(handle: Long, trackId: Int)
    fun selectSubtitleTrack(handle: Long, trackId: Int)
    fun subtitleTracksJson(handle: Long): String
}

/** The subtitle calls the controller makes, sent through the same backend as every other native call. */
internal class BackendSubtitleBridgeOps(private val backend: NativePlayerBackend) : NativeSubtitleBridgeOps {
    override fun configureStartupSubtitles(
        handle: Long,
        urls: Array<String>,
        titles: Array<String>,
        languages: Array<String>,
        selectedIndex: Int,
        disableAutoSelect: Boolean,
    ) = backend.configureStartupSubtitles(handle, urls, titles, languages, selectedIndex, disableAutoSelect)

    override fun addSubtitleTrack(handle: Long, url: String, title: String, language: String, select: Boolean) =
        backend.addSubtitleTrack(handle, url, title, language, select)

    override fun clearExternalSubtitles(handle: Long) = backend.clearExternalSubtitles(handle)
    override fun clearExternalSubtitlesAndSelect(handle: Long, trackId: Int) =
        backend.clearExternalSubtitlesAndSelect(handle, trackId)
    override fun selectSubtitleTrack(handle: Long, trackId: Int) = backend.selectSubtitleTrack(handle, trackId)
    override fun subtitleTracksJson(handle: Long): String = backend.subtitleTracksJson(handle)
}

internal class NativePlayerController(
    private val host: NativePlayerHost,
    backend: NativePlayerBackend = RealNativePlayerBackend,
    nativeCreate: NativePlayerCreate? = null,
    nativeDispose: ((Long) -> Unit)? = null,
    nativeSeekTo: ((Long, Long) -> Unit)? = null,
    nativeSeekBy: ((Long, Long) -> Unit)? = null,
    nativeUpdateControls: ((Long, String) -> Unit)? = null,
    private val isHostDisplayable: () -> Boolean = { host.isDisplayable },
    private val resolveHostView: () -> Long = { AwtNativeViewResolver.resolveNativeViewPointer(host) },
    private val isComponentDisplayable: (Component) -> Boolean = { component -> component.isDisplayable },
    private val resolveComponentView: (Component) -> Long = { component ->
        AwtNativeViewResolver.resolveNativeViewPointer(component)
    },
    private val createWaitTimeoutMs: Long = 5_000L,
    private val releaseTimeoutMs: Long = 10_000L,
    private val startupTimeoutMs: Long = 60_000L,
    private val startupNowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val startupIsOffline: () -> Boolean = {
        com.nuvio.app.core.network.NetworkStatusRepository.uiState.value.condition.let {
            it == com.nuvio.app.core.network.NetworkCondition.NoInternet || it == com.nuvio.app.core.network.NetworkCondition.ServersUnreachable
        }
    },
    private val onCreateWaitCompleted: () -> Unit = {},
    private val hideTimerNowMs: () -> Long = System::currentTimeMillis,
    private val hideTimerScheduler: DesktopTimerScheduler = SwingDesktopTimerScheduler,
    private val setHostControlsVisible: (Boolean) -> Unit = host::setControlsVisible,
    private val networkIdentity: () -> String = NativePlayerBridge::playbackNetworkIdentity,
    private val nativeRetryUnverified: (Long, String) -> Boolean = NativePlayerBridge::retryUnverified,
    private val playbackRetryDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO,
    private val rememberPlaybackNetwork: (String) -> Unit = PlaybackNetworkTrust.choices::remember,
    private val confirmUnverified: () -> Boolean = {
        val labels = kotlinx.coroutines.runBlocking {
            listOf(Res.string.playback_tls_title, Res.string.playback_tls_message, Res.string.playback_tls_stop, Res.string.playback_tls_anyway)
                .map { org.jetbrains.compose.resources.getString(it) }
        }
        javax.swing.JOptionPane.showOptionDialog(host, labels[1], labels[0],
            javax.swing.JOptionPane.DEFAULT_OPTION, javax.swing.JOptionPane.WARNING_MESSAGE, null,
            arrayOf(labels[2], labels[3]), labels[2]) == 1
    },
    private val lifecycleCoordinator: NativePlayerLifecycleCoordinator? = null,
    remoteCommandsEnabledByDefault: Boolean = true,
    private val resolvePlayableLocalSubtitle: suspend (
        url: String,
        headers: Map<String, String>,
        languageHint: String?,
    ) -> String? = SubtitleStartupCoordinator::resolvePlayableLocalSubtitle,
    private val resolveLocalFilePath: (String) -> String? = SubtitleLocalFilePlatform::resolveLocalFilePath,
    private val resolveSubtitleFont: (String) -> Pair<String, String> = { id ->
        SubtitleFontResolver.mpvFontName(id) to SubtitleFontResolver.fontsDir()
    },
    private val controlsScheduler: (() -> Unit) -> Unit = { ControlsWorkers.executor.execute(it) },
    private val loadControlsImage: (String) -> String? = WebviewImages::load,
    subtitleBridgeOps: NativeSubtitleBridgeOps? = null,
) : PlayerEngineController {
    private val usesInjectedCreateStub = nativeCreate != null && backend === RealNativePlayerBackend
    private val backend: NativePlayerBackend =
        (if (usesInjectedCreateStub) NoOpNativePlayerBackend else backend)
            .withTestCommandOverrides(nativeSeekBy, nativeUpdateControls)
    private val subtitleOps: NativeSubtitleBridgeOps = subtitleBridgeOps ?: BackendSubtitleBridgeOps(this.backend)
    private val nativeCreateOverride: NativePlayerCreate? = nativeCreate
    private val nativeDispose: (Long) -> Unit = nativeDispose ?: this.backend::dispose
    private val nativeSeekTo: (Long, Long) -> Unit = nativeSeekTo ?: this.backend::seekTo
    private val controlsPageUrlProvider: () -> String = this.backend::controlsPageUrl
    private companion object {
        val json = Json { ignoreUnknownKeys = true }
        val log = Logger.withTag("NativePlayerControls")

        /** Cap on waiting for the previous player's teardown so a hung one cannot block playback. */
        const val TEARDOWN_WAIT_MS = 5_000L
        val controlsImagePermits = kotlinx.coroutines.sync.Semaphore(2)
        val fontDispatcher = Dispatchers.IO.limitedParallelism(1)

        @Volatile
        var rememberedVolumeLevel: Float = DesktopPlayerVolumeStorage.loadVolumeLevel() ?: 1f

        @Volatile
        var rememberedResizeMode: PlayerResizeMode = PlayerResizeMode.Fit
    }

    private data class ReleaseCallback(
        val onReleased: () -> Unit,
        val onFailed: (String) -> Unit,
    )

    private val lifecycleLock = Any()
    private var currentNowPlayingTitle: String = ""
    private var currentNowPlayingSubtitle: String = ""
    private var currentArtworkUrl: String = ""
    private var explicitNowPlayingMetadataSet: Boolean = false
    private var fallbackHideTimer: DesktopPlayerHideTimer? = null

    @Volatile
    private var handle: Long = 0L

    /** Reparented surface target (for example the floating PiP holder), preserved across handle replacements. */
    @Volatile
    private var surfaceHostOverride: Component? = null

    /** Native teardown of the previous player, if one is still running. */
    @Volatile
    private var disposeInFlight: Thread? = null

    @Volatile
    private var pendingSource: PendingSource? = null
    @Volatile
    private var fallbackUserAgentHostToRemember: String? = null
    @Volatile
    private var releaseRequested: Boolean = false
    val isReleasing: Boolean
        get() = releaseRequested
    private val createsInFlight = mutableSetOf<Thread>()
    private var createWaitInFlight: Thread? = null
    private val releaseCallbacks = mutableListOf<ReleaseCallback>()
    private var releaseInFlight: Thread? = null
    private var releaseWatchdog: Thread? = null
    private var releaseTimedOut: Boolean = false
    private var terminalReleaseFailure: String? = null
    private var certificateFailurePending: Any? = null
    private var activeEventToken: Any? = null
    @Volatile
    private var controlsState = PlayerControlsState()
    private var controlsRequestedSeason: Int? = null
    @Volatile private var controlsImageUrls: Map<String, String> = emptyMap()
    private val controlsImageJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    private val controlsUpdates = LatestControlsUpdate<NativeControlsRequest>(controlsScheduler) { request ->
        val target = request.handle
        val images = ControlImageReferences()
        val payload = request.state.toControlsJson(request.key.isFullscreen, request.key.isInPip, images::reference)
        val send: () -> Unit = {
            withNativeHandle(target, request.source) {
                controlsImageUrls = images.sources.toMap()
                this.backend.updateControls(target, payload)
            }
        }
        send
    }
    private var pictureInPictureActive = false
    private var remoteCommandsEnabled = remoteCommandsEnabledByDefault
    private var miniPlayerMode = false
    private val _manualRefreshTick = MutableStateFlow(0L)
    val manualRefreshTick: StateFlow<Long> = _manualRefreshTick.asStateFlow()
    @Volatile
    private var lastKnownVideoSize: IntSize = IntSize.Zero
    private class VideoSizeRead(val handle: Long, val done: CountDownLatch = CountDownLatch(1))
    private var videoSizeRead: VideoSizeRead? = null
    private var videoSizeReadHandle = 0L
    private var lastVideoSizeReadNs = 0L
    private var lastSnapshotIncludedVideoSize = false
    private class NativeUse { var count = 0; val idle = CountDownLatch(1) }
    private val nativeUses = mutableMapOf<Long, NativeUse>()
    @Volatile
    private var currentVolumeLevel = rememberedVolumeLevel.coerceDesktopPlayerVolumeLevel()
    private var pendingSubtitleDelayMs: Int? = null
    private var pendingSubtitleStyle: SubtitleStyleState? = null
    private var pendingUseLibass: Boolean = false
    private var lastSentControlsStructureKey: NativeControlsStructureKey? = null
    private var onAction: (PlayerControlsAction) -> Boolean = { false }
    private var onEvent: (String, Double) -> Boolean = { _, _ -> false }
    private var onScrubChange: (Long) -> Boolean = { false }
    private var onScrubFinished: (Long) -> Boolean = { false }
    private var onExternalSubtitleLoadFailed: ((String) -> Unit)? = null
    private val subtitleScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val subtitleRequestGeneration = AtomicLong(0L)
    private val subtitleSelectionRequest = AtomicLong(0L)
    private val confirmedSubtitleSelection = AtomicLong(0L)
    private val subtitleAppearanceGeneration = AtomicLong(0L)
    @Volatile
    private var activeSubtitleJob: Job? = null
    @Volatile
    private var activeSubtitleUrl: String? = null
    @Volatile
    private var startupConfiguredForSource: String? = null
    @Volatile
    private var startupLoadedLocalPaths: Set<String> = emptySet()
    @Volatile
    private var startupSelectedLocalPath: String? = null
    @Volatile
    private var startupSelectedOriginalUrl: String? = null
    private fun isCurrentEvent(pending: PendingSource, token: Any): Boolean = synchronized(lifecycleLock) {
        !releaseRequested && pendingSource === pending && activeEventToken === token
    }

    private fun eventSink(pending: PendingSource, token: Any): NativePlayerEventSink {
        val errorLog = MpvErrorLog()
        return object : NativePlayerEventSink {
            override fun onPlayerEvent(type: String, value: Double) {
                if (type == "stateSynchronized" || type == "playbackSampleChanged") {
                    if (isCurrentEvent(pending, token)) _manualRefreshTick.update { it + 1L }
                    return
                }
                if (type == "mpvEndFileError" || type == "mpvEndFileAudioError") {
                    if (!isCurrentEvent(pending, token)) return
                    val logLine = errorLog.logLine()
                    val errorMessage = mpvEndFileErrorMessage(value.toInt(), logLine)
                    log.w {
                        "mpv_error code=${value.toInt()} source=${pending.sourceUrl.toPlaybackLogKey()} " +
                            "message=${errorMessage.replace('\n', ' ')}"
                    }
                    // An audio decoder or output failure is marked so the error screen can offer playback
                    // without sound. The marker is the one the player screen reads.
                    val reportedMessage = if (type == "mpvEndFileAudioError") {
                        "$AUDIO_ERROR_MESSAGE_PREFIX$errorMessage"
                    } else {
                        errorMessage
                    }
                    SwingUtilities.invokeLater {
                        if (!isCurrentEvent(pending, token)) return@invokeLater
                        if (!retryWithOtherUserAgent(pending, mpvHttpStatusCode(logLine))) {
                            failStartup(pending) { reportedMessage }
                        }
                    }
                    return
                }
                SwingUtilities.invokeLater {
                    if (isCurrentEvent(pending, token)) handlePlayerEvent(type, value, token)
                }
            }

            override fun onPlayerLog(prefix: String, level: Int, text: String) {
                mpvDiagnosticLogLine(prefix, level, text)?.let { line -> log.w { line } }
                errorLog.onLog(prefix, level, text)
            }
        }
    }

    init {
        lifecycleCoordinator?.registerController(this)
    }

    fun attach(
        sourceUrl: String,
        sourceHeaders: Map<String, String>,
        // libmpv `demuxer-lavf-o` value (ClearKey keys), empty for clear streams.
        lavfOptions: String = "",
        playWhenReady: Boolean,
        initialPositionMs: Long,
        initialProgressFraction: Float? = null,
        decoderPriority: Int,
        nvidiaRtxSuperResolutionEnabled: Boolean,
        nvidiaRtxHdrEnabled: Boolean = false,
        externalSubtitles: List<StreamSubtitle> = emptyList(),
        startupSubtitleSelection: StartupSubtitleSelection? = null,
        disableAudio: Boolean = false,
        sourceAudioUrl: String? = null,
        onError: (String?) -> Unit,
    ) {
        val requestedHeaders = DesktopPlaybackUserAgent.withDefaultUserAgent(sourceHeaders)
        val fallbackFromHostCache = DesktopPlaybackUserAgent.usesFallbackForHost(sourceUrl, requestedHeaders)
        val sentHeaders = if (fallbackFromHostCache) {
            DesktopPlaybackUserAgent.withFallbackUserAgent(requestedHeaders)
        } else {
            requestedHeaders
        }
        val headerLines = try { sentHeaders.toHeaderLines() } catch (error: IllegalArgumentException) {
            onError(error.message)
            return
        }
        fallbackUserAgentHostToRemember = null
        attachSource(
            PendingSource(
                sourceUrl = sourceUrl,
                headerLines = headerLines,
                sourceAudioUrl = sourceAudioUrl,
                requestedHeaders = requestedHeaders,
                fallbackFromHostCache = fallbackFromHostCache,
                userAgentRetried = false,
                lavfOptions = lavfOptions,
                playWhenReady = playWhenReady,
                initialPositionMs = initialPositionMs.coerceAtLeast(0L),
                initialProgressFraction = initialProgressFraction,
                decoderPriority = decoderPriority,
                nvidiaRtxSuperResolutionEnabled = nvidiaRtxSuperResolutionEnabled,
                nvidiaRtxHdrEnabled = nvidiaRtxHdrEnabled,
                externalSubtitles = externalSubtitles,
                startupSubtitleSelection = startupSubtitleSelection,
                disableAudio = disableAudio,
                onError = onError,
                startupStartedAtMs = startupNowMs(),
            )
        )
    }

    /** Starts the same source again with the other User-Agent after the server rejected the first one. */
    private fun retryWithOtherUserAgent(source: PendingSource, httpStatus: Int?): Boolean {
        val retryHeaders = DesktopPlaybackUserAgent.retryHeaders(
            httpStatus = httpStatus,
            sentHeaders = source.headerLines.toHeaderMap(),
            requestedHeaders = source.requestedHeaders,
            fallbackFromHostCache = source.fallbackFromHostCache,
            alreadyRetried = source.userAgentRetried,
        ) ?: return false
        val retryHeaderLines = try { retryHeaders.toHeaderLines() } catch (_: IllegalArgumentException) {
            return false
        }
        if (source.fallbackFromHostCache) {
            DesktopPlaybackUserAgent.forgetFallbackUserAgentHost(source.sourceUrl)
        }
        val positionMs = handle.takeIf { it != 0L }
            ?.let { current -> withNativeHandle(current, source) { runCatching { backend.positionMs(current) }.getOrNull() } }
            ?.takeIf { it > 0L }
            ?: source.initialPositionMs
        log.w {
            "retrying source=${source.sourceUrl.toPlaybackLogKey()} with " +
                "${if (source.fallbackFromHostCache) "browser" else "fallback"} User-Agent after HTTP $httpStatus"
        }
        fallbackUserAgentHostToRemember = source.sourceUrl.takeIf { !source.fallbackFromHostCache }
        attachSource(
            PendingSource(
                sourceUrl = source.sourceUrl,
                sourceAudioUrl = source.sourceAudioUrl,
                headerLines = retryHeaderLines,
                requestedHeaders = source.requestedHeaders,
                fallbackFromHostCache = false,
                userAgentRetried = true,
                lavfOptions = source.lavfOptions,
                playWhenReady = source.playWhenReady,
                initialPositionMs = positionMs,
                // A position read from the playing source replaces the saved fraction.
                initialProgressFraction = source.initialProgressFraction.takeIf { positionMs <= 0L },
                decoderPriority = source.decoderPriority,
                nvidiaRtxSuperResolutionEnabled = source.nvidiaRtxSuperResolutionEnabled,
                nvidiaRtxHdrEnabled = source.nvidiaRtxHdrEnabled,
                externalSubtitles = source.externalSubtitles,
                startupSubtitleSelection = source.startupSubtitleSelection,
                disableAudio = source.disableAudio,
                onError = source.onError,
                startupStartedAtMs = startupNowMs(),
            )
        )
        return true
    }

    private fun attachSource(pending: PendingSource) {
        cancelControlsImages()
        controlsRequestedSeason = null
        startupConfiguredForSource = null
        startupLoadedLocalPaths = emptySet()
        startupSelectedLocalPath = null
        startupSelectedOriginalUrl = null
        cancelInFlightSubtitleLoad()
        var terminalFailure: String? = null
        val accepted = synchronized(lifecycleLock) {
            when {
                releaseRequested -> false
                terminalReleaseFailure != null -> {
                    terminalFailure = terminalReleaseFailure
                    false
                }
                else -> {
                    pendingSource = pending
                    activeEventToken = null
                    certificateFailurePending = null
                    true
                }
            }
        }
        if (!accepted) {
            terminalFailure?.let { message -> SwingUtilities.invokeLater { pending.onError(message) } }
            return
        }
        log.d {
            "attach requested source=${pending.sourceUrl.toPlaybackLogKey()} headers=${pending.headerLines.size} " +
                "playWhenReady=${pending.playWhenReady} initialPositionMs=${pending.initialPositionMs} " +
                "decoderPriority=${pending.decoderPriority}"
        }
        host.onPeerReady = { attachPending() }
        if (isHostDisplayable()) {
            attachPending()
        }
    }

    private fun attachPending() {
        val pending = pendingSource ?: return
        SwingUtilities.invokeLater {
            val terminalFailure = synchronized(lifecycleLock) { terminalReleaseFailure }
            if (terminalFailure != null) {
                failStartup(pending) { terminalFailure }
                return@invokeLater
            }
            if (
                releaseRequested ||
                pendingSource !== pending ||
                pending.startupTimedOut ||
                !isHostDisplayable()
            ) {
                return@invokeLater
            }
            if (deferAttachUntilCreatesComplete()) return@invokeLater
            disposePlayerHandle()
            val localTeardown = disposeInFlight?.takeIf { it.isAlive }
            val externalTeardowns = lifecycleCoordinator?.pendingTeardownsExcluding(this).orEmpty()
            if (localTeardown == null && externalTeardowns.isEmpty()) {
                createPlayer(pending)
                return@invokeLater
            }
            // The previous player is still tearing down natively. Waiting off the EDT prevents
            // overlapping two native players across either source switches or session replacements.
            val teardownsToAwait = buildList {
                if (localTeardown != null) add(localTeardown)
                addAll(externalTeardowns)
            }
            Thread({
                val deadlineNanos = System.nanoTime() + TEARDOWN_WAIT_MS * 1_000_000L
                for (worker in teardownsToAwait) {
                    while (worker.isAlive) {
                        val remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L
                        if (remainingMs <= 0L) break
                        runCatching { worker.join(remainingMs.coerceAtLeast(1L)) }
                    }
                }
                val initialCompleted = teardownsToAwait.none { it.isAlive }
                SwingUtilities.invokeLater {
                    val terminalFailure = synchronized(lifecycleLock) { terminalReleaseFailure }
                    if (terminalFailure != null) {
                        failStartup(pending) { terminalFailure }
                        return@invokeLater
                    }
                    if (!releaseRequested && isHostDisplayable() && pendingSource === pending) {
                        val remainingExternal = lifecycleCoordinator?.pendingTeardownsExcluding(this).orEmpty()
                        when {
                            initialCompleted && remainingExternal.isEmpty() -> createPlayer(pending)
                            initialCompleted && System.nanoTime() < deadlineNanos -> attachPending()
                            else -> {
                                log.w { "attach aborted because previous native teardown exceeded ${TEARDOWN_WAIT_MS}ms" }
                                failStartup(pending) { "Previous player is still shutting down. Please try again." }
                            }
                        }
                    }
                }
            }, "nuvio-player-attach").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun deferAttachUntilCreatesComplete(): Boolean = synchronized(lifecycleLock) {
        createsInFlight.removeAll { worker -> !worker.isAlive }
        if (createsInFlight.isEmpty()) return@synchronized false
        if (createWaitInFlight?.isAlive == true) return@synchronized true
        val workers = createsInFlight.toList()
        val pendingAtWaitStart = pendingSource
        val worker = Thread({
            val deadlineNanos = System.nanoTime() + createWaitTimeoutMs * 1_000_000L
            var interrupted = false
            workers.forEach { create ->
                while (create.isAlive) {
                    val remainingNanos = deadlineNanos - System.nanoTime()
                    if (remainingNanos <= 0L) break
                    try {
                        val millis = (remainingNanos / 1_000_000L).coerceAtLeast(1L)
                        create.join(millis)
                    } catch (_: InterruptedException) {
                        interrupted = true
                    }
                }
            }
            if (interrupted) Thread.currentThread().interrupt()
            synchronized(lifecycleLock) {
                if (createWaitInFlight === Thread.currentThread()) createWaitInFlight = null
            }
            runCatching { onCreateWaitCompleted() }
            SwingUtilities.invokeLater {
                if (releaseRequested || !runCatching { isHostDisplayable() }.getOrDefault(false)) {
                    return@invokeLater
                }
                val (current, terminalFailure) = synchronized(lifecycleLock) {
                    createsInFlight.removeAll { create -> !create.isAlive }
                    pendingSource to terminalReleaseFailure
                }
                if (terminalFailure != null) {
                    current?.let { failed -> failStartup(failed) { terminalFailure } }
                    return@invokeLater
                }
                val capturedCreatesRemain = workers.any { create -> create.isAlive }
                when {
                    current == null -> Unit
                    !capturedCreatesRemain -> attachPending()
                    current !== pendingAtWaitStart -> attachPending()
                    else -> failStartup(current) { "Previous player is still starting. Please try again." }
                }
            }
        }, "nuvio-player-create-wait").apply { isDaemon = true }
        createWaitInFlight = worker
        worker.start()
        true
    }

    private fun resolveEffectiveHostViewPtr(): Long {
        val overrideHost = surfaceHostOverride
        if (overrideHost != null) {
            if (isComponentDisplayable(overrideHost)) {
                return resolveComponentView(overrideHost)
            }
            surfaceHostOverride = null
        }
        return resolveHostView()
    }

    private fun createPlayer(pending: PendingSource) {
        val terminalFailure = synchronized(lifecycleLock) { terminalReleaseFailure }
        if (terminalFailure != null) {
            failStartup(pending) { terminalFailure }
            return
        }
        // Resolving the AWT peer must happen on the EDT; everything after it must not.
        val hostViewPtr = runCatching { resolveEffectiveHostViewPtr() }
            .getOrElse { error ->
                log.w(error) { "attach failed to resolve host source=${pending.sourceUrl.toPlaybackLogKey()}" }
                failStartup(pending) { playbackFailureText(error.message) }
                return
            }
        val resolvedSource = mpvPlaybackSource(pending.sourceUrl, pending.sourceAudioUrl)

        val initialMiniPlayer = miniPlayerMode || controlsState.isInMiniPlayer
        val initialRemoteCommands = remoteCommandsEnabled

        // Native create blocks until the player's own UI thread finishes initialising, and that
        // thread creates child windows of the AWT host, which needs the EDT to keep pumping
        // messages. Creating on the EDT is therefore the same circular wait that the teardown had:
        // the app stops responding and Windows closes it as "stopped interacting" (Hang 1002).
        // Create off the EDT and come back to it for the parts that touch Swing state.
        val eventToken = Any()
        val createWorker = Thread({
            try {
                runCatching {
                    val createOverride = nativeCreateOverride
                    val createdHandle = if (createOverride != null) {
                        createOverride(
                            hostViewPtr,
                            resolvedSource,
                            pending.headerLines.toTypedArray(),
                            pending.lavfOptions,
                            pending.playWhenReady,
                            pending.initialPositionMs,
                            pending.initialProgressFraction.resumeStartFraction(pending.initialPositionMs) ?: 0f,
                            controlsPageUrlProvider(),
                            pending.decoderPriority,
                            pending.nvidiaRtxSuperResolutionEnabled,
                            pending.nvidiaRtxHdrEnabled,
                            eventSink(pending, eventToken),
                        )
                    } else {
                        backend.create(
                            hostViewPtr = hostViewPtr,
                            sourceUrl = resolvedSource,
                            headerLines = pending.headerLines.toTypedArray(),
                            lavfOptions = pending.lavfOptions,
                            playWhenReady = pending.playWhenReady,
                            initialPositionMs = pending.initialPositionMs,
                            initialProgressFraction =
                                pending.initialProgressFraction.resumeStartFraction(pending.initialPositionMs) ?: 0f,
                            controlsPageUrl = controlsPageUrlProvider(),
                            decoderPriority = pending.decoderPriority,
                            nvidiaRtxSuperResolutionEnabled = pending.nvidiaRtxSuperResolutionEnabled,
                            nvidiaRtxHdrEnabled = pending.nvidiaRtxHdrEnabled,
                            eventSink = eventSink(pending, eventToken),
                            inMiniPlayer = initialMiniPlayer,
                            remoteCommandsEnabled = initialRemoteCommands,
                        )
                    }
                    createdHandle.also { if (it == 0L) error("Native player did not return a handle.") }
                }.onSuccess { created ->
                    val mayConfigure = synchronized(lifecycleLock) {
                        !releaseRequested && !pending.startupTimedOut && pendingSource === pending && activeEventToken === eventToken
                    }
                    try {
                        if (mayConfigure) configureStartupSubtitlesSafe(created, pending, ownsUnpublishedHandle = true)
                    } catch (error: Throwable) {
                        runCatching { nativeDispose(created) }
                            .onFailure { recordTerminalDisposeFailure(it, "startup configuration", created) }
                        failStartup(pending) { playbackFailureText(error.message) }
                        return@onSuccess
                    }
                    val accepted = synchronized(lifecycleLock) {
                        if (!releaseRequested && !pending.startupTimedOut && terminalReleaseFailure == null && pendingSource === pending && activeEventToken === eventToken) {
                            handle = created
                            pending.nativeHandle = created
                            lastKnownVideoSize = IntSize.Zero
                            videoSizeReadHandle = 0L
                            lastSnapshotIncludedVideoSize = false
                            if (pending.disableAudio) {
                                runCatching { backend.selectAudioTrack(created, -1) }
                            }
                            true
                        } else {
                            false
                        }
                    }
                    if (!accepted) {
                        runCatching { nativeDispose(created) }
                            .onFailure { error -> recordTerminalDisposeFailure(error, "superseded create", created) }
                        return@onSuccess
                    }
                    SwingUtilities.invokeLater {
                        val shouldConfigure = synchronized(lifecycleLock) {
                            when {
                                handle != created -> false
                                pendingSource !== pending || pending.startupTimedOut || !isHostDisplayable() -> {
                                    handle = 0L
                                    lastSentControlsStructureKey = null
                                    startTrackedDisposeLocked(created)
                                    false
                                }
                                else -> true
                            }
                        }
                        if (!shouldConfigure) return@invokeLater
                        log.d {
                            "attach created handle=$created source=${resolvedSource.toPlaybackLogKey()} " +
                                "initialPositionMs=${pending.initialPositionMs}"
                        }
                        val currentHostViewPtr = runCatching { resolveEffectiveHostViewPtr() }.getOrNull()
                        withNativeHandle(created, pending) {
                            if (currentHostViewPtr != null && currentHostViewPtr != hostViewPtr) {
                                backend.reparentSurface(created, currentHostViewPtr)
                            }
                            backend.setRemoteCommandsEnabled(created, remoteCommandsEnabled)
                            if (miniPlayerMode) {
                                backend.setMiniPlayerMode(created, true)
                            }
                        }
                        DesktopPlayerPictureInPicture.onSurfaceCreated(this)
                        applyRememberedVolume()
                        updateControls(controlsState)
                        setResizeMode(rememberedResizeMode)
                        if (currentNowPlayingTitle.isNotEmpty() || currentArtworkUrl.isNotEmpty()) {
                            setNowPlayingMetadata(currentNowPlayingTitle, currentNowPlayingSubtitle, currentArtworkUrl)
                        }
                        applyPendingSubtitleSettings()
                        if (certificateFailurePending === eventToken) {
                            certificateFailurePending = null
                            handlePlayerEvent("certificateFailure", 0.0, eventToken)
                        }
                        _manualRefreshTick.update { it + 1L }
                        triggerFallbackRemoteStartupSubtitleIfNeeded(pending)
                    }
                }.onFailure { error ->
                    log.w(error) { "attach failed source=${pending.sourceUrl.toPlaybackLogKey()}" }
                    failStartup(pending) { playbackFailureText(error.message) }

                }
            } finally {
                synchronized(lifecycleLock) {
                    createsInFlight.remove(Thread.currentThread())
                    lifecycleCoordinator?.unregisterTeardown(Thread.currentThread())
                }
            }
        }, "nuvio-player-create").apply { isDaemon = true }
        var admissionFailure: String? = null
        val admitted = synchronized(lifecycleLock) {
            when {
                releaseRequested || pendingSource !== pending || pending.startupTimedOut -> false
                terminalReleaseFailure != null -> {
                    admissionFailure = terminalReleaseFailure
                    false
                }
                else -> {
                    activeEventToken = eventToken
                    createsInFlight += createWorker
                    createWorker.start()
                    true
                }
            }
        }
        if (!admitted) {
            admissionFailure?.let { message ->
                failStartup(pending) { message }
            }
            return
        }
    }

    fun setControlCallbacks(
        onAction: (PlayerControlsAction) -> Boolean,
        onEvent: (String, Double) -> Boolean,
        onScrubChange: (Long) -> Boolean,
        onScrubFinished: (Long) -> Boolean,
    ) {
        this.onAction = onAction
        this.onEvent = onEvent
        this.onScrubChange = onScrubChange
        this.onScrubFinished = onScrubFinished
        log.d { "control callbacks attached handle=$handle" }
        host.onCursorActivity = {
            this.onEvent("cursorActivity", 0.0)
        }
    }

    // The embedded controls WebView can lose keyboard focus when the desktop
    // window is reactivated (for example after alt-tab). Re-apply native focus
    // whenever the host window gains focus. Returns the uninstaller; null until
    // the host is inside a window (the ancestor does not exist before first paint).
    fun installWindowFocusForwarding(): (() -> Unit)? {
        val window = SwingUtilities.getWindowAncestor(host) ?: return null
        val listener = object : WindowAdapter() {
            override fun windowGainedFocus(event: WindowEvent) {
                requestKeyboardFocus()
            }
        }
        window.addWindowFocusListener(listener)
        return { window.removeWindowFocusListener(listener) }
    }

    /** The dock is on the browsing window, so auto-hide must not take the cursor away there. */
    private fun publishHostControlsVisible(
        visible: Boolean,
        inMiniPlayer: Boolean = controlsState.isInMiniPlayer,
    ) {
        setHostControlsVisible(visible || inMiniPlayer)
    }

    @Synchronized
    fun updateControls(state: PlayerControlsState) {
        val cursorVisible = DesktopPlayerHideTimer.computeDesktopCursorVisible(
            controlsVisible = state.controlsVisible,
            hasError = state.playbackErrorMessage.isNotBlank(),
            isLoading = state.isLoading,
        )
        publishHostControlsVisible(cursorVisible, state.isInMiniPlayer)
        val currentHandle = handle
        val current = currentHandle.takeIf { it != 0L } ?: run {
            controlsState = state
            return
        }
        val stateWithVolume = state.copy(
            volumeLevel = resolveDesktopPlayerVolumeLevel(
                requestedLevel = state.volumeLevel,
                currentLevel = currentVolumeLevel,
                rememberedLevel = rememberedVolumeLevel,
            ),
        )
        currentVolumeLevel = stateWithVolume.volumeLevel ?: currentVolumeLevel
        controlsState = stateWithVolume
        val isFullscreen = isDesktopAppFullscreen(SwingUtilities.getWindowAncestor(host))
        val selectedSeason = controlsRequestedSeason?.takeIf { requested -> stateWithVolume.episodeSeasons.any { it.season == requested } }
            ?: stateWithVolume.episodeSeasons.firstOrNull { it.isSelected }?.season
            ?: stateWithVolume.episodeItems.firstOrNull { it.isCurrent }?.season
            ?: stateWithVolume.episodeItems.firstOrNull()?.season
        val visibleState = stateWithVolume.copy(
            episodeItems = if (stateWithVolume.showEpisodes) stateWithVolume.episodeItems.filter { it.season == selectedSeason } else emptyList(),
            episodeSeasons = stateWithVolume.episodeSeasons.map { it.copy(isSelected = it.season == selectedSeason) },
        )
        val structureKey = NativeControlsStructureKey(
            state = visibleState.nativeControlsStructureKey(),
            isFullscreen = isFullscreen,
            isInPip = DesktopPlayerPictureInPicture.isEnabled,
        )
        if (structureKey == lastSentControlsStructureKey) return
        lastSentControlsStructureKey = structureKey
        controlsUpdates.offer(NativeControlsRequest(current, structureKey, visibleState, pendingSource))
    }

    @Synchronized
    fun setRemoteCommandsEnabled(enabled: Boolean) {
        remoteCommandsEnabled = enabled
        handle.takeIf { it != 0L }?.let { current ->
            withNativeHandle(current) { backend.setRemoteCommandsEnabled(current, enabled) }
        }
    }

    @Synchronized
    fun setMiniPlayerMode(inMiniPlayer: Boolean) {
        if (miniPlayerMode == inMiniPlayer) return
        miniPlayerMode = inMiniPlayer
        handle.takeIf { it != 0L }?.let { current ->
            withNativeHandle(current) { backend.setMiniPlayerMode(current, inMiniPlayer) }
        }
    }

    private fun cancelControlsImages() {
        controlsImageJobs.values.forEach { it.cancel() }
        controlsImageJobs.clear()
        controlsImageUrls = emptyMap()
    }

    private fun requestControlsImage(key: String) {
        val target = handle.takeIf { it != 0L } ?: return
        val source = controlsImageUrls[key]
        if (source == null) {
            withNativeHandle(target) { backend.setControlsImage(target, key, null) }
            return
        }
        val owner = pendingSource
        val job = subtitleScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val data = controlsImagePermits.withPermit { kotlinx.coroutines.runInterruptible { loadControlsImage(source) } }
                if (kotlinx.coroutines.currentCoroutineContext().isActive) {
                    withNativeHandle(target, owner) { backend.setControlsImage(target, key, data) }
                }
            } finally { controlsImageJobs.remove(key, coroutineContext[Job]) }
        }
        if (controlsImageJobs.putIfAbsent(key, job) == null) job.start() else job.cancel()
    }

    fun onDesktopFullscreenChanged() {
        lastSentControlsStructureKey = null
        updateControls(controlsState)
        requestKeyboardFocus()
    }

    fun reparentSurface(host: Component): Boolean {
        if (!isComponentDisplayable(host)) return false
        val pointer = runCatching { resolveComponentView(host) }
            .onFailure { error -> log.w(error) { "failed to resolve PiP native host ${host.javaClass.name}" } }
            .getOrNull() ?: return false
        val nextOverride = host.takeIf { it !== this.host }
        val (current, hasPendingOrCreating) = synchronized(lifecycleLock) {
            createsInFlight.removeAll { !it.isAlive }
            handle to (!releaseRequested && (pendingSource != null || createsInFlight.isNotEmpty()))
        }
        if (current != 0L) {
            if (withNativeHandle(current) { backend.reparentSurface(current, pointer) } != true) return false
            surfaceHostOverride = nextOverride
            return true
        }
        if (hasPendingOrCreating) {
            surfaceHostOverride = nextOverride
            return true
        }
        return false
    }

    fun layoutNativeSubviews() {
        val current = handle.takeIf { it != 0L } ?: return
        withNativeHandle(current) { backend.layoutNativeSubviews(current) }
    }

    fun requestKeyboardFocus() {
        SwingUtilities.invokeLater {
            val current = handle.takeIf { it != 0L } ?: return@invokeLater
            if (DesktopPlayerPictureInPicture.isEnabled) {
                DesktopPlayerPictureInPicture.pipWindow?.videoHolderPanel?.requestFocusInWindow()
                withNativeHandle(current) { backend.requestFocus(current) }
                return@invokeLater
            }
            if (controlsState.isInMiniPlayer || !isHostDisplayable()) return@invokeLater
            host.requestFocusInWindow()
            withNativeHandle(current) { backend.requestFocus(current) }
        }
    }

    fun releaseKeyboardFocusToWindow() {
        SwingUtilities.invokeLater {
            host.resetCursorVisibility()
            val window = SwingUtilities.getWindowAncestor(host) ?: return@invokeLater
            if (host.hasFocus()) {
                window.requestFocusInWindow()
            }
        }
    }

    override fun updateNowPlayingMetadata(info: PlayerNowPlayingInfo) {
        explicitNowPlayingMetadataSet = true
        setNowPlayingMetadata(info.title, info.subtitle, info.artworkUrl)
    }

    override fun clearNowPlayingInfo() {
        explicitNowPlayingMetadataSet = false
        setNowPlayingMetadata("", "", "")
    }

    fun updatePresenceNowPlayingFallback(title: String?, subtitle: String?, artworkUrl: String?) {
        if (explicitNowPlayingMetadataSet) return
        setNowPlayingMetadata(title, subtitle, artworkUrl)
    }

    fun setNowPlayingMetadata(title: String?, subtitle: String?, artworkUrl: String?) {
        if (DesktopHostOs.current != DesktopHostOs.MACOS) return
        synchronized(lifecycleLock) {
            currentNowPlayingTitle = title.orEmpty()
            currentNowPlayingSubtitle = subtitle.orEmpty()
            currentArtworkUrl = artworkUrl.orEmpty()
            val url = currentArtworkUrl
            val image = WebviewImages.resolve(url) {
                SwingUtilities.invokeLater {
                    synchronized(lifecycleLock) {
                        if (currentArtworkUrl == url && !releaseRequested) {
                            setNowPlayingMetadata(currentNowPlayingTitle, currentNowPlayingSubtitle, url)
                        }
                    }
                }
            }
            val current = handle
            if (!releaseRequested && current != 0L) {
                withNativeHandle(current) {
                    backend.setNowPlayingMetadata(
                        current,
                        currentNowPlayingTitle,
                        currentNowPlayingSubtitle,
                        image,
                    )
                }
            }
        }
    }

    fun isPausedForMediaControls(): Boolean {
        val current = handle.takeIf { it != 0L } ?: return true
        return withNativeHandle(current) {
            runCatching { backend.isPaused(current) || backend.isEnded(current) }.getOrDefault(true)
        } ?: true
    }

    fun dispatchMediaPlayback(play: Boolean?) {
        SwingUtilities.invokeLater {
            val current = handle
            if (current == 0L || releaseRequested) return@invokeLater
            val paused = withNativeHandle(current) {
                runCatching { backend.isPaused(current) }.getOrDefault(true)
            } ?: return@invokeLater
            if (play == null || play == paused) {
                handlePlayerEvent("keyboardToggle", 0.0)
            }
        }
    }

    @Synchronized
    fun setResizeMode(mode: PlayerResizeMode) {
        rememberedResizeMode = mode
        applyResizeMode()
    }

    @Synchronized
    fun setPictureInPictureActive(active: Boolean) {
        pictureInPictureActive = active
        if (!active) {
            surfaceHostOverride = null
        }
        applyResizeMode()
    }

    private fun applyResizeMode() {
        val mode = desktopEffectiveResizeMode(rememberedResizeMode, pictureInPictureActive)
        handle.takeIf { it != 0L }?.let { current ->
            withNativeHandle(current) {
                backend.setResizeMode(
                    handle = current,
                    mode = when (mode) {
                        PlayerResizeMode.Fit -> 0
                        PlayerResizeMode.Fill -> 1
                        PlayerResizeMode.Zoom -> 2
                        PlayerResizeMode.Stretch -> 3
                    },
                )
            }
        }
    }

    private fun handlePlayerEvent(type: String, value: Double) {
        handlePlayerEvent(type, value, activeEventToken)
    }

    private fun handlePlayerEvent(type: String, value: Double, eventToken: Any?) {
        if (type.shouldLogNativeControlEvent()) {
            log.d { "event received handle=$handle type=$type value=$value" }
        }
        if (type.startsWith("controlsImage:")) {
            requestControlsImage(type.substringAfter(':'))
            return
        }
        if (type.startsWith("controlsImageStopped:")) {
            controlsImageJobs.remove(type.substringAfter(':'))?.cancel()
            return
        }
        when (type) {
            "subtitleSelectionConfirmed" -> {
                if (value.toLong() == subtitleSelectionRequest.get()) {
                    confirmedSubtitleSelection.set(value.toLong())
                    _manualRefreshTick.update { it + 1L }
                    onEvent("tracksChanged", 0.0)
                }
            }
            "episodeSeason" -> {
                controlsRequestedSeason = value.toInt()
                updateControls(controlsState)
            }
            "tracksChanged" -> {
                _manualRefreshTick.update { it + 1L }
                onEvent(type, value)
            }
            "playbackFailed" -> {
                val pending = pendingSource ?: return
                failStartup(pending) { org.jetbrains.compose.resources.getString(Res.string.player_error_video_startup_failed) }
            }
            "certificateFailure" -> {
                val (current, source) = synchronized(lifecycleLock) {
                    if (releaseRequested || activeEventToken !== eventToken) return
                    if (handle == 0L) { certificateFailurePending = eventToken; return }
                    handle to pendingSource
                }
                val network = networkIdentity()
                if (network.isBlank()) return
                val approved = confirmUnverified()
                // Revalidate the nested dialog, then await native execution off the event thread.
                val accepted = synchronized(lifecycleLock) {
                    approved && handle == current && activeEventToken === eventToken && pendingSource === source && !releaseRequested
                }
                if (accepted) subtitleScope.launch(playbackRetryDispatcher) {
                    val retried = withNativeHandle(current, source) {
                        networkIdentity() == network && nativeRetryUnverified(current, network)
                    } == true
                    SwingUtilities.invokeLater {
                        val currentRequest = synchronized(lifecycleLock) {
                            handle == current && activeEventToken === eventToken && pendingSource === source && !releaseRequested
                        }
                        if (retried && currentRequest && networkIdentity() == network) rememberPlaybackNetwork(network)
                    }
                }
            }
            "cursorActivity" -> {
                if (!onEvent(type, value)) {
                    ensureFallbackHideTimer().onMouseMoved()
                }
            }
            "keepChromeVisible" -> {
                if (!onEvent(type, value)) {
                    val timer = ensureFallbackHideTimer()
                    if (value >= 0.5) {
                        timer.onInteractionStarted()
                    } else {
                        if (timer.currentState().isPointerDown) {
                            timer.onInteractionEnded()
                        }
                        timer.onMouseMoved()
                    }
                }
            }
            "chromeInteraction" -> {
                if (!onEvent(type, value)) {
                    val timer = ensureFallbackHideTimer()
                    if (value >= 0.5) {
                        timer.onInteractionStarted()
                    } else {
                        timer.onInteractionEnded()
                    }
                }
            }
            "hideChrome" -> {
                publishHostControlsVisible(false)
                if (!onEvent(type, value)) {
                    ensureFallbackHideTimer().onControlsHidden()
                }
            }
            "stateSynchronized", "playbackSampleChanged" -> _manualRefreshTick.update { it + 1L }
            "scrubChange" -> {
                val handled = onScrubChange(value.toLong())
                log.d { "scrubChange positionMs=${value.toLong()} handled=$handled handle=$handle" }
                if (!handled) {
                    ensureFallbackHideTimer().onScrubbingChanged(true)
                    updateLocalProgress(value.toLong())
                }
            }
            "scrubFinish" -> {
                val scrubHandled = onScrubFinished(value.toLong())
                log.d { "scrubFinish positionMs=${value.toLong()} handled=$scrubHandled handle=$handle" }
                if (!scrubHandled) {
                    ensureFallbackHideTimer().onScrubbingChanged(false)
                    seekTo(value.toLong())
                }
            }
            "toggleFullscreen" -> {
                if (onEvent(type, value)) 
                    return
                if (DesktopPlayerPictureInPicture.isEnabled) {
                    DesktopPlayerPictureInPicture.toggle()
                } else {
                    val targetWindow = SwingUtilities.getWindowAncestor(host)
                    if (value >= 0.5) {
                        exitDesktopAppFullscreen(targetWindow)
                    } else {
                        toggleDesktopAppFullscreen(targetWindow)
                    }
                    onDesktopFullscreenChanged()
                }
            }
            "mediaPlay",
            "mediaPause" -> {
                if (onEvent(type, value)) return
                applyFallbackPlaybackState(play = type == "mediaPlay")
            }
            "mediaNext" -> {
                if (onEvent(type, value)) return
                fallbackSeekBy(10_000L)
            }
            "mediaPrevious" -> {
                if (onEvent(type, value)) return
                fallbackSeekBy(-10_000L)
            }
            "setPlaybackState",
            "setPlaybackStateQuiet" -> {
                if (onEvent(type, value)) return
                applyFallbackPlaybackState(play = value >= 0.5)
            }
            "dragWindow" -> backend.beginWindowDrag(handle)
            "volumeChange" -> setFallbackVolume(value.toFloat())
            "volumeChangeTemporary" -> setTemporaryVolume(value.toFloat())
            "setPlaybackSpeed" -> {
                if (onEvent(type, value)) return
                setPlaybackSpeed(value.toFloat())
            }
            else -> {
                val eventHandled = onEvent(type, value)
                if (type.shouldLogNativeControlEvent()) {
                    log.d { "event delegated type=$type handled=$eventHandled handle=$handle" }
                }
                if (eventHandled) return
                val action = type.toPlayerControlsAction()
                if (action == null) return
                val actionHandled = onAction(action)
                log.d { "action delegated action=$action handled=$actionHandled handle=$handle" }
                if (!actionHandled) {
                    handleFallbackAction(action)
                }
            }
        }
    }

    @Synchronized
    private fun ensureFallbackHideTimer(): DesktopPlayerHideTimer {
        fallbackHideTimer?.let { return it }
        return DesktopPlayerHideTimer(
            nowMs = hideTimerNowMs,
            scheduler = hideTimerScheduler,
        ) { hideState ->
            val current = handle
            if (current == 0L || releaseRequested) return@DesktopPlayerHideTimer
            SwingUtilities.invokeLater {
                if (!releaseRequested && controlsState.controlsVisible != hideState.controlsVisible) {
                    updateControls(controlsState.copy(controlsVisible = hideState.controlsVisible))
                } else if (!releaseRequested) {
                    publishHostControlsVisible(hideState.cursorVisible)
                }
            }
        }.also { fallbackHideTimer = it }
    }

    private fun applyFallbackPlaybackState(play: Boolean) {
        pendingSource?.startupWantsToPlay = play
        val current = handle
        if (current == 0L) return
        withNativeHandle(current) {
            if (play && backend.isEnded(current)) {
                nativeSeekTo(current, 0L)
            }
            backend.setPaused(current, !play)
        }
    }

    @Synchronized
    private fun updateLocalProgress(positionMs: Long) {
        controlsState = controlsState.copy(positionMs = positionMs)
        updateControls(controlsState)
    }

    private fun handleFallbackAction(action: PlayerControlsAction) {
        log.d { "fallback action=$action handle=$handle" }
        when (action) {
            PlayerControlsAction.TogglePlayback,
            PlayerControlsAction.KeyboardTogglePlayback -> {
                val current = handle
                if (current == 0L) return
                withNativeHandle(current) {
                    val isEnded = backend.isEnded(current)
                    val isPaused = backend.isPaused(current)
                    if (isEnded) {
                        nativeSeekTo(current, 0L)
                        backend.setPaused(current, false)
                    } else {
                        backend.setPaused(current, !isPaused)
                    }
                }
            }
            PlayerControlsAction.SeekBack,
            PlayerControlsAction.KeyboardSeekBack -> fallbackSeekBy(-10_000L)
            PlayerControlsAction.SeekForward,
            PlayerControlsAction.KeyboardSeekForward -> fallbackSeekBy(10_000L)
            PlayerControlsAction.KeyboardVolumeDown -> adjustFallbackVolume(-10f)
            PlayerControlsAction.KeyboardVolumeUp -> adjustFallbackVolume(10f)
            PlayerControlsAction.PictureInPicture -> togglePictureInPictureFromShortcut()
            PlayerControlsAction.Speed -> cycleFallbackSpeed()
            else -> Unit
        }
    }

    fun togglePictureInPictureFromShortcut() {
        DesktopPlayerPictureInPicture.toggle()
    }

    override fun adjustVolumeBy(deltaFraction: Float): Boolean {
        adjustFallbackVolume(deltaFraction * 100f)
        return true
    }

    @Synchronized
    private fun adjustFallbackVolume(delta: Float) {
        val current = handle
        if (current != 0L) {
            val currentLevel = resolveDesktopPlayerVolumeLevel(
                requestedLevel = null,
                currentLevel = currentVolumeLevel,
                rememberedLevel = rememberedVolumeLevel,
            )
            val nextLevel = (currentLevel + (delta / 100f)).coerceDesktopPlayerVolumeLevel()
            setFallbackVolume(nextLevel)
        }
    }

    @Synchronized
    private fun setFallbackVolume(level: Float) {
        val current = handle
        if (current != 0L) {
            val nextLevel = level.coerceDesktopPlayerVolumeLevel()
            rememberedVolumeLevel = nextLevel
            currentVolumeLevel = nextLevel
            DesktopPlayerVolumeStorage.saveVolumeLevel(nextLevel)
            withNativeHandle(current) { backend.setVolume(current, nextLevel) }
            controlsState = controlsState.copy(volumeLevel = nextLevel)
            updateControls(controlsState)
        }
    }

    @Synchronized
    private fun setTemporaryVolume(level: Float) {
        val current = handle
        if (current != 0L) {
            val nextLevel = level.coerceDesktopPlayerVolumeLevel()
            currentVolumeLevel = nextLevel
            withNativeHandle(current) { backend.setVolume(current, nextLevel) }
            controlsState = controlsState.copy(volumeLevel = nextLevel)
            updateControls(controlsState)
        }
    }

    /**
     * Quietens playback for a sleep-timer fade. Scales the level being heard now,
     * so a mute stays silent. The slider and the saved volume stay put.
     * A fraction of 1 puts the heard level back.
     */
    @Synchronized
    override fun setVolumeFade(fraction: Float) {
        val current = handle
        if (current == 0L) return
        val scaled = sleepTimerFadeOutputLevel(
            audibleLevel = currentVolumeLevel,
            rememberedLevel = rememberedVolumeLevel,
            fraction = fraction,
        )
        withNativeHandle(current) { backend.setVolume(current, scaled) }
    }

    @Synchronized
    private fun applyRememberedVolume() {
        val current = handle
        if (current == 0L) return
        val level = rememberedVolumeLevel.coerceDesktopPlayerVolumeLevel()
        currentVolumeLevel = level
        withNativeHandle(current) { backend.setVolume(current, level) }
        controlsState = controlsState.copy(volumeLevel = level)
        log.d { "applied remembered volume level=$level handle=$current" }
    }

    private fun fallbackSeekBy(offsetMs: Long) {
        val current = handle
        if (current != 0L) {
            withNativeHandle(current) { backend.seekBy(current, offsetMs) }
            _manualRefreshTick.update { it + 1L }
        }
    }

    private fun cycleFallbackSpeed() {
        val current = handle
        if (current == 0L) return
        val speeds = listOf(1f, 1.25f, 1.5f, 2f)
        withNativeHandle(current) {
            val currentSpeed = backend.speed(current)
            val next = speeds.firstOrNull { it > currentSpeed + 0.01f } ?: speeds.first()
            backend.setSpeed(current, next)
        }
    }

    private fun <T> withNativeHandle(target: Long, owner: Any? = pendingSource, action: () -> T): T? {
        val use = synchronized(lifecycleLock) {
            if (releaseRequested || handle != target || target == 0L || pendingSource !== owner) return null
            nativeUses.getOrPut(target) { NativeUse() }.also { it.count++ }
        }
        return try { action() } finally {
            synchronized(lifecycleLock) {
                if (--use.count == 0) { nativeUses.remove(target); use.idle.countDown() }
            }
        }
    }

    private fun awaitNativeUses(target: Long) {
        val pending = synchronized(lifecycleLock) { nativeUses[target]?.idle } ?: return
        var interrupted = false
        while (true) {
            try { pending.await(); break } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun failStartup(pending: PendingSource, message: suspend () -> String?) {
        val accepted = synchronized(lifecycleLock) {
            if (releaseRequested || pendingSource !== pending || pending.startupTimedOut) false else {
                pending.startupTimedOut = true
                activeEventToken = null
                true
            }
        }
        if (!accepted) return
        subtitleScope.launch {
            val text = message()
            SwingUtilities.invokeLater {
                if (!releaseRequested && pendingSource === pending) pending.onError(text)
            }
        }
    }

    private fun refreshVideoSize(current: Long, includeVideoSize: Boolean) {
        synchronized(lifecycleLock) {
            if (releaseRequested || handle != current || videoSizeRead != null) return
            val returningToFullPlayer = includeVideoSize && !lastSnapshotIncludedVideoSize
            lastSnapshotIncludedVideoSize = includeVideoSize
            if (!includeVideoSize && lastKnownVideoSize != IntSize.Zero) return
            val now = System.nanoTime()
            if (!returningToFullPlayer && videoSizeReadHandle == current && now - lastVideoSizeReadNs < 2_000_000_000L) return
            videoSizeReadHandle = current
            lastVideoSizeReadNs = now
            val read = VideoSizeRead(current)
            videoSizeRead = read
            ControlsWorkers.executor.execute {
                try {
                    val size = runCatching {
                        desktopMpvVideoSize { name -> backend.stringProperty(current, name) }
                    }.getOrDefault(IntSize.Zero)
                    synchronized(lifecycleLock) {
                        if (!releaseRequested && handle == current && size != IntSize.Zero && lastKnownVideoSize != size) {
                            lastKnownVideoSize = size
                            _manualRefreshTick.update { it + 1L }
                        }
                    }
                } finally {
                    synchronized(lifecycleLock) { if (videoSizeRead === read) videoSizeRead = null }
                    read.done.countDown()
                }
            }
        }
    }

    private fun awaitRead(done: CountDownLatch?) {
        if (done == null) return
        var interrupted = false
        while (true) {
            try { done.await(); break } catch (_: InterruptedException) { interrupted = true }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private fun awaitVideoSizeRead(current: Long) {
        val done = synchronized(lifecycleLock) { videoSizeRead?.takeIf { it.handle == current }?.done }
        awaitRead(done)
    }

    private fun checkStartup(snapshot: PlayerPlaybackSnapshot, owner: PendingSource?) {
        val now = startupNowMs()
        val offline = startupIsOffline()
        val expired = synchronized(lifecycleLock) {
            val pending = pendingSource ?: return
            if (pending !== owner) return
            if (releaseRequested || pending.startupCompleted || pending.startupTimedOut) return
            if (!snapshot.isLoading) { pending.startupCompleted = true; return }
            val elapsed = pending.startupClock.read(now, held = !pending.startupWantsToPlay || offline)
            if (elapsed < startupTimeoutMs) return
            pending
        }
        handle.takeIf { it != 0L }?.let { current ->
            withNativeHandle(current, expired) { backend.setPaused(current, true) }
        }
        failStartup(expired) { org.jetbrains.compose.resources.getString(Res.string.player_error_video_startup_timeout) }
    }

    fun snapshot(includeVideoSize: Boolean = true): PlayerPlaybackSnapshot {
        val sampledAtMs = com.nuvio.app.features.player.playerSampleTimeMs()
        val owner = pendingSource
        val current = handle
        val snapshot = runCatching {
            withNativeHandle(current, owner) {
                if (owner != null && owner.nativeHandle != current) return@withNativeHandle PlayerPlaybackSnapshot()
                val isLoading = backend.isLoading(current)
                refreshVideoSize(current, includeVideoSize)
                val videoSize = lastKnownVideoSize
                val sample = backend.positionSample(current)
                val isEnded = sample.getOrNull(4)?.let { it != 0L } ?: backend.isEnded(current)
                fallbackUserAgentHostToRemember?.let { url ->
                    if (!isLoading && videoSize.width > 0) {
                        fallbackUserAgentHostToRemember = null
                        DesktopPlaybackUserAgent.rememberFallbackUserAgentHost(url)
                    }
                }
                PlayerPlaybackSnapshot(
                    isLoading = isLoading,
                    isPlaying = !backend.isPaused(current) && !isLoading && !isEnded,
                    isEnded = isEnded,
                    durationMs = backend.durationMs(current),
                    positionMs = sample.getOrElse(0) { 0L },
                    bufferedPositionMs = backend.bufferedPositionMs(current),
                    playbackSpeed = backend.speed(current),
                    videoWidth = videoSize.width,
                    videoHeight = videoSize.height,
                    seekSerial = sample.getOrElse(1) { 0L },
                    completedReplaySeekId = sample.getOrElse(2) { 0L },
                    cancelledReplaySeekId = sample.getOrElse(3) { 0L },
                    sampledAtMs = sampledAtMs,
                )
            }
        }.getOrNull() ?: PlayerPlaybackSnapshot(isLoading = true)
        checkStartup(snapshot, owner)
        return synchronized(lifecycleLock) {
            if (!releaseRequested && handle == current && pendingSource === owner) snapshot
            else PlayerPlaybackSnapshot(isLoading = true)
        }
    }

    fun releaseBeforeNavigation(onReleased: () -> Unit) {
        releaseBeforeNavigation(onReleased, onReleaseFailed = {})
    }

    override fun releaseBeforeNavigation(
        onReleased: () -> Unit,
        onReleaseFailed: (String) -> Unit,
    ) {
        synchronized(lifecycleLock) {
            releaseRequested = true
            activeEventToken = null
            certificateFailurePending = null
            createsInFlight.removeAll { !it.isAlive }
            lifecycleCoordinator?.registerTeardowns(this, createsInFlight)
            lifecycleCoordinator?.registerTeardown(this, disposeInFlight)
        }
        host.resetCursorVisibility()
        invalidateForRelease()
        val callback = ReleaseCallback(onReleased, onReleaseFailed)
        var shouldStart = false
        var immediateFailure: String? = null
        val worker = synchronized(lifecycleLock) {
            val active = releaseInFlight?.takeIf { it.isAlive }
            when {
                terminalReleaseFailure != null -> {
                    immediateFailure = terminalReleaseFailure
                    active ?: Thread.currentThread()
                }
                active != null && releaseTimedOut -> {
                    immediateFailure = "Native player is still shutting down. Please retry or quit Nuvio."
                    active
                }
                else -> {
                    releaseCallbacks += callback
                    active ?: Thread({
                        try {
                            awaitThreadCompletion(disposeInFlight, "native teardown")
                            awaitInFlightCreates()
                            // A create worker publishes/configures its result on the EDT before leaving
                            // createsInFlight. Release must drain those already-queued callbacks before
                            // taking the final disposal snapshot: a stale publication can reject its
                            // handle and start a tracked disposal after the create thread has exited.
                            awaitSwingCallbacksQueuedByCreates()
                            awaitThreadCompletion(disposeInFlight, "native teardown queued by create")
                            var failureMessage = synchronized(lifecycleLock) { terminalReleaseFailure }
                            val current = if (failureMessage == null) detachPlayerHandle() else 0L
                            if (current != 0L) {
                                log.d { "pre-navigation dispose started handle=$current" }
                                awaitVideoSizeRead(current)
                                awaitNativeUses(current)
                                runCatching { nativeDispose(current) }
                                    .onSuccess { log.d { "pre-navigation dispose completed handle=$current" } }
                                    .onFailure { error ->
                                        failureMessage = "Native player shutdown failed. Quit Nuvio before removing the player."
                                        log.w(error) { "pre-navigation dispose failed handle=$current" }
                                    }
                            }
                            val callbacks = synchronized(lifecycleLock) {
                                releaseInFlight = null
                                releaseTimedOut = false
                                if (failureMessage != null) terminalReleaseFailure = failureMessage
                                releaseCallbacks.toList().also { releaseCallbacks.clear() }
                            }
                            SwingUtilities.invokeLater {
                                callbacks.forEach { pending ->
                                    val invoke = if (failureMessage == null) {
                                        { pending.onReleased() }
                                    } else {
                                        { pending.onFailed(failureMessage) }
                                    }
                                    runCatching(invoke)
                                        .onFailure { error -> log.w(error) { "release callback failed" } }
                                }
                            }
                        } finally {
                            val watchdogToStop = synchronized(lifecycleLock) {
                                releaseWatchdog.also { releaseWatchdog = null }
                            }
                            watchdogToStop?.interrupt()
                            lifecycleCoordinator?.unregisterTeardown(Thread.currentThread())
                            lifecycleCoordinator?.unregisterController(this)
                        }
                    }, "nuvio-player-release").apply {
                        isDaemon = true
                        releaseInFlight = this
                        releaseTimedOut = false
                        shouldStart = true
                    }
                }
            }
        }
        if (immediateFailure != null) {
            SwingUtilities.invokeLater {
                runCatching { callback.onFailed(immediateFailure) }
                    .onFailure { error -> log.w(error) { "immediate release failure callback failed" } }
            }
            return
        }
        if (shouldStart) {
            lifecycleCoordinator?.registerTeardown(this, worker, allowUnstarted = true)
            worker.start()
            val startedWatchdog = startReleaseWatchdog(worker)
            synchronized(lifecycleLock) {
                if (releaseInFlight === worker && worker.isAlive) {
                    releaseWatchdog = startedWatchdog
                } else {
                    startedWatchdog.interrupt()
                }
            }
        }
    }

    private fun startReleaseWatchdog(worker: Thread): Thread =
        Thread({
            try {
                Thread.sleep(releaseTimeoutMs)
            } catch (_: InterruptedException) {
                return@Thread
            }
            val callbacks = synchronized(lifecycleLock) {
                if (releaseInFlight !== worker || !worker.isAlive) return@synchronized emptyList()
                releaseTimedOut = true
                releaseCallbacks.toList().also { releaseCallbacks.clear() }
            }
            if (callbacks.isEmpty()) return@Thread
            SwingUtilities.invokeLater {
                callbacks.forEach { pending ->
                    runCatching {
                        pending.onFailed("Native player shutdown timed out. Please retry or quit Nuvio.")
                    }.onFailure { error -> log.w(error) { "release timeout callback failed" } }
                }
            }
        }, "nuvio-player-release-watchdog").apply {
            isDaemon = true
            start()
        }

    fun dispose() {
        fallbackHideTimer?.dispose()
        fallbackHideTimer = null
        host.resetCursorVisibility()
        val accepted = synchronized(lifecycleLock) {
            if (releaseRequested) {
                false
            } else {
                pendingSource = null
                activeEventToken = null
                certificateFailurePending = null
                createsInFlight.removeAll { !it.isAlive }
                lifecycleCoordinator?.registerTeardowns(this, createsInFlight)
                true
            }
        }
        if (!accepted) return
        host.onPeerReady = null
        cancelControlsImages()
        disposePlayerHandle()
        val canUnregisterNow = synchronized(lifecycleLock) {
            handle == 0L && disposeInFlight == null && createsInFlight.isEmpty()
        }
        if (canUnregisterNow) {
            lifecycleCoordinator?.unregisterController(this)
        }
    }

    private fun cancelPendingAttachment() {
        synchronized(lifecycleLock) {
            pendingSource = null
            activeEventToken = null
            certificateFailurePending = null
        }
        host.onPeerReady = null
    }

    private fun invalidateForRelease() {
        fallbackHideTimer?.dispose()
        fallbackHideTimer = null
        cancelPendingAttachment()
        cancelControlsImages()
        surfaceHostOverride = null
        cancelInFlightSubtitleLoad()
        host.onCursorActivity = null
        onAction = { false }
        onEvent = { _, _ -> false }
        onScrubChange = { false }
        onScrubFinished = { false }
        onExternalSubtitleLoadFailed = null
    }

    private fun awaitInFlightCreates() {
        while (true) {
            val workers = synchronized(lifecycleLock) {
                createsInFlight.removeAll { worker -> !worker.isAlive }
                createsInFlight.toList()
            }
            if (workers.isEmpty()) return
            workers.forEach { worker -> awaitThreadCompletion(worker, "native create") }
        }
    }

    private fun awaitSwingCallbacksQueuedByCreates() {
        val completed = CountDownLatch(1)
        SwingUtilities.invokeLater { completed.countDown() }
        var interrupted = false
        while (true) {
            try {
                completed.await()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
            log.w { "interrupted while awaiting queued native create callbacks; completion was preserved" }
        }
    }

    private fun awaitThreadCompletion(thread: Thread?, operation: String) {
        if (thread == null || thread === Thread.currentThread()) return
        var interrupted = false
        while (thread.isAlive) {
            try {
                thread.join()
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt()
            log.w { "interrupted while awaiting $operation; completion was preserved" }
        }
    }

    private fun detachPlayerHandle(): Long = synchronized(lifecycleLock) {
        val current = handle
        handle = 0L
        controlsImageJobs.values.forEach { it.cancel() }
        controlsImageJobs.clear()
        controlsImageUrls = emptyMap()
        activeEventToken = null
        certificateFailurePending = null
        lastSentControlsStructureKey = null
        current
    }

    private fun recordTerminalDisposeFailure(error: Throwable, operation: String, nativeHandle: Long) {
        synchronized(lifecycleLock) {
            terminalReleaseFailure = "Native player shutdown failed. Quit Nuvio before removing the player."
        }
        log.w(error) { "$operation dispose failed handle=$nativeHandle" }
    }

    /** Must be called while holding [lifecycleLock]. */
    private fun startTrackedDisposeLocked(current: Long) {
        val prior = disposeInFlight?.takeIf { it.isAlive }
        val videoRead = videoSizeRead?.takeIf { it.handle == current }?.done
        val worker = Thread(
            {
                try {
                    awaitThreadCompletion(prior, "prior native teardown")
                    awaitRead(videoRead)
                    awaitNativeUses(current)
                    runCatching { nativeDispose(current) }
                        .onFailure { error -> recordTerminalDisposeFailure(error, "native", current) }
                } finally {
                    val shouldUnregisterController = synchronized(lifecycleLock) {
                        if (disposeInFlight === Thread.currentThread()) {
                            disposeInFlight = null
                        }
                        handle == 0L && pendingSource == null && createsInFlight.isEmpty()
                    }
                    lifecycleCoordinator?.unregisterTeardown(Thread.currentThread())
                    if (shouldUnregisterController) {
                        lifecycleCoordinator?.unregisterController(this)
                    }
                }
            },
            "nuvio-player-dispose",
        ).apply {
            isDaemon = true
        }
        disposeInFlight = worker
        lifecycleCoordinator?.registerTeardown(this, worker, allowUnstarted = true)
        worker.start()
    }

    private fun disposePlayerHandle() {
        synchronized(lifecycleLock) {
            if (releaseRequested) return
            activeEventToken = null
            certificateFailurePending = null
            val current = handle
            if (current == 0L) return
            handle = 0L
            lastSentControlsStructureKey = null
            // Register and start teardown atomically so terminal release cannot sample an empty
            // worker slot between detaching the handle and starting native disposal.
            startTrackedDisposeLocked(current)
        }
    }

    override fun play() {
        pendingSource?.startupWantsToPlay = true
        log.d { "play handle=$handle" }
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { backend.setPaused(current, false) } }
        _manualRefreshTick.update { it + 1L }
    }

    override fun pause() {
        pendingSource?.startupWantsToPlay = false
        log.d { "pause handle=$handle" }
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { backend.setPaused(current, true) } }
        _manualRefreshTick.update { it + 1L }
    }

    override fun seekTo(positionMs: Long) {
        log.d { "seekTo positionMs=$positionMs handle=$handle" }
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { nativeSeekTo(current, positionMs) } }
        _manualRefreshTick.update { it + 1L }
    }

    override fun trySeekTo(positionMs: Long): Boolean {
        val current = handle.takeIf { it != 0L } ?: return false
        log.d { "trySeekTo positionMs=$positionMs handle=$current" }
        val accepted = withNativeHandle(current) { nativeSeekTo(current, positionMs); true } ?: false
        if (accepted) _manualRefreshTick.update { it + 1L }
        return accepted
    }

    override fun seekBy(offsetMs: Long) {
        log.d { "seekBy offsetMs=$offsetMs handle=$handle" }
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { backend.seekBy(current, offsetMs) } }
        _manualRefreshTick.update { it + 1L }
    }

    override val confirmsCaptionReplaySeeks: Boolean get() = backend.supportsCaptionReplay

    override fun seekToForCaptionReplay(positionMs: Long, requestId: Long) {
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { backend.seekToForCaptionReplay(current, positionMs, requestId) } }
        _manualRefreshTick.update { it + 1L }
    }

    override fun seekByForCaptionReplay(offsetMs: Long, requestId: Long) {
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { backend.seekByForCaptionReplay(current, offsetMs, requestId) } }
        _manualRefreshTick.update { it + 1L }
    }

    override fun playWithoutAudio() {
        val pending = pendingSource ?: return
        val positionMs = handle.takeIf { it != 0L }
            ?.let { current -> withNativeHandle(current, pending) { runCatching { backend.positionMs(current) }.getOrNull() } }
            ?: pending.initialPositionMs
        attach(
            sourceUrl = pending.sourceUrl,
            sourceHeaders = pending.headerLines.toHeaderMap(),
            lavfOptions = pending.lavfOptions,
            playWhenReady = pending.playWhenReady,
            initialPositionMs = positionMs.coerceAtLeast(0L),
            initialProgressFraction = pending.initialProgressFraction,
            decoderPriority = pending.decoderPriority,
            nvidiaRtxSuperResolutionEnabled = pending.nvidiaRtxSuperResolutionEnabled,
            nvidiaRtxHdrEnabled = pending.nvidiaRtxHdrEnabled,
            externalSubtitles = pending.externalSubtitles,
            startupSubtitleSelection = pending.startupSubtitleSelection,
            disableAudio = true,
            onError = pending.onError,
        )
    }

    override fun retry() {
        val pending = pendingSource ?: return
        attach(
            sourceUrl = pending.sourceUrl,
            sourceAudioUrl = pending.sourceAudioUrl,
            sourceHeaders = pending.requestedHeaders,
            lavfOptions = pending.lavfOptions,
            playWhenReady = pending.playWhenReady,
            initialPositionMs = pending.initialPositionMs,
            initialProgressFraction = pending.initialProgressFraction,
            decoderPriority = pending.decoderPriority,
            nvidiaRtxSuperResolutionEnabled = pending.nvidiaRtxSuperResolutionEnabled,
            nvidiaRtxHdrEnabled = pending.nvidiaRtxHdrEnabled,
            externalSubtitles = pending.externalSubtitles,
            startupSubtitleSelection = pending.startupSubtitleSelection,
            onError = pending.onError,
        )
    }

    override fun setPlaybackSpeed(speed: Float) {
        log.d { "setPlaybackSpeed speed=$speed handle=$handle" }
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { backend.setSpeed(current, speed) } }
        _manualRefreshTick.update { it + 1L }
    }

    override fun getAudioTracks(): List<AudioTrack> =
        decodeTracks { backend.audioTracksJson(it) }.map { track ->
            AudioTrack(
                index = track.index,
                id = track.id,
                label = track.label,
                language = track.language.takeUnless(String::isBlank),
                isSelected = track.selected,
            )
        }

    override suspend fun getChapters(): List<PlayerChapter> = withContext(Dispatchers.IO) {
        if (!PlayerSettingsRepository.uiState.value.androidExoChaptersEnabled) return@withContext emptyList()
        val current = handle
        withNativeHandle(current) {
            val count = backend.stringProperty(current, "chapter-list/count").toIntOrNull() ?: 0
            (0 until count).mapNotNull { index ->
                val seconds = backend.stringProperty(current, "chapter-list/$index/time").toDoubleOrNull()
                    ?: return@mapNotNull null
                PlayerChapter((seconds * 1000.0).toLong(), backend.stringProperty(current, "chapter-list/$index/title").takeIf { it.isNotBlank() })
            }
        } ?: emptyList()
    }

    override suspend fun getMediaInfo(): PlayerMediaInfo = withContext(Dispatchers.IO) {
        val current = handle
        withNativeHandle(current) {
            mpvMediaInfo { name -> backend.stringProperty(current, name).takeIf { it.isNotBlank() } }
        } ?: PlayerMediaInfo()
    }

    override fun getSubtitleTracks(): List<SubtitleTrack> {
        val externalTrackIds = externalSubtitleTrackIds()
        return decodeTracks { backend.subtitleTracksJson(it) }.map { track ->
            SubtitleTrack(
                index = track.index,
                id = track.id,
                label = track.label.takeUnless { it.equals(track.language, ignoreCase = true) }.orEmpty(),
                language = track.language.takeUnless(String::isBlank),
                isSelected = track.selected,
                isForced = track.forced || inferForcedSubtitleTrack(
                    label = track.label,
                    language = track.language,
                    trackId = track.id,
                ),
                formatBadge = subtitleFormatBadgeForCodec(track.codec),
                isExternal = track.externalFilename.isNotBlank() || track.id in externalTrackIds,
            )
        }
    }

    /**
     * The macOS track list already names each external file. Other platforms do not, so mpv is asked
     * which subtitle tracks are external. The tracks stay in the list, marked external, because caption
     * replay and startup subtitles look them up there.
     */
    private fun externalSubtitleTrackIds(): Set<String> {
        if (DesktopHostOs.current == DesktopHostOs.MACOS) return emptySet()
        val current = handle.takeIf { it != 0L } ?: return emptySet()
        return withNativeHandle(current) {
            runCatching {
                val count = backend.stringProperty(current, "track-list/count").toIntOrNull() ?: return@runCatching emptySet()
                (0 until count)
                    .filter { index ->
                        backend.stringProperty(current, "track-list/$index/type") == "sub" &&
                            backend.stringProperty(current, "track-list/$index/external") == "yes"
                    }
                    .map { index -> backend.stringProperty(current, "track-list/$index/id") }
                    .toSet()
            }.getOrDefault(emptySet())
        } ?: emptySet()
    }

    override fun applyAudioLanguagePreferences(languages: List<String>) {
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { backend.setAudioLanguages(current, languages.joinToString(",")) } }
        val trackIndex = findPreferredAudioTrackIndex(getAudioTracks(), languages)
        if (trackIndex >= 0) selectAudioTrack(trackIndex)
    }

    override fun selectAudioTrack(index: Int) {
        val current = handle.takeIf { it != 0L } ?: return
        val tracks = decodeTracks { backend.audioTracksJson(it) }
        val trackId = resolveTrackId(index, tracks) ?: run {
            log.w { "selectAudioTrack missing track index=$index count=${tracks.size} handle=$current" }
            return
        }
        log.d { "selectAudioTrack index=$index trackId=$trackId count=${tracks.size} handle=$current" }
        withNativeHandle(current) { backend.selectAudioTrack(current, trackId) }
    }

    override fun setOnExternalSubtitleLoadFailed(listener: ((String) -> Unit)?) {
        onExternalSubtitleLoadFailed = listener
    }

    override fun selectSubtitleTrack(index: Int) {
        cancelInFlightSubtitleLoad()
        selectSubtitleTrack(index, confirmSelection = false)
    }

    override fun selectSubtitleTrackForCaptionReplay(index: Int) = selectSubtitleTrack(index, confirmSelection = true)

    private fun selectSubtitleTrack(index: Int, confirmSelection: Boolean) {
        val current = handle.takeIf { it != 0L } ?: return
        if (index < 0) {
            log.d { "selectSubtitleTrack off handle=$current" }
            withNativeHandle(current) { selectSubtitleTrackAndConfirm(current, -1, confirmSelection) }
            return
        }
        val tracks = decodeTracks { subtitleOps.subtitleTracksJson(it) }
        val trackId = resolveTrackId(index, tracks) ?: run {
            log.w { "selectSubtitleTrack missing track index=$index count=${tracks.size} handle=$current" }
            return
        }
        log.d { "selectSubtitleTrack index=$index trackId=$trackId count=${tracks.size} handle=$current" }
        withNativeHandle(current) { selectSubtitleTrackAndConfirm(current, trackId, confirmSelection) }
        applyPendingSubtitleSettings(current)
    }

    override val captionReplaySubtitleSelectionConfirmed: Boolean
        get() = !backend.confirmsSubtitleSelections || confirmedSubtitleSelection.get() == subtitleSelectionRequest.get()

    private fun selectSubtitleTrackAndConfirm(current: Long, trackId: Int, confirmSelection: Boolean) {
        val requestId = if (confirmSelection) subtitleSelectionRequest.incrementAndGet() else null
        subtitleOps.selectSubtitleTrack(current, trackId)
        if (requestId != null && backend.confirmsSubtitleSelections) backend.confirmSubtitleSelection(current, requestId)
    }

    override fun externalSubtitleAttachment(): PlayerSubtitleAttachment? {
        val url = activeSubtitleUrl ?: startupSelectedOriginalUrl ?: return null
        val originalUrl = startupSelectedOriginalUrl
        val path = if (originalUrl == url) startupSelectedLocalPath else null
        val loadedIndex = if (path == null) -1 else {
            decodeTracks { subtitleOps.subtitleTracksJson(it) }.firstOrNull { it.externalFilename == path }?.index ?: -1
        }
        return PlayerSubtitleAttachment(url, loadedIndex)
    }

    override fun setSubtitleUri(url: String) {
        val currentHandle = handle.takeIf { it != 0L } ?: return
        if (activeSubtitleUrl == url && activeSubtitleJob?.isActive == true) return
        activeSubtitleUrl = url
        val generation = subtitleRequestGeneration.incrementAndGet()
        activeSubtitleJob?.cancel()
        val owner = pendingSource
        val subtitleMeta = owner?.externalSubtitles?.firstOrNull { it.url == url }
        val targetPathIfLocal = startupSelectedLocalPath.takeIf { url == startupSelectedOriginalUrl }
        if (targetPathIfLocal != null && targetPathIfLocal == startupSelectedLocalPath) {
            val existingTracks = decodeTracks { subtitleOps.subtitleTracksJson(it) }
            val matchingIndex = existingTracks.indexOfFirst { track ->
                track.externalFilename == targetPathIfLocal
            }.takeIf { it >= 0 }
            if (matchingIndex != null) {
                val trackId = resolveTrackId(matchingIndex, existingTracks)
                if (trackId != null) {
                    withNativeHandle(currentHandle, owner) { subtitleOps.selectSubtitleTrack(currentHandle, trackId) }
                    applyPendingSubtitleSettings(currentHandle)
                    return
                }
            }
        }
        log.d { "setSubtitleUri async resolve ${url.toPlaybackLogKey()} handle=$currentHandle" }
        activeSubtitleJob = subtitleScope.launch {
            val localUri = resolvePlayableLocalSubtitle(
                url,
                subtitleMeta?.headers.orEmpty(),
                subtitleMeta?.language,
            )
            val localPath = localUri?.let(resolveLocalFilePath)
            if (subtitleRequestGeneration.get() != generation || releaseRequested) return@launch
            val activeHandle = handle
            if (activeHandle == 0L || activeHandle != currentHandle) return@launch

            withNativeHandle(activeHandle, owner) {
                if (localPath != null) {
                    startupSelectedLocalPath = localPath
                    startupSelectedOriginalUrl = url
                    subtitleOps.clearExternalSubtitles(activeHandle)
                    subtitleOps.addSubtitleTrack(
                        handle = activeHandle,
                        url = localPath,
                        title = subtitleMeta?.name.orEmpty(),
                        language = subtitleMeta?.language.orEmpty(),
                        select = true,
                    )
                } else {
                    log.w { "setSubtitleUri timed out or failed validation; falling back to none for ${url.toPlaybackLogKey()}" }
                    startupSelectedLocalPath = null
                    startupSelectedOriginalUrl = null
                    subtitleOps.clearExternalSubtitles(activeHandle)
                    SwingUtilities.invokeLater {
                        if (!releaseRequested && subtitleRequestGeneration.get() == generation) {
                            onExternalSubtitleLoadFailed?.invoke(url)
                        }
                    }
                }
            }

        }
    }

    override fun restoreSubtitleUriAfterCaptionReplay(url: String) {
        // The add command may be queued even after its worker finishes. Track publication will
        // select that exact attachment; an old cache must not start a second download.
        if (activeSubtitleUrl == url && (activeSubtitleJob?.isActive == true ||
                (startupSelectedOriginalUrl == url && startupSelectedLocalPath != null))) return
        setSubtitleUri(url)
    }

    override fun clearExternalSubtitle() {
        cancelInFlightSubtitleLoad()
        startupSelectedLocalPath = null
        startupSelectedOriginalUrl = null
        log.d { "clearExternalSubtitle handle=$handle" }
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { subtitleOps.clearExternalSubtitles(current) } }
    }

    override fun clearExternalSubtitleAndSelect(trackIndex: Int) {
        cancelInFlightSubtitleLoad()
        startupSelectedLocalPath = null
        startupSelectedOriginalUrl = null
        val current = handle.takeIf { it != 0L } ?: return
        val trackId = if (trackIndex < 0) {
            -1
        } else {
            val tracks = decodeTracks { subtitleOps.subtitleTracksJson(it) }
            resolveTrackId(trackIndex, tracks) ?: run {
                log.w { "clearExternalSubtitleAndSelect missing track index=$trackIndex count=${tracks.size} handle=$current" }
                return
            }
        }
        log.d { "clearExternalSubtitleAndSelect trackIndex=$trackIndex trackId=$trackId handle=$current" }
        withNativeHandle(current) { subtitleOps.clearExternalSubtitlesAndSelect(current, trackId) }
        applyPendingSubtitleSettings(current)
    }

    internal fun applyStartupSubtitlesIfNeeded(
        sourceUrl: String,
        externalSubtitles: List<StreamSubtitle>,
        startupSubtitleSelection: StartupSubtitleSelection?,
    ) {
        val current = handle.takeIf { it != 0L } ?: return
        val pending = pendingSource ?: return
        if (pending.sourceUrl != sourceUrl) return
        if (startupConfiguredForSource == sourceUrl &&
            pending.externalSubtitles == externalSubtitles &&
            pending.startupSubtitleSelection == startupSubtitleSelection
        ) {
            return
        }
        // The attachment keeps its identity: events and the certificate prompt compare against it.
        pending.startupSubtitles = StartupSubtitles(externalSubtitles, startupSubtitleSelection)
        if (externalSubtitles.any { it.url.isLocalSubtitleUri() }) {
            configureStartupSubtitlesSafe(current, pending, clearExisting = true)
        } else {
            triggerFallbackRemoteStartupSubtitleIfNeeded(pending)
        }
    }

    private fun cancelInFlightSubtitleLoad() {
        subtitleRequestGeneration.incrementAndGet()
        activeSubtitleJob?.cancel()
        activeSubtitleJob = null
        activeSubtitleUrl = null
    }

    private fun configureStartupSubtitlesSafe(
        nativeHandle: Long,
        pending: PendingSource,
        clearExisting: Boolean = false,
        ownsUnpublishedHandle: Boolean = false,
    ) {
        val subtitles = pending.startupSubtitles
        if (SwingUtilities.isEventDispatchThread()) {
            subtitleScope.launch {
                val entries = resolveStartupSubtitleEntries(subtitles.externalSubtitles)
                SwingUtilities.invokeLater {
                    if (!releaseRequested && handle == nativeHandle && pendingSource === pending &&
                        pending.startupSubtitles === subtitles
                    ) {
                        withNativeHandle(nativeHandle, pending) {
                            if (clearExisting) subtitleOps.clearExternalSubtitles(nativeHandle)
                            applyStartupSubtitleEntries(nativeHandle, pending, entries)
                        }
                    }
                }
            }
        } else {
            val entries = resolveStartupSubtitleEntries(subtitles.externalSubtitles)
            if (pending.startupSubtitles !== subtitles) return
            val apply = {
                if (clearExisting) subtitleOps.clearExternalSubtitles(nativeHandle)
                applyStartupSubtitleEntries(nativeHandle, pending, entries)
            }
            if (ownsUnpublishedHandle) {
                // Only creation owns an unpublished handle until its worker finishes.
                apply()
            } else {
                withNativeHandle(nativeHandle, pending, apply)
            }
        }
    }

    private fun resolveStartupSubtitleEntries(subtitles: List<StreamSubtitle>): List<StartupSubtitleEntry> =
        subtitles.mapNotNull { subtitle ->
            if (!subtitle.url.isLocalSubtitleUri()) return@mapNotNull null
            val path = resolveLocalFilePath(subtitle.url) ?: return@mapNotNull null
            StartupSubtitleEntry(
                originalUrl = subtitle.url,
                localPath = path,
                title = subtitle.name?.takeIf { it.isNotBlank() } ?: subtitle.language,
                language = subtitle.language,
            )
        }

    private fun applyStartupSubtitleEntries(nativeHandle: Long, pending: PendingSource, localEntries: List<StartupSubtitleEntry>) {
        val selection = pending.startupSubtitleSelection
        val selectedIndex = when {
            localEntries.isEmpty() -> -1
            selection != null -> selection.selectedUrl?.let { chosen ->
                localEntries.indexOfFirst { it.originalUrl == chosen }
            } ?: -1
            else -> 0
        }
        val disableAutoSelect = selection?.disableAutoSelect == true || selection?.exhaustedOrTimedOut == true
        startupConfiguredForSource = pending.sourceUrl
        startupLoadedLocalPaths = localEntries.mapTo(LinkedHashSet()) { it.localPath }
        startupSelectedLocalPath = localEntries.getOrNull(selectedIndex)?.localPath
        startupSelectedOriginalUrl = localEntries.getOrNull(selectedIndex)?.originalUrl

        if (localEntries.isEmpty() && !disableAutoSelect) return

        val urls = localEntries.map { it.localPath }.toTypedArray()
        val titles = localEntries.map { it.title }.toTypedArray()
        val languages = localEntries.map { it.language }.toTypedArray()
        subtitleOps.configureStartupSubtitles(
            handle = nativeHandle,
            urls = urls,
            titles = titles,
            languages = languages,
            selectedIndex = selectedIndex,
            disableAutoSelect = disableAutoSelect,
        )
    }

    private fun triggerFallbackRemoteStartupSubtitleIfNeeded(pending: PendingSource) {
        if (pending.startupSubtitleSelection?.disableAutoSelect == true ||
            pending.startupSubtitleSelection?.exhaustedOrTimedOut == true
        ) {
            return
        }
        if (pending.externalSubtitles.any { it.url.isLocalSubtitleUri() }) return
        val remoteCandidate = pending.externalSubtitles.firstOrNull { !it.url.isLocalSubtitleUri() } ?: return
        setSubtitleUri(remoteCandidate.url)
    }

    private data class StartupSubtitleEntry(
        val originalUrl: String,
        val localPath: String,
        val title: String,
        val language: String,
    )

    override fun setSubtitleVisible(visible: Boolean) {
        handle.takeIf { it != 0L }?.let { current -> withNativeHandle(current) { backend.setSubtitleVisible(current, visible) } }
    }

    override fun setSubtitleDelayMs(delayMs: Int) {
        val clamped = delayMs.coerceIn(SUBTITLE_DELAY_MIN_MS, SUBTITLE_DELAY_MAX_MS)
        pendingSubtitleDelayMs = clamped
        handle.takeIf { it != 0L }?.let { current ->
            withNativeHandle(current) { backend.setSubtitleDelayMs(current, clamped) }
        }
    }

    override val supportsAssStyleCustomization = true

    override val rendersAssNatively = true

    override fun applySubtitleStyle(style: SubtitleStyleState, useLibass: Boolean) {
        pendingSubtitleStyle = style
        pendingUseLibass = !style.appearance.customizeAss
        handle.takeIf { it != 0L }?.let { current ->
            withNativeHandle(current) { applySubtitleStyle(current, style, !style.appearance.customizeAss) }
        }
    }

    private fun applyPendingSubtitleSettings(current: Long = handle) {
        withNativeHandle(current) {
            pendingSubtitleDelayMs?.let { delayMs ->
                backend.setSubtitleDelayMs(current, delayMs)
            }
            pendingSubtitleStyle?.let { style ->
                applySubtitleStyle(current, style, pendingUseLibass)
            }
        }
    }

    private fun applySubtitleStyle(handle: Long, style: SubtitleStyleState, useLibass: Boolean) {
        val shadow = style.toMpvSubtitleShadow()
        backend.applySubtitleStyle(
            handle = handle,
            textColor = style.textColor.toMpvColorString(),
            backgroundColor = style.backgroundColor.toMpvColorString(),
            outlineColor = shadow.outlineColor,
            outlineSize = shadow.outlineSize,
            bold = style.bold,
            fontSize = style.toMpvSubtitleFontSize(),
            subPos = style.toMpvSubtitlePosition(),
            useLibass = useLibass,
            stripSdh = style.stripSdh,
        )
        val appearanceGeneration = subtitleAppearanceGeneration.incrementAndGet()
        val source = pendingSource
        subtitleScope.launch(fontDispatcher) {
            if (subtitleAppearanceGeneration.get() != appearanceGeneration) return@launch
            val (font, directory) = runCatching { resolveSubtitleFont(style.appearance.fontId) }
                .getOrDefault("sans-serif" to "")
            SwingUtilities.invokeLater {
                if (releaseRequested || this@NativePlayerController.handle != handle ||
                    pendingSource !== source || subtitleAppearanceGeneration.get() != appearanceGeneration
                ) return@invokeLater
                withNativeHandle(handle, source) { backend.setSubtitleAppearance(
                    handle = handle,
                    font = font,
                    fontsDir = directory,
                    shadowColor = shadow.color,
                    shadowOffset = shadow.offset,
                    shadowBlur = shadow.blur,
                ) }
            }
        }
    }

    private fun decodeTracks(readJson: (Long) -> String): List<NativeMpvTrack> {
        val current = handle.takeIf { it != 0L } ?: return emptyList()
        return runCatching {
            val payload = withNativeHandle(current) { readJson(current) } ?: return emptyList()
            json.decodeFromString<List<NativeMpvTrack>>(payload)
        }.getOrDefault(emptyList())
    }
}

private fun String.toPlaybackLogKey(): String {
    val scheme = substringBefore(':', missingDelimiterValue = "unknown")
        .takeIf { it.isNotBlank() }
        ?: "unknown"
    return "scheme=$scheme length=$length hash=${hashCode()}"
}

private fun String.shouldLogNativeControlEvent(): Boolean {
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

@Serializable
private data class NativeMpvTrack(
    val index: Int = 0,
    val id: String = "",
    val label: String = "",
    val language: String = "",
    val codec: String = "",
    val selected: Boolean = false,
    val forced: Boolean = false,
    val externalFilename: String = "",
)

private fun resolveTrackId(index: Int, tracks: List<NativeMpvTrack>): Int? =
    tracks.firstNotNullOfOrNull { track ->
        if (track.index == index) {
            track.id.toIntOrNull()
        } else {
            null
        }
    } ?: tracks.getOrNull(index)?.id?.toIntOrNull()

private fun Color.toMpvColorString(): String {
    val alphaInt = (alpha * 255f).toInt().coerceIn(0, 255)
    val redInt = (red * 255f).toInt().coerceIn(0, 255)
    val greenInt = (green * 255f).toInt().coerceIn(0, 255)
    val blueInt = (blue * 255f).toInt().coerceIn(0, 255)
    return buildString {
        append('#')
        append(alphaInt.toHexByte())
        append(redInt.toHexByte())
        append(greenInt.toHexByte())
        append(blueInt.toHexByte())
    }
}

private fun SubtitleStyleState.toMpvSubtitlePosition(): Int =
    (100 - (bottomOffset / 2)).coerceIn(0, 150)

private const val OUTLINED_SHADOW_OPACITY_SCALE = 0.47f

private data class MpvSubtitleShadow(
    val color: String,
    val offset: Float,
    val blur: Float,
    val outlineColor: String,
    val outlineSize: Float,
)

private fun SubtitleStyleState.toMpvSubtitleShadow(): MpvSubtitleShadow {
    val outlineSize = if (outlineEnabled) outlineWidth.toFloat() else 0f
    val outlineColor = outlineColor.toMpvColorString()
    if (!appearance.shadowEnabled) {
        return MpvSubtitleShadow(
            color = "#00000000",
            offset = 0f,
            blur = 0f,
            outlineColor = outlineColor,
            outlineSize = outlineSize,
        )
    }
    val softened = backgroundColor.alpha == 0f
    val needsGlyphGuard = softened && outlineSize == 0f
    val opacityScale = if (softened && !needsGlyphGuard) OUTLINED_SHADOW_OPACITY_SCALE else 1f
    val shadowAlpha = (appearance.shadowOpacity * 255 / 100 * opacityScale).roundToInt().coerceIn(0, 255)
    return MpvSubtitleShadow(
        color = "#" + shadowAlpha.toHexByte() + "000000",
        offset = appearance.shadowSize.toFloat(),
        blur = if (softened) (appearance.shadowSize * 0.5f + 1f).coerceIn(1.5f, 4f) else 0f,
        outlineColor = if (needsGlyphGuard) "#00000000" else outlineColor,
        outlineSize = if (needsGlyphGuard) 1f else outlineSize,
    )
}

private fun SubtitleStyleState.toMpvSubtitleFontSize(): Float =
    (fontSizeSp * 3f).coerceIn(18f, 120f)

private fun Int.toHexByte(): String {
    val digits = "0123456789ABCDEF"
    val value = coerceIn(0, 255)
    return buildString {
        append(digits[value / 16])
        append(digits[value % 16])
    }
}

private class StartupSubtitles(
    val externalSubtitles: List<StreamSubtitle>,
    val selection: StartupSubtitleSelection?,
)

/**
 * One attachment. Native events, errors and the certificate prompt all check that the controller still
 * holds this same object, so it is never replaced: the startup subtitles are swapped in place when they
 * arrive late.
 */
/** Marks a playback error caused by audio, as the player screen expects it. */
private const val AUDIO_ERROR_MESSAGE_PREFIX = "[audio-drm] "

private class PendingSource(
    val sourceUrl: String,
    val sourceAudioUrl: String?,
    val headerLines: List<String>,
    val requestedHeaders: Map<String, String>,
    val fallbackFromHostCache: Boolean,
    val userAgentRetried: Boolean,
    val lavfOptions: String,
    val playWhenReady: Boolean,
    val initialPositionMs: Long,
    val initialProgressFraction: Float?,
    val decoderPriority: Int,
    val nvidiaRtxSuperResolutionEnabled: Boolean,
    val nvidiaRtxHdrEnabled: Boolean,
    externalSubtitles: List<StreamSubtitle> = emptyList(),
    startupSubtitleSelection: StartupSubtitleSelection? = null,
    val disableAudio: Boolean = false,
    val onError: (String?) -> Unit,
    val startupStartedAtMs: Long,
) {
    val startupClock = com.nuvio.app.features.player.SourceStartClock(startupStartedAtMs)
    @Volatile var startupWantsToPlay: Boolean = playWhenReady
    var startupCompleted: Boolean = false
    @Volatile
    var nativeHandle: Long = 0L
    @Volatile
    var startupTimedOut: Boolean = false
    @Volatile
    var startupSubtitles: StartupSubtitles = StartupSubtitles(externalSubtitles, startupSubtitleSelection)

    val externalSubtitles: List<StreamSubtitle> get() = startupSubtitles.externalSubtitles
    val startupSubtitleSelection: StartupSubtitleSelection? get() = startupSubtitles.selection
}

internal fun Map<String, String>.toHeaderLines(): List<String> =
    entries.mapNotNull { (key, value) ->
        require(key.none { it == '\r' || it == '\n' } && value.none { it == '\r' || it == '\n' }) {
            kotlinx.coroutines.runBlocking { org.jetbrains.compose.resources.getString(nuvio.composeapp.generated.resources.Res.string.playback_invalid_headers) }
        }
        val cleanKey = key.trim()
        val cleanValue = value.trim()
        if (cleanKey.isBlank() || cleanValue.isBlank()) {
            null
        } else {
            "$cleanKey: $cleanValue"
        }
    }

private fun List<String>.toHeaderMap(): Map<String, String> =
    mapNotNull { line ->
        val separator = line.indexOf(':')
        if (separator <= 0) return@mapNotNull null
        line.substring(0, separator).trim() to line.substring(separator + 1).trim()
    }.toMap()

private fun String.toPlayerControlsAction(): PlayerControlsAction? =
    when (this) {
        "toggleChrome" -> PlayerControlsAction.ToggleChrome
        "back" -> PlayerControlsAction.Back
        "minimize" -> PlayerControlsAction.Minimize
        "close" -> PlayerControlsAction.Close
        "toggle" -> PlayerControlsAction.TogglePlayback
        "keyboardToggle" -> PlayerControlsAction.KeyboardTogglePlayback
        "seekBack" -> PlayerControlsAction.SeekBack
        "replayWithCaptions" -> PlayerControlsAction.ReplayWithCaptions
        "keyboardSeekBack" -> PlayerControlsAction.KeyboardSeekBack
        "seekForward" -> PlayerControlsAction.SeekForward
        "keyboardSeekForward" -> PlayerControlsAction.KeyboardSeekForward
        "keyboardVolumeDown" -> PlayerControlsAction.KeyboardVolumeDown
        "keyboardVolumeUp" -> PlayerControlsAction.KeyboardVolumeUp
        "pictureInPicture", "pip" -> PlayerControlsAction.PictureInPicture
        "resize" -> PlayerControlsAction.ResizeMode
        "speed" -> PlayerControlsAction.Speed
        "subtitles" -> PlayerControlsAction.Subtitles
        "audio" -> PlayerControlsAction.Audio
        "sources" -> PlayerControlsAction.Sources
        "episodes" -> PlayerControlsAction.Episodes
        "external" -> PlayerControlsAction.OpenExternalPlayer
        "submitIntro" -> PlayerControlsAction.SubmitIntro
        "videoSettings" -> PlayerControlsAction.VideoSettings
        else -> null
    }

private data class NativeControlsStructureKey(
    val state: PlayerControlsState,
    val isFullscreen: Boolean,
    val isInPip: Boolean,
)

private class NativeControlsRequest(val handle: Long, val key: NativeControlsStructureKey, val state: PlayerControlsState, val source: Any?) {
    override fun equals(other: Any?): Boolean = other is NativeControlsRequest && handle == other.handle && source === other.source && key == other.key
    override fun hashCode(): Int = 31 * handle.hashCode() + key.hashCode()
}

private fun PlayerControlsState.toControlsJson(isFullscreen: Boolean, isInPip: Boolean, imageReference: (String) -> String): String =
    buildString {
        append('{')
        appendJsonField("title", title)
        append(',')
        appendJsonField("episodeText", episodeText)
        append(',')
        appendJsonField("streamTitle", streamTitle)
        append(',')
        appendJsonField("providerName", providerName)
        append(',')
        appendJsonField("pauseOverlayEnabled", pauseOverlayEnabled)
        append(',')
        appendJsonField("pauseOverlayWatchingLabel", pauseOverlayWatchingLabel)
        append(',')
        appendJsonField("pauseOverlayLogo", imageReference(pauseOverlayLogo.orEmpty()))
        append(',')
        appendJsonField("pauseOverlayEpisodeInfo", pauseOverlayEpisodeInfo)
        append(',')
        appendJsonField("pauseOverlayEpisodeTitle", pauseOverlayEpisodeTitle)
        append(',')
        appendJsonField("pauseOverlayDescription", pauseOverlayDescription)
        append(',')
        appendJsonField("resizeModeLabel", resizeModeLabel)
        append(',')
        appendJsonField("playbackSpeedLabel", playbackSpeedLabel)
        append(',')
        appendJsonField("holdToSpeedEnabled", holdToSpeedEnabled)
        append(',')
        appendJsonField("holdToSpeedValue", holdToSpeedValue)
        append(',')
        appendJsonField("isFullscreen", isFullscreen)
        append(',')
        appendJsonField("volumeLevel", volumeLevel)
        append(',')
        appendJsonField("subtitlesLabel", subtitlesLabel)
        append(',')
        appendJsonField("seekBackLabel", seekBackLabel)
        append(',')
        appendJsonField("replayCaptionsLabel", replayCaptionsLabel)
        append(',')
        appendJsonField("canReplayCaptions", canReplayCaptions)
        append(',')
        appendJsonField("subtitlesVisible", subtitlesVisible)
        append(',')
        appendJsonField("subtitleMenuReadyToken", subtitleMenuReadyToken)
        append(',')
        appendJsonField("audioLabel", audioLabel)
        append(',')
        appendJsonField("sourcesLabel", sourcesLabel)
        append(',')
        appendJsonField("availableOfflineLabel", availableOfflineLabel)
        append(',')
        appendJsonField("episodesLabel", episodesLabel)
        append(',')
        appendJsonField("externalPlayerLabel", externalPlayerLabel)
        append(',')
        appendJsonField("playLabel", playLabel)
        append(',')
        appendJsonField("pauseLabel", pauseLabel)
        append(',')
        appendJsonField("closeLabel", closeLabel)
        append(',')
        appendJsonField("minimizeLabel", minimizeLabel)
        append(',')
        appendJsonField("isInMiniPlayer", isInMiniPlayer)
        append(',')
        appendJsonField("mutedLabel", mutedLabel)
        append(',')
        appendJsonField("muteLabel", muteLabel)
        append(',')
        appendJsonField("unmuteLabel", unmuteLabel)
        append(',')
        appendJsonField("showRemainingTimeLabel", showRemainingTimeLabel)
        append(',')
        appendJsonField("showElapsedTimeLabel", showElapsedTimeLabel)
        append(',')
        appendJsonField("volumeLevelLabelFormat", volumeLevelLabelFormat)
        append(',')
        appendJsonField("submitIntroLabel", submitIntroLabel)
        append(',')
        appendJsonField("videoSettingsLabel", videoSettingsLabel)
        append(',')
        appendJsonField("playbackErrorTitle", playbackErrorTitle)
        append(',')
        appendJsonField("playbackErrorMessage", playbackErrorMessage)
        append(',')
        appendJsonField("playbackErrorActionLabel", playbackErrorActionLabel)
        append(',')
        appendJsonField("sourcesPanelTitle", sourcesPanelTitle)
        append(',')
        appendJsonField("episodesPanelTitle", episodesPanelTitle)
        append(',')
        appendJsonField("streamsPanelTitle", streamsPanelTitle)
        append(',')
        appendJsonField("allFilterLabel", allFilterLabel)
        append(',')
        appendJsonField("reloadLabel", reloadLabel)
        append(',')
        appendJsonField("backLabel", backLabel)
        append(',')
        appendJsonField("panelCloseLabel", panelCloseLabel)
        append(',')
        appendJsonField("cancelLabel", cancelLabel)
        append(',')
        appendJsonField("playingLabel", playingLabel)
        append(',')
        appendJsonField("noStreamsLabel", noStreamsLabel)
        append(',')
        appendJsonField("noEpisodesLabel", noEpisodesLabel)
        append(',')
        appendJsonField("submitIntroPanelTitle", submitIntroPanelTitle)
        append(',')
        appendJsonField("submitIntroSegmentTypeLabel", submitIntroSegmentTypeLabel)
        append(',')
        appendJsonField("submitIntroSegmentIntroLabel", submitIntroSegmentIntroLabel)
        append(',')
        appendJsonField("submitIntroSegmentRecapLabel", submitIntroSegmentRecapLabel)
        append(',')
        appendJsonField("submitIntroSegmentOutroLabel", submitIntroSegmentOutroLabel)
        append(',')
        appendJsonField("submitIntroStartTimeLabel", submitIntroStartTimeLabel)
        append(',')
        appendJsonField("submitIntroEndTimeLabel", submitIntroEndTimeLabel)
        append(',')
        appendJsonField("submitIntroCaptureLabel", submitIntroCaptureLabel)
        append(',')
        appendJsonField("submitIntroSubmitLabel", submitIntroSubmitLabel)
        append(',')
        appendJsonField("p2pConsentTitle", p2pConsentTitle)
        append(',')
        appendJsonField("p2pConsentBody", p2pConsentBody)
        append(',')
        appendJsonField("p2pConsentEnableLabel", p2pConsentEnableLabel)
        append(',')
        appendJsonField("p2pConsentCancelLabel", p2pConsentCancelLabel)
        append(',')
        appendJsonField("speedPanelTitle", speedPanelTitle)
        append(',')
        appendJsonField("audioTracksPanelTitle", audioTracksPanelTitle)
        append(',')
        appendJsonField("noAudioTracksLabel", noAudioTracksLabel)
        append(',')
        appendJsonField("subtitlesPanelTitle", subtitlesPanelTitle)
        append(',')
        appendJsonField("subtitleLanguagesLabel", subtitleLanguagesLabel)
        append(',')
        appendJsonField("subtitleBuiltInTabLabel", subtitleBuiltInTabLabel)
        append(',')
        appendJsonField("subtitleAddonsTabLabel", subtitleAddonsTabLabel)
        append(',')
        appendJsonField("subtitleStyleTabLabel", subtitleStyleTabLabel)
        append(',')
        appendJsonField("customSubtitleStyleLabel", customSubtitleStyleLabel)
        append(',')
        appendJsonField("forcedLabel", forcedLabel)
        append(',')
        appendJsonField("noneLabel", noneLabel)
        append(',')
        appendJsonField("noSubtitlesLabel", noSubtitlesLabel)
        append(',')
        appendJsonField("subtitleDelayLabel", subtitleDelayLabel)
        append(',')
        appendJsonField("resetLabel", resetLabel)
        append(',')
        appendJsonField("autoSyncLabel", autoSyncLabel)
        append(',')
        appendJsonField("reloadSmallLabel", reloadSmallLabel)
        append(',')
        appendJsonField("captureLineLabel", captureLineLabel)
        append(',')
        appendJsonField("selectAddonSubtitleFirstLabel", selectAddonSubtitleFirstLabel)
        append(',')
        appendJsonField("loadingSubtitleLinesLabel", loadingSubtitleLinesLabel)
        append(',')
        appendJsonField("fontSizeLabel", fontSizeLabel)
        append(',')
        appendJsonField("outlineLabel", outlineLabel)
        append(',')
        appendJsonField("boldLabel", boldLabel)
        append(',')
        appendJsonField("bottomOffsetLabel", bottomOffsetLabel)
        append(',')
        appendJsonField("colorLabel", colorLabel)
        append(',')
        appendJsonField("textOpacityLabel", textOpacityLabel)
        append(',')
        appendJsonField("outlineColorLabel", outlineColorLabel)
        append(',')
        appendJsonField("fontLabel", fontLabel)
        append(',')
        appendJsonField("backgroundColorLabel", backgroundColorLabel)
        append(',')
        appendJsonField("backgroundOpacityLabel", backgroundOpacityLabel)
        append(',')
        appendJsonField("fontImportLabel", fontImportLabel)
        append(',')
        appendJsonField("fontImportHint", fontImportHint)
        append(',')
        appendJsonField("fontImportError", fontImportError)
        append(',')
        appendJsonField("doneLabel", doneLabel)
        append(',')
        appendJsonField("fontRemoveLabel", fontRemoveLabel)
        append(',')
        appendJsonField("subtitleFontImportFailed", subtitleFontImportFailed)
        append(',')
        appendJsonField("shadowLabel", shadowLabel)
        append(',')
        appendJsonField("shadowOpacityLabel", shadowOpacityLabel)
        append(',')
        appendJsonField("shadowSizeLabel", shadowSizeLabel)
        append(',')
        appendJsonArrayField("subtitleFonts", subtitleFonts) {
            append("{\"id\":").append(it.id.toJsonString())
            append(",\"label\":").append(it.label.toJsonString())
            append('}')
        }
        append(',')
        appendJsonField("noSubtitleLinesFoundLabel", noSubtitleLinesFoundLabel)
        append(',')
        appendJsonField("resetDefaultsLabel", resetDefaultsLabel)
        append(',')
        appendJsonField("onLabel", onLabel)
        append(',')
        appendJsonField("offLabel", offLabel)
        append(',')
        appendJsonField("themeAccentColor", theme.themeAccentColor)
        append(',')
        appendJsonArrayField("themeAccentGradientColors", theme.themeAccentGradientColors) { append(it.toJsonString()) }
        append(',')
        appendJsonField("themeAccentStrongColor", theme.themeAccentStrongColor)
        append(',')
        appendJsonField("themeOnAccentColor", theme.themeOnAccentColor)
        append(',')
        appendJsonField("themeFocusColor", theme.themeFocusColor)
        append(',')
        appendJsonField("themeSelectedSurfaceColor", theme.themeSelectedSurfaceColor)
        append(',')
        appendJsonField("themeSelectedSurfaceHoverColor", theme.themeSelectedSurfaceHoverColor)
        append(',')
        appendJsonField("themeSelectedRingColor", theme.themeSelectedRingColor)
        append(',')
        appendJsonField("themeTimelineFillColor", theme.themeTimelineFillColor)
        append(',')
        appendJsonField("themeTimelineTrackColor", theme.themeTimelineTrackColor)
        append(',')
        appendJsonField("themeBufferingColor", theme.themeBufferingColor)
        append(',')
        appendJsonField("themeBufferingTrackColor", theme.themeBufferingTrackColor)
        append(',')
        appendJsonField("themeControlForegroundColor", theme.themeControlForegroundColor)
        append(',')
        appendJsonField("themeSurfaceElevatedColor", theme.themeSurfaceElevatedColor)
        append(',')
        appendJsonField("themeSurfaceCardColor", theme.themeSurfaceCardColor)
        append(',')
        appendJsonField("themeSurfacePopoverColor", theme.themeSurfacePopoverColor)
        append(',')
        appendJsonField("themeTextPrimaryColor", theme.themeTextPrimaryColor)
        append(',')
        appendJsonField("themeTextSecondaryColor", theme.themeTextSecondaryColor)
        append(',')
        appendJsonField("themeTextMutedColor", theme.themeTextMutedColor)
        append(',')
        appendJsonField("themeBorderDefaultColor", theme.themeBorderDefaultColor)
        append(',')
        appendJsonField("themeDangerColor", theme.themeDangerColor)
        append(',')
        appendJsonField("isPlaying", isPlaying)
        append(',')
        appendJsonField("isLoading", isLoading)
        append(',')
        appendJsonField(
            "pipLabel",
            if (DesktopHostOs.current == DesktopHostOs.WINDOWS ||
                DesktopHostOs.current == DesktopHostOs.MACOS
            ) {
                if (DesktopPlayerPictureInPicture.isEnabled && pipRestoreLabel.isNotBlank()) {
                    pipRestoreLabel
                } else {
                    pipLabel
                }
            } else {
                ""
            },
        )
        append(',')
        appendJsonField("lockLabel", lockLabel)
        append(',')
        appendJsonField("unlockLabel", unlockLabel)
        append(',')
        appendJsonField("isInPip", isInPip)
        append(',')
        appendJsonField("isLocked", isLocked)
        append(',')
        appendJsonField("controlsVisible", controlsVisible)
        append(',')
        appendJsonArrayField("parentalWarnings", parentalWarnings) { appendParentalWarningJson(it) }
        append(',')
        appendJsonField("showParentalGuide", showParentalGuide)
        append(',')
        appendJsonField("showOpeningOverlay", showOpeningOverlay)
        append(',')
        appendJsonField("openingArtwork", imageReference(openingArtwork.orEmpty()))
        append(',')
        appendJsonField("openingLogo", imageReference(openingLogo.orEmpty()))
        append(',')
        appendJsonField("openingTitle", openingTitle)
        append(',')
        appendJsonField("openingMessage", openingMessage.orEmpty())
        append(',')
        appendJsonField("openingProgress", openingProgress)
        append(',')
        appendJsonField("skipPromptVisible", skipPromptVisible)
        append(',')
        appendJsonField("skipPromptLabel", skipPromptLabel)
        append(',')
        appendJsonField("skipPromptStartMs", skipPromptStartMs)
        append(',')
        appendJsonField("skipPromptEndMs", skipPromptEndMs)
        append(',')
        appendJsonField("skipPromptDismissed", skipPromptDismissed)
        append(',')
        appendJsonField("nextEpisodeVisible", nextEpisodeVisible)
        append(',')
        appendJsonField("nextEpisodeHeaderLabel", nextEpisodeHeaderLabel)
        append(',')
        appendJsonField("nextEpisodeTitle", nextEpisodeTitle)
        append(',')
        appendJsonField("nextEpisodeThumbnail", imageReference(nextEpisodeThumbnail))
        append(',')
        appendJsonField("nextEpisodeThumbnailBlurred", nextEpisodeThumbnailBlurred)
        append(',')
        appendJsonField("nextEpisodeStatus", nextEpisodeStatus)
        append(',')
        appendJsonField("nextEpisodeActionLabel", nextEpisodeActionLabel)
        append(',')
        appendJsonField("nextEpisodePlayable", nextEpisodePlayable)
        append(',')
        appendJsonField("nextEpisodeExitLabel", nextEpisodeExitLabel)
        append(',')
        appendJsonField("showSubmitIntro", showSubmitIntro)
        append(',')
        appendJsonField("showVideoSettings", showVideoSettings)
        append(',')
        appendJsonField("showSources", showSources)
        append(',')
        appendJsonField("showEpisodes", showEpisodes)
        append(',')
        appendJsonField("showExternalPlayer", showExternalPlayer)
        append(',')
        appendJsonField("durationMs", durationMs)
        append(',')
        appendJsonField("positionMs", positionMs)
        append(',')
        appendJsonField("bufferedPositionMs", bufferedPositionMs)
        append(',')
        appendJsonField("sourceIsLoading", sourceIsLoading)
        append(',')
        appendJsonArrayField("sourceFilters", sourceFilters) { appendFilterItemJson(it) }
        append(',')
        appendJsonArrayField("sourceItems", sourceItems) { appendSourceItemJson(it, imageReference) }
        append(',')
        appendJsonArrayField("episodeItems", episodeItems) { appendEpisodeItemJson(it, imageReference) }
        append(',')
        appendJsonArrayField("episodeSeasons", episodeSeasons) { appendSeasonItemJson(it) }
        append(',')
        appendJsonField("episodeStreamsVisible", episodeStreamsVisible)
        append(',')
        appendJsonField("episodeStreamsIsLoading", episodeStreamsIsLoading)
        append(',')
        appendJsonField("selectedEpisodeLabel", selectedEpisodeLabel)
        append(',')
        appendJsonArrayField("episodeStreamFilters", episodeStreamFilters) { appendFilterItemJson(it) }
        append(',')
        appendJsonArrayField("episodeStreamItems", episodeStreamItems) { appendSourceItemJson(it, imageReference) }
        append(',')
        appendJsonField("blurUnwatchedEpisodes", blurUnwatchedEpisodes)
        append(',')
        appendJsonField("submitIntroSegmentType", submitIntroSegmentType)
        append(',')
        appendJsonField("submitIntroContentKey", submitIntroContentKey)
        append(',')
        appendJsonField("submitIntroStartTime", submitIntroStartTime)
        append(',')
        appendJsonField("submitIntroEndTime", submitIntroEndTime)
        append(',')
        appendJsonField("isSubmitIntroSubmitting", isSubmitIntroSubmitting)
        append(',')
        appendJsonField("submitIntroStatusMessage", submitIntroStatusMessage)
        append(',')
        appendJsonField("showP2pConsent", showP2pConsent)
        append(',')
        appendJsonField("subtitleActiveTab", subtitleActiveTab)
        append(',')
        appendJsonArrayField("subtitleLanguageItems", subtitleLanguageItems) { appendSubtitleLanguageItemJson(it) }
        append(',')
        appendJsonArrayField("subtitleOptionItems", subtitleOptionItems) { appendSubtitleOptionItemJson(it) }
        append(',')
        appendJsonField("selectedSubtitleLanguageKey", selectedSubtitleLanguageKey)
        append(',')
        appendJsonField("selectedSubtitleOptionId", selectedSubtitleOptionId)
        append(',')
        appendJsonArrayField("addonSubtitleItems", addonSubtitleItems) { appendAddonSubtitleItemJson(it) }
        append(',')
        appendJsonField("isLoadingAddonSubtitles", isLoadingAddonSubtitles)
        append(',')
        appendJsonField("selectedAddonSubtitleId", selectedAddonSubtitleId)
        append(',')
        appendJsonField("useCustomSubtitles", useCustomSubtitles)
        append(',')
        appendJsonField("showCustomSubtitleStyleToggle", showCustomSubtitleStyleToggle)
        append(',')
        appendJsonField("customSubtitleStylingEnabled", customSubtitleStylingEnabled)
        append(',')
        appendJsonField("subtitleDelayMs", subtitleDelayMs)
        append(',')
        appendJsonField("hasSelectedAddonSubtitle", hasSelectedAddonSubtitle)
        append(',')
        appendJsonField("subtitleAutoSyncCapturedPositionMs", subtitleAutoSyncCapturedPositionMs)
        append(',')
        appendJsonArrayField("subtitleAutoSyncCues", subtitleAutoSyncCues) { appendSubtitleCueItemJson(it) }
        append(',')
        appendJsonField("subtitleAutoSyncIsLoading", subtitleAutoSyncIsLoading)
        append(',')
        appendJsonField("subtitleAutoSyncErrorMessage", subtitleAutoSyncErrorMessage)
        append(',')
        appendJsonField("subtitleStyle", subtitleStyle)
        append(',')
        appendJsonArrayField("subtitleColorSwatches", SubtitleColorSwatches.map { it.toStorageHexString() }) { append(it.toJsonString()) }
        append(',')
        appendJsonArrayField("subtitleOutlineColorSwatches", SubtitleOutlineColorSwatches.map { it.toStorageHexString() }) { append(it.toJsonString()) }
        append(',')
        appendJsonField("closeModalsToken", closeModalsToken)
        append(',')
        appendJsonField("modalNavigationAction", modalNavigationAction)
        append(',')
        appendJsonField("modalNavigationToken", modalNavigationToken)
        append(',')
        appendJsonField("submitIntroSuccessToken", submitIntroSuccessToken)
        append(',')
        appendJsonField("notificationMessage", notificationMessage)
        append(',')
        appendJsonField("notificationToken", notificationToken)
        append(',')
        appendJsonArrayField("badges", badges) {
            append("{\"name\":").append(it.name.toJsonString())
            append(",\"imageUrl\":").append(it.imageURL.toJsonString())
            append(",\"tagColor\":").append(it.tagColor.toJsonString())
            append(",\"tagStyle\":").append(it.tagStyle.toJsonString())
            append(",\"borderColor\":").append(it.borderColor.toJsonString())
            append('}')
        }
        append(',')
        appendJsonArrayField("chapters", chapters) {
            append("{\"startMs\":").append(it.startMs)
            append(",\"title\":").append(it.title.toJsonString())
            append('}')
        }
        append(',')
        appendJsonField("chapterTitleEnabled", chapterTitleEnabled)
        append(',')
        appendJsonField("chaptersLabel", chaptersLabel)
        append(',')
        appendJsonField("chaptersPanelTitle", chaptersPanelTitle)
        append(',')
        appendJsonField("chapterRemainingTemplate", chapterRemainingTemplate)
        append(',')
        appendJsonField("autoSyncedLabel", autoSyncedLabel)
        append(',')
        appendJsonField("subtitleSyncState", subtitleSyncState)
        append(',')
        appendJsonField("subtitleSyncStateLabel", subtitleSyncStateLabel)
        append(',')
        appendJsonField("subtitleSyncStatusTitle", subtitleSyncStatusTitle)
        append(',')
        appendJsonField("streamInfoLabel", streamInfoLabel)
        append(',')
        appendJsonField("shortcutsLabel", shortcutsLabel)
        append(',')
        appendJsonField("shortcutsGroupPlaybackLabel", shortcutsGroupPlaybackLabel)
        append(',')
        appendJsonField("shortcutsGroupNavigationLabel", shortcutsGroupNavigationLabel)
        append(',')
        val resolvedShortcutItems = shortcutsItems.ifEmpty {
            defaultDesktopPlayerShortcuts(canReplayCaptions).toControlShortcutItems()
        }.filter { it.keys != "R" || canReplayCaptions }
        appendJsonArrayField("shortcutsItems", resolvedShortcutItems) { shortcut ->
            append("{\"keys\":").append(shortcut.keys.toJsonString())
            append(",\"label\":").append(shortcut.label.toJsonString())
            append(",\"group\":").append(shortcut.group.toJsonString())
            append('}')
        }
        append(',')
        appendJsonArrayField("streamInfoSections", streamInfoSections) { section ->
            append("{\"title\":").append(section.title.toJsonString())
            append(",\"logo\":").append((section.logo ?: "").toJsonString())
            append(",\"name\":").append((section.name ?: "").toJsonString())
            append(",\"subtitle\":").append((section.subtitle ?: "").toJsonString())
            append(",\"description\":").append((section.description ?: "").toJsonString())
            append(",\"items\":[")
            section.items.forEachIndexed { index, item ->
                if (index > 0) append(',')
                append("{\"label\":").append(item.label.toJsonString())
                append(",\"value\":").append(item.value.toJsonString())
                append('}')
            }
            append("]}")
        }
        append(',')
        appendJsonField("sleepTimerLabel", sleepTimerLabel)
        append(',')
        appendJsonField("sleepTimerPanelTitle", sleepTimerPanelTitle)
        append(',')
        appendJsonField("sleepTimerOffLabel", sleepTimerOffLabel)
        append(',')
        appendJsonField("sleepTimer15Label", sleepTimer15Label)
        append(',')
        appendJsonField("sleepTimer30Label", sleepTimer30Label)
        append(',')
        appendJsonField("sleepTimer45Label", sleepTimer45Label)
        append(',')
        appendJsonField("sleepTimer60Label", sleepTimer60Label)
        append(',')
        appendJsonField("sleepTimer90Label", sleepTimer90Label)
        append(',')
        appendJsonField("sleepTimerEndLabel", sleepTimerEndLabel)
        append(',')
        appendJsonField("sleepTimerStopAfterLabel", sleepTimerStopAfterLabel)
        append(',')
        appendJsonField("sleepTimerShortcutLabel", sleepTimerShortcutLabel)
        append(',')
        appendJsonField("sleepTimerOption", sleepTimerOption)
        append(',')
        appendJsonField("sleepTimerStopAfter", sleepTimerStopAfter)
        append(',')
        appendJsonField("sleepTimerRemainingLabel", sleepTimerRemainingLabel)
        append(',')
        appendJsonField("sleepTimerFading", sleepTimerFading)
        append(',')
        appendJsonField("sleepTimerActive", sleepTimerActive)
        append(",\"party\":")
        append(partyJson.encodeToString(PlayerControlPartyState.serializer(), party.withWebviewImages(imageReference)))
        append('}')
    }

private val partyJson = Json { encodeDefaults = true }

private fun PlayerControlPartyState.withWebviewImages(imageReference: (String) -> String): PlayerControlPartyState =
    copy(profile = profile.copy(imageUrl = if (active) "" else imageReference(profile.imageUrl)))

private fun PlayerControlsState.nativeControlsStructureKey(): PlayerControlsState =
    copy(
        isPlaying = false,
        isLoading = false,
        durationMs = 0L,
        positionMs = 0L,
        bufferedPositionMs = 0L,
    )

private fun StringBuilder.appendJsonField(name: String, value: String) {
    append('"').append(name).append("\":")
    append(value.toJsonString())
}

private fun StringBuilder.appendJsonField(name: String, value: Boolean) {
    append('"').append(name).append("\":").append(value)
}

private fun StringBuilder.appendJsonField(name: String, value: Long) {
    append('"').append(name).append("\":").append(value)
}

private fun StringBuilder.appendJsonField(name: String, value: Float?) {
    append('"').append(name).append("\":")
    if (value == null || value.isNaN() || value.isInfinite()) {
        append("null")
    } else if (name == "holdToSpeedValue") {
        append(value.coerceIn(1f, 4f))
    } else {
        append(value.coerceIn(0f, 1f))
    }
}

private fun StringBuilder.appendJsonField(name: String, value: Int) {
    append('"').append(name).append("\":").append(value)
}

private fun StringBuilder.appendJsonField(name: String, value: SubtitleStyleState) {
    append('"').append(name).append("\":")
    appendSubtitleStyleJson(value)
}

private inline fun <T> StringBuilder.appendJsonArrayField(
    name: String,
    values: List<T>,
    appendValue: StringBuilder.(T) -> Unit,
) {
    append('"').append(name).append("\":[")
    values.forEachIndexed { index, value ->
        if (index > 0) append(',')
        appendValue(value)
    }
    append(']')
}

private fun StringBuilder.appendFilterItemJson(item: PlayerControlFilterItem) {
    append('{')
    appendJsonField("id", item.id)
    append(',')
    appendJsonField("label", item.label)
    append(',')
    appendJsonField("isSelected", item.isSelected)
    append(',')
    appendJsonField("isLoading", item.isLoading)
    append(',')
    appendJsonField("hasError", item.hasError)
    append('}')
}

private fun StringBuilder.appendSeasonItemJson(item: PlayerControlSeasonItem) {
    append('{')
    appendJsonField("season", item.season)
    append(',')
    appendJsonField("label", item.label)
    append(',')
    appendJsonField("isSelected", item.isSelected)
    append('}')
}

private fun StringBuilder.appendSourceItemJson(item: PlayerControlSourceItem, imageReference: (String) -> String) {
    append('{')
    appendJsonField("index", item.index)
    append(',')
    appendJsonField("filterId", item.filterId)
    append(',')
    appendJsonField("label", item.label)
    append(',')
    appendJsonField("subtitle", item.subtitle)
    append(',')
    appendJsonField("addonName", item.addonName)
    append(',')
    appendJsonField("addonLogo", imageReference(item.addonLogo))
    append(',')
    appendJsonField("showAddonLogo", item.showAddonLogo)
    append(',')
    appendJsonField("isCurrent", item.isCurrent)
    append(',')
    appendJsonField("isEnabled", item.isEnabled)
    append(',')
    appendJsonField("formattedSize", item.formattedSize)
    append(',')
    appendJsonField("badgePlacement", item.badgePlacement)
    append(',')
    appendJsonArrayField("badges", item.badges) { badge ->
        append('{')
        appendJsonField("name", badge.name)
        append(',')
        appendJsonField("imageURL", imageReference(badge.imageURL))
        append(',')
        appendJsonField("tagColor", badge.tagColor)
        append(',')
        appendJsonField("tagStyle", badge.tagStyle)
        append(',')
        appendJsonField("borderColor", badge.borderColor)
        append('}')
    }
    append('}')
}

private fun StringBuilder.appendEpisodeItemJson(item: PlayerControlEpisodeItem, imageReference: (String) -> String) {
    append('{')
    appendJsonField("index", item.index)
    append(',')
    appendJsonField("id", item.id)
    append(',')
    appendJsonField("title", item.title)
    append(',')
    appendJsonField("code", item.code)
    append(',')
    appendJsonField("overview", item.overview)
    append(',')
    appendJsonField("thumbnail", imageReference(item.thumbnail))
    append(',')
    appendJsonField("released", item.released)
    append(',')
    appendJsonField("season", item.season)
    append(',')
    appendJsonField("episode", item.episode)
    append(',')
    appendJsonField("isCurrent", item.isCurrent)
    append(',')
    appendJsonField("isWatched", item.isWatched)
    append(',')
    appendJsonField("isAvailableOffline", item.isAvailableOffline)
    append(',')
    appendJsonField("isEnabled", item.isEnabled)
    append('}')
}

private fun StringBuilder.appendAddonSubtitleItemJson(item: PlayerControlAddonSubtitleItem) {
    append('{')
    appendJsonField("index", item.index)
    append(',')
    appendJsonField("id", item.id)
    append(',')
    appendJsonField("display", item.display)
    append(',')
    appendJsonField("language", item.language)
    append(',')
    appendJsonField("languageLabel", item.languageLabel)
    append(',')
    appendJsonField("addonName", item.addonName)
    append(',')
    appendJsonField("isSelected", item.isSelected)
    append('}')
}

private fun StringBuilder.appendSubtitleLanguageItemJson(item: PlayerControlSubtitleLanguageItem) {
    append('{')
    appendJsonField("key", item.key)
    append(',')
    appendJsonField("label", item.label)
    append(',')
    appendJsonField("count", item.count)
    append(',')
    appendJsonField("isSelected", item.isSelected)
    append('}')
}

private fun StringBuilder.appendSubtitleOptionItemJson(item: PlayerControlSubtitleOptionItem) {
    append('{')
    appendJsonField("id", item.id)
    append(',')
    appendJsonField("languageKey", item.languageKey)
    append(',')
    appendJsonField("kind", item.kind)
    append(',')
    appendJsonField("index", item.index)
    append(',')
    appendJsonField("sourceLabel", item.sourceLabel)
    append(',')
    appendJsonField("title", item.title)
    append(',')
    appendJsonField("metadata", item.metadata)
    append(',')
    appendJsonField("formatBadge", item.formatBadge)
    append(',')
    appendJsonField("isSelected", item.isSelected)
    append(',')
    appendJsonField("isAutoSynced", item.isAutoSynced)
    append('}')
}

private fun StringBuilder.appendSubtitleCueItemJson(item: PlayerControlSubtitleCueItem) {
    append('{')
    appendJsonField("index", item.index)
    append(',')
    appendJsonField("timeMs", item.timeMs)
    append(',')
    appendJsonField("timeLabel", item.timeLabel)
    append(',')
    appendJsonField("text", item.text)
    append('}')
}

private fun StringBuilder.appendParentalWarningJson(item: ParentalWarning) {
    append('{')
    appendJsonField("label", item.label)
    append(',')
    appendJsonField("severity", item.severity)
    append('}')
}

private fun StringBuilder.appendSubtitleStyleJson(style: SubtitleStyleState) {
    append('{')
    appendJsonField("textColor", style.textColor.toStorageHexString())
    append(',')
    appendJsonField("outlineColor", style.outlineColor.toStorageHexString())
    append(',')
    appendJsonField("backgroundColor", style.backgroundColor.toStorageHexString())
    append(',')
    appendJsonField("outlineEnabled", style.outlineEnabled)
    append(',')
    appendJsonField("bold", style.bold)
    append(',')
    appendJsonField("fontSizeSp", style.fontSizeSp)
    append(',')
    appendJsonField("bottomOffset", style.bottomOffset)
    append(',')
    appendJsonField("fontId", style.appearance.fontId)
    append(',')
    appendJsonField("shadowEnabled", style.appearance.shadowEnabled)
    append(',')
    appendJsonField("shadowOpacity", style.appearance.shadowOpacity)
    append(',')
    appendJsonField("shadowSize", style.appearance.shadowSize)
    append('}')
}

private fun String.toJsonString(): String =
    buildString(length + 2) {
        append('"')
        for (char in this@toJsonString) {
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> {
                    if (char.code < 0x20) {
                        append("\\u")
                        append(char.code.toString(16).padStart(4, '0'))
                    } else {
                        append(char)
                    }
                }
            }
        }
        append('"')
    }

private fun playbackFailureText(message: String?): String? =
    if (message?.contains("PLAYBACK_TRUST_SETUP") == true) kotlinx.coroutines.runBlocking {
        org.jetbrains.compose.resources.getString(Res.string.playback_trust_setup_failed)
    } else message
