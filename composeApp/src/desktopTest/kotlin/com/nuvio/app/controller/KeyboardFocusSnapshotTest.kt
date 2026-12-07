package com.nuvio.app.controller

import androidx.compose.runtime.snapshots.Snapshot
import java.awt.EventQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeyboardFocusSnapshotTest {
    @Test fun polling_and_pointer_writes_publish_through_the_snapshot_system() {
        val start = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        val worker = thread(name = "focus-poll-test") {
            try {
                check(start.await(5, TimeUnit.SECONDS))
                repeat(500) { KeyboardFocus.arm(); Thread.yield() }
            } catch (error: Throwable) { failure.set(error) }
        }
        start.countDown()
        repeat(500) { EventQueue.invokeAndWait { KeyboardFocus.disarm() } }
        worker.join(5_000)
        assertFalse(worker.isAlive)
        assertNull(failure.get())
        EventQueue.invokeAndWait { KeyboardFocus.disarm() }
        Snapshot.sendApplyNotifications()
        val snapshot = Snapshot.takeSnapshot()
        try { assertFalse(snapshot.enter { KeyboardFocus.armed }) } finally { snapshot.dispose() }
        val lastArm = thread { KeyboardFocus.arm() }
        lastArm.join(5_000)
        assertFalse(lastArm.isAlive)
        Snapshot.sendApplyNotifications()
        assertTrue(KeyboardFocus.armed)
        ControllerManager.forceDeactivateController()
    }
}
