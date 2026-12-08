package com.nuvio.app.features.updater

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdaterFollowupStateTest {
    @Test fun `failed check while idle retains the verified image and its update`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val discarded = mutableListOf<String>()
        var checks = 0
        try {
            val controller = controller(scope, fetch = { if (++checks == 1) Result.success(update) else Result.failure(IllegalStateException("offline")) }, discard = { discarded += it })
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.downloadUpdate()
            controller.uiState.first { it.downloadedUpdatePath != null }
            controller.checkForUpdates(true, false)
            controller.uiState.first { !it.isChecking }
            assertEquals("/test/first.dmg", controller.uiState.value.downloadedUpdatePath)
            assertEquals(update, controller.uiState.value.update)
            assertTrue(discarded.isEmpty())
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `old verification cleanup cannot reset a new download after cancel`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val cleaning = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val nextDownload = CompletableDeferred<Unit>()
        var downloads = 0
        try {
            val controller = controller(scope,
                download = { _, _, _ -> if (++downloads == 1) Result.success("/test/first.dmg") else { nextDownload.await(); Result.success("/test/second.dmg") } },
                verify = { path, _ -> if (path.contains("first")) Result.failure(IllegalStateException("old verification error")) else Result.success(Unit) },
                discard = { cleaning.complete(Unit); check(release.await(5, TimeUnit.SECONDS)) },
            )
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.downloadUpdate()
            withTimeout(5000) { cleaning.await() }
            controller.cancelDownload()
            controller.downloadUpdate()
            release.countDown()
            withTimeout(5000) { while (downloads < 2) kotlinx.coroutines.delay(10) }
            assertTrue(controller.uiState.value.isDownloading)
            assertEquals(null, controller.uiState.value.errorMessage)
            nextDownload.complete(Unit)
            withTimeout(5000) { controller.uiState.first { it.downloadedUpdatePath == "/test/second.dmg" } }; Unit
        } finally { release.countDown(); scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `late progress after cancel cannot restore progress or disturb a retry`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var oldProgress: ((Long, Long?) -> Unit)? = null
        val waiting = CompletableDeferred<Unit>()
        try {
            val controller = controller(scope, download = { _, _, progress -> oldProgress = progress; waiting.await(); Result.failure(IllegalStateException("stopped")) })
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.downloadUpdate()
            controller.cancelDownload()
            runCatching { oldProgress!!(5, 10) }
            assertFalse(controller.uiState.value.isDownloading)
            assertEquals(null, controller.uiState.value.downloadProgress)
            controller.downloadUpdate()
            assertTrue(controller.uiState.value.isDownloading)
            assertEquals(0f, controller.uiState.value.downloadProgress)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `payload refusal that requests another download discards the stage`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val discarded = mutableListOf<String>()
        try {
            val controller = controller(scope, discard = { discarded += it }, install = { _, _, _, _ ->
                Result.failure(UpdateDownloadRequiredException("The downloaded app is missing its full version or build number. The installed app was left unchanged. Download the update again."))
            })
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.downloadUpdate()
            controller.uiState.first { it.downloadedUpdatePath != null }
            controller.installDownloadedUpdate()
            controller.uiState.first { !it.isInstalling }
            assertEquals(null, controller.uiState.value.downloadedUpdatePath)
            assertEquals(listOf("/test/first.dmg"), discarded)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `channel changes cannot cancel an install or discard its image`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val pending = CompletableDeferred<Unit>()
        val prefs = preferences(singleChannel = false)
        val discarded = mutableListOf<String>()
        var cancelled = false
        try {
            val controller = controller(scope, prefs = prefs, discard = { discarded += it }, install = { _, _, _, _ ->
                try { pending.await(); Result.success(Unit) } finally { cancelled = true }
            })
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.downloadUpdate()
            controller.uiState.first { it.downloadedUpdatePath != null }
            controller.installDownloadedUpdate()
            controller.uiState.first { it.isInstalling }
            val channel = controller.uiState.value.updateChannel
            prefs.setChannel(if (channel == UpdateChannel.STABLE) UpdateChannel.ALL_RELEASES else UpdateChannel.STABLE)
            kotlinx.coroutines.yield()
            assertTrue(controller.uiState.value.isInstalling)
            assertEquals(channel, controller.uiState.value.updateChannel)
            assertEquals("/test/first.dmg", controller.uiState.value.downloadedUpdatePath)
            assertTrue(discarded.isEmpty())
            assertFalse(cancelled)
            pending.complete(Unit)
            Unit
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `download banner cannot be dismissed while work continues`() = assertBusyDismissal("download")

    @Test fun `verification banner cannot be dismissed while work continues`() = assertBusyDismissal("verification")

    @Test fun `install banner cannot be dismissed while work continues`() = assertBusyDismissal("install")

    private fun assertBusyDismissal(phase: String): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val pending = CompletableDeferred<Unit>()
        try {
            val controller = controller(scope,
                download = { _, _, _ -> if (phase == "download") pending.await(); Result.success("/test/first.dmg") },
                verify = { _, _ -> if (phase == "verification") pending.await(); Result.success(Unit) },
                install = { _, _, _, _ -> pending.await(); Result.success(Unit) },
            )
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.downloadUpdate()
            if (phase == "install") {
                controller.uiState.first { it.downloadedUpdatePath != null }
                controller.installDownloadedUpdate()
            }
            assertTrue(controller.uiState.value.let { it.isDownloading || it.isVerifying || it.isInstalling })
            controller.dismissDialog()
            assertTrue(controller.uiState.value.showDialog, phase)
            assertTrue(controller.uiState.value.let { it.isDownloading || it.isVerifying || it.isInstalling })
            pending.complete(Unit)
            if (phase != "install") {
                controller.uiState.first { it.downloadedUpdatePath != null }
                assertTrue(controller.uiState.value.showDialog)
                controller.dismissDialog()
                assertFalse(controller.uiState.value.showDialog)
            }
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `requested download restores a banner dismissed before work starts`(): Unit = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val pending = CompletableDeferred<Unit>()
        try {
            val controller = controller(scope, download = { _, _, _ -> pending.await(); Result.success("/test/first.dmg") })
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.dismissDialog()
            assertFalse(controller.uiState.value.showDialog)
            controller.downloadUpdate()
            assertTrue(controller.uiState.value.isDownloading)
            assertTrue(controller.uiState.value.showDialog)
            pending.complete(Unit)
            controller.uiState.first { it.downloadedUpdatePath != null }
            controller.dismissDialog()
            assertFalse(controller.uiState.value.showDialog)
            controller.installDownloadedUpdate()
            assertTrue(controller.uiState.value.showDialog)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `dismissing a cancelled download clears its message before reopening`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val controller = controller(scope, download = { _, _, _ -> CompletableDeferred<Unit>().await(); Result.success("/test/first.dmg") })
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.downloadUpdate()
            controller.cancelDownload()
            assertTrue(controller.uiState.value.downloadCancelled)
            controller.dismissDialog()
            assertFalse(controller.uiState.value.downloadCancelled)
            controller.showBannerIfUpdateAvailable()
            assertTrue(controller.uiState.value.showDialog)
            assertFalse(controller.uiState.value.downloadCancelled)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `starting another check clears a cancelled download message while checking`() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        var checks = 0
        val pending = CompletableDeferred<Unit>()
        try {
            val controller = controller(scope,
                fetch = { if (++checks > 1) pending.await(); Result.success(update) },
                download = { _, _, _ -> CompletableDeferred<Unit>().await(); Result.success("/test/first.dmg") },
            )
            controller.checkForUpdates(true, false)
            controller.uiState.first { it.update != null }
            controller.downloadUpdate()
            controller.cancelDownload()
            assertTrue(controller.uiState.value.downloadCancelled)
            controller.checkForUpdates(true, false)
            assertTrue(controller.uiState.value.isChecking)
            assertFalse(controller.uiState.value.downloadCancelled)
            pending.complete(Unit)
            controller.uiState.first { !it.isChecking }
            assertFalse(controller.uiState.value.downloadCancelled)
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun `late cancellation cleanup cannot restore a message after dismissal or a new check`() = runBlocking {
        for (newCheck in listOf(false, true)) {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val cleanup = CompletableDeferred<Unit>()
            val finished = CompletableDeferred<Unit>()
            try {
                val controller = controller(scope, download = { _, _, _ ->
                    try { CompletableDeferred<Unit>().await(); Result.success("/test/first.dmg") }
                    finally { kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { cleanup.await(); finished.complete(Unit) } }
                })
                controller.checkForUpdates(true, false)
                controller.uiState.first { it.update != null }
                controller.downloadUpdate()
                controller.cancelDownload()
                if (newCheck) controller.checkForUpdates(true, false) else controller.dismissDialog()
                cleanup.complete(Unit)
                finished.await()
                kotlinx.coroutines.yield()
                assertFalse(controller.uiState.value.downloadCancelled, "newCheck=$newCheck")
            } finally { cleanup.complete(Unit); scope.coroutineContext[Job]!!.cancelAndJoin() }
        }
    }

    @Test fun `dismiss or check between publication and completion cannot discard a verified image`() = runBlocking {
        for (action in listOf("banner", "details", "check")) {
            val root = java.nio.file.Files.createTempDirectory("update-publication-test-")
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val downloadedJob = CompletableDeferred<Job>()
            val interleaved = CompletableDeferred<Unit>()
            val downloads = DesktopUpdateDownloads({ root.resolve("downloads").also { java.nio.file.Files.createDirectories(it) } })
            val source = root.resolve("source.dmg")
            java.nio.file.Files.writeString(source, "verified bytes")
            val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                val controller = controller(scope,
                    download = { _, _, progress -> downloads.downloadUpdateAsset(source.toString(), "update.dmg", progress) },
                    verify = { path, _ ->
                        downloadedJob.complete(kotlinx.coroutines.currentCoroutineContext()[Job]!!)
                        val verified = MacOsUpdateInstaller.verifyFileSha256(java.nio.file.Path.of(path), MacOsUpdateInstaller.computeSha256Hex(source))
                        check(verified is Sha256VerificationResult.Verified)
                        Result.success(Unit)
                    },
                    discard = downloads::deleteDownloadedUpdate,
                )
                controller.checkForUpdates(true, false)
                withTimeout(5000) { controller.uiState.first { it.update != null && !it.isChecking } }
                val observer = launch(Dispatchers.Unconfined) {
                    controller.uiState.collect { state ->
                        if (state.downloadedUpdatePath != null && !interleaved.isCompleted) {
                            executor.submit {
                                when (action) {
                                    "banner" -> controller.dismissDialog()
                                    "details" -> controller.dismissUpdateDetails()
                                    else -> controller.checkForUpdates(true, false)
                                }
                            }.get(5, TimeUnit.SECONDS)
                            interleaved.complete(Unit)
                        }
                    }
                }
                controller.downloadUpdate()
                withTimeout(5000) { interleaved.await(); downloadedJob.await().join() }
                val path = java.nio.file.Path.of(controller.uiState.value.downloadedUpdatePath!!)
                assertTrue(java.nio.file.Files.exists(path), action)
                assertTrue(MacOsUpdateInstaller.verifyFileSha256(path, MacOsUpdateInstaller.computeSha256Hex(source)) is Sha256VerificationResult.Verified, action)
                observer.cancelAndJoin()
            } finally {
                executor.shutdownNow()
                scope.coroutineContext[Job]!!.cancelAndJoin()
                MacOsUpdateInstaller.deletePathWithoutFollowingSymlinks(root)
            }
        }
    }

    private fun preferences(singleChannel: Boolean = true) = UpdatePreferences(readChannel = { null }, writeChannel = {}, writeIgnoredTag = {}, readAutoDailyCheck = { true }, writeAutoDailyCheck = {}, readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {}, readLastWhatsNewVersion = { "1.1.39.2" }, writeLastWhatsNewVersion = {}, persistDefaults = false, singleChannel = singleChannel)

    private val update = AppUpdate("1.1.40.1", "Update", "Notes", null, "update.dmg", "https://updates.example/update.dmg", 10, "a".repeat(64), "1.1.40.1")
    private fun controller(
        scope: CoroutineScope,
        prefs: UpdatePreferences = preferences(),
        fetch: suspend (UpdateChannel) -> Result<AppUpdate> = { Result.success(update) },
        download: suspend (String, String, (Long, Long?) -> Unit) -> Result<String> = { _, _, _ -> Result.success("/test/first.dmg") },
        verify: suspend (String, String?) -> Result<Unit> = { _, _ -> Result.success(Unit) },
        install: suspend (String, String?, String?, () -> Unit) -> Result<Unit> = { _, _, _, _ -> Result.success(Unit) },
        discard: (String) -> Unit = {},
    ) = AppUpdaterController(scope,
        preferences = prefs,
        fetchUpdate = fetch, downloadAsset = download, verifyAsset = verify, installAsset = install,
        discardAsset = discard, installGate = InstallGate({ false }, { false }), readIgnoredTag = { null },
        updaterEnabled = true, usesForkFeed = true, localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!,
        notesArchive = ReleaseNotesArchive(read = { null }, write = {}), readSignatureKind = { null },
    )
}
