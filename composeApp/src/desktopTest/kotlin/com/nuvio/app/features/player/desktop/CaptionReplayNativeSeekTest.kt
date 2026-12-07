package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.PlayerPlaybackSnapshot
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
}
