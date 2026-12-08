package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.*
import com.nuvio.app.features.autosync.*
import kotlinx.coroutines.*
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import kotlin.test.*

class CaptionReplayNativeSeekTest {
    @Test
    fun withinToleranceRestoresTheRealExternalTrackWithoutATrackRefresh() {
        val subtitle = Files.createTempFile("caption-sync-restored-", ".srt").toFile()
        val body = "1\n00:00:00,000 --> 00:00:02,000\nLine\n"
        subtitle.writeText(body)
        AutoSyncPreferencesRepository.ensureLoaded()
        val oldTolerance = AutoSyncPreferencesRepository.syncToleranceMs.value
        AutoSyncPreferencesRepository.setSyncToleranceMs(100)
        try {
            withNativePlayer(resolveSubtitle = { _, _, _ -> subtitle.toURI().toString() }) { base, _ ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val finishAnalysis = CompletableDeferred<Unit>()
                val addon = AddonSubtitle("chosen", "https://example.invalid/chosen.srt", "en", "English", "Test")
                val coordinator = AutoSyncMpvCoordinator(scope, "https://example.invalid/video", emptyMap(), { emptyMap() }, { "en" },
                    object : AutoSyncMpvPlatform {
                        override suspend fun writeSubtitleFile(fileName: String, stalePrefix: String, content: String): String? =
                            error("a result within tolerance must not write a file")
                        override fun showMessage(text: String) = Unit
                    }, analyzeTimeline = {
                        finishAnalysis.await()
                        AutoSyncResolvedTimeline(addon.url, emptyMap(), body,
                            AutoSyncTimelineRetimeResult(
                                cues = listOf(AutoSyncRetimedCue(0, 2000, 0, 2000)), groups = emptyList(),
                                targetCoverage = 1.0, referenceCoverage = 1.0, skippedTargetCues = 0, skippedReferenceCues = 0,
                                longestTargetSkipRun = 0, averageGroupCost = 0.0, oneToOneGroups = 1, oneToTwoGroups = 0,
                                twoToOneGroups = 0, oneToThreeGroups = 0, threeToOneGroups = 0, twoToTwoGroups = 0,
                                confident = true))
                    })
                val controller = coordinator.wrap(base) { _, _ -> error("a result within tolerance must keep its file") }
                val runtime = captionReplayRuntimeForTest(controller, scope, "")
                try {
                    base.seekTo(1_600)
                    awaitNative { base.snapshot().positionMs >= 1_500 }
                    onWindowThread {
                        runtime.addonSubtitles = listOf(addon)
                        runtime.selectedAddonSubtitleId = addon.selectionKey
                        runtime.useCustomSubtitles = true
                        runtime.subtitleDelayMs = 250
                        runtime.configureAutoSyncController(controller)
                        controller.setSubtitleUriWithSelectedAutoSync(addon.url)
                    }
                    awaitNative { base.getSubtitleTracks().any { it.isSelected && it.isExternal } && controller.captionReplaySubtitleSelectionConfirmed }
                    onWindowThread {
                        runtime.playbackSnapshot = base.snapshot()
                        runtime.subtitleTracks = controller.getSubtitleTracks()
                        runtime.replayMissedLineWithCaptions()
                        runtime.seekProgressSyncJob?.cancel()
                    }
                    awaitNative { base.getSubtitleTracks().any { it.isSelected && !it.isExternal } }
                    onWindowThread { finishAnalysis.complete(Unit) }
                    // No refresh is allowed to repair selection on behalf of the result callback.
                    awaitNative { base.getSubtitleTracks().any { it.isSelected && it.isExternal } && controller.captionReplaySubtitleSelectionConfirmed }
                    onWindowThread {
                        assertFalse(runtime.captionReplayHolding)
                        assertEquals(0, runtime.subtitleDelayMs)
                        assertFalse(runtime.subtitlesVisible)
                        runtime.refreshTracks()
                        assertFalse(runtime.subtitleSelectionOwnedByApp)
                    }
                } finally { runtime.endCaptionReplay(restore = true); coordinator.dispose(); scope.cancel() }
            }
        } finally { AutoSyncPreferencesRepository.setSyncToleranceMs(oldTolerance); subtitle.delete() }
    }

    @Test
    fun subtitleChangesSyncControlsOnTheOwnedUiQueue() = withNativePlayer { controller, handle ->
        val before = NativePlayerBridge.controlsSyncQueueCountsForTest(handle)[0]
        controller.selectSubtitleTrack(-1)
        awaitNative { NativePlayerBridge.controlsSyncQueueCountsForTest(handle)[0] > before }
        assertEquals(0L, NativePlayerBridge.controlsSyncQueueCountsForTest(handle)[1],
            "headless controls must use the same queue boundary as production")
    }

    @Test
    fun restoredOffSurvivesRealTrackPublicationThroughEveryRoute() {
        for (route in listOf("menu", "failure", "visibility")) withNativePlayer { controller, _ ->
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
            val runtime = captionReplayRuntimeForTest(controller, scope, "")
            try {
                controller.selectSubtitleTrack(-1)
                controller.seekTo(1_600)
                awaitNative { controller.snapshot().positionMs >= 1_500 && controller.getSubtitleTracks().none { it.isSelected } }
                onWindowThread {
                    runtime.subtitleTracks = controller.getSubtitleTracks()
                    runtime.playbackSnapshot = controller.snapshot()
                    runtime.configureExternalSubtitleFailureListener(controller)
                    runtime.replayMissedLineWithCaptions()
                    runtime.seekProgressSyncJob?.cancel()
                }
                awaitNative { controller.getSubtitleTracks().any { it.isSelected } }
                onWindowThread {
                    when (route) {
                        "menu" -> runtime.handlePlayerControllerCommand(PlayerCommand.Subtitles)
                        "visibility" -> runtime.handlePlayerControlsEvent("toggleSubtitles", 0.0)
                        else -> {
                            val callback = controller.javaClass.getDeclaredField("onExternalSubtitleLoadFailed").also { it.isAccessible = true }.get(controller)
                            @Suppress("UNCHECKED_CAST")
                            (callback as (String) -> Unit)("https://example.invalid/missing.srt")
                        }
                    }
                    runtime.refreshTracks()
                    assertEquals(-1, runtime.selectedSubtitleIndex, route)
                }
                awaitNative { controller.getSubtitleTracks().none { it.isSelected } && controller.captionReplaySubtitleSelectionConfirmed }
                onWindowThread {
                    runtime.refreshTracks()
                    assertEquals(-1, runtime.selectedSubtitleIndex, route)
                    assertFalse(runtime.subtitlesVisible)
                    assertFalse(runtime.subtitleSelectionOwnedByApp, "native restoration must release ownership")
                    runtime.showSubtitleModal = false
                    runtime.handlePlayerControlsEvent("toggleSubtitles", 0.0)
                }
                awaitNative { controller.getSubtitleTracks().any { it.isSelected } }
            } finally { runtime.endCaptionReplay(restore = true); scope.cancel() }
        }
    }

    @Test
    fun aPendingFileRestoresThroughTheRealNativeControllerAndSyncWrapper() {
        val subtitle = Files.createTempFile("caption-restored-", ".srt").toFile()
        subtitle.writeText("1\n00:00:00,000 --> 00:00:02,000\nLine\n")
        val gate = CompletableDeferred<Unit>()
        val entered = CountDownLatch(1)
        val loads = java.util.concurrent.atomic.AtomicInteger()
        try {
            withNativePlayer(resolveSubtitle = { _, _, _ -> loads.incrementAndGet(); entered.countDown(); gate.await(); subtitle.toURI().toString() }) { base, _ ->
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
                val coordinator = AutoSyncMpvCoordinator(scope, "file:/local", emptyMap(), { emptyMap() }, { "en" },
                    object : AutoSyncMpvPlatform {
                        override suspend fun writeSubtitleFile(fileName: String, stalePrefix: String, content: String): String? = null
                        override fun showMessage(text: String) = Unit
                    })
                val controller = coordinator.wrap(base) { _, path -> base.setSubtitleUri(path) }
                val runtime = captionReplayRuntimeForTest(controller, scope, "")
                try {
                    base.seekTo(1_600)
                    awaitNative { base.snapshot().positionMs >= 1_500 }
                    val addon = AddonSubtitle("chosen", "https://example.invalid/chosen.srt", "en", "English", "Test")
                    onWindowThread {
                        runtime.addonSubtitles = listOf(addon)
                        runtime.handlePlayerControlsEvent("selectAddonSubtitle", 0.0)
                        runtime.handlePlayerControlsEvent("subtitleVisibility", 0.0)
                    }
                    assertTrue(entered.await(2, TimeUnit.SECONDS))
                    onWindowThread {
                        runtime.playbackSnapshot = base.snapshot()
                        runtime.subtitleTracks = controller.getSubtitleTracks()
                        runtime.replayMissedLineWithCaptions()
                        runtime.seekProgressSyncJob?.cancel()
                    }
                    awaitNative { base.getSubtitleTracks().any { it.isSelected && !it.isExternal } }
                    onWindowThread { runtime.handlePlayerControllerCommand(PlayerCommand.Subtitles) }
                    awaitNative { base.getSubtitleTracks().none { it.isSelected } }
                    gate.complete(Unit)
                    awaitNative { controller.externalSubtitleAttachment()?.loadedTrackIndex?.let { it >= 0 } == true }
                    onWindowThread { runtime.refreshTracks() }
                    awaitNative { base.getSubtitleTracks().any { it.isSelected && it.isExternal } }
                    assertEquals(1, loads.get())
                    assertEquals(addon.selectionKey, runtime.selectedAddonSubtitleId)
                    assertTrue(runtime.useCustomSubtitles)
                    assertFalse(runtime.subtitlesVisible)
                    assertEquals(addon.url, controller.externalSubtitleAttachment()?.url)
                } finally { gate.complete(Unit); runtime.endCaptionReplay(restore = true); coordinator.dispose(); scope.cancel() }
            }
        } finally { gate.complete(Unit); subtitle.delete() }
    }

    @Test
    fun each_replay_seek_is_confirmed_by_its_own_native_command() {
        assumeTrue(DesktopHostOs.current == DesktopHostOs.MACOS)
        val media = Files.createTempFile("caption-replay-seek-", ".mkv").toFile()
        writePlayerMetadataFixture(media)
        val disposed = CountDownLatch(1)
        val backend = object : NativePlayerBackend by RealNativePlayerBackend {}
        val controller = NativePlayerController(NativePlayerHost(), backend = backend,
            nativeCreate = { _, source, headers, play, position, _, _, _, _, sink ->
                NativePlayerBridge.createHeadlessMacosForTest(source, headers, play, position, true, sink)
            },
            nativeDispose = { RealNativePlayerBackend.dispose(it); disposed.countDown() },
            isHostDisplayable = { true }, resolveHostView = { 1L }, startupIsOffline = { false })
        fun awaitSample(condition: (PlayerPlaybackSnapshot) -> Boolean): PlayerPlaybackSnapshot {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
            var sample = controller.snapshot()
            while (!condition(sample) && System.nanoTime() < deadline) {
                Thread.sleep(10)
                sample = controller.snapshot()
            }
            assertTrue(condition(sample), "native seek sample: $sample")
            return sample
        }
        try {
            controller.attach(media.toURI().toString(), emptyMap(), false, 0L, 2, false) { if (it != null) error(it) }
            awaitSample { !it.isLoading && it.durationMs > 0 }
            controller.seekTo(1_600)
            awaitSample { it.positionMs >= 1_500 }
            controller.seekToForCaptionReplay(600, 41)
            val first = awaitSample { it.completedReplaySeekId == 41L }
            assertTrue(first.positionMs in 500L..1_000L, "first landing: $first")
            controller.seekByForCaptionReplay(-400, 42)
            val second = awaitSample { it.completedReplaySeekId == 42L }
            assertTrue(second.seekSerial > first.seekSerial)
            assertTrue(second.positionMs <= 500, "second landing: $second")
            // Superseding commands must invalidate both a pending and an active replay.
            controller.seekToForCaptionReplay(0, 43)
            controller.seekTo(2_000)
            awaitSample { it.seekSerial > second.seekSerial && it.positionMs >= 1_900 && it.completedReplaySeekId == 0L }
            controller.seekToForCaptionReplay(600, 44)
            controller.seekToForCaptionReplay(0, 45)
            awaitSample { it.completedReplaySeekId == 45L && it.positionMs <= 1_000 }
            // A short playing replay must confirm its landing even between regular polls.
            controller.seekTo(600)
            awaitSample { it.positionMs in 550L..650L && it.completedReplaySeekId == 0L }
            controller.seekByForCaptionReplay(-600, 46)
            controller.play()
            awaitSample { it.completedReplaySeekId == 46L }
        } finally {
            controller.dispose()
            assertTrue(disposed.await(5, TimeUnit.SECONDS))
            media.delete()
        }
    }

    @Test
    fun failed_position_polls_cannot_confirm_a_replay_or_replace_the_playhead_with_zero() = withNativePlayer { controller, handle ->
        controller.seekTo(1_600)
        awaitNative { controller.snapshot().positionMs >= 1_500 }
        NativePlayerBridge.setPositionReadFailureForTest(handle, true)
        val before = NativePlayerBridge.failedPositionPollsForTest(handle)
        controller.seekToForCaptionReplay(600, 71)
        awaitNative { NativePlayerBridge.failedPositionPollsForTest(handle) >= before + 2 }
        val failedRead = controller.snapshot()
        assertEquals(0, failedRead.completedReplaySeekId)
        assertTrue(failedRead.positionMs >= 500, "an unavailable position must keep the last valid playhead")
        NativePlayerBridge.setPositionReadFailureForTest(handle, false)
        awaitNative { controller.snapshot().completedReplaySeekId == 71L }
    }

    @Test
    fun native_cancellation_reaches_a_pending_owner_while_paused_and_keeps_newer_requests() = withNativePlayer { controller, handle ->
        NativePlayerBridge.setPositionReadFailureForTest(handle, true)
        val owner = CaptionReplayMachine()
        val saved = CaptionReplayChoice(builtInIndex = 0, visible = false, delayMs = 250, styleStamp = "serif")
        val choice = java.util.concurrent.atomic.AtomicReference(saved.copy(visible = true))
        val cancellations = java.util.concurrent.LinkedBlockingQueue<Long>()
        var firstId = 0L
        var secondId = 0L
        onWindowThread {
            controller.setControlCallbacks(onAction = { false }, onScrubChange = { false }, onScrubFinished = { false },
                onEvent = { type, value ->
                    if (type == "replaySeekCancelled") {
                        val id = value.toLong()
                        owner.cancelSeek(id)?.let { choice.set(it); owner.restored() }
                        cancellations.offer(id)
                        true
                    } else false
                })
            val window = CaptionReplayWindow(saved, restoreAtPositionMs = 1_600, temporaryTrackIndex = 0, seekTargetMs = 600)
            owner.request(window, controller.snapshot(), needsAcknowledgement = true)
            firstId = requireNotNull(owner.requestId)
            controller.seekToForCaptionReplay(600, firstId)
            owner.request(window.copy(seekTargetMs = 0), controller.snapshot(), needsAcknowledgement = true)
            secondId = requireNotNull(owner.requestId)
            controller.seekToForCaptionReplay(0, secondId)
        }
        assertEquals(firstId, cancellations.poll(5, TimeUnit.SECONDS))
        onWindowThread { assertEquals(secondId, owner.requestId) }
        // This is the same native seek path used by play-at-end and media keys.
        controller.seekTo(0)
        assertEquals(secondId, cancellations.poll(5, TimeUnit.SECONDS))
        onWindowThread { assertEquals(CaptionReplayState.Idle, owner.state) }
        assertEquals(saved, choice.get())
        assertEquals(secondId, controller.snapshot().cancelledReplaySeekId)
        assertFalse(controller.snapshot().isPlaying)
    }

    @Test
    fun replay_from_eof_stays_active_at_the_paused_mini_player_landing_and_ends_at_the_next_eof() = withNativePlayer { controller, handle ->
        val duration = controller.snapshot().durationMs
        controller.seekTo((duration - 300).coerceAtLeast(0))
        controller.play()
        awaitNative { controller.snapshot().isEnded && !controller.snapshot().isLoading }
        controller.pause()
        NativePlayerBridge.setMiniPlayerMode(handle, true)
        awaitNative { NativePlayerBridge.activeSyncTimerIntervalSecondsForTest(handle) == 0.0 }
        val owner = CaptionReplayMachine()
        val saved = CaptionReplayChoice(builtInIndex = 0, visible = false, delayMs = 250, styleStamp = "serif")
        val restored = java.util.concurrent.atomic.AtomicReference<CaptionReplayChoice?>()
        val finished = CountDownLatch(1)
        var id = 0L
        onWindowThread {
            owner.request(CaptionReplayWindow(saved, duration, 0, (duration - 1_000).coerceAtLeast(0)),
                controller.snapshot(), needsAcknowledgement = true)
            id = requireNotNull(owner.requestId)
            controller.setControlCallbacks(onAction = { false }, onScrubChange = { false }, onScrubFinished = { false },
                onEvent = { type, value ->
                    if (type == "replaySeekCancelled") {
                        owner.cancelSeek(value.toLong())?.let { restored.set(it); owner.restored(); finished.countDown() }
                        true
                    } else false
                })
            controller.seekToForCaptionReplay((duration - 1_000).coerceAtLeast(0), id)
        }
        awaitNative { controller.snapshot().completedReplaySeekId == id }
        val landing = controller.snapshot()
        assertTrue(landing.positionMs < duration)
        assertFalse(landing.isEnded, "the rewind landing must retire the previous EOF")
        onWindowThread {
            assertNull(owner.sample(landing))
            assertTrue(owner.state is CaptionReplayState.WindowActive)
        }
        assertNull(restored.get())
        assertEquals(0.0, NativePlayerBridge.activeSyncTimerIntervalSecondsForTest(handle))
        controller.play()
        assertTrue(finished.await(8, TimeUnit.SECONDS), "a new EOF must end the active replay without a position poll")
        onWindowThread { assertEquals(CaptionReplayState.Idle, owner.state) }
        assertEquals(saved, restored.get())
        assertTrue(controller.snapshot().isEnded)
    }

    @Test
    fun nativeLandingOrderingsReachTheRealStateMachine() = withNativePlayer { _, handle ->
        val cases = listOf(
            Triple("preseek control sync", 90_000L, 90_300L),
            Triple("EOF overshoot", 590_000L, 590_300L),
            Triple("first frame beyond zero", 0L, 300L),
            Triple("short first second", 0L, 80L),
            Triple("repeated zero and four times speed", 0L, 700L),
        )
        val failures = mutableListOf<String>()
        fun expect(value: Boolean, message: String) { if (!value) failures += message }
        for ((name, target, landing) in cases) {
            val machine = CaptionReplayMachine { 1_000 }
            val saved = CaptionReplayChoice(visible = false)
            val mark = if (target == 590_000L) 600_000L else 100_000L
            machine.request(CaptionReplayWindow(saved, mark, 0, target),
                PlayerPlaybackSnapshot(durationMs = 600_000), needsAcknowledgement = true)
            val id = requireNotNull(machine.requestId)
            val before = NativePlayerBridge.replayLandingForTest(handle, target, mark, id, 0)
            expect(target == before[0], "$name replaced target $target with ${before[0]} before its reply")
            expect(before[2] == 0L, "$name completed without a reply")
            expect(machine.sample(PlayerPlaybackSnapshot(positionMs = before[0], completedReplaySeekId = before[2], seekSerial = before[1])) == null, "$name restored before landing")
            expect(machine.state is CaptionReplayState.SeekRequested, "$name left the pending state before its reply")
            val reply = NativePlayerBridge.replayLandingForTest(handle, target, mark, id, 1)
            expect(reply[2] == 0L && reply[0] == target, "$name confirmed on acceptance before the seek started")
            val oldRestart = NativePlayerBridge.replayLandingForTest(handle, target, mark, id, 3)
            expect(oldRestart[2] == 0L, "$name accepted a restart from the previous seek")
            NativePlayerBridge.replayLandingForTest(handle, target, mark, id, 2)
            val after = NativePlayerBridge.replayLandingForTest(handle, target, landing, id, 3)
            expect(id == after[2], "$name rejected its own restart at position $landing")
            expect(machine.sample(PlayerPlaybackSnapshot(positionMs = after[0], completedReplaySeekId = after[2], seekSerial = after[1])) == null, "$name restored at the landing")
            expect(machine.state is CaptionReplayState.WindowActive, "$name never activated")
            expect(saved == machine.sample(PlayerPlaybackSnapshot(positionMs = mark, completedReplaySeekId = after[2], seekSerial = after[1])), "$name never restored at its mark")
            machine.restored()
            expect(machine.state == CaptionReplayState.Idle, "$name left a window open")
        }
        assertTrue(failures.isEmpty(), failures.joinToString("\n"))
    }

    @Test
    fun callsAfterNativeShutdownAreRefusedWhileTheObjectIsStillOwned() = withNativePlayer { controller, handle ->
        controller.seekTo(1_600)
        awaitNative { controller.snapshot().positionMs >= 1_500 }
        NativePlayerBridge.shutdownForTest(handle)
        assertEquals(listOf(0L, 0L, 0L, 0L, 0L), NativePlayerBridge.positionSample(handle).toList())
        val before = NativePlayerBridge.positionSample(handle).toList()
        controller.seekToForCaptionReplay(100, 801)
        controller.seekByForCaptionReplay(-100, 802)
        controller.setSubtitleVisible(false)
        NativePlayerBridge.replayLandingForTest(handle, 0, 1_000, 803, 3)
        assertEquals(before, NativePlayerBridge.positionSample(handle).toList())
    }

    @Test
    fun repeatedRewindsAtZeroConfirmWhilePausedAndAtFourTimesSpeed() = withNativePlayer { controller, _ ->
        controller.seekToForCaptionReplay(0, 901)
        awaitNative { controller.snapshot().completedReplaySeekId == 901L }
        controller.seekByForCaptionReplay(-10_000, 902)
        awaitNative { controller.snapshot().completedReplaySeekId == 902L }
        controller.setPlaybackSpeed(4f)
        controller.play()
        controller.seekByForCaptionReplay(-10_000, 903)
        awaitNative { controller.snapshot().completedReplaySeekId == 903L }
    }

    private fun onWindowThread(block: () -> Unit) {
        javax.swing.SwingUtilities.invokeAndWait { block() }
    }

    private fun withNativePlayer(
        resolveSubtitle: suspend (String, Map<String, String>, String?) -> String? = SubtitleStartupCoordinator::resolvePlayableLocalSubtitle,
        test: (NativePlayerController, Long) -> Unit,
    ) {
        assumeTrue(DesktopHostOs.current == DesktopHostOs.MACOS)
        val media = Files.createTempFile("caption-replay-order-", ".mkv").toFile()
        writePlayerMetadataFixture(media)
        val disposed = CountDownLatch(1)
        val nativeHandle = java.util.concurrent.atomic.AtomicLong()
        val backend = object : NativePlayerBackend by RealNativePlayerBackend {}
        val controller = NativePlayerController(NativePlayerHost(), backend = backend,
            nativeCreate = { _, source, headers, play, position, _, _, _, _, sink ->
                NativePlayerBridge.createHeadlessMacosForTest(source, headers, play, position, true, sink).also(nativeHandle::set)
            },
            nativeDispose = { RealNativePlayerBackend.dispose(it); disposed.countDown() },
            isHostDisplayable = { true }, resolveHostView = { 1L }, startupIsOffline = { false },
            resolvePlayableLocalSubtitle = resolveSubtitle)
        try {
            controller.attach(media.toURI().toString(), emptyMap(), false, 0L, 2, false) { if (it != null) error(it) }
            awaitNative { !controller.snapshot().isLoading && controller.snapshot().durationMs > 0 }
            test(controller, nativeHandle.get())
        } finally {
            controller.dispose()
            assertTrue(disposed.await(5, TimeUnit.SECONDS))
            media.delete()
        }
    }

    private fun awaitNative(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(condition())
    }

}
