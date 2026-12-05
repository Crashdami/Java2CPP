#include "native_runtime.hpp"
#include "numeric_runtime.hpp"
#include <cstring>

{{DECLARATIONS}}

struct NativeEntry {
    const char* key;
    jlong (*registerClass)(JNIEnv*, jclass);
};
static const NativeEntry entries[] = {
{{ENTRIES}}
    { nullptr, nullptr }
};

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    return vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_8) == JNI_OK ? JNI_VERSION_1_8 : JNI_ERR;
}

extern "C" JNIEXPORT jlong JNICALL {{REGISTER_SYMBOL}}(
        JNIEnv* env, jclass, jstring key, jclass clazz) {
    if (!key || !clazz) {
        j2cpp::numeric::throwException(env, "java/lang/NullPointerException", "Missing native registration arguments");
        return 0;
    }
    const char* chars = env->GetStringUTFChars(key, nullptr);
    if (!chars) return 0;
    jlong (*registration)(JNIEnv*, jclass) = nullptr;
    for (const auto& entry : entries) {
        if (entry.key && std::strcmp(entry.key, chars) == 0) { registration = entry.registerClass; break; }
    }
    env->ReleaseStringUTFChars(key, chars);
    if (!registration) {
        j2cpp::numeric::throwException(env, "java/lang/UnsatisfiedLinkError", "Native code does not match this jar; rebuild C++ and repack the jar");
        return 0;
    }
    try { return registration(env, clazz); }
    catch (const std::bad_alloc&) {
        if (!env->ExceptionCheck()) j2cpp::numeric::throwException(env, "java/lang/OutOfMemoryError", "Native registration allocation failed");
        return 0;
    }
}

extern "C" JNIEXPORT void JNICALL JNI_OnUnload(JavaVM* vm, void*) {
    JNIEnv* env = nullptr;
    if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_8) == JNI_OK) j2cpp::runtime::releaseContexts(env);
}
