package com.nuvio.app.features.servers.mediabrowser

import com.nuvio.app.features.servers.ServerException
import com.nuvio.app.features.servers.emby.EmbyProvider
import com.nuvio.app.features.servers.jellyfin.JellyfinProvider
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.coroutines.test.runTest

class MediaBrowserRedirectTest {
    private class RedirectingHttp(entered: String, private val location: String) {
        val requests = mutableListOf<HttpRequestData>()
        private val enteredHost = io.ktor.http.Url(entered).let { it.protocol.name + "://" + it.host + ":" + it.port }
        val client = HttpClient(
            MockEngine { request ->
                requests += request
                val origin = request.url.protocol.name + "://" + request.url.host + ":" + request.url.port
                when {
                    request.url.encodedPath.endsWith("/System/Info/Public") && origin == enteredHost ->
                        respond("", HttpStatusCode.Found, headersOf(HttpHeaders.Location, location))
                    request.url.encodedPath.endsWith("/System/Info/Public") ->
                        respond(
                            """{"ServerName": "Den", "Version": "10.10.7", "ProductName": "Jellyfin Server", "Id": "srv"}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    else ->
                        respond(
                            """{"User": {"Id": "u1", "Name": "viewer"}, "AccessToken": "tok", "ServerId": "srv"}""",
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                }
            },
        ) { followRedirects = false }
    }

    @Test
    fun aRedirectToAnotherHostIsShownAndGetsNoPassword() = runTest {
        val http = RedirectingHttp("http://den.local:8096", "https://elsewhere.example.com/System/Info/Public")

        val error = assertFailsWith<ServerException> {
            JellyfinProvider(http.client).signIn("http://den.local:8096", "viewer", "pw")
        }

        assertEquals("https://elsewhere.example.com", error.redirectedTo)
        assertEquals(1, http.requests.size, "Nothing is sent to the other address")
        assertTrue(http.requests.none { it.method == HttpMethod.Post })
    }

    @Test
    fun aRedirectToAnotherPortOnTheSameSchemeIsShownAndGetsNoPassword() = runTest {
        val http = RedirectingHttp("http://den.local:8096", "http://den.local:9000/System/Info/Public")

        val error = assertFailsWith<ServerException> {
            JellyfinProvider(http.client).signIn("http://den.local:8096", "viewer", "pw")
        }

        assertEquals("http://den.local:9000", error.redirectedTo)
        assertTrue(http.requests.none { it.method == HttpMethod.Post })
    }

    @Test
    fun aRedirectFromHttpsToPlainHttpIsRefused() = runTest {
        val http = RedirectingHttp("https://den.example.com", "http://den.example.com/System/Info/Public")

        assertFailsWith<ServerException> {
            JellyfinProvider(http.client).signIn("https://den.example.com", "viewer", "pw")
        }

        assertTrue(http.requests.none { it.method == HttpMethod.Post })
    }

    @Test
    fun aRedirectToHttpsOnTheSameHostIsFollowed() = runTest {
        val http = RedirectingHttp("http://den.example.com:8096", "https://den.example.com/System/Info/Public")

        val signIn = JellyfinProvider(http.client).signIn("http://den.example.com:8096", "viewer", "pw")

        assertEquals("https://den.example.com", signIn.address)
        val auth = http.requests.last()
        assertEquals(HttpMethod.Post, auth.method)
        assertEquals("den.example.com", auth.url.host)
        assertEquals("https", auth.url.protocol.name)
    }

    @Test
    fun aPathChangeOnTheSameServerIsFollowed() = runTest {
        val http = RedirectingHttp("http://den.local:8096", "http://den.local:8096/media/emby/System/Info/Public")

        val error = runCatching { EmbyProvider(http.client).signIn("http://den.local:8096", "viewer", "pw") }.exceptionOrNull()

        // This stand-in answers the new path with another redirect, so sign-in still fails, but
        // only after the first redirect was followed on the same server.
        assertFalse((error as? ServerException)?.redirectedTo != null)
        assertEquals(2, http.requests.size)
        assertEquals("/media/emby/System/Info/Public", http.requests.last().url.encodedPath)
    }

    @Test
    fun sameServerRule() {
        assertTrue(redirectStaysOnServer("http://den.local:8096", "http://DEN.local:8096/jf"))
        assertTrue(redirectStaysOnServer("http://den.local:8096", "https://den.local:8920"))
        assertFalse(redirectStaysOnServer("https://den.local", "http://den.local"))
        assertFalse(redirectStaysOnServer("https://den.local", "https://den.local:8443"))
        assertFalse(redirectStaysOnServer("http://den.local:8096", "http://den.local.example.com:8096"))
        assertFalse(redirectStaysOnServer("http://den.local:8096", "not a url"))
    }
}
