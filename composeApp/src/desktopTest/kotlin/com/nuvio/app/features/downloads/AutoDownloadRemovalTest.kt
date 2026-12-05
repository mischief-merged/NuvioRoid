package com.nuvio.app.features.downloads

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.io.path.readText
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutoDownloadRemovalTest {
    /** Keeps the stored payload in memory. Files live in a temporary folder that the test owns. */
    private inner class FakeBackend : DownloadsBackend {
        var payload: String? = null
        var trashWorks = true
        override val usesSystemTrash: Boolean get() = trash.usesSystemTrash
        var afterSave: () -> Unit = {}
        val trashed = mutableListOf<String>()

        override fun loadPayload(): String? = payload

        override fun savePayload(payload: String) {
            this.payload = payload
            afterSave()
        }

        override fun restoreItem(item: DownloadItem): DownloadItem = item

        override fun start(
            request: DownloadPlatformRequest,
            onProgress: (downloadedBytes: Long, totalBytes: Long?) -> Unit,
            onSuccess: (localFileUri: String, totalBytes: Long?) -> Unit,
            onFailure: (message: String) -> Unit,
            onPaused: () -> Unit,
        ): DownloadsTaskHandle {
            finish[request.item.episodeNumber] = onSuccess
            return object : DownloadsTaskHandle {
                override fun cancel() = Unit
            }
        }

        override fun removeFile(localFileUri: String?): Boolean = true

        override fun removePartialFile(destinationFileName: String): Boolean = true

        override fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? = localFileUri

        override fun trashFile(localFileUri: String): Boolean {
            trashed += localFileUri
            return trashWorks && trash.moveAway(localFileUri)
        }

        override fun trashWatchedFile(localFileUri: String, stillWanted: () -> Boolean): AutoDownloadRemovalResult {
            trashed += localFileUri
            return if (trashWorks) trash.moveWatchedAway(localFileUri, stillWanted) else AutoDownloadRemovalResult.NotMoved
        }

        override fun isSameFile(firstFileUri: String, secondFileUri: String): Boolean =
            trash.isSameFile(firstFileUri, secondFileUri)
    }

    private val showId = "removal-test"
    private val ruleKey = autoDownloadRuleKey("series", showId)
    private val finish = mutableMapOf<Int?, (String, Long?) -> Unit>()
    private val backend = FakeBackend()
    private val realBackend = DownloadsRepository.backend
    private lateinit var folder: Path
    private lateinit var downloadsDir: Path
    private lateinit var trash: DesktopDownloadsTrash
    private lateinit var systemTrashDir: Path
    private var afterTrashMove: () -> Unit = {}

    @BeforeTest
    fun use_an_empty_in_memory_repository_and_a_temporary_downloads_folder() {
        folder = Files.createTempDirectory("nuvio-removal-test").toRealPath()
        downloadsDir = folder.resolve("downloads").createDirectories()
        systemTrashDir = folder.resolve("system-trash").createDirectories()
        trash = DesktopDownloadsTrash(downloadsDir = { downloadsDir }, systemTrash = { file ->
            Files.move(file.toPath(), systemTrashDir.resolve(file.name))
            afterTrashMove()
            true
        })
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
        DownloadsRepository.ensureLoaded()
    }

    @AfterTest
    fun restore_the_real_repository() {
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
        folder.toFile().deleteRecursively()
    }

    /** Queues an episode and finishes it with a file in the downloads folder. Returns the file. */
    private fun download(episode: Int, automatic: Boolean, file: Path = downloadsDir.resolve("episode-$episode.mkv")): Path {
        DownloadsRepository.enqueueFromStream(
            contentType = "series",
            videoId = "$showId:1:$episode",
            parentMetaId = showId,
            parentMetaType = "series",
            title = "Show",
            logo = null,
            poster = null,
            background = null,
            seasonNumber = 1,
            episodeNumber = episode,
            episodeTitle = null,
            episodeThumbnail = null,
            stream = testStream("https://example.com/$episode.mp4"),
            autoDownloadRuleKey = ruleKey.takeIf { automatic },
            // A download the user starts by choosing a source replaces what is there; an automatic one never does.
            userChoseReplacement = !automatic,
        )
        if (!file.exists()) file.writeText("video $episode")
        finish.getValue(episode)(file.toUri().toString(), 7)
        return file
    }

    private fun item(episode: Int) = DownloadsRepository.uiState.value.items.firstOrNull { it.episodeNumber == episode }

    private fun remove(episode: Int) = DownloadsRepository.removeWatchedAutoDownload(item(episode)!!.id, ruleKey)

    private fun heldFiles() = downloadsDir.resolve(DesktopDownloadsTrash.HoldingFolderName).toFile().list().orEmpty()
        .filter { it != DesktopDownloadsTrash.IndexFileName }

    private fun restoreCopies(vararg copies: DownloadItem) {
        DownloadsRepository.clearLocalState()
        backend.payload = DownloadsCodec.encode(copies.toList(), null)
        DownloadsRepository.ensureLoaded()
    }

    private fun randomEngine(store: AutoDownloadStore, queued: MutableList<Int>) = AutoDownloadEngine(
        store = store,
        loadEpisodes = { (1..8).map { testEpisode(it, showId = showId) } },
        isWatched = { _, _ -> true },
        downloads = DownloadsRepository::itemsForAutoDownload,
        seasonDefaults = { SeasonDownloadDefaults() },
        startBatch = { request ->
            queued += request.episodes.map { it.episodeNumber }
            SeasonBatchStart.Started
        },
        cancelBatch = { _, _ -> },
        nowEpochMs = { 100L },
        pickRandomEpisode = { it.first() },
    )

    @Test
    fun a_failed_hand_removal_keeps_its_random_pick_during_the_save_and_after_rollback() {
        val file = downloadsDir.resolve("random.mkv").also { it.writeText("video") }
        val copy = testDownload(1, DownloadStatus.Completed, showId = showId, localFileUri = file.toUri().toString())
        restoreCopies(copy)
        val payloads = MemoryAutoDownloadPayloads()
        val store = AutoDownloadStore(payloads) { 1 }
        store.upsert(1, testRule(showId = showId).copy(
            mix = AutoDownloadMix(randomRewatch = 1), randomEpisodeKeys = listOf("1|1"), randomHistory = listOf("1|1"),
        ))
        val queued = mutableListOf<Int>()
        val engine = randomEngine(store, queued)
        runBlocking { engine.runCheck() }
        assertTrue(queued.isEmpty())
        assertTrue(engine.onDeletedByUser(1, copy))
        val wanted = store.currentRules().single()
        assertEquals(listOf("1|1"), wanted.randomEpisodeKeys)
        val savedWithoutRow = CountDownLatch(1)
        val release = CountDownLatch(1)
        val checkStarted = CountDownLatch(1)
        val checkFinished = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val result = AtomicReference<DownloadDeleteResult?>()
        val needsRefill = AtomicReference<List<String>?>()
        backend.trashWorks = false
        backend.afterSave = {
            if (DownloadsRepository.uiState.value.items.isEmpty()) {
                savedWithoutRow.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
        }
        val removal = thread(isDaemon = true) {
            runCatching { result.set(DownloadsRepository.deleteDownload(copy.id)) }.onFailure { failure.set(it) }
        }
        var checking: Thread? = null
        try {
            assertTrue(savedWithoutRow.await(5, TimeUnit.SECONDS))
            checking = thread(isDaemon = true) {
                checkStarted.countDown()
                try {
                    needsRefill.set(engine.rulesNeedingRandomRefill(1))
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    checkFinished.countDown()
                }
            }
            assertTrue(checkStarted.await(5, TimeUnit.SECONDS))
            assertFalse(checkFinished.await(100, TimeUnit.MILLISECONDS), "A rule check must wait for the removal outcome")
            assertEquals(wanted, store.currentRules().single())
        } finally {
            release.countDown()
            removal.join(5_000)
            checking?.join(5_000)
            backend.afterSave = {}
        }
        assertFalse(removal.isAlive)
        assertFalse(checking?.isAlive == true)
        failure.get()?.let { throw it }
        assertEquals(DownloadDeleteResult.NotMoved, result.get())
        assertEquals(emptyList(), needsRefill.get())
        runBlocking { engine.runCheck() }
        assertEquals(wanted, store.currentRules().single())
        assertEquals(wanted, AutoDownloadStore(payloads) { 1 }.currentRules().single())
        assertTrue(queued.isEmpty())
        assertEquals("video", file.readText())
        assertEquals(copy.id, DownloadsRepository.itemsForAutoDownload().single().id)
        backend.trashWorks = true
        assertTrue(engine.onDeletedByUser(1, copy))
        assertEquals(DownloadDeleteResult.Removed, DownloadsRepository.deleteDownload(copy.id))
        runBlocking { engine.runCheck() }
        assertEquals(listOf("1|2"), store.currentRules().single().randomEpisodeKeys)
        assertEquals(listOf(2), queued)
        assertFalse(file.exists())
        assertEquals("video", systemTrashDir.resolve(file.fileName).readText())
    }

    @Test
    fun deleting_one_real_copy_keeps_the_pick_until_the_last_copy_goes_to_trash() {
        val file = downloadsDir.resolve("shared.mkv").also { it.writeText("video") }
        val automatic = testDownload(1, DownloadStatus.Completed, showId = showId,
            ruleKey = ruleKey, localFileUri = file.toUri().toString())
        val manual = automatic.copy(id = "another-copy", autoDownloadRuleKey = null)
        restoreCopies(automatic, manual)
        val store = AutoDownloadStore(MemoryAutoDownloadPayloads()) { 1 }
        store.upsert(1, testRule(showId = showId).copy(
            mix = AutoDownloadMix(randomRewatch = 1), randomEpisodeKeys = listOf("1|1"), randomHistory = listOf("1|1"),
        ))
        val queued = mutableListOf<Int>()
        val engine = randomEngine(store, queued)
        runBlocking { engine.runCheck() }
        assertTrue(engine.onDeletedByUser(1, automatic))
        assertEquals(DownloadDeleteResult.Removed, DownloadsRepository.deleteDownload(automatic.id))
        runBlocking { engine.runCheck() }
        assertEquals(listOf("1|1"), store.currentRules().single().randomEpisodeKeys)
        assertEquals(listOf("1|1"), store.currentRules().single().randomHistory)
        assertEquals(manual.id, DownloadsRepository.itemsForAutoDownload().single().id)
        assertTrue(queued.isEmpty())
        assertTrue(backend.trashed.isEmpty())
        assertEquals("video", file.readText())
        assertTrue(engine.onDeletedByUser(1, manual))
        assertEquals(DownloadDeleteResult.Removed, DownloadsRepository.deleteDownload(manual.id))
        runBlocking { engine.runCheck() }
        assertEquals(listOf("1|2"), store.currentRules().single().randomEpisodeKeys)
        assertEquals(listOf(2), queued)
        assertFalse(file.exists())
        assertEquals("video", systemTrashDir.resolve(file.fileName).readText())
    }

    @Test
    fun a_random_rewatch_of_the_last_episode_moves_the_real_file_to_trash_and_refills() {
        val file = download(8, automatic = true)
        val payloads = MemoryAutoDownloadPayloads()
        val store = AutoDownloadStore(payloads) { 1 }
        store.upsert(1, testRule(showId = showId).copy(
            mix = AutoDownloadMix(randomRewatch = 1), deleteAfterWatching = true,
            randomEpisodeKeys = listOf("1|8"), randomHistory = listOf("1|8"),
            ownedEpisodeKeys = setOf("1|8"),
        ))
        val feature = DeleteAfterWatching(
            store, { DownloadsRepository.uiState.value.items }, { true }, { false },
            { _, _ -> false }, DownloadsRepository::removeWatchedAutoDownload,
            nowEpochMs = { 100L }, holdMs = 0L,
        )
        assertTrue(feature.onLocalPlaybackCompleted(1, item(8)!!))
        assertTrue(AutoDownloadStore(payloads) { 1 }.removals(1).single().randomRewatch)
        assertEquals(AutoDownloadRemovalOutcome.Removed, feature.runDue(1).values.single())
        assertFalse(file.exists())
        assertEquals("video 8", systemTrashDir.resolve(file.fileName).readText())
        assertNull(item(8))
        val restarted = AutoDownloadStore(payloads) { 1 }.currentRules().single()
        val refilled = refillRandomEpisodes(restarted, (1..8).map { testEpisode(it, showId = showId) },
            { true }, DownloadsRepository.uiState.value.items, pick = { it.first() })
        assertEquals(listOf("1|1"), refilled.randomEpisodeKeys)
        assertEquals(listOf(1), planAutoDownload(refilled, (1..8).map { testEpisode(it, showId = showId) },
            { true }, emptyList()).toDownload.map { it.episodeNumber })
    }

    @Test
    fun next_and_latest_mix_finales_keep_the_real_file_until_a_later_episode_is_known() {
        for ((index, mix) in listOf(AutoDownloadMix(nextUnwatched = 1), AutoDownloadMix(latestReleased = 1)).withIndex()) {
            val episode = index + 1
            val file = download(episode, automatic = true)
            val store = AutoDownloadStore(MemoryAutoDownloadPayloads()) { 1 }
            store.upsert(1, testRule(showId = showId).copy(mix = mix, deleteAfterWatching = true))
            var later: Boolean? = false
            val feature = DeleteAfterWatching(
                store, { DownloadsRepository.uiState.value.items }, { true }, { false },
                { _, _ -> later }, DownloadsRepository::removeWatchedAutoDownload,
                nowEpochMs = { 100L }, holdMs = 0L,
            )
            assertTrue(feature.onLocalPlaybackCompleted(1, item(episode)!!))
            for (knownLater in listOf(false, null)) {
                later = knownLater
                assertEquals(AutoDownloadRemovalOutcome.LastEpisode, feature.runDue(1).values.single())
                assertEquals("video $episode", file.readText())
                assertFalse(systemTrashDir.resolve(file.fileName).exists())
                assertEquals(DownloadStatus.Completed, item(episode)?.status)
            }
            later = true
            assertEquals(AutoDownloadRemovalOutcome.Removed, feature.runDue(1).values.single())
            assertFalse(file.exists())
            assertEquals("video $episode", systemTrashDir.resolve(file.fileName).readText())
            assertNull(item(episode))
        }
    }

    @Test
    fun a_manual_download_uses_the_same_trash_step_with_no_rule_key() {
        val file = download(1, automatic = false)
        val result = DownloadsRepository.removeWatchedAutoDownload(item(1)!!.id, null)
        assertEquals(AutoDownloadRemovalResult.Removed, result)
        assertEquals(listOf(file.toUri().toString()), backend.trashed)
        assertFalse(file.exists())
        assertTrue(heldFiles().isEmpty())
        assertTrue(systemTrashDir.resolve(file.fileName).exists())
        assertNull(item(1))
    }

    @Test
    fun a_manual_removal_is_left_alone_when_the_last_check_says_keep() {
        val file = download(1, automatic = false)
        assertEquals(AutoDownloadRemovalResult.Changed, DownloadsRepository.removeWatchedAutoDownload(item(1)!!.id, null) { false })
        assertTrue(file.exists())
        assertTrue(backend.trashed.isEmpty())
    }

    @Test
    fun watched_downloads_are_left_alone_without_system_trash() {
        val file = download(1, automatic = false)
        trash = DesktopDownloadsTrash(downloadsDir = { downloadsDir }, systemTrash = null)
        assertEquals(AutoDownloadRemovalResult.NotMoved, DownloadsRepository.removeWatchedAutoDownload(item(1)!!.id, null))
        assertTrue(file.exists())
        assertTrue(backend.trashed.isEmpty())
        assertTrue(heldFiles().isEmpty())
        assertEquals(DownloadStatus.Completed, item(1)?.status)
    }

    @Test
    fun keep_after_the_last_check_during_the_list_save_keeps_the_file_and_record() =
        cancelDuringRemoval(afterMove = false) { store, id -> store.keep(1, id) }

    @Test
    fun off_after_the_last_check_during_the_list_save_keeps_the_file_and_record() =
        cancelDuringRemoval(afterMove = false) { store, _ -> store.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.Off) }

    @Test
    fun automatic_only_after_the_last_check_keeps_a_manual_file_and_record() =
        cancelDuringRemoval(afterMove = false) { store, _ -> store.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.AutomaticOnly) }

    @Test
    fun keep_after_the_trash_move_restores_the_file_and_record() =
        cancelDuringRemoval(afterMove = true) { store, id -> store.keep(1, id) }

    @Test
    fun off_after_the_trash_move_restores_the_file_and_record() =
        cancelDuringRemoval(afterMove = true) { store, _ -> store.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.Off) }

    @Test
    fun automatic_only_after_the_trash_move_restores_a_manual_file_and_record() =
        cancelDuringRemoval(afterMove = true) { store, _ -> store.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.AutomaticOnly) }

    @Test
    fun turning_off_a_rule_during_the_list_save_keeps_the_file_and_record() =
        cancelDuringRemoval(afterMove = false, automatic = true) { store, _ -> store.remove(1, ruleKey) }

    @Test
    fun turning_off_a_rule_after_the_trash_move_restores_the_file_and_record() =
        cancelDuringRemoval(afterMove = true, automatic = true) { store, _ -> store.remove(1, ruleKey) }

    @Test
    fun turning_off_a_rules_removal_switch_during_the_list_save_keeps_the_file_and_record() =
        cancelDuringRemoval(afterMove = false, automatic = true) { store, _ ->
            store.upsert(1, testRule(showId = showId).copy(deleteAfterWatching = false))
        }

    @Test
    fun turning_off_a_rules_removal_switch_after_the_trash_move_restores_the_file_and_record() =
        cancelDuringRemoval(afterMove = true, automatic = true) { store, _ ->
            store.upsert(1, testRule(showId = showId).copy(deleteAfterWatching = false))
        }

    @Test
    fun saving_a_disabled_switch_signals_before_reading_the_rule_during_the_list_save() =
        cancelDuringRemoval(afterMove = false, automatic = true) { store, _ ->
            assertEquals(AutoDownloadSaveResult.Changed,
                saveAutoDownloadRule(store, 1, testRule(showId = showId).copy(deleteAfterWatching = false)))
        }

    @Test
    fun saving_a_disabled_switch_signals_before_reading_the_rule_after_the_move() =
        cancelDuringRemoval(afterMove = true, automatic = true) { store, _ ->
            assertEquals(AutoDownloadSaveResult.Changed,
                saveAutoDownloadRule(store, 1, testRule(showId = showId).copy(deleteAfterWatching = false)))
        }

    private fun cancelDuringRemoval(afterMove: Boolean, automatic: Boolean = false, change: (AutoDownloadStore, String) -> Unit) {
        val file = download(1, automatic = automatic)
        val original = item(1)!!
        val store = AutoDownloadStore(MemoryAutoDownloadPayloads()) { 1 }
        store.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.AllDownloads)
        if (automatic) store.upsert(1, testRule(showId = showId).copy(deleteAfterWatching = true))
        val feature = DeleteAfterWatching(
            store, { DownloadsRepository.uiState.value.items }, { true }, { false }, { _, _ -> true },
            DownloadsRepository::removeWatchedAutoDownload, { 0L }, holdMs = 0L,
        )
        assertTrue(feature.onLocalPlaybackCompleted(1, original))
        val failure = AtomicReference<Throwable?>()
        var worker: Thread? = null
        var interrupted = false
        val interrupt = {
            if (!interrupted) {
                interrupted = true
                // The record has already been saved without this item, after stillWanted was true.
                assertNull(item(1))
                assertEquals(!afterMove, file.exists())
                val unchanged = WatchedRemovalGuard.check { true }
                val started = CountDownLatch(1)
                worker = thread(isDaemon = true) {
                    started.countDown()
                    runCatching { change(store, original.id) }.onFailure { failure.set(it) }
                }
                assertTrue(started.await(5, TimeUnit.SECONDS))
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (unchanged() && System.nanoTime() < deadline) Thread.yield()
                assertFalse(unchanged(), "The change must signal cancellation before waiting for the lock")
            }
        }
        if (afterMove) afterTrashMove = interrupt else backend.afterSave = interrupt
        assertEquals(AutoDownloadRemovalOutcome.Cancelled, feature.runDue(1).values.single())
        worker?.join(5_000)
        assertFalse(worker?.isAlive ?: true)
        assertNull(failure.get())
        assertTrue(interrupted)
        assertEquals(original, item(1))
        assertEquals("video 1", file.readText())
        assertTrue(heldFiles().isEmpty())
        assertTrue(store.removals(1).isEmpty())
        assertTrue(store.recentlyDeleted.value.isEmpty())
        DownloadsRepository.clearLocalState()
        DownloadsRepository.ensureLoaded()
        assertEquals(original, item(1))
    }

    @Test
    fun opening_the_player_returns_on_the_ui_thread_while_another_thread_is_saving_removal() =
        openWhileRemovalIsPaused(afterMove = false)

    @Test
    fun opening_the_player_returns_on_the_ui_thread_while_another_thread_is_moving_the_file() =
        openWhileRemovalIsPaused(afterMove = true)

    private fun openWhileRemovalIsPaused(afterMove: Boolean) {
        val file = download(1, automatic = false)
        val original = item(1)!!
        val uri = file.toUri().toString()
        val paused = CountDownLatch(1)
        val release = CountDownLatch(1)
        val opened = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val result = AtomicReference<AutoDownloadRemovalResult?>()
        var intercepted = false
        val pause = {
            if (!intercepted) {
                intercepted = true
                paused.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
        }
        if (afterMove) afterTrashMove = pause else backend.afterSave = pause
        val removal = thread(isDaemon = true) {
            runCatching {
                result.set(DownloadsRepository.removeWatchedAutoDownload(original.id, null) { !AutoDownloads.isPlaying(original) })
            }.onFailure { failure.set(it) }
        }
        try {
            assertTrue(paused.await(5, TimeUnit.SECONDS))
            assertEquals(!afterMove, file.exists())
            SwingUtilities.invokeLater {
                try {
                    AutoDownloads.onLocalFileOpened(uri)
                } catch (error: Throwable) {
                    failure.set(error)
                } finally {
                    opened.countDown()
                }
            }
            assertTrue(opened.await(2, TimeUnit.SECONDS), "Opening must return before the removal lock is released")
            assertTrue(removal.isAlive)
            assertTrue(AutoDownloads.isPlaying(original), "Playback must be recorded while removal still holds the lock")
        } finally {
            release.countDown()
            removal.join(5_000)
            opened.await(5, TimeUnit.SECONDS)
            AutoDownloads.onLocalFileClosed(uri)
        }
        assertFalse(removal.isAlive)
        assertNull(failure.get())
        assertEquals(AutoDownloadRemovalResult.Changed, result.get())
        assertEquals(original, item(1))
        assertEquals("video 1", file.readText())
        assertTrue(heldFiles().isEmpty())
        DownloadsRepository.clearLocalState()
        DownloadsRepository.ensureLoaded()
        assertEquals(original, item(1))
    }

    @Test
    fun opening_the_player_during_the_list_save_keeps_the_file_and_record() =
        playbackChangesDuringRemoval(afterMove = false, progressChanged = false)

    @Test
    fun opening_the_player_after_the_move_restores_the_file_and_record() =
        playbackChangesDuringRemoval(afterMove = true, progressChanged = false)

    @Test
    fun changed_progress_during_the_list_save_keeps_the_file_and_record() =
        playbackChangesDuringRemoval(afterMove = false, progressChanged = true)

    @Test
    fun changed_progress_after_the_move_restores_the_file_and_record() =
        playbackChangesDuringRemoval(afterMove = true, progressChanged = true)

    private fun playbackChangesDuringRemoval(afterMove: Boolean, progressChanged: Boolean) {
        val file = download(1, automatic = false)
        val original = item(1)!!
        val store = AutoDownloadStore(MemoryAutoDownloadPayloads()) { 1 }
        store.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.AllDownloads)
        var watched = true
        val feature = DeleteAfterWatching(
            store, { DownloadsRepository.uiState.value.items }, { watched }, AutoDownloads::isPlaying, { _, _ -> true },
            DownloadsRepository::removeWatchedAutoDownload, { 0L }, holdMs = 0L,
        )
        feature.onLocalPlaybackCompleted(1, original)
        val interrupt = {
            if (progressChanged) watched = false else {
                AutoDownloads.onLocalFileOpened(file.toUri().toString())
                assertTrue(AutoDownloads.isPlaying(original), "Playback must still be found while the row is absent")
            }
        }
        if (afterMove) afterTrashMove = interrupt else backend.afterSave = interrupt
        try {
            assertEquals(AutoDownloadRemovalOutcome.Cancelled, feature.runDue(1).values.single())
        } finally {
            AutoDownloads.onLocalFileClosed(file.toUri().toString())
        }
        assertEquals(original, item(1))
        assertEquals("video 1", file.readText())
        assertTrue(heldFiles().isEmpty())
        assertTrue(store.recentlyDeleted.value.isEmpty())
    }

    @Test
    fun a_finished_automatic_download_is_moved_out_of_the_downloads_folder_and_dropped() {
        val file = download(1, automatic = true)

        assertEquals(AutoDownloadRemovalResult.Removed, remove(1))

        assertFalse(file.exists())
        assertTrue(heldFiles().isEmpty())
        assertTrue(systemTrashDir.resolve(file.fileName).exists())
        assertNull(item(1))
        DownloadsRepository.clearLocalState()
        DownloadsRepository.ensureLoaded()
        assertNull(item(1))
    }

    @Test
    fun a_download_the_user_started_is_never_removed() {
        val file = download(1, automatic = false)

        assertEquals(AutoDownloadRemovalResult.Changed, remove(1))

        assertTrue(file.exists())
        assertEquals(emptyList(), backend.trashed)
        assertEquals(DownloadStatus.Completed, item(1)?.status)
    }

    @Test
    fun a_download_that_was_replaced_by_the_user_after_the_decision_is_left_alone() {
        val file = download(1, automatic = true)
        val decidedFor = item(1)!!.id
        download(1, automatic = false, file = downloadsDir.resolve("again.mkv"))

        assertEquals(AutoDownloadRemovalResult.Changed, DownloadsRepository.removeWatchedAutoDownload(decidedFor, ruleKey))
        assertEquals(AutoDownloadRemovalResult.Changed, remove(1))

        assertEquals(emptyList(), backend.trashed)
        assertTrue(downloadsDir.resolve("again.mkv").exists())
        assertEquals(1, DownloadsRepository.uiState.value.items.size)
        assertTrue(file.exists() || heldFiles().isEmpty())
    }

    @Test
    fun a_download_that_is_not_finished_is_left_alone() {
        download(1, automatic = true)
        DownloadsRepository.enqueueFromStream(
            contentType = "series", videoId = "$showId:1:2", parentMetaId = showId, parentMetaType = "series",
            title = "Show", logo = null, poster = null, background = null, seasonNumber = 1, episodeNumber = 2,
            episodeTitle = null, episodeThumbnail = null, stream = testStream("https://example.com/2.mp4"),
            autoDownloadRuleKey = ruleKey,
        )

        assertEquals(AutoDownloadRemovalResult.Changed, remove(2))

        assertEquals(DownloadStatus.Downloading, item(2)?.status)
    }

    @Test
    fun a_file_that_another_download_also_uses_stays_and_only_the_entry_is_dropped() {
        val shared = download(1, automatic = true)
        download(2, automatic = false, file = shared)

        assertEquals(AutoDownloadRemovalResult.Removed, remove(1))

        assertTrue(shared.exists())
        assertEquals(emptyList(), backend.trashed)
        assertNull(item(1))
        assertEquals(DownloadStatus.Completed, item(2)?.status)
    }

    @Test
    fun a_shared_file_is_recognised_when_the_other_download_spells_its_address_differently() {
        val shared = download(1, automatic = true)
        Files.createSymbolicLink(folder.resolve("alias"), downloadsDir)
        download(2, automatic = false, file = folder.resolve("alias").resolve(shared.fileName))

        assertEquals(AutoDownloadRemovalResult.Removed, remove(1))

        assertTrue(shared.exists())
        assertEquals(emptyList(), backend.trashed)
        assertEquals(DownloadStatus.Completed, item(2)?.status)
    }

    @Test
    fun nothing_is_touched_when_the_removal_is_no_longer_wanted_at_the_last_moment() {
        val file = download(1, automatic = true)

        val result = DownloadsRepository.removeWatchedAutoDownload(item(1)!!.id, ruleKey, stillWanted = { false })

        assertEquals(AutoDownloadRemovalResult.Changed, result)
        assertTrue(file.exists())
        assertEquals(emptyList(), backend.trashed)
        assertEquals(DownloadStatus.Completed, item(1)?.status)
    }

    @Test
    fun a_file_that_cannot_be_moved_keeps_its_download() {
        val file = download(1, automatic = true)
        backend.trashWorks = false

        assertEquals(AutoDownloadRemovalResult.NotMoved, remove(1))

        assertTrue(file.exists())
        assertEquals(DownloadStatus.Completed, item(1)?.status)
    }

    @Test
    fun a_link_in_the_downloads_folder_that_points_outside_is_not_followed_and_nothing_is_removed() {
        val outside = folder.resolve("outside.mkv").also { it.writeText("not a download") }
        val link = downloadsDir.resolve("episode-1.mkv")
        Files.createSymbolicLink(link, outside)
        download(1, automatic = true, file = link)

        assertEquals(AutoDownloadRemovalResult.NotMoved, remove(1))

        assertTrue(outside.exists())
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(emptyList(), heldFiles())
        assertEquals(DownloadStatus.Completed, item(1)?.status)
    }

    @Test
    fun a_download_whose_file_is_already_gone_is_dropped() {
        val file = download(1, automatic = true)
        Files.delete(file)

        assertEquals(AutoDownloadRemovalResult.Removed, remove(1))

        assertNull(item(1))
    }

    @Test
    fun an_episode_played_to_the_end_is_found_by_its_file_and_removed_a_day_later_while_the_users_own_stays() {
        val payloads = MemoryAutoDownloadPayloads()
        val store = AutoDownloadStore(payloads) { 1 }
        store.upsert(1, AutoDownloadRule("series", showId, "Show", deleteAfterWatching = true))
        var now = 0L
        val feature = DeleteAfterWatching(
            store = store,
            downloads = { DownloadsRepository.uiState.value.items },
            isWatchedToTheEnd = { true },
            isInPlayer = { false },
            hasLaterEpisode = { _, _ -> true },
            removeDownload = DownloadsRepository::removeWatchedAutoDownload,
            nowEpochMs = { now },
        )
        val automatic = download(1, automatic = true)
        val own = download(2, automatic = false)

        val playedAutomatic = DownloadsRepository.findCompletedDownloadByLocalFile("file://${automatic.toUri().path}")
        val playedOwn = DownloadsRepository.findCompletedDownloadByLocalFile(own.toUri().toString())
        assertEquals(item(1)?.id, playedAutomatic?.id)
        assertTrue(feature.onLocalPlaybackCompleted(1, playedAutomatic!!))
        assertFalse(feature.onLocalPlaybackCompleted(1, playedOwn!!))
        now = DeleteAfterWatching.DefaultHoldMs
        feature.runDue(1)

        assertFalse(automatic.exists())
        assertNull(item(1))
        assertTrue(own.exists())
        assertEquals(DownloadStatus.Completed, item(2)?.status)
    }

    @Test
    fun undo_keep_restores_removal_that_still_uses_only_system_trash() {
        var now = 0L
        val store = AutoDownloadStore(MemoryAutoDownloadPayloads(), nowEpochMs = { now }) { 1 }
        store.setDeleteAfterWatchingMode(1, DeleteAfterWatchingMode.AllDownloads)
        val feature = DeleteAfterWatching(
            store = store,
            downloads = { DownloadsRepository.uiState.value.items },
            isWatchedToTheEnd = { true },
            isInPlayer = { false },
            hasLaterEpisode = { _, _ -> true },
            removeDownload = DownloadsRepository::removeWatchedAutoDownload,
            nowEpochMs = { now },
        )
        val file = download(1, automatic = false)
        val id = item(1)!!.id
        assertTrue(feature.onLocalPlaybackCompleted(1, item(1)!!))
        feature.keep(1, id)
        now = DeleteAfterWatching.DefaultHoldMs + 1_000L
        feature.undoKeep(1, id)
        assertTrue(feature.runDue(1).isEmpty())

        now += DeleteAfterWatching.DefaultHoldMs
        val realTrash = trash
        trash = DesktopDownloadsTrash(downloadsDir = { downloadsDir }, systemTrash = null)
        assertEquals(AutoDownloadRemovalOutcome.NotMoved, feature.runDue(1).values.single())
        assertTrue(file.exists())
        assertTrue(heldFiles().isEmpty())

        trash = realTrash
        assertEquals(AutoDownloadRemovalOutcome.Removed, feature.runDue(1).values.single())
        assertFalse(file.exists())
        assertTrue(heldFiles().isEmpty())
        assertTrue(systemTrashDir.resolve(file.fileName).exists())
    }

    @Test
    fun keep_cancelling_an_in_flight_removal_preserves_the_schedule_for_undo_keep_after_restart() {
        var now = 1_000L
        val payloads = MemoryAutoDownloadPayloads()
        val removalInFlight = CountDownLatch(1)
        val keepSignalled = CountDownLatch(1)
        val removalCancelled = CountDownLatch(1)
        val store = AutoDownloadStore(
            payloads = payloads,
            nowEpochMs = { now },
            afterSignallingKeep = {
                keepSignalled.countDown()
                check(removalCancelled.await(5, TimeUnit.SECONDS))
            },
        ) { 1 }
        store.upsert(1, AutoDownloadRule("series", showId, "Show", deleteAfterWatching = true))
        val feature = DeleteAfterWatching(
            store = store,
            downloads = { DownloadsRepository.uiState.value.items },
            isWatchedToTheEnd = { true },
            isInPlayer = { false },
            hasLaterEpisode = { _, _ -> true },
            removeDownload = DownloadsRepository::removeWatchedAutoDownload,
            nowEpochMs = { now },
        )
        val file = download(1, automatic = true)
        val original = item(1)!!
        assertTrue(feature.onLocalPlaybackCompleted(1, original))
        now = store.removals(1).single().dueAtEpochMs

        val failure = AtomicReference<Throwable?>()
        val outcomes = AtomicReference<Map<String, AutoDownloadRemovalOutcome>?>()
        var intercepted = false
        backend.afterSave = {
            if (!intercepted) {
                intercepted = true
                assertNull(item(1))
                assertTrue(file.exists())
                assertTrue(backend.trashed.isEmpty())
                val unchanged = WatchedRemovalGuard.check { true }
                removalInFlight.countDown()
                check(keepSignalled.await(5, TimeUnit.SECONDS))
                assertFalse(unchanged())
            }
        }
        val removal = thread(isDaemon = true) {
            runCatching {
                outcomes.set(feature.runDue(1))
            }.onFailure { failure.set(it) }.also {
                removalCancelled.countDown()
            }
        }
        val keep = thread(isDaemon = true) {
            runCatching {
                check(removalInFlight.await(5, TimeUnit.SECONDS))
                feature.keep(1, original.id)
            }.onFailure { failure.set(it) }.also {
                keepSignalled.countDown()
            }
        }
        try {
            removal.join(5_000)
            keep.join(5_000)
        } finally {
            keepSignalled.countDown()
            removalCancelled.countDown()
            removal.join(5_000)
            keep.join(5_000)
        }
        assertFalse(removal.isAlive)
        assertFalse(keep.isAlive)
        failure.get()?.let { throw it }
        assertTrue(intercepted)
        assertEquals(mapOf(original.id to AutoDownloadRemovalOutcome.Cancelled), outcomes.get())
        assertTrue(store.isKept(1, original.id))
        assertTrue(store.removals(1).isEmpty())
        assertTrue(store.recentlyDeleted.value.isEmpty())
        assertEquals(original, item(1))
        assertTrue(backend.trashed.isEmpty())
        assertFalse(systemTrashDir.resolve(file.fileName).exists())
        assertTrue(heldFiles().isEmpty())
        assertEquals("video 1", file.readText())

        DownloadsRepository.clearLocalState()
        DownloadsRepository.ensureLoaded()
        val restartedStore = AutoDownloadStore(payloads, nowEpochMs = { now }) { 1 }
        val restartedFeature = DeleteAfterWatching(
            store = restartedStore,
            downloads = { DownloadsRepository.uiState.value.items },
            isWatchedToTheEnd = { true },
            isInPlayer = { false },
            hasLaterEpisode = { _, _ -> true },
            removeDownload = DownloadsRepository::removeWatchedAutoDownload,
            nowEpochMs = { now },
        )
        assertEquals(original, item(1))
        assertTrue(restartedStore.isKept(1, original.id))
        assertTrue(restartedStore.removals(1).isEmpty())

        now += 3_600_000L
        restartedFeature.undoKeep(1, original.id)

        assertFalse(restartedStore.isKept(1, original.id))
        assertEquals(
            listOf(AutoDownloadRemoval(original.id, ruleKey, now + DeleteAfterWatching.DefaultHoldMs)),
            restartedStore.removals(1),
        )
        assertTrue(restartedFeature.runDue(1).isEmpty())
        assertEquals(original, item(1))
        assertTrue(backend.trashed.isEmpty())
        assertFalse(systemTrashDir.resolve(file.fileName).exists())
        assertTrue(heldFiles().isEmpty())
        assertEquals("video 1", file.readText())
    }
}
