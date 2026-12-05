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
        override val supportsWatchedCleanup: Boolean = true
        val starts = mutableListOf<DownloadPlatformRequest>()
        val completions = mutableMapOf<String, (String, Long?) -> Unit>()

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
            scheduleSkipRemoval = { p, item, holdMs -> deleteAfterWatching.scheduleSkipRemoval(p, item, holdMs) },
            cancelSkipRemoval = { p, id -> deleteAfterWatching.cancelSkipRemoval(p, id) },
            runDueRemovals = { p -> deleteAfterWatching.runDue(p) },
            deleteScheduledNow = { p, id -> deleteAfterWatching.deleteNow(p, id) },
            autoStorageLimitBytes = { autoStore.storageLimitBytes() },
            autoDownloadBytes = { DownloadsRepository.autoDownloadBytes() },
            connectionHoldReason = { connectionHold.holdReasonFor(automatic = true) },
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
}
