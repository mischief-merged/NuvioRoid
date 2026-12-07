#include "player_bridge.mm"

// Exercise the production guard with real bundles, without calling the notification centre.
static NSBundle *bundleAt(NSString *root, NSString *name, NSString *identifier) {
    NSString *path = [root stringByAppendingPathComponent:name];
    NSString *contents = [path stringByAppendingPathComponent:@"Contents"];
    if (![[NSFileManager defaultManager] createDirectoryAtPath:contents
            withIntermediateDirectories:YES attributes:nil error:nil]) abort();
    NSMutableDictionary *info = [@{@"CFBundlePackageType": @"APPL"} mutableCopy];
    if (identifier) info[@"CFBundleIdentifier"] = identifier;
    if (![info writeToFile:[contents stringByAppendingPathComponent:@"Info.plist"] atomically:YES]) abort();
    NSBundle *bundle = [NSBundle bundleWithPath:path];
    if (!bundle) abort();
    return bundle;
}

int main() {
    @autoreleasepool {
        NSString *root = [NSTemporaryDirectory() stringByAppendingPathComponent:NSUUID.UUID.UUIDString];
        if (!hasDownloadNotificationBundle(bundleAt(root, @"Player.app", @"example.player.release"))) return 1;
        if (!hasDownloadNotificationBundle(bundleAt(root, @"Preview.app", @"example.preview.downloads"))) return 2;
        if (hasDownloadNotificationBundle(bundleAt(root, @"Missing.app", nil))) return 3;
        if (hasDownloadNotificationBundle(bundleAt(root, @"Empty.app", @""))) return 4;
        if (hasDownloadNotificationBundle(bundleAt(root, @"Development.bundle", @"example.player.release"))) return 5;
        if (hasDownloadNotificationBundle([NSBundle mainBundle])) return 6;
        if (hasDownloadNotificationBundle(nil)) return 7;
        return 0;
    }
}
