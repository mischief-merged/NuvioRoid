package com.nuvio.app.features.player

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.assertCountEquals
import com.nuvio.app.features.autosync.*
import com.nuvio.app.features.player.desktop.*
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.Rule
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.*

/** Delays engine publication while using the runtime, controller and production subtitle wrapper. */
@RunWith(Parameterized::class)
class CaptionReplayControllerOrderingTest(private val ordering: String) {
    @get:Rule val compose = createComposeRule()

    @Test
    fun subtitleChoiceSurvivesDelayedEnginePublication() {
        if (ordering.startsWith("sync ")) {
            syncCompletionDuringReplay()
            return
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val pending = CompletableDeferred<Unit>()
        val entered = CountDownLatch(1)
        val added = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val loads = AtomicInteger()
        val queued = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        var acknowledgeSelection: (Long) -> Unit = {}
        var engineSelection = -1
        var loadedPath = ""
        val visibility = mutableListOf<Boolean>()
        val file = Files.createTempFile("caption-order-", ".srt").toFile()
        file.writeText("1\n00:00:01,000 --> 00:00:02,000\nLine\n")
        val backend = object : NativePlayerBackend by NoOpNativePlayerBackend {
            override val supportsCaptionReplay = true
            override fun subtitleTracksJson(handle: Long): String = buildString {
                append("""[{"index":0,"id":"0","language":"es","selected":${engineSelection == 0}},""")
                append("""{"index":4,"id":"4","language":"en","selected":${engineSelection == 4}}""")
                if (loadedPath.isNotBlank()) append(""",{"index":7,"id":"7","externalFilename":"$loadedPath","selected":${engineSelection == 7}}""")
                append("]")
            }
            override fun selectSubtitleTrack(handle: Long, trackId: Int) { queued.add { engineSelection = trackId } }
            override val confirmsSubtitleSelections = true
            override fun confirmSubtitleSelection(handle: Long, requestId: Long) { queued.add { acknowledgeSelection(requestId) } }
            override fun addSubtitleTrack(handle: Long, url: String, title: String, language: String, select: Boolean) {
                queued.add {
                    loadedPath = url
                    if (select) engineSelection = 7
                }
                added.countDown()
            }
            override fun setSubtitleVisible(handle: Long, visible: Boolean) { visibility += visible }
        }
        val base = NativePlayerController(NativePlayerHost(), backend = backend, nativeDispose = { disposed.countDown() },
            resolvePlayableLocalSubtitle = { _, _, _ ->
                loads.incrementAndGet(); entered.countDown(); pending.await(); file.toURI().toString()
            })
        base.assignNativeHandleForTest(42)
        acknowledgeSelection = { id ->
            base.javaClass.getDeclaredMethod("handlePlayerEvent", String::class.java, java.lang.Double.TYPE)
                .also { it.isAccessible = true }.invoke(base, "subtitleSelectionConfirmed", id.toDouble())
        }
        val coordinator = AutoSyncMpvCoordinator(scope, "https://example.invalid/video", emptyMap(), { emptyMap() }, { "en" },
            object : AutoSyncMpvPlatform {
                override suspend fun writeSubtitleFile(fileName: String, stalePrefix: String, content: String): String? = null
                override fun showMessage(text: String) = Unit
            })
        val controller = coordinator.wrap(base) { _, path -> base.setSubtitleUri(path) }
        val runtime = captionReplayRuntimeForTest(controller, scope, "")
        val syncJob = Job()
        fun publish() {
            repeat(10) {
                while (true) (queued.poll() ?: break).invoke()
                runtime.handlePlayerControlsEvent("tracksChanged", 0.0)
                if (queued.isEmpty()) return
            }
            error("selection did not settle")
        }
        try {
            val addon = AddonSubtitle("pending", "https://example.invalid/chosen.srt", "en", "English", "Test")
            if (ordering.startsWith("pending addon")) {
                runtime.addonSubtitles = listOf(addon)
                runtime.selectedAddonSubtitleId = addon.selectionKey
                runtime.useCustomSubtitles = true
                runtime.isUserExplicitSubtitleSelection = true
                runtime.subtitleDelayMs = 250
                runtime.subtitlesVisible = ordering == "pending addon visible"
                if (ordering != "pending addon not started") {
                    controller.setSubtitleUri(addon.url)
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                }
                // Stand in for the ongoing analysis, retaining the real cancellation boundary.
                coordinator.javaClass.getDeclaredField("job").also { it.isAccessible = true; it.set(coordinator, syncJob) }
            }
            val originalStyle = runtime.subtitleStyle
            val originalExplicit = runtime.isUserExplicitSubtitleSelection
            val originalPreferred = runtime.preferredSubtitleSelectionApplied
            runtime.configureExternalSubtitleFailureListener(controller)
            runtime.replayMissedLineWithCaptions()
            runtime.seekProgressSyncJob?.cancel()
            assertTrue(runtime.captionReplay.state is CaptionReplayState.SeekRequested)
            if (ordering == "subtitle menu before publication") {
                runtime.handlePlayerControllerCommand(PlayerCommand.Subtitles)
                assertTrue(runtime.subtitleSelectionOwnedByApp, "an older matching cache cannot confirm the queued restore")
                requireNotNull(queued.poll()).invoke()
                runtime.handlePlayerControlsEvent("tracksChanged", 0.0)
                assertEquals(-1, runtime.selectedSubtitleIndex, "intermediate temporary publication must stay private")
                requireNotNull(queued.poll()).invoke()
                assertFalse(controller.captionReplaySubtitleSelectionConfirmed, "an older acknowledgement cannot confirm the restore")
                publish()
                assertFalse(runtime.subtitleSelectionOwnedByApp)
                assertEquals(-1, runtime.selectedSubtitleIndex)
                return
            }
            publish()
            if (ordering != "pending addon restore with sync") {
                assertEquals(4, engineSelection, "replay must show an available track while a chosen add-on loads")
            }
            assertTrue(runtime.subtitlesVisible)
            val id = requireNotNull(runtime.captionReplay.requestId)
            runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 90_000, seekSerial = 1, completedReplaySeekId = id))
            assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)
            assertTrue(runtime.subtitleSelectionOwnedByApp)
            when (ordering) {
                "subtitle menu command" -> runtime.handlePlayerControllerCommand(PlayerCommand.Subtitles)
                "subtitle menu action" -> runtime.handlePlayerControlsAction(PlayerControlsAction.Subtitles)
                "subtitle menu event" -> runtime.handlePlayerControlsEvent("subtitleMenuOpened", 0.0)
                "external failure" -> {
                    val callback = base.javaClass.getDeclaredField("onExternalSubtitleLoadFailed").also { it.isAccessible = true }.get(base)
                    @Suppress("UNCHECKED_CAST")
                    (callback as (String) -> Unit)(addon.url)
                }
                "visibility key" -> runtime.handlePlayerControlsEvent("toggleSubtitles", 0.0)
                else -> {
                    assertTrue(syncJob.isActive, "temporary selection must preserve ongoing auto-sync")
                    if (ordering == "pending addon finishes during replay" || ordering == "pending addon add queued before restore") {
                        pending.complete(Unit)
                        assertTrue(added.await(2, TimeUnit.SECONDS))
                        if (ordering == "pending addon finishes during replay") publish()
                    }
                    runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100_000))
                    assertTrue(syncJob.isActive, "restoration must preserve ongoing auto-sync")
                    assertEquals(addon.selectionKey, runtime.selectedAddonSubtitleId)
                    assertTrue(runtime.useCustomSubtitles)
                    assertEquals(250, runtime.subtitleDelayMs)
                    if (ordering != "pending addon finishes during replay" && ordering != "pending addon add queued before restore") {
                        publish()
                        assertEquals(-1, engineSelection, "restore must retire the borrowed track while the chosen file is still pending")
                    }
                    pending.complete(Unit)
                    assertTrue(added.await(2, TimeUnit.SECONDS), "the person's choice must finish loading")
                    assertEquals(1, loads.get(), "an existing pending load must not be restarted")
                }
            }
            // Engine still publishes the temporary track until the queued restore runs.
            runtime.handlePlayerControlsEvent("tracksChanged", 0.0)
            assertEquals(-1, runtime.selectedSubtitleIndex, "a stale cache must not resurrect temporary captions")
            assertEquals(ordering == "pending addon visible", runtime.subtitlesVisible)
            assertFalse(runtime.captionReplayHolding)
            assertEquals(originalStyle, runtime.subtitleStyle)
            assertEquals(originalExplicit, runtime.isUserExplicitSubtitleSelection)
            assertEquals(originalPreferred, runtime.preferredSubtitleSelectionApplied)
            if (ordering == "subtitle menu command" || ordering == "subtitle menu action") {
                compose.setContent { MaterialTheme { runtime.RenderPlayerModals() } }
                compose.onAllNodesWithText("Style").assertCountEquals(0)
            }
            publish()
            assertEquals(-1, runtime.selectedSubtitleIndex)
            assertFalse(runtime.subtitleSelectionOwnedByApp, "confirmed restoration must release the app's selection")
            if (ordering.startsWith("pending addon")) {
                assertEquals(7, engineSelection)
                assertEquals(addon.url, controller.externalSubtitleAttachment()?.url)
                assertEquals(file.absolutePath, loadedPath)
            } else {
                assertEquals(-1, engineSelection)
                runtime.showSubtitleModal = false
                runtime.handlePlayerControlsEvent("toggleSubtitles", 0.0)
                publish()
                assertEquals(4, engineSelection, "the next visibility key must actually select captions")
                assertTrue(runtime.subtitlesVisible)
            }
            engineSelection = 0
            runtime.useCustomSubtitles = false
            runtime.handlePlayerControlsEvent("tracksChanged", 0.0)
            assertEquals(0, runtime.selectedSubtitleIndex, "a later engine selection must be read again")
        } finally {
            pending.complete(Unit)
            coordinator.dispose()
            syncJob.cancel()
            scope.cancel()
            base.dispose()
            assertTrue(disposed.await(3, TimeUnit.SECONDS))
            file.delete()
        }
    }

    private fun syncCompletionDuringReplay() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val analysis = CompletableDeferred<Unit>()
        val queued = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
        val disposed = CountDownLatch(1)
        val added = java.util.concurrent.Semaphore(0)
        val files = List(2) { Files.createTempFile("caption-sync-", ".srt").toFile() }
        val body = "1\n00:00:01,000 --> 00:00:02,000\nLine\n"
        files.forEach { it.writeText(body) }
        var engineSelection = -1
        var loadedPath = ""
        var replacements = 0
        val addon = AddonSubtitle("chosen", "https://example.invalid/chosen.srt", "en", "English", "Test")
        val originallyVisible = ordering.endsWith("visible")
        val backend = object : NativePlayerBackend by NoOpNativePlayerBackend {
            override val supportsCaptionReplay = true
            override fun subtitleTracksJson(handle: Long) = """[{"index":4,"id":"4","language":"en","selected":${engineSelection == 4}}${if (loadedPath.isBlank()) "" else """,{"index":7,"id":"7","externalFilename":"$loadedPath","selected":${engineSelection == 7}}"""}]"""
            override fun selectSubtitleTrack(handle: Long, trackId: Int) { queued.add { engineSelection = trackId } }
            override fun addSubtitleTrack(handle: Long, url: String, title: String, language: String, select: Boolean) {
                queued.add { loadedPath = url; if (select) engineSelection = 7 }
                added.release()
            }
        }
        val base = NativePlayerController(NativePlayerHost(), backend = backend,
            nativeDispose = { disposed.countDown() }, resolvePlayableLocalSubtitle = { url, _, _ ->
                if (url == addon.url) files[0].toURI().toString() else files[1].toURI().toString()
            })
        base.assignNativeHandleForTest(42)
        AutoSyncPreferencesRepository.ensureLoaded()
        val oldTolerance = AutoSyncPreferencesRepository.syncToleranceMs.value
        AutoSyncPreferencesRepository.setSyncToleranceMs(100)
        val coordinator = AutoSyncMpvCoordinator(scope, "https://example.invalid/video", emptyMap(), { emptyMap() }, { "en" },
            object : AutoSyncMpvPlatform {
                override suspend fun writeSubtitleFile(fileName: String, stalePrefix: String, content: String): String {
                    files[1].writeText(content)
                    return files[1].toURI().toString()
                }
                override fun showMessage(text: String) = Unit
            }, analyzeTimeline = {
                analysis.await()
                if (ordering.contains("failed")) throw IllegalStateException("unavailable")
                if (ordering.contains("no result")) null else AutoSyncResolvedTimeline(addon.url, emptyMap(), body,
                    AutoSyncTimelineRetimeResult(
                        cues = listOf(AutoSyncRetimedCue(1000, 2000, 1000, 2000)), groups = emptyList(),
                        targetCoverage = 1.0, referenceCoverage = 1.0, skippedTargetCues = 0, skippedReferenceCues = 0,
                        longestTargetSkipRun = 0, averageGroupCost = 0.0, oneToOneGroups = 1, oneToTwoGroups = 0,
                        twoToOneGroups = 0, oneToThreeGroups = 0, threeToOneGroups = 0, twoToTwoGroups = 0,
                        confident = true, alignmentInterceptMs = if (ordering.contains("applied")) 1000.0 else 0.0))
            })
        val controller = coordinator.wrap(base) { _, path -> replacements++; base.setSubtitleUri(path) }
        val runtime = captionReplayRuntimeForTest(controller, scope, "")
        fun publish() {
            repeat(10) {
                while (true) (queued.poll() ?: break).invoke()
                runtime.handlePlayerControlsEvent("tracksChanged", 0.0)
                if (queued.isEmpty()) return
            }
            error("selection did not settle")
        }
        try {
            runtime.addonSubtitles = listOf(addon)
            runtime.selectedAddonSubtitleId = addon.selectionKey
            runtime.useCustomSubtitles = true
            runtime.subtitlesVisible = originallyVisible
            runtime.subtitleDelayMs = 250
            runtime.configureAutoSyncController(controller)
            controller.setSubtitleUriWithSelectedAutoSync(addon.url)
            val analysisJob = coordinator.javaClass.getDeclaredField("job").also { it.isAccessible = true }.get(coordinator) as Job
            assertTrue(added.tryAcquire(3, TimeUnit.SECONDS))
            if (!originallyVisible) publish()
            runtime.replayMissedLineWithCaptions()
            runtime.seekProgressSyncJob?.cancel()
            publish()
            assertEquals(4, engineSelection)
            val id = requireNotNull(runtime.captionReplay.requestId)
            runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 90_000, seekSerial = 1, completedReplaySeekId = id))
            assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)
            if (ordering.contains("cancelled")) (controller as AutoSyncPlayerController).cancelForManualSubtitleDelay()
            analysis.complete(Unit)
            runBlocking { withTimeout(5_000) { analysisJob.join() } }
            if (ordering.contains("applied")) assertTrue(added.tryAcquire(3, TimeUnit.SECONDS))
            if (ordering.contains("failed") || ordering.contains("cancelled") || ordering.contains("no result")) {
                assertEquals(250, runtime.subtitleDelayMs)
                assertTrue(runtime.captionReplayHolding, "an unsuccessful analysis must leave restoration in place")
                runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100_000))
            } else {
                assertEquals(0, runtime.subtitleDelayMs, "the actual completion callback must run")
            }
            assertFalse(runtime.captionReplayHolding)
            assertEquals(-1, runtime.selectedSubtitleIndex)
            assertTrue(runtime.useCustomSubtitles)
            assertEquals(originallyVisible, runtime.subtitlesVisible)
            while (true) (queued.poll() ?: break).invoke()
            assertEquals(7, engineSelection, "completion must restore the external track even without a track-list change")
            assertEquals(if (ordering.contains("applied")) 1 else 0, replacements)
            publish()
            assertFalse(runtime.subtitleSelectionOwnedByApp)
        } finally {
            coordinator.dispose()
            scope.cancel()
            base.dispose()
            assertTrue(disposed.await(3, TimeUnit.SECONDS))
            AutoSyncPreferencesRepository.setSyncToleranceMs(oldTolerance)
            files.forEach { it.delete() }
        }
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun orderings() = listOf("subtitle menu command", "subtitle menu action", "subtitle menu event", "subtitle menu before publication", "external failure", "visibility key",
            "pending addon", "pending addon not started", "pending addon finishes during replay", "pending addon visible", "pending addon restore with sync", "pending addon add queued before restore",
            "sync within tolerance", "sync applied", "sync failed", "sync cancelled", "sync no result",
            "sync within tolerance visible", "sync applied visible", "sync failed visible", "sync cancelled visible", "sync no result visible")
    }
}
