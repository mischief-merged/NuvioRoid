package com.nuvio.app.features.downloads

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The state word, reason and button of every kind of download row. */
class DownloadRowStateTest {
    private val hour = 3_600_000L

    private fun item(
        status: DownloadStatus = DownloadStatus.Paused,
        awaitingCheck: Boolean = false,
        rule: String? = null,
        pausedByConnection: Boolean = false,
        pausedByFolder: Boolean = false,
        pausedByFreeSpace: Boolean = false,
        stop: AutoDownloadStop? = null,
    ) = DownloadItem(
        id = "a", contentType = "series", parentMetaId = "tt1", parentMetaType = "series", videoId = "tt1:1:1",
        title = "Show", streamTitle = "1080p", providerName = "Addon", sourceUrl = "https://example.com/a.mkv",
        fileName = "a.mkv", status = status, downloadedBytes = 10, totalBytes = 100,
        createdAtEpochMs = 1, updatedAtEpochMs = 1, autoDownloadRuleKey = rule, awaitingCheck = awaitingCheck,
        pausedByConnection = pausedByConnection, pausedByFolder = pausedByFolder, pausedByFreeSpace = pausedByFreeSpace,
        autoDownloadStop = stop,
    )

    private fun state(
        phase: DownloadPhase,
        item: DownloadItem = item(),
        queued: Boolean = false,
        removalDue: Long? = null,
        now: Long = 0L,
    ) = downloadRowState(item, DownloadRowStatus(phase, isAuto = item.autoDownloadRuleKey != null), now, queued, removalDue)

    private fun assertState(
        phase: DownloadPhase,
        kind: RowStateKind,
        waiting: WaitingReason?,
        action: RowPrimaryAction,
        item: DownloadItem = item(),
    ) {
        val state = state(phase, item)
        assertEquals(kind, state.kind, "kind of $phase")
        assertEquals(waiting, state.waiting, "reason of $phase")
        assertEquals(action, state.primaryAction, "button of $phase")
    }

    @Test
    fun downloading_offers_pause() {
        assertState(DownloadPhase.Downloading, RowStateKind.Downloading, null, RowPrimaryAction.Pause, item(DownloadStatus.Downloading))
        val retrying = state(DownloadPhase.Reconnecting, item(DownloadStatus.Downloading))
        assertEquals(RowStateKind.Downloading, retrying.kind)
        assertTrue(retrying.reconnecting)
        assertEquals(RowPrimaryAction.Pause, retrying.primaryAction)
    }

    @Test
    fun a_download_the_user_paused_offers_resume() {
        assertState(DownloadPhase.Paused, RowStateKind.Paused, null, RowPrimaryAction.Resume)
    }

    @Test
    fun network_rules_offer_download_now_never_pause() {
        listOf(
            DownloadPhase.WaitingOnTravel to WaitingReason.TravelMode,
            DownloadPhase.WaitingOnHotspot to WaitingReason.Hotspot,
            DownloadPhase.WaitingOnLowDataMode to WaitingReason.LowDataMode,
            DownloadPhase.WaitingOnSlowNetwork to WaitingReason.SlowNetwork,
            DownloadPhase.WaitingOnBlockedNetwork to WaitingReason.NetworkBlocksDownloads,
            DownloadPhase.PausedStorageLimit to WaitingReason.AutoStorageLimit,
        ).forEach { (phase, reason) ->
            assertState(phase, RowStateKind.Waiting, reason, RowPrimaryAction.DownloadNow, item(pausedByConnection = true))
        }
    }

    @Test
    fun waits_a_button_cannot_end_offer_no_button() {
        listOf(
            DownloadPhase.WaitingForNetwork to WaitingReason.Internet,
            DownloadPhase.CheckingNetwork to WaitingReason.CheckingNetwork,
            DownloadPhase.WaitingForConnection to WaitingReason.RegularConnection,
            DownloadPhase.WaitingForDrive to WaitingReason.DriveNotConnected,
            DownloadPhase.DriveNotConnected to WaitingReason.DriveNotConnected,
            DownloadPhase.WaitingForFreeSpace to WaitingReason.FreeSpace,
            DownloadPhase.PausedLowDiskSpace to WaitingReason.FreeSpace,
            DownloadPhase.WaitingStorageLimit to WaitingReason.StorageLimit,
            DownloadPhase.Moving to WaitingReason.Moving,
        ).forEach { (phase, reason) ->
            assertState(phase, RowStateKind.Waiting, reason, RowPrimaryAction.None)
        }
    }

    @Test
    fun checking_and_queued_offer_no_button() {
        assertState(DownloadPhase.CheckingFile, RowStateKind.Checking, null, RowPrimaryAction.None, item(DownloadStatus.Downloading))
        assertState(
            DownloadPhase.Downloading, RowStateKind.Checking, null, RowPrimaryAction.None,
            item(DownloadStatus.Downloading, awaitingCheck = true),
        )
        val queued = state(DownloadPhase.Downloading, item(DownloadStatus.Downloading), queued = true)
        assertEquals(RowStateKind.Queued, queued.kind)
        assertEquals(RowPrimaryAction.None, queued.primaryAction)
    }

    @Test
    fun a_failure_needs_attention_and_keeps_its_own_buttons() {
        assertState(DownloadPhase.Failed, RowStateKind.NeedsAttention, null, RowPrimaryAction.FailureActions, item(DownloadStatus.Failed))
        listOf(DownloadPhase.NotTheRealVideo, DownloadPhase.FolderNotFound, DownloadPhase.FolderNotSetUp, DownloadPhase.FileNotFound)
            .forEach { assertState(it, RowStateKind.NeedsAttention, null, RowPrimaryAction.None, item(DownloadStatus.Completed)) }
    }

    @Test
    fun a_finished_download_is_ready_or_removing_soon_with_its_countdown() {
        assertState(DownloadPhase.Completed, RowStateKind.Ready, null, RowPrimaryAction.Play, item(DownloadStatus.Completed))
        val removing = state(DownloadPhase.Completed, item(DownloadStatus.Completed), removalDue = 16 * hour, now = 0L)
        assertEquals(RowStateKind.RemovingSoon, removing.kind)
        assertEquals(16, removing.removalHoursLeft)
        assertEquals(RowPrimaryAction.Play, removing.primaryAction)
        assertEquals(0, state(DownloadPhase.Completed, item(DownloadStatus.Completed), removalDue = 10 * 60_000L).removalHoursLeft)
        assertNull(state(DownloadPhase.Completed, item(DownloadStatus.Completed)).removalHoursLeft)
    }

    @Test
    fun every_phase_has_a_state_and_auto_is_kept() {
        DownloadPhase.entries.forEach { phase ->
            val auto = state(phase, item(rule = "rule"))
            assertTrue(auto.isAuto, "auto lost for $phase")
            assertEquals(auto.kind == RowStateKind.Waiting, auto.waiting != null, "a wait must name its reason ($phase)")
        }
    }

    @Test
    fun only_a_users_pause_counts_as_paused_for_the_group() {
        assertTrue(item().isPausedByUser())
        assertFalse(item(pausedByConnection = true).isPausedByUser())
        assertFalse(item(pausedByFolder = true).isPausedByUser())
        assertFalse(item(pausedByFreeSpace = true).isPausedByUser())
        assertFalse(item(stop = AutoDownloadStop.StorageLimit).isPausedByUser())
        assertFalse(item(DownloadStatus.Downloading).isPausedByUser())
        assertTrue(state(DownloadPhase.Paused).takenByResumeAll())
        assertFalse(state(DownloadPhase.WaitingOnTravel).takenByResumeAll())
        assertTrue(state(DownloadPhase.Downloading, item(DownloadStatus.Downloading)).takenByPauseAll())
        assertFalse(state(DownloadPhase.WaitingForNetwork, item(DownloadStatus.Downloading)).takenByPauseAll())
    }

    @Test
    fun a_hold_by_the_users_floor_names_the_floor_and_a_full_drive_does_not() {
        val held = item(pausedByFreeSpace = true)
        val withFloor = downloadRowState(held, DownloadRowStatus(DownloadPhase.WaitingForFreeSpace), freeSpaceFloorGb = 100)
        assertEquals(RowStateKind.Waiting, withFloor.kind)
        assertEquals(WaitingReason.KeepingFreeSpace, withFloor.waiting)
        assertEquals(100, withFloor.keepFreeGb)
        assertEquals(RowPrimaryAction.None, withFloor.primaryAction)

        // No floor set: the drive itself is short of room.
        val noFloor = downloadRowState(held, DownloadRowStatus(DownloadPhase.WaitingForFreeSpace), freeSpaceFloorGb = null)
        assertEquals(WaitingReason.FreeSpace, noFloor.waiting)
        assertNull(noFloor.keepFreeGb)
        assertEquals(WaitingReason.FreeSpace, downloadRowState(held, DownloadRowStatus(DownloadPhase.WaitingForFreeSpace), freeSpaceFloorGb = 0).waiting)

        // The app's own small reserve is a truly full drive, whatever the floor.
        val reserve = downloadRowState(item(stop = AutoDownloadStop.LowDiskSpace), DownloadRowStatus(DownloadPhase.PausedLowDiskSpace), freeSpaceFloorGb = 100)
        assertEquals(WaitingReason.FreeSpace, reserve.waiting)
        assertNull(reserve.keepFreeGb)
    }

    @Test
    fun the_floor_notice_counts_held_rows_and_gives_the_free_space_of_their_one_drive() {
        val floor = FreeSpaceFloorState(floorGb = 100, locationFreeBytes = mapOf("app" to 88L * BytesPerGigabyte, "usb" to 5L * BytesPerGigabyte))
        val held = RowState(RowStateKind.Waiting, WaitingReason.KeepingFreeSpace, keepFreeGb = 100)
        val other = RowState(RowStateKind.Waiting, WaitingReason.Internet)
        val a = item().copy(id = "a")
        val b = item().copy(id = "b")
        val c = item().copy(id = "c")

        val oneDrive = freeSpaceFloorNotice(listOf(a to held, b to held, c to other), { null }, floor)
        assertEquals(FreeSpaceFloorNotice(count = 2, keepFreeGb = 100, freeBytes = 88L * BytesPerGigabyte), oneDrive)

        val mixed = freeSpaceFloorNotice(listOf(a to held, b to held), { if (it.id == "a") "app" else "usb" }, floor)
        assertEquals(FreeSpaceFloorNotice(count = 2, keepFreeGb = 100, freeBytes = null), mixed)

        assertNull(freeSpaceFloorNotice(listOf(c to other), { null }, floor))
        assertNull(freeSpaceFloorNotice(emptyList(), { null }, floor))
    }
}
