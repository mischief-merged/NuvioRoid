package com.nuvio.app.features.downloads

import kotlinx.atomicfu.atomic
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Where the automatic-download state of a profile is kept. Always [AutoDownloadStorage] in the app. */
internal interface AutoDownloadPayloads {
    fun load(profileId: Int): String?
    fun loadFresh(profileId: Int): String? = load(profileId)
    fun save(profileId: Int, payload: String)
    fun saveUnreadable(profileId: Int, payload: String)
    fun sync(): Boolean = true
}

internal object PlatformAutoDownloadPayloads : AutoDownloadPayloads {
    override fun load(profileId: Int): String? = AutoDownloadStorage.loadPayload(profileId)

    override fun loadFresh(profileId: Int): String? = AutoDownloadStorage.loadFreshPayload(profileId)

    override fun save(profileId: Int, payload: String) = AutoDownloadStorage.savePayload(profileId, payload)

    override fun saveUnreadable(profileId: Int, payload: String) =
        AutoDownloadStorage.saveUnreadablePayload(profileId, payload)

    override fun sync(): Boolean = AutoDownloadStorage.syncPayload()
}

@Serializable
internal enum class DeleteAfterWatchingMode { Off, AutomaticOnly, AllDownloads }

@Serializable
private data class StoredAutoDownloads(
    val deleteAfterWatchingMode: DeleteAfterWatchingMode = DeleteAfterWatchingMode.AutomaticOnly,
    val rules: List<AutoDownloadRule> = emptyList(),
    /** Null means no limit. */
    val storageLimitGb: Int? = AutoDownloadStore.DefaultStorageLimitGb,
    /** Combined limit for hand-started and automatic downloads together. Null means no limit. */
    val totalStorageLimitGb: Int? = null,
    /** Moves watched downloads to the Trash oldest-watched first when a storage limit needs room. Off by default. */
    val makeRoomAutomatically: Boolean = false,
    val removals: List<AutoDownloadRemoval> = emptyList(),
    /** Downloads the user chose to keep. They are never removed after watching. */
    val keptDownloadIds: Set<String> = emptySet(),
    /** Removals set aside by Keep so Undo Keep can put them back. */
    val keptRemovals: List<AutoDownloadRemoval> = emptyList(),
    /** Episodes removed after watching, newest last. Older than a week is dropped when one is added. */
    val recentlyDeleted: List<AutoDownloadDeleted> = emptyList(),
    /**
     * Shows for which the season download was confirmed without keeping new episodes, by rule key.
     * Absent from older saves, which load as none. A show that has a rule is not kept here.
     */
    val declinedKeepDownloading: Set<String> = emptySet(),
    /**
     * Shows whose downloads are never removed automatically, now or later, by show key
     * ([DownloadItem.showKey]). Absent from older saves, which load as none.
     */
    val keptShowKeys: Set<String> = emptySet(),
)

@Serializable
internal enum class DeletedDownloadReason {
    AfterWatching,
    CleanedUp,
    MadeRoom,
    Skipped,
}

/** A watched download that was moved to the Trash. Kept for [AutoDownloadStore.RecentlyDeletedMs] so that the user can see it and undo while still in the Trash. */
@Serializable
internal data class AutoDownloadDeleted(
    val title: String,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val atEpochMs: Long,
    val downloadId: String? = null,
    val reason: DeletedDownloadReason = DeletedDownloadReason.AfterWatching,
    val restorableItem: DownloadItem? = null,
    val trashed: TrashedWatchedFile? = null,
) {
    val canUndo: Boolean
        get() = restorableItem != null && trashed?.canRestore == true
}

/** A watched download that is removed once [dueAtEpochMs] has passed, or a skipped Surprise me pick. */
@Serializable
internal data class AutoDownloadRemoval(
    val downloadId: String,
    val ruleKey: String? = null,
    val dueAtEpochMs: Long,
    /** This completion retired a random pick, so it need not wait for a later released episode. */
    val randomRewatch: Boolean = false,
    val isSurpriseSkip: Boolean = false,
)

internal data class ScheduledAutoDownloadRemoval(
    val removal: AutoDownloadRemoval,
    val keepEpoch: Long,
)

private val AutoDownloadPayloadJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

/**
 * True when [payload] has any pending Undo entry whose trashed video or subtitle URI satisfies
 * [matchesUri]. Unreadable payloads return true so background archive sweeps never drop Undo files.
 */
internal fun autoDownloadPayloadReferencesUndoUri(
    payload: String,
    matchesUri: (String) -> Boolean,
): Boolean {
    if (payload.isBlank()) return false
    val decoded = runCatching { AutoDownloadPayloadJson.decodeFromString<StoredAutoDownloads>(payload) }.getOrNull()
        ?: return true
    return decoded.recentlyDeleted.any { entry ->
        if (!entry.canUndo) return@any false
        val trashed = entry.trashed ?: return@any false
        (trashed.trashedFileUri?.let(matchesUri) == true) ||
            (trashed.trashedSubtitlesUri?.let(matchesUri) == true)
    }
}

/**
 * The automatic-download rules of the active profile.
 *
 * Every read first makes sure the rules in memory are those of the profile that is active now, so
 * one profile's rules are never shown or saved for another. Every change names the profile it was
 * made for and is dropped when that profile is no longer the active one.
 *
 * A stored payload that cannot be read is copied aside before anything is saved over it.
 */
internal class AutoDownloadStore(
    private val payloads: AutoDownloadPayloads,
    private val nowEpochMs: () -> Long = { DownloadsClock.nowEpochMs() },
    private val afterSignallingKeep: () -> Unit = {},
    private val activeProfileId: () -> Int,
) {
    private val lock = WatchedRemovalGuard.lock
    private val keepSignalLock = SynchronizedObject()
    private val pendingKeeps = mutableMapOf<Pair<Int, String>, Int>()
    private val activeRemovalSnapshots = mutableMapOf<Pair<Int, String>, Int>()
    private val acceptedKeepEpochs = mutableMapOf<Pair<Int, String>, Long>()
    private val cancelEpoch = atomic(0L)
    private val cancelledRemovalEpochs = LinkedHashMap<Pair<Int, String>, Long>()
    // Every field is written, also one that has its default value, so that a rule keeps what it
    // was saved with when a default changes later.
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }
    private var loadedProfileId: Int? = null
    private var state = StoredAutoDownloads()
    private val _rules = MutableStateFlow<List<AutoDownloadRule>>(emptyList())

    private val _storageLimitGb = MutableStateFlow<Int?>(DefaultStorageLimitGb)
    private val _totalStorageLimitGb = MutableStateFlow<Int?>(null)
    private val _makeRoomAutomatically = MutableStateFlow(false)

    private val _deleteAfterWatchingMode = MutableStateFlow(DeleteAfterWatchingMode.AutomaticOnly)
    private val _keptDownloadIds = MutableStateFlow<Set<String>>(emptySet())
    private val _keptShowKeys = MutableStateFlow<Set<String>>(emptySet())

    val deleteAfterWatchingMode: StateFlow<DeleteAfterWatchingMode> = _deleteAfterWatchingMode.asStateFlow()
    val keptDownloadIds: StateFlow<Set<String>> = _keptDownloadIds.asStateFlow()

    /** Shows of the active profile that are always kept, by show key. */
    val keptShowKeys: StateFlow<Set<String>> = _keptShowKeys.asStateFlow()
    val makeRoomAutomatically: StateFlow<Boolean> = _makeRoomAutomatically.asStateFlow()

    fun isMakeRoomEnabled(profileId: Int): Boolean = synchronized(lock) {
        ensureLoaded() == profileId && state.makeRoomAutomatically
    }

    fun setMakeRoomAutomatically(profileId: Int, enabled: Boolean): Boolean = WatchedRemovalGuard.change {
        if (ensureLoaded() != profileId) return@change false
        save(profileId, state.copy(makeRoomAutomatically = enabled))
        true
    }

    fun setDeleteAfterWatchingMode(profileId: Int, mode: DeleteAfterWatchingMode): Boolean = WatchedRemovalGuard.change {
        if (ensureLoaded() != profileId) return@change false
        save(profileId, state.copy(deleteAfterWatchingMode = mode))
        true
    }

    fun allowsRemoval(profileId: Int, ruleKey: String?): Boolean = synchronized(lock) {
        ensureLoaded() == profileId && state.allowsRemoval(ruleKey)
    }

    fun allowsRemoval(profileId: Int, removal: AutoDownloadRemoval): Boolean = synchronized(lock) {
        ensureLoaded() == profileId && state.allowsRemoval(removal)
    }

    private fun StoredAutoDownloads.allowsRemoval(removal: AutoDownloadRemoval): Boolean =
        removal.isSurpriseSkip || allowsRemoval(removal.ruleKey)

    private fun StoredAutoDownloads.allowsRemoval(ruleKey: String?): Boolean =
        deleteAfterWatchingMode != DeleteAfterWatchingMode.Off &&
            if (ruleKey == null) deleteAfterWatchingMode == DeleteAfterWatchingMode.AllDownloads
            else rules.any { it.key == ruleKey && it.deleteAfterWatching }

    private val _removals = MutableStateFlow<List<AutoDownloadRemoval>>(emptyList())

    private val _recentlyDeleted = MutableStateFlow<List<AutoDownloadDeleted>>(emptyList())

    private val _declinedKeepDownloading = MutableStateFlow<Set<String>>(emptySet())

    /** The rules of the profile that was active at the last read or change. */
    val rules: StateFlow<List<AutoDownloadRule>> = _rules.asStateFlow()

    /** The removals scheduled for that profile. */
    val removals: StateFlow<List<AutoDownloadRemoval>> = _removals.asStateFlow()

    /** The episodes of that profile that were removed after watching, oldest first. */
    val recentlyDeleted: StateFlow<List<AutoDownloadDeleted>> = _recentlyDeleted.asStateFlow()

    /** Shows of that profile that were told not to keep downloading new episodes, by rule key. */
    val declinedKeepDownloading: StateFlow<Set<String>> = _declinedKeepDownloading.asStateFlow()

    /** Notes that [entry] was removed. Non-undoable history older than a week is dropped; pending Trash undo entries stay until resolved. False when [profileId] is not the active profile. */
    fun recordDeleted(profileId: Int, entry: AutoDownloadDeleted): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        val cutoff = entry.atEpochMs - RecentlyDeletedMs
        save(
            profileId,
            state.copy(recentlyDeleted = state.recentlyDeleted.filter { it.canUndo || it.atEpochMs >= cutoff } + entry),
        )
        true
    }

    /**
     * Atomically records a completed watched-download removal (owned episode key, cleared pending
     * removal, and [deleted] history/Undo entry) for the originating [profileId], even if the active
     * profile switched while the removal committed. Returns false when the payload cannot be saved
     * durably, leaving stored and in-memory state unchanged.
     */
    fun commitWatchedRemoval(
        profileId: Int,
        deleted: AutoDownloadDeleted,
        ruleKey: String? = null,
        ownedEpisodeKey: String? = null,
        droppedDownloadId: String? = deleted.downloadId,
        droppedRemoval: AutoDownloadRemoval? = null,
    ): Boolean = synchronized(lock) {
        val active = ensureLoaded()
        if (active == profileId) {
            val previousRaw = runCatching { payloads.loadFresh(profileId) }.getOrNull()
            val updated = state.withCommittedRemoval(
                deleted = deleted,
                ruleKey = ruleKey,
                ownedEpisodeKey = ownedEpisodeKey,
                droppedDownloadId = droppedDownloadId,
                droppedRemoval = droppedRemoval,
            ).normalized()
            if (!writeDurably(profileId, updated, previousRaw)) return false
            publishState(updated)
            return true
        }
        val previousRaw = try {
            payloads.loadFresh(profileId)
        } catch (_: Exception) {
            return false
        }
        val base = readFromRaw(profileId, previousRaw)
        val updated = base.withCommittedRemoval(
            deleted = deleted,
            ruleKey = ruleKey,
            ownedEpisodeKey = ownedEpisodeKey,
            droppedDownloadId = droppedDownloadId,
            droppedRemoval = droppedRemoval,
        ).normalized()
        writeDurably(profileId, updated, previousRaw)
    }

    /** Drops [entry] from recently deleted after Undo put the download back. */
    fun removeDeletedEntry(profileId: Int, entry: AutoDownloadDeleted): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        val updated = state.recentlyDeleted.filterNot { it == entry }
        if (updated.size == state.recentlyDeleted.size) return false
        save(profileId, state.copy(recentlyDeleted = updated))
        true
    }

    /** Clears the Trash undo reference on [entry] once the file is no longer in the Trash. */
    fun clearDeletedUndo(profileId: Int, entry: AutoDownloadDeleted): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        var changed = false
        val updated = state.recentlyDeleted.map { current ->
            if (current == entry) {
                changed = true
                current.copy(restorableItem = null, trashed = null)
            } else {
                current
            }
        }
        if (!changed) return false
        save(profileId, state.copy(recentlyDeleted = updated))
        true
    }

    /**
     * Durably updates the Trash pointer on [entry] when a partial Undo kept un-restored subtitles
     * or a failed Undo rolled the file back to Trash under a new Trash address, even if the active
     * profile changed while the operation ran. Returns false without altering in-memory state when
     * persistence fails.
     */
    fun updateDeletedUndo(
        profileId: Int,
        entry: AutoDownloadDeleted,
        trashed: TrashedWatchedFile,
    ): Boolean = synchronized(lock) {
        val active = runCatching { ensureLoaded() }.getOrNull()
        if (active == profileId) {
            val previousRaw = runCatching { payloads.loadFresh(profileId) }.getOrNull()
            var changed = false
            val updatedEntries = state.recentlyDeleted.map { current ->
                if (current == entry) {
                    changed = true
                    current.copy(trashed = trashed)
                } else {
                    current
                }
            }
            if (!changed) return false
            val updated = state.copy(recentlyDeleted = updatedEntries).normalized()
            if (updated == state) return true
            if (!writeDurably(profileId, updated, previousRaw)) return false
            publishState(updated)
            return true
        }
        val previousRaw = try {
            payloads.loadFresh(profileId)
        } catch (_: Exception) {
            return false
        }?.takeIf { it.isNotBlank() } ?: return false
        val decoded = runCatching { json.decodeFromString<StoredAutoDownloads>(previousRaw) }.getOrNull() ?: return false
        var changed = false
        val updatedEntries = decoded.recentlyDeleted.map { current ->
            if (current == entry) {
                changed = true
                current.copy(trashed = trashed)
            } else {
                current
            }
        }
        if (!changed) return false
        val updated = decoded.copy(recentlyDeleted = updatedEntries).normalized()
        writeDurably(profileId, updated, previousRaw)
    }

    /** Drops any scheduled removal for [downloadId] after manual clean-up or make-room moved it. */
    fun dropRemovalById(profileId: Int, downloadId: String): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        val updatedRemovals = state.removals.filterNot { it.downloadId == downloadId }
        val updatedKept = state.keptRemovals.filterNot { it.downloadId == downloadId }
        if (updatedRemovals.size == state.removals.size && updatedKept.size == state.keptRemovals.size) return false
        save(profileId, state.copy(removals = updatedRemovals, keptRemovals = updatedKept))
        true
    }

    /** The removals scheduled for [profileId]. Empty when it is not the active profile. */
    fun removals(profileId: Int): List<AutoDownloadRemoval> = synchronized(lock) {
        if (ensureLoaded() != profileId) emptyList() else state.removals
    }

    /** Runs [block] with [downloadId]'s scheduled removal snapshot, tracking it until [block] finishes. */
    fun <T> withScheduledRemoval(
        profileId: Int,
        downloadId: String,
        block: (ScheduledAutoDownloadRemoval) -> T,
    ): T? {
        val scheduled = synchronized(lock) {
            if (ensureLoaded() != profileId) return@synchronized null
            val removal = state.removals.firstOrNull { it.downloadId == downloadId } ?: return@synchronized null
            synchronized(keepSignalLock) { acquireSnapshot(profileId, removal) }
        } ?: return null
        return try {
            block(scheduled)
        } finally {
            releaseScheduledRemoval(profileId, scheduled)
        }
    }

    /** Runs [transform] for each due removal of [profileId], tracking each snapshot until it finishes. */
    fun <T> mapDueScheduledRemovals(
        profileId: Int,
        nowEpochMs: Long,
        transform: (ScheduledAutoDownloadRemoval) -> T,
    ): Map<String, T> {
        val due = synchronized(lock) {
            if (ensureLoaded() != profileId) return@synchronized emptyList()
            val matching = state.removals.filter { it.dueAtEpochMs <= nowEpochMs }
            if (matching.isEmpty()) return@synchronized emptyList()
            synchronized(keepSignalLock) {
                matching.map { acquireSnapshot(profileId, it) }
            }
        }
        if (due.isEmpty()) return emptyMap()
        val results = LinkedHashMap<String, T>(due.size)
        var index = 0
        try {
            while (index < due.size) {
                val scheduled = due[index]
                try {
                    results[scheduled.removal.downloadId] = transform(scheduled)
                } finally {
                    index++
                    releaseScheduledRemoval(profileId, scheduled)
                }
            }
        } finally {
            while (index < due.size) {
                releaseScheduledRemoval(profileId, due[index])
                index++
            }
        }
        return results
    }

    private fun acquireSnapshot(profileId: Int, removal: AutoDownloadRemoval): ScheduledAutoDownloadRemoval {
        val key = profileId to removal.downloadId
        activeRemovalSnapshots[key] = (activeRemovalSnapshots[key] ?: 0) + 1
        return ScheduledAutoDownloadRemoval(
            removal = removal,
            keepEpoch = acceptedKeepEpochs[key] ?: 0L,
        )
    }

    private fun releaseScheduledRemoval(profileId: Int, scheduled: ScheduledAutoDownloadRemoval) {
        val key = profileId to scheduled.removal.downloadId
        synchronized(keepSignalLock) {
            val remaining = (activeRemovalSnapshots[key] ?: 1) - 1
            if (remaining <= 0) activeRemovalSnapshots.remove(key) else activeRemovalSnapshots[key] = remaining
            pruneKeepEpochIfIdle(key)
        }
    }

    fun hasPendingKeep(profileId: Int, downloadId: String): Boolean = synchronized(keepSignalLock) {
        (pendingKeeps[profileId to downloadId] ?: 0) > 0
    }

    internal fun trackedKeepEpochCount(): Int = synchronized(keepSignalLock) {
        acceptedKeepEpochs.size
    }

    fun isKept(profileId: Int, downloadId: String): Boolean = synchronized(lock) {
        ensureLoaded() == profileId && downloadId in state.keptDownloadIds
    }

    /** True when [showKey] is always kept for [profileId]. False when it is not the active profile. */
    fun isShowKept(profileId: Int, showKey: String): Boolean = synchronized(lock) {
        ensureLoaded() == profileId && showKey.trim() in state.keptShowKeys
    }

    /**
     * True when nothing automatic may remove [item]: it is marked Keep, a Keep is on its way, or
     * its whole show is always kept. Every automatic removal asks this, the same way it asks for Keep.
     */
    fun isProtected(profileId: Int, item: DownloadItem): Boolean = synchronized(lock) {
        ensureLoaded() == profileId && (
            item.id in state.keptDownloadIds ||
                item.showKey in state.keptShowKeys ||
                hasPendingKeep(profileId, item.id)
            )
    }

    /**
     * Turns "Always keep this show" on or off for [showKey]. Turning it on cancels the removals
     * already scheduled for [showDownloadIds], the show's current downloads, and records the
     * cancellation so a removal that is already running sees it before it touches the file.
     * Turning it off schedules nothing again: episodes watched later are handled as usual.
     * False when [profileId] is not the active profile or the key is blank, and nothing is written.
     */
    fun setShowKept(
        profileId: Int,
        showKey: String,
        kept: Boolean,
        showDownloadIds: Set<String> = emptySet(),
    ): Boolean = WatchedRemovalGuard.change {
        val key = showKey.trim()
        if (key.isEmpty() || ensureLoaded() != profileId) return@change false
        if (kept) {
            if (showDownloadIds.isNotEmpty()) {
                val epoch = cancelEpoch.incrementAndGet()
                showDownloadIds.forEach { id ->
                    val cancelKey = profileId to id
                    cancelledRemovalEpochs.remove(cancelKey)
                    cancelledRemovalEpochs[cancelKey] = epoch
                }
                trimCancelledRemovalEpochs()
            }
            save(
                profileId,
                state.copy(
                    keptShowKeys = state.keptShowKeys + key,
                    removals = state.removals.filterNot { it.downloadId in showDownloadIds },
                ),
            )
        } else {
            save(profileId, state.copy(keptShowKeys = state.keptShowKeys - key))
        }
        true
    }

    private fun trimCancelledRemovalEpochs() {
        while (cancelledRemovalEpochs.size > MaxTrackedCancelledRemovals) {
            val iterator = cancelledRemovalEpochs.entries.iterator()
            if (!iterator.hasNext()) break
            iterator.next()
            iterator.remove()
        }
    }

    fun currentCancelEpoch(): Long = cancelEpoch.value

    /** Retires random picks and schedules their removal together so a failed save can be retried. */
    fun completePlayback(
        profileId: Int,
        item: DownloadItem,
        dueAtEpochMs: Long,
        afterCancelEpoch: Long? = null,
    ): Boolean = scheduleRemoval(
        profileId, AutoDownloadRemoval(item.id, item.autoDownloadRuleKey, dueAtEpochMs), afterCancelEpoch, item,
    )

    /** True when [downloadId] was cancelled after [afterEpoch]. Absent means it was not. */
    fun wasRemovalCancelledAfter(profileId: Int, downloadId: String, afterEpoch: Long): Boolean =
        synchronized(lock) {
            (cancelledRemovalEpochs[profileId to downloadId] ?: 0L) > afterEpoch
        }

    /** Schedules [removal], replacing an earlier one of the same download. Refused for a kept or newly unwatched download. */
    fun scheduleRemoval(
        profileId: Int,
        removal: AutoDownloadRemoval,
        afterCancelEpoch: Long? = null,
    ): Boolean = scheduleRemoval(profileId, removal, afterCancelEpoch, completedItem = null)

    private fun scheduleRemoval(
        profileId: Int,
        removal: AutoDownloadRemoval,
        afterCancelEpoch: Long?,
        completedItem: DownloadItem?,
    ): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        val key = profileId to removal.downloadId
        // A later unwatch rejects the whole completion, including its random turn.
        if (afterCancelEpoch != null && (cancelledRemovalEpochs[key] ?: 0L) > afterCancelEpoch) return false
        val episodeKey = completedItem?.seasonNumber?.let { season ->
            completedItem.episodeNumber?.let { autoDownloadEpisodeKey(season, it) }
        }
        val randomRules = if (completedItem == null || episodeKey == null) emptyList() else state.rules.filter {
            it.parentMetaId.trim() == completedItem.parentMetaId.trim() && episodeKey in it.randomEpisodeKeys
        }
        val nextRules = state.rules.map { rule ->
            if (rule in randomRules) rule.retireRandom(setOf(requireNotNull(episodeKey))) else rule
        }
        val randomRewatch = removal.randomRewatch || (completedItem != null && (
            randomRules.any { it.key == removal.ruleKey && (it.mix?.randomRewatch ?: 0) > 0 } ||
                state.removals.any { it.downloadId == removal.downloadId && it.ruleKey == removal.ruleKey && it.randomRewatch }
            ))
        val scheduled = removal.copy(randomRewatch = randomRewatch)
        val allowed = !(
            hasPendingKeep(profileId, removal.downloadId) ||
            removal.downloadId in state.keptDownloadIds ||
            // Only playback completion knows the show; an always-kept show schedules nothing.
            (completedItem != null && completedItem.showKey in state.keptShowKeys) ||
            !state.allowsRemoval(removal.ruleKey)
        )
        val updated = state.copy(
            rules = nextRules,
            removals = if (allowed) state.removals.filterNot { it.downloadId == removal.downloadId } + scheduled else state.removals,
        )
        if (updated != state) save(profileId, updated)
        if (allowed) cancelledRemovalEpochs.remove(key)
        allowed
    }

    /**
     * Schedules a Surprise me skip removal regardless of delete-after-watching settings.
     * An explicit skip ([preserveKeep] false) replaces a Keep that was already recorded.
     * It does not replace a Keep or Undo that landed after that decision: pass the cancel
     * epoch from the start of Skip as [afterCancelEpoch], and whether the download was
     * already kept as [keptAtDecision]. A due skip ([preserveKeep] true) never clears either.
     */
    fun scheduleSkipRemoval(
        profileId: Int,
        removal: AutoDownloadRemoval,
        preserveKeep: Boolean = false,
        afterCancelEpoch: Long? = null,
        keptAtDecision: Boolean? = null,
    ): Boolean = synchronized(lock) {
        if (!removal.isSurpriseSkip || ensureLoaded() != profileId) return false
        if (!explicitSkipStands(profileId, removal.downloadId, preserveKeep, afterCancelEpoch, keptAtDecision)) {
            return false
        }
        cancelledRemovalEpochs.remove(profileId to removal.downloadId)
        save(
            profileId,
            state.copy(
                removals = state.removals.filterNot { it.downloadId == removal.downloadId } + removal,
                keptDownloadIds = if (preserveKeep) state.keptDownloadIds else state.keptDownloadIds - removal.downloadId,
                keptRemovals = if (preserveKeep) {
                    state.keptRemovals
                } else {
                    state.keptRemovals.filterNot { it.downloadId == removal.downloadId }
                },
            ),
        )
        true
    }

    /**
     * Applies an explicit Skip to a download that is not ready for a removal yet.
     * The same newer-intent rule as [scheduleSkipRemoval] decides. When the skip still
     * stands, an earlier Keep is cleared and no removal is added. A Keep or Undo that
     * landed after the decision is left in place.
     */
    fun releaseKeptForExplicitSkip(
        profileId: Int,
        downloadId: String,
        afterCancelEpoch: Long? = null,
        keptAtDecision: Boolean? = null,
    ): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        if (!explicitSkipStands(profileId, downloadId, preserveKeep = false, afterCancelEpoch, keptAtDecision)) {
            return false
        }
        cancelledRemovalEpochs.remove(profileId to downloadId)
        val nextKeptIds = state.keptDownloadIds - downloadId
        val nextKeptRemovals = state.keptRemovals.filterNot { it.downloadId == downloadId }
        if (nextKeptIds != state.keptDownloadIds || nextKeptRemovals != state.keptRemovals) {
            save(
                profileId,
                state.copy(
                    keptDownloadIds = nextKeptIds,
                    keptRemovals = nextKeptRemovals,
                ),
            )
        }
        true
    }

    /** Caller holds [lock]. */
    private fun explicitSkipStands(
        profileId: Int,
        downloadId: String,
        preserveKeep: Boolean,
        afterCancelEpoch: Long?,
        keptAtDecision: Boolean?,
    ): Boolean {
        val key = profileId to downloadId
        val newerCancel = afterCancelEpoch != null && (cancelledRemovalEpochs[key] ?: 0L) > afterCancelEpoch
        val keepInProgress = hasPendingKeep(profileId, downloadId)
        val keptNow = downloadId in state.keptDownloadIds
        if (preserveKeep && (keepInProgress || keptNow || newerCancel)) return false
        // Keep or Undo finished after Pending was published. Leave that protection in place.
        if (!preserveKeep && keptAtDecision != null && (keepInProgress || newerCancel || (keptNow && !keptAtDecision))) {
            return false
        }
        return true
    }

    /** Drops [removal] if it is still the one scheduled for its download. */
    fun dropRemoval(profileId: Int, removal: AutoDownloadRemoval): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        save(profileId, state.copy(removals = state.removals - removal))
        true
    }

    /** Drops a cancelled removal unless Keep has stepped in for its download since [scheduled] was read. */
    fun cancelRemoval(profileId: Int, scheduled: ScheduledAutoDownloadRemoval): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        val key = profileId to scheduled.removal.downloadId
        val keptSinceStart = synchronized(keepSignalLock) {
            (pendingKeeps[key] ?: 0) > 0 || (acceptedKeepEpochs[key] ?: 0L) != scheduled.keepEpoch
        }
        if (keptSinceStart) return false
        save(profileId, state.copy(removals = state.removals - scheduled.removal))
        true
    }

    /** Cancels any scheduled or kept-aside removal for [downloadIds]. */
    fun cancelRemovals(profileId: Int, downloadIds: Set<String>): Boolean = WatchedRemovalGuard.change {
        if (downloadIds.isEmpty() || ensureLoaded() != profileId) return@change false
        val epoch = cancelEpoch.incrementAndGet()
        synchronized(lock) {
            downloadIds.forEach { id ->
                val key = profileId to id
                cancelledRemovalEpochs.remove(key)
                cancelledRemovalEpochs[key] = epoch
            }
            trimCancelledRemovalEpochs()
        }
        val nextRemovals = state.removals.filterNot { it.downloadId in downloadIds }
        val nextKeptRemovals = state.keptRemovals.filterNot { it.downloadId in downloadIds }
        if (nextRemovals.size == state.removals.size && nextKeptRemovals.size == state.keptRemovals.size) {
            return@change false
        }
        save(
            profileId,
            state.copy(
                removals = nextRemovals,
                keptRemovals = nextKeptRemovals,
            ),
        )
        true
    }

    /**
     * Atomically marks [downloadId] as Keep and updates [entry] in [recentlyDeleted] (dropping it
     * on full restore, updating its Trash pointer when un-restored subtitles remain, or clearing
     * its Undo fields when nothing remains in Trash) in a single durable write. Returns false
     * without changing stored or in-memory state when persistence fails or [profileId] is no longer
     * active.
     */
    fun commitUndoRestore(
        profileId: Int,
        downloadId: String,
        entry: AutoDownloadDeleted,
        remainingTrashed: TrashedWatchedFile? = null,
        clearUndoOnly: Boolean = false,
    ): Boolean {
        val key = profileId to downloadId
        synchronized(keepSignalLock) {
            pendingKeeps[key] = (pendingKeeps[key] ?: 0) + 1
        }
        var settled = false
        try {
            return WatchedRemovalGuard.signalChange {
                afterSignallingKeep()
                synchronized(lock) {
                    try {
                        if (runCatching { ensureLoaded() }.getOrNull() != profileId) return@synchronized false
                        val previousRaw = runCatching { payloads.loadFresh(profileId) }.getOrNull()
                        val scheduled = state.removals.firstOrNull { it.downloadId == downloadId }
                        val nextRecentlyDeleted = when {
                            remainingTrashed != null && remainingTrashed.canRestore ->
                                state.recentlyDeleted.map { current ->
                                    if (current == entry) current.copy(trashed = remainingTrashed) else current
                                }
                            clearUndoOnly ->
                                state.recentlyDeleted.map { current ->
                                    if (current == entry) current.copy(restorableItem = null, trashed = null) else current
                                }
                            else ->
                                state.recentlyDeleted.filterNot { it == entry }
                        }
                        val updated = state.copy(
                            removals = state.removals.filterNot { it.downloadId == downloadId },
                            keptDownloadIds = state.keptDownloadIds + downloadId,
                            keptRemovals = if (scheduled != null) {
                                state.keptRemovals.filterNot { it.downloadId == downloadId } + scheduled
                            } else {
                                state.keptRemovals
                            },
                            recentlyDeleted = nextRecentlyDeleted,
                        ).normalized()
                        if (updated != state && !writeDurably(profileId, updated, previousRaw)) {
                            return@synchronized false
                        }
                        publishState(updated)
                        synchronized(keepSignalLock) {
                            if ((activeRemovalSnapshots[key] ?: 0) > 0) {
                                acceptedKeepEpochs[key] = (acceptedKeepEpochs[key] ?: 0L) + 1L
                            }
                            decrementPendingKeep(key)
                            settled = true
                        }
                        true
                    } finally {
                        if (!settled) {
                            synchronized(keepSignalLock) {
                                decrementPendingKeep(key)
                                settled = true
                            }
                        }
                    }
                }
            }
        } finally {
            if (!settled) {
                synchronized(keepSignalLock) {
                    decrementPendingKeep(key)
                }
            }
        }
    }

    /** Keeps a download for good: its scheduled removal is set aside and none is scheduled again. */
    fun keep(profileId: Int, downloadId: String): Boolean {
        val key = profileId to downloadId
        synchronized(keepSignalLock) {
            pendingKeeps[key] = (pendingKeeps[key] ?: 0) + 1
        }
        var settled = false
        try {
            return WatchedRemovalGuard.signalChange {
                afterSignallingKeep()
                synchronized(lock) {
                    try {
                        if (ensureLoaded() != profileId) return@synchronized false
                        val scheduled = state.removals.firstOrNull { it.downloadId == downloadId }
                        save(
                            profileId,
                            state.copy(
                                removals = state.removals.filterNot { it.downloadId == downloadId },
                                keptDownloadIds = state.keptDownloadIds + downloadId,
                                keptRemovals = if (scheduled != null) {
                                    state.keptRemovals.filterNot { it.downloadId == downloadId } + scheduled
                                } else {
                                    state.keptRemovals
                                },
                            ),
                        )
                        synchronized(keepSignalLock) {
                            if ((activeRemovalSnapshots[key] ?: 0) > 0) {
                                acceptedKeepEpochs[key] = (acceptedKeepEpochs[key] ?: 0L) + 1L
                            }
                            decrementPendingKeep(key)
                            settled = true
                        }
                        true
                    } finally {
                        if (!settled) {
                            synchronized(keepSignalLock) {
                                decrementPendingKeep(key)
                                settled = true
                            }
                        }
                    }
                }
            }
        } finally {
            if (!settled) {
                synchronized(keepSignalLock) {
                    decrementPendingKeep(key)
                }
            }
        }
    }

    private fun decrementPendingKeep(key: Pair<Int, String>) {
        val remaining = (pendingKeeps[key] ?: 1) - 1
        if (remaining <= 0) pendingKeeps.remove(key) else pendingKeeps[key] = remaining
        pruneKeepEpochIfIdle(key)
    }

    private fun pruneKeepEpochIfIdle(key: Pair<Int, String>) {
        if ((activeRemovalSnapshots[key] ?: 0) == 0 && (pendingKeeps[key] ?: 0) == 0) {
            acceptedKeepEpochs.remove(key)
        }
    }

    /** Undoing Keep puts back a removal Keep set aside, with a fresh hold when its time has passed. */
    fun undoKeep(
        profileId: Int,
        downloadId: String,
        nowEpochMs: () -> Long = this.nowEpochMs,
        holdMs: Long = DeleteAfterWatching.DefaultHoldMs,
    ): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        val now = nowEpochMs()
        val kept = state.keptRemovals.firstOrNull { it.downloadId == downloadId }
        val restored = kept?.copy(
            dueAtEpochMs = if (kept.dueAtEpochMs > now) kept.dueAtEpochMs else now + holdMs,
        )
        save(
            profileId,
            state.copy(
                removals = if (restored != null) {
                    state.removals.filterNot { it.downloadId == downloadId } + restored
                } else {
                    state.removals
                },
                keptDownloadIds = state.keptDownloadIds - downloadId,
                keptRemovals = state.keptRemovals.filterNot { it.downloadId == downloadId },
            ),
        )
        true
    }

    /** The storage limit for automatic downloads of that profile, in gigabytes. Null means no limit. */
    val storageLimitGb: StateFlow<Int?> = _storageLimitGb.asStateFlow()

    /** The combined storage limit for all downloads of that profile, in gigabytes. Null means no limit. */
    val totalStorageLimitGb: StateFlow<Int?> = _totalStorageLimitGb.asStateFlow()

    fun storageLimitBytes(): Long? = synchronized(lock) {
        ensureLoaded()
        state.storageLimitGb?.let { it * BytesPerGigabyte }
    }

    fun totalStorageLimitBytes(): Long? = synchronized(lock) {
        ensureLoaded()
        state.totalStorageLimitGb?.let { it * BytesPerGigabyte }
    }

    /** False when [profileId] is not the active profile, in which case nothing is changed. */
    fun setStorageLimit(profileId: Int, limitGb: Int?): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        save(profileId, state.copy(storageLimitGb = limitGb).normalized())
        true
    }

    /** False when [profileId] is not the active profile, in which case nothing is changed. */
    fun setTotalStorageLimit(profileId: Int, limitGb: Int?): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        save(profileId, state.copy(totalStorageLimitGb = limitGb).normalized())
        true
    }

    /** The active profile, with its rules loaded. */
    fun profileId(): Int = synchronized(lock) { ensureLoaded() }

    fun currentRules(): List<AutoDownloadRule> = synchronized(lock) {
        ensureLoaded()
        state.rules
    }

    /**
     * Remembers that [profileId] confirmed a season download of [ruleKey] without keeping new episodes.
     * A second call changes nothing. A show that already has a rule is left as it is: the rule is the
     * later choice. False when [profileId] is no longer active, or the key is blank, and nothing is written.
     */
    fun declineKeepDownloading(profileId: Int, ruleKey: String): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        val key = ruleKey.trim()
        if (key.isEmpty()) return false
        if (state.rules.any { it.key == key } || key in state.declinedKeepDownloading) return true
        save(profileId, state.copy(declinedKeepDownloading = state.declinedKeepDownloading + key))
        true
    }

    fun rule(profileId: Int, ruleKey: String): AutoDownloadRule? = synchronized(lock) {
        if (ensureLoaded() != profileId) return null
        state.rules.firstOrNull { it.key == ruleKey }
    }

    /** Adds [rule] or replaces the rule of the same show. What the earlier rule downloaded is kept. */
    fun upsert(profileId: Int, rule: AutoDownloadRule, shuffleRandom: Boolean = false): Boolean {
        val saveRule = {
            change(profileId) { rules ->
                val existing = rules.firstOrNull { it.key == rule.key }
                val randomState = if (shuffleRandom) existing?.retireRandom(existing.randomEpisodeKeys.toSet()) else existing
                val saved = rule.normalized().copy(
                    ownedEpisodeKeys = rule.ownedEpisodeKeys + existing?.ownedEpisodeKeys.orEmpty(),
                    randomEpisodeKeys = randomState?.randomEpisodeKeys ?: rule.randomEpisodeKeys,
                    randomHistory = randomState?.randomHistory ?: rule.randomHistory,
                    randomRetiredKeys = randomState?.randomRetiredKeys ?: rule.randomRetiredKeys,
                )
                if (existing == null) rules + saved else rules.map { if (it.key == saved.key) saved else it }
            }
        }
        // Signal before reading the existing rule, since that read also waits for the removal lock.
        return if (!rule.deleteAfterWatching) WatchedRemovalGuard.change(saveRule) else saveRule()
    }

    /** Removes a rule and the removals that were scheduled because of it. */
    fun remove(profileId: Int, ruleKey: String): Boolean = WatchedRemovalGuard.change {
        if (ensureLoaded() != profileId) return@change false
        save(
            profileId,
            state.copy(
                rules = state.rules.filterNot { it.key == ruleKey },
                removals = state.removals.filterNot { it.ruleKey == ruleKey },
                keptRemovals = state.keptRemovals.filterNot { it.ruleKey == ruleKey },
            ),
        )
        true
    }

    fun update(profileId: Int, ruleKey: String, transform: (AutoDownloadRule) -> AutoDownloadRule): Boolean =
        change(profileId) { rules -> rules.map { if (it.key == ruleKey) transform(it) else it } }

    /** False when [profileId] is not the active profile, in which case nothing is changed. */
    private fun change(profileId: Int, transform: (List<AutoDownloadRule>) -> List<AutoDownloadRule>): Boolean =
        synchronized(lock) {
            if (ensureLoaded() != profileId) return false
            save(profileId, state.copy(rules = transform(state.rules)))
            true
        }

    private fun save(profileId: Int, changed: StoredAutoDownloads) {
        val updated = changed.normalized()
        if (updated == state) return
        // Written first: when that fails, nothing in memory has changed, so what is shown is what is stored.
        payloads.save(profileId, json.encodeToString(updated))
        publishState(updated)
    }

    private fun publishState(updated: StoredAutoDownloads) {
        state = updated
        _deleteAfterWatchingMode.value = updated.deleteAfterWatchingMode
        _keptDownloadIds.value = updated.keptDownloadIds
        _keptShowKeys.value = updated.keptShowKeys
        _rules.value = updated.rules
        _storageLimitGb.value = updated.storageLimitGb
        _totalStorageLimitGb.value = updated.totalStorageLimitGb
        _makeRoomAutomatically.value = updated.makeRoomAutomatically
        _removals.value = updated.removals
        _recentlyDeleted.value = updated.recentlyDeleted
        _declinedKeepDownloading.value = updated.declinedKeepDownloading
    }

    private fun writeDurably(
        profileId: Int,
        updated: StoredAutoDownloads,
        previousRaw: String?,
    ): Boolean {
        val encoded = json.encodeToString(updated)
        if (runCatching { payloads.save(profileId, encoded) }.isFailure) return false
        if (runCatching { payloads.sync() }.getOrDefault(false)) return true
        runCatching { payloads.save(profileId, previousRaw ?: json.encodeToString(StoredAutoDownloads())) }
        return false
    }

    private fun StoredAutoDownloads.withCommittedRemoval(
        deleted: AutoDownloadDeleted,
        ruleKey: String?,
        ownedEpisodeKey: String?,
        droppedDownloadId: String?,
        droppedRemoval: AutoDownloadRemoval?,
    ): StoredAutoDownloads {
        val nextRules = if (ruleKey != null && ownedEpisodeKey != null) {
            rules.map { rule ->
                if (rule.key == ruleKey) rule.copy(ownedEpisodeKeys = rule.ownedEpisodeKeys + ownedEpisodeKey) else rule
            }
        } else {
            rules
        }
        val nextRemovals = removals.filterNot { current ->
            (droppedRemoval != null && current == droppedRemoval) ||
                (droppedDownloadId != null && current.downloadId == droppedDownloadId)
        }
        val nextKeptRemovals = if (droppedDownloadId != null) {
            keptRemovals.filterNot { it.downloadId == droppedDownloadId }
        } else {
            keptRemovals
        }
        val cutoff = deleted.atEpochMs - RecentlyDeletedMs
        val nextRecentlyDeleted = recentlyDeleted.filter { it.canUndo || it.atEpochMs >= cutoff } + deleted
        return copy(
            rules = nextRules,
            removals = nextRemovals,
            keptRemovals = nextKeptRemovals,
            recentlyDeleted = nextRecentlyDeleted,
        )
    }

    private fun ensureLoaded(): Int {
        val active = activeProfileId()
        if (loadedProfileId != active) {
            val loaded = read(active)
            loadedProfileId = active
            publishState(loaded)
        }
        return active
    }

    private fun read(profileId: Int): StoredAutoDownloads =
        readFromRaw(profileId, payloads.load(profileId))

    private fun readFromRaw(profileId: Int, rawPayload: String?): StoredAutoDownloads {
        val payload = rawPayload?.takeIf { it.isNotBlank() } ?: return StoredAutoDownloads()
        return runCatching {
            json.decodeFromString<StoredAutoDownloads>(payload).normalized()
        }.getOrElse {
            runCatching { payloads.saveUnreadable(profileId, payload) }
            StoredAutoDownloads()
        }
    }

    private fun StoredAutoDownloads.normalized(): StoredAutoDownloads {
        val normalizedRules = rules.map(AutoDownloadRule::normalized).distinctBy { it.key }
        val ruleKeys = normalizedRules.mapTo(HashSet()) { it.key }
        return copy(
            rules = normalizedRules,
            recentlyDeleted = trimRecentlyDeleted(recentlyDeleted),
            declinedKeepDownloading = declinedKeepDownloading.mapNotNullTo(mutableSetOf()) { raw ->
                raw.trim().takeIf { it.isNotEmpty() && it !in ruleKeys }
            },
            keptShowKeys = keptShowKeys.mapNotNullTo(mutableSetOf()) { raw -> raw.trim().takeIf { it.isNotEmpty() } },
            storageLimitGb = if (storageLimitGb in storageLimitOptionsGb) storageLimitGb else DefaultStorageLimitGb,
            totalStorageLimitGb = if (totalStorageLimitGb in totalStorageLimitOptionsGb) totalStorageLimitGb else null,
            // Changing the setting or a rule drops removals immediately, including before they are due.
            // A Surprise me skip stays even when delete-after-watching would drop a normal removal.
            removals = removals
                .distinctBy { it.downloadId }
                .filter { it.downloadId !in keptDownloadIds && allowsRemoval(it) },
            keptRemovals = keptRemovals
                .distinctBy { it.downloadId }
                .filter { it.downloadId in keptDownloadIds && allowsRemoval(it) },
        )
    }

    private fun trimRecentlyDeleted(entries: List<AutoDownloadDeleted>): List<AutoDownloadDeleted> {
        val nonUndoIndices = entries.indices.filter { !entries[it].canUndo }
        if (nonUndoIndices.size <= MaxRecentlyDeleted) return entries
        val droppedNonUndo = nonUndoIndices.dropLast(MaxRecentlyDeleted).toHashSet()
        return entries.filterIndexed { index, _ -> index !in droppedNonUndo }
    }

    companion object {
        const val DefaultStorageLimitGb = 50
        const val RecentlyDeletedMs = 7L * 24 * 60 * 60 * 1000
        const val MaxRecentlyDeleted = 20
        private const val MaxTrackedCancelledRemovals = 256
        val storageLimitOptionsGb: List<Int?> = listOf(null, 10, 25, 50, 100, 250)
        val totalStorageLimitOptionsGb: List<Int?> = listOf(null, 10, 25, 50, 100, 250, 500)
    }
}
