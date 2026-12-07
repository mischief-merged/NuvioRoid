package com.nuvio.app.features.player.desktop

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.*

class CaptionReplaySubtitleLoadTest {
    @Test
    fun restoringTheSamePendingAddressKeepsTheOriginalLoadAndVisibility() {
        val file = Files.createTempFile("caption-pending-", ".srt").toFile()
        file.writeText("1\n00:00:01,000 --> 00:00:02,000\nLine\n")
        val entered = CountDownLatch(1)
        val second = CountDownLatch(1)
        val added = CountDownLatch(1)
        val gate = CompletableDeferred<Unit>()
        val resolves = AtomicInteger()
        val visibility = java.util.Collections.synchronizedList(mutableListOf<Boolean>())
        val publishedPath = java.util.concurrent.atomic.AtomicReference("/previous.srt")
        val backend = object : NativePlayerBackend by NoOpNativePlayerBackend {
            override fun subtitleTracksJson(handle: Long) =
                """[{"index":7,"id":"7","externalFilename":"${publishedPath.get()}","selected":true}]"""
            override fun addSubtitleTrack(handle: Long, url: String, title: String, language: String, select: Boolean) {
                assertEquals(file.absolutePath, url)
                assertTrue(select)
                publishedPath.set(url)
                added.countDown()
            }
            override fun setSubtitleVisible(handle: Long, visible: Boolean) { visibility += visible }
        }
        val disposed = CountDownLatch(1)
        val controller = NativePlayerController(NativePlayerHost(), backend = backend, nativeDispose = { disposed.countDown() },
            resolvePlayableLocalSubtitle = { _, _, _ ->
                if (resolves.incrementAndGet() == 1) entered.countDown() else second.countDown()
                gate.await()
                file.toURI().toString()
            })
        controller.assignNativeHandleForTest(42)
        try {
            val url = "https://example.invalid/chosen.srt"
            controller.setSubtitleUri(url)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(url, controller.externalSubtitleAttachment()?.url)
            assertEquals(-1, controller.externalSubtitleAttachment()?.loadedTrackIndex)
            controller.setSubtitleVisible(true)
            controller.setSubtitleUri(url)
            controller.setSubtitleVisible(false)
            assertFalse(second.await(200, TimeUnit.MILLISECONDS), "restoring the address must not restart its load")
            gate.complete(Unit)
            assertTrue(added.await(2, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (controller.externalSubtitleAttachment()?.loadedTrackIndex != 7 && System.nanoTime() < deadline) Thread.sleep(10)
            assertEquals(7, controller.externalSubtitleAttachment()?.loadedTrackIndex)
            assertEquals(url, controller.externalSubtitleAttachment()?.url)
            assertEquals(1, resolves.get())
            assertEquals(listOf(true, false), visibility.toList())
        } finally {
            gate.complete(Unit)
            controller.dispose()
            assertTrue(disposed.await(2, TimeUnit.SECONDS))
            file.delete()
        }
    }
}
