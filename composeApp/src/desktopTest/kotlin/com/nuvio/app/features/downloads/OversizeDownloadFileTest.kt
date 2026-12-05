package com.nuvio.app.features.downloads

import com.nuvio.app.features.streams.StreamItem
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.walk
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The real downloader, against a loopback server, stops a file announced far above the source
 * before more than a small amount is written. The partial is moved to the Trash, not deleted.
 */
class OversizeDownloadFileTest : com.nuvio.app.core.network.TrustedLocalServerTest() {
    private lateinit var world: FolderWorld
    private lateinit var folders: DesktopDownloadFolders
    private val servers = mutableListOf<HttpServer>()
    private val backendBefore = DownloadsRepository.backend
    private val freeBytesBefore = DownloadsPlatformDownloader.freeBytesProvider

    @BeforeTest
    fun setUp() {
        DownloadsRepository.clearLocalState()
        world = FolderWorld()
        folders = DesktopDownloadFolders(
            locations = world.locations,
            validator = world.validator,
            mover = world.mover(),
            hooks = ProfileHooks(emptyList()),
            trashPath = world.trash::send,
        )
        DesktopDownloads.replaceForTest(folders)
        DownloadsPlatformDownloader.freeBytesProvider = { null }
    }

    @AfterTest
    fun tearDown() {
        DownloadsRepository.clearLocalState()
        DownloadsRepository.backend = backendBefore
        DownloadsPlatformDownloader.freeBytesProvider = freeBytesBefore
        DesktopDownloads.replaceForTest(null)
        servers.forEach { runCatching { it.stop(0) } }
        world.close()
    }

    @Test
    fun a_file_announced_far_above_the_source_is_stopped_and_the_partial_goes_to_the_trash() {
        val written = AtomicLong()
        val offerFinished = AtomicBoolean(false)
        val aborted = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/film.mkv") { exchange ->
            exchange.sendResponseHeaders(200, 31_600_000_000L)
            try {
                exchange.responseBody.use { out ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    val offer = 64L * 1024 * 1024
                    while (sent < offer) {
                        out.write(buf)
                        sent += buf.size
                        written.addAndGet(buf.size.toLong())
                    }
                    offerFinished.set(true)
                }
            } catch (_: Exception) {
                aborted.countDown()
                runCatching { exchange.close() }
            }
        }
        server.start()
        servers += server

        DownloadsRepository.backend = object : DownloadsBackend {
            private var payloadJson: String? = null
            override fun loadPayload(): String? = payloadJson
            override fun savePayload(payload: String) { payloadJson = payload }
            override fun restoreItem(item: DownloadItem) = item
            override fun start(
                request: DownloadPlatformRequest,
                onProgress: (Long, Long?) -> Unit,
                onSuccess: (String, Long?) -> Unit,
                onFailure: (String) -> Unit,
                onPaused: () -> Unit,
            ) = DownloadsPlatformDownloader.start(
                request.copy(onFinished = {
                    request.onFinished()
                    closed.countDown()
                }),
                onProgress,
                onSuccess,
                onFailure,
                onPaused,
            )
            override fun removeFile(localFileUri: String?) = DownloadsPlatformDownloader.removeFile(localFileUri)
            override fun removePartialFile(destinationFileName: String) =
                DownloadsPlatformDownloader.removePartialFile(destinationFileName)
            override fun removePartialOf(item: DownloadItem) = folders.removePartialOf(item)
            override fun removeActivePartialOf(item: DownloadItem) = folders.removeActivePartialOf(item)
            override fun resolveLocalFileUri(localFileUri: String?, destinationFileName: String) =
                DownloadsPlatformDownloader.resolveLocalFileUri(localFileUri, destinationFileName)
        }

        DownloadsRepository.enqueueFromStream(
            contentType = "movie", videoId = "tt160", parentMetaId = "tt160", parentMetaType = "movie",
            title = "Oversize", logo = null, poster = null, background = null,
            seasonNumber = null, episodeNumber = null, episodeTitle = null, episodeThumbnail = null,
            stream = StreamItem(
                name = "1080p",
                description = "[💾 8.5 GB] Movie.2024.1080p.mkv",
                url = "http://127.0.0.1:${server.address.port}/film.mkv",
                addonName = "A",
                addonId = "a",
            ),
            stopIfFarTooLarge = true,
        )

        assertTrue(aborted.await(20, TimeUnit.SECONDS), "the server kept sending")
        assertTrue(closed.await(20, TimeUnit.SECONDS), "the transfer did not finish closing")
        val item = DownloadsRepository.uiState.value.items.first { it.videoId == "tt160" }
        assertEquals(DownloadStatus.Failed, item.status, item.errorMessage)
        assertEquals(DownloadFailureKind.BadFile, item.failureKind)
        assertTrue(item.rejectedAsTooLarge)
        assertTrue(written.get() < 8L * 1024 * 1024, "downloaded ${written.get()} bytes")
        assertFalse(offerFinished.get(), "the server finished offering the file")
        val leftBehind = regularFiles(world.appFolder) + regularFiles(world.root.resolve("Volumes"))
        assertEquals(emptyList(), leftBehind.map { it.toString() }, "a partial file was left in the download folder")
        val moved = world.trash.sent.map { it.first.fileName.toString() }
        assertTrue(moved.any { it.endsWith(".part") }, "the partial was not moved to the Trash: $moved")
        assertTrue(world.trash.files().isNotEmpty(), "the Trash has no file")
    }

    private fun regularFiles(dir: Path): List<Path> {
        if (!dir.exists()) return emptyList()
        return dir.walk().filter { it.isRegularFile() }.toList()
    }
}
