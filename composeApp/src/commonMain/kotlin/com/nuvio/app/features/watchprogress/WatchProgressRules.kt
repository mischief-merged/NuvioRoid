package com.nuvio.app.features.watchprogress

import com.nuvio.app.features.watching.domain.DefaultContinueWatchingLimit
import com.nuvio.app.features.watching.domain.WatchingContentRef
import com.nuvio.app.features.watching.domain.WatchingProgressRecord
import com.nuvio.app.features.watching.domain.continueWatchingProgressEntries
import com.nuvio.app.features.watching.domain.isProgressComplete
import com.nuvio.app.features.watching.domain.isSeriesLikeWatchingContentType
import com.nuvio.app.features.watching.domain.resumeProgressForSeries
import com.nuvio.app.features.watching.domain.shouldStoreProgress
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal const val ContinueWatchingLimit = DefaultContinueWatchingLimit
private const val WatchProgressSnapshotConflictToleranceMs = 1_000L

@Serializable
internal data class StoredWatchProgressPayload(
    val entries: List<WatchProgressEntry> = emptyList(),
    val lastSuccessfulPushEpochMs: Long = 0L,
    val deltaCursorEventId: Long = 0L,
    val deltaInitialized: Boolean = false,
    val dirtyProgressKeys: Set<String> = emptySet(),
    val locallyFinishedEpisodeKeys: Set<String> = emptySet(),
    val locallyFinishedEpisodeGroups: List<Set<String>> = emptyList(),
)

internal data class LocallyFinishedEpisodeAlias(
    val parentMetaId: String,
    val seasonNumber: Int,
    val episodeNumber: Int,
)

internal fun localFinishedEpisodeKey(
    parentMetaId: String,
    seasonNumber: Int,
    episodeNumber: Int,
): String = "${parentMetaId.trim()}|$seasonNumber|$episodeNumber"

internal fun parseLocalFinishedEpisodeKey(key: String): LocallyFinishedEpisodeAlias? {
    val lastSep = key.lastIndexOf('|')
    if (lastSep <= 0) return null
    val episode = key.substring(lastSep + 1).toIntOrNull() ?: return null
    val prevSep = key.lastIndexOf('|', startIndex = lastSep - 1)
    if (prevSep <= 0) return null
    val season = key.substring(prevSep + 1, lastSep).toIntOrNull() ?: return null
    val parent = key.substring(0, prevSep).trim().takeIf { it.isNotEmpty() } ?: return null
    return LocallyFinishedEpisodeAlias(
        parentMetaId = parent,
        seasonNumber = season,
        episodeNumber = episode,
    )
}

internal fun mergeLocallyFinishedEpisodeGroup(
    existingGroups: Collection<Set<String>>,
    newGroup: Set<String>,
): List<Set<String>> {
    val cleaned = newGroup.map { it.trim() }.filterTo(linkedSetOf()) { it.isNotEmpty() }
    if (cleaned.isEmpty()) return existingGroups.filter { it.isNotEmpty() }
    val merged = linkedSetOf<String>().apply { addAll(cleaned) }
    val remaining = mutableListOf<Set<String>>()
    existingGroups.forEach { group ->
        val normalized = group.map { it.trim() }.filterTo(linkedSetOf()) { it.isNotEmpty() }
        if (normalized.isEmpty()) return@forEach
        if (normalized.any { it in merged }) {
            merged += normalized
        } else {
            remaining += normalized
        }
    }
    remaining += merged
    return remaining
}

internal fun normalizeLocallyFinishedEpisodeGroups(
    groups: Collection<Set<String>>,
    legacyKeys: Set<String> = emptySet(),
): List<Set<String>> {
    var normalized = emptyList<Set<String>>()
    groups.forEach { group ->
        normalized = mergeLocallyFinishedEpisodeGroup(normalized, group)
    }
    val covered = normalized.flatten().toSet()
    legacyKeys.forEach { key ->
        val trimmed = key.trim()
        if (trimmed.isNotEmpty() && trimmed !in covered) {
            normalized = mergeLocallyFinishedEpisodeGroup(normalized, setOf(trimmed))
        }
    }
    return normalized
}

internal fun parseEpisodeFromPlaybackVideoId(
    videoId: String,
    parentMetaId: String? = null,
): Triple<String, Int, Int>? {
    val trimmedVideoId = videoId.trim()
    val lastColon = trimmedVideoId.lastIndexOf(':')
    if (lastColon <= 0) return null
    val episode = trimmedVideoId.substring(lastColon + 1).toIntOrNull() ?: return null
    val prevColon = trimmedVideoId.lastIndexOf(':', startIndex = lastColon - 1)
    if (prevColon <= 0) return null
    val season = trimmedVideoId.substring(prevColon + 1, lastColon).toIntOrNull() ?: return null
    val resolvedParent = parentMetaId?.trim()?.takeIf { it.isNotEmpty() }
        ?: trimmedVideoId.substring(0, prevColon).trim().takeIf { it.isNotEmpty() }
        ?: return null
    return Triple(resolvedParent, season, episode)
}

internal object WatchProgressCodec {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    fun decodeEntries(payload: String): List<WatchProgressEntry> =
        decodePayload(payload).entries

    fun decodePayload(payload: String): StoredWatchProgressPayload =
        runCatching {
            json.decodeFromString<StoredWatchProgressPayload>(payload).let { storedPayload ->
                val migratedEntries = storedPayload.entries
                    .map { entry -> entry.normalizedCompletion().withResolvedProgressKey() }
                    .newestByProgressKey()
                    .values
                    .sortedWith(watchProgressEntryFreshnessComparator.reversed())
                val normalizedGroups = normalizeLocallyFinishedEpisodeGroups(
                    groups = storedPayload.locallyFinishedEpisodeGroups,
                    legacyKeys = storedPayload.locallyFinishedEpisodeKeys,
                )
                storedPayload.copy(
                    entries = migratedEntries,
                    dirtyProgressKeys = storedPayload.dirtyProgressKeys.intersect(
                        migratedEntries.mapTo(mutableSetOf()) { entry -> entry.resolvedProgressKey() },
                    ),
                    locallyFinishedEpisodeKeys = normalizedGroups.flatten().toSet(),
                    locallyFinishedEpisodeGroups = normalizedGroups,
                )
            }
        }.getOrDefault(StoredWatchProgressPayload())

    fun encodeEntries(entries: Collection<WatchProgressEntry>): String =
        encodePayload(
            entries = entries,
            lastSuccessfulPushEpochMs = 0L,
            deltaCursorEventId = 0L,
            deltaInitialized = false,
        )

    fun encodePayload(
        entries: Collection<WatchProgressEntry>,
        lastSuccessfulPushEpochMs: Long,
        deltaCursorEventId: Long,
        deltaInitialized: Boolean,
        dirtyProgressKeys: Set<String> = emptySet(),
        locallyFinishedEpisodeKeys: Set<String> = emptySet(),
        locallyFinishedEpisodeGroups: List<Set<String>> = emptyList(),
    ): String {
        val normalizedGroups = normalizeLocallyFinishedEpisodeGroups(
            groups = locallyFinishedEpisodeGroups,
            legacyKeys = locallyFinishedEpisodeKeys,
        )
        return json.encodeToString(
            StoredWatchProgressPayload(
                entries = entries
                    .newestByProgressKey()
                    .values
                    .sortedWith(watchProgressEntryFreshnessComparator.reversed()),
                lastSuccessfulPushEpochMs = lastSuccessfulPushEpochMs,
                deltaCursorEventId = deltaCursorEventId,
                deltaInitialized = deltaInitialized,
                dirtyProgressKeys = dirtyProgressKeys,
                locallyFinishedEpisodeKeys = normalizedGroups.flatten().toSet(),
                locallyFinishedEpisodeGroups = normalizedGroups,
            ),
        )
    }
}

internal fun shouldStoreWatchProgress(
    positionMs: Long,
    durationMs: Long,
): Boolean = shouldStoreProgress(positionMs = positionMs, durationMs = durationMs)

internal fun isWatchProgressComplete(
    positionMs: Long,
    durationMs: Long,
    isEnded: Boolean,
    completionFraction: Double? = null,
): Boolean = isProgressComplete(
    positionMs = positionMs,
    durationMs = durationMs,
    isEnded = isEnded,
    completionFraction = completionFraction,
)

internal data class PlaybackCompletion(
    val isCompleted: Boolean,
    val completionHeld: Boolean,
    val storedPositionMs: Long,
)

/**
 * A sleep-timer stop keeps the real position and refuses the watched mark, including when the
 * file has ended or the position is past the usual line. A normal stop still stores the duration
 * once the episode counts as watched.
 */
internal fun resolvePlaybackCompletion(
    positionMs: Long,
    durationMs: Long,
    isEnded: Boolean,
    holdIncomplete: Boolean,
): PlaybackCompletion {
    val safePosition = positionMs.coerceAtLeast(0L)
    val safeDuration = durationMs.coerceAtLeast(0L)
    if (holdIncomplete) {
        return PlaybackCompletion(
            isCompleted = false,
            completionHeld = true,
            storedPositionMs = safePosition,
        )
    }
    val completed = isWatchProgressComplete(
        positionMs = safePosition,
        durationMs = safeDuration,
        isEnded = isEnded,
    )
    return PlaybackCompletion(
        isCompleted = completed,
        completionHeld = false,
        storedPositionMs = if (completed && safeDuration > 0L) safeDuration else safePosition,
    )
}

internal fun List<WatchProgressEntry>.resumeEntryForSeries(metaId: String): WatchProgressEntry? {
    val candidates = newestByProgressKey().values.toList()
    val normalizedMetaId = metaId.trim()
    if (normalizedMetaId.isEmpty()) return null
    val contentCandidates = candidates.filter { entry ->
        entry.parentMetaId.trim() == normalizedMetaId
    }
    val seed = contentCandidates.firstOrNull() ?: return null
    val hasSeriesCandidate = contentCandidates.any { entry ->
        entry.parentMetaType.isSeriesLikeWatchingContentType()
    }
    val requestedType = if (hasSeriesCandidate) "series" else seed.parentMetaType

    return resumeProgressForSeries(
        content = WatchingContentRef(type = requestedType, id = normalizedMetaId),
        progressRecords = candidates.map(WatchProgressEntry::toDomainProgressRecord),
    )?.let { record ->
        candidates.firstOrNull { entry -> entry.resolvedProgressKey() == record.identityKey }
    }
}

internal fun List<WatchProgressEntry>.continueWatchingEntries(
    limit: Int = ContinueWatchingLimit,
): List<WatchProgressEntry> {
    val selectionEntries = filter { entry ->
        entry.isEffectivelyCompleted || entry.shouldTreatAsInProgressForContinueWatching()
    }.newestByProgressKey().values.toList()
    val domainEntries = continueWatchingProgressEntries(
        progressRecords = selectionEntries.map(WatchProgressEntry::toDomainProgressRecord),
        limit = limit,
    )
    val identityKeys = domainEntries.map { record -> record.identityKey }.toSet()
    return selectionEntries
        .filter { entry -> entry.resolvedProgressKey() in identityKeys }
        .filter { entry -> entry.shouldTreatAsInProgressForContinueWatching() }
        .sortedByDescending { it.lastUpdatedEpochMs }
}

internal fun WatchProgressEntry.shouldTreatAsInProgressForContinueWatching(): Boolean {
    val entry = normalizedCompletion()
    if (entry.isEffectivelyCompleted) return false

    val hasStartedPlayback = entry.lastPositionMs > 0L ||
        entry.normalizedProgressPercent?.let { it > 0f } == true
    if (!hasStartedPlayback) return false

    return entry.source != WatchProgressSourceTraktHistory &&
        entry.source != WatchProgressSourceTraktShowProgress
}

internal fun WatchProgressEntry.shouldUseAsCompletedSeedForContinueWatching(): Boolean {
    val entry = normalizedCompletion()
    if (isMalformedNextUpSeedContentId(entry.parentMetaId)) return false
    return entry.isEffectivelyCompleted
}

internal fun shouldReplaceProgressSnapshotEntry(
    existing: WatchProgressEntry,
    candidate: WatchProgressEntry,
): Boolean {
    val normalizedExisting = existing.normalizedCompletion()
    val normalizedCandidate = candidate.normalizedCompletion()
    val existingInProgress = normalizedExisting.shouldTreatAsInProgressForContinueWatching()
    val candidateInProgress = normalizedCandidate.shouldTreatAsInProgressForContinueWatching()
    if (existingInProgress != candidateInProgress) {
        val inProgressEntry = if (candidateInProgress) normalizedCandidate else normalizedExisting
        val completedEntry = if (candidateInProgress) normalizedExisting else normalizedCandidate
        val inProgressIsCurrentEnough =
            inProgressEntry.lastUpdatedEpochMs >= completedEntry.lastUpdatedEpochMs - WatchProgressSnapshotConflictToleranceMs
        return if (candidateInProgress) inProgressIsCurrentEnough else !inProgressIsCurrentEnough
    }
    return normalizedCandidate.lastUpdatedEpochMs > normalizedExisting.lastUpdatedEpochMs
}

internal fun shouldCascadeCompletedProgressToWatchedHistory(
    entry: WatchProgressEntry,
    providerOwnsCompletedHistory: Boolean,
): Boolean = !providerOwnsCompletedHistory && entry.normalizedCompletion().isCompleted

internal fun String?.isSeriesTypeForContinueWatching(): Boolean =
    equals("series", ignoreCase = true) || equals("tv", ignoreCase = true)

internal fun isMalformedNextUpSeedContentId(contentId: String?): Boolean {
    val trimmed = contentId?.trim().orEmpty()
    if (trimmed.isEmpty()) return true
    return when (trimmed.lowercase()) {
        "tmdb", "imdb", "trakt", "tmdb:", "imdb:", "trakt:" -> true
        else -> false
    }
}

private fun WatchProgressEntry.toDomainProgressRecord(): WatchingProgressRecord =
    normalizedCompletion().let { entry ->
        WatchingProgressRecord(
            content = WatchingContentRef(
                type = entry.parentMetaType,
                id = entry.parentMetaId,
            ),
            videoId = entry.videoId,
            seasonNumber = entry.seasonNumber,
            episodeNumber = entry.episodeNumber,
            lastUpdatedEpochMs = entry.lastUpdatedEpochMs,
            lastPositionMs = entry.lastPositionMs,
            isCompleted = entry.isEffectivelyCompleted,
            episodeTitle = entry.episodeTitle,
            episodeThumbnail = entry.episodeThumbnail,
            identityKey = entry.resolvedProgressKey(),
        )
    }
