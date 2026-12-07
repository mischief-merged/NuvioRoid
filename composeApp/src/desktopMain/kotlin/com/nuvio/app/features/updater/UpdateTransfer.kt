package com.nuvio.app.features.updater

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.time.Duration
import java.util.concurrent.CompletionStage
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit

internal const val MAX_UPDATE_BYTES = 1024L * 1024 * 1024
internal const val MAX_FEED_BYTES = 8L * 1024 * 1024

/** A separate client has no account headers, cookies, or device details. */
internal class UpdateTransfer(
    private val client: HttpClient = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(30)).followRedirects(HttpClient.Redirect.NEVER).build(),
) {
    fun text(url: String, headers: Map<String, String>): FeedHttpResponse {
        val response = request(url, headers, MAX_FEED_BYTES) { HttpResponse.BodySubscribers.ofByteArray() }
        return FeedHttpResponse(response.statusCode(), response.body().toString(Charsets.UTF_8), response.headers().firstValue("location").orElse(null))
    }

    fun download(url: String, destination: Path, onProgress: (Long, Long?) -> Unit): Path {
        var address = httpsUri(url)
        repeat(6) {
            // Each redirect uses its own private temporary file.
            val part = destination.resolveSibling("part-$it")
            val response = request(address.toString(), mapOf("User-Agent" to "NuvioRoid"), MAX_UPDATE_BYTES) { info ->
                val total = contentLength(info)
                BoundedSubscriber(HttpResponse.BodySubscribers.ofFile(part, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE), MAX_UPDATE_BYTES) {
                    onProgress(it, total)
                }
            }
            if (response.statusCode() in listOf(301, 302, 303, 307, 308)) {
                Files.deleteIfExists(part)
                address = httpsUri(address.resolve(response.headers().firstValue("location").orElseThrow()).toString())
            } else {
                require(response.statusCode() in 200..299) { "download-unavailable" }
                val length = contentLength(response)
                val size = Files.size(part)
                require(size > 0 && (length == null || length == size)) { "download-incomplete" }
                Files.move(part, destination)
                return destination
            }
        }
        error("redirect-limit")
    }

    private fun <T> request(url: String, headers: Map<String, String>, limit: Long, subscriber: (HttpResponse.ResponseInfo) -> HttpResponse.BodySubscriber<T>): HttpResponse<T> {
        val request = HttpRequest.newBuilder(httpsUri(url)).timeout(Duration.ofMinutes(10)).apply {
            headers.forEach { (key, value) -> header(key, value) }
        }.GET().build()
        val future = client.sendAsync(request, HttpResponse.BodyHandler { info ->
            val length = contentLength(info)
            require(length == null || length in 0..limit) { "download-too-large" }
            BoundedSubscriber(subscriber(info), limit)
        })
        return try { future.get(10, TimeUnit.MINUTES) } finally { if (!future.isDone) future.cancel(true) }
    }

    companion object {
        internal fun httpsUri(text: String): URI {
            val uri = URI(text)
            require(uri.scheme.equals("https", true) && !uri.host.isNullOrEmpty() && uri.rawUserInfo == null && uri.fragment == null) { "https-required" }
            return uri
        }
        private fun contentLength(info: HttpResponse.ResponseInfo): Long? = info.headers().firstValue("Content-Length").orElse(null)?.toLongOrNull()
        private fun contentLength(response: HttpResponse<*>): Long? = response.headers().firstValue("Content-Length").orElse(null)?.toLongOrNull()
    }
}

internal class BoundedSubscriber<T>(
    private val delegate: HttpResponse.BodySubscriber<T>,
    private val limit: Long,
    private val progress: (Long) -> Unit = {},
) : HttpResponse.BodySubscriber<T> {
    private var subscription: Flow.Subscription? = null
    private var count = 0L
    override fun getBody(): CompletionStage<T> = delegate.body
    override fun onSubscribe(value: Flow.Subscription) { subscription = value; delegate.onSubscribe(value) }
    override fun onNext(items: List<ByteBuffer>) {
        try {
            val bytes = items.sumOf { it.remaining().toLong() }
            require(bytes <= limit - count) { "download-too-large" }
            count += bytes
            progress(count)
            delegate.onNext(items)
        } catch (error: Throwable) {
            subscription?.cancel()
            delegate.onError(error)
        }
    }
    override fun onError(error: Throwable) = delegate.onError(error)
    override fun onComplete() = delegate.onComplete()
}

internal fun copyBoundedUpdate(source: Path, destination: Path, onProgress: (Long, Long?) -> Unit) {
    require(Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(source)) { "regular-image-required" }
    val size = Files.size(source)
    require(size in 1..MAX_UPDATE_BYTES) { "download-too-large" }
    Files.newInputStream(source).use { input ->
        Files.newOutputStream(destination, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { output ->
            val buffer = ByteArray(64 * 1024)
            var count = 0L
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                require(read.toLong() <= MAX_UPDATE_BYTES - count) { "download-too-large" }
                output.write(buffer, 0, read)
                count += read
                onProgress(count, size)
            }
            require(count == size) { "download-incomplete" }
        }
    }
}
