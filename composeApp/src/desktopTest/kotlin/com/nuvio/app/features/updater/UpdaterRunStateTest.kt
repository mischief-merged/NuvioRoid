package com.nuvio.app.features.updater

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class UpdaterRunStateTest {
    @Test fun `late successful and failed checks cannot reset a running download`() = runTest {
        for (fails in listOf(false, true)) {
            var checks = 0
            val checked = CompletableDeferred<Result<AppUpdate>>()
            val downloaded = CompletableDeferred<String>()
            val controller = controller(backgroundScope, fetch = {
                if (++checks == 1) Result.success(update()) else withContext(NonCancellable) { checked.await() }
            }, download = { _, _, progress -> progress(1, 10); Result.success(downloaded.await()) })
            controller.checkForUpdates(true, false)
            testScheduler.runCurrent()
            controller.checkForUpdates(true, false)
            testScheduler.runCurrent()
            controller.downloadUpdate()
            testScheduler.runCurrent()
            assertTrue(controller.uiState.value.isDownloading)
            checked.complete(if (fails) Result.failure(IllegalStateException("offline")) else Result.success(update("1.1.41.1")))
            testScheduler.runCurrent()
            assertTrue(controller.uiState.value.isDownloading, "fails=$fails")
            assertEquals("1.1.40.1", controller.uiState.value.update?.versionDisplay)
            assertEquals(0.1f, controller.uiState.value.downloadProgress)
            downloaded.complete("/test/update.dmg")
            testScheduler.runCurrent()
        }
    }

    @Test fun `late successful and failed checks cannot reset an installer or its staged image`() = runTest {
        for (fails in listOf(false, true)) {
            var checks = 0
            var playing = true
            var installs = 0
            val checked = CompletableDeferred<Result<AppUpdate>>()
            val installed = CompletableDeferred<Unit>()
            val controller = controller(backgroundScope, playing = { playing }, fetch = {
                if (++checks == 1) Result.success(update()) else withContext(NonCancellable) { checked.await() }
            }, install = { _, _, _, _ -> installs++; installed.await(); Result.success(Unit) })
            controller.checkForUpdates(true, false)
            testScheduler.runCurrent()
            controller.downloadUpdate()
            testScheduler.runCurrent()
            controller.checkForUpdates(true, false)
            testScheduler.runCurrent()
            playing = false
            assertEquals(2, checks)
            assertTrue(controller.uiState.value.isChecking)
            controller.installDownloadedUpdate()
            testScheduler.runCurrent()
            checked.complete(if (fails) Result.failure(IllegalStateException("offline")) else Result.success(update("1.1.41.1")))
            testScheduler.runCurrent()
            assertTrue(controller.uiState.value.isInstalling, "fails=$fails")
            assertEquals("/test/update.dmg", controller.uiState.value.downloadedUpdatePath)
            controller.installDownloadedUpdate()
            testScheduler.runCurrent()
            assertEquals(1, installs)
            installed.complete(Unit)
            testScheduler.runCurrent()
        }
    }

    @Test fun `download only stages the verified image until restart is requested`() = runTest {
        var installs = 0
        val controller = controller(backgroundScope, playing = { false }, install = { _, _, _, _ -> installs++; Result.success(Unit) })
        controller.checkForUpdates(true, false)
        testScheduler.runCurrent()
        controller.downloadUpdate()
        testScheduler.runCurrent()
        assertEquals("/test/update.dmg", controller.uiState.value.downloadedUpdatePath)
        assertFalse(controller.uiState.value.isInstalling)
        assertEquals(0, installs)
        controller.installDownloadedUpdate()
        testScheduler.runCurrent()
        assertEquals(1, installs)
    }

    @Test fun `cancel stops a pending download and allows another download`() = runTest {
        var downloads = 0
        var cancelled = 0
        val pending = CompletableDeferred<Unit>()
        val controller = controller(backgroundScope, download = { _, _, _ ->
            downloads++
            try { pending.await(); Result.success("/test/update.dmg") } finally { cancelled++ }
        })
        controller.checkForUpdates(true, false)
        testScheduler.runCurrent()
        controller.downloadUpdate()
        testScheduler.runCurrent()
        controller.cancelDownload()
        testScheduler.runCurrent()
        assertFalse(controller.uiState.value.isDownloading)
        assertEquals(null, controller.uiState.value.downloadedUpdatePath)
        assertEquals(1, cancelled)
        controller.downloadUpdate()
        testScheduler.runCurrent()
        assertEquals(2, downloads)
        pending.complete(Unit)
        testScheduler.runCurrent()
        assertEquals("/test/update.dmg", controller.uiState.value.downloadedUpdatePath)
    }

    private fun controller(
        scope: kotlinx.coroutines.CoroutineScope,
        playing: () -> Boolean = { true },
        fetch: suspend (UpdateChannel) -> Result<AppUpdate> = { Result.success(update()) },
        download: suspend (String, String, (Long, Long?) -> Unit) -> Result<String> = { _, _, _ -> Result.success("/test/update.dmg") },
        install: suspend (String, String?, String?, () -> Unit) -> Result<Unit> = { _, _, _, _ -> Result.success(Unit) },
    ) = AppUpdaterController(
        scope = scope,
        preferences = UpdatePreferences(readChannel = { null }, writeChannel = {}, writeIgnoredTag = {}, readAutoDailyCheck = { true }, writeAutoDailyCheck = {}, readLastCheckEpochMs = { null }, writeLastCheckEpochMs = {}, readLastWhatsNewVersion = { "1.1.39.2" }, writeLastWhatsNewVersion = {}, persistDefaults = false),
        fetchUpdate = fetch, installGate = InstallGate(playing, { false }), downloadAsset = download,
        verifyAsset = { _, _ -> Result.success(Unit) }, installAsset = install, readIgnoredTag = { null },
        updaterEnabled = true, usesForkFeed = true, localForkVersion = NuvioRoidVersion.parse("1.1.39.2")!!,
        notesArchive = ReleaseNotesArchive(read = { null }, write = {}), readSignatureKind = { null },
    )

    private fun update(version: String = "1.1.40.1") = AppUpdate(version, "Update", "Notes", null, "update.dmg", "https://updates.example/update.dmg", 10, "a".repeat(64), version)
}
