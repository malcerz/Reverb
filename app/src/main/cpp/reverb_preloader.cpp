#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <string>

#define LOG_TAG "ReverbPreloader"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

extern "C" JNIEXPORT void JNICALL
Java_pl_reverb_npu_nativebridge_ReverbNative_nativePreloadGlobal(
    JNIEnv* env,
    jobject /*thiz*/,
    jstring jNativeLibDir
) {
    const char* cDir = env->GetStringUTFChars(jNativeLibDir, nullptr);
    std::string libDir(cDir ? cDir : "");
    if (cDir) env->ReleaseStringUTFChars(jNativeLibDir, cDir);

    std::string fullPath = libDir.empty() ? "libexecutorch.so" : (libDir + "/libexecutorch.so");
    dlerror();
    void* handle = dlopen(fullPath.c_str(), RTLD_NOW | RTLD_GLOBAL);
    if (!handle && !libDir.empty()) {
        dlerror();
        handle = dlopen("libexecutorch.so", RTLD_NOW | RTLD_GLOBAL);
    }
    if (!handle) {
        const char* err = dlerror();
        LOGE("Preload RTLD_GLOBAL of libexecutorch.so failed: %s", err ? err : "unknown");
    } else {
        LOGI("Preloaded libexecutorch.so with RTLD_GLOBAL (%p)", handle);
    }
}
