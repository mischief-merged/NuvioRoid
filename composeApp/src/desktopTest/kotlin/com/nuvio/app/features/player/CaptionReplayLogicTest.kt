package com.nuvio.app.features.player

import com.nuvio.app.features.party.OwnSeek
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptionReplayLogicTest {
    private val spanish = SubtitleTrack(index = 0, id = "es", label = "Spanish", language = "es")
    private val english = SubtitleTrack(index = 4, id = "en", label = "English", language = "en")
    private val forcedEnglish = SubtitleTrack(
        index = 2,
        id = "en-forced",
        label = "English Forced",
        language = "en",
        isForced = true,
    )
    private val off = CaptionReplayChoice(delayMs = 250, styleStamp = "serif")
    private val hiddenSpanish = CaptionReplayChoice(
        builtInIndex = 0,
        visible = false,
        delayMs = 250,
        styleStamp = "serif",
    )
    private val showingEnglish = CaptionReplayChoice(
        builtInIndex = 4,
        visible = true,
        delayMs = 250,
        styleStamp = "serif",
    )

    @Test
    fun alreadyOnIsOnlyTheRewind() {
        val plan = planCaptionReplay(
            positionMs = 80_000,
            choice = showingEnglish,
            tracks = listOf(spanish, english),
            preferredTargets = listOf("en"),
            active = null,
        )
        assertEquals(CaptionReplayStep.Rewind, plan.step)
        assertEquals(-ShortRewindMs, plan.seekOffsetMs)
        assertNull(plan.window)
        assertNull(plan.applyTrackIndex)
        assertFalse(plan.announceNoCaptions)
        assertFalse(plan.savesPreference)
    }

    @Test
    fun noEmbeddedTrackRewindsAndSaysSoWithoutLookingAtAddons() {
        val plan = planCaptionReplay(
            positionMs = 80_000,
            choice = off,
            tracks = emptyList(),
            preferredTargets = listOf("en"),
            active = null,
        )
        assertEquals(CaptionReplayStep.RewindNoCaptions, plan.step)
        assertEquals(-ShortRewindMs, plan.seekOffsetMs)
        assertTrue(plan.announceNoCaptions)
        assertNull(plan.window)
        assertNull(plan.applyTrackIndex)
        assertFalse(plan.savesPreference)
        assertEquals(-1, pickCaptionReplayTrackIndex(emptyList(), listOf("en")))
    }

    @Test
    fun preferredLanguagePicksTheEngineTrackAndSkipsForcedWhenANormalTrackExists() {
        assertEquals(4, pickCaptionReplayTrackIndex(listOf(spanish, english), listOf("en")))
        assertEquals(
            0,
            pickCaptionReplayTrackIndex(listOf(forcedEnglish, spanish), listOf("en")),
        )
        assertEquals(2, pickCaptionReplayTrackIndex(listOf(forcedEnglish), listOf("en")))
        assertEquals(listOf("en"), captionReplayLanguageTargets("en", null))
        assertEquals(emptyList(), captionReplayLanguageTargets(SubtitleLanguageOption.NONE, null))
        assertEquals(emptyList(), captionReplayLanguageTargets(SubtitleLanguageOption.FORCED, null))
    }

    @Test
    fun pressingAgainExtendsTheSameWindowFromTheNewPosition() {
        val first = planCaptionReplay(
            positionMs = 100_000,
            choice = off,
            tracks = listOf(spanish, english),
            preferredTargets = listOf("en"),
            active = null,
        )
        val second = planCaptionReplay(
            positionMs = 90_000,
            choice = off.copy(builtInIndex = 4, visible = true),
            tracks = listOf(spanish, english),
            preferredTargets = listOf("en"),
            active = first.window,
        )
        assertEquals(90_000, requireNotNull(first.window).seekTargetMs)
        val window = requireNotNull(second.window)
        assertEquals(off, window.saved)
        assertEquals(100_000, window.restoreAtPositionMs)
        assertEquals(80_000, window.seekTargetMs)
        assertEquals(4, window.temporaryTrackIndex)
        assertNull(second.applyTrackIndex)
        assertFalse(second.savesPreference)
        assertEquals(-ShortRewindMs, second.seekOffsetMs)

        val fromTheStart = planCaptionReplay(
            positionMs = 0,
            choice = off.copy(builtInIndex = 4, visible = true),
            tracks = listOf(spanish, english),
            preferredTargets = listOf("en"),
            active = first.window,
        )
        val extended = requireNotNull(fromTheStart.window)
        assertEquals(100_000, extended.restoreAtPositionMs)
        assertEquals(0, extended.seekTargetMs)
        assertNull(fromTheStart.applyTrackIndex)
    }

    @Test
    fun captionsFollowASeekOnlyWhenThatSeekIsAllowedToMove() {
        assertTrue(captionsFollowThisSeek(partyLocked = false, decision = null))
        assertTrue(captionsFollowThisSeek(partyLocked = false, decision = OwnSeek.Blocked))
        assertTrue(captionsFollowThisSeek(partyLocked = true, decision = OwnSeek.Behind(1_000)))
        assertFalse(captionsFollowThisSeek(partyLocked = true, decision = OwnSeek.CatchUp))
        assertFalse(captionsFollowThisSeek(partyLocked = true, decision = OwnSeek.Blocked))
    }

    @Test
    fun aRewindThatCannotMoveDoesNotOpenACaptionWindow() {
        val plan = planCaptionReplay(
            positionMs = 0,
            choice = off,
            tracks = listOf(english),
            preferredTargets = listOf("en"),
            active = null,
        )
        assertEquals(CaptionReplayStep.Rewind, plan.step)
        assertEquals(-ShortRewindMs, plan.seekOffsetMs)
        assertNull(plan.window)
        assertNull(plan.applyTrackIndex)
        assertFalse(plan.announceNoCaptions)
        assertFalse(plan.savesPreference)

        val noTrack = planCaptionReplay(0, off, emptyList(), listOf("en"), null)
        assertEquals(CaptionReplayStep.RewindNoCaptions, noTrack.step)
        assertTrue(noTrack.announceNoCaptions)
        assertNull(noTrack.window)
    }

    @Test
    fun aRepeatedVisibilityDuringReplayTogglesAndAMatchAfterDoesNot() {
        assertFalse(nextSubtitleVisibility(requestedVisible = true, currentVisible = true, replayActive = true))
        assertFalse(nextSubtitleVisibility(requestedVisible = false, currentVisible = true, replayActive = true))
        assertTrue(nextSubtitleVisibility(requestedVisible = true, currentVisible = false, replayActive = true))
        assertFalse(nextSubtitleVisibility(requestedVisible = false, currentVisible = false, replayActive = false))
        assertTrue(nextSubtitleVisibility(requestedVisible = true, currentVisible = true, replayActive = false))
        assertFalse(nextSubtitleVisibility(requestedVisible = false, currentVisible = true, replayActive = false))
    }

    @Test
    fun aReplayToggleHidesEvenWhenThePageStillThinksCaptionsAreOff() {
        assertEquals(SubtitleToggle.Hide, nextSubtitleToggle(replayActive = true, visible = true, trackSelected = true))
        assertEquals(SubtitleToggle.Hide, nextSubtitleToggle(replayActive = true, visible = true, trackSelected = false))
        assertEquals(SubtitleToggle.Hide, nextSubtitleToggle(replayActive = false, visible = true, trackSelected = true))
        assertEquals(SubtitleToggle.Show, nextSubtitleToggle(replayActive = false, visible = false, trackSelected = true))
        assertEquals(SubtitleToggle.SelectTrack, nextSubtitleToggle(replayActive = false, visible = false, trackSelected = false))
        assertEquals(SubtitleToggle.SelectTrack, nextSubtitleToggle(replayActive = false, visible = true, trackSelected = false))
    }

    @Test
    fun everyPlanRefusesToSaveTheTemporaryChoice() {
        val plans = listOf(
            planCaptionReplay(100_000, off, listOf(english), listOf("en"), null),
            planCaptionReplay(100_000, showingEnglish, listOf(english), listOf("en"), null),
            planCaptionReplay(100_000, off, emptyList(), listOf("en"), null),
        )
        assertTrue(plans.all { !it.savesPreference })
    }

    @Test
    fun aReplacementOwnerDoesNotReuseAnOldNativeRequestIdentity() {
        val window = requireNotNull(planCaptionReplay(100_000, off, listOf(english), listOf("en"), null).window)
        val oldOwner = CaptionReplayMachine()
        oldOwner.request(window, PlayerPlaybackSnapshot(), needsAcknowledgement = true)
        val oldId = requireNotNull(oldOwner.requestId)
        val owner = CaptionReplayMachine()
        owner.request(window, PlayerPlaybackSnapshot(), needsAcknowledgement = true)
        val id = requireNotNull(owner.requestId)
        assertNotEquals(oldId, id)
        assertNull(owner.cancelSeek(oldId))
        assertNull(owner.sample(PlayerPlaybackSnapshot(positionMs = 100_000, completedReplaySeekId = oldId,
            cancelledReplaySeekId = oldId)))
        assertEquals(id, owner.requestId)
        assertEquals(off, owner.cancelSeek(id))
        owner.restored()
        assertEquals(CaptionReplayState.Idle, owner.state)
    }

}
