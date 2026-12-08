package com.nuvio.app.features.updater

import com.nuvio.app.core.build.AppFeaturePolicy
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.BeforeTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdaterReleaseRegressionTest {
    private val root = Files.createTempDirectory("update-release-test-")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val downloads = DesktopUpdateDownloads(tempRoot = { root.resolve("downloads").createDirectories() })

    @AfterTest fun cleanUp() {
        runBlocking { scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin() }
        MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root)
    }

    @Test fun `encoded package and display versions have identical ordering`() {
        assertEquals(NuvioRoidVersion.parse("1.1.39.2"), NuvioRoidVersion.parse("1.1.3902"))
        assertTrue(NuvioRoidVersion.parse("1.1.4001")!! > NuvioRoidVersion.parse("1.1.39.99")!!)
        assertFalse(NuvioRoidVersion.isRemoteNewer("1.1.39.1", localVersion = NuvioRoidVersion.parse("1.1.3902")!!))
    }

    @Test fun `build code does not replace the fourth display component`() {
        assertEquals("1.1.39.2", NuvioRoidVersion.fromForkIdentity("1.1.39.2", 3902).format())
    }

    @Test fun `release updater is disabled in an ordinary build`() {
        assertFalse(AppFeaturePolicy.inAppUpdaterEnabled)
    }

    @Test fun `failed automatic checks still wait a day and stay quiet`() {
        var lastCheck: Long? = null
        var requests = 0
        val prefs = preferences(readLast = { lastCheck }, writeLast = { lastCheck = it })
        val controller = controller(prefs) {
            requests++
            Result.failure(IllegalStateException("offline"))
        }
        controller.checkForUpdates(false, false)
        controller.checkForUpdates(false, false)
        assertEquals(1, requests)
        assertFalse(controller.uiState.value.showDialog)
        assertEquals(null, controller.uiState.value.errorMessage)
    }

    @Test fun `public assets and sums must belong to the selected fork release`() = runBlocking {
        val feed = PublicGitHubUpdateFeed(hostArch = "arm64", fetcher = object : FeedTextFetcher {
            override suspend fun readLocal(location: String): Result<String> = error("unexpected file")
            override suspend fun fetchHttp(url: String, headers: Map<String, String>): Result<FeedHttpResponse> =
                Result.success(FeedHttpResponse(200, if (url.contains("api.github.com")) """[
                  {"tag_name":"nuvioroid-1.1.40.1","prerelease":true,"assets":[
                    {"name":"NuvioRoid-1.1.40.1-macos-arm64.dmg","browser_download_url":"https://github.com/mischief-merged/NuvioRoid/releases/download/nuvioroid-1.1.40.1/NuvioRoid-1.1.40.1-macos-arm64.dmg"},
                    {"name":"SHA256SUMS.txt","browser_download_url":"https://github.com/mischief-merged/NuvioRoid/releases/download/nuvioroid-1.1.39.1/SHA256SUMS.txt"}
                  ]}]
                """ else "${"a".repeat(64)}  NuvioRoid-1.1.40.1-macos-arm64.dmg"))
        })
        assertTrue(feed.fetchLatest().isFailure)
    }

    @Test fun `plaintext artifact is refused before opening a connection`() = runBlocking {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/update.dmg") { exchange ->
            requests.incrementAndGet()
            exchange.sendResponseHeaders(200, 3)
            exchange.responseBody.use { it.write(byteArrayOf(1, 2, 3)) }
        }
        server.start()
        try {
            val result = downloads.downloadUpdateAsset("http://127.0.0.1:${server.address.port}/update.dmg", "update.dmg") { _, _ -> }
            assertTrue(result.isFailure)
            assertEquals(0, requests.get())
        } finally { server.stop(0) }
    }

    @Test fun `oversized local artifact is refused before copying and source survives`() = runBlocking {
        val image = root.resolve("large.dmg")
        java.io.RandomAccessFile(image.toFile(), "rw").use { it.setLength(3L * 1024 * 1024 * 1024) }
        var progressCalls = 0
        val result = downloads.downloadUpdateAsset(image.toString(), "large.dmg") { _, _ ->
            progressCalls++
            error("stop before consuming the sparse image")
        }
        assertTrue(result.isFailure)
        assertEquals(0, progressCalls)
        assertTrue(Files.exists(image))
    }

    @Test fun `verification never deletes the supplied source file`() {
        val source = root.resolve("owned.dmg").apply { writeText("keep") }
        assertTrue(MacOsUpdateInstaller.verifyFileSha256(source, "0".repeat(64)) is Sha256VerificationResult.Refused)
        assertEquals("keep", source.readText())
    }

    @Test fun `helper launch failure restores old app and says nothing changed`() {
        val result = install(commands().copy(launchRelaunchHelper = { _, _, _ -> Result.failure(java.io.IOException("helper unavailable")) }))
        assertTrue(result.isFailure)
        assertEquals("old", installed.resolve("Contents/marker").readText())
        assertTrue(result.exceptionOrNull()!!.message!!.contains("The installed app was left unchanged."))
    }

    @Test fun `Trash is deferred until relaunch and original remains available`() {
        var trashed = false
        val result = install(commands().copy(moveToTrash = { trashed = true; error("Trash unavailable") }))
        assertTrue(result.isSuccess, result.exceptionOrNull()?.stackTraceToString())
        assertFalse(trashed)
        assertEquals("new", installed.resolve("Contents/marker").readText())
        val original = Files.walk(root).use { files -> files.filter { it.fileName.toString() == "recovery-location" }.findFirst().orElseThrow() }
        assertEquals("old", Path.of(Files.readString(original)).resolve("Contents/marker").readText())
    }

    @Test fun `attach failure after mounting still detaches the image`() {
        var detached = false
        val result = install(commands().copy(
            attachDmg = { _, mount -> bundle(mount.resolve("NuvioRoid.app"), "1.1.40.1", "new"); Result.failure(java.io.IOException("mount failed after attaching")) },
            detachDmg = { detached = true },
        ))
        assertTrue(result.isFailure)
        assertTrue(detached)
        assertEquals("old", installed.resolve("Contents/marker").readText())
    }

    @Test fun `settings backup includes profile settings and never follows their links`() {
        val support = root.resolve("support").createDirectories()
        support.resolve("profiles/2").createDirectories().resolve("settings.properties").writeText("profile=2")
        val outside = root.resolve("outside").createDirectories().resolve("private.properties").apply { writeText("private") }
        Files.createSymbolicLink(support.resolve("linked"), outside.parent)
        val backup = MacOsUpdateInstaller.backUpSettingsFiles(support, root.resolve("backups")).getOrThrow()
        assertEquals("profile=2", backup.backupDir.resolve("profiles/2/settings.properties").readText())
        assertFalse(Files.exists(backup.backupDir.resolve("linked/private.properties")))
        assertEquals("private", outside.readText())
    }

    @Test fun `invalid code signature is refused before replacing the app`() {
        val result = install(commands().copy(attachDmg = { _, mount ->
            val app = bundle(mount.resolve("NuvioRoid.app"), "1.1.40.1", "new")
            app.resolve("Contents/_CodeSignature").createDirectories().resolve("CodeResources").writeText("broken seal")
            Result.success(Unit)
        }))
        assertTrue(result.isFailure)
        assertEquals("old", installed.resolve("Contents/marker").readText())
    }

    @Test fun `local manifest cannot turn an online download into plaintext`() {
        val result = runCatching { PrivateManifestUpdateFeed.parseManifest(
            """{"version":"1.1.40.1","url":"http://example.test/update.dmg","sha256":"${"a".repeat(64)}"}""", root.resolve("feed.json").toString(),
        ) }
        assertTrue(result.isFailure)
    }

    @Test fun `checksum entries cannot alias a different path or disagree on one asset`() {
        val hash = "a".repeat(64)
        assertEquals(null, PublicGitHubUpdateFeed.parseSha256Sums("$hash  ../update.dmg")["update.dmg"])
        assertEquals(null, PublicGitHubUpdateFeed.parseSha256Sums("$hash  update.dmg\n${"b".repeat(64)}  update.dmg")["update.dmg"])
    }

    @Test fun `backup destination rejects a symlink in its parent path`() {
        val support = root.resolve("data").createDirectories()
        support.resolve("settings.properties").writeText("keep")
        val outside = root.resolve("outside").createDirectories()
        Files.createSymbolicLink(root.resolve("link"), outside)
        val result = MacOsUpdateInstaller.backUpSettingsFiles(support, root.resolve("link/backups"))
        assertTrue(result.isFailure)
        assertFalse(Files.exists(outside.resolve("backups")))
    }

    @Test fun `paused player session also blocks installation so remote play cannot race restart`() {
        com.nuvio.app.features.player.ActivePlayerSessionRegistry.setActive(true)
        try {
            assertEquals(InstallBlockReason.VIDEO_PLAYING, InstallGate(isDownloadBusy = { false }).blockReason())
        } finally { com.nuvio.app.features.player.ActivePlayerSessionRegistry.setActive(false) }
    }

    @Test fun `repeated install clicks enqueue only one installer`() = kotlinx.coroutines.test.runTest {
        var playing = true
        var installs = 0
        val update = AppUpdate("nuvioroid-1.1.40.1", "Update", "Notes", null, "update.dmg", "https://example.test/update.dmg", 3, "a".repeat(64), "1.1.40.1")
        val controller = AppUpdaterController(
            scope = backgroundScope, preferences = preferences({ null }, {}), fetchUpdate = { Result.success(update) },
            installGate = InstallGate({ playing }, { false }), updaterEnabled = true, usesForkFeed = true,
            notesArchive = ReleaseNotesArchive(read = { null }, write = {}),
            readIgnoredTag = { null },
            localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!, currentVersionDisplay = "1.1.39.2", currentBuildNumber = 3902,
            downloadAsset = { _, _, _ -> Result.success(root.resolve("download.dmg").toString()) },
            verifyAsset = { _, _ -> Result.success(Unit) }, installAsset = { _, _, _, _ -> installs++; Result.success(Unit) },
        )
        controller.checkForUpdates(true, false)
        testScheduler.runCurrent()
        controller.downloadUpdate()
        testScheduler.runCurrent()
        playing = false
        controller.installDownloadedUpdate()
        controller.installDownloadedUpdate()
        testScheduler.runCurrent()
        assertEquals(1, installs)
    }

    @Test fun `bundled release history describes the installed release`() {
        assertTrue(LocalReleaseNotesHistory.entries.any { it.version.compareTo(NuvioRoidVersion.parse("1.1.39.2")!!) == 0 })
        assertFalse(LocalReleaseNotesHistory.entries.any { it.notes.contains("Built-in macOS updates") })
    }

    @Test fun `network release notes survive restart and are used for whats new offline`() = runBlocking {
        val note = "A release note saved before updating."
        com.nuvio.app.core.storage.DesktopStorage.setRootDirForTest(root.resolve("state"), root.resolve("cache"))
        try {
            val update = AppUpdate("nuvioroid-1.1.40.1", "Update", note, null, "update.dmg", "https://example.test/update.dmg", 3, "a".repeat(64), "1.1.40.1")
            val before = controller(preferences({ null }, {})) { Result.success(update) }
            before.checkForUpdates(true, false)
            kotlinx.coroutines.withTimeout(3000) { before.uiState.first { !it.isChecking && it.update != null } }
            val next = AppUpdaterController(
                scope = scope, preferences = preferences({ null }, {}), updaterEnabled = true,
                fetchUpdate = { Result.failure(NoChannelReleaseException()) }, usesForkFeed = true,
                localForkVersion = NuvioRoidVersion.parse("1.1.40.1")!!, currentVersionDisplay = "1.1.40.1", currentBuildNumber = 4001,
            )
            kotlinx.coroutines.withTimeout(3000) { next.uiState.first { state -> state.whatsNewEntries.any { it.notes == note } } }
            assertTrue(next.uiState.value.showWhatsNew)
            next.dismissWhatsNew()
            assertFalse(next.uiState.value.showWhatsNew)
        } finally { com.nuvio.app.core.storage.DesktopStorage.setRootDirForTest(null) }
    }

    @Test fun `quit waits while the updater owns the bundle replacement`() {
        val lifecycle = com.nuvio.app.core.storage.DesktopAccountDataLifecycle
        lifecycle.resetForTest()
        assertTrue(UpdateInstallReservation.tryAcquire())
        try { assertFalse(lifecycle.tryScheduleConfirmedQuit()) }
        finally { UpdateInstallReservation.release(); lifecycle.resetForTest() }
    }

    @Test fun `private feed requires the checksum file beside its release artifact`() = runBlocking {
        val manifest = root.resolve("feed.json").apply {
            writeText("""{"version":"1.1.40.1","path":"update.dmg","sha256":"${"a".repeat(64)}"}""")
        }
        assertTrue(PrivateManifestUpdateFeed(manifest.toString()).fetchLatest().isFailure)
    }

    @Test fun `settings backup cannot create a folder inside the user data folder`() {
        val support = root.resolve("data").createDirectories()
        assertTrue(MacOsUpdateInstaller.backUpSettingsFiles(support, support.resolve("backups")).isFailure)
        assertFalse(Files.exists(support.resolve("backups")))
    }

    @Test fun `expanded image contents are bounded before app copying`() {
        var copies = 0
        val result = install(commands().copy(
            attachDmg = { _, mount ->
                val app = bundle(mount.resolve("NuvioRoid.app"), "1.1.40.1", "new")
                java.io.RandomAccessFile(app.resolve("Contents/huge").toFile(), "rw").use { it.setLength(3L * 1024 * 1024 * 1024) }
                Result.success(Unit)
            },
            copyApp = { _, _ -> copies++; Result.failure(java.io.IOException("stop before copying sparse contents")) },
        ))
        assertTrue(result.isFailure)
        assertEquals(0, copies)
        assertEquals("old", installed.resolve("Contents/marker").readText())
    }

    @Test fun `persisted updater preferences do not read storage on the calling thread`() {
        val caller = Thread.currentThread()
        val readOnCaller = java.util.concurrent.atomic.AtomicBoolean(false)
        val called = java.util.concurrent.CountDownLatch(1)
        UpdatePreferences(
            readChannel = { if (Thread.currentThread() == caller) readOnCaller.set(true); called.countDown(); null }, writeChannel = {}, writeIgnoredTag = {},
            readAutoDailyCheck = { true }, writeAutoDailyCheck = {}, readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {},
            readLastWhatsNewVersion = { null }, writeLastWhatsNewVersion = {}, persistDefaults = true,
        )
        assertTrue(called.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(readOnCaller.get())
    }

    @Test fun `release asset name must match the advertised fork version and architecture`() {
        val release = """[{"tag_name":"nuvioroid-1.1.40.1","prerelease":true,"assets":[
            {"name":"NuvioRoid-1.1.39.1-macos-arm64.dmg","browser_download_url":"https://example.test/old.dmg"},
            {"name":"SHA256SUMS.txt","browser_download_url":"https://example.test/SHA256SUMS.txt"}]}]"""
        assertEquals(null, PublicGitHubUpdateFeed.selectNewestGitHubRelease(release, "arm64"))
    }

    @Test fun `deferred update is offered again even without another download state event`() = kotlinx.coroutines.test.runTest {
        var busy = true
        val update = AppUpdate("nuvioroid-1.1.40.1", "Update", "Notes", null, "update.dmg", "https://example.test/update.dmg", 3, "a".repeat(64), "1.1.40.1")
        val controller = AppUpdaterController(
            scope = backgroundScope, preferences = preferences({ null }, {}), fetchUpdate = { Result.success(update) },
            installGate = InstallGate({ false }, { busy }), updaterEnabled = true, usesForkFeed = true,
            notesArchive = ReleaseNotesArchive(read = { null }, write = {}), readIgnoredTag = { null },
            localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!, currentVersionDisplay = "1.1.39.2", currentBuildNumber = 3902,
            downloadAsset = { _, _, _ -> Result.success(root.resolve("download.dmg").toString()) }, verifyAsset = { _, _ -> Result.success(Unit) },
        )
        controller.checkForUpdates(true, false); testScheduler.runCurrent()
        controller.downloadUpdate(); testScheduler.runCurrent()
        controller.installDownloadedUpdate(); testScheduler.runCurrent()
        assertEquals(InstallBlockReason.DOWNLOAD_ACTIVE, controller.uiState.value.deferredInstallReason)
        busy = false
        testScheduler.advanceTimeBy(2000); testScheduler.runCurrent()
        assertEquals(null, controller.uiState.value.deferredInstallReason)
        assertTrue(controller.uiState.value.showDialog)
    }

    @Test fun `oversized network notes are refused before the interface renders them`() {
        val manifest = kotlinx.serialization.json.buildJsonObject {
            put("version", kotlinx.serialization.json.JsonPrimitive("1.1.40.1"))
            put("url", kotlinx.serialization.json.JsonPrimitive("https://example.test/update.dmg"))
            put("notes", kotlinx.serialization.json.JsonPrimitive("x".repeat(65_537)))
        }.toString()
        assertTrue(runCatching { PrivateManifestUpdateFeed.parseManifest(manifest, "https://example.test/feed.json") }.isFailure)
    }

    @Test fun `a linked user data root cannot silently skip its settings backup`() {
        val support = root.resolve("actual-data").createDirectories()
        support.resolve("settings.properties").writeText("keep")
        Files.createSymbolicLink(root.resolve("linked-data"), support)
        assertTrue(MacOsUpdateInstaller.backUpSettingsFiles(root.resolve("linked-data"), root.resolve("backups")).isFailure)
        assertEquals("keep", support.resolve("settings.properties").readText())
    }

    @Test fun `an update is not offered when its notes cannot be saved for the next launch`() {
        val update = AppUpdate("nuvioroid-1.1.40.1", "Update", "Notes", null, "update.dmg", "https://example.test/update.dmg", 3, "a".repeat(64), "1.1.40.1")
        val controller = AppUpdaterController(
            scope, preferences({ null }, {}), fetchUpdate = { Result.success(update) }, updaterEnabled = true,
            readIgnoredTag = { null }, notesArchive = ReleaseNotesArchive(read = { null }, write = { throw java.io.IOException("full disk") }),
        )
        controller.checkForUpdates(true, false)
        assertFalse(controller.uiState.value.isUpdateAvailable)
        assertEquals(null, controller.uiState.value.update)
    }

    @Test fun `updater bookkeeping never writes into the user data folder`() {
        val data = root.resolve("data").createDirectories()
        val cache = root.resolve("cache").createDirectories()
        com.nuvio.app.core.storage.DesktopStorage.setRootDirForTest(data, cache)
        try {
            AppUpdaterPlatform.setLastCheckEpochMs(100)
            assertEquals(0L, Files.list(data).use { it.count() })
        } finally { com.nuvio.app.core.storage.DesktopStorage.setRootDirForTest(null) }
    }

    @Test fun `full release history keeps versions beyond two hundred entries`() {
        val entries = (0 until 210).map { index ->
            val version = NuvioRoidVersion(1, 1, 40 + index / 99, index % 99 + 1)
            ReleaseNoteEntry(version, version.format(), "nuvioroid-${version.format()}", "Release", "Notes")
        }
        assertEquals(210, LocalReleaseNotesHistory.merge(emptyList(), entries).size)
    }

    @Test fun `history that cannot fit is refused without overwriting the saved notes`() = runBlocking {
        var saved = "[]"
        val archive = ReleaseNotesArchive(read = { saved }, write = { saved = it })
        val entries = (0 until 130).map { index ->
            val version = NuvioRoidVersion(1, 1, 40 + index / 99, index % 99 + 1)
            ReleaseNoteEntry(version, version.format(), "nuvioroid-${version.format()}", "Release", "x".repeat(65_536))
        }
        assertTrue(runCatching { archive.remember(entries) }.isFailure)
        assertEquals("[]", saved)
    }

    @Test fun `a companion save cannot start between the idle check and the installation claim`() = runBlocking {
        val canary = root.resolve("companion-write")
        val companions = com.nuvio.app.features.downloads.DownloadCompanions(
            companions = listOf(object : com.nuvio.app.features.downloads.DownloadCompanion {
                override val name = "saved-details"
                override fun isDue(item: com.nuvio.app.features.downloads.DownloadItem, localVideoUri: String) = true
                override suspend fun run(item: com.nuvio.app.features.downloads.DownloadItem, localVideoUri: String): com.nuvio.app.features.downloads.CompanionOutcome {
                    canary.writeText("saved")
                    return com.nuvio.app.features.downloads.CompanionOutcome.Saved
                }
            }), isOnline = { true }, io = Dispatchers.Unconfined,
            beforeActivityRegistration = { assertTrue(UpdateInstallReservation.tryAcquire()) },
        )
        val item = com.nuvio.app.features.downloads.DownloadItem(
            id = "saved-video", contentType = "movie", parentMetaId = "movie", parentMetaType = "movie", videoId = "movie", title = "Movie",
            streamTitle = "", providerName = "", sourceUrl = "https://example.test/video", fileName = "video.mkv",
            status = com.nuvio.app.features.downloads.DownloadStatus.Completed, downloadedBytes = 0, totalBytes = 0, createdAtEpochMs = 0, updatedAtEpochMs = 0,
        )
        val job = scope.launch { companions.ensure(item, root.resolve("video.mkv").toString()) }
        try {
            assertTrue(UpdateInstallReservation.isReserved)
            assertFalse(Files.exists(canary))
            assertFalse(companions.hasActiveSaves.value)
            UpdateInstallReservation.release()
            job.join()
            assertEquals("saved", canary.readText())
        } finally { UpdateInstallReservation.release(); job.cancelAndJoin() }
    }

    private val installed: Path get() = root.resolve("apps/NuvioRoid.app")
    private fun install(commands: MacOsInstallCommands): Result<Unit> {
        bundle(installed, "1.1.39.2", "old")
        val image = root.resolve("image.dmg").apply { writeText("image") }
        return MacOsUpdateInstaller.installVerifiedArtifact(
            stagedArtifact = image, expectedSha256 = MacOsUpdateInstaller.computeSha256Hex(image),
            runningAppBundle = installed, appSupportDir = root.resolve("support"), backupRootDir = root.resolve("backups"),
            tempRoot = root.resolve("temp").createDirectories(), expectedVersion = NuvioRoidVersion.parse("1.1.40.1"),
            installedVersion = NuvioRoidVersion.parse("1.1.39.2"), commands = commands,
        )
    }
    private fun commands() = MacOsInstallCommands(
        attachDmg = { _, mount -> bundle(mount.resolve("NuvioRoid.app"), "1.1.40.1", "new"); Result.success(Unit) },
        detachDmg = {}, copyApp = { from, to -> copyAppFixture(from, to, root); Result.success(Unit) }, clearQuarantine = { Result.success(Unit) },
        moveToTrash = { from -> Files.move(checkedUpdaterTestPath(from, root), checkedUpdaterTestDestination(root.resolve("trashed.app"), root), StandardCopyOption.REPLACE_EXISTING); true },
        launchRelaunchHelper = { _, _, _ -> Result.success(Unit) }, scheduleExit = {},
    )
    private fun bundle(app: Path, version: String, marker: String): Path {
        val contents = app.resolve("Contents").createDirectories()
        contents.resolve("MacOS").createDirectories().resolve("NuvioRoid").apply { writeText("#!/bin/sh\nexit 0\n"); toFile().setExecutable(true) }
        contents.resolve("Info.plist").writeText("""<plist version="1.0"><dict>
            <key>CFBundleIdentifier</key><string>io.github.mischiefmerged.nuvioroid</string>
            <key>CFBundleExecutable</key><string>NuvioRoid</string>
            <key>CFBundleShortVersionString</key><string>$version</string>
            <key>CFBundleVersion</key><string>$version</string>
            <key>NuvioRoidVersion</key><string>$version</string>
            </dict></plist>""")
        contents.resolve("marker").writeText(marker)
        return app
    }
    private fun preferences(readLast: () -> Long?, writeLast: (Long) -> Unit) = UpdatePreferences(
        readChannel = { null }, writeChannel = {}, writeIgnoredTag = {}, readAutoDailyCheck = { true }, writeAutoDailyCheck = {},
        readLastCheckEpochMs = readLast, writeLastCheckEpochMs = writeLast, readLastWhatsNewVersion = { "1.1.39.2" }, writeLastWhatsNewVersion = {}, persistDefaults = false,
    )
    private fun controller(prefs: UpdatePreferences, fetch: suspend (UpdateChannel) -> Result<AppUpdate>) = AppUpdaterController(
        scope = scope, preferences = prefs, fetchUpdate = fetch, usesForkFeed = true, readIgnoredTag = { null },
            updaterEnabled = true,
        nowEpochMs = { 1_000_000L }, localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!,
        currentVersionDisplay = "1.1.39.2", currentBuildNumber = 3902,
    )
}
