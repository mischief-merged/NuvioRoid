#import <Cocoa/Cocoa.h>
#import <objc/runtime.h>

// Only these two commands use shell availability. System commands keep AppKit validation.
@interface NavigationApplicationAction : NSObject <NSMenuItemValidation>
@property(nonatomic, strong) id originalTarget;
@property(nonatomic) SEL originalAction;
@property(nonatomic) BOOL available;
- (void)invokeNavigationAction:(id)sender;
@end

@implementation NavigationApplicationAction
- (BOOL)validateMenuItem:(NSMenuItem *)item {
    return self.available;
}
- (void)invokeNavigationAction:(id)sender {
    if (self.available) [NSApp sendAction:self.originalAction to:self.originalTarget from:sender];
}
@end

static void configureNavigationApplicationItem(NSMenuItem *item, BOOL available) {
    if (!item || item.isSeparatorItem) return;
    static char actionKey;
    NavigationApplicationAction *action = objc_getAssociatedObject(item, &actionKey);
    if (!action) {
        action = [NavigationApplicationAction new];
        action.originalTarget = item.target;
        action.originalAction = item.action;
        objc_setAssociatedObject(item, &actionKey, action, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
    }
    if (item.target != action) action.originalTarget = item.target;
    if (item.action != @selector(invokeNavigationAction:)) action.originalAction = item.action;
    item.target = action;
    item.action = @selector(invokeNavigationAction:);
    action.available = available && action.originalAction != NULL;
    item.enabled = action.available;
}

// Keep the latest shell state even when the application menu is still being built.
@interface NavigationApplicationMenuState : NSObject
@property(nonatomic, weak) NSMenu *mainMenu;
@property(nonatomic, copy) NSString *settingsTitle;
@property(nonatomic) BOOL aboutEnabled;
@property(nonatomic) BOOL settingsEnabled;
@property(nonatomic) BOOL refreshing;
@property(nonatomic) BOOL refreshQueued;
- (void)refresh;
- (void)menuChanged:(NSNotification *)notification;
@end

@implementation NavigationApplicationMenuState
- (void)refresh {
    if (self.refreshing) return;
    self.refreshing = YES;
    NSMenu *main = NSApp.mainMenu ?: self.mainMenu;
    NSMenu *appMenu = main.itemArray.firstObject.submenu;
    if (appMenu) {
        appMenu.autoenablesItems = YES;
        configureNavigationApplicationItem(appMenu.itemArray.firstObject, self.aboutEnabled);
        for (NSMenuItem *item in appMenu.itemArray) {
            if ([item.keyEquivalent isEqualToString:@","]) {
                if (self.settingsTitle && ![item.title isEqualToString:self.settingsTitle]) item.title = self.settingsTitle;
                configureNavigationApplicationItem(item, self.settingsEnabled);
            }
        }
    }
    self.refreshing = NO;
}
- (void)menuChanged:(NSNotification *)notification {
    if (self.refreshing) return;
    NSMenu *main = NSApp.mainMenu ?: self.mainMenu;
    NSMenu *appMenu = main.itemArray.firstObject.submenu;
    if (notification.object != main && notification.object != appMenu) return;
    [self refresh];
    // Handler registration sets enabled, target and action in separate steps. Reapply after
    // that main-queue batch as well, without changing the system menu's delegate or validation.
    if (self.refreshQueued) return;
    self.refreshQueued = YES;
    dispatch_async(dispatch_get_main_queue(), ^{
        self.refreshQueued = NO;
        [self refresh];
    });
}
@end

static void configureNavigationApplicationMenu(NSMenu *mainMenu, NSString *settingsTitle,
                                               BOOL aboutEnabled, BOOL settingsEnabled) {
    NSCAssert([NSThread isMainThread], @"The application menu belongs to the main thread");
    static NavigationApplicationMenuState *state;
    if (!state) {
        state = [NavigationApplicationMenuState new];
        NSNotificationCenter *center = [NSNotificationCenter defaultCenter];
        for (NSNotificationName name in @[NSMenuDidAddItemNotification, NSMenuDidChangeItemNotification,
                                          NSMenuDidBeginTrackingNotification]) {
            [center addObserver:state selector:@selector(menuChanged:) name:name object:nil];
        }
    }
    state.mainMenu = mainMenu;
    state.settingsTitle = settingsTitle;
    state.aboutEnabled = aboutEnabled;
    state.settingsEnabled = settingsEnabled;
    [state refresh];
}
