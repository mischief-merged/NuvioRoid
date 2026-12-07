package com.nuvio.app.features.player

import kotlin.time.TimeSource
import kotlinx.atomicfu.atomic

private val captionReplaySeekIds = atomic(0L)
private val captionSampleOrigin = TimeSource.Monotonic.markNow()
internal fun playerSampleTimeMs(): Long = captionSampleOrigin.elapsedNow().inWholeMilliseconds

internal fun playableCaptionPosition(positionMs: Long, durationMs: Long): Long =
    positionMs.coerceAtLeast(0).let { if (durationMs > 0) it.coerceAtMost(durationMs) else it }

internal sealed interface CaptionReplayState {
    data object Idle : CaptionReplayState
    data class SeekRequested(val window: CaptionReplayWindow, val id: Long, val requestedAtMs: Long,
        val needsAcknowledgement: Boolean) : CaptionReplayState
    data class WindowActive(val window: CaptionReplayWindow, val id: Long, val serial: Long) : CaptionReplayState
    data class Restoring(val choice: CaptionReplayChoice) : CaptionReplayState
}

/** Owns the saved choice, seek identity, lifetime, and restoration until it is applied. */
internal class CaptionReplayMachine(private val nowMs: () -> Long = ::playerSampleTimeMs) {
    var state: CaptionReplayState = CaptionReplayState.Idle
        private set
    private var elapsedPlaybackMs = 0.0
    private var limitMs = 0L
    private var lastTimeMs = nowMs()
    private var playing = false
    private var speed = 1f
    var dispatchingSeekId: Long? = null
        private set

    val window: CaptionReplayWindow?
        get() = when (val current = state) {
            is CaptionReplayState.SeekRequested -> current.window
            is CaptionReplayState.WindowActive -> current.window
            else -> null
        }
    val holding: Boolean get() = state != CaptionReplayState.Idle
    val requestId: Long?
        get() = (state as? CaptionReplayState.SeekRequested)?.id

    fun request(window: CaptionReplayWindow?, snapshot: PlayerPlaybackSnapshot, needsAcknowledgement: Boolean) {
        check(state !is CaptionReplayState.Restoring)
        if (window == null) { state = CaptionReplayState.Idle; return }
        val clamped = window.copy(restoreAtPositionMs = playableCaptionPosition(window.restoreAtPositionMs, snapshot.durationMs))
        state = CaptionReplayState.SeekRequested(clamped, captionReplaySeekIds.incrementAndGet(), nowMs(), needsAcknowledgement)
        elapsedPlaybackMs = 0.0
        // A bounded amount of playing time also covers a failed seek or a frozen playhead.
        limitMs = (clamped.restoreAtPositionMs - clamped.seekTargetMs).coerceAtLeast(1) + 1_000
        lastTimeMs = nowMs()
        playing = snapshot.isPlaying
        speed = snapshot.playbackSpeed
    }

    fun dispatchSeek(send: () -> Boolean) {
        dispatchingSeekId = requestId
        try {
            send()
        } finally {
            dispatchingSeekId = null
        }
    }

    fun sample(snapshot: PlayerPlaybackSnapshot): CaptionReplayChoice? {
        val window = window ?: return null
        cancelSeek(snapshot.cancelledReplaySeekId)?.let { return it }
        val sampleTimeMs = snapshot.sampledAtMs.takeIf { it > 0 } ?: nowMs()
        // A delayed poll must not replace a newer pause or charge paused time as playing.
        if (sampleTimeMs < lastTimeMs) return null
        if (playing) elapsedPlaybackMs += (sampleTimeMs - lastTimeMs) * speed.toDouble()
        lastTimeMs = sampleTimeMs
        playing = snapshot.isPlaying
        speed = snapshot.playbackSpeed
        val mark = playableCaptionPosition(window.restoreAtPositionMs, snapshot.durationMs)
        if (elapsedPlaybackMs >= limitMs) return end(restore = true)
        when (val current = state) {
            is CaptionReplayState.SeekRequested -> {
                // Native completion carries this request's identity. Platforms without it must
                // supply a sample taken after the request, close to the requested landing.
                val toleranceMs = minOf(250L, (mark - window.seekTargetMs).coerceAtLeast(0) / 2)
                val confirmed = if (current.needsAcknowledgement) {
                    snapshot.completedReplaySeekId == current.id
                } else {
                    snapshot.sampledAtMs > current.requestedAtMs &&
                        snapshot.positionMs <= window.seekTargetMs + toleranceMs
                }
                if (!confirmed) return null
                state = CaptionReplayState.WindowActive(window, current.id, snapshot.seekSerial)
                elapsedPlaybackMs = 0.0
            }
            is CaptionReplayState.WindowActive -> {
                // A later native seek invalidates the acknowledged identity. An old sample
                // cannot move an active window or complete a newer replay request.
                if (snapshot.seekSerial < current.serial) return null
                if (snapshot.seekSerial > current.serial && snapshot.completedReplaySeekId != current.id) {
                    return end(restore = true)
                }
                if (snapshot.completedReplaySeekId != current.id && snapshot.completedReplaySeekId != 0L) return null
            }
            else -> return null
        }
        // Terminal outcomes arrive by request identity. A cached ended bit can belong
        // to the file position before this seek and cannot close a confirmed window.
        return if (snapshot.positionMs >= mark ||
            (snapshot.durationMs > 0 && snapshot.positionMs >= snapshot.durationMs)) end(restore = true) else null
    }

    /** A native terminal outcome belongs to a request, regardless of whether it landed. */
    fun cancelSeek(requestId: Long): CaptionReplayChoice? {
        val ownedId = when (val current = state) {
            is CaptionReplayState.SeekRequested -> current.id
            is CaptionReplayState.WindowActive -> current.id
            else -> return null
        }
        return if (requestId == ownedId) end(restore = true) else null
    }

    fun end(restore: Boolean): CaptionReplayChoice? {
        val saved = window?.saved ?: return null
        state = if (restore) CaptionReplayState.Restoring(saved) else CaptionReplayState.Idle
        return saved.takeIf { restore }
    }

    fun restored() {
        if (state is CaptionReplayState.Restoring) state = CaptionReplayState.Idle
    }
}
