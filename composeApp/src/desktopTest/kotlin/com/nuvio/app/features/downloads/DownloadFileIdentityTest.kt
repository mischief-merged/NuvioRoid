package com.nuvio.app.features.downloads

import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** macOS can number a volume differently after a restart; saved file identities must still match. */
class DownloadFileIdentityTest {
    private val world = FolderWorld()
    private val trashFolder = world.root.resolve("system-trash").createDirectories()

    @AfterTest fun clean_up() = world.close()

    private fun trash() = DesktopDownloadsTrash(
        downloadsDir = { world.appFolder.also { it.createDirectories() } },
        systemTrash = null,
    )

    /** The saved key with the device number a restart could have changed. */
    private fun savedBeforeRestart(key: String): String =
        key.replace(Regex("""dev=[0-9a-fA-F]+"""), "dev=100000e").let { if (it == key) key.replace(Regex("""dev=[0-9a-fA-F]+"""), "dev=1000011") else it }

    @Test fun keys_that_differ_only_in_the_device_number_name_the_same_file() {
        assertTrue(DownloadMover.sameIdentity("(dev=100000e,ino=337776593)", "(dev=1000011,ino=337776593)"))
        assertFalse(DownloadMover.sameIdentity("(dev=100000e,ino=337776593)", "(dev=100000e,ino=337776594)"))
        assertTrue(DownloadMover.sameIdentity(null, null))
        assertFalse(DownloadMover.sameIdentity("(dev=1,ino=2)", null))
        assertTrue(DownloadMover.sameIdentity("created:42", "created:42"))
        assertFalse(DownloadMover.sameIdentity("created:42", "created:43"))
        assertFalse(DownloadMover.sameIdentity("created:2", "(dev=1,ino=2)"))
    }

    @Test fun undo_restores_a_file_trashed_before_a_restart() {
        val original = world.appFolder.also { it.createDirectories() }.resolve("South Park S29E03.mkv")
        val inTrash = trashFolder.resolve("South Park S29E03.mkv").also { Files.writeString(it, "episode") }
        val currentKey = assertNotNull(DownloadMover.identityOf(inTrash))
        val record = TrashedWatchedFile(
            originalFileUri = original.toUri().toString(),
            trashedFileUri = inTrash.toUri().toString(),
            fileKey = savedBeforeRestart(currentKey),
        )

        assertEquals(UndoTrashResult.Restored, trash().restoreFromTrashWithOutcome(record).result)
        assertEquals("episode", Files.readString(original))
        assertFalse(Files.exists(inTrash, LinkOption.NOFOLLOW_LINKS))
    }

    @Test fun undo_still_refuses_a_different_file_with_the_trashed_name() {
        val original = world.appFolder.also { it.createDirectories() }.resolve("episode.mkv")
        val inTrash = trashFolder.resolve("episode.mkv").also { Files.writeString(it, "someone else's file") }
        val record = TrashedWatchedFile(
            originalFileUri = original.toUri().toString(),
            trashedFileUri = inTrash.toUri().toString(),
            fileKey = "(dev=100000e,ino=1)",
        )

        assertEquals(UndoTrashResult.FileGone, trash().restoreFromTrashWithOutcome(record).result)
        assertFalse(Files.exists(original, LinkOption.NOFOLLOW_LINKS))
        assertTrue(Files.exists(inTrash, LinkOption.NOFOLLOW_LINKS))
    }
}
