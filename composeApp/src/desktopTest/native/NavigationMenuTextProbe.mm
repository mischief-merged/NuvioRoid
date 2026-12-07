#import "../../desktopMain/native/macos/navigation_menu_text.h"
#include <vector>

extern "C" JNIEXPORT jstring JNICALL
Java_com_nuvio_app_navigation_NavigationMenuTextTest_roundTrip(JNIEnv *env, jobject, jstring title) {
    @autoreleasepool {
        NSString *value = navigationMenuText(env, title);
        if (!value) return nullptr;
        std::vector<unichar> characters(value.length);
        [value getCharacters:characters.data() range:NSMakeRange(0, value.length)];
        return env->NewString((const jchar *)characters.data(), (jsize)characters.size());
    }
}
