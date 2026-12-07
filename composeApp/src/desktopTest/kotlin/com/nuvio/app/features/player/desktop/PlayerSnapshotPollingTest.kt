package com.nuvio.app.features.player.desktop

import com.nuvio.app.features.player.readDesktopPlayerSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.swing.Swing
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities
import kotlin.test.*

class PlayerSnapshotPollingTest {
    @Test
    fun native_snapshot_reads_run_off_the_window_thread() = runBlocking {
        var readOnWindow = false
        val backend = object : NativePlayerBackend by NoOpNativePlayerBackend {
            override fun positionSample(handle: Long): LongArray {
                readOnWindow = SwingUtilities.isEventDispatchThread()
                return longArrayOf(250L, 0L)
            }
        }
        val controller = NativePlayerController(NativePlayerHost(), backend = backend,
            isHostDisplayable = { false }, nativeDispose = {})
        controller.assignNativeHandleForTest(1L)
        try {
            val snapshot = kotlinx.coroutines.withContext(Dispatchers.Swing) {
                readDesktopPlayerSnapshot(controller, false)
            }
            assertEquals(250L, snapshot.positionMs)
            assertFalse(readOnWindow)
        } finally { controller.dispose() }
    }

    @Test
    fun disposal_waits_for_an_in_flight_snapshot() {
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val backend = object : NativePlayerBackend by NoOpNativePlayerBackend {
            override fun positionSample(handle: Long): LongArray {
                entered.countDown()
                finish.await(5, TimeUnit.SECONDS)
                return longArrayOf(250L, 0L)
            }
        }
        val controller = NativePlayerController(NativePlayerHost(), backend = backend,
            isHostDisplayable = { false }, nativeDispose = { disposed.countDown() })
        controller.assignNativeHandleForTest(1L)
        val reader = Thread { controller.snapshot(false) }
        try {
            reader.start()
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            controller.dispose()
            assertFalse(disposed.await(200, TimeUnit.MILLISECONDS), "disposed while a getter still used the handle")
            finish.countDown()
            assertTrue(disposed.await(2, TimeUnit.SECONDS))
        } finally { finish.countDown(); reader.join(2_000); controller.dispose() }
    }
}
