package com.nuvio.app.features.player

import com.nuvio.app.features.party.OwnSeek
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
    fun restoreAfterTheWindowPutsOffBackToOff() {
        val plan = planCaptionReplay(
            positionMs = 100_000,
            choice = off,
            tracks = listOf(spanish, english),
            preferredTargets = listOf("en"),
            active = null,
        )
        val window = requireNotNull(plan.window)
        assertEquals(CaptionReplayStep.ShowCaptions, plan.step)
        assertEquals(-ShortRewindMs, plan.seekOffsetMs)
        assertEquals(4, plan.applyTrackIndex)
        assertEquals(off, window.saved)
        assertEquals(100_000, window.restoreAtPositionMs)
        assertFalse(plan.savesPreference)
        assertFalse(window.caughtUpArmed)

        val stillThere = landed(window, 100_000)
        assertEquals(CaptionReplayTick.Keep, stillThere.tick)
        assertFalse(requireNotNull(stillThere.window).caughtUpArmed)

        val armed = landed(stillThere.window, 90_000)
        assertEquals(CaptionReplayTick.Keep, armed.tick)
        assertTrue(requireNotNull(armed.window).caughtUpArmed)

        val restored = landed(armed.window, 100_000)
        assertEquals(CaptionReplayTick.Restore, restored.tick)
        assertNull(restored.window)
        val end = endCaptionReplayWindow(armed.window, restore = true)
        assertNull(end.window)
        assertEquals(off, end.restore)
    }

    @Test
    fun restoreAfterTheWindowPutsAnExistingHiddenTrackBack() {
        val plan = planCaptionReplay(
            positionMs = 50_000,
            choice = hiddenSpanish,
            tracks = listOf(spanish, english),
            preferredTargets = listOf("en"),
            active = null,
        )
        val window = requireNotNull(plan.window)
        assertEquals(hiddenSpanish, window.saved)
        assertEquals(250, window.saved.delayMs)
        assertEquals("serif", window.saved.styleStamp)
        assertEquals(4, plan.applyTrackIndex)
        assertFalse(plan.savesPreference)
        val end = endCaptionReplayWindow(window, restore = true)
        assertEquals(hiddenSpanish, end.restore)
        assertFalse(requireNotNull(end.restore).visible)
        assertEquals(0, end.restore.builtInIndex)
    }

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
        assertFalse(window.caughtUpArmed)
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
        assertFalse(extended.caughtUpArmed)
    }

    @Test
    fun aManualChangeDropsTheWindowWithoutRestoring() {
        val window = CaptionReplayWindow(saved = off, restoreAtPositionMs = 100_000, temporaryTrackIndex = 4)
        val end = endCaptionReplayWindow(window, restore = false)
        assertNull(end.window)
        assertNull(end.restore)
    }

    @Test
    fun aSeekOrCloseRestoresTheSavedChoice() {
        val window = CaptionReplayWindow(saved = hiddenSpanish, restoreAtPositionMs = 40_000, temporaryTrackIndex = 4)
        val end = endCaptionReplayWindow(window, restore = true)
        assertNull(end.window)
        assertEquals(hiddenSpanish, end.restore)
    }

    @Test
    fun aShortOpeningStillArmsWhenTheRewindLandsAtTheStart() {
        val plan = planCaptionReplay(
            positionMs = 200,
            choice = off,
            tracks = listOf(english),
            preferredTargets = listOf("en"),
            active = null,
        )
        val beforeTheSeek = advanceCaptionReplay(requireNotNull(plan.window), 250)
        assertEquals(CaptionReplayTick.Keep, beforeTheSeek.tick)
        assertFalse(requireNotNull(beforeTheSeek.window).caughtUpArmed)
        val armed = landed(plan.window, 0)
        assertEquals(CaptionReplayTick.Keep, armed.tick)
        assertTrue(requireNotNull(armed.window).caughtUpArmed)
        val restored = landed(armed.window, 200)
        assertEquals(CaptionReplayTick.Restore, restored.tick)
        assertNull(restored.window)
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
    fun aSampleBehindTheMarkArmsAndTheSamePositionDoesNot() {
        val plan = planCaptionReplay(
            positionMs = 200,
            choice = off,
            tracks = listOf(english),
            preferredTargets = listOf("en"),
            active = null,
        )
        val window = requireNotNull(plan.window)
        assertEquals(0, window.seekTargetMs)
        val samePlace = advanceCaptionReplay(window, 200)
        assertEquals(CaptionReplayTick.Keep, samePlace.tick)
        assertFalse(requireNotNull(samePlace.window).caughtUpArmed)
        val landedSamePlace = landed(window, 200)
        assertEquals(CaptionReplayTick.Keep, landedSamePlace.tick)
        assertFalse(requireNotNull(landedSamePlace.window).caughtUpArmed)
        val armed = landed(window, 40)
        assertEquals(CaptionReplayTick.Keep, armed.tick)
        assertTrue(requireNotNull(armed.window).caughtUpArmed)
        val restored = landed(armed.window, 200)
        assertEquals(CaptionReplayTick.Restore, restored.tick)
        assertNull(restored.window)
    }

    @Test
    fun aSamplePastAShortRewindFinishesWithoutAnInteriorSample() {
        val plan = planCaptionReplay(
            positionMs = 100,
            choice = off,
            tracks = listOf(english),
            preferredTargets = listOf("en"),
            active = null,
        )
        val window = requireNotNull(plan.window)
        assertEquals(0, window.seekTargetMs)
        assertEquals(100, window.restoreAtPositionMs)
        val samePlace = advanceCaptionReplay(window, 100)
        assertEquals(CaptionReplayTick.Keep, samePlace.tick)
        assertFalse(requireNotNull(samePlace.window).caughtUpArmed)
        val beforeTheSeek = advanceCaptionReplay(window, 250)
        assertEquals(CaptionReplayTick.Keep, beforeTheSeek.tick)
        assertNotNull(beforeTheSeek.window)
        val past = landed(window, 250)
        assertEquals(CaptionReplayTick.Restore, past.tick)
        assertNull(past.window)

        val farBeforeTheSeek = advanceCaptionReplay(window, 20_000)
        assertEquals(CaptionReplayTick.Keep, farBeforeTheSeek.tick)
        val farPast = landed(window, 20_000)
        assertEquals(CaptionReplayTick.Restore, farPast.tick)
        assertNull(farPast.window)
    }

    @Test
    fun aSampleAheadOfThePressWaitsUntilTheSeekLands() {
        val window = requireNotNull(
            planCaptionReplay(
                positionMs = 600,
                choice = off,
                tracks = listOf(english),
                preferredTargets = listOf("en"),
                active = null,
            ).window,
        )
        val early = advanceCaptionReplay(window, 700)
        assertEquals(CaptionReplayTick.Keep, early.tick)
        assertFalse(requireNotNull(early.window).caughtUpArmed)
        val atTheLanding = landed(window, 0)
        assertEquals(CaptionReplayTick.Keep, atTheLanding.tick)
        assertTrue(requireNotNull(atTheLanding.window).caughtUpArmed)
        val restored = landed(atTheLanding.window, 600)
        assertEquals(CaptionReplayTick.Restore, restored.tick)
        assertNull(restored.window)
    }

    @Test
    fun aForwardSampleOnALongRewindDoesNotFinishTheWindow() {
        val plan = planCaptionReplay(
            positionMs = 100_000,
            choice = off,
            tracks = listOf(english),
            preferredTargets = listOf("en"),
            active = null,
        )
        val window = requireNotNull(plan.window)
        assertEquals(90_000, window.seekTargetMs)
        val ahead = advanceCaptionReplay(window, 100_200)
        assertEquals(CaptionReplayTick.Keep, ahead.tick)
        assertFalse(requireNotNull(ahead.window).caughtUpArmed)
        val landedAhead = landed(window, 100_200)
        assertEquals(CaptionReplayTick.Keep, landedAhead.tick)
        assertFalse(requireNotNull(landedAhead.window).caughtUpArmed)
        assertTrue(requireNotNull(landed(window, 90_000).window).caughtUpArmed)
    }

    @Test
    fun aRewindLongerThanOnePollStillWaitsForASampleBehindTheMark() {
        val justInside = requireNotNull(
            planCaptionReplay(
                positionMs = CaptionReplaySampleGapMs,
                choice = off,
                tracks = listOf(english),
                preferredTargets = listOf("en"),
                active = null,
            ).window,
        )
        assertEquals(
            CaptionReplayTick.Restore,
            landed(justInside, CaptionReplaySampleGapMs + 250).tick,
        )
        assertEquals(
            CaptionReplayTick.Keep,
            advanceCaptionReplay(justInside, CaptionReplaySampleGapMs + 250).tick,
        )

        val justOutside = requireNotNull(
            planCaptionReplay(
                positionMs = CaptionReplaySampleGapMs + 1,
                choice = off,
                tracks = listOf(english),
                preferredTargets = listOf("en"),
                active = null,
            ).window,
        )
        val ahead = landed(justOutside, CaptionReplaySampleGapMs + 1 + 250)
        assertEquals(CaptionReplayTick.Keep, ahead.tick)
        assertFalse(requireNotNull(ahead.window).caughtUpArmed)
        assertTrue(requireNotNull(landed(justOutside, 0).window).caughtUpArmed)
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

    private fun landed(window: CaptionReplayWindow?, positionMs: Long): CaptionReplayAdvance {
        val current = requireNotNull(window)
        return advanceCaptionReplay(current, positionMs, seekSerial = current.seekSerialAtPress + 1)
    }
}
