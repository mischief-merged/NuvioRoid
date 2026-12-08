#import "../../desktopMain/native/macos/navigation_menu.h"
#include <cassert>
#include <cstdio>

@interface MenuValidationProbe : NSObject <NSMenuItemValidation>
@property(nonatomic) BOOL available;
@property(nonatomic) NSInteger calls;
- (void)perform:(id)sender;
@end
@implementation MenuValidationProbe
- (BOOL)validateMenuItem:(NSMenuItem *)item { return self.available; }
- (void)perform:(id)sender { self.calls++; }
@end

int main() {
    @autoreleasepool {
        [NSApplication sharedApplication];
        NSMenu *main = [NSMenu new];
        NSMenuItem *application = [NSMenuItem new];
        NSMenu *app = [NSMenu new];
        application.submenu = app;
        [main addItem:application];
        NSMenuItem *about = [[NSMenuItem alloc] initWithTitle:@"About" action:@selector(orderFrontStandardAboutPanel:) keyEquivalent:@""];
        NSMenuItem *settings = [[NSMenuItem alloc] initWithTitle:@"Preferences…" action:@selector(orderFront:) keyEquivalent:@","];
        NSMenuItem *hide = [[NSMenuItem alloc] initWithTitle:@"Hide" action:@selector(hide:) keyEquivalent:@"h"];
        NSMenuItem *quit = [[NSMenuItem alloc] initWithTitle:@"Quit" action:@selector(terminate:) keyEquivalent:@"q"];
        for (NSMenuItem *item in @[about, settings, hide, quit]) [app addItem:item];
        MenuValidationProbe *systemTarget = [MenuValidationProbe new];
        MenuValidationProbe *shellTarget = [MenuValidationProbe new];
        shellTarget.available = YES;
        systemTarget.available = YES;
        NSMenuItem *systemItem = [[NSMenuItem alloc] initWithTitle:@"System action" action:@selector(perform:) keyEquivalent:@""];
        systemItem.target = systemTarget;
        [app addItem:systemItem];
        about.target = shellTarget;
        about.action = @selector(perform:);
        settings.target = shellTarget;
        settings.action = @selector(perform:);
        NSApp.mainMenu = main;
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", YES, YES);
        assert(about.enabled && settings.enabled);
        assert([settings.title isEqualToString:@"Settings…"]);
        assert(hide.action == @selector(hide:) && quit.action == @selector(terminate:));
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", NO, NO);
        [app update];
        assert(!about.enabled && !settings.enabled);
        assert(app.autoenablesItems);
        assert(systemItem.enabled);
        systemTarget.available = NO;
        [app update];
        assert(!systemItem.enabled);
        // A late direct enable must not defeat validation when the menu opens.
        about.enabled = YES;
        settings.enabled = YES;
        [app update];
        assert(!about.enabled && !settings.enabled);
        [app performActionForItemAtIndex:0];
        assert(shellTarget.calls == 0);
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", YES, YES);
        assert(about.enabled && settings.enabled);
        [app performActionForItemAtIndex:0];
        assert(shellTarget.calls == 1);
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", YES, YES);
        [app performActionForItemAtIndex:0];
        assert(shellTarget.calls == 2);
        assert(systemItem.target == systemTarget);
        // Startup can publish Gate availability before there is an application menu at all.
        NSApp.mainMenu = nil;
        configureNavigationApplicationMenu(nil, @"Settings…", NO, NO);
        about.enabled = YES;
        settings.enabled = YES;
        NSApp.mainMenu = main;
        [[NSNotificationCenter defaultCenter] postNotificationName:NSMenuDidBeginTrackingNotification object:app];
        [app update];
        assert(!about.enabled && !settings.enabled);
        // Startup can publish Gate availability before the preferences item is inserted.
        [app removeItem:settings];
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", NO, NO);
        settings.title = @"Preferences…";
        settings.target = shellTarget;
        settings.action = @selector(perform:);
        settings.enabled = YES;
        [app insertItem:settings atIndex:1];
        [app update];
        assert(!settings.enabled);
        assert([settings.title isEqualToString:@"Settings…"]);
        // The first handler can also replace the target/action after insertion.
        settings.target = shellTarget;
        settings.action = @selector(perform:);
        settings.enabled = YES;
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
        [app update];
        assert(!settings.enabled);
        [app performActionForItemAtIndex:1];
        assert(shellTarget.calls == 2);
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", YES, YES);
        [app performActionForItemAtIndex:1];
        assert(shellTarget.calls == 3);
        // Removing a window's handler must not be undone by an earlier enabled shell state.
        settings.target = nil;
        settings.action = NULL;
        settings.enabled = NO;
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
        [app update];
        assert(!settings.enabled);
        settings.target = shellTarget;
        settings.action = @selector(perform:);
        settings.enabled = YES;
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.01]];
        [app update];
        assert(settings.enabled);
        [app performActionForItemAtIndex:1];
        assert(shellTarget.calls == 4);
        puts("menu checks passed");
    }
}
