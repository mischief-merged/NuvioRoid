package com.nuvio.app.features.player.desktop

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.*

class CaptionReplayControlsMenuTest {
    @Test
    fun openingSubtitlesWaitsForTheRestoredChoice() = runScript("""
        openPlayerModal('subtitles');
        check(activeModal === '' && highlights.length === 0, 'temporary selection flashed before restore');
        check(events[0] === 'nativeModalState' && events[1] === 'subtitleMenuOpened', 'the waiting menu did not take input before requesting restore');
        finishSubtitleMenuOpen();
        check(activeModal === '', 'a stale document opened the menu');
        state = {...state, selectedSubtitleLanguageKey:'__off__', subtitleMenuReadyToken:1};
        finishSubtitleMenuOpen();
        check(activeModal === 'subtitles', 'confirmed state did not open the menu');
        check(highlights.join(',') === '__off__', 'the menu painted a temporary language');
    """)

    @Test
    fun anotherPanelCancelsTheWaitingSubtitleMenu() = runScript("""
        openPlayerModal('subtitles');
        check(activeModal === '', 'temporary selection flashed before restore');
        openPlayerModal('audio');
        state.subtitleMenuReadyToken = 1;
        finishSubtitleMenuOpen();
        check(activeModal === 'audio', 'a late acknowledgement stole the active panel');
    """)

    @Test
    fun unchangedOffSelectionStillWaitsForItsOwnAcknowledgement() = runScript("""
        state.selectedSubtitleLanguageKey = '__off__';
        openPlayerModal('subtitles');
        check(activeModal === '', 'the old document was accepted');
        finishSubtitleMenuOpen();
        check(activeModal === '', 'a document without an acknowledgement opened the panel');
        state.subtitleMenuReadyToken = 1;
        finishSubtitleMenuOpen();
        check(highlights.join(',') === '__off__', 'unchanged selection never opened');
    """)

    @Test
    fun closingAWaitingMenuReleasesInputAndRejectsItsLateReply() = runScript("""
        openPlayerModal('subtitles');
        closePlayerModal(true);
        check(modalValues.join(',') === '1,0', 'the cancelled menu kept input');
        state.subtitleMenuReadyToken = 1;
        finishSubtitleMenuOpen();
        check(activeModal === '' && highlights.length === 0, 'a cancelled request reopened the menu');
    """)

    private fun runScript(checks: String) {
        val source = listOf(File("src/desktopMain/resources/player-ui/controls.js"),
            File("composeApp/src/desktopMain/resources/player-ui/controls.js")).first { it.isFile }.readText()
        val open = "const openPlayerModal = " + source.substringAfter("const openPlayerModal = ")
            .substringBefore("\nconst onEpisodesModalClosed")
        val finish = if (source.contains("const finishSubtitleMenuOpen = ")) {
            "const finishSubtitleMenuOpen = " + source.substringAfter("const finishSubtitleMenuOpen = ").substringBefore("\nconst ")
        } else ""
        val close = "const closePlayerModal = " + source.substringAfter("const closePlayerModal = ")
            .substringBefore("\nconst finishSubtitleMenuOpen")
        val script = """
            let state = {selectedSubtitleLanguageKey:'en', subtitleMenuReadyToken:0};
            let activeModal = '', activeModalFocusKey = '', activeModalFocusIndex = -1;
            let pendingSubtitleMenuToken = null, hiddenCursorTemporarilyVisible = false;
            let submitIntroDraft = {}, highlights = [], events = [], modalValues = [], fontPickerOpen = false;
            const modalByName = {subtitles:{}, audio:{}};
            const modalElements = Object.values(modalByName);
            const send = (type, value) => { events.push(type); if (type === 'nativeModalState') modalValues.push(value); };
            const check = (value, message) => { if (!value) throw Error(message); };
            const onPartyModalClosed = () => {};
            const onEpisodesModalClosed = () => {};
            const onPartyModalOpened = () => {};
            const clearChromeAutoHideTimer = () => {};
            const syncNativeChromeInteraction = () => {};
            const syncHiddenCursor = () => {};
            const resetSubtitleSelectionState = () => highlights.push(state.selectedSubtitleLanguageKey);
            const renderActiveModal = () => {};
            const setModalVisibility = () => {};
            const renderChrome = () => {};
            const noteChromeActivity = () => {};
            $close
            $open
            $finish
            $checks
        """.trimIndent()
        val process = ProcessBuilder("node", "-e", script).redirectErrorStream(true).start()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue(), process.inputStream.bufferedReader().readText())
    }
}
