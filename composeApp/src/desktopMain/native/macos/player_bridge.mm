#import <Cocoa/Cocoa.h>
#import <IOKit/IOKitLib.h>
#import <IOKit/hidsystem/ev_keymap.h>
#import <IOKit/pwr_mgt/IOPMLib.h>
#import <IOKit/ps/IOPowerSources.h>
#import <IOKit/ps/IOPSKeys.h>
#import <MediaPlayer/MediaPlayer.h>
#import <Network/Network.h>
#import <UserNotifications/UserNotifications.h>
#include <arpa/inet.h>
#include <net/if_dl.h>
#include <net/route.h>
#include <netinet/if_ether.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <sys/sysctl.h>
#define GL_SILENCE_DEPRECATION
#import <OpenGL/OpenGL.h>
#import <OpenGL/gl3.h>
#import <QuartzCore/QuartzCore.h>
#import <WebKit/WebKit.h>
#import <UniformTypeIdentifiers/UniformTypeIdentifiers.h>

#include <jni.h>
#include <mpv/client.h>
#include <mpv/render.h>
#include <mpv/render_gl.h>
#include "network_trust.h"

#include <atomic>
#include <algorithm>
#include <memory>
#include <chrono>
#include <clocale>
#include <locale.h>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <dlfcn.h>
#include <mutex>
#include <string>
#include <vector>

// Every private decoder and the player share the numeric locale required by their worker threads.
static bool ensurePlayerNumericLocale() {
    static std::mutex localeMutex;
    std::lock_guard<std::mutex> guard(localeMutex);
    const char *current = setlocale(LC_NUMERIC, nullptr);
    return (current && strcmp(current, "C") == 0) || setlocale(LC_NUMERIC, "C") != nullptr;
}

#ifndef NX_SUBTYPE_AUX_CONTROL_BUTTONS
#define NX_SUBTYPE_AUX_CONTROL_BUTTONS 8
#endif

#ifndef NX_KEYTYPE_PLAY
#define NX_KEYTYPE_PLAY 16
#endif

#ifndef NX_KEYTYPE_NEXT
#define NX_KEYTYPE_NEXT 17
#endif

#ifndef NX_KEYTYPE_PREVIOUS
#define NX_KEYTYPE_PREVIOUS 18
#endif

#ifndef NX_KEYTYPE_FAST
#define NX_KEYTYPE_FAST 19
#endif

#ifndef NX_KEYTYPE_REWIND
#define NX_KEYTYPE_REWIND 20
#endif

static constexpr double kMaxVolumePercent = 200.0;
static std::mutex gPlaybackNetworkMutex;
static NSString *gPlaybackNetwork = @"";
static unsigned long long gPlaybackNetworkGeneration = 0;
static nw_path_monitor_t gPlaybackPathMonitor = nil;
static void NuvioStartPlaybackMonitor(void);
static NSString *NuvioPlaybackNetwork(void) {
    std::lock_guard<std::mutex> guard(gPlaybackNetworkMutex);
    return gPlaybackNetwork;
}


@class PlayerMetalView;
@class MpvWebPlayer;
@class NuvioPlayerOpenGLLayer;

@interface PlayerMetalView : NSView
- (double)edrMax;
- (double)hdrTargetPeakNits;
- (CGSize)drawableSize;
- (void)updateMetalLayerLayout;
- (void)refreshMetalLayerEdrState;
- (void)configureExtendedDynamicRange:(BOOL)enabled primaries:(NSString *)primaries targetPeakNits:(double)targetPeakNits;
- (BOOL)createMpvRenderContext:(mpv_handle *)mpv error:(NSString **)error;
- (void)destroyMpvRenderContext;
- (void)scheduleRenderUpdate;
- (BOOL)hasRenderedFrame;
- (void)setFullscreenTransitionActive:(BOOL)active;
@end

@interface NuvioMainThreadPriorityLock : NSObject
- (void)beforeLocking;
- (void)afterLocked;
@end

@interface NuvioPlayerOpenGLLayer : CAOpenGLLayer
@property(nonatomic, assign, getter=isNuvioLiveResize) BOOL nuvioLiveResize;
@property(nonatomic, assign, readonly) GLint bufferDepth;
- (instancetype)initWithOwner:(PlayerMetalView *)owner;
- (void)setMpvRenderContext:(mpv_render_context *)renderContext;
- (void)clearMpvRenderContext;
- (void)requestRender;
- (BOOL)hasRenderedFrame;
- (void)requestRenderForced:(BOOL)force;
- (void)lockAndSetContext;
- (void)unlockContext;
@end

@interface PlayerScriptHandler : NSObject <WKScriptMessageHandler>
@property(nonatomic, weak) MpvWebPlayer *player;
@end

@interface PlayerControlsWebView : WKWebView
@end

@implementation PlayerControlsWebView

- (BOOL)isTitleBarPoint:(NSPoint)point {
    NSWindow *window = self.window;
    if (!window
        || !(window.styleMask & NSWindowStyleMaskTitled)
        || !(window.styleMask & NSWindowStyleMaskFullSizeContentView)
        || (window.styleMask & NSWindowStyleMaskFullScreen)) {
        return NO;
    }
    NSRect boundsInWindow = [self convertRect:self.bounds toView:nil];
    return NSPointInRect(point, boundsInWindow)
        && point.y >= NSMaxY(window.contentLayoutRect);
}

- (NSView *)hitTest:(NSPoint)point {
    NSView *view = [super hitTest:point];
    NSPoint pointInWindow = [self.superview convertPoint:point toView:nil];
    return view && [self isTitleBarPoint:pointInWindow] ? self : view;
}

- (void)mouseDown:(NSEvent *)event {
    if ([self isTitleBarPoint:event.locationInWindow]) {
        [self.window performWindowDragWithEvent:event];
        return;
    }
    [super mouseDown:event];
}

@end

static jstring javaStringFromNSString(JNIEnv *env, NSString *value) {
    NSUInteger length = value.length;
    std::vector<unichar> characters(length);
    [value getCharacters:characters.data() range:NSMakeRange(0, length)];
    return env->NewString(reinterpret_cast<const jchar *>(characters.data()), (jsize)length);
}

@interface MpvWebPlayer : NSObject
- (instancetype)initWithHostView:(NSView *)hostView
                       sourceUrl:(NSString *)sourceUrl
                    headerLines:(NSArray<NSString *> *)headerLines
                   playWhenReady:(BOOL)playWhenReady
                initialPositionMs:(long long)initialPositionMs
                      controlsUrl:(NSString *)controlsUrl
                   decoderPriority:(int)decoderPriority
                     inMiniPlayer:(BOOL)inMiniPlayer
             allowsRemoteCommands:(BOOL)allowsRemoteCommands
                  headlessForTest:(BOOL)headlessForTest
                          uiQueue:(dispatch_queue_t)uiQueue
                           javaVm:(JavaVM *)javaVm
                        eventSink:(jobject)eventSink
                      eventMethod:(jmethodID)eventMethod
                        logMethod:(jmethodID)logMethod
                           caFile:(NSString *)caFile
                          network:(NSString *)network
                  allowUnverified:(BOOL)allowUnverified
                     trustWarning:(NSString *)trustWarning;
- (void)runOnUiSync:(dispatch_block_t)block;
- (void)runOnUiAsync:(dispatch_block_t)block;
- (void)shutdown;
- (void)abandonEventSinkForFailedCreate;
- (void)startMpvWithSource:(NSString *)sourceUrl
               headerLines:(NSArray<NSString *> *)headerLines
               lavfOptions:(NSString *)lavfOptions
              playWhenReady:(BOOL)playWhenReady
           initialPositionMs:(long long)initialPositionMs
     initialProgressFraction:(float)initialProgressFraction
            decoderPriority:(int)decoderPriority;
- (int)initializeCore:(mpv_handle *)core;
- (void)startPlaybackWithSource:(NSString *)sourceUrl headerLines:(NSArray<NSString *> *)headers
                   lavfOptions:(NSString *)lavfOptions
                 playWhenReady:(BOOL)play initialPositionMs:(long long)position
       initialProgressFraction:(float)fraction decoderPriority:(int)decoder;
- (void)updatePeriodicTimers;
- (void)syncControls;
- (NSString *)cachedProperty:(NSString *)name;
- (NSString *)cachedTracks:(BOOL)subtitles;
- (BOOL)hasRenderedFrameForTest;
- (void)updateControlsJson:(NSString *)controlsJson;
- (void)sendPlayerEvent:(NSString *)type value:(double)value;
- (void)setControlsImage:(NSString *)key data:(NSData *)data;
- (void)refreshTrackCache;
- (void)requestFocus;
- (void)beginWindowDrag;
- (void)reparentSurfaceToHostView:(NSView *)hostView;
- (void)setPaused:(BOOL)paused;
- (BOOL)isPaused;
- (void)seekToMilliseconds:(long long)positionMs;
- (void)seekByMilliseconds:(long long)offsetMs;
- (void)seekToMilliseconds:(long long)positionMs replayId:(uint64_t)requestId;
- (void)seekByMilliseconds:(long long)offsetMs replayId:(uint64_t)requestId;
- (void)setSpeed:(double)speed;
- (double)speed;
- (void)setVolume:(double)level;
- (double)volume;
- (void)setResizeMode:(int)mode;
- (long long)durationMs;
- (long long)positionMs;
- (long long)positionMsForSeekSerial:(uint64_t *)seekSerial replayId:(uint64_t *)replayId cancelledId:(uint64_t *)cancelledId ended:(BOOL *)ended;
- (long long)bufferedPositionMs;
- (BOOL)isLoading;
- (BOOL)isEnded;
- (NSString *)audioTracksJson;
- (NSString *)subtitleTracksJson;
- (void)selectAudioTrackId:(int)trackId;
- (void)setAudioLanguages:(NSString *)languages;
- (void)selectSubtitleTrackId:(int)trackId;
- (void)addSubtitleUrl:(NSString *)url;
- (void)addSubtitleTrack:(NSString *)url
                   title:(NSString *)title
                language:(NSString *)language
                  select:(BOOL)select;
- (void)configureStartupSubtitlesWithUrls:(NSArray<NSString *> *)urls
                                   titles:(NSArray<NSString *> *)titles
                                languages:(NSArray<NSString *> *)languages
                            selectedIndex:(int)selectedIndex
                        disableAutoSelect:(BOOL)disableAutoSelect;
- (void)removeExternalSubtitles;
- (void)removeExternalSubtitlesAndSelect:(int)trackId;
- (void)setSubtitleDelayMs:(int)delayMs;
- (void)setSubtitleVisible:(BOOL)visible;
- (void)acknowledgeReplaySeek:(uint64_t)requestId;
- (void)noteReplaySeekStarted;
- (void)noteReplayPlaybackRestart;
- (void)sendSeekOnMpv:(mpv_handle *)mpv target:(double)targetSeconds commandSeconds:(double)commandSeconds relative:(BOOL)relative replayId:(uint64_t)requestId;
- (void)applyReplaySampleForTest:(double)target position:(double)position requestId:(uint64_t)requestId phase:(int)phase;
- (void)drainEngineQueueForTest;
- (void)shutdownForTest;

- (void)applySubtitleStyleWithTextColor:(NSString *)textColor
                        backgroundColor:(NSString *)backgroundColor
                            outlineColor:(NSString *)outlineColor
                             outlineSize:(double)outlineSize
                                    bold:(BOOL)bold
                                fontSize:(double)fontSize
                                  subPos:(int)subPos
                               useLibass:(BOOL)useLibass
                                stripSdh:(BOOL)stripSdh;
- (void)syncSubtitleTrackOverride;
- (void)applySubtitleAppearanceWithFont:(NSString *)font
                              fontsDir:(NSString *)fontsDir
                           shadowColor:(NSString *)shadowColor
                          shadowOffset:(double)shadowOffset
                            shadowBlur:(double)shadowBlur;
- (void)handleScriptMessage:(NSDictionary *)message;
- (void)startMpvEventDrain;
- (void)applyVolumeSplit:(double)percent;
- (void)scheduleMpvEventDrain;
- (void)drainMpvEvents;
- (void)stopMpvEventDrain;
- (void)focusControlsWebViewIfNeeded;
- (void)layoutNativeSubviews;
- (void)dispatchMediaKeyPlayerEvent:(NSString *)type;
- (void)dispatchMediaSeekToMilliseconds:(long long)positionMs;
- (void)activateRemoteCommands;
- (void)deactivateRemoteCommands;
- (void)pushCurrentNowPlayingInfoFromCache;
- (void)setNowPlayingArtworkUrlString:(NSString *)urlString;
- (void)setNowPlayingTitle:(NSString *)title subtitle:(NSString *)subtitle artworkUrl:(NSString *)artworkUrl;
- (void)updateNowPlayingWithTitle:(NSString *)title
                         duration:(double)duration
                         position:(double)position
                           paused:(BOOL)paused
                          loading:(BOOL)loading
                            speed:(double)speed;
- (BOOL)updateCachedDuration:(double)duration
                    position:(double)position
             positionIsValid:(BOOL)positionIsValid
                  eofIsValid:(BOOL)eofIsValid
                  eofReached:(BOOL)eofReached
              positionReadAt:(double)positionReadAt
          positionGeneration:(uint64_t)positionGeneration
                  cacheAhead:(double)cacheAhead
                      paused:(BOOL)paused
                     loading:(BOOL)loading
                       speed:(double)speed;
- (double)activeSyncTimerIntervalSecondsForTest;
- (BOOL)attemptedInitialFocusForTest;
- (double)lastNowPlayingRateForTest;
- (void)setPositionReadFailureForTest:(BOOL)failed;
- (uint64_t)failedPositionPollsForTest;
- (NSArray<NSNumber *> *)controlsSyncQueueCountsForTest;
- (BOOL)readPositionSeconds:(double *)position from:(mpv_handle *)mpv;
- (void)layoutControlsWebViewToBounds:(NSRect)bounds immediate:(BOOL)immediate;
- (void)hostViewBoundsDidChange:(NSNotification *)notification;
- (void)hostViewFrameDidChange:(NSNotification *)notification;
- (void)windowWillEnterFullScreen:(NSNotification *)notification;
- (void)windowDidEnterFullScreen:(NSNotification *)notification;
- (void)windowWillExitFullScreen:(NSNotification *)notification;
- (void)windowDidExitFullScreen:(NSNotification *)notification;
- (void)activateFullscreenTransitionWithReason:(NSString *)reason;
- (void)beginFullscreenTransitionWithReason:(NSString *)reason;
- (void)finishFullscreenTransitionWithReason:(NSString *)reason;
- (void)handleFullscreenTransitionTimer:(NSTimer *)timer;
- (void)schedulePostResizeRefreshWithReason:(NSString *)reason;
- (void)handleResizeSettleTimer:(NSTimer *)timer;
- (void)scheduleControlsResizeEnded;
- (void)handleControlsResizeEndTimer:(NSTimer *)timer;
- (void)beginWindowTrackingWithEdge:(NSInteger)edge;
- (void)trackWindowToMouse:(NSPoint)mouse;
- (void)endWindowTracking;
- (BOOL)isNativeLiveResize;
- (void)configureHdrForCurrentScreenWithReason:(NSString *)reason force:(BOOL)force;
- (void)applyHdrForPolledGamma:(NSString *)gamma primaries:(NSString *)primaries reason:(NSString *)reason force:(BOOL)force;
- (NSEvent *)handlePlayerKeyEvent:(NSEvent *)event;
@end

@interface PlayerControlsImages : NSObject <WKURLSchemeHandler>
@property(nonatomic, weak) MpvWebPlayer *player;
- (void)finishKey:(NSString *)key data:(NSData *)data;
- (void)cancelAll;
@end

@implementation PlayerControlsImages {
    NSMutableDictionary<NSString *, NSData *> *_images;
    NSMutableArray<NSString *> *_order;
    NSMutableDictionary<NSString *, NSMutableArray<id<WKURLSchemeTask>> *> *_waiting;
    NSUInteger _bytes;
}
- (instancetype)init {
    if ((self = [super init])) {
        _images = [NSMutableDictionary new]; _order = [NSMutableArray new]; _waiting = [NSMutableDictionary new];
    }
    return self;
}
- (void)deliver:(id<WKURLSchemeTask>)task data:(NSData *)data {
    if (!data) { [task didFailWithError:[NSError errorWithDomain:NSURLErrorDomain code:NSURLErrorResourceUnavailable userInfo:nil]]; return; }
    [task didReceiveResponse:[[NSURLResponse alloc] initWithURL:task.request.URL MIMEType:@"image/png" expectedContentLength:data.length textEncodingName:nil]];
    [task didReceiveData:data]; [task didFinish];
}
- (void)webView:(WKWebView *)view startURLSchemeTask:(id<WKURLSchemeTask>)task {
    NSString *key = task.request.URL.host;
    if (key.length != 64 || [key rangeOfCharacterFromSet:[[NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"] invertedSet]].location != NSNotFound) {
        [self deliver:task data:nil]; return;
    }
    NSData *data = _images[key];
    if (data) { [_order removeObject:key]; [_order addObject:key]; [self deliver:task data:data]; return; }
    if (!_waiting[key]) {
        if (_waiting.count >= 128) { [self deliver:task data:nil]; return; }
        _waiting[key] = [NSMutableArray new];
        [_player sendPlayerEvent:[@"controlsImage:" stringByAppendingString:key] value:0.0];
    }
    [_waiting[key] addObject:task];
}
- (void)webView:(WKWebView *)view stopURLSchemeTask:(id<WKURLSchemeTask>)task {
    NSString *key = task.request.URL.host;
    [_waiting[key] removeObject:task];
    if (_waiting[key] && _waiting[key].count == 0) {
        [_waiting removeObjectForKey:key];
        [_player sendPlayerEvent:[@"controlsImageStopped:" stringByAppendingString:key] value:0.0];
    }
}
- (void)finishKey:(NSString *)key data:(NSData *)data {
    if (data.length > 8 * 1024 * 1024) data = nil;
    if (data) {
        _bytes -= _images[key].length;
        _images[key] = data; _bytes += data.length;
        [_order removeObject:key]; [_order addObject:key];
        while (_order.count > 64 || _bytes > 32 * 1024 * 1024) {
            NSString *oldest = _order.firstObject;
            _bytes -= _images[oldest].length;
            [_images removeObjectForKey:oldest]; [_order removeObjectAtIndex:0];
        }
    }
    NSArray *tasks = [_waiting[key] copy]; [_waiting removeObjectForKey:key];
    for (id<WKURLSchemeTask> task in tasks) [self deliver:task data:data];
}
- (void)cancelAll {
    NSDictionary *waiting = [_waiting copy]; [_waiting removeAllObjects];
    for (NSArray *tasks in waiting.allValues) for (id<WKURLSchemeTask> task in tasks) [self deliver:task data:nil];
    [_images removeAllObjects]; [_order removeAllObjects]; _bytes = 0;
}
@end


typedef CFDictionaryRef (*CoreDisplayCreateInfoDictionaryFn)(CGDirectDisplayID displayId);

static void setBoolWithSelector(id target, NSString *selectorName, BOOL value) {
    SEL selector = NSSelectorFromString(selectorName);
    if (!target || !selector || ![target respondsToSelector:selector]) {
        return;
    }
    typedef void (*Setter)(id, SEL, BOOL);
    Setter setter = (Setter)[target methodForSelector:selector];
    setter(target, selector, value);
}

static double doubleWithSelector(id target, NSString *selectorName, double fallback) {
    SEL selector = NSSelectorFromString(selectorName);
    if (!target || !selector || ![target respondsToSelector:selector]) {
        return fallback;
    }
    typedef double (*Getter)(id, SEL);
    Getter getter = (Getter)[target methodForSelector:selector];
    return getter(target, selector);
}

static BOOL setLayerColorSpace(CALayer *layer, CGColorSpaceRef colorSpace) {
    SEL selector = NSSelectorFromString(@"setColorspace:");
    if (!layer || !colorSpace || ![layer respondsToSelector:selector]) {
        return NO;
    }
    typedef void (*Setter)(id, SEL, CGColorSpaceRef);
    Setter setter = (Setter)[layer methodForSelector:selector];
    setter(layer, selector, colorSpace);
    return YES;
}

static BOOL setLayerEdrMetadata(CALayer *layer, double minNits, double maxNits, double opticalOutputScale) {
    if (!layer || maxNits <= 0.0) {
        return NO;
    }

    Class edrMetadataClass = NSClassFromString(@"CAEDRMetadata");
    SEL selector = NSSelectorFromString(@"HDR10MetadataWithMinLuminance:maxLuminance:opticalOutputScale:");
    if (!edrMetadataClass || ![edrMetadataClass respondsToSelector:selector]) {
        return NO;
    }

    typedef id (*Factory)(id, SEL, float, float, float);
    Factory factory = (Factory)[edrMetadataClass methodForSelector:selector];
    id metadata = factory(edrMetadataClass, selector, (float)minNits, (float)maxNits, (float)opticalOutputScale);
    if (!metadata) {
        return NO;
    }

    SEL setterSelector = NSSelectorFromString(@"setEDRMetadata:");
    if (![layer respondsToSelector:setterSelector]) {
        return NO;
    }
    typedef void (*Setter)(id, SEL, id);
    Setter setter = (Setter)[layer methodForSelector:setterSelector];
    setter(layer, setterSelector, metadata);
    return YES;
}

static void clearLayerEdrMetadata(CALayer *layer) {
    SEL selector = NSSelectorFromString(@"setEDRMetadata:");
    if (!layer || ![layer respondsToSelector:selector]) {
        return;
    }
    typedef void (*Setter)(id, SEL, id);
    Setter setter = (Setter)[layer methodForSelector:selector];
    setter(layer, selector, nil);
}

static CGColorSpaceRef copyPqColorSpaceForPrimaries(NSString *primaries) {
    NSString *normalized = [[primaries ?: @"" lowercaseString] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    CFStringRef name = [normalized isEqualToString:@"display-p3"]
        ? kCGColorSpaceDisplayP3_PQ
        : kCGColorSpaceITUR_2100_PQ;
    return CGColorSpaceCreateWithName(name);
}

static NSString *diagnosticSize(CGSize size) {
    return [NSString stringWithFormat:@"%0.0fx%0.0f", size.width, size.height];
}

static NSString *diagnosticRect(NSRect rect) {
    return [NSString stringWithFormat:
        @"%0.0fx%0.0f@%0.0f,%0.0f",
        rect.size.width,
        rect.size.height,
        rect.origin.x,
        rect.origin.y
    ];
}

static CGDirectDisplayID displayIdForScreen(NSScreen *screen) {
    NSNumber *screenNumber = screen.deviceDescription[@"NSScreenNumber"];
    return screenNumber ? (CGDirectDisplayID)screenNumber.unsignedIntValue : CGMainDisplayID();
}

static double edrMaxForScreen(NSScreen *screen) {
    NSScreen *targetScreen = screen ?: NSScreen.mainScreen;
    double maxValue = doubleWithSelector(
        targetScreen,
        @"maximumPotentialExtendedDynamicRangeColorComponentValue",
        1.0
    );
    if (!std::isfinite(maxValue) || maxValue <= 0.0) {
        return 1.0;
    }
    return maxValue;
}

static CoreDisplayCreateInfoDictionaryFn coreDisplayInfoDictionaryFn(void) {
    static BOOL didLookup = NO;
    static CoreDisplayCreateInfoDictionaryFn fn = nullptr;
    if (!didLookup) {
        didLookup = YES;
        void *handle = dlopen(
            "/System/Library/Frameworks/CoreDisplay.framework/CoreDisplay",
            RTLD_LAZY | RTLD_LOCAL
        );
        fn = (CoreDisplayCreateInfoDictionaryFn)dlsym(
            handle ?: RTLD_DEFAULT,
            "CoreDisplay_DisplayCreateInfoDictionary"
        );
    }
    return fn;
}

static double doubleFromCoreDisplayValue(CFTypeRef value) {
    if (!value) {
        return 0.0;
    }
    CFTypeID typeId = CFGetTypeID(value);
    if (typeId == CFNumberGetTypeID()) {
        double result = 0.0;
        if (CFNumberGetValue((CFNumberRef)value, kCFNumberDoubleType, &result)) {
            return result;
        }
        return 0.0;
    }
    if (typeId == CFDictionaryGetTypeID()) {
        CFDictionaryRef dictionary = (CFDictionaryRef)value;
        double directPeak = doubleFromCoreDisplayValue(
            CFDictionaryGetValue(dictionary, CFSTR("NonReferencePeakHDRLuminance"))
        );
        if (directPeak > 0.0) {
            return directPeak;
        }
        return doubleFromCoreDisplayValue(
            CFDictionaryGetValue(dictionary, CFSTR("DisplayBacklight"))
        );
    }
    return 0.0;
}

static double coreDisplayPeakNitsForScreen(NSScreen *screen) {
    CoreDisplayCreateInfoDictionaryFn fn = coreDisplayInfoDictionaryFn();
    if (!fn) {
        return 0.0;
    }
    CFDictionaryRef info = fn(displayIdForScreen(screen ?: NSScreen.mainScreen));
    if (!info) {
        return 0.0;
    }
    double peak = doubleFromCoreDisplayValue(info);
    CFRelease(info);
    if (!std::isfinite(peak) || peak < 100.0 || peak > 10000.0) {
        return 0.0;
    }
    return peak;
}

static double fixedPointNitsFromRegistryValue(CFTypeRef value) {
    if (!value || CFGetTypeID(value) != CFNumberGetTypeID()) {
        return 0.0;
    }
    double raw = 0.0;
    if (!CFNumberGetValue((CFNumberRef)value, kCFNumberDoubleType, &raw) || raw <= 0.0) {
        return 0.0;
    }
    double nits = raw / 65536.0;
    if (!std::isfinite(nits) || nits < 100.0 || nits > 10000.0) {
        return 0.0;
    }
    return nits;
}

static double ioRegistryPeakNits(void) {
    CFMutableDictionaryRef matching = IOServiceMatching("IOMobileFramebufferShim");
    if (!matching) {
        return 0.0;
    }

    io_iterator_t iterator = IO_OBJECT_NULL;
    kern_return_t result = IOServiceGetMatchingServices(MACH_PORT_NULL, matching, &iterator);
    if (result != KERN_SUCCESS || iterator == IO_OBJECT_NULL) {
        return 0.0;
    }

    double peak = 0.0;
    io_object_t service = IO_OBJECT_NULL;
    while ((service = IOIteratorNext(iterator)) != IO_OBJECT_NULL) {
        CFTypeRef indicatorCap = IORegistryEntryCreateCFProperty(
            service,
            CFSTR("IOMFBIndicatorNitsCap"),
            kCFAllocatorDefault,
            0
        );
        peak = fmax(peak, fixedPointNitsFromRegistryValue(indicatorCap));
        if (indicatorCap) {
            CFRelease(indicatorCap);
        }

        CFTypeRef rtplcCap = IORegistryEntryCreateCFProperty(
            service,
            CFSTR("RTPLCBLNitsCap"),
            kCFAllocatorDefault,
            0
        );
        peak = fmax(peak, fixedPointNitsFromRegistryValue(rtplcCap));
        if (rtplcCap) {
            CFRelease(rtplcCap);
        }

        CFTypeRef backlightCap = IORegistryEntryCreateCFProperty(
            service,
            CFSTR("BLNitsCap"),
            kCFAllocatorDefault,
            0
        );
        peak = fmax(peak, fixedPointNitsFromRegistryValue(backlightCap));
        if (backlightCap) {
            CFRelease(backlightCap);
        }

        IOObjectRelease(service);
    }
    IOObjectRelease(iterator);
    return peak;
}

static double hdrTargetPeakNitsForScreen(NSScreen *screen) {
    double coreDisplayPeak = coreDisplayPeakNitsForScreen(screen);
    if (coreDisplayPeak > 0.0) {
        return coreDisplayPeak;
    }
    double registryPeak = ioRegistryPeakNits();
    if (registryPeak > 0.0) {
        return registryPeak;
    }
    double edrMax = edrMaxForScreen(screen);
    if (edrMax > 1.0) {
        return fmin(fmax(edrMax * 100.0, 100.0), 10000.0);
    }
    return 100.0;
}

static double hdrMetadataMaxNits(void) {
    return 1000.0;
}

static double normalizedHdrMetadataMaxNits(double targetPeakNits) {
    if (std::isfinite(targetPeakNits) && targetPeakNits >= 100.0 && targetPeakNits <= 10000.0) {
        return targetPeakNits;
    }
    return hdrMetadataMaxNits();
}

static CGLPixelFormatObj createPlayerOpenGLPixelFormat(GLint *bufferDepth) {
    CGLPixelFormatObj pixelFormat = nullptr;
    GLint pixelCount = 0;
    CGLPixelFormatAttribute hdrAttributes[] = {
        kCGLPFAOpenGLProfile, (CGLPixelFormatAttribute)kCGLOGLPVersion_3_2_Core,
        kCGLPFAAccelerated,
        kCGLPFADoubleBuffer,
        kCGLPFAColorSize, (CGLPixelFormatAttribute)64,
        kCGLPFAColorFloat,
        kCGLPFANoRecovery,
        kCGLPFAAllowOfflineRenderers,
        (CGLPixelFormatAttribute)0
    };
    CGLError error = CGLChoosePixelFormat(hdrAttributes, &pixelFormat, &pixelCount);
    if (error == kCGLNoError && pixelFormat) {
        if (bufferDepth) {
            *bufferDepth = 16;
        }
        return pixelFormat;
    }

    CGLPixelFormatAttribute fallbackAttributes[] = {
        kCGLPFAOpenGLProfile, (CGLPixelFormatAttribute)kCGLOGLPVersion_3_2_Core,
        kCGLPFAAccelerated,
        kCGLPFADoubleBuffer,
        kCGLPFAColorSize, (CGLPixelFormatAttribute)32,
        kCGLPFANoRecovery,
        kCGLPFAAllowOfflineRenderers,
        (CGLPixelFormatAttribute)0
    };
    pixelFormat = nullptr;
    pixelCount = 0;
    error = CGLChoosePixelFormat(fallbackAttributes, &pixelFormat, &pixelCount);
    if (error == kCGLNoError && pixelFormat) {
        if (bufferDepth) {
            *bufferDepth = 8;
        }
        return pixelFormat;
    }
    return nullptr;
}

static CGLContextObj createPlayerOpenGLContext(CGLPixelFormatObj pixelFormat) {
    CGLContextObj context = nullptr;
    if (!pixelFormat || CGLCreateContext(pixelFormat, nullptr, &context) != kCGLNoError || !context) {
        return nullptr;
    }
    GLint swapInterval = 1;
    CGLSetParameter(context, kCGLCPSwapInterval, &swapInterval);
    CGLEnable(context, kCGLCEMPEngine);
    return context;
}

static void *mpvOpenGLGetProcAddress(void *ctx, const char *name) {
    if (!name) {
        return nullptr;
    }
    CFBundleRef framework = CFBundleGetBundleWithIdentifier(CFSTR("com.apple.opengl"));
    if (!framework) {
        return nullptr;
    }
    CFStringRef symbol = CFStringCreateWithCString(kCFAllocatorDefault, name, kCFStringEncodingASCII);
    if (!symbol) {
        return nullptr;
    }
    void *address = CFBundleGetFunctionPointerForName(framework, symbol);
    CFRelease(symbol);
    return address;
}

@implementation NuvioMainThreadPriorityLock {
    NSCondition *_condition;
    BOOL _mainThreadNeedsLock;
}

- (instancetype)init {
    self = [super init];
    if (!self) {
        return nil;
    }
    _condition = [NSCondition new];
    return self;
}

- (void)beforeLocking {
    [_condition lock];
    if ([NSThread isMainThread]) {
        _mainThreadNeedsLock = YES;
    } else {
        while (_mainThreadNeedsLock) {
            [_condition wait];
        }
    }
    [_condition unlock];
}

- (void)afterLocked {
    if (![NSThread isMainThread]) {
        return;
    }
    [_condition lock];
    _mainThreadNeedsLock = NO;
    [_condition broadcast];
    [_condition unlock];
}

@end

@implementation NuvioPlayerOpenGLLayer {
    __weak PlayerMetalView *_owner;
    CGLPixelFormatObj _pixelFormat;
    CGLContextObj _glContext;
    dispatch_queue_t _renderQueue;
    NSRecursiveLock *_displayLock;
    NuvioMainThreadPriorityLock *_mainThreadPriorityLock;
    NSRecursiveLock *_renderLock;
    mpv_render_context *_renderContext;
    std::atomic_bool _needsFlip;
    std::atomic_bool _forceDraw;
    std::atomic_bool _renderQueued;
    std::atomic_bool _hasRenderedFrame;
}

@synthesize nuvioLiveResize = _nuvioLiveResize;
@synthesize bufferDepth = _bufferDepth;

- (instancetype)initWithOwner:(PlayerMetalView *)owner {
    self = [super init];
    if (!self) {
        return nil;
    }
    _owner = owner;
    _renderQueue = dispatch_queue_create("com.nuvio.player.mpvgl", DISPATCH_QUEUE_SERIAL);
    dispatch_set_target_queue(_renderQueue, dispatch_get_global_queue(QOS_CLASS_USER_INTERACTIVE, 0));
    _displayLock = [NSRecursiveLock new];
    _mainThreadPriorityLock = [NuvioMainThreadPriorityLock new];
    _renderLock = [NSRecursiveLock new];
    _needsFlip.store(false);
    _forceDraw.store(false);
    _renderQueued.store(false);
    _hasRenderedFrame.store(false);
    _pixelFormat = createPlayerOpenGLPixelFormat(&_bufferDepth);
    _glContext = createPlayerOpenGLContext(_pixelFormat);
    self.autoresizingMask = kCALayerWidthSizable | kCALayerHeightSizable;
    self.backgroundColor = NSColor.blackColor.CGColor;
    self.opaque = YES;
    self.asynchronous = NO;
    self.needsDisplayOnBoundsChange = YES;
    if (_bufferDepth > 8) {
        self.contentsFormat = kCAContentsFormatRGBA16Float;
    }
    return self;
}

- (void)dealloc {
    if (_glContext) {
        CGLReleaseContext(_glContext);
        _glContext = nullptr;
    }
    if (_pixelFormat) {
        CGLReleasePixelFormat(_pixelFormat);
        _pixelFormat = nullptr;
    }
}

- (void)setNuvioLiveResize:(BOOL)nuvioLiveResize {
    if (_nuvioLiveResize == nuvioLiveResize) {
        return;
    }
    _nuvioLiveResize = nuvioLiveResize;
    if (nuvioLiveResize) {
        self.asynchronous = YES;
        [self requestRenderForced:YES];
    } else {
        self.asynchronous = NO;
    }
}

- (CGLPixelFormatObj)copyCGLPixelFormatForDisplayMask:(uint32_t)mask {
    return _pixelFormat ? CGLRetainPixelFormat(_pixelFormat) : nullptr;
}

- (CGLContextObj)copyCGLContextForPixelFormat:(CGLPixelFormatObj)pixelFormat {
    return _glContext ? CGLRetainContext(_glContext) : nullptr;
}

- (BOOL)canDrawInCGLContext:(CGLContextObj)ctx
                pixelFormat:(CGLPixelFormatObj)pf
               forLayerTime:(CFTimeInterval)t
                displayTime:(const CVTimeStamp *)ts {
    if ([NSThread isMainThread]) {
        return NO;
    }
    if (!_nuvioLiveResize) {
        self.asynchronous = NO;
    }

    return _forceDraw.load() || _needsFlip.load();
}

- (void)drawInCGLContext:(CGLContextObj)ctx
             pixelFormat:(CGLPixelFormatObj)pf
            forLayerTime:(CFTimeInterval)t
             displayTime:(const CVTimeStamp *)ts {
    [_renderLock lock];
    mpv_render_context *renderContext = _renderContext;
    _needsFlip.store(false);
    _forceDraw.store(false);
    if (!renderContext) {
        glClearColor(0.0, 0.0, 0.0, 1.0);
        glClear(GL_COLOR_BUFFER_BIT);
        glFlush();
        [_renderLock unlock];
        return;
    }

    GLint framebuffer = 0;
    glGetIntegerv(GL_DRAW_FRAMEBUFFER_BINDING, &framebuffer);
    CGFloat scale = self.contentsScale > 0.0 ? self.contentsScale : 1.0;
    CGSize drawableSize = CGSizeMake(
        llround(self.bounds.size.width * scale),
        llround(self.bounds.size.height * scale)
    );
    if (drawableSize.width <= 1.0 || drawableSize.height <= 1.0) {
        glClearColor(0.0, 0.0, 0.0, 1.0);
        glClear(GL_COLOR_BUFFER_BIT);
        glFlush();
        [_renderLock unlock];
        return;
    }
    glViewport(0, 0, (GLsizei)drawableSize.width, (GLsizei)drawableSize.height);
    mpv_opengl_fbo fbo = {
        (int)framebuffer,
        (int)drawableSize.width,
        (int)drawableSize.height,
        0
    };
    int flipY = 1;
    int depth = (int)_bufferDepth;
    mpv_render_param params[] = {
        { MPV_RENDER_PARAM_OPENGL_FBO, &fbo },
        { MPV_RENDER_PARAM_FLIP_Y, &flipY },
        { MPV_RENDER_PARAM_DEPTH, &depth },
        { MPV_RENDER_PARAM_INVALID, nullptr }
    };
    mpv_render_frame_info frame = {};
    mpv_render_param info = { MPV_RENDER_PARAM_NEXT_FRAME_INFO, &frame };
    mpv_render_context_get_info(renderContext, info);
    int result = mpv_render_context_render(renderContext, params);
    mpv_render_context_report_swap(renderContext);
    glFlush();
    if (result >= 0 && (frame.flags & MPV_RENDER_FRAME_INFO_PRESENT)) {
        _hasRenderedFrame.store(true);
    }
    [_renderLock unlock];
}

- (BOOL)hasRenderedFrame {
    return _hasRenderedFrame.load();
}

- (void)display {
    // AppKit may ask for a display while the engine needs the render worker.
    // Never make its main thread wait for that worker or render on it.
    if ([NSThread isMainThread]) {
        [self requestRenderForced:YES];
        return;
    }
    [_mainThreadPriorityLock beforeLocking];
    [_displayLock lock];
    [_mainThreadPriorityLock afterLocked];
    if ([NSThread isMainThread]) {
        [super display];
    } else {
        [CATransaction begin];
        [super display];
        [CATransaction commit];
    }
    [CATransaction flush];
    [_displayLock unlock];
}

- (void)setMpvRenderContext:(mpv_render_context *)renderContext {
    [_renderLock lock];
    _renderContext = renderContext;
    _forceDraw.store(true);
    [_renderLock unlock];
    [self requestRenderForced:YES];
}

- (void)clearMpvRenderContext {
    [_renderLock lock];
    _renderContext = nullptr;
    _needsFlip.store(false);
    _forceDraw.store(true);
    [_renderLock unlock];
}

- (void)requestRender {
    [self requestRenderForced:NO];
}

- (void)requestRenderForced:(BOOL)force {
    if (force) {
        _forceDraw.store(true);
    }
    _needsFlip.store(true);
    bool expected = false;
    if (!_renderQueued.compare_exchange_strong(expected, true)) {
        return;
    }

    dispatch_async(_renderQueue, ^{
        self->_renderQueued.store(false);
        [self display];
    });
}

- (void)lockAndSetContext {
    if (!_glContext) {
        return;
    }
    CGLLockContext(_glContext);
    CGLSetCurrentContext(_glContext);
}

- (void)unlockContext {
    if (!_glContext) {
        return;
    }
    CGLUnlockContext(_glContext);
}

@end

static void mpvRenderUpdateCallback(void *callbackContext) {
    PlayerMetalView *view = (__bridge PlayerMetalView *)callbackContext;
    [view scheduleRenderUpdate];
}

@implementation PlayerMetalView {
    NuvioPlayerOpenGLLayer *_openGLLayer;
    mpv_render_context *_mpvRenderContext;
    BOOL _hasConfiguredEdr;
    BOOL _edrEnabled;
    BOOL _fullscreenTransitionActive;
    NSString *_edrPrimaries;
    NSString *_lastAppliedEdrLayerKey;
    double _edrMetadataMaxNits;
}

- (instancetype)initWithFrame:(NSRect)frameRect {
    self = [super initWithFrame:frameRect];
    if (!self) {
        return nil;
    }

    self.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
    self.wantsLayer = YES;
    _openGLLayer = [[NuvioPlayerOpenGLLayer alloc] initWithOwner:self];
    _openGLLayer.frame = self.bounds;
    _openGLLayer.contentsGravity = kCAGravityResize;
    self.layer = _openGLLayer;
    [self updateMetalLayerLayout];
    return self;
}

- (BOOL)isOpaque {
    return YES;
}

- (CALayer *)makeBackingLayer {
    return _openGLLayer ?: [[NuvioPlayerOpenGLLayer alloc] initWithOwner:self];
}

- (void)layout {
    [super layout];
    [self updateMetalLayerLayout];
}

- (void)setFrameSize:(NSSize)newSize {
    [super setFrameSize:newSize];
    [self updateMetalLayerLayout];
}

- (void)setBoundsSize:(NSSize)newSize {
    [super setBoundsSize:newSize];
    [self updateMetalLayerLayout];
}

- (void)viewDidMoveToWindow {
    [super viewDidMoveToWindow];
    [self updateMetalLayerLayout];
    setBoolWithSelector(self, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(self.window, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(self.window.contentView, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(_openGLLayer, @"setWantsExtendedDynamicRangeContent:", YES);
}

- (void)viewWillStartLiveResize {
    [super viewWillStartLiveResize];
    _openGLLayer.nuvioLiveResize = YES;
}

- (void)viewDidEndLiveResize {
    [super viewDidEndLiveResize];
    // The bridge clears resize mode on its settle timer, after AppKit has
    // finished the release/fullscreen layout burst.
}

- (void)setFullscreenTransitionActive:(BOOL)active {
    _fullscreenTransitionActive = active;
    BOOL transitionLike = active || self.inLiveResize || self.window.inLiveResize;
    _openGLLayer.nuvioLiveResize = transitionLike;
    if (!transitionLike) {
        [self updateMetalLayerLayout];
        [_openGLLayer requestRenderForced:YES];
    }
}

- (void)updateMetalLayerLayout {
    if (!_openGLLayer) {
        return;
    }

    NSSize boundsSize = self.bounds.size;
    if (boundsSize.width <= 1.0 || boundsSize.height <= 1.0) {
        return;
    }

    CGFloat scale = self.window.backingScaleFactor > 0.0
        ? self.window.backingScaleFactor
        : NSScreen.mainScreen.backingScaleFactor;
    BOOL liveResize = self.inLiveResize || self.window.inLiveResize || _fullscreenTransitionActive;
    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    _openGLLayer.nuvioLiveResize = liveResize;
    _openGLLayer.contentsScale = scale;
    _openGLLayer.frame = self.bounds;
    if (!liveResize) {
        [self refreshMetalLayerEdrState];
        [_openGLLayer requestRenderForced:NO];
    }
    [CATransaction commit];
}

- (void)refreshMetalLayerEdrState {
    if (!_hasConfiguredEdr || !_openGLLayer) {
        return;
    }
    NSString *stateKey = [NSString stringWithFormat:
        @"%@:%@:%0.0f",
        _edrEnabled ? @"hdr" : @"sdr",
        _edrPrimaries ?: @"auto",
        normalizedHdrMetadataMaxNits(_edrMetadataMaxNits)
    ];
    if (_lastAppliedEdrLayerKey && [_lastAppliedEdrLayerKey isEqualToString:stateKey]) {
        return;
    }

    setBoolWithSelector(self, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(self.window, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(self.window.contentView, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(_openGLLayer, @"setWantsExtendedDynamicRangeContent:", YES);

    CGColorSpaceRef colorSpace = _edrEnabled
        ? copyPqColorSpaceForPrimaries(_edrPrimaries)
        : CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    if (colorSpace) {
        setLayerColorSpace(_openGLLayer, colorSpace);
        CGColorSpaceRelease(colorSpace);
    }

    if (_edrEnabled) {
        setLayerEdrMetadata(_openGLLayer, 0.0, normalizedHdrMetadataMaxNits(_edrMetadataMaxNits), 1.0);
    } else {
        clearLayerEdrMetadata(_openGLLayer);
    }
    _lastAppliedEdrLayerKey = [stateKey copy];
    [_openGLLayer requestRender];
}

- (void)configureExtendedDynamicRange:(BOOL)enabled primaries:(NSString *)primaries targetPeakNits:(double)targetPeakNits {
    _hasConfiguredEdr = YES;
    _edrEnabled = enabled;
    _edrPrimaries = [primaries copy];
    _edrMetadataMaxNits = enabled ? normalizedHdrMetadataMaxNits(targetPeakNits) : hdrMetadataMaxNits();
    _lastAppliedEdrLayerKey = nil;

    setBoolWithSelector(self, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(self.window, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(self.window.contentView, @"setWantsExtendedDynamicRangeContent:", YES);
    setBoolWithSelector(_openGLLayer, @"setWantsExtendedDynamicRangeContent:", YES);

    CGColorSpaceRef colorSpace = enabled
        ? copyPqColorSpaceForPrimaries(primaries)
        : CGColorSpaceCreateWithName(kCGColorSpaceSRGB);
    if (colorSpace) {
        setLayerColorSpace(_openGLLayer, colorSpace);
    }
    if (colorSpace) {
        CGColorSpaceRelease(colorSpace);
    }

    if (enabled) {
        setLayerEdrMetadata(_openGLLayer, 0.0, _edrMetadataMaxNits, 1.0);
    } else {
        clearLayerEdrMetadata(_openGLLayer);
    }
    _lastAppliedEdrLayerKey = [[NSString stringWithFormat:
        @"%@:%@:%0.0f",
        enabled ? @"hdr" : @"sdr",
        primaries ?: @"auto",
        _edrMetadataMaxNits
    ] copy];
    [_openGLLayer requestRender];
}

- (BOOL)createMpvRenderContext:(mpv_handle *)mpv error:(NSString **)error {
    if (_mpvRenderContext) {
        return YES;
    }
    if (!_openGLLayer) {
        if (error) {
            *error = @"OpenGL layer unavailable";
        }
        return NO;
    }

    [_openGLLayer lockAndSetContext];
    const char *apiType = MPV_RENDER_API_TYPE_OPENGL;
    mpv_opengl_init_params initParams = {
        mpvOpenGLGetProcAddress,
        nullptr
    };
    mpv_render_param params[] = {
        { MPV_RENDER_PARAM_API_TYPE, (void *)apiType },
        { MPV_RENDER_PARAM_OPENGL_INIT_PARAMS, &initParams },
        { MPV_RENDER_PARAM_INVALID, nullptr }
    };
    int result = mpv_render_context_create(&_mpvRenderContext, mpv, params);
    [_openGLLayer unlockContext];
    if (result < 0) {
        if (error) {
            *error = [NSString stringWithFormat:@"mpv_render_context_create failed: %s", mpv_error_string(result)];
        }
        return NO;
    }

    [_openGLLayer setMpvRenderContext:_mpvRenderContext];
    mpv_render_context_set_update_callback(
        _mpvRenderContext,
        mpvRenderUpdateCallback,
        (__bridge void *)self
    );
    return YES;
}

- (void)destroyMpvRenderContext {
    if (!_mpvRenderContext) {
        return;
    }
    mpv_render_context *renderContext = _mpvRenderContext;
    _mpvRenderContext = nullptr;
    mpv_render_context_set_update_callback(renderContext, nullptr, nullptr);
    [_openGLLayer clearMpvRenderContext];
    [_openGLLayer lockAndSetContext];
    mpv_render_context_free(renderContext);
    [_openGLLayer unlockContext];
}

- (void)scheduleRenderUpdate {
    [_openGLLayer requestRender];
}

- (BOOL)hasRenderedFrame {
    return [_openGLLayer hasRenderedFrame];
}

- (double)edrMax {
    return edrMaxForScreen(self.window.screen ?: NSScreen.mainScreen);
}

- (double)hdrTargetPeakNits {
    return hdrTargetPeakNitsForScreen(self.window.screen ?: NSScreen.mainScreen);
}

- (CGSize)drawableSize {
    if (!_openGLLayer) {
        return CGSizeZero;
    }
    CGFloat scale = _openGLLayer.contentsScale > 0.0 ? _openGLLayer.contentsScale : 1.0;
    return CGSizeMake(
        llround(_openGLLayer.bounds.size.width * scale),
        llround(_openGLLayer.bounds.size.height * scale)
    );
}

@end

@implementation PlayerScriptHandler
- (void)userContentController:(WKUserContentController *)userContentController
      didReceiveScriptMessage:(WKScriptMessage *)message {
    if ([message.body isKindOfClass:[NSDictionary class]]) {
        [self.player handleScriptMessage:(NSDictionary *)message.body];
    }
}
@end

static void setMpvOptionString(mpv_handle *mpv, const char *name, const char *value) {
    mpv_set_option_string(mpv, name, value);
}

static __weak MpvWebPlayer *gRemoteCommandOwner = nil;

@implementation MpvWebPlayer {
    NSView *_hostView;
    PlayerMetalView *_videoView;
    WKWebView *_webView;
    PlayerScriptHandler *_scriptHandler;
    std::atomic<mpv_handle *> _mpv;
    dispatch_queue_t _uiQueue;
    dispatch_source_t _syncTimer;
    BOOL _headlessForTest;
    BOOL _attemptedInitialFocus;
    NSTimer *_resizeSettleTimer;
    NSTimer *_fullscreenTransitionTimer;
    NSTimer *_controlsResizeEndTimer;
    id _playerKeyMonitor;
    id _windowTrackingMonitor;
    __weak NSWindow *_windowTrackingWindow;
    NSInteger _windowTrackingEdge;
    NSPoint _windowTrackingStartMouse;
    NSRect _windowTrackingStartFrame;
    BOOL _allowsRemoteCommands;
    BOOL _remoteCommandsActive;
    id _toggleCommandTarget;
    id _playCommandTarget;
    id _pauseCommandTarget;
    id _nextCommandTarget;
    id _previousCommandTarget;
    id _changePositionCommandTarget;
    BOOL _audioErrorSeen;
    NSString *_lastNowPlayingTitle;
    BOOL _lastNowPlayingPaused;
    double _lastNowPlayingDuration;
    double _lastNowPlayingPosition;
    double _lastNowPlayingSpeed;
    double _lastNowPlayingRate;
    NSTimeInterval _lastNowPlayingPushedAt;
    NSString *_nowPlayingArtworkUrl;
    MPMediaItemArtwork *_nowPlayingArtwork;

    NSString *_trustBundleFile;
    NSString *_playbackNetwork;
    NSString *_playbackSource;
    NSString *_trustWarning;
    NSTextField *_trustBanner;
    BOOL _allowUnverified;
    std::atomic_bool _certificateFailureSeen;
    BOOL _certificatePromptSent;
    NSString *_nowPlayingTitleOverride;
    NSString *_nowPlayingSubtitle;
    BOOL _nowPlayingMetadataDirty;
    JavaVM *_javaVm;
    jobject _eventSink;
    jmethodID _eventMethod;
    jmethodID _logMethod;
    NSString *_lastConfiguredHdrKey;
    NSString *_lastResizeRefreshKey;
    dispatch_queue_t _mpvEventQueue;
    // Drains mpv's event queue (property observations, async replies, log lines).
    dispatch_queue_t _mpvDrainQueue;
    std::atomic_bool _mpvDrainStopped;
    std::atomic_bool _shuttingDown;
    std::mutex _startupSubtitleLock;
    std::atomic_bool _fileLoaded;
    BOOL _startupSubtitlesApplied;
    NSArray<NSDictionary *> *_pendingStartupSubtitles;
    BOOL _disableAutoSubtitleSelection;
    // True once mpv reports current-ao == avfoundation. That AO buffers deeply
    // inside AVSampleBufferAudioRenderer, so softvol changes lag; its own
    // renderer volume (ao-volume) applies instantly.
    std::atomic_bool _aoIsAvfoundation;
    std::atomic<double> _requestedVolumePercent;
    BOOL _didFocusControlsWebView;
    BOOL _isInMiniPlayer;
    BOOL _pendingMiniPlayerResize;
    NSTimeInterval _pendingMiniPlayerResizeUntil;
    std::atomic<double> _activeSyncTimerInterval;
    BOOL _controlsWebReady;
    BOOL _fullscreenTransitionActive;
    NSString *_pendingControlsScript;
    PlayerControlsImages *_controlsImages;
    dispatch_queue_t _controlsPreparationQueue;
    std::mutex _controlsDeliveryLock;
    NSString *_latestControlsJson;
    NSString *_lastSubmittedControlsJson;
    NSString *_preparedControlsScript;
    BOOL _preparedMiniPlayer;
    BOOL _controlsPreparationScheduled;
    BOOL _controlsUiScheduled;
    BOOL _controlsEvaluationInFlight;
    uint64_t _controlsGeneration;
    uint64_t _preparedControlsGeneration;
    uint64_t _pendingControlsGeneration;
    double _initialStartSeconds;
    BOOL _controlsSyncInFlight;
    NSRect _lastAppliedNativeLayoutBounds;
    BOOL _lastAppliedNativeLayoutWasLiveResize;
    NSTimeInterval _lightweightResizeSettleUntil;
    NSSize _lastControlsViewportNudgeSize;
    NSTimeInterval _lastControlsViewportNudgeAt;
    std::atomic<double> _cachedDurationSeconds;
    std::atomic<double> _cachedPositionSeconds;
    std::mutex _cachedPositionLock;
    double _cachedPositionStamp;
    uint64_t _cachedPositionGeneration;
    uint64_t _cachedSeekSerial;
    uint64_t _requestedReplaySeekId;
    uint64_t _completedReplaySeekId;
    uint64_t _cancelledReplaySeekId;
    BOOL _cachedSeekNeedsLanding;
    std::atomic_bool _positionReadFailureForTest;
    std::atomic<uint64_t> _failedPositionPollsForTest;
    std::atomic<uint64_t> _controlsSyncCountForTest;
    std::atomic<uint64_t> _controlsSyncWrongQueueForTest;
    uint64_t _acceptedReplaySeekId;
    uint64_t _startedReplaySeekId;
    uint64_t _restartedReplaySeekId;
    std::atomic<double> _cachedCacheAheadSeconds;
    std::atomic<double> _cachedSpeed;
    std::atomic_bool _cachedPaused;
    std::atomic_bool _cachedLoading;
    std::atomic_bool _cachedEnded;
    NSLock *_propertyCacheLock;
    NSMutableDictionary<NSString *, NSString *> *_propertyCache;
    std::atomic_bool _tracksDirty;
    std::mutex _subtitleStyleMutex;
    BOOL _hasAppliedSubtitleStyle;
    BOOL _appliedSubtitleUseLibass;
    NSString *_appliedSubtitleTextColor;
    NSString *_appliedSubtitleBackgroundColor;
    NSString *_appliedSubtitleOutlineColor;
    double _appliedSubtitleOutlineSize;
    BOOL _appliedSubtitleBold;
    double _appliedSubtitleFontSize;
    int64_t _appliedSubtitleRawPosition;
    int64_t _appliedSubtitlePosition;
    double _appliedSubtitleScale;
    NSString *_appliedSubtitleAssOverride;
    NSString *_appliedSubtitleAssStyleOverride;
    BOOL _appliedSubtitleStripSdh;
}

static char kPlayerUiQueueKey;

- (void)runOnUiSync:(dispatch_block_t)block {
    if (!block) return;
    if ((!_headlessForTest && [NSThread isMainThread])
        || (_headlessForTest && dispatch_get_specific(&kPlayerUiQueueKey) != NULL)) {
        block();
    } else if (_uiQueue) {
        dispatch_sync(_uiQueue, block);
    }
}

- (void)runOnUiAsync:(dispatch_block_t)block {
    // Shutdown sets the flag first, then drains this queue with a synchronous block, then destroys
    // the engine off this queue. A block that checks the flag when it runs therefore either finishes
    // before that drain or does nothing, so no queued work can touch the engine while it is destroyed.
    if (!block || _shuttingDown.load()) return;
    if (!_headlessForTest && [NSThread isMainThread]) {
        block();
    } else if (_uiQueue) {
        dispatch_async(_uiQueue, ^{
            if (self->_shuttingDown.load()) return;
            block();
        });
    }
}

- (instancetype)initWithHostView:(NSView *)hostView
                       sourceUrl:(NSString *)sourceUrl
                    headerLines:(NSArray<NSString *> *)headerLines
                   playWhenReady:(BOOL)playWhenReady
                initialPositionMs:(long long)initialPositionMs
                      controlsUrl:(NSString *)controlsUrl
                   decoderPriority:(int)decoderPriority
                     inMiniPlayer:(BOOL)inMiniPlayer
             allowsRemoteCommands:(BOOL)allowsRemoteCommands
                  headlessForTest:(BOOL)headlessForTest
                          uiQueue:(dispatch_queue_t)uiQueue
                           javaVm:(JavaVM *)javaVm
                        eventSink:(jobject)eventSink
                      eventMethod:(jmethodID)eventMethod
                        logMethod:(jmethodID)logMethod
                           caFile:(NSString *)caFile
                          network:(NSString *)network
                  allowUnverified:(BOOL)allowUnverified
                     trustWarning:(NSString *)trustWarning {
    self = [super init];
    if (!self) {
        return nil;
    }

    @try {
    _propertyCacheLock = [NSLock new];
    _propertyCache = [NSMutableDictionary new];
    _mpv.store(nullptr);
    _tracksDirty.store(true);
    _controlsPreparationQueue = dispatch_queue_create("com.nuvio.player.controls", DISPATCH_QUEUE_SERIAL);
    _headlessForTest = headlessForTest;
    _uiQueue = uiQueue ?: dispatch_get_main_queue();
    _isInMiniPlayer = inMiniPlayer;
    _allowsRemoteCommands = allowsRemoteCommands && !headlessForTest;
    _activeSyncTimerInterval.store(0.0);
    _cachedDurationSeconds.store(0.0);
    _cachedPositionSeconds.store(initialPositionMs > 0 ? (double)initialPositionMs / 1000.0 : 0.0);
    _cachedPositionStamp = CACurrentMediaTime();
    _cachedCacheAheadSeconds.store(0.0);
    _cachedSpeed.store(1.0);
    _cachedPaused.store(!playWhenReady);
    _cachedLoading.store(true);
    _cachedEnded.store(false);
    _cachedSeekNeedsLanding = NO;
    _positionReadFailureForTest.store(false);
    _failedPositionPollsForTest.store(0);
    _controlsSyncCountForTest.store(0);
    _controlsSyncWrongQueueForTest.store(0);
    _mpvEventQueue = dispatch_queue_create("com.nuvio.desktop.mpv-events", DISPATCH_QUEUE_SERIAL);
    _mpvDrainQueue = dispatch_queue_create("com.nuvio.desktop.mpv-drain", DISPATCH_QUEUE_SERIAL);
    _mpvDrainStopped.store(false);
    _certificateFailureSeen.store(false);
    _shuttingDown.store(false);
    _fileLoaded = NO;
    _startupSubtitlesApplied = NO;
    _pendingStartupSubtitles = nil;
    _disableAutoSubtitleSelection = NO;
    _aoIsAvfoundation.store(false);
    _requestedVolumePercent.store(100.0);
    _javaVm = javaVm;
    _eventSink = eventSink;
    _eventMethod = eventMethod;
    _logMethod = logMethod;
    _trustBundleFile = caFile;
    _playbackNetwork = network;
    _playbackSource = sourceUrl;
    _trustWarning = trustWarning;
    _allowUnverified = allowUnverified && network.length > 0 && [network isEqualToString:NuvioPlaybackNetwork()];
    [[NSNotificationCenter defaultCenter] addObserver:self selector:@selector(playbackNetworkChanged:) name:@"NuvioPlaybackNetworkChanged" object:nil];

    if (!_headlessForTest) {
        _hostView = hostView;
        _hostView.wantsLayer = YES;
        _hostView.layer.backgroundColor = NSColor.blackColor.CGColor;
        [_hostView setPostsFrameChangedNotifications:YES];
        [_hostView setPostsBoundsChangedNotifications:YES];

        _videoView = [[PlayerMetalView alloc] initWithFrame:_hostView.bounds];
        [_hostView addSubview:_videoView];

        _scriptHandler = [PlayerScriptHandler new];
        _scriptHandler.player = self;
        WKUserContentController *contentController = [WKUserContentController new];
        [contentController addScriptMessageHandler:_scriptHandler name:@"player"];

        WKWebViewConfiguration *configuration = [WKWebViewConfiguration new];
        configuration.preferences.tabFocusesLinks = YES;
        configuration.userContentController = contentController;
        _controlsImages = [PlayerControlsImages new];
        _controlsImages.player = self;
        [configuration setURLSchemeHandler:_controlsImages forURLScheme:@"nuvio-image"];
        _webView = [[PlayerControlsWebView alloc] initWithFrame:_hostView.bounds configuration:configuration];
        _webView.autoresizingMask = NSViewWidthSizable | NSViewHeightSizable;
        _webView.wantsLayer = YES;
        [_webView setValue:@NO forKey:@"drawsBackground"];
        [_hostView addSubview:_webView positioned:NSWindowAbove relativeTo:_videoView];
        NSURL *controlsURL = [NSURL URLWithString:controlsUrl ?: @""];
        if (!controlsURL) {
            @throw [NSException exceptionWithName:@"PlayerBridgeError"
                                           reason:@"Invalid native player controls URL."
                                         userInfo:nil];
        }
        if (controlsURL.isFileURL) {
            [_webView loadFileURL:controlsURL allowingReadAccessToURL:[controlsURL URLByDeletingLastPathComponent]];
        } else {
            [_webView loadRequest:[NSURLRequest requestWithURL:controlsURL]];
        }
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(hostViewFrameDidChange:)
                                                     name:NSViewFrameDidChangeNotification
                                                   object:_hostView];
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(hostViewBoundsDidChange:)
                                                     name:NSViewBoundsDidChangeNotification
                                                   object:_hostView];
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(windowWillEnterFullScreen:)
                                                     name:NSWindowWillEnterFullScreenNotification
                                                   object:nil];
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(windowDidEnterFullScreen:)
                                                     name:NSWindowDidEnterFullScreenNotification
                                                   object:nil];
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(windowWillExitFullScreen:)
                                                     name:NSWindowWillExitFullScreenNotification
                                                   object:nil];
        [[NSNotificationCenter defaultCenter] addObserver:self
                                                 selector:@selector(windowDidExitFullScreen:)
                                                     name:NSWindowDidExitFullScreenNotification
                                                   object:nil];
        __weak MpvWebPlayer *weakSelf = self;
        NSEventMask playerKeys = NSEventMaskSystemDefined | NSEventMaskKeyDown;
        _playerKeyMonitor = [NSEvent addLocalMonitorForEventsMatchingMask:playerKeys
                                                                  handler:^NSEvent *(NSEvent *event) {
            MpvWebPlayer *strongSelf = weakSelf;
            if (!strongSelf) {
                return event;
            }
            return [strongSelf handlePlayerKeyEvent:event];
        }];
        if (_allowsRemoteCommands) {
            [self activateRemoteCommands];
        }
        [self layoutNativeSubviews];
    }

    if (!_isInMiniPlayer) {
        _attemptedInitialFocus = YES;
        if (!_headlessForTest) {
            dispatch_async(dispatch_get_main_queue(), ^{
                if (!self->_shuttingDown.load()) [self focusControlsWebViewIfNeeded];
            });
        }
    }

    return self;
    } @catch (NSException *exception) {
        // The JNI caller still owns this reference until initialization returns successfully.
        _eventSink = nullptr;
        [self shutdown];
        @throw;
    }
}

- (void)focusControlsWebViewIfNeeded {
    if (_isInMiniPlayer || _didFocusControlsWebView || !_webView || !_webView.window) {
        return;
    }
    [self requestFocus];
}

- (void)requestFocus {
    if (_isInMiniPlayer || !_webView || !_webView.window) {
        return;
    }
    _didFocusControlsWebView = YES;
    [_webView.window makeFirstResponder:_webView];
}

- (void)beginWindowDrag {
    // AppKit requires the original mouse event for performWindowDragWithEvent:;
    // the native view remains movable through the window manager on macOS.
}

- (void)reparentSurfaceToHostView:(NSView *)newHostView {
    if (!newHostView || !newHostView.window) return;
    [self endWindowTracking];
    NSView *oldHostView = _hostView;
    [[NSNotificationCenter defaultCenter] removeObserver:self
                                                      name:NSViewFrameDidChangeNotification
                                                    object:oldHostView];
    [[NSNotificationCenter defaultCenter] removeObserver:self
                                                      name:NSViewBoundsDidChangeNotification
                                                    object:oldHostView];
    [_videoView removeFromSuperview];
    [_webView removeFromSuperview];
    _hostView = newHostView;
    _hostView.wantsLayer = YES;
    _hostView.layer.backgroundColor = NSColor.blackColor.CGColor;
    [_hostView setPostsFrameChangedNotifications:YES];
    [_hostView setPostsBoundsChangedNotifications:YES];
    [_hostView addSubview:_videoView];
    [_hostView addSubview:_webView positioned:NSWindowAbove relativeTo:_videoView];
    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(hostViewFrameDidChange:)
                                                 name:NSViewFrameDidChangeNotification
                                               object:_hostView];
    [[NSNotificationCenter defaultCenter] addObserver:self
                                             selector:@selector(hostViewBoundsDidChange:)
                                                 name:NSViewBoundsDidChangeNotification
                                               object:_hostView];
    _didFocusControlsWebView = NO;
    // A reparent is a discrete move, not an animated resize. Without this reset the
    // size difference reads as a layout jump and holds the layer in resize mode for
    // the 1.25 s transition plus settle delay; while paused, nothing draws until then.
    _lastAppliedNativeLayoutBounds = NSZeroRect;
    _lastAppliedNativeLayoutWasLiveResize = NO;
    _lightweightResizeSettleUntil = 0.0;
    if (!_fullscreenTransitionActive) {
        [_videoView setFullscreenTransitionActive:NO];
    }
    [self layoutNativeSubviews];
    [_videoView updateMetalLayerLayout];
    [_videoView scheduleRenderUpdate];
    [self requestFocus];
}

- (void)layoutControlsWebViewToBounds:(NSRect)bounds immediate:(BOOL)immediate {
    if (!_webView) {
        return;
    }

    if (!NSEqualRects(_webView.frame, bounds)) {
        _webView.frame = bounds;
    }
    if (!immediate) {
        return;
    }

    [_webView setNeedsLayout:YES];
    [_webView layoutSubtreeIfNeeded];
    [_webView setNeedsDisplay:YES];

    NSTimeInterval now = NSDate.timeIntervalSinceReferenceDate;
    BOOL sizeChanged = !NSEqualSizes(_lastControlsViewportNudgeSize, bounds.size);
    if (!_controlsWebReady || !sizeChanged || now - _lastControlsViewportNudgeAt < 0.05) {
        return;
    }

    _lastControlsViewportNudgeSize = bounds.size;
    _lastControlsViewportNudgeAt = now;
    NSString *script = @"window.nuvioNativeViewportChanged ? window.nuvioNativeViewportChanged() : window.dispatchEvent(new Event('resize'));";
    [_webView evaluateJavaScript:script completionHandler:nil];
    [self scheduleControlsResizeEnded];
}

// The controls page hides PiP chrome between viewport-changed and resize-ended.
// Windows reports the end of its modal size loop; AppKit has no equivalent for
// programmatic and reparent-driven size changes, so close the pair once layout is quiet.
- (void)scheduleControlsResizeEnded {
    [_controlsResizeEndTimer invalidate];
    _controlsResizeEndTimer = [NSTimer scheduledTimerWithTimeInterval:0.25
                                                               target:self
                                                             selector:@selector(handleControlsResizeEndTimer:)
                                                             userInfo:nil
                                                              repeats:NO];
}

- (void)handleControlsResizeEndTimer:(NSTimer *)timer {
    _controlsResizeEndTimer = nil;
    if (!_webView) {
        return;
    }
    if (_windowTrackingMonitor && ([NSEvent pressedMouseButtons] & 1) == 0) {
        // Deactivation can swallow the mouse-up the monitor waits for.
        [self endWindowTracking];
    }
    if (_windowTrackingMonitor || [self isNativeLiveResize] || _fullscreenTransitionActive) {
        [self scheduleControlsResizeEnded];
        return;
    }
    NSString *script = @"window.nuvioNativeResizeEnded ? window.nuvioNativeResizeEnded() : document.getElementById('playerRoot')?.classList.remove('native-resizing');";
    [_webView evaluateJavaScript:script completionHandler:nil];
}

// The PiP window is a borderless AWT window, which AppKit neither moves nor resizes.
// The controls page detects the gesture and asks for it here while the button is
// still down; follow the mouse with a monitor so WebKit still sees the mouse-up.
- (void)beginWindowTrackingWithEdge:(NSInteger)edge {
    NSWindow *window = _hostView.window;
    if (!window || ([NSEvent pressedMouseButtons] & 1) == 0) {
        if (edge != 0) {
            [self scheduleControlsResizeEnded];
        }
        return;
    }
    [self endWindowTracking];
    _windowTrackingWindow = window;
    _windowTrackingEdge = edge;
    _windowTrackingStartMouse = [NSEvent mouseLocation];
    _windowTrackingStartFrame = window.frame;
    __weak MpvWebPlayer *weakSelf = self;
    __weak NSWindow *weakWindow = window;
    _windowTrackingMonitor = [NSEvent addLocalMonitorForEventsMatchingMask:NSEventMaskLeftMouseDragged | NSEventMaskLeftMouseUp
                                                                   handler:^NSEvent *(NSEvent *event) {
        MpvWebPlayer *player = weakSelf;
        if (!player) {
            return event;
        }
        if (event.window != weakWindow || event.type == NSEventTypeLeftMouseUp) {
            [player endWindowTracking];
        } else {
            [player trackWindowToMouse:[NSEvent mouseLocation]];
        }
        return event;
    }];
    if (edge != 0) {
        // Arm the lost-mouse-up check now; live layout does not schedule it.
        [self scheduleControlsResizeEnded];
    }
}

- (void)trackWindowToMouse:(NSPoint)mouse {
    NSWindow *window = _windowTrackingWindow;
    // Leaving PiP mid-gesture reparents the player; never apply PiP geometry elsewhere.
    if (!window || window != _hostView.window) {
        [self endWindowTracking];
        return;
    }
    CGFloat dx = mouse.x - _windowTrackingStartMouse.x;
    CGFloat dy = mouse.y - _windowTrackingStartMouse.y;
    NSRect start = _windowTrackingStartFrame;
    if (_windowTrackingEdge == 0) {
        [window setFrameOrigin:NSMakePoint(start.origin.x + dx, start.origin.y + dy)];
        return;
    }

    // Edge codes match Win32 hit tests: 10 left, 11 right, 12 top, 13 top-left,
    // 14 top-right, 15 bottom, 16 bottom-left, 17 bottom-right.
    NSInteger edge = _windowTrackingEdge;
    BOOL left = edge == 10 || edge == 13 || edge == 16;
    BOOL right = edge == 11 || edge == 14 || edge == 17;
    BOOL top = edge == 12 || edge == 13 || edge == 14;
    BOOL bottom = edge == 15 || edge == 16 || edge == 17;

    NSSize aspect = window.contentAspectRatio;
    float ratio = aspect.width > 0.0 && aspect.height > 0.0
        ? (float)(aspect.width / aspect.height)
        : (float)(start.size.width / MAX(start.size.height, 1.0));
    CGFloat widthDelta = left ? -dx : (right ? dx : 0.0);
    CGFloat heightDelta = top ? dy : (bottom ? -dy : 0.0);
    CGFloat width;
    if ((left || right) && (top || bottom)) {
        // Project the drag onto the aspect diagonal. Picking whichever axis moved
        // further flips between two sizes on diagonal drags, which reads as jitter.
        // Project the displacement, not the start size, whose height was truncated.
        CGFloat r = (CGFloat)ratio;
        width = start.size.width + (widthDelta * r * r + heightDelta * r) / (r * r + 1.0);
    } else if (left || right) {
        width = start.size.width + widthDelta;
    } else {
        width = (start.size.height + heightDelta) * ratio;
    }

    // Keep the edges opposite the drag fixed and stop the moving edges at the visible frame.
    NSRect visible = (window.screen ?: NSScreen.mainScreen).visibleFrame;
    if (visible.size.width > 0.0 && visible.size.height > 0.0) {
        CGFloat widthLimit = left ? NSMaxX(start) - NSMinX(visible) : NSMaxX(visible) - NSMinX(start);
        CGFloat heightLimit = top ? NSMaxY(visible) - NSMinY(start) : NSMaxY(start) - NSMinY(visible);
        CGFloat maxWidth = MIN(widthLimit, heightLimit * ratio);
        width = MIN(width, MAX(maxWidth, start.size.width));
    }
    NSSize minSize = window.minSize;
    width = floor(MAX(width, MAX(minSize.width, minSize.height * ratio)));
    // Match the PiP window's default bounds, (width / aspectRatio).toInt() in float.
    CGFloat height = MAX((CGFloat)(int)((float)width / ratio), minSize.height);

    CGFloat x = left ? NSMaxX(start) - width : NSMinX(start);
    CGFloat y = top ? NSMinY(start) : NSMaxY(start) - height;
    [window setFrame:NSMakeRect(x, y, width, height) display:YES];
}

- (void)endWindowTracking {
    if (!_windowTrackingMonitor) {
        return;
    }
    [NSEvent removeMonitor:_windowTrackingMonitor];
    _windowTrackingMonitor = nil;
    _windowTrackingWindow = nil;
    if (_windowTrackingEdge != 0) {
        _windowTrackingEdge = 0;
        // Leave resize mode through the same settle path as an AppKit live resize.
        [self layoutNativeSubviews];
        [self scheduleControlsResizeEnded];
    }
}

// AppKit only reports live resize for its own resize loop. Treat the PiP resize
// tracked above the same way so each step skips the full WebKit and synchronous
// GL layout, which cannot keep up with mouse-drag frame changes.
- (BOOL)isNativeLiveResize {
    return _hostView.inLiveResize
        || _hostView.window.inLiveResize
        || (_windowTrackingMonitor && _windowTrackingEdge != 0);
}

- (void)layoutNativeSubviews {
    if (!_hostView) {
        return;
    }
    NSRect bounds = _hostView.bounds;
    if (bounds.size.width <= 0.0 || bounds.size.height <= 0.0) {
        return;
    }

    NSTimeInterval now = NSDate.timeIntervalSinceReferenceDate;
    BOOL nativeLiveResize = [self isNativeLiveResize];
    BOOL completingMiniPlayerResize = NO;
    if (_pendingMiniPlayerResize) {
        if (nativeLiveResize || now > _pendingMiniPlayerResizeUntil) {
            _pendingMiniPlayerResize = NO;
            _pendingMiniPlayerResizeUntil = 0.0;
        } else if (!NSEqualSizes(bounds.size, _lastAppliedNativeLayoutBounds.size)) {
            _pendingMiniPlayerResize = NO;
            _pendingMiniPlayerResizeUntil = 0.0;
            _lastAppliedNativeLayoutBounds = NSZeroRect;
            _lastAppliedNativeLayoutWasLiveResize = NO;
            _lightweightResizeSettleUntil = 0.0;
            if (!_fullscreenTransitionActive) {
                [_videoView setFullscreenTransitionActive:NO];
            }
            completingMiniPlayerResize = YES;
        }
    }
    BOOL wasResizeLikeLayout = _lastAppliedNativeLayoutWasLiveResize
        || _fullscreenTransitionActive
        || (_lightweightResizeSettleUntil > now);
    BOOL hasPreviousBounds = _lastAppliedNativeLayoutBounds.size.width > 1.0
        && _lastAppliedNativeLayoutBounds.size.height > 1.0;
    if (!_fullscreenTransitionActive && !nativeLiveResize && hasPreviousBounds && !NSEqualRects(bounds, _lastAppliedNativeLayoutBounds)) {
        double previousArea = _lastAppliedNativeLayoutBounds.size.width * _lastAppliedNativeLayoutBounds.size.height;
        double currentArea = bounds.size.width * bounds.size.height;
        double areaRatio = previousArea > 1.0 ? currentArea / previousArea : 1.0;
        CGFloat widthDelta = fabs(bounds.size.width - _lastAppliedNativeLayoutBounds.size.width);
        CGFloat heightDelta = fabs(bounds.size.height - _lastAppliedNativeLayoutBounds.size.height);
        if (areaRatio > 1.75 || areaRatio < 0.60 || widthDelta > 480.0 || heightDelta > 320.0) {
            [self activateFullscreenTransitionWithReason:@"layout-jump"];
        }
    }

    BOOL liveResize = nativeLiveResize || _fullscreenTransitionActive;
    BOOL settlingFromResize = !liveResize && wasResizeLikeLayout;
    if (liveResize
        && _lastAppliedNativeLayoutWasLiveResize
        && NSEqualRects(bounds, _lastAppliedNativeLayoutBounds)) {
        return;
    }
    if (liveResize || settlingFromResize) {
        _lightweightResizeSettleUntil = now + 0.45;
    }
    _lastAppliedNativeLayoutBounds = bounds;
    _lastAppliedNativeLayoutWasLiveResize = liveResize;

    [CATransaction begin];
    [CATransaction setDisableActions:YES];
    if (_videoView) {
        if (liveResize || settlingFromResize) {
            [_videoView setFullscreenTransitionActive:YES];
        }
        if (!NSEqualRects(_videoView.frame, bounds)) {
            _videoView.frame = bounds;
        }
        if (!liveResize && !settlingFromResize) {
            [_videoView setNeedsLayout:YES];
            [_videoView layoutSubtreeIfNeeded];
            [_videoView updateMetalLayerLayout];
        }
    }
    if (_webView) {
        BOOL immediateControlsLayout = _fullscreenTransitionActive || settlingFromResize || (!liveResize && !settlingFromResize);
        [self layoutControlsWebViewToBounds:bounds immediate:immediateControlsLayout];
    }
    [CATransaction commit];

    if (completingMiniPlayerResize) {
        [_videoView scheduleRenderUpdate];
        if (!_isInMiniPlayer) {
            [self focusControlsWebViewIfNeeded];
        }
    }

    if (liveResize || settlingFromResize) {
        // The resize-mode layer only draws when asked. A paused player gets no
        // mpv frame callbacks, so redraw the current frame at the new size here.
        [_videoView scheduleRenderUpdate];
        if (_mpv) {
            [self schedulePostResizeRefreshWithReason:liveResize ? @"live-layout" : @"settle-layout"];
        }
        return;
    }

    CGSize currentDrawableSize = _videoView ? [_videoView drawableSize] : CGSizeZero;
    NSString *resizeKey = [NSString stringWithFormat:
        @"%@:%@:%@:%@",
        diagnosticRect(bounds),
        _videoView ? diagnosticRect(_videoView.frame) : @"none",
        _webView ? diagnosticRect(_webView.frame) : @"none",
        diagnosticSize(currentDrawableSize)
    ];
    if (!_lastResizeRefreshKey || ![_lastResizeRefreshKey isEqualToString:resizeKey]) {
        _lastResizeRefreshKey = resizeKey;
        if (_mpv) {
            [self schedulePostResizeRefreshWithReason:@"layout"];
        }
    }
}

- (void)hostViewFrameDidChange:(NSNotification *)notification {
    [self layoutNativeSubviews];
}

- (void)hostViewBoundsDidChange:(NSNotification *)notification {
    [self layoutNativeSubviews];
}

- (BOOL)notificationBelongsToHostWindow:(NSNotification *)notification {
    NSWindow *window = [notification.object isKindOfClass:[NSWindow class]] ? (NSWindow *)notification.object : nil;
    return window && _hostView.window && window == _hostView.window;
}

- (void)windowWillEnterFullScreen:(NSNotification *)notification {
    if (![self notificationBelongsToHostWindow:notification]) {
        return;
    }
    [self beginFullscreenTransitionWithReason:@"will-enter-fullscreen"];
}

- (void)windowDidEnterFullScreen:(NSNotification *)notification {
    if (![self notificationBelongsToHostWindow:notification]) {
        return;
    }
    [self finishFullscreenTransitionWithReason:@"did-enter-fullscreen"];
}

- (void)windowWillExitFullScreen:(NSNotification *)notification {
    if (![self notificationBelongsToHostWindow:notification]) {
        return;
    }
    [self beginFullscreenTransitionWithReason:@"will-exit-fullscreen"];
}

- (void)windowDidExitFullScreen:(NSNotification *)notification {
    if (![self notificationBelongsToHostWindow:notification]) {
        return;
    }
    [self finishFullscreenTransitionWithReason:@"did-exit-fullscreen"];
}

- (void)activateFullscreenTransitionWithReason:(NSString *)reason {
    _fullscreenTransitionActive = YES;
    [_fullscreenTransitionTimer invalidate];
    [_videoView setFullscreenTransitionActive:YES];
    _fullscreenTransitionTimer = [NSTimer scheduledTimerWithTimeInterval:1.25
                                                                  target:self
                                                                selector:@selector(handleFullscreenTransitionTimer:)
                                                                userInfo:reason ?: @"unknown"
                                                                 repeats:NO];
}

- (void)beginFullscreenTransitionWithReason:(NSString *)reason {
    [self activateFullscreenTransitionWithReason:reason];
    [self layoutNativeSubviews];
}

- (void)finishFullscreenTransitionWithReason:(NSString *)reason {
    if (!_fullscreenTransitionActive && !_fullscreenTransitionTimer) {
        return;
    }
    [_fullscreenTransitionTimer invalidate];
    _fullscreenTransitionTimer = nil;
    _fullscreenTransitionActive = NO;
    [self layoutNativeSubviews];
    [_resizeSettleTimer invalidate];
    _resizeSettleTimer = nil;
    if (_mpv) {
        NSString *refreshReason = [NSString stringWithFormat:@"fullscreen/%@", reason ?: @"unknown"];
        [self schedulePostResizeRefreshWithReason:refreshReason];
    }
}

- (void)handleFullscreenTransitionTimer:(NSTimer *)timer {
    [self finishFullscreenTransitionWithReason:[NSString stringWithFormat:@"timer/%@", timer.userInfo ?: @"unknown"]];
}

- (void)schedulePostResizeRefreshWithReason:(NSString *)reason {
    if (!_mpv || !_videoView) {
        return;
    }
    [_resizeSettleTimer invalidate];
    _resizeSettleTimer = [NSTimer scheduledTimerWithTimeInterval:0.35
                                                          target:self
                                                        selector:@selector(handleResizeSettleTimer:)
                                                        userInfo:reason ?: @"unknown"
                                                         repeats:NO];
}

- (void)handleResizeSettleTimer:(NSTimer *)timer {
    _resizeSettleTimer = nil;
    if (!_mpv || !_videoView) {
        return;
    }
    if ([self isNativeLiveResize] || _fullscreenTransitionActive) {
        [self schedulePostResizeRefreshWithReason:timer.userInfo ?: @"unknown"];
        return;
    }
    _lightweightResizeSettleUntil = 0.0;
    [self layoutControlsWebViewToBounds:_hostView.bounds immediate:YES];
    [_videoView setFullscreenTransitionActive:NO];
    [_videoView updateMetalLayerLayout];
    NSString *reason = [NSString stringWithFormat:@"resize-settled/%@", timer.userInfo ?: @"unknown"];
    [self configureHdrForCurrentScreenWithReason:reason force:NO];
}

- (int)initializeCore:(mpv_handle *)core {
    return mpv_initialize(core);
}

- (void)startMpvWithSource:(NSString *)sourceUrl
               headerLines:(NSArray<NSString *> *)headerLines
               lavfOptions:(NSString *)lavfOptions
              playWhenReady:(BOOL)playWhenReady
           initialPositionMs:(long long)initialPositionMs
     initialProgressFraction:(float)initialProgressFraction
            decoderPriority:(int)decoderPriority {
    // libmpv requires LC_NUMERIC=C: non-"C" locales that use comma decimals
    // make mpv_create fail. The JVM formats numbers through java.util.Locale,
    // so this C-level change does not affect Java number formatting.
    if (!ensurePlayerNumericLocale()) {
        @throw [NSException exceptionWithName:@"PlayerBridgeError"
                                       reason:@"setlocale(LC_NUMERIC, \"C\") failed"
                                     userInfo:nil];
    }
    mpv_handle *mpv = mpv_create();
    if (!mpv) {
        @throw [NSException exceptionWithName:@"PlayerBridgeError"
                                       reason:@"mpv_create failed"
                                     userInfo:nil];
    }
    @try {
    _initialStartSeconds = initialPositionMs > 0 ? (double)initialPositionMs / 1000.0 : 0.0;

    if (!NuvioSecureMpv(mpv, _trustBundleFile.fileSystemRepresentation, _allowUnverified)) {
        @throw [NSException exceptionWithName:@"PlayerBridgeError" reason:@"PLAYBACK_TRUST_SETUP" userInfo:nil];
    }
    // Info level carries the load-error details reported to the app; certificate failures are warnings.
    mpv_request_log_messages(mpv, "info");
    if (_allowUnverified) [self runOnUiAsync:^{ [self showTrustBanner]; }];
    setMpvOptionString(mpv, "config", "no");
    setMpvOptionString(mpv, "osc", "no");
    setMpvOptionString(mpv, "input-default-bindings", "no");
    setMpvOptionString(mpv, "input-vo-keyboard", "no");
    setMpvOptionString(mpv, "keep-open", "yes");
    setMpvOptionString(mpv, "sub-ass-override", "no");
    setMpvOptionString(mpv, "volume-max", "200");
    if (_headlessForTest) {
        setMpvOptionString(mpv, "vo", "null");
        setMpvOptionString(mpv, "ao", "null");
    } else {
        setMpvOptionString(mpv, "vo", "libmpv");
        setMpvOptionString(mpv, "ao", "avfoundation,coreaudio,");
    }
    setMpvOptionString(mpv, "audio-channels", "auto");
    // An audio track that fails to initialise leaves the video playing instead of ending the file.
    setMpvOptionString(mpv, "stop-playback-on-init-failure", "no");
    setMpvOptionString(mpv, "hwdec", "auto");
    setMpvOptionString(mpv, "gpu-hwdec-interop", "auto");
    if (decoderPriority == 0) {
        setMpvOptionString(mpv, "vd-lavc-software-fallback", "no");
    } else if (decoderPriority == 2) {
        setMpvOptionString(mpv, "hwdec", "no");
        setMpvOptionString(mpv, "vd-lavc-software-fallback", "yes");
    } else {
        setMpvOptionString(mpv, "vd-lavc-software-fallback", "yes");
    }
    setMpvOptionString(mpv, "vd-lavc-threads", "0");
    setMpvOptionString(mpv, "target-colorspace-hint", "yes");
    setMpvOptionString(mpv, "target-colorspace-hint-mode", "source");
    setMpvOptionString(mpv, "target-colorspace-hint-strict", "no");
    setMpvOptionString(mpv, "tone-mapping", "auto");
    setMpvOptionString(mpv, "hdr-compute-peak", "no");
    setMpvOptionString(mpv, "dither-depth", "auto");
    setMpvOptionString(mpv, "demuxer-max-bytes", "150MiB");
    setMpvOptionString(
        mpv,
        "stream-lavf-o",
        "reconnect=1,reconnect_on_network_error=1,reconnect_on_http_error=%23%408,429,500,502,503,504,reconnect_delay_max=15"
    );

    if (headerLines.count > 0) {
        NSMutableArray *escaped = [NSMutableArray arrayWithCapacity:headerLines.count];
        for (NSString *line in headerLines) {
            if (!NuvioValidHeader(line)) {
                @throw [NSException exceptionWithName:@"PlayerBridgeError" reason:@"Invalid playback header" userInfo:nil];
            }
            NSString *esc = [[line stringByReplacingOccurrencesOfString:@"\\" withString:@"\\\\"]
                             stringByReplacingOccurrencesOfString:@"," withString:@"\\,"];
            [escaped addObject:esc];
        }
        NSString *headers = [escaped componentsJoinedByString:@","];
        setMpvOptionString(mpv, "http-header-fields", headers.UTF8String);
    }
    // ClearKey keys for FFmpeg's DASH/MP4/HLS demuxers (see clearKeyLavfOptions). Never logged.
    if (lavfOptions.length > 0) {
        setMpvOptionString(mpv, "demuxer-lavf-o", lavfOptions.UTF8String);
    }

    int initResult = [self initializeCore:mpv];
    if (initResult < 0) {
        NSString *reason = [NSString stringWithFormat:@"mpv_initialize failed: %s", mpv_error_string(initResult)];
        @throw [NSException exceptionWithName:@"PlayerBridgeError" reason:reason userInfo:nil];
    }

    if (!_headlessForTest) {
        NSString *renderError = nil;
        if (![_videoView createMpvRenderContext:mpv error:&renderError]) {
            NSString *reason = renderError ?: @"mpv render context failed";
            @throw [NSException exceptionWithName:@"PlayerBridgeError" reason:reason userInfo:nil];
        }
    }

    _mpv.store(mpv);
    [self startMpvEventDrain];

    _audioErrorSeen = NO;
    std::vector<const char *> command = {"loadfile", sourceUrl.UTF8String};
    std::string loadOptions;
    if (initialPositionMs > 0 || initialProgressFraction > 0) {
        char startBuffer[64];
        if (initialPositionMs > 0) {
            snprintf(startBuffer, sizeof(startBuffer), "start=%.3f", (double)initialPositionMs / 1000.0);
        } else {
            snprintf(startBuffer, sizeof(startBuffer), "start=%.4f%%", initialProgressFraction * 100.0);
        }
        loadOptions = startBuffer;
        command.push_back("replace");
        command.push_back("-1");
        command.push_back(loadOptions.c_str());
    }
    command.push_back(NULL);
    int pause = playWhenReady ? 0 : 1;
    mpv_set_property_async(mpv, 0, "pause", MPV_FORMAT_FLAG, &pause);
    int commandResult = mpv_command_async(mpv, 0, command.data());
    if (commandResult < 0) {
        NSString *reason = [NSString stringWithFormat:@"mpv loadfile failed: %s", mpv_error_string(commandResult)];
        @throw [NSException exceptionWithName:@"PlayerBridgeError" reason:reason userInfo:nil];
    }
    } @catch (NSException *exception) {
        if (_mpv.load() != mpv) {
            [_videoView destroyMpvRenderContext];
            mpv_terminate_destroy(mpv);
        }
        @throw;
    }

}

// The factory calls this on its create worker, after the native views are attached.
- (void)startPlaybackWithSource:(NSString *)sourceUrl headerLines:(NSArray<NSString *> *)headers
                   lavfOptions:(NSString *)lavfOptions
                 playWhenReady:(BOOL)play initialPositionMs:(long long)position
       initialProgressFraction:(float)fraction decoderPriority:(int)decoder {
    @try {
        [self startMpvWithSource:sourceUrl headerLines:headers lavfOptions:lavfOptions playWhenReady:play
              initialPositionMs:position initialProgressFraction:fraction decoderPriority:decoder];
        [self runOnUiSync:^{
            [self updatePeriodicTimers];
            [self syncControls];
        }];
    } @catch (NSException *exception) {
        // The factory still owns the callback reference until it returns a handle.
        [self abandonEventSinkForFailedCreate];
        [self shutdown];
        @throw;
    }
}

- (NSTimeInterval)desiredSyncTimerInterval {
    if (!_mpv || (!_webView && !_headlessForTest)) {
        return 0.0;
    }
    if (_isInMiniPlayer) {
        return (_cachedPaused.load() && !_cachedLoading.load()) ? 0.0 : 2.0;
    }
    return 0.5;
}

- (void)cancelSyncTimer {
    if (_syncTimer) {
        dispatch_source_cancel(_syncTimer);
        _syncTimer = nil;
    }
}

- (void)updatePeriodicTimers {
    NSTimeInterval desired = [self desiredSyncTimerInterval];
    if (fabs(desired - _activeSyncTimerInterval.load()) < 0.01) {
        return;
    }
    [self cancelSyncTimer];
    _activeSyncTimerInterval.store(desired);
    if (desired > 0.0 && _uiQueue) {
        uint64_t intervalNs = (uint64_t)llround(desired * (double)NSEC_PER_SEC);
        dispatch_source_t timer = dispatch_source_create(DISPATCH_SOURCE_TYPE_TIMER, 0, 0, _uiQueue);
        if (timer) {
            __weak MpvWebPlayer *weakSelf = self;
            dispatch_source_set_timer(
                timer,
                dispatch_time(DISPATCH_TIME_NOW, (int64_t)intervalNs),
                intervalNs,
                intervalNs / 10
            );
            dispatch_source_set_event_handler(timer, ^{
                MpvWebPlayer *strongSelf = weakSelf;
                [strongSelf syncControls];
            });
            _syncTimer = timer;
            dispatch_resume(timer);
        }
    }
}

- (void)syncControls {
    if (_headlessForTest) {
        _controlsSyncCountForTest.fetch_add(1);
        if (dispatch_get_specific(&kPlayerUiQueueKey) == NULL) _controlsSyncWrongQueueForTest.fetch_add(1);
    }
    if (_shuttingDown.load() || (!_webView && !_headlessForTest) || !_mpv) {
        return;
    }
    if (!_isInMiniPlayer && !_headlessForTest) {
        [self layoutNativeSubviews];
        [self focusControlsWebViewIfNeeded];
    }
    if (_controlsSyncInFlight || !_mpvEventQueue) {
        return;
    }
    _controlsSyncInFlight = YES;

    BOOL miniMode = _isInMiniPlayer;
    BOOL needMediaTitle = !miniMode || (_remoteCommandsActive && _nowPlayingTitleOverride.length == 0);
    mpv_handle *mpv = _mpv;
    dispatch_async(_mpvEventQueue, ^{
        @autoreleasepool {
            if (self->_shuttingDown.load() || self->_mpv != mpv) {
                [self runOnUiAsync:^{
                    self->_controlsSyncInFlight = NO;
                }];
                return;
            }

            if (self->_tracksDirty.exchange(false)) [self refreshTrackCache];
            uint64_t positionGeneration = [self cachedPositionGeneration];
            double duration = [self doubleProperty:"duration" fallback:0.0];
            double position = 0.0;
            BOOL positionIsValid = [self readPositionSeconds:&position from:mpv];
            if (!positionIsValid) {
                if (self->_headlessForTest) self->_failedPositionPollsForTest.fetch_add(1);
                // Display can keep the last position; a failed read is never landing proof.
                position = [self estimatedPositionSeconds];
            }
            double positionReadAt = CACurrentMediaTime();
            double volumeLevel = (miniMode || self->_headlessForTest) ? 1.0 : [self volume];
            double cacheAhead = [self cacheAheadSecondsForPosition:position];
            double bufferedPosition = miniMode ? 0.0 : fmax(position + cacheAhead, 0.0);
            BOOL paused = [self rawIsPaused];
            BOOL eofReached = NO;
            BOOL eofIsValid = [self readEofReached:&eofReached from:mpv];
            BOOL ended = self->_cachedEnded.load();
            BOOL loading = [self rawLoadingWithPaused:paused ended:ended duration:duration];
            BOOL wasLoading = self->_cachedLoading.load();
            if (wasLoading && !loading) [self refreshTrackCache];
            double speed = [self rawSpeed];
            NSString *audioTracks = (miniMode || self->_headlessForTest) ? nil : ([self cachedTracks:NO] ?: @"[]");
            NSString *subtitleTracks = (miniMode || self->_headlessForTest) ? nil : ([self cachedTracks:YES] ?: @"[]");
            NSString *mediaTitle = needMediaTitle ? [self stringProperty:"media-title" fallback:@""] : @"";
            NSString *gamma = [[self stringProperty:"video-params/gamma" fallback:@""] lowercaseString];
            NSString *primaries = [[self stringProperty:"video-params/primaries" fallback:@""] lowercaseString];
            [self->_propertyCacheLock lock];
            self->_propertyCache[@"video-params/gamma"] = gamma;
            self->_propertyCache[@"video-params/primaries"] = primaries;
            [self->_propertyCacheLock unlock];
            BOOL wasEnded = self->_cachedEnded.load();
            BOOL generationMatched = [self updateCachedDuration:duration
                                                       position:position
                                                positionIsValid:positionIsValid
                                                   eofIsValid:eofIsValid
                                                   eofReached:eofReached
                                                 positionReadAt:positionReadAt
                                             positionGeneration:positionGeneration
                                                     cacheAhead:cacheAhead
                                                         paused:paused
                                                        loading:loading
                                                          speed:speed];

            [self runOnUiAsync:^{
                self->_controlsSyncInFlight = NO;
                if (self->_shuttingDown.load() || (!self->_webView && !self->_headlessForTest) || self->_mpv != mpv) {
                    return;
                }
                [self updatePeriodicTimers];
                if (!self->_headlessForTest) {
                    [self applyHdrForPolledGamma:gamma primaries:primaries reason:@"sync" force:NO];
                }
                if (generationMatched) {
                    [self updateNowPlayingWithTitle:mediaTitle
                                           duration:duration
                                           position:position
                                             paused:paused
                                            loading:loading
                                              speed:speed];
                    if (self->_isInMiniPlayer && ((paused && !loading && wasLoading) || ended != wasEnded)) {
                        [self sendPlayerEvent:@"stateSynchronized" value:0.0];
                    }
                }
                if (miniMode || self->_isInMiniPlayer || self->_headlessForTest) {
                    return;
                }
                NSString *script = [NSString stringWithFormat:
                    @"window.playerUpdate({duration:%0.3f,position:%0.3f,bufferedPosition:%0.3f,volumeLevel:%0.3f,paused:%@,loading:%@,audioTracks:%@,subtitleTracks:%@})",
                    duration,
                    position,
                    bufferedPosition,
                    volumeLevel,
                    paused ? @"true" : @"false",
                    loading ? @"true" : @"false",
                    audioTracks ?: @"[]",
                    subtitleTracks ?: @"[]"];
                [self->_webView evaluateJavaScript:script completionHandler:nil];
            }];
        }
    });
}

- (void)configureHdrForCurrentScreenIfNeeded {
    [self configureHdrForCurrentScreenWithReason:@"legacy" force:NO];
}

- (void)configureHdrForCurrentScreenWithReason:(NSString *)reason force:(BOOL)force {
    if (!_mpv || !_videoView) {
        return;
    }
    NSString *gamma = [[self cachedProperty:@"video-params/gamma"] lowercaseString];
    NSString *primaries = [[self cachedProperty:@"video-params/primaries"] lowercaseString];
    if (gamma.length == 0 && primaries.length == 0) {
        return;
    }

    BOOL isPq = [gamma containsString:@"pq"]
        || [gamma containsString:@"2084"]
        || [gamma containsString:@"st2084"];
    BOOL isHlg = [gamma containsString:@"hlg"];
    double edrMax = [_videoView edrMax];
    double screenPeak = [_videoView hdrTargetPeakNits];
    BOOL hdrDetected = (isPq || isHlg) && edrMax > 1.0;
    NSString *targetPrimaries = hdrDetected && primaries.length > 0 ? primaries : @"auto";
    NSString *stateKey = [NSString stringWithFormat:
        @"%@:%@:%@:%0.2f:%0.0f",
        hdrDetected ? @"native-opengl-edr" : @"sdr",
        gamma ?: @"",
        targetPrimaries,
        edrMax,
        screenPeak
    ];
    if (!force && _lastConfiguredHdrKey && [_lastConfiguredHdrKey isEqualToString:stateKey]) {
        return;
    }
    _lastConfiguredHdrKey = stateKey;

    double targetPeakNits = normalizedHdrMetadataMaxNits(screenPeak);
    [_videoView configureExtendedDynamicRange:hdrDetected primaries:targetPrimaries targetPeakNits:targetPeakNits];
    NSString *targetTransfer = hdrDetected ? @"pq" : @"auto";
    NSString *toneMapping = hdrDetected ? @"" : @"auto";
    NSString *targetPeak = hdrDetected ? [NSString stringWithFormat:@"%.0f", targetPeakNits] : @"auto";
    [self setStringProperty:"target-colorspace-hint" value:@"yes"];
    [self setStringProperty:"target-colorspace-hint-mode" value:hdrDetected ? @"source" : @"target"];
    [self setStringProperty:"target-colorspace-hint-strict" value:@"no"];
    [self setStringProperty:"tone-mapping" value:toneMapping];
    [self setStringProperty:"hdr-compute-peak" value:@"no"];
    [self setStringProperty:"target-prim" value:targetPrimaries];
    [self setStringProperty:"target-trc" value:targetTransfer];
    [self setStringProperty:"target-peak" value:targetPeak];
}

- (void)applyHdrForPolledGamma:(NSString *)gamma primaries:(NSString *)primaries reason:(NSString *)reason force:(BOOL)force {
    if (!_mpv || !_videoView) {
        return;
    }
    NSString *normalizedGamma = [[gamma ?: @"" lowercaseString] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    NSString *normalizedPrimaries = [[primaries ?: @"" lowercaseString] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    if (normalizedGamma.length == 0 && normalizedPrimaries.length == 0) {
        return;
    }

    BOOL isPq = [normalizedGamma containsString:@"pq"]
        || [normalizedGamma containsString:@"2084"]
        || [normalizedGamma containsString:@"st2084"];
    BOOL isHlg = [normalizedGamma containsString:@"hlg"];
    double edrMax = [_videoView edrMax];
    double screenPeak = [_videoView hdrTargetPeakNits];
    BOOL hdrDetected = (isPq || isHlg) && edrMax > 1.0;
    NSString *targetPrimaries = hdrDetected && normalizedPrimaries.length > 0 ? normalizedPrimaries : @"auto";
    NSString *stateKey = [NSString stringWithFormat:
        @"%@:%@:%@:%0.2f:%0.0f",
        hdrDetected ? @"native-opengl-edr" : @"sdr",
        normalizedGamma ?: @"",
        targetPrimaries,
        edrMax,
        screenPeak
    ];
    if (!force && _lastConfiguredHdrKey && [_lastConfiguredHdrKey isEqualToString:stateKey]) {
        return;
    }
    _lastConfiguredHdrKey = stateKey;

    double targetPeakNits = normalizedHdrMetadataMaxNits(screenPeak);
    [_videoView configureExtendedDynamicRange:hdrDetected primaries:targetPrimaries targetPeakNits:targetPeakNits];

    NSString *targetTransfer = hdrDetected ? @"pq" : @"auto";
    NSString *toneMapping = hdrDetected ? @"" : @"auto";
    NSString *targetPeak = hdrDetected ? [NSString stringWithFormat:@"%.0f", targetPeakNits] : @"auto";
    mpv_handle *mpv = _mpv;
    dispatch_queue_t queue = _mpvEventQueue;
    if (queue) {
        dispatch_async(queue, ^{
            if (self->_shuttingDown.load() || self->_mpv != mpv) {
                return;
            }
            mpv_set_property_string(mpv, "target-colorspace-hint", "yes");
            mpv_set_property_string(mpv, "target-colorspace-hint-mode", hdrDetected ? "source" : "target");
            mpv_set_property_string(mpv, "target-colorspace-hint-strict", "no");
            mpv_set_property_string(mpv, "tone-mapping", toneMapping.UTF8String);
            mpv_set_property_string(mpv, "hdr-compute-peak", "no");
            mpv_set_property_string(mpv, "target-prim", targetPrimaries.UTF8String);
            mpv_set_property_string(mpv, "target-trc", targetTransfer.UTF8String);
            mpv_set_property_string(mpv, "target-peak", targetPeak.UTF8String);
        });
    }
}

- (JNIEnv *)jniEnvDidAttach:(BOOL *)didAttach {
    if (didAttach) {
        *didAttach = NO;
    }
    if (!_javaVm) {
        return nullptr;
    }

    JNIEnv *env = nullptr;
    jint status = _javaVm->GetEnv((void **)&env, JNI_VERSION_1_6);
    if (status == JNI_OK) {
        return env;
    }
    if (status != JNI_EDETACHED) {
        return nullptr;
    }
    if (_javaVm->AttachCurrentThread((void **)&env, nullptr) != JNI_OK) {
        return nullptr;
    }
    if (didAttach) {
        *didAttach = YES;
    }
    return env;
}

- (void)sendPlayerLog:(const char *)prefix level:(int)level text:(const char *)text {
    if (!_eventSink || !_logMethod || !text) {
        return;
    }
    // Called for every log line on the event-drain thread, which has no pool of its own per line.
    @autoreleasepool {
    NSString *prefixString = prefix ? [NSString stringWithUTF8String:prefix] : nil;
    NSString *textString = [NSString stringWithUTF8String:text];
    if (!textString) {
        return;
    }

    BOOL didAttach = NO;
    JNIEnv *env = [self jniEnvDidAttach:&didAttach];
    if (!env) {
        return;
    }

    jstring prefixText = javaStringFromNSString(env, prefixString ?: @"");
    jstring messageText = javaStringFromNSString(env, textString);
    env->CallVoidMethod(_eventSink, _logMethod, prefixText, (jint)level, messageText);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (prefixText) {
        env->DeleteLocalRef(prefixText);
    }
    if (messageText) {
        env->DeleteLocalRef(messageText);
    }
    if (didAttach) {
        _javaVm->DetachCurrentThread();
    }
    }
}

- (void)sendPlayerEvent:(NSString *)type value:(double)value {
    if (!_eventSink || !_eventMethod) {
        return;
    }

    BOOL didAttach = NO;
    JNIEnv *env = [self jniEnvDidAttach:&didAttach];
    if (!env) {
        return;
    }

    jstring eventType = env->NewStringUTF(type.UTF8String);
    env->CallVoidMethod(_eventSink, _eventMethod, eventType, (jdouble)value);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
    }
    if (eventType) {
        env->DeleteLocalRef(eventType);
    }
    if (didAttach) {
        _javaVm->DetachCurrentThread();
    }
}

- (void)applyMiniPlayerMode:(BOOL)nextMiniPlayer {
    if (nextMiniPlayer == _isInMiniPlayer) {
        return;
    }
    _isInMiniPlayer = nextMiniPlayer;
    if (_headlessForTest) {
        if (!nextMiniPlayer) {
            _attemptedInitialFocus = YES;
        }
        [self updatePeriodicTimers];
        [self syncControls];
        return;
    }
    if (nextMiniPlayer) {
        _didFocusControlsWebView = NO;
        NSWindow *window = _hostView.window;
        NSView *contentView = window.contentView;
        if (window && contentView && [window.firstResponder isKindOfClass:[NSView class]] &&
            [(NSView *)window.firstResponder isDescendantOf:_hostView]) {
            [window makeFirstResponder:contentView];
        }
    }

    NSRect currentBounds = _hostView ? _hostView.bounds : NSZeroRect;
    BOOL hasValidHostBounds = currentBounds.size.width > 1.0 && currentBounds.size.height > 1.0;
    BOOL hostAlreadyResized = hasValidHostBounds &&
        _lastAppliedNativeLayoutBounds.size.width > 1.0 &&
        _lastAppliedNativeLayoutBounds.size.height > 1.0 &&
        !NSEqualSizes(currentBounds.size, _lastAppliedNativeLayoutBounds.size);
    BOOL layoutJumpTransitionActive = _fullscreenTransitionActive &&
        _fullscreenTransitionTimer &&
        [@"layout-jump" isEqual:_fullscreenTransitionTimer.userInfo];

    if (hostAlreadyResized || layoutJumpTransitionActive) {
        if (layoutJumpTransitionActive) {
            [_fullscreenTransitionTimer invalidate];
            _fullscreenTransitionTimer = nil;
            _fullscreenTransitionActive = NO;
            [_resizeSettleTimer invalidate];
            _resizeSettleTimer = nil;
        }
        _pendingMiniPlayerResize = NO;
        _pendingMiniPlayerResizeUntil = 0.0;
        _lastAppliedNativeLayoutBounds = NSZeroRect;
        _lastAppliedNativeLayoutWasLiveResize = NO;
        _lightweightResizeSettleUntil = 0.0;
        if (!_fullscreenTransitionActive) {
            [_videoView setFullscreenTransitionActive:NO];
        }
        [self layoutNativeSubviews];
        [_videoView updateMetalLayerLayout];
        [_videoView scheduleRenderUpdate];
        if (!nextMiniPlayer) {
            [self focusControlsWebViewIfNeeded];
        }
    } else {
        // Wait until SwingPanel updates _hostView to its docked or full bounds before
        // resetting and laying out, matching picture in picture so layoutNativeSubviews
        // never records the old bounds and arms the 1.6 s layout-jump hold.
        _pendingMiniPlayerResize = YES;
        _pendingMiniPlayerResizeUntil = NSDate.timeIntervalSinceReferenceDate + 1.5;
    }

    [self updatePeriodicTimers];
    [self syncControls];
}

- (void)updateControlsJson:(NSString *)controlsJson {
    if (!controlsJson || _shuttingDown.load()) return;
    {
        std::lock_guard<std::mutex> guard(_controlsDeliveryLock);
        if ([_lastSubmittedControlsJson isEqualToString:controlsJson]) return;
        _lastSubmittedControlsJson = controlsJson;
        _latestControlsJson = controlsJson;
        _controlsGeneration++;
        if (_controlsPreparationScheduled) return;
        _controlsPreparationScheduled = YES;
    }
    dispatch_async(_controlsPreparationQueue, ^{
        while (!self->_shuttingDown.load()) {
            @autoreleasepool {
            NSString *json; uint64_t generation;
            {
                std::lock_guard<std::mutex> guard(self->_controlsDeliveryLock);
                json = self->_latestControlsJson;
                generation = self->_controlsGeneration;
                self->_latestControlsJson = nil;
                if (!json) { self->_controlsPreparationScheduled = NO; break; }
            }
            NSDictionary *state = [NSJSONSerialization JSONObjectWithData:[json dataUsingEncoding:NSUTF8StringEncoding] options:0 error:nil];
            if (![state isKindOfClass:NSDictionary.class]) continue;
            BOOL mini = [state[@"isInMiniPlayer"] boolValue];
            // JSON is an object literal here, so no second JSON string or escaping pass is needed.
            NSString *script = [NSString stringWithFormat:@"(function(){if(!window.playerControls)return 'missing';window.playerControls(%@);return 'applied';})()", json];
            BOOL schedule = NO;
            {
                std::lock_guard<std::mutex> guard(self->_controlsDeliveryLock);
                if (self->_latestControlsJson) continue;
                self->_preparedControlsScript = script;
                self->_preparedMiniPlayer = mini;
                self->_preparedControlsGeneration = generation;
                if (!self->_controlsUiScheduled) { self->_controlsUiScheduled = YES; schedule = YES; }
            }
            if (schedule) [self runOnUiAsync:^{
                NSString *ready; BOOL nextMini; BOOL current; uint64_t generation;
                {
                    std::lock_guard<std::mutex> guard(self->_controlsDeliveryLock);
                    ready = self->_preparedControlsScript; nextMini = self->_preparedMiniPlayer;
                    generation = self->_preparedControlsGeneration;
                    current = generation == self->_controlsGeneration;
                    self->_preparedControlsScript = nil; self->_controlsUiScheduled = NO;
                }
                if (self->_shuttingDown.load() || !current) return;
                [self applyMiniPlayerMode:nextMini];
                self->_pendingControlsScript = ready;
                self->_pendingControlsGeneration = generation;
                [self flushPendingControlsJsonIfReady];
            }];
            }
        }
    });
}

- (void)flushPendingControlsJsonIfReady {
    if (!_webView || !_pendingControlsScript || !_controlsWebReady || _controlsEvaluationInFlight || _shuttingDown.load()) return;
    {
        std::lock_guard<std::mutex> guard(_controlsDeliveryLock);
        if (_pendingControlsGeneration != _controlsGeneration) { _pendingControlsScript = nil; return; }
    }
    NSString *script = _pendingControlsScript;
    _pendingControlsScript = nil;
    _controlsEvaluationInFlight = YES;
    [_webView evaluateJavaScript:script completionHandler:^(id result, NSError *error) {
        self->_controlsEvaluationInFlight = NO;
        if (self->_shuttingDown.load()) return;
        if (error || [result isEqual:@"missing"]) {
            self->_controlsWebReady = NO;
            if (!self->_pendingControlsScript) self->_pendingControlsScript = script;
            return;
        }
        [self flushPendingControlsJsonIfReady];
    }];
}

- (void)setControlsImage:(NSString *)key data:(NSData *)data {
    [self runOnUiAsync:^{
        if (!self->_shuttingDown.load()) [self->_controlsImages finishKey:key data:data];
    }];
}

- (void)abandonEventSinkForFailedCreate {
    _eventSink = nullptr;
}

- (void)shutdown {
    _shuttingDown.store(true);
    [self runOnUiSync:^{
        [[NSNotificationCenter defaultCenter] removeObserver:self];
        [self cancelSyncTimer];
        _activeSyncTimerInterval.store(0.0);
        [_resizeSettleTimer invalidate];
        _resizeSettleTimer = nil;
        [_fullscreenTransitionTimer invalidate];
        _fullscreenTransitionTimer = nil;
        [_controlsResizeEndTimer invalidate];
        _controlsResizeEndTimer = nil;
        [self endWindowTracking];
        if (_playerKeyMonitor) {
            [NSEvent removeMonitor:_playerKeyMonitor];
            _playerKeyMonitor = nil;
        }
        [self deactivateRemoteCommands];
        _controlsWebReady = NO;
        _pendingControlsScript = nil;
        [_controlsImages cancelAll];
        [_trustBanner removeFromSuperview]; _trustBanner = nil;
        [_webView.configuration.userContentController removeScriptMessageHandlerForName:@"player"];
        [_webView removeFromSuperview];
        [_videoView removeFromSuperview];
        _webView = nil;
        _scriptHandler = nil;
    }];
    [self stopMpvEventDrain];
    if (_mpvEventQueue) dispatch_sync(_mpvEventQueue, ^{});
    [_videoView destroyMpvRenderContext];
    if (_mpv) {
        mpv_terminate_destroy(_mpv);
        _mpv = NULL;
    }
    _videoView = nil;
    if (_eventSink) {
        BOOL didAttach = NO;
        JNIEnv *env = [self jniEnvDidAttach:&didAttach];
        if (env) {
            env->DeleteGlobalRef(_eventSink);
        }
        if (didAttach) {
            _javaVm->DetachCurrentThread();
        }
        _eventSink = nullptr;
    }
    _eventMethod = nullptr;
    _logMethod = nullptr;
    _javaVm = nullptr;
}

- (void)setPaused:(BOOL)paused {
    if (!_mpv) return;
    int flag = paused ? 1 : 0;
    mpv_set_property_async(_mpv, 0, "pause", MPV_FORMAT_FLAG, &flag);
    double currentPosition = [self estimatedPositionSeconds];
    [self storeCachedPosition:currentPosition at:CACurrentMediaTime()];
    _cachedPaused.store(paused);
    [self updatePeriodicTimers];
    [self updateNowPlayingWithTitle:@""
                           duration:_cachedDurationSeconds.load()
                           position:currentPosition
                             paused:paused
                            loading:_cachedLoading.load()
                              speed:_cachedSpeed.load()];
    [self sendPlayerEvent:@"stateSynchronized" value:0.0];
}

- (BOOL)isPaused {
    return _cachedPaused.load();
}

- (BOOL)rawIsPaused {
    if (!_mpv) return _cachedPaused.load();
    int flag = 1;
    mpv_get_property(_mpv, "pause", MPV_FORMAT_FLAG, &flag);
    return flag != 0;
}

- (void)seekToMilliseconds:(long long)positionMs {
    [self seekToMilliseconds:positionMs replayId:0];
}

- (void)seekToMilliseconds:(long long)positionMs replayId:(uint64_t)requestId {
    [self enqueueMpvBlock:^(mpv_handle *mpv) {
        double targetSeconds = fmax((double)positionMs / 1000.0, 0.0);
        double duration = self->_cachedDurationSeconds.load();
        if (duration > 0.0) targetSeconds = fmin(targetSeconds, duration);
        [self sendSeekOnMpv:mpv target:targetSeconds commandSeconds:targetSeconds relative:NO replayId:requestId];
    }];
}

- (void)seekByMilliseconds:(long long)offsetMs {
    [self seekByMilliseconds:offsetMs replayId:0];
}

- (void)seekByMilliseconds:(long long)offsetMs replayId:(uint64_t)requestId {
    [self enqueueMpvBlock:^(mpv_handle *mpv) {
        double duration = self->_cachedDurationSeconds.load();
        double targetSeconds = fmax([self estimatedPositionSeconds] + ((double)offsetMs / 1000.0), 0.0);
        if (duration > 0.0) targetSeconds = fmin(targetSeconds, duration);
        // Use the same clamped target for the command and cache, including EOF overshoot.
        BOOL relative = requestId == 0;
        double commandSeconds = relative ? (double)offsetMs / 1000.0 : targetSeconds;
        [self sendSeekOnMpv:mpv target:targetSeconds commandSeconds:commandSeconds relative:relative replayId:requestId];
    }];
}

- (void)sendSeekOnMpv:(mpv_handle *)mpv target:(double)targetSeconds commandSeconds:(double)commandSeconds relative:(BOOL)relative replayId:(uint64_t)requestId {
    std::string seconds = std::to_string(commandSeconds);
    const char *command[] = {"seek", seconds.c_str(), relative ? "relative+exact" : "absolute+exact", NULL};
    [self storeCachedSeekTarget:targetSeconds at:CACurrentMediaTime() replayId:requestId];
    if (mpv_command_async(mpv, requestId, command) < 0) [self cancelReplaySeek:requestId];
    [self runOnUiAsync:^{
        if (self->_shuttingDown.load()) return;
        self->_nowPlayingMetadataDirty = YES;
        [self updateNowPlayingWithTitle:@"" duration:self->_cachedDurationSeconds.load()
                               position:targetSeconds paused:self->_cachedPaused.load()
                                loading:self->_cachedLoading.load() speed:self->_cachedSpeed.load()];
        [self sendPlayerEvent:@"stateSynchronized" value:0.0];
    }];
}

- (void)setSpeed:(double)speed {
    if (!_mpv) return;
    double clamped = fmax(0.25, fmin(4.0, speed));
    // AVFoundation keeps audio queued at the old rate: a large change is flushed with a zero seek.
    // The seekable check reads mpv, so it runs on the engine queue, after the speed change.
    const bool flushBufferedAudio = _aoIsAvfoundation.load() && ![self isPaused] &&
        fabs(clamped - _cachedSpeed.load()) >= 0.25;
    mpv_set_property_async(_mpv, 0, "speed", MPV_FORMAT_DOUBLE, &clamped);
    if (flushBufferedAudio) {
        [self enqueueMpvBlock:^(mpv_handle *queuedMpv) {
            int seekable = 0;
            if (mpv_get_property(queuedMpv, "seekable", MPV_FORMAT_FLAG, &seekable) < 0 || !seekable) return;
            const char *command[] = {"seek", "0", "relative+exact", nullptr};
            mpv_command_async(queuedMpv, 0, command);
        }];
    }
    double currentPosition = [self estimatedPositionSeconds];
    [self storeCachedPosition:currentPosition at:CACurrentMediaTime()];
    _cachedSpeed.store(clamped);
    [self updateNowPlayingWithTitle:@""
                           duration:_cachedDurationSeconds.load()
                           position:currentPosition
                             paused:_cachedPaused.load()
                            loading:_cachedLoading.load()
                              speed:clamped];
    [self sendPlayerEvent:@"stateSynchronized" value:0.0];
}

- (double)speed {
    return _cachedSpeed.load();
}

- (double)rawSpeed {
    return [self doubleProperty:"speed" fallback:_cachedSpeed.load()];
}

static void nuvioMpvWakeup(void *ctx) {
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)ctx;
    [player scheduleMpvEventDrain];
}

static constexpr uint64_t kObserveAoUserdata = 2;
static constexpr uint64_t kObserveEofUserdata = 4;
static constexpr uint64_t kObserveSubCodecUserdata = 5;

- (void)startMpvEventDrain {
    mpv_handle *mpv = _mpv;
    if (!mpv) return;
    _mpvDrainStopped.store(false);
    mpv_observe_property(mpv, kObserveAoUserdata, "current-ao", MPV_FORMAT_STRING);
    mpv_observe_property(mpv, 3, "track-list", MPV_FORMAT_NONE);
    mpv_observe_property(mpv, kObserveEofUserdata, "eof-reached", MPV_FORMAT_FLAG);
    mpv_observe_property(mpv, kObserveSubCodecUserdata, "current-tracks/sub/codec", MPV_FORMAT_STRING);
    mpv_set_wakeup_callback(mpv, nuvioMpvWakeup, (__bridge void *)self);
}

- (void)scheduleMpvEventDrain {
    if (_mpvDrainStopped.load()) return;
    dispatch_queue_t queue = _mpvDrainQueue;
    if (!queue) return;
    dispatch_async(queue, ^{
        [self drainMpvEvents];
    });
}

- (void)drainMpvEvents {
    if (_mpvDrainStopped.load()) return;
    mpv_handle *mpv = _mpv;
    if (!mpv) return;
    for (;;) {
        mpv_event *event = mpv_wait_event(mpv, 0);
        if (!event || event->event_id == MPV_EVENT_NONE) break;
        switch (event->event_id) {
            case MPV_EVENT_LOG_MESSAGE: {
                mpv_event_log_message *line = (mpv_event_log_message *)event->data;
                if (line && line->log_level <= MPV_LOG_LEVEL_ERROR) {
                    // An audio decoder or output failure turns the end-file error into an audio error,
                    // which offers playback without sound.
                    NSString *prefix = line->prefix ? [NSString stringWithUTF8String:line->prefix] : @"";
                    NSString *text = line->text ? [NSString stringWithUTF8String:line->text] : @"";
                    NSString *lowerText = text.lowercaseString;
                    if ([prefix hasPrefix:@"ad"] || [prefix hasPrefix:@"ao"] ||
                        [lowerText containsString:@"audio decoder"] || [lowerText containsString:@"audio output"]) {
                        _audioErrorSeen = YES;
                    }
                }
                if (line) {
                    [self sendPlayerLog:line->prefix level:line->log_level text:line->text];
                }
                if (line && NuvioCertificateFailure(line->text)) {
                    _certificateFailureSeen = YES;
                    if (!_certificatePromptSent) {
                        _certificatePromptSent = YES;
                        // A failed segment or subtitle can otherwise be skipped without an end-file event.
                        dispatch_async(dispatch_get_main_queue(), ^{
                            // Queued from the event thread: it can run after shutdown has drained this queue.
                            if (self->_shuttingDown.load() || !self->_mpv) return;
                            const char *stop[] = {"stop", nullptr};
                            mpv_command_async(self->_mpv, 0, stop);
                            [self sendPlayerEvent:@"certificateFailure" value:0];
                        });
                    }
                }
                break;
            }
            case MPV_EVENT_COMMAND_REPLY: {
                if (event->error < 0) {
                    [self cancelReplaySeek:event->reply_userdata];
                    break;
                }
                [self acknowledgeReplaySeek:event->reply_userdata];
                [self samplePendingSeek];
                break;
            }
            case MPV_EVENT_SEEK: {
                [self noteReplaySeekStarted];
                break;
            }
            case MPV_EVENT_PLAYBACK_RESTART: {
                [self noteReplayPlaybackRestart];
                [self samplePendingSeek];
                break;
            }
            case MPV_EVENT_END_FILE: {
                mpv_event_end_file *end = (mpv_event_end_file *)event->data;
                uint64_t requestId = 0;
                {
                    std::lock_guard<std::mutex> guard(_cachedPositionLock);
                    _cachedEnded.store(end && end->reason == MPV_END_FILE_REASON_EOF);
                    _cachedSeekNeedsLanding = NO;
                    _cachedPositionGeneration += 1;
                    requestId = _requestedReplaySeekId;
                }
                [self cancelReplaySeek:requestId];
                [self sampleEndedPosition];
                [self sendPlayerEvent:@"playbackStopped" value:0.0];
                [self sendPlayerEvent:@"playbackSampleChanged" value:0.0];
                if (end && end->reason == MPV_END_FILE_REASON_ERROR && !_certificateFailureSeen) {
                    // The detailed error goes first: it may restart the source, which retires this player's events.
                    [self sendPlayerEvent:(_audioErrorSeen ? @"mpvEndFileAudioError" : @"mpvEndFileError") value:end->error];
                    [self sendPlayerEvent:@"playbackFailed" value:0.0];
                }
                if (end && end->reason == MPV_END_FILE_REASON_ERROR && _certificateFailureSeen && !_certificatePromptSent) {
                    _certificatePromptSent = YES;
                    dispatch_async(dispatch_get_main_queue(), ^{
                        if (!self->_shuttingDown.load() && self->_mpv) [self sendPlayerEvent:@"certificateFailure" value:0];
                    });
                }
                break;
            }
            case MPV_EVENT_FILE_LOADED: {
                {
                    std::lock_guard<std::mutex> guard(_cachedPositionLock);
                    _cachedEnded.store(false);
                    _cachedPositionGeneration += 1;
                }
                _tracksDirty.store(true);
                NSArray<NSDictionary *> *items = nil;
                BOOL disableAuto = NO;
                BOOL shouldApply = NO;
                {
                    std::lock_guard<std::mutex> guard(_startupSubtitleLock);
                    _fileLoaded = YES;
                    if (!_startupSubtitlesApplied && (_pendingStartupSubtitles != nil || _disableAutoSubtitleSelection)) {
                        items = _pendingStartupSubtitles;
                        disableAuto = _disableAutoSubtitleSelection;
                        _startupSubtitlesApplied = YES;
                        shouldApply = YES;
                    }
                }
                if (shouldApply) {
                    [self enqueueMpvBlock:^(mpv_handle *loadedMpv) {
                        [self applyStartupSubtitlesOnMpv:loadedMpv items:items disableAutoSelect:disableAuto];
                    }];
                } else {
                    [self triggerSyncControlsAsync];
                }
                break;
            }
            case MPV_EVENT_PROPERTY_CHANGE: {
                if (event->reply_userdata == kObserveEofUserdata) [self refreshCachedEof];
                if (event->reply_userdata == 3) {
                    _tracksDirty.store(true);
                    [self enqueueMpvBlock:^(mpv_handle * /* mpv */) {
                        if (self->_tracksDirty.exchange(false)) [self refreshTrackCache];
                    }];
                }
                if (event->reply_userdata == kObserveAoUserdata) {
                    mpv_event_property *prop = (mpv_event_property *)event->data;
                    if (prop && prop->format == MPV_FORMAT_STRING) {
                        const char *ao = prop->data ? *(const char **)prop->data : NULL;
                        BOOL isAvf = ao && strcmp(ao, "avfoundation") == 0;
                        BOOL was = _aoIsAvfoundation.exchange(isAvf);
                        if (isAvf && !was) {
                            // The AO just came up: move the requested level onto the
                            // renderer volume now, so the first user change later does
                            // not have to migrate it (which would dip audibly while the
                            // old softvol drained out of the renderer's queue).
                            [self applyVolumeSplit:_requestedVolumePercent.load()];
                        }
                    }
                }
                if (event->reply_userdata == kObserveSubCodecUserdata) {
                    // Runs with the other style work, on the engine queue, and not at all once shutdown began.
                    [self enqueueMpvBlock:^(mpv_handle * /* mpv */) {
                        [self syncSubtitleTrackOverride];
                    }];
                }
                break;
            }
            default:
                break;
        }
    }
}

- (void)showTrustBanner {
    if (!_trustBanner) {
        _trustBanner = [NSTextField labelWithString:_trustWarning ?: @""];
        _trustBanner.textColor = NSColor.whiteColor;
        _trustBanner.backgroundColor = [NSColor colorWithRed:0.42 green:0.18 blue:0 alpha:0.96];
        _trustBanner.drawsBackground = YES;
        _trustBanner.alignment = NSTextAlignmentCenter;
        _trustBanner.frame = NSMakeRect(0, 0, _hostView.bounds.size.width, 24);
        _trustBanner.autoresizingMask = NSViewWidthSizable | NSViewMaxYMargin;
        [_hostView addSubview:_trustBanner positioned:NSWindowAbove relativeTo:nil];
    }
}

- (void)playbackNetworkChanged:(NSNotification *)notification {
    if (!_mpv || !_allowUnverified) return;
    NSString *reportedNetwork = notification.userInfo[@"network"] ?: NuvioPlaybackNetwork();
    if (![notification.userInfo[@"force"] boolValue] && [_playbackNetwork isEqualToString:reportedNetwork]) return;
    // Stop the old request before it can be reused on another path; future loads verify again.
    const char *stop[] = {"stop", nullptr};
    mpv_command_async(_mpv, 0, stop);
    int verify = 1;
    mpv_set_property_async(_mpv, 0, "tls-verify", MPV_FORMAT_FLAG, &verify);
    _allowUnverified = NO;
    [_trustBanner removeFromSuperview]; _trustBanner = nil;
}

- (BOOL)retryUnverifiedOnNetwork:(NSString *)network {
    if (_shuttingDown.load() || !_mpv || !network.length || ![network isEqualToString:NuvioPlaybackNetwork()]) return NO;
    int verify = 0;
    if (mpv_set_property_async(_mpv, 0, "tls-verify", MPV_FORMAT_FLAG, &verify) < 0) return NO;
    _playbackNetwork = network;
    _allowUnverified = YES;
    _certificateFailureSeen = NO;
    [self showTrustBanner];
    {
        // The reload drops the subtitle tracks added at startup, so the next file-loaded event adds them again.
        std::lock_guard<std::mutex> guard(_startupSubtitleLock);
        _fileLoaded = NO;
        _startupSubtitlesApplied = NO;
    }
    char start[64];
    snprintf(start, sizeof(start), "start=%.3f", fmax(_initialStartSeconds, _cachedPositionSeconds.load()));
    const char *load[] = {"loadfile", _playbackSource.UTF8String, "replace", "-1", start, nullptr};
    return mpv_command_async(_mpv, 0, load) >= 0;
}

- (void)stopMpvEventDrain {
    _mpvDrainStopped.store(true);
    if (_mpv) {
        mpv_set_wakeup_callback(_mpv, NULL, NULL);
    }
    if (_mpvDrainQueue) {
        dispatch_sync(_mpvDrainQueue, ^{});
    }
}

- (void)adjustVolume:(double)delta {
    if (!_mpv) return;
    double current = [self volume] * 100.0;
    [self writeVolumePercent:current + delta];
}

- (void)setVolume:(double)level {
    if (!_mpv) return;
    [self writeVolumePercent:level * 100.0];
}

/**
 * Posts the write straight to the mpv core from whatever thread asked.
 *
 * mpv_set_property_async enqueues the request and returns — unlike
 * mpv_set_property it never waits on the core — so there is nothing to move off
 * the calling thread.
 *
 * In particular this must NOT be dispatched to _mpvEventQueue. That queue is
 * serial and also carries the 500ms syncControls batch, which makes a dozen
 * *blocking* property reads (track lists, HDR params). Queueing a volume write
 * behind that batch reintroduces exactly the latency this path exists to remove,
 * and during a sustained scroll the whole gesture serialises behind it.
 */
- (void)writeVolumePercent:(double)percent {
    double next = fmax(0.0, fmin(kMaxVolumePercent, percent));
    _requestedVolumePercent.store(next);
    [self applyVolumeSplit:next];
}

/**
 * Applies a requested level to mpv.
 *
 * With avfoundation the audible path is: softvol gain -> mpv buffer ->
 * AVSampleBufferAudioRenderer's queue -> output. mpv reports that AO as
 * "device buffer: 96000 samples" plus a 96000-sample soft buffer — at 48 kHz
 * that is up to ~4 s of audio already carrying the old gain, which is how long a
 * softvol change took to become audible. The renderer's own volume applies at
 * the output instantly, and mpv exposes it as ao-volume (0..100). So the
 * 0..100% part of the level rides ao-volume and softvol stays at unity; only
 * the boost above 100% goes through softvol, where the lag is tolerable.
 *
 * With any other AO everything goes through softvol, as before.
 */
- (void)applyVolumeSplit:(double)percent {
    mpv_handle *mpv = _mpv;
    if (!mpv) return;
    if (_aoIsAvfoundation.load()) {
        double device = fmin(100.0, percent);
        double soft = fmax(100.0, percent);
        mpv_set_property_async(mpv, 0, "ao-volume", MPV_FORMAT_DOUBLE, &device);
        mpv_set_property_async(mpv, 0, "volume", MPV_FORMAT_DOUBLE, &soft);
    } else {
        mpv_set_property_async(mpv, 0, "volume", MPV_FORMAT_DOUBLE, &percent);
    }
}

- (double)volume {
    return _requestedVolumePercent.load() / 100.0;
}

- (void)setResizeMode:(int)mode {
    if (!_mpv) return;
    NSString *panscan = @"0.0";
    NSString *keepAspect = @"yes";
    switch (mode) {
        case 1:
        case 2:
            panscan = @"1.0";
            break;
        case 3:
            keepAspect = @"no";
            break;
        default:
            break;
    }

    dispatch_queue_t queue = _mpvEventQueue;
    if (!queue) {
        [self setStringProperty:"keepaspect" value:keepAspect];
        [self setStringProperty:"panscan" value:panscan];
        [self setStringProperty:"video-unscaled" value:@"no"];
        return;
    }

    dispatch_async(queue, ^{
        mpv_handle *mpv = self->_mpv;
        if (!mpv) {
            return;
        }
        mpv_set_property_string(mpv, "keepaspect", keepAspect.UTF8String);
        mpv_set_property_string(mpv, "panscan", panscan.UTF8String);
        mpv_set_property_string(mpv, "video-unscaled", "no");
    });
}

- (long long)durationMs {
    return (long long)llround(fmax(_cachedDurationSeconds.load(), 0.0) * 1000.0);
}

- (long long)positionMs {
    return [self positionMsForSeekSerial:NULL replayId:NULL cancelledId:NULL ended:NULL];
}

- (long long)positionMsForSeekSerial:(uint64_t *)seekSerial replayId:(uint64_t *)replayId cancelledId:(uint64_t *)cancelledId ended:(BOOL *)ended {
    if (_shuttingDown.load()) return 0;
    double position = 0.0;
    double stamp = 0.0;
    uint64_t serial = 0;
    BOOL sampleEnded = NO;
    BOOL pending = NO;
    {
        std::lock_guard<std::mutex> guard(_cachedPositionLock);
        position = _cachedPositionSeconds.load();
        stamp = _cachedPositionStamp;
        serial = _cachedSeekSerial;
        pending = _cachedSeekNeedsLanding;
        if (replayId != NULL) *replayId = _completedReplaySeekId;
        if (cancelledId != NULL) *cancelledId = _cancelledReplaySeekId;
        sampleEnded = _cachedEnded.load();
        if (ended != NULL) *ended = sampleEnded;
    }
    if (!pending && !_cachedPaused.load() && !_cachedLoading.load() && !sampleEnded) {
        double maxLead = fmax(_activeSyncTimerInterval.load() * 1.25, 1.0);
        position += fmin(fmax(CACurrentMediaTime() - stamp, 0.0), maxLead) * _cachedSpeed.load();
    }
    double duration = _cachedDurationSeconds.load();
    if (duration > 0.0) position = fmin(position, duration);
    if (seekSerial != NULL) *seekSerial = serial;
    return (long long)llround(fmax(position, 0.0) * 1000.0);
}

- (void)storeCachedSeekTarget:(double)seconds at:(double)stamp replayId:(uint64_t)requestId {
    uint64_t cancelledId = 0;
    {
        std::lock_guard<std::mutex> guard(_cachedPositionLock);
        if (_requestedReplaySeekId != 0 && _requestedReplaySeekId != requestId) {
            cancelledId = _requestedReplaySeekId;
            _cancelledReplaySeekId = cancelledId;
        }
        _cachedPositionSeconds.store(std::isfinite(seconds) ? fmax(seconds, 0.0) : 0.0);
        _cachedPositionStamp = stamp;
        _cachedPositionGeneration += 1;
        _cachedSeekSerial += 1;
        _cachedSeekNeedsLanding = YES;
        _requestedReplaySeekId = requestId;
        _acceptedReplaySeekId = 0;
        _startedReplaySeekId = 0;
        _restartedReplaySeekId = 0;
        _completedReplaySeekId = 0;
    }
    if (cancelledId != 0) [self sendPlayerEvent:@"replaySeekCancelled" value:(double)cancelledId];
}

- (void)acknowledgeReplaySeek:(uint64_t)requestId {
    std::lock_guard<std::mutex> guard(_cachedPositionLock);
    if (requestId != 0 && requestId == _requestedReplaySeekId) {
        _acceptedReplaySeekId = requestId;
        // Reject property reads begun before this command's reply.
        _cachedPositionGeneration += 1;
    }
}

// Event order binds a restart to the seek that began after the matching reply.
// A restart from the previous seek cannot complete a new request before its seek event.
- (void)noteReplaySeekStarted {
    std::lock_guard<std::mutex> guard(_cachedPositionLock);
    if (_cachedSeekNeedsLanding && _requestedReplaySeekId != 0 && _acceptedReplaySeekId == _requestedReplaySeekId) {
        _startedReplaySeekId = _requestedReplaySeekId;
        _restartedReplaySeekId = 0;
        _cachedPositionGeneration += 1;
    }
}

- (void)noteReplayPlaybackRestart {
    std::lock_guard<std::mutex> guard(_cachedPositionLock);
    if (_cachedSeekNeedsLanding && _requestedReplaySeekId != 0 &&
        _acceptedReplaySeekId == _requestedReplaySeekId && _startedReplaySeekId == _requestedReplaySeekId) {
        _restartedReplaySeekId = _requestedReplaySeekId;
        _cachedPositionGeneration += 1;
    }
}

- (void)shutdownForTest {
    if (_headlessForTest) [self shutdown];
}

- (void)drainEngineQueueForTest {
    if (_headlessForTest && _mpvEventQueue) dispatch_sync(_mpvEventQueue, ^{});
}

// Inject engine reads through the same cache publication and reply paths as event draining.
- (void)applyReplaySampleForTest:(double)target position:(double)position requestId:(uint64_t)requestId phase:(int)phase {
    if (!_headlessForTest) return;
    BOOL newRequest = NO;
    {
        std::lock_guard<std::mutex> guard(_cachedPositionLock);
        newRequest = _requestedReplaySeekId != requestId;
    }
    if (newRequest) [self storeCachedSeekTarget:target at:CACurrentMediaTime() replayId:requestId];
    if (phase == 1) [self acknowledgeReplaySeek:requestId];
    if (phase == 2) [self noteReplaySeekStarted];
    if (phase == 3) [self noteReplayPlaybackRestart];
    [self updateCachedDuration:600.0 position:position positionIsValid:YES eofIsValid:YES eofReached:NO
               positionReadAt:CACurrentMediaTime() positionGeneration:[self cachedPositionGeneration]
                   cacheAhead:0.0 paused:YES loading:NO speed:4.0];
}

- (void)cancelReplaySeek:(uint64_t)requestId {
    if (requestId == 0) return;
    {
        std::lock_guard<std::mutex> guard(_cachedPositionLock);
        if (_requestedReplaySeekId != requestId) return;
        _cancelledReplaySeekId = requestId;
        _requestedReplaySeekId = 0;
        _acceptedReplaySeekId = 0;
        _startedReplaySeekId = 0;
        _restartedReplaySeekId = 0;
        _completedReplaySeekId = 0;
        _cachedSeekNeedsLanding = NO;
        _cachedPositionGeneration += 1;
    }
    [self sendPlayerEvent:@"replaySeekCancelled" value:(double)requestId];
}

- (void)setPositionReadFailureForTest:(BOOL)failed {
    if (_headlessForTest) _positionReadFailureForTest.store(failed);
}

- (NSArray<NSNumber *> *)controlsSyncQueueCountsForTest {
    return @[@(_controlsSyncCountForTest.load()), @(_controlsSyncWrongQueueForTest.load())];
}

- (uint64_t)failedPositionPollsForTest {
    return _failedPositionPollsForTest.load();
}

- (BOOL)readPositionSeconds:(double *)position from:(mpv_handle *)mpv {
    *position = NAN;
    if (_positionReadFailureForTest.load()) return NO;
    return mpv_get_property(mpv, "time-pos", MPV_FORMAT_DOUBLE, position) >= 0 &&
        std::isfinite(*position) && *position >= 0.0;
}

- (BOOL)readEofReached:(BOOL *)ended from:(mpv_handle *)mpv {
    int flag = 0;
    if (mpv_get_property(mpv, "eof-reached", MPV_FORMAT_FLAG, &flag) < 0) return NO;
    *ended = flag != 0;
    return YES;
}

// Property notifications wake a checked read; the queued notification value may be old.
- (void)refreshCachedEof {
    uint64_t generation = [self cachedPositionGeneration];
    [self enqueueMpvBlock:^(mpv_handle *mpv) {
        BOOL eofReached = NO;
        if (![self readEofReached:&eofReached from:mpv]) return;
        double position = 0.0;
        BOOL positionIsValid = [self readPositionSeconds:&position from:mpv];
        double stamp = CACurrentMediaTime();
        uint64_t requestId = 0;
        BOOL changed = NO;
        BOOL retry = NO;
        {
            std::lock_guard<std::mutex> guard(self->_cachedPositionLock);
            retry = self->_cachedPositionGeneration != generation;
            if (!retry) {
                if (self->_cachedSeekNeedsLanding && self->_requestedReplaySeekId != 0 &&
                    (self->_acceptedReplaySeekId != self->_requestedReplaySeekId ||
                     self->_restartedReplaySeekId != self->_requestedReplaySeekId)) return;
                changed = self->_cachedEnded.load() != (bool)eofReached;
                if (changed) {
                    self->_cachedEnded.store(eofReached);
                    self->_cachedPositionGeneration += 1;
                    if (eofReached) {
                        self->_cachedSeekNeedsLanding = NO;
                        requestId = self->_requestedReplaySeekId;
                        if (positionIsValid) {
                            self->_cachedPositionSeconds.store(position);
                            self->_cachedPositionStamp = stamp;
                        }
                    }
                }
                if (!eofReached && positionIsValid && [self acceptCachedSeekLanding:position eofReached:NO]) {
                    self->_cachedPositionSeconds.store(position);
                    self->_cachedPositionStamp = stamp;
                    changed = YES;
                }
            }
        }
        if (retry) {
            [self refreshCachedEof];
            return;
        }
        if (requestId != 0) [self cancelReplaySeek:requestId];
        if (changed) [self sendPlayerEvent:@"playbackSampleChanged" value:0.0];
    }];
}

// Called with the position lock held, after a successful read in the current generation.
- (BOOL)acceptCachedSeekLanding:(double)position eofReached:(BOOL)eofReached {
    if (eofReached) return NO;
    if (!_cachedSeekNeedsLanding) return NO;
    if (_requestedReplaySeekId != 0 && (_acceptedReplaySeekId != _requestedReplaySeekId ||
        _restartedReplaySeekId != _requestedReplaySeekId)) return NO;
    _cachedSeekNeedsLanding = NO;
    double duration = _cachedDurationSeconds.load();
    _cachedEnded.store(duration > 0.0 && position >= duration);
    if (_requestedReplaySeekId != 0) _completedReplaySeekId = _requestedReplaySeekId;
    _cachedPositionGeneration += 1;
    return YES;
}

// Capture a short landing even while a paused mini player has no periodic poll.
- (void)samplePendingSeek {
    uint64_t requestId = 0;
    uint64_t generation = 0;
    {
        std::lock_guard<std::mutex> guard(_cachedPositionLock);
        if (!_cachedSeekNeedsLanding) return;
        if (_requestedReplaySeekId != 0 && (_acceptedReplaySeekId != _requestedReplaySeekId ||
            _restartedReplaySeekId != _requestedReplaySeekId)) return;
        requestId = _requestedReplaySeekId;
        generation = _cachedPositionGeneration;
    }
    [self enqueueMpvBlock:^(mpv_handle *mpv) {
        double position = 0.0;
        if (![self readPositionSeconds:&position from:mpv]) return;
        BOOL eofReached = NO;
        if (![self readEofReached:&eofReached from:mpv]) return;
        double stamp = CACurrentMediaTime();
        {
            std::lock_guard<std::mutex> guard(self->_cachedPositionLock);
            if (self->_cachedPositionGeneration != generation || self->_requestedReplaySeekId != requestId ||
                ![self acceptCachedSeekLanding:position eofReached:eofReached]) return;
            self->_cachedPositionSeconds.store(position);
            self->_cachedPositionStamp = stamp;
        }
        [self sendPlayerEvent:@"playbackSampleChanged" value:0.0];
    }];
}

// Publish the final real position even if EOF stopped the mini player's timer.
- (void)sampleEndedPosition {
    uint64_t generation = 0;
    {
        std::lock_guard<std::mutex> guard(_cachedPositionLock);
        if (!_cachedEnded.load() || _cachedSeekNeedsLanding) return;
        generation = _cachedPositionGeneration;
    }
    [self enqueueMpvBlock:^(mpv_handle *mpv) {
        double position = 0.0;
        if (![self readPositionSeconds:&position from:mpv]) return;
        double stamp = CACurrentMediaTime();
        {
            std::lock_guard<std::mutex> guard(self->_cachedPositionLock);
            if (self->_cachedPositionGeneration != generation || !self->_cachedEnded.load() || self->_cachedSeekNeedsLanding) return;
            self->_cachedPositionSeconds.store(position);
            self->_cachedPositionStamp = stamp;
            self->_cachedPositionGeneration += 1;
        }
        [self sendPlayerEvent:@"playbackSampleChanged" value:0.0];
    }];
}

- (void)storeCachedPosition:(double)seconds at:(double)stamp {
    std::lock_guard<std::mutex> guard(_cachedPositionLock);
    _cachedPositionSeconds.store(std::isfinite(seconds) ? fmax(seconds, 0.0) : 0.0);
    _cachedPositionStamp = stamp;
    _cachedPositionGeneration += 1;
}

- (uint64_t)cachedPositionGeneration {
    std::lock_guard<std::mutex> guard(_cachedPositionLock);
    return _cachedPositionGeneration;
}

- (double)estimatedPositionSeconds {
    double position = 0.0;
    double stamp = 0.0;
    BOOL pending = NO;
    {
        std::lock_guard<std::mutex> guard(_cachedPositionLock);
        position = _cachedPositionSeconds.load();
        stamp = _cachedPositionStamp;
        pending = _cachedSeekNeedsLanding;
    }
    if (!pending && !_cachedPaused.load() && !_cachedLoading.load() && !_cachedEnded.load()) {
        double maxLead = fmax(_activeSyncTimerInterval.load() * 1.25, 1.0);
        position += fmin(fmax(CACurrentMediaTime() - stamp, 0.0), maxLead) * _cachedSpeed.load();
    }
    double duration = _cachedDurationSeconds.load();
    return duration > 0.0 ? fmin(position, duration) : position;
}

- (double)rawPositionSeconds {
    double position = [self doubleProperty:"time-pos" fallback:0.0];
    return std::isfinite(position) ? fmax(position, 0.0) : 0.0;
}

- (double)effectiveCachePositionSeconds {
    double position = [self rawPositionSeconds];
    if (_initialStartSeconds > 0.0 && position + 5.0 < _initialStartSeconds) {
        return _initialStartSeconds;
    }
    return position;
}

- (double)cacheAheadSeconds {
    return [self cacheAheadSecondsForPosition:[self rawPositionSeconds]];
}

- (double)cacheAheadSecondsForPosition:(double)position {
    double safePosition = std::isfinite(position) ? fmax(position, 0.0) : 0.0;
    double effectivePosition = safePosition;
    if (_initialStartSeconds > 0.0 && safePosition + 5.0 < _initialStartSeconds) {
        effectivePosition = _initialStartSeconds;
    }
    double cacheTime = [self doubleProperty:"demuxer-cache-time" fallback:0.0];
    if (std::isfinite(cacheTime) && cacheTime > 0.0) {
        if (cacheTime >= effectivePosition - 5.0) {
            return fmax(cacheTime - effectivePosition, 0.0);
        }
        return fmax(cacheTime - safePosition, 0.0);
    }

    double cacheDuration = [self doubleProperty:"demuxer-cache-duration" fallback:0.0];
    if (std::isfinite(cacheDuration) && cacheDuration > 0.0) {
        return cacheDuration;
    }

    return 0.0;
}

- (long long)bufferedPositionMs {
    double bufferedPosition = _cachedPositionSeconds.load() + _cachedCacheAheadSeconds.load();
    return (long long)llround(fmax(bufferedPosition, 0.0) * 1000.0);
}

- (BOOL)isLoading {
    return _cachedLoading.load();
}

- (BOOL)rawLoadingWithPaused:(BOOL)paused ended:(BOOL)eofReached duration:(double)duration {
    // An unpaused core or an audio clock does not prove that video reached the surface.
    BOOL waitingForVideo = !_headlessForTest
        && [self int64Property:"vid" fallback:0] > 0
        && ![_videoView hasRenderedFrame];
    if (!_fileLoaded.load() || waitingForVideo) return YES;
    if ([self flagProperty:"idle-active" fallback:NO]) {
        return NO;
    }
    BOOL idle = [self flagProperty:"core-idle" fallback:YES];
    BOOL bufferingCache = [self flagProperty:"paused-for-cache" fallback:NO];
    BOOL fileReady = duration > 0.0
        || [self int64Property:"track-list/count" fallback:0] > 0;
    return !fileReady || (!paused && !eofReached && (idle || bufferingCache));
}

- (BOOL)isEnded {
    return _cachedEnded.load();
}

- (BOOL)updateCachedDuration:(double)duration
                    position:(double)position
             positionIsValid:(BOOL)positionIsValid
                  eofIsValid:(BOOL)eofIsValid
                  eofReached:(BOOL)eofReached
              positionReadAt:(double)positionReadAt
          positionGeneration:(uint64_t)positionGeneration
                  cacheAhead:(double)cacheAhead
                      paused:(BOOL)paused
                     loading:(BOOL)loading
                       speed:(double)speed {
    _cachedDurationSeconds.store(std::isfinite(duration) ? fmax(duration, 0.0) : 0.0);
    _cachedCacheAheadSeconds.store(std::isfinite(cacheAhead) ? fmax(cacheAhead, 0.0) : 0.0);
    std::lock_guard<std::mutex> guard(_cachedPositionLock);
    if (_cachedPositionGeneration != positionGeneration) return NO;
    _cachedLoading.store(loading);
    if (positionIsValid) {
        BOOL canPublish = !_cachedSeekNeedsLanding ||
            (eofIsValid && [self acceptCachedSeekLanding:position eofReached:eofReached]);
        if (canPublish) {
            _cachedPositionSeconds.store(position);
            _cachedPositionStamp = positionReadAt;
        }
    }
    _cachedSpeed.store(std::isfinite(speed) ? fmax(0.25, fmin(4.0, speed)) : 1.0);
    _cachedPaused.store(paused);
    return YES;
}

// UI reads use an already-published snapshot, with no lookup or promise hidden in a getter.
- (NSString *)cachedProperty:(NSString *)name {
    [_propertyCacheLock lock];
    NSString *value = _propertyCache[name] ?: @"";
    [_propertyCacheLock unlock];
    return value;
}

- (void)refreshTrackCache {
    NSString *audio = [self audioTracksJson] ?: @"[]";
    NSString *subtitles = [self subtitleTracksJson] ?: @"[]";
    [_propertyCacheLock lock];
    BOOL changed = ![_propertyCache[@"audioTracks"] isEqualToString:audio] || ![_propertyCache[@"subtitleTracks"] isEqualToString:subtitles];
    _propertyCache[@"audioTracks"] = audio;
    _propertyCache[@"subtitleTracks"] = subtitles;
    [_propertyCacheLock unlock];
    if (changed) [self sendPlayerEvent:@"tracksChanged" value:0.0];
}

- (BOOL)hasRenderedFrameForTest {
    return [_videoView hasRenderedFrame];
}

- (NSString *)cachedTracks:(BOOL)subtitles {
    NSString *value = [self cachedProperty:subtitles ? @"subtitleTracks" : @"audioTracks"];
    return value.length ? value : @"[]";
}

- (NSString *)audioTracksJson {
    return [self tracksJsonForType:@"audio"];
}

- (NSString *)subtitleTracksJson {
    return [self tracksJsonForType:@"sub"];
}

- (void)enqueueMpvBlock:(void (^)(mpv_handle *mpv))block {
    if (!block || _shuttingDown.load()) return;
    dispatch_queue_t queue = _mpvEventQueue;
    if (!queue) return;
    dispatch_async(queue, ^{
        @autoreleasepool {
            if (self->_shuttingDown.load()) return;
            mpv_handle *mpv = self->_mpv;
            if (!mpv) return;
            block(mpv);
        }
    });
}

- (void)triggerSyncControlsAsync {
    if (_shuttingDown.load()) return;
    [self runOnUiAsync:^{
        if (!self->_shuttingDown.load()) {
            [self syncControls];
        }
    }];
}

- (void)addSubtitleTrackOnMpv:(mpv_handle *)mpv
                          url:(NSString *)url
                        title:(NSString *)title
                     language:(NSString *)language
                       select:(BOOL)select {
    if (!mpv || url.length == 0) return;
    std::string urlStr = url.UTF8String ?: "";
    if (urlStr.empty()) return;
    std::string flagStr = select ? "select" : "cached";
    std::string titleStr = (title ?: @"").UTF8String ?: "";
    std::string langStr = (language ?: @"").UTF8String ?: "";
    std::vector<const char *> args = {"sub-add", urlStr.c_str(), flagStr.c_str()};
    if (!titleStr.empty() || !langStr.empty()) {
        args.push_back(titleStr.c_str());
    }
    if (!langStr.empty()) {
        args.push_back(langStr.c_str());
    }
    args.push_back(nullptr);
    mpv_command(mpv, args.data());
}

- (void)applyStartupSubtitlesOnMpv:(mpv_handle *)mpv
                             items:(NSArray<NSDictionary *> *)items
                 disableAutoSelect:(BOOL)disableAutoSelect {
    if (!mpv) return;
    BOOL selectedAny = NO;
    for (NSDictionary *item in items) {
        BOOL select = [item[@"select"] boolValue];
        if (!select) {
            [self addSubtitleTrackOnMpv:mpv
                                    url:item[@"url"]
                                  title:item[@"title"]
                               language:item[@"language"]
                                 select:NO];
        }
    }
    for (NSDictionary *item in items) {
        BOOL select = [item[@"select"] boolValue];
        if (select) {
            selectedAny = YES;
            [self addSubtitleTrackOnMpv:mpv
                                    url:item[@"url"]
                                  title:item[@"title"]
                               language:item[@"language"]
                                 select:YES];
        }
    }
    if (!selectedAny && disableAutoSelect) {
        mpv_set_property_string(mpv, "sid", "no");
    }
    [self triggerSyncControlsAsync];
    [self refreshTrackCache];
}

- (void)configureStartupSubtitlesWithUrls:(NSArray<NSString *> *)urls
                                   titles:(NSArray<NSString *> *)titles
                                languages:(NSArray<NSString *> *)languages
                            selectedIndex:(int)selectedIndex
                        disableAutoSelect:(BOOL)disableAutoSelect {
    NSMutableArray<NSDictionary *> *items = [NSMutableArray arrayWithCapacity:urls.count];
    for (NSUInteger i = 0; i < urls.count; i++) {
        NSString *url = urls[i];
        if (url.length == 0) continue;
        NSString *title = i < titles.count ? (titles[i] ?: @"") : @"";
        NSString *lang = i < languages.count ? (languages[i] ?: @"") : @"";
        [items addObject:@{
            @"url": url,
            @"title": title,
            @"language": lang,
            @"select": @(selectedIndex >= 0 && (NSUInteger)selectedIndex == i),
        }];
    }
    BOOL applyNow = NO;
    {
        std::lock_guard<std::mutex> guard(_startupSubtitleLock);
        _pendingStartupSubtitles = [items copy];
        _disableAutoSubtitleSelection = disableAutoSelect;
        if (_fileLoaded && !_startupSubtitlesApplied) {
            _startupSubtitlesApplied = YES;
            applyNow = YES;
        }
    }
    if (applyNow) {
        [self enqueueMpvBlock:^(mpv_handle *loadedMpv) {
            [self applyStartupSubtitlesOnMpv:loadedMpv items:items disableAutoSelect:disableAutoSelect];
        }];
    }
}

- (void)selectAudioTrackId:(int)trackId {
    if (!_mpv) return;
    if (trackId < 0) {
        mpv_set_property_string(_mpv, "aid", "no");
        return;
    }
    int64_t id = trackId;
    mpv_set_property(_mpv, "aid", MPV_FORMAT_INT64, &id);
    [self refreshTrackCache];
}

- (void)setAudioLanguages:(NSString *)languages {
    if (!_mpv) return;
    mpv_set_property_string(_mpv, "alang", languages.UTF8String);
    mpv_set_property_string(_mpv, "aid", "auto");
    [self refreshTrackCache];
}

- (void)selectSubtitleTrackId:(int)trackId {
    if (!_mpv) return;
    if (trackId < 0) {
        [self setStringProperty:"sid" value:@"no"];
    } else {
        int64_t id = trackId;
        mpv_set_property(_mpv, "sid", MPV_FORMAT_INT64, &id);
    }
    [self triggerSyncControlsAsync];
    [self refreshTrackCache];
}

- (void)addSubtitleUrl:(NSString *)url {
    [self addSubtitleTrack:url title:@"" language:@"" select:YES];
}

- (void)addSubtitleTrack:(NSString *)url
                   title:(NSString *)title
                language:(NSString *)language
                  select:(BOOL)select {
    if (!_mpv || url.length == 0) return;
    [self addSubtitleTrackOnMpv:_mpv url:url title:title language:language select:select];
    [self triggerSyncControlsAsync];
    [self refreshTrackCache];
}

- (void)removeExternalSubtitles {
    if (!_mpv) return;
    [self removeExternalSubtitleTracks];
    [self setStringProperty:"sid" value:@"no"];
    [self triggerSyncControlsAsync];
    [self refreshTrackCache];
}

- (void)removeExternalSubtitlesAndSelect:(int)trackId {
    if (!_mpv) return;
    [self removeExternalSubtitleTracks];
    if (trackId >= 0) {
        [self selectSubtitleTrackId:trackId];
    } else {
        [self setStringProperty:"sid" value:@"no"];
        [self triggerSyncControlsAsync];
    }
    [self refreshTrackCache];
}

- (void)setSubtitleVisible:(BOOL)visible {
    if (!_mpv) return;
    [self setStringProperty:"sub-visibility" value:visible ? @"yes" : @"no"];
}

- (void)setSubtitleDelayMs:(int)delayMs {
    if (!_mpv) return;
    int clamped = MAX(-60000, MIN(60000, delayMs));
    double delaySeconds = (double)clamped / 1000.0;
    mpv_set_property(_mpv, "sub-delay", MPV_FORMAT_DOUBLE, &delaySeconds);
}

- (void)applySubtitleAppearanceWithFont:(NSString *)font
                              fontsDir:(NSString *)fontsDir
                           shadowColor:(NSString *)shadowColor
                          shadowOffset:(double)shadowOffset
                            shadowBlur:(double)shadowBlur {
    if (!_mpv) return;
    if (fontsDir.length > 0) [self setStringProperty:"sub-fonts-dir" value:fontsDir];
    [self setStringProperty:"sub-font" value:font];
    [self setStringProperty:"sub-shadow-color" value:shadowColor];
    mpv_set_property(_mpv, "sub-shadow-offset", MPV_FORMAT_DOUBLE, &shadowOffset);
    mpv_set_property(_mpv, "sub-blur", MPV_FORMAT_DOUBLE, &shadowBlur);
}

- (void)applySubtitleStyleWithTextColor:(NSString *)textColor
                        backgroundColor:(NSString *)backgroundColor
                            outlineColor:(NSString *)outlineColor
                             outlineSize:(double)outlineSize
                                    bold:(BOOL)bold
                                fontSize:(double)fontSize
                                  subPos:(int)subPos
                               useLibass:(BOOL)useLibass
                                stripSdh:(BOOL)stripSdh {
    if (!_mpv) return;
    std::lock_guard<std::mutex> styleLock(_subtitleStyleMutex);
    double size = MAX(18.0, MIN(120.0, fontSize));
    int64_t position = MAX(0, MIN(150, subPos));
    double outline = MAX(0.0, MIN(8.0, outlineSize));
    NSString *resolvedTextColor = textColor ?: @"#FFFFFFFF";
    NSString *resolvedBackgroundColor = backgroundColor ?: @"#00000000";
    NSString *resolvedOutlineColor = outlineColor ?: @"#FF000000";

    BOOL firstApply = !_hasAppliedSubtitleStyle;
    BOOL modeChanged = firstApply || _appliedSubtitleUseLibass != useLibass;
    BOOL sizeChanged = firstApply || _appliedSubtitleFontSize != size;
    BOOL boldChanged = firstApply || _appliedSubtitleBold != bold;
    BOOL textColorChanged = firstApply || ![_appliedSubtitleTextColor isEqualToString:resolvedTextColor];
    BOOL backgroundColorChanged =
        firstApply || ![_appliedSubtitleBackgroundColor isEqualToString:resolvedBackgroundColor];
    BOOL outlineColorChanged =
        firstApply || ![_appliedSubtitleOutlineColor isEqualToString:resolvedOutlineColor];
    BOOL outlineSizeChanged = firstApply || _appliedSubtitleOutlineSize != outline;
    BOOL stripSdhChanged = firstApply || _appliedSubtitleStripSdh != stripSdh;

    _appliedSubtitleUseLibass = useLibass;
    _appliedSubtitleBold = bold;
    _appliedSubtitleFontSize = size;
    _appliedSubtitleRawPosition = position;
    _hasAppliedSubtitleStyle = YES;

    BOOL assModeChanged = [self syncSubtitleTrackOverrideLocked:firstApply];

    if (firstApply || sizeChanged || assModeChanged) {
        mpv_set_property(_mpv, "sub-font-size", MPV_FORMAT_DOUBLE, &size);
    }

    {
        if (modeChanged || assModeChanged || textColorChanged) {
            [self setStringProperty:"sub-color" value:resolvedTextColor];
        }
        if (modeChanged || assModeChanged || backgroundColorChanged) {
            [self setStringProperty:"sub-back-color" value:resolvedBackgroundColor];
            [self setStringProperty:"sub-border-style"
                              value:[resolvedBackgroundColor hasPrefix:@"#00"] ? @"outline-and-shadow" : @"background-box"];
        }
        if (modeChanged || assModeChanged || outlineColorChanged) {
            [self setStringProperty:"sub-outline-color" value:resolvedOutlineColor];
        }
        if (modeChanged || assModeChanged || boldChanged) {
            [self setStringProperty:"sub-bold" value:bold ? @"yes" : @"no"];
        }
        if (modeChanged || assModeChanged || outlineSizeChanged) {
            mpv_set_property(_mpv, "sub-outline-size", MPV_FORMAT_DOUBLE, &outline);
        }
    }
    if (stripSdhChanged) {
        [self setStringProperty:"sub-filter-sdh" value:stripSdh ? @"yes" : @"no"];
        [self setStringProperty:"sub-filter-sdh-harder" value:stripSdh ? @"yes" : @"no"];
    }

    _appliedSubtitleTextColor = resolvedTextColor;
    _appliedSubtitleBackgroundColor = resolvedBackgroundColor;
    _appliedSubtitleOutlineColor = resolvedOutlineColor;
    _appliedSubtitleOutlineSize = outline;
    _appliedSubtitleStripSdh = stripSdh;
}

- (void)syncSubtitleTrackOverride {
    if (!_mpv) return;
    std::lock_guard<std::mutex> styleLock(_subtitleStyleMutex);
    if (!_hasAppliedSubtitleStyle) return;
    [self syncSubtitleTrackOverrideLocked:NO];
}

- (BOOL)syncSubtitleTrackOverrideLocked:(BOOL)force {
    if (!_mpv) return NO;
    NSString *subCodec = [[[self stringProperty:"current-tracks/sub/codec" fallback:@""]
        stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet] lowercaseString];
    BOOL isAss = [subCodec isEqualToString:@"ass"] || [subCodec isEqualToString:@"ssa"];
    double assScale = _appliedSubtitleFontSize / 54.0;
    NSString *assOverride = !isAss
        ? @"no"
        : (!_appliedSubtitleUseLibass ? @"force" : (fabs(assScale - 1.0) <= 0.001 ? @"no" : @"scale"));
    double effectiveScale = [assOverride isEqualToString:@"scale"] ? assScale : 1.0;
    int64_t effectivePosition = [assOverride isEqualToString:@"scale"] ? 100 : _appliedSubtitleRawPosition;
    NSString *styleOverride = [assOverride isEqualToString:@"force"]
        ? (_appliedSubtitleBold ? @"Bold=1" : @"Bold=0")
        : @"";

    BOOL overrideChanged = force || ![_appliedSubtitleAssOverride isEqualToString:assOverride];
    BOOL styleOverrideChanged = force || overrideChanged || ![_appliedSubtitleAssStyleOverride isEqualToString:styleOverride];
    BOOL scaleChanged = force || _appliedSubtitleScale != effectiveScale;
    BOOL positionChanged = force || _appliedSubtitlePosition != effectivePosition;

    if (overrideChanged) {
        [self setStringProperty:"sub-ass-override" value:assOverride];
    }
    if (styleOverrideChanged) {
        const char *styleOverridesCommand[] = {
            "change-list",
            "sub-ass-style-overrides",
            styleOverride.length == 0 ? "clr" : "set",
            styleOverride.length == 0 ? "" : styleOverride.UTF8String,
            NULL
        };
        mpv_command(_mpv, styleOverridesCommand);
    }
    if (scaleChanged) {
        mpv_set_property(_mpv, "sub-scale", MPV_FORMAT_DOUBLE, &effectiveScale);
    }
    if (positionChanged) {
        mpv_set_property(_mpv, "sub-pos", MPV_FORMAT_INT64, &effectivePosition);
    }

    _appliedSubtitleAssOverride = assOverride;
    _appliedSubtitleAssStyleOverride = styleOverride;
    _appliedSubtitleScale = effectiveScale;
    _appliedSubtitlePosition = effectivePosition;
    return overrideChanged;
}

- (double)doubleProperty:(const char *)name fallback:(double)fallback {
    if (!_mpv) return fallback;
    double value = fallback;
    if (mpv_get_property(_mpv, name, MPV_FORMAT_DOUBLE, &value) < 0) {
        return fallback;
    }
    return value;
}

- (long long)int64Property:(const char *)name fallback:(long long)fallback {
    if (!_mpv) return fallback;
    int64_t value = fallback;
    if (mpv_get_property(_mpv, name, MPV_FORMAT_INT64, &value) < 0) {
        return fallback;
    }
    return value;
}

- (BOOL)flagProperty:(const char *)name fallback:(BOOL)fallback {
    if (!_mpv) return fallback;
    int flag = fallback ? 1 : 0;
    if (mpv_get_property(_mpv, name, MPV_FORMAT_FLAG, &flag) < 0) {
        return fallback;
    }
    return flag != 0;
}

- (NSString *)stringProperty:(const char *)name fallback:(NSString *)fallback {
    if (!_mpv) return fallback ?: @"";
    char *value = nullptr;
    if (mpv_get_property(_mpv, name, MPV_FORMAT_STRING, &value) < 0 || !value) {
        return fallback ?: @"";
    }
    NSString *result = [NSString stringWithUTF8String:value] ?: (fallback ?: @"");
    mpv_free(value);
    return result;
}

- (void)setStringProperty:(const char *)name value:(NSString *)value {
    if (!_mpv) return;
    mpv_set_property_string(_mpv, name, (value ?: @"").UTF8String);
}

- (void)command:(NSArray<NSString *> *)args {
    if (!_mpv || args.count == 0) return;
    std::vector<const char *> cargs;
    cargs.reserve(args.count + 1);
    for (NSString *arg in args) {
        cargs.push_back((arg ?: @"").UTF8String);
    }
    cargs.push_back(nullptr);
    mpv_command(_mpv, cargs.data());
}

- (void)removeExternalSubtitleTracks {
    long long count = [self int64Property:"track-list/count" fallback:0];
    if (count <= 0) return;
    for (long long index = count - 1; index >= 0; index--) {
        NSString *typeKey = [NSString stringWithFormat:@"track-list/%lld/type", index];
        NSString *externalKey = [NSString stringWithFormat:@"track-list/%lld/external", index];
        NSString *idKey = [NSString stringWithFormat:@"track-list/%lld/id", index];
        NSString *type = [self stringProperty:typeKey.UTF8String fallback:@""];
        BOOL external = [self flagProperty:externalKey.UTF8String fallback:NO];
        if ([type isEqualToString:@"sub"] && external) {
            long long trackId = [self int64Property:idKey.UTF8String fallback:-1];
            if (trackId >= 0) {
                [self command:@[@"sub-remove", [NSString stringWithFormat:@"%lld", trackId]]];
            }
        }
    }
}

- (NSString *)tracksJsonForType:(NSString *)wantedType {
    if (!_mpv) return @"[]";
    NSMutableArray<NSDictionary *> *tracks = [NSMutableArray array];
    long long count = [self int64Property:"track-list/count" fallback:0];
    int logicalIndex = 0;

    for (long long index = 0; index < count; index++) {
        NSString *prefix = [NSString stringWithFormat:@"track-list/%lld", index];
        NSString *type = [self stringProperty:[[prefix stringByAppendingString:@"/type"] UTF8String] fallback:@""];
        if (![type isEqualToString:wantedType]) {
            continue;
        }

        long long trackId = [self int64Property:[[prefix stringByAppendingString:@"/id"] UTF8String] fallback:logicalIndex + 1];
        NSString *title = [self trackStringAtIndex:index field:@"title"];
        NSString *language = [self trackStringAtIndex:index field:@"lang"];
        NSString *codec = [self trackStringAtIndex:index field:@"codec"];
        NSString *decoderDescription = [self trackStringAtIndex:index field:@"decoder-desc"];
        NSString *channels = [self trackStringAtIndex:index field:@"demux-channels"];
        long long channelCount = [self int64Property:[[prefix stringByAppendingString:@"/demux-channel-count"] UTF8String] fallback:0];
        BOOL selected = [self flagProperty:[[prefix stringByAppendingString:@"/selected"] UTF8String] fallback:NO];
        BOOL forced = [self flagProperty:[[prefix stringByAppendingString:@"/forced"] UTF8String] fallback:NO];
        NSString *label = [self formatTrackTitleWithType:type
                                                   index:logicalIndex
                                                   title:title
                                                language:language
                                                   codec:codec
                                      decoderDescription:decoderDescription
                                                channels:channels
                                            channelCount:(int)channelCount];
        [tracks addObject:@{
            @"index": @(logicalIndex),
            @"id": [NSString stringWithFormat:@"%lld", trackId],
            @"label": label ?: @"",
            @"language": language ?: @"",
            @"externalFilename": [self trackStringAtIndex:index field:@"external-filename"] ?: @"",
            @"codec": codec ?: @"",
            @"selected": @(selected),
            @"forced": @(forced),
        }];
        logicalIndex += 1;
    }

    NSData *data = [NSJSONSerialization dataWithJSONObject:tracks options:0 error:nil];
    if (!data) return @"[]";
    return [[NSString alloc] initWithData:data encoding:NSUTF8StringEncoding] ?: @"[]";
}

- (NSString *)trackStringAtIndex:(long long)index field:(NSString *)field {
    NSString *key = [NSString stringWithFormat:@"track-list/%lld/%@", index, field];
    return [[self stringProperty:key.UTF8String fallback:@""] stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
}

- (NSString *)formatTrackTitleWithType:(NSString *)type
                                 index:(int)index
                                 title:(NSString *)title
                              language:(NSString *)language
                                 codec:(NSString *)codec
                    decoderDescription:(NSString *)decoderDescription
                              channels:(NSString *)channels
                          channelCount:(int)channelCount {
    NSString *base = [self ifNotBlank:title]
        ?: [self localizedLanguageName:language]
        ?: ([type isEqualToString:@"sub"]
            ? [NSString stringWithFormat:@"Subtitle %d", index + 1]
            : [NSString stringWithFormat:@"Track %d", index + 1]);
    NSString *codecName = [type isEqualToString:@"sub"]
        ? nil
        : ([self codecDisplayName:codec] ?: [self codecDisplayName:decoderDescription]);
    NSString *channelName = [type isEqualToString:@"audio"]
        ? [self channelLayoutNameWithChannels:channels channelCount:channelCount]
        : nil;
    NSMutableArray<NSString *> *details = [NSMutableArray array];
    for (NSString *detail in @[channelName ?: @"", codecName ?: @""]) {
        if (detail.length == 0) continue;
        if ([base rangeOfString:detail options:NSCaseInsensitiveSearch].location == NSNotFound) {
            [details addObject:detail];
        }
    }
    return details.count == 0
        ? base
        : [NSString stringWithFormat:@"%@ (%@)", base, [details componentsJoinedByString:@", "]];
}

- (NSString *)ifNotBlank:(NSString *)value {
    NSString *trimmed = [(value ?: @"") stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
    return trimmed.length == 0 ? nil : trimmed;
}

- (NSString *)localizedLanguageName:(NSString *)languageCode {
    NSString *code = [self ifNotBlank:languageCode];
    if (!code) return nil;
    return [[NSLocale currentLocale] displayNameForKey:NSLocaleLanguageCode value:code] ?: code;
}

- (NSString *)channelLayoutNameWithChannels:(NSString *)channels channelCount:(int)channelCount {
    NSString *normalized = [self ifNotBlank:channels];
    if (normalized && ![normalized.lowercaseString hasPrefix:@"unknown"]) {
        NSString *lower = normalized.lowercaseString;
        if ([lower isEqualToString:@"mono"]) return @"Mono";
        if ([lower isEqualToString:@"stereo"]) return @"Stereo";
        return normalized;
    }
    switch (channelCount) {
        case 1: return @"Mono";
        case 2: return @"Stereo";
        case 6: return @"5.1";
        case 8: return @"7.1";
        default:
            return channelCount > 0 ? [NSString stringWithFormat:@"%dch", channelCount] : nil;
    }
}

- (NSString *)codecDisplayName:(NSString *)value {
    NSString *raw = [self ifNotBlank:value];
    if (!raw) return nil;
    NSString *codec = raw.lowercaseString;
    if ([codec containsString:@"eac3"] || [codec containsString:@"e-ac-3"] || [codec containsString:@"e ac-3"]) {
        return ([codec containsString:@"joc"] || [codec containsString:@"atmos"]) ? @"E-AC-3-JOC" : @"E-AC-3";
    }
    if ([codec containsString:@"truehd"] || [codec containsString:@"true hd"]) return @"TrueHD";
    if ([codec containsString:@"ac3"] || [codec containsString:@"ac-3"]) return @"AC-3";
    if ([codec containsString:@"dts-hd"] || [codec containsString:@"dtshd"] || [codec containsString:@"dts hd"]) return @"DTS-HD";
    if ([codec containsString:@"dts"] || [codec isEqualToString:@"dca"]) return @"DTS";
    if ([codec containsString:@"aac"]) return @"AAC";
    if ([codec containsString:@"mp3"] || [codec containsString:@"mpeg audio"]) return @"MP3";
    if ([codec containsString:@"mp2"]) return @"MP2";
    if ([codec containsString:@"opus"]) return @"Opus";
    if ([codec containsString:@"vorbis"]) return @"Vorbis";
    if ([codec containsString:@"flac"]) return @"FLAC";
    if ([codec containsString:@"alac"]) return @"ALAC";
    if ([codec containsString:@"pcm"] || [codec containsString:@"wav"]) return @"WAV";
    if ([codec containsString:@"amr_wb"] || [codec containsString:@"amr-wb"]) return @"AMR-WB";
    if ([codec containsString:@"amr_nb"] || [codec containsString:@"amr-nb"]) return @"AMR-NB";
    if ([codec containsString:@"amr"]) return @"AMR";
    if ([codec containsString:@"iamf"]) return @"IAMF";
    if ([codec containsString:@"mpegh"] || [codec containsString:@"mpeg-h"]) return @"MPEG-H";
    if ([codec containsString:@"pgs"] || [codec containsString:@"hdmv"]) return @"PGS";
    if ([codec containsString:@"subrip"] || [codec isEqualToString:@"srt"]) return @"SRT";
    if ([codec containsString:@"ass"] || [codec containsString:@"ssa"]) return @"SSA";
    if ([codec containsString:@"webvtt"] || [codec isEqualToString:@"vtt"]) return @"VTT";
    if ([codec containsString:@"ttml"]) return @"TTML";
    if ([codec containsString:@"mov_text"] || [codec containsString:@"tx3g"]) return @"TX3G";
    if ([codec containsString:@"dvb"]) return @"DVB";
    return raw;
}

- (void)handleScriptMessage:(NSDictionary *)message {
    NSString *type = message[@"type"];
    if (![type isKindOfClass:[NSString class]]) {
        return;
    }

    id rawValue = message[@"value"];
    NSNumber *value = [rawValue isKindOfClass:[NSNumber class]] ? rawValue : nil;
    if ([type isEqualToString:@"controlsReady"]) {
        _controlsWebReady = YES;
        [self flushPendingControlsJsonIfReady];
        [self syncControls];
        return;
    }
    if ([type isEqualToString:@"selectSubtitleTrack"] && value) {
        [self enqueueMpvBlock:^(mpv_handle *) {
            [self selectSubtitleTrackId:(int)llround(value.doubleValue)];
        }];
        return;
    }
    if ([type isEqualToString:@"setPlaybackState"] || [type isEqualToString:@"setPlaybackStateQuiet"]) {
        BOOL shouldPlay = value && value.doubleValue >= 0.5;
        if (shouldPlay && [self isEnded]) {
            [self seekToMilliseconds:0];
        }
        [self setPaused:!shouldPlay];
        if (_eventSink && _eventMethod) {
            [self sendPlayerEvent:type value:shouldPlay ? 1.0 : 0.0];
        }
        return;
    }
    if ([type isEqualToString:@"toggleFullscreen"]) {
        [self beginFullscreenTransitionWithReason:@"control-toggle"];
    }
    if ([type isEqualToString:@"dragWindow"]) {
        [self beginWindowTrackingWithEdge:0];
        return;
    }
    if ([type isEqualToString:@"resizeWindow"] && value) {
        NSInteger edge = (NSInteger)llround(value.doubleValue);
        if (edge >= 10 && edge <= 17) {
            [self beginWindowTrackingWithEdge:edge];
        }
        return;
    }

    if (_eventSink && _eventMethod) {
        [self sendPlayerEvent:type value:value ? value.doubleValue : 0.0];
        return;
    }

    if ([type isEqualToString:@"toggle"]) {
        [self setPaused:![self isPaused]];
        [self syncControls];
    } else if ([type isEqualToString:@"seekPercent"]) {
        double duration = _cachedDurationSeconds.load();
        if (duration > 0.0 && value) {
            [self seekToMilliseconds:(long long)llround(duration * value.doubleValue * 1000.0)];
        }
    } else if ([type isEqualToString:@"scrubFinish"] && value) {
        [self seekToMilliseconds:(long long)llround(value.doubleValue)];
    }
}

- (NSEvent *)handlePlayerKeyEvent:(NSEvent *)event {
    if (event.type == NSEventTypeKeyDown && _controlsWebReady && event.window &&
        event.window == _webView.window && event.window.firstResponder == _webView) {
        NSString *characters = event.charactersIgnoringModifiers;
        unichar key = characters.length == 1 ? [characters characterAtIndex:0] : 0;
        if (key >= NSUpArrowFunctionKey && key <= NSRightArrowFunctionKey) {
            [_webView keyDown:event];
            return nil;
        }
    }
    if (event.type != NSEventTypeSystemDefined || event.subtype != NX_SUBTYPE_AUX_CONTROL_BUTTONS) {
        return event;
    }

    NSInteger data = event.data1;
    int keyCode = (int)((data & 0xFFFF0000) >> 16);
    NSString *eventType = nil;
    switch (keyCode) {
        case NX_KEYTYPE_PLAY:
            eventType = @"keyboardToggle";
            break;
        case NX_KEYTYPE_NEXT:
            eventType = @"mediaNext";
            break;
        case NX_KEYTYPE_FAST:
            eventType = @"keyboardSeekForward";
            break;
        case NX_KEYTYPE_PREVIOUS:
            eventType = @"mediaPrevious";
            break;
        case NX_KEYTYPE_REWIND:
            eventType = @"keyboardSeekBack";
            break;
        default:
            break;
    }
    if (!eventType) {
        return event;
    }

    if (!NSApp.isActive || !_allowsRemoteCommands) {
        return event;
    }
    MpvWebPlayer *currentOwner = gRemoteCommandOwner;
    if (currentOwner != nil && currentOwner != self) {
        return event;
    }

    int keyFlags = (int)(data & 0x0000FFFF);
    int keyState = (keyFlags & 0x0000FF00) >> 8;
    BOOL isKeyDown = keyState == 0x0A;
    BOOL isRepeat = (keyFlags & 0x1) != 0;
    if (isKeyDown && !isRepeat && !_remoteCommandsActive) {
        [self dispatchMediaKeyPlayerEvent:eventType];
    }
    return nil;
}

- (void)setRemoteCommandsEnabled:(BOOL)enabled {
    _allowsRemoteCommands = enabled;
    if (enabled) {
        [self activateRemoteCommands];
    } else {
        [self deactivateRemoteCommands];
    }
}

// Registers with the system's now-playing infrastructure so macOS (rcd) routes
// hardware media keys here instead of launching the default media app (Music).
// Only one player instance owns remote command registration at a time, and its
// handlers are removed individually so another player shutting down never clears them.
- (void)activateRemoteCommands {
    if (!_allowsRemoteCommands || _remoteCommandsActive) {
        return;
    }
    MpvWebPlayer *currentOwner = gRemoteCommandOwner;
    if (currentOwner != nil && currentOwner != self) {
        return;
    }
    gRemoteCommandOwner = self;
    _remoteCommandsActive = YES;
    __weak MpvWebPlayer *weakSelf = self;
    MPRemoteCommandCenter *center = [MPRemoteCommandCenter sharedCommandCenter];
    center.togglePlayPauseCommand.enabled = YES;
    _toggleCommandTarget = [center.togglePlayPauseCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event) {
        dispatch_async(dispatch_get_main_queue(), ^{
            MpvWebPlayer *strongSelf = weakSelf;
            if (!strongSelf || !strongSelf->_remoteCommandsActive || !strongSelf->_mpv || gRemoteCommandOwner != strongSelf) return;
            [strongSelf dispatchMediaKeyPlayerEvent:@"keyboardToggle"];
        });
        return MPRemoteCommandHandlerStatusSuccess;
    }];

    center.playCommand.enabled = YES;
    _playCommandTarget = [center.playCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event) {
        dispatch_async(dispatch_get_main_queue(), ^{
            MpvWebPlayer *strongSelf = weakSelf;
            if (!strongSelf || !strongSelf->_remoteCommandsActive || !strongSelf->_mpv || gRemoteCommandOwner != strongSelf) return;
            [strongSelf dispatchMediaKeyPlayerEvent:@"mediaPlay"];
        });
        return MPRemoteCommandHandlerStatusSuccess;
    }];

    center.pauseCommand.enabled = YES;
    _pauseCommandTarget = [center.pauseCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event) {
        dispatch_async(dispatch_get_main_queue(), ^{
            MpvWebPlayer *strongSelf = weakSelf;
            if (!strongSelf || !strongSelf->_remoteCommandsActive || !strongSelf->_mpv || gRemoteCommandOwner != strongSelf) return;
            [strongSelf dispatchMediaKeyPlayerEvent:@"mediaPause"];
        });
        return MPRemoteCommandHandlerStatusSuccess;
    }];

    center.nextTrackCommand.enabled = YES;
    _nextCommandTarget = [center.nextTrackCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event) {
        dispatch_async(dispatch_get_main_queue(), ^{
            MpvWebPlayer *strongSelf = weakSelf;
            if (!strongSelf || !strongSelf->_remoteCommandsActive || !strongSelf->_mpv || gRemoteCommandOwner != strongSelf) return;
            [strongSelf dispatchMediaKeyPlayerEvent:@"mediaNext"];
        });
        return MPRemoteCommandHandlerStatusSuccess;
    }];

    center.previousTrackCommand.enabled = YES;
    _previousCommandTarget = [center.previousTrackCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event) {
        dispatch_async(dispatch_get_main_queue(), ^{
            MpvWebPlayer *strongSelf = weakSelf;
            if (!strongSelf || !strongSelf->_remoteCommandsActive || !strongSelf->_mpv || gRemoteCommandOwner != strongSelf) return;
            [strongSelf dispatchMediaKeyPlayerEvent:@"mediaPrevious"];
        });
        return MPRemoteCommandHandlerStatusSuccess;
    }];

    center.changePlaybackPositionCommand.enabled = YES;
    _changePositionCommandTarget = [center.changePlaybackPositionCommand addTargetWithHandler:^MPRemoteCommandHandlerStatus(MPRemoteCommandEvent *event) {
        if (![event isKindOfClass:[MPChangePlaybackPositionCommandEvent class]]) {
            return MPRemoteCommandHandlerStatusCommandFailed;
        }
        double requestedSeconds = fmax(0.0, ((MPChangePlaybackPositionCommandEvent *)event).positionTime);
        long long targetMs = (long long)llround(requestedSeconds * 1000.0);
        dispatch_async(dispatch_get_main_queue(), ^{
            MpvWebPlayer *strongSelf = weakSelf;
            if (!strongSelf || !strongSelf->_remoteCommandsActive || !strongSelf->_mpv || gRemoteCommandOwner != strongSelf) return;
            [strongSelf dispatchMediaSeekToMilliseconds:targetMs];
        });
        return MPRemoteCommandHandlerStatusSuccess;
    }];

    _nowPlayingMetadataDirty = YES;
    [self pushCurrentNowPlayingInfoFromCache];
}

- (void)deactivateRemoteCommands {
    if (!_remoteCommandsActive) {
        return;
    }
    _remoteCommandsActive = NO;
    MPRemoteCommandCenter *center = [MPRemoteCommandCenter sharedCommandCenter];
    if (_toggleCommandTarget) {
        [center.togglePlayPauseCommand removeTarget:_toggleCommandTarget];
        _toggleCommandTarget = nil;
    }
    center.togglePlayPauseCommand.enabled = NO;
    if (_playCommandTarget) {
        [center.playCommand removeTarget:_playCommandTarget];
        _playCommandTarget = nil;
    }
    center.playCommand.enabled = NO;
    if (_pauseCommandTarget) {
        [center.pauseCommand removeTarget:_pauseCommandTarget];
        _pauseCommandTarget = nil;
    }
    center.pauseCommand.enabled = NO;
    if (_nextCommandTarget) {
        [center.nextTrackCommand removeTarget:_nextCommandTarget];
        _nextCommandTarget = nil;
    }
    center.nextTrackCommand.enabled = NO;
    if (_previousCommandTarget) {
        [center.previousTrackCommand removeTarget:_previousCommandTarget];
        _previousCommandTarget = nil;
    }
    center.previousTrackCommand.enabled = NO;
    if (_changePositionCommandTarget) {
        [center.changePlaybackPositionCommand removeTarget:_changePositionCommandTarget];
        _changePositionCommandTarget = nil;
    }
    center.changePlaybackPositionCommand.enabled = NO;

    // The instance that reaches here is the registered owner. Clear Now Playing,
    // then drop ownership so the next player can register on the shared center.
    MPNowPlayingInfoCenter *info = [MPNowPlayingInfoCenter defaultCenter];
    info.playbackState = MPNowPlayingPlaybackStateStopped;
    info.nowPlayingInfo = nil;
    if (gRemoteCommandOwner == self) {
        gRemoteCommandOwner = nil;
    }
    _lastNowPlayingTitle = nil;
    _lastNowPlayingPaused = YES;
    _lastNowPlayingDuration = 0.0;
    _lastNowPlayingPosition = 0.0;
    _lastNowPlayingSpeed = 1.0;
    _nowPlayingMetadataDirty = NO;
    _nowPlayingArtwork = nil;
    _nowPlayingArtworkUrl = nil;
    _nowPlayingTitleOverride = nil;
    _nowPlayingSubtitle = nil;
}

- (void)setNowPlayingArtworkUrlString:(NSString *)urlString {
    NSString *cleaned = [urlString ?: @"" stringByTrimmingCharactersInSet:[NSCharacterSet whitespaceAndNewlineCharacterSet]];
    if ([cleaned isEqualToString:_nowPlayingArtworkUrl ?: @""]) {
        return;
    }
    _nowPlayingArtworkUrl = cleaned;
    _nowPlayingArtwork = nil;
    // Remote pictures are reduced to a data URL before they reach here. Opening the address
    // from native code would skip the destination check.
    NSData *data = NuvioArtworkData(cleaned);
    NSImage *image = data ? [[NSImage alloc] initWithData:data] : nil;
    if (image && image.size.width > 0.0 && image.size.height > 0.0) {
        _nowPlayingArtwork = [[MPMediaItemArtwork alloc] initWithBoundsSize:image.size
            requestHandler:^NSImage *(CGSize size) { return image; }];
    }
    _nowPlayingMetadataDirty = YES;
    [self pushCurrentNowPlayingInfoFromCache];
}

// Title/subtitle come from the app's own metadata (show name, "S1E4 - Episode")
// rather than mpv's media-title, which for streams is just the file name.
- (void)setNowPlayingTitle:(NSString *)title subtitle:(NSString *)subtitle artworkUrl:(NSString *)artworkUrl {
    NSString *cleanTitle = title ?: @"";
    NSString *cleanSubtitle = subtitle ?: @"";
    BOOL metadataChanged = ![cleanTitle isEqualToString:_nowPlayingTitleOverride ?: @""]
        || ![cleanSubtitle isEqualToString:_nowPlayingSubtitle ?: @""];
    if (metadataChanged) {
        _nowPlayingTitleOverride = cleanTitle;
        _nowPlayingSubtitle = cleanSubtitle;
        _nowPlayingMetadataDirty = YES;
    }
    [self setNowPlayingArtworkUrlString:artworkUrl];
    if (metadataChanged) {
        [self pushCurrentNowPlayingInfoFromCache];
    }
}

- (void)pushCurrentNowPlayingInfoFromCache {
    if (!_remoteCommandsActive) {
        return;
    }
    if (!NSThread.isMainThread) {
        __weak MpvWebPlayer *weakSelf = self;
        dispatch_async(dispatch_get_main_queue(), ^{
            [weakSelf pushCurrentNowPlayingInfoFromCache];
        });
        return;
    }
    double duration = fmax(0.0, _cachedDurationSeconds.load());
    double position = fmax(0.0, [self estimatedPositionSeconds]);
    BOOL paused = _cachedPaused.load();
    double speed = fmax(0.25, _cachedSpeed.load());
    _nowPlayingMetadataDirty = YES;
    [self updateNowPlayingWithTitle:_lastNowPlayingTitle
                           duration:duration
                           position:position
                             paused:paused
                            loading:_cachedLoading.load()
                              speed:speed];
}

- (void)pushNowPlayingArtwork {
    if (!_remoteCommandsActive || gRemoteCommandOwner != self) {
        return;
    }
    [self pushCurrentNowPlayingInfoFromCache];
}

- (void)updateNowPlayingWithTitle:(NSString *)title
                         duration:(double)duration
                         position:(double)position
                           paused:(BOOL)paused
                          loading:(BOOL)loading
                            speed:(double)speed {
    double effectiveRate = (paused || loading) ? 0.0 : speed;
    if (!_remoteCommandsActive || gRemoteCommandOwner != self) {
        _lastNowPlayingRate = effectiveRate;
        return;
    }
    // The system extrapolates elapsed time from rate, so only push an update on
    // a real change (state, buffering rate, title, duration, speed, or a seek).
    NSTimeInterval now = NSDate.timeIntervalSinceReferenceDate;
    double expectedPosition = _lastNowPlayingPosition
        + (now - _lastNowPlayingPushedAt) * _lastNowPlayingRate;
    BOOL seeked = fabs(position - expectedPosition) > 3.0;
    NSString *displayTitle = (_nowPlayingTitleOverride.length > 0) ? _nowPlayingTitleOverride : title;
    BOOL changed = _nowPlayingMetadataDirty
        || paused != _lastNowPlayingPaused
        || fabs(effectiveRate - _lastNowPlayingRate) > 0.01
        || fabs(duration - _lastNowPlayingDuration) > 0.5
        || fabs(speed - _lastNowPlayingSpeed) > 0.01
        || seeked
        || (displayTitle && ![displayTitle isEqualToString:_lastNowPlayingTitle ?: @""]);
    if (!changed) {
        return;
    }
    _nowPlayingMetadataDirty = NO;
    _lastNowPlayingPaused = paused;
    _lastNowPlayingDuration = duration;
    _lastNowPlayingPosition = fmax(0.0, position);
    _lastNowPlayingSpeed = speed;
    _lastNowPlayingRate = effectiveRate;
    _lastNowPlayingTitle = displayTitle;
    _lastNowPlayingPushedAt = now;
    NSMutableDictionary *nowPlaying = [NSMutableDictionary dictionary];
    nowPlaying[MPNowPlayingInfoPropertyMediaType] = @(MPNowPlayingInfoMediaTypeVideo);
    nowPlaying[MPMediaItemPropertyTitle] = (displayTitle.length > 0) ? displayTitle : @"Nuvio";
    if (_nowPlayingSubtitle.length > 0) {
        nowPlaying[MPMediaItemPropertyArtist] = _nowPlayingSubtitle;
    }
    if (duration > 0.0) {
        nowPlaying[MPMediaItemPropertyPlaybackDuration] = @(duration);
    }
    nowPlaying[MPNowPlayingInfoPropertyElapsedPlaybackTime] = @(fmax(0.0, position));
    nowPlaying[MPNowPlayingInfoPropertyPlaybackRate] = @(effectiveRate);
    if (_nowPlayingArtwork) {
        nowPlaying[MPMediaItemPropertyArtwork] = _nowPlayingArtwork;
    }
    MPNowPlayingInfoCenter *info = [MPNowPlayingInfoCenter defaultCenter];
    info.nowPlayingInfo = nowPlaying;
    info.playbackState = paused ? MPNowPlayingPlaybackStatePaused : MPNowPlayingPlaybackStatePlaying;
}

- (void)dispatchMediaSeekToMilliseconds:(long long)positionMs {
    long long clampedMs = positionMs > 0 ? positionMs : 0;
    if (_eventSink && _eventMethod) {
        [self storeCachedPosition:(double)clampedMs / 1000.0 at:CACurrentMediaTime()];
        _nowPlayingMetadataDirty = YES;
        [self pushCurrentNowPlayingInfoFromCache];
        [self sendPlayerEvent:@"scrubFinish" value:(double)clampedMs];
        return;
    }
    [self seekToMilliseconds:clampedMs];
    [self syncControls];
}

- (double)activeSyncTimerIntervalSecondsForTest {
    return _activeSyncTimerInterval.load();
}

- (BOOL)attemptedInitialFocusForTest {
    return _attemptedInitialFocus;
}

- (double)lastNowPlayingRateForTest {
    return _lastNowPlayingRate;
}

- (void)dispatchMediaKeyPlayerEvent:(NSString *)type {
    if ([type isEqualToString:@"mediaPlay"] || [type isEqualToString:@"mediaPause"]) {
        BOOL shouldPlay = [type isEqualToString:@"mediaPlay"];
        if (shouldPlay && [self isEnded]) {
            [self seekToMilliseconds:0];
        }
        [self setPaused:!shouldPlay];
        [self syncControls];
        if (_eventSink && _eventMethod) {
            [self sendPlayerEvent:type value:shouldPlay ? 1.0 : 0.0];
        }
        return;
    }

    if (_eventSink && _eventMethod) {
        [self sendPlayerEvent:type value:0.0];
        return;
    }

    if ([type isEqualToString:@"keyboardToggle"]) {
        if ([self isEnded]) {
            [self seekToMilliseconds:0];
            [self setPaused:NO];
        } else {
            [self setPaused:![self isPaused]];
        }
        [self syncControls];
    } else if ([type isEqualToString:@"keyboardSeekForward"] || [type isEqualToString:@"mediaNext"]) {
        [self seekByMilliseconds:10 * 1000];
        [self syncControls];
    } else if ([type isEqualToString:@"keyboardSeekBack"] || [type isEqualToString:@"mediaPrevious"]) {
        [self seekByMilliseconds:-10 * 1000];
        [self syncControls];
    }
}

@end

static void runOnMainSync(dispatch_block_t block) {
    if ([NSThread isMainThread]) {
        block();
    } else {
        dispatch_sync(dispatch_get_main_queue(), block);
    }
}

static void runOnMainAsync(dispatch_block_t block) {
    if ([NSThread isMainThread]) {
        block();
    } else {
        dispatch_async(dispatch_get_main_queue(), block);
    }
}

static void throwJavaError(JNIEnv *env, NSString *message) {
    jclass exceptionClass = env->FindClass("java/lang/IllegalStateException");
    if (exceptionClass) {
        env->ThrowNew(exceptionClass, message.UTF8String);
    }
}

static std::string jstringToString(JNIEnv *env, jstring value) {
    if (!value) return std::string();
    jsize length = env->GetStringLength(value);
    const jchar *chars = env->GetStringChars(value, nullptr);
    if (!chars) {
        return std::string();
    }
    // Java threads have no autorelease pool of their own: without one here the
    // temporary string and its bytes would stay allocated for the life of the thread.
    @autoreleasepool {
        NSString *string = [NSString stringWithCharacters:(const unichar *)chars length:(NSUInteger)length];
        env->ReleaseStringChars(value, chars);

        NSData *data = [string dataUsingEncoding:NSUTF8StringEncoding];
        if (!data) {
            return std::string();
        }
        std::string result((const char *)data.bytes, data.length);
        return result;
    }
}

static NSArray<NSString *> *jstringArrayToNSArray(JNIEnv *env, jobjectArray values) {
    NSMutableArray<NSString *> *result = [NSMutableArray array];
    if (!values) {
        return result;
    }
    jsize count = env->GetArrayLength(values);
    for (jsize index = 0; index < count; index++) {
        jstring item = (jstring)env->GetObjectArrayElement(values, index);
        std::string value = jstringToString(env, item);
        if (!value.empty()) {
            [result addObject:[NSString stringWithUTF8String:value.c_str()]];
        }
        env->DeleteLocalRef(item);
    }
    return result;
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setMacosWindowFullscreen(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong windowViewPtr,
    jboolean fullscreen
) {
    @autoreleasepool {
    NSView *windowView = (__bridge NSView *)(void *)(intptr_t)windowViewPtr;
    if (!windowView) return;
    BOOL requestedFullscreen = fullscreen == JNI_TRUE;
    runOnMainAsync(^{
        NSWindow *window = windowView.window;
        if (!window) return;
        BOOL isFullscreen = (window.styleMask & NSWindowStyleMaskFullScreen) != 0;
        if (isFullscreen != requestedFullscreen) {
            [window toggleFullScreen:nil];
        }
    });
    }
}


static NSString *NuvioWritePlaybackTrustFile(NSString *pem) {
    if (pem.length == 0) return nil;
    NSString *path = [NSTemporaryDirectory() stringByAppendingPathComponent:
        [NSString stringWithFormat:@"playback-trust-%@.pem", NSUUID.UUID.UUIDString]];
    if (![pem writeToFile:path atomically:YES encoding:NSUTF8StringEncoding error:nil]) {
        return nil;
    }
    return path;
}

static void NuvioDeleteTrustFileOnExit(JNIEnv *env, NSString *path) {
    if (!env || path.length == 0) return;
    jclass fileClass = env->FindClass("java/io/File");
    if (!fileClass || env->ExceptionCheck()) {
        env->ExceptionClear();
        return;
    }
    jmethodID ctor = env->GetMethodID(fileClass, "<init>", "(Ljava/lang/String;)V");
    jmethodID deleteOnExit = env->GetMethodID(fileClass, "deleteOnExit", "()V");
    jstring jpath = env->NewStringUTF(path.UTF8String ?: "");
    if (!ctor || !deleteOnExit || !jpath || env->ExceptionCheck()) {
        env->ExceptionClear();
        if (jpath) env->DeleteLocalRef(jpath);
        env->DeleteLocalRef(fileClass);
        return;
    }
    jobject file = env->NewObject(fileClass, ctor, jpath);
    if (file && !env->ExceptionCheck()) {
        env->CallVoidMethod(file, deleteOnExit);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    env->DeleteLocalRef(jpath);
    if (file) env->DeleteLocalRef(file);
    env->DeleteLocalRef(fileClass);
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_macosVideoApplications(JNIEnv *env, jobject) {
    @autoreleasepool {
        NSMutableOrderedSet<NSURL *> *urls = [NSMutableOrderedSet orderedSet];
        for (NSString *extension in @[@"mp4", @"mkv", @"avi"]) {
            UTType *type = [UTType typeWithFilenameExtension:extension];
            if (type) [urls addObjectsFromArray:[NSWorkspace.sharedWorkspace URLsForApplicationsToOpenContentType:type]];
        }
        NSMutableArray<NSString *> *paths = [NSMutableArray array];
        for (NSURL *url in urls) {
            NSBundle *bundle = [NSBundle bundleWithURL:url];
            NSString *category = bundle.infoDictionary[@"LSApplicationCategoryType"];
            if (category.length && ![category isEqualToString:@"public.app-category.video"]) continue;
            if (![NSFileManager.defaultManager isExecutableFileAtPath:bundle.executablePath]) continue;
            for (NSDictionary *type in bundle.infoDictionary[@"CFBundleDocumentTypes"]) {
                if ([type[@"CFBundleTypeRole"] isEqualToString:@"Viewer"]) {
                    [paths addObject:url.path];
                    break;
                }
            }
        }
        jobjectArray result = env->NewObjectArray((jsize)paths.count, env->FindClass("java/lang/String"), nullptr);
        for (NSUInteger i = 0; i < paths.count; ++i) {
            jstring path = javaStringFromNSString(env, paths[i]);
            env->SetObjectArrayElement(result, (jsize)i, path);
            env->DeleteLocalRef(path);
        }
        return result;
    }
}

static jlong createMacosPlayerHandle(
    JNIEnv *env,
    jlong hostViewPtr,
    jstring sourceUrl,
    jobjectArray headerLines,
    jstring lavfOptions,
    jboolean playWhenReady,
    jlong initialPositionMs,
    jfloat initialProgressFraction,
    jstring controlsPageUrl,
    jint decoderPriority,
    BOOL inMiniPlayer,
    BOOL allowsRemoteCommands,
    BOOL headlessForTest,
    jobject eventSink,
    jstring caFile,
    jstring network,
    jboolean allowUnverified,
    jstring warning
) {
    NSView *hostView = headlessForTest ? nil : (__bridge NSView *)(void *)(intptr_t)hostViewPtr;
    if (!headlessForTest && !hostView) {
        throwJavaError(env, @"Unable to resolve the AWT host NSView for native playback.");
        return 0;
    }

    JavaVM *javaVm = nullptr;
    env->GetJavaVM(&javaVm);
    jobject eventSinkRef = nullptr;
    jmethodID eventMethod = nullptr;
    jmethodID logMethod = nullptr;
    if (eventSink) {
        eventSinkRef = env->NewGlobalRef(eventSink);
        jclass eventSinkClass = env->GetObjectClass(eventSink);
        eventMethod = env->GetMethodID(eventSinkClass, "onPlayerEvent", "(Ljava/lang/String;D)V");
        logMethod = env->GetMethodID(eventSinkClass, "onPlayerLog", "(Ljava/lang/String;ILjava/lang/String;)V");
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            logMethod = nullptr;
        }
        env->DeleteLocalRef(eventSinkClass);
        if (!eventMethod) {
            if (eventSinkRef) {
                env->DeleteGlobalRef(eventSinkRef);
            }
            throwJavaError(env, @"Native player event sink is missing onPlayerEvent(String, Double).");
            return 0;
        }
    }

    std::string source = jstringToString(env, sourceUrl);
    std::string controls = jstringToString(env, controlsPageUrl);
    NSArray<NSString *> *headers = jstringArrayToNSArray(env, headerLines);
    NSString *trustFile = nil;
    NSString *networkKey = nil;
    NSString *trustWarning = nil;
    BOOL resolvedAllowUnverified = allowUnverified == JNI_TRUE;
    if (caFile != nullptr) {
        std::string caPath = jstringToString(env, caFile);
        if (!caPath.empty()) {
            trustFile = [NSString stringWithUTF8String:caPath.c_str()];
            networkKey = [NSString stringWithUTF8String:jstringToString(env, network).c_str()];
            trustWarning = [NSString stringWithUTF8String:jstringToString(env, warning).c_str()];
        }
    }
    if (trustFile.length == 0) {
        NuvioStartPlaybackMonitor();
        NSString *written = NuvioWritePlaybackTrustFile(NuvioSystemTrustPEM());
        if (written.length == 0) {
            if (eventSinkRef) {
                env->DeleteGlobalRef(eventSinkRef);
            }
            throwJavaError(env, @"PLAYBACK_TRUST_SETUP");
            return 0;
        }
        NuvioDeleteTrustFileOnExit(env, written);
        trustFile = written;
        networkKey = NuvioPlaybackNetwork() ?: @"";
        trustWarning = @"";
        resolvedAllowUnverified = NO;
    }
    dispatch_queue_t uiQueue = headlessForTest
        ? dispatch_queue_create("com.nuvio.desktop.player-ui-test", DISPATCH_QUEUE_SERIAL)
        : dispatch_get_main_queue();
    if (headlessForTest && uiQueue) {
        dispatch_queue_set_specific(uiQueue, &kPlayerUiQueueKey, (void *)1, NULL);
    }
    std::string lavf = jstringToString(env, lavfOptions);
    __block MpvWebPlayer *player = nil;
    __block NSString *error = nil;
    dispatch_block_t createBlock = ^{
        @try {
            player = [[MpvWebPlayer alloc]
                initWithHostView:hostView
                    sourceUrl:[NSString stringWithUTF8String:source.c_str()]
                    headerLines:headers
                   playWhenReady:playWhenReady == JNI_TRUE
                initialPositionMs:initialPositionMs
                     controlsUrl:[NSString stringWithUTF8String:controls.c_str()]
                 decoderPriority:decoderPriority
                    inMiniPlayer:inMiniPlayer
            allowsRemoteCommands:allowsRemoteCommands
                 headlessForTest:headlessForTest
                         uiQueue:uiQueue
                          javaVm:javaVm
                       eventSink:eventSinkRef
                     eventMethod:eventMethod
                       logMethod:logMethod
                          caFile:trustFile
                         network:networkKey
                 allowUnverified:resolvedAllowUnverified
                    trustWarning:trustWarning];
        } @catch (NSException *exception) {
            error = exception.reason ?: exception.name;
        }
    };
    if (headlessForTest) {
        dispatch_sync(uiQueue, createBlock);
    } else {
        runOnMainSync(createBlock);
    }

    if (!error) {
        @try {
            [player startPlaybackWithSource:[NSString stringWithUTF8String:source.c_str()]
                          headerLines:headers
                          lavfOptions:[NSString stringWithUTF8String:lavf.c_str()]
                         playWhenReady:playWhenReady == JNI_TRUE
                      initialPositionMs:initialPositionMs
                initialProgressFraction:initialProgressFraction
                       decoderPriority:decoderPriority];
        } @catch (NSException *exception) {
            error = exception.reason ?: exception.name;
        }
    }

    if (error) {
        if (eventSinkRef) {
            env->DeleteGlobalRef(eventSinkRef);
        }
        throwJavaError(env, error);
        return 0;
    }

    return (jlong)(intptr_t)CFBridgingRetain(player);
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_createMac(
    JNIEnv *env,
    jobject /* bridge */,
    jlong hostViewPtr,
    jstring sourceUrl,
    jobjectArray headerLines,
    jstring lavfOptions,
    jboolean playWhenReady,
    jlong initialPositionMs,
    jfloat initialProgressFraction,
    jstring controlsPageUrl,
    jint decoderPriority,
    jboolean /* nvidiaRtxSuperResolutionEnabled */,
    jboolean inMiniPlayer,
    jboolean remoteCommandsEnabled,
    jobject eventSink,
    jstring caFile,
    jstring network,
    jboolean allowUnverified,
    jstring warning
) {
    @autoreleasepool {
    return createMacosPlayerHandle(
        env,
        hostViewPtr,
        sourceUrl,
        headerLines,
        lavfOptions,
        playWhenReady,
        initialPositionMs,
        initialProgressFraction,
        controlsPageUrl,
        decoderPriority,
        inMiniPlayer == JNI_TRUE,
        remoteCommandsEnabled == JNI_TRUE,
        NO,
        eventSink,
        caFile,
        network,
        allowUnverified,
        warning
    );
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_create(
    JNIEnv *env,
    jobject /* bridge */,
    jlong hostViewPtr,
    jstring sourceUrl,
    jobjectArray headerLines,
    jstring lavfOptions,
    jboolean playWhenReady,
    jlong initialPositionMs,
    jfloat initialProgressFraction,
    jstring controlsPageUrl,
    jint decoderPriority,
    jboolean /* nvidiaRtxSuperResolutionEnabled */,
    jboolean /* nvidiaRtxHdrEnabled */,
    jobject eventSink
) {
    @autoreleasepool {
    return createMacosPlayerHandle(
        env,
        hostViewPtr,
        sourceUrl,
        headerLines,
        lavfOptions,
        playWhenReady,
        initialPositionMs,
        initialProgressFraction,
        controlsPageUrl,
        decoderPriority,
        NO,
        YES,
        NO,
        eventSink,
        nullptr,
        nullptr,
        JNI_FALSE,
        nullptr
    );
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_createMacos(
    JNIEnv *env,
    jobject /* bridge */,
    jlong hostViewPtr,
    jstring sourceUrl,
    jobjectArray headerLines,
    jboolean playWhenReady,
    jlong initialPositionMs,
    jstring controlsPageUrl,
    jint decoderPriority,
    jboolean inMiniPlayer,
    jboolean remoteCommandsEnabled,
    jobject eventSink
) {
    @autoreleasepool {
    return createMacosPlayerHandle(
        env,
        hostViewPtr,
        sourceUrl,
        headerLines,
        nullptr,
        playWhenReady,
        initialPositionMs,
        0.0f,
        controlsPageUrl,
        decoderPriority,
        inMiniPlayer == JNI_TRUE,
        remoteCommandsEnabled == JNI_TRUE,
        NO,
        eventSink,
        nullptr,
        nullptr,
        JNI_FALSE,
        nullptr
    );
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_createHeadlessMacosForTest(
    JNIEnv *env,
    jobject /* bridge */,
    jstring sourceUrl,
    jobjectArray headerLines,
    jboolean playWhenReady,
    jlong initialPositionMs,
    jboolean inMiniPlayer,
    jobject eventSink
) {
    @autoreleasepool {
    return createMacosPlayerHandle(
        env,
        0,
        sourceUrl,
        headerLines,
        nullptr,
        playWhenReady,
        initialPositionMs,
        0.0f,
        nullptr,
        2,
        inMiniPlayer == JNI_TRUE,
        NO,
        YES,
        eventSink,
        nullptr,
        nullptr,
        JNI_FALSE,
        nullptr
    );
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_hasRenderedFrameForTest(
    JNIEnv *, jobject, jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return JNI_FALSE;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return [player hasRenderedFrameForTest] ? JNI_TRUE : JNI_FALSE;
    }
}

extern "C" JNIEXPORT jdouble JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_activeSyncTimerIntervalSecondsForTest(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return 0.0;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return [player activeSyncTimerIntervalSecondsForTest];
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_attemptedInitialFocusForTest(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return JNI_FALSE;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    __block BOOL attempted = NO;
    [player runOnUiSync:^{
        attempted = [player attemptedInitialFocusForTest];
    }];
    return attempted ? JNI_TRUE : JNI_FALSE;
    }
}

extern "C" JNIEXPORT jdouble JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_lastNowPlayingRateForTest(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return 0.0;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    __block double rate = 0.0;
    [player runOnUiSync:^{
        rate = [player lastNowPlayingRateForTest];
    }];
    return rate;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setPositionReadFailureForTest(
    JNIEnv *, jobject, jlong handle, jboolean failed
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player setPositionReadFailureForTest:failed == JNI_TRUE];
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_failedPositionPollsForTest(
    JNIEnv *, jobject, jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return 0;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return (jlong)[player failedPositionPollsForTest];
    }
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_controlsSyncQueueCountsForTest(
    JNIEnv *env, jobject, jlong handle
) {
    @autoreleasepool {
    jlong values[2] = {0, 0};
    if (handle != 0) {
        MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
        NSArray<NSNumber *> *counts = [player controlsSyncQueueCountsForTest];
        values[0] = counts[0].longLongValue;
        values[1] = counts[1].longLongValue;
    }
    jlongArray result = env->NewLongArray(2);
    env->SetLongArrayRegion(result, 0, 2, values);
    return result;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_dispose(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge_transfer MpvWebPlayer *)(void *)(intptr_t)handle;
    [player shutdown];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setControlsImage(
    JNIEnv *env, jobject, jlong handle, jstring key, jstring encoded
) {
    @autoreleasepool {
        if (!handle || !key) return;
        NSString *identity = [NSString stringWithUTF8String:jstringToString(env, key).c_str()];
        NSData *data = nil;
        if (encoded) {
            NSString *image = [NSString stringWithUTF8String:jstringToString(env, encoded).c_str()];
            NSString *prefix = @"data:image/png;base64,";
            if ([image hasPrefix:prefix] && image.length < 12 * 1024 * 1024) {
                data = [[NSData alloc] initWithBase64EncodedString:[image substringFromIndex:prefix.length] options:0];
            }
        }
        MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
        [player setControlsImage:identity data:data];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_updateControls(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jstring controlsJson
) {
    @autoreleasepool {
        if (handle == 0) return;
        std::string controls = jstringToString(env, controlsJson);
        MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
        [player updateControlsJson:[NSString stringWithUTF8String:controls.c_str()]];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setNowPlayingMetadata(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jstring title,
    jstring subtitle,
    jstring artworkUrl
) {
    @autoreleasepool {
    if (handle == 0) return;
    std::string titleText = jstringToString(env, title);
    std::string subtitleText = jstringToString(env, subtitle);
    std::string url = jstringToString(env, artworkUrl);
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player setNowPlayingTitle:[NSString stringWithUTF8String:titleText.c_str()]
                          subtitle:[NSString stringWithUTF8String:subtitleText.c_str()]
                        artworkUrl:[NSString stringWithUTF8String:url.c_str()]];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setRemoteCommandsEnabled(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jboolean enabled
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    BOOL allowCommands = enabled == JNI_TRUE;
    [player runOnUiAsync:^{
        [player setRemoteCommandsEnabled:allowCommands];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setMiniPlayerMode(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jboolean inMiniPlayer
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    BOOL miniMode = inMiniPlayer == JNI_TRUE;
    [player runOnUiAsync:^{
        [player applyMiniPlayerMode:miniMode];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_requestFocus(
    JNIEnv *,
    jobject,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player requestFocus];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_beginWindowDrag(
    JNIEnv *, jobject, jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setWindowResizable(
    JNIEnv *, jobject, jlong, jboolean
) {
    @autoreleasepool {
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setWindowAspectRatio(
    JNIEnv *, jobject, jlong windowViewPtr, jfloat ratio
) {
    @autoreleasepool {
    if (windowViewPtr == 0 || !(ratio > 0.0f)) return;
    NSView *view = (__bridge NSView *)(void *)(intptr_t)windowViewPtr;
    runOnMainAsync(^{
        view.window.contentAspectRatio = NSMakeSize(ratio, 1.0);
    });
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_layoutNativeSubviews(
    JNIEnv *, jobject, jlong
) {
    @autoreleasepool {
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_reparentSurfaceNative(
    JNIEnv *, jobject, jlong handle, jlong hostViewPtr
) {
    @autoreleasepool {
    if (handle == 0 || hostViewPtr == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    NSView *hostView = (__bridge NSView *)(void *)(intptr_t)hostViewPtr;
    // AWT can query Java focus while the PiP window becomes key. Its main thread
    // then waits in AWTRunLoopMode for the EDT, which is waiting here. GCD's main
    // queue is not serviced in that mode; schedule the move in AWT's loop too.
    // Keep the move synchronous so the old window is not disposed before it ends.
    [player performSelectorOnMainThread:@selector(reparentSurfaceToHostView:)
                            withObject:hostView
                         waitUntilDone:YES
                                 modes:@[NSRunLoopCommonModes, @"AWTRunLoopMode"]];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setPaused(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jboolean paused
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player setPaused:paused == JNI_TRUE];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_seekTo(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jlong positionMs
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player seekToMilliseconds:positionMs];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_seekBy(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jlong offsetMs
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player seekByMilliseconds:offsetMs];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_seekToForCaptionReplay(
    JNIEnv * /* env */, jobject /* bridge */, jlong handle, jlong positionMs, jlong requestId
) {
    @autoreleasepool {
    if (handle == 0 || requestId <= 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player seekToMilliseconds:positionMs replayId:(uint64_t)requestId];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_seekByForCaptionReplay(
    JNIEnv * /* env */, jobject /* bridge */, jlong handle, jlong offsetMs, jlong requestId
) {
    @autoreleasepool {
    if (handle == 0 || requestId <= 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player seekByMilliseconds:offsetMs replayId:(uint64_t)requestId];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setSpeed(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jfloat speed
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player setSpeed:speed];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_adjustVolume(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jfloat delta
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player adjustVolume:delta];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setVolume(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jfloat level
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player runOnUiAsync:^{
        [player setVolume:level];
    }];
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_durationMs(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return 0;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return [player durationMs];
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_positionMs(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return 0;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return [player positionMs];
    }
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_positionSample(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0 || env == nullptr) return nullptr;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    uint64_t serial = 0;
    uint64_t replayId = 0;
    uint64_t cancelledId = 0;
    BOOL ended = NO;
    jlong position = [player positionMsForSeekSerial:&serial replayId:&replayId cancelledId:&cancelledId ended:&ended];
    jlongArray array = env->NewLongArray(5);
    if (array == nullptr) return nullptr;
    jlong values[5] = { position, (jlong)serial, (jlong)replayId, (jlong)cancelledId, ended ? 1LL : 0LL };
    env->SetLongArrayRegion(array, 0, 5, values);
    return array;
    }
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_bufferedPositionMs(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return 0;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return [player bufferedPositionMs];
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_isLoading(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return JNI_TRUE;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return [player isLoading] ? JNI_TRUE : JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_isEnded(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return JNI_FALSE;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return [player isEnded] ? JNI_TRUE : JNI_FALSE;
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_isPaused(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return JNI_TRUE;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return [player isPaused] ? JNI_TRUE : JNI_FALSE;
    }
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_speed(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return 1.0f;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return (jfloat)[player speed];
    }
}

extern "C" JNIEXPORT jfloat JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_volume(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return 1.0f;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    return (jfloat)[player volume];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setResizeMode(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jint mode
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    runOnMainAsync(^{
        [player setResizeMode:(int)mode];
    });
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_audioTracksJson(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return env->NewStringUTF("[]");
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    NSString *json = [player cachedTracks:NO] ?: @"[]";
    return env->NewStringUTF(json.UTF8String);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_stringProperty(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jstring name
) {
    @autoreleasepool {
        if (handle == 0 || name == nullptr) return env->NewStringUTF("");
        MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
        const char *chars = env->GetStringUTFChars(name, nullptr);
        NSString *value = [player stringProperty:chars fallback:@""];
        env->ReleaseStringUTFChars(name, chars);
        return env->NewStringUTF(value.UTF8String);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_subtitleTracksJson(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return env->NewStringUTF("[]");
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    NSString *json = [player cachedTracks:YES] ?: @"[]";
    return env->NewStringUTF(json.UTF8String);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_selectAudioTrack(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jint trackId
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player selectAudioTrackId:(int)trackId];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setAudioLanguages(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jstring languages
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    NSString *value = [NSString stringWithUTF8String:jstringToString(env, languages).c_str()] ?: @"";
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player setAudioLanguages:value];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_selectSubtitleTrack(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jint trackId
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player selectSubtitleTrackId:(int)trackId];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_confirmSubtitleSelection(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jlong requestId
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player sendPlayerEvent:@"subtitleSelectionConfirmed" value:(double)requestId];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_addSubtitleUrl(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jstring url
) {
    @autoreleasepool {
    if (handle == 0) return;
    std::string subtitleUrl = jstringToString(env, url);
    NSString *nsUrl = [NSString stringWithUTF8String:subtitleUrl.c_str()] ?: @"";
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player addSubtitleUrl:nsUrl];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_addSubtitleTrack(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jstring url,
    jstring title,
    jstring language,
    jboolean select
) {
    @autoreleasepool {
    if (handle == 0) return;
    NSString *nsUrl = [NSString stringWithUTF8String:jstringToString(env, url).c_str()] ?: @"";
    NSString *nsTitle = [NSString stringWithUTF8String:jstringToString(env, title).c_str()] ?: @"";
    NSString *nsLanguage = [NSString stringWithUTF8String:jstringToString(env, language).c_str()] ?: @"";
    BOOL shouldSelect = select == JNI_TRUE;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player addSubtitleTrack:nsUrl title:nsTitle language:nsLanguage select:shouldSelect];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_configureStartupSubtitles(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jobjectArray urls,
    jobjectArray titles,
    jobjectArray languages,
    jint selectedIndex,
    jboolean disableAutoSelect
) {
    @autoreleasepool {
    if (handle == 0) return;
    NSArray<NSString *> *urlList = jstringArrayToNSArray(env, urls);
    NSArray<NSString *> *titleList = jstringArrayToNSArray(env, titles);
    NSArray<NSString *> *langList = jstringArrayToNSArray(env, languages);
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player configureStartupSubtitlesWithUrls:urlList
                                       titles:titleList
                                    languages:langList
                                selectedIndex:(int)selectedIndex
                            disableAutoSelect:disableAutoSelect == JNI_TRUE];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_clearExternalSubtitles(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player removeExternalSubtitles];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_clearExternalSubtitlesAndSelect(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jint trackId
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player removeExternalSubtitlesAndSelect:(int)trackId];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setSubtitleVisible(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jboolean visible
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player setSubtitleVisible:visible == JNI_TRUE];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setSubtitleDelayMs(
    JNIEnv * /* env */,
    jobject /* bridge */,
    jlong handle,
    jint delayMs
) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player setSubtitleDelayMs:(int)delayMs];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_applySubtitleStyle(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jstring textColor,
    jstring backgroundColor,
    jstring outlineColor,
    jfloat outlineSize,
    jboolean bold,
    jfloat fontSize,
    jint subPos,
    jboolean useLibass,
    jboolean stripSdh
) {
    @autoreleasepool {
    if (handle == 0) return;
    std::string text = jstringToString(env, textColor);
    std::string background = jstringToString(env, backgroundColor);
    std::string outline = jstringToString(env, outlineColor);
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player applySubtitleStyleWithTextColor:[NSString stringWithUTF8String:text.c_str()]
                                backgroundColor:[NSString stringWithUTF8String:background.c_str()]
                                    outlineColor:[NSString stringWithUTF8String:outline.c_str()]
                                     outlineSize:(double)outlineSize
                                            bold:bold == JNI_TRUE
                                        fontSize:(double)fontSize
                                          subPos:(int)subPos
                                       useLibass:useLibass == JNI_TRUE
                                        stripSdh:stripSdh == JNI_TRUE];
    }];
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_setSubtitleAppearance(
    JNIEnv *env,
    jobject /* bridge */,
    jlong handle,
    jstring font,
    jstring fontsDir,
    jstring shadowColor,
    jfloat shadowOffset,
    jfloat shadowBlur
) {
    @autoreleasepool {
    if (handle == 0) return;
    std::string fontName = jstringToString(env, font);
    std::string dir = jstringToString(env, fontsDir);
    std::string shadow = jstringToString(env, shadowColor);
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player enqueueMpvBlock:^(mpv_handle * /* mpv */) {
        [player applySubtitleAppearanceWithFont:[NSString stringWithUTF8String:fontName.c_str()]
                                       fontsDir:[NSString stringWithUTF8String:dir.c_str()]
                                    shadowColor:[NSString stringWithUTF8String:shadow.c_str()]
                                   shadowOffset:(double)shadowOffset
                                     shadowBlur:(double)shadowBlur];
    }];
    }
}

// ---------------------------------------------------------------------------
// Frame sampling for finished downloads.
//
// Takes small grey pictures of a local video file with a mpv handle of its own: nothing here
// touches the handle, the render context or any other state of the player. The picture is drawn
// by the software renderer (no OpenGL, no window), so it can run on any thread while a video
// plays elsewhere. Every failure ends as "could not look" or "no picture here", never a crash.
// ---------------------------------------------------------------------------

namespace {

constexpr int kSampleSide = 32;
constexpr int kSamplePixels = kSampleSide * kSampleSide;
/** How far before the asked time the shown frame may be and still count as the picture there. */
constexpr double kMaxSeekShortfallSeconds = 1.5;
constexpr size_t kSampleStride = kSampleSide * 4;

using SamplerClock = std::chrono::steady_clock;

enum class GrabResult { Picture, NoPicture, GaveUp };

static void samplerUpdateCallback(void *context) {
    // Called on an mpv thread: only set a flag, never call into mpv.
    if (context) static_cast<std::atomic<bool> *>(context)->store(true);
}

/** Numeric formatting for this calling thread only, restored on every return and exception. */
class SampleNumericLocale {
public:
    SampleNumericLocale() {
        if (!ensurePlayerNumericLocale()) return;
        locale_ = newlocale(LC_NUMERIC_MASK, "C", nullptr);
        if (locale_) previous_ = uselocale(locale_);
    }
    ~SampleNumericLocale() {
        if (previous_) uselocale(previous_);
        if (locale_) freelocale(locale_);
    }
    bool ready() const { return locale_ && previous_; }
    SampleNumericLocale(const SampleNumericLocale &) = delete;
    SampleNumericLocale &operator=(const SampleNumericLocale &) = delete;
private:
    locale_t locale_ = nullptr;
    locale_t previous_ = nullptr;
};

class FrameSampler {
public:
    FrameSampler() = default;
    FrameSampler(const FrameSampler &) = delete;
    FrameSampler &operator=(const FrameSampler &) = delete;
    ~FrameSampler() { close(); }

    double durationSeconds = 0.0;
    std::string title;

    /** Opens [path]; false when the file cannot be played or the budget ran out. */
    bool open(const std::string &path, SamplerClock::time_point deadline) {
        if (path.empty() || path[0] != '/') return false;
        if (posix_memalign(&surface_, 64, kSampleStride * kSampleSide) != 0 || !surface_) {
            surface_ = nullptr;
            return false;
        }
        mpv_ = mpv_create();
        if (!mpv_) return false;
        const char *options[][2] = {
            {"config", "no"}, {"terminal", "no"}, {"msg-level", "all=no"}, {"load-scripts", "no"},
            {"ytdl", "no"}, {"load-stats-overlay", "no"}, {"load-osd-console", "no"}, {"load-auto-profiles", "no"},
            {"ytdl", "no"}, {"osc", "no"}, {"input-default-bindings", "no"}, {"input-vo-keyboard", "no"},
            {"resume-playback", "no"}, {"save-position-on-quit", "no"},
            {"vo", "libmpv"}, {"ao", "null"}, {"aid", "no"}, {"sid", "no"}, {"osd-level", "0"},
            {"pause", "yes"}, {"keep-open", "yes"}, {"hwdec", "no"}, {"hr-seek", "yes"},
            {"keepaspect", "no"}, {"sw-fast", "yes"}, {"cache", "no"},
            {"access-references", "no"}, {"autoload-files", "no"}, {"sub-auto", "no"}, {"audio-file-auto", "no"},
            {"demuxer-lavf-o", "protocol_whitelist=file"}, {"stream-lavf-o", "protocol_whitelist=file"},
        };
        for (const auto &option : options) {
            mpv_set_option_string(mpv_, option[0], option[1]);
        }
        if (mpv_initialize(mpv_) < 0) return false;

        const char *apiType = MPV_RENDER_API_TYPE_SW;
        mpv_render_param createParams[] = {
            {MPV_RENDER_PARAM_API_TYPE, (void *)apiType},
            {MPV_RENDER_PARAM_INVALID, nullptr},
        };
        if (mpv_render_context_create(&render_, mpv_, createParams) < 0) {
            render_ = nullptr;
            return false;
        }
        mpv_render_context_set_update_callback(render_, samplerUpdateCallback, &frameReady_);

        const char *load[] = {"loadfile", path.c_str(), "replace", nullptr};
        if (mpv_command(mpv_, load) < 0) return false;
        while (!loaded_) {
            if (ended_ || shutdown_ || SamplerClock::now() >= deadline) return false;
            step(0.01);
        }
        double duration = 0.0;
        if (mpv_get_property(mpv_, "duration", MPV_FORMAT_DOUBLE, &duration) >= 0 && std::isfinite(duration)) {
            durationSeconds = duration;
        }
        char *value = mpv_get_property_string(mpv_, "metadata/by-key/title");
        if (value) {
            title = value;
            mpv_free(value);
        }
        return true;
    }

    /** The picture at [seconds] into [out] (kSamplePixels bytes of grey, limited range). */
    GrabResult grab(double seconds, SamplerClock::time_point positionDeadline, SamplerClock::time_point budgetDeadline,
                    uint8_t *out) {
        if (!mpv_ || !render_) return GrabResult::GaveUp;
        if (shutdown_) return GrabResult::GaveUp;
        if (ended_) return GrabResult::NoPicture;
        char target[48];
        snprintf(target, sizeof(target), "%.3f", seconds < 0.0 ? 0.0 : seconds);
        const char *seek[] = {"seek", target, "absolute+exact", nullptr};
        restarted_ = false;
        frameReady_.store(false);
        const uint64_t before = rendered_;
        if (mpv_command(mpv_, seek) < 0) return GrabResult::NoPicture;

        // A picture counts once the seek has finished and a frame was drawn after it was asked for;
        // a short settle then lets a frame that was still on its way replace an older one.
        bool settling = false;
        SamplerClock::time_point settleUntil{};
        SamplerClock::time_point restartedAt{};
        while (true) {
            const auto now = SamplerClock::now();
            if (shutdown_) return GrabResult::GaveUp;
            if (now >= budgetDeadline) return GrabResult::GaveUp;
            if (ended_) return GrabResult::NoPicture;
            if (now >= positionDeadline) return GrabResult::NoPicture;
            if (restarted_ && restartedAt == SamplerClock::time_point{}) restartedAt = now;
            if (restarted_ && rendered_ > before && !settling) {
                settling = true;
                settleUntil = now + std::chrono::milliseconds(60);
            }
            if (settling && now >= settleUntil) break;
            // Seek finished but no frame follows: past the end of what the file holds.
            if (restarted_ && rendered_ == before && now - restartedAt > std::chrono::milliseconds(1500)) {
                return GrabResult::NoPicture;
            }
            step(0.01);
        }
        int eof = 0;
        if (mpv_get_property(mpv_, "eof-reached", MPV_FORMAT_FLAG, &eof) >= 0 && eof) {
            return GrabResult::NoPicture;
        }
        // A seek past what the file holds leaves the last frame on screen: its time is well before
        // the one asked for, where a seek that landed is within a frame of it.
        double shownAt = 0.0;
        if (mpv_get_property(mpv_, "time-pos", MPV_FORMAT_DOUBLE, &shownAt) < 0 || !std::isfinite(shownAt) ||
            seconds - shownAt > kMaxSeekShortfallSeconds) {
            return GrabResult::NoPicture;
        }
        memcpy(out, grey_, kSamplePixels);
        return GrabResult::Picture;
    }

    void close() {
        if (render_) {
            mpv_render_context_set_update_callback(render_, nullptr, nullptr);
            mpv_render_context_free(render_);
            render_ = nullptr;
        }
        if (mpv_) {
            mpv_terminate_destroy(mpv_);
            mpv_ = nullptr;
        }
        if (surface_) {
            free(surface_);
            surface_ = nullptr;
        }
    }

private:
    mpv_handle *mpv_ = nullptr;
    mpv_render_context *render_ = nullptr;
    void *surface_ = nullptr;
    std::atomic<bool> frameReady_{false};
    bool loaded_ = false;
    bool ended_ = false;
    bool shutdown_ = false;
    bool restarted_ = false;
    uint64_t rendered_ = 0;
    uint8_t grey_[kSamplePixels] = {0};

    /** Handles pending events for up to [timeout] seconds, then draws a frame if mpv has one. */
    void step(double timeout) {
        double wait = timeout;
        while (true) {
            mpv_event *event = mpv_wait_event(mpv_, wait);
            wait = 0.0;
            if (!event || event->event_id == MPV_EVENT_NONE) break;
            switch (event->event_id) {
                case MPV_EVENT_FILE_LOADED: loaded_ = true; break;
                case MPV_EVENT_PLAYBACK_RESTART: restarted_ = true; break;
                case MPV_EVENT_END_FILE: ended_ = true; break;
                case MPV_EVENT_SHUTDOWN: shutdown_ = true; break;
                default: break;
            }
        }
        if (frameReady_.exchange(false)) {
            const uint64_t flags = mpv_render_context_update(render_);
            if (flags & MPV_RENDER_UPDATE_FRAME) drawFrame();
        }
    }

    void drawFrame() {
        int size[2] = {kSampleSide, kSampleSide};
        size_t stride = kSampleStride;
        int noBlock = 0;
        mpv_render_param params[] = {
            {MPV_RENDER_PARAM_SW_SIZE, size},
            {MPV_RENDER_PARAM_SW_FORMAT, (void *)"rgb0"},
            {MPV_RENDER_PARAM_SW_STRIDE, &stride},
            {MPV_RENDER_PARAM_SW_POINTER, surface_},
            {MPV_RENDER_PARAM_BLOCK_FOR_TARGET_TIME, &noBlock},
            {MPV_RENDER_PARAM_INVALID, nullptr},
        };
        if (mpv_render_context_render(render_, params) < 0) return;
        const uint8_t *pixels = static_cast<const uint8_t *>(surface_);
        for (int index = 0; index < kSamplePixels; index++) {
            const uint8_t *pixel = pixels + (size_t)index * 4;
            const int luma = (77 * pixel[0] + 150 * pixel[1] + 29 * pixel[2]) >> 8;
            // Limited range (16 to 235), the scale the thresholds of the frame check were set on.
            grey_[index] = (uint8_t)(16 + (luma * 219 + 127) / 255);
        }
        rendered_++;
    }
};

}  // namespace

/**
 * Takes grey pictures of the local video [path] at each of [fractions] of its duration (or of
 * [durationSeconds] when that is above 0). Returns null when the file could not be looked at (it
 * cannot be opened, the budget of [budgetMs] ran out, or anything failed). Otherwise an array with
 * one more element than [fractions]: element 0 is "duration seconds, newline, title" in UTF-8,
 * the others the 32 by 32 pictures, or null where no picture could be decoded. A position that
 * gives no picture is tried once more [retryEarlierSeconds] before it.
 */
extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_sampleFrames(
    JNIEnv *env,
    jobject /* bridge */,
    jstring path,
    jdoubleArray fractions,
    jdouble durationSeconds,
    jdouble retryEarlierSeconds,
    jlong positionTimeoutMs,
    jlong budgetMs
) {
    @autoreleasepool {
    if (!path || !fractions) return nullptr;
    SampleNumericLocale numericLocale;
    if (!numericLocale.ready()) return nullptr;
    std::string file = jstringToString(env, path);
    jsize count = env->GetArrayLength(fractions);
    if (count <= 0 || count > 64) return nullptr;
    std::vector<double> positions((size_t)count);
    env->GetDoubleArrayRegion(fractions, 0, count, positions.data());
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        return nullptr;
    }

    std::vector<std::vector<uint8_t>> pictures((size_t)count);
    std::vector<bool> decoded((size_t)count, false);
    std::string header;
    bool lookedAt = false;
    try {
        @try {
            const auto start = SamplerClock::now();
            const auto budget = start + std::chrono::milliseconds(budgetMs > 0 ? budgetMs : 120000);
            const auto perPosition = std::chrono::milliseconds(positionTimeoutMs > 0 ? positionTimeoutMs : 20000);
            FrameSampler sampler;
            if (sampler.open(file, budget)) {
                double duration = durationSeconds > 0.0 ? durationSeconds : sampler.durationSeconds;
                if (std::isfinite(duration) && duration > 0.0) {
                    bool gaveUp = false;
                    for (jsize index = 0; index < count && !gaveUp; index++) {
                        std::vector<uint8_t> picture(kSamplePixels);
                        const double at = duration * positions[(size_t)index];
                        auto attempt = [&](double seconds) {
                            auto limit = SamplerClock::now() + perPosition;
                            if (limit > budget) limit = budget;
                            return sampler.grab(seconds, limit, budget, picture.data());
                        };
                        GrabResult result = attempt(at);
                        if (result == GrabResult::NoPicture && retryEarlierSeconds > 0.0 && at > retryEarlierSeconds) {
                            result = attempt(at - retryEarlierSeconds);
                        }
                        if (result == GrabResult::GaveUp) {
                            gaveUp = true;
                        } else if (result == GrabResult::Picture) {
                            pictures[(size_t)index] = std::move(picture);
                            decoded[(size_t)index] = true;
                        }
                    }
                    if (!gaveUp) {
                        char head[64];
                        snprintf(head, sizeof(head), "%.6f\n", duration);
                        header = head + sampler.title;
                        lookedAt = true;
                    }
                }
            }
            // The sampler is destroyed here: render context first, then the handle.
        } @catch (NSException *) {
            lookedAt = false;
        }
    } catch (...) {
        lookedAt = false;
    }
    if (!lookedAt) return nullptr;

    jclass byteArrayClass = env->FindClass("[B");
    if (!byteArrayClass) return nullptr;
    jobjectArray result = env->NewObjectArray(count + 1, byteArrayClass, nullptr);
    if (!result) return nullptr;
    jbyteArray headerBytes = env->NewByteArray((jsize)header.size());
    if (!headerBytes) return nullptr;
    env->SetByteArrayRegion(headerBytes, 0, (jsize)header.size(), (const jbyte *)header.data());
    env->SetObjectArrayElement(result, 0, headerBytes);
    env->DeleteLocalRef(headerBytes);
    for (jsize index = 0; index < count; index++) {
        if (!decoded[(size_t)index]) continue;
        jbyteArray bytes = env->NewByteArray(kSamplePixels);
        if (!bytes) return nullptr;
        env->SetByteArrayRegion(bytes, 0, kSamplePixels, (const jbyte *)pictures[(size_t)index].data());
        env->SetObjectArrayElement(result, index + 1, bytes);
        env->DeleteLocalRef(bytes);
    }
    return result;
    }
}

// ---- Network path monitor (limited connections) ----
// Reports whether the path traffic takes is expensive (a phone's hotspot, tethering, cellular) or
// constrained (Low Data Mode), now and on every change, to a listener on the JVM side. It runs on a
// queue of its own and never touches the player.

namespace {
std::mutex gPathMonitorMutex;
nw_path_monitor_t gPathMonitor = nil;
JavaVM *gPathJavaVm = nullptr;
jobject gPathListener = nullptr;
jmethodID gPathListenerMethod = nullptr;
jmethodID gPathSleepMethod = nullptr;
jmethodID gPathWakeMethod = nullptr;
id gPathSleepObserver = nil;
id gPathWakeObserver = nil;
uint64_t gPathGeneration = 0;
}

static const char *NuvioInterfaceKind(nw_interface_type_t type) {
    switch (type) {
        case nw_interface_type_wifi: return "wifi";
        case nw_interface_type_cellular: return "cellular";
        case nw_interface_type_wired: return "wired";
        case nw_interface_type_loopback: return "loopback";
        default: return "other";
    }
}

// The hardware address of the router at an IPv4 address, from the ARP table. Empty when it is not there.
// Tells two networks apart that hand out the same addresses (two phones' hotspots both use 172.20.10.1),
// without the Wi-Fi name, which needs Location permission.
static std::string NuvioRouterHardwareAddress(in_addr_t address) {
    int mib[6] = {CTL_NET, PF_ROUTE, 0, AF_INET, NET_RT_FLAGS, RTF_LLINFO};
    size_t needed = 0;
    if (sysctl(mib, 6, nullptr, &needed, nullptr, 0) != 0 || needed == 0) return "";
    std::vector<char> buffer(needed);
    if (sysctl(mib, 6, buffer.data(), &needed, nullptr, 0) != 0) return "";
    for (size_t offset = 0; offset + sizeof(rt_msghdr) <= needed;) {
        const rt_msghdr *message = (const rt_msghdr *)(buffer.data() + offset);
        if (message->rtm_msglen == 0) break;
        const sockaddr_in *inet = (const sockaddr_in *)(message + 1);
        if (inet->sin_family == AF_INET && inet->sin_addr.s_addr == address) {
            const size_t inetLength = inet->sin_len ? ((inet->sin_len + sizeof(uint32_t) - 1) & ~(sizeof(uint32_t) - 1)) : sizeof(uint32_t);
            const sockaddr_dl *link = (const sockaddr_dl *)((const char *)inet + inetLength);
            if (link->sdl_family == AF_LINK && link->sdl_alen == 6) {
                const unsigned char *bytes = (const unsigned char *)LLADDR(link);
                char text[18];
                snprintf(text, sizeof(text), "%02x:%02x:%02x:%02x:%02x:%02x", bytes[0], bytes[1], bytes[2], bytes[3], bytes[4], bytes[5]);
                return text;
            }
            return "";
        }
        offset += message->rtm_msglen;
    }
    return "";
}

// The routers of the path, "address@hardware" where the hardware address is known, else "address".
static std::string NuvioPathGateways(nw_path_t path) {
    __block std::string gateways;
    nw_path_enumerate_gateways(path, ^bool(nw_endpoint_t endpoint) {
        std::string entry;
        if (nw_endpoint_get_type(endpoint) == nw_endpoint_type_address) {
            const sockaddr *address = nw_endpoint_get_address(endpoint);
            char text[INET6_ADDRSTRLEN] = {0};
            if (address && address->sa_family == AF_INET) {
                const in_addr ipv4 = ((const sockaddr_in *)address)->sin_addr;
                if (inet_ntop(AF_INET, &ipv4, text, sizeof(text))) {
                    entry = text;
                    const std::string hardware = NuvioRouterHardwareAddress(ipv4.s_addr);
                    if (!hardware.empty()) entry += "@" + hardware;
                }
            } else if (address && address->sa_family == AF_INET6) {
                if (inet_ntop(AF_INET6, &((const sockaddr_in6 *)address)->sin6_addr, text, sizeof(text))) entry = text;
            }
        } else {
            const char *host = nw_endpoint_get_hostname(endpoint);
            if (host) entry = host;
        }
        if (!entry.empty()) {
            if (!gateways.empty()) gateways += ",";
            gateways += entry;
        }
        return true;
    });
    return gateways;
}

static void NuvioUpdatePlaybackPath(nw_path_t path) {
    const bool satisfied = nw_path_get_status(path) == nw_path_status_satisfied;
    const std::string gateways = NuvioPathGateways(path);
    __block std::string interfaces;
    nw_path_enumerate_interfaces(path, ^bool(nw_interface_t interface) {
        if (!interfaces.empty()) interfaces += ",";
        const char *name = nw_interface_get_name(interface);
        interfaces += name ? name : "?";
        interfaces += "/";
        interfaces += NuvioInterfaceKind(nw_interface_get_type(interface));
        return true;
    });
    NSString *nextNetwork;
    {
        std::lock_guard<std::mutex> guard(gPlaybackNetworkMutex);
        ++gPlaybackNetworkGeneration;
        if (satisfied && gateways.find('@') != std::string::npos) {
            NSArray *parts = [[NSString stringWithUTF8String:gateways.c_str()] componentsSeparatedByString:@","];
            NSString *names = [[[NSString stringWithUTF8String:interfaces.c_str()] componentsSeparatedByString:@","] sortedArrayUsingSelector:@selector(compare:)].description;
            nextNetwork = [NSString stringWithFormat:@"network:%@|%@", names, [[parts sortedArrayUsingSelector:@selector(compare:)] componentsJoinedByString:@","]];
        } else {
            nextNetwork = [NSString stringWithFormat:@"session:%llu", gPlaybackNetworkGeneration];
        }
        gPlaybackNetwork = nextNetwork;
    }
    dispatch_async(dispatch_get_main_queue(), ^{
        [[NSNotificationCenter defaultCenter] postNotificationName:@"NuvioPlaybackNetworkChanged" object:nil userInfo:@{@"network": nextNetwork}];
    });

}

// Playback keeps its own monitor for the process lifetime, independent of download holds.
// Until the first report (or after cancellation), no verification exception can be granted.
static void NuvioStartPlaybackMonitor(void) {
    dispatch_semaphore_t firstReport = dispatch_semaphore_create(0);
    auto reported = std::make_shared<std::atomic<bool>>(false);
    {
        std::lock_guard<std::mutex> guard(gPlaybackNetworkMutex);
        if (gPlaybackPathMonitor) return;
        nw_path_monitor_t monitor = nw_path_monitor_create();
        if (!monitor) return;
        nw_path_monitor_set_queue(monitor, dispatch_queue_create("com.nuvio.playback-path", DISPATCH_QUEUE_SERIAL));
        nw_path_monitor_set_update_handler(monitor, ^(nw_path_t path) {
            NuvioUpdatePlaybackPath(path);
            if (!reported->exchange(true)) dispatch_semaphore_signal(firstReport);
        });
        nw_path_monitor_set_cancel_handler(monitor, ^{
            {
                std::lock_guard<std::mutex> lock(gPlaybackNetworkMutex);
                gPlaybackNetwork = @"";
                gPlaybackPathMonitor = nil;
            }
            dispatch_async(dispatch_get_main_queue(), ^{
                [[NSNotificationCenter defaultCenter] postNotificationName:@"NuvioPlaybackNetworkChanged" object:nil userInfo:@{@"force": @YES}];
            });
        });
        gPlaybackPathMonitor = monitor;
        nw_path_monitor_start(monitor);
    }
    // Creation runs off the UI thread. Give remembered choices a usable first identity,
    // while retaining verified playback if a path report cannot be obtained promptly.
    dispatch_semaphore_wait(firstReport, dispatch_time(DISPATCH_TIME_NOW, (int64_t)NSEC_PER_SEC));
}

static void NuvioReportPath(nw_path_t path, uint64_t generation) {
    const bool satisfied = nw_path_get_status(path) == nw_path_status_satisfied;
    const bool expensive = nw_path_is_expensive(path);
    const bool constrained = nw_path_is_constrained(path);
    __block std::string interfaces;
    nw_path_enumerate_interfaces(path, ^bool(nw_interface_t interface) {
        if (!interfaces.empty()) interfaces += ",";
        const char *name = nw_interface_get_name(interface);
        interfaces += name ? name : "?";
        interfaces += "/";
        interfaces += NuvioInterfaceKind(nw_interface_get_type(interface));
        return true;
    });
    const std::string gateways = NuvioPathGateways(path);

    std::lock_guard<std::mutex> guard(gPathMonitorMutex);
    if (generation != gPathGeneration || !gPathJavaVm || !gPathListener || !gPathListenerMethod) return;
    JNIEnv *env = nullptr;
    bool didAttach = false;
    jint status = gPathJavaVm->GetEnv((void **)&env, JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (gPathJavaVm->AttachCurrentThreadAsDaemon((void **)&env, nullptr) != JNI_OK) return;
        didAttach = true;
    } else if (status != JNI_OK) {
        return;
    }
    jstring names = env->NewStringUTF(interfaces.c_str());
    jstring routers = names ? env->NewStringUTF(gateways.c_str()) : nullptr;
    if (names && routers) {
        env->CallVoidMethod(gPathListener, gPathListenerMethod, (jboolean)satisfied, (jboolean)expensive, (jboolean)constrained, names, routers);
    }
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (routers) env->DeleteLocalRef(routers);
    if (names) env->DeleteLocalRef(names);
    if (didAttach) gPathJavaVm->DetachCurrentThread();
}

// Publish the sleep gate synchronously; download-list and storage work runs on a worker.
static void NuvioReportPowerEvent(bool sleeping) {
    std::lock_guard<std::mutex> guard(gPathMonitorMutex);
    if (!gPathJavaVm || !gPathListener) return;
    JNIEnv *env = nullptr;
    bool attached = false;
    if (gPathJavaVm->GetEnv((void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED) {
        if (gPathJavaVm->AttachCurrentThreadAsDaemon((void **)&env, nullptr) != JNI_OK) return;
        attached = true;
    }
    if (!env) return;
    if (sleeping) ++gPathGeneration;
    env->CallVoidMethod(gPathListener, sleeping ? gPathSleepMethod : gPathWakeMethod);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (attached) gPathJavaVm->DetachCurrentThread();
}

static void NuvioStopPathMonitorLocked(JNIEnv *env) {
    ++gPathGeneration;
    NSNotificationCenter *center = [[NSWorkspace sharedWorkspace] notificationCenter];
    if (gPathSleepObserver) [center removeObserver:gPathSleepObserver];
    if (gPathWakeObserver) [center removeObserver:gPathWakeObserver];
    gPathSleepObserver = nil;
    gPathWakeObserver = nil;
    if (gPathMonitor) {
        nw_path_monitor_cancel(gPathMonitor);
        gPathMonitor = nil;
    }
    if (gPathListener && env) env->DeleteGlobalRef(gPathListener);
    gPathListener = nullptr;
    gPathListenerMethod = nullptr;
}

// Starts the monitor, replacing one that runs. Waits up to a second for the first report, so the
// listener knows the path before this returns. False when it could not be started.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_downloads_MacNetworkPathNative_startMonitor(JNIEnv *env, jobject, jobject listener) {
    @autoreleasepool {
    if (!listener) return JNI_FALSE;
    jclass listenerClass = env->GetObjectClass(listener);
    if (!listenerClass) return JNI_FALSE;
    jmethodID method = env->GetMethodID(listenerClass, "onPath", "(ZZZLjava/lang/String;Ljava/lang/String;)V");
    jmethodID sleepMethod = env->GetMethodID(listenerClass, "onSleep", "()V");
    jmethodID wakeMethod = env->GetMethodID(listenerClass, "onWake", "()V");
    env->DeleteLocalRef(listenerClass);
    if (!method || !sleepMethod || !wakeMethod) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return JNI_FALSE;
    }
    JavaVM *javaVm = nullptr;
    if (env->GetJavaVM(&javaVm) != JNI_OK || !javaVm) return JNI_FALSE;
    jobject globalListener = env->NewGlobalRef(listener);
    if (!globalListener) return JNI_FALSE;

    dispatch_semaphore_t firstReport = dispatch_semaphore_create(0);
    auto reported = std::make_shared<std::atomic<bool>>(false);
    {
        std::lock_guard<std::mutex> guard(gPathMonitorMutex);
        NuvioStopPathMonitorLocked(env);
        nw_path_monitor_t monitor = nw_path_monitor_create();
        if (!monitor) {
            env->DeleteGlobalRef(globalListener);
            return JNI_FALSE;
        }
        gPathJavaVm = javaVm;
        gPathListener = globalListener;
        gPathListenerMethod = method;
        gPathSleepMethod = sleepMethod;
        gPathWakeMethod = wakeMethod;
        const uint64_t generation = ++gPathGeneration;
        NSNotificationCenter *center = [[NSWorkspace sharedWorkspace] notificationCenter];
        gPathSleepObserver = [center addObserverForName:NSWorkspaceWillSleepNotification object:nil queue:nil usingBlock:^(NSNotification *) {
            NuvioReportPowerEvent(true);
        }];
        gPathWakeObserver = [center addObserverForName:NSWorkspaceDidWakeNotification object:nil queue:nil usingBlock:^(NSNotification *) {
            NuvioReportPowerEvent(false);
        }];
        dispatch_queue_t queue = dispatch_queue_create("com.nuvio.network-path", DISPATCH_QUEUE_SERIAL);
        nw_path_monitor_set_queue(monitor, queue);
        nw_path_monitor_set_update_handler(monitor, ^(nw_path_t path) {
            NuvioReportPath(path, generation);
            if (!reported->exchange(true)) dispatch_semaphore_signal(firstReport);
        });
        gPathMonitor = monitor;
        nw_path_monitor_start(monitor);
    }
    dispatch_semaphore_wait(firstReport, dispatch_time(DISPATCH_TIME_NOW, (int64_t)NSEC_PER_SEC));
    return JNI_TRUE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_downloads_MacNetworkPathNative_stopMonitor(JNIEnv *env, jobject) {
    @autoreleasepool {
    std::lock_guard<std::mutex> guard(gPathMonitorMutex);
    NuvioStopPathMonitorLocked(env);
    }
}

// Power-source notifications arrive on the main run loop; transfer updates come from worker threads.
static std::mutex gDownloadPowerMutex;
static IOPMAssertionID gDownloadSleepAssertion = kIOPMNullAssertionID;
static CFRunLoopSourceRef gDownloadPowerSource = nullptr;
static bool gDownloadsWantSleepPrevention = false;
static NSString *gDownloadSleepReason = nil;

// -2: external power, -1: unreadable, 0...100: battery percentage.
static int NuvioDownloadPowerState() {
    CFTypeRef info = IOPSCopyPowerSourcesInfo();
    if (!info) return -1;
    CFArrayRef sources = IOPSCopyPowerSourcesList(info);
    int result = -1;
    if (sources) {
        for (CFIndex index = 0; index < CFArrayGetCount(sources); ++index) {
            CFDictionaryRef description = IOPSGetPowerSourceDescription(info, CFArrayGetValueAtIndex(sources, index));
            if (!description) continue;
            NSDictionary *source = (__bridge NSDictionary *)description;
            if (![source[@kIOPSTypeKey] isEqual:@kIOPSInternalBatteryType]) continue;
            if ([source[@kIOPSPowerSourceStateKey] isEqual:@kIOPSACPowerValue]) {
                result = -2;
                break;
            }
            NSNumber *current = source[@kIOPSCurrentCapacityKey];
            NSNumber *maximum = source[@kIOPSMaxCapacityKey];
            if ([source[@kIOPSPowerSourceStateKey] isEqual:@kIOPSBatteryPowerValue] && current && maximum.doubleValue > 0) {
                result = (int)std::floor(100.0 * current.doubleValue / maximum.doubleValue);
                result = std::max(0, std::min(100, result));
                break;
            }
        }
        CFRelease(sources);
    }
    CFRelease(info);
    return result;
}

static void NuvioRefreshDownloadSleepAssertionLocked() {
    const int power = NuvioDownloadPowerState();
    const bool hold = gDownloadsWantSleepPrevention && !(power >= 0 && power < 20);
    if (hold && gDownloadSleepAssertion == kIOPMNullAssertionID) {
        IOPMAssertionCreateWithName(kIOPMAssertionTypePreventUserIdleSystemSleep,
                                   kIOPMAssertionLevelOn, (__bridge CFStringRef)gDownloadSleepReason,
                                   &gDownloadSleepAssertion);
    } else if (!hold && gDownloadSleepAssertion != kIOPMNullAssertionID) {
        IOPMAssertionRelease(gDownloadSleepAssertion);
        gDownloadSleepAssertion = kIOPMNullAssertionID;
    }
}

static void NuvioDownloadPowerChanged(void *) {
    std::lock_guard<std::mutex> guard(gDownloadPowerMutex);
    NuvioRefreshDownloadSleepAssertionLocked();
}

extern "C" JNIEXPORT jint JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadPowerNative_powerState(JNIEnv *, jobject) {
    @autoreleasepool {
    return NuvioDownloadPowerState();
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadPowerNative_setSleepPrevention(JNIEnv *env, jobject, jboolean requested, jstring reason) {
    @autoreleasepool {
        const std::string text = jstringToString(env, reason);
        NSString *label = [NSString stringWithUTF8String:text.c_str()];
        std::lock_guard<std::mutex> guard(gDownloadPowerMutex);
        gDownloadsWantSleepPrevention = requested;
        gDownloadSleepReason = label;
        if (requested && !gDownloadPowerSource) {
            gDownloadPowerSource = IOPSNotificationCreateRunLoopSource(NuvioDownloadPowerChanged, nullptr);
            if (gDownloadPowerSource) CFRunLoopAddSource(CFRunLoopGetMain(), gDownloadPowerSource, kCFRunLoopCommonModes);
        }
        NuvioRefreshDownloadSleepAssertionLocked();
        if (!requested && gDownloadPowerSource) {
            CFRunLoopRemoveSource(CFRunLoopGetMain(), gDownloadPowerSource, kCFRunLoopCommonModes);
            CFRelease(gDownloadPowerSource);
            gDownloadPowerSource = nullptr;
        }
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_playbackNetworkIdentity(JNIEnv *env, jobject) {
    @autoreleasepool {
    NuvioStartPlaybackMonitor();
    return env->NewStringUTF(NuvioPlaybackNetwork().UTF8String);
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_systemTrustPem(JNIEnv *env, jobject) {
    @autoreleasepool {
    NSString *pem = NuvioSystemTrustPEM();
    if (!pem) { throwJavaError(env, @"PLAYBACK_TRUST_SETUP"); return nullptr; }
    return env->NewStringUTF(pem.UTF8String);
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_retryUnverified(JNIEnv *env, jobject, jlong handle, jstring network) {
    @autoreleasepool {
    if (!handle) return JNI_FALSE;
    NSString *key = [NSString stringWithUTF8String:jstringToString(env, network).c_str()];
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    if (!key.length || ![key isEqualToString:NuvioPlaybackNetwork()]) return JNI_FALSE;
    __block BOOL result = NO;
    [player runOnUiSync:^{ result = [player retryUnverifiedOnNetwork:key]; }];
    return result ? JNI_TRUE : JNI_FALSE;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_requireVerifiedPlayback(JNIEnv *, jobject) {
    @autoreleasepool {
    runOnMainAsync(^{
        [[NSNotificationCenter defaultCenter] postNotificationName:@"NuvioPlaybackNetworkChanged" object:nil userInfo:@{@"force": @YES}];
    });
    }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_verifyServerCertificates(JNIEnv *env, jobject, jobjectArray chain, jstring hostname) {
    @autoreleasepool {
        if (!chain || !hostname) return JNI_FALSE;
        NSMutableArray<NSData *> *certificates = [NSMutableArray array];
        for (jsize i = 0; i < env->GetArrayLength(chain); i++) {
            jbyteArray item = (jbyteArray)env->GetObjectArrayElement(chain, i);
            if (!item) return JNI_FALSE;
            jsize size = env->GetArrayLength(item);
            NSMutableData *der = [NSMutableData dataWithLength:size];
            env->GetByteArrayRegion(item, 0, size, (jbyte *)der.mutableBytes);
            env->DeleteLocalRef(item);
            if (env->ExceptionCheck()) return JNI_FALSE;
            [certificates addObject:der];
        }
        NSString *host = [NSString stringWithUTF8String:jstringToString(env, hostname).c_str()];
        return NuvioEvaluateServerTrust(certificates, host) ? JNI_TRUE : JNI_FALSE;
    }
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_systemTrustCertificates(JNIEnv *env, jobject) {
    @autoreleasepool {
        NSSet<NSData *> *certificates = NuvioCertificateCandidates([NSMutableSet set]);
        if (!certificates) { throwJavaError(env, @"PLAYBACK_TRUST_SETUP"); return nullptr; }
        jclass bytesClass = env->FindClass("[B");
        if (!bytesClass) return nullptr;
        jobjectArray result = env->NewObjectArray((jsize)certificates.count, bytesClass, nullptr);
        env->DeleteLocalRef(bytesClass);
        if (!result) return nullptr;
        jsize index = 0;
        for (NSData *der in certificates) {
            jbyteArray bytes = env->NewByteArray((jsize)der.length);
            if (!bytes) return nullptr;
            env->SetByteArrayRegion(bytes, 0, (jsize)der.length, (const jbyte *)der.bytes);
            env->SetObjectArrayElement(result, index++, bytes);
            env->DeleteLocalRef(bytes);
            if (env->ExceptionCheck()) return nullptr;
        }
        return result;
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_nuvio_app_features_downloads_MacTrashNative_trashItem(JNIEnv *env, jobject, jstring path) {
    @autoreleasepool {
        if (!path) return nullptr;
        std::string raw = jstringToString(env, path);
        if (raw.empty()) return nullptr;
        NSString *nsPath = [NSString stringWithUTF8String:raw.c_str()];
        if (!nsPath) return nullptr;
        NSURL *url = [NSURL fileURLWithPath:nsPath];
        NSURL *resulting = nil;
        NSError *error = nil;
        BOOL ok = [[NSFileManager defaultManager] trashItemAtURL:url resultingItemURL:&resulting error:&error];
        if (!ok) return nullptr;
        NSString *resultPath = resulting.path;
        if (!resultPath || resultPath.length == 0) return env->NewStringUTF("");
        return env->NewStringUTF(resultPath.UTF8String);
    }
}

// Download alerts use the identity and authorization of the enclosing application bundle.
struct DownloadNotificationSession {
    JavaVM *vm = nullptr;
    jobject listener = nullptr;
    jmethodID canPresent = nullptr;
    jmethodID open = nullptr;
    std::atomic<bool> stopped{false};
    std::atomic<bool> asking{false};
    uint64_t settingsSerial = 0;
    std::atomic<bool> cleanupClaimed{false};
};
static std::atomic<bool> downloadNotificationClosing{false};
static std::mutex downloadNotificationLock;
static std::shared_ptr<DownloadNotificationSession> downloadNotificationSession;
static std::atomic<int> downloadNotificationAuthorization{-1};

// Copy ownership under a short lock; never keep that lock across a main-queue wait or JNI call.
static std::shared_ptr<DownloadNotificationSession> downloadNotificationLease() {
    std::lock_guard<std::mutex> guard(downloadNotificationLock);
    auto session = downloadNotificationSession;
    return !downloadNotificationClosing && session && !session->stopped ? session : nullptr;
}

// Listener ownership and calls are serialized by the main queue. Uninstall drains that queue
// before releasing the global reference on its JNI caller's thread.
static bool callDownloadNotificationListener(const std::shared_ptr<DownloadNotificationSession>& session, NSString *identifier) {
    if (!session || session->stopped || !session->vm || !session->listener) return false;
    JNIEnv *env = nullptr;
    bool attached = false;
    jint status = session->vm->GetEnv((void **)&env, JNI_VERSION_1_6);
    if (status == JNI_EDETACHED) {
        if (session->vm->AttachCurrentThreadAsDaemon((void **)&env, nullptr) != JNI_OK) return false;
        attached = true;
    } else if (status != JNI_OK) return false;
    bool allowed = false;
    if (identifier) {
        std::vector<unichar> chars(identifier.length);
        [identifier getCharacters:chars.data() range:NSMakeRange(0, identifier.length)];
        jstring value = env->NewString((const jchar *)chars.data(), (jsize)identifier.length);
        if (value) {
            allowed = env->CallBooleanMethod(session->listener, session->canPresent, value);
            env->DeleteLocalRef(value);
        }
    } else {
        env->CallVoidMethod(session->listener, session->open);
    }
    if (env->ExceptionCheck()) { env->ExceptionClear(); allowed = false; }
    if (attached) session->vm->DetachCurrentThread();
    return allowed;
}

@interface DownloadNotificationDelegate : NSObject <UNUserNotificationCenterDelegate> {
@public std::shared_ptr<DownloadNotificationSession> session;
}
@end
@implementation DownloadNotificationDelegate
- (void)userNotificationCenter:(UNUserNotificationCenter *)center willPresentNotification:(UNNotification *)notification
        withCompletionHandler:(void (^)(UNNotificationPresentationOptions))completionHandler {
    auto owner = session;
    runOnMainAsync(^{
        bool allowed = callDownloadNotificationListener(owner, notification.request.identifier);
        completionHandler(allowed ? (UNNotificationPresentationOptionBanner | UNNotificationPresentationOptionList) : UNNotificationPresentationOptionNone);
    });
}
- (void)userNotificationCenter:(UNUserNotificationCenter *)center didReceiveNotificationResponse:(UNNotificationResponse *)response
        withCompletionHandler:(void (^)(void))completionHandler {
    auto owner = session;
    runOnMainAsync(^{
        if (owner && !owner->stopped && [response.actionIdentifier isEqualToString:UNNotificationDefaultActionIdentifier] &&
                [response.notification.request.identifier hasPrefix:@"download-"]) {
            @try {
                [NSApp activateIgnoringOtherApps:YES];
                callDownloadNotificationListener(owner, nil);
            } @catch (NSException *) { /* A stale system response is safe to ignore. */ }
        }
        completionHandler();
    });
}
@end
static DownloadNotificationDelegate *downloadNotificationDelegate = nil;
static UNUserNotificationCenter *downloadNotificationCenter = nil;

static bool hasDownloadNotificationBundle(NSBundle *bundle = [NSBundle mainBundle]) {
    @try {
        if (![bundle bundleIdentifier].length || ![[bundle bundlePath] hasSuffix:@".app"] ||
                ![[bundle objectForInfoDictionaryKey:@"CFBundlePackageType"] isEqual:@"APPL"]) return false;
        // The public workspace lookup resolves the registered application proxy. A folder merely
        // named .app, or an identifier registered to a different copy, cannot own these alerts.
        NSRunningApplication *process = [NSRunningApplication currentApplication];
        NSURL *bundleURL = bundle.bundleURL.URLByResolvingSymlinksInPath.URLByStandardizingPath;
        if (![process.bundleIdentifier isEqual:bundle.bundleIdentifier] ||
                ![process.bundleURL.URLByResolvingSymlinksInPath.URLByStandardizingPath isEqual:bundleURL]) return false;
        NSURL *registered = [[NSWorkspace sharedWorkspace] URLForApplicationWithBundleIdentifier:bundle.bundleIdentifier];
        return registered && [registered.URLByResolvingSymlinksInPath.URLByStandardizingPath isEqual:bundleURL];
    } @catch (NSException *) { return false; }
}

static void refreshDownloadNotificationAuthorization(std::shared_ptr<DownloadNotificationSession> session) {
    if (!session || session->stopped || session->asking || !downloadNotificationCenter) return;
    const uint64_t serial = ++session->settingsSerial;
    @try {
        [downloadNotificationCenter getNotificationSettingsWithCompletionHandler:^(UNNotificationSettings *settings) {
            runOnMainAsync(^{
                if (session->stopped || serial != session->settingsSerial) return;
                switch (settings.authorizationStatus) {
                    case UNAuthorizationStatusNotDetermined: downloadNotificationAuthorization = 0; break;
                    case UNAuthorizationStatusDenied: downloadNotificationAuthorization = 1; break;
                    case UNAuthorizationStatusAuthorized:
                    case UNAuthorizationStatusProvisional: downloadNotificationAuthorization = 2; break;
                    default: downloadNotificationAuthorization = 3; break;
                }
            });
        }];
    } @catch (NSException *) { downloadNotificationAuthorization = 3; }
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadNotifications_install(JNIEnv *env, jobject, jobject listener) {
    if (!listener || downloadNotificationClosing) return JNI_FALSE;
    // Bundle and registration lookups belong to the caller's worker, never the main queue.
    if ([NSThread isMainThread]) { downloadNotificationAuthorization = 3; return JNI_FALSE; }
    bool bundled = false;
    @autoreleasepool { bundled = hasDownloadNotificationBundle(); }
    if (!bundled) { downloadNotificationAuthorization = 3; return JNI_FALSE; }
    if (downloadNotificationClosing) return JNI_FALSE;
    auto session = std::make_shared<DownloadNotificationSession>();
    if (env->GetJavaVM(&session->vm) != JNI_OK) return JNI_FALSE;
    jclass cls = env->GetObjectClass(listener);
    session->canPresent = env->GetMethodID(cls, "canPresent", "(Ljava/lang/String;)Z");
    session->open = env->GetMethodID(cls, "openDownloads", "()V");
    env->DeleteLocalRef(cls);
    if (!session->canPresent || !session->open || env->ExceptionCheck()) return JNI_FALSE;
    session->listener = env->NewGlobalRef(listener);
    if (!session->listener) return JNI_FALSE;
    __block bool installed = false;
    runOnMainSync(^{
        @try {
            {
                std::lock_guard<std::mutex> guard(downloadNotificationLock);
                if (downloadNotificationSession || downloadNotificationClosing) return;
                downloadNotificationSession = session;
            }
            downloadNotificationAuthorization = -1;
            downloadNotificationCenter = [UNUserNotificationCenter currentNotificationCenter];
            if (!downloadNotificationCenter) return;
            downloadNotificationDelegate = [DownloadNotificationDelegate new];
            downloadNotificationDelegate->session = session;
            downloadNotificationCenter.delegate = downloadNotificationDelegate;
            refreshDownloadNotificationAuthorization(session);
            installed = true;
        } @catch (NSException *) { downloadNotificationAuthorization = 3; }
        if (!installed) {
            session->stopped = true;
            @try { if (downloadNotificationCenter.delegate == downloadNotificationDelegate) downloadNotificationCenter.delegate = nil; }
            @catch (NSException *) {}
            downloadNotificationCenter = nil;
            downloadNotificationDelegate = nil;
        }
    });
    if (!installed) {
        session->stopped = true;
        {
            std::lock_guard<std::mutex> guard(downloadNotificationLock);
            if (downloadNotificationSession == session) downloadNotificationSession.reset();
        }
        env->DeleteGlobalRef(session->listener);
        session->listener = nullptr;
        session->vm = nullptr;
        downloadNotificationAuthorization = 3;
    }
    return installed ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadNotifications_uninstall(JNIEnv *env, jobject) {
    @autoreleasepool {
    downloadNotificationClosing = true;
    std::shared_ptr<DownloadNotificationSession> session;
    {
        std::lock_guard<std::mutex> guard(downloadNotificationLock);
        session = downloadNotificationSession;
        if (!session || session->cleanupClaimed.exchange(true)) return;
        session->stopped = true;
    }
    runOnMainSync(^{
        @try {
            if (downloadNotificationCenter.delegate == downloadNotificationDelegate) downloadNotificationCenter.delegate = nil;
        } @catch (NSException *) {}
        downloadNotificationDelegate = nil;
        downloadNotificationCenter = nil;
    });
    // JNI uses this call's live environment. Late native completions retain only a stopped session.
    env->DeleteGlobalRef(session->listener);
    session->listener = nullptr;
    session->vm = nullptr;
    {
        std::lock_guard<std::mutex> guard(downloadNotificationLock);
        if (downloadNotificationSession == session) downloadNotificationSession.reset();
    }
    downloadNotificationAuthorization = 3;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadNotifications_refreshAuthorization(JNIEnv *, jobject) {
    @autoreleasepool {
    auto session = downloadNotificationLease();
    if (!session) { downloadNotificationAuthorization = 3; return; }
    runOnMainAsync(^{ refreshDownloadNotificationAuthorization(session); });
    }
}
extern "C" JNIEXPORT jint JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorization(JNIEnv *, jobject) {
    @autoreleasepool {
    return downloadNotificationAuthorization.load();
    }
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadNotifications_requestAuthorization(JNIEnv *env, jobject, jstring identifier) {
    @autoreleasepool {
    auto session = downloadNotificationLease();
    if (!session || downloadNotificationAuthorization != 0 || session->asking.exchange(true)) return JNI_FALSE;
    const std::string raw = jstringToString(env, identifier);
    NSString *key = [NSString stringWithUTF8String:raw.c_str()];
    runOnMainAsync(^{
        if (session->stopped) return;
        if (downloadNotificationAuthorization != 0 || !callDownloadNotificationListener(session, key)) { session->asking = false; return; }
        ++session->settingsSerial;
        @try {
            [downloadNotificationCenter requestAuthorizationWithOptions:UNAuthorizationOptionAlert
                completionHandler:^(BOOL granted, NSError *error) {
                    runOnMainAsync(^{
                        if (session->stopped) return;
                        downloadNotificationAuthorization = error ? 0 : (granted ? 2 : 1);
                        session->asking = false;
                    });
                }];
        } @catch (NSException *) { downloadNotificationAuthorization = 3; session->asking = false; }
    });
    return JNI_TRUE;
    }
}
extern "C" JNIEXPORT jboolean JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadNotifications_authorizationRequestPending(JNIEnv *, jobject) {
    @autoreleasepool {
    auto session = downloadNotificationLease();
    return session && session->asking ? JNI_TRUE : JNI_FALSE;
    }
}
extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_downloads_MacDownloadNotifications_post(JNIEnv *env, jobject, jstring identifier, jstring title, jstring body) {
    auto session = downloadNotificationLease();
    if (!session) return;
    @autoreleasepool {
        auto text = [env](jstring value) -> NSString * {
            if (!value) return @"";
            const jchar *chars = env->GetStringChars(value, nullptr);
            if (!chars) return @"";
            NSString *result = [[NSString alloc] initWithCharacters:(const unichar *)chars length:env->GetStringLength(value)];
            env->ReleaseStringChars(value, chars);
            return result;
        };
        NSString *key = text(identifier), *heading = text(title), *message = text(body);
        runOnMainAsync(^{
            if (session->stopped || downloadNotificationAuthorization != 2 || !callDownloadNotificationListener(session, key)) return;
            @try {
                UNMutableNotificationContent *content = [UNMutableNotificationContent new];
                content.title = heading;
                content.body = message;
                UNNotificationRequest *request = [UNNotificationRequest requestWithIdentifier:key content:content trigger:nil];
                [downloadNotificationCenter addNotificationRequest:request withCompletionHandler:nil];
            } @catch (NSException *) { downloadNotificationAuthorization = 3; }
        });
    }
}

#include "navigation_menu.h"
#include "navigation_menu_text.h"

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_updateApplicationMenu(
    JNIEnv *env, jobject, jstring title, jboolean aboutEnabled, jboolean settingsEnabled) {
    @autoreleasepool {
        NSString *settingsTitle = navigationMenuText(env, title);
        if (!settingsTitle) return;
        dispatch_async(dispatch_get_main_queue(), ^{
            configureNavigationApplicationMenu(NSApp.mainMenu, settingsTitle, aboutEnabled, settingsEnabled);
        });
    }
}

extern "C" JNIEXPORT jlongArray JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_replayLandingForTest(
    JNIEnv *env, jobject, jlong handle, jlong targetMs, jlong positionMs, jlong requestId, jint phase
) {
    @autoreleasepool {
    if (handle == 0) return nullptr;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    jlong values[3] = {};
    [player enqueueMpvBlock:^(mpv_handle *) {
        [player applyReplaySampleForTest:targetMs / 1000.0 position:positionMs / 1000.0
                              requestId:(uint64_t)requestId phase:phase];
    }];
    // The barrier observes publication without holding a player lock across the wait.
    [player drainEngineQueueForTest];
    {
        uint64_t serial = 0, completed = 0;
        values[0] = [player positionMsForSeekSerial:&serial replayId:&completed cancelledId:NULL ended:NULL];
        values[1] = serial;
        values[2] = completed;
    }
    jlongArray result = env->NewLongArray(3);
    if (result) env->SetLongArrayRegion(result, 0, 3, values);
    return result;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_nuvio_app_features_player_desktop_NativePlayerBridge_shutdownForTest(JNIEnv *, jobject, jlong handle) {
    @autoreleasepool {
    if (handle == 0) return;
    MpvWebPlayer *player = (__bridge MpvWebPlayer *)(void *)(intptr_t)handle;
    [player shutdownForTest];
    }
}
