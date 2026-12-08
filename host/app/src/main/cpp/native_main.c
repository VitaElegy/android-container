#include <jni.h>
#include <dlfcn.h>
#include <android/log.h>
#include <stddef.h>
#include <stdio.h>

#define TAG "ContainerNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static void clear_exc(JNIEnv *env, const char *where) {
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionDescribe(env);
        (*env)->ExceptionClear(env);
        LOGE("exception cleared at %s", where);
    }
}

/*
 * 用 JNI 直接解析 dalvik.system.VMRuntime#setHiddenApiExemptions。
 * JNI 侧 FindClass/GetMethodID 走的是运行时直接查找，不经过
 * java.lang.Class 的 hiddenapi 反射过滤，因此可以在 targetSdk 36 下使用。
 */
static jboolean exempt_all(JNIEnv *env) {
    jclass vmr = (*env)->FindClass(env, "dalvik/system/VMRuntime");
    if (vmr == NULL) {
        clear_exc(env, "FindClass VMRuntime");
        return JNI_FALSE;
    }
    jmethodID get_runtime = (*env)->GetStaticMethodID(
            env, vmr, "getRuntime", "()Ldalvik/system/VMRuntime;");
    if (get_runtime == NULL) {
        clear_exc(env, "GetStaticMethodID getRuntime");
        return JNI_FALSE;
    }
    jobject runtime = (*env)->CallStaticObjectMethod(env, vmr, get_runtime);
    if (runtime == NULL) {
        clear_exc(env, "CallStaticObjectMethod getRuntime");
        return JNI_FALSE;
    }
    jmethodID set_ex = (*env)->GetMethodID(
            env, vmr, "setHiddenApiExemptions", "([Ljava/lang/String;)V");
    if (set_ex == NULL) {
        clear_exc(env, "GetMethodID setHiddenApiExemptions");
        return JNI_FALSE;
    }
    jclass string_cls = (*env)->FindClass(env, "java/lang/String");
    jobjectArray arr = (*env)->NewObjectArray(env, 1, string_cls, NULL);
    jstring prefix = (*env)->NewStringUTF(env, "L");
    (*env)->SetObjectArrayElement(env, arr, 0, prefix);
    (*env)->CallVoidMethod(env, runtime, set_ex, arr);
    if ((*env)->ExceptionCheck(env)) {
        clear_exc(env, "setHiddenApiExemptions");
        return JNI_FALSE;
    }
    LOGI("setHiddenApiExemptions(L) ok");
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_HiddenApi_nativeExemptAll(JNIEnv *env, jclass clazz) {
    (void) clazz;
    return exempt_all(env);
}

/*
 * 纯 JNI 探针：不依赖任何 Java 侧反射，直接调用
 * android.app.ActivityThread.currentActivityThread()。
 * 如果这里能拿到非空对象，说明 JNI 路径确实绕过了 hiddenapi 限制。
 */
JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_HiddenApi_nativeProbeActivityThread(JNIEnv *env, jclass clazz) {
    (void) clazz;
    jclass at = (*env)->FindClass(env, "android/app/ActivityThread");
    if (at == NULL) {
        clear_exc(env, "FindClass ActivityThread");
        return JNI_FALSE;
    }
    jmethodID cur = (*env)->GetStaticMethodID(env, at, "currentActivityThread",
                                              "()Landroid/app/ActivityThread;");
    if (cur == NULL) {
        clear_exc(env, "GetStaticMethodID currentActivityThread");
        return JNI_FALSE;
    }
    jobject obj = (*env)->CallStaticObjectMethod(env, at, cur);
    if ((*env)->ExceptionCheck(env)) {
        clear_exc(env, "CallStaticObjectMethod currentActivityThread");
        return JNI_FALSE;
    }
    LOGI("JNI probe currentActivityThread -> %p", obj);
    return obj != NULL ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_HiddenApi_nativeBuildInfo(JNIEnv *env, jclass clazz) {
    (void) clazz;
    char buf[160];
    snprintf(buf, sizeof(buf), "abi=%s ptr=%zu api=%d",
#if defined(__aarch64__)
             "arm64-v8a",
#elif defined(__arm__)
             "armeabi-v7a",
#elif defined(__x86_64__)
             "x86_64",
#else
             "unknown",
#endif
             sizeof(void *), __ANDROID_API__);
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void) vm;
    (void) reserved;
    LOGI("JNI_OnLoad");
    return JNI_VERSION_1_6;
}

extern const char *container_seccomp_probe(char *out, size_t cap);

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativeSeccompProbe(JNIEnv *env, jclass clazz) {
    (void) clazz;
    char buf[256];
    container_seccomp_probe(buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}

extern int container_art_shim_test(void);

JNIEXPORT jint JNICALL
Java_com_elegy_container_core_NativeIo_nativeArtShimTest(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    return container_art_shim_test();
}

extern int container_art_probe(void *method, int *offsets, unsigned long *vals, int cap);

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativeArtProbe(JNIEnv *env, jclass clazz, jobject m) {
    (void) clazz;
    char out[512];
    void *method = NULL;
    const char *via = "none";
    if (m != NULL) {
        jclass mc = (*env)->GetObjectClass(env, m);
        jfieldID fid = (*env)->GetFieldID(env, mc, "artMethod", "J");
        if (fid != NULL) {
            jlong ptr = (*env)->GetLongField(env, m, fid);
            if (ptr != 0) {
                method = (void *) (uintptr_t) ptr;
                via = "field";
            }
        }
        if (method == NULL) {
            method = (void *) (*env)->FromReflectedMethod(env, m);
            via = "reflect";
        }
    }
    int offs[8];
    unsigned long vals[8];
    int n = container_art_probe(method, offs, vals, 8);
    int pos = snprintf(out, sizeof(out), "via=%s found=%d", via, n);
    for (int i = 0; i < n && pos > 0 && pos < (int) sizeof(out); i++) {
        pos += snprintf(out + pos, sizeof(out) - pos, " off%d=%lx", offs[i], vals[i]);
    }
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativePropProbe(JNIEnv *env, jclass clazz, jstring name) {
    (void) clazz;
    const char *n = (*env)->GetStringUTFChars(env, name, NULL);
    char value[128] = {0};
    void *h = dlopen("libhooktest.so", RTLD_NOW);
    if (h != NULL) {
        int (*f)(const char *, char *) = (int (*)(const char *, char *)) dlsym(h, "ht_getprop");
        if (f != NULL) f(n, value);
        dlclose(h);
    }
    (*env)->ReleaseStringUTFChars(env, name, n);
    return (*env)->NewStringUTF(env, value);
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_guest_BuildOverride_nativeSetBuildField(JNIEnv *env, jclass clazz,
                                                                 jstring field, jstring value) {
    (void) clazz;
    if (field == NULL || value == NULL) return JNI_FALSE;
    jclass build = (*env)->FindClass(env, "android/os/Build");
    if (build == NULL) return JNI_FALSE;
    const char *name = (*env)->GetStringUTFChars(env, field, NULL);
    jfieldID fid = (*env)->GetStaticFieldID(env, build, name, "Ljava/lang/String;");
    (*env)->ReleaseStringUTFChars(env, field, name);
    if (fid == NULL) return JNI_FALSE;
    (*env)->SetStaticObjectField(env, build, fid, value);
    return JNI_TRUE;
}
