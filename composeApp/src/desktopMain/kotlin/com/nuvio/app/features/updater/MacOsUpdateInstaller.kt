package com.nuvio.app.features.updater

import com.nuvio.app.core.storage.DesktopStorage
import kotlinx.coroutines.runBlocking
import nuvio.composeapp.generated.resources.Res
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString
import org.w3c.dom.Element
import org.w3c.dom.Node
import java.awt.Desktop
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.file.FileVisitOption
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.EnumSet
import java.util.concurrent.TimeUnit
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.concurrent.thread
import kotlin.system.exitProcess

internal sealed interface Sha256VerificationResult {
    data class Verified(val actualSha256: String) : Sha256VerificationResult
    data class Refused(val message: String, val actualSha256: String? = null) : Sha256VerificationResult
}

internal data class SettingsBackupResult(
    val backupDir: Path,
    val backedUpFiles: List<String>,
)

internal data class MacOsInstallCommands(
    val attachDmg: (dmgPath: Path, mountDir: Path) -> Result<Unit>,
    val detachDmg: (mountDir: Path) -> Unit,
    val copyApp: (sourceApp: Path, destinationApp: Path) -> Result<Unit>,
    val clearQuarantine: (appPath: Path) -> Result<Unit>,
    val moveToTrash: (target: Path) -> Boolean,
    val launchRelaunchHelper: (installedApp: Path, stageDir: Path, currentPid: Long) -> Result<Unit>,
    val scheduleExit: (beforeExit: () -> Unit) -> Unit,
    val swapApps: (Path, Path) -> Unit = MacOsUpdateInstaller::exchangeApps,
    val inspectSignature: (Path) -> Result<BundleSignature> = MacOsUpdateInstaller::inspectCodeSignature,
    val moveApp: (Path, Path) -> Unit = { source, target -> Files.move(source, target, StandardCopyOption.ATOMIC_MOVE); Unit },
    val isWritable: (Path) -> Boolean = Files::isWritable,
    val isOnDiskImage: (Path) -> Boolean = MacOsUpdateInstaller::isOnMountedDiskImage,
    val log: (String) -> Unit = { text -> co.touchlab.kermit.Logger.withTag("Updater").w { text } },
)

internal data class BundleSignature(val kind: String, val team: String? = null, val requirement: String? = null, val identifier: String? = null)

internal data class MacOsRelaunchCommands(
    val open: List<String> = listOf("/usr/bin/open", "-n"),
    val trash: List<String>? = null,
    val notify: List<String>? = null,
    val swap: List<String> = listOf(
        "/usr/bin/osascript", "-l", "JavaScript", "-e",
        """function run(argv) {
            ObjC.import("Foundation");
            ObjC.bindFunction("renamex_np", ["int", ["char *", "char *", "unsigned int"]]);
            if ($.renamex_np(argv[0], argv[1], 2) != 0) throw new Error("App exchange failed");
        }""".trimIndent(),
    ),
)

internal data class ParsedAppBundleMetadata(
    val bundleIdentifier: String?,
    val executableName: String?,
    val nuvioRoidVersion: String?,
    val bundleShortVersion: String?,
    val bundleVersion: String?,
)

internal object MacOsUpdateInstaller {
    const val EXPECTED_BUNDLE_IDENTIFIER = "io.github.mischiefmerged.nuvioroid"
    private val hexSha256Pattern = Regex("^[0-9a-fA-F]{64}$")
    private const val COMMAND_TIMEOUT_SECONDS = 120L
    private val installRunning = java.util.concurrent.atomic.AtomicBoolean(false)

    fun tempUpdatesDir(): Path =
        Path.of(System.getProperty("java.io.tmpdir"), "nuvioroid-updates").also { dir ->
            ensurePrivateDirectory(dir)
        }

    /**
     * Deletes [path] (and its descendants if it is a real directory) without ever following
     * symbolic links at [path] or anywhere inside it.
     */
    fun deletePathWithoutFollowingSymlinks(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(path)
            return
        }
        Files.walkFileTree(
            path,
            EnumSet.noneOf(FileVisitOption::class.java),
            Int.MAX_VALUE,
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
                    if (Files.isSymbolicLink(file)) {
                        Files.deleteIfExists(file)
                        return FileVisitResult.CONTINUE
                    }
                    throw exc
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            },
        )
    }

    fun verifyFileSha256(file: Path, expectedSha256: String?): Sha256VerificationResult {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            return Sha256VerificationResult.Refused(message(Res.string.updates_image_missing))
        }
        if (Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)) {
            return Sha256VerificationResult.Refused(
                message(Res.string.updates_image_required),
            )
        }
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            return Sha256VerificationResult.Refused(message(Res.string.updates_image_not_regular))
        }
        val expected = validateExpectedSha256(expectedSha256)
            ?: run {
                val message = if (expectedSha256.isNullOrBlank()) {
                    message(Res.string.updates_checksum_missing)
                } else {
                    message(Res.string.updates_checksum_invalid)
                }
                return Sha256VerificationResult.Refused(message)
            }
        val actual = runCatching { computeSha256Hex(file) }.getOrElse { error ->
            return Sha256VerificationResult.Refused(
                message(Res.string.updates_checksum_unreadable),
            )
        }
        if (actual != expected) {
            return Sha256VerificationResult.Refused(
                message = message(Res.string.updates_checksum_mismatch),
                actualSha256 = actual,
            )
        }
        return Sha256VerificationResult.Verified(actual)
    }

    fun computeSha256Hex(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        Files.newInputStream(file).use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun copyAndVerifyFileSha256(
        source: Path,
        destination: Path,
        expectedSha256: String?,
    ): Sha256VerificationResult {
        if (!Files.exists(source, LinkOption.NOFOLLOW_LINKS)) {
            return Sha256VerificationResult.Refused(message(Res.string.updates_image_missing))
        }
        if (Files.isDirectory(source, LinkOption.NOFOLLOW_LINKS)) {
            return Sha256VerificationResult.Refused(
                message(Res.string.updates_image_required),
            )
        }
        if (Files.isSymbolicLink(source) || !Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) {
            return Sha256VerificationResult.Refused(message(Res.string.updates_image_not_regular))
        }
        val expected = validateExpectedSha256(expectedSha256)
            ?: run {
                val message = if (expectedSha256.isNullOrBlank()) {
                    message(Res.string.updates_checksum_missing)
                } else {
                    message(Res.string.updates_checksum_invalid)
                }
                return Sha256VerificationResult.Refused(message)
            }

        val sourceSize = Files.size(source)
        if (sourceSize !in 1..MAX_UPDATE_BYTES) throw UpdateImageChangedException(message(Res.string.updates_image_size_changed))
        val actual = runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(64 * 1024)
            createPrivateRegularFile(destination)
            var count = 0L
            Files.newInputStream(source).use { input ->
                Files.newOutputStream(destination).use { output ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        require(read.toLong() <= MAX_UPDATE_BYTES - count) { "download-too-large" }
                        count += read
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                }
            }
            if (count != sourceSize || Files.size(source) != sourceSize) {
                throw UpdateImageChangedException(message(Res.string.updates_image_size_changed))
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrElse { error ->
            runCatching { deletePathWithoutFollowingSymlinks(destination) }
            if (error is UpdateImageChangedException) throw error
            return Sha256VerificationResult.Refused(
                message(Res.string.updates_checksum_unreadable),
            )
        }

        if (actual != expected) {
            runCatching { deletePathWithoutFollowingSymlinks(destination) }
            return Sha256VerificationResult.Refused(
                message = message(Res.string.updates_checksum_mismatch),
                actualSha256 = actual,
            )
        }
        return Sha256VerificationResult.Verified(actual)
    }

    private fun validateExpectedSha256(expectedSha256: String?): String? {
        val normalized = expectedSha256?.trim()?.lowercase().orEmpty()
        if (normalized.isEmpty() || !hexSha256Pattern.matches(normalized)) return null
        return normalized
    }

    /**
     * Copies settings files from [appSupportDir] into a timestamped folder inside [backupRootDir].
     * Never writes to, deletes, or alters any file in [appSupportDir].
     */
    fun backUpSettingsFiles(
        appSupportDir: Path = DesktopStorage.rootDir,
        backupRootDir: Path = DesktopStorage.cacheDir.resolve("update-settings-backups"),
        timestampMs: Long = System.currentTimeMillis(),
    ): Result<SettingsBackupResult> = runCatching {
        val sourceRoot = appSupportDir.toAbsolutePath().normalize()
        require(!backupRootDir.toAbsolutePath().normalize().startsWith(sourceRoot)) { "backup-location-invalid" }
        ensurePrivateDirectory(backupRootDir)
        val preferred = backupRootDir.resolve("backup-$timestampMs")
        val targetDir = if (!Files.exists(preferred, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectory(preferred, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } else createPrivateTempDirectory(backupRootDir, "backup-$timestampMs-")
        require(!Files.isSymbolicLink(appSupportDir)) { "settings-root-is-linked" }
        if (!Files.isDirectory(appSupportDir, LinkOption.NOFOLLOW_LINKS)) {
            return@runCatching SettingsBackupResult(targetDir, emptyList())
        }
        val backedUp = mutableListOf<String>()
        Files.walkFileTree(appSupportDir, object : SimpleFileVisitor<Path>() {
            override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
                if (dir != appSupportDir && dir.fileName.toString() in setOf("downloads", "moves", "cache", "Caches")) FileVisitResult.SKIP_SUBTREE
                else FileVisitResult.CONTINUE
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                if (attrs.isRegularFile && file.fileName.toString().let { it.endsWith(".properties") || it.endsWith(".properties.bak") }) {
                    val relative = appSupportDir.relativize(file)
                    val destination = targetDir.resolve(relative)
                    Files.createDirectories(destination.parent)
                    Files.copy(file, destination)
                    Files.setPosixFilePermissions(destination, PosixFilePermissions.fromString("rw-------"))
                    backedUp += relative.toString()
                }
                return FileVisitResult.CONTINUE
            }
        })
        SettingsBackupResult(backupDir = targetDir, backedUpFiles = backedUp.sorted())
    }

    fun resolveRunningAppBundle(
        jpackageAppPath: String? = System.getProperty("jpackage.app-path"),
        processCommand: String? = ProcessHandle.current().info().command().orElse(null),
    ): Path? {
        val executable = jpackageAppPath?.trim()?.takeIf { it.isNotEmpty() }
            ?: processCommand?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val exePath = runCatching { Path.of(executable).toAbsolutePath().normalize() }.getOrNull() ?: return null
        // Walk up from Contents/MacOS/<binary> to *.app
        var cursor: Path? = exePath.parent
        while (cursor != null) {
            val name = cursor.fileName?.toString().orEmpty()
            if (name.endsWith(".app", ignoreCase = true) && Files.isDirectory(cursor.resolve("Contents"))) {
                return cursor
            }
            cursor = cursor.parent
        }
        return null
    }

    fun installVerifiedArtifact(
        stagedArtifact: Path,
        expectedSha256: String?,
        runningAppBundle: Path? = resolveRunningAppBundle(),
        appSupportDir: Path = DesktopStorage.rootDir,
        backupRootDir: Path = DesktopStorage.cacheDir.resolve("update-settings-backups"),
        tempRoot: Path = tempUpdatesDir(),
        currentPid: Long = ProcessHandle.current().pid(),
        timestampMs: Long = System.currentTimeMillis(),
        expectedVersion: NuvioRoidVersion? = null,
        installedVersion: NuvioRoidVersion? = null,
        canCommitInstall: () -> InstallBlockReason? = { null },
        commands: MacOsInstallCommands = defaultCommands(),
        beforeExit: () -> Unit = {},
    ): Result<Unit> {
        if (!installRunning.compareAndSet(false, true)) return Result.failure(IllegalStateException(message(Res.string.updates_install_failed_unchanged)))
        return try { installArtifact(stagedArtifact, expectedSha256, runningAppBundle, appSupportDir, backupRootDir, tempRoot, currentPid, timestampMs, expectedVersion, installedVersion, canCommitInstall, commands, beforeExit) }
        finally { installRunning.set(false) }
    }

    private fun installArtifact(
        stagedArtifact: Path, expectedSha256: String?, runningAppBundle: Path?, appSupportDir: Path, backupRootDir: Path,
        tempRoot: Path, currentPid: Long, timestampMs: Long, expectedVersion: NuvioRoidVersion?, installedVersion: NuvioRoidVersion?,
        canCommitInstall: () -> InstallBlockReason?, commands: MacOsInstallCommands, beforeExit: () -> Unit,
    ): Result<Unit> = runCatching {
        if (!Files.exists(stagedArtifact, LinkOption.NOFOLLOW_LINKS)) {
            throw UpdateImageMissingException(message(Res.string.updates_image_missing))
        }
        val targetApp = runningAppBundle
            ?: error(
                "Automatic updates only work from an installed NuvioRoid.app bundle. " +
                    "Open the downloaded file to update manually.",
            )
        val targetParent = targetApp.parent
            ?: error("Could not find the folder containing NuvioRoid.app.")
        require(!Files.isSymbolicLink(targetApp) && isValidAppBundle(targetApp)) { "installed-bundle-invalid" }
        val normalizedTarget = targetApp.toRealPath()
        if (normalizedTarget.toString().contains("/AppTranslocation/")) {
            throw UpdateInstallException(message(Res.string.updates_install_translocated))
        }
        val runningSignature = commands.inspectSignature(normalizedTarget).getOrThrow()
        val runningVersion = installedVersion ?: readPayloadVersion(normalizedTarget)
        require(runningVersion != null && runningVersion.build > 0) { "installed-version-missing" }
        requireInstalledVolume(normalizedTarget, commands.isOnDiskImage)
        if (!commands.isWritable(targetParent)) {
            throw UpdateInstallException(runBlocking { getString(Res.string.updates_install_folder_not_writable, targetParent.toString()) } + " " + message(Res.string.updates_install_failed_unchanged))
        }

        ensurePrivateDirectory(tempRoot)
        val stageDir = createPrivateTempDirectory(tempRoot, "stage-")
        var stagingParentInApps: Path? = null
        var backupParentInApps: Path? = null
        var keepStageDirForRelaunchHelper = false
        var exchangeAttempted = false
        var mountDetached = true
        var pendingMount: Path? = null
        fun detachMount(mount: Path): Boolean = runCatching { commands.detachDmg(mount) }
            .onFailure { runCatching { commands.log("Could not eject update image at $mount; eject this mount point when it is no longer busy.") } }
            .isSuccess

        try {
            val verifiedDmg = stageDir.resolve("verified.dmg")
            when (val verification = copyAndVerifyFileSha256(stagedArtifact, verifiedDmg, expectedSha256)) {
                is Sha256VerificationResult.Verified -> Unit
                is Sha256VerificationResult.Refused -> throw UpdateDownloadRequiredException(verification.message + " " + message(Res.string.updates_download_again_unchanged))
            }

            val stagedApp = stageDir.resolve(targetApp.fileName.toString())
            val expectedBundleFiles: Map<String, String>
            val mountDir = createPrivateTempDirectory(stageDir, "mount-")
            mountDetached = false
            pendingMount = mountDir
            Files.createFile(stageDir.resolve("mount-active"))
            try {
                commands.attachDmg(verifiedDmg, mountDir).getOrThrow()
                if (computeSha256Hex(verifiedDmg) != validateExpectedSha256(expectedSha256)) {
                    throw UpdateDownloadRequiredException(message(Res.string.updates_staged_bytes_changed))
                }
                val appInsideDmg = findAppBundleInDirectory(mountDir)
                    ?: error("The downloaded disk image didn't contain a valid NuvioRoid app bundle.")
                expectedBundleFiles = snapshotBundleFiles(appInsideDmg)
                commands.copyApp(appInsideDmg, stagedApp).getOrThrow()
            } finally {
                mountDetached = detachMount(mountDir)
                if (mountDetached) {
                    Files.deleteIfExists(stageDir.resolve("mount-active"))
                    deletePathWithoutFollowingSymlinks(mountDir)
                    pendingMount = null
                }
            }

            if (!isValidAppBundle(stagedApp)) {
                error("The new app bundle is incomplete or invalid and wasn't installed.")
            }
            if (snapshotBundleFiles(stagedApp) != expectedBundleFiles) {
                throw UpdateDownloadRequiredException(message(Res.string.updates_staged_bytes_changed))
            }
            validatePayloadVersion(
                appPath = stagedApp,
                expectedVersion = expectedVersion,
                installedVersion = runningVersion,
            ).getOrThrow()

            require(commands.inspectSignature(stagedApp).getOrThrow() == runningSignature) { "signature-mismatch" }
            commands.clearQuarantine(stagedApp).getOrThrow()

            // Stage onto the target directory's filesystem before moving the existing app aside,
            // so a disk-full or I/O failure during copy never leaves the installed app missing.
            val localStagingParent = createPrivateTempDirectory(targetParent, ".nuvioroid-stage-")
            stagingParentInApps = localStagingParent
            val stagedInTargetParent = localStagingParent.resolve(normalizedTarget.fileName)
            commands.copyApp(stagedApp, stagedInTargetParent).getOrThrow()
            if (!isValidAppBundle(stagedInTargetParent)) {
                error("The new app bundle couldn't be copied completely, so the update stopped.")
            }
            validatePayloadVersion(
                appPath = stagedInTargetParent,
                expectedVersion = expectedVersion,
                installedVersion = runningVersion,
            ).getOrThrow()
            require(commands.inspectSignature(stagedInTargetParent).getOrThrow() == runningSignature) { "signature-mismatch" }
            commands.clearQuarantine(stagedInTargetParent).getOrThrow()

            // Back up settings before modifying the installed app bundle.
            backUpSettingsFiles(
                appSupportDir = appSupportDir,
                backupRootDir = backupRootDir,
                timestampMs = timestampMs,
            ).getOrThrow()

            if (snapshotBundleFiles(stagedInTargetParent) != expectedBundleFiles) {
                throw UpdateDownloadRequiredException(message(Res.string.updates_staged_bytes_changed))
            }
            // Final activity-gate check immediately before swapping the installed bundle.
            canCommitInstall()?.let { blockReason ->
                throw InstallDeferredException(blockReason)
            }

            val localBackupParent = createPrivateTempDirectory(targetParent, ".nuvioroid-backup-")
            backupParentInApps = localBackupParent
            val backupApp = localBackupParent.resolve(normalizedTarget.fileName)

            // The original stays here until reopening succeeds, so it is also the recovery app.
            val recoveryApp = backupApp
            val oldSnapshot = snapshotBundleFiles(normalizedTarget)
            var oldMoved = false
            try {
                canCommitInstall()?.let { throw InstallDeferredException(it) }
                exchangeAttempted = true
                commands.swapApps(normalizedTarget, stagedInTargetParent)
                oldMoved = true
                commands.moveApp(stagedInTargetParent, backupApp)
                require(isValidAppBundle(normalizedTarget) && snapshotBundleFiles(normalizedTarget) == expectedBundleFiles) { "installed-bundle-invalid" }
                Files.writeString(stageDir.resolve("recovery-location"), recoveryApp.toAbsolutePath().normalize().toString(), java.nio.file.StandardOpenOption.CREATE_NEW, java.nio.file.StandardOpenOption.WRITE)
                commands.launchRelaunchHelper(normalizedTarget, stageDir, currentPid).getOrThrow()
                // The helper will never launch on failure, even if the user quits later.
                Files.createFile(stageDir.resolve("ready"))
                commands.scheduleExit(beforeExit)
                keepStageDirForRelaunchHelper = true
                // The helper owns this copy until reopening succeeds or it restores the old app.
                backupParentInApps = null
            } catch (error: Throwable) {
                UpdateInstallReservation.blockExit()
                runCatching { Files.deleteIfExists(stageDir.resolve("ready")) }
                if (oldMoved) {
                    val restore = when {
                        Files.exists(backupApp, LinkOption.NOFOLLOW_LINKS) -> backupApp
                        Files.exists(stagedInTargetParent, LinkOption.NOFOLLOW_LINKS) -> stagedInTargetParent
                        else -> recoveryApp
                    }
                    var originalAtTarget = false
                    try {
                        commands.swapApps(normalizedTarget, restore)
                        originalAtTarget = true
                        require(snapshotBundleFiles(normalizedTarget) == oldSnapshot) { "restore-verification-failed" }
                    } catch (restoreError: Throwable) {
                        // These folders can contain the original bundle. Preserve both without cleanup.
                        stagingParentInApps = null
                        backupParentInApps = null
                        val preserved = listOf(normalizedTarget, stagedInTargetParent, backupApp).firstOrNull {
                            runCatching { snapshotBundleFiles(it) == oldSnapshot }.getOrDefault(false)
                        } ?: if (originalAtTarget) normalizedTarget else restore
                        throw UpdateRecoveryRequiredException(
                            runBlocking { getString(Res.string.updates_install_recovery_needed, preserved.toString()) }, error,
                        ).apply { addSuppressed(restoreError) }
                    }
                }
                throw error
            }
            runCatching { Files.deleteIfExists(localBackupParent) }
            Unit

        } finally {
            // A wrapper may still hold the original bundle after a failed native operation.
            // Trash its contents or retain them; only an empty wrapper may be unlinked.
            if (!exchangeAttempted) {
                stagingParentInApps?.let { runCatching { deletePathWithoutFollowingSymlinks(it) } }
                stagingParentInApps = null
            }
            listOfNotNull(stagingParentInApps, backupParentInApps).forEach { wrapper ->
                runCatching { Files.list(wrapper).use { entries -> entries.forEach { commands.moveToTrash(it) } } }
                runCatching { Files.deleteIfExists(wrapper) }
            }
            pendingMount?.let { mount ->
                mountDetached = detachMount(mount)
                if (mountDetached) {
                    runCatching { Files.deleteIfExists(stageDir.resolve("mount-active")) }
                    runCatching { deletePathWithoutFollowingSymlinks(mount) }
                }
            }
            if (!keepStageDirForRelaunchHelper && mountDetached) {
                runCatching { deletePathWithoutFollowingSymlinks(stageDir) }
            }
        }
    }.recoverCatching { error ->
        if (error is InstallDeferredException || error is UpdateInstallException) throw error
        throw IllegalStateException(message(Res.string.updates_install_failed_unchanged), error)
    }

    internal fun findAppBundleInDirectory(
        directory: Path,
        expectedBundleId: String = EXPECTED_BUNDLE_IDENTIFIER,
    ): Path? {
        if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) return null
        val apps = Files.list(directory).use { stream ->
            stream.filter { entry ->
                !Files.isSymbolicLink(entry) &&
                    Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) &&
                    entry.fileName.toString().endsWith(".app", ignoreCase = true) &&
                    isValidAppBundle(entry, expectedBundleId)
            }.toList()
        }
        return apps.firstOrNull { it.fileName.toString().equals("NuvioRoid.app", ignoreCase = true) }
            ?: apps.firstOrNull()
    }

    internal fun isValidAppBundle(
        appPath: Path,
        expectedBundleId: String = EXPECTED_BUNDLE_IDENTIFIER,
    ): Boolean {
        if (Files.isSymbolicLink(appPath) || !Files.isDirectory(appPath, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        val contentsDir = appPath.resolve("Contents")
        val macOsDir = contentsDir.resolve("MacOS")
        val plistPath = contentsDir.resolve("Info.plist")
        if (Files.isSymbolicLink(contentsDir) || !Files.isDirectory(contentsDir, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        if (Files.isSymbolicLink(macOsDir) || !Files.isDirectory(macOsDir, LinkOption.NOFOLLOW_LINKS)) {
            return false
        }
        if (hasEscapingSymlinks(appPath)) {
            return false
        }
        val metadata = parseInfoPlist(plistPath) ?: return false
        if (metadata.bundleIdentifier != expectedBundleId) {
            return false
        }
        val executableName = metadata.executableName?.trim().orEmpty()
        if (
            executableName.isEmpty() ||
            executableName == "." ||
            executableName == ".." ||
            '/' in executableName ||
            '\\' in executableName
        ) {
            return false
        }
        val executablePath = macOsDir.resolve(executableName)
        return !Files.isSymbolicLink(executablePath) &&
            Files.isRegularFile(executablePath, LinkOption.NOFOLLOW_LINKS) &&
            runCatching { Files.size(executablePath) > 0L }.getOrDefault(false) &&
            Files.isExecutable(executablePath)
    }

    internal fun validatePayloadVersion(
        appPath: Path,
        expectedVersion: NuvioRoidVersion?,
        installedVersion: NuvioRoidVersion?,
    ): Result<Unit> = runCatching {
        val versions = readPayloadVersions(appPath)
        if (versions.isEmpty()) {
            throw UpdateDownloadRequiredException(message(Res.string.updates_payload_build_missing))
        }
        val payloadVersion = versions.first()
        if (versions.any { it.compareTo(payloadVersion) != 0 }) {
            throw UpdateDownloadRequiredException(message(Res.string.updates_payload_versions_disagree))
        }
        if (installedVersion != null && payloadVersion <= installedVersion) {
            throw UpdateDownloadRequiredException(message(Res.string.updates_payload_not_newer))
        }
        if (expectedVersion != null) {
            val matchesExpected = payloadVersion.compareTo(expectedVersion) == 0
            if (!matchesExpected) {
                throw UpdateDownloadRequiredException(message(Res.string.updates_payload_version_mismatch))
            }
        }
    }

    private fun readPayloadVersion(appPath: Path): NuvioRoidVersion? {
        val versions = readPayloadVersions(appPath)
        return versions.firstOrNull()?.takeIf { first -> versions.all { it.compareTo(first) == 0 } }
    }

    private fun readPayloadVersions(appPath: Path): List<NuvioRoidVersion> {
        val metadata = parseInfoPlist(appPath.resolve("Contents/Info.plist")) ?: return emptyList()
        // Release packages already carry the encoded version; no second custom version is needed.
        val packageVersion = NuvioRoidVersion.parse(metadata.bundleShortVersion)
        val buildVersion = NuvioRoidVersion.parse(metadata.bundleVersion)
        val customVersion = NuvioRoidVersion.parse(metadata.nuvioRoidVersion)
        return listOfNotNull(packageVersion, buildVersion, customVersion).filter { it.build > 0 }
    }

    private interface FileExchange : com.sun.jna.Library {
        fun renamex_np(first: String, second: String, flags: Int): Int
    }
    private val exchange by lazy { com.sun.jna.Native.load("c", FileExchange::class.java) }
    internal fun exchangeApps(first: Path, second: Path) {
        require(exchange.renamex_np(first.toString(), second.toString(), 2) == 0) { "app-exchange-failed" }
    }

    internal fun inspectCodeSignature(app: Path): Result<BundleSignature> = runCatching {
        val display = commandOutput(listOf("/usr/bin/codesign", "-d", "--verbose=4", app.toString()))
        if (display.first != 0) {
            require(display.second.contains("not signed at all") && !Files.exists(app.resolve("Contents/_CodeSignature"), LinkOption.NOFOLLOW_LINKS)) { "signature-invalid" }
            return@runCatching BundleSignature("unsigned")
        }
        require(commandOutput(listOf("/usr/bin/codesign", "--verify", "--deep", "--strict", app.toString())).first == 0) { "signature-invalid" }
        val identifier = display.second.lineSequence().firstOrNull { it.startsWith("Identifier=") }?.substringAfter('=')
        require(!identifier.isNullOrBlank()) { "signature-invalid" }
        if (display.second.lineSequence().any { it == "Signature=adhoc" }) return@runCatching BundleSignature("adhoc", identifier = identifier)
        val team = display.second.lineSequence().firstOrNull { it.startsWith("TeamIdentifier=") }?.substringAfter('=')
        require(!team.isNullOrBlank() && team != "not set") { "signature-invalid" }
        val requirement = commandOutput(listOf("/usr/bin/codesign", "-d", "-r-", app.toString()))
        require(requirement.first == 0) { "signature-invalid" }
        val designated = requirement.second.lineSequence().firstOrNull { it.startsWith("designated =>") }
        require(!designated.isNullOrBlank()) { "signature-invalid" }
        BundleSignature("signed", team, designated, identifier)
    }

    private fun message(resource: org.jetbrains.compose.resources.StringResource): String = runBlocking { getString(resource) }

    /** Records names, link destinations, executable flags and file bytes without traversing links. */
    private fun snapshotBundleFiles(root: Path): Map<String, String> = Files.walk(root).use { entries ->
        var count = 0
        var bytes = 0L
        entries.iterator().asSequence().associate { entry ->
            require(++count <= 100_000) { "bundle-too-large" }
            val relative = root.relativize(entry).toString()
            val value = when {
                Files.isSymbolicLink(entry) -> "link:${Files.readSymbolicLink(entry)}"
                Files.isDirectory(entry, LinkOption.NOFOLLOW_LINKS) -> "directory"
                Files.isRegularFile(entry, LinkOption.NOFOLLOW_LINKS) -> {
                    val size = Files.size(entry)
                    require(size <= 2 * MAX_UPDATE_BYTES - bytes) { "bundle-too-large" }
                    bytes += size
                    "file:${Files.isExecutable(entry)}:${computeSha256Hex(entry)}"
                }
                else -> error("bundle-file-invalid")
            }
            relative to value
        }
    }

    internal fun parseInfoPlist(plistPath: Path): ParsedAppBundleMetadata? {
        if (Files.isSymbolicLink(plistPath) || !Files.isRegularFile(plistPath, LinkOption.NOFOLLOW_LINKS)) {
            return null
        }
        if (Files.size(plistPath) > 1024 * 1024) return null
        val rawBytes = runCatching { Files.readAllBytes(plistPath) }.getOrNull() ?: return null
        if (rawBytes.isEmpty()) return null
        val xmlBytes = if (isBinaryPlist(rawBytes)) {
            convertBinaryPlistToXml(plistPath) ?: return null
        } else {
            rawBytes
        }
        return runCatching {
            val factory = DocumentBuilderFactory.newInstance().apply {
                setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
                setFeature("http://xml.org/sax/features/external-general-entities", false)
                setFeature("http://xml.org/sax/features/external-parameter-entities", false)
                setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
                isXIncludeAware = false
                isExpandEntityReferences = false
            }
            val doc = factory.newDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
            val plistRoot = doc.documentElement ?: return@runCatching null
            if (plistRoot.tagName != "plist") return@runCatching null
            val dictElement = firstChildElement(plistRoot, "dict") ?: return@runCatching null
            val entries = readPlistDictStrings(dictElement)
            ParsedAppBundleMetadata(
                bundleIdentifier = entries["CFBundleIdentifier"],
                executableName = entries["CFBundleExecutable"],
                nuvioRoidVersion = entries["NuvioRoidVersion"],
                bundleShortVersion = entries["CFBundleShortVersionString"],
                bundleVersion = entries["CFBundleVersion"],
            )
        }.getOrNull()
    }

    private fun isBinaryPlist(bytes: ByteArray): Boolean =
        bytes.size >= 6 &&
            bytes[0] == 'b'.code.toByte() &&
            bytes[1] == 'p'.code.toByte() &&
            bytes[2] == 'l'.code.toByte() &&
            bytes[3] == 'i'.code.toByte() &&
            bytes[4] == 's'.code.toByte() &&
            bytes[5] == 't'.code.toByte()

    private fun convertBinaryPlistToXml(plistPath: Path): ByteArray? = runCatching {
        commandOutput(listOf("plutil", "-convert", "xml1", "-o", "-", plistPath.toString()))
            .takeIf { it.first == 0 }?.second?.toByteArray(Charsets.UTF_8)
    }.getOrNull()

    private fun firstChildElement(parent: Element, tagName: String): Element? {
        var child = parent.firstChild
        while (child != null) {
            if (child.nodeType == Node.ELEMENT_NODE && (child as Element).tagName == tagName) {
                return child
            }
            child = child.nextSibling
        }
        return null
    }

    private fun readPlistDictStrings(dict: Element): Map<String, String> {
        val map = linkedMapOf<String, String>()
        var currentKey: String? = null
        var node = dict.firstChild
        while (node != null) {
            if (node.nodeType == Node.ELEMENT_NODE) {
                val elem = node as Element
                if (elem.tagName == "key") {
                    currentKey = elem.textContent?.trim()
                } else {
                    if (currentKey != null && elem.tagName == "string") {
                        map[currentKey] = elem.textContent?.trim().orEmpty()
                    }
                    currentKey = null
                }
            }
            node = node.nextSibling
        }
        return map
    }

    /**
     * Returns true if any symlink inside [bundleRoot] is absolute or resolves outside [bundleRoot].
     */
    internal fun hasEscapingSymlinks(bundleRoot: Path): Boolean {
        val normalizedRoot = bundleRoot.toAbsolutePath().normalize()
        val realRoot = runCatching { normalizedRoot.toRealPath() }.getOrNull() ?: return true
        if (Files.isSymbolicLink(normalizedRoot)) return true
        return runCatching {
            var escaping = false
            Files.walkFileTree(normalizedRoot, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isSymbolicLink) {
                        val realTarget = resolveBundleLink(realRoot, normalizedRoot.relativize(file))
                        if (realTarget == null || !realTarget.startsWith(realRoot)) {
                            escaping = true
                            return FileVisitResult.TERMINATE
                        }
                    }
                    return FileVisitResult.CONTINUE
                }
            })
            escaping
        }.getOrDefault(true)
    }

    /** Resolve each component before applying parent segments, with a shared bound for all links. */
    private fun resolveBundleLink(root: Path, relative: Path): Path? = runCatching {
        val remaining = java.util.ArrayDeque<Path>()
        relative.forEach { remaining.addLast(it) }
        var current = root
        var depth = 0
        while (remaining.isNotEmpty()) {
            val part = remaining.removeFirst()
            when (part.toString()) {
                "", "." -> Unit
                ".." -> current = current.parent ?: error("bundle-link-invalid")
                else -> {
                    val next = current.resolve(part)
                    val attrs = Files.readAttributes(next, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                    if (attrs.isSymbolicLink) {
                        require(++depth <= 40) { "bundle-link-depth" }
                        val target = Files.readSymbolicLink(next)
                        require(!target.isAbsolute) { "bundle-link-absolute" }
                        require(next.parent.resolve(target).normalize().startsWith(root)) { "bundle-link-invalid" }
                        target.toList().asReversed().forEach { remaining.addFirst(it) }
                    } else {
                        require(remaining.isEmpty() || attrs.isDirectory) { "bundle-link-invalid" }
                        current = next
                    }
                }
            }
            require(current.startsWith(root)) { "bundle-link-invalid" }
        }
        root.resolve(relative).toRealPath().also {
            require(it == current.toRealPath()) { "bundle-link-invalid" }
        }
    }.getOrNull()

    internal fun requireInstalledVolume(app: Path, isOnDiskImage: (Path) -> Boolean = ::isOnMountedDiskImage) {
        if (isOnDiskImage(app)) {
            throw UpdateInstallException(message(Res.string.updates_install_from_image) + " " + message(Res.string.updates_install_failed_unchanged))
        }
    }

    internal fun isOnMountedDiskImage(app: Path): Boolean {
        val result = commandOutput(listOf("/usr/bin/hdiutil", "info", "-plist"))
        require(result.first == 0) { "volume-information-unavailable" }
        val realApp = app.toRealPath()
        val volume = Files.getFileStore(realApp)
        return readCommandPlist(result.second).mapNotNull { it["mount-point"] }.any { point ->
            runCatching {
                val mount = Path.of(point).toRealPath()
                realApp.startsWith(mount) && Files.getFileStore(mount) == volume
            }.getOrDefault(false)
        }
    }

    internal fun buildRelaunchScript(
        installedApp: Path,
        stageDir: Path,
        currentPid: Long,
        recoveryApp: Path? = null,
        commands: MacOsRelaunchCommands = MacOsRelaunchCommands(),
    ): String {
        val appQuoted = singleQuote(installedApp.toAbsolutePath().normalize().toString())
        val stageQuoted = singleQuote(stageDir.toAbsolutePath().normalize().toString())
        val stageIdentity = runCatching {
            require(Files.isDirectory(stageDir, LinkOption.NOFOLLOW_LINKS))
            val attributes = Files.readAttributes(stageDir, "unix:dev,ino", LinkOption.NOFOLLOW_LINKS)
            "${attributes["dev"]}:${attributes["ino"]}"
        }.getOrNull()
        val openPrefix = commandPrefix(commands.open)
        fun notice(textMessage: String): String {
            if (commands.notify != null) return "${commandPrefix(commands.notify)} ${singleQuote(textMessage)} >/dev/null 2>&1 || true; "
            fun appleString(value: String) = "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r") + "\""
            val alert = "display alert ${appleString(message(Res.string.updates_update_stopped_title))} message ${appleString(textMessage)}"
            return "(/usr/bin/osascript -e ${singleQuote(alert)} >/dev/null 2>&1 || true) & "
        }
        fun trashRecovery(app: Path): String =
            "if ${commandPrefix(commands.trash ?: defaultTrashCommand)} ${singleQuote(app.toString())} >/dev/null 2>&1; then " +
                "rmdir -- ${singleQuote(app.parent.toString())} >/dev/null 2>&1 || true; else " +
                notice(runBlocking { getString(Res.string.updates_trash_copy_kept, app.toString()) }) + "fi; "
        return buildString {
            append("while kill -0 $currentPid 2>/dev/null; do sleep 0.1; done; ")
            append("[ -f $stageQuoted/ready ] || exit 0; ")
            append("if $openPrefix $appQuoted; then :; ")
            recoveryApp?.let {
                append(trashRecovery(it))
            }
            append("else ")
            if (recoveryApp != null) {
                val recoveryQuoted = singleQuote(recoveryApp.toAbsolutePath().normalize().toString())
                append("if ${commandPrefix(commands.swap)} $appQuoted $recoveryQuoted; then ")
                append("$openPrefix $appQuoted >/dev/null 2>&1 || true; ")
                append(notice(message(Res.string.updates_install_failed_unchanged)))
                append(trashRecovery(recoveryApp))
                append("else ")
                append(notice(runBlocking { getString(Res.string.updates_recovery_help, recoveryApp.toString()) }))
                append("fi; ")
            } else {
                append(notice(message(Res.string.updates_relaunch_blocked)))
            }
            append("fi; ")
            // A reused path is not this install's stage folder.
            if (stageIdentity != null) {
                append("[ -e $stageQuoted/mount-active ] || { [ ! -L $stageQuoted ] && ")
                append("[ \"${'$'}(/usr/bin/stat -f '%d:%i' $stageQuoted 2>/dev/null)\" = ${singleQuote(stageIdentity)} ] && ")
                append("rm -rf -- $stageQuoted >/dev/null 2>&1; } || true")
            } else append("true")
        }
    }

    internal val defaultTrashCommand = listOf(
        "/usr/bin/osascript", "-l", "JavaScript", "-e",
        """function run(argv) {
            ObjC.import("Foundation");
            var result = $(), error = $();
            if (!$.NSFileManager.defaultManager.trashItemAtURLResultingItemURLError($.NSURL.fileURLWithPath(argv[0]), result, error)) throw new Error("Trash unavailable");
            return ObjC.unwrap(result.path);
        }""".trimIndent(),
    )

    internal fun defaultCommands(): MacOsInstallCommands {
        val attachedImages = mutableMapOf<Path, Path>()
        val attachedDevices = mutableMapOf<Path, List<String>>()
        return MacOsInstallCommands(
        attachDmg = { dmg, mountDir -> runCatching {
            attachedImages[mountDir] = dmg
            val result = commandOutput(listOf("hdiutil", "attach", "-nobrowse", "-readonly", "-noverify", "-plist", "-mountpoint", mountDir.toString(), dmg.toString()))
            val entries = readCommandPlist(result.second)
            attachedDevices[mountDir] = deviceRoots(entries)
            require(result.first == 0) { "image-attach-failed" }
            val mounts = entries.mapNotNull { it["mount-point"] }
            require(mounts.size == 1 && Path.of(mounts.single()).toRealPath() == mountDir.toRealPath()) { "unexpected-image-mounts" }
        } },
        detachDmg = { mountDir ->
            val image = requireNotNull(attachedImages[mountDir]) { "untracked-image" }
            // A failed attach can still leave devices attached. Ask for this image's devices too.
            val discovered = runCatching {
                val info = commandOutput(listOf("hdiutil", "info", "-plist"))
                require(info.first == 0)
                deviceRoots(readCommandPlist(info.second, image.toRealPath()))
            }.getOrDefault(emptyList())
            val devices = (attachedDevices[mountDir].orEmpty() + discovered).distinct().reversed()
            val detachErrors = mutableListOf<Throwable>()
            devices.forEach { device ->
                runCatching { if (Files.exists(Path.of(device))) {
                    val clean = runCommand(listOf("hdiutil", "detach", device), "image-detach-failed")
                    if (clean.isFailure && Files.exists(Path.of(device))) runCommand(listOf("hdiutil", "detach", "-force", device), "image-detach-failed").getOrThrow()
                } }.onFailure { detachErrors += it }
            }
            if (Files.exists(mountDir) && Files.getFileStore(mountDir) != Files.getFileStore(mountDir.parent)) {
                runCommand(listOf("hdiutil", "detach", "-force", mountDir.toString()), "image-detach-failed").getOrThrow()
            }
            if (detachErrors.isNotEmpty()) throw detachErrors.first()
            attachedDevices.remove(mountDir)
            attachedImages.remove(mountDir)
            Unit
        },
        copyApp = { src, dest ->
            runCommand(
                listOf("ditto", src.toAbsolutePath().toString(), dest.toAbsolutePath().toString()),
                errorPrefix = "Couldn't copy the new app into place",
            )
        },
        clearQuarantine = { appPath ->
            clearMacQuarantine(appPath)
        },
        moveToTrash = { target ->
            runCatching {
                Desktop.isDesktopSupported() &&
                    Desktop.getDesktop().isSupported(Desktop.Action.MOVE_TO_TRASH) &&
                    Desktop.getDesktop().moveToTrash(target.toFile()) &&
                    !Files.exists(target, LinkOption.NOFOLLOW_LINKS)
            }.getOrDefault(false)
        },
        launchRelaunchHelper = { installedApp, stageDir, currentPid ->
            runCatching {
                val recovery = Path.of(Files.readString(stageDir.resolve("recovery-location")))
                val script = buildRelaunchScript(installedApp, stageDir, currentPid, recoveryApp = recovery)
                ProcessBuilder("/bin/sh", "-c", script)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start()
                Unit
            }
        },
        scheduleExit = { beforeExit ->
            UpdateInstallReservation.allowExit()
            runBlocking {
                com.nuvio.app.core.storage.DesktopAccountDataLifecycle.executeConfirmedQuit {
                    beforeExit()
                    javax.swing.SwingUtilities.invokeLater {
                        com.nuvio.app.performDesktopQuit(exitApplication = { exitProcess(0) })
                    }
                }.getOrThrow()
            }
        },
    )

    }

    internal fun clearMacQuarantine(appPath: Path): Result<Unit> = runCatching {
        require(!hasEscapingSymlinks(appPath)) { "bundle-link-invalid" }
        val result = commandOutput(listOf("xattr", "-drs", "com.apple.quarantine", appPath.toString()))
        require(result.first == 0 || result.second.contains("No such xattr", ignoreCase = true)) { "quarantine-change-failed" }
    }

    private fun ensurePrivateDirectory(dir: Path) {
        var cursor: Path? = dir.toAbsolutePath().normalize()
        val chain = mutableListOf<Path>()
        while (cursor != null) { chain.add(cursor); cursor = cursor.parent }
        chain.asReversed().forEach { entry ->
            // These two aliases are part of the operating system's temporary-folder layout.
            val systemAlias = entry.toString() in setOf("/var", "/tmp") &&
                runCatching { entry.toRealPath().toString() == "/private${entry}" }.getOrDefault(false)
            require(!Files.isSymbolicLink(entry) || systemAlias) { "staging-link-invalid" }
            if (!Files.exists(entry, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectory(entry, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            }
            require(Files.isDirectory(entry)) { "staging-directory-required" }
        }
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
    }

    private fun createPrivateTempDirectory(parent: Path, prefix: String): Path =
        runCatching {
            Files.createTempDirectory(
                parent,
                prefix,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
        }.getOrElse {
            Files.createTempDirectory(parent, prefix)
        }

    private fun createPrivateRegularFile(file: Path) {
        Files.deleteIfExists(file)
        runCatching {
            Files.createFile(
                file,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            )
        }.getOrElse {
            Files.createFile(file)
        }
    }

    private fun deviceRoots(entries: List<Map<String, String>>): List<String> = entries.mapNotNull {
        Regex("""^(/dev/disk[0-9]+)""").find(it["dev-entry"].orEmpty())?.groupValues?.get(1)
    }.distinct()

    private fun readCommandPlist(text: String, image: Path? = null): List<Map<String, String>> {
        val start = text.indexOf("<?xml")
        val end = text.lastIndexOf("</plist>")
        require(start >= 0 && end >= start) { "invalid-image-metadata" }
        val factory = DocumentBuilderFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            setFeature("http://xml.org/sax/features/external-general-entities", false)
            setFeature("http://xml.org/sax/features/external-parameter-entities", false)
            setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false)
            isXIncludeAware = false
            isExpandEntityReferences = false
        }
        val document = factory.newDocumentBuilder().parse(ByteArrayInputStream(text.substring(start, end + 8).toByteArray(Charsets.UTF_8)))
        val all = document.getElementsByTagName("dict")
        val dictionaries = (0 until all.length).map { all.item(it) as Element }
        val roots = if (image == null) listOf(document.documentElement) else dictionaries.filter { dict ->
            readPlistDictStrings(dict)["image-path"]?.let { runCatching { Path.of(it).toRealPath() == image }.getOrDefault(false) } == true
        }
        return roots.flatMap { root ->
            val children = root.getElementsByTagName("dict")
            (0 until children.length).map { readPlistDictStrings(children.item(it) as Element) }
        }
    }

    private fun commandOutput(command: List<String>): Pair<Int, String> {
        val output = Files.createTempFile("update-command-", ".txt")
        try {
            val process = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile()).start()
            if (!process.waitFor(COMMAND_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                throw IOException("command-timeout")
            }
            return process.exitValue() to Files.newInputStream(output).use { it.readNBytes(1024 * 1024) }.toString(Charsets.UTF_8)
        } finally { Files.deleteIfExists(output) }
    }

    private fun runCommand(command: List<String>, errorPrefix: String): Result<Unit> = runCatching {
        val result = commandOutput(command)
        require(result.first == 0) { errorPrefix }
    }

    private fun commandPrefix(arguments: List<String>): String = arguments.joinToString(" ") {
        if (it.matches(Regex("[A-Za-z0-9_./-]+"))) it else singleQuote(it)
    }

    private fun singleQuote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
