#import <Foundation/Foundation.h>
#include <jni.h>

static NSString *navigationMenuText(JNIEnv *env, jstring title) {
    if (!title) return nil;
    const jchar *chars = env->GetStringChars(title, nullptr);
    if (!chars) return nil;
    NSString *result = [[NSString alloc] initWithCharacters:(const unichar *)chars length:env->GetStringLength(title)];
    env->ReleaseStringChars(title, chars);
    return result;
}
