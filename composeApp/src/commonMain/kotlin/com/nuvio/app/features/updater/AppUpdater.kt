package com.nuvio.app.features.updater

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.staticCompositionLocalOf
import com.nuvio.app.core.build.AppFeaturePolicy
import com.nuvio.app.core.i18n.localizedByteUnit
import com.nuvio.app.core.ui.AppPresenceState
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.features.downloads.DownloadsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

data class AppUpdate(
    val tag: String,
    val title: String,
    val notes: String,
    val releaseUrl: String?,
    val assetName: String,
    val assetUrl: String,
    val assetSizeBytes: Long?,
    val expectedSha256: String? = null,
    val versionDisplay: String = tag,
    val buildNumber: Int? = null,
    val releaseHistory: List<ReleaseNoteEntry> = emptyList(),
)

internal data class AppUpdaterUiState(
    val updateChannel: UpdateChannel = UpdateChannel.STABLE,
    val isChecking: Boolean = false,
    val lastCheckSucceeded: Boolean = false,
    val update: AppUpdate? = null,
    val isUpdateAvailable: Boolean = false,
    val isDownloading: Boolean = false,
    val downloadGeneration: Long = 0,
    val downloadCancelled: Boolean = false,
    val downloadProgress: Float? = null,
    val isVerifying: Boolean = false,
    val isInstalling: Boolean = false,
    val deferredInstallReason: InstallBlockReason? = null,
    val downloadedUpdatePath: String? = null,
    val showDialog: Boolean = false,
    val showInstallPermissionDialog: Boolean = false,
    val errorMessage: String? = null,
    val isDebugTest: Boolean = false,
    val feedInfo: UpdateFeedInfo? = null,
    val lastCheckEpochMs: Long? = null,
    val autoDailyCheckEnabled: Boolean = true,
    val currentVersionDisplay: String = AppUpdaterPlatform.currentVersionName,
    val currentBuildNumber: Int = AppUpdaterPlatform.currentBuildNumber,
    val pendingUpdateNotes: List<ReleaseNoteEntry> = emptyList(),
    val showWhatsNew: Boolean = false,
    val runningSignatureKind: String? = null,
    val whatsNewEntries: List<ReleaseNoteEntry> = emptyList(),
) {
    val isBusy: Boolean get() = isDownloading || isVerifying || isInstalling
}

internal val LocalAppUpdaterController = staticCompositionLocalOf<AppUpdaterController?> { null }

internal open class UpdateInstallException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)
internal open class UpdateDownloadRequiredException(message: String) : UpdateInstallException(message)
internal class UpdateImageMissingException(message: String) : UpdateDownloadRequiredException(message)
internal class UpdateImageChangedException(message: String) : UpdateDownloadRequiredException(message)
internal class UpdateRecoveryRequiredException(message: String, cause: Throwable) : UpdateInstallException(message, cause)
internal class UpdateDownloadStalledException(cause: Throwable? = null) : IllegalStateException("download-stalled", cause)

internal const val DAILY_CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
private const val DAILY_CHECK_POLL_INTERVAL_MS = 60L * 60L * 1000L

internal fun shouldRunDailyCheck(lastCheckEpochMs: Long?, nowEpochMs: Long): Boolean =
    lastCheckEpochMs == null || (nowEpochMs - lastCheckEpochMs) >= DAILY_CHECK_INTERVAL_MS

class AppUpdaterController internal constructor(
    private val scope: CoroutineScope,
    private val preferences: UpdatePreferences = UpdatePreferences.shared,
    private val fetchUpdate: suspend (UpdateChannel) -> Result<AppUpdate> = defaultUpdateFetcher(),
    private val installGate: InstallGate = InstallGate(),
    private val downloadAsset: suspend (String, String, (Long, Long?) -> Unit) -> Result<String> =
        AppUpdaterPlatform::downloadUpdateAsset,
    private val verifyAsset: suspend (String, String?) -> Result<Unit> =
        AppUpdaterPlatform::verifyDownloadedUpdate,
    private val installAsset: suspend (String, String?, String?, () -> Unit) -> Result<Unit> =
        AppUpdaterPlatform::installVerifiedUpdate,
    private val readIgnoredTag: suspend () -> String? = {
        if (AppUpdaterPlatform.usesForkUpdateFeed) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { AppUpdaterPlatform.getIgnoredTag() }
        else AppUpdaterPlatform.getIgnoredTag()
    },
    private val nowEpochMs: () -> Long = AppUpdaterPlatform::nowEpochMs,
    private val feedInfoProvider: () -> UpdateFeedInfo? = {
        if (AppUpdaterPlatform.usesForkUpdateFeed) UpdateFeedSelector.currentFeed().info else null
    },
    private val usesForkFeed: Boolean = AppUpdaterPlatform.usesForkUpdateFeed,
    private val localForkVersion: NuvioRoidVersion = if (AppUpdaterPlatform.usesForkUpdateFeed) NuvioRoidVersion.fromForkIdentity() else NuvioRoidVersion(0, 0, 0, 0),
    private val currentVersionDisplay: String = AppUpdaterPlatform.currentVersionName,
    private val currentBuildNumber: Int = AppUpdaterPlatform.currentBuildNumber,
    internal val updaterEnabled: Boolean = AppFeaturePolicy.inAppUpdaterEnabled,
    private val localReleaseNotes: List<ReleaseNoteEntry> = emptyList(),
    private val notesArchive: ReleaseNotesArchive = ReleaseNotesArchive(),
    private val readSignatureKind: suspend () -> String? = AppUpdaterPlatform::runningAppSignatureKind,
    private val discardAsset: (String) -> Unit = AppUpdaterPlatform::deleteDownloadedUpdate,
) {
    private val initialWhatsNew = computeInitialWhatsNew()

    private val _uiState = MutableStateFlow(
        AppUpdaterUiState(
            updateChannel = preferences.channel.value,
            feedInfo = feedInfoProvider(),
            lastCheckEpochMs = if (usesForkFeed) preferences.lastCheckEpochMs.value else null,
            autoDailyCheckEnabled = if (usesForkFeed) preferences.autoDailyCheckEnabled.value else true,
            currentVersionDisplay = currentVersionDisplay,
            currentBuildNumber = currentBuildNumber,
            showWhatsNew = initialWhatsNew.first,
            whatsNewEntries = initialWhatsNew.second,
        ),
    )
    internal val uiState: StateFlow<AppUpdaterUiState> = _uiState.asStateFlow()

    private var autoCheckStarted = false
    private var gateObserverStarted = false
    private var pendingInstallWhenReady = false
    private var updateCheckJob: Job? = null
    private var downloadJob: Job? = null
    private var installJob: Job? = null

    private fun computeInitialWhatsNew(notes: List<ReleaseNoteEntry> = localReleaseNotes): Pair<Boolean, List<ReleaseNoteEntry>> {
        if (!usesForkFeed || !updaterEnabled || !preferences.isReady) return false to emptyList()
        val seenRaw = preferences.lastWhatsNewVersion.value
        if (!UpdatePreferences.shouldShowWhatsNewForVersion(currentVersionDisplay, seenRaw)) {
            return false to emptyList()
        }
        val entries = LocalReleaseNotesHistory.entriesForWhatsNew(
            currentVersion = localForkVersion,
            lastSeenVersion = NuvioRoidVersion.parse(seenRaw),
            allEntries = notes,
        )
        return entries.isNotEmpty() to entries
    }

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(preferences.channel, _uiState.map { it.isInstalling }.distinctUntilChanged()) { channel, _ -> channel }
                .collect { channel ->
                    var previous: AppUpdaterUiState
                    while (true) {
                        previous = _uiState.value
                        if (channel == previous.updateChannel || previous.isInstalling) return@collect
                        val next = AppUpdaterUiState(
                            downloadGeneration = previous.downloadGeneration + 1,
                            updateChannel = channel,
                            feedInfo = feedInfoProvider(),
                            lastCheckEpochMs = if (usesForkFeed) preferences.lastCheckEpochMs.value else null,
                            autoDailyCheckEnabled = if (usesForkFeed) preferences.autoDailyCheckEnabled.value else true,
                            currentVersionDisplay = currentVersionDisplay,
                            currentBuildNumber = currentBuildNumber,
                            showWhatsNew = previous.showWhatsNew,
                            whatsNewEntries = previous.whatsNewEntries,
                            runningSignatureKind = previous.runningSignatureKind,
                        )
                        if (_uiState.compareAndSet(previous, next)) break
                    }
                    updateCheckJob?.cancel()
                    downloadJob?.cancel()
                    pendingInstallWhenReady = false
                    previous.downloadedUpdatePath?.let { path -> scope.launch { discardDownloadedUpdate(path) } }
                    if (!AppUpdaterPlatform.isDebugBuild) checkForUpdates(force = true, showNoUpdateFeedback = false)
                }
        }

        if (usesForkFeed && updaterEnabled) {
            scope.launch {
                val kind = runCatching { readSignatureKind() }.getOrNull()
                _uiState.update { it.copy(runningSignatureKind = kind) }
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                preferences.lastWhatsNewVersion.collect { seen ->
                    if (!UpdatePreferences.shouldShowWhatsNewForVersion(currentVersionDisplay, seen)) {
                        _uiState.update { it.copy(showWhatsNew = false) }
                    }
                }
            }
            scope.launch {
                preferences.awaitReady()
                val history = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    LocalReleaseNotesHistory.merge(LocalReleaseNotesHistory.entries + localReleaseNotes, notesArchive.load())
                }
                LocalReleaseNotesHistory.publish(history)
                val whatsNew = computeInitialWhatsNew(history)
                _uiState.update { it.copy(showWhatsNew = whatsNew.first, whatsNewEntries = whatsNew.second) }
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                preferences.autoDailyCheckEnabled.collect { enabled ->
                    _uiState.update { it.copy(autoDailyCheckEnabled = enabled) }
                }
            }
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                preferences.lastCheckEpochMs.collect { epochMs ->
                    _uiState.update { it.copy(lastCheckEpochMs = epochMs) }
                }
            }
        }
    }

    fun setAutoDailyCheckEnabled(enabled: Boolean) {
        preferences.setAutoDailyCheckEnabled(enabled)
    }

    fun ensureAutoCheckStarted() {
        if (autoCheckStarted || !updaterEnabled ||
            !AppUpdaterPlatform.isSupported || AppUpdaterPlatform.isDebugBuild
        ) {
            return
        }
        autoCheckStarted = true
        if (usesForkFeed) {
            if (preferences.autoDailyCheckEnabled.value &&
                shouldRunDailyCheck(preferences.lastCheckEpochMs.value, nowEpochMs())
            ) {
                checkForUpdates(force = false, showNoUpdateFeedback = false)
            }
            scope.launch {
                while (true) {
                    delay(DAILY_CHECK_POLL_INTERVAL_MS)
                    if (preferences.autoDailyCheckEnabled.value &&
                        shouldRunDailyCheck(preferences.lastCheckEpochMs.value, nowEpochMs())
                    ) {
                        checkForUpdates(force = false, showNoUpdateFeedback = false)
                    }
                }
            }
        } else {
            checkForUpdates(force = false, showNoUpdateFeedback = false)
        }
    }

    fun checkForUpdates(force: Boolean, showNoUpdateFeedback: Boolean) {
        if (!updaterEnabled || !AppUpdaterPlatform.isSupported) {
            if (showNoUpdateFeedback) {
                scope.launch {
                    NuvioToastController.show(getString(Res.string.updates_not_available))
                }
            }
            return
        }

        if (_uiState.value.isDownloading || _uiState.value.isVerifying || _uiState.value.isInstalling) return
        if (!force && usesForkFeed && !shouldRunDailyCheck(preferences.lastCheckEpochMs.value, nowEpochMs())) return
        if (!force && updateCheckJob?.isActive == true) return
        updateCheckJob?.cancel()
        val channel = preferences.channel.value
        updateCheckJob = scope.launch {
            preferences.awaitReady()
            if (!force && usesForkFeed && (!preferences.autoDailyCheckEnabled.value ||
                    !shouldRunDailyCheck(preferences.lastCheckEpochMs.value, nowEpochMs()))) return@launch
            _uiState.update { state ->
                if (state.isBusy) state else state.copy(
                    isChecking = true,
                    downloadCancelled = false,
                    downloadGeneration = state.downloadGeneration + 1,
                    errorMessage = null,
                    showInstallPermissionDialog = false,
                    isDebugTest = false,
                )
            }

            if (usesForkFeed) {
                preferences.recordCheckCompleted(nowEpochMs())
                val persisted = preferences.awaitPersistence()
                if (!force && !persisted) {
                    _uiState.update { it.copy(isChecking = false) }
                    return@launch
                }
            }
            val ignoredTag = readIgnoredTag()
            val result = fetchUpdate(channel).mapCatching { update ->
                if (usesForkFeed) {
                    val parsed = requireNotNull(NuvioRoidVersion.parse(update.versionDisplay, update.buildNumber))
                    notesArchive.remember(update.releaseHistory + ReleaseNoteEntry(parsed, parsed.format(), update.tag, update.title, update.notes))
                }
                update
            }
            currentCoroutineContext().ensureActive()
            if (channel != preferences.channel.value) return@launch

            result.onSuccess { update ->
                if (usesForkFeed) {
                    preferences.recordCheckCompleted(nowEpochMs())
                }
                val remoteNewer = if (usesForkFeed) {
                    NuvioRoidVersion.isRemoteNewer(
                        remoteVersion = update.versionDisplay,
                        remoteBuild = update.buildNumber,
                        localVersion = localForkVersion,
                    )
                } else if (channel == UpdateChannel.ALL_RELEASES) {
                    VersionUtils.isRemoteNewerLegacy(update.tag, AppUpdaterPlatform.currentVersionName)
                } else {
                    VersionUtils.isRemoteNewer(update.tag, AppUpdaterPlatform.currentVersionName)
                }
                val ignored = ignoredTag != null && ignoredTag == update.tag
                val shouldShowDialog = remoteNewer && (force || !ignored)
                val pendingNotes = if (remoteNewer && usesForkFeed) {
                    computePendingUpdateNotes(update)
                } else {
                    emptyList()
                }

                val discardedPath = finishCheck(channel) { state ->
                    val previous = state.update
                    val sameUpdateStaged = remoteNewer && previous?.tag == update.tag &&
                        previous.assetUrl == update.assetUrl && previous.expectedSha256 == update.expectedSha256 &&
                        previous.versionDisplay == update.versionDisplay
                    state.copy(
                        isChecking = false,
                        lastCheckSucceeded = true,
                        update = update.takeIf { remoteNewer },
                        isUpdateAvailable = remoteNewer,
                        pendingUpdateNotes = pendingNotes,
                        isDownloading = false,
                        isVerifying = false,
                        isInstalling = false,
                        downloadProgress = null,
                        downloadedUpdatePath = state.downloadedUpdatePath.takeIf { sameUpdateStaged },
                        deferredInstallReason = state.deferredInstallReason.takeIf { sameUpdateStaged },
                        showDialog = shouldShowDialog,
                        showInstallPermissionDialog = false,
                        errorMessage = null,
                    )
                }
                discardedPath?.let { discardDownloadedUpdate(it) }

                if (showNoUpdateFeedback && !remoteNewer) {
                    NuvioToastController.show(noUpdateMessage(channel))
                }
            }.onFailure { error ->
                currentCoroutineContext().ensureActive()
                if (usesForkFeed && error is NoChannelReleaseException) {
                    preferences.recordCheckCompleted(nowEpochMs())
                }
                val message = if (force && error !is NoChannelReleaseException) getString(Res.string.updates_check_failed_quiet) else null
                val discardedPath = finishCheck(channel) { state ->
                    if (state.downloadedUpdatePath != null) state.copy(isChecking = false, errorMessage = message)
                    else state.copy(
                        isChecking = false,
                        lastCheckSucceeded = error is NoChannelReleaseException,
                        isDownloading = false,
                        isVerifying = false,
                        isInstalling = false,
                        downloadProgress = null,
                        downloadedUpdatePath = null,
                        deferredInstallReason = null,
                        update = null,
                        isUpdateAvailable = false,
                        pendingUpdateNotes = emptyList(),
                        showDialog = force && error !is NoChannelReleaseException,
                        showInstallPermissionDialog = false,
                        errorMessage = message,
                    )
                }
                discardedPath?.let { discardDownloadedUpdate(it) }

                if (showNoUpdateFeedback) {
                    NuvioToastController.show(
                        if (error is NoChannelReleaseException) noUpdateMessage(channel)
                        else getString(Res.string.updates_check_failed_quiet),
                    )
                }
            }
        }
    }

    // Detach an obsolete image from state before cleanup can suspend. Starting an
    // operation claims the same state first, so a late check cannot remove its image.
    private fun finishCheck(channel: UpdateChannel, result: (AppUpdaterUiState) -> AppUpdaterUiState): String? {
        while (true) {
            val state = _uiState.value
            if (state.updateChannel != channel || state.isDownloading || state.isVerifying || state.isInstalling) return null
            val next = result(state)
            if (_uiState.compareAndSet(state, next)) {
                return state.downloadedUpdatePath?.takeUnless { it == next.downloadedUpdatePath }
            }
        }
    }

    private suspend fun noUpdateMessage(channel: UpdateChannel): String = getString(
        if (!usesForkFeed && channel == UpdateChannel.STABLE &&
            VersionUtils.isPrerelease(AppUpdaterPlatform.currentVersionName)
        ) {
            Res.string.updates_waiting_for_stable
        } else {
            Res.string.updates_latest_version
        },
    )

    fun showBannerIfUpdateAvailable() {
        if (_uiState.value.isUpdateAvailable && _uiState.value.update != null) {
            _uiState.update { it.copy(showDialog = true) }
        }
    }

    fun dismissDialog() {
        _uiState.update { state ->
            if (state.isBusy) state else state.copy(
                showDialog = false,
                showInstallPermissionDialog = false,
                downloadCancelled = false,
                downloadGeneration = state.downloadGeneration + 1,
                errorMessage = null,
            )
        }
    }

    fun dismissUpdateDetails() {
        _uiState.update { state ->
            if (state.isBusy) state else state.copy(downloadCancelled = false, downloadGeneration = state.downloadGeneration + 1)
        }
    }

    fun dismissWhatsNew() {
        if (usesForkFeed) {
            preferences.markWhatsNewSeen(currentVersionDisplay)
        }
        _uiState.update { it.copy(showWhatsNew = false) }
    }

    private fun computePendingUpdateNotes(update: AppUpdate): List<ReleaseNoteEntry> {
        val targetVersion = NuvioRoidVersion.parse(update.versionDisplay, explicitBuild = update.buildNumber)
            ?: NuvioRoidVersion.parse(update.tag)
            ?: return emptyList()
        val targetEntry = ReleaseNoteEntry(
            version = targetVersion,
            versionDisplay = update.versionDisplay.ifBlank { targetVersion.format() },
            tag = update.tag,
            title = update.title,
            notes = update.notes,
            releaseUrl = update.releaseUrl,
        )
        val sourceReleases = if (update.releaseHistory.isNotEmpty()) {
            update.releaseHistory + targetEntry
        } else {
            listOf(targetEntry)
        }
        return ReleaseNotesParser.selectVersionRange(
            releases = sourceReleases,
            installedVersion = localForkVersion,
            targetVersion = targetVersion,
        ).ifEmpty { listOf(targetEntry) }
    }

    fun ignoreThisVersion() {
        val tag = _uiState.value.update?.tag ?: return
        if (usesForkFeed) scope.launch(kotlinx.coroutines.Dispatchers.IO) { AppUpdaterPlatform.setIgnoredTag(tag) }
        else AppUpdaterPlatform.setIgnoredTag(tag)
        pendingInstallWhenReady = false
        _uiState.update { it.copy(deferredInstallReason = null) }
        dismissDialog()
    }

    fun downloadUpdate() {
        if (!updaterEnabled) return
        val update: AppUpdate
        val channel: UpdateChannel
        val generation: Long
        while (true) {
            val state = _uiState.value
            if (state.isDownloading || state.isVerifying || state.isInstalling) return
            val available = state.update ?: return
            if (state.isDebugTest) { runDebugDownloadTest(); return }
            if (state.downloadedUpdatePath != null) { installDownloadedUpdate(); return }
            if (_uiState.compareAndSet(state, state.copy(isChecking = false, isDownloading = true, showDialog = true, downloadCancelled = false, downloadGeneration = state.downloadGeneration + 1,
                    isVerifying = false, deferredInstallReason = null, downloadProgress = 0f, errorMessage = null))) {
                update = available
                channel = state.updateChannel
                generation = state.downloadGeneration + 1
                break
            }
        }
        updateCheckJob?.cancel()
        val previousDownload = downloadJob
        previousDownload?.cancel()
        fun updateDownload(change: (AppUpdaterUiState) -> AppUpdaterUiState) {
            _uiState.update { state ->
                if (state.downloadGeneration == generation && state.updateChannel == channel) change(state) else state
            }
        }
        downloadJob = scope.launch {
            previousDownload?.join()
            val downloadContext = currentCoroutineContext()

            val result = downloadAsset(
                update.assetUrl,
                update.assetName,
            ) { downloadedBytes, totalBytes ->
                downloadContext.ensureActive()
                val progress = if (totalBytes != null && totalBytes > 0L) {
                    (downloadedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                } else {
                    null
                }
                updateDownload { state ->
                    if (state.isDownloading) state.copy(downloadProgress = progress) else state
                }
            }
            var retained = false
            try {
                currentCoroutineContext().ensureActive()
                if (channel != preferences.channel.value) return@launch

                val downloadedPath = result.getOrElse { error ->
                    val message = getString(if (error is UpdateDownloadStalledException) Res.string.updates_transfer_stalled else Res.string.updates_transfer_failed)
                    updateDownload { state ->
                        state.copy(
                            isDownloading = false,
                            isVerifying = false,
                            downloadProgress = null,
                            downloadedUpdatePath = null,
                            errorMessage = message,
                            showDialog = true,
                        )
                    }
                    return@launch
                }

                if (usesForkFeed) {
                    updateDownload { state ->
                        state.copy(
                            isDownloading = false,
                            isVerifying = true,
                            downloadProgress = 1f,
                            errorMessage = null,
                        )
                    }
                    val verification = verifyAsset(downloadedPath, update.expectedSha256)
                    currentCoroutineContext().ensureActive()
                    if (channel != preferences.channel.value) return@launch
                    if (verification.isFailure) {
                        val error = verification.exceptionOrNull()
                        discardDownloadedUpdate(downloadedPath)
                        currentCoroutineContext().ensureActive()
                        val message = error?.message ?: getString(Res.string.updates_download_failed)
                        updateDownload { state ->
                            state.copy(
                                isDownloading = false,
                                isVerifying = false,
                                downloadProgress = null,
                                downloadedUpdatePath = null,
                                errorMessage = message,
                                showDialog = true,
                            )
                        }
                        return@launch
                    }
                }

                updateDownload { state ->
                    state.copy(
                        isDownloading = false,
                        isVerifying = false,
                        downloadProgress = 1f,
                        downloadedUpdatePath = downloadedPath,
                        showDialog = true,
                        errorMessage = null,
                    )
                }
                retained = _uiState.value.let { it.downloadGeneration == generation && it.downloadedUpdatePath == downloadedPath }
                if (!usesForkFeed) installDownloadedUpdate()
            } finally {
                if (!retained) result.getOrNull()?.let { discardDownloadedUpdate(it) }
            }
        }
    }

    fun cancelDownload() {
        val generation: Long
        while (true) {
            val state = _uiState.value
            if (!state.isDownloading && !state.isVerifying) return
            if (_uiState.compareAndSet(state, state.copy(downloadGeneration = state.downloadGeneration + 1,
                    isDownloading = false, isVerifying = false, downloadProgress = null, errorMessage = null))) {
                generation = state.downloadGeneration + 1
                break
            }
        }
        val cancelledJob = downloadJob
        cancelledJob?.cancel()
        scope.launch {
            cancelledJob?.join()
            _uiState.update { state -> if (state.downloadGeneration == generation) state.copy(downloadCancelled = true) else state }
        }
    }

    private suspend fun discardDownloadedUpdate(path: String) {
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
            discardAsset(path)
        }
    }

    fun installDownloadedUpdate() {
        if (!updaterEnabled) return
        val reserved: AppUpdaterUiState
        while (true) {
            val state = _uiState.value
            if (state.downloadedUpdatePath == null || state.isInstalling || state.isVerifying || state.isDownloading) return
            if (_uiState.compareAndSet(state, state.copy(isChecking = false, isInstalling = true, showDialog = true))) {
                reserved = state
                break
            }
        }
        val updatePath = reserved.downloadedUpdatePath ?: return
        updateCheckJob?.cancel()

        val blockReason = if (usesForkFeed) installGate.blockReason() else null
        if (blockReason != null) {
            pendingInstallWhenReady = true
            ensureGateObserverStarted()
            _uiState.update { state ->
                state.copy(
                    deferredInstallReason = blockReason,
                    isInstalling = false,
                    errorMessage = null,
                    showDialog = true,
                )
            }
            return
        }

        if (!AppUpdaterPlatform.canInstallDownloadedUpdate()) {
            _uiState.update { state -> state.copy(isInstalling = false, showInstallPermissionDialog = true, showDialog = true) }
            return
        }

        pendingInstallWhenReady = false
        if (!usesForkFeed) {
            AppUpdaterPlatform.installDownloadedUpdate(updatePath).onSuccess {
                _uiState.update { state -> state.copy(isInstalling = false, showInstallPermissionDialog = false) }
            }.onFailure { error ->
                scope.launch {
                    val fallbackMessage = error.message ?: getString(Res.string.updates_install_failed)
                    _uiState.update { state ->
                        state.copy(
                            isInstalling = false,
                            errorMessage = fallbackMessage,
                            showDialog = true,
                        )
                    }
                }
            }
            return
        }

        val expectedSha256 = reserved.update?.expectedSha256
        val expectedVersion = reserved.update?.versionDisplay
        installJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            _uiState.update { state ->
                state.copy(
                    isInstalling = true,
                    deferredInstallReason = null,
                    showInstallPermissionDialog = false,
                    errorMessage = null,
                )
            }
            val result = installAsset(updatePath, expectedSha256, expectedVersion) {
                installGate.blockReason()?.let { reason -> throw InstallDeferredException(reason) }
            }
            result.onSuccess {
                _uiState.update { state ->
                    state.copy(
                        isInstalling = true,
                        showInstallPermissionDialog = false,
                    )
                }
            }.onFailure { error ->
                if (error is InstallDeferredException) {
                    pendingInstallWhenReady = true
                    ensureGateObserverStarted()
                    _uiState.update { state ->
                        state.copy(
                            isInstalling = false,
                            deferredInstallReason = error.reason,
                            showInstallPermissionDialog = false,
                            errorMessage = null,
                            showDialog = true,
                        )
                    }
                    return@onFailure
                }
                val missing = error is UpdateDownloadRequiredException
                if (missing) discardDownloadedUpdate(updatePath)
                val fallbackMessage = if (error is UpdateInstallException) error.message
                    ?: getString(Res.string.updates_install_failed_unchanged)
                else getString(Res.string.updates_install_failed_unchanged)
                _uiState.update { state ->
                    state.copy(
                        isInstalling = false,
                        downloadedUpdatePath = state.downloadedUpdatePath.takeUnless { missing },
                        errorMessage = fallbackMessage,
                        showDialog = true,
                    )
                }
            }
        }
    }

    internal fun refreshInstallGate() {
        if (!pendingInstallWhenReady || _uiState.value.downloadedUpdatePath == null) return
        val reason = installGate.blockReason()
        if (reason != null) {
            _uiState.update { it.copy(deferredInstallReason = reason) }
        } else {
            pendingInstallWhenReady = false
            _uiState.update { state ->
                state.copy(
                    deferredInstallReason = null,
                    showDialog = true,
                )
            }
        }
    }

    private fun ensureGateObserverStarted() {
        if (gateObserverStarted || !usesForkFeed) return
        gateObserverStarted = true
        scope.launch {
            while (true) {
                delay(1000)
                refreshInstallGate()
            }
        }
        scope.launch {
            combine(
                com.nuvio.app.features.player.ActivePlayerSessionRegistry.isActive,
                AppPresenceState.current,
                DownloadsRepository.uiState,
                DownloadsRepository.activeCompanionSavesFlow(),
            ) { _, presence, downloads, companionsActive ->
                Triple(presence, downloads, companionsActive)
            }.collect {
                refreshInstallGate()
            }
        }
    }

    fun resumeInstallation() {
        if (AppUpdaterPlatform.canInstallDownloadedUpdate()) {
            installDownloadedUpdate()
        } else {
            AppUpdaterPlatform.openInstallPermissionSettings()
        }
    }

    fun showDebugTestUpdate() {
        if (!AppUpdaterPlatform.isDebugBuild || !AppUpdaterPlatform.isSupported) return

        updateCheckJob?.cancel()
        downloadJob?.cancel()
        _uiState.value = AppUpdaterUiState(
            updateChannel = preferences.channel.value,
            update = AppUpdate(
                tag = "9.9.9",
                title = "Nuvio 9.9.9",
                notes = """
                    A local preview of the new update experience.

                    - The banner pushes the app content down.
                    - Download progress fills the banner with the primary accent.
                    - Release notes live behind the info button.
                """.trimIndent(),
                releaseUrl = null,
                assetName = "Nuvio-debug-preview.apk",
                assetUrl = "debug://update-preview",
                assetSizeBytes = 185L * 1024L * 1024L,
            ),
            isUpdateAvailable = true,
            showDialog = true,
            isDebugTest = true,
        )
    }

    private fun runDebugDownloadTest() {
        downloadJob = scope.launch {
            _uiState.update { state ->
                state.copy(
                    isDownloading = true,
                    downloadProgress = 0f,
                    errorMessage = null,
                )
            }

            for (step in 1..100) {
                delay(35)
                _uiState.update { state -> state.copy(downloadProgress = step / 100f) }
            }

            _uiState.update { state ->
                state.copy(
                    isDownloading = false,
                    isUpdateAvailable = false,
                    downloadProgress = 1f,
                )
            }
        }
    }

    companion object {
        private fun defaultUpdateFetcher(): suspend (UpdateChannel) -> Result<AppUpdate> = { channel ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            if (AppUpdaterPlatform.usesForkUpdateFeed) {
                UpdateFeedSelector.currentFeed().fetchLatest().mapCatching { candidate ->
                    candidate ?: throw NoChannelReleaseException()
                    AppUpdate(
                        tag = candidate.tag,
                        title = candidate.title,
                        notes = candidate.notes,
                        releaseUrl = candidate.releaseUrl,
                        assetName = candidate.assetName,
                        assetUrl = candidate.assetUrl,
                        assetSizeBytes = candidate.assetSizeBytes,
                        expectedSha256 = candidate.expectedSha256,
                        versionDisplay = candidate.versionDisplay,
                        buildNumber = candidate.version.build,
                        releaseHistory = candidate.releaseHistory,
                    )
                }
            } else {
                AppUpdaterRepository.getLatestChannelUpdate(channel)
            }
            }
        }
    }
}

@Composable
fun rememberAppUpdaterController(): AppUpdaterController {
    val scope = rememberCoroutineScope()
    return remember(scope) { AppUpdaterController(scope) }
}

internal fun formatFileSize(sizeBytes: Long): String {
    if (sizeBytes <= 0L) return "0 ${localizedByteUnit("B")}"
    val units = listOf("B", "KB", "MB", "GB")
    var value = sizeBytes.toDouble()
    var unitIndex = 0
    while (value >= 1024.0 && unitIndex < units.lastIndex) {
        value /= 1024.0
        unitIndex += 1
    }
    val roundedValue = if (value >= 10 || unitIndex == 0) {
        value.toInt().toString()
    } else {
        ((value * 10).toInt() / 10.0).toString()
    }
    return "$roundedValue ${localizedByteUnit(units[unitIndex])}"
}
