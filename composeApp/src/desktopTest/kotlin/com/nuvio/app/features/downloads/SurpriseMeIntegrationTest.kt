package com.nuvio.app.features.downloads

import com.nuvio.app.features.details.MetaDetails
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamItem
import com.nuvio.app.features.trakt.TraktHideRecommendationResult
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SurpriseMeIntegrationTest {
    private class MemorySurprisePayloads : SurpriseMePayloads {
        val saved = mutableMapOf<Int, String>()
        val unreadable = mutableMapOf<Int, String>()
        override fun load(profileId: Int): String? = saved[profileId]
        override fun save(profileId: Int, payload: String) {
            saved[profileId] = payload
        }

        override fun saveUnreadable(profileId: Int, payload: String) {
            unreadable[profileId] = payload
        }
    }

    private inner class TestBackend : DownloadsBackend {
        var payload: String? = null
        override val usesSystemTrash: Boolean get() = trash.usesSystemTrash
        override val usesUndoableSystemTrash: Boolean get() = trash.usesUndoableSystemTrash
        override val restoresFinishedFileOnCancel: Boolean get() = trash.usesUndoableSystemTrash
        override val supportsWatchedCleanup: Boolean = true
        val starts = mutableListOf<DownloadPlatformRequest>()
        val completions = mutableMapOf<String, (String, Long?) -> Unit>()
        val failures = mutableMapOf<String, (String) -> Unit>()
        val progress = mutableMapOf<String, (Long, Long?) -> Unit>()

        override fun loadPayload(): String? = payload
        override fun savePayload(payload: String) {
            this.payload = payload
        }

        override fun restoreItem(item: DownloadItem): DownloadItem = item

        override fun start(
            request: DownloadPlatformRequest,
            onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
            onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
            onFailure: (message: String) -> Unit,
            onPaused: () -> Unit,
        ): DownloadsTaskHandle {
            starts += request
            completions[request.item.id] = onSuccess
            failures[request.item.id] = onFailure
            progress[request.item.id] = onProgress
            return object : DownloadsTaskHandle {
                override fun cancel() = Unit
            }
        }

        override fun removeFile(localFileUri: String?): Boolean = true
        override fun removePartialFile(destinationFileName: String): Boolean = true
        override fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? = localFileUri
        override fun trashFile(localFileUri: String): Boolean = trash.moveAway(localFileUri)
        override fun trashWatchedFile(localFileUri: String, stillWanted: () -> Boolean): AutoDownloadRemovalResult =
            trash.moveWatchedAway(localFileUri, stillWanted)

        override fun trashWatchedFileWithUndo(
            localFileUri: String,
            allowHoldingWhenNoSystemTrash: Boolean,
            stillWanted: () -> Boolean,
        ): WatchedTrashOutcome = trash.moveWatchedAwayWithUndo(
            localFileUri = localFileUri,
            allowHoldingWhenNoSystemTrash = allowHoldingWhenNoSystemTrash,
            stillWanted = stillWanted,
        )

        override fun trashWatchedFileWithUndo(
            localFileUri: String,
            allowHoldingWhenNoSystemTrash: Boolean,
            stillWanted: () -> Boolean,
            onMoved: (TrashedWatchedFile?) -> Boolean,
        ): WatchedTrashOutcome = trash.moveWatchedAwayWithUndo(
            localFileUri = localFileUri,
            allowHoldingWhenNoSystemTrash = allowHoldingWhenNoSystemTrash,
            stillWanted = stillWanted,
            onMoved = onMoved,
        )

        override fun trashWatchedFileWithUndo(
            localFileUri: String,
            allowHoldingWhenNoSystemTrash: Boolean,
            includeSubtitles: Boolean,
            stillWanted: () -> Boolean,
            onMoved: (TrashedWatchedFile?) -> Boolean,
        ): WatchedTrashOutcome = trash.moveWatchedAwayWithUndo(
            localFileUri = localFileUri,
            allowHoldingWhenNoSystemTrash = allowHoldingWhenNoSystemTrash,
            includeSubtitles = includeSubtitles,
            stillWanted = stillWanted,
            onMoved = onMoved,
        )

        override fun restoreTrashedFile(trashed: TrashedWatchedFile): UndoTrashResult =
            trash.restoreFromTrash(trashed)

        override fun restoreTrashedFileWithOutcome(trashed: TrashedWatchedFile): UndoRestoreOutcome =
            trash.restoreFromTrashWithOutcome(trashed)

        override fun isSameFile(firstFileUri: String, secondFileUri: String): Boolean =
            trash.isSameFile(firstFileUri, secondFileUri)
    }

    private lateinit var tempDir: Path
    private lateinit var downloadsDir: Path
    private lateinit var systemTrashDir: Path
    private lateinit var trash: DesktopDownloadsTrash
    private lateinit var backend: TestBackend
    private val realBackend = DownloadsRepository.backend
    private val realConnectionHold = DownloadsRepository.connectionHold
    private val realLimits = DownloadsRepository.autoDownloadLimits
    private val realFreeSpaceHold = DownloadsRepository.freeSpaceHold
    private val realOnProfileReadyForTrip = DownloadsRepository.onProfileReadyForTrip
    private val realOnBlocked = DownloadsRepository.onStorageLimitBlocked

    @Volatile
    private var now = 1_000_000_000L

    @BeforeTest
    fun set_up() {
        tempDir = Files.createTempDirectory("nuvio-surprise-int").toRealPath()
        downloadsDir = tempDir.resolve("downloads").createDirectories()
        systemTrashDir = tempDir.resolve("system-trash").createDirectories()
        trash = DesktopDownloadsTrash(
            downloadsDir = { downloadsDir },
            systemTrash = { file ->
                Files.move(file.toPath(), systemTrashDir.resolve(file.name))
                true
            },
            systemTrashWithResult = { path ->
                val dest = systemTrashDir.resolve(path.fileName)
                Files.move(path, dest)
                SystemTrashOutcome.Moved(dest)
            },
        )
        backend = TestBackend()
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
        DownloadsRepository.freeSpaceHold = FreeSpaceHold(loadFloorGb = { null }, saveFloorGb = { _, _ -> })
        DownloadsRepository.onProfileReadyForTrip = {}
        DownloadsRepository.onStorageLimitBlocked = {}
        DownloadsRepository.ensureLoaded()
    }

    @AfterTest
    fun tear_down() {
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
        DownloadsRepository.connectionHold = realConnectionHold
        DownloadsRepository.autoDownloadLimits = realLimits
        DownloadsRepository.freeSpaceHold = realFreeSpaceHold
        DownloadsRepository.onProfileReadyForTrip = realOnProfileReadyForTrip
        DownloadsRepository.onStorageLimitBlocked = realOnBlocked
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun real_repository_connection_hold_storage_accounting_trash_skip_and_undo_restore() = runBlocking {
        val profileId = ProfileRepository.activeProfileId
        val connectionHold = ConnectionHold()
        DownloadsRepository.connectionHold = connectionHold
        val autoStore = AutoDownloadStore(MemoryAutoDownloadPayloads(), nowEpochMs = { now }) { profileId }
        autoStore.setStorageLimit(profileId, 1) // 1 GB auto storage limit

        DownloadsRepository.autoDownloadLimits = object : AutoDownloadLimits {
            override fun storageLimitBytes(): Long? = autoStore.storageLimitBytes()
            override val minFreeBytes: Long = 100L
        }

        val surpriseStore = SurpriseMeStore(MemorySurprisePayloads()) { profileId }
        lateinit var engine: SurpriseMeEngine
        val deleteAfterWatching = DeleteAfterWatching(
            store = autoStore,
            downloads = { DownloadsRepository.uiState.value.items },
            isWatchedToTheEnd = { false },
            isInPlayer = { false },
            hasLaterEpisode = { _, _ -> true },
            removeDownload = DownloadsRepository::removeWatchedAutoDownload,
            nowEpochMs = { now },
            removeDownloadWithUndo = DownloadsRepository::removeWatchedAutoDownloadWithUndo,
            usesUndoableTrash = { DownloadsRepository.usesUndoableSystemTrash },
            onSkipCommitted = { p, item -> engine.commitSkipFromRemoval(p, item) },
        )
        engine = SurpriseMeEngine(
            store = surpriseStore,
            isTraktConnected = { false },
            loadTraktRecommendations = { emptyList() },
            loadFallbackCandidates = {
                listOf(
                    SurpriseCandidate(
                        identity = SurprisePickIdentity("movie", "tt900"),
                        title = "Real Film",
                        reason = SurprisePickReason(SurprisePickSource.Library),
                    ),
                )
            },
            loadDetails = { _, _ ->
                MetaDetails(
                    id = "tt900",
                    type = "movie",
                    name = "Real Film",
                    releaseInfo = "2024",
                    runtime = "100 min",
                )
            },
            todayIsoDate = { "2026-12-05" },
            nowEpochMs = { now },
            downloads = { DownloadsRepository.uiState.value.items },
            seasonDefaults = { SeasonDownloadDefaults() },
            fetchStreams = { _, _, _ ->
                listOf(
                    StreamItem(
                        name = "1080p",
                        url = "https://cdn.example.com/real-film.mp4",
                        addonName = "Addon",
                        addonId = "addon:1",
                        behaviorHints = StreamBehaviorHints(videoSize = 400_000_000L),
                    ),
                )
            },
            prepareStream = { stream, _ -> stream },
            enqueuePick = { expectedProfile, _, meta, ep, stream ->
                DownloadsRepository.enqueueSurprisePick(
                    contentType = meta.type,
                    videoId = ep.videoId,
                    parentMetaId = meta.id,
                    parentMetaType = meta.type,
                    title = meta.name,
                    logo = null,
                    poster = null,
                    background = null,
                    seasonNumber = null,
                    episodeNumber = null,
                    episodeTitle = null,
                    episodeThumbnail = null,
                    stream = stream,
                    profileId = expectedProfile,
                )
            },
            hideOnTrakt = { _, _, _ -> TraktHideRecommendationResult.Hidden },
            scheduleSkipRemoval = { p, item, holdMs, preserveKeep, afterCancelEpoch, keptAtDecision ->
                deleteAfterWatching.scheduleSkipRemoval(p, item, holdMs, preserveKeep, afterCancelEpoch, keptAtDecision)
            },
            cancelSkipRemoval = { p, id -> deleteAfterWatching.cancelSkipRemoval(p, id) },
            runDueRemovals = { p -> deleteAfterWatching.runDue(p) },
            deleteScheduledNow = { p, id -> deleteAfterWatching.deleteNow(p, id) },
            autoStorageLimitBytes = { autoStore.storageLimitBytes() },
            autoDownloadBytes = { DownloadsRepository.autoDownloadBytes() },
            connectionHoldReason = { connectionHold.holdReasonFor(automatic = true) },
            keepDownload = { profile, downloadId -> deleteAfterWatching.keep(profile, downloadId) },
            isDownloadKept = { profile, downloadId ->
                autoStore.isKept(profile, downloadId) || autoStore.hasPendingKeep(profile, downloadId)
            },
            currentCancelEpoch = { autoStore.currentCancelEpoch() },
            wasRemovalCancelledAfter = { profile, downloadId, afterEpoch ->
                autoStore.wasRemovalCancelledAfter(profile, downloadId, afterEpoch)
            },
        )

        surpriseStore.setEnabled(profileId, true)
        engine.runCheck()

        val pick = surpriseStore.currentPicks(profileId).single()
        val downloadId = assertNotNull(pick.downloadId)
        val queuedItem = DownloadsRepository.uiState.value.items.single { it.id == downloadId }
        assertTrue(queuedItem.surprisePick)

        // Hotspot hold pauses the surprise download via real DownloadsRepository connectionHold!
        connectionHold.report(
            NetworkPathReport.Known(expensive = true, constrained = false, networkKey = "en0|192.168.1.1@aa:bb:cc:dd:ee:ff"),
        )
        val heldItem = DownloadsRepository.uiState.value.items.single { it.id == downloadId }
        assertEquals(DownloadStatus.Paused, heldItem.status)
        assertTrue(heldItem.pausedByConnection)

        // Leaving hotspot resumes it automatically.
        connectionHold.report(
            NetworkPathReport.Known(expensive = false, constrained = false, networkKey = "en0|192.168.1.1@aa:bb:cc:dd:ee:ff"),
        )
        assertEquals(DownloadStatus.Downloading, DownloadsRepository.uiState.value.items.single { it.id == downloadId }.status)

        // Complete the transfer with a real file on disk.
        val realFile = downloadsDir.resolve(queuedItem.fileName)
        realFile.writeText("video-bytes")
        val onSuccess = assertNotNull(backend.completions[downloadId])
        onSuccess(realFile.toUri().toString(), 400_000_000L)

        val completedItem = DownloadsRepository.uiState.value.items.single { it.id == downloadId }
        assertEquals(DownloadStatus.Completed, completedItem.status)
        assertEquals(400_000_000L, DownloadsRepository.autoDownloadBytes())

        // Skip it -> wait for short delay -> real file moves to systemTrashDir and Undo entry is recorded.
        assertNotNull(engine.skipPick(profileId, pick.pickKey))
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        engine.processDueSkips(profileId)

        assertFalse(realFile.exists())
        assertTrue(systemTrashDir.resolve(queuedItem.fileName).exists())
        assertNull(DownloadsRepository.uiState.value.items.firstOrNull { it.id == downloadId })
        val deletedEntry = autoStore.recentlyDeleted.value.single()
        assertEquals(DeletedDownloadReason.Skipped, deletedEntry.reason)
        assertTrue(deletedEntry.canUndo)

        // Undo from Recently deleted restores the real file back from Trash!
        assertEquals(UndoTrashResult.Restored, undoDeletedWatchedDownload(profileId, deletedEntry, autoStore))
        assertTrue(realFile.exists())
        assertFalse(systemTrashDir.resolve(queuedItem.fileName).exists())
        assertEquals(DownloadStatus.Completed, DownloadsRepository.uiState.value.items.single { it.id == downloadId }.status)
    }

    private class MovieRun(
        val profileId: Int,
        val autoStore: AutoDownloadStore,
        val surpriseStore: SurpriseMeStore,
        val engine: SurpriseMeEngine,
        val deleteAfterWatching: DeleteAfterWatching,
    )

    private fun startMovie(movieId: String, title: String, bytes: Long = 1_000_000L): MovieRun {
        val profileId = ProfileRepository.activeProfileId
        val connectionHold = ConnectionHold()
        DownloadsRepository.connectionHold = connectionHold
        val autoStore = AutoDownloadStore(MemoryAutoDownloadPayloads(), nowEpochMs = { now }) { profileId }
        autoStore.setStorageLimit(profileId, 1)
        DownloadsRepository.autoDownloadLimits = object : AutoDownloadLimits {
            override fun storageLimitBytes(): Long? = autoStore.storageLimitBytes()
            override val minFreeBytes: Long = 100L
        }
        val surpriseStore = SurpriseMeStore(MemorySurprisePayloads()) { profileId }
        lateinit var engine: SurpriseMeEngine
        val deleteAfterWatching = DeleteAfterWatching(
            store = autoStore,
            downloads = { DownloadsRepository.uiState.value.items },
            isWatchedToTheEnd = { false },
            isInPlayer = { false },
            hasLaterEpisode = { _, _ -> true },
            removeDownload = DownloadsRepository::removeWatchedAutoDownload,
            nowEpochMs = { now },
            removeDownloadWithUndo = DownloadsRepository::removeWatchedAutoDownloadWithUndo,
            usesUndoableTrash = { DownloadsRepository.usesUndoableSystemTrash },
            onSkipCommitted = { p, item -> engine.commitSkipFromRemoval(p, item) },
        )
        engine = SurpriseMeEngine(
            store = surpriseStore,
            isTraktConnected = { false },
            loadTraktRecommendations = { emptyList() },
            loadFallbackCandidates = {
                listOf(
                    SurpriseCandidate(
                        identity = SurprisePickIdentity("movie", movieId),
                        title = title,
                        reason = SurprisePickReason(SurprisePickSource.Library),
                    ),
                )
            },
            loadDetails = { _, _ ->
                MetaDetails(id = movieId, type = "movie", name = title, releaseInfo = "2024", runtime = "100 min")
            },
            todayIsoDate = { "2026-12-05" },
            nowEpochMs = { now },
            downloads = { DownloadsRepository.uiState.value.items },
            seasonDefaults = { SeasonDownloadDefaults() },
            fetchStreams = { _, _, _ ->
                listOf(
                    StreamItem(
                        name = "1080p",
                        url = "https://cdn.example.com/$movieId.mp4",
                        addonName = "Addon",
                        addonId = "addon:1",
                        behaviorHints = StreamBehaviorHints(videoSize = bytes),
                    ),
                )
            },
            prepareStream = { stream, _ -> stream },
            enqueuePick = { expectedProfile, _, meta, _, stream ->
                DownloadsRepository.enqueueSurprisePick(
                    contentType = meta.type,
                    videoId = meta.id,
                    parentMetaId = meta.id,
                    parentMetaType = meta.type,
                    title = meta.name,
                    logo = null,
                    poster = null,
                    background = null,
                    seasonNumber = null,
                    episodeNumber = null,
                    episodeTitle = null,
                    episodeThumbnail = null,
                    stream = stream,
                    profileId = expectedProfile,
                )
            },
            hideOnTrakt = { _, _, _ -> TraktHideRecommendationResult.Hidden },
            scheduleSkipRemoval = { p, item, holdMs, preserveKeep, afterCancelEpoch, keptAtDecision ->
                deleteAfterWatching.scheduleSkipRemoval(p, item, holdMs, preserveKeep, afterCancelEpoch, keptAtDecision)
            },
            cancelSkipRemoval = { p, id -> deleteAfterWatching.cancelSkipRemoval(p, id) },
            runDueRemovals = { p -> deleteAfterWatching.runDue(p) },
            deleteScheduledNow = { p, id -> deleteAfterWatching.deleteNow(p, id) },
            autoStorageLimitBytes = { autoStore.storageLimitBytes() },
            autoDownloadBytes = { DownloadsRepository.autoDownloadBytes() },
            connectionHoldReason = { connectionHold.holdReasonFor(automatic = true) },
            keepDownload = { profile, downloadId -> deleteAfterWatching.keep(profile, downloadId) },
            isDownloadKept = { profile, downloadId ->
                autoStore.isKept(profile, downloadId) || autoStore.hasPendingKeep(profile, downloadId)
            },
            currentCancelEpoch = { autoStore.currentCancelEpoch() },
            wasRemovalCancelledAfter = { profile, downloadId, afterEpoch ->
                autoStore.wasRemovalCancelledAfter(profile, downloadId, afterEpoch)
            },
        )
        surpriseStore.setEnabled(profileId, true)
        return MovieRun(profileId, autoStore, surpriseStore, engine, deleteAfterWatching)
    }

    @Test
    fun keep_during_the_skip_hold_leaves_the_real_file_in_place() = runBlocking {
        val run = startMovie("tt910", "Kept On Disk")
        run.engine.runCheck()
        val pick = run.surpriseStore.currentPicks(run.profileId).single()
        val downloadId = assertNotNull(pick.downloadId)
        val item = DownloadsRepository.uiState.value.items.single { it.id == downloadId }
        val realFile = downloadsDir.resolve(item.fileName)
        realFile.writeText("video-bytes")
        assertNotNull(backend.completions[downloadId]).invoke(realFile.toUri().toString(), 1_000_000L)
        assertEquals(DownloadStatus.Completed, DownloadsRepository.uiState.value.items.single { it.id == downloadId }.status)

        assertNotNull(run.engine.skipPick(run.profileId, pick.pickKey))
        run.deleteAfterWatching.keep(run.profileId, downloadId)
        now += DeleteAfterWatching.DefaultSkipHoldMs + 1L
        run.engine.processDueSkips(run.profileId)

        assertTrue(realFile.exists())
        assertFalse(systemTrashDir.resolve(item.fileName).exists())
        assertEquals(DownloadStatus.Completed, DownloadsRepository.uiState.value.items.single { it.id == downloadId }.status)
        assertTrue(run.autoStore.isKept(run.profileId, downloadId))
        assertEquals(SurprisePickStatus.Kept, run.surpriseStore.currentPicks(run.profileId).single().status)
    }

    @Test
    fun a_late_cancel_puts_the_finished_file_back_beside_its_entry() = runBlocking {
        val run = startMovie("tt913", "Finished During Skip")
        run.engine.runCheck()
        val downloadId = assertNotNull(run.surpriseStore.currentPicks(run.profileId).single().downloadId)
        val item = DownloadsRepository.uiState.value.items.single { it.id == downloadId }
        val realFile = downloadsDir.resolve(item.fileName)
        realFile.writeText("video-bytes")
        assertNotNull(backend.completions[downloadId]).invoke(realFile.toUri().toString(), 1_000_000L)
        assertEquals(DownloadStatus.Completed, DownloadsRepository.uiState.value.items.single { it.id == downloadId }.status)
        val trashedCopy = systemTrashDir.resolve(item.fileName)
        var seenInTrash = false

        val result = DownloadsRepository.deleteDownload(
            downloadId,
            stillWanted = {
                if (trashedCopy.exists()) seenInTrash = true
                !seenInTrash || realFile.exists()
            },
            restoreFileIfUnwanted = true,
        )

        assertEquals(DownloadDeleteResult.NotMoved, result)
        assertTrue(seenInTrash, "the finished file reached the Trash before the cancel")
        assertTrue(realFile.exists(), "the finished file is back in its folder")
        assertEquals("video-bytes", realFile.readText())
        assertFalse(trashedCopy.exists())
        val restored = DownloadsRepository.uiState.value.items.single { it.id == downloadId }
        assertEquals(DownloadStatus.Completed, restored.status)
        assertEquals(realFile.toUri().toString(), restored.localFileUri)
    }

    @Test
    fun a_failed_surprise_download_with_no_partial_can_be_replaced() = runBlocking {
        val run = startMovie("tt911", "Retry Film")
        run.engine.runCheck()
        val firstId = assertNotNull(run.surpriseStore.currentPicks(run.profileId).single().downloadId)
        assertEquals(DownloadStatus.Downloading, DownloadsRepository.uiState.value.items.single { it.id == firstId }.status)
        assertNotNull(backend.failures[firstId]).invoke("HTTP 404")
        val failed = DownloadsRepository.uiState.value.items.single { it.id == firstId }
        assertEquals(DownloadStatus.Failed, failed.status)
        assertEquals(0L, failed.downloadedBytes)
        assertFalse(failed.hasTripPartial)

        run.engine.runCheck()
        assertTrue(run.surpriseStore.currentPicks(run.profileId).isEmpty())
        assertEquals(firstId, DownloadsRepository.uiState.value.items.single().id)

        now += 3_600_000L + 1L
        run.engine.runCheck()
        val replaced = DownloadsRepository.uiState.value.items.single()
        assertTrue(replaced.id != firstId)
        assertTrue(replaced.surprisePick)
        assertEquals(DownloadStatus.Downloading, replaced.status)
        assertEquals(replaced.id, run.surpriseStore.currentPicks(run.profileId).single().downloadId)
    }

    @Test
    fun a_failed_surprise_download_with_a_partial_is_not_replaced() = runBlocking {
        val bytes = 1_000_000L
        val run = startMovie("tt912", "Partial Film", bytes)
        run.engine.runCheck()
        val downloadId = assertNotNull(run.surpriseStore.currentPicks(run.profileId).single().downloadId)
        assertNotNull(backend.progress[downloadId]).invoke(1_000L, bytes)
        assertNotNull(backend.failures[downloadId]).invoke("HTTP 404")
        val failed = DownloadsRepository.uiState.value.items.single { it.id == downloadId }
        assertEquals(DownloadStatus.Failed, failed.status)
        assertEquals(1_000L, failed.downloadedBytes)
        assertTrue(failed.hasTripPartial)

        run.engine.runCheck()
        assertEquals(downloadId, run.surpriseStore.currentPicks(run.profileId).single().downloadId)
        assertNull(
            DownloadsRepository.enqueueSurprisePick(
                contentType = "movie",
                videoId = "tt912",
                parentMetaId = "tt912",
                parentMetaType = "movie",
                title = "Partial Film",
                logo = null,
                poster = null,
                background = null,
                seasonNumber = null,
                episodeNumber = null,
                episodeTitle = null,
                episodeThumbnail = null,
                stream = StreamItem(
                    name = "1080p",
                    url = "https://cdn.example.com/tt912.mp4",
                    addonName = "Addon",
                    addonId = "addon:1",
                    behaviorHints = StreamBehaviorHints(videoSize = bytes),
                ),
                profileId = run.profileId,
            ),
        )
        val kept = DownloadsRepository.uiState.value.items.single()
        assertEquals(downloadId, kept.id)
        assertEquals(1_000L, kept.downloadedBytes)
        assertEquals(1, DownloadsRepository.uiState.value.items.size)
    }

    @Test
    fun a_failed_download_the_user_started_is_not_replaced() = runBlocking {
        val run = startMovie("tt913", "Manual Film")
        val started = DownloadsRepository.enqueueFromStream(
            contentType = "movie",
            videoId = "tt913",
            parentMetaId = "tt913",
            parentMetaType = "movie",
            title = "Manual Film",
            logo = null,
            poster = null,
            background = null,
            seasonNumber = null,
            episodeNumber = null,
            episodeTitle = null,
            episodeThumbnail = null,
            stream = StreamItem(
                name = "1080p",
                url = "https://cdn.example.com/tt913.mp4",
                addonName = "Addon",
                addonId = "addon:1",
                behaviorHints = StreamBehaviorHints(videoSize = 1_000_000L),
            ),
        )
        assertEquals(DownloadEnqueueResult.Started, started)
        val manualId = DownloadsRepository.uiState.value.items.single().id
        assertFalse(DownloadsRepository.uiState.value.items.single().surprisePick)
        assertNotNull(backend.failures[manualId]).invoke("HTTP 404")
        assertEquals(DownloadStatus.Failed, DownloadsRepository.uiState.value.items.single().status)

        run.engine.runCheck()
        now += 3_600_000L + 1L
        run.engine.runCheck()

        val only = DownloadsRepository.uiState.value.items.single()
        assertEquals(manualId, only.id)
        assertFalse(only.surprisePick)
        assertEquals(DownloadStatus.Failed, only.status)
        assertTrue(run.surpriseStore.currentPicks(run.profileId).isEmpty())
    }
}
