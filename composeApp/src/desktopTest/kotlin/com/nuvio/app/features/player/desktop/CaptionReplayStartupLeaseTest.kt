package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.StartupSubtitleSelection
import com.nuvio.app.features.streams.StreamSubtitle
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.concurrent.thread
import kotlin.test.*

class CaptionReplayStartupLeaseTest {
    @Test
    fun anOffThreadSubtitleUpdateLeasesAnAlreadyPublishedPlayer() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val file = Files.createTempFile("caption-startup-", ".srt").toFile()
        file.writeText("1\n00:00:01,000 --> 00:00:02,000\nLine\n")
        val backend = object : NativePlayerBackend by NoOpNativePlayerBackend {
            override fun configureStartupSubtitles(handle: Long, urls: Array<String>, titles: Array<String>, languages: Array<String>,
                selectedIndex: Int, disableAutoSelect: Boolean) {
                entered.countDown()
                check(finish.await(5, TimeUnit.SECONDS))
            }
        }
        val controller = NativePlayerController(NativePlayerHost(), backend = backend,
            nativeCreate = { _, _, _, _, _, _, _, _, _, _, _, _ -> 42 }, nativeDispose = { disposed.countDown() },
            isHostDisplayable = { true }, resolveHostView = { 1 }, startupIsOffline = { false })
        var worker: Thread? = null
        try {
            val source = "https://example.invalid/video"
            controller.attach(source, emptyMap(), "", false, 0, null, 2, false) {}
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            val handle = controller.javaClass.getDeclaredField("handle").also { it.isAccessible = true }
            while (handle.getLong(controller) != 42L && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(42L, handle.getLong(controller))
            SwingUtilities.invokeAndWait {}
            worker = thread {
                controller.applyStartupSubtitlesIfNeeded(source,
                    listOf(StreamSubtitle(url = file.toURI().toString(), language = "en", name = "English")),
                    StartupSubtitleSelection(selectedUrl = file.toURI().toString()))
            }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            controller.dispose()
            assertFalse(disposed.await(150, TimeUnit.MILLISECONDS), "an update on a live handle must hold a lease")
        } finally {
            finish.countDown()
            worker?.join(2_000)
            controller.dispose()
            assertTrue(disposed.await(3, TimeUnit.SECONDS))
            file.delete()
        }
    }
}
