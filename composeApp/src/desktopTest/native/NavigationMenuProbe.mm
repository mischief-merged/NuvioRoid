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
        puts("menu checks passed");
    }
}
