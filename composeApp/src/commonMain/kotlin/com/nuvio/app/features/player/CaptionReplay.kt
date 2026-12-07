package com.nuvio.app.features.player

import com.nuvio.app.features.party.OwnSeek
import com.nuvio.app.features.party.PartyRepository
import com.nuvio.app.features.party.PartySync
import com.nuvio.app.isDesktop
import kotlin.math.max

/** How far a missed line is rewound. The player already seeks in 10 second steps. */
internal const val ShortRewindMs = 10_000L

internal data class CaptionReplayChoice(
    val builtInIndex: Int = -1,
    val addonKey: String? = null,
    val addonUrl: String? = null,
    val visible: Boolean = false,
    val delayMs: Int = 0,
    val styleStamp: String = "",
    val useCustomSubtitles: Boolean = false,
    val explicitSelection: Boolean = false,
    val preferredApplied: Boolean = false,
    val loadedExternalIndex: Int = -1,
) {
    /** Subtitles the person is actually watching. A hidden track still counts as off. */
    val showing: Boolean
        get() = visible && (
            builtInIndex >= 0 ||
                !addonKey.isNullOrBlank() ||
                loadedExternalIndex >= 0
            )
}

internal data class CaptionReplayWindow(
    val saved: CaptionReplayChoice,
    val restoreAtPositionMs: Long,
    val temporaryTrackIndex: Int,
    val seekTargetMs: Long = 0,
)

internal enum class CaptionReplayStep {
    Rewind,
    RewindNoCaptions,
    ShowCaptions,
}

internal data class CaptionReplayPlan(
    val step: CaptionReplayStep,
    val seekOffsetMs: Long,
    val window: CaptionReplayWindow?,
    val applyTrackIndex: Int?,
    val savesPreference: Boolean,
    val announceNoCaptions: Boolean,
)

internal fun planCaptionReplay(
    positionMs: Long,
    choice: CaptionReplayChoice,
    tracks: List<SubtitleTrack>,
    preferredTargets: List<String>,
    active: CaptionReplayWindow?,
    skipMs: Long = ShortRewindMs,
    durationMs: Long = 0,
): CaptionReplayPlan {
    val offset = -skipMs
    val markMs = playableCaptionPosition(positionMs, durationMs)
    val landingMs = playableCaptionPosition(positionMs + offset, durationMs)
    if (active != null) {
        return CaptionReplayPlan(
            step = CaptionReplayStep.ShowCaptions,
            seekOffsetMs = offset,
            window = active.copy(
                restoreAtPositionMs = playableCaptionPosition(max(active.restoreAtPositionMs, markMs), durationMs),
                seekTargetMs = landingMs,
            ),
            applyTrackIndex = null,
            savesPreference = false,
            announceNoCaptions = false,
        )
    }
    if (choice.showing) {
        return CaptionReplayPlan(
            step = CaptionReplayStep.Rewind,
            seekOffsetMs = offset,
            window = null,
            applyTrackIndex = null,
            savesPreference = false,
            announceNoCaptions = false,
        )
    }
    val trackIndex = pickCaptionReplayTrackIndex(tracks, preferredTargets)
    if (trackIndex < 0) {
        return CaptionReplayPlan(
            step = CaptionReplayStep.RewindNoCaptions,
            seekOffsetMs = offset,
            window = null,
            applyTrackIndex = null,
            savesPreference = false,
            announceNoCaptions = true,
        )
    }
    // Already at the start: the rewind cannot move, so there is no stretch to caption.
    if (landingMs >= markMs) {
        return CaptionReplayPlan(
            step = CaptionReplayStep.Rewind,
            seekOffsetMs = offset,
            window = null,
            applyTrackIndex = null,
            savesPreference = false,
            announceNoCaptions = false,
        )
    }
    return CaptionReplayPlan(
        step = CaptionReplayStep.ShowCaptions,
        seekOffsetMs = offset,
        window = CaptionReplayWindow(
            saved = choice,
            restoreAtPositionMs = markMs,
            temporaryTrackIndex = trackIndex,
            seekTargetMs = landingMs,
        ),
        applyTrackIndex = trackIndex,
        savesPreference = false,
        announceNoCaptions = false,
    )
}

/**
 * Picks an embedded track already on the player. Addon addresses are not an input, so this
 * cannot search for or download a subtitle.
 */
internal fun pickCaptionReplayTrackIndex(
    tracks: List<SubtitleTrack>,
    preferredTargets: List<String>,
): Int {
    if (tracks.isEmpty()) return -1
    val listIndex = findBestInternalSubtitleTrackIndex(
        tracks = tracks,
        targets = preferredTargets,
        normalOnly = true,
    )
    if (listIndex >= 0) return tracks[listIndex].index
    return tracks.firstOrNull { !it.isForced }?.index ?: tracks.first().index
}

internal fun captionReplayLanguageTargets(
    preferred: String,
    secondary: String?,
    deviceLanguages: List<String> = emptyList(),
): List<String> = resolvePreferredSubtitleLanguageTargets(
    preferredSubtitleLanguage = preferred,
    secondaryPreferredSubtitleLanguage = secondary,
    deviceLanguages = deviceLanguages,
).filter { target ->
    target != SubtitleLanguageOption.NONE &&
        target != SubtitleLanguageOption.FORCED &&
        target != SubtitleLanguageOption.DEVICE
}

internal enum class SubtitleToggle {
    Hide,
    Show,
    SelectTrack,
}

/**
 * V toggles what the player is showing. A replay that has already turned captions on
 * hides, including when the page still believes no track is selected. Selecting a track
 * is only for a player that is fully off.
 */
internal fun nextSubtitleToggle(
    replayActive: Boolean,
    visible: Boolean,
    trackSelected: Boolean,
): SubtitleToggle = when {
    replayActive || (visible && trackSelected) -> SubtitleToggle.Hide
    trackSelected -> SubtitleToggle.Show
    else -> SubtitleToggle.SelectTrack
}

/**
 * While a replay is showing, a request that repeats the current visibility is the page's
 * stale flag. That key toggles the player. Any other request is applied as sent, including
 * a matching value once the replay has already ended.
 */
internal fun nextSubtitleVisibility(
    requestedVisible: Boolean,
    currentVisible: Boolean,
    replayActive: Boolean,
): Boolean = if (replayActive && requestedVisible == currentVisible) {
    !currentVisible
} else {
    requestedVisible
}

/** Captions follow a seek only when that seek is allowed to move the playhead. */
internal fun captionsFollowThisSeek(
    partyLocked: Boolean,
    decision: OwnSeek?,
): Boolean {
    if (!partyLocked) return true
    return decision is OwnSeek.Behind
}

internal fun PlayerScreenRuntime.replayMissedLineWithCaptions() {
    val offset = -ShortRewindMs
    if (isPartyControlLocked) {
        val decision = previewPartySeek(offset)
        if (!captionsFollowThisSeek(partyLocked = true, decision = decision)) {
            seekPlayerBy(offset)
            return
        }
    }
    val positionMs = if (captionReplay.state is CaptionReplayState.SeekRequested) {
        captionReplayWindow!!.seekTargetMs
    } else currentPlaybackPositionMs()
    val plan = planCaptionReplay(
        positionMs = positionMs,
        durationMs = playbackSnapshot.durationMs,
        choice = currentCaptionReplayChoice(),
        tracks = subtitleTracks,
        preferredTargets = captionReplayLanguageTargets(
            preferred = playerSettingsUiState.preferredSubtitleLanguage,
            secondary = playerSettingsUiState.secondaryPreferredSubtitleLanguage,
            deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
        ),
        active = captionReplayWindow,
    )
    val controller = playerController ?: return
    captionReplay.request(plan.window, playbackSnapshot, controller.confirmsCaptionReplaySeeks)
    try {
        plan.applyTrackIndex?.let { applyTemporaryCaptionTrack(it) }
        if (plan.announceNoCaptions) showCaptionReplayNotice(captionReplayNoCaptionsText)
        captionReplay.dispatchSeek { seekPlayerBy(plan.seekOffsetMs) }
    } catch (failure: Exception) {
        endCaptionReplay(restore = true)
        throw failure
    }
}

internal fun PlayerScreenRuntime.endCaptionReplay(restore: Boolean) {
    applyCaptionReplayRestore(captionReplay.end(restore))
}

/** A different seek ends temporary captions before its own command is sent. */
internal fun PlayerScreenRuntime.noteUserSeekEndsCaptionReplay() {
    if (captionReplay.dispatchingSeekId != null) return
    endCaptionReplay(restore = true)
}

internal fun PlayerScreenRuntime.advanceCaptionReplayFromPosition(positionMs: Long) {
    applyCaptionReplayRestore(captionReplay.sample(playbackSnapshot.copy(positionMs = positionMs)))
}

internal fun PlayerScreenRuntime.cancelCaptionReplaySeek(requestId: Long) {
    applyCaptionReplayRestore(captionReplay.cancelSeek(requestId))
}

private fun PlayerScreenRuntime.applyCaptionReplayRestore(saved: CaptionReplayChoice?) {
    if (saved == null) return
    try {
        restoreCaptionChoice(saved)
    } finally {
        captionReplay.restored()
    }
}

internal fun PlayerScreenRuntime.captionReplayBeforeSubtitleEvent(type: String) {
    when (type) {
        "selectBuiltInSubtitleTrack",
        "selectAddonSubtitle",
        "subtitleVisibility",
        -> endCaptionReplay(restore = false)
        "subtitleDelayDelta",
        "subtitleDelayReset",
        "subtitleAutoSyncCapture",
        "subtitleAutoSyncReload",
        "subtitleAutoSyncCue",
        "subtitleFontSizeDelta",
        "subtitleOutlineToggle",
        "subtitleBoldToggle",
        "subtitleBottomOffsetDelta",
        "subtitleTextColor",
        "subtitleOutlineColor",
        "subtitleBackgroundColor",
        "subtitleBackgroundOpacity",
        "subtitleFontImport",
        "subtitleFontRemove",
        "subtitleTextOpacity",
        "subtitleFont",
        "subtitleShadowToggle",
        "subtitleShadowOpacityDelta",
        "subtitleShadowSizeDelta",
        "subtitleStyleReset",
        -> endCaptionReplay(restore = true)
    }
}

private fun PlayerScreenRuntime.currentCaptionReplayChoice(): CaptionReplayChoice {
    val addon = if (useCustomSubtitles) selectedAddonSubtitle else null
    val loadedExternalIndex = if (useCustomSubtitles) loadedExternalSubtitleIndex() else -1
    return CaptionReplayChoice(
        builtInIndex = if (useCustomSubtitles) -1 else selectedSubtitleIndex,
        addonKey = addon?.selectionKey,
        addonUrl = addon?.url,
        visible = subtitlesVisible,
        delayMs = subtitleDelayMs,
        styleStamp = subtitleStyle.appearance.fontId,
        useCustomSubtitles = useCustomSubtitles,
        explicitSelection = isUserExplicitSubtitleSelection,
        preferredApplied = preferredSubtitleSelectionApplied,
        loadedExternalIndex = loadedExternalIndex,
    )
}

/** The external file already in the player. Selecting it again must not remove or download it. */
private fun PlayerScreenRuntime.loadedExternalSubtitleIndex(): Int =
    subtitleTracks.firstOrNull { it.isSelected }?.index
        ?: subtitleTracks.firstOrNull { it.isExternal }?.index
        ?: -1

private fun PlayerScreenRuntime.applyTemporaryCaptionTrack(trackIndex: Int) {
    playerController?.selectSubtitleTrack(trackIndex)
    selectedSubtitleIndex = trackIndex
    selectedAddonSubtitleId = null
    useCustomSubtitles = false
    subtitlesVisible = true
    playerController?.setSubtitleVisible(true)
}

private fun PlayerScreenRuntime.restoreCaptionChoice(saved: CaptionReplayChoice) {
    isUserExplicitSubtitleSelection = saved.explicitSelection
    preferredSubtitleSelectionApplied = saved.preferredApplied
    subtitlesVisible = saved.visible
    when {
        saved.useCustomSubtitles && saved.loadedExternalIndex >= 0 -> {
            selectedAddonSubtitleId = saved.addonKey
            selectedSubtitleIndex = -1
            useCustomSubtitles = true
            playerController?.selectSubtitleTrack(saved.loadedExternalIndex)
            playerController?.setSubtitleVisible(saved.visible)
        }
        saved.useCustomSubtitles -> {
            selectedAddonSubtitleId = saved.addonKey
            selectedSubtitleIndex = -1
            useCustomSubtitles = true
            playerController?.setSubtitleVisible(saved.visible)
        }
        saved.builtInIndex >= 0 -> {
            playerController?.selectSubtitleTrack(saved.builtInIndex)
            selectedSubtitleIndex = saved.builtInIndex
            selectedAddonSubtitleId = null
            useCustomSubtitles = false
            playerController?.setSubtitleVisible(saved.visible)
        }
        else -> {
            playerController?.selectSubtitleTrack(-1)
            selectedSubtitleIndex = -1
            selectedAddonSubtitleId = null
            useCustomSubtitles = false
            playerController?.setSubtitleVisible(saved.visible)
        }
    }
}

private fun PlayerScreenRuntime.showCaptionReplayNotice(text: String) {
    if (text.isBlank()) return
    if (isDesktop) {
        playerNotificationMessage = text
        playerNotificationToken += 1
    } else {
        showGestureMessage(text)
    }
}

private fun PlayerScreenRuntime.previewPartySeek(offsetMs: Long): OwnSeek? {
    val fromMs = pendingSeekTarget
        ?.takeIf { (_, mark) -> mark.elapsedNow() < PendingSeekWindow }
        ?.first
        ?: currentPlaybackPositionMs()
    val requestedMs = (fromMs + offsetMs).coerceAtLeast(0L).let { value ->
        val durationMs = playbackSnapshot.durationMs
        if (durationMs > 0L) value.coerceAtMost(durationMs) else value
    }
    val playback = PartyRepository.playback.value ?: return OwnSeek.Behind(requestedMs)
    val partyPositionMs = PartySync.expectedPositionMs(
        playback,
        PartyRepository.nowMs(),
        playbackSnapshot.durationMs,
    )
    return PartySync.ownSeek(requestedMs, partyPositionMs, partyBehind)
}
