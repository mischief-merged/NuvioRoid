package com.nuvio.app.features.player

import com.nuvio.app.features.autosync.AutoSyncMpvCoordinator
import com.nuvio.app.features.autosync.AutoSyncMpvPlatform
import com.nuvio.app.features.player.desktop.*
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.*

/** Delays engine publication while using the runtime, controller and production subtitle wrapper. */
@RunWith(Parameterized::class)
class CaptionReplayControllerOrderingTest(private val ordering: String) {
    @Test
    fun subtitleChoiceSurvivesDelayedEnginePublication() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val pending = CompletableDeferred<Unit>()
        val entered = CountDownLatch(1)
        val added = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val loads = AtomicInteger()
        val queued = java.util.concurrent.ConcurrentLinkedQueue<() -> Unit>()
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
            publish()
            if (ordering != "pending addon restore with sync") {
                assertEquals(4, engineSelection, "replay must show an available track while a chosen add-on loads")
            }
            assertTrue(runtime.subtitlesVisible)
            val id = requireNotNull(runtime.captionReplay.requestId)
            runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 90_000, seekSerial = 1, completedReplaySeekId = id))
            assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)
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
            publish()
            assertEquals(-1, runtime.selectedSubtitleIndex)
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

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun orderings() = listOf("subtitle menu command", "subtitle menu action", "subtitle menu event", "external failure", "visibility key",
            "pending addon", "pending addon not started", "pending addon finishes during replay", "pending addon visible", "pending addon restore with sync", "pending addon add queued before restore")
    }
}
