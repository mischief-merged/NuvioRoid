#import <Cocoa/Cocoa.h>
#import <objc/runtime.h>

// Only these two commands use shell availability. System commands keep AppKit validation.
@interface NavigationApplicationAction : NSObject <NSMenuItemValidation>
@property(nonatomic, strong) id originalTarget;
@property(nonatomic) SEL originalAction;
@property(nonatomic) BOOL available;
- (void)perform:(id)sender;
@end

@implementation NavigationApplicationAction
- (BOOL)validateMenuItem:(NSMenuItem *)item {
    return self.available;
}
- (void)perform:(id)sender {
    if (self.available) [NSApp sendAction:self.originalAction to:self.originalTarget from:sender];
}
@end

static void configureNavigationApplicationItem(NSMenuItem *item, BOOL available) {
    if (!item || item.isSeparatorItem) return;
    static char actionKey;
    NavigationApplicationAction *action = objc_getAssociatedObject(item, &actionKey);
    if (!action || item.target != action || item.action != @selector(perform:)) {
        action = [NavigationApplicationAction new];
        action.originalTarget = item.target;
        action.originalAction = item.action;
        objc_setAssociatedObject(item, &actionKey, action, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
        item.target = action;
        item.action = @selector(perform:);
    }
    action.available = available;
    item.enabled = available;
}

static void configureNavigationApplicationMenu(NSMenu *mainMenu, NSString *settingsTitle,
                                               BOOL aboutEnabled, BOOL settingsEnabled) {
    NSCAssert([NSThread isMainThread], @"The application menu belongs to the main thread");
    NSMenu *appMenu = mainMenu.itemArray.firstObject.submenu;
    if (!appMenu) return;
    appMenu.autoenablesItems = YES;
    configureNavigationApplicationItem(appMenu.itemArray.firstObject, aboutEnabled);
    for (NSMenuItem *item in appMenu.itemArray) {
        if ([item.keyEquivalent isEqualToString:@","]) {
            if (settingsTitle) item.title = settingsTitle;
            configureNavigationApplicationItem(item, settingsEnabled);
        }
    }
}
