package com.nuvio.app.features.updater

import com.nuvio.app.core.storage.DesktopStorage
import com.nuvio.app.core.build.AppVersionPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import org.jetbrains.compose.resources.getString
import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists

private const val desktopUpdaterPreferencesName = "nuvio_updater"
private const val ignoredTagKey = "ignored_release_tag"
private const val updateChannelKey = "update_channel"
private const val autoDailyCheckKey = "auto_daily_check_enabled"
private const val lastCheckEpochMsKey = "last_check_epoch_ms"
private const val lastWhatsNewVersionKey = "last_seen_whats_new_version"

private val updateTransfer = UpdateTransfer()
private data class OwnedUpdateImage(val wrapper: Path, val wrapperKey: Any?, val imageKey: Any?)
private val downloadedImages = java.util.concurrent.ConcurrentHashMap<Path, OwnedUpdateImage>()

actual object AppUpdaterPlatform {
    private val currentOs: DesktopUpdaterOs = DesktopUpdaterOs.current()
    private val store = DesktopStorage.Store(fileProvider = { DesktopStorage.updaterPreferencesDir.resolve("$desktopUpdaterPreferencesName.properties") })
    actual val isDebugBuild: Boolean = false
    actual val hasSingleUpdateChannel: Boolean = true
    actual val usesForkUpdateFeed: Boolean = true

    private val linuxInstallMethod: LinuxInstallMethod by lazy {
        if (currentOs == DesktopUpdaterOs.LINUX) detectLinuxInstallMethod() else LinuxInstallMethod.UNKNOWN
    }

    actual val isSupported: Boolean
        get() = currentOs == DesktopUpdaterOs.MACOS

    actual val releaseSource: AppUpdateReleaseSource = AppUpdateReleaseSource(
        owner = UpdateFeedSelector.PUBLIC_OWNER,
        repo = UpdateFeedSelector.PUBLIC_REPO,
        channelBranch = null,
        includePrereleases = true,
        userAgent = "NuvioRoid",
    )

    actual val assetSelector: AppUpdateAssetSelector
        get() = currentOs.assetSelector(linuxInstallMethod)

    actual val currentVersionName: String = NuvioRoidVersion.fromForkIdentity().format()

    actual val currentBuildNumber: Int = AppVersionPolicy.displayVersionCode

    actual fun getSupportedAbis(): List<String> = emptyList()

    actual fun currentHostArch(): String {
        val arch = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
        return when {
            arch == "aarch64" || arch == "arm64" -> "arm64"
            arch.contains("64") -> "x86_64"
            else -> arch
        }
    }

    actual fun getIgnoredTag(): String? = store.getString(ignoredTagKey)

    actual fun setIgnoredTag(tag: String?) {
        store.putString(ignoredTagKey, tag)
    }

    actual fun getUpdateChannel(): String? = store.getString(updateChannelKey)

    actual fun setUpdateChannel(channel: String) {
        store.putString(updateChannelKey, channel)
    }

    actual fun getAutoDailyCheckEnabled(): Boolean =
        store.getBoolean(autoDailyCheckKey) ?: true

    actual fun setAutoDailyCheckEnabled(enabled: Boolean) {
        store.putBoolean(autoDailyCheckKey, enabled)
    }

    actual fun getLastCheckEpochMs(): Long? =
        store.getString(lastCheckEpochMsKey)?.toLongOrNull()?.takeIf { it > 0L }

    actual fun setLastCheckEpochMs(epochMs: Long) {
        store.putString(lastCheckEpochMsKey, epochMs.toString())
    }

    actual fun getLastWhatsNewVersion(): String? = store.getString(lastWhatsNewVersionKey)

    actual fun setLastWhatsNewVersion(version: String?) {
        store.putString(lastWhatsNewVersionKey, version)
    }

    actual suspend fun readReleaseNotesHistory(): String? = withContext(Dispatchers.IO) {
        val path = DesktopStorage.cacheDir.resolve("update-history.json")
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_FEED_BYTES) null
        else Files.readString(path)
    }

    actual suspend fun writeReleaseNotesHistory(text: String) = withContext(Dispatchers.IO) {
        val temp = Files.createTempFile(DesktopStorage.cacheDir, "update-history-", ".tmp")
        try {
            Files.writeString(temp, text)
            Files.move(temp, DesktopStorage.cacheDir.resolve("update-history.json"), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            Unit
        } finally { Files.deleteIfExists(temp) }
    }

    actual suspend fun runningAppSignatureKind(): String? = withContext(Dispatchers.IO) {
        if (currentOs != DesktopUpdaterOs.MACOS) null
        else MacOsUpdateInstaller.resolveRunningAppBundle()?.let { MacOsUpdateInstaller.inspectCodeSignature(it).getOrNull()?.kind }
    }

    actual fun nowEpochMs(): Long = System.currentTimeMillis()

    actual fun deleteDownloadedUpdate(path: String) {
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

    actual suspend fun readLocalFeedText(location: String): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val path = resolveLocalPath(location)
            require(Files.isRegularFile(path)) {
                "Update manifest file was not found at $location"
            }
            require(Files.size(path) <= MAX_FEED_BYTES) { "feed-too-large" }
            Files.newInputStream(path).use { it.readNBytes(MAX_FEED_BYTES.toInt() + 1) }.also {
                require(it.size <= MAX_FEED_BYTES) { "feed-too-large" }
            }.toString(Charsets.UTF_8)
        }
    }

    actual suspend fun fetchUpdateFeedText(url: String, headers: Map<String, String>): Result<FeedHttpResponse> =
        withContext(Dispatchers.IO) { runCatching { updateTransfer.text(url, headers) } }

    actual suspend fun downloadUpdateAsset(
        assetUrl: String,
        assetName: String,
        onProgress: (Long, Long?) -> Unit,
    ): Result<String> {
        var completedPath: String? = null
        return try {
            withContext(Dispatchers.IO) {
                runCatching {
                    require(assetName.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]*"))) { "invalid-image-name" }
                    val temp = Files.createTempDirectory(MacOsUpdateInstaller.tempUpdatesDir(), "download-").toRealPath()
                    try {
                        val destination = temp.resolve(assetName)
                        if (PrivateManifestUpdateFeed.isHttpLocation(assetUrl)) {
                            updateTransfer.download(assetUrl, destination, onProgress)
                        } else {
                            require(!assetUrl.contains("://") || assetUrl.startsWith("file://")) { "https-required" }
                            copyBoundedUpdate(resolveLocalPath(assetUrl), destination, onProgress)
                        }
                        kotlinx.coroutines.currentCoroutineContext().ensureActive()
                        downloadedImages[destination] = OwnedUpdateImage(temp, fileKey(temp), fileKey(destination))
                        destination.toString().also { completedPath = it }
                    } catch (error: Throwable) {
                        MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(temp)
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

    actual suspend fun verifyDownloadedUpdate(path: String, expectedSha256: String?): Result<Unit> =
        withContext(Dispatchers.IO) {
            runCatching {
                when (val result = MacOsUpdateInstaller.verifyFileSha256(Path.of(path), expectedSha256)) {
                    is Sha256VerificationResult.Verified -> Unit
                    is Sha256VerificationResult.Refused -> error(result.message)
                }
            }
        }

    actual fun canInstallDownloadedUpdate(): Boolean = currentOs == DesktopUpdaterOs.MACOS

    actual fun openInstallPermissionSettings() = Unit

    actual fun installDownloadedUpdate(path: String): Result<Unit> = runBlocking {
        installVerifiedUpdate(path, expectedSha256 = null)
    }

    actual suspend fun installVerifiedUpdate(
        path: String,
        expectedSha256: String?,
        expectedVersion: String?,
        ensureCanCommitInstall: () -> Unit,
    ): Result<Unit> =
        withContext(Dispatchers.IO) {
            if (currentOs != DesktopUpdaterOs.MACOS) {
                return@withContext Result.failure(
                    IllegalStateException("In-app updates are only supported on macOS."),
                )
            }
            if (!UpdateInstallReservation.tryAcquire()) return@withContext Result.failure(IllegalStateException("install-busy"))
            var completed = false
            val context = kotlinx.coroutines.currentCoroutineContext()
            try {
                require(com.nuvio.app.core.storage.DesktopAccountDataLifecycle.canStartUpdate()) { "quit-in-progress" }
                ensureCanCommitInstall()
                require(UpdatePreferences.shared.awaitPersistence()) { "settings-save-failed" }
                val version = requireNotNull(expectedVersion?.let { NuvioRoidVersion.parse(it) }) { "advertised-version-missing" }
                context.ensureActive()
                val result = MacOsUpdateInstaller.installVerifiedArtifact(
                    stagedArtifact = Path.of(path), expectedSha256 = expectedSha256,
                    expectedVersion = version,
                    installedVersion = NuvioRoidVersion.fromForkIdentity(),
                    canCommitInstall = {
                        context.ensureActive()
                        ensureCanCommitInstall()
                        null
                    },
                )
                completed = result.isSuccess
                result
            } catch (error: Throwable) {
                Result.failure(error)
            } finally { if (!completed) UpdateInstallReservation.release() }

        }

    private fun resolveLocalPath(location: String): Path {
        val trimmed = location.trim()
        return when {
            trimmed.startsWith("file://", ignoreCase = true) -> Paths.get(URI(trimmed))
            trimmed.startsWith("~/") -> Path.of(System.getProperty("user.home"), trimmed.substring(2))
            else -> Path.of(trimmed)
        }.toAbsolutePath().normalize()
    }
}

private enum class DesktopUpdaterOs {
    WINDOWS,
    MACOS,
    LINUX,
    UNKNOWN;

    fun assetSelector(linuxInstallMethod: LinuxInstallMethod): AppUpdateAssetSelector {
        val archFragments = desktopArchitectureFragments()
        return when (this) {
            WINDOWS -> AppUpdateAssetSelector(
                fileExtensions = listOf(".msi", ".exe"),
                preferredNameFragments = archFragments + listOf("windows", "win"),
                fallbackNameFragments = listOf("universal", "all"),
            )
            MACOS -> AppUpdateAssetSelector(
                fileExtensions = listOf(".dmg"),
                preferredNameFragments = archFragments + listOf("macos", "mac", "darwin"),
                fallbackNameFragments = listOf("universal", "all"),
            )
            LINUX -> AppUpdateAssetSelector(
                fileExtensions = linuxUpdateFileExtensions(linuxInstallMethod),
                preferredNameFragments = archFragments + listOf("linux"),
                fallbackNameFragments = listOf("universal", "all"),
            )
            UNKNOWN -> AppUpdateAssetSelector(fileExtensions = emptyList())
        }
    }

    companion object {
        fun current(): DesktopUpdaterOs {
            val osName = System.getProperty("os.name").orEmpty().lowercase(Locale.ROOT)
            return when {
                osName.contains("win") -> WINDOWS
                osName.contains("mac") -> MACOS
                osName.contains("linux") -> LINUX
                else -> UNKNOWN
            }
        }
    }
}

private fun desktopArchitectureFragments(): List<String> {
    val arch = System.getProperty("os.arch").orEmpty().lowercase(Locale.ROOT)
    return when {
        arch == "aarch64" || arch == "arm64" -> listOf("arm64", "aarch64")
        arch == "x86" || arch == "i386" || arch == "i686" -> listOf("x86", "i386", "i686")
        arch.contains("64") -> listOf("x64", "x86_64", "amd64")
        else -> emptyList()
    }
}

internal fun windowsInstallerCommand(updateFile: File): List<String> {
    if (!updateFile.extension.equals("msi", ignoreCase = true)) {
        return listOf(updateFile.absolutePath)
    }

    return listOf("msiexec", "/i", updateFile.absolutePath)
}

internal enum class LinuxInstallMethod {
    APP_IMAGE,
    FLATPAK,
    RPM,
    DEB,
    UNKNOWN,
}

internal const val appImageEnvName = "APPIMAGE"
private const val flatpakIdEnvName = "FLATPAK_ID"
private const val flatpakInfoPath = "/.flatpak-info"
private const val jpackageAppPathProperty = "jpackage.app-path"
private const val javaExecutableName = "java"
private const val packageQueryTimeoutSeconds = 3L
private const val appImageExitWaitTicks = 100

internal fun linuxUpdateFileExtensions(method: LinuxInstallMethod): List<String> = when (method) {
    LinuxInstallMethod.APP_IMAGE -> listOf(".AppImage")
    LinuxInstallMethod.RPM -> listOf(".rpm")
    LinuxInstallMethod.DEB -> listOf(".deb")
    LinuxInstallMethod.FLATPAK -> emptyList()
    LinuxInstallMethod.UNKNOWN -> listOf(".deb", ".AppImage")
}

internal fun resolveLinuxInstallMethod(
    appImagePath: String?,
    appImageExists: Boolean,
    flatpakId: String?,
    flatpakInfoExists: Boolean,
    launcherPath: String?,
    isOwnedByRpm: (String) -> Boolean,
    isOwnedByDpkg: (String) -> Boolean,
): LinuxInstallMethod {
    if (!appImagePath.isNullOrBlank() && appImageExists) return LinuxInstallMethod.APP_IMAGE
    if (!flatpakId.isNullOrBlank() || flatpakInfoExists) return LinuxInstallMethod.FLATPAK

    val path = launcherPath?.takeIf { it.isNotBlank() } ?: return LinuxInstallMethod.UNKNOWN
    if (isOwnedByRpm(path)) return LinuxInstallMethod.RPM
    if (isOwnedByDpkg(path)) return LinuxInstallMethod.DEB
    return LinuxInstallMethod.UNKNOWN
}

private fun detectLinuxInstallMethod(): LinuxInstallMethod {
    val appImagePath = System.getenv(appImageEnvName)
    return resolveLinuxInstallMethod(
        appImagePath = appImagePath,
        appImageExists = !appImagePath.isNullOrBlank() && File(appImagePath).exists(),
        flatpakId = System.getenv(flatpakIdEnvName),
        flatpakInfoExists = File(flatpakInfoPath).exists(),
        launcherPath = linuxLauncherPath(),
        isOwnedByRpm = { path -> packageQuerySucceeds(listOf("rpm", "-qf", path)) },
        isOwnedByDpkg = { path -> packageQuerySucceeds(listOf("dpkg", "-S", path)) },
    )
}

private fun linuxLauncherPath(): String? = linuxLauncherPathFrom(
    jpackageAppPath = System.getProperty(jpackageAppPathProperty),
    processCommand = ProcessHandle.current().info().command().orElse(null),
)

internal fun linuxLauncherPathFrom(
    jpackageAppPath: String?,
    processCommand: String?,
): String? {
    jpackageAppPath?.takeIf { it.isNotBlank() }?.let { return it }

    return processCommand?.takeIf { it.isNotBlank() && File(it).name != javaExecutableName }
}

private fun packageQuerySucceeds(command: List<String>): Boolean = runCatching {
    val process = ProcessBuilder(command)
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .start()
    if (!process.waitFor(packageQueryTimeoutSeconds, TimeUnit.SECONDS)) {
        process.destroyForcibly()
        return@runCatching false
    }
    process.exitValue() == 0
}.getOrDefault(false)

internal fun linuxInstallerCommand(
    method: LinuxInstallMethod,
    updateFile: File,
    appImagePath: String?,
    currentPid: Long,
): List<String> {
    if (method == LinuxInstallMethod.APP_IMAGE && !appImagePath.isNullOrBlank()) {
        return listOf("sh", "-c", appImageReplaceScript(updateFile.absolutePath, appImagePath, currentPid))
    }

    return listOf("xdg-open", updateFile.absolutePath)
}

internal fun appImageReplaceScript(
    downloadedPath: String,
    appImagePath: String,
    currentPid: Long,
): String {
    val downloaded = singleQuote(downloadedPath)
    val target = singleQuote(appImagePath)
    return buildString {
        append("i=0; ")
        append("while [ \$i -lt $appImageExitWaitTicks ] && kill -0 $currentPid 2>/dev/null; do ")
        append("sleep 0.1; i=\$((i+1)); ")
        append("done; ")
        append("if cp -f -- $downloaded $target; then ")
        append("chmod +x -- $target; rm -f -- $downloaded; exec $target; ")
        append("else xdg-open $downloaded; fi")
    }
}

private fun singleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
