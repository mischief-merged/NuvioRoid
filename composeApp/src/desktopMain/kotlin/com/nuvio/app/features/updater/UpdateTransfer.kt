package com.nuvio.app.features.updater

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

internal const val MAX_UPDATE_BYTES = 1024L * 1024 * 1024
internal const val MAX_FEED_BYTES = 8L * 1024 * 1024

/** A separate client has no account headers, cookies, or device details. */
internal class UpdateTransfer(
    client: OkHttpClient = OkHttpClient(),
    stallTimeout: Duration = Duration.ofSeconds(60),
    smallRequestTimeout: Duration = Duration.ofSeconds(30),
    private val imageLimit: Long = MAX_UPDATE_BYTES,
) {
    private val imageClient = client.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(stallTimeout.toMillis(), TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .followRedirects(false).followSslRedirects(false).build()
    private val textClient = imageClient.newBuilder()
        .callTimeout(smallRequestTimeout.toMillis(), TimeUnit.MILLISECONDS)
        .readTimeout(smallRequestTimeout.toMillis(), TimeUnit.MILLISECONDS).build()

    init { require(imageLimit in 1..MAX_UPDATE_BYTES) }

    fun text(url: String, headers: Map<String, String>): FeedHttpResponse =
        request(url, headers, image = false, limit = MAX_FEED_BYTES) { response ->
            val bytes = response.body?.byteStream()?.use { it.readNBytes(MAX_FEED_BYTES.toInt() + 1) } ?: byteArrayOf()
            require(bytes.size <= MAX_FEED_BYTES) { "feed-too-large" }
            FeedHttpResponse(response.code, bytes.toString(Charsets.UTF_8), response.header("Location"))
        }

    fun download(url: String, destination: Path, checkActive: () -> Unit = {}, onFileCreated: (Path) -> Unit = {}, onProgress: (Long, Long?) -> Unit): Path {
        var address = httpsUri(url)
        val progress = UpdateTransferProgress(onProgress)
        var receivedBytes = false
        repeat(6) { hop ->
            var redirect: String? = null
            request(address.toString(), mapOf("User-Agent" to "NuvioRoid"), image = true, limit = imageLimit, checkActive, hasReceivedBytes = { receivedBytes }) { response ->
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    redirect = response.header("Location") ?: error("redirect-location-missing")
                } else {
                    require(response.code in 200..299) { "download-unavailable" }
                    val body = response.body ?: error("download-incomplete")
                    val total = body.contentLength().takeIf { it >= 0 }
                    val part = destination.resolveSibling("part-$hop")
                    var count = 0L
                    body.byteStream().use { input ->
                        Files.newOutputStream(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).buffered(128 * 1024).use { output ->
                            onFileCreated(part)
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                checkActive()
                                val read = input.read(buffer)
                                if (read < 0) break
                                require(read.toLong() <= imageLimit - count) { "download-too-large" }
                                if (read > 0) receivedBytes = true
                                output.write(buffer, 0, read)
                                count += read
                                progress.advance(count, total)
                            }
                        }
                    }
                    checkActive()
                    require(count > 0 && (total == null || total == count)) { "download-incomplete" }
                    Files.move(part, destination)
                    progress.complete(count)
                }
            }
            if (redirect == null) return destination
            address = httpsUri(resolveFeedRedirect(address.toString(), redirect!!))
        }
        error("redirect-limit")
    }

    private fun <T> request(
        url: String, headers: Map<String, String>, image: Boolean, limit: Long,
        checkActive: () -> Unit = {}, hasReceivedBytes: () -> Boolean = { false }, read: (Response) -> T,
    ): T {
        checkActive()
        val request = Request.Builder().url(httpsUri(url).toString()).apply {
            headers.forEach { (key, value) -> header(key, value) }
        }.get().build()
        val call = (if (image) imageClient else textClient).newCall(request)
        val cancellation = AtomicReference<Throwable?>()
        // Cancellation must close a socket even when no more bytes arrive.
        val watcher = cancellationChecks.scheduleWithFixedDelay({
            try { checkActive() } catch (error: Throwable) {
                cancellation.compareAndSet(null, error)
                call.cancel()
            }
        }, 100, 100, TimeUnit.MILLISECONDS)
        return try {
            call.execute().use { response ->
                val length = response.body?.contentLength()?.takeIf { it >= 0 }
                require(length == null || length <= limit) { "download-too-large" }
                read(response)
            }
        } catch (error: Exception) {
            cancellation.get()?.let { throw it }
            checkActive()
            if (image && hasReceivedBytes() && error is SocketTimeoutException) throw UpdateDownloadStalledException(error)
            throw error
        } finally {
            watcher.cancel(false)
            call.cancel()
        }
    }

    companion object {
        private val cancellationChecks = Executors.newSingleThreadScheduledExecutor { task ->
            Thread(task, "update-transfer-cancellation").apply { isDaemon = true }
        }

        internal fun httpsUri(text: String): URI {
            val uri = URI(text)
            require(uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null && uri.fragment == null) { "https-required" }
            return uri
        }
    }
}

/** Normal samples are at least 100 ms apart; completion always gets its own sample. */
internal class UpdateTransferProgress(
    private val notify: (Long, Long?) -> Unit,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private var lastSample: Long? = null
    fun advance(bytes: Long, total: Long?) {
        if (total != null && bytes >= total) return
        val now = nowNanos()
        if (lastSample?.let { now - it >= 100_000_000L } != false) {
            notify(bytes, total)
            lastSample = nowNanos()
        }
    }
    fun complete(bytes: Long) { notify(bytes, bytes) }
}

internal fun copyBoundedUpdate(source: Path, destination: Path, checkActive: () -> Unit = {}, onFileCreated: (Path) -> Unit = {}, onProgress: (Long, Long?) -> Unit) {
    require(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(source)) { "regular-image-required" }
    val size = Files.size(source)
    require(size in 1..MAX_UPDATE_BYTES) { "download-too-large" }
    val progress = UpdateTransferProgress(onProgress)
    Files.newInputStream(source).use { input ->
        Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
            onFileCreated(destination)
            val buffer = ByteArray(128 * 1024)
            var count = 0L
            while (true) {
                checkActive()
                val read = input.read(buffer)
                if (read < 0) break
                require(read.toLong() <= MAX_UPDATE_BYTES - count) { "download-too-large" }
                output.write(buffer, 0, read)
                count += read
                progress.advance(count, size)
            }
            require(count == size) { "download-incomplete" }
        }
    }
    checkActive()
    progress.complete(size)
}
