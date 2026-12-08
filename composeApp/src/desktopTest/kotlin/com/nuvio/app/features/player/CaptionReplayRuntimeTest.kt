package com.nuvio.app.features.player

import androidx.compose.ui.Modifier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import org.junit.After
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CaptionReplayRuntimeTest {
    private val contentId = "caption-replay-114"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    @After
    fun cleanup() {
        PlayerTrackPreferenceStorage.save(contentId, PersistedPlayerTrackPreference())
        PlayerTrackPreferenceStorage.saveSubtitleDelayMs(contentId, 0)
        scope.cancel()
    }

    @Test
    fun offThenTheWindowRestoresOffAndWritesNothing() {
        val controller = recordingController()
        val runtime = runtime(controller)
        val style = runtime.subtitleStyle
        val storedBefore = PlayerTrackPreferenceStorage.load(contentId)
        val delayBefore = PlayerTrackPreferenceStorage.loadSubtitleDelayMs(contentId)
        runtime.subtitleDelayMs = 250

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertEquals(listOf(-ShortRewindMs), controller.seeks)
        assertEquals(listOf(4), controller.subtitleSelections)
        assertEquals(listOf(true), controller.visibility)
        assertEquals(4, runtime.selectedSubtitleIndex)
        assertTrue(runtime.subtitlesVisible)
        assertEquals(250, runtime.subtitleDelayMs)
        assertTrue(controller.delays.isEmpty())
        assertEquals(style, runtime.subtitleStyle)
        assertEquals(storedBefore, PlayerTrackPreferenceStorage.load(contentId))
        assertEquals(delayBefore, PlayerTrackPreferenceStorage.loadSubtitleDelayMs(contentId))
        val window = requireNotNull(runtime.captionReplayWindow)
        assertEquals(-1, window.saved.builtInIndex)
        assertFalse(window.saved.visible)
        assertEquals(100_000, window.restoreAtPositionMs)
        assertFalse(window.saved.explicitSelection)

        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100_000))
        assertEquals(4, runtime.selectedSubtitleIndex)
        assertNotNull(runtime.captionReplayWindow)

        runtime.landedSample(90_000)
        assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)

        runtime.landedSample(100_000)
        assertNull(runtime.captionReplayWindow)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(listOf(false), controller.visibility.takeLast(1))
        assertEquals(250, runtime.subtitleDelayMs)
        assertEquals(style, runtime.subtitleStyle)
        assertEquals(storedBefore, PlayerTrackPreferenceStorage.load(contentId))
        assertEquals(delayBefore, PlayerTrackPreferenceStorage.loadSubtitleDelayMs(contentId))
    }

    @Test
    fun anExistingHiddenTrackIsShownForTheWindowThenPutBack() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.selectedSubtitleIndex = 0
        runtime.subtitlesVisible = false
        runtime.subtitleDelayMs = 250
        val style = runtime.subtitleStyle

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertEquals(listOf(4), controller.subtitleSelections)
        assertEquals(listOf(true), controller.visibility)
        assertEquals(250, runtime.subtitleDelayMs)
        assertTrue(controller.delays.isEmpty())
        assertEquals(style, runtime.subtitleStyle)
        assertEquals(0, requireNotNull(runtime.captionReplayWindow).saved.builtInIndex)
        assertFalse(runtime.captionReplayWindow!!.saved.visible)

        runtime.landedSample(90_000)
        runtime.landedSample(100_000)
        assertNull(runtime.captionReplayWindow)
        assertEquals(0, runtime.selectedSubtitleIndex)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(250, runtime.subtitleDelayMs)
        assertEquals(style, runtime.subtitleStyle)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun subtitlesAlreadyOnOnlyRewind() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.selectedSubtitleIndex = 4
        runtime.subtitlesVisible = true

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertEquals(listOf(-ShortRewindMs), controller.seeks)
        assertTrue(controller.subtitleSelections.isEmpty())
        assertTrue(controller.visibility.isEmpty())
        assertEquals(4, runtime.selectedSubtitleIndex)
        assertTrue(runtime.subtitlesVisible)
        assertNull(runtime.captionReplayWindow)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun noEmbeddedTrackRewindsAndDoesNotOpenAnAddonSubtitle() {
        val controller = recordingController(emptyList())
        val runtime = runtime(controller)
        runtime.subtitleTracks = emptyList()
        runtime.addonSubtitles = listOf(
            AddonSubtitle(
                id = "addon-en",
                url = "https://example.com/episode-1-en.srt",
                language = "en",
                display = "English",
                addonName = "Test",
            ),
        )
        runtime.captionReplayNoCaptionsText = "No captions are available"

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertEquals(listOf(-ShortRewindMs), controller.seeks)
        assertTrue(controller.subtitleUrls.isEmpty())
        assertTrue(controller.subtitleSelections.isEmpty())
        assertEquals("No captions are available", runtime.playerNotificationMessage)
        assertNull(runtime.captionReplayWindow)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun pressingAgainSeeksAgainWithoutStackingOrRestoringInBetween() {
        val controller = recordingController()
        val runtime = runtime(controller)

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.landedSample(90_000)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertEquals(listOf(-ShortRewindMs, -ShortRewindMs), controller.seeks)
        assertEquals(listOf(4), controller.subtitleSelections)
        val window = requireNotNull(runtime.captionReplayWindow)
        assertEquals(-1, window.saved.builtInIndex)
        assertEquals(100_000, window.restoreAtPositionMs)
        assertTrue(runtime.captionReplay.state is CaptionReplayState.SeekRequested)
        assertEquals(4, runtime.selectedSubtitleIndex)

        runtime.landedSample(90_000)
        runtime.landedSample(100_000)
        assertNull(runtime.captionReplayWindow)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertFalse(runtime.subtitlesVisible)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun aManualTrackChangeWinsAndIsWhatGetsSaved() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertNotNull(runtime.captionReplayWindow)

        assertTrue(runtime.handlePlayerControlsEvent("selectBuiltInSubtitleTrack", 0.0))

        assertNull(runtime.captionReplayWindow)
        assertEquals(0, runtime.selectedSubtitleIndex)
        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100_000))
        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 200_000))
        assertEquals(0, runtime.selectedSubtitleIndex)
        val stored = PlayerTrackPreferenceStorage.load(contentId)
        assertEquals(PersistedSubtitleSelectionType.INTERNAL, stored?.subtitleType)
        assertEquals("es", stored?.subtitleLanguage)
        assertEquals("0", stored?.subtitleTrackId)
    }

    @Test
    fun aUserSeekAndClosingRestoreThePreviousChoice() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertTrue(runtime.handlePlayerControllerCommand(PlayerCommand.SeekForward))
        runtime.seekProgressSyncJob?.cancel()

        assertNull(runtime.captionReplayWindow)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(listOf(-ShortRewindMs, ShortRewindMs), controller.seeks)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertNotNull(runtime.captionReplayWindow)
        runtime.frozenForQuit = true
        runtime.requestClose()
        assertNull(runtime.captionReplayWindow)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertFalse(runtime.subtitlesVisible)
    }

    @Test
    fun aStyleChangeRestoresTheTrackAndKeepsTheNewStyle() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.subtitleDelayMs = 250
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertEquals(4, runtime.selectedSubtitleIndex)

        assertTrue(runtime.handlePlayerControlsEvent("subtitleDelayDelta", 100.0))

        assertNull(runtime.captionReplayWindow)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(350, runtime.subtitleDelayMs)
        assertEquals(listOf(350), controller.delays)
    }

    @Test
    fun aTrackRefreshDuringTheWindowDoesNotUndoOrSaveTheTemporaryTrack() {
        PlayerTrackPreferenceStorage.save(
            contentId,
            PersistedPlayerTrackPreference(subtitleType = PersistedSubtitleSelectionType.DISABLED),
        )
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.trackPreferenceRestoreApplied = false
        runtime.preferredSubtitleSelectionApplied = false
        runtime.hasScannedTextTracksOnce = true

        runtime.refreshTracks()

        assertEquals(4, runtime.selectedSubtitleIndex)
        assertTrue(runtime.subtitlesVisible)
        assertNotNull(runtime.captionReplayWindow)
        assertEquals(
            PersistedSubtitleSelectionType.DISABLED,
            PlayerTrackPreferenceStorage.load(contentId)?.subtitleType,
        )
        assertFalse(controller.subtitleSelections.contains(-1))
    }

    @Test
    fun pausedAtTheStartLeavesCaptionsUntouched() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.playbackSnapshot = runtime.playbackSnapshot.copy(positionMs = 0)

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertEquals(listOf(-ShortRewindMs), controller.seeks)
        assertTrue(controller.subtitleSelections.isEmpty())
        assertTrue(controller.visibility.isEmpty())
        assertTrue(controller.externalClears.isEmpty())
        assertNull(runtime.captionReplayWindow)
        assertFalse(runtime.subtitlesVisible)
    }

    @Test
    fun aLoadedExternalTrackIsReselectedWithoutClearingOrDownloading() {
        val external = SubtitleTrack(
            index = 7,
            id = "ext-en",
            label = "English",
            language = "en",
            isSelected = true,
            isExternal = true,
        )
        val spanish = SubtitleTrack(index = 0, id = "0", label = "Spanish", language = "es")
        val controller = recordingController(listOf(spanish, external))
        val runtime = runtime(controller)
        val addon = AddonSubtitle(
            id = "addon-en",
            url = "https://example.com/episode-1-en.srt",
            language = "en",
            display = "English",
        )
        runtime.subtitleTracks = listOf(spanish, external)
        controller.attachmentUrl = addon.url
        runtime.addonSubtitles = listOf(addon)
        runtime.selectedAddonSubtitleId = addon.selectionKey
        runtime.useCustomSubtitles = true
        runtime.selectedSubtitleIndex = -1
        runtime.subtitlesVisible = false

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertEquals(listOf(7), controller.subtitleSelections)
        assertTrue(controller.externalClears.isEmpty())
        assertTrue(controller.subtitleUrls.isEmpty())
        val saved = requireNotNull(runtime.captionReplayWindow).saved
        assertEquals(7, saved.loadedExternalIndex)
        assertTrue(saved.useCustomSubtitles)
        assertEquals(addon.selectionKey, saved.addonKey)
        assertFalse(saved.visible)

        runtime.landedSample(90_000)
        runtime.landedSample(100_000)

        assertNull(runtime.captionReplayWindow)
        assertTrue(runtime.useCustomSubtitles)
        assertEquals(addon.selectionKey, runtime.selectedAddonSubtitleId)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertEquals(listOf(7, 7), controller.subtitleSelections)
        assertTrue(controller.externalClears.isEmpty())
        assertTrue(controller.subtitleUrls.isEmpty())
        assertFalse(runtime.subtitlesVisible)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun switchingAwayFromALoadedExternalTrackDoesNotRemoveIt() {
        val external = SubtitleTrack(
            index = 7,
            id = "ext-en",
            label = "English",
            language = "en",
            isSelected = true,
            isExternal = true,
        )
        val spanish = SubtitleTrack(index = 0, id = "0", label = "Spanish", language = "es")
        val controller = recordingController(listOf(spanish, external))
        val runtime = runtime(controller)
        runtime.playerSettingsUiState = PlayerSettingsUiState(preferredSubtitleLanguage = "es")
        val addon = AddonSubtitle(
            id = "addon-en",
            url = "https://example.com/episode-1-en.srt",
            language = "en",
            display = "English",
        )
        runtime.subtitleTracks = listOf(spanish, external)
        controller.attachmentUrl = addon.url
        runtime.addonSubtitles = listOf(addon)
        runtime.selectedAddonSubtitleId = addon.selectionKey
        runtime.useCustomSubtitles = true
        runtime.selectedSubtitleIndex = -1
        runtime.subtitlesVisible = false

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.landedSample(90_000)
        runtime.landedSample(100_000)

        assertEquals(listOf(0, 7), controller.subtitleSelections)
        assertTrue(controller.externalClears.isEmpty())
        assertTrue(controller.subtitleUrls.isEmpty())
        assertTrue(runtime.useCustomSubtitles)
        assertFalse(runtime.subtitlesVisible)
    }

    @Test
    fun hidingDuringTheWindowStaysHidden() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertTrue(runtime.subtitlesVisible)

        assertTrue(runtime.handlePlayerControlsEvent("subtitleVisibility", 0.0))

        assertNull(runtime.captionReplayWindow)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(listOf(true, false, false), controller.visibility)
        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 90_000))
        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100_000))
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
    }

    @Test
    fun aReplacedPlayerStartsWithSubtitlesVisible() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.selectedSubtitleIndex = 4
        runtime.subtitlesVisible = false

        runtime.resetIdentityStateIfNeeded()

        assertTrue(runtime.subtitlesVisible)
        runtime.subtitleTracks = controller.getSubtitleTracks()
        runtime.selectedSubtitleIndex = 4
        runtime.hasScannedTextTracksOnce = true
        runtime.trackPreferenceRestoreApplied = true
        runtime.preferredSubtitleSelectionApplied = true
        runtime.playbackSnapshot = runtime.playbackSnapshot.copy(positionMs = 100_000)

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        assertNull(runtime.captionReplayWindow)
        assertTrue(controller.subtitleSelections.isEmpty())
        assertTrue(runtime.subtitlesVisible)
    }

    @Test
    fun refreshingTracksDoesNotRevealAHiddenSubtitle() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.selectedSubtitleIndex = 4
        runtime.subtitlesVisible = false
        runtime.subtitleTracks = controller.getSubtitleTracks().map { track ->
            track.copy(isSelected = track.index == 4)
        }

        runtime.refreshTracks()

        assertFalse(runtime.subtitlesVisible)
    }

    @Test
    fun aShortOpeningRestoresWhenTheNextSampleIsAlreadyPastTheMark() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.playbackSnapshot = runtime.playbackSnapshot.copy(positionMs = 100)

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        val window = requireNotNull(runtime.captionReplayWindow)
        assertEquals(100, window.restoreAtPositionMs)
        assertEquals(0, window.seekTargetMs)
        assertTrue(runtime.subtitlesVisible)

        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100))
        assertNotNull(runtime.captionReplayWindow)

        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 250))
        assertNotNull(runtime.captionReplayWindow)
        assertTrue(runtime.subtitlesVisible)

        runtime.landedSample(250)
        assertNull(runtime.captionReplayWindow)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(listOf(true, false), controller.visibility)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun aForwardSampleBeforeALongRewindLandsDoesNotRestore() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()

        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100_200))

        assertTrue(runtime.subtitlesVisible)
        assertEquals(4, runtime.selectedSubtitleIndex)
        assertTrue(runtime.captionReplay.state is CaptionReplayState.SeekRequested)

        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100_200, seekSerial = 1))
        assertTrue(runtime.captionReplay.state is CaptionReplayState.SeekRequested)
        runtime.landedSample(90_000)
        assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)
    }

    @Test
    fun anExplicitShowDuringTheWindowRestoresThenShowsTheSavedChoice() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertTrue(runtime.subtitlesVisible)

        assertTrue(runtime.handlePlayerControlsEvent("subtitleVisibility", 1.0))

        assertNull(runtime.captionReplayWindow)
        assertTrue(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertEquals(listOf(true, false, true), controller.visibility)
        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 90_000))
        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 100_000))
        assertTrue(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertNull(runtime.captionReplayWindow)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun aHideAfterTheWindowEndsStaysHidden() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.landedSample(90_000)
        runtime.landedSample(100_000)
        assertNull(runtime.captionReplayWindow)
        assertFalse(runtime.subtitlesVisible)

        assertTrue(runtime.handlePlayerControlsEvent("subtitleVisibility", 0.0))

        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertNull(runtime.captionReplayWindow)
    }

    @Test
    fun aSampleAheadOfAShortPressDoesNotRestoreUntilTheSeekLands() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.playbackSnapshot = runtime.playbackSnapshot.copy(positionMs = 600)

        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertTrue(runtime.subtitlesVisible)

        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 700))
        assertNotNull(runtime.captionReplayWindow)
        assertTrue(runtime.subtitlesVisible)
        assertEquals(4, runtime.selectedSubtitleIndex)

        runtime.landedSample(0)
        assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)
        assertTrue(runtime.subtitlesVisible)

        runtime.landedSample(600)
        assertNull(runtime.captionReplayWindow)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
        assertTrue(controller.subtitleUrls.isEmpty())
    }

    @Test
    fun aToggleDuringReplayFromOffHidesWithoutSavingTheTrack() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertTrue(runtime.subtitlesVisible)
        assertEquals(-1, requireNotNull(runtime.captionReplayWindow).saved.builtInIndex)

        assertTrue(runtime.handlePlayerControlsEvent("toggleSubtitles", 0.0))

        assertNull(runtime.captionReplayWindow)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertEquals(listOf(4, -1), controller.subtitleSelections)
        assertEquals(listOf(true, false, false), controller.visibility)
        runtime.landedSample(90_000)
        runtime.landedSample(100_000)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
        assertTrue(controller.subtitleUrls.isEmpty())
    }

    @Test
    fun aToggleWhileOffSelectsATrackAndSavesIt() {
        val controller = recordingController()
        val runtime = runtime(controller)

        assertTrue(runtime.handlePlayerControlsEvent("toggleSubtitles", 0.0))

        assertEquals(4, runtime.selectedSubtitleIndex)
        assertTrue(runtime.subtitlesVisible)
        assertEquals(listOf(4), controller.subtitleSelections)
        val stored = PlayerTrackPreferenceStorage.load(contentId)
        assertEquals(PersistedSubtitleSelectionType.INTERNAL, stored?.subtitleType)
        assertEquals("en", stored?.subtitleLanguage)
        assertNull(runtime.captionReplayWindow)
    }

    @Test
    fun anEarlierFineSeekCannotCompleteTheReplaySeek() {
        val runtime = runtime(recordingController())
        runtime.playbackSnapshot = runtime.playbackSnapshot.copy(positionMs = 600, seekSerial = 4)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        // This is the pending fine seek, not the replay queued after it.
        runtime.updatePlaybackSnapshot(runtime.playbackSnapshot.copy(positionMs = 1_600, seekSerial = 5))
        assertNotNull(runtime.captionReplayWindow)
        assertTrue(runtime.subtitlesVisible)
    }

    @Test
    fun theRestoreMarkCannotExceedThePlayableDuration() {
        val runtime = runtime(recordingController())
        runtime.playbackSnapshot = runtime.playbackSnapshot.copy(positionMs = 600_300)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertEquals(600_000, requireNotNull(runtime.captionReplayWindow).restoreAtPositionMs)
        runtime.landedSample(590_300)
        runtime.landedSample(600_000)
        assertNull(runtime.captionReplayWindow)
        assertFalse(runtime.subtitlesVisible)
    }

    @Test
    fun terminalTransitionsRestoreOnTheDepartingController() {
        val transitions: List<Pair<String, (PlayerScreenRuntime) -> Unit>> = listOf(
            "stop" to { it.handlePlayerControlsEvent("playbackStopped", 0.0); Unit },
            "error" to { it.errorMessage = "Playback failed" },
            "replacement" to { it.playerController = recordingController() },
            "source" to { it.activeSourceUrl = "https://example.com/replacement.mp4"; it.resetIdentityStateIfNeeded() },
            "close" to { it.frozenForQuit = true; it.requestClose() },
        )
        for ((name, transition) in transitions) {
            val controller = recordingController()
            val runtime = runtime(controller)
            runtime.selectedSubtitleIndex = 0
            runtime.subtitlesVisible = false
            runtime.replayMissedLineWithCaptions()
            runtime.seekProgressSyncJob?.cancel()
            runtime.landedSample(90_000)
            transition(runtime)
            assertEquals(CaptionReplayState.Idle, runtime.captionReplay.state, name)
            assertEquals(listOf(4, 0), controller.subtitleSelections, name)
            assertEquals(listOf(true, false), controller.visibility, name)
            assertFalse(runtime.captionReplayHolding, name)
            assertNull(PlayerTrackPreferenceStorage.load(contentId), name)
        }
    }

    @Test
    fun nativeCancellationRestoresAPendingReplayOnceWithoutSpendingPausedTime() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        val id = requireNotNull(runtime.captionReplay.requestId)
        assertTrue(runtime.captionReplay.state is CaptionReplayState.SeekRequested)
        assertTrue(runtime.handlePlayerControlsEvent("replaySeekCancelled", id.toDouble()))
        assertTrue(runtime.handlePlayerControlsEvent("replaySeekCancelled", id.toDouble()))
        runtime.landedSample(90_000)
        assertEquals(CaptionReplayState.Idle, runtime.captionReplay.state)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertEquals(listOf(4, -1), controller.subtitleSelections)
        assertEquals(listOf(true, false), controller.visibility)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun anOldNativeCancellationCannotEndANewerReplayOrUndoAManualHide() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        val oldId = requireNotNull(runtime.captionReplay.requestId)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        val id = requireNotNull(runtime.captionReplay.requestId)
        runtime.handlePlayerControlsEvent("replaySeekCancelled", oldId.toDouble())
        assertEquals(id, runtime.captionReplay.requestId)
        runtime.landedSample(80_000)
        runtime.handlePlayerControlsEvent("replaySeekCancelled", oldId.toDouble())
        assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)
        runtime.handlePlayerControlsEvent("toggleSubtitles", 0.0)
        runtime.handlePlayerControlsEvent("replaySeekCancelled", id.toDouble())
        assertEquals(CaptionReplayState.Idle, runtime.captionReplay.state)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertEquals(listOf(4, -1), controller.subtitleSelections)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
    }

    @Test
    fun anEndedFlagAtTheConfirmedRewindLandingKeepsCaptionsUntilTheRestoreMark() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.playbackSnapshot = runtime.playbackSnapshot.copy(positionMs = 600_000, isEnded = true)
        runtime.subtitleDelayMs = 250
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.landedSample(590_000)
        assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)
        assertTrue(runtime.subtitlesVisible)
        assertEquals(listOf(4), controller.subtitleSelections)
        assertEquals(listOf(true), controller.visibility)
        runtime.landedSample(599_000)
        assertTrue(runtime.captionReplay.state is CaptionReplayState.WindowActive)
        assertTrue(runtime.subtitlesVisible)
        runtime.landedSample(600_000)
        assertEquals(CaptionReplayState.Idle, runtime.captionReplay.state)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertEquals(250, runtime.subtitleDelayMs)
        assertEquals(listOf(4, -1), controller.subtitleSelections)
        assertEquals(listOf(true, false), controller.visibility)
        assertNull(PlayerTrackPreferenceStorage.load(contentId))
        assertTrue(controller.subtitleUrls.isEmpty())
    }

    @Test
    fun openingTheSubtitleMenuRestoresTheChoiceBeforeShowingIt() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.handlePlayerControllerCommand(PlayerCommand.Subtitles)
        assertFalse(runtime.captionReplayHolding)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertFalse(runtime.subtitlesVisible)
    }

    @Test
    fun explicitVisibilityIsNeverInterpretedAsAToggle() {
        val runtime = runtime(recordingController())
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.handlePlayerControlsEvent("subtitleVisibility", 1.0)
        assertFalse(runtime.captionReplayHolding)
        assertTrue(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
    }

    @Test
    fun quitRestoresBeforeTheControllerIsReleased() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.stopPlaybackAndFlushForQuit()
        assertFalse(runtime.captionReplayHolding)
        assertEquals(listOf(4, -1), controller.subtitleSelections)
        assertEquals(listOf(true, false), controller.visibility)
    }

    @Test
    fun aPendingAddonLoadIsKeptAndRestoredByAddress() {
        val controller = recordingController()
        val runtime = runtime(controller)
        val addon = AddonSubtitle("pending", "https://example.invalid/pending.srt", "en", "English", "Test")
        runtime.addonSubtitles = listOf(addon)
        runtime.selectedAddonSubtitleId = addon.selectionKey
        runtime.useCustomSubtitles = true
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertEquals(listOf(4), controller.subtitleSelections, "a playable track must caption the pending load")
        runtime.landedSample(90_000)
        runtime.landedSample(100_000)
        assertEquals(addon.selectionKey, runtime.selectedAddonSubtitleId)
        assertTrue(runtime.useCustomSubtitles)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(listOf(addon.url), controller.subtitleUrls)
        assertEquals(-1, runtime.selectedSubtitleIndex)
    }

    @Test
    fun unsupportedControllersDoNotStartReplayOrSeek() {
        val controller = recordingController().apply { acknowledgesReplay = false }
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        assertFalse(runtime.captionReplayHolding)
        assertTrue(controller.seeks.isEmpty())
        assertTrue(controller.subtitleSelections.isEmpty())
        assertFalse(runtime.handlePlayerControllerCommand(PlayerCommand.ReplayWithCaptions))
    }

    @Test
    fun aPlaybackErrorDoesNotTakeTheReplayKey() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.errorMessage = "Playback stopped"
        assertFalse(runtime.handlePlayerControllerCommand(PlayerCommand.ReplayWithCaptions))
        assertTrue(controller.seeks.isEmpty())
    }

    @Test
    fun unavailableReplayIsRejectedBeforeTheKeyboardBridgeQueuesIt() = kotlinx.coroutines.test.runTest {
        val controller = recordingController().apply { acknowledgesReplay = false }
        val runtime = runtime(controller)
        PlayerControllerBridge.register(this, runtime::handlePlayerControllerCommand,
            canHandleCommand = { it != PlayerCommand.ReplayWithCaptions || runtime.canReplayCaptions })
        try {
            assertFalse(PlayerControllerBridge.dispatch(PlayerCommand.ReplayWithCaptions))
            controller.acknowledgesReplay = true
            runtime.errorMessage = "Playback stopped"
            assertFalse(PlayerControllerBridge.dispatch(PlayerCommand.ReplayWithCaptions))
            runCurrent()
            assertTrue(controller.seeks.isEmpty())
            runtime.errorMessage = null
            assertTrue(PlayerControllerBridge.dispatch(PlayerCommand.ReplayWithCaptions))
            runCurrent()
            assertEquals(listOf(-ShortRewindMs), controller.seeks)
        } finally {
            runtime.endCaptionReplay(restore = true)
            runtime.seekProgressSyncJob?.cancel()
            PlayerControllerBridge.register(null, null)
        }
    }

    @Test
    fun missingNativeEntryPointRestoresWithoutEscapingTheControlHandler() {
        val controller = recordingController().apply { failReplayLink = true }
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        assertFalse(runtime.captionReplayHolding)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
    }

    @Test
    fun lateAutoSyncEndsReplayAndKeepsItsNewChoice() {
        val controller = recordingController()
        val runtime = runtime(controller)
        val addon = AddonSubtitle("late", "https://example.invalid/late.srt", "en", "English", "Test")
        runtime.addonSubtitles = listOf(addon)
        runtime.configureAutoSyncController(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        requireNotNull(controller.applied).invoke(addon.url, 420)
        assertFalse(runtime.captionReplayHolding)
        assertEquals(addon.selectionKey, runtime.selectedAddonSubtitleId)
        assertTrue(runtime.useCustomSubtitles)
        assertEquals(420, runtime.subtitleDelayMs)
        runtime.landedSample(100_000)
        assertEquals(addon.selectionKey, runtime.selectedAddonSubtitleId)
    }

    @Test
    fun aMissingSeekReplyRestoresWhilePausedWithoutAnotherSnapshot() = kotlinx.coroutines.test.runTest {
        val runtime = runtime(recordingController())
        runtime.scope = this
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        advanceTimeBy(10_001)
        runCurrent()
        assertFalse(runtime.captionReplayHolding)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
    }

    @Test
    fun lateExternalLoadFailureEndsReplayAndDeselectsTheTemporaryTrack() {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.configureExternalSubtitleFailureListener(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        requireNotNull(controller.failed).invoke("https://example.invalid/missing.srt")
        assertFalse(runtime.captionReplayHolding)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertEquals(-1, controller.subtitleSelections.last())
        runtime.landedSample(100_000)
        assertEquals(-1, runtime.selectedSubtitleIndex)
    }

    @Test
    fun anOfflinePlaceholderExitRestoresTheSavedChoice() = kotlinx.coroutines.test.runTest {
        val controller = recordingController()
        val runtime = runtime(controller)
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        runtime.sourceFailoverForPlaceholder = true
        runtime.finishSourceFailover(null, SourceFailoverStop.Offline)
        assertFalse(runtime.captionReplayHolding)
        assertFalse(runtime.subtitlesVisible)
        assertEquals(-1, runtime.selectedSubtitleIndex)
        assertEquals(listOf(4, -1), controller.subtitleSelections)
    }

    @Test
    fun aPendingAddonDoesNotMistakeThePreviousExternalFileForItsOwnTrack() {
        val old = SubtitleTrack(7, "old", "Previous", "en", isSelected = true, isExternal = true)
        val controller = recordingController(listOf(old))
        val runtime = runtime(controller)
        val addon = AddonSubtitle("new", "https://example.invalid/new.srt", "en", "English", "Test")
        runtime.addonSubtitles = listOf(addon)
        runtime.selectedAddonSubtitleId = addon.selectionKey
        runtime.useCustomSubtitles = true
        controller.attachmentUrl = "/tmp/adjusted.srt"
        controller.attachmentPending = true
        runtime.replayMissedLineWithCaptions()
        runtime.seekProgressSyncJob?.cancel()
        assertEquals(listOf(7), controller.subtitleSelections, "a playable track may be borrowed without changing the pending choice")
        assertEquals("/tmp/adjusted.srt", runtime.captionReplayWindow?.saved?.addonUrl)
        controller.replaceTracks(listOf(old.copy(index = 8, id = "new")))
        controller.attachmentPending = false
        runtime.landedSample(90_000)
        runtime.landedSample(100_000)
        assertEquals(listOf(7, 8), controller.subtitleSelections)
        assertEquals(addon.selectionKey, runtime.selectedAddonSubtitleId)
        assertFalse(runtime.subtitlesVisible)
    }

    private fun PlayerScreenRuntime.landedSample(positionMs: Long) {
        val controller = playerController as RecordingController
        val id = controller.replayRequests.lastOrNull() ?: playbackSnapshot.completedReplaySeekId
        updatePlaybackSnapshot(playbackSnapshot.copy(positionMs = positionMs,
            seekSerial = controller.replayRequests.size.toLong(), completedReplaySeekId = id))
    }

    private fun recordingController(
        tracks: List<SubtitleTrack> = listOf(
            SubtitleTrack(index = 0, id = "0", label = "Spanish", language = "es"),
            SubtitleTrack(index = 4, id = "4", label = "English", language = "en"),
        ),
    ) = RecordingController(tracks)

    private fun runtime(controller: RecordingController) = captionReplayRuntimeForTest(controller, scope, contentId)

    private class RecordingController(
        tracks: List<SubtitleTrack>,
    ) : PlayerEngineController, com.nuvio.app.features.autosync.AutoSyncPlayerController {
        var acknowledgesReplay = true
        var failReplayLink = false
        var applied: ((String, Int) -> Unit)? = null
        var failed: ((String) -> Unit)? = null
        override fun setOnExternalSubtitleLoadFailed(listener: ((String) -> Unit)?) { failed = listener }
        override fun setAutoSyncAppliedListener(listener: ((String, Int) -> Unit)?) { applied = listener }
        override fun cancelForManualSubtitleDelay() = Unit
        override fun setAutoSyncSubtitleCandidates(candidates: List<com.nuvio.app.features.autosync.AutoSyncSubtitleCandidate>) = Unit
        override fun setSubtitleUriWithAutoSync(url: String) = setSubtitleUri(url)
        override fun setSubtitleUriWithSelectedAutoSync(url: String) = setSubtitleUri(url)
        override fun setSubtitleUriWithRestoredAutoSync(url: String) = setSubtitleUri(url)

        val seeks = mutableListOf<Long>()
        val replayRequests = mutableListOf<Long>()
        override val confirmsCaptionReplaySeeks get() = acknowledgesReplay
        override fun seekToForCaptionReplay(positionMs: Long, requestId: Long) {
            replayRequests += requestId
            seekTo(positionMs)
        }
        override fun seekByForCaptionReplay(offsetMs: Long, requestId: Long) {
            if (failReplayLink) throw UnsatisfiedLinkError("missing replay entry point")
            replayRequests += requestId
            seekBy(offsetMs)
        }
        var attachmentUrl: String? = null
        var attachmentPending = false
        override fun externalSubtitleAttachment(): PlayerSubtitleAttachment? = attachmentUrl?.let {
            PlayerSubtitleAttachment(it, if (attachmentPending) -1 else tracks.firstOrNull { track -> track.isExternal }?.index ?: -1)
        }
        fun replaceTracks(value: List<SubtitleTrack>) { tracks = value }
        val subtitleUrls = mutableListOf<String>()
        val subtitleSelections = mutableListOf<Int>()
        val externalClears = mutableListOf<Int>()
        val visibility = mutableListOf<Boolean>()
        val delays = mutableListOf<Int>()
        private var tracks = tracks

        override fun setSubtitleUri(url: String) {
            subtitleUrls += url
            attachmentUrl = url
        }

        override fun selectSubtitleTrack(index: Int) {
            subtitleSelections += index
            tracks = tracks.map { track -> track.copy(isSelected = track.index == index) }
        }

        override fun clearExternalSubtitleAndSelect(trackIndex: Int) {
            externalClears += trackIndex
        }

        override fun clearExternalSubtitle() {
            externalClears += -1
        }

        override fun setSubtitleVisible(visible: Boolean) {
            visibility += visible
        }

        override fun setSubtitleDelayMs(delayMs: Int) {
            delays += delayMs
        }

        override fun getAudioTracks() = emptyList<AudioTrack>()
        override fun getSubtitleTracks() = tracks
        override fun play() = Unit
        override fun pause() = Unit
        override fun seekTo(positionMs: Long) = Unit
        override fun seekBy(offsetMs: Long) {
            seeks += offsetMs
        }
        override fun retry() = Unit
        override fun setPlaybackSpeed(speed: Float) = Unit
        override fun applyAudioLanguagePreferences(languages: List<String>) = Unit
        override fun selectAudioTrack(index: Int) = Unit
    }
}

internal fun captionReplayRuntimeForTest(controller: PlayerEngineController, testScope: CoroutineScope, contentId: String) = PlayerScreenRuntime(
    PlayerScreenArgs(
        profileId = 1,
        title = "Series",
        sourceUrl = "https://example.com/episode-1.mp4",
        sourceAudioUrl = null,
        sourceHeaders = emptyMap(),
        sourceResponseHeaders = emptyMap(),
        streamType = null,
        providerName = "Test",
        streamTitle = "Episode 1",
        streamSubtitle = null,
        initialBingeGroup = null,
        pauseDescription = null,
        onBack = {},
        onOpenInExternalPlayer = null,
        onOpenExternalUrl = null,
        modifier = Modifier,
        logo = null,
        poster = null,
        background = null,
        seasonNumber = 1,
        episodeNumber = 1,
        episodeTitle = "Episode 1",
        episodeThumbnail = null,
        contentType = "series",
        videoId = "$contentId:1:1",
        parentMetaId = contentId,
        parentMetaType = "series",
        providerAddonId = "test",
        torrentInfoHash = null,
        torrentFileIdx = null,
        torrentFilename = null,
        torrentTrackers = emptyList(),
        initialPositionMs = 0L,
        initialProgressFraction = null,
    ),
).apply {
    scope = testScope
    playerSettingsUiState = PlayerSettingsUiState(preferredSubtitleLanguage = "en")
    playerController = controller
    subtitleTracks = controller.getSubtitleTracks()
    playbackSnapshot = PlayerPlaybackSnapshot(
        isLoading = false,
        isPlaying = false,
        positionMs = 100_000,
        durationMs = 600_000,
    )
    selectedSubtitleIndex = -1
    subtitlesVisible = false
    hasScannedTextTracksOnce = true
    trackPreferenceRestoreApplied = true
    preferredSubtitleSelectionApplied = true
}
