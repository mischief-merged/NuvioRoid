#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>
static id eval(WKWebView *view, NSString *script) {
    __block BOOL finished = NO;
    __block id result = nil;
    [view evaluateJavaScript:script completionHandler:^(id value, NSError *error) {
        if (error) {
            result = [@"ERROR " stringByAppendingString:error.localizedDescription];
        } else if (!value) {
            result = @"NULL";
        } else {
            result = value;
        }
        finished = YES;
    }];
    NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:8];
    while (!finished && deadline.timeIntervalSinceNow > 0) {
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
    }
    return finished ? result : @"TIMEOUT";
}

static NSString *text(id value) {
    return [value isKindOfClass:[NSString class]] ? value : [value description];
}

static void pump(NSTimeInterval seconds) {
    NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:seconds];
    while (deadline.timeIntervalSinceNow > 0) {
        NSEvent *event = [NSApp nextEventMatchingMask:NSEventMaskAny
            untilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]
            inMode:NSDefaultRunLoopMode dequeue:YES];
        if (event) [NSApp sendEvent:event];
        [NSApp updateWindows];
    }
}

static BOOL waitFor(WKWebView *view, NSString *script) {
    NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:8];
    while (deadline.timeIntervalSinceNow > 0) {
        id value = eval(view, script);
        if ([value isKindOfClass:[NSNumber class]] && [value boolValue]) return YES;
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.02]];
    }
    return NO;
}

static void click(NSWindow *window, NSView *view, CGFloat x, CGFloat yFromTop) {
    [window makeKeyAndOrderFront:nil];
    [window makeFirstResponder:view];
    // WebKit's clientY is the CSS top, and AppKit's window y grows upward, so the point is flipped once.
    NSPoint windowPoint = NSMakePoint(x, NSHeight(view.bounds) - yFromTop);
    NSTimeInterval now = [NSDate timeIntervalSinceReferenceDate];
    NSEvent *down = [NSEvent mouseEventWithType:NSEventTypeLeftMouseDown
                                        location:windowPoint
                                   modifierFlags:0
                                       timestamp:now
                                    windowNumber:window.windowNumber
                                         context:nil
                                     eventNumber:1
                                      clickCount:1
                                        pressure:1];
    NSEvent *up = [NSEvent mouseEventWithType:NSEventTypeLeftMouseUp
                                      location:windowPoint
                                 modifierFlags:0
                                     timestamp:now + 0.01
                                  windowNumber:window.windowNumber
                                       context:nil
                                   eventNumber:1
                                    clickCount:1
                                      pressure:1];
    [view mouseDown:down];
    [view mouseUp:up];
    pump(0.02);
}

static void pressKey(NSWindow *window, NSView *view, unsigned short code, NSString *characters, NSEventModifierFlags extra = 0) {
    [window makeKeyAndOrderFront:nil];
    [window makeFirstResponder:view];
    NSTimeInterval now = [NSDate timeIntervalSinceReferenceDate];
    NSEvent *down = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                      location:NSZeroPoint
                                 modifierFlags:extra
                                     timestamp:now
                                  windowNumber:window.windowNumber
                                       context:nil
                                    characters:characters
                  charactersIgnoringModifiers:characters
                                    isARepeat:NO
                                      keyCode:code];
    NSEvent *up = [NSEvent keyEventWithType:NSEventTypeKeyUp
                                    location:NSZeroPoint
                               modifierFlags:extra
                                   timestamp:now + 0.01
                                windowNumber:window.windowNumber
                                     context:nil
                                  characters:characters
                charactersIgnoringModifiers:characters
                                  isARepeat:NO
                                    keyCode:code];
    [window sendEvent:down];
    [window sendEvent:up];
    pump(0.02);
}

static BOOL clickElement(NSWindow *window, WKWebView *view, NSString *elementId) {
    NSString *script = [NSString stringWithFormat:@"(function(){const node=document.getElementById('%@'); if(!node) return ''; const rect=node.getBoundingClientRect(); if(rect.width<1||rect.height<1 || !node.contains(document.elementFromPoint(rect.x+rect.width/2,rect.y+rect.height/2))) return ''; return JSON.stringify({x:rect.x+rect.width/2,y:rect.y+rect.height/2,w:rect.width,h:rect.height});})()", elementId];
    NSString *json = text(eval(view, script));
    if (json.length < 2 || [json hasPrefix:@"ERROR"] || [json isEqualToString:@"TIMEOUT"]) {
        fprintf(stderr, "Cannot click %s: %s\n", elementId.UTF8String, json.UTF8String);
        return NO;
    }
    NSDictionary *rect = [NSJSONSerialization JSONObjectWithData:[json dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
    if (![rect isKindOfClass:[NSDictionary class]]) return NO;
    click(window, view, [rect[@"x"] doubleValue], [rect[@"y"] doubleValue]);
    return YES;
}

static void report(NSString *name, NSString *value) {
    printf("%s=%s\n", name.UTF8String, value.UTF8String);
    fflush(stdout);
}


@interface FocusMessages : NSObject <WKScriptMessageHandler>
@property NSMutableArray<NSDictionary *> *events;
@property BOOL held;
@end
@implementation FocusMessages
- (void)userContentController:(WKUserContentController *)controller didReceiveScriptMessage:(WKScriptMessage *)message {
    if ([message.body isKindOfClass:[NSDictionary class]]) {
        [_events addObject:message.body];
        if ([message.body[@"type"] isEqual:@"chromeInteraction"]) _held = [message.body[@"value"] doubleValue] >= 0.5;
    }
}
@end

static BOOL tabTo(NSWindow *window, WKWebView *view, NSString *target) {
    for (int i = 0; i < 90; i++) {
        pressKey(window, view, 48, @"\t");
        if ([text(eval(view, @"document.activeElement.id")) isEqual:target]) return YES;
    }
    report([target stringByAppendingString:@"-unreachable"], text(eval(view, @"document.activeElement.id")));
    return NO;
}

static NSString *traverseOverlay(NSWindow *window, WKWebView *view, NSString *selector) {
    for (int i = 0; i < 24; i++) {
        pressKey(window, view, 48, @"\t", i < 12 ? 0 : NSEventModifierFlagShift);
        NSString *script = [NSString stringWithFormat:@"(()=>{const n=document.activeElement;if(!n.closest('%@'))return n.id||n.tagName;for(let p=n;p;p=p.parentElement){const s=getComputedStyle(p);if(p.hidden||s.visibility==='hidden'||Number(s.opacity)<0.01)return n.id;}return 'visible'})()", selector];
        NSString *result = text(eval(view, script));
        if (![result isEqual:@"visible"]) return result;
    }
    return @"visible";
}

static NSString *ring(WKWebView *view) {
    pump(0.3);
    return text(eval(view, @"(()=>{const s=getComputedStyle(document.activeElement);return s.outlineStyle==='solid' && s.outlineColor==='rgb(244, 247, 251)' && s.boxShadow.includes('rgb(11, 12, 16)') && s.boxShadow.includes('2px')?'RING':'PLAIN'})()"));
}

static NSString *chrome(WKWebView *view, NSString *selector) {
    return text(eval(view, [NSString stringWithFormat:@"(()=>{const s=getComputedStyle(document.querySelector('%@'));return Number(s.opacity)<0.01 && s.pointerEvents==='none'?'hidden':'shown'})()", selector]));
}

static void resetPage(WKWebView *view, FocusMessages *messages) {
    eval(view, @"document.getElementById('playerRoot').focus(); window.playerControls({controlsVisible:false}); window.playerControls({controlsVisible:true,isPlaying:true,isLoading:false,showOpeningOverlay:false,title:'Probe',durationMs:120000,positionMs:2000,volumeLevel:1,closeModalsToken:Date.now(),playbackErrorMessage:'',playbackErrorTitle:'',isInPip:false,isInMiniPlayer:false,isLocked:false,skipPromptVisible:false,nextEpisodeVisible:false,party:{available:true,active:true,members:[{id:'one',initial:'N'}]}}); true");
    pump(0.3);
    [messages.events removeAllObjects];
    messages.held = NO;
}

static NSUInteger count(FocusMessages *messages, NSString *type, BOOL positiveOnly) {
    NSUInteger total = 0;
    for (NSDictionary *event in messages.events) {
        if ([event[@"type"] isEqual:type] && (!positiveOnly || [event[@"value"] doubleValue] >= 0.5)) total++;
    }
    return total;
}

static int runProbe(int argc, char **argv) {
    @autoreleasepool {
        if (argc < 2) return 2;
        [NSApplication sharedApplication];
        [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
        NSWindow *window = [[NSWindow alloc] initWithContentRect:NSMakeRect(40, 80, 1280, 800)
            styleMask:NSWindowStyleMaskTitled backing:NSBackingStoreBuffered defer:NO];
        window.releasedWhenClosed = NO;
        FocusMessages *messages = [FocusMessages new];
        messages.events = [NSMutableArray new];
        WKWebViewConfiguration *config = [WKWebViewConfiguration new];
        config.preferences.tabFocusesLinks = YES;
        config.websiteDataStore = [WKWebsiteDataStore nonPersistentDataStore];
        [config.userContentController addScriptMessageHandler:messages name:@"player"];
        WKWebView *view = [[WKWebView alloc] initWithFrame:NSMakeRect(0, 0, 1280, 800) configuration:config];
        window.contentView = view;
        [window makeKeyAndOrderFront:nil];
        [NSApp activateIgnoringOtherApps:YES];
        [window makeFirstResponder:view];
        NSDate *activationDeadline = [NSDate dateWithTimeIntervalSinceNow:8];
        while ((!NSApp.isActive || !window.isKeyWindow) && activationDeadline.timeIntervalSinceNow > 0) {
            [NSApp activateIgnoringOtherApps:YES];
            [window makeKeyAndOrderFront:nil];
            pump(0.05);
        }
        if (!NSApp.isActive || !window.isKeyWindow) {
            fprintf(stderr, "The probe needs a foreground key window\n");
            return 2;
        }
        NSURL *directory = [NSURL fileURLWithPath:@(argv[1]) isDirectory:YES];
        [view loadFileURL:[directory URLByAppendingPathComponent:@"controls.html"] allowingReadAccessToURL:directory];
        if (!waitFor(view, @"typeof window.playerControls==='function' && !!document.getElementById('partyChatInput')")) {
            report(@"page-load", text(eval(view, @"document.readyState")));
            return 2;
        }
        if (argc > 2) {
            NSString *checks = [NSString stringWithContentsOfFile:@(argv[2]) encoding:NSUTF8StringEncoding error:nil];
            eval(view, checks);
            NSArray *steps = eval(view, @"window.accessSteps.map(s=>s.name)");
            for (NSUInteger step = 0; step < steps.count; step++) {
                resetPage(view, messages);
                eval(view, [NSString stringWithFormat:@"window.accessSteps[%lu].enter(); true", (unsigned long)step]);
                pump(0.3);
                report([@"access-" stringByAppendingString:steps[step]], text(eval(view,
                    [NSString stringWithFormat:@"window.auditAccess(window.accessSteps[%lu].boundary)", (unsigned long)step])));
                NSArray *controls = eval(view, @"window.accessVisibleIds");
                NSMutableSet *remaining = [NSMutableSet setWithArray:controls];
                BOOL tabsVisible = YES;
                for (NSUInteger tab = 0; remaining.count && tab < controls.count * 2 + 8; tab++) {
                    pressKey(window, view, 48, @"\t");
                    NSString *focused = text(eval(view, @"document.activeElement.dataset.accessProbe || ''"));
                    if (![controls containsObject:focused]) { tabsVisible = NO; break; }
                    [remaining removeObject:focused];
                }
                report([@"tabs-" stringByAppendingString:steps[step]], tabsVisible && !remaining.count ? @"ok" : @"unreachable");
                eval(view, @"window.accessAuditing=true;true");
                BOOL clickedAll = YES;
                for (NSString *control in controls) {
                    NSString *position = text(eval(view, [NSString stringWithFormat:@"(()=>{const n=document.querySelector('[data-access-probe=\"%@\"]');n.scrollIntoView({block:'nearest',inline:'nearest'});const r=n.getBoundingClientRect();window.accessClicked='';return JSON.stringify({x:r.x+r.width/2,y:r.y+r.height/2})})()", control]));
                    NSDictionary *point = [NSJSONSerialization JSONObjectWithData:[position dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
                    if (![point isKindOfClass:[NSDictionary class]]) { clickedAll = NO; continue; }
                    click(window, view, [point[@"x"] doubleValue], [point[@"y"] doubleValue]);
                    if (![text(eval(view, @"window.accessClicked")) isEqual:control]) clickedAll = NO;
                }
                eval(view, @"window.accessAuditing=false;true");
                report([@"clicks-" stringByAppendingString:steps[step]], clickedAll ? @"ok" : @"missed");
            }
            resetPage(view, messages);
            // Hold frame callbacks so the real Tab arrives before the opening frame callback.
            eval(view, @"window.accessFrames=[];window.accessRaf=window.requestAnimationFrame;window.requestAnimationFrame=f=>{window.accessFrames.push(f);return 0;};openPlayerModal('shortcuts');true");
            pressKey(window, view, 48, @"\t");
            report(@"immediate-modal-tab", text(eval(view, @"document.activeElement.id")));
            eval(view, @"window.requestAnimationFrame=window.accessRaf;window.accessFrames.forEach(f=>requestAnimationFrame(f));true");
            resetPage(view, messages);
            eval(view, @"window.playerControls({controlsVisible:false,skipPromptVisible:true,skipPromptLabel:'Skip'}); true");
            pump(10.3);
            report(@"skip-timeout", text(eval(view, @"window.auditAccess(null)")));
            report(@"skip-timeout-restored", tabTo(window, view, @"toggle") ? @"yes" : @"no");
            resetPage(view, messages);
            eval(view, @"window.updateAccessState({subtitleLanguageItems:[{key:'en',label:'English',count:1,isSelected:true}],subtitleOptionItems:[{id:'one',languageKey:'en',title:'English',isSelected:true}],selectedSubtitleLanguageKey:'en',selectedSubtitleOptionId:'one',subtitleFonts:[{id:'sans',label:'Sans'},{id:'serif',label:'Serif'}]});window.openAccessModal('subtitles');true");
            if (tabTo(window, view, @"subtitleFontRow")) {
                pressKey(window, view, 36, @"\r");
                report(@"font-tab", traverseOverlay(window, view, @"#subtitleFontModal"));
                if (tabTo(window, view, @"subtitleFontImport")) pressKey(window, view, 36, @"\r");
                report(@"font-import", [@(count(messages, @"subtitleFontImport", NO)) stringValue]);
                if (tabTo(window, view, @"subtitleFontDone")) pressKey(window, view, 36, @"\r");
                report(@"font-return", text(eval(view, @"document.activeElement.id")));
            }
            for (NSString *mode in @[@"lock", @"opening"]) {
                resetPage(view, messages);
                eval(view, [mode isEqual:@"lock"] ? @"window.playerControls({isInPip:true});setPipLocked(true);true" : @"window.playerControls({isLoading:true,showOpeningOverlay:true});true");
                [messages.events removeAllObjects];
                NSArray *keys = @[@"?", @"`", @"z", @"a", @"c", @"e", @"q", @"f", @" "];
                NSArray *codes = @[@44, @50, @6, @0, @8, @14, @12, @3, @49];
                for (NSUInteger i = 0; i < keys.count; i++) pressKey(window, view, [codes[i] unsignedShortValue], keys[i]);
                report([mode stringByAppendingString:@"-shortcuts"], [@(count(messages, @"nativeModalState", YES)) stringValue]);
            }
            resetPage(view, messages);
            eval(view, @"window.playerControls({controlsVisible:true,party:{available:true,active:true,canEnd:true}});openPlayerModal('party');true");
            pump(0.3);
            eval(view, @"document.querySelector('[data-party-focus=end]').id='confirmOpener';true");
            if (tabTo(window, view, @"confirmOpener")) {
                pressKey(window, view, 36, @"\r");
                report(@"confirm-tab", traverseOverlay(window, view, @"#partyConfirm"));
                pressKey(window, view, 53, @"\x1b");
                report(@"confirm-return", text(eval(view, @"document.activeElement.id")));
                pressKey(window, view, 36, @"\r");
                eval(view, @"window.updateAccessState({party:{available:true,active:true,canEnd:true,members:[{id:'two',initial:'T'}]}});true");
                pressKey(window, view, 53, @"\x1b");
                report(@"confirm-rebuilt-return", text(eval(view, @"document.activeElement.dataset.partyFocus || ''")));
                eval(view, @"document.querySelector('[data-party-focus=end]').id='confirmPointerOpener';true");
                if (clickElement(window, view, @"confirmPointerOpener")) {
                    pressKey(window, view, 53, @"\x1b");
                    report(@"confirm-pointer-return", text(eval(view, @"document.activeElement.id")));
                }
            }
        }
        resetPage(view, messages);
        eval(view, @"window.playerControls({controlsVisible:true,showSubmitIntro:true,isPlaying:false,showOpeningOverlay:false,isLoading:false}); document.getElementById('submitIntroButton').click(); true");
        pump(0.4);
        if (!clickElement(window, view, @"submitIntroStartInput")) return 3;
        report(@"time-click", [text(eval(view, @"document.activeElement.id")) isEqual:@"submitIntroStartInput"] ? ring(view) : @"MISSED");
        pressKey(window, view, 48, @"\t");
        report(@"time-tab", ring(view));
        pressKey(window, view, 53, @"\x1b");
        resetPage(view, messages);
        if (!tabTo(window, view, @"toggle")) return 4;
        report(@"play-key", ring(view));
        [messages.events removeAllObjects];
        pressKey(window, view, 36, @"\r");
        pump(0.1);
        report(@"button-hold", messages.held ? @"held" : @"released");
        pump(3.5);
        report(@"button-idle", chrome(view, @".progress"));
        report(@"button-idle-focus", text(eval(view, @"document.activeElement.id")));
        for (NSString *slider in @[@"volumeSlider", @"seek"]) {
            resetPage(view, messages);
            if (!tabTo(window, view, slider)) return 4;
            NSString *prefix = [slider isEqual:@"seek"] ? @"seek" : @"slider";
            report([prefix stringByAppendingString:@"-key"], ring(view));
            NSArray *codes = @[@124, @123, @126, @125];
            NSArray *chars = @[@"\uf703", @"\uf702", @"\uf700", @"\uf701"];
            BOOL adjusted = YES;
            for (NSUInteger i = 0; i < codes.count; i++) {
                double before = [eval(view, [NSString stringWithFormat:@"Number(document.getElementById('%@').value)", slider]) doubleValue];
                pressKey(window, view, [codes[i] unsignedShortValue], chars[i]);
                double after = [eval(view, [NSString stringWithFormat:@"Number(document.getElementById('%@').value)", slider]) doubleValue];
                BOOL increasing = i == 0 || i == 2;
                if ((increasing ? after <= before : after >= before) || ![text(eval(view, @"document.activeElement.id")) isEqual:slider]) adjusted = NO;
            }
            report([prefix stringByAppendingString:@"-arrows"], adjusted ? @"adjusted-in-place" : @"lost");
            report([prefix stringByAppendingString:@"-bridge"], [@(count(messages, [slider isEqual:@"seek"] ? @"scrubFinish" : @"volumeChange", NO)) stringValue]);
            report([prefix stringByAppendingString:@"-before-idle-focus"], text(eval(view, @"document.activeElement.id")));
            report([prefix stringByAppendingString:@"-hold"], messages.held ? @"held" : @"released");
            pump(3.5);
            report([prefix stringByAppendingString:@"-idle"], chrome(view, @".progress"));
            report([prefix stringByAppendingString:@"-idle-focus"], text(eval(view, @"document.activeElement.id")));
        }
        resetPage(view, messages);
        eval(view, @"document.getElementById('playerRoot').focus(); window.playerControls({controlsVisible:false,isPlaying:true}); true");
        pump(0.3);
        report(@"chrome-before", chrome(view, @".progress"));
        if (!tabTo(window, view, @"toggle")) return 4;
        pump(0.3);
        report(@"chrome-after", chrome(view, @".progress"));
        if (!clickElement(window, view, @"backButton")) return 5;
        report(@"button-click", ring(view));
        resetPage(view, messages);
        eval(view, @"document.getElementById('partyButton').click(); true");
        pump(0.4);
        if (!clickElement(window, view, @"partyTabChat")) return 6;
        pump(0.2);
        if (!clickElement(window, view, @"partyChatInput")) return 6;
        report(@"chat-click", [text(eval(view, @"document.activeElement.id")) isEqual:@"partyChatInput"] ? ring(view) : @"MISSED");
        pressKey(window, view, 53, @"\x1b");
        resetPage(view, messages);
        eval(view, @"window.playerControls({controlsVisible:false,skipPromptVisible:true,skipPromptLabel:'Skip',skipPromptProgress:0.1,isPlaying:true}); document.getElementById('playerRoot').focus(); true");
        [messages.events removeAllObjects];
        if (!tabTo(window, view, @"skipPrompt")) return 7;
        pump(0.3);
        report(@"skip-focus", chrome(view, @".progress"));
        NSUInteger toggles = count(messages, @"toggleChrome", NO);
        NSUInteger holds = count(messages, @"chromeInteraction", YES);
        resetPage(view, messages);
        eval(view, @"window.playerControls({controlsVisible:false,nextEpisodeVisible:true,nextEpisodePlayable:true,nextEpisodeTitle:'Next',isPlaying:true}); document.getElementById('playerRoot').focus(); true");
        [messages.events removeAllObjects];
        if (!tabTo(window, view, @"nextEpisodeCard")) return 7;
        pump(0.3);
        report(@"next-focus", chrome(view, @".progress"));
        toggles += count(messages, @"toggleChrome", NO); holds += count(messages, @"chromeInteraction", YES);
        resetPage(view, messages);
        eval(view, @"window.playerControls({controlsVisible:false,isLoading:true,showOpeningOverlay:true}); document.getElementById('playerRoot').focus(); true");
        [messages.events removeAllObjects];
        if (!tabTo(window, view, @"openingBackButton")) return 7;
        pump(0.3);
        report(@"opening-focus", chrome(view, @".progress"));
        toggles += count(messages, @"toggleChrome", NO); holds += count(messages, @"chromeInteraction", YES);
        resetPage(view, messages);
        eval(view, @"window.playerControls({controlsVisible:true,isInPip:true}); true");
        pump(0.3);
        if (!clickElement(window, view, @"pipLockButton")) return 7;
        eval(view, @"window.playerControls({controlsVisible:false}); document.getElementById('playerRoot').focus(); true");
        [messages.events removeAllObjects];
        if (!tabTo(window, view, @"pipLockBadge")) return 7;
        pump(0.3);
        report(@"lock-tab", traverseOverlay(window, view, @"#pipLockBadge"));
        report(@"lock-focus", chrome(view, @".progress"));
        toggles += count(messages, @"toggleChrome", NO); holds += count(messages, @"chromeInteraction", YES);
        pressKey(window, view, 36, @"\r");
        report(@"lock-unlocked", text(eval(view, @"JSON.stringify({locked:isPipLocked,classes:root.className,focus:document.activeElement.id,contentInert:document.querySelector(\".content\").inert,headerInert:document.querySelector(\".header-actions\").inert,scope:keyboardOverlay()?.id,tab:pipButton.tabIndex})")));
        report(@"lock-restored", tabTo(window, view, @"pipLockButton") && tabTo(window, view, @"toggle") ? @"yes" : @"no");
        resetPage(view, messages);
        eval(view, @"window.playerControls({controlsVisible:false,isPlaying:true}); document.getElementById('playerRoot').focus(); true");
        [messages.events removeAllObjects];
        pressKey(window, view, 44, @"?");
        pump(0.4);
        if (!tabTo(window, view, @"shortcutsCloseButton")) return 7;
        pump(0.3);
        report(@"modal-ring", ring(view));
        report(@"modal-tab", traverseOverlay(window, view, @"#shortcutsModal"));
        report(@"modal-focus", chrome(view, @".progress"));
        report(@"modal-header", chrome(view, @".header-actions"));
        toggles += count(messages, @"toggleChrome", NO); holds += count(messages, @"chromeInteraction", YES);
        report(@"nonhud-toggle", [@(toggles) stringValue]);
        report(@"nonhud-hold", [@(holds) stringValue]);
        pressKey(window, view, 53, @"\x1b");
        report(@"modal-restored", tabTo(window, view, @"backButton") ? @"yes" : @"no");
        resetPage(view, messages);
        eval(view, @"window.playerControls({controlsVisible:false,playbackErrorTitle:'Cannot play',playbackErrorMessage:'Try another video'}); document.getElementById('playerRoot').focus(); true");
        if (!tabTo(window, view, @"playbackErrorAction")) return 7;
        pump(0.3);
        report(@"error-ring", ring(view));
        report(@"error-tab", traverseOverlay(window, view, @"#playbackError"));
        report(@"error-chrome", chrome(view, @".progress"));
        eval(view, @"window.playerControls({playbackErrorTitle:'',playbackErrorMessage:''}); true");
        report(@"error-restored", tabTo(window, view, @"backButton") ? @"yes" : @"no");
        resetPage(view, messages);
        if (!tabTo(window, view, @"streamInfoButton")) return 7;
        pressKey(window, view, 36, @"\r");
        pump(0.4);
        report(@"info-tab", traverseOverlay(window, view, @"#streamInfoModal"));
        pressKey(window, view, 53, @"\x1b");
        if (!tabTo(window, view, @"backButton")) return 7;
        report(@"overlay-restored", @"yes");
        report(@"tooltip-key", text(eval(view, @"(()=>{const t=document.querySelector('[role=tooltip]');return t && !t.hidden && getComputedStyle(t).display!=='none' && t.getBoundingClientRect().width>0?'shown':'missing'})()")));
        [config.userContentController removeScriptMessageHandlerForName:@"player"];
        [window orderOut:nil];
        report(@"probe-complete", @"yes");
        return 0;
    }
}

int main(int argc, char **argv) {
    @autoreleasepool {
        [NSApplication sharedApplication];
        [NSApp setActivationPolicy:NSApplicationActivationPolicyRegular];
        [NSTimer scheduledTimerWithTimeInterval:0.1 repeats:NO block:^(NSTimer *timer) {
            int result = runProbe(argc, argv);
            exit(result);
        }];
        [NSApp run];
    }
    return 2;
}
