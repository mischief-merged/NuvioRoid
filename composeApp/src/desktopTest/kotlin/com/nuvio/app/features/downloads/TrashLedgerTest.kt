package com.nuvio.app.features.downloads

import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrashLedgerTest {
    private val root: Path = Files.createTempDirectory("nuvio-trash-ledger").toRealPath()
    private val trash: Path = root.resolve(".Trash").createDirectories()
    private var saved: String? = null
    private var days: Int? = null
    private val day = 24L * 60 * 60 * 1000
    private val now = 100 * day

    @AfterTest fun clean_up() {
        root.toFile().deleteRecursively()
    }

    private fun ledger() = TrashLedgerCore(
        load = { saved }, save = { saved = it },
        loadRetention = { days }, saveRetention = { days = it },
    )

    private fun trashed(name: String, text: String = "video"): Path = trash.resolve(name).also { it.writeText(text) }

    @Test fun nothing_is_deleted_while_the_setting_is_off() {
        val ledger = ledger()
        val old = trashed("old.mkv")
        ledger.record(old, now - 400 * day)
        assertEquals(emptySet(), ledger.emptyOld(now))
        assertTrue(Files.exists(old))
        assertEquals(TrashRetention.Off, ledger.retention.value)
    }

    @Test fun only_items_older_than_the_setting_are_deleted() {
        val ledger = ledger().also { it.setRetention(TrashRetention.Week) }
        val old = trashed("old.mkv")
        val recent = trashed("recent.mkv")
        ledger.record(old, now - 8 * day)
        ledger.record(recent, now - 2 * day)
        assertEquals(setOf(old.toString()), ledger.emptyOld(now))
        assertFalse(Files.exists(old))
        assertTrue(Files.exists(recent))
        assertEquals(listOf(recent.toString()), ledger.entries().map { it.path })
    }

    @Test fun a_file_replaced_under_the_same_name_is_never_deleted() {
        val ledger = ledger().also { it.setRetention(TrashRetention.Week) }
        val first = trashed("episode.mkv")
        ledger.record(first, now - 30 * day)
        Files.delete(first)
        val other = trashed("episode.mkv", "a different file")
        assertEquals(emptySet(), ledger.emptyOld(now))
        assertTrue(Files.exists(other))
        assertEquals(emptyList(), ledger.entries())
    }

    @Test fun nothing_outside_a_trash_folder_is_deleted() {
        val ledger = ledger().also { it.setRetention(TrashRetention.Week) }
        val outside = root.resolve("Movies").createDirectories().resolve("keep.mkv").also { it.writeText("mine") }
        ledger.record(outside, now - 30 * day)
        assertEquals(emptySet(), ledger.emptyOld(now))
        assertTrue(Files.exists(outside))
    }

    @Test fun a_trashed_folder_is_deleted_without_following_links_out_of_it() {
        val ledger = ledger().also { it.setRetention(TrashRetention.Week) }
        val elsewhere = root.resolve("elsewhere").createDirectories().resolve("keep.srt").also { it.writeText("subs") }
        val folder = trash.resolve("episode.mkv.subtitles").createDirectories()
        folder.resolve("en.srt").writeText("subs")
        Files.createSymbolicLink(folder.resolve("link.srt"), elsewhere)
        ledger.record(folder, now - 8 * day)
        assertEquals(setOf(folder.toString()), ledger.emptyOld(now))
        assertFalse(Files.exists(folder))
        assertTrue(Files.exists(elsewhere))
    }

    @Test fun a_drive_trash_counts_as_a_trash_folder() {
        assertTrue(TrashLedgerCore.isInsideTrash(Path.of("/Volumes/Drive/.Trashes/501/episode.mkv")))
        assertTrue(TrashLedgerCore.isInsideTrash(Path.of("/Users/someone/.Trash/episode.mkv")))
        assertFalse(TrashLedgerCore.isInsideTrash(Path.of("/Users/someone/.Trash")))
        assertFalse(TrashLedgerCore.isInsideTrash(Path.of("/Users/someone/Movies/episode.mkv")))
    }

    @Test fun the_setting_and_records_survive_a_restart() {
        ledger().apply {
            setRetention(TrashRetention.Month)
            record(trashed("a.mkv"), now)
            record(trash.resolve("a.mkv"), now + 1)
        }
        val again = ledger()
        assertEquals(TrashRetention.Month, again.retention.value)
        assertEquals(1, again.entries().size)
    }
}
