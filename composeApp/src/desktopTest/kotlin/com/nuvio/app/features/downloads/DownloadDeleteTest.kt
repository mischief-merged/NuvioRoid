package com.nuvio.app.features.downloads

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Deleting a download the user chose to delete. The backend is the seam: nothing here touches a real
 * file, the real Trash or the network.
 */
class DownloadDeleteTest {
    private class FakeBackend : DownloadsBackend {
        var payload: String? = null
        val trashed = mutableListOf<String>()
        val removedOutright = mutableListOf<String?>()
        val partialsRemoved = mutableListOf<String>()
        val cancelled = mutableListOf<String>()
        val files = mutableSetOf<String>()
        var trashSucceeds = true
        var trashThrows = false
        var undoFinishedTrash = false
        var cancelAfterAcceptedMove = false
        var guardedMoveRefuses = false
        var guardedMoveCalls = 0
        val restoredFromTrash = mutableListOf<String>()

        override val restoresFinishedFileOnCancel: Boolean get() = undoFinishedTrash

        override fun trashWatchedFileWithUndo(
            localFileUri: String,
            allowHoldingWhenNoSystemTrash: Boolean,
            stillWanted: () -> Boolean,
            onMoved: (TrashedWatchedFile?) -> Boolean,
        ): WatchedTrashOutcome {
            guardedMoveCalls += 1
            if (guardedMoveRefuses) return WatchedTrashOutcome(AutoDownloadRemovalResult.NotMoved)
            if (!stillWanted()) return WatchedTrashOutcome(AutoDownloadRemovalResult.Changed)
            val trashed = TrashedWatchedFile(
                originalFileUri = localFileUri,
                trashedFileUri = "trash:$localFileUri",
            )
            if (!onMoved(trashed)) return WatchedTrashOutcome(AutoDownloadRemovalResult.NotMoved)
            cancelAfterAcceptedMove = true
            return WatchedTrashOutcome(AutoDownloadRemovalResult.Removed, trashed)
        }

        override fun restoreTrashedFile(trashed: TrashedWatchedFile): UndoTrashResult {
            restoredFromTrash += trashed.originalFileUri
            return UndoTrashResult.Restored
        }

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
        ): DownloadsTaskHandle = object : DownloadsTaskHandle {
            override fun cancel() {
                cancelled += request.item.id
            }
        }

        override fun removeFile(localFileUri: String?): Boolean {
            removedOutright += localFileUri
            return true
        }

        override fun removePartialFile(destinationFileName: String): Boolean {
            partialsRemoved += destinationFileName
            return true
        }

        override fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String): String? =
            localFileUri?.takeIf { it in files }

        override fun trashFile(localFileUri: String): Boolean {
            check(!trashThrows) { "The Trash is unavailable" }
            if (trashSucceeds) trashed += localFileUri
            return trashSucceeds
        }
    }

    private val backend = FakeBackend()
    private val realBackend = DownloadsRepository.backend

    @BeforeTest
    fun use_an_in_memory_store() {
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backend
    }

    @AfterTest
    fun restore_the_real_repository() {
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = realBackend
    }

    private fun stored(id: String, status: String, file: String? = null, extra: String = ""): String {
        if (file != null) backend.files += file
        return """{"id":"$id","contentType":"movie","parentMetaId":"tt$id","parentMetaType":"movie","videoId":"tt$id","title":"Film $id",""" +
            """"streamTitle":"1080p","providerName":"Addon","sourceUrl":"https://example.com/$id.mkv","fileName":"$id.mkv","status":"$status",""" +
            """${file?.let { """"localFileUri":"$it",""" }.orEmpty()}"createdAtEpochMs":1,"updatedAtEpochMs":2$extra}"""
    }

    private fun load(vararg items: String) {
        backend.payload = """{"items":[${items.joinToString(",")}]}"""
        DownloadsRepository.ensureLoaded()
    }

    private fun ids() = DownloadsRepository.uiState.value.items.map { it.id }

    @Test
    fun the_file_of_a_finished_download_goes_to_the_trash_and_the_entry_is_dropped() {
        load(stored("a", "Completed", file = "file:/a.mkv"))

        assertEquals(DownloadDeleteResult.Removed, DownloadsRepository.deleteDownload("a"))

        assertEquals(listOf("file:/a.mkv"), backend.trashed)
        assertTrue(backend.removedOutright.isEmpty(), "the file was deleted outright")
        assertTrue(ids().isEmpty())
        assertFalse(backend.payload!!.contains("\"a\""), "the entry is still stored")
    }

    @Test
    fun a_file_that_cannot_be_moved_is_not_deleted_and_its_entry_stays() {
        load(stored("a", "Completed", file = "file:/a.mkv"))
        backend.trashSucceeds = false

        assertEquals(DownloadDeleteResult.NotMoved, DownloadsRepository.deleteDownload("a"))

        assertEquals(listOf("a"), ids())
        assertTrue(backend.removedOutright.isEmpty())
        assertTrue(backend.partialsRemoved.isEmpty())
    }

    @Test
    fun a_trash_error_restores_the_download_row_and_leaves_the_file_alone() {
        load(stored("a", "Completed", file = "file:/a.mkv"))
        backend.trashThrows = true
        assertEquals(DownloadDeleteResult.NotMoved, DownloadsRepository.deleteDownload("a"))
        assertEquals(listOf("a"), ids())
        assertTrue("file:/a.mkv" in backend.files)
        assertTrue(backend.trashed.isEmpty())
        assertTrue(backend.removedOutright.isEmpty())
        assertTrue(backend.partialsRemoved.isEmpty())
    }

    @Test
    fun a_file_that_another_download_also_uses_stays_where_it_is() {
        load(
            stored("a", "Completed", file = "file:/shared.mkv"),
            stored("b", "Completed", file = "file:/shared.mkv"),
        )

        assertEquals(DownloadDeleteResult.Removed, DownloadsRepository.deleteDownload("a"))

        assertTrue(backend.trashed.isEmpty())
        assertEquals(listOf("b"), ids())
    }

    @Test
    fun a_finished_download_whose_file_is_already_gone_is_dropped_without_the_trash() {
        load(stored("a", "Completed", extra = ""","localFileUri":"file:/gone.mkv""""))

        assertEquals(DownloadDeleteResult.Removed, DownloadsRepository.deleteDownload("a"))

        assertTrue(backend.trashed.isEmpty())
        assertTrue(ids().isEmpty())
    }

    @Test
    fun a_running_download_is_stopped_and_what_it_wrote_is_removed_not_trashed() {
        load(stored("a", "Downloading"))

        assertEquals(DownloadDeleteResult.Removed, DownloadsRepository.deleteDownload("a"))

        assertEquals(listOf("a"), backend.cancelled)
        assertEquals(listOf("a.mkv"), backend.partialsRemoved)
        assertTrue(backend.trashed.isEmpty())
        assertTrue(ids().isEmpty())
    }

    @Test
    fun a_paused_or_failed_download_is_dropped_with_its_partial_file() {
        load(stored("p", "Paused"), stored("f", "Failed"))

        DownloadsRepository.deleteDownload("p")
        DownloadsRepository.deleteDownload("f")

        assertEquals(listOf("p.mkv", "f.mkv"), backend.partialsRemoved)
        assertTrue(backend.trashed.isEmpty())
        assertTrue(ids().isEmpty())
    }

    @Test
    fun a_download_that_is_not_there_is_reported_as_gone() {
        load(stored("a", "Paused"))

        assertEquals(DownloadDeleteResult.Gone, DownloadsRepository.deleteDownload("nope"))
        assertEquals(listOf("a"), ids())
    }

    @Test
    fun other_downloads_are_left_alone() {
        load(stored("a", "Completed", file = "file:/a.mkv"), stored("b", "Completed", file = "file:/b.mkv"))

        DownloadsRepository.deleteDownload("a")

        assertEquals(listOf("b"), ids())
        assertEquals(listOf("file:/a.mkv"), backend.trashed)
    }

    @Test
    fun a_cancel_after_the_file_reaches_the_trash_restores_the_file_and_the_entry() {
        load(stored("a", "Completed", file = "file:/a.mkv"))
        backend.undoFinishedTrash = true

        assertEquals(
            DownloadDeleteResult.NotMoved,
            DownloadsRepository.deleteDownload(
                "a",
                stillWanted = { !backend.cancelAfterAcceptedMove },
                restoreFileIfUnwanted = true,
            ),
        )

        assertEquals(listOf("a"), ids())
        assertEquals(listOf("file:/a.mkv"), backend.restoredFromTrash)
        assertTrue(backend.trashed.isEmpty(), "the plain trash path was used")
        assertTrue(backend.payload!!.contains("\"localFileUri\":\"file:/a.mkv\""))
    }

    @Test
    fun a_manual_delete_still_trashes_when_recovery_links_cannot_be_made() {
        load(stored("a", "Completed", file = "file:/a.mkv"))
        backend.undoFinishedTrash = true
        backend.guardedMoveRefuses = true

        assertEquals(DownloadDeleteResult.Removed, DownloadsRepository.deleteDownload("a"))

        assertEquals(0, backend.guardedMoveCalls)
        assertEquals(listOf("file:/a.mkv"), backend.trashed)
        assertTrue(ids().isEmpty())
    }

    @Test
    fun a_rollback_delete_leaves_the_file_when_recovery_links_cannot_be_made() {
        load(stored("a", "Completed", file = "file:/a.mkv"))
        backend.undoFinishedTrash = true
        backend.guardedMoveRefuses = true

        assertEquals(
            DownloadDeleteResult.NotMoved,
            DownloadsRepository.deleteDownload("a", restoreFileIfUnwanted = true),
        )

        assertEquals(1, backend.guardedMoveCalls)
        assertTrue(backend.trashed.isEmpty(), "the plain trash path ran after the guarded move refused")
        assertEquals(listOf("a"), ids())
    }
}
