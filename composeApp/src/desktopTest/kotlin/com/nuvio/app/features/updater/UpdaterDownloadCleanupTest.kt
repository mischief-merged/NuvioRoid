package com.nuvio.app.features.updater

import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdaterDownloadCleanupTest {
    private val root = Files.createTempDirectory("update-cleanup-test-").toRealPath()
    private val updates = root.resolve("updates").createDirectories()
    private val source = root.resolve("source.dmg").apply { writeText("source bytes") }
    @AfterTest fun cleanup() { MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root) }

    @Test fun `next start removes a completed image whose process has ended`() = runBlocking {
        val first = DesktopUpdateDownloads({ updates })
        val image = Path.of(first.downloadUpdateAsset(source.toString(), "image.dmg") { _, _ -> }.getOrThrow())
        DesktopUpdateDownloads({ updates }, processAlive = { _, _ -> false }).cleanupStaleDownloads()
        assertFalse(Files.exists(image))
        assertFalse(Files.exists(image.parent))
        assertEquals("source bytes", source.readText())
    }

    @Test fun `startup entry point cleans a receipt left by an ended process`() = runBlocking {
        val first = DesktopUpdateDownloads({ updates })
        val image = Path.of(first.downloadUpdateAsset(source.toString(), "image.dmg") { _, _ -> }.getOrThrow())
        val marker = image.parent.resolve(".ownership")
        val properties = java.util.Properties().apply { Files.newInputStream(marker).use { load(it) } }
        properties.setProperty("pid", "2147483647")
        Files.newOutputStream(marker).use { properties.store(it, null) }
        cleanupStaleDesktopUpdateDownloads(updates)
        cleanupStaleDesktopUpdateDownloads(updates)
        assertFalse(Files.exists(image.parent))
        assertEquals("source bytes", source.readText())
    }

    @Test fun `before another download stale owned folders are removed but running owners survive`() = runBlocking {
        val first = DesktopUpdateDownloads({ updates })
        val image = Path.of(first.downloadUpdateAsset(source.toString(), "image.dmg") { _, _ -> }.getOrThrow())
        DesktopUpdateDownloads({ updates }).cleanupStaleDownloads()
        assertTrue(Files.exists(image))
        val next = DesktopUpdateDownloads({ updates }, processAlive = { _, _ -> false })
        val second = Path.of(next.downloadUpdateAsset(source.toString(), "image.dmg") { _, _ -> }.getOrThrow())
        assertFalse(Files.exists(image.parent))
        assertTrue(Files.exists(second))
        next.deleteDownloadedUpdate(second.toString())
        assertEquals(0L, Files.list(updates).use { it.count() })
    }

    @Test fun `stale cleanup refuses linked wrappers replacement files and unknown siblings`() = runBlocking {
        val first = DesktopUpdateDownloads({ updates })
        val image = Path.of(first.downloadUpdateAsset(source.toString(), "image.dmg") { _, _ -> }.getOrThrow())
        Files.move(checkedUpdaterTestPath(image, root), checkedUpdaterTestDestination(root.resolve("moved.dmg"), root))
        image.writeText("replacement bytes")
        val sibling = image.parent.resolve("user-file").apply { writeText("keep") }
        val linked = updates.resolve("download-linked")
        Files.createSymbolicLink(linked, root)
        val unknown = updates.resolve("download-unknown").createDirectories().resolve("user-file").apply { writeText("keep") }
        DesktopUpdateDownloads({ updates }, processAlive = { _, _ -> false }).cleanupStaleDownloads()
        assertEquals("replacement bytes", image.readText())
        assertEquals("keep", sibling.readText())
        assertEquals("keep", unknown.readText())
        assertTrue(Files.isSymbolicLink(linked))
        assertEquals("source bytes", source.readText())
    }

    @Test fun `secure failures and streamed oversize leave no private folders`() = runBlocking {
        val context = tlsContext(root)
        val server = com.sun.net.httpserver.HttpsServer.create(java.net.InetSocketAddress("localhost", 0), 0)
        server.httpsConfigurator = com.sun.net.httpserver.HttpsConfigurator(context)
        server.createContext("/status") { exchange -> exchange.sendResponseHeaders(503, -1); exchange.close() }
        server.createContext("/announced") { exchange -> exchange.sendResponseHeaders(200, 4); exchange.close() }
        server.createContext("/streamed") { exchange ->
            runCatching { exchange.sendResponseHeaders(200, 0); exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3, 4)) } }
            exchange.close()
        }
        server.createContext("/cut") { exchange ->
            runCatching { exchange.sendResponseHeaders(200, 3); exchange.responseBody.use { it.write(1) } }
            exchange.close()
        }
        server.start()
        try {
            val downloads = DesktopUpdateDownloads({ updates }, UpdateTransfer(testUpdateClient(context, root), imageLimit = 3))
            for (path in listOf("status", "announced", "streamed", "cut")) {
                val result = downloads.downloadUpdateAsset("https://localhost:${server.address.port}/$path", "image.dmg") { _, _ -> }
                assertTrue(result.isFailure, path)
                assertEquals(0L, Files.list(updates).use { it.count() }, path)
            }
        } finally { server.stop(0) }
    }

    @Test fun `stale cleanup refuses linked parents and linked image files`() = runBlocking {
        val downloads = DesktopUpdateDownloads({ updates })
        val image = Path.of(downloads.downloadUpdateAsset(source.toString(), "image.dmg") { _, _ -> }.getOrThrow())
        Files.delete(checkedUpdaterTestPath(image, root))
        Files.createSymbolicLink(image, source)
        DesktopUpdateDownloads({ updates }, processAlive = { _, _ -> false }).cleanupStaleDownloads()
        assertTrue(Files.isSymbolicLink(image))
        val alias = root.resolve("linked-parent")
        Files.createSymbolicLink(alias, root)
        DesktopUpdateDownloads({ alias.resolve("updates") }, processAlive = { _, _ -> false }).cleanupStaleDownloads()
        assertTrue(Files.exists(image.parent))
        assertEquals("source bytes", source.readText())
    }

    @Test fun `failure after local bytes were copied removes only its owned copy`() = runBlocking {
        val downloads = DesktopUpdateDownloads({ updates })
        val result = downloads.downloadUpdateAsset(source.toString(), "image.dmg") { _, _ -> error("cancel transfer") }
        assertTrue(result.isFailure)
        assertEquals(0L, Files.list(updates).use { it.count() })
        assertEquals("source bytes", source.readText())
    }
}
