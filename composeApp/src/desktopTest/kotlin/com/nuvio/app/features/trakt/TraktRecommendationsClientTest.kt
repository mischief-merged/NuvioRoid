package com.nuvio.app.features.trakt

import com.nuvio.app.features.addons.RawHttpResponse
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TraktRecommendationsClientTest {
    private fun rawResponse(
        status: Int,
        body: String = "",
        headers: Map<String, String> = emptyMap(),
        url: String = "https://api.trakt.tv",
    ) = RawHttpResponse(
        status = status,
        statusText = "",
        url = url,
        body = body,
        headers = headers,
    )

    @Test
    fun fetches_and_interleaves_movie_and_show_recommendations_with_expected_query_and_headers() = runBlocking {
        val requests = mutableListOf<Triple<String, String, Map<String, String>>>()
        val client = TraktRecommendationsClient(
            authorizedHeaders = { profileId ->
                assertEquals(2, profileId)
                mapOf(
                    "trakt-api-version" to "2",
                    "trakt-api-key" to "client-123",
                    "Authorization" to "Bearer token-abc",
                )
            },
            isAuthenticated = { true },
            requestRaw = { method, url, headers, _ ->
                requests += Triple(method, url, headers)
                when {
                    url.contains("/recommendations/movies") -> rawResponse(
                        status = 200,
                        url = url,
                        body = """
                            [
                              {
                                "title": "Arrival",
                                "year": 2016,
                                "ids": {"trakt": 101, "slug": "arrival-2016", "imdb": "tt2543164", "tmdb": 329865},
                                "released": "2016-11-11",
                                "runtime": 116,
                                "genres": ["science-fiction", "drama"],
                                "favorited_by": [{"user": {"username": "viewer"}}]
                              }
                            ]
                        """.trimIndent(),
                    )
                    url.contains("/recommendations/shows") -> rawResponse(
                        status = 200,
                        url = url,
                        body = """
                            [
                              {
                                "title": "Severance",
                                "year": 2022,
                                "ids": {"trakt": 202, "slug": "severance", "imdb": "tt11280740", "tmdb": 95396},
                                "first_aired": "2022-02-18T00:00:00.000Z",
                                "runtime": 50,
                                "genres": ["drama", "thriller"]
                              }
                            ]
                        """.trimIndent(),
                    )
                    else -> rawResponse(status = 404, url = url)
                }
            },
        )

        val items = assertNotNull(client.fetchRecommendations(profileId = 2, limitPerType = 15))
        assertEquals(2, items.size)
        assertEquals("movie", items[0].contentType)
        assertEquals("tt2543164", items[0].contentId)
        assertEquals(101, items[0].ids.trakt)
        assertEquals(listOf("viewer"), items[0].favoritedBy)
        assertEquals("series", items[1].contentType)
        assertEquals("tt11280740", items[1].contentId)
        assertEquals(202, items[1].ids.trakt)

        assertEquals(2, requests.size)
        assertTrue(requests.all { it.first == "GET" })
        assertTrue(requests.all { it.second.contains("ignore_collected=true") })
        assertTrue(requests.all { it.second.contains("ignore_watchlisted=true") })
        assertTrue(requests.all { it.second.contains("extended=full,images") })
        assertTrue(requests.all { it.second.contains("limit=15") })
        assertTrue(requests.all { it.third["Authorization"] == "Bearer token-abc" })
    }

    @Test
    fun returns_null_when_both_recommendation_requests_fail() = runBlocking {
        val client = TraktRecommendationsClient(
            authorizedHeaders = { mapOf("Authorization" to "Bearer token") },
            isAuthenticated = { true },
            requestRaw = { _, url, _, _ -> rawResponse(status = 503, url = url) },
        )

        assertNull(client.fetchRecommendations(profileId = 1))
    }

    @Test
    fun hide_recommendation_calls_delete_endpoint_and_classifies_responses() = runBlocking {
        val calls = mutableListOf<Pair<String, String>>()
        var nextStatus = 204
        var nextHeaders: Map<String, String> = emptyMap()
        var throwError = false

        val client = TraktRecommendationsClient(
            authorizedHeaders = { mapOf("Authorization" to "Bearer token", "trakt-api-key" to "k", "trakt-api-version" to "2") },
            isAuthenticated = { true },
            requestRaw = { method, url, _, _ ->
                calls += method to url
                if (throwError) error("network down")
                rawResponse(status = nextStatus, headers = nextHeaders, url = url)
            },
        )

        assertEquals(
            TraktHideRecommendationResult.Hidden,
            client.hideRecommendation(profileId = 1, contentType = "movie", pathId = "101"),
        )
        assertEquals("DELETE" to "https://api.trakt.tv/recommendations/movies/101", calls.last())

        nextStatus = 404
        assertEquals(
            TraktHideRecommendationResult.Hidden,
            client.hideRecommendation(profileId = 1, contentType = "series", pathId = "tt11280740"),
        )
        assertEquals("DELETE" to "https://api.trakt.tv/recommendations/shows/tt11280740", calls.last())

        nextStatus = 429
        nextHeaders = mapOf("Retry-After" to "45")
        val rateLimited = assertIs<TraktHideRecommendationResult.RetryLater>(
            client.hideRecommendation(profileId = 1, contentType = "movie", pathId = "101"),
        )
        assertEquals(45_000L, rateLimited.retryAfterMs)

        nextStatus = 400
        nextHeaders = emptyMap()
        assertIs<TraktHideRecommendationResult.RetryLater>(
            client.hideRecommendation(profileId = 1, contentType = "movie", pathId = "101"),
        )

        nextStatus = 422
        assertIs<TraktHideRecommendationResult.RetryLater>(
            client.hideRecommendation(profileId = 1, contentType = "series", pathId = "202"),
        )

        nextStatus = 500
        nextHeaders = emptyMap()
        val serverError = assertIs<TraktHideRecommendationResult.RetryLater>(
            client.hideRecommendation(profileId = 1, contentType = "movie", pathId = "101"),
        )
        assertTrue(serverError.maybeDelivered)

        throwError = true
        val transportError = assertIs<TraktHideRecommendationResult.RetryLater>(
            client.hideRecommendation(profileId = 1, contentType = "series", pathId = "202"),
        )
        assertTrue(transportError.maybeDelivered)
    }

    @Test
    fun hide_recommendation_returns_not_connected_when_unauthenticated() = runBlocking {
        var requestCount = 0
        val client = TraktRecommendationsClient(
            authorizedHeaders = { null },
            isAuthenticated = { false },
            requestRaw = { _, url, _, _ ->
                requestCount++
                rawResponse(status = 204, url = url)
            },
        )

        assertEquals(
            TraktHideRecommendationResult.NotConnected,
            client.hideRecommendation(profileId = 1, contentType = "movie", pathId = "101"),
        )
        assertEquals(0, requestCount)
    }
}
