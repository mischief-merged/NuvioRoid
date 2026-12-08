package com.nuvio.app.features.player.desktop

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.test.*

/** Runs the whole controls document, including its keyboard and rendering paths. */
class CaptionReplayControlsMenuTest {
    @Test
    fun openingSubtitlesWaitsForTheRestoredChoice() = runScript("""
        key('KeyC', 'c');
        check(activeModal === '' && subtitleModal.dataset.modalState !== 'open', 'temporary selection flashed');
        check(events[0].type === 'nativeModalState' && events[1].type === 'subtitleMenuOpened', 'missing restore request');
        finishSubtitleMenuOpen();
        check(activeModal === '', 'a stale document opened the menu');
        window.playerControls({...state, selectedSubtitleLanguageKey:'__off__', subtitleMenuReadyToken:1});
        check(activeModal === 'subtitles', 'confirmed state did not open the menu');
        check(activeSubtitleLanguageKey === '__off__', 'temporary language was painted');
    """)

    @Test
    fun requestingSubtitlesClosesThePreviousPanelBeforeTheReply() = runScript("""
        openPlayerModal('audio');
        key('KeyC', 'c');
        check(activeModal === '' && audioModal.dataset.modalState === 'closed', 'previous panel stayed visible while waiting');
        check(pendingSubtitleMenuToken !== null, 'keyboard did not request subtitles');
        window.playerControls({...state, subtitleMenuReadyToken:1});
        check(activeModal === 'subtitles', 'reply did not open subtitles');
    """)

    @Test
    fun playbackErrorCancelsWaitingInputAndRejectsTheLateReply() = runScript("""
        key('KeyC', 'c');
        check(pendingSubtitleMenuToken !== null, 'keyboard did not request subtitles');
        window.playerControls({...state, playbackErrorMessage:'Unavailable'});
        check(pendingSubtitleMenuToken === null, 'playback error kept the request armed');
        window.playerControls({...state, subtitleMenuReadyToken:1});
        check(activeModal === '', 'late reply opened over an error');
        events.length = 0;
        key('Escape', 'Escape');
        check(events.some(event => event.type === 'back'), 'waiting input swallowed the error back key');
    """)

    @Test
    fun anotherPanelCancelsTheWaitingSubtitleMenu() = runScript("""
        key('KeyC', 'c');
        openPlayerModal('audio');
        window.playerControls({...state, subtitleMenuReadyToken:1});
        check(activeModal === 'audio', 'late acknowledgement stole the active panel');
    """)

    @Test
    fun unchangedOffSelectionStillWaitsForItsOwnAcknowledgement() = runScript("""
        state.selectedSubtitleLanguageKey = '__off__';
        key('KeyC', 'c');
        finishSubtitleMenuOpen();
        check(activeModal === '', 'a document without an acknowledgement opened the panel');
        window.playerControls({...state, subtitleMenuReadyToken:1});
        check(activeModal === 'subtitles' && activeSubtitleLanguageKey === '__off__', 'unchanged selection never opened');
    """)

    @Test
    fun closingAWaitingMenuReleasesInputAndRejectsItsLateReply() = runScript("""
        key('KeyC', 'c');
        key('Escape', 'Escape');
        check(events.filter(event => event.type === 'nativeModalState').map(event => event.value).join(',') === '1,0', 'cancelled menu kept input');
        window.playerControls({...state, subtitleMenuReadyToken:1});
        check(activeModal === '' && subtitleModal.dataset.modalState !== 'open', 'cancelled request reopened the menu');
    """)

    @Test
    fun renderingAndClosingWorkWithoutAnActiveElement() = runScript("""
        check(document.activeElement === null, 'the test needs no active element');
        syncKeyboardAccess();
        key('KeyC', 'c');
        key('Escape', 'Escape');
        renderChrome();
        check(pendingSubtitleMenuToken === null && activeModal === '', 'closing without focus failed');
    """)

    @Test
    fun lockingPipCancelsTheWaitBeforeEscapeAndRejectsTheLateReply() = runScript("""
        state.isInPip = true;
        key('KeyC', 'c');
        check(pendingSubtitleMenuToken !== null, 'subtitles were not requested in picture in picture');
        setPipLocked(true);
        check(modalStates() === '1,0', 'locking did not release native input');
        check(pendingSubtitleMenuToken === null, 'locking kept the wait armed');
        key('Escape', 'Escape');
        check(events.some(event => event.type === 'pictureInPicture'), 'Escape did not leave picture in picture');
        setPipLocked(false);
        window.playerControls({...state, subtitleMenuReadyToken:1});
        advanceTime(2000);
        check(activeModal === '' && modalStates() === '1,0', 'unlocking or a late reply revived the wait');
    """, hasActiveElement = true)

    @Test
    fun nativeLoadingCancelsTheWaitBeforeEscapeAndRejectsTheLateReply() = runScript("""
        state.showOpeningOverlay = true;
        key('KeyC', 'c');
        window.playerUpdate({loading:true});
        check(isOpeningOverlayActive(), 'the opening overlay did not appear');
        check(modalStates() === '1,0' && pendingSubtitleMenuToken === null, 'loading kept native input held');
        key('Escape', 'Escape');
        check(events.some(event => event.type === 'back'), 'Escape did not go back from opening');
        window.playerUpdate({loading:false});
        window.playerControls({...state, subtitleMenuReadyToken:1});
        check(activeModal === '', 'a late reply reopened subtitles after loading ended');
    """, hasActiveElement = true)

    @Test
    fun openingInFullscreenStillLetsEscapeLeaveFullscreen() = runScript("""
        state.showOpeningOverlay = true;
        state.isFullscreen = true;
        key('KeyC', 'c');
        window.playerUpdate({loading:true});
        key('Escape', 'Escape');
        check(events.some(event => event.type === 'toggleFullscreen' && event.value === 1), 'Escape did not leave fullscreen');
        check(pendingSubtitleMenuToken === null && modalStates() === '1,0', 'fullscreen opening kept the wait');
    """, hasActiveElement = true)

    @Test
    fun renderingMiniPlayerOrErrorCancelsTheWaitWithoutAReply() = runScript("""
        for (const patch of [{isInMiniPlayer:true}, {playbackErrorMessage:'Unavailable'}]) {
          state = {...state, isInMiniPlayer:false, playbackErrorMessage:''};
          events.length = 0;
          key('KeyC', 'c');
          state = {...state, ...patch};
          renderChrome();
          check(pendingSubtitleMenuToken === null && modalStates() === '1,0', 'blocked rendering kept the wait');
          state = {...state, isInMiniPlayer:false, playbackErrorMessage:''};
          window.playerControls({...state, subtitleMenuReadyToken:(Number(state.subtitleMenuReadyToken) || 0) + 1});
          check(activeModal === '', 'a reply revived a cancelled request');
        }
    """, hasActiveElement = true)

    @Test
    fun unansweredRequestExpiresAndReleasesShortcutsSpaceAndCaptionReplay() = runScript("""
        state.canReplayCaptions = true;
        key('KeyC', 'c');
        key('KeyR', 'r');
        key('KeyK', 'k');
        keyUp('Space', ' ');
        check(!events.some(event => ['replayWithCaptions','setPlaybackStateQuiet'].includes(event.type)), 'waiting did not block playback keys');
        advanceTime(1999);
        check(pendingSubtitleMenuToken !== null, 'the request expired too early');
        advanceTime(1);
        check(pendingSubtitleMenuToken === null && modalStates() === '1,0', 'unanswered request did not release native input');
        key('KeyR', 'r');
        key('KeyK', 'k');
        key('Space', ' ');
        keyUp('Space', ' ');
        check(events.filter(event => event.type === 'replayWithCaptions').length === 1, 'caption replay stayed blocked');
        check(events.filter(event => event.type === 'setPlaybackStateQuiet').length === 2, 'playback shortcuts or Space stayed blocked');
        window.playerControls({...state, subtitleMenuReadyToken:1});
        check(activeModal === '', 'the expired reply opened subtitles');
        key('KeyC', 'c');
        window.playerControls({...state, subtitleMenuReadyToken:2});
        check(activeModal === 'subtitles', 'a fresh request could not open subtitles');
    """, hasActiveElement = true)

    @Test
    fun acknowledgedRequestDoesNotExpireTheOpenMenu() = runScript("""
        key('KeyC', 'c');
        advanceTime(1000);
        window.playerControls({...state, subtitleMenuReadyToken:1});
        advanceTime(2000);
        check(activeModal === 'subtitles', 'the old timeout closed an acknowledged menu');
        check(!events.some(event => event.type === 'nativeModalState' && event.value === 0), 'the old timeout released an open modal');
    """, hasActiveElement = true)

    @Test
    fun cancelledTimeoutCannotCloseANewerWaitOrAnotherPanel() = runScript("""
        key('KeyC', 'c');
        advanceTime(1000);
        key('Escape', 'Escape');
        key('KeyC', 'c');
        advanceTime(1000);
        check(pendingSubtitleMenuToken !== null && modalStates() === '1,0,1', 'the previous timeout cancelled a new request');
        openPlayerModal('audio');
        advanceTime(2000);
        check(activeModal === 'audio', 'the cancelled timeout closed another panel');
    """, hasActiveElement = true)

    private fun runScript(checks: String, hasActiveElement: Boolean = false) {
        val directory = listOf(File("src/desktopMain/resources/player-ui"),
            File("composeApp/src/desktopMain/resources/player-ui")).first { it.isDirectory }
        val source = listOf("party.js", "controls.js").joinToString("\n") { File(directory, it).readText() }
        val script = """
            const events = [], listeners = {}, timers = new Map();
            let now = 0, nextTimer = 0;
            Date.now = () => now;
            const advanceTime = milliseconds => {
              const end = now + milliseconds;
              while (true) {
                const next = [...timers].filter(([, timer]) => timer.at <= end).sort((a,b) => a[1].at - b[1].at)[0];
                if (!next) break;
                timers.delete(next[0]); now = next[1].at; next[1].callback();
              }
              now = end;
            };
            class Element {
              constructor() {
                this.dataset = {}; this.hidden = true; this.textContent = ''; this.innerHTML = ''; this.value = '';
                this.children = []; this.attributes = {}; this.tagName = 'DIV'; this.disabled = false;
                const classes = new Set();
                this.classList = {add: (...names) => names.forEach(name => classes.add(name)),
                  remove: (...names) => names.forEach(name => classes.delete(name)), contains: name => classes.has(name),
                  toggle: (name, enabled) => { if (enabled) classes.add(name); else classes.delete(name); }};
                this.style = {setProperty(){}, removeProperty(){}, getPropertyValue(){return '';}};
              }
              setAttribute(name, value) {this.attributes[name] = String(value);}
              getAttribute(name) {return this.attributes[name] || null;}
              removeAttribute(name) {delete this.attributes[name];}
              addEventListener() {} removeEventListener() {} focus() {} blur() {} scrollIntoView() {}
              appendChild(child) {this.children.push(child); return child;} append() {} replaceChildren() {} remove() {}
              querySelector() {return new Element();} querySelectorAll() {return [];}
              closest() {return null;} matches() {return false;} contains() {return false;}
              getBoundingClientRect() {return {x:0,y:0,left:0,top:0,right:100,bottom:100,width:100,height:100};}
              getClientRects() {return [];}
              get parentElement() {return this;}
            }
            global.Element = Element; global.HTMLElement = Element;
            const elements = new Map();
            const document = {getElementById: id => {if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id);},
              querySelector: () => new Element(), querySelectorAll: () => [], createElement: () => new Element(),
              addEventListener: (type, fn) => (listeners[type] ||= []).push(fn), body:new Element(), documentElement:new Element(),
              activeElement:null, hidden:false};
            const window = {document, innerWidth:1280, innerHeight:720, devicePixelRatio:1,
              webkit:{messageHandlers:{player:{postMessage:event => events.push(event)}}},
              createLoadingIndicator: () => ({setActive(){}, setColors(){}}), matchMedia: () => ({matches:true}),
              addEventListener(){}, setTimeout: (callback, delay) => {
                const id = ++nextTimer; timers.set(id, {callback, at:now + delay}); return id;
              }, clearTimeout: id => timers.delete(id), setInterval: () => 1, clearInterval(){},
              requestAnimationFrame: () => 1, cancelAnimationFrame(){}};
            global.window = window; global.document = document; global.innerWidth = 1280; global.innerHeight = 720;
            global.navigator = {platform:'MacIntel', userAgent:''};
            global.getComputedStyle = () => ({getPropertyValue: () => '', display:'block', visibility:'visible'});
            const dispatchKey = (type, code, key) => (listeners[type] || []).forEach(fn => fn({code,key,target:document.body,
              preventDefault(){}, stopPropagation(){}, metaKey:false,ctrlKey:false,altKey:false,shiftKey:false,repeat:false}));
            const key = (code, key) => dispatchKey('keydown', code, key);
            const keyUp = (code, key) => dispatchKey('keyup', code, key);
            const modalStates = () => events.filter(event => event.type === 'nativeModalState').map(event => event.value).join(',');
            if ($hasActiveElement) document.activeElement = document.getElementById('playerRoot');
            const check = (value, message) => { if (!value) throw Error(message); };
            $source
            window.playerControls({...state, isLoading:false, selectedSubtitleLanguageKey:'en', subtitleMenuReadyToken:0});
            events.length = 0;
            $checks
        """.trimIndent()
        val process = ProcessBuilder("node", "-e", script).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue(), output)
    }
}
