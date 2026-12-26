package com.nuvio.app.features.player.desktop

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.*
import org.junit.Assume.assumeTrue

class PlayerSnapshotTimingTest {
    @Test
    fun measure_one_real_native_snapshot_tick() {
        assumeTrue(DesktopHostOs.current == DesktopHostOs.MACOS)
        val media = Files.createTempFile("snapshot-timing-", ".mkv").toFile()
        writePlayerMetadataFixture(media)
        val disposed = CountDownLatch(1)
        val backend = object : NativePlayerBackend by RealNativePlayerBackend {}
        val controller = NativePlayerController(NativePlayerHost(), backend = backend,
            nativeCreate = { _, source, headers, _, play, position, _, _, _, _, _, sink ->
                NativePlayerBridge.createHeadlessMacosForTest(source, headers, play, position, true, sink)
            },
            nativeDispose = { RealNativePlayerBackend.dispose(it); disposed.countDown() },
            isHostDisplayable = { true }, resolveHostView = { 1L }, startupIsOffline = { false })
        try {
            controller.attach(media.toURI().toString(), emptyMap(), "", false, 0L, null, 2, false) { if (it != null) error(it) }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (controller.snapshot().isLoading && System.nanoTime() < deadline) Thread.sleep(10)
            assertFalse(controller.snapshot().isLoading)
            assertTrue(controller.snapshot().durationMs > 0L, "benchmark must read native media duration")
            repeat(100) { controller.snapshot() }
            val samples = LongArray(1_000) {
                val start = System.nanoTime()
                controller.snapshot()
                System.nanoTime() - start
            }.sorted()
            println("snapshot tick: mean=${samples.average() / 1_000_000.0} ms, median=${samples[500] / 1_000_000.0} ms, p95=${samples[950] / 1_000_000.0} ms; real native, headless, paused, worker thread")
        } finally {
            controller.dispose()
            assertTrue(disposed.await(5, TimeUnit.SECONDS))
            media.delete()
        }
    }
}
