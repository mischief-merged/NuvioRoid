package com.nuvio.app.features.player.desktop

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlayerControlsPollingTest {
    @Test
    fun position_updates_only_the_timeline_and_timed_prompts() = runScript("""
        window.playerUpdate(update);
        check(chrome === 0, 'position redrew chrome');
        check(progress === 1 && marks === 1 && prompts === 0, 'time displays did not update');
        check(state.positionMs === 1250 && state.bufferedPositionMs === 3000, 'lost timing');
    """)

    @Test
    fun pause_duration_and_track_changes_refresh_the_controls() = runScript("""
        window.playerUpdate({...update, paused: true});
        check(chrome === 1 && state.isPlaying === false, 'pause did not update');
        window.playerUpdate({...update, duration: 100});
        check(chrome === 2 && state.durationMs === 100000, 'duration did not update');
        activeModal = 'audio';
        window.playerUpdate({...update, audioTracks: [{id: 1}]});
        check(chrome === 3 && modals === 1, 'tracks did not update');
    """)

    @Test
    fun scrubbing_uses_the_drag_position_and_keeps_the_native_sample() = runScript("""
        isScrubbing = true; scrubPositionMs = 45000;
        window.playerUpdate(update);
        check(lastPosition === 45000, 'drag jumped to native position');
        check(state.positionMs === 1250, 'native sample was discarded');
    """)

    @Test
    fun a_controls_message_does_not_move_the_timeline_back() = runScript("""
        window.playerControls({...controls, isFullscreen: true});
        check(state.positionMs === 600000, 'first message did not set the starting position');
        window.playerUpdate({...update, position: 1800, bufferedPosition: 1830, duration: 3600});
        window.playerControls({...controls, isFullscreen: false});
        check(state.isFullscreen === false, 'controls message was not applied');
        check(state.positionMs === 1800000, 'timeline jumped back to ' + state.positionMs);
        check(state.bufferedPositionMs === 1830000, 'buffer bar jumped back to ' + state.bufferedPositionMs);
        check(state.durationMs === 3600000, 'duration replaced by ' + state.durationMs);
    """)

    private fun runScript(checks: String) {
        val source = listOf(File("src/desktopMain/resources/player-ui/controls.js"),
            File("composeApp/src/desktopMain/resources/player-ui/controls.js")).first { it.isFile }.readText()
        val handler = source.substringAfter("window.playerUpdate = update => {")
            .substringBefore("\nconst handleNativeModalNavigation")
        val controlsHandler = source.substringAfter("window.playerControls = nextState => {")
            .substringBefore("\n};\n")
        val script = """
            let state = {durationMs:90000, positionMs:0, bufferedPositionMs:0, isPlaying:true,
                isLoading:false, volumeLevel:1, audioTracks:[], subtitleTracks:[]};
            let window = {clearTimeout() {}};
            let sleepFadeVolumeLatch = false, pendingIsPlaying = null, pendingPlaybackTimer = 0;
            let lastNativeIsPlaying = true, appliedRememberedVolume = true, preMuteVolumeLevel = 1;
            let activeModal = '', activeSubtitleLanguageKey = '', pendingSubtitleOptionId = '';
            let isScrubbing = false, scrubPositionMs = 0;
            let hasReceivedPlayerUpdate = false, hasReceivedPlayerControls = false;
            let lastKotlinControlsVisible, pendingSettingToastCommand = '';
            const submitIntroDraft = {};
            const onlySleepClockChanged = () => false;
            const closePlayerModal = () => {}, openPlayerModal = () => {}, showPlayerToast = () => {};
            const applyPartyControls = () => {}, finishSubtitleMenuOpen = () => {};
            const clearPendingCustomSubtitleStyling = () => {};
            const resetSubtitleSelectionState = () => {}, render = () => {};
            const controls = {durationMs:0, positionMs:600000, bufferedPositionMs:0, controlsVisible:true};
            let chrome = 0, progress = 0, marks = 0, prompts = 0, modals = 0, lastPosition = -1;
            const normalizeTracks = tracks => tracks || [];
            const trackListSignature = JSON.stringify;
            const clampVolumeLevel = value => value;
            const syncVolumeControl = () => {};
            const renderChrome = () => { chrome++; };
            const renderActiveModal = () => { modals++; };
            const setProgress = position => { progress++; lastPosition = position; };
            const renderChapterMarks = () => { marks++; };
            const renderNativePlaybackPrompts = () => { prompts++; };
            const update = {duration:90, position:1.25, bufferedPosition:3, paused:false,
                loading:false, volumeLevel:1, audioTracks:[], subtitleTracks:[]};
            const check = (condition, message) => { if (!condition) throw Error(message); };
            window.playerUpdate = update => {
            ${handler}
            window.playerControls = nextState => {
            ${controlsHandler}
            };
            ${checks}
        """.trimIndent()
        val process = ProcessBuilder("node", "-e", script).redirectErrorStream(true).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS), "control check did not finish")
        assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
    }
}
