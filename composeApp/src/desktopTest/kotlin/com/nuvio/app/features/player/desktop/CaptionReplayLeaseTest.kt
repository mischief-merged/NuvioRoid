package com.nuvio.app.features.player.desktop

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
        }
        val controller = NativePlayerController(NativePlayerHost(), backend = backend, nativeDispose = { disposed.countDown() })
        controller.assignNativeHandleForTest(42)
        fun invoke() {
            when (operation) {
                "absolute seek" -> controller.seekToForCaptionReplay(0, 1)
                "relative seek" -> controller.seekByForCaptionReplay(-10_000, 1)
                "rewind without a window" -> controller.seekBy(-10_000)
                "seek without a window" -> controller.seekTo(0)
                "visibility" -> controller.setSubtitleVisible(false)
                "position" -> controller.snapshot(includeVideoSize = false)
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
        fun operations() = listOf("absolute seek", "relative seek", "visibility", "position", "rewind without a window", "seek without a window")
    }
}
