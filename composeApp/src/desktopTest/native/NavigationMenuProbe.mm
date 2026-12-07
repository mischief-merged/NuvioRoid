#import "../../desktopMain/native/macos/navigation_menu.h"
#include <cassert>
#include <cstdio>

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
        NSApp.mainMenu = main;
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", YES, YES);
        assert(about.enabled && settings.enabled);
        assert([settings.title isEqualToString:@"Settings…"]);
        assert(hide.action == @selector(hide:) && quit.action == @selector(terminate:));
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", NO, NO);
        [app update];
        assert(!about.enabled && !settings.enabled);
        assert(hide.enabled && quit.enabled);
        configureNavigationApplicationMenu(NSApp.mainMenu, @"Settings…", YES, YES);
        assert(about.enabled && settings.enabled);
        puts("menu checks passed");
    }
}
