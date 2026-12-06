package com.nuvio.app.features.downloads

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal interface SurpriseMePayloads {
    fun load(profileId: Int): String?
    fun loadFresh(profileId: Int): String? = load(profileId)
    fun save(profileId: Int, payload: String)
    fun saveUnreadable(profileId: Int, payload: String)
    fun sync(): Boolean = true
}

internal object PlatformSurpriseMePayloads : SurpriseMePayloads {
    override fun load(profileId: Int): String? = SurpriseMeStorage.loadPayload(profileId)
    override fun loadFresh(profileId: Int): String? = SurpriseMeStorage.loadFreshPayload(profileId)
    override fun save(profileId: Int, payload: String) = SurpriseMeStorage.savePayload(profileId, payload)
    override fun saveUnreadable(profileId: Int, payload: String) =
        SurpriseMeStorage.saveUnreadablePayload(profileId, payload)
    override fun sync(): Boolean = SurpriseMeStorage.syncPayload()
}

@Serializable
private data class StoredSurpriseMe(
    val enabled: Boolean = SurpriseMeDefaults.DefaultEnabled,
    val targetCount: Int = SurpriseMeDefaults.DefaultCount,
    val picks: List<SurprisePick> = emptyList(),
    val skippedTitles: List<SkippedSurpriseTitle> = emptyList(),
    val finishedIdentities: List<SurprisePickIdentity> = emptyList(),
    val pendingTraktHides: List<PendingTraktHide> = emptyList(),
    val autoDownloadOffer: SurpriseSeriesAutoDownloadOffer? = null,
) {
    fun normalized(): StoredSurpriseMe = copy(
        targetCount = targetCount.takeIf { it in SurpriseMeDefaults.countOptions } ?: SurpriseMeDefaults.DefaultCount,
        picks = picks.distinctBy { it.pickKey },
        skippedTitles = dedupeSkipped(skippedTitles),
        finishedIdentities = dedupeIdentities(finishedIdentities),
        pendingTraktHides = dedupePendingHides(pendingTraktHides),
    )

    private fun dedupeSkipped(list: List<SkippedSurpriseTitle>): List<SkippedSurpriseTitle> {
        val result = mutableListOf<SkippedSurpriseTitle>()
        for (entry in list) {
            if (result.none { it.identity.matches(entry.identity) }) {
                result += entry
            }
        }
        return result
    }

    private fun dedupeIdentities(list: List<SurprisePickIdentity>): List<SurprisePickIdentity> {
        val result = mutableListOf<SurprisePickIdentity>()
        for (entry in list) {
            if (result.none { it.matches(entry) }) {
                result += entry
            }
        }
        return result
    }

    private fun dedupePendingHides(list: List<PendingTraktHide>): List<PendingTraktHide> {
        val result = mutableListOf<PendingTraktHide>()
        for (entry in list) {
            if (result.none { it.identity.matches(entry.identity) }) {
                result += entry
            }
        }
        return result
    }
}

internal class SurpriseMeStore(
    private val payloads: SurpriseMePayloads = PlatformSurpriseMePayloads,
    private val activeProfileId: () -> Int,
) {
    private val lock = SynchronizedObject()
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private var loadedProfileId: Int? = null
    private var state = StoredSurpriseMe()

    private val _enabled = MutableStateFlow(SurpriseMeDefaults.DefaultEnabled)
    private val _targetCount = MutableStateFlow(SurpriseMeDefaults.DefaultCount)
    private val _picks = MutableStateFlow<List<SurprisePick>>(emptyList())
    private val _skippedTitles = MutableStateFlow<List<SkippedSurpriseTitle>>(emptyList())
    private val _pendingTraktHides = MutableStateFlow<List<PendingTraktHide>>(emptyList())
    private val _autoDownloadOffer = MutableStateFlow<SurpriseSeriesAutoDownloadOffer?>(null)

    val enabled: StateFlow<Boolean> = _enabled.asStateFlow()
    val targetCount: StateFlow<Int> = _targetCount.asStateFlow()
    val picks: StateFlow<List<SurprisePick>> = _picks.asStateFlow()
    val skippedTitles: StateFlow<List<SkippedSurpriseTitle>> = _skippedTitles.asStateFlow()
    val pendingTraktHides: StateFlow<List<PendingTraktHide>> = _pendingTraktHides.asStateFlow()
    val autoDownloadOffer: StateFlow<SurpriseSeriesAutoDownloadOffer?> = _autoDownloadOffer.asStateFlow()

    fun profileId(): Int = synchronized(lock) { ensureLoaded() }

    fun isEnabled(profileId: Int): Boolean = synchronized(lock) {
        ensureLoaded() == profileId && state.enabled
    }

    fun targetCount(profileId: Int): Int = synchronized(lock) {
        if (ensureLoaded() == profileId) state.targetCount else SurpriseMeDefaults.DefaultCount
    }

    fun currentPicks(profileId: Int): List<SurprisePick> = synchronized(lock) {
        if (ensureLoaded() == profileId) state.picks else emptyList()
    }

    fun skippedTitles(profileId: Int): List<SkippedSurpriseTitle> = synchronized(lock) {
        if (ensureLoaded() == profileId) state.skippedTitles else emptyList()
    }

    fun finishedIdentities(profileId: Int): List<SurprisePickIdentity> = synchronized(lock) {
        if (ensureLoaded() == profileId) state.finishedIdentities else emptyList()
    }

    fun pendingTraktHides(profileId: Int): List<PendingTraktHide> = synchronized(lock) {
        if (ensureLoaded() == profileId) state.pendingTraktHides else emptyList()
    }

    fun isSkipped(profileId: Int, identity: SurprisePickIdentity): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        state.skippedTitles.any { it.identity.matches(identity) }
    }

    fun isSkippedOrFinished(profileId: Int, identity: SurprisePickIdentity): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        state.skippedTitles.any { it.identity.matches(identity) } ||
            state.finishedIdentities.any { it.matches(identity) }
    }

    fun setEnabled(profileId: Int, enabled: Boolean): Boolean = mutateActive(profileId) {
        it.copy(enabled = enabled)
    }

    fun setTargetCount(profileId: Int, count: Int): Boolean {
        val normalized = count.takeIf { it in SurpriseMeDefaults.countOptions } ?: return false
        return mutateActive(profileId) { it.copy(targetCount = normalized) }
    }

    fun upsertPick(profileId: Int, pick: SurprisePick): Boolean = mutateActive(profileId) { current ->
        val existingIndex = current.picks.indexOfFirst { it.pickKey == pick.pickKey || it.identity.matches(pick.identity) }
        val updated = if (existingIndex >= 0) {
            current.picks.toMutableList().apply { set(existingIndex, pick) }
        } else {
            current.picks + pick
        }
        current.copy(picks = updated)
    }

    fun removePick(profileId: Int, pickKey: String): Boolean = mutateForProfile(profileId) { current ->
        current.copy(picks = current.picks.filterNot { it.pickKey == pickKey })
    }

    fun markKept(profileId: Int, pickKey: String): Boolean = mutateActive(profileId) { current ->
        current.copy(
            picks = current.picks.map { pick ->
                if (pick.pickKey == pickKey) {
                    pick.copy(
                        status = SurprisePickStatus.Kept,
                        preSkipStatus = SurprisePickStatus.Kept,
                        skipDueAtEpochMs = null,
                    )
                } else {
                    pick
                }
            },
        )
    }

    fun markKeptByDownloadId(profileId: Int, downloadId: String): Boolean = mutateActive(profileId) { current ->
        current.copy(
            picks = current.picks.map { pick ->
                if (pick.downloadId == downloadId) {
                    pick.copy(
                        status = SurprisePickStatus.Kept,
                        preSkipStatus = SurprisePickStatus.Kept,
                        skipDueAtEpochMs = null,
                    )
                } else {
                    pick
                }
            },
        )
    }

    /**
     * Marks [pickKey] as pending skip with a local never-again entry immediately so it cannot
     * be re-picked during the short Undo window. If Undo is chosen, [undoPendingSkip] removes it.
     */
    fun markPendingSkip(
        profileId: Int,
        pickKey: String,
        dueAtEpochMs: Long,
        nowEpochMs: Long,
        cancelEpoch: Long = 0L,
    ): SurprisePick? {
        var result: SurprisePick? = null
        val saved = mutateActive(profileId) { current ->
            val target = current.picks.firstOrNull { it.pickKey == pickKey } ?: return@mutateActive current
            val preStatus = if (target.status == SurprisePickStatus.PendingSkip) {
                target.preSkipStatus
            } else {
                target.status
            }
            val updatedPick = target.copy(
                status = SurprisePickStatus.PendingSkip,
                preSkipStatus = preStatus,
                skipDueAtEpochMs = dueAtEpochMs,
                skipCancelEpoch = cancelEpoch,
            )
            result = updatedPick
            val skippedEntry = SkippedSurpriseTitle(
                identity = target.identity,
                title = target.title,
                skippedAtEpochMs = nowEpochMs,
            )
            val nextSkipped = if (current.skippedTitles.any { it.identity.matches(target.identity) }) {
                current.skippedTitles
            } else {
                current.skippedTitles + skippedEntry
            }
            current.copy(
                picks = current.picks.map { if (it.pickKey == pickKey) updatedPick else it },
                skippedTitles = nextSkipped,
            )
        }
        return if (saved) result else null
    }

    fun undoPendingSkip(profileId: Int, pickKey: String): SurprisePick? {
        var restored: SurprisePick? = null
        val saved = mutateActive(profileId) { current ->
            val target = current.picks.firstOrNull { it.pickKey == pickKey } ?: return@mutateActive current
            val updatedPick = target.copy(
                status = target.preSkipStatus,
                skipDueAtEpochMs = null,
            )
            restored = updatedPick
            current.copy(
                picks = current.picks.map { if (it.pickKey == pickKey) updatedPick else it },
                skippedTitles = current.skippedTitles.filterNot { it.identity.matches(target.identity) },
            )
        }
        return if (saved) restored else null
    }

    fun commitSkip(
        profileId: Int,
        pickKey: String?,
        identity: SurprisePickIdentity,
        title: String,
        nowEpochMs: Long,
        queueTraktHide: Boolean,
    ): Boolean = mutateForProfile(profileId) { current ->
        val nextSkipped = if (current.skippedTitles.any { it.identity.matches(identity) }) {
            current.skippedTitles
        } else {
            current.skippedTitles + SkippedSurpriseTitle(
                identity = identity,
                title = title,
                skippedAtEpochMs = nowEpochMs,
            )
        }
        val nextHides = if (queueTraktHide && current.pendingTraktHides.none { it.identity.matches(identity) }) {
            current.pendingTraktHides + PendingTraktHide(identity = identity, nextAttemptEpochMs = nowEpochMs)
        } else {
            current.pendingTraktHides
        }
        current.copy(
            picks = current.picks.filterNot {
                (pickKey != null && it.pickKey == pickKey) || it.identity.matches(identity)
            },
            skippedTitles = nextSkipped,
            pendingTraktHides = nextHides,
        )
    }

    fun recordLocallySkippedWithoutTrakt(
        profileId: Int,
        pickKey: String?,
        identity: SurprisePickIdentity,
        title: String,
        nowEpochMs: Long,
    ): Boolean = commitSkip(
        profileId = profileId,
        pickKey = pickKey,
        identity = identity,
        title = title,
        nowEpochMs = nowEpochMs,
        queueTraktHide = false,
    )

    fun removeSkippedByIdentity(profileId: Int, identity: SurprisePickIdentity): Boolean =
        mutateForProfile(profileId) { current ->
            current.copy(
                skippedTitles = current.skippedTitles.filterNot { it.identity.matches(identity) },
                pendingTraktHides = current.pendingTraktHides.filterNot { it.identity.matches(identity) },
            )
        }

    fun markFinished(
        profileId: Int,
        pickKey: String?,
        identity: SurprisePickIdentity,
        offer: SurpriseSeriesAutoDownloadOffer? = null,
    ): Boolean = mutateForProfile(profileId) { current ->
        val nextFinished = if (current.finishedIdentities.any { it.matches(identity) }) {
            current.finishedIdentities
        } else {
            current.finishedIdentities + identity
        }
        current.copy(
            picks = current.picks.filterNot {
                (pickKey != null && it.pickKey == pickKey) || it.identity.matches(identity)
            },
            finishedIdentities = nextFinished,
            autoDownloadOffer = offer ?: current.autoDownloadOffer,
        )
    }

    fun setAutoDownloadOffer(profileId: Int, offer: SurpriseSeriesAutoDownloadOffer?): Boolean =
        mutateForProfile(profileId) { current ->
            current.copy(autoDownloadOffer = offer)
        }

    fun markTraktHideDelivered(profileId: Int, identity: SurprisePickIdentity): Boolean =
        mutateForProfile(profileId) { current ->
            current.copy(
                pendingTraktHides = current.pendingTraktHides.filterNot { it.identity.matches(identity) },
            )
        }

    fun rescheduleTraktHide(
        profileId: Int,
        identity: SurprisePickIdentity,
        nextAttemptEpochMs: Long,
        attempts: Int,
    ): Boolean = mutateForProfile(profileId) { current ->
        current.copy(
            pendingTraktHides = current.pendingTraktHides.map { hide ->
                if (hide.identity.matches(identity)) {
                    hide.copy(nextAttemptEpochMs = nextAttemptEpochMs, attempts = attempts)
                } else {
                    hide
                }
            },
        )
    }

    private fun mutateActive(
        profileId: Int,
        transform: (StoredSurpriseMe) -> StoredSurpriseMe,
    ): Boolean = synchronized(lock) {
        if (ensureLoaded() != profileId) return false
        val updated = transform(state).normalized()
        if (updated == state) return true
        val previousRaw = runCatching { payloads.loadFresh(profileId) }.getOrNull()
        if (!writeDurably(profileId, updated, previousRaw)) return false
        publishState(updated)
        true
    }

    private fun mutateForProfile(
        profileId: Int,
        transform: (StoredSurpriseMe) -> StoredSurpriseMe,
    ): Boolean = synchronized(lock) {
        val active = ensureLoaded()
        if (active == profileId) {
            val updated = transform(state).normalized()
            if (updated == state) return true
            val previousRaw = runCatching { payloads.loadFresh(profileId) }.getOrNull()
            if (!writeDurably(profileId, updated, previousRaw)) return false
            publishState(updated)
            return true
        }
        val raw = runCatching { payloads.loadFresh(profileId) }.getOrNull()
        val base = readFromRaw(profileId, raw)
        val updated = transform(base).normalized()
        if (updated == base) return true
        writeDurably(profileId, updated, raw)
    }

    private fun writeDurably(
        profileId: Int,
        updated: StoredSurpriseMe,
        previousRaw: String?,
    ): Boolean {
        val encoded = json.encodeToString(updated)
        if (runCatching { payloads.save(profileId, encoded) }.isFailure) return false
        if (runCatching { payloads.sync() }.getOrDefault(false)) return true
        runCatching { payloads.save(profileId, previousRaw ?: json.encodeToString(StoredSurpriseMe())) }
        return false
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

    private fun read(profileId: Int): StoredSurpriseMe =
        readFromRaw(profileId, payloads.load(profileId))

    private fun readFromRaw(profileId: Int, rawPayload: String?): StoredSurpriseMe {
        val payload = rawPayload?.takeIf { it.isNotBlank() } ?: return StoredSurpriseMe()
        return runCatching {
            json.decodeFromString<StoredSurpriseMe>(payload).normalized()
        }.getOrElse {
            runCatching { payloads.saveUnreadable(profileId, payload) }
            StoredSurpriseMe()
        }
    }

    private fun publishState(updated: StoredSurpriseMe) {
        state = updated
        _enabled.value = updated.enabled
        _targetCount.value = updated.targetCount
        _picks.value = updated.picks
        _skippedTitles.value = updated.skippedTitles
        _pendingTraktHides.value = updated.pendingTraktHides
        _autoDownloadOffer.value = updated.autoDownloadOffer
    }
}
