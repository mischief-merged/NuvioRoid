package com.nuvio.app.features.player

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot

/** Timing consumers keep the complete sample; chrome observes only changes to playback state. */
internal class PlayerSnapshotState {
    private var latest by mutableStateOf(PlayerPlaybackSnapshot())
    var chrome by mutableStateOf(PlayerPlaybackSnapshot())
        private set

    /** A complete sample for a chrome update, without subscribing that scope to the clock. */
    val chromeSample: PlayerPlaybackSnapshot
        get() {
            chrome
            return Snapshot.withoutReadObservation { latest }
        }

    var snapshot: PlayerPlaybackSnapshot
        get() = latest
        set(value) {
            Snapshot.withMutableSnapshot {
                latest = value
                chrome = value.copy(positionMs = 0L, bufferedPositionMs = 0L, seekSerial = 0L, completedReplaySeekId = 0L, cancelledReplaySeekId = 0L, sampledAtMs = 0L)
            }
        }
}
