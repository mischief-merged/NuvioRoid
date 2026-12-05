package com.nuvio.app.features.trakt

import co.touchlab.kermit.Logger
import com.nuvio.app.features.addons.RawHttpResponse
import com.nuvio.app.features.addons.httpRequestRaw
import com.nuvio.app.features.profiles.ProfileRepository
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private const val TRAKT_API_BASE_URL = "https://api.trakt.tv"
private const val DEFAULT_RECOMMENDATIONS_LIMIT = 20

internal data class TraktRecommendationItem(
    val contentType: String,
    val contentId: String,
    val title: String,
    val year: Int? = null,
    val ids: TraktExternalIds = TraktExternalIds(),
    val poster: String? = null,
    val banner: String? = null,
    val logo: String? = null,
    val overview: String? = null,
    val released: String? = null,
    val runtimeMinutes: Int? = null,
    val genres: List<String> = emptyList(),
    val favoritedBy: List<String> = emptyList(),
)

internal sealed interface TraktHideRecommendationResult {
    data object Hidden : TraktHideRecommendationResult
    data object NotConnected : TraktHideRecommendationResult
    data class RetryLater(
        val retryAfterMs: Long? = null,
        val maybeDelivered: Boolean = false,
    ) : TraktHideRecommendationResult
}

internal class TraktRecommendationsClient(
    private val authorizedHeaders: suspend (profileId: Int) -> Map<String, String>? = { profileId ->
        TraktAuthRepository.authorizedHeaders(profileId)
    },
    private val isAuthenticated: (profileId: Int) -> Boolean = { profileId ->
        TraktAuthRepository.ensureLoaded(profileId)
        TraktAuthRepository.snapshot(profileId).mode == TraktConnectionMode.CONNECTED
    },
    private val requestRaw: suspend (
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String,
    ) -> RawHttpResponse = { method, url, headers, body ->
        httpRequestRaw(method = method, url = url, headers = headers, body = body)
    },
) {
    private val log = Logger.withTag("TraktRecommendations")
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun fetchRecommendations(
        profileId: Int = ProfileRepository.activeProfileId,
        limitPerType: Int = DEFAULT_RECOMMENDATIONS_LIMIT,
    ): List<TraktRecommendationItem>? {
        val headers = authorizedHeaders(profileId) ?: return null
        val boundedLimit = limitPerType.coerceIn(1, 100)
        val (movies, shows) = coroutineScope {
            val moviesDeferred = async {
                fetchCategory(
                    endpoint = "recommendations/movies",
                    headers = headers,
                    limit = boundedLimit,
                    decode = ::decodeMovieRecommendations,
                )
            }
            val showsDeferred = async {
                fetchCategory(
                    endpoint = "recommendations/shows",
                    headers = headers,
                    limit = boundedLimit,
                    decode = ::decodeShowRecommendations,
                )
            }
            moviesDeferred.await() to showsDeferred.await()
        }
        if (movies == null && shows == null) return null
        return interleaveRecommendations(movies.orEmpty(), shows.orEmpty())
    }

    suspend fun hideRecommendation(
        profileId: Int,
        contentType: String,
        pathId: String,
    ): TraktHideRecommendationResult {
        val normalizedPathId = pathId.trim()
        if (normalizedPathId.isBlank()) return TraktHideRecommendationResult.Hidden
        val endpointType = when (contentType.trim().lowercase()) {
            "movie", "film" -> "movies"
            "series", "show", "tv", "tvshow", "anime" -> "shows"
            else -> return TraktHideRecommendationResult.Hidden
        }
        if (!isAuthenticated(profileId)) return TraktHideRecommendationResult.NotConnected
        val headers = authorizedHeaders(profileId)
            ?: return if (isAuthenticated(profileId)) {
                TraktHideRecommendationResult.RetryLater(maybeDelivered = false)
            } else {
                TraktHideRecommendationResult.NotConnected
            }
        val url = "$TRAKT_API_BASE_URL/recommendations/$endpointType/${normalizedPathId.encodeURLParameter()}"
        val response = try {
            requestRaw(
                "DELETE",
                url,
                mapOf("Accept" to "application/json", "Content-Type" to "application/json") + headers,
                "",
            )
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w(error) { "Failed to hide Trakt recommendation $endpointType/$normalizedPathId" }
            return TraktHideRecommendationResult.RetryLater(maybeDelivered = true)
        }
        // 204 hides it. 404 means it is already absent. 400 and 422 are rejected requests, not a hide.
        if (response.status in 200..299 || response.status == 404) {
            return TraktHideRecommendationResult.Hidden
        }
        val undelivered = traktUndeliveredOrNull(response)
        if (undelivered != null) {
            return TraktHideRecommendationResult.RetryLater(
                retryAfterMs = undelivered.retryAfterMs,
                maybeDelivered = undelivered.maybeDelivered,
            )
        }
        if (response.status == 401 || response.status == 403) {
            return TraktHideRecommendationResult.RetryLater(maybeDelivered = false)
        }
        return TraktHideRecommendationResult.RetryLater(maybeDelivered = false)
    }

    private suspend fun fetchCategory(
        endpoint: String,
        headers: Map<String, String>,
        limit: Int,
        decode: (String) -> List<TraktRecommendationItem>,
    ): List<TraktRecommendationItem>? {
        val url = "$TRAKT_API_BASE_URL/$endpoint?ignore_collected=true&ignore_watchlisted=true&extended=full,images&page=1&limit=$limit"
        val response = try {
            requestRaw("GET", url, mapOf("Accept" to "application/json") + headers, "")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Throwable) {
            log.w(error) { "Failed to fetch $endpoint" }
            return null
        }
        if (response.status !in 200..299) {
            log.w { "Trakt $endpoint returned HTTP ${response.status}" }
            return null
        }
        return runCatching { decode(response.body) }
            .onFailure { log.w(it) { "Failed to decode $endpoint response" } }
            .getOrNull()
    }

    private fun decodeMovieRecommendations(body: String): List<TraktRecommendationItem> =
        json.decodeFromString<List<TraktRecommendedMovieDto>>(body)
            .mapNotNull { it.toRecommendationItem() }

    private fun decodeShowRecommendations(body: String): List<TraktRecommendationItem> =
        json.decodeFromString<List<TraktRecommendedShowDto>>(body)
            .mapNotNull { it.toRecommendationItem() }
}

internal object TraktRecommendationsRepository {
    private val client = TraktRecommendationsClient()

    suspend fun fetchRecommendations(
        profileId: Int = ProfileRepository.activeProfileId,
        limitPerType: Int = DEFAULT_RECOMMENDATIONS_LIMIT,
    ): List<TraktRecommendationItem>? = client.fetchRecommendations(profileId = profileId, limitPerType = limitPerType)

    suspend fun hideRecommendation(
        profileId: Int,
        contentType: String,
        pathId: String,
    ): TraktHideRecommendationResult = client.hideRecommendation(
        profileId = profileId,
        contentType = contentType,
        pathId = pathId,
    )
}

internal fun interleaveRecommendations(
    movies: List<TraktRecommendationItem>,
    shows: List<TraktRecommendationItem>,
): List<TraktRecommendationItem> {
    if (movies.isEmpty()) return shows
    if (shows.isEmpty()) return movies
    val result = ArrayList<TraktRecommendationItem>(movies.size + shows.size)
    val max = maxOf(movies.size, shows.size)
    for (index in 0 until max) {
        if (index < movies.size) result += movies[index]
        if (index < shows.size) result += shows[index]
    }
    return result
}

internal fun TraktExternalIds.traktHidePathId(): String? =
    trakt?.toString()
        ?: imdb?.takeIf { it.isNotBlank() }
        ?: slug?.takeIf { it.isNotBlank() }

@Serializable
private data class TraktRecommendationUserDto(
    val username: String? = null,
    val name: String? = null,
)

@Serializable
private data class TraktRecommendationFavoriteDto(
    val user: TraktRecommendationUserDto? = null,
)

@Serializable
private data class TraktRecommendedMovieDto(
    val title: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    val year: Int? = null,
    val ids: TraktExternalIds? = null,
    val overview: String? = null,
    val released: String? = null,
    val runtime: Int? = null,
    val genres: List<String>? = null,
    val images: TraktImagesDto? = null,
    @SerialName("favorited_by") val favoritedBy: List<TraktRecommendationFavoriteDto>? = null,
) {
    fun toRecommendationItem(): TraktRecommendationItem? {
        val resolvedTitle = title?.trim()?.takeIf { it.isNotBlank() }
            ?: originalTitle?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val externalIds = ids ?: return null
        val contentId = normalizeTraktContentId(externalIds, fallback = externalIds.slug?.let { "movie:$it" })
        if (contentId.isBlank()) return null
        return TraktRecommendationItem(
            contentType = "movie",
            contentId = contentId,
            title = resolvedTitle,
            year = year,
            ids = externalIds,
            poster = images.traktBestPosterUrl(),
            banner = images.traktBestBackdropUrl(),
            logo = images.traktBestLogoUrl(),
            overview = overview?.trim()?.takeIf { it.isNotBlank() },
            released = released?.trim()?.takeIf { it.isNotBlank() },
            runtimeMinutes = runtime?.takeIf { it > 0 },
            genres = genres.orEmpty().filter { it.isNotBlank() },
            favoritedBy = favoritedBy.orEmpty().mapNotNull { fav ->
                fav.user?.name?.trim()?.takeIf { it.isNotBlank() }
                    ?: fav.user?.username?.trim()?.takeIf { it.isNotBlank() }
            },
        )
    }
}

@Serializable
private data class TraktRecommendedShowDto(
    val title: String? = null,
    @SerialName("original_title") val originalTitle: String? = null,
    val year: Int? = null,
    val ids: TraktExternalIds? = null,
    val overview: String? = null,
    @SerialName("first_aired") val firstAired: String? = null,
    val runtime: Int? = null,
    val genres: List<String>? = null,
    val images: TraktImagesDto? = null,
    @SerialName("favorited_by") val favoritedBy: List<TraktRecommendationFavoriteDto>? = null,
) {
    fun toRecommendationItem(): TraktRecommendationItem? {
        val resolvedTitle = title?.trim()?.takeIf { it.isNotBlank() }
            ?: originalTitle?.trim()?.takeIf { it.isNotBlank() }
            ?: return null
        val externalIds = ids ?: return null
        val contentId = normalizeTraktContentId(externalIds, fallback = externalIds.slug?.let { "series:$it" })
        if (contentId.isBlank()) return null
        return TraktRecommendationItem(
            contentType = "series",
            contentId = contentId,
            title = resolvedTitle,
            year = year,
            ids = externalIds,
            poster = images.traktBestPosterUrl(),
            banner = images.traktBestBackdropUrl(),
            logo = images.traktBestLogoUrl(),
            overview = overview?.trim()?.takeIf { it.isNotBlank() },
            released = firstAired?.trim()?.takeIf { it.isNotBlank() },
            runtimeMinutes = runtime?.takeIf { it > 0 },
            genres = genres.orEmpty().filter { it.isNotBlank() },
            favoritedBy = favoritedBy.orEmpty().mapNotNull { fav ->
                fav.user?.name?.trim()?.takeIf { it.isNotBlank() }
                    ?: fav.user?.username?.trim()?.takeIf { it.isNotBlank() }
            },
        )
    }
}
