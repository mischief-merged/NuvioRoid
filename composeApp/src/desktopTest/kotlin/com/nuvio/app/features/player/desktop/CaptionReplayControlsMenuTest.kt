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

    private fun runScript(checks: String) {
        val directory = listOf(File("src/desktopMain/resources/player-ui"),
            File("composeApp/src/desktopMain/resources/player-ui")).first { it.isDirectory }
        val source = listOf("party.js", "controls.js").joinToString("\n") { File(directory, it).readText() }
        val script = """
            const events = [], listeners = {};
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
              addEventListener(){}, setTimeout: () => 1, clearTimeout(){}, setInterval: () => 1, clearInterval(){},
              requestAnimationFrame: () => 1, cancelAnimationFrame(){}};
            global.window = window; global.document = document; global.innerWidth = 1280; global.innerHeight = 720;
            global.navigator = {platform:'MacIntel', userAgent:''};
            global.getComputedStyle = () => ({getPropertyValue: () => '', display:'block', visibility:'visible'});
            const key = (code, key) => (listeners.keydown || []).forEach(fn => fn({code,key,target:document.body,
              preventDefault(){}, stopPropagation(){}, metaKey:false,ctrlKey:false,altKey:false,shiftKey:false,repeat:false}));
            const check = (value, message) => { if (!value) throw Error(message); };
            $source
            state = {...state, selectedSubtitleLanguageKey:'en', subtitleMenuReadyToken:0};
            events.length = 0;
            $checks
        """.trimIndent()
        val process = ProcessBuilder("node", "-e", script).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        assertTrue(process.waitFor(10, TimeUnit.SECONDS))
        assertEquals(0, process.exitValue(), output)
    }
}
