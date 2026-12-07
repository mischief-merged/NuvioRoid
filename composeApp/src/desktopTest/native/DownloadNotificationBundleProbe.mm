#include "player_bridge.mm"

// Exercise the production guard with real bundles, without calling the notification centre.
static NSBundle *bundleAt(NSString *root, NSString *name, NSString *identifier, NSString *package = @"APPL") {
    NSString *path = [root stringByAppendingPathComponent:name];
    NSString *contents = [path stringByAppendingPathComponent:@"Contents"];
    if (![[NSFileManager defaultManager] createDirectoryAtPath:contents
            withIntermediateDirectories:YES attributes:nil error:nil]) @throw [NSException exceptionWithName:@"BundleSetup" reason:nil userInfo:nil];
    NSMutableDictionary *info = [NSMutableDictionary dictionary];
    if (package) info[@"CFBundlePackageType"] = package;
    if (identifier) info[@"CFBundleIdentifier"] = identifier;
    if (![info writeToFile:[contents stringByAppendingPathComponent:@"Info.plist"] atomically:YES]) @throw [NSException exceptionWithName:@"BundleSetup" reason:nil userInfo:nil];
    NSBundle *bundle = [NSBundle bundleWithPath:path];
    if (!bundle) @throw [NSException exceptionWithName:@"BundleSetup" reason:nil userInfo:nil];
    return bundle;
}

int main() {
    @autoreleasepool {
        NSString *root = [NSTemporaryDirectory() stringByAppendingPathComponent:NSUUID.UUID.UUIDString];
        @try {
            if (hasDownloadNotificationBundle(bundleAt(root, @"NoType.app", @"example.invalid.type", nil))) return 8;
            if (hasDownloadNotificationBundle(bundleAt(root, @"WrongType.app", @"example.invalid.type", @"BNDL"))) return 9;
            if (hasDownloadNotificationBundle(bundleAt(root, @"Player.app", @"example.player.release"))) return 1;
            if (hasDownloadNotificationBundle(bundleAt(root, @"Preview.app", @"example.preview.downloads"))) return 2;
            if (hasDownloadNotificationBundle(bundleAt(root, @"Missing.app", nil))) return 3;
            if (hasDownloadNotificationBundle(bundleAt(root, @"Empty.app", @""))) return 4;
            if (hasDownloadNotificationBundle(bundleAt(root, @"Development.bundle", @"example.player.release"))) return 5;
            if (hasDownloadNotificationBundle([NSBundle mainBundle])) return 6;
            if (hasDownloadNotificationBundle(nil)) return 7;
            return 0;
        } @catch (NSException *) { return 10; }
        @finally { [[NSFileManager defaultManager] removeItemAtPath:root error:nil]; }
    }
}
