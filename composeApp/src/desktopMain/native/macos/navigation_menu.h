#import <Cocoa/Cocoa.h>

// Keep the system app menu and its actions. Only the two shell commands change availability.
static void configureNavigationApplicationMenu(NSMenu *mainMenu, NSString *settingsTitle,
                                               BOOL aboutEnabled, BOOL settingsEnabled) {
    NSMenu *appMenu = mainMenu.itemArray.firstObject.submenu;
    if (!appMenu) return;
    appMenu.autoenablesItems = NO;
    NSMenuItem *about = appMenu.itemArray.firstObject;
    if (about && !about.isSeparatorItem) about.enabled = aboutEnabled;
    for (NSMenuItem *item in appMenu.itemArray) {
        if ([item.keyEquivalent isEqualToString:@","]) {
            item.title = settingsTitle;
            item.enabled = settingsEnabled;
        }
    }
}
