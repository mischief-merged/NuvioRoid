package com.nuvio.app.features.updater

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.updates_image_size_changed
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths

private data class OwnedUpdateImage(val wrapper: Path, val wrapperKey: Any?, val imageKey: Any?, val size: Long)

/** Each owner has its own root and can release only images it created. */
internal class DesktopUpdateDownloads(
    private val tempRoot: () -> Path,
    private val transfer: UpdateTransfer = UpdateTransfer(),
) {
    private val downloadedImages = java.util.concurrent.ConcurrentHashMap<Path, OwnedUpdateImage>()

    suspend fun checkSizeUnchanged(path: Path) {
        val owned = downloadedImages[path.toAbsolutePath().normalize()] ?: return
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) != owned.size) {
            throw UpdateImageChangedException(getString(Res.string.updates_image_size_changed))
        }
    }

    fun deleteDownloadedUpdate(path: String) {
        val target = runCatching { Path.of(path).toAbsolutePath().normalize() }.getOrNull() ?: return
        // Only completed downloads created in this process are owned by this updater.
        val owned = downloadedImages[target] ?: return
        val wrapper = owned.wrapper
        if (Files.isSymbolicLink(wrapper) || Files.isSymbolicLink(wrapper.parent)) return
        if (runCatching { wrapper.toRealPath() != wrapper || fileKey(wrapper) != owned.wrapperKey }.getOrDefault(true)) return
        val attrs = try {
            Files.readAttributes(target, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        } catch (_: java.nio.file.NoSuchFileException) { null }
        catch (_: Exception) { return }
        if (attrs != null) {
            if (!attrs.isRegularFile || owned.imageKey == null || attrs.fileKey() != owned.imageKey) return
            // Unlink only this owned file, never a directory substituted at its path.
            runCatching { Files.deleteIfExists(target) }
        }
        // Remove only an empty wrapper, retaining any unexpected files.
        runCatching { Files.deleteIfExists(wrapper) }
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS)) downloadedImages.remove(target)
    }

    private fun fileKey(path: Path): Any? =
        Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).fileKey()

    suspend fun downloadUpdateAsset(
        assetUrl: String,
        assetName: String,
        onProgress: (Long, Long?) -> Unit,
    ): Result<String> {
        val context = kotlinx.coroutines.currentCoroutineContext()
        var completedPath: String? = null
        return try {
            withContext(Dispatchers.IO) {
                runCatching {
                    require(assetName.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) { "invalid-image-name" }
                    val temp = Files.createTempDirectory(tempRoot(), "download-").toRealPath()
                    try {
                        val destination = temp.resolve(assetName)
                        if (PrivateManifestUpdateFeed.isHttpLocation(assetUrl)) {
                            transfer.download(assetUrl, destination, checkActive = { context.ensureActive() }, onProgress = onProgress)
                        } else {
                            require(!assetUrl.contains("://") || assetUrl.startsWith("file://")) { "https-required" }
                            copyBoundedUpdate(resolveLocalPath(assetUrl), destination, checkActive = { context.ensureActive() }, onProgress = onProgress)
                        }
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        downloadedImages[destination] = OwnedUpdateImage(temp, fileKey(temp), fileKey(destination), Files.size(destination))
                        destination.toString().also { completedPath = it }
                    } catch (error: Throwable) {
                        // A failed or cancelled transfer keeps every partial byte.
                        // Only a still-empty private wrapper can be removed.
                        runCatching { Files.deleteIfExists(temp) }
                        throw error
                    }
                }
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                completedPath?.let { deleteDownloadedUpdate(it) }
            }
            throw error
        }
    }

}

internal fun resolveLocalPath(location: String): Path {
        val trimmed = location.trim()
        return when {
            trimmed.startsWith("file://", ignoreCase = true) -> Paths.get(URI(trimmed))
            trimmed.startsWith("~/") -> Path.of(System.getProperty("user.home"), trimmed.substring(2))
            else -> Path.of(trimmed)
        }.toAbsolutePath().normalize()
    }
