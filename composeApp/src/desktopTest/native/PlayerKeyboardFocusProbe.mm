#import <Cocoa/Cocoa.h>
#import <WebKit/WebKit.h>
#import <objc/runtime.h>

static BOOL alwaysYes(id self, SEL _cmd) { return YES; }

static void pretendThePlayerWindowIsKey(void) {
    method_setImplementation(class_getInstanceMethod([NSApplication class], @selector(isActive)), (IMP)alwaysYes);
    method_setImplementation(class_getInstanceMethod([NSWindow class], @selector(isKeyWindow)), (IMP)alwaysYes);
}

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
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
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
    pump(0.05);
}

static void pressKey(NSWindow *window, NSView *view, unsigned short code, NSString *characters) {
    [window makeKeyAndOrderFront:nil];
    [window makeFirstResponder:view];
    NSTimeInterval now = [NSDate timeIntervalSinceReferenceDate];
    NSEvent *down = [NSEvent keyEventWithType:NSEventTypeKeyDown
                                      location:NSZeroPoint
                                 modifierFlags:0
                                     timestamp:now
                                  windowNumber:window.windowNumber
                                       context:nil
                                    characters:characters
                  charactersIgnoringModifiers:characters
                                    isARepeat:NO
                                      keyCode:code];
    NSEvent *up = [NSEvent keyEventWithType:NSEventTypeKeyUp
                                    location:NSZeroPoint
                               modifierFlags:0
                                   timestamp:now + 0.01
                                windowNumber:window.windowNumber
                                     context:nil
                                  characters:characters
                charactersIgnoringModifiers:characters
                                  isARepeat:NO
                                    keyCode:code];
    [window sendEvent:down];
    [window sendEvent:up];
    pump(0.05);
}

static BOOL clickElement(NSWindow *window, WKWebView *view, NSString *elementId) {
    NSString *script = [NSString stringWithFormat:@"(function(){const node=document.getElementById('%@'); if(!node) return ''; const rect=node.getBoundingClientRect(); if(rect.width<1||rect.height<1) return ''; return JSON.stringify({x:rect.x+rect.width/2,y:rect.y+rect.height/2,w:rect.width,h:rect.height});})()", elementId];
    NSString *json = text(eval(view, script));
    if (json.length < 2 || [json hasPrefix:@"ERROR"] || [json isEqualToString:@"TIMEOUT"]) return NO;
    NSDictionary *rect = [NSJSONSerialization JSONObjectWithData:[json dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
    if (![rect isKindOfClass:[NSDictionary class]]) return NO;
    click(window, view, [rect[@"x"] doubleValue], [rect[@"y"] doubleValue]);
    return YES;
}

static void report(NSString *name, NSString *value) {
    printf("%s=%s\n", name.UTF8String, value.UTF8String);
    fflush(stdout);
}

int main(int argc, char **argv) {
    @autoreleasepool {
        if (argc < 2) return 2;
        pretendThePlayerWindowIsKey();
        [NSApplication sharedApplication];
        [NSApp setActivationPolicy:NSApplicationActivationPolicyAccessory];
        NSWindow *window = [[NSWindow alloc] initWithContentRect:NSMakeRect(40, 80, 1280, 800)
                                                        styleMask:NSWindowStyleMaskTitled
                                                          backing:NSBackingStoreBuffered
                                                            defer:NO];
        window.releasedWhenClosed = NO;
        WKWebViewConfiguration *config = [WKWebViewConfiguration new];
        config.websiteDataStore = [WKWebsiteDataStore nonPersistentDataStore];
        WKWebView *view = [[WKWebView alloc] initWithFrame:NSMakeRect(0, 0, 1280, 800) configuration:config];
        window.contentView = view;
        [window becomeKeyWindow];
        [window makeFirstResponder:view];
        [[NSNotificationCenter defaultCenter] postNotificationName:NSWindowDidBecomeKeyNotification object:window];
        NSURL *page = [NSURL fileURLWithPath:[@(argv[1]) stringByAppendingPathComponent:@"controls.html"]];
        [view loadFileURL:page allowingReadAccessToURL:[NSURL fileURLWithPath:@(argv[1]) isDirectory:YES]];
        if (!waitFor(view, @"!!document.getElementById('toggle') && typeof window.playerControls==='function' && !!document.getElementById('partyChatInput')")) {
            fprintf(stderr, "player page did not load\n");
            return 2;
        }
        NSString *boot = text(eval(view, @"(function(){try{window.__nuvioRing=function(node){if(!node) return 'MISSING'; const style=getComputedStyle(node); const color=style.outlineColor.replace(/\\s+/g,''); return (style.outlineStyle==='solid' && color==='rgb(244,247,251)') ? 'RING' : 'PLAIN';}; window.playerUpdate({loading:false,paused:true,duration:120,position:2,volumeLevel:1}); window.playerControls({controlsVisible:true,showSubmitIntro:true,isPlaying:false,title:'Probe',showOpeningOverlay:false}); document.getElementById('submitIntroButton').click(); return 'ok';}catch(e){return 'EX '+e.message;}})()"));
        if (![boot isEqualToString:@"ok"]) {
            fprintf(stderr, "boot %s\n", boot.UTF8String);
            return 2;
        }
        pump(0.2);
        eval(view, @"(function(){const modal=document.getElementById('submitIntroModal'); if(modal.dataset.modalState==='open' && !modal.classList.contains('modal-visible')) modal.classList.add('modal-visible'); return true;})()");
        if (!clickElement(window, view, @"submitIntroStartInput")) return 3;
        report(@"time-click", text(eval(view, @"window.__nuvioRing(document.getElementById('submitIntroStartInput'))")));
        pressKey(window, view, 48, @"\t");
        report(@"time-tab", text(eval(view, @"window.__nuvioRing(document.activeElement)")));
        eval(view, @"document.getElementById('submitIntroCloseButton').click(); true");
        pump(0.05);
        eval(view, @"(function(){const button=document.getElementById('toggle'); button.focus({preventScroll:true,focusVisible:true}); return true;})()");
        report(@"play-key", text(eval(view, @"window.__nuvioRing(document.getElementById('toggle'))")));
        NSString *chrome = text(eval(view, @"(function(){try{document.getElementById('playerRoot').focus({preventScroll:true}); window.playerControls({controlsVisible:false,isPlaying:true,title:'Probe'}); const root=document.getElementById('playerRoot'); const progress=document.querySelector('.progress'); const before=root.classList.contains('chrome-hidden')?'hidden':'shown'; const opacityBefore=getComputedStyle(progress).opacity; document.getElementById('toggle').focus({preventScroll:true,focusVisible:true}); const after=root.classList.contains('chrome-hidden')?'hidden':'shown'; const opacityAfter=getComputedStyle(progress).opacity; return before+' '+after+' '+opacityBefore+' '+opacityAfter;}catch(e){return 'EX '+e.message;}})()"));
        NSArray<NSString *> *chromeParts = [chrome componentsSeparatedByString:@" "];
        if (chromeParts.count < 2 || [chromeParts[0] isEqualToString:@"EX"]) {
            fprintf(stderr, "chrome %s\n", chrome.UTF8String);
            return 4;
        }
        report(@"chrome-before", chromeParts[0]);
        report(@"chrome-after", chromeParts[1]);
        if (!clickElement(window, view, @"backButton")) return 5;
        report(@"button-click", text(eval(view, @"window.__nuvioRing(document.activeElement)")));
        NSString *chat = text(eval(view, @"(function(){try{const button=document.getElementById('partyButton'); button.hidden=false; button.click(); const modal=document.getElementById('partyModal'); modal.hidden=false; modal.classList.add('modal-visible'); document.getElementById('partyChat').hidden=false; const node=document.getElementById('partyChatInput'); const rect=node.getBoundingClientRect(); const hit=document.elementFromPoint(rect.x+rect.width/2, rect.y+rect.height/2); if(!hit || hit.id!=='partyChatInput') return 'MISS '+(hit&&hit.id); return 'shown';}catch(e){return 'EX '+e.message;}})()"));
        if (![chat isEqualToString:@"shown"]) {
            fprintf(stderr, "chat %s\n", chat.UTF8String);
            return 6;
        }
        if (!clickElement(window, view, @"partyChatInput")) return 7;
        report(@"chat-click", text(eval(view, @"(function(){const node=document.getElementById('partyChatInput'); if(document.activeElement!==node) return 'MISSED'; return window.__nuvioRing(node);})()")));
        eval(view, @"document.getElementById('partyCloseButton')?.click(); document.getElementById('backButton').blur(); window.playerControls({controlsVisible:true,isPlaying:false,title:'Probe'}); true");
        pump(0.3);
        report(@"tooltip-hover", text(eval(view, @"(function(){document.getElementById('backButton').dispatchEvent(new MouseEvent('pointerover',{bubbles:true})); const tip=document.querySelector('[role=tooltip]'); return tip && !tip.hidden && getComputedStyle(tip).display!=='none' && tip.getBoundingClientRect().width>0 && tip.textContent===document.getElementById('backButton').getAttribute('aria-label') ? 'shown':'missing';})()")));
        eval(view, @"document.getElementById('backButton').dispatchEvent(new MouseEvent('pointerout',{bubbles:true})); document.getElementById('backButton').focus({preventScroll:true,focusVisible:true}); true");
        report(@"tooltip-key", text(eval(view, @"(function(){const tip=document.querySelector('[role=tooltip]'); return tip && !tip.hidden && getComputedStyle(tip).display!=='none' && tip.getBoundingClientRect().width>0 && tip.textContent===document.getElementById('backButton').getAttribute('aria-label') ? 'shown':'missing';})()")));
        return 0;
    }
}
