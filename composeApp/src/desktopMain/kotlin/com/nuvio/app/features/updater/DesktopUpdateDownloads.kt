package com.nuvio.app.features.updater

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.updates_image_size_changed
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.util.Properties

private const val OWNERSHIP_FILE = ".ownership"
private data class DownloadOwnership(val wrapper: Path, val wrapperKey: String, val files: Map<String, String>, val markerKey: String? = null)
private data class OwnedUpdateImage(val ownership: DownloadOwnership, val size: Long)

/** Each owner has its own root and can release only files it created. */
internal class DesktopUpdateDownloads(
    private val tempRoot: () -> Path,
    private val transfer: UpdateTransfer = UpdateTransfer(),
    private val processAlive: (Long, String) -> Boolean = { pid, start ->
        ProcessHandle.of(pid).map { it.isAlive && it.info().startInstant().map { instant -> instant.toString() == start }.orElse(true) }.orElse(false)
    },
) {
    private val downloadedImages = java.util.concurrent.ConcurrentHashMap<Path, OwnedUpdateImage>()

    /** A live downloading, verifying or installing process retains its private images. */
    fun cleanupStaleDownloads() {
        val root = checkedRoot() ?: return
        Files.list(root).use { entries ->
            entries.filter { it.fileName.toString().startsWith("download-") }.forEach { wrapper ->
                runCatching {
                    if (!safeWrapper(wrapper, root)) return@runCatching
                    val marker = wrapper.resolve(OWNERSHIP_FILE)
                    val attributes = Files.readAttributes(marker, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    if (!attributes.isRegularFile || attributes.size() > 16 * 1024 || !sameUser(marker)) return@runCatching
                    val properties = Properties().apply {
                        Files.newInputStream(marker, NOFOLLOW_LINKS).use { load(it) }
                    }
                    val wrapperKey = properties.getProperty("wrapper") ?: return@runCatching
                    if (fileKey(wrapper) != wrapperKey) return@runCatching
                    val pid = properties.getProperty("pid")?.toLongOrNull() ?: return@runCatching
                    val start = properties.getProperty("start") ?: return@runCatching
                    if (processAlive(pid, start)) return@runCatching
                    val files = properties.stringPropertyNames().filter { it.startsWith("file.") }.associate {
                        it.removePrefix("file.") to properties.getProperty(it)
                    }
                    if (files.keys.any { !safeName(it) }) return@runCatching
                    cleanOwned(DownloadOwnership(wrapper, wrapperKey, files), attributes.fileKey()?.toString())
                }
            }
        }
    }

    suspend fun checkSizeUnchanged(path: Path) {
        val owned = downloadedImages[path.toAbsolutePath().normalize()] ?: return
        if (Files.isRegularFile(path, NOFOLLOW_LINKS) && Files.size(path) != owned.size) {
            throw UpdateImageChangedException(getString(Res.string.updates_image_size_changed))
        }
    }

    fun deleteDownloadedUpdate(path: String) {
        val target = runCatching { Path.of(path).toAbsolutePath().normalize() }.getOrNull() ?: return
        val owned = downloadedImages[target] ?: return
        runCatching { cleanOwned(owned.ownership) }
        if (!Files.exists(owned.ownership.wrapper, NOFOLLOW_LINKS)) downloadedImages.remove(target)
    }

    private fun cleanOwned(owned: DownloadOwnership, markerKey: String? = owned.markerKey) {
        val root = checkedRoot() ?: return
        val wrapper = owned.wrapper
        fun unchanged() = safeWrapper(wrapper, root) && fileKey(wrapper) == owned.wrapperKey
        if (!unchanged()) return
        owned.files.forEach { (name, key) ->
            if (!unchanged()) return
            val file = wrapper.resolve(name)
            runCatching {
                val attrs = Files.readAttributes(file, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                if (attrs.isRegularFile && attrs.fileKey()?.toString() == key && sameUser(file)) Files.deleteIfExists(file)
            }
        }
        if (!unchanged()) return
        // Unknown or replaced content keeps its wrapper and ownership record for a later check.
        val marker = wrapper.resolve(OWNERSHIP_FILE)
        val onlyMarker = Files.list(wrapper).use { files -> files.allMatch { it == marker } }
        if (!onlyMarker) return
        runCatching {
            val attrs = Files.readAttributes(marker, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            if (!attrs.isRegularFile || !sameUser(marker) || (markerKey != null && attrs.fileKey()?.toString() != markerKey)) return@runCatching
            Files.delete(marker)
            if (unchanged()) Files.deleteIfExists(wrapper)
        }
    }

    private fun fileKey(path: Path): String = requireNotNull(Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS).fileKey()).toString()
    private fun sameUser(path: Path): Boolean = Files.getOwner(path, NOFOLLOW_LINKS).name == System.getProperty("user.name")
    private fun safeName(name: String): Boolean = name.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))
    private fun checkedRoot(): Path? = runCatching {
        val requested = tempRoot().toAbsolutePath().normalize()
        // The system temporary aliases may precede the root; the root itself cannot be a link.
        var cursor: Path? = requested
        while (cursor != null) {
            val entry = cursor
            val systemAlias = entry.toString() in setOf("/tmp", "/var") &&
                runCatching { entry.toRealPath().toString() == "/private${entry}" }.getOrDefault(false)
            require(!Files.isSymbolicLink(entry) || systemAlias)
            cursor = entry.parent
        }
        val root = requested.toRealPath()
        require(sameUser(root))
        var parent: Path? = root
        while (parent != null) {
            require(!Files.isSymbolicLink(parent))
            parent = parent.parent
        }
        root
    }.getOrNull()
    private fun safeWrapper(wrapper: Path, root: Path): Boolean =
        wrapper.parent == root && !Files.isSymbolicLink(wrapper) &&
            Files.isDirectory(wrapper, NOFOLLOW_LINKS) && wrapper.toRealPath() == wrapper && sameUser(wrapper)

    private fun saveOwnership(owned: DownloadOwnership): DownloadOwnership {
        val process = ProcessHandle.current()
        val properties = Properties().apply {
            setProperty("wrapper", owned.wrapperKey)
            setProperty("pid", process.pid().toString())
            setProperty("start", process.info().startInstant().orElseThrow().toString())
            owned.files.forEach { (name, key) -> setProperty("file.$name", key) }
        }
        val next = owned.wrapper.resolve(".ownership-next")
        Files.newOutputStream(next, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { properties.store(it, null) }
        Files.move(next, owned.wrapper.resolve(OWNERSHIP_FILE), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        return owned.copy(markerKey = fileKey(owned.wrapper.resolve(OWNERSHIP_FILE)))
    }

    suspend fun downloadUpdateAsset(assetUrl: String, assetName: String, onProgress: (Long, Long?) -> Unit): Result<String> {
        val context = kotlinx.coroutines.currentCoroutineContext()
        var completedPath: String? = null
        return try {
            withContext(Dispatchers.IO) {
                runCatching {
                    require(safeName(assetName)) { "invalid-image-name" }
                    cleanupStaleDownloads()
                    val root = requireNotNull(checkedRoot()) { "staging-directory-required" }
                    val temp = Files.createTempDirectory(root, "download-", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
                    var owned = DownloadOwnership(temp, fileKey(temp), emptyMap())
                    try {
                        owned = saveOwnership(owned)
                        val destination = temp.resolve(assetName)
                        val created: (Path) -> Unit = { file ->
                            val key = fileKey(file)
                            // A streamed part is atomically renamed to this destination on completion.
                            // Record both names before any bytes arrive, including the crash-before-rename case.
                            owned = owned.copy(files = owned.files + mapOf(file.fileName.toString() to key, assetName to key))
                            owned = saveOwnership(owned)
                        }
                        if (PrivateManifestUpdateFeed.isHttpLocation(assetUrl)) {
                            transfer.download(assetUrl, destination, checkActive = { context.ensureActive() }, onFileCreated = created, onProgress = onProgress)
                        } else {
                            require(!assetUrl.contains("://") || assetUrl.startsWith("file://")) { "https-required" }
                            copyBoundedUpdate(resolveLocalPath(assetUrl), destination, checkActive = { context.ensureActive() }, onFileCreated = created, onProgress = onProgress)
                        }
                        context.ensureActive()
                        downloadedImages[destination] = OwnedUpdateImage(owned, Files.size(destination))
                        destination.toString().also { completedPath = it }
                    } catch (error: Throwable) {
                        runCatching { cleanOwned(owned) }
                        throw error
                    }
                }
            }
        } catch (error: kotlinx.coroutines.CancellationException) {
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { completedPath?.let { deleteDownloadedUpdate(it) } }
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
