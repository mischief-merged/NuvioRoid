package com.nuvio.app.features.debrid

import com.nuvio.app.features.streams.StreamBehaviorHints
import com.nuvio.app.features.streams.StreamClientResolve
import com.nuvio.app.features.streams.StreamItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * How a listing of one file is told to the resolver. The name and the size often live only in the
 * text of the listing, and the file index only in the torrent address.
 */
class DebridChosenFileTest {
    private val hash = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"

    @Test
    fun `a torrent address index and a filename in the description are what gets resolved`() {
        val stream = StreamItem(
            url = "torrent://$hash/1",
            infoHash = hash,
            description = "Movie.2024.1080p.mkv\n👤 12 💾 8.5 GB",
            addonName = "A",
            addonId = "a",
            behaviorHints = StreamBehaviorHints(videoSize = 8_500_000_000L),
        )

        val resolve = stream.toDebridResolve(season = null, episode = null, providerId = "torbox")

        assertEquals(1, resolve.fileIdx)
        assertEquals("Movie.2024.1080p.mkv", resolve.filename)
        assertEquals(8_500_000_000L, stream.chosenDebridFileBytes())
    }

    @Test
    fun `a client resolve with no filename takes the name and the index from the listing`() {
        val stream = StreamItem(
            url = "torrent://$hash/2",
            infoHash = hash,
            description = "Movie.2024.1080p.mkv",
            addonName = "A",
            addonId = "a",
            clientResolve = StreamClientResolve(type = "debrid", infoHash = hash, service = "torbox", isCached = true),
        )

        val resolve = stream.clientResolve!!.withListingFile(stream)

        assertEquals(2, resolve.fileIdx)
        assertEquals("Movie.2024.1080p.mkv", resolve.filename)
    }

    @Test
    fun `two video names in the text claim no single file`() {
        val stream = StreamItem(
            description = "Movie.2024.1080p.mkv\nMovie.2024.2160p.mp4",
            addonName = "A",
            addonId = "a",
        )

        assertNull(stream.chosenDebridFilename())
    }

    @Test
    fun `a resolved file of a clearly different size keeps the listed name and size`() {
        val listed = StreamBehaviorHints(filename = "Movie.2024.1080p.mkv", videoSize = 8_500_000_000L)

        val kept = listed.keepingChosenFile(resolvedFilename = "Movie.2024.2160p.mp4", resolvedSize = 31_600_000_000L)

        assertEquals("Movie.2024.1080p.mkv", kept.filename)
        assertEquals(8_500_000_000L, kept.videoSize)
    }

    @Test
    fun `a resolved file within tolerance replaces the listing`() {
        val listed = StreamBehaviorHints(filename = "Movie.2024.1080p.mkv", videoSize = 8_500_000_000L)
        val gib = (8.5 * 1024.0 * 1024.0 * 1024.0).toLong()

        val kept = listed.keepingChosenFile(resolvedFilename = "Movie.2024.1080p.mkv", resolvedSize = gib)

        assertEquals("Movie.2024.1080p.mkv", kept.filename)
        assertEquals(gib, kept.videoSize)
    }

    @Test
    fun `a pack size in the text is not the size of one file`() {
        val stream = StreamItem(
            description = "Season 1 Complete\n💾 40 GB",
            addonName = "A",
            addonId = "a",
        )

        assertNull(stream.chosenDebridFileBytes())
    }
}
