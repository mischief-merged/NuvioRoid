package com.nuvio.app.features.downloads

/**
 * The first word of a download row's status line. Each word means one thing everywhere on the screen,
 * so "Paused" is never used for a download the user did not pause.
 */
internal enum class RowStateKind {
    /** Finished and playable. */
    Ready,

    /** Bytes are arriving, or the transfer is being tried again. */
    Downloading,

    /** All bytes are in and the file is being looked at. */
    Checking,

    /** Not started yet, and nothing stops it: it starts when its turn comes. */
    Queued,

    /** Something outside the download holds it. [RowState.waiting] says what. */
    Waiting,

    /** The user paused it. */
    Paused,

    /** It failed or is not usable; the row says why and what to do. */
    NeedsAttention,

    /** Finished, and deleted after watching once its countdown ends. */
    RemovingSoon,
}

/** What a waiting download waits for, in the words that follow "Waiting ·". */
internal enum class WaitingReason {
    TravelMode,
    Internet,
    Hotspot,
    LowDataMode,
    SlowNetwork,
    NetworkBlocksDownloads,
    CheckingNetwork,
    RegularConnection,
    DriveNotConnected,
    FreeSpace,
    StorageLimit,
    AutoStorageLimit,
    Moving,
}

/** The one button a row offers before its menu and Delete. Every value names an action; none shows a state. */
internal enum class RowPrimaryAction {
    /** Nothing to press: the status line says what has to change. */
    None,
    Pause,
    Resume,

    /** Start this one now, past the rule that holds it (Travel mode, a hotspot, Low Data Mode, a storage limit). */
    DownloadNow,

    /** The failure's own buttons: choose another source, retry, or download anyway. */
    FailureActions,
    Play,
}

internal data class RowState(
    val kind: RowStateKind,
    /** Set for [RowStateKind.Waiting] only. */
    val waiting: WaitingReason? = null,
    val primaryAction: RowPrimaryAction = RowPrimaryAction.None,
    /** Queued by an automatic-download rule: "Auto ·" goes in front of the line. */
    val isAuto: Boolean = false,
    /** Whether bytes "done of total" (or the size of a finished file) follow the words. */
    val showsSize: Boolean = true,
    /** For [RowStateKind.Downloading]: the transfer went silent and is being tried again. */
    val reconnecting: Boolean = false,
    /** For [RowStateKind.RemovingSoon]: whole hours left, 0 for under an hour. */
    val removalHoursLeft: Int? = null,
)

/**
 * The state, reason and button of a download row, worked out from what [downloadRowStatus] found.
 * Nothing here reads the clock or the repository, so every case can be tested alone.
 *
 * [queued]: the download is in line behind others (a torrent waiting for a slot).
 * [removalDueAtEpochMs]: when delete-after-watching removes a finished download, or null.
 */
internal fun downloadRowState(
    item: DownloadItem,
    status: DownloadRowStatus,
    nowEpochMs: Long = 0L,
    queued: Boolean = false,
    removalDueAtEpochMs: Long? = null,
): RowState {
    val auto = status.isAuto
    fun waiting(reason: WaitingReason, action: RowPrimaryAction = RowPrimaryAction.None, size: Boolean = true) =
        RowState(RowStateKind.Waiting, reason, action, auto, showsSize = size)
    fun attention() = RowState(RowStateKind.NeedsAttention, primaryAction = RowPrimaryAction.None, isAuto = auto, showsSize = false)
    return when (status.phase) {
        DownloadPhase.Downloading -> when {
            // A file already saved that only awaits its checks is being looked at, not fetched.
            item.awaitingCheck -> RowState(RowStateKind.Checking, isAuto = auto, showsSize = false)
            queued -> RowState(RowStateKind.Queued, isAuto = auto)
            else -> RowState(RowStateKind.Downloading, primaryAction = RowPrimaryAction.Pause, isAuto = auto)
        }
        DownloadPhase.Reconnecting -> RowState(
            RowStateKind.Downloading, primaryAction = RowPrimaryAction.Pause, isAuto = auto, reconnecting = true,
        )
        DownloadPhase.CheckingFile -> RowState(RowStateKind.Checking, isAuto = auto, showsSize = false)
        DownloadPhase.Paused -> RowState(RowStateKind.Paused, primaryAction = RowPrimaryAction.Resume, isAuto = auto)

        // Network rules: the row can start this one now, past the rule.
        DownloadPhase.WaitingOnTravel -> waiting(WaitingReason.TravelMode, RowPrimaryAction.DownloadNow)
        DownloadPhase.WaitingOnHotspot -> waiting(WaitingReason.Hotspot, RowPrimaryAction.DownloadNow)
        DownloadPhase.WaitingOnLowDataMode -> waiting(WaitingReason.LowDataMode, RowPrimaryAction.DownloadNow)
        DownloadPhase.WaitingOnSlowNetwork -> waiting(WaitingReason.SlowNetwork, RowPrimaryAction.DownloadNow)
        DownloadPhase.WaitingOnBlockedNetwork -> waiting(WaitingReason.NetworkBlocksDownloads, RowPrimaryAction.DownloadNow)
        // The storage limit of one rule only stops that rule's downloads; a resume has always started it anyway.
        DownloadPhase.PausedStorageLimit -> waiting(WaitingReason.AutoStorageLimit, RowPrimaryAction.DownloadNow)

        // Waits that a button cannot end: the reason says what has to change.
        DownloadPhase.WaitingForNetwork -> waiting(WaitingReason.Internet)
        DownloadPhase.CheckingNetwork -> waiting(WaitingReason.CheckingNetwork)
        DownloadPhase.WaitingForConnection -> waiting(WaitingReason.RegularConnection)
        DownloadPhase.WaitingForDrive -> waiting(WaitingReason.DriveNotConnected)
        DownloadPhase.WaitingForFreeSpace, DownloadPhase.PausedLowDiskSpace -> waiting(WaitingReason.FreeSpace)
        DownloadPhase.WaitingStorageLimit -> waiting(WaitingReason.StorageLimit)
        DownloadPhase.Moving -> waiting(WaitingReason.Moving, size = false)
        // A finished download on a drive that is away plays again when the drive is back.
        DownloadPhase.DriveNotConnected -> waiting(WaitingReason.DriveNotConnected, size = false)

        DownloadPhase.Completed -> if (removalDueAtEpochMs != null) {
            RowState(
                RowStateKind.RemovingSoon, primaryAction = RowPrimaryAction.Play, isAuto = auto,
                removalHoursLeft = removalHoursLeft(removalDueAtEpochMs, nowEpochMs),
            )
        } else {
            RowState(RowStateKind.Ready, primaryAction = RowPrimaryAction.Play, isAuto = auto)
        }

        DownloadPhase.Failed -> attention().copy(primaryAction = RowPrimaryAction.FailureActions)
        DownloadPhase.NotTheRealVideo, DownloadPhase.FolderNotFound, DownloadPhase.FolderNotSetUp,
        DownloadPhase.FileNotFound -> attention()
    }
}

/**
 * Whether the "Pause N downloads" action of the In progress group takes this row: exactly the rows that
 * offer Pause themselves.
 */
internal fun RowState.takenByPauseAll(): Boolean = primaryAction == RowPrimaryAction.Pause

/** Whether "Resume N paused" takes this row: only what the user paused, never what waits for a rule. */
internal fun RowState.takenByResumeAll(): Boolean = primaryAction == RowPrimaryAction.Resume

/** Paused by the user, and by nothing else: no folder, connection, free-space or storage-limit wait. */
internal fun DownloadItem.isPausedByUser(): Boolean =
    status == DownloadStatus.Paused && !pausedByFolder && !pausedByConnection && !pausedByFreeSpace && autoDownloadStop == null
