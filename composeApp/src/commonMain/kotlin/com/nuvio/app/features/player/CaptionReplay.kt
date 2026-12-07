package com.nuvio.app.features.player

import com.nuvio.app.features.party.OwnSeek
import com.nuvio.app.features.party.PartyRepository
import com.nuvio.app.features.party.PartySync
import com.nuvio.app.isDesktop
import kotlin.math.max

/** How far a missed line is rewound. The player already seeks in 10 second steps. */
internal const val ShortRewindMs = 10_000L

/** A snapshot this far behind the press means the rewind has landed. */
internal const val CaptionReplayArmGapMs = 500L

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
) {
    /** Subtitles the person is actually watching. A hidden track still counts as off. */
    val showing: Boolean
        get() = visible && (builtInIndex >= 0 || !addonKey.isNullOrBlank())
}

internal data class CaptionReplayWindow(
    val saved: CaptionReplayChoice,
    val restoreAtPositionMs: Long,
    val temporaryTrackIndex: Int,
    val caughtUpArmed: Boolean = false,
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

internal enum class CaptionReplayTick {
    Keep,
    Restore,
}

internal data class CaptionReplayAdvance(
    val window: CaptionReplayWindow?,
    val tick: CaptionReplayTick,
)

internal data class CaptionReplayEnd(
    val window: CaptionReplayWindow?,
    val restore: CaptionReplayChoice?,
)

internal fun planCaptionReplay(
    positionMs: Long,
    choice: CaptionReplayChoice,
    tracks: List<SubtitleTrack>,
    preferredTargets: List<String>,
    active: CaptionReplayWindow?,
    skipMs: Long = ShortRewindMs,
): CaptionReplayPlan {
    val offset = -skipMs
    if (active != null) {
        return CaptionReplayPlan(
            step = CaptionReplayStep.ShowCaptions,
            seekOffsetMs = offset,
            window = active.copy(
                restoreAtPositionMs = max(active.restoreAtPositionMs, positionMs),
                caughtUpArmed = false,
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
    return CaptionReplayPlan(
        step = CaptionReplayStep.ShowCaptions,
        seekOffsetMs = offset,
        window = CaptionReplayWindow(
            saved = choice,
            restoreAtPositionMs = positionMs,
            temporaryTrackIndex = trackIndex,
        ),
        applyTrackIndex = trackIndex,
        savesPreference = false,
        announceNoCaptions = false,
    )
}

internal fun advanceCaptionReplay(
    window: CaptionReplayWindow,
    positionMs: Long,
): CaptionReplayAdvance {
    if (!window.caughtUpArmed) {
        val behindMs = window.restoreAtPositionMs - positionMs
        val landed = behindMs >= CaptionReplayArmGapMs ||
            (positionMs <= 0L && window.restoreAtPositionMs > 0L)
        return if (landed) {
            CaptionReplayAdvance(window.copy(caughtUpArmed = true), CaptionReplayTick.Keep)
        } else {
            CaptionReplayAdvance(window, CaptionReplayTick.Keep)
        }
    }
    return if (positionMs >= window.restoreAtPositionMs) {
        CaptionReplayAdvance(window = null, tick = CaptionReplayTick.Restore)
    } else {
        CaptionReplayAdvance(window, CaptionReplayTick.Keep)
    }
}

internal fun endCaptionReplayWindow(
    window: CaptionReplayWindow?,
    restore: Boolean,
): CaptionReplayEnd {
    if (window == null) return CaptionReplayEnd(window = null, restore = null)
    return if (restore) {
        CaptionReplayEnd(window = null, restore = window.saved)
    } else {
        CaptionReplayEnd(window = null, restore = null)
    }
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
    val plan = planCaptionReplay(
        positionMs = currentPlaybackPositionMs(),
        choice = currentCaptionReplayChoice(),
        tracks = subtitleTracks,
        preferredTargets = captionReplayLanguageTargets(
            preferred = playerSettingsUiState.preferredSubtitleLanguage,
            secondary = playerSettingsUiState.secondaryPreferredSubtitleLanguage,
            deviceLanguages = DeviceLanguagePreferences.preferredLanguageCodes(),
        ),
        active = captionReplayWindow,
    )
    val trackIndex = plan.applyTrackIndex
    if (trackIndex != null) {
        applyTemporaryCaptionTrack(trackIndex)
    }
    captionReplayWindow = plan.window
    captionReplayHolding = plan.window != null
    if (plan.announceNoCaptions) {
        showCaptionReplayNotice(captionReplayNoCaptionsText)
    }
    captionReplayOwnsSeek = true
    try {
        seekPlayerBy(plan.seekOffsetMs)
    } finally {
        captionReplayOwnsSeek = false
    }
}

internal fun PlayerScreenRuntime.endCaptionReplay(restore: Boolean) {
    val ended = endCaptionReplayWindow(captionReplayWindow, restore)
    captionReplayWindow = null
    val saved = ended.restore
    if (saved != null) {
        captionReplayHolding = true
        restoreCaptionChoice(saved)
    }
    captionReplayHolding = false
}

/** A seek, episode change, or close ends the temporary captions and puts the old choice back. */
internal fun PlayerScreenRuntime.noteUserSeekEndsCaptionReplay() {
    if (captionReplayOwnsSeek || captionReplayWindow == null) return
    endCaptionReplay(restore = true)
}

internal fun PlayerScreenRuntime.advanceCaptionReplayFromPosition(positionMs: Long) {
    val window = captionReplayWindow ?: return
    val advance = advanceCaptionReplay(window, positionMs)
    captionReplayWindow = advance.window
    if (advance.tick == CaptionReplayTick.Restore) {
        captionReplayHolding = true
        restoreCaptionChoice(window.saved)
        captionReplayHolding = false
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
    )
}

private fun PlayerScreenRuntime.applyTemporaryCaptionTrack(trackIndex: Int) {
    if (useCustomSubtitles) {
        playerController?.clearExternalSubtitleAndSelect(trackIndex)
    } else {
        playerController?.selectSubtitleTrack(trackIndex)
    }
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
        saved.useCustomSubtitles && !saved.addonUrl.isNullOrBlank() -> {
            selectedAddonSubtitleId = saved.addonKey
            selectedSubtitleIndex = -1
            useCustomSubtitles = true
            playerController?.setSubtitleUri(saved.addonUrl)
            playerController?.setSubtitleVisible(saved.visible)
        }
        saved.builtInIndex >= 0 -> {
            if (useCustomSubtitles) {
                playerController?.clearExternalSubtitleAndSelect(saved.builtInIndex)
            } else {
                playerController?.selectSubtitleTrack(saved.builtInIndex)
            }
            selectedSubtitleIndex = saved.builtInIndex
            selectedAddonSubtitleId = null
            useCustomSubtitles = false
            playerController?.setSubtitleVisible(saved.visible)
        }
        else -> {
            if (useCustomSubtitles) {
                playerController?.clearExternalSubtitle()
            }
            playerController?.selectSubtitleTrack(-1)
            selectedSubtitleIndex = -1
            selectedAddonSubtitleId = null
            useCustomSubtitles = false
            subtitlesVisible = false
            playerController?.setSubtitleVisible(false)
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
