package com.nuvio.app.features.updater

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class UpdaterStallTest {
    private val root = Files.createTempDirectory("update-stall-test-")
    private val release = CountDownLatch(1)
    private var server: HttpsServer? = null
    @AfterTest fun cleanup() {
        release.countDown()
        server?.stop(0)
        MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root)
    }

    @Test fun `active image can outlast the small request deadline`() {
        val transfer = server(slow = true)
        val progress = mutableListOf<Pair<Long, Long?>>()
        val started = System.nanoTime()
        val image = transfer.download(url(), root.resolve("image.dmg")) { bytes, total -> progress += bytes to total }
        assertTrue(System.nanoTime() - started > TimeUnit.MILLISECONDS.toNanos(100))
        assertEquals(6L, Files.size(image))
        assertEquals(6L to 6L, progress.last())
    }

    @Test fun `no bytes past the stall limit closes the transfer and removes its private folder`() = runBlocking {
        val downloads = DesktopUpdateDownloads({ root.resolve("downloads").createDirectories() }, server(slow = false))
        val result = withTimeout(5000) { downloads.downloadUpdateAsset(url(), "image.dmg") { _, _ -> } }
        assertIs<UpdateDownloadStalledException>(result.exceptionOrNull())
        assertEquals(0L, Files.list(root.resolve("downloads")).use { it.count() })
    }

    @Test fun `quitting while no bytes arrive promptly cancels the socket and removes partial bytes`() = runBlocking {
        val downloads = DesktopUpdateDownloads({ root.resolve("downloads").createDirectories() }, server(slow = false, stall = Duration.ofSeconds(30)))
        val received = CompletableDeferred<Unit>()
        val task = async(Dispatchers.IO) {
            downloads.downloadUpdateAsset(url(), "image.dmg") { _, _ -> received.complete(Unit) }
        }
        withTimeout(5000) { received.await() }
        withTimeout(3000) { task.cancelAndJoin() }
        assertEquals(0L, Files.list(root.resolve("downloads")).use { it.count() })
    }

    @Test fun `timeout before any response bytes does not report a partial download stall`() {
        val context = tlsContext(root)
        val local = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server = local
        local.httpsConfigurator = HttpsConfigurator(context)
        local.createContext("/image") { exchange -> release.await(2, TimeUnit.SECONDS); exchange.close() }
        local.start()
        val transfer = UpdateTransfer(testUpdateClient(context, root), stallTimeout = Duration.ofMillis(100))
        val error = runCatching { transfer.download(url(), root.resolve("no-bytes.dmg")) { _, _ -> } }.exceptionOrNull()
        assertTrue(error != null)
        assertFalse(error is UpdateDownloadStalledException)
    }

    private fun url() = "https://localhost:${server!!.address.port}/image"

    private fun server(slow: Boolean, stall: Duration = Duration.ofMillis(500)): UpdateTransfer {
        val context = tlsContext(root)
        val local = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server = local
        local.httpsConfigurator = HttpsConfigurator(context)
        local.createContext("/image") { exchange ->
            runCatching {
                exchange.sendResponseHeaders(200, 6)
                exchange.responseBody.use { output ->
                    output.write(1)
                    output.flush()
                    if (slow) repeat(5) { Thread.sleep(100); output.write(1); output.flush() }
                    else release.await(5, TimeUnit.SECONDS)
                }
            }
            exchange.close()
        }
        local.start()
        return UpdateTransfer(testUpdateClient(context, root), stallTimeout = stall, smallRequestTimeout = Duration.ofMillis(100))
    }
}
