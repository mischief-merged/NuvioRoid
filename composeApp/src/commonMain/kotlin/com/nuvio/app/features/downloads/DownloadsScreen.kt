package com.nuvio.app.features.downloads

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Folder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.FilterChip
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nuvio.app.core.network.NetworkStatusRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.getPluralString
import org.jetbrains.compose.resources.getString
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import com.nuvio.app.core.ui.Chip
import com.nuvio.app.core.ui.Menu
import com.nuvio.app.core.ui.MenuItem
import com.nuvio.app.core.ui.NuvioActionLabel
import com.nuvio.app.core.ui.nuvioFocusBorder
import com.nuvio.app.core.ui.NuvioScreen
import com.nuvio.app.core.ui.NuvioScreenHeader
import com.nuvio.app.core.ui.NuvioStatusModal
import com.nuvio.app.core.ui.NuvioToastController
import com.nuvio.app.core.ui.PlatformBackHandler
import com.nuvio.app.core.ui.PlatformModalBackHandler
import com.nuvio.app.core.ui.nuvio
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.settings.LocalOpenSettingsPage
import com.nuvio.app.features.settings.SettingsPage
import com.nuvio.app.features.settings.SettingsSectionFocus
import com.nuvio.app.features.watched.WatchedRepository
import com.nuvio.app.features.watchprogress.WatchProgressRepository
import com.nuvio.app.features.viewingtime.FinishWithinChip
import com.nuvio.app.features.viewingtime.FinishTimeLabel
import com.nuvio.app.isDesktop
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import com.nuvio.app.core.ui.nuvioTooltip

@Composable
fun DownloadsScreen(
    onBack: () -> Unit,
    onOpenDownload: (DownloadItem) -> Unit,
    onOpenDetails: ((DownloadItem) -> Unit)? = null,
    initialShowId: String? = null,
    onNavigateToShow: ((showId: String, title: String) -> Unit)? = null,
    onBackFromShow: (() -> Unit)? = null,
    showAutoDownloads: Boolean = isDesktop,
    /**
     * Opens the list of sources for the title of a download, so that another one can be picked.
     * Null where the screen cannot reach it: the action is then not offered.
     */
    onChooseAnotherSource: ((DownloadItem) -> Unit)? = null,
    openDownloadsFolder: () -> Boolean = DownloadsPlatformDownloader::openDownloadsDirectory,
    /** Takes the user to where titles are found, from the empty state. Null where the screen cannot: the action is not offered. */
    onBrowse: (() -> Unit)? = null,
    /** Whether the empty state mentions downloading whole seasons and auto-download. Only where those exist. */
    showSeasonHint: Boolean = showAutoDownloads,
    /** Records a removal request before touching the file. A failed save leaves the download in place. */
    rememberDeletion: suspend (DownloadItem) -> Unit = AutoDownloads::rememberUserDeletion,
    /** Opens the page of a show, from its auto-download rule. Null where the screen cannot: the action is not offered. */
    onOpenShowDetails: ((type: String, id: String, title: String) -> Unit)? = null,
    /** Links from an episode download to its page, season and show. Null where they are not offered. */
    episodeLinks: DownloadEpisodeLinks? = null,
) {
    DownloadsScreenContent(
        onBack = onBack,
        onOpenDownload = onOpenDownload,
        onOpenDetails = onOpenDetails,
        initialShowId = initialShowId,
        onNavigateToShow = onNavigateToShow,
        onBackFromShow = onBackFromShow,
        showAutoDownloads = showAutoDownloads,
        onChooseAnotherSource = onChooseAnotherSource,
        openDownloadsFolder = openDownloadsFolder,
        onBrowse = onBrowse,
        showSeasonHint = showSeasonHint,
        rememberDeletion = rememberDeletion,
        onOpenShowDetails = onOpenShowDetails,
        episodeLinks = episodeLinks,
        rechecks = DownloadRechecks.app,
        sourceSearches = SourceReplacements.progress,
        libraryViewStore = LibraryViewStore(DownloadsLibraryViewStorage::load, DownloadsLibraryViewStorage::save),
    )
}

/** Reads and keeps the name of the chosen [DownloadsLibraryView]. */
internal class LibraryViewStore(val load: () -> String?, val save: (String) -> Unit)

@Composable
internal fun DownloadsScreenContent(
    onBack: () -> Unit,
    onOpenDownload: (DownloadItem) -> Unit,
    onOpenDetails: ((DownloadItem) -> Unit)? = null,
    initialShowId: String? = null,
    onNavigateToShow: ((showId: String, title: String) -> Unit)? = null,
    onBackFromShow: (() -> Unit)? = null,
    showAutoDownloads: Boolean = isDesktop,
    /**
     * Opens the list of sources for the title of a download, so that another one can be picked.
     * Null where the screen cannot reach it: the action is then not offered.
     */
    onChooseAnotherSource: ((DownloadItem) -> Unit)? = null,
    openDownloadsFolder: () -> Boolean = DownloadsPlatformDownloader::openDownloadsDirectory,
    /** Takes the user to where titles are found, from the empty state. Null where the screen cannot: the action is not offered. */
    onBrowse: (() -> Unit)? = null,
    /** Whether the empty state mentions downloading whole seasons and auto-download. Only where those exist. */
    showSeasonHint: Boolean = showAutoDownloads,
    /** Records a removal request before touching the file. A failed save leaves the download in place. */
    rememberDeletion: suspend (DownloadItem) -> Unit = AutoDownloads::rememberUserDeletion,
    onOpenShowDetails: ((type: String, id: String, title: String) -> Unit)? = null,
    episodeLinks: DownloadEpisodeLinks? = null,
    /** Where the episodes that are about to be deleted after watching come from. Null where there is no auto-download. */
    autoDownloads: AutoDownloadController? = if (showAutoDownloads) AutoDownloads else null,
    surpriseMe: SurpriseMeController? = if (showAutoDownloads) SurpriseMe else null,
    /** Where downloads live. Where there are no locations the move actions and location notes are not shown. */
    folders: DownloadFolderController = DownloadFolders.controller,
    /** Looks again at finished downloads for a placeholder in place of the video. Null where that is not offered. */
    rechecks: DownloadRechecks? = null,
    /** Whether downloads wait because the connection is limited. */
    connectionHold: ConnectionHold = LimitedConnections.hold,
    /** Overrides the library custom poster pattern. Null reads from CustomPosterUrlRepository. */
    posterPatternOverride: String? = null,
    /** Whether downloads are slowed down to leave the connection to other apps. */
    politeState: kotlinx.coroutines.flow.StateFlow<PoliteState> = PoliteDownloadsHost.state,
    /**
     * The app's own searches for another source, by title. Null where the app does not look for another
     * source by itself: a bad source then offers only the user's own choices.
     */
    sourceSearches: kotlinx.coroutines.flow.StateFlow<Map<String, SourceSearchProgress>>? = null,
    runtimeMinutes: (DownloadItem) -> Int? = ::runtimeMinutesOfDownload,
    tripDeps: TripReadyDeps = TripReadyDeps(),
    finishDurations: suspend (List<DownloadItem>) -> Map<String, Long?> = { loadFinishDownloadDurations(it) },
    nowEpochMs: () -> Long = { DownloadsClock.nowEpochMs() },
    /** Where the Covers or List choice is kept between launches. Null keeps it only while the screen is open. */
    libraryViewStore: LibraryViewStore? = null,
    /** The "Keep free space on drive" floor and the free space it measured, so held rows can name it. */
    freeSpaceHold: FreeSpaceHold = DownloadsRepository.freeSpaceHold,
) {
    val uiState by remember {
        DownloadsRepository.ensureLoadedForDisplay()
        DownloadsRepository.uiState.map { it.withoutProgress() }.distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = DownloadsRepository.uiState.value.withoutProgress())
    val watchProgressState by remember {
        WatchProgressRepository.ensureLoaded()
        WatchProgressRepository.uiState
    }.collectAsStateWithLifecycle()
    val watchedState by remember {
        WatchedRepository.ensureLoaded()
        WatchedRepository.uiState
    }.collectAsStateWithLifecycle()
    val watchStatusOf = remember(watchProgressState, watchedState) {
        { item: DownloadItem -> item.watchStatus(watchProgressState) }
    }
    var finishMinutes by rememberSaveable { mutableStateOf<Int?>(null) }
    // How the library is laid out, kept the way the "Finish within" choice beside it is.
    var libraryViewName by rememberSaveable {
        mutableStateOf(
            libraryViewStore?.load()?.takeIf { stored -> DownloadsLibraryView.entries.any { it.name == stored } }
                ?: DownloadsLibraryView.Covers.name,
        )
    }
    val chooseLibraryView: (DownloadsLibraryView) -> Unit = { view ->
        libraryViewName = view.name
        libraryViewStore?.save(view.name)
    }
    var screenSize by remember { mutableStateOf(IntSize.Zero) }
    val coverColumnsNow = downloadsCoverColumns(screenSize)
    val finishEnabled = finishMinutes != null
    val completedForTime = uiState.completedItems
    // The lengths read so far stay on screen while a changed list is read again, so a download
    // finishing or being removed does not flash every other row to an unknown length.
    var localDurations by remember { mutableStateOf<Map<String, Long?>>(emptyMap()) }
    LaunchedEffect(completedForTime, finishEnabled, finishDurations) {
        localDurations = if (finishEnabled) finishDurations(completedForTime) else emptyMap()
    }
    val remainingById = remember(completedForTime, watchProgressState, localDurations, finishEnabled) {
        if (!finishEnabled) emptyMap() else completedForTime.associate { item ->
            item.id to remainingDownloadTimeMs(item, watchProgressState, localDurations[item.id], cachedFinishRuntimeMinutes(item))
        }
    }
    val checkScope = rememberCoroutineScope()
    val checkClearText = stringResource(Res.string.downloads_check_all_clear)
    val checkNothingText = stringResource(Res.string.downloads_check_all_nothing)
    val checkFoundText = { count: Int -> runBlocking { getString(Res.string.downloads_check_all_found, count) } }
    // The downloads that are due are looked at as soon as the screen is opened, the ones on it first.
    LaunchedEffect(rechecks) {
        rechecks?.checkOnScreen(DownloadsRepository.uiState.value.items)
    }
    val checkAgain: ((DownloadItem) -> Unit)? = remember(rechecks, checkScope) {
        rechecks?.let { checks -> { item: DownloadItem -> checkScope.launch { checks.checkAgain(item) }; Unit } }
    }
    LaunchedEffect(uiState.completedItems.size) {
        DownloadsRepository.markCompletedSeen()
    }
    val network by NetworkStatusRepository.uiState.collectAsStateWithLifecycle()
    val scheduledRemovals by (autoDownloads?.removals ?: NoScheduledRemovals).collectAsStateWithLifecycle()
    val recentlyDeleted by (autoDownloads?.recentlyDeleted ?: NoRecentlyDeleted).collectAsStateWithLifecycle()
    val keptDownloadIds by (autoDownloads?.keptDownloadIds ?: NoKeptDownloads).collectAsStateWithLifecycle()
    val keptShowKeys by (autoDownloads?.keptShowKeys ?: NoKeptShows).collectAsStateWithLifecycle()
    val removalByDownload = remember(scheduledRemovals) { scheduledRemovals.associateBy { it.downloadId } }
    val activeProfileId = ProfileRepository.activeProfileId
    val anyDownloading = uiState.items.any { it.status == DownloadStatus.Downloading }
    val needsClock = anyDownloading || removalByDownload.isNotEmpty()
    // Read again every few seconds while something downloads, so a transfer that went silent shows it,
    // and while a deletion is waiting, so the hours left stay right.
    val now = produceState(initialValue = nowEpochMs(), needsClock) {
        value = nowEpochMs()
        while (needsClock) {
            delay(StatusRefreshMs)
            value = nowEpochMs()
        }
    }
    val folderState by folders.state.collectAsStateWithLifecycle()
    val storageLimitGb by (autoDownloads?.storageLimitGb ?: NoStorageLimit).collectAsStateWithLifecycle()
    val totalStorageLimitGb by (autoDownloads?.totalStorageLimitGb ?: NoStorageLimit).collectAsStateWithLifecycle()
    val makeRoomOn by (autoDownloads?.makeRoomAutomatically ?: NoMakeRoomOn).collectAsStateWithLifecycle()
    val makeRoomBlocked by (autoDownloads?.makeRoomBlocked ?: NoMakeRoomBlocked).collectAsStateWithLifecycle()
    var selecting by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }
    var moveRequest by remember { mutableStateOf<MoveRequest?>(null) }
    var chooseLocationFor by remember { mutableStateOf<DownloadItem?>(null) }
    // A file the user picked for a download without one, waiting for the user to confirm it.
    var locatePick by remember { mutableStateOf<Pair<DownloadItem, String>?>(null) }
    val locateScope = rememberCoroutineScope()
    var scanningDisk by remember { mutableStateOf(false) }
    val canScanDisk = folders.supported || DownloadsRepository.canScanDisk()
    // Looking at the volumes can take a while on a drive that is failing, so never on this thread.
    DisposableEffect(folders) {
        if (folders.supported) folders.setUsageWatched(true)
        onDispose { if (folders.supported) folders.setUsageWatched(false) }
    }
    LaunchedEffect(folders) { if (folders.supported) withContext(Dispatchers.Default) { folders.refresh() } }
    val extras = remember(folders, folderState, selecting, selectedIds) {
        if (folders.supported) {
            RowExtras(
                folderState = folderState,
                locationIdOf = folders::locationIdOf,
                selecting = selecting,
                selected = selectedIds,
                onToggleSelected = { ids ->
                    selectedIds = if (ids.all { it in selectedIds }) selectedIds - ids else selectedIds + ids
                },
                onMove = { ids -> moveRequest = MoveRequest.MoveItems(ids) },
                onChooseLocation = { chooseLocationFor = it },
                onLocateFile = { item ->
                    locateScope.launch {
                        val picked = withContext(Dispatchers.Default) { folders.pickFile() }
                        if (picked != null) locatePick = item to picked
                    }
                },
            )
        } else {
            null
        }
    }
    val holdState by connectionHold.state.collectAsStateWithLifecycle()
    val floorState by freeSpaceHold.state.collectAsStateWithLifecycle()
    // The floor is kept per profile; one read for another profile says nothing about this list.
    val floorGbNow = floorState.floorGb?.takeIf { it > 0 && (floorState.profileId == null || floorState.profileId == activeProfileId) }
    val polite by politeState.collectAsStateWithLifecycle()
    val searches = sourceSearches?.collectAsStateWithLifecycle()?.value
    val onKeep = remember(autoDownloads, activeProfileId) {
        autoDownloads?.let { controller -> { id: String -> controller.keepDownload(activeProfileId, id) } }
    }
    val onUndoKeep = remember(autoDownloads, activeProfileId) {
        autoDownloads?.let { controller -> { id: String -> controller.undoKeepDownload(activeProfileId, id) } }
    }
    val onSetShowKept = remember(autoDownloads, activeProfileId) {
        autoDownloads?.let { controller ->
            { showKey: String, kept: Boolean -> controller.setShowKept(activeProfileId, showKey, kept) }
        }
    }
    val clock = remember(
        now,
        runtimeMinutes,
        network.hasInternet,
        extras,
        holdState.reason,
        removalByDownload,
        keptDownloadIds,
        keptShowKeys,
        onKeep,
        onUndoKeep,
        onSetShowKept,
        searches,
        activeProfileId,
        finishEnabled,
        remainingById,
        floorGbNow,
    ) {
        RowClock(
            nowEpochMs = now,
            runtimeMinutes = runtimeMinutes,
            offline = !network.hasInternet,
            extras = extras,
            limitedBy = holdState.reason,
            removals = removalByDownload,
            keptDownloadIds = keptDownloadIds,
            keptShowKeys = keptShowKeys,
            onKeep = onKeep,
            onUndoKeep = onUndoKeep,
            onSetShowKept = onSetShowKept,
            searches = searches,
            profileId = activeProfileId,
            finishEnabled = finishEnabled,
            remainingById = remainingById,
            freeSpaceFloorGb = floorGbNow,
        )
    }
    // What the list builder needs is read here, in composition, once. A list builder that reads state
    // itself is run again whenever that state changes, also in the middle of a layout pass, which the
    // lazy list does not survive (an item count that changes between two lookups of one pass).
    val folderStateNow = folderState
    // A floor hold does not depend on the clock, so the time is read plainly here and not as state.
    val floorNoticeNow = remember(uiState.activeItems, clock, floorState) {
        freeSpaceFloorNotice(
            states = uiState.activeItems.map { it to rowStatusAndState(it, clock, nowEpochMs(), queued = false).second },
            locationIdOf = { item -> clock.extras?.locationIdOf?.invoke(item) ?: item.locationId },
            floor = floorState,
        )
    }
    val storageLimitNow = storageLimitGb
    val totalStorageLimitNow = totalStorageLimitGb
    val selectingNow = selecting
    val selectedNow = selectedIds
    // Downloads are selected in the list, so the list is shown while selecting and the chosen layout after it.
    val libraryViewNow = if (selectingNow) {
        DownloadsLibraryView.List
    } else {
        DownloadsLibraryView.entries.firstOrNull { it.name == libraryViewName } ?: DownloadsLibraryView.Covers
    }

    // The last run of each season, movie set and movie downloaded in one go, kept until dismissed.
    val batchRunProfileId = ProfileRepository.activeProfileId
    val batchRunRevision by BatchRunSummaries.revision.collectAsStateWithLifecycle()
    val batchRuns = remember(batchRunProfileId, batchRunRevision) { BatchRunSummaries.load(batchRunProfileId) }

    // The speed limit, when one is set, so it is not a surprise why downloads are slow.
    val speedLimitBytes by remember {
        DownloadBandwidth.applyStoredLimit()
        DownloadBandwidth.userCapBytesPerSecond
    }.collectAsStateWithLifecycle()
    val openSettingsPage = LocalOpenSettingsPage.current
    val openDownloadSettings = openSettingsPage?.let { open ->
        {
            SettingsSectionFocus.request(SettingsSectionFocus.PlaybackDownloads)
            open(SettingsPage.Playback)
        }
    }

    // The part of the screen that is shown. Nothing is stored until there is something to decide by,
    // and from then on only the user changes it: a part that empties stays on screen.
    var sectionName by rememberSaveable { mutableStateOf<String?>(null) }
    val defaultSection = if (uiState.activeItems.isNotEmpty() || batchRuns.isNotEmpty()) {
        DownloadsSection.Downloading
    } else {
        DownloadsSection.Library
    }
    val hasSomethingToShow = uiState.items.isNotEmpty() || batchRuns.isNotEmpty()
    LaunchedEffect(hasSomethingToShow) {
        if (hasSomethingToShow && sectionName == null) sectionName = defaultSection.name
    }
    val storageCardShown = extras != null && storageLimitsShown(
        state = folderStateNow,
        autoLimitGb = storageLimitNow,
        canChangeAutoLimit = autoDownloads != null,
        totalLimitGb = totalStorageLimitNow,
        canChangeTotalLimit = autoDownloads != null,
    )
    val sections = remember(showAutoDownloads, storageCardShown) {
        buildList {
            add(DownloadsSection.Downloading)
            add(DownloadsSection.Library)
            if (showAutoDownloads || storageCardShown) add(DownloadsSection.AutoDownload)
            if (showAutoDownloads) add(DownloadsSection.RecentlyDeleted)
        }
    }
    // Only finished downloads can be selected, and those are in the library.
    val sectionNow = if (selectingNow) {
        DownloadsSection.Library
    } else {
        sectionName?.let { name -> sections.firstOrNull { it.name == name } } ?: defaultSection
    }
    val recentlyDeletedCount = remember(recentlyDeleted) { recentlyDeletedShown(recentlyDeleted, nowEpochMs()).size }
    val sectionCounts = remember(uiState, recentlyDeletedCount) {
        mapOf(
            DownloadsSection.Downloading to uiState.activeItems.size,
            DownloadsSection.Library to uiState.completedItems.size,
            DownloadsSection.RecentlyDeleted to recentlyDeletedCount,
        )
    }
    var menuOpen by remember { mutableStateOf(false) }

    var selectedShowId by rememberSaveable(initialShowId) { mutableStateOf(initialShowId) }
    var showingTripReady by rememberSaveable { mutableStateOf(false) }
    var showingWatchedCleanup by rememberSaveable { mutableStateOf(false) }
    var downloadPendingDeletionId by rememberSaveable { mutableStateOf<String?>(null) }
    val openDownloadsDirectoryFailedText = stringResource(Res.string.downloads_open_directory_failed)
    val deleteScope = rememberCoroutineScope()

    val tripReadyActive = showingTripReady && selectedShowId == null
    val tripController = if (showingTripReady) {
        val liveUiState by DownloadsRepository.uiState.collectAsStateWithLifecycle()
        rememberTripReadyController(
            active = tripReadyActive,
            uiState = liveUiState,
            folderState = folderStateNow,
            locationIdOf = if (folders.supported) folders::locationIdOf else { item -> item.locationId.orEmpty() },
            addressRequired = folders.supported,
            holdState = holdState,
            offline = !network.hasInternet,
            canFetchCompanions = network.isOnline,
            nowEpochMs = now.value,
            rechecks = rechecks,
            tripDeps = tripDeps,
        )
    } else {
        null
    }

    val allEpisodes = remember(uiState.items) {
        uiState.items
            .filter { it.isEpisode }
            .sortedForSeriesDownloads()
    }

    val selectedShowTitle = remember(selectedShowId, allEpisodes) {
        selectedShowId?.let { showId ->
            allEpisodes.firstOrNull { it.parentMetaId == showId }?.title
        }
    }

    PlatformBackHandler(enabled = selectedShowId != null && onBackFromShow == null) {
        selectedShowId = null
    }

    val deleteDownload: (String) -> Unit = remember { { downloadPendingDeletionId = it } }
    val openShowPage: ((DownloadItem) -> Unit)? = remember(onOpenShowDetails) {
        onOpenShowDetails?.let { open -> { item: DownloadItem -> open(item.parentMetaType, item.parentMetaId, item.title) } }
    }
    val openShow: (String, String) -> Unit = remember(onNavigateToShow) {
        { showId, title -> onNavigateToShow?.invoke(showId, title) ?: run { selectedShowId = showId } }
    }
    val completedRoot = remember(uiState.completedItems) { CompletedGroups(uiState.completedItems) }
    val completedFits = remember(completedRoot, finishMinutes, remainingById, watchStatusOf) {
        completedRoot.matching(finishMinutes, remainingById, watchStatusOf, unknown = false)
    }
    val completedUnknown = remember(completedRoot, finishMinutes, remainingById, watchStatusOf) {
        if (finishEnabled) completedRoot.matching(finishMinutes, remainingById, watchStatusOf, unknown = true) else null
    }
    val canCleanUpWatched = autoDownloads?.supportsWatchedCleanup == true
    val nonCleanableWatchedIds by produceState(
        initialValue = emptySet<String>(),
        canCleanUpWatched,
        uiState.items,
        folderStateNow,
    ) {
        value = if (!canCleanUpWatched) {
            emptySet()
        } else {
            withContext(Dispatchers.IO) {
                DownloadsRepository.nonExclusivelyCleanableWatchedIds(uiState.items)
            }
        }
    }
    val cleanableWatched = remember(
        canCleanUpWatched,
        uiState.items,
        watchStatusOf,
        keptDownloadIds,
        keptShowKeys,
        folderStateNow,
        nonCleanableWatchedIds,
    ) {
        if (!canCleanUpWatched) {
            emptyList()
        } else {
            cleanableWatchedDownloads(
                items = uiState.items,
                watchStatusOf = watchStatusOf,
                keptDownloadIds = keptDownloadIds,
                keptShowKeys = keptShowKeys,
                movingIds = folderStateNow.movingIds,
                excludedIds = nonCleanableWatchedIds,
                isReachable = { item ->
                    if (!folders.supported) true
                    else folderStateNow.location(folders.locationIdOf(item))?.availability == FolderAvailability.Available
                },
                isPlaying = AutoDownloads::isPlaying,
                isSameFile = ::sameNormalizedLocalPath,
            )
        }
    }
    val showGroups = remember(allEpisodes, selectedShowId) {
        allEpisodes.filter { it.parentMetaId == selectedShowId }
            .groupBy { it.seasonNumber ?: 0 }.toList()
            .sortedWith(compareBy<Pair<Int, List<DownloadItem>>> { if (it.first == 0) 0 else 1 }.thenBy { it.first })
    }

    val visibleShowGroups = remember(showGroups, finishMinutes, remainingById) {
        val limit = finishMinutes
        if (limit == null) showGroups else {
            val fitting = showGroups.map { (season, entries) -> season to entries.filter {
                // A finished download with an unsuitable file is not something to watch: it stays in
                // its season like an unfinished one and is never grouped as an unknown length.
                it.status != DownloadStatus.Completed || it.isPlaceholder ||
                    remainingById[it.id]?.let { time -> time <= limit * 60_000L } == true
            } }.filter { it.second.isNotEmpty() }
            val unknown = showGroups.map { (season, entries) -> season to entries.filter {
                it.status == DownloadStatus.Completed && !it.isPlaceholder && remainingById[it.id] == null
            } }.filter { it.second.isNotEmpty() }
            fitting + unknown
        }
    }

    NuvioScreen(modifier = Modifier.onSizeChanged { screenSize = it }) {
        stickyHeader {
            NuvioScreenHeader(
                title = when {
                    selectedShowId != null -> selectedShowTitle ?: stringResource(Res.string.downloads_show_downloads)
                    showingTripReady -> stringResource(Res.string.downloads_trip_ready_title)
                    else -> stringResource(Res.string.compose_settings_root_downloads_title)
                },
                onBack = {
                    when {
                        selectedShowId != null -> onBackFromShow?.invoke() ?: run { selectedShowId = null }
                        showingTripReady -> showingTripReady = false
                        else -> onBack()
                    }
                },
                actions = {
                    val headerColor = MaterialTheme.nuvio.colors.textPrimary
                    if (com.nuvio.app.isDesktop) {
                        val travelOn = holdState.travel.enabled
                        val travelStateText = stringResource(if (travelOn) Res.string.travel_mode_on else Res.string.travel_mode_off)
                        FilterChip(
                            modifier = Modifier
                                .testTag(DownloadsTravelModeTag)
                                .nuvioFocusBorder(RoundedCornerShape(8.dp))
                                .nuvioTooltip(stringResource(Res.string.travel_mode_description))
                                .semantics { stateDescription = travelStateText },
                            selected = travelOn,
                            onClick = { connectionHold.updateInBackground { setTravelEnabled(!state.value.travel.enabled) } },
                            // One label, so the control is as wide off as on; on is the filled look the sections use.
                            label = { Text(stringResource(Res.string.travel_mode_title)) },
                        )
                    }
                    if (!showingTripReady && extras != null && uiState.completedItems.isNotEmpty() && selecting) {
                        TextButton(
                            modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape),
                            onClick = {
                                selecting = false
                                selectedIds = emptySet()
                            },
                        ) {
                            Text(
                                text = stringResource(Res.string.downloads_select_done),
                                style = MaterialTheme.typography.labelLarge,
                                color = headerColor,
                            )
                        }
                    }
                    if (openDownloadSettings != null) {
                        val settingsText = stringResource(Res.string.downloads_open_settings)
                        IconButton(
                            onClick = openDownloadSettings,
                            modifier = Modifier.nuvioFocusBorder(CircleShape).nuvioTooltip(settingsText),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Settings,
                                contentDescription = settingsText,
                                tint = headerColor,
                            )
                        }
                    }
                    if (rechecks != null) {
                        val checkAllText = stringResource(Res.string.downloads_check_all)
                        IconButton(
                            modifier = Modifier.nuvioFocusBorder(CircleShape).nuvioTooltip(checkAllText),
                            onClick = {
                                checkScope.launch {
                                    val summary = rechecks.checkAll()
                                    NuvioToastController.show(
                                        when {
                                            summary.flagged > 0 -> checkFoundText(summary.flagged)
                                            summary.looked == 0 -> checkNothingText
                                            else -> checkClearText
                                        },
                                    )
                                }
                            },
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = checkAllText,
                                tint = headerColor,
                            )
                        }
                    }
                    IconButton(
                        modifier = Modifier.nuvioFocusBorder(CircleShape).nuvioTooltip(stringResource(Res.string.downloads_open_directory)),
                        onClick = {
                            if (!openDownloadsFolder()) {
                                NuvioToastController.show(openDownloadsDirectoryFailedText)
                            }
                        },
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Folder,
                            contentDescription = stringResource(Res.string.downloads_open_directory),
                            tint = headerColor,
                        )
                    }
                    val showFindOnDisk = selectedShowId == null && !showingTripReady && canScanDisk
                    val showTripReady = selectedShowId == null && !showingTripReady
                    val showCleanUpWatched =
                        canCleanUpWatched && selectedShowId == null && !showingTripReady && cleanableWatched.isNotEmpty()
                    val showSelect = !showingTripReady && extras != null && uiState.completedItems.isNotEmpty() && !selecting
                    // The open show's own menu carries the same toggle as its row in the list.
                    val openShowKey = if (selectedShowId != null) showGroups.firstOrNull()?.second?.firstOrNull()?.showKey else null
                    val showKeepShow = openShowKey != null && clock.onSetShowKept != null
                    if (showFindOnDisk || showTripReady || showCleanUpWatched || showSelect || showKeepShow) {
                        val moreActionsText = stringResource(Res.string.downloads_more_actions)
                        Box {
                            IconButton(
                                modifier = Modifier.testTag(DownloadsMenuTag).nuvioFocusBorder(CircleShape).nuvioTooltip(moreActionsText),
                                onClick = { menuOpen = true },
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.MoreVert,
                                    contentDescription = moreActionsText,
                                    tint = headerColor,
                                )
                            }
                            Menu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                                if (showFindOnDisk) {
                                    MenuItem(
                                        text = stringResource(
                                            if (scanningDisk) Res.string.downloads_find_on_disk_scanning else Res.string.downloads_find_on_disk,
                                        ),
                                        modifier = Modifier.semantics { role = Role.Button },
                                        enabled = !scanningDisk,
                                        onClick = {
                                            menuOpen = false
                                            scanningDisk = true
                                            checkScope.launch {
                                                try {
                                                    val controllerScanner = if (folders.supported) folders::scanDownloadsOnDisk else null
                                                    val summary = withContext(Dispatchers.IO) {
                                                        DownloadsRepository.findDownloadsOnDisk(controllerScanner)
                                                    }
                                                    if (folders.supported) {
                                                        withContext(Dispatchers.IO) { folders.refresh() }
                                                    }
                                                    NuvioToastController.show(scanSummaryToast(summary))
                                                } finally {
                                                    scanningDisk = false
                                                }
                                            }
                                        },
                                    )
                                }
                                if (showTripReady) {
                                    val tripReadyDescription = stringResource(Res.string.downloads_trip_ready_button_description)
                                    MenuItem(
                                        text = stringResource(Res.string.downloads_trip_ready_button),
                                        modifier = Modifier.semantics {
                                            role = Role.Button
                                            contentDescription = tripReadyDescription
                                        },
                                        onClick = {
                                            menuOpen = false
                                            selecting = false
                                            selectedIds = emptySet()
                                            showingTripReady = true
                                        },
                                    )
                                }
                                if (showCleanUpWatched) {
                                    MenuItem(
                                        text = stringResource(Res.string.downloads_cleanup_watched_button),
                                        modifier = Modifier.semantics { role = Role.Button },
                                        onClick = {
                                            menuOpen = false
                                            selecting = false
                                            selectedIds = emptySet()
                                            showingWatchedCleanup = true
                                        },
                                    )
                                }
                                if (showSelect) {
                                    MenuItem(
                                        text = stringResource(Res.string.downloads_select),
                                        modifier = Modifier.semantics { role = Role.Button },
                                        onClick = {
                                            menuOpen = false
                                            sectionName = DownloadsSection.Library.name
                                            selecting = true
                                            selectedIds = emptySet()
                                        },
                                    )
                                }
                                if (showKeepShow && openShowKey != null) {
                                    AlwaysKeepShowMenuItem(openShowKey, clock) { menuOpen = false }
                                }
                            }
                        }
                    }
                },
            )
        }

        val finishWithinItem: LazyListScope.(Boolean) -> Unit = { withLibraryView ->
            item(key = "finish-within") {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FinishWithinChip(finishMinutes, { finishMinutes = it })
                    if (withLibraryView) {
                        DownloadsLibraryViewSwitch(
                            view = libraryViewNow,
                            onSelect = chooseLibraryView,
                            enabled = !selectingNow,
                        )
                    }
                    if (finishEnabled) Text(stringResource(Res.string.finish_within_ready_only), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
        val selectionBarItem: LazyListScope.() -> Unit = {
            if (extras != null && selectingNow && selectedNow.isNotEmpty()) {
                item(key = "selection-bar") {
                    SelectionBar(count = selectedNow.size, onMove = { moveRequest = MoveRequest.MoveItems(selectedNow) })
                }
            }
        }

        if (tripController != null && selectedShowId == null) {
            selectionBarItem()
            tripReadyContent(
                state = tripController,
                onOpenShow = { showId, title ->
                    onNavigateToShow?.invoke(showId, title) ?: run { selectedShowId = showId }
                },
                onOpenDownload = onOpenDownload,
                onDownloadAnyway = connectionHold::downloadAnyway,
                onChooseAnotherSource = onChooseAnotherSource,
                onRecheckAll = rechecks?.let { checks ->
                    { checkScope.launch { tripController.runRecheckAll(checks) } }
                },
                onFetchMissingCompanions = tripController.runFetchCompanions?.let { action ->
                    { checkScope.launch { action() } }
                },
                onPauseDownload = tripDeps.pauseDownload,
                onResumeDownload = tripDeps.resumeDownload,
            )
        } else if (selectedShowId == null) {
            // Above the parts: what is true whichever part is shown.
            if (extras != null) {
                item(key = "storage-line") { DownloadStorageLine(folderStateNow, keepFreeGb = floorGbNow) }
            }
            holdState.holdReason?.takeUnless { it == LimitedConnectionReason.Travel }?.let { reason ->
                item(key = "connection-hold") {
                    ConnectionHoldLine(reason = reason, onDownloadAnyway = connectionHold::downloadAnyway)
                }
            }
            uiState.storeProblem?.let { problem ->
                item(key = "store-problem") {
                    StoreProblemBanner(
                        problem = problem,
                        onOpenDownloadsFolder = {
                            if (!openDownloadsFolder()) NuvioToastController.show(openDownloadsDirectoryFailedText)
                        },
                    )
                }
            }
            if (folderStateNow.unreachable.isNotEmpty()) {
                item(key = "location-banner") { LocationBanner(folderStateNow.unreachable) }
            }
            item(key = "section-tabs") {
                DownloadsSectionTabs(
                    sections = sections,
                    selected = sectionNow,
                    counts = sectionCounts,
                    onSelect = { section ->
                        sectionName = section.name
                        if (section != DownloadsSection.Library) {
                            selecting = false
                            selectedIds = emptySet()
                        }
                    },
                )
            }
            // Below the parts, so that what comes and goes moves the list and never the header or the parts.
            selectionBarItem()
            if (holdState.travel.enabled) {
                item(key = "travel-state") {
                    TravelModeStatusBanner(holdState.travel)
                }
            }
            when (sectionNow) {
                DownloadsSection.Downloading -> {
                    if (polite.yielding && (holdState.holdReason == null || holdState.holdReason == LimitedConnectionReason.Travel) && anyDownloading) {
                        item(key = "yielding") {
                            Text(
                                text = stringResource(Res.string.downloads_yielding_line),
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp)
                                    .semantics { liveRegion = LiveRegionMode.Polite },
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    floorNoticeNow?.let { notice ->
                        item(key = "free-space-floor") {
                            FreeSpaceFloorLine(notice = notice, onChange = openDownloadSettings)
                        }
                    }
                    speedLimitBytes?.let { limit ->
                        item(key = "speed-limit") {
                            SpeedLimitLine(
                                megabytesPerSecond = (limit / 1_000_000L).toInt().coerceAtLeast(1),
                                onChange = openDownloadSettings,
                            )
                        }
                    }
                    batchRunSummaries(
                        runs = batchRuns,
                        onChooseAnotherSource = onChooseAnotherSource,
                        onDismiss = { key -> BatchRunSummaries.dismiss(batchRunProfileId, key) },
                    )
                    downloadsActiveContent(
                        activeItems = uiState.activeItems,
                        goodCopies = completedFits.goodCopies,
                        clock = clock,
                        watchStatusOf = watchStatusOf,
                        onChooseAnotherSource = onChooseAnotherSource,
                        onOpenDetails = onOpenDetails,
                        onOpenDownload = onOpenDownload,
                        onDeleteDownload = deleteDownload,
                        episodeLinks = episodeLinks,
                        onCheckAgain = checkAgain,
                        posterPatternOverride = posterPatternOverride,
                    )
                    if (uiState.activeItems.isEmpty() && batchRuns.isEmpty()) {
                        item(key = "downloading-empty") {
                            SectionEmptyText(stringResource(Res.string.downloads_downloading_empty))
                        }
                    }
                }
                DownloadsSection.Library -> {
                    finishWithinItem(true)
                    downloadsLibraryContent(
                        uiState = uiState,
                        completed = completedFits,
                        unknown = completedUnknown,
                        coverColumns = coverColumnsNow.takeIf { libraryViewNow == DownloadsLibraryView.Covers },
                        onShowInList = { chooseLibraryView(DownloadsLibraryView.List) },
                        clock = clock,
                        watchStatusOf = watchStatusOf,
                        onChooseAnotherSource = onChooseAnotherSource,
                        onOpenDetails = onOpenDetails,
                        showSeasonHint = showSeasonHint,
                        onBrowse = onBrowse,
                        onOpenDownload = onOpenDownload,
                        onOpenShow = openShow,
                        onOpenShowPage = openShowPage,
                        onDeleteDownload = deleteDownload,
                        onCheckAgain = checkAgain,
                        posterPatternOverride = posterPatternOverride,
                    )
                }
                DownloadsSection.AutoDownload -> {
                    if (extras != null) {
                        item(key = "storage-summary") {
                            DownloadStorageSummary(
                                state = folderStateNow,
                                autoLimitGb = storageLimitNow,
                                onManageLocations = openDownloadSettings,
                                onChangeStorageLimit = autoDownloads?.let { controller ->
                                    { profile, limit -> controller.setStorageLimit(profile, limit) }
                                },
                                profileId = activeProfileId,
                                totalLimitGb = totalStorageLimitNow,
                                onChangeTotalStorageLimit = autoDownloads?.let { controller ->
                                    { profile, limit -> controller.setTotalStorageLimit(profile, limit) }
                                },
                                showHeadline = false,
                                // Only for this profile and while make room is on; an older answer may be stale.
                                makeRoomBlocked = makeRoomBlocked
                                    ?.takeIf { makeRoomOn && it.profileId == activeProfileId }
                                    ?.reason,
                            )
                        }
                    }
                    if (showAutoDownloads) {
                        item(key = "auto-rules") {
                            val goToShow = onOpenShowDetails?.let { open ->
                                { rule: AutoDownloadRule -> open(rule.parentMetaType, rule.parentMetaId, rule.title) }
                            }
                            if (autoDownloads != null) {
                                AutoDownloadSection(controller = autoDownloads, onGoToShow = goToShow, part = AutoDownloadSectionPart.Rules)
                            } else {
                                AutoDownloadSection(onGoToShow = goToShow, part = AutoDownloadSectionPart.Rules)
                            }
                        }
                        if (surpriseMe != null) {
                            item(key = "surprise-me") {
                                SurpriseMeSection(
                                    controller = surpriseMe,
                                    autoDownloads = autoDownloads ?: AutoDownloads,
                                    profileId = activeProfileId,
                                    onOpenDownload = onOpenDownload,
                                )
                            }
                        }
                    }
                }
                DownloadsSection.RecentlyDeleted -> {
                    item(key = "recently-deleted") {
                        if (autoDownloads != null) {
                            AutoDownloadSection(controller = autoDownloads, part = AutoDownloadSectionPart.RecentlyDeleted)
                        } else {
                            AutoDownloadSection(part = AutoDownloadSectionPart.RecentlyDeleted)
                        }
                    }
                }
            }
        } else {
            if (!showingTripReady) finishWithinItem(false)
            selectionBarItem()
            val goodCopies = completedRoot.goodCopies
            downloadsShowContent(
                showId = selectedShowId.orEmpty(),
                seasons = showGroups,
                visibleSeasons = visibleShowGroups,
                clock = clock,
                watchStatusOf = watchStatusOf,
                onChooseAnotherSource = onChooseAnotherSource,
                onOpenDownload = onOpenDownload,
                onOpenDetails = onOpenDetails,
                onDeleteDownload = deleteDownload,
                episodeLinks = episodeLinks,
                onCheckAgain = checkAgain,
                goodCopies = goodCopies,
            )
        }
    }

    val pendingDeletion = downloadPendingDeletionId?.let { id -> uiState.items.firstOrNull { it.id == id } }
    val deleteNotMovedText = stringResource(Res.string.downloads_delete_not_moved_toast)
    val deleteNotConnectedText = stringResource(Res.string.downloads_delete_not_connected_toast)
    val deleteMovingText = stringResource(Res.string.downloads_delete_moving_toast)
    moveRequest?.let { active ->
        DownloadMoveFlow(
            request = active,
            controller = folders,
            items = uiState.items,
            onFinished = {
                moveRequest = null
                selecting = false
                selectedIds = emptySet()
            },
        )
    }
    locatePick?.let { (item, path) ->
        val adopted = stringResource(Res.string.downloads_locate_adopted)
        val refused = stringResource(Res.string.downloads_locate_refused)
        PlatformModalBackHandler(onDismiss = { locatePick = null })
        AlertDialog(
            onDismissRequest = { locatePick = null },
            title = { Text(stringResource(Res.string.downloads_locate_confirm_title)) },
            text = { Text(stringResource(Res.string.downloads_locate_confirm_body, item.nameForLabels(), path)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        locatePick = null
                        locateScope.launch {
                            val ok = withContext(Dispatchers.Default) { folders.adoptFile(item, path) }
                            NuvioToastController.show(if (ok) adopted else refused)
                        }
                    },
                    modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape),
                ) { Text(stringResource(Res.string.downloads_locate_confirm)) }
            },
            dismissButton = {
                TextButton(
                    onClick = { locatePick = null },
                    modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape),
                ) { Text(stringResource(Res.string.action_cancel)) }
            },
        )
    }
    chooseLocationFor?.let { waiting ->
        DestinationDialog(
            locations = folderState.locations.filter { it.availability == FolderAvailability.Available },
            excludeIds = emptySet(),
            onPickLocation = { location ->
                chooseLocationFor = null
                DownloadsRepository.chooseLocationForWaiting(waiting.id, location.id)
            },
            onPickOther = null,
            onDismiss = { chooseLocationFor = null },
        )
    }
    if (showingWatchedCleanup && canCleanUpWatched && autoDownloads != null && cleanableWatched.isNotEmpty()) {
        WatchedCleanupDialog(
            candidates = cleanableWatched,
            nowEpochMs = now.value,
            usesSystemTrash = autoDownloads.usesUndoableSystemTrash,
            onConfirm = { chosenIds ->
                showingWatchedCleanup = false
                autoDownloads.cleanUpWatchedDownloads(activeProfileId, chosenIds)
            },
            onDismiss = { showingWatchedCleanup = false },
        )
    } else if (showingWatchedCleanup) {
        showingWatchedCleanup = false
    }
    if (pendingDeletion != null) {
        val hasFile = pendingDeletion.status == DownloadStatus.Completed
        val usesTrash = DownloadsRepository.usesSystemTrash
        NuvioStatusModal(
            title = stringResource(Res.string.downloads_delete_title, pendingDeletion.nameForLabels()),
            message = stringResource(
                when {
                    !hasFile -> Res.string.downloads_delete_message_partial
                    usesTrash -> Res.string.downloads_delete_message_trash
                    else -> Res.string.downloads_delete_message_held
                },
            ) + if (pendingDeletion.autoDownloadRuleKey != null) {
                " " + stringResource(Res.string.downloads_delete_auto_note)
            } else {
                ""
            },
            isVisible = true,
            destructive = true,
            confirmText = stringResource(
                when {
                    !hasFile -> Res.string.downloads_delete_confirm_partial
                    usesTrash -> Res.string.downloads_delete_confirm_trash
                    else -> Res.string.action_delete
                },
            ),
            dismissText = stringResource(Res.string.action_cancel),
            onConfirm = {
                downloadPendingDeletionId = null
                deleteScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        try {
                            rememberDeletion(pendingDeletion)
                            DownloadsRepository.deleteDownload(pendingDeletion.id)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Throwable) {
                            DownloadDeleteResult.NotMoved
                        }
                    }
                    when (result) {
                        // When the Trash is unavailable, keep the file and tell the user why.
                        DownloadDeleteResult.NotMoved -> NuvioToastController.show(deleteNotMovedText)
                        DownloadDeleteResult.NotReachable -> NuvioToastController.show(deleteNotConnectedText)
                        DownloadDeleteResult.Moving -> NuvioToastController.show(deleteMovingText)
                        DownloadDeleteResult.Removed, DownloadDeleteResult.Gone -> Unit
                    }
                }
            },
            onDismiss = { downloadPendingDeletionId = null },
        )
    }
}

private const val StatusRefreshMs = 5_000L

private val NoStorageLimit = kotlinx.coroutines.flow.MutableStateFlow<Int?>(null)
private val NoMakeRoomOn = kotlinx.coroutines.flow.MutableStateFlow(false)

private val NoScheduledRemovals = kotlinx.coroutines.flow.MutableStateFlow(emptyList<AutoDownloadRemoval>())

private val NoRecentlyDeleted = kotlinx.coroutines.flow.MutableStateFlow(emptyList<AutoDownloadDeleted>())

/** The parts of the Downloads screen. One of them is on screen at a time, chosen above the list. */
internal enum class DownloadsSection { Downloading, Library, AutoDownload, RecentlyDeleted }

/** The test tag of the control that shows a part of the Downloads screen: this and the name of the part. */
internal const val DownloadsSectionTagPrefix = "downloads-section-"

/** The test tag of the button that opens the menu of less used actions of the Downloads screen. */
internal const val DownloadsMenuTag = "downloads-menu"

/** The test tag of the Travel mode control of the Downloads screen. */
internal const val DownloadsTravelModeTag = "downloads-travel-mode"

private val DownloadsSection.title: StringResource
    get() = when (this) {
        DownloadsSection.Downloading -> Res.string.downloads_tab_downloading
        DownloadsSection.Library -> Res.string.downloads_tab_library
        DownloadsSection.AutoDownload -> Res.string.downloads_auto_section_title
        DownloadsSection.RecentlyDeleted -> Res.string.downloads_auto_recent_heading
    }

/** The parts of the screen as a row of chips, the shown one selected, each with how much is in it. */
@Composable
private fun DownloadsSectionTabs(
    sections: List<DownloadsSection>,
    selected: DownloadsSection,
    counts: Map<DownloadsSection, Int>,
    onSelect: (DownloadsSection) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 6.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        sections.forEach { section ->
            val name = stringResource(section.title)
            val count = counts[section] ?: 0
            Chip(
                label = if (count > 0) stringResource(Res.string.downloads_tab_with_count, name, count) else name,
                selected = section == selected,
                onClick = { onSelect(section) },
                modifier = Modifier.testTag(DownloadsSectionTagPrefix + section.name).semantics { role = Role.Tab },
            )
        }
    }
}

/** What a part of the screen says when there is nothing in it. */
@Composable
private fun SectionEmptyText(text: String) {
    Text(
        text = text,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 24.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The time and network state that the rows work out their status from. */
internal data class RowClock(
    val nowEpochMs: State<Long>,
    val runtimeMinutes: (DownloadItem) -> Int?,
    val offline: Boolean,
    val extras: RowExtras? = null,
    /** Why the connection is limited now, or null. */
    val limitedBy: LimitedConnectionReason? = null,
    val removals: Map<String, AutoDownloadRemoval> = emptyMap(),
    val keptDownloadIds: Set<String> = emptySet(),
    val onKeep: ((String) -> Unit)? = null,
    val onUndoKeep: ((String) -> Unit)? = null,
    /** Shows that are always kept, by [DownloadItem.showKey]. */
    val keptShowKeys: Set<String> = emptySet(),
    /** Turns "Always keep this show" on or off. Null where automatic removal is not available. */
    val onSetShowKept: ((showKey: String, kept: Boolean) -> Unit)? = null,
    /** The app's own searches for another source, by title. Null where the app does not search by itself. */
    val searches: Map<String, SourceSearchProgress>? = null,
    val profileId: Int,
    val finishEnabled: Boolean = false,
    val remainingById: Map<String, Long?> = emptyMap(),
    /** The "Keep free space on drive" floor of this profile in GB, or null when it is off. */
    val freeSpaceFloorGb: Int? = null,
)

/** What the rows need to know about locations, selection and moving. Null where there are no locations. */
internal class RowExtras(
    val folderState: DownloadFolderState,
    val locationIdOf: (DownloadItem) -> String,
    val selecting: Boolean,
    val selected: Set<String>,
    val onToggleSelected: (Set<String>) -> Unit,
    val onMove: (Set<String>) -> Unit,
    val onChooseLocation: (DownloadItem) -> Unit,
    val onLocateFile: (DownloadItem) -> Unit = {},
)

@Composable
private fun SelectionBar(count: Int, onMove: () -> Unit) {
    val moveDescription = stringResource(Res.string.downloads_move_selected_description, count)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(Res.string.downloads_select_count, count),
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.labelLarge,
        )
        TextButton(onClick = onMove, modifier = Modifier.semantics { contentDescription = moveDescription }.nuvioFocusBorder(ButtonDefaults.textShape)) {
            Text(stringResource(Res.string.downloads_move_selected), style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** Tells which locations cannot be reached, and that what is in them is kept. */
@Composable
private fun LocationBanner(unreachable: List<DownloadLocationInfo>) {
    val names = unreachable.joinToString(", ") { it.name }
    val title = stringResource(Res.string.downloads_location_banner_title)
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp).semantics(mergeDescendants = true) {
                liveRegion = LiveRegionMode.Polite
            },
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(Res.string.downloads_location_banner_message, names),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
        }
    }
}

internal class CompletedGroups(
    val movies: List<DownloadItem>,
    val shows: List<Pair<DownloadItem, List<DownloadItem>>>,
    val goodCopies: Set<String>,
    val nextByShow: Map<String, DownloadItem> = emptyMap(),
) {
    constructor(items: List<DownloadItem>) : this(
        movies = items.filterNot(DownloadItem::isEpisode),
        shows = items.filter(DownloadItem::isEpisode).groupBy { it.parentMetaId }
            .mapNotNull { (_, episodes) -> episodes.firstOrNull()?.let { it to episodes } }
            .sortedBy { (item, _) -> item.title.lowercase() },
        goodCopies = items.mapTo(mutableSetOf()) { it.logicalContentKey },
    )

    fun matching(
        minutes: Int?,
        remaining: Map<String, Long?>,
        watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
        unknown: Boolean,
    ): CompletedGroups {
        if (minutes == null) return this
        val next = shows.mapNotNull { (cover, episodes) ->
            nextDownloadToWatch(episodes) { watchStatusOf(it).isWatched }?.let { cover.parentMetaId to it }
        }.toMap()
        fun keep(item: DownloadItem): Boolean {
            val time = remaining[item.id]
            return if (unknown) time == null else time != null && time <= minutes * 60_000L
        }
        return CompletedGroups(
            movies.filter(::keep),
            shows.filter { (cover, _) -> next[cover.parentMetaId]?.let(::keep) == true },
            goodCopies,
            next,
        )
    }
}

/** What is not downloaded yet: running, paused, waiting and failed, with what can be done to all of them. */
private fun LazyListScope.downloadsActiveContent(
    activeItems: List<DownloadItem>,
    goodCopies: Set<String>,
    clock: RowClock,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
    onOpenDetails: ((DownloadItem) -> Unit)?,
    onOpenDownload: (DownloadItem) -> Unit,
    onDeleteDownload: (String) -> Unit,
    episodeLinks: DownloadEpisodeLinks?,
    onCheckAgain: ((DownloadItem) -> Unit)?,
    posterPatternOverride: String? = null,
) {
    // What is still on its way comes first under its own heading; what failed is a group of its own.
    val running = activeItems.filter { it.status != DownloadStatus.Failed }
    val failed = activeItems.filter { it.status == DownloadStatus.Failed }
    val row: @Composable (DownloadItem) -> Unit = { item ->
        DownloadRowEntry(
            item = item,
            clock = clock,
            watchStatus = watchStatusOf(item),
            onChooseAnotherSource = onChooseAnotherSource,
            onOpenDetails = onOpenDetails,
            onOpenDownload = onOpenDownload,
            onDeleteDownload = onDeleteDownload,
            episodeLinks = episodeLinks,
            onCheckAgain = onCheckAgain,
            newCopyReady = item.hasBadSource && item.logicalContentKey in goodCopies,
            posterPatternOverride = posterPatternOverride,
        )
    }
    if (running.isNotEmpty()) {
        item(key = "active-heading") {
            // The group's action names how many rows it takes, and takes exactly the rows whose own button
            // is the same action: never one that waits for a rule, never one that is checking.
            val now = clock.nowEpochMs.value
            val queuedIds by DownloadTorrentStatsStore.queued.collectAsState()
            val states = running.map { it to rowStatusAndState(it, clock, now, it.id in queuedIds).second }
            val toPause = states.filter { it.second.takenByPauseAll() }.map { it.first.id }
            val toResume = states.filter { it.second.takenByResumeAll() }.map { it.first.id }
            SectionTitle(
                title = stringResource(Res.string.downloads_section_active),
                actionText = when {
                    running.size < 2 -> null
                    toPause.isNotEmpty() -> pluralStringResource(Res.plurals.downloads_pause_count, toPause.size, toPause.size)
                    toResume.isNotEmpty() -> stringResource(Res.string.downloads_resume_paused_count, toResume.size)
                    else -> null
                },
                onAction = {
                    if (toPause.isNotEmpty()) {
                        DownloadsRepository.pauseDownloads(toPause)
                    } else {
                        DownloadsRepository.resumeDownloads(toResume)
                    }
                },
            )
        }
        items(items = running, key = { it.id }) { item -> row(item) }
    }
    if (failed.isNotEmpty()) {
        item(key = "failed-actions") {
            FailedActions(
                failedCount = failed.size,
                retryableCount = failed.count { !it.needsAnotherSource },
            )
        }
        items(items = failed, key = { it.id }) { item -> row(item) }
    }
}

/** What is downloaded, by movie and by show, and the files in the download folders that no download owns. */
private fun LazyListScope.downloadsLibraryContent(
    uiState: DownloadsUiState,
    completed: CompletedGroups,
    unknown: CompletedGroups?,
    clock: RowClock,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
    onOpenDetails: ((DownloadItem) -> Unit)?,
    showSeasonHint: Boolean,
    onBrowse: (() -> Unit)?,
    onOpenDownload: (DownloadItem) -> Unit,
    onOpenShow: (showId: String, title: String) -> Unit,
    onDeleteDownload: (String) -> Unit,
    onCheckAgain: ((DownloadItem) -> Unit)?,
    posterPatternOverride: String? = null,
    /** How many covers go side by side, or null where the downloads are shown as the rows of a list. */
    coverColumns: Int? = null,
    onShowInList: () -> Unit = {},
    /** Opens the details page of the show of an episode. Null where the screen cannot: the menus do not offer it. */
    onOpenShowPage: ((DownloadItem) -> Unit)? = null,
) {
    val groups = listOfNotNull(completed, unknown)
    groups.forEachIndexed { index, group ->
        if (coverColumns != null) {
            downloadsLibraryCovers(
                completed = group, columns = coverColumns, clock = clock, watchStatusOf = watchStatusOf,
                onOpenDetails = onOpenDetails,
                onOpenDownload = onOpenDownload, onOpenShow = onOpenShow, onDeleteDownload = onDeleteDownload,
                onCheckAgain = onCheckAgain, onShowInList = onShowInList, onOpenShowPage = onOpenShowPage,
                posterPatternOverride = posterPatternOverride, suffix = index.toString(),
            )
        } else {
            completedDownloadsContent(
                completed = group, clock = clock, watchStatusOf = watchStatusOf,
                onChooseAnotherSource = onChooseAnotherSource, onOpenDetails = onOpenDetails,
                onOpenDownload = onOpenDownload, onOpenShow = onOpenShow, onDeleteDownload = onDeleteDownload,
                onCheckAgain = onCheckAgain, posterPatternOverride = posterPatternOverride,
                suffix = index.toString(), onOpenShowPage = onOpenShowPage,
            )
        }
    }
    if (clock.finishEnabled && groups.all { it.movies.isEmpty() && it.shows.isEmpty() }) {
        item(key = "finish-empty") {
            Text(stringResource(Res.string.finish_within_empty), modifier = Modifier.padding(14.dp))
        }
    }

    if (uiState.unrecognisedFiles.isNotEmpty()) {
        item(key = "unrecognised-header") {
            SectionTitle(stringResource(Res.string.downloads_section_unrecognised))
        }
        item(key = "unrecognised-note") {
            Text(
                text = stringResource(Res.string.downloads_unrecognised_note),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        items(
            items = uiState.unrecognisedFiles,
            key = { "unrecognised:${it.localFileUri}" },
        ) { file ->
            val locationInfo = clock.extras?.folderState?.location(file.locationId)
            val showLocation = clock.extras?.folderState?.hasSeveralLocations == true ||
                (locationInfo != null && !locationInfo.isAppFolder) ||
                (!file.locationId.isNullOrBlank() && file.locationId != "app")
            UnrecognisedFileRow(file = file, showLocation = showLocation)
        }
    }

    // A list that could not be read is not an empty one: the banner says so instead.
    if (uiState.items.isEmpty() && uiState.unrecognisedFiles.isEmpty() && uiState.storeProblem == null) {
        item {
            EmptyDownloads(showSeasonHint = showSeasonHint, onBrowse = onBrowse)
        }
    } else if (uiState.items.isNotEmpty() && uiState.completedItems.isEmpty() && uiState.unrecognisedFiles.isEmpty() && !clock.finishEnabled) {
        item(key = "library-empty") {
            SectionEmptyText(stringResource(Res.string.downloads_library_empty))
        }
    }
}

private fun LazyListScope.completedDownloadsContent(
    completed: CompletedGroups,
    clock: RowClock,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
    onOpenDetails: ((DownloadItem) -> Unit)?,
    onOpenDownload: (DownloadItem) -> Unit,
    onOpenShow: (String, String) -> Unit,
    onDeleteDownload: (String) -> Unit,
    onCheckAgain: ((DownloadItem) -> Unit)?,
    posterPatternOverride: String?,
    suffix: String,
    onOpenShowPage: ((DownloadItem) -> Unit)? = null,
) {
    val completedMovies = completed.movies
    val completedShows = completed.shows
    if (completedMovies.isNotEmpty()) {
        item(key = "movies-heading$suffix") {
            SectionTitle(stringResource(Res.string.downloads_section_movies))
        }
        items(
            items = completedMovies,
            key = { it.id },
        ) { item ->
            DownloadRowEntry(
                item = item,
                clock = clock,
                watchStatus = watchStatusOf(item),
                onChooseAnotherSource = onChooseAnotherSource,
                onOpenDetails = onOpenDetails,
                onOpenDownload = onOpenDownload,
                onDeleteDownload = onDeleteDownload,
                onCheckAgain = onCheckAgain,
                posterPatternOverride = posterPatternOverride,
            )
        }
    }

    if (completedShows.isNotEmpty()) {
        item(key = "shows-heading$suffix") {
            SectionTitle(stringResource(Res.string.downloads_section_shows))
        }
        items(
            items = completedShows,
            key = { (item, _) -> item.parentMetaId },
        ) { (item, episodes) ->
            val extras = clock.extras
            val episodeIds = episodes.map { it.id }.toSet()
            val showSelected = extras != null && episodeIds.all { it in extras.selected }
            val selectShowDescription = stringResource(Res.string.downloads_select_show_description, item.title)
            val moveShowDescription = stringResource(Res.string.downloads_move_show_description, item.title)
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp)
                    .nuvioFocusBorder(MaterialTheme.shapes.medium)
                    .then(
                        if (extras != null && extras.selecting) {
                            Modifier
                                .toggleable(value = showSelected, role = Role.Checkbox) { extras.onToggleSelected(episodeIds) }
                                .semantics { contentDescription = selectShowDescription }
                        } else {
                            Modifier.clickable(role = Role.Button) { onOpenShow(item.parentMetaId, item.title) }
                        },
                    ),
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainer,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    DownloadPoster(
                        item = item,
                        patternOverride = posterPatternOverride,
                        hideWhenMissing = true,
                    )
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = item.title,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (clock.finishEnabled) {
                            FinishTimeLabel(completed.nextByShow[item.parentMetaId]?.let { clock.remainingById[it.id] })
                        }
                        Text(
                            // The size sits with the count that is already there.
                            text = stringResource(
                                Res.string.downloads_cover_episodes_size,
                                pluralStringResource(Res.plurals.downloads_episodes, episodes.size, episodes.size),
                                formatBytes(episodes.sumOf { it.moveBytes }),
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (item.showKey in clock.keptShowKeys) ShowAlwaysKeptLabel()
                    }
                    if (extras != null && extras.selecting) {
                        Checkbox(checked = showSelected, onCheckedChange = null)
                    } else {
                        val playNext = playableNextEpisode(episodes, clock, watchStatusOf)
                        if (playNext != null || onOpenShowPage != null || extras != null || clock.onSetShowKept != null) {
                            val playNextDescription = stringResource(Res.string.downloads_play_next_episode_description, item.title)
                            RowMenu(description = stringResource(Res.string.downloads_row_more_description, item.title)) { close ->
                                if (playNext != null) {
                                    MenuItem(
                                        text = stringResource(Res.string.downloads_play_next_episode),
                                        modifier = Modifier.semantics {
                                            role = Role.Button
                                            contentDescription = playNextDescription
                                        },
                                        onClick = {
                                            close()
                                            onOpenDownload(playNext)
                                        },
                                    )
                                }
                                if (onOpenShowPage != null) {
                                    MenuItem(
                                        text = stringResource(Res.string.cw_action_go_to_details),
                                        modifier = Modifier.semantics { role = Role.Button },
                                        onClick = {
                                            close()
                                            onOpenShowPage(item)
                                        },
                                    )
                                }
                                if (extras != null) {
                                    MenuItem(
                                        text = stringResource(Res.string.downloads_move_to),
                                        modifier = Modifier.semantics {
                                            role = Role.Button
                                            contentDescription = moveShowDescription
                                        },
                                        onClick = {
                                            close()
                                            extras.onMove(episodeIds)
                                        },
                                    )
                                }
                                AlwaysKeepShowMenuItem(item.showKey, clock, close)
                            }
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun LazyListScope.downloadsShowContent(
    showId: String,
    seasons: List<Pair<Int, List<DownloadItem>>>,
    visibleSeasons: List<Pair<Int, List<DownloadItem>>>,
    clock: RowClock,
    watchStatusOf: (DownloadItem) -> DownloadWatchStatus,
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
    onOpenDownload: (DownloadItem) -> Unit,
    onOpenDetails: ((DownloadItem) -> Unit)?,
    onDeleteDownload: (String) -> Unit,
    episodeLinks: DownloadEpisodeLinks?,
    onCheckAgain: ((DownloadItem) -> Unit)?,
    goodCopies: Set<String> = emptySet(),
) {
    val showEpisodes = seasons.flatMap { it.second }

    if (seasons.isEmpty()) {
        item {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 40.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = stringResource(Res.string.downloads_empty_episodes),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    val watchedCount = showEpisodes.count { watchStatusOf(it).isWatched }
    if (watchedCount > 0) {
        item(key = "show-watched-summary") {
            ShowWatchedSummary(showId = showId, episodeCount = showEpisodes.size, watchedCount = watchedCount)
        }
    }

    if (visibleSeasons.isEmpty()) {
        item(key = "finish-empty") { Text(stringResource(Res.string.finish_within_empty), modifier = Modifier.padding(14.dp)) }
    }
    visibleSeasons.forEachIndexed { groupIndex, (seasonNumber, entries) ->
        item(key = "season-heading-$showId-$seasonNumber-$groupIndex") {
            SectionTitle(
                if (seasonNumber == 0) {
                    stringResource(Res.string.episodes_specials)
                } else {
                    stringResource(Res.string.episodes_season, seasonNumber)
                },
            )
        }

        items(
            items = entries,
            key = { it.id },
        ) { item ->
            DownloadRowEntry(
                item = item,
                clock = clock,
                watchStatus = watchStatusOf(item),
                onChooseAnotherSource = onChooseAnotherSource,
                onOpenDetails = onOpenDetails,
                onOpenDownload = onOpenDownload,
                onDeleteDownload = onDeleteDownload,
                episodeLinks = episodeLinks,
                onCheckAgain = onCheckAgain,
                newCopyReady = item.hasBadSource && item.logicalContentKey in goodCopies,
            )
        }
    }
}

@Composable
private fun ShowWatchedSummary(showId: String, episodeCount: Int, watchedCount: Int) {
    val bytesOfShow: (DownloadsUiState) -> Long = remember(showId) {
        { state -> state.items.sumOf { if (it.isEpisode && it.parentMetaId == showId) it.sizeOnDiskBytes else 0L } }
    }
    val bytes by remember(bytesOfShow) {
        DownloadsRepository.uiState.map(bytesOfShow).distinctUntilChanged()
    }.collectAsStateWithLifecycle(initialValue = bytesOfShow(DownloadsRepository.uiState.value))
    Text(
        text = listOf(
            pluralStringResource(Res.plurals.downloads_episodes, episodeCount, episodeCount),
            formatBytes(bytes),
            stringResource(Res.string.downloads_watched_count, watchedCount),
        ).joinToString(DownloadTextSeparator),
        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun DownloadRowEntry(
    item: DownloadItem,
    clock: RowClock,
    watchStatus: DownloadWatchStatus,
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
    onOpenDetails: ((DownloadItem) -> Unit)?,
    onOpenDownload: (DownloadItem) -> Unit,
    onDeleteDownload: (String) -> Unit,
    episodeLinks: DownloadEpisodeLinks? = null,
    onCheckAgain: ((DownloadItem) -> Unit)? = null,
    newCopyReady: Boolean = false,
    posterPatternOverride: String? = null,
) {
    val current = if (item.status == DownloadStatus.Downloading) {
        val progress by remember(item.id) {
            DownloadsRepository.uiState.map { state -> state.items.firstOrNull { it.id == item.id } }.distinctUntilChanged()
        }.collectAsStateWithLifecycle(initialValue = DownloadsRepository.uiState.value.items.firstOrNull { it.id == item.id })
        progress ?: item
    } else item
    val speed = if (current.status == DownloadStatus.Downloading) rememberDownloadSpeeds(listOf(current))[current.id] else null
    DownloadRow(
        item = current, clock = clock, speedBytesPerSecond = speed, watchStatus = watchStatus,
        onChooseAnotherSource = onChooseAnotherSource, onOpenDetails = onOpenDetails,
        onOpen = remember(current, onOpenDownload) { { onOpenDownload(current) } },
        onPause = remember(item.id) { { DownloadsRepository.pauseDownload(item.id) } },
        onResume = remember(item.id) { { DownloadsRepository.resumeDownload(item.id) } },
        onDownloadNow = remember(item.id) { { DownloadsRepository.downloadNow(item.id) } },
        onRetry = remember(item.id) { { DownloadsRepository.retryDownload(item.id) } },
        onDelete = remember(item.id, onDeleteDownload) { { onDeleteDownload(item.id) } },
        episodeLinks = episodeLinks, onCheckAgain = onCheckAgain, newCopyReady = newCopyReady,
        posterPatternOverride = posterPatternOverride,
    )
}

@Composable
private fun DownloadRow(
    item: DownloadItem,
    clock: RowClock,
    speedBytesPerSecond: Long? = null,
    watchStatus: DownloadWatchStatus = DownloadWatchStatus(),
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
    onOpenDetails: ((DownloadItem) -> Unit)? = null,
    onOpen: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    /** Starts this download now, past the rule that holds it. */
    onDownloadNow: () -> Unit = {},
    onRetry: () -> Unit,
    onDelete: () -> Unit,
    episodeLinks: DownloadEpisodeLinks? = null,
    /** Looks at the file again. Null where that is not offered. */
    onCheckAgain: ((DownloadItem) -> Unit)? = null,
    /** A bad source has a good new copy beside it: no automatic search is needed; a marked file can be trashed. */
    newCopyReady: Boolean = false,
    posterPatternOverride: String? = null,
) {
    val scheduledDeletionDueAtEpochMs = clock.removals[item.id]?.dueAtEpochMs
    val isKept = item.id in clock.keptDownloadIds
    val extras = clock.extras
    val location = extras?.folderState?.location(extras.locationIdOf(item))
    val availability = location?.availability ?: FolderAvailability.Available
    val reachable = availability == FolderAvailability.Available
    val isMoving = extras != null && item.id in extras.folderState.movingIds
    val now = if (item.status == DownloadStatus.Downloading || scheduledDeletionDueAtEpochMs != null) clock.nowEpochMs.value else 0L
    val queuedIds by DownloadTorrentStatsStore.queued.collectAsState()
    val (rowStatus, rowState) = rowStatusAndState(item, clock, now, item.id in queuedIds)
    val searchState = clock.searches?.let { sourceSearchRowState(item, it) }
    val skipTimesNote by produceState<DownloadCompanionsNote?>(null, item.localFileUri, item.status) {
        val uri = item.localFileUri?.takeIf { item.status == DownloadStatus.Completed }
        // Subtitles and skip times are saved a moment after a download finishes, so a missing note is looked for a few more times.
        var looks = 0
        while (uri != null) {
            value = SidecarIo.read { DownloadCompanions.noteFor(uri) }?.takeIf { it.skipTimes != null || it.subtitleCount > 0 }
            if (value != null || ++looks >= SkipTimesNoteLooks) break
            delay(SkipTimesNoteLookIntervalMs)
        }
    }
    // A folder of the sidecar's name that is not the app's: nothing is saved in it, and the row says so.
    val sidecarRefused by produceState(false, item.localFileUri, item.status) {
        val uri = item.localFileUri?.takeIf { item.status == DownloadStatus.Completed }
        value = uri != null && SidecarIo.read { DownloadSubtitleStorage(uri).refused() } == true
    }
    // A failed row either shows what the app's own search for a source is doing, or its next step and buttons.
    val failedWithSearch = item.status == DownloadStatus.Failed && searchState != null && item.hasBadSource && !newCopyReady
    val failedPlain = item.status == DownloadStatus.Failed && !failedWithSearch
    val displayTitle = item.displayTitle()
    val displaySubtitle = downloadDisplaySubtitle(
        item = item,
        displayTitle = displayTitle,
    )

    val name = item.nameForLabels()
    val announcement = stringResource(
        Res.string.downloads_announce_row,
        name,
        if (rowStatus.phase == DownloadPhase.Failed) {
            stringResource(Res.string.downloads_status_failed_reason, failureReasonText(item))
        } else if (rowStatus.phase == DownloadPhase.NotTheRealVideo) {
            stringResource(Res.string.downloads_status_problem_reason, placeholderRowReason(item))
        } else {
            stringResource(rowStatus.phase.announcement)
        },
    )
    val pauseDescription = stringResource(Res.string.downloads_pause_description, name)
    val resumeDescription = stringResource(Res.string.downloads_resume_description, name)
    val playDescription = stringResource(Res.string.downloads_play_description, name)
    val deleteDescription = stringResource(Res.string.downloads_delete_description, name)
    val moveDescription = stringResource(Res.string.downloads_move_description, name)
    val chooseLocationDescription = stringResource(Res.string.downloads_choose_location_description, name)
    val selectable = extras != null && extras.selecting && item.status == DownloadStatus.Completed
    val selectedHere = extras != null && item.id in extras.selected
    val selectDescription = stringResource(Res.string.downloads_select_description, name)

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .then(
                // One item for a screen reader: title, subtitle and status read together. Its own
                // buttons stay apart. A row that can be played is a button; one that cannot is not.
                if (selectable && extras != null) {
                    Modifier
                        .nuvioFocusBorder(MaterialTheme.shapes.medium)
                        .toggleable(value = selectedHere, role = Role.Checkbox) { extras.onToggleSelected(setOf(item.id)) }
                        .semantics { contentDescription = selectDescription }
                } else if (item.isPlayable && reachable) {
                    Modifier.nuvioFocusBorder(MaterialTheme.shapes.medium).clickable(role = Role.Button, onClick = onOpen)
                } else {
                    Modifier.semantics(mergeDescendants = true) {}
                },
            ),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                if (!item.isEpisode) {
                    DownloadPoster(
                        item = item,
                        patternOverride = posterPatternOverride,
                        hideWhenMissing = true,
                    )
                } else if (item.landscapeArtwork() != null) {
                    DownloadThumbnail(
                        imageUrl = item.landscapeArtwork(),
                        watchProgress = if (item.status == DownloadStatus.Completed) watchStatus.progress else 0f,
                    )
                }
                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = displayTitle,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = displaySubtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = statusText(item, rowStatus, rowState, speedBytesPerSecond),
                        // Announced when the phase changes. The description has no sizes, so the
                        // bytes arriving do not make it speak again.
                        modifier = Modifier.semantics {
                            contentDescription = announcement
                            liveRegion = LiveRegionMode.Polite
                            // A file that is not the video is a problem for a screen reader, not a finished download.
                            if (rowStatus.phase == DownloadPhase.NotTheRealVideo) error(announcement)
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = if (rowStatus.phase == DownloadPhase.NotTheRealVideo || rowStatus.phase == DownloadPhase.Failed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    if (failedPlain) FailureNextStep(item)
                    if (clock.finishEnabled && item.status == DownloadStatus.Completed && !item.isPlaceholder) {
                        FinishTimeLabel(clock.remainingById[item.id])
                    }
                    DownloadSizeNotice(item, clock.profileId)
                    val activeSpeed = speedBytesPerSecond?.takeIf { it > 0L && rowStatus.phase == DownloadPhase.Downloading }
                    if (activeSpeed != null) {
                        // The time left is on the status line; this line keeps the speed.
                        Text(
                            text = stringResource(Res.string.downloads_speed, formatBytes(activeSpeed)),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (item.status == DownloadStatus.Completed) {
                        val watchNote = when {
                            watchStatus.isWatched -> stringResource(Res.string.episodes_cd_watched)
                            !clock.finishEnabled && watchStatus.remainingMs > 0L -> formatTimeLeft(watchStatus.remainingMs)
                            watchStatus.progress > 0f -> stringResource(
                                Res.string.home_continue_watching_watched,
                                "${(watchStatus.progress * 100f).toInt()}%",
                            )
                            else -> null
                        }
                        if (watchNote != null) {
                            Text(
                                text = watchNote,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    if (extras != null && extras.folderState.hasSeveralLocations && location != null) {
                        Text(
                            text = stringResource(Res.string.downloads_row_location, location.name),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    resultText(rowStatus, skipTimesNote)?.let { result ->
                        // The row shows the short word; the full sentence of what was checked stays as its tooltip.
                        val fullResult = rowStatus.result?.let { stringResource(it.message) }
                        Text(
                            text = result,
                            modifier = if (fullResult != null && rowStatus.result?.short != rowStatus.result?.message) {
                                Modifier.nuvioTooltip(fullResult)
                            } else Modifier,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (sidecarRefused) {
                        Text(
                            text = stringResource(Res.string.downloads_sidecar_refused, item.fileName + ".subtitles"),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (onCheckAgain != null && (rowStatus.result == DownloadResult.NotChecked || rowStatus.result == DownloadResult.CouldNotCompare)) {
                        CheckAgainButton(item = item, onCheckAgain = onCheckAgain)
                    }
                    if (isKept) {
                        Text(
                            text = stringResource(Res.string.downloads_kept),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    // A countdown to delete-after-watching is on the status line: "Removing soon · in 16 h".
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    // The one button names what pressing it does. A row that waits for something a button
                    // cannot fix offers none: its status line says what has to change.
                    if (selectable) {
                        Checkbox(
                            checked = selectedHere,
                            onCheckedChange = null,
                        )
                    } else when (rowState.primaryAction) {
                        RowPrimaryAction.Pause -> IconButton(onClick = onPause, modifier = Modifier.nuvioFocusBorder(CircleShape).nuvioTooltip(pauseDescription)) {
                            Icon(
                                imageVector = Icons.Rounded.Pause,
                                contentDescription = pauseDescription,
                            )
                        }
                        RowPrimaryAction.Resume -> IconButton(onClick = onResume, modifier = Modifier.nuvioFocusBorder(CircleShape).nuvioTooltip(resumeDescription)) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = resumeDescription,
                            )
                        }
                        RowPrimaryAction.DownloadNow -> {
                            val downloadNowDescription = stringResource(Res.string.downloads_download_now_description, name)
                            TextButton(
                                onClick = onDownloadNow,
                                modifier = Modifier
                                    .nuvioFocusBorder(RoundedCornerShape(12.dp))
                                    .testTag(DownloadsDownloadNowTag)
                                    .semantics { contentDescription = downloadNowDescription },
                            ) {
                                Icon(imageVector = Icons.Rounded.Download, contentDescription = null)
                                Text(stringResource(Res.string.downloads_download_now), style = MaterialTheme.typography.labelLarge)
                            }
                        }
                        RowPrimaryAction.FailureActions -> if (failedPlain) {
                            FailureButtons(item = item, onRetry = onRetry, onChooseAnotherSource = onChooseAnotherSource)
                        }
                        RowPrimaryAction.Play -> IconButton(onClick = onOpen, enabled = reachable, modifier = Modifier.nuvioFocusBorder(CircleShape).nuvioTooltip(playDescription)) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = playDescription,
                            )
                        }
                        RowPrimaryAction.None -> Unit
                    }
                    if (extras != null && rowStatus.phase == DownloadPhase.FileNotFound) {
                        val locateDescription = stringResource(Res.string.downloads_locate_file_description, name)
                        TextButton(
                            onClick = { extras.onLocateFile(item) },
                            modifier = Modifier
                                .nuvioFocusBorder(RoundedCornerShape(12.dp))
                                .semantics { contentDescription = locateDescription },
                        ) {
                            Text(stringResource(Res.string.downloads_locate_file), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    if (extras != null && item.status == DownloadStatus.Paused && item.pausedByFolder && !item.awaitingCheck && item.localFileUri == null) {
                        TextButton(
                            onClick = { extras.onChooseLocation(item) },
                            modifier = Modifier
                                .nuvioFocusBorder(RoundedCornerShape(12.dp))
                                .semantics { contentDescription = chooseLocationDescription },
                        ) {
                            Text(stringResource(Res.string.downloads_choose_location), style = MaterialTheme.typography.labelLarge)
                        }
                    }
                    // What is used now and then sits in one menu, so a row is a line and not a toolbar.
                    val onKeep = clock.onKeep
                    val canMove = extras != null && reachable && item.status == DownloadStatus.Completed
                    val showDetails = onOpenDetails != null && (episodeLinks == null || !item.isEpisode)
                    val links = episodeLinks?.takeIf { item.isEpisode && !item.parentMetaId.startsWith("recovered:") }
                    if (!selectable && (onKeep != null || canMove || showDetails || links != null)) {
                        val keepDescription = if (isKept) {
                            stringResource(Res.string.downloads_undo_keep_description, name)
                        } else if (item.isEpisode) {
                            stringResource(Res.string.downloads_auto_keep_description, item.title, item.seasonNumber ?: 0, item.episodeNumber ?: 0)
                        } else {
                            stringResource(Res.string.downloads_keep_description, name)
                        }
                        val detailsDescription = stringResource(Res.string.downloads_episode_details_description, name)
                        val seasonDescription = stringResource(Res.string.downloads_go_to_season_description, name)
                        val showDescription = stringResource(Res.string.downloads_go_to_show_description, name)
                        RowMenu(description = stringResource(Res.string.downloads_row_more_description, name)) { close ->
                            if (links != null) {
                                MenuItem(
                                    text = stringResource(Res.string.nav_episode_details),
                                    modifier = Modifier.semantics {
                                        role = Role.Button
                                        contentDescription = detailsDescription
                                    },
                                    onClick = {
                                        close()
                                        links.onEpisodeDetails(item)
                                    },
                                )
                                if (item.seasonNumber != null) {
                                    MenuItem(
                                        text = stringResource(Res.string.nav_go_to_season),
                                        modifier = Modifier.semantics {
                                            role = Role.Button
                                            contentDescription = seasonDescription
                                        },
                                        onClick = {
                                            close()
                                            links.onGoToSeason(item)
                                        },
                                    )
                                }
                                MenuItem(
                                    text = stringResource(Res.string.downloads_auto_go_to_show),
                                    modifier = Modifier.semantics {
                                        role = Role.Button
                                        contentDescription = showDescription
                                    },
                                    onClick = {
                                        close()
                                        links.onGoToShow(item)
                                    },
                                )
                            }
                            if (showDetails && onOpenDetails != null) {
                                MenuItem(
                                    text = stringResource(Res.string.cw_action_go_to_details),
                                    modifier = Modifier.semantics { role = Role.Button },
                                    onClick = {
                                        close()
                                        onOpenDetails(item)
                                    },
                                )
                            }
                            if (canMove && extras != null) {
                                MenuItem(
                                    text = stringResource(Res.string.downloads_move_to),
                                    modifier = Modifier.semantics {
                                        role = Role.Button
                                        contentDescription = moveDescription
                                    },
                                    onClick = {
                                        close()
                                        extras.onMove(setOf(item.id))
                                    },
                                )
                            }
                            if (onKeep != null) {
                                MenuItem(
                                    text = stringResource(if (isKept) Res.string.downloads_undo_keep else Res.string.downloads_auto_keep),
                                    modifier = Modifier.semantics {
                                        role = Role.Button
                                        contentDescription = keepDescription
                                    },
                                    onClick = {
                                        close()
                                        if (isKept) clock.onUndoKeep?.invoke(item.id) else onKeep(item.id)
                                    },
                                )
                            }
                        }
                    }
                    // While a move has the item it cannot be deleted; the status line says why.
                    IconButton(onClick = onDelete, enabled = !isMoving, modifier = Modifier.nuvioFocusBorder(CircleShape).nuvioTooltip(deleteDescription)) {
                        Icon(
                            imageVector = Icons.Rounded.Delete,
                            contentDescription = deleteDescription,
                        )
                    }
                }
            }

            if (item.isPlaceholder) {
                if (searchState != null && !newCopyReady) {
                    SourceSearchDetails(item = item, state = searchState, onChooseAnotherSource = onChooseAnotherSource)
                } else {
                    PlaceholderDetails(
                        item = item,
                        onChooseAnotherSource = onChooseAnotherSource,
                        onCheckAgain = onCheckAgain,
                        onReplaceWithNewCopy = onDelete.takeIf { newCopyReady },
                    )
                }
            }

            if (failedWithSearch) {
                SourceSearchDetails(item = item, state = searchState!!, onChooseAnotherSource = onChooseAnotherSource)
            }

            // A download the app started in place of a bad source says which of its tries it is.
            if (item.status == DownloadStatus.Downloading && searchState is SourceSearchRowState.Trying) {
                Text(
                    text = stringResource(Res.string.downloads_source_search_trying, searchState.attempt, searchState.of),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            if (item.status == DownloadStatus.Downloading) {
                if (item.totalBytes != null && item.totalBytes > 0L) {
                    LinearProgressIndicator(
                        progress = item.progressFraction,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

private fun DownloadItem.displayTitle(): String =
    if (isEpisode) {
        episodeTitle?.trim()?.takeIf { it.isNotBlank() } ?: title
    } else {
        title
    }

@Composable
private fun downloadDisplaySubtitle(
    item: DownloadItem,
    displayTitle: String,
): String {
    val seasonNumber = item.seasonNumber
    val episodeNumber = item.episodeNumber
    if (seasonNumber == null || episodeNumber == null) {
        return item.displaySubtitle
    }

    val episodeCode = stringResource(
        Res.string.compose_player_episode_code_full,
        seasonNumber,
        episodeNumber,
    )
    return listOf(
        episodeCode,
        item.episodeTitle?.trim().orEmpty().takeIf { it.isNotBlank() && it != displayTitle },
        item.title.trim().takeIf { it.isNotBlank() && it != displayTitle },
    ).filterNotNull().joinToString(" • ")
}

@Composable
internal fun SectionTitle(
    title: String,
    actionText: String? = null,
    onAction: () -> Unit = {},
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = title,
            modifier = Modifier.semantics { heading() },
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
        )
        if (actionText != null) {
            NuvioActionLabel(text = actionText, onClick = onAction)
        }
    }
}

/** Between the words of a row's status line: "Auto · Waiting · Travel mode · 1.2 GB of 2.6 GB". */
internal const val DownloadStateSeparator = " · "

/** The test tag of a row's "Download now" button. */
internal const val DownloadsDownloadNowTag = "downloads-download-now"

/** What a row's status line and button are worked out from, for the row and for the group's counts alike. */
internal fun rowStatusAndState(
    item: DownloadItem,
    clock: RowClock,
    nowEpochMs: Long,
    queued: Boolean,
): Pair<DownloadRowStatus, RowState> {
    val extras = clock.extras
    val availability = extras?.folderState?.location(extras.locationIdOf(item))?.availability ?: FolderAvailability.Available
    val isMoving = extras != null && item.id in extras.folderState.movingIds
    val receivedBytesRecently = item.status == DownloadStatus.Downloading && DownloadsRepository.hasRecentTransferBytes(item.id, nowEpochMs)
    val status = downloadRowStatus(
        item, nowEpochMs, clock.offline, availability, isMoving,
        addressRequired = extras != null, runtimeMinutes = clock.runtimeMinutes, limitedBy = clock.limitedBy,
        receivedBytesRecently = receivedBytesRecently,
    )
    return status to downloadRowState(
        item, status, nowEpochMs, queued, clock.removals[item.id]?.dueAtEpochMs, freeSpaceFloorGb = clock.freeSpaceFloorGb,
    )
}

/**
 * The status line of a row: its state word first, then its reason, then the size or progress, and
 * the time left when the speed is known. [bytesPerSecond] is the current speed, or null.
 */
@Composable
internal fun statusText(
    item: DownloadItem,
    status: DownloadRowStatus,
    state: RowState = downloadRowState(item, status),
    bytesPerSecond: Long? = null,
): String {
    val words = mutableListOf<String>()
    if (state.isAuto) words += stringResource(Res.string.downloads_status_auto)
    words += stringResource(
        when (state.kind) {
            RowStateKind.Ready -> Res.string.downloads_state_ready
            RowStateKind.Downloading -> Res.string.downloads_state_downloading
            RowStateKind.Checking -> Res.string.downloads_state_checking
            RowStateKind.Queued -> Res.string.downloads_state_queued
            RowStateKind.Waiting -> Res.string.downloads_state_waiting
            RowStateKind.Paused -> Res.string.downloads_state_paused
            RowStateKind.NeedsAttention -> Res.string.downloads_state_needs_attention
            RowStateKind.RemovingSoon -> Res.string.downloads_state_removing_soon
        },
    )
    state.waiting?.let { reason ->
        val keepFreeGb = state.keepFreeGb
        words += if (reason == WaitingReason.KeepingFreeSpace && keepFreeGb != null) {
            stringResource(Res.string.downloads_waiting_keeping_free, keepFreeGb)
        } else {
            stringResource(waitingReasonText(reason))
        }
    }
    if (state.reconnecting) words += stringResource(Res.string.downloads_state_reconnecting)
    state.removalHoursLeft?.let { hours ->
        words += if (hours < 1) {
            stringResource(Res.string.downloads_state_removing_within_hour)
        } else {
            stringResource(Res.string.downloads_state_removing_in_hours, hours)
        }
    }
    if (state.kind == RowStateKind.NeedsAttention) words += attentionReasonText(item, status.phase)
    if (state.showsSize) words += sizeOrProgressText(item)
    val total = item.totalBytes?.takeIf { it > 0L }
    val speed = bytesPerSecond?.takeIf { it > 0L }
    if (state.kind == RowStateKind.Downloading && !state.reconnecting && speed != null && total != null) {
        words += formatTimeLeft((total - item.downloadedBytes).coerceAtLeast(0L) * 1_000L / speed)
    }
    return words.joinToString(DownloadStateSeparator)
}

/** The words that follow "Waiting ·". */
internal fun waitingReasonText(reason: WaitingReason): StringResource = when (reason) {
    WaitingReason.TravelMode -> Res.string.downloads_waiting_travel
    WaitingReason.Internet -> Res.string.downloads_waiting_internet
    WaitingReason.Hotspot -> Res.string.downloads_waiting_hotspot
    WaitingReason.LowDataMode -> Res.string.downloads_waiting_low_data
    WaitingReason.SlowNetwork -> Res.string.downloads_waiting_slow
    WaitingReason.NetworkBlocksDownloads -> Res.string.downloads_waiting_blocked
    WaitingReason.CheckingNetwork -> Res.string.downloads_waiting_checking_network
    WaitingReason.RegularConnection -> Res.string.downloads_waiting_regular_connection
    WaitingReason.DriveNotConnected -> Res.string.downloads_waiting_drive
    WaitingReason.FreeSpace -> Res.string.downloads_waiting_free_space
    // The floor's own words need its size; [statusText] gives them. Without one, say what is known.
    WaitingReason.KeepingFreeSpace -> Res.string.downloads_waiting_free_space
    WaitingReason.StorageLimit -> Res.string.downloads_waiting_storage_limit
    WaitingReason.AutoStorageLimit -> Res.string.downloads_waiting_auto_storage_limit
    WaitingReason.Moving -> Res.string.downloads_waiting_moving
}

/** The short reason that follows "Needs attention ·". */
@Composable
private fun attentionReasonText(item: DownloadItem, phase: DownloadPhase): String = when (phase) {
    // The stored sentence already says what arrived and what was chosen.
    DownloadPhase.Failed -> item.errorMessage?.takeIf { item.rejectedAsTooLarge && it.isNotBlank() }
        ?: failureReasonText(item)
    DownloadPhase.NotTheRealVideo -> placeholderRowReason(item)
    DownloadPhase.FolderNotFound -> stringResource(Res.string.downloads_attention_folder_not_found)
    DownloadPhase.FolderNotSetUp -> stringResource(Res.string.downloads_attention_folder_not_set_up)
    DownloadPhase.FileNotFound -> stringResource(Res.string.downloads_attention_file_not_found)
    else -> stringResource(Res.string.downloads_status_failed)
}

/** "2.1 GB" for a finished file; "1.2 of 2.6 GB" for one on its way. */
@Composable
private fun sizeOrProgressText(item: DownloadItem): String {
    if (item.status == DownloadStatus.Completed) return formatBytes(item.totalBytes ?: item.downloadedBytes)
    val total = item.totalBytes?.takeIf { it > 0L } ?: item.waitingSizeBytes?.takeIf { it > 0L }
        ?: return formatBytes(item.downloadedBytes)
    val done = formatBytes(item.downloadedBytes)
    val of = formatBytes(total)
    // One unit is enough when both numbers share it.
    val doneUnit = done.substringAfterLast(' ', "")
    val shortDone = if (doneUnit.isNotEmpty() && doneUnit == of.substringAfterLast(' ', "")) done.substringBeforeLast(' ') else done
    return stringResource(Res.string.downloads_state_progress, shortDone, of)
}

@Composable
private fun failureReasonText(item: DownloadItem): String =
    when (val reason = failureReasonMessage(item)) {
        is FailureText.Resource -> stringResource(reason.resource)
        is FailureText.Literal -> reason.text
    }

/**
 * Where the links of an episode download lead. Each one opens a page of the show the episode
 * belongs to; the screen only offers them where this is given.
 */
class DownloadEpisodeLinks(
    val onEpisodeDetails: (DownloadItem) -> Unit,
    val onGoToSeason: (DownloadItem) -> Unit,
    val onGoToShow: (DownloadItem) -> Unit,
)

/** The test tag of the button that opens the menu of a row of the Downloads screen. */
internal const val DownloadsRowMenuTag = "downloads-row-menu"
internal const val DownloadsAlwaysKeepShowTag = "downloads-always-keep-show"
internal const val DownloadsShowAlwaysKeptTag = "downloads-show-always-kept"

/** The toggle for "Always keep this show" in a show's menu. Nothing where it cannot be changed. */
@Composable
internal fun AlwaysKeepShowMenuItem(showKey: String, clock: RowClock, close: () -> Unit) {
    val onSetShowKept = clock.onSetShowKept ?: return
    val kept = showKey in clock.keptShowKeys
    MenuItem(
        text = stringResource(if (kept) Res.string.downloads_stop_always_keep_show else Res.string.downloads_always_keep_show),
        modifier = Modifier.testTag(DownloadsAlwaysKeepShowTag).semantics { role = Role.Button },
        onClick = {
            close()
            onSetShowKept(showKey, !kept)
        },
    )
}

/** Says under a show that nothing automatic removes its downloads, where a single download says Kept. */
@Composable
internal fun ShowAlwaysKeptLabel() {
    Text(
        text = stringResource(Res.string.downloads_show_always_kept),
        modifier = Modifier.testTag(DownloadsShowAlwaysKeptTag),
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The "more" button of a row and the menu it opens. [content] is given what closes the menu. */
@Composable
private fun RowMenu(description: String, content: @Composable ColumnScope.(close: () -> Unit) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(
            onClick = { open = true },
            modifier = Modifier.testTag(DownloadsRowMenuTag).nuvioFocusBorder(CircleShape).nuvioTooltip(description),
        ) {
            Icon(imageVector = Icons.Rounded.MoreVert, contentDescription = description)
        }
        Menu(expanded = open, onDismissRequest = { open = false }) {
            content { open = false }
        }
    }
}

/** The reason a finished file is not the video, as stored with it. */
@Composable
private fun placeholderRowReason(item: DownloadItem): String =
    item.errorMessage?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.downloads_status_not_real_video)

/** "Check again" for a row, with a label that names the download. */
@Composable
private fun CheckAgainButton(item: DownloadItem, onCheckAgain: (DownloadItem) -> Unit) {
    val description = stringResource(Res.string.downloads_check_again_description, item.nameForLabels())
    TextButton(
        modifier = Modifier.semantics { contentDescription = description }.nuvioFocusBorder(ButtonDefaults.textShape),
        onClick = { onCheckAgain(item) },
    ) {
        Text(text = stringResource(Res.string.downloads_check_again), style = MaterialTheme.typography.labelLarge)
    }
}

/**
 * What to do with a finished file that is not the video: choose another source, check it again, or
 * delete it (the delete button of the row moves the file to the trash). The file stays where it is.
 */
@Composable
private fun PlaceholderDetails(
    item: DownloadItem,
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
    onCheckAgain: ((DownloadItem) -> Unit)?,
    onReplaceWithNewCopy: (() -> Unit)?,
) {
    val name = item.nameForLabels()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = stringResource(
                if (onReplaceWithNewCopy != null) Res.string.downloads_placeholder_next_step_new_copy else Res.string.downloads_placeholder_next_step,
            ),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onChooseAnotherSource != null) {
                val chooseDescription = stringResource(Res.string.downloads_choose_another_source_description, name)
                TextButton(
                    modifier = Modifier.semantics { contentDescription = chooseDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                    onClick = { onChooseAnotherSource(item) },
                ) {
                    Text(text = stringResource(Res.string.downloads_choose_another_source), style = MaterialTheme.typography.labelLarge)
                }
            }
            if (onReplaceWithNewCopy != null) {
                val replaceDescription = stringResource(Res.string.downloads_replace_with_new_copy_description, name)
                TextButton(
                    modifier = Modifier.semantics { contentDescription = replaceDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                    onClick = onReplaceWithNewCopy,
                ) {
                    Text(text = stringResource(Res.string.downloads_replace_with_new_copy), style = MaterialTheme.typography.labelLarge)
                }
            }
            if (onCheckAgain != null) CheckAgainButton(item = item, onCheckAgain = onCheckAgain)
        }
    }
}

/**
 * What the app does about a download whose source was bad, when it looks for another source by itself:
 * which source it is trying, that it will try one soon, or that it found none, with the user's own pick
 * then. The file of a download that is not the video stays where it is; the row's delete button moves it
 * to the trash. "Check again" is not offered: the same file held against the same claim gives the same answer.
 */
@Composable
private fun SourceSearchDetails(
    item: DownloadItem,
    state: SourceSearchRowState,
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
) {
    val name = item.nameForLabels()
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = when (state) {
                is SourceSearchRowState.Trying -> stringResource(Res.string.downloads_source_search_trying, state.attempt, state.of)
                SourceSearchRowState.Waiting -> stringResource(Res.string.downloads_source_search_waiting)
                SourceSearchRowState.NoneFound -> stringResource(
                    if (item.rejectedAsTooLarge) {
                        Res.string.downloads_source_search_none_fit
                    } else {
                        Res.string.downloads_source_search_none_found
                    },
                )
            },
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (state == SourceSearchRowState.NoneFound && (item.rejectedAsTooLarge || onChooseAnotherSource != null)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.rejectedAsTooLarge) DownloadAnywayButton(item)
                if (onChooseAnotherSource != null) {
                    val pickDescription = stringResource(Res.string.downloads_pick_source_myself_description, name)
                    TextButton(
                        modifier = Modifier.semantics { contentDescription = pickDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
                        onClick = { onChooseAnotherSource(item) },
                    ) {
                        Text(text = stringResource(Res.string.downloads_pick_source_myself), style = MaterialTheme.typography.labelLarge)
                    }
                }
            }
        }
    }
}

/** The next step of a failed row, under its status. */
@Composable
private fun FailureNextStep(item: DownloadItem) {
    Text(
        text = if (item.rejectedAsTooLarge) {
            stringResource(Res.string.downloads_source_search_none_fit)
        } else {
            stringResource(failureNextStepMessage(item))
        },
        style = MaterialTheme.typography.labelSmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** The buttons that take the next step of a failed row, beside its other buttons. */
@Composable
private fun FailureButtons(
    item: DownloadItem,
    onRetry: () -> Unit,
    onChooseAnotherSource: ((DownloadItem) -> Unit)?,
) {
    val name = item.nameForLabels()
    if (onChooseAnotherSource != null) {
        val chooseText = stringResource(Res.string.downloads_choose_another_source)
        val chooseDescription = stringResource(Res.string.downloads_choose_another_source_description, name)
        TextButton(
            modifier = Modifier.semantics { contentDescription = chooseDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
            onClick = { onChooseAnotherSource(item) },
        ) {
            Text(text = chooseText, style = MaterialTheme.typography.labelLarge)
        }
    }
    if (item.rejectedAsTooLarge) {
        // Trying the same source again would only reject it. The user can fetch it on purpose.
        DownloadAnywayButton(item)
    } else {
        // A bad source is not fetched again without saying so: the button names what it does.
        val retryText = stringResource(
            if (item.needsAnotherSource) Res.string.downloads_try_source_again else Res.string.action_retry,
        )
        val retryDescription = if (item.needsAnotherSource) {
            stringResource(Res.string.downloads_try_source_again_description, name)
        } else {
            stringResource(Res.string.downloads_retry_description, name)
        }
        TextButton(
            modifier = Modifier.semantics { contentDescription = retryDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
            onClick = onRetry,
        ) {
            Text(text = retryText, style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** Fetches a source the size check stopped, with that check turned off for this try. */
@Composable
private fun DownloadAnywayButton(item: DownloadItem) {
    val anywayDescription = stringResource(Res.string.downloads_oversized_download_anyway_description, item.nameForLabels())
    TextButton(
        modifier = Modifier.semantics { contentDescription = anywayDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
        onClick = { DownloadsRepository.acceptOversizedDownload(item.id) },
    ) {
        Text(text = stringResource(Res.string.downloads_held_download_anyway), style = MaterialTheme.typography.labelLarge)
    }
}

/** Says that the user's own free-space floor holds the Queue, with the way to change it. */
@Composable
private fun FreeSpaceFloorLine(notice: FreeSpaceFloorNotice, onChange: (() -> Unit)?) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp).testTag(DownloadsFloorNoticeTag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val free = notice.freeBytes
        Text(
            text = if (free != null) {
                pluralStringResource(Res.plurals.downloads_floor_notice, notice.count, notice.count, notice.keepFreeGb, formatBytes(free))
            } else {
                pluralStringResource(Res.plurals.downloads_floor_notice_no_free, notice.count, notice.count, notice.keepFreeGb)
            },
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (onChange != null) {
            val description = stringResource(Res.string.downloads_floor_notice_change_description)
            TextButton(
                modifier = Modifier.semantics { contentDescription = description }.nuvioFocusBorder(ButtonDefaults.textShape),
                onClick = onChange,
            ) {
                Text(text = stringResource(Res.string.downloads_floor_notice_change), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

internal const val DownloadsFloorNoticeTag = "downloads-free-space-floor-notice"

/** "Speed limit: 5 MB/s", with a link to the setting where it can be changed. */
@Composable
private fun SpeedLimitLine(megabytesPerSecond: Int, onChange: (() -> Unit)?) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(
                Res.string.downloads_speed_limit_line,
                stringResource(Res.string.settings_download_speed_limit_value, megabytesPerSecond),
            ),
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (onChange != null) {
            val description = stringResource(Res.string.downloads_speed_limit_change_description)
            TextButton(
                modifier = Modifier.semantics { contentDescription = description }.nuvioFocusBorder(ButtonDefaults.textShape),
                onClick = onChange,
            ) {
                Text(text = stringResource(Res.string.downloads_speed_limit_change), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

@Composable
internal fun TravelModeStatusBanner(travel: TravelState) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 8.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(
            text = stringResource(Res.string.travel_status, (travel.capBytesPerSecond / 1000).toInt()),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (travel.remembered) {
            Text(
                text = stringResource(Res.string.travel_network_remembered),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * Downloads wait because the connection is limited: says why, and offers to download anyway on this
 * network (until it changes or the app is closed).
 */
@Composable
internal fun ConnectionHoldLine(reason: LimitedConnectionReason, onDownloadAnyway: () -> Unit) {
    val anywayDescription = stringResource(Res.string.downloads_held_download_anyway_description)
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f).semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = stringResource(connectionHoldTitle(reason)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (reason.canDownloadAnyway) Text(
                text = stringResource(Res.string.downloads_held_detail),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (reason.canDownloadAnyway) TextButton(
            modifier = Modifier.semantics { contentDescription = anywayDescription }.nuvioFocusBorder(ButtonDefaults.textShape),
            onClick = onDownloadAnyway,
        ) {
            Text(text = stringResource(Res.string.downloads_held_download_anyway), style = MaterialTheme.typography.labelLarge)
        }
    }
}

/** The line at the top of the Downloads screen for each reason downloads can wait. */
internal fun connectionHoldTitle(reason: LimitedConnectionReason): StringResource = when (reason) {
    LimitedConnectionReason.Travel -> Res.string.downloads_held_travel
    LimitedConnectionReason.CheckingNetwork -> Res.string.downloads_checking_network
    LimitedConnectionReason.Hotspot -> Res.string.downloads_held_hotspot
    LimitedConnectionReason.LowDataMode -> Res.string.downloads_held_low_data
    LimitedConnectionReason.SlowConnection -> Res.string.downloads_held_slow
    LimitedConnectionReason.NetworkBlocksDownloads -> Res.string.downloads_held_blocked
}

/** The empty list: what to do to get a download, and where to start. */
@Composable
private fun EmptyDownloads(showSeasonHint: Boolean, onBrowse: (() -> Unit)?) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(
            modifier = Modifier.semantics(mergeDescendants = true) {},
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(Res.string.downloads_empty_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(Res.string.downloads_empty_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (showSeasonHint) {
                Text(
                    text = stringResource(Res.string.downloads_empty_hint_seasons),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        if (onBrowse != null) {
            TextButton(modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape), onClick = onBrowse) {
                Text(text = stringResource(Res.string.downloads_empty_browse), style = MaterialTheme.typography.labelLarge)
            }
        }
    }
}

/** Says that the stored list could not be read, what was kept, and offers the downloads folder, where the files still are. */
@Composable
private fun StoreProblemBanner(problem: DownloadsStoreProblem, onOpenDownloadsFolder: () -> Unit) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.errorContainer,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(Res.string.downloads_store_problem_title),
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = stringResource(
                    when (problem) {
                        DownloadsStoreProblem.EarlierCopyShown -> Res.string.downloads_store_problem_earlier_copy
                        DownloadsStoreProblem.StartedEmpty -> Res.string.downloads_store_problem_started_empty
                        DownloadsStoreProblem.NotSaving -> Res.string.downloads_store_problem_not_saving
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )
            TextButton(modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape), onClick = onOpenDownloadsFolder) {
                Text(
                    text = stringResource(Res.string.downloads_open_directory),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}

/** Retry all and clear, for a list with failed downloads. */
@Composable
private fun FailedActions(failedCount: Int, retryableCount: Int) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 14.dp, top = 16.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // The heading of the failed group, read as one like the other headings of the list.
        Text(
            text = pluralStringResource(Res.plurals.downloads_failed_count, failedCount, failedCount),
            modifier = Modifier.weight(1f).semantics { heading() },
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontWeight = FontWeight.SemiBold,
        )
        if (retryableCount > 0) {
            TextButton(modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape), onClick = { DownloadsRepository.retryAllFailed() }) {
                Text(text = stringResource(Res.string.downloads_retry_all_failed), style = MaterialTheme.typography.labelLarge)
            }
        }
        TextButton(modifier = Modifier.nuvioFocusBorder(ButtonDefaults.textShape), onClick = { DownloadsRepository.clearFailed() }) {
            Text(text = stringResource(Res.string.downloads_clear_failed), style = MaterialTheme.typography.labelLarge)
        }
    }
}

private const val SkipTimesNoteLooks = 6
private const val SkipTimesNoteLookIntervalMs = 5_000L

/** What was checked about a finished file, or null for any other row. */
@Composable
private fun resultText(status: DownloadRowStatus, saved: DownloadCompanionsNote? = null): String? {
    val result = status.result ?: return null
    var message = stringResource(result.short)
    if (status.pictureChecked) message += " • " + stringResource(Res.string.downloads_result_picture_ok)
    if (saved != null && saved.subtitleCount > 0) {
        message += " • " + stringResource(Res.string.downloads_result_subtitles_saved, saved.subtitleCount)
    }
    when (saved?.skipTimes) {
        SkipTimesNote.Saved -> message += " • " + stringResource(Res.string.downloads_result_skip_times_saved)
        SkipTimesNote.NoneFound -> message += " • " + stringResource(Res.string.downloads_result_skip_times_none)
        null -> Unit
    }
    return message
}

@Composable
private fun UnrecognisedFileRow(
    file: UnrecognisedFile,
    showLocation: Boolean,
) {
    val sizeText = formatBytes(file.sizeBytes)
    val subtitle = if (showLocation && !file.locationName.isNullOrBlank()) {
        stringResource(Res.string.downloads_unrecognised_size_location, sizeText, file.locationName)
    } else {
        sizeText
    }
    val reasonText = unrecognisedReasonText(file.reason)
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) {},
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = file.fileName,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurface,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = reasonText,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun unrecognisedReasonText(reason: UnrecognisedFileReason): String = stringResource(
    when (reason) {
        UnrecognisedFileReason.NoCompanionFolder -> Res.string.downloads_unrecognised_reason_no_companion
        UnrecognisedFileReason.ForeignCompanionFolder -> Res.string.downloads_unrecognised_reason_foreign_companion
        UnrecognisedFileReason.EpisodeMismatch -> Res.string.downloads_unrecognised_reason_episode_mismatch
        UnrecognisedFileReason.AmbiguousName -> Res.string.downloads_unrecognised_reason_ambiguous_name
        UnrecognisedFileReason.UnreadableCompanion -> Res.string.downloads_unrecognised_reason_unreadable_companion
        UnrecognisedFileReason.NotAVideoFile -> Res.string.downloads_unrecognised_reason_not_video
    },
)

private suspend fun scanSummaryToast(summary: DiskScanSummary): String = when {
    summary.skippedBusy -> getString(Res.string.downloads_find_on_disk_busy)
    summary.addedCount > 0 && summary.unrecognisedCount > 0 -> getString(
        Res.string.downloads_find_on_disk_found_partial,
        summary.addedCount,
        summary.unrecognisedCount,
    )
    summary.addedCount > 0 -> getPluralString(Res.plurals.downloads_find_on_disk_found, summary.addedCount, summary.addedCount)
    summary.unrecognisedCount > 0 -> getPluralString(
        Res.plurals.downloads_find_on_disk_none_with_unrecognised,
        summary.unrecognisedCount,
        summary.unrecognisedCount,
    )
    else -> getString(Res.string.downloads_find_on_disk_none)
}
