package com.nuvio.app.features.player

import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.snapshots.SnapshotStateObserver
import kotlin.test.*

class PlayerSnapshotStateTest {
    @Test
    fun position_ticks_invalidate_timeline_without_invalidating_chrome() {
        val state = PlayerSnapshotState()
        val observer = SnapshotStateObserver { it() }
        var chromeChanges = 0
        var chromeSampleChanges = 0
        var timelineChanges = 0
        observer.start()
        try {
            observer.observeReads("chrome", { _: String -> chromeChanges++ }) { state.chrome }
            observer.observeReads("timeline", { _: String -> timelineChanges++ }) { state.snapshot }
            observer.observeReads("chrome sample", { _: String -> chromeSampleChanges++ }) { state.chromeSample }
            val chrome = state.chrome
            state.snapshot = state.snapshot.copy(positionMs = 250L, bufferedPositionMs = 5_000L)
            Snapshot.sendApplyNotifications()
            assertEquals(1, timelineChanges)
            assertEquals(0, chromeChanges)
            assertEquals(0, chromeSampleChanges)
            assertEquals(250L, state.chromeSample.positionMs)
            assertEquals(chrome, state.chrome)
            assertEquals(250L, state.snapshot.positionMs)
            assertEquals(5_000L, state.snapshot.bufferedPositionMs)
            state.snapshot = state.snapshot.copy(seekSerial = 3L, completedReplaySeekId = 12L, cancelledReplaySeekId = 11L, sampledAtMs = 500L)
            Snapshot.sendApplyNotifications()
            assertEquals(2, timelineChanges)
            assertEquals(0, chromeChanges)
            assertEquals(0, chromeSampleChanges)
            assertEquals(0L, state.chrome.cancelledReplaySeekId)
            assertEquals(11L, state.snapshot.cancelledReplaySeekId)
            assertEquals(0L, state.chrome.completedReplaySeekId)
            assertEquals(0L, state.chrome.sampledAtMs)
            assertEquals(12L, state.snapshot.completedReplaySeekId)
            assertEquals(0L, state.chrome.seekSerial)
            assertEquals(3L, state.snapshot.seekSerial)
        } finally {
            observer.stop()
            observer.clear()
        }
    }

    @Test
    fun changed_slow_values_are_published_with_the_current_position() {
        val state = PlayerSnapshotState()
        state.snapshot = PlayerPlaybackSnapshot(isLoading = false, isPlaying = true,
            durationMs = 90_000L, videoWidth = 1920, videoHeight = 1080, positionMs = 250L)
        assertEquals(90_000L, state.chrome.durationMs)
        state.snapshot = state.snapshot.copy(isPlaying = false, durationMs = 91_000L,
            videoWidth = 1280, videoHeight = 720, positionMs = 500L)
        assertFalse(state.chrome.isPlaying)
        assertEquals(91_000L, state.chrome.durationMs)
        assertEquals(1280, state.chrome.videoWidth)
        assertEquals(720, state.chrome.videoHeight)
        assertEquals(500L, state.snapshot.positionMs)
    }
}
