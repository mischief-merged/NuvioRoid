package com.nuvio.app.features.player

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import org.junit.Rule
import kotlin.test.Test
import kotlin.test.assertEquals

class PlayerLockedClockTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun locked_overlay_reads_the_live_clock_without_changing_chrome_state() {
        val state = PlayerSnapshotState()
        val initial = PlayerPlaybackSnapshot(isLoading = false, isPlaying = true,
            durationMs = 120_000L, positionMs = 1_000L)
        state.snapshot = initial
        val chrome = state.chrome
        var chromeCompositions = 0
        compose.setContent {
            SideEffect { chromeCompositions++ }
            MaterialTheme {
                LockedPlayerOverlay(
                    playbackSnapshot = initial,
                    displayedPositionMs = initial.positionMs,
                    metrics = PlayerLayoutMetrics.fromWidth(1024.dp),
                    horizontalSafePadding = 0.dp,
                    onUnlock = {},
                    useLegacyLayout = true,
                    timelineSnapshot = { state.snapshot },
                )
            }
        }
        compose.onNodeWithText("00:01").assertExists()
        val initialCompositions = chromeCompositions
        compose.runOnIdle { state.snapshot = initial.copy(positionMs = 2_000L) }
        compose.onNodeWithText("00:02").assertExists()
        assertEquals(chrome, state.chrome)
        assertEquals(initialCompositions, chromeCompositions)
    }
}
