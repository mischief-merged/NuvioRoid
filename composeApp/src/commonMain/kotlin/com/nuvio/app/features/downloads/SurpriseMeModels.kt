package com.nuvio.app.features.downloads

import com.nuvio.app.features.trakt.TraktExternalIds
import com.nuvio.app.features.trakt.parseTraktContentIds
import com.nuvio.app.features.trakt.traktHidePathId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

internal enum class SurpriseMeStatus {
    Idle,
    Checking,
    UpToDate,
    WaitingForConnection,
    StorageLimitReached,
    LowDiskSpace,
    NoPicksAvailable,
    CouldNotCheck,
}

@Serializable
internal enum class SurprisePickSource {
    TraktRecommendations,
    Watchlist,
    Library,
}

@Serializable
internal data class SurprisePickReason(
    val source: SurprisePickSource,
    val detail: String? = null,
)

@Serializable
internal data class SurprisePickIdentity(
    val contentType: String,
    val contentId: String,
    val imdbId: String? = null,
    val tmdbId: Int? = null,
    val traktId: Int? = null,
    val slug: String? = null,
) {
    val normalizedType: String
        get() = normalizeSurpriseContentType(contentType)

    val pickKey: String
        get() = "$normalizedType|${contentId.trim()}"

    fun allCandidateIds(): Set<String> = buildSet {
        fun addNormalized(raw: String?) {
            val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return
            add(trimmed)
            add(trimmed.lowercase())
        }
        addNormalized(contentId)
        addNormalized(imdbId)
        tmdbId?.let { add("tmdb:$it") }
        traktId?.let {
            add("trakt:$it")
            add(it.toString())
        }
        addNormalized(slug)
        val parsed = parseTraktContentIds(contentId)
        addNormalized(parsed.imdb)
        parsed.tmdb?.let { add("tmdb:$it") }
        parsed.trakt?.let {
            add("trakt:$it")
            add(it.toString())
        }
    }

    fun matches(other: SurprisePickIdentity): Boolean {
        if (normalizedType != other.normalizedType) return false
        val mine = allCandidateIds()
        val theirs = other.allCandidateIds()
        return mine.any { it in theirs }
    }

    fun matchesId(type: String?, id: String?): Boolean {
        val candidateId = id?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (type != null && normalizeSurpriseContentType(type) != normalizedType) return false
        val ids = allCandidateIds()
        if (candidateId in ids || candidateId.lowercase() in ids) return true
        val parsed = parseTraktContentIds(candidateId)
        if (!parsed.imdb.isNullOrBlank() && (parsed.imdb in ids || parsed.imdb.lowercase() in ids)) return true
        if (parsed.tmdb != null && "tmdb:${parsed.tmdb}" in ids) return true
        if (parsed.trakt != null && ("trakt:${parsed.trakt}" in ids || parsed.trakt.toString() in ids)) return true
        return false
    }

    fun traktHidePathId(): String? =
        TraktExternalIds(
            trakt = traktId ?: parseTraktContentIds(contentId).trakt,
            imdb = imdbId ?: parseTraktContentIds(contentId).imdb,
            tmdb = tmdbId ?: parseTraktContentIds(contentId).tmdb,
            slug = slug,
        ).traktHidePathId()
            ?: contentId.trim().takeIf {
                it.startsWith("tt", ignoreCase = true) ||
                    (it.all(Char::isDigit) && !it.startsWith("tmdb:", ignoreCase = true))
            }
}

internal fun normalizeSurpriseContentType(type: String): String =
    when (type.trim().lowercase()) {
        "movie", "film" -> "movie"
        "series", "show", "tv", "tvshow", "anime" -> "series"
        else -> type.trim().lowercase()
    }

@Serializable
internal enum class SurprisePickStatus {
    Active,
    Kept,
    PendingSkip,
}

@Serializable
internal data class SurprisePick(
    val identity: SurprisePickIdentity,
    val title: String,
    val poster: String? = null,
    val background: String? = null,
    val logo: String? = null,
    val reason: SurprisePickReason,
    val downloadId: String? = null,
    val episodeVideoId: String? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val status: SurprisePickStatus = SurprisePickStatus.Active,
    val preSkipStatus: SurprisePickStatus = SurprisePickStatus.Active,
    val skipDueAtEpochMs: Long? = null,
    /** Cancel generation when Skip was pressed. A later Undo is newer than this and wins. */
    val skipCancelEpoch: Long = 0L,
    val createdAtEpochMs: Long = 0L,
) {
    val pickKey: String get() = identity.pickKey
    val isSeries: Boolean get() = identity.normalizedType == "series"
}

@Serializable
internal data class SkippedSurpriseTitle(
    val identity: SurprisePickIdentity,
    val title: String,
    val skippedAtEpochMs: Long,
)

@Serializable
internal data class PendingTraktHide(
    val identity: SurprisePickIdentity,
    val nextAttemptEpochMs: Long = 0L,
    val attempts: Int = 0,
)

@Serializable
internal data class SurpriseSeriesAutoDownloadOffer(
    val parentMetaType: String,
    val parentMetaId: String,
    val title: String,
    val logo: String? = null,
    val poster: String? = null,
    val background: String? = null,
    val seasonNumber: Int,
    val episodeNumber: Int,
    val offeredAtEpochMs: Long,
)

internal object SurpriseMeDefaults {
    const val DefaultEnabled = false
    const val DefaultCount = 5
    val countOptions: List<Int> = listOf(1, 2, 3, 5, 7, 10)
}

internal interface SurpriseMeController {
    val enabled: StateFlow<Boolean>
    val targetCount: StateFlow<Int>
    val picks: StateFlow<List<SurprisePick>>
    val status: StateFlow<SurpriseMeStatus>
    val autoDownloadOffer: StateFlow<SurpriseSeriesAutoDownloadOffer?>
        get() = NoSurpriseAutoDownloadOffer

    fun setEnabled(profileId: Int, enabled: Boolean)
    fun setTargetCount(profileId: Int, count: Int)
    fun checkNow()
    fun watchPick(profileId: Int, pickKey: String)
    fun skipPick(profileId: Int, pickKey: String)
    fun undoSkip(profileId: Int, pickKey: String)
    fun deleteSkippedNow(profileId: Int, pickKey: String)
    fun dismissAutoDownloadOffer(profileId: Int)
}

private val NoSurpriseAutoDownloadOffer = MutableStateFlow<SurpriseSeriesAutoDownloadOffer?>(null)
