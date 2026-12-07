package com.nuvio.app.features.player

import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import kotlin.test.*

@RunWith(Parameterized::class)
internal class CaptionReplayOrderingTest(private val name: String, private val ordering: String, private val starting: CaptionReplayChoice) {
    @Test
    fun subtitleStateFollowsTheOrdering() {
        val run = ReplayEvents(starting)
        when (ordering) {
            "paused seek never replies" -> {
                run.sample(100_000, 0, playing = false)
                run.press()
                run.clock += 10_001
                run.sample(100_000, 0, playing = false)
            }
            "preseek control sync" -> {
                run.press()
                run.sample(100_000, 0)
                run.requested()
                run.press()
                assertEquals(80_000, run.machine.window?.seekTargetMs)
                run.sample(80_300)
                run.active()
                run.sample(100_000)
            }
            "first frame beyond zero at four times speed" -> {
                run.speed = 4f
                run.position = 100
                run.press()
                run.sample(300)
            }
            "repeated zero landing" -> {
                run.position = 600
                run.press(); run.press(); run.press()
                run.sample(300)
                run.active()
                run.sample(600)
            }
            "quit", "offline placeholder exit", "subtitle menu" -> { run.press(); run.end() }
            "language row with stale visibility" -> { run.press(); run.end(); run.selectTrack() }
            "late auto sync", "late subtitle failure" -> { run.press(); run.end(); run.selectTrack(); run.sample(100_000) }
            "second replay" -> {
                run.press(); val first = run.id
                run.press(); val second = run.id
                assertNotEquals(first, second)
                assertEquals(80_000, run.machine.window?.seekTargetMs)
                run.sample(90_000, first)
                run.requested()
                run.sample(80_000, second)
                run.active()
                run.sample(100_000, second)
            }
            "manual seek before landing" -> { run.press(); run.end(); run.sample(90_000, run.id) }
            "manual seek after landing" -> { run.press(); run.sample(90_000); run.active(); run.end(); run.sample(20_000) }
            "earlier fine seek" -> {
                run.position = 600
                run.press()
                run.sample(1_600, 0, serial = 5)
                run.requested()
                run.sample(0, serial = 6)
                run.active()
                run.sample(600, serial = 6)
            }
            "ended bit on own confirming sample" -> {
                run.position = 600_000
                run.press()
                run.sample(590_000, ended = true, playing = false)
                run.active()
                assertTrue(run.choice.visible)
                run.sample(595_000, ended = true)
                run.active()
                assertTrue(run.choice.visible)
                run.sample(600_000, ended = true)
            }
            "paused ended confirming sample" -> {
                run.position = 600_000
                run.press()
                run.sample(590_000, ended = true, playing = false)
                run.active()
                run.clock += 3_600_000
                run.sample(590_000, ended = true, playing = false)
                run.active()
                assertTrue(run.choice.visible)
                run.sample(590_000, playing = true)
                run.clock += 10_000
                run.sample(600_000, ended = true)
            }
            "terminal EOF before restore mark" -> {
                run.press()
                run.sample(90_000)
                run.active()
                run.sample(95_000, ended = true, cancelled = run.id)
            }
            "terminal EOF before landing" -> {
                run.press()
                run.requested()
                run.sample(100_000, 0, ended = true, cancelled = run.id)
            }
            "stale end sample" -> {
                run.press()
                run.sample(600_000, 0, ended = true)
                run.requested()
                run.sample(90_000)
                run.active()
                run.sample(100_000)
            }
            "stale earlier replay" -> {
                run.press(); val first = run.id
                run.press()
                run.sample(100_200, first)
                run.requested()
                run.sample(80_000)
                run.active()
                run.sample(100_000)
            }
            "past duration" -> { run.position = 600_300; run.press(); assertEquals(600_000, run.machine.window?.restoreAtPositionMs); run.sample(590_300); run.sample(600_000) }
            "last second" -> { run.position = 599_600; run.press(); run.sample(589_600); run.sample(600_000, ended = true) }
            "pause" -> {
                run.press(); run.sample(90_000)
                run.sample(91_000, playing = false)
                run.clock += 3_600_000
                run.sample(91_000, playing = false)
                run.active()
                run.sample(91_000, playing = true)
                run.clock += 9_000
                run.sample(100_000)
            }
            "stale sample after pause" -> {
                run.press(); run.sample(90_000)
                run.clock += 500
                run.sample(90_500, playing = false)
                run.sample(100_100, playing = true, sampledAt = run.clock - 100)
                run.active()
                run.clock += 3_600_000
                run.sample(90_500, playing = false)
                run.active()
                run.sample(90_500, playing = true)
                run.clock += 9_500
                run.sample(100_000)
            }
            "delayed landing" -> {
                run.press(); run.clock += 9_000; run.sample(90_000)
                run.clock += 8_000; run.sample(98_000); run.active()
                run.clock += 2_000; run.sample(100_000)
            }
            "visibility before landing" -> { run.press(); run.hide(); run.sample(90_000); run.sample(100_000) }
            "visibility after landing" -> { run.press(); run.sample(90_000); run.hide(); run.sample(100_000) }
            "manual track" -> { run.press(); run.sample(90_000); run.selectTrack(); run.sample(100_000) }
            "replacement" -> { run.press(); run.sample(90_000); run.end(); run.sample(0, 0) }
            "close while paused" -> { run.press(); run.sample(90_000, playing = false); run.clock += 60_000; run.sample(90_000, playing = false); run.active(); run.end() }
            "stop" -> { run.press(); run.sample(90_000); run.end(); run.sample(90_000) }
            "error" -> { run.press(); run.end(); run.sample(90_000) }
            "short replay between polls" -> { run.position = 100; run.press(); run.sample(250, 0); run.requested(); run.sample(250) }
            "preseek forward sample" -> { run.position = 600; run.press(); run.sample(700, 0); run.requested(); run.sample(0); run.active(); run.sample(600) }
            "empty interval" -> { run.position = 0; run.press() }
            "rapid presses" -> {
                val requests = List(15) { run.press(); run.id }
                val finalId = run.id
                assertEquals(0, run.machine.window?.seekTargetMs)
                for (oldId in requests.dropLast(1)) { run.sample(100_500, oldId); run.requested() }
                run.sample(0, finalId)
                run.active()
                run.sample(100_000, finalId)
            }
            "playing time bound before landing" -> { run.press(); run.clock += 11_001; run.sample(100_200, 0) }
            "playing time bound after landing" -> { run.press(); run.sample(90_000); run.clock += 11_001; run.sample(90_000) }
            "speed bound" -> { run.speed = 2f; run.press(); run.sample(90_000); run.clock += 5_501; run.sample(90_000) }
            "fallback fresh sample" -> {
                run.acknowledged = false
                run.position = 600
                run.press()
                run.clock++
                run.sample(0)
                run.requested()
                run.clock += 10_001
                run.sample(0)
            }
            "old cancellation after second replay" -> {
                run.press(); val oldId = run.id
                run.press()
                run.sample(90_000, 0, cancelled = oldId)
                run.requested()
                run.sample(80_000)
                run.active()
                run.sample(85_000, cancelled = oldId)
                run.active()
                run.sample(0, 0, cancelled = run.id, playing = false)
            }
            "manual change before native cancellation" -> {
                run.press(); run.hide()
                run.sample(0, 0, cancelled = run.id)
                run.sample(100_000)
            }
            "late completion after native cancellation" -> {
                run.press()
                run.sample(0, 0, cancelled = run.id)
                assertEquals(CaptionReplayState.Idle, run.machine.state)
                run.sample(90_000)
                run.sample(100_000)
            }
            "different native seek before landing" -> {
                run.press()
                run.sample(0, 0, serial = 10, cancelled = run.id)
                assertEquals(CaptionReplayState.Idle, run.machine.state)
            }
            "different native seek while ended and paused" -> {
                run.position = 600_000
                run.press()
                run.sample(0, 0, serial = 10, cancelled = run.id, playing = false, ended = true)
                assertEquals(CaptionReplayState.Idle, run.machine.state)
                run.clock += 3_600_000
                run.sample(0, 0, serial = 10, playing = false)
            }
            "different native seek" -> { run.press(); run.sample(90_000, serial = 10); run.sample(30_000, 0, serial = 11) }
            else -> error(ordering)
        }
        assertEquals(CaptionReplayState.Idle, run.machine.state, name)
        assertEquals(run.expected, run.choice, name)
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun orderings(): List<Array<Any>> {
            val starts = listOf(
                CaptionReplayChoice(delayMs = 250, styleStamp = "serif"),
                CaptionReplayChoice(builtInIndex = 0, visible = false, delayMs = -150, styleStamp = "sans", explicitSelection = true),
                CaptionReplayChoice(addonKey = "pending", addonUrl = "https://example.invalid/pending", useCustomSubtitles = true, visible = false),
                CaptionReplayChoice(addonKey = "loaded", addonUrl = "https://example.invalid/captions", loadedExternalIndex = 7,
                    useCustomSubtitles = true, visible = false, delayMs = 420, styleStamp = "serif", preferredApplied = true),
            )
            val orders = listOf("quit", "offline placeholder exit", "subtitle menu", "language row with stale visibility", "late auto sync", "late subtitle failure", "paused seek never replies", "preseek control sync", "first frame beyond zero at four times speed", "repeated zero landing", "second replay", "manual seek before landing", "manual seek after landing", "earlier fine seek",
                "stale earlier replay", "stale end sample", "ended bit on own confirming sample", "paused ended confirming sample", "terminal EOF before restore mark", "terminal EOF before landing", "past duration", "last second", "pause", "stale sample after pause", "delayed landing", "visibility before landing", "visibility after landing",
                "manual track", "replacement", "close while paused", "stop", "error", "short replay between polls",
                "preseek forward sample", "empty interval", "rapid presses", "playing time bound before landing",
                "playing time bound after landing", "speed bound", "fallback fresh sample", "different native seek", "different native seek before landing", "different native seek while ended and paused",
                "old cancellation after second replay", "manual change before native cancellation", "late completion after native cancellation")
            return starts.flatMapIndexed { index, start -> orders.map { arrayOf<Any>("$index $it", it, start) } }
        }
    }
}

private class ReplayEvents(starting: CaptionReplayChoice) {
    var clock = 1_000L
    val machine = CaptionReplayMachine { clock }
    var choice = starting
    var expected = starting
    var position = 100_000L
    var id = 0L
    var speed = 1f
    var acknowledged = true
    private var playing = true
    private val tracks = listOf(SubtitleTrack(0, "es", "Spanish", "es"), SubtitleTrack(4, "en", "English", "en"))

    fun press() {
        val from = if (machine.state is CaptionReplayState.SeekRequested) machine.window!!.seekTargetMs else position
        val plan = planCaptionReplay(from, choice, tracks, listOf("en"), machine.window, durationMs = 600_000)
        machine.request(plan.window, PlayerPlaybackSnapshot(isPlaying = playing, playbackSpeed = speed, durationMs = 600_000), acknowledged)
        id = machine.requestId ?: id
        plan.applyTrackIndex?.let { choice = choice.copy(builtInIndex = it, addonKey = null, addonUrl = null,
            loadedExternalIndex = -1, useCustomSubtitles = false, visible = true) }
    }
    fun sample(position: Long, id: Long = this.id, serial: Long = id, ended: Boolean = false, playing: Boolean = true, sampledAt: Long = clock, cancelled: Long = 0) {
        this.position = position
        this.playing = playing
        apply(machine.sample(PlayerPlaybackSnapshot(isLoading = false, isPlaying = playing, isEnded = ended,
            positionMs = position, durationMs = 600_000, seekSerial = serial, completedReplaySeekId = id,
            sampledAtMs = sampledAt, playbackSpeed = speed, cancelledReplaySeekId = cancelled)))
    }
    fun end() { apply(machine.end(restore = true)) }
    fun hide() { apply(machine.end(restore = true)); choice = choice.copy(visible = false); expected = choice }
    fun selectTrack() {
        machine.end(restore = false)
        choice = choice.copy(builtInIndex = 0, visible = true, addonKey = null, addonUrl = null,
            loadedExternalIndex = -1, useCustomSubtitles = false, explicitSelection = true)
        expected = choice
    }
    fun requested() { assertTrue(machine.state is CaptionReplayState.SeekRequested) }
    fun active() { assertTrue(machine.state is CaptionReplayState.WindowActive) }
    private fun apply(saved: CaptionReplayChoice?) {
        if (saved != null) {
            assertTrue(machine.state is CaptionReplayState.Restoring)
            assertTrue(machine.holding)
            choice = saved
            machine.restored()
        }
    }
}
