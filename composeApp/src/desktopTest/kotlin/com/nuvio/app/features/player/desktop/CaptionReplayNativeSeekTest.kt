package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.PlayerPlaybackSnapshot
import com.nuvio.app.features.player.CaptionReplayMachine
import com.nuvio.app.features.player.CaptionReplayState
import com.nuvio.app.features.player.CaptionReplayWindow
import com.nuvio.app.features.player.CaptionReplayChoice
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assume.assumeTrue
import kotlin.test.*

class CaptionReplayNativeSeekTest {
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
            assertTrue(first.positionMs <= 1_600)
            controller.seekByForCaptionReplay(-400, 42)
            val second = awaitSample { it.completedReplaySeekId == 42L }
            assertTrue(second.seekSerial > first.seekSerial)
            assertTrue(second.positionMs <= 1_200)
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

    private fun onWindowThread(block: () -> Unit) {
        javax.swing.SwingUtilities.invokeAndWait { block() }
    }

    private fun withNativePlayer(test: (NativePlayerController, Long) -> Unit) {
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
            isHostDisplayable = { true }, resolveHostView = { 1L }, startupIsOffline = { false })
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
