package com.nuvio.app.controller

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.focusable
import androidx.compose.runtime.snapshots.Snapshot
import com.nuvio.app.core.ui.nuvioFocusBorder
import java.awt.EventQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeyboardFocusSnapshotTest {
    @get:Rule val compose = createComposeRule()

    @Test fun polling_writes_are_applied_on_the_ui_thread_and_invalidate_the_draw() {
        val armedDraws = AtomicInteger()
        compose.setContent {
            Box(Modifier.size(120.dp).background(Color.Gray).drawWithContent {
                if (KeyboardFocus.armed) armedDraws.incrementAndGet()
                drawContent()
            }.nuvioFocusBorder(androidx.compose.ui.graphics.RectangleShape)
                .focusable().testTag("focus"))
        }
        compose.runOnIdle { KeyboardFocus.disarm() }
        compose.onNodeWithTag("focus").requestFocus()
        assertFalse(hasRing())
        val offThreadWrites = CopyOnWriteArrayList<String>()
        val observer = Snapshot.registerGlobalWriteObserver {
            if (!EventQueue.isDispatchThread()) offThreadWrites += Thread.currentThread().name
        }
        try {
            val poller = thread(name = "focus-poll-test") {
                repeat(500) { ControllerManager.notifyControllerInput(); Thread.yield() }
            }
            repeat(30) { compose.runOnIdle { KeyboardFocus.disarm(); hasArmedRead() } }
            poller.join(5_000)
            assertFalse(poller.isAlive)
            compose.runOnIdle { KeyboardFocus.disarm() }
            compose.waitForIdle()
            assertFalse(hasRing())
            val drawsBeforeFinalPoll = armedDraws.get()
            val finalPoll = thread(name = "focus-poll-test") { ControllerManager.notifyControllerInput() }
            finalPoll.join(5_000)
            compose.waitUntil(5_000) { armedDraws.get() > drawsBeforeFinalPoll }
            compose.waitForIdle()
            assertTrue(hasRing(), "polling did not invalidate the focus drawing")
            assertTrue(offThreadWrites.isEmpty(), "Compose state written off the UI thread: $offThreadWrites")
        } finally {
            observer.dispose()
            compose.runOnIdle { ControllerManager.forceDeactivateController() }
        }
    }

    private fun hasArmedRead(): Boolean = KeyboardFocus.armed

    private fun hasRing(): Boolean {
        val pixels = compose.onNodeWithTag("focus").captureToImage().toPixelMap()
        return (0 until minOf(8, pixels.width)).any { x ->
            val c = pixels[x, pixels.height / 2]
            c.red > 0.9f && c.green > 0.9f && c.blue > 0.9f
        }
    }
}
