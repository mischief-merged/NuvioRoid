package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.SubtitleStyleState
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.*
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

@RunWith(Parameterized::class)
class CaptionReplayLeaseTest(private val operation: String) {
    @Test
    fun disposeWaitsForTheNativeCallAndRejectsLaterCalls() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        var calls = 0
        fun use() { calls++; entered.countDown(); check(finish.await(5, TimeUnit.SECONDS)) }
        val backend = object : NativePlayerBackend by NoOpNativePlayerBackend {
            override fun seekTo(handle: Long, positionMs: Long) = use()
            override fun seekBy(handle: Long, offsetMs: Long) = use()
            override fun seekToForCaptionReplay(handle: Long, positionMs: Long, requestId: Long) = use()
            override fun seekByForCaptionReplay(handle: Long, offsetMs: Long, requestId: Long) = use()
            override fun setSubtitleVisible(handle: Long, visible: Boolean) = use()
            override fun positionSample(handle: Long): LongArray { use(); return longArrayOf(100) }
            override fun subtitleTracksJson(handle: Long) = """[{"index":4,"id":"4","externalFilename":"/caption.srt"}]"""
            override fun setSubtitleDelayMs(handle: Long, delayMs: Int) = use()
            override fun applySubtitleStyle(handle: Long, textColor: String, backgroundColor: String,
                outlineColor: String, outlineSize: Float, bold: Boolean, fontSize: Float, subPos: Int,
                useLibass: Boolean, stripSdh: Boolean) = use()
        }
        val controller = NativePlayerController(NativePlayerHost(), backend = backend, nativeDispose = { disposed.countDown() },
            resolveSubtitleFont = { "sans-serif" to "" })
        if (operation.endsWith("pending delay")) controller.setSubtitleDelayMs(250)
        if (operation.endsWith("pending style")) controller.applySubtitleStyle(SubtitleStyleState())
        controller.assignNativeHandleForTest(42)
        if (operation.startsWith("cached file")) {
            controller.javaClass.getDeclaredField("startupSelectedLocalPath").also { it.isAccessible = true; it.set(controller, "/caption.srt") }
            controller.javaClass.getDeclaredField("startupSelectedOriginalUrl").also { it.isAccessible = true; it.set(controller, "https://example.invalid/chosen.srt") }
        }
        fun invoke() {
            when (operation) {
                "absolute seek" -> controller.seekToForCaptionReplay(0, 1)
                "relative seek" -> controller.seekByForCaptionReplay(-10_000, 1)
                "rewind without a window" -> controller.seekBy(-10_000)
                "seek without a window" -> controller.seekTo(0)
                "visibility" -> controller.setSubtitleVisible(false)
                "position" -> controller.snapshot(includeVideoSize = false)
                "selection pending delay", "selection pending style" -> controller.selectSubtitleTrack(4)
                "clear pending delay", "clear pending style" -> controller.clearExternalSubtitleAndSelect(4)
                "direct delay" -> controller.setSubtitleDelayMs(250)
                "direct style" -> controller.applySubtitleStyle(SubtitleStyleState())
                "cached file pending delay", "cached file pending style" -> controller.setSubtitleUri("https://example.invalid/chosen.srt")
            }
        }
        val worker = thread { invoke() }
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            controller.dispose()
            assertFalse(disposed.await(150, TimeUnit.MILLISECONDS), operation)
        } finally {
            finish.countDown()
            worker.join(2_000)
        }
        assertTrue(disposed.await(2, TimeUnit.SECONDS))
        invoke()
        assertEquals(1, calls, "calls arriving after release must be refused")
    }

    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun operations() = listOf("absolute seek", "relative seek", "visibility", "position", "rewind without a window", "seek without a window",
            "selection pending delay", "selection pending style", "clear pending delay", "clear pending style", "direct delay", "direct style", "cached file pending delay", "cached file pending style")
    }
}
