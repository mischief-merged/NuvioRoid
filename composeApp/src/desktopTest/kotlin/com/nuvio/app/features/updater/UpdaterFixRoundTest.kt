package com.nuvio.app.features.updater

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlin.test.BeforeTest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdaterFixRoundTest {
    private val root = Files.createTempDirectory("update-fix-test-")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val downloads = DesktopUpdateDownloads(tempRoot = { root.resolve("downloads").createDirectories() })
    @AfterTest fun cleanUp() {
        runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
        MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root)
    }

    private fun links(name: String, setup: (Path) -> Unit, refused: Boolean = true) {
        val app = bundle(root.resolve("$name/app.app"), "1.1.39.2", "old")
        setup(app)
        assertEquals(refused, MacOsUpdateInstaller.hasEscapingSymlinks(app))
    }
    @Test fun `single escaping link is refused`() = links("single", { app ->
        app.parent.resolve("outside").writeText("keep")
        Files.createSymbolicLink(app.resolve("escape"), Path.of("../outside"))
    })
    @Test fun `relative link chain is resolved before parent segments`() = links("chain", { app ->
        app.parent.resolve("outside").writeText("keep")
        val dir = app.resolve("Contents/A/B").createDirectories()
        Files.createSymbolicLink(dir.resolve("up"), Path.of("../../.."))
        Files.createSymbolicLink(dir.resolve("escape"), Path.of("up/../outside"))
        assertEquals(app.parent.resolve("outside").toRealPath(), dir.resolve("escape").toRealPath())
    })
    @Test fun `link through linked directory is refused`() = links("directory", { app ->
        val dir = app.resolve("Contents/A/B").createDirectories()
        app.parent.resolve("outside").writeText("keep")
        Files.createSymbolicLink(app.resolve("shortcut"), Path.of("Contents/A/B"))
        Files.createSymbolicLink(app.resolve("escape"), Path.of("shortcut/../../../../outside"))
        assertEquals(app.parent.resolve("outside").toRealPath(), app.resolve("escape").toRealPath())
    })
    @Test fun `link loop is refused`() = links("loop", { app ->
        Files.createSymbolicLink(app.resolve("a"), Path.of("b"))
        Files.createSymbolicLink(app.resolve("b"), Path.of("a"))
    })
    @Test fun `unresolved link is refused`() = links("missing", { app -> Files.createSymbolicLink(app.resolve("link"), Path.of("missing")) })
    @Test fun `absolute link is refused even inside bundle`() = links("absolute", { app -> Files.createSymbolicLink(app.resolve("link"), app.resolve("Contents")) })
    @Test fun `a link that leaves the bundle and returns through an outside link stays refused`() = links("detour", { app ->
        Files.createSymbolicLink(app.parent.resolve("bridge"), Path.of("app.app/Contents"))
        Files.createSymbolicLink(app.resolve("link"), Path.of("../bridge"))
        assertEquals(app.resolve("Contents").toRealPath(), app.resolve("link").toRealPath())
    })
    @Test fun `internal framework style links remain usable`() = links("framework", { app ->
        app.resolve("Versions/A").createDirectories().resolve("binary").writeText("library")
        Files.createSymbolicLink(app.resolve("Versions/Current"), Path.of("A"))
        Files.createSymbolicLink(app.resolve("binary"), Path.of("Versions/Current/binary"))
    }, refused = false)

    @Test fun `successful swap retains one original app for relaunch and trashes nothing early`() {
        var helperSawOriginal = false
        val result = install(commands().copy(
            launchRelaunchHelper = { _, stage, _ ->
                val recovery = Path.of(Files.readString(stage.resolve("recovery-location")))
                assertEquals(installed.fileName, recovery.fileName)
                assertEquals("old", recovery.resolve("Contents/marker").readText())
                assertFalse(Files.exists(root.resolve("trash")))
                helperSawOriginal = true
                Result.success(Unit)
            },
        ))
        assertTrue(result.isSuccess, result.exceptionOrNull()?.stackTraceToString())
        assertTrue(helperSawOriginal)
    }

    @Test fun `checksum and payload mismatches have specific unchanged refusals`() {
        bundle(installed, "1.1.39.2", "old")
        val image = root.resolve("bad-image.dmg").apply { writeText("image") }
        val result = MacOsUpdateInstaller.installVerifiedArtifact(image, "0".repeat(64), installed,
            appSupportDir = root.resolve("data"), backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp").createDirectories(), commands = commands())
        val error = result.exceptionOrNull()!!
        assertTrue(error is UpdateInstallException, error.stackTraceToString())
        assertTrue(error.message!!.contains("verification code"), error.message)
        assertTrue(error.message!!.endsWith("The installed app was left unchanged."), error.message)
        val payload = bundle(root.resolve("wrong-version.app"), "1.1.41.1", "new")
        val mismatch = MacOsUpdateInstaller.validatePayloadVersion(payload, NuvioRoidVersion.parse("1.1.40.1"), NuvioRoidVersion.parse("1.1.39.2")).exceptionOrNull()!!
        assertTrue(mismatch is UpdateInstallException)
        assertTrue(mismatch.message!!.contains("expected update"))
        assertTrue(mismatch.message!!.endsWith("The installed app was left unchanged."))
    }

    @Test fun `conflicting full package versions get their own unchanged refusal`() {
        val app = bundle(root.resolve("conflicting.app"), "1.1.40.1", "new")
        val plist = app.resolve("Contents/Info.plist")
        plist.writeText(plist.readText().replace("<key>CFBundleVersion</key><string>1.1.40.1</string>", "<key>CFBundleVersion</key><string>1.1.41.1</string>"))
        val error = MacOsUpdateInstaller.validatePayloadVersion(app, NuvioRoidVersion.parse("1.1.40.1"), NuvioRoidVersion.parse("1.1.39.2")).exceptionOrNull()!!
        assertTrue(error is UpdateDownloadRequiredException)
        assertTrue(error.message!!.contains("disagree"), error.message)
        assertTrue(error.message!!.endsWith("The installed app was left unchanged."))
    }

    @Test fun `move and restore exchange failures preserve original inode and report its location`() {
        var original: Path? = null
        var exchanges = 0
        val result = install(commands().copy(
            swapApps = { first, second ->
                exchanges++
                if (exchanges == 2) error("restore unavailable")
                MacOsUpdateInstaller.exchangeApps(first, second)
                original = second
            },
            moveApp = { _, _ -> error("move unavailable") },
        ))
        assertTrue(result.isFailure)
        assertEquals(2, exchanges)
        assertTrue(Files.exists(original), "Original was unlinked: $original")
        assertEquals("old", original!!.resolve("Contents/marker").readText())
        assertEquals("new", installed.resolve("Contents/marker").readText())
        assertTrue(result.exceptionOrNull()!!.message!!.contains(original.toString()))
        assertFalse(result.exceptionOrNull()!!.message!!.contains("The installed app was left unchanged."))
    }
    @Test fun `failures at exchange move helper and quit always leave the original available`() {
        for (failure in listOf("exchange", "move", "helper", "quit")) {
            val base = commands()
            val result = install(base.copy(
                swapApps = { a, b -> if (failure == "exchange") error("exchange unavailable") else base.swapApps(a, b) },
                moveApp = { a, b -> if (failure == "move") error("move unavailable") else base.moveApp(checkedUpdaterTestPath(a, root), checkedUpdaterTestDestination(b, root)) },
                moveToTrash = { path -> if (failure == "trash") error("Trash unavailable") else base.moveToTrash(path) },
                launchRelaunchHelper = { _, _, _ -> if (failure == "helper") Result.failure(IllegalStateException("helper unavailable")) else Result.success(Unit) },
                scheduleExit = { if (failure == "quit") error("quit unavailable") },
            ))
            assertTrue(result.isFailure, failure)
            assertEquals("old", installed.resolve("Contents/marker").readText(), failure)
        }
    }
    @Test fun `late restore failure preserves recovery copy and reports its location`() {
        var recovery: Path? = null
        var exchanges = 0
        val base = commands()
        val result = install(base.copy(
            swapApps = { a, b -> if (++exchanges > 1) error("restore unavailable") else base.swapApps(a, b) },
            moveApp = { a, b -> recovery = b; base.moveApp(checkedUpdaterTestPath(a, root), checkedUpdaterTestDestination(b, root)) },
            launchRelaunchHelper = { _, _, _ -> Result.failure(IllegalStateException("helper unavailable")) },
        ))
        assertTrue(result.isFailure)
        assertTrue(Files.exists(recovery), "Recovery copy must stay at its reported location")
        assertTrue(result.exceptionOrNull()!!.message!!.contains(recovery.toString()))
    }
    @Test fun `recovery message follows the original after restore verification fails`() {
        var exchanges = 0
        var originalKey: Any? = null
        val base = commands()
        val result = install(base.copy(
            swapApps = { first, second ->
                if (++exchanges == 1) originalKey = Files.readAttributes(first, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
                base.swapApps(first, second)
                if (exchanges == 2) first.resolve("Contents/verification-marker").writeText("changed during restore")
            },
            launchRelaunchHelper = { _, _, _ -> Result.failure(IllegalStateException("helper unavailable")) },
        ))
        assertTrue(result.exceptionOrNull() is UpdateRecoveryRequiredException)
        assertEquals(originalKey, Files.readAttributes(installed, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey())
        assertEquals("old", installed.resolve("Contents/marker").readText())
        assertTrue(result.exceptionOrNull()!!.message!!.contains(installed.toString()), result.exceptionOrNull()!!.message)
        assertFalse(result.exceptionOrNull()!!.message!!.contains("The installed app was left unchanged."))
    }

    @Test fun `all double failure orders keep the original inode or its exact Trash destination`() {
        for (failure in listOf("move", "helper", "quit")) {
            var exchanges = 0
            var originalKey: Any? = null
            val base = commands()
            val result = install(base.copy(
                swapApps = { a, b ->
                    if (++exchanges > 1) error("restore unavailable")
                    originalKey = Files.readAttributes(a, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
                    base.swapApps(a, b)
                },
                moveApp = { a, b -> if (failure == "move") error("move unavailable") else base.moveApp(checkedUpdaterTestPath(a, root), checkedUpdaterTestDestination(b, root)) },
                moveToTrash = { path -> if (failure == "trash") error("Trash unavailable") else base.moveToTrash(path) },
                launchRelaunchHelper = { _, _, _ -> if (failure == "helper") Result.failure(IllegalStateException("helper unavailable")) else Result.success(Unit) },
                scheduleExit = { if (failure == "quit") error("quit unavailable") },
            ))
            assertTrue(result.isFailure, failure)
            assertTrue(originalKey != null)
            val original = Files.walk(root).use { paths -> paths.filter { path ->
                Files.isDirectory(path) && Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey() == originalKey
            }.findFirst().orElseThrow() }
            assertEquals("old", original.resolve("Contents/marker").readText(), failure)
            assertFalse(result.exceptionOrNull()!!.message!!.contains("The installed app was left unchanged."), failure)
        }
    }
    @Test fun `long internal link chains are bounded`() = links("depth", { app ->
        app.resolve("target").writeText("library")
        for (index in 0..40) Files.createSymbolicLink(app.resolve("link-$index"), Path.of(if (index == 40) "target" else "link-${index + 1}"))
    })

    @Test fun `write permission refusal includes guidance and says nothing changed`() {
        val result = install(commands().copy(isWritable = { false }))
        val message = result.exceptionOrNull()!!.message!!
        assertTrue(message.contains("writable Applications folder"), message)
        assertTrue(message.contains("The installed app was left unchanged."), message)
    }
    @Test fun `translocated app refusal explains moving the app and leaves it unchanged`() {
        val target = bundle(root.resolve("AppTranslocation/random/NuvioRoid.app"), "1.1.39.2", "old")
        val image = root.resolve("image.dmg").apply { writeText("image") }
        val result = MacOsUpdateInstaller.installVerifiedArtifact(image, MacOsUpdateInstaller.computeSha256Hex(image), target,
            appSupportDir = root.resolve("data"), backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp").createDirectories(), commands = commands())
        val message = result.exceptionOrNull()!!.message!!
        assertTrue(message.contains("Move the app"), message)
        assertTrue(message.contains("installed app was left unchanged"), message)
        assertEquals("old", target.resolve("Contents/marker").readText())
    }
    @Test fun `invalid staged image size has specific guidance and leaves installed app unchanged`() {
        bundle(installed, "1.1.39.2", "old")
        val image = root.resolve("empty.dmg").apply { writeText("") }
        val result = MacOsUpdateInstaller.installVerifiedArtifact(image, "a".repeat(64), installed,
            appSupportDir = root.resolve("data"), backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp").createDirectories(), commands = commands())
        val message = result.exceptionOrNull()!!.message!!
        assertTrue(message.contains("size"), message)
        assertTrue(message.contains("installed app was left unchanged"), message)
        assertEquals("old", installed.resolve("Contents/marker").readText())
    }
    @Test fun `missing payload version or build gives specific unchanged guidance`() {
        for (version in listOf("", "1.1.40")) {
            val base = commands()
            val result = install(base.copy(attachDmg = { image, mount ->
                base.attachDmg(image, mount).also {
                    bundle(mount.resolve("NuvioRoid.app"), version, "new")
                }
            }))
            val message = result.exceptionOrNull()!!.message!!
            assertTrue(message.contains("version") && message.contains("build"), message)
            assertTrue(message.contains("installed app was left unchanged"), message)
            assertEquals("old", installed.resolve("Contents/marker").readText())
        }
    }
    @Test fun `detach failure retries later logs mount point and never walks mounted stage`() {
        var mount: Path? = null
        var attempts = 0
        val logs = mutableListOf<String>()
        val base = commands()
        val result = install(base.copy(
            attachDmg = { image, dir -> mount = dir; base.attachDmg(image, dir) },
            detachDmg = { attempts++; error("still mounted") }, log = { logs += it },
        ))
        assertTrue(Files.exists(mount!!.resolve("NuvioRoid.app/Contents/marker")))
        assertEquals(2, attempts)
        assertTrue(logs.any { it.contains(mount.toString()) })
        assertTrue(result.isSuccess, result.exceptionOrNull()?.stackTraceToString())
        assertEquals("new", installed.resolve("Contents/marker").readText())
    }
    @Test fun `later detach success permits private stage cleanup on failure`() {
        var mount: Path? = null
        var attempts = 0
        val base = commands()
        val result = install(base.copy(
            attachDmg = { image, dir -> mount = dir; base.attachDmg(image, dir); Result.failure(IllegalStateException("attach failed")) },
            detachDmg = { if (++attempts == 1) error("busy") },
        ))
        assertTrue(result.isFailure)
        assertEquals(2, attempts)
        assertFalse(Files.exists(mount))
    }

    @Test fun `relative feed redirects resolve at each hop and still reject unsafe destinations`() = runBlocking {
        val seen = mutableListOf<String>()
        val result = fetchHttpsFeedText("https://updates.example/releases/feed.json", emptyMap()) { url, _ ->
            seen += url
            when (seen.size) {
                1 -> FeedHttpResponse(302, "", "../checks/SHA256SUMS.txt")
                2 -> FeedHttpResponse(307, "", "?download=1")
                else -> FeedHttpResponse(200, "checksums")
            }
        }
        assertTrue(result.isSuccess, result.exceptionOrNull()?.stackTraceToString())
        assertEquals(listOf("https://updates.example/releases/feed.json", "https://updates.example/checks/SHA256SUMS.txt", "https://updates.example/checks/SHA256SUMS.txt?download=1"), seen)
        for (location in listOf("http://updates.example/insecure", "//user@updates.example/private", "#fragment")) {
            var requests = 0
            assertTrue(fetchHttpsFeedText("https://updates.example/feed", emptyMap()) { _, _ -> requests++; FeedHttpResponse(302, "", location) }.isFailure)
            assertEquals(1, requests)
        }
    }

    @Test fun `bad checksum cleans only the downloaded copy and its wrapper`() = runBlocking {
        val local = root.resolve("source.dmg").apply { writeText("keep") }
        var copy: Path? = null
        val controller = controller(download = { _, name, progress -> downloads.downloadUpdateAsset(local.toString(), name, progress).also { copy = Path.of(it.getOrThrow()) } }, verify = { _, _ -> Result.failure(IllegalStateException("checksum mismatch")) })
        stage(controller)
        withTimeout(5000) { controller.uiState.first { !it.isDownloading && !it.isVerifying } }
        assertFalse(Files.exists(copy))
        assertFalse(Files.exists(copy!!.parent))
        assertEquals("keep", local.readText())
    }
    @Test fun `superseded checks release the staged download while failed checks retain it`() = runBlocking {
        for (failed in listOf(false, true)) {
            val source = root.resolve("source-$failed.dmg").apply { writeText("keep") }
            val downloaded = Path.of(downloads.downloadUpdateAsset(source.toString(), "update.dmg") { _, _ -> }.getOrThrow())
            var checks = 0
            val controller = controller(fetch = { if (++checks == 1) Result.success(update()) else if (failed) Result.failure(IllegalStateException("offline")) else Result.success(update("1.1.41.1")) }, download = { _, _, _ -> Result.success(downloaded.toString()) })
            stage(controller)
            controller.checkForUpdates(true, false)
            withTimeout(5000) { controller.uiState.first { !it.isChecking } }
            if (failed) {
                assertTrue(Files.exists(downloaded))
                assertEquals(downloaded.toString(), controller.uiState.value.downloadedUpdatePath)
                downloads.deleteDownloadedUpdate(downloaded.toString())
            } else {
                withTimeout(5000) { while (Files.exists(downloaded.parent)) kotlinx.coroutines.delay(10) }
                assertFalse(Files.exists(downloaded))
                assertFalse(Files.exists(downloaded.parent))
            }
            assertEquals("keep", source.readText())
        }
    }
    @Test fun `missing staged image clears Retry so it downloads again`() = runBlocking {
        val source = root.resolve("source.dmg").apply { writeText("keep") }
        val copy = Path.of(downloads.downloadUpdateAsset(source.toString(), "update.dmg") { _, _ -> }.getOrThrow())
        var downloads = 0
        val controller = controller(download = { _, _, _ -> downloads++; Result.success(copy.toString()) }, install = { path, _, _, _ ->
            MacOsUpdateInstaller.installVerifiedArtifact(Path.of(path), "a".repeat(64), installed,
                appSupportDir = root.resolve("data"), backupRootDir = root.resolve("backups"),
                tempRoot = root.resolve("temp").createDirectories(), commands = commands())
        })
        stage(controller)
        Files.delete(checkedUpdaterTestPath(copy, root))
        playing = false
        controller.installDownloadedUpdate()
        withTimeout(5000) { controller.uiState.first { !it.isInstalling } }
        assertEquals(null, controller.uiState.value.downloadedUpdatePath)
        controller.downloadUpdate()
        withTimeout(5000) { controller.uiState.first { !it.isDownloading && !it.isVerifying } }
        assertEquals(2, downloads)
    }
    @Test fun `cleanup refuses local source images and linked download wrappers`() = runBlocking {
        val source = root.resolve("local.dmg").apply { writeText("keep") }
        downloads.deleteDownloadedUpdate(source.toString())
        val temp = root.resolve("downloads").createDirectories()
        val linked = temp.resolve("download-link-${System.nanoTime()}")
        try {
            Files.createSymbolicLink(linked, root)
            downloads.deleteDownloadedUpdate(linked.resolve("local.dmg").toString())
            assertEquals("keep", source.readText())
        } finally { cleanUpdaterTestFixture(linked, root) }
    }
    @Test fun `cancelling a native copy removes its bytes and preserves the source`() = runBlocking {
        val source = root.resolve("source.dmg").apply { writeText("keep") }
        var created: Path? = null
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            downloads.downloadUpdateAsset(source.toString(), "cancel.dmg") { _, _ ->
                created = Files.list(root.resolve("downloads").createDirectories()).use { wrappers ->
                    wrappers.map { it.resolve("cancel.dmg") }.filter { Files.exists(it) }.findFirst().orElseThrow()
                }
                job.cancel()
            }
        }
        job.start()
        job.join()
        assertTrue(created != null)
        assertFalse(Files.exists(created))
        assertFalse(Files.exists(created!!.parent))
        assertTrue(created.startsWith(root))
        assertEquals("keep", source.readText())
    }
    @Test fun `cleanup retains user content substituted at the download path`() = runBlocking {
        val source = root.resolve("source.dmg").apply { writeText("keep") }
        val downloaded = Path.of(downloads.downloadUpdateAsset(source.toString(), "update.dmg") { _, _ -> }.getOrThrow())
        Files.delete(checkedUpdaterTestPath(downloaded, root))
        downloaded.createDirectories().resolve("user-file").writeText("keep")
        downloads.deleteDownloadedUpdate(downloaded.toString())
        assertEquals("keep", downloaded.resolve("user-file").readText())
    }
    @Test fun `a staged image changed to a different size has specific unchanged guidance`() = runBlocking {
        val source = root.resolve("source.dmg").apply { writeText("keep") }
        val image = Path.of(downloads.downloadUpdateAsset(source.toString(), "update.dmg") { _, _ -> }.getOrThrow())
        Files.writeString(image, "changed size")
        val error = runCatching { downloads.checkSizeUnchanged(image) }.exceptionOrNull()
        assertTrue(error is UpdateImageChangedException)
        assertTrue(error!!.message!!.contains("size"))
        assertTrue(error.message!!.contains("installed app was left unchanged"))
        assertEquals("keep", source.readText())
    }
    @Test fun `cleanup removes only the owned file and retains unexpected wrapper content`() = runBlocking {
        val source = root.resolve("source.dmg").apply { writeText("keep") }
        val downloaded = Path.of(downloads.downloadUpdateAsset(source.toString(), "update.dmg") { _, _ -> }.getOrThrow())
        val sibling = downloaded.parent.resolve("user-file").apply { writeText("keep") }
        downloads.deleteDownloadedUpdate(downloaded.toString())
        assertFalse(Files.exists(downloaded))
        assertEquals("keep", sibling.readText())
    }
    @Test fun `restoration guidance reaches the controller without claiming nothing changed`() = runBlocking {
        val source = root.resolve("source.dmg").apply { writeText("keep") }
        val controller = controller(download = { _, _, _ -> Result.success(source.toString()) }, install = { _, _, _, _ ->
            Result.failure(UpdateRecoveryRequiredException("Previous app kept at a recovery path", IllegalStateException("restore unavailable")))
        })
        stage(controller)
        playing = false
        controller.installDownloadedUpdate()
        withTimeout(5000) { controller.uiState.first { !it.isInstalling } }
        assertEquals("Previous app kept at a recovery path", controller.uiState.value.errorMessage)
    }

    @Test fun `default Trash command returns the exact resulting path for bounded cleanup`() {
        assertTrue(MacOsUpdateInstaller.defaultTrashCommand.last().contains("return ObjC.unwrap(result.path)"))
    }
    @Test fun `feed fixture uses only the test home path`() {
        val text = Path.of("src/desktopTest/kotlin/com/nuvio/app/features/updater/NuvioRoidUpdaterHardeningTest.kt").readText()
        assertEquals(listOf("/Users/test/"), Regex("/Users/[^/]+/").findAll(text).map { it.value }.distinct().toList())
    }

    private var playing = true
    private fun update(version: String = "1.1.40.1") = AppUpdate(version, "Update", "Notes", null, "update.dmg", "https://updates.example/update.dmg", 3, "a".repeat(64), version)
    private fun controller(
        fetch: suspend (UpdateChannel) -> Result<AppUpdate> = { Result.success(update()) },
        download: suspend (String, String, (Long, Long?) -> Unit) -> Result<String>,
        verify: suspend (String, String?) -> Result<Unit> = { _, _ -> Result.success(Unit) },
        install: suspend (String, String?, String?, () -> Unit) -> Result<Unit> = { _, _, _, _ -> Result.success(Unit) },
    ) = AppUpdaterController(
        scope, UpdatePreferences(readChannel = { null }, writeChannel = {}, writeIgnoredTag = {}, readAutoDailyCheck = { true }, writeAutoDailyCheck = {}, readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {}, readLastWhatsNewVersion = { "1.1.39.2" }, writeLastWhatsNewVersion = {}, persistDefaults = false),
        fetchUpdate = fetch, installGate = InstallGate({ playing }, { false }), downloadAsset = download, verifyAsset = verify, installAsset = install,
        readIgnoredTag = { null }, updaterEnabled = true, usesForkFeed = true, localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!,
        notesArchive = ReleaseNotesArchive(read = { null }, write = {}), discardAsset = downloads::deleteDownloadedUpdate,
    )
    private suspend fun stage(controller: AppUpdaterController) {
        controller.checkForUpdates(true, false)
        withTimeout(5000) { controller.uiState.first { !it.isChecking && it.update != null } }
        controller.downloadUpdate()
        withTimeout(5000) { controller.uiState.first { !it.isDownloading && !it.isVerifying } }
        controller.installDownloadedUpdate()
    }
    private val installed get() = root.resolve("apps/NuvioRoid.app")
    private fun install(commands: MacOsInstallCommands): Result<Unit> {
        bundle(installed, "1.1.39.2", "old")
        val image = root.resolve("image.dmg").apply { writeText("image") }
        return MacOsUpdateInstaller.installVerifiedArtifact(image, MacOsUpdateInstaller.computeSha256Hex(image), installed, appSupportDir = root.resolve("data"), backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp").createDirectories(), expectedVersion = NuvioRoidVersion.parse("1.1.40.1"), commands = commands)
    }
    private fun commands() = MacOsInstallCommands(
        attachDmg = { _, dir -> bundle(dir.resolve("NuvioRoid.app"), "1.1.40.1", "new"); Result.success(Unit) }, detachDmg = {},
        copyApp = { a, b -> copyAppFixture(a, b, root); Result.success(Unit) }, clearQuarantine = { Result.success(Unit) },
        moveToTrash = { from -> Files.move(checkedUpdaterTestPath(from, root), checkedUpdaterTestDestination(root.resolve("trash").createDirectories().resolve("${System.nanoTime()}.app"), root)); true }, launchRelaunchHelper = { _, _, _ -> Result.success(Unit) }, scheduleExit = {},
    )
    private fun bundle(app: Path, version: String, marker: String): Path {
        val contents = app.resolve("Contents").createDirectories()
        contents.resolve("MacOS").createDirectories().resolve("NuvioRoid").apply { writeText("#!/bin/sh\nexit 0\n"); toFile().setExecutable(true) }
        contents.resolve("marker").writeText(marker)
        contents.resolve("Info.plist").writeText("""<plist version="1.0"><dict>
            <key>CFBundleIdentifier</key><string>io.github.mischiefmerged.nuvioroid</string>
            <key>CFBundleExecutable</key><string>NuvioRoid</string>
            <key>CFBundleShortVersionString</key><string>$version</string>
            <key>CFBundleVersion</key><string>$version</string></dict></plist>""")
        return app
    }
}
