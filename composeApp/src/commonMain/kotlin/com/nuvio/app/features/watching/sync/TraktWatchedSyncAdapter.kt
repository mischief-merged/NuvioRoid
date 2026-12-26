package com.nuvio.app.features.watching.sync

import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.tmdb.TmdbService
import com.nuvio.app.features.tracking.TrackingProviderId
import com.nuvio.app.features.tracking.TrackingRefreshIntent
import com.nuvio.app.features.tracking.TrackingWatchedProvider
import com.nuvio.app.features.tracking.outbox.OutboxMedia
import com.nuvio.app.features.tracking.outbox.TrackerOutboxRuntime
import com.nuvio.app.features.trakt.EpisodeMappingEntry
import com.nuvio.app.features.trakt.TraktAuthRepository
import com.nuvio.app.features.trakt.TraktEpisodeMappingService
import com.nuvio.app.features.trakt.TraktEpisodeResolution
import com.nuvio.app.features.trakt.TraktHistoryService
import com.nuvio.app.features.trakt.TraktPlatformClock
import com.nuvio.app.features.trakt.TraktSnapshotProjection
import com.nuvio.app.features.trakt.TraktSyncRepository
import com.nuvio.app.features.trakt.TraktUndelivered
import com.nuvio.app.features.trakt.TraktWatchedEpisodeMappings
import com.nuvio.app.features.watched.WatchedItem
import com.nuvio.app.features.watched.normalizeWatchedMarkedAtEpochMs
import kotlin.concurrent.Volatile
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

private const val UNKNOWN_TIMESTAMP = "unknown"

object TraktWatchedSyncAdapter : TrackingWatchedProvider {
    override val providerId: TrackingProviderId = TrackingProviderId.TRAKT

    override suspend fun pull(
        profileId: Int,
        pageSize: Int,
    ): List<WatchedItem> {
        if (profileId != ProfileRepository.activeProfileId) return emptyList()
        TraktSyncRepository.refresh(TrackingRefreshIntent.AUTOMATIC)
        val state = TraktSyncRepository.state.value
        if (!state.snapshot.isInitialized && state.errorMessage != null) error(state.errorMessage)
        return watched(TraktSyncRepository.projection.value, TraktWatchedEpisodeMappings.remapped.value).items
    }

    override suspend fun pullExtraWatchedKeys(profileId: Int): Set<String> =
        if (profileId == ProfileRepository.activeProfileId) {
            TraktSyncRepository.awaitLoaded()
            watched(TraktSyncRepository.projection.value, TraktWatchedEpisodeMappings.remapped.value).extraWatchedKeys
        } else {
            emptySet()
        }

    override fun observeExtraWatchedKeys(profileId: Int): Flow<Set<String>> =
        combine(TraktSyncRepository.projection, TraktWatchedEpisodeMappings.remapped) { projection, mappings ->
            if (profileId == ProfileRepository.activeProfileId) watched(projection, mappings).extraWatchedKeys else emptySet()
        }.distinctUntilChanged()

    @Volatile
    private var lastWatched: Triple<TraktSnapshotProjection, Map<String, Map<Pair<Int, Int>, EpisodeMappingEntry>>, TraktWatchedProjection>? = null

    private fun watched(
        projection: TraktSnapshotProjection,
        mappings: Map<String, Map<Pair<Int, Int>, EpisodeMappingEntry>>,
    ): TraktWatchedProjection {
        lastWatched?.let { (cachedProjection, cachedMappings, value) ->
            if (cachedProjection === projection && cachedMappings === mappings) return value
        }
        return projection.watchedInAddonNumbering(mappings).also { lastWatched = Triple(projection, mappings, it) }
    }

    override suspend fun push(
        profileId: Int,
        items: Collection<WatchedItem>,
    ) {
        if (items.isEmpty() || profileId != ProfileRepository.activeProfileId) return
        val syncable = items.filter(WatchedItem::shouldSyncToTraktHistory)
        if (syncable.isEmpty()) return
        // Signed in, but the token cannot be refreshed now: the marks are kept and added later.
        if (TraktAuthRepository.authorizedHeaders() == null) {
            if (TraktAuthRepository.isAuthenticated.value) {
                queueHistoryAddsForLater(profileId, syncable, TraktUndelivered(maybeDelivered = false))
            }
            return
        }
        pushOrQueue(profileId, syncable)
    }

    /** Sends the marks now and keeps for later any that Trakt might not have recorded. */
    internal suspend fun pushOrQueue(
        profileId: Int,
        items: Collection<WatchedItem>,
        send: suspend (Collection<WatchedItem>) -> TraktUndelivered? = TraktHistoryService::addToHistory,
        queue: suspend (Int, Collection<WatchedItem>, TraktUndelivered) -> Boolean = { id, held, undelivered ->
            queueHistoryAddsForLater(id, held, undelivered)
        },
    ): Boolean {
        val undelivered = send(items) ?: return false
        return queue(profileId, items, undelivered)
    }

    override suspend fun delete(
        profileId: Int,
        items: Collection<WatchedItem>,
    ) {
        if (items.isEmpty()) return
        cancelQueuedAdds(profileId, items)
        if (profileId != ProfileRepository.activeProfileId) return
        TraktHistoryService.removeFromHistory(items.filter(WatchedItem::shouldSyncToTraktHistory))
    }

    /**
     * Keeps marks that did not reach Trakt, to be delivered later with the time they were made.
     * Returns true when the queue took any of them, so that nothing else sends this push again.
     */
    internal suspend fun queueHistoryAddsForLater(
        profileId: Int,
        items: Collection<WatchedItem>,
        undelivered: TraktUndelivered,
        isActive: Boolean = TrackerOutboxRuntime.isActive,
        enqueue: (Int, OutboxMedia, Long, TraktUndelivered) -> Boolean = TrackerOutboxRuntime::enqueueTraktWatch,
    ): Boolean {
        if (!isActive) return false
        val now = TraktPlatformClock.nowEpochMs()
        var queued = false
        for (item in items) {
            val media = item.toOutboxMedia() ?: continue
            val markedAtEpochMs = normalizeWatchedMarkedAtEpochMs(item.markedAtEpochMs)
            val watchedAtEpochMs = markedAtEpochMs.takeIf { epochMsToIso(it) != UNKNOWN_TIMESTAMP } ?: now
            if (enqueue(profileId, media, watchedAtEpochMs, undelivered)) queued = true
        }
        return queued
    }

    /**
     * An un-watch must also drop a watch that is still queued for the same title, in the addon's
     * numbering and in Trakt's, or it would be recorded after all.
     */
    internal suspend fun cancelQueuedAdds(
        profileId: Int,
        items: Collection<WatchedItem>,
        hasQueued: (Int) -> Boolean = TrackerOutboxRuntime::hasQueuedTraktWatches,
        mapEpisode: suspend (WatchedItem) -> Pair<Int, Int>? = ::mappedEpisodeOrNull,
        cancel: suspend (Int, Collection<OutboxMedia>) -> Unit = TrackerOutboxRuntime::cancelTraktWatches,
    ) {
        if (!hasQueued(profileId)) return
        val media = items.flatMap { item ->
            val original = item.toOutboxMedia() ?: return@flatMap emptyList()
            val mapped = if (original.season != null) {
                mapEpisode(item)?.let { (season, number) -> original.copy(season = season, number = number) }
            } else {
                null
            }
            listOfNotNull(original, mapped)
        }
        if (media.isNotEmpty()) cancel(profileId, media)
    }

    private suspend fun mappedEpisodeOrNull(item: WatchedItem): Pair<Int, Int>? =
        (
            TraktEpisodeMappingService.resolveTraktEpisode(
                contentId = item.id,
                contentType = item.type,
                videoId = item.videoId,
                season = item.season,
                episode = item.episode,
            ) as? TraktEpisodeResolution.Mapped
        )?.entry?.let { it.season to it.episode }

    private suspend fun WatchedItem.toOutboxMedia(): OutboxMedia? {
        if (!shouldSyncToTraktHistory()) return null
        val ids = resolveHistoryIds(this) ?: return null
        val normalizedType = type.trim().lowercase()
        return if (normalizedType == "movie" || normalizedType == "film") {
            OutboxMedia.movie(imdb = ids.imdb, tmdb = ids.tmdb, trakt = ids.trakt)
        } else if (season != null && episode != null) {
            OutboxMedia.episode(imdb = ids.imdb, tmdb = ids.tmdb, trakt = ids.trakt, season = season, number = episode)
        } else {
            null
        }
    }

    private fun parseIds(rawId: String): TraktSyncIdsDto? {
        val trimmed = rawId.trim()
        if (trimmed.isBlank()) return null

        if (trimmed.startsWith("tt")) {
            return TraktSyncIdsDto(imdb = trimmed.substringBefore(':'))
        }
        if (trimmed.startsWith("tmdb:", ignoreCase = true)) {
            val value = trimmed.substringAfter(':').toIntOrNull() ?: return null
            return TraktSyncIdsDto(tmdb = value)
        }
        if (trimmed.startsWith("tvdb:", ignoreCase = true)) {
            val value = trimmed.substringAfter(':').toIntOrNull() ?: return null
            return TraktSyncIdsDto(tvdb = value)
        }
        if (trimmed.startsWith("trakt:", ignoreCase = true)) {
            val value = trimmed.substringAfter(':').toIntOrNull() ?: return null
            return TraktSyncIdsDto(trakt = value)
        }
        val numeric = trimmed.substringBefore(':').toIntOrNull()
        if (numeric != null) {
            return TraktSyncIdsDto(trakt = numeric)
        }
        if (':' !in trimmed) {
            return TraktSyncIdsDto(slug = trimmed)
        }

        return null
    }

    private suspend fun resolveHistoryIds(item: WatchedItem): TraktSyncIdsDto? {
        val ids = parseIds(item.id) ?: return null
        return enrichWithImdb(ids = ids, contentType = item.type)
    }

    private suspend fun enrichWithImdb(
        ids: TraktSyncIdsDto,
        contentType: String,
    ): TraktSyncIdsDto {
        if (ids.tmdb == null || !ids.imdb.isNullOrBlank()) return ids
        val imdb = runCatching {
            TmdbService.tmdbToImdb(tmdbId = ids.tmdb, mediaType = contentType)
        }.getOrNull() ?: return ids
        return ids.copy(imdb = imdb)
    }

    internal fun epochMsToIso(epochMs: Long): String {
        val normalizedEpochMs = normalizeWatchedMarkedAtEpochMs(epochMs)
        if (normalizedEpochMs <= 0L) return UNKNOWN_TIMESTAMP
        if (normalizedEpochMs < 10_000_000_000L) return UNKNOWN_TIMESTAMP
        // Real epoch ms → simple ISO via arithmetic
        val totalSeconds = normalizedEpochMs / 1000
        val s = (totalSeconds % 60).toInt()
        val m = ((totalSeconds / 60) % 60).toInt()
        val h = ((totalSeconds / 3600) % 24).toInt()
        var days = (totalSeconds / 86400).toInt()

        // Simple Gregorian conversion
        var year = 1970
        while (true) {
            val daysInYear = if (isLeapYear(year)) 366 else 365
            if (days < daysInYear) break
            days -= daysInYear
            year++
        }
        val monthDays = if (isLeapYear(year)) {
            intArrayOf(31, 29, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        } else {
            intArrayOf(31, 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31)
        }
        var month = 0
        while (month < 12 && days >= monthDays[month]) {
            days -= monthDays[month]
            month++
        }
        month += 1
        val day = days + 1

        return "${year.pad4()}-${month.pad2()}-${day.pad2()}T${h.pad2()}:${m.pad2()}:${s.pad2()}.000Z"
    }

    private fun isLeapYear(y: Int): Boolean = (y % 4 == 0 && y % 100 != 0) || (y % 400 == 0)
    private fun Int.pad2(): String = if (this < 10) "0$this" else "$this"
    private fun Int.pad4(): String = "$this".padStart(4, '0')
}

internal fun WatchedItem.shouldSyncToTraktHistory(): Boolean {
    val normalizedType = type.trim().lowercase()
    return normalizedType == "movie" ||
        normalizedType == "film" ||
        (season != null && episode != null)
}

// ── DTOs of the queue of watches kept for later (POST /sync/history) ────

@Serializable
internal data class TraktSyncMediaDto(
    @SerialName("title") val title: String? = null,
    @SerialName("year") val year: Int? = null,
    @SerialName("ids") val ids: TraktSyncIdsDto? = null,
)

@Serializable
internal data class TraktSyncIdsDto(
    @SerialName("trakt") val trakt: Int? = null,
    @SerialName("slug") val slug: String? = null,
    @SerialName("imdb") val imdb: String? = null,
    @SerialName("tmdb") val tmdb: Int? = null,
    @SerialName("tvdb") val tvdb: Int? = null,
)

@Serializable
internal data class TraktHistoryAddRequestDto(
    @SerialName("movies") val movies: List<TraktHistoryMovieRequestDto>? = null,
    @SerialName("shows") val shows: List<TraktHistoryShowRequestDto>? = null,
)

@Serializable
internal data class TraktHistoryAddResponseDto(
    @SerialName("added") val added: TraktHistoryMutationCountDto? = null,
    @SerialName("not_found") val notFound: TraktHistoryNotFoundDto? = null,
)

@Serializable
internal data class TraktHistoryMutationCountDto(
    @SerialName("movies") val movies: Int? = null,
    @SerialName("episodes") val episodes: Int? = null,
    @SerialName("shows") val shows: Int? = null,
    @SerialName("seasons") val seasons: Int? = null,
)

@Serializable
internal data class TraktHistoryNotFoundDto(
    @SerialName("movies") val movies: List<TraktSyncMediaDto>? = null,
    @SerialName("shows") val shows: List<TraktSyncMediaDto>? = null,
    @SerialName("seasons") val seasons: List<TraktHistorySeasonRequestDto>? = null,
    @SerialName("episodes") val episodes: List<TraktSyncEpisodeDto>? = null,
)

@Serializable
internal data class TraktHistoryMovieRequestDto(
    @SerialName("title") val title: String? = null,
    @SerialName("year") val year: Int? = null,
    @SerialName("ids") val ids: TraktSyncIdsDto,
    @SerialName("watched_at") val watchedAt: String? = null,
)

@Serializable
internal data class TraktHistoryShowRequestDto(
    @SerialName("title") val title: String? = null,
    @SerialName("year") val year: Int? = null,
    @SerialName("ids") val ids: TraktSyncIdsDto,
    @SerialName("seasons") val seasons: List<TraktHistorySeasonRequestDto>? = null,
)

@Serializable
internal data class TraktHistorySeasonRequestDto(
    @SerialName("number") val number: Int,
    @SerialName("episodes") val episodes: List<TraktHistoryEpisodeRequestDto>? = null,
)

@Serializable
internal data class TraktHistoryEpisodeRequestDto(
    @SerialName("number") val number: Int,
    @SerialName("watched_at") val watchedAt: String? = null,
)

@Serializable
internal data class TraktSyncEpisodeDto(
    @SerialName("season") val season: Int? = null,
    @SerialName("number") val number: Int? = null,
    @SerialName("ids") val ids: TraktSyncIdsDto? = null,
)
