package com.nuvio.app.features.updater

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import okhttp3.OkHttpClient
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class UpdaterTransferRunTest {
    private val root = Files.createTempDirectory("update-transfer-test-")
    private var server: HttpsServer? = null
    @AfterTest fun cleanup() {
        server?.stop(0)
        MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root)
    }

    @Test fun `secure 64 MiB download stays fast with a slow progress consumer`() {
        val (client, url) = serve(64L * 1024 * 1024)
        val started = System.nanoTime()
        val calls = mutableListOf<Pair<Long, Long>>()
        val image = UpdateTransfer(client).download(url, root.resolve("update.dmg")) { bytes, _ ->
            calls += System.nanoTime() to bytes
            Thread.sleep(2)
        }
        val seconds = (System.nanoTime() - started) / 1e9
        val rate = Files.size(image) / seconds / (1024 * 1024)
        println("Local secure transfer: ${Files.size(image)} bytes, $seconds seconds, $rate MiB/s, ${calls.size} progress calls")
        assertTrue(rate >= 20, "Local throughput was $rate MiB/s")
        assertEquals(64L * 1024 * 1024, calls.last().second)
        assertTrue(calls.size <= (seconds * 10).toInt() + 2, "Too many progress calls: ${calls.size}")
        assertTrue(calls.zipWithNext().dropLast(1).all { (a, b) -> b.first - a.first >= 100_000_000L })
    }

    @Test fun `local copy limits progress and always reports the last byte`() {
        val source = root.resolve("source.dmg")
        java.io.RandomAccessFile(source.toFile(), "rw").use { it.setLength(64L * 1024 * 1024) }
        val calls = mutableListOf<Pair<Long, Long>>()
        val started = System.nanoTime()
        copyBoundedUpdate(source, root.resolve("copy.dmg")) { bytes, total ->
            assertEquals(64L * 1024 * 1024, total)
            calls += System.nanoTime() to bytes
        }
        val seconds = (System.nanoTime() - started) / 1e9
        assertEquals(64L * 1024 * 1024, calls.last().second)
        assertTrue(calls.size <= (seconds * 10).toInt() + 2, "Too many progress calls: ${calls.size}")
    }

    @Test fun `progress has at most ten regular samples a second and always finishes known and unknown totals`() {
        for (total in listOf(10_000L, null)) {
            var now = 0L
            val calls = mutableListOf<Triple<Long, Long, Long?>>()
            val progress = UpdateTransferProgress(notify = { bytes, size -> calls += Triple(now, bytes, size) }, nowNanos = { now })
            for (bytes in 1L..10_000L) { progress.advance(bytes, total); now += 100_000L }
            progress.complete(10_000)
            assertEquals(11, calls.size)
            assertTrue(calls.dropLast(1).zipWithNext().all { (a, b) -> b.first - a.first >= 100_000_000L })
            assertEquals(Triple(now, 10_000L, 10_000L), calls.last())
        }
    }

    @Test fun `progress interval starts after the previous consumer returns`() {
        var now = 0L
        val calls = mutableListOf<Long>()
        val progress = UpdateTransferProgress(notify = { bytes, _ -> calls += bytes; now += 50_000_000L }, nowNanos = { now })
        progress.advance(1, 10)
        now = 100_000_000L
        progress.advance(2, 10)
        assertEquals(listOf(1L), calls)
        now = 150_000_000L
        progress.advance(3, 10)
        assertEquals(listOf(1L, 3L), calls)
        progress.complete(10)
        assertEquals(listOf(1L, 3L, 10L), calls)
    }

    internal fun serve(size: Long): Pair<OkHttpClient, String> {
        val context = tlsContext(root)
        val local = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server = local
        local.httpsConfigurator = HttpsConfigurator(context)
        local.createContext("/image") { exchange ->
            exchange.sendResponseHeaders(200, size)
            runCatching {
                exchange.responseBody.use { out ->
                    val buffer = ByteArray(256 * 1024) { (it % 251).toByte() }
                    var left = size
                    while (left > 0) {
                        val count = minOf(buffer.size.toLong(), left).toInt()
                        out.write(buffer, 0, count)
                        left -= count
                    }
                }
            }
            exchange.close()
        }
        local.start()
        return testUpdateClient(context, root) to
            "https://localhost:${local.address.port}/image"
    }
}

internal fun tlsContext(root: Path): SSLContext {
    root.resolve("certificate.conf").writeText("""
        [req]
        distinguished_name = subject
        x509_extensions = extensions
        prompt = no
        [subject]
        CN = localhost
        [extensions]
        subjectAltName = DNS:localhost
    """.trimIndent())
    fun command(vararg args: String) {
        val log = Files.createTempFile(root, "certificate-", ".log")
        val process = ProcessBuilder(args.toList()).redirectErrorStream(true).redirectOutput(log.toFile()).start()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue(), Files.readString(log))
    }
    command("/usr/bin/openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-keyout", root.resolve("key.pem").toString(), "-out", root.resolve("cert.pem").toString(), "-config", root.resolve("certificate.conf").toString())
    command("/usr/bin/openssl", "pkcs12", "-export", "-out", root.resolve("test.p12").toString(), "-inkey", root.resolve("key.pem").toString(), "-in", root.resolve("cert.pem").toString(), "-passout", "pass:temporary-test")
    val password = "temporary-test".toCharArray()
    val keys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(root.resolve("test.p12")).use { load(it, password) } }
    val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
    val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
    return SSLContext.getInstance("TLS").apply { init(km.keyManagers, tm.trustManagers, null) }
}

internal fun testUpdateClient(context: SSLContext, root: Path): OkHttpClient {
    val keys = KeyStore.getInstance("PKCS12").apply {
        Files.newInputStream(root.resolve("test.p12")).use { load(it, "temporary-test".toCharArray()) }
    }
    val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
    return OkHttpClient.Builder().sslSocketFactory(context.socketFactory, trust.trustManagers.single() as javax.net.ssl.X509TrustManager)
        .followRedirects(false).followSslRedirects(false).build()
}
