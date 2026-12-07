#import <UserNotifications/UserNotifications.h>
#import <objc/runtime.h>
#include <thread>
#include <cstdarg>
#include <atomic>
#include <dispatch/dispatch.h>

static std::atomic<bool> observeNotificationSync{false};
static std::atomic<bool> notificationSyncEntered{false};
static void notificationProbeSync(dispatch_queue_t queue, dispatch_block_t block) {
    if (observeNotificationSync && queue == dispatch_get_main_queue() && ![NSThread isMainThread])
        notificationSyncEntered = true;
    dispatch_sync(queue, block);
}

// Supply controlled system answers and counted JNI operations. Production entry points,
// delegate, ownership, queueing, bundle validation and exception boundaries remain in the probe.
@interface NotificationProbeCenter : NSObject
@property(nonatomic, weak) id<UNUserNotificationCenterDelegate> delegate;
+ (instancetype)currentNotificationCenter;
- (void)getNotificationSettingsWithCompletionHandler:(void (^)(UNNotificationSettings *))handler;
- (void)requestAuthorizationWithOptions:(UNAuthorizationOptions)options completionHandler:(void (^)(BOOL, NSError *))handler;
- (void)addNotificationRequest:(UNNotificationRequest *)request withCompletionHandler:(void (^)(NSError *))handler;
@end
#define UNUserNotificationCenter NotificationProbeCenter
#define dispatch_sync notificationProbeSync
#include "player_bridge.mm"
#undef dispatch_sync
#undef UNUserNotificationCenter

static NotificationProbeCenter *centre;
static NSBundle *processBundle;
static NSURL *registeredURL;
static id runningProcess;
static int calls, posts, requests, references, callbacks, vmUses;
static bool throwsCentre, throwsSettings, throwsRequest, throwsPost;
static void (^settingsReply)(UNNotificationSettings *);
static void (^permissionReply)(BOOL, NSError *);
static bool wrongThread;
static std::atomic<bool> blockBundleLookup{false}, lookupEntered{false}, releaseLookup{false};
static std::atomic<bool> lookupOnMain{false}, mainMarker{false}, mainWasResponsive{false};
static void checkThread() { if (![NSThread isMainThread]) wrongThread = true; }
@interface NotificationProbeSettings : NSObject
@property UNAuthorizationStatus authorizationStatus;
@end
@implementation NotificationProbeSettings
@end
@interface NotificationProbeApplication : NSObject
@property NSURL *bundleURL;
@property NSString *bundleIdentifier;
@end
@implementation NotificationProbeApplication
@end
@interface NotificationProbeNotification : NSObject
@property UNNotificationRequest *request;
@end
@implementation NotificationProbeNotification
@end
@interface NotificationProbeResponse : NSObject
@property NSString *actionIdentifier;
@property NotificationProbeNotification *notification;
@end
@implementation NotificationProbeResponse
@end
@implementation NotificationProbeCenter
+ (instancetype)currentNotificationCenter {
    checkThread(); calls++;
    if (throwsCentre) @throw [NSException exceptionWithName:@"CentreUnavailable" reason:nil userInfo:nil];
    if (!centre) centre = [NotificationProbeCenter new];
    return centre;
}
- (void)getNotificationSettingsWithCompletionHandler:(void (^)(UNNotificationSettings *))handler {
    checkThread();
    if (throwsSettings) @throw [NSException exceptionWithName:@"SettingsUnavailable" reason:nil userInfo:nil];
    settingsReply = handler;
}
- (void)requestAuthorizationWithOptions:(UNAuthorizationOptions)options completionHandler:(void (^)(BOOL, NSError *))handler {
    checkThread(); requests++;
    if (throwsRequest) @throw [NSException exceptionWithName:@"PermissionUnavailable" reason:nil userInfo:nil];
    permissionReply = handler;
}
- (void)addNotificationRequest:(UNNotificationRequest *)request withCompletionHandler:(void (^)(NSError *))handler {
    checkThread(); posts++;
    if (throwsPost) @throw [NSException exceptionWithName:@"PostUnavailable" reason:nil userInfo:nil];
    if (handler) handler(nil);
}
@end
static id currentApplication(id, SEL) { return runningProcess; }
static id mainBundle(id, SEL) { return processBundle; }
static id registered(id, SEL, NSString *) {
    if (blockBundleLookup) {
        lookupOnMain = [NSThread isMainThread];
        lookupEntered = true;
        while (!releaseLookup) std::this_thread::yield();
    }
    return registeredURL;
}
static JavaVM fakeVm;
static JNIEnv fakeEnv;
static jint getVm(JNIEnv *, JavaVM **vm) { *vm = &fakeVm; return JNI_OK; }
static jint getEnv(JavaVM *, void **env, jint) { vmUses++; *env = &fakeEnv; return JNI_OK; }
static jclass getClass(JNIEnv *, jobject) { return (jclass)1; }
static jmethodID method(JNIEnv *, jclass, const char *, const char *) { return (jmethodID)1; }
static jobject global(JNIEnv *, jobject value) { references++; return value; }
static void dropGlobal(JNIEnv *, jobject) { references--; }
static void dropLocal(JNIEnv *, jobject) {}
static jboolean exception(JNIEnv *) { return JNI_FALSE; }
static const jchar *chars(JNIEnv *, jstring, jboolean *) { static const jchar value[] = {'d','o','w','n','l','o','a','d','-','t'}; return value; }
static jsize length(JNIEnv *, jstring) { return 10; }
static void releaseChars(JNIEnv *, jstring, const jchar *) {}
static jstring newString(JNIEnv *, const jchar *, jsize) { return (jstring)1; }
static jboolean present(JNIEnv *, jobject, jmethodID, va_list) { checkThread(); callbacks++; return JNI_TRUE; }
static void opened(JNIEnv *, jobject, jmethodID, va_list) { checkThread(); callbacks++; }
static void reply(UNAuthorizationStatus status) {
    auto value = [NotificationProbeSettings new]; value.authorizationStatus = status;
    settingsReply((UNNotificationSettings *)value);
}
static void pumpUntil(const std::atomic<bool>& done) {
    NSDate *deadline = [NSDate dateWithTimeIntervalSinceNow:5];
    while (!done && deadline.timeIntervalSinceNow > 0)
        [[NSRunLoop currentRunLoop] runUntilDate:[NSDate dateWithTimeIntervalSinceNow:0.001]];
    if (!done) @throw [NSException exceptionWithName:@"QueueTimeout" reason:nil userInfo:nil];
}
static jboolean installFromWorker() {
    std::atomic<bool> done{false};
    jboolean result = JNI_FALSE;
    std::thread worker([&] {
        @autoreleasepool {
            result = Java_com_nuvio_app_features_downloads_MacDownloadNotifications_install(&fakeEnv, nullptr, (jobject)1);
        }
        done = true;
    });
    pumpUntil(done);
    worker.join();
    return result;
}
#define INSTALL() installFromWorker()
#define STOP() Java_com_nuvio_app_features_downloads_MacDownloadNotifications_uninstall(&fakeEnv, nullptr)
#define ASK() Java_com_nuvio_app_features_downloads_MacDownloadNotifications_requestAuthorization(&fakeEnv, nullptr, (jstring)1)
#define POST() Java_com_nuvio_app_features_downloads_MacDownloadNotifications_post(&fakeEnv, nullptr, (jstring)1, (jstring)1, (jstring)1)

int main(int argc, char **argv) {
    @autoreleasepool {
        if (argc != 2) return 90;
        std::string mode(argv[1]);
        JNINativeInterface_ api = {};
        api.GetJavaVM = getVm; api.GetObjectClass = getClass; api.GetMethodID = method;
        api.NewGlobalRef = global; api.DeleteGlobalRef = dropGlobal; api.DeleteLocalRef = dropLocal;
        api.ExceptionCheck = exception; api.GetStringChars = chars; api.GetStringLength = length;
        api.ReleaseStringChars = releaseChars; api.NewString = newString;
        api.CallBooleanMethodV = present; api.CallVoidMethodV = opened;
        fakeEnv.functions = &api;
        JNIInvokeInterface_ invocation = {}; invocation.GetEnv = getEnv; fakeVm.functions = &invocation;
        NSString *root = [NSTemporaryDirectory() stringByAppendingPathComponent:NSUUID.UUID.UUIDString];
        @try {
            NSString *path = [root stringByAppendingPathComponent:@"Probe.app/Contents"];
            [[NSFileManager defaultManager] createDirectoryAtPath:path withIntermediateDirectories:YES attributes:nil error:nil];
            [@{@"CFBundleIdentifier": @"example.notification.probe", @"CFBundlePackageType": @"APPL"}
                writeToFile:[path stringByAppendingPathComponent:@"Info.plist"] atomically:YES];
            processBundle = [NSBundle bundleWithPath:[path stringByDeletingLastPathComponent]];
            registeredURL = processBundle.bundleURL;
            auto process = [NotificationProbeApplication new];
            process.bundleURL = processBundle.bundleURL;
            process.bundleIdentifier = processBundle.bundleIdentifier;
            runningProcess = process;
            method_setImplementation(class_getClassMethod([NSRunningApplication class], @selector(currentApplication)), (IMP)currentApplication);
            method_setImplementation(class_getClassMethod([NSBundle class], @selector(mainBundle)), (IMP)mainBundle);
            method_setImplementation(class_getInstanceMethod([NSWorkspace class], @selector(URLForApplicationWithBundleIdentifier:)), (IMP)registered);
            if (mode == "bundle-lookup") {
                blockBundleLookup = true;
                std::thread observer([] {
                    while (!lookupEntered) std::this_thread::yield();
                    dispatch_async(dispatch_get_main_queue(), ^{ mainMarker = true; });
                    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(1);
                    while (!mainMarker && std::chrono::steady_clock::now() < deadline) std::this_thread::yield();
                    mainWasResponsive = mainMarker.load();
                    releaseLookup = true;
                });
                bool installed = INSTALL();
                observer.join();
                STOP();
                return installed && mainWasResponsive && !lookupOnMain && !wrongThread && references == 0 ? 0 : 19;
            }
            if (mode == "main-install") {
                if (Java_com_nuvio_app_features_downloads_MacDownloadNotifications_install(&fakeEnv, nullptr, (jobject)1) || calls || references) return 20;
                STOP(); return 0;
            }
            if (mode == "wrong-process") {
                process.bundleURL = [NSURL fileURLWithPath:@"/different/Probe.app"];
                if (INSTALL() || calls || references) return 16;
                STOP(); return 0;
            }
            if (mode == "unregistered") {
                registeredURL = [NSURL fileURLWithPath:@"/different/Probe.app"];
                if (INSTALL() || calls || references) return 1;
                STOP(); return 0;
            }
            throwsCentre = mode == "centre-exception";
            throwsSettings = mode == "settings-exception";
            if (throwsCentre) {
                if (INSTALL() || references) return 2;
                STOP(); return 0;
            }
            if (!INSTALL() || references != 1 || !centre.delegate) return 3;
            if (throwsSettings) {
                if (Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorization(&fakeEnv, nullptr) != 3) return 4;
                STOP(); return references ? 5 : 0;
            }
            reply(UNAuthorizationStatusNotDetermined);
            auto oldSettings = settingsReply;
            if (mode == "permission-in-flight") {
                bool first = ASK(), second = ASK();
                if (!first || second || requests != 1 ||
                    !Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorizationRequestPending(&fakeEnv, nullptr)) return 17;
                permissionReply(YES, nil);
                if (ASK() || Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorizationRequestPending(&fakeEnv, nullptr) ||
                    Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorization(&fakeEnv, nullptr) != 2) return 18;
                POST(); STOP();
                return posts == 1 && references == 0 && !wrongThread ? 0 : 21;
            }
            if (mode == "permission-error") {
                ASK();
                if (requests != 1) return 6;
                ASK(); if (requests != 1) return 7;
                permissionReply(NO, [NSError errorWithDomain:@"temporary" code:1 userInfo:nil]);
                if (Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorization(&fakeEnv, nullptr) != 0) return 8;
                ASK(); if (requests != 2) return 9;
                permissionReply(YES, nil);
                auto stale = [NotificationProbeSettings new]; stale.authorizationStatus = UNAuthorizationStatusNotDetermined;
                oldSettings((UNNotificationSettings *)stale);
                if (Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorization(&fakeEnv, nullptr) != 2) return 10;
                POST(); if (posts != 1) return 11;
                STOP(); return references || wrongThread ? 12 : 0;
            }
            if (mode == "request-exception") {
                throwsRequest = true; ASK(); STOP(); return references || wrongThread ? 13 : 0;
            }
            ASK();
            auto latePermission = permissionReply;
            permissionReply(YES, nil);
            int callbacksBeforeStop = callbacks;
            if (mode == "post-exception") {
                throwsPost = true; POST(); STOP(); return references || wrongThread ? 14 : 0;
            }
            // Queue all callback types while the main queue is busy, then stop from a live JNI thread.
            auto delegate = centre.delegate;
            auto notification = [NotificationProbeNotification new];
            notification.request = [UNNotificationRequest requestWithIdentifier:@"download-t"
                content:[UNMutableNotificationContent new] trigger:nil];
            auto response = [NotificationProbeResponse new];
            response.actionIdentifier = UNNotificationDefaultActionIdentifier;
            response.notification = notification;
            auto lateSettings = settingsReply;
            std::atomic<bool> done{false};
            observeNotificationSync = true;
            bool synchronous = false;
            auto presented = std::make_shared<std::atomic<bool>>(false);
            auto responded = std::make_shared<std::atomic<bool>>(false);
            std::thread worker([&] {
                Java_com_nuvio_app_features_downloads_MacDownloadNotifications_refreshAuthorization(&fakeEnv, nullptr);
                POST();
                [delegate userNotificationCenter:(UNUserNotificationCenter *)centre willPresentNotification:(UNNotification *)notification
                    withCompletionHandler:^(UNNotificationPresentationOptions options) { *presented = options == UNNotificationPresentationOptionNone; }];
                [delegate userNotificationCenter:(UNUserNotificationCenter *)centre didReceiveNotificationResponse:(UNNotificationResponse *)response
                    withCompletionHandler:^{ *responded = true; }];
                STOP();
                // The contract is synchronous even when the main queue was busy.
                synchronous = references == 0 && centre.delegate == nil;
                done = true;
            });
            // The forwarded synchronous dispatch proves stop admission has already closed.
            // The original asynchronous teardown instead returns before releasing its reference.
            while (!notificationSyncEntered && !done) std::this_thread::yield();
            pumpUntil(done); worker.join();
            int before = vmUses;
            lateSettings((UNNotificationSettings *)[NotificationProbeSettings new]);
            latePermission(YES, nil);
            POST(); STOP();
            if (!synchronous || vmUses != before || references || callbacks != callbacksBeforeStop || posts || !presented->load() || !responded->load() || wrongThread || Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorization(&fakeEnv, nullptr) != 3) return 15;
            return 0;
        } @catch (NSException *) { return 91; }
        @finally { [[NSFileManager defaultManager] removeItemAtPath:root error:nil]; }
    }
}
