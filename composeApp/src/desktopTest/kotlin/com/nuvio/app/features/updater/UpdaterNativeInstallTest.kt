package com.nuvio.app.features.updater

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.time.Duration
import java.util.concurrent.Flow
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class UpdaterNativeInstallTest {
    private val root = Files.createTempDirectory("update-native-test-")
    @AfterTest fun cleanUp() { MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root) }

    @Test fun `real image mount copy signature check atomic replacement and detach use temporary folders`() {
        val installed = bundle(root.resolve("apps/NuvioRoid.app"), "1.1.3902", "old")
        bundle(root.resolve("payload/NuvioRoid.app"), "1.1.4001", "new")
        val image = root.resolve("release.dmg")
        command("/usr/bin/hdiutil", "create", "-srcfolder", root.resolve("payload").toString(), "-volname", "UpdateTest", "-format", "UDZO", image.toString())
        val downloads = DesktopUpdateDownloads(tempRoot = { root.resolve("downloads").createDirectories() })
        val ownedImage = Path.of(kotlinx.coroutines.runBlocking { downloads.downloadUpdateAsset(image.toString(), "update.dmg") { _, _ -> }.getOrThrow() })
        val stage = root.resolve("temp").createDirectories()
        var cleanupRan = false
        var mount: Path? = null
        var detachRan = false
        var quitRan = false
        val native = MacOsUpdateInstaller.defaultCommands()
        val commands = native.copy(
            attachDmg = { file, directory -> mount = directory; native.attachDmg(file, directory) },
            detachDmg = { directory -> native.detachDmg(directory); detachRan = true },
            moveToTrash = { old -> Files.move(checkedUpdaterTestPath(old, root), checkedUpdaterTestDestination(root.resolve("trash").createDirectories().resolve("${System.nanoTime()}.app"), root)); true },
            launchRelaunchHelper = { _, _, _ -> Result.success(Unit) }, scheduleExit = { onConfirmedExit ->
                assertFalse(cleanupRan, "The image stays until quit is confirmed")
                assertTrue(Files.exists(ownedImage))
                onConfirmedExit()
                assertTrue(cleanupRan, "Image cleanup must finish before exit is queued")
                assertFalse(Files.exists(ownedImage))
                assertFalse(Files.exists(ownedImage.parent))
                assertTrue(Files.exists(image), "The source image belongs to the person")
                quitRan = true
            },
        )
        val result = MacOsUpdateInstaller.installVerifiedArtifact(
            ownedImage, MacOsUpdateInstaller.computeSha256Hex(image), installed,
            appSupportDir = root.resolve("data").createDirectories(), backupRootDir = root.resolve("backups"), tempRoot = stage,
            expectedVersion = NuvioRoidVersion.parse("1.1.40.1"), installedVersion = NuvioRoidVersion.parse("1.1.39.2"), commands = commands,
            beforeExit = { downloads.deleteDownloadedUpdate(ownedImage.toString()); cleanupRan = true },
        )
        assertTrue(result.isSuccess, result.exceptionOrNull()?.stackTraceToString())
        assertTrue(quitRan)
        assertTrue(detachRan)
        assertFalse(Files.exists(mount))
        assertEquals("new", installed.resolve("Contents/Resources/marker").readText())
        assertFalse(Files.exists(root.resolve("trash")))
        val recovery = Files.walk(checkedUpdaterTestPath(stage, root)).use { files -> files.filter { it.fileName.toString() == "recovery-location" }.findFirst().orElseThrow() }
        assertEquals("old", Path.of(Files.readString(recovery)).resolve("Contents/Resources/marker").readText())
    }

    @Test fun `failed quit retains the verified image and a second install can restart`() = kotlinx.coroutines.runBlocking {
        val installed = bundle(root.resolve("apps/NuvioRoid.app"), "1.1.3902", "old")
        bundle(root.resolve("payload/NuvioRoid.app"), "1.1.4001", "new")
        val image = root.resolve("release.dmg")
        command("/usr/bin/hdiutil", "create", "-srcfolder", root.resolve("payload").toString(), "-volname", "UpdateTest", "-format", "UDZO", image.toString())
        val downloads = DesktopUpdateDownloads(tempRoot = { root.resolve("downloads").createDirectories() })
        val ownedImage = Path.of(downloads.downloadUpdateAsset(image.toString(), "update.dmg") { _, _ -> }.getOrThrow())
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined)
        var rejectQuit = true
        var attempts = 0
        val native = MacOsUpdateInstaller.defaultCommands()
        val commands = native.copy(
            moveToTrash = { old -> Files.move(checkedUpdaterTestPath(old, root), checkedUpdaterTestDestination(root.resolve("trash").createDirectories().resolve("${System.nanoTime()}.app"), root)); true },
            launchRelaunchHelper = { _, _, _ -> Result.success(Unit) },
            scheduleExit = { onConfirmedExit ->
                assertTrue(Files.exists(ownedImage), "The image stays while quit can still fail")
                if (rejectQuit) error("quit blocked")
                onConfirmedExit()
                assertFalse(Files.exists(ownedImage), "Cleanup finishes before exit is queued")
            },
        )
        val checksum = MacOsUpdateInstaller.computeSha256Hex(image)
        val prefs = UpdatePreferences(readChannel = { null }, writeChannel = {}, writeIgnoredTag = {}, readAutoDailyCheck = { false }, writeAutoDailyCheck = {}, readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {}, readLastWhatsNewVersion = { "1.1.39.2" }, writeLastWhatsNewVersion = {}, persistDefaults = false, singleChannel = true)
        val update = AppUpdate("1.1.40.1", "Update", "Notes", null, "update.dmg", image.toString(), Files.size(image), checksum, "1.1.40.1")
        val controller = AppUpdaterController(scope, preferences = prefs,
            fetchUpdate = { Result.success(update) }, downloadAsset = { _, _, _ -> Result.success(ownedImage.toString()) },
            verifyAsset = { path, hash -> check(MacOsUpdateInstaller.verifyFileSha256(Path.of(path), hash) is Sha256VerificationResult.Verified); Result.success(Unit) },
            installAsset = { path, hash, _, _ ->
                attempts++
                MacOsUpdateInstaller.installVerifiedArtifact(Path.of(path), hash, installed,
                    appSupportDir = root.resolve("data").createDirectories(), backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp").createDirectories(),
                    expectedVersion = NuvioRoidVersion.parse("1.1.40.1"), installedVersion = NuvioRoidVersion.parse("1.1.39.2"), commands = commands,
                    beforeExit = { downloads.deleteDownloadedUpdate(path) })
            }, discardAsset = downloads::deleteDownloadedUpdate, installGate = InstallGate({ false }, { false }), readIgnoredTag = { null },
            updaterEnabled = true, usesForkFeed = true, localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!,
            notesArchive = ReleaseNotesArchive(read = { null }, write = {}), readSignatureKind = { null })
        try {
            controller.checkForUpdates(true, false)
            controller.downloadUpdate()
            controller.installDownloadedUpdate()
            assertFalse(controller.uiState.value.isInstalling)
            assertTrue(controller.uiState.value.errorMessage != null)
            assertEquals("old", installed.resolve("Contents/Resources/marker").readText())
            assertEquals(ownedImage.toString(), controller.uiState.value.downloadedUpdatePath)
            assertTrue(Files.exists(ownedImage), "A blocked quit must keep the verified image for retry")
            assertTrue(MacOsUpdateInstaller.verifyFileSha256(ownedImage, checksum) is Sha256VerificationResult.Verified)
            rejectQuit = false
            controller.installDownloadedUpdate()
            assertEquals(2, attempts)
            assertEquals("new", installed.resolve("Contents/Resources/marker").readText())
            assertFalse(Files.exists(ownedImage))
            assertFalse(Files.exists(ownedImage.parent))
            assertTrue(Files.exists(image))
        } finally { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancel() }
    }

    @Test fun `Trash fixture cleanup refuses empty outside missing and linked parents`() {
        val trash = root.resolve("test-trash").createDirectories().toRealPath()
        val outside = root.resolve("outside").createDirectories()
        val link = root.resolve("linked-outside")
        Files.createSymbolicLink(link, outside)
        for (path in listOf(Path.of(""), root, outside.resolve("item"), link.resolve("item"), root.resolve("missing/item"))) {
            val deleted = mutableListOf<Path>()
            cleanTrashedFixture(path, trash) { deleted.add(it) }
            assertTrue(deleted.isEmpty(), path.toString())
        }
        val item = trash.resolve("fixture.app").createDirectories()
        cleanTrashedFixture(item, trash)
        assertFalse(Files.exists(item))
    }

    @Test fun `Trash cleanup rejects dot traversal and aliases using only a fake Trash`() {
        val trash = root.resolve("fake-trash").createDirectories().toRealPath()
        val child = trash.resolve("child").createDirectories()
        val outside = root.resolve("keep").apply { writeText("keep") }
        val alias = trash.resolve("escape")
        Files.createSymbolicLink(alias, root)
        for (path in listOf(Path.of(""), Path.of("."), Path.of(".."), trash,
            trash.resolve("."), trash.resolve(".."), child.resolve("../.."),
            child.resolve("../../keep"), alias.resolve("keep"))) {
            val removed = mutableListOf<Path>()
            cleanTrashedFixture(path, trash) { removed.add(it) }
            assertTrue(removed.isEmpty(), "Unsafe cleanup: $path")
        }
        assertEquals("keep", outside.readText())
    }

    @Test fun `Trash cleanup resolves the item and passes only its canonical path without following its final link`() {
        val trash = root.resolve("fake-trash").createDirectories().toRealPath()
        val outside = root.resolve("outside").createDirectories()
        outside.resolve("keep").writeText("keep")
        val item = trash.resolve("fixture.app").createDirectories()
        val nested = trash.resolve("nested").createDirectories()
        val removed = mutableListOf<Path>()
        cleanTrashedFixture(nested.resolve("../fixture.app"), trash) { removed.add(it) }
        assertEquals(listOf(item), removed)
        val link = trash.resolve("fixture-link")
        Files.createSymbolicLink(link, outside)
        cleanTrashedFixture(link, trash)
        assertFalse(Files.exists(link, java.nio.file.LinkOption.NOFOLLOW_LINKS))
        assertEquals("keep", outside.resolve("keep").readText())
    }

    @Test fun `missing fake Trash does not replace an earlier failure`() {
        val original = IllegalStateException("original failure")
        val result = runCatching {
            try { throw original }
            finally { cleanTrashedFixture(root.resolve("missing/item"), root.resolve("missing")) }
        }
        assertEquals(original, result.exceptionOrNull())
    }

    private fun cleanTrashedFixture(
        trashed: Path,
        trashRoot: Path? = null,
        remove: (Path) -> Unit = MacOsUpdateInstaller::deletePathWithoutFollowingSymlinks,
    ) {
        val item = runCatching {
            checkedUpdaterTestPath(trashed,
                trashRoot ?: realUserTrash(), directChild = true)
        }.getOrNull() ?: return
        remove(item)
    }

    @Test fun `real signature checks distinguish unsigned ad hoc and a broken seal`() {
        val app = bundle(root.resolve("signed/NuvioRoid.app"), "1.1.4001", "new")
        assertEquals("unsigned", MacOsUpdateInstaller.inspectCodeSignature(app).getOrThrow().kind)
        command("/usr/bin/codesign", "--force", "--sign", "-", "--timestamp=none", app.toString())
        assertEquals("adhoc", MacOsUpdateInstaller.inspectCodeSignature(app).getOrThrow().kind)
        app.resolve("Contents/Resources/marker").writeText("tampered")
        assertTrue(MacOsUpdateInstaller.inspectCodeSignature(app).isFailure)
    }

    @Test fun `signature comparison includes the signing identifier for ad hoc bundles`() {
        val app = bundle(root.resolve("identity/NuvioRoid.app"), "1.1.4001", "new")
        command("/usr/bin/codesign", "--force", "--sign", "-", "--timestamp=none", "--identifier", "first.identifier", app.toString())
        val first = MacOsUpdateInstaller.inspectCodeSignature(app).getOrThrow()
        command("/usr/bin/codesign", "--force", "--sign", "-", "--timestamp=none", "--identifier", "second.identifier", app.toString())
        val second = MacOsUpdateInstaller.inspectCodeSignature(app).getOrThrow()
        assertNotEquals(first, second)
    }

    @Test fun `real secure download enforces redirects and announced size and sends no account details`() {
        val context = tlsContext()
        val server = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(context)
        val seenHeaders = mutableListOf<Map<String, List<String>>>()
        server.createContext("/good") { exchange ->
            seenHeaders += exchange.requestHeaders.toMap()
            exchange.sendResponseHeaders(200, 3)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3)) }
        }
        server.createContext("/redirect") { exchange ->
            exchange.responseHeaders.add("Location", "http://127.0.0.1:1/blocked")
            exchange.sendResponseHeaders(302, -1); exchange.close()
        }
        server.createContext("/large") { exchange ->
            exchange.sendResponseHeaders(200, MAX_UPDATE_BYTES + 1)
            exchange.close()
        }
        server.start()
        try {
            val transfer = UpdateTransfer(testUpdateClient(context, root))
            val base = "https://localhost:${server.address.port}"
            val result = transfer.download("$base/good", root.resolve("good.dmg")) { _, _ -> }
            assertEquals(listOf<Byte>(1, 2, 3), Files.readAllBytes(result).toList())
            assertTrue(runCatching { transfer.download("$base/redirect", root.resolve("redirect.dmg")) { _, _ -> } }.isFailure)
            assertTrue(runCatching { transfer.download("$base/large", root.resolve("large.dmg")) { _, _ -> } }.isFailure)
            assertFalse(Files.exists(root.resolve("large.dmg")))
            assertEquals(1, seenHeaders.size)
            assertFalse(seenHeaders.single().keys.any { it.equals("Authorization", true) || it.equals("Cookie", true) })
            assertEquals(listOf("NuvioRoid"), seenHeaders.single().entries.first { it.key.equals("User-Agent", true) }.value)
        } finally { server.stop(0) }
    }

    @Test fun `real secure feed transport follows a relative redirect through the feed checker`() = kotlinx.coroutines.runBlocking {
        val context = tlsContext()
        val server = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(context)
        server.createContext("/releases/feed") { exchange ->
            exchange.responseHeaders.add("Location", "../checks/sums")
            exchange.sendResponseHeaders(302, -1)
            exchange.close()
        }
        server.createContext("/checks/sums") { exchange ->
            exchange.sendResponseHeaders(200, 3)
            exchange.responseBody.use { it.write("sum".toByteArray()) }
        }
        server.start()
        try {
            val transfer = UpdateTransfer(testUpdateClient(context, root))
            val result = fetchHttpsFeedText("https://localhost:${server.address.port}/releases/feed", emptyMap()) { address, headers -> transfer.text(address, headers) }
            assertEquals("sum", result.getOrThrow().body)
        } finally { server.stop(0) }
    }

    @Test fun `query only image redirect retains its complete path`() {
        val context = tlsContext()
        val server = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(context)
        server.createContext("/release/image.dmg") { exchange ->
            if (exchange.requestURI.rawQuery == null) {
                exchange.responseHeaders.add("Location", "?download=1")
                exchange.sendResponseHeaders(302, -1)
            } else {
                exchange.sendResponseHeaders(200, 3)
                exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3)) }
            }
            exchange.close()
        }
        server.start()
        try {
            val image = UpdateTransfer(testUpdateClient(context, root)).download("https://localhost:${server.address.port}/release/image.dmg", root.resolve("query.dmg")) { _, _ -> }
            assertEquals(3L, Files.size(image))
        } finally { server.stop(0) }
    }

    @Test fun `streamed body cap refuses an unannounced oversized secure body`() {
        val context = tlsContext()
        val server = HttpsServer.create(InetSocketAddress("localhost", 0), 0)
        server.httpsConfigurator = HttpsConfigurator(context)
        server.createContext("/chunked") { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3, 4)) }
        }
        server.start()
        try {
            val transfer = UpdateTransfer(testUpdateClient(context, root), imageLimit = 3)
            assertTrue(runCatching { transfer.download("https://localhost:${server.address.port}/chunked", root.resolve("large.dmg")) { _, _ -> } }.isFailure)
            assertFalse(Files.exists(root.resolve("large.dmg")))
        } finally { server.stop(0) }
    }

    @Test fun `failed reopen restores and reopens the old app without changing data`() {
        val location = root.resolve("apps with 'quotes $(touch ${root.resolve("escaped")})\n").createDirectories()
        val app = location.resolve("NuvioRoid.app")
        app.resolve("Contents").createDirectories().resolve("marker").writeText("new")
        val recovery = location.resolve("backup/recovery.app")
        recovery.resolve("Contents").createDirectories().resolve("marker").writeText("old")
        val stage = root.resolve("stage").createDirectories()
        Files.createFile(stage.resolve("ready"))
        val opened = root.resolve("opened")
        val notices = root.resolve("notices")
        val open = root.resolve("open-test.sh").apply {
            writeText("""#!/bin/sh
                |marker=${'$'}(cat "${'$'}1/Contents/marker")
                |printf '%s\n' "${'$'}marker" >> '${opened}'
                |[ "${'$'}marker" = old ]
                |""".trimMargin())
            toFile().setExecutable(true)
        }
        val notify = root.resolve("notify-test.sh").apply {
            writeText("#!/bin/sh\nprintf '%s\n' \"\$*\" >> '${notices}'\n")
            toFile().setExecutable(true)
        }
        val script = MacOsUpdateInstaller.buildRelaunchScript(
            app, stage, 2_147_483_647, recoveryApp = recovery,
            commands = MacOsRelaunchCommands(open = listOf(open.toString()), trash = listOf("/usr/bin/true"), notify = listOf(notify.toString())),
        )
        val output = command("/bin/sh", "-c", script)
        assertEquals("old", app.resolve("Contents/marker").readText(), output)
        assertEquals(listOf("new", "old"), Files.readAllLines(opened))
        assertTrue(notices.readText().contains("The installed app was left unchanged."))
        assertFalse(Files.exists(root.resolve("escaped")))
    }

    @Test fun `successful reopen keeps recovery until opening and then moves it to a test Trash folder`() {
        val app = root.resolve("apps/NuvioRoid.app")
        app.resolve("Contents").createDirectories().resolve("marker").writeText("new")
        val recovery = root.resolve("backup/NuvioRoid.app")
        recovery.resolve("Contents").createDirectories().resolve("marker").writeText("old")
        val stage = root.resolve("stage").createDirectories()
        Files.createFile(stage.resolve("ready"))
        val open = root.resolve("open-success.sh").apply {
            writeText("#!/bin/sh\n[ -d '${recovery}' ]\n")
            toFile().setExecutable(true)
        }
        val checkedRecovery = checkedUpdaterTestPath(recovery, root)
        val testTrash = checkedUpdaterTestDestination(root.resolve("test-trash"), root)
        val trash = root.resolve("trash-success.sh").apply {
            writeText("#!/bin/sh\n[ \"\$1\" = '$checkedRecovery' ] || exit 1\n/bin/mv \"\$1\" '$testTrash'\n")
            toFile().setExecutable(true)
        }
        val script = MacOsUpdateInstaller.buildRelaunchScript(
            app, stage, 2_147_483_647, recoveryApp = checkedRecovery,
            commands = MacOsRelaunchCommands(open = listOf(open.toString()), trash = listOf(trash.toString()), notify = listOf("/usr/bin/true")),
        )
        val output = command("/bin/sh", "-c", script)
        assertEquals("new", app.resolve("Contents/marker").readText())
        val trashedMarker = root.resolve("test-trash/Contents/marker")
        assertTrue(Files.exists(trashedMarker), script + "\n" + output + "\n" + Files.walk(root).use { it.toList().joinToString("\n") })
        assertEquals("old", trashedMarker.readText())
        assertFalse(Files.exists(stage))
    }

    @Test fun `helper moves the single original app visibly through the system Trash command`() {
        val app = bundle(root.resolve("apps/NuvioRoid.app"), "1.1.4001", "new")
        val original = bundle(root.resolve("backup/NuvioRoid.app"), "1.1.3902", "old")
        val originalKey = Files.readAttributes(original, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey()
        val stage = root.resolve("relaunch-stage").createDirectories()
        Files.createFile(stage.resolve("ready"))
        val resultPath = root.resolve("trashed-path")
        val capture = root.resolve("capture-trash.sh").apply {
            writeText("#!/bin/sh\n\"\$@\" > '${resultPath}'\n")
        }
        val script = MacOsUpdateInstaller.buildRelaunchScript(app, stage, 2_147_483_647, recoveryApp = original,
            commands = MacOsRelaunchCommands(open = listOf("/usr/bin/true"), trash = listOf("/bin/sh", capture.toString()) + MacOsUpdateInstaller.defaultTrashCommand, notify = listOf("/usr/bin/true")))
        command("/bin/sh", "-c", script)
        val trashed = Path.of(resultPath.readText().trim())
        try {
            assertEquals(realUserTrash().toRealPath(), trashed.parent.toRealPath())
            assertFalse(trashed.fileName.toString().startsWith("."))
            assertTrue(trashed.fileName.toString().startsWith("NuvioRoid"))
            assertEquals(originalKey, Files.readAttributes(trashed, java.nio.file.attribute.BasicFileAttributes::class.java).fileKey())
            assertEquals("old", trashed.resolve("Contents/Resources/marker").readText())
            assertEquals("new", app.resolve("Contents/Resources/marker").readText())
            assertFalse(Files.exists(original.parent))
            assertFalse(Files.exists(stage))
        } finally { cleanTrashedFixture(trashed) }
    }

    @Test fun `helper Trash failure preserves the original app and its visible name`() {
        val app = root.resolve("apps/NuvioRoid.app").createDirectories()
        val original = root.resolve("backup/NuvioRoid.app").createDirectories()
        original.resolve("marker").writeText("old")
        val stage = root.resolve("relaunch-stage").createDirectories()
        Files.createFile(stage.resolve("ready"))
        val script = MacOsUpdateInstaller.buildRelaunchScript(app, stage, 2_147_483_647, recoveryApp = original,
            commands = MacOsRelaunchCommands(open = listOf("/usr/bin/true"), trash = listOf("/usr/bin/false"), notify = listOf("/usr/bin/true")))
        command("/bin/sh", "-c", script)
        assertEquals("old", original.resolve("marker").readText())
        assertFalse(Files.exists(stage))
    }

    @Test fun `writable image mounted outside standard volume folder is refused with specific guidance`() {
        bundle(root.resolve("running-source/NuvioRoid.app"), "1.1.3902", "old")
        val image = root.resolve("running.dmg")
        command("/usr/bin/hdiutil", "create", "-srcfolder", root.resolve("running-source").toString(), "-volname", "RunningTest", "-format", "UDRW", image.toString())
        val mount = root.resolve("custom-mount").createDirectories()
        command("/usr/bin/hdiutil", "attach", "-nobrowse", "-mountpoint", mount.toString(), image.toString())
        try {
            val app = mount.resolve("NuvioRoid.app")
            assertTrue(Files.isWritable(mount))
            val native = MacOsUpdateInstaller.defaultCommands()
            var payloadOpened = false
            val result = MacOsUpdateInstaller.installVerifiedArtifact(
                image, MacOsUpdateInstaller.computeSha256Hex(image), app,
                appSupportDir = root.resolve("data"), backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp").createDirectories(),
                commands = native.copy(attachDmg = { _, _ -> payloadOpened = true; Result.failure(IllegalStateException("stop")) }, scheduleExit = {}),
            )
            val message = result.exceptionOrNull()!!.message!!
            assertTrue(message.contains("disk image"), message)
            assertTrue(message.contains("The installed app was left unchanged."), message)
            assertFalse(payloadOpened)
            assertEquals("old", app.resolve("Contents/Resources/marker").readText())
        } finally { command("/usr/bin/hdiutil", "detach", "-force", mount.toString()) }
    }

    @Test fun `system volume query accepts a regular temporary app bundle`() {
        val app = bundle(root.resolve("regular-volume/NuvioRoid.app"), "1.1.3902", "old")
        assertFalse(MacOsUpdateInstaller.isOnMountedDiskImage(app))
        MacOsUpdateInstaller.requireInstalledVolume(app)
        assertEquals("old", app.resolve("Contents/Resources/marker").readText())
    }

    @Test fun `translocated temporary app stays refused before image inspection`() {
        val app = bundle(root.resolve("AppTranslocation/App/NuvioRoid.app"), "1.1.3902", "old")
        val image = root.resolve("update.dmg").apply { writeText("image") }
        var inspectedVolume = false
        var openedImage = false
        val result = MacOsUpdateInstaller.installVerifiedArtifact(
            image, MacOsUpdateInstaller.computeSha256Hex(image), app,
            appSupportDir = root.resolve("data"), backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp").createDirectories(),
            commands = MacOsUpdateInstaller.defaultCommands().copy(
                isOnDiskImage = { inspectedVolume = true; false },
                attachDmg = { _, _ -> openedImage = true; Result.failure(IllegalStateException("stop")) },
                scheduleExit = {},
            ),
        )
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull()!!.message!!.contains("installed app was left unchanged"))
        assertTrue(result.exceptionOrNull()!!.message!!.contains("Move the app"))
        assertFalse(inspectedVolume)
        assertFalse(openedImage)
        assertEquals("old", app.resolve("Contents/Resources/marker").readText())
    }

    @Test fun `default exchange command handles hostile folder names as literal arguments`() {
        val first = root.resolve("first ' \" ; $(touch escaped)\n.app").createDirectories()
        val second = root.resolve("second ' \" ; $(touch escaped)\n.app").createDirectories()
        first.resolve("marker").writeText("old")
        second.resolve("marker").writeText("new")
        val args = MacOsRelaunchCommands().swap + listOf(first.toString(), second.toString())
        command(*args.toTypedArray())
        assertEquals("new", first.resolve("marker").readText())
        assertEquals("old", second.resolve("marker").readText())
        assertFalse(Files.exists(root.resolve("escaped")))
    }

    @Test fun `default Trash command handles hostile names and returns only the test item for removal`() {
        val canary = root.resolve("escaped-${System.nanoTime()}")
        val app = bundle(root.resolve("trash-${System.nanoTime()} ' ; $(touch $canary)\n.app"), "1.1.4001", "temporary")
        val output = command(*(MacOsUpdateInstaller.defaultTrashCommand + app.toString()).toTypedArray()).trim()
        val trashed = Path.of(output)
        try {
            val trashRoot = realUserTrash().toRealPath()
            assertEquals(trashRoot, trashed.parent.toRealPath(), output)
            assertEquals(app.fileName, trashed.fileName)
            assertFalse(Files.exists(app))
            assertEquals("temporary", trashed.resolve("Contents/Resources/marker").readText())
            assertFalse(Files.exists(canary))
        } finally {
            // Remove this uniquely named fixture only, at the exact path returned by the system.
            cleanTrashedFixture(trashed)
        }
        assertFalse(Files.exists(trashed))
    }

    @Test fun `helper keeps a stage marked as mounted and default notice does not wait for dismissal`() {
        val app = root.resolve("app.app").createDirectories()
        val stage = root.resolve("mounted-stage").createDirectories()
        Files.createFile(stage.resolve("ready"))
        Files.createFile(stage.resolve("mount-active"))
        stage.resolve("canary").writeText("keep")
        val script = MacOsUpdateInstaller.buildRelaunchScript(app, stage, 2_147_483_647,
            commands = MacOsRelaunchCommands(open = listOf("/usr/bin/true"), notify = listOf("/usr/bin/true")))
        command("/bin/sh", "-c", script)
        assertEquals("keep", stage.resolve("canary").readText())
        val notice = MacOsUpdateInstaller.buildRelaunchScript(app, stage, 2_147_483_647,
            commands = MacOsRelaunchCommands(open = listOf("/usr/bin/false")))
        assertTrue(notice.contains("|| true) & "))
    }

    @Test fun `helper leaves a replacement stage folder and its contents alone`() {
        val app = root.resolve("app.app").createDirectories()
        val stage = root.resolve("stage").createDirectories()
        Files.createFile(stage.resolve("ready"))
        val script = MacOsUpdateInstaller.buildRelaunchScript(app, stage, 2_147_483_647,
            commands = MacOsRelaunchCommands(open = listOf("/usr/bin/true"), notify = listOf("/usr/bin/true")))
        Files.move(checkedUpdaterTestPath(stage, root), checkedUpdaterTestDestination(root.resolve("original-stage"), root))
        stage.createDirectories().resolve("ready").writeText("replacement")
        stage.resolve("canary").writeText("keep")
        command("/bin/sh", "-c", script)
        assertTrue(Files.exists(stage.resolve("canary")), "A reused path is not this install's stage")
        assertEquals("keep", stage.resolve("canary").readText())
    }

    @Test fun `helper removes only its own stage and does not follow content links`() {
        val app = root.resolve("app.app").createDirectories()
        val outside = root.resolve("outside").createDirectories()
        outside.resolve("canary").writeText("keep")
        val stage = root.resolve("stage").createDirectories()
        Files.createFile(stage.resolve("ready"))
        Files.createSymbolicLink(stage.resolve("linked"), outside)
        val script = MacOsUpdateInstaller.buildRelaunchScript(app, stage, 2_147_483_647,
            commands = MacOsRelaunchCommands(open = listOf("/usr/bin/true"), notify = listOf("/usr/bin/true")))
        command("/bin/sh", "-c", script)
        assertFalse(Files.exists(stage))
        assertEquals("keep", outside.resolve("canary").readText())
    }

    @Test fun `missing image refusal ends with the unchanged installed app sentence`() {
        val result = MacOsUpdateInstaller.installVerifiedArtifact(root.resolve("missing.dmg"), "a".repeat(64),
            runningAppBundle = root.resolve("apps/NuvioRoid.app"), appSupportDir = root.resolve("data"),
            backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp"))
        assertTrue(result.exceptionOrNull()!!.message!!.endsWith("The installed app was left unchanged."))
    }

    @Test fun `verification refusals end with the unchanged installed app sentence`() = kotlinx.coroutines.runBlocking {
        val image = root.resolve("bad.dmg").apply { writeText("bytes") }
        for ((file, checksum) in listOf(image to null, image to "bad", image to "a".repeat(64), root.resolve("missing.dmg") to "a".repeat(64))) {
            val error = AppUpdaterPlatform.verifyDownloadedUpdate(file.toString(), checksum).exceptionOrNull()!!
            assertTrue(error.message!!.endsWith("The installed app was left unchanged."), error.message)
        }
    }

    @Test fun `generic install refusal ends with the unchanged installed app sentence`() {
        val image = root.resolve("bad.dmg").apply { writeText("bytes") }
        val result = MacOsUpdateInstaller.installVerifiedArtifact(image, "a".repeat(64),
            runningAppBundle = root.resolve("invalid.app"), appSupportDir = root.resolve("data"),
            backupRootDir = root.resolve("backups"), tempRoot = root.resolve("temp"))
        assertTrue(result.exceptionOrNull()!!.message!!.endsWith("The installed app was left unchanged."))
    }

    private fun bundle(app: Path, version: String, marker: String): Path {
        val contents = app.resolve("Contents").createDirectories()
        val executable = contents.resolve("MacOS").createDirectories().resolve("NuvioRoid")
        Files.copy(Path.of("/usr/bin/true"), executable, StandardCopyOption.COPY_ATTRIBUTES)
        command("/usr/bin/codesign", "--remove-signature", executable.toString())
        contents.resolve("Resources").createDirectories().resolve("marker").writeText(marker)
        contents.resolve("Info.plist").writeText("""<plist version="1.0"><dict>
            <key>CFBundleIdentifier</key><string>io.github.mischiefmerged.nuvioroid</string>
            <key>CFBundleExecutable</key><string>NuvioRoid</string>
            <key>CFBundlePackageType</key><string>APPL</string>
            <key>CFBundleShortVersionString</key><string>$version</string>
            <key>CFBundleVersion</key><string>$version</string>
            </dict></plist>""")
        return app
    }

    private fun tlsContext(): SSLContext {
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
        command("/usr/bin/openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1", "-keyout", root.resolve("key.pem").toString(), "-out", root.resolve("cert.pem").toString(), "-config", root.resolve("certificate.conf").toString())
        command("/usr/bin/openssl", "pkcs12", "-export", "-out", root.resolve("test.p12").toString(), "-inkey", root.resolve("key.pem").toString(), "-in", root.resolve("cert.pem").toString(), "-passout", "pass:temporary-test")
        val password = "temporary-test".toCharArray()
        val keys = KeyStore.getInstance("PKCS12").apply { Files.newInputStream(root.resolve("test.p12")).use { load(it, password) } }
        val km = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(keys, password) }
        val tm = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(keys) }
        return SSLContext.getInstance("TLS").apply { init(km.keyManagers, tm.trustManagers, null) }
    }
    private fun command(vararg args: String): String {
        val output = Files.createTempFile(root, "native-command-", ".log")
        val process = ProcessBuilder(args.toList()).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        assertTrue(process.waitFor(60, TimeUnit.SECONDS), "Native test command exceeded its time limit")
        assertEquals(0, process.exitValue(), Files.readString(output))
        return Files.readString(output)
    }
}

// Tests run with a throwaway HOME and user.home; Finder's Trash command still uses the account's own Trash.
private fun realUserTrash(): Path = Path.of("/Users", System.getProperty("user.name"), ".Trash")
