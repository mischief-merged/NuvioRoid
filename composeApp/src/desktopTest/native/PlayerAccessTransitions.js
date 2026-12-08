// The test host replies with the restored choice before the next interaction.
window.openAccessModal = name => {
  openPlayerModal(name);
  if (name === 'subtitles' && pendingSubtitleMenuToken !== null) {
    window.playerControls({controlsVisible:state.controlsVisible,
      subtitleMenuReadyToken:(Number(state.subtitleMenuReadyToken) || 0) + 1});
  }
};
window.updateAccessState = patch => window.playerControls({controlsVisible:state.controlsVisible,...patch});
// Run inside the real player page, with its styles and event handlers loaded.
window.accessSteps = [
  { name: "visible", boundary: null, enter() {} },
  { name: "hidden", boundary: null, enter() { window.updateAccessState({controlsVisible:false}); } },
  { name: "skip", boundary: null, enter() { window.updateAccessState({controlsVisible:false,skipPromptVisible:true}); } },
  { name: "next", boundary: null, enter() { window.updateAccessState({controlsVisible:false,nextEpisodeVisible:true,nextEpisodePlayable:true}); } },
  { name: "prompts-removed", boundary: null, enter() {
    window.updateAccessState({controlsVisible:false,skipPromptVisible:true,nextEpisodeVisible:true});
    window.updateAccessState({skipPromptVisible:false,nextEpisodeVisible:false});
  } },
  { name: "opening", boundary: "#openingOverlay", enter() { window.updateAccessState({isLoading:true,showOpeningOverlay:true}); } },
  { name: "opening-removed", boundary: null, enter() {
    window.updateAccessState({isLoading:true,showOpeningOverlay:true});
    window.updateAccessState({isLoading:false,showOpeningOverlay:false});
  } },
  { name: "hud-with-prompts", boundary: null, enter() { window.updateAccessState({skipPromptVisible:true,nextEpisodeVisible:true,nextEpisodePlayable:true}); } },
  { name: "clock-loading", boundary: "#openingOverlay", enter() {
    window.updateAccessState({showOpeningOverlay:true,isLoading:false,sleepTimerRemainingLabel:'2:00'});
    window.updateAccessState({isLoading:true,sleepTimerRemainingLabel:'1:59'});
  } },
  { name: "native-loading", boundary: "#openingOverlay", enter() {
    window.updateAccessState({showOpeningOverlay:true,isLoading:false});
    window.playerUpdate({duration:120,position:2,loading:true,paused:false,volumeLevel:1});
  } },
  { name: "mini", boundary: null, enter() { window.updateAccessState({isInMiniPlayer:true}); } },
  { name: "mini-removed", boundary: null, enter() { window.updateAccessState({isInMiniPlayer:true});window.updateAccessState({isInMiniPlayer:false}); } },
  { name: "error", boundary: "#playbackError", enter() { window.updateAccessState({playbackErrorMessage:'Try another video'}); } },
  { name: "error-removed", boundary: null, enter() {
    window.updateAccessState({playbackErrorMessage:'Try another video'});
    window.updateAccessState({playbackErrorMessage:''});
  } },
  { name: "locked", boundary: "#pipLockBadge", enter() { window.updateAccessState({isInPip:true});setPipLocked(true); } },
  { name: "pip-loading", boundary: null, enter() { window.updateAccessState({isInPip:true,isLoading:true,showOpeningOverlay:true}); } },
  { name: "lock-error", boundary: "#playbackError", enter() { window.updateAccessState({isInPip:true});setPipLocked(true);window.updateAccessState({playbackErrorMessage:'Try again'}); } },
  { name: "unlocked", boundary: null, enter() { window.updateAccessState({isInPip:true});setPipLocked(true);setPipLocked(false); } },
  { name: "pip-removed", boundary: null, enter() { window.updateAccessState({isInPip:true});setPipLocked(true);window.updateAccessState({isInPip:false}); } },
  { name: "font", boundary: "#subtitleFontModal", enter() {
    window.updateAccessState({subtitleLanguageItems:[{key:'en',label:'English',count:1,isSelected:true}],subtitleOptionItems:[{id:'one',languageKey:'en',title:'English',isSelected:true}],selectedSubtitleLanguageKey:'en',selectedSubtitleOptionId:'one',subtitleFonts:[{id:'sans',label:'Sans'},{id:'serif',label:'Serif'}]});
    window.openAccessModal('subtitles');subtitleFontRow.click();
  } },
  { name: "font-closed", boundary: "#subtitleModal", enter() {
    window.openAccessModal('subtitles');subtitleFontRow.click();subtitleFontDone.click();
  } },
  { name: "confirm", boundary: "#partyConfirm", enter() {
    window.updateAccessState({party:{available:true,active:true,canEnd:true}});
    openPlayerModal('party');document.querySelector('[data-party-focus=end]').click();
  } },
  { name: "confirm-closed", boundary: "#partyModal", enter() {
    window.updateAccessState({party:{available:true,active:true,canEnd:true}});
    openPlayerModal('party');document.querySelector('[data-party-focus=end]').click();closePartyConfirm();
  } },
];
Object.entries(modalByName).forEach(([name, element]) => {
  window.accessSteps.push({name:`modal-${name}`,boundary:`#${element.id}`,enter(){
    window.updateAccessState({chapters:[{title:'Start',startMs:0}],showEpisodes:true,showSources:true});
    window.openAccessModal(name);
  }});
  window.accessSteps.push({name:`closed-${name}`,boundary:null,enter(){window.openAccessModal(name);closePlayerModal();}});
});
// Each boundary can replace another, including while a nested panel is open.
window.accessSteps.push(
  {name:'font-to-error',boundary:'#playbackError',enter(){window.openAccessModal('subtitles');setFontPickerOpen(true);window.updateAccessState({playbackErrorMessage:'Try again'});}},
  {name:'modal-to-opening',boundary:'#openingOverlay',enter(){openPlayerModal('shortcuts');window.updateAccessState({isLoading:true,showOpeningOverlay:true});}},
  {name:'modal-to-lock',boundary:'#pipLockBadge',enter(){openPlayerModal('shortcuts');window.updateAccessState({isInPip:true});setPipLocked(true);}},
);
window.auditAccess = boundarySelector => {
  const boundary = boundarySelector ? document.querySelector(boundarySelector) : null;
  const errors = [];
  const visibleIds = [];
  const nodes = Array.from(root.querySelectorAll('button,input,textarea,select,a[href]')).filter(n=>!n.disabled);
  nodes.forEach((node,index) => {
    node.dataset.accessProbe = String(index);
    let visible = !boundary || boundary.contains(node);
    for (let p=node;p;p=p.parentElement) {
      const style = getComputedStyle(p);
      if (p.hidden || style.display==='none' || style.visibility==='hidden' || Number(style.opacity)<0.01) visible=false;
    }
    if (!node.getClientRects().length) visible=false;
    const label = node.id || node.dataset.command || node.textContent.trim().slice(0,24) || node.tagName;
    if (visible) {
      node.scrollIntoView({block:'nearest',inline:'nearest'});
      const r=node.getBoundingClientRect();
      const hit=document.elementFromPoint(r.x+r.width/2,r.y+r.height/2);
      if (!hit || !node.contains(hit)) errors.push(`${label}:unclickable`);
      visibleIds.push(String(index));
    } else {
      root.focus();
      node.focus({preventScroll:true});
      if (document.activeElement === node) errors.push(`${label}:hidden-focusable`);
      const r=node.getBoundingClientRect();
      const hit=document.elementFromPoint(r.x+r.width/2,r.y+r.height/2);
      if (hit && node.contains(hit)) errors.push(`${label}:hidden-clickable`);
    }
  });
  root.focus();
  window.accessVisibleIds=visibleIds;
  return errors.length ? errors.join(';') : 'ok';
};
// Native clicks exercise hit testing without changing the state being audited.
window.accessClicked='';
window.accessAuditing=false;
document.addEventListener('click',event=>{
  if (!window.accessAuditing) return;
  window.accessClicked=event.target.closest('[data-access-probe]')?.dataset.accessProbe || '';
  event.preventDefault();
  event.stopImmediatePropagation();
},true);

['pointerdown','pointerup','mousedown','mouseup'].forEach(type=>document.addEventListener(type,event=>{
  if (!window.accessAuditing) return;
  event.preventDefault();
  event.stopImmediatePropagation();
},true));
