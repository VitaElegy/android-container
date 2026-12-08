#include "media_hubs.h"
#include <jni.h>
#include <stdlib.h>
#include <time.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <android/log.h>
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

static jint hook_original(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return 1;
}

static jint hook_replacement(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return 100;
}

static int register_value(JNIEnv *env, jclass target, void *fn) {
    JNINativeMethod m = {"value", "()I", fn};
    return (*env)->RegisterNatives(env, target, &m, 1);
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeEnsureHookTarget(JNIEnv *env, jclass c, jclass target) {
    (void) c;
    return register_value(env, target, (void *) hook_original) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeInstallHook(JNIEnv *env, jclass c, jclass target) {
    (void) c;
    int rc = register_value(env, target, (void *) hook_replacement);
    __android_log_print(ANDROID_LOG_INFO, "ContainerNative", "HOOK_INSTALL rc=%d", rc);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeRemoveHook(JNIEnv *env, jclass c, jclass target) {
    (void) c;
    int rc = register_value(env, target, (void *) hook_original);
    __android_log_print(ANDROID_LOG_INFO, "ContainerNative", "HOOK_REMOVE rc=%d", rc);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

static jint guest_hook_value(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return 1;
}

static jint guest_hook_replacement(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return 100;
}

static int guest_register(JNIEnv *env, jclass target, void *fn) {
    JNINativeMethod m = {"value", "()I", fn};
    return (*env)->RegisterNatives(env, target, &m, 1);
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_guestapp_HookTarget_installHooks(JNIEnv *env, jclass clazz) {
    int rc = guest_register(env, clazz, (void *) guest_hook_replacement);
    __android_log_print(ANDROID_LOG_INFO, "ContainerNative", "HOOK_INSTALL rc=%d", rc);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_guestapp_HookTarget_removeHooks(JNIEnv *env, jclass clazz) {
    int rc = guest_register(env, clazz, (void *) guest_hook_value);
    __android_log_print(ANDROID_LOG_INFO, "ContainerNative", "HOOK_REMOVE rc=%d", rc);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL
Java_com_elegy_guestapp_HookTarget_value(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return 1;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeRegisterHookTarget(JNIEnv *env, jclass c,
                                                                jclass target) {
    (void) c;
    JNINativeMethod methods[] = {
        {"value", "()I", (void *) guest_hook_value},
        {"installHooks", "()Z", (void *) Java_com_elegy_guestapp_HookTarget_installHooks},
        {"removeHooks", "()Z", (void *) Java_com_elegy_guestapp_HookTarget_removeHooks},
    };
    int rc = (*env)->RegisterNatives(env, target, methods, 3);
    __android_log_print(ANDROID_LOG_INFO, "ContainerNative", "HOOK_REGISTER rc=%d", rc);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativeClockProbe(JNIEnv *env, jclass clazz) {
    (void) clazz;
    char out[256];
    void *h = dlopen("libhooktest.so", RTLD_NOW);
    long long virt = -1, real = -1;
    if (h != NULL) {
        long long (*f)(int) = (long long (*)(int)) dlsym(h, "ht_clock_ns");
        if (f != NULL) virt = f(CLOCK_MONOTONIC);
        dlclose(h);
    }
    struct timespec ts;
    if (syscall(SYS_clock_gettime, CLOCK_MONOTONIC, &ts) == 0) {
        real = (long long) ts.tv_sec * 1000000000LL + ts.tv_nsec;
    }
    snprintf(out, sizeof(out), "virt=%lld real=%lld delta_ms=%lld",
             virt, real, (virt - real) / 1000000LL);
    return (*env)->NewStringUTF(env, out);
}

extern int container_art_probe_pair(void *, void *, int *, unsigned long *, unsigned long *, int);

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativeArtPairProbe(JNIEnv *env, jclass c,
                                                          jobject cold, jobject hot) {
    (void) c;
    static void *(*resolve)(JNIEnv *, jobject) = NULL;
    (void) resolve;
    void *a = NULL, *b = NULL;
    jclass mc = cold != NULL ? (*env)->GetObjectClass(env, cold) : NULL;
    if (mc != NULL) {
        jfieldID fid = (*env)->GetFieldID(env, mc, "artMethod", "J");
        if (fid != NULL) a = (void *) (uintptr_t) (*env)->GetLongField(env, cold, fid);
    }
    if (hot != NULL) {
        jclass hc = (*env)->GetObjectClass(env, hot);
        jfieldID fid = (*env)->GetFieldID(env, hc, "artMethod", "J");
        if (fid != NULL) b = (void *) (uintptr_t) (*env)->GetLongField(env, hot, fid);
    }
    int off = -1;
    unsigned long cv[8], hv[8];
    int n = container_art_probe_pair(a, b, &off, cv, hv, 8);
    char out[512];
    int pos = snprintf(out, sizeof(out), "found=%d entry_off=%d", n, off);
    for (int i = 0; i < n && pos < (int) sizeof(out); i++) {
        pos += snprintf(out + pos, sizeof(out) - pos, " [%lu/%lu]", cv[i], hv[i]);
    }
    return (*env)->NewStringUTF(env, out);
}

static jdouble sdk_original(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return 0.0;
}

static jdouble sdk_virtual(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return 37.5;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_guestapp_SdkLocation_installAdapter(JNIEnv *env, jclass clazz) {
    JNINativeMethod m = {"latitude", "()D", (void *) sdk_virtual};
    int rc = (*env)->RegisterNatives(env, clazz, &m, 1);
    __android_log_print(ANDROID_LOG_INFO, "ContainerNative", "SDK_ADAPTER_INSTALL rc=%d", rc);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_guestapp_SdkLocation_removeAdapter(JNIEnv *env, jclass clazz) {
    JNINativeMethod m = {"latitude", "()D", (void *) sdk_original};
    int rc = (*env)->RegisterNatives(env, clazz, &m, 1);
    __android_log_print(ANDROID_LOG_INFO, "ContainerNative", "SDK_ADAPTER_REMOVE rc=%d", rc);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jdouble JNICALL
Java_com_elegy_guestapp_SdkLocation_latitude(JNIEnv *env, jobject thiz) {
    (void) env; (void) thiz;
    return 0.0;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeRegisterSdkAdapter(JNIEnv *env, jclass c,
                                                                jclass target) {
    (void) c;
    JNINativeMethod methods[] = {
        {"latitude", "()D", (void *) Java_com_elegy_guestapp_SdkLocation_latitude},
        {"installAdapter", "()Z", (void *) Java_com_elegy_guestapp_SdkLocation_installAdapter},
        {"removeAdapter", "()Z", (void *) Java_com_elegy_guestapp_SdkLocation_removeAdapter},
    };
    int rc = (*env)->RegisterNatives(env, target, methods, 3);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}

extern int container_art_probe_compare(void *, void *, int *, unsigned long *,
                                       unsigned long *, int);

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativeArtCompare(JNIEnv *env, jclass c,
                                                        jobject jm, jobject nm) {
    (void) c;
    void *j = NULL, *n = NULL;
    if (jm != NULL) {
        jfieldID f = (*env)->GetFieldID(env, (*env)->GetObjectClass(env, jm), "artMethod", "J");
        if (f != NULL) j = (void *) (uintptr_t) (*env)->GetLongField(env, jm, f);
    }
    if (nm != NULL) {
        jfieldID f = (*env)->GetFieldID(env, (*env)->GetObjectClass(env, nm), "artMethod", "J");
        if (f != NULL) n = (void *) (uintptr_t) (*env)->GetLongField(env, nm, f);
    }
    int offs[8];
    unsigned long nv[8], jv[8];
    int k = container_art_probe_compare(n, j, offs, nv, jv, 8);
    char out[512];
    int pos = snprintf(out, sizeof(out), "k=%d", k);
    for (int i = 0; i < k && pos < (int) sizeof(out); i++) {
        pos += snprintf(out + pos, sizeof(out) - pos, " <%d n=%lx j=%lx>",
                        offs[i] % 1000, nv[i], jv[i]);
    }
    return (*env)->NewStringUTF(env, out);
}

extern int container_art_java_hook_at(void *, void *, int, int);

static int32_t java_hook_stub(void *method) {
    (void) method;
    __android_log_print(ANDROID_LOG_INFO, "ContainerNative", "JAVA_HOOK_HIT");
    return 42;
}

JNIEXPORT jint JNICALL
Java_com_elegy_container_core_NativeIo_nativeHookJavaMethodAt(JNIEnv *env, jclass c,
                                                              jobject m, jboolean install,
                                                              jint offset) {
    (void) c;
    if (m == NULL) return -1;
    jfieldID f = (*env)->GetFieldID(env, (*env)->GetObjectClass(env, m), "artMethod", "J");
    if (f == NULL) return -2;
    void *art = (void *) (uintptr_t) (*env)->GetLongField(env, m, f);
    return container_art_java_hook_at(art, (void *) java_hook_stub, install ? 1 : 0, offset);
}

extern void container_sensor_start(int64_t);
extern void container_sensor_stop(void);
extern int container_sensor_read(int64_t *, double *, double *, double *);

JNIEXPORT jboolean JNICALL
Java_com_elegy_guestapp_VirtualSensor_start(JNIEnv *env, jclass c, jint periodMs) {
    (void) env; (void) c;
    container_sensor_start((int64_t) periodMs);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_elegy_guestapp_VirtualSensor_stop(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    container_sensor_stop();
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_guestapp_VirtualSensor_read(JNIEnv *env, jclass c, jlongArray out) {
    (void) c;
    if (out == NULL || (*env)->GetArrayLength(env, out) < 4) return JNI_FALSE;
    int64_t ts;
    double x, y, z;
    if (!container_sensor_read(&ts, &x, &y, &z)) return JNI_FALSE;
    jlong v[4] = {(jlong) ts, (jlong) (x * 1000), (jlong) (y * 1000), (jlong) (z * 1000)};
    (*env)->SetLongArrayRegion(env, out, 0, 4, v);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeRegisterSensor(JNIEnv *env, jclass c, jclass target) {
    (void) c;
    JNINativeMethod methods[] = {
        {"start", "(I)Z", (void *) Java_com_elegy_guestapp_VirtualSensor_start},
        {"stop", "()V", (void *) Java_com_elegy_guestapp_VirtualSensor_stop},
        {"read", "([J)Z", (void *) Java_com_elegy_guestapp_VirtualSensor_read},
    };
    return (*env)->RegisterNatives(env, target, methods, 3) == 0 ? JNI_TRUE : JNI_FALSE;
}

struct jni_audio_delivery {
    JNIEnv *env;
    jshortArray out;
};

static void deliver_audio(void *ctx, const int16_t *frames, int count) {
    struct jni_audio_delivery *d = ctx;
    (*d->env)->SetShortArrayRegion(d->env, d->out, 0, count, (const jshort *) frames);
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_guestapp_VirtualAudio_start(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    container_audio_start();
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_elegy_guestapp_VirtualAudio_stop(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    container_audio_stop();
}

JNIEXPORT jint JNICALL
Java_com_elegy_guestapp_VirtualAudio_read(JNIEnv *env, jclass c, jshortArray out, jint frames) {
    (void) c;
    if (out == NULL || frames <= 0 || (*env)->GetArrayLength(env, out) < frames) return 0;
    int16_t *buf = (int16_t *) malloc(sizeof(int16_t) * (size_t) frames);
    if (buf == NULL) return 0;
    struct jni_audio_delivery d = {env, out};
    int n = container_audio_read(buf, frames, deliver_audio, &d);
    free(buf);
    return n;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeRegisterAudio(JNIEnv *env, jclass c, jclass target) {
    (void) c;
    JNINativeMethod methods[] = {
        {"start", "()Z", (void *) Java_com_elegy_guestapp_VirtualAudio_start},
        {"stop", "()V", (void *) Java_com_elegy_guestapp_VirtualAudio_stop},
        {"read", "([SI)I", (void *) Java_com_elegy_guestapp_VirtualAudio_read},
    };
    return (*env)->RegisterNatives(env, target, methods, 3) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_elegy_container_core_NativeIo_nativeAudioOpen(JNIEnv *env, jclass c, jint sample_rate) {
    (void) env; (void) c;
    return (jlong) container_audio_session_open(sample_rate);
}

JNIEXPORT void JNICALL
Java_com_elegy_container_core_NativeIo_nativeAudioClose(JNIEnv *env, jclass c, jlong session) {
    (void) env; (void) c;
    if (session > 0) container_audio_session_close((uint64_t) session);
}

JNIEXPORT jint JNICALL
Java_com_elegy_container_core_NativeIo_nativeAudioRead(JNIEnv *env, jclass c, jlong session,
                                                      jshortArray out, jint frames) {
    (void) c;
    int16_t scratch[2048];
    if (session <= 0 || out == NULL || frames <= 0
            || frames > (jint) (sizeof(scratch) / sizeof(scratch[0]))
            || (*env)->GetArrayLength(env, out) < frames) return 0;
    struct jni_audio_delivery delivery = {env, out};
    return container_audio_session_read((uint64_t) session, scratch, frames,
                                        deliver_audio, &delivery);
}

struct jni_camera_delivery {
    JNIEnv *env;
    jbyteArray out;
    jlongArray ts;
};

static void deliver_camera(void *ctx, const uint8_t *frame, int size, int64_t ts) {
    struct jni_camera_delivery *d = ctx;
    (*d->env)->SetByteArrayRegion(d->env, d->out, 0, size, (const jbyte *) frame);
    if (!(*d->env)->ExceptionCheck(d->env)) {
        jlong stamp = (jlong) ts;
        (*d->env)->SetLongArrayRegion(d->env, d->ts, 0, 1, &stamp);
    }
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_guestapp_VirtualCamera_start(JNIEnv *env, jclass c, jint w, jint h) {
    (void) env; (void) c;
    return container_camera_start(w, h) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_elegy_guestapp_VirtualCamera_stop(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    container_camera_stop();
}

JNIEXPORT jint JNICALL
Java_com_elegy_guestapp_VirtualCamera_size(JNIEnv *env, jclass c) {
    (void) env; (void) c;
    return container_camera_size();
}

JNIEXPORT jint JNICALL
Java_com_elegy_guestapp_VirtualCamera_read(JNIEnv *env, jclass c, jbyteArray out, jint cap,
                                           jlongArray ts) {
    (void) c;
    if (out == NULL || cap <= 0 || ts == NULL
            || (*env)->GetArrayLength(env, out) < cap
            || (*env)->GetArrayLength(env, ts) < 1) return 0;
    uint8_t *buf = (uint8_t *) malloc((size_t) cap);
    if (buf == NULL) return 0;
    struct jni_camera_delivery d = {env, out, ts};
    int n = container_camera_read(buf, cap, deliver_camera, &d);
    free(buf);
    return n;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeRegisterCamera(JNIEnv *env, jclass c,
                                                            jclass target) {
    (void) c;
    JNINativeMethod methods[] = {
        {"start", "(II)Z", (void *) Java_com_elegy_guestapp_VirtualCamera_start},
        {"stop", "()V", (void *) Java_com_elegy_guestapp_VirtualCamera_stop},
        {"size", "()I", (void *) Java_com_elegy_guestapp_VirtualCamera_size},
        {"read", "([BI[J)I", (void *) Java_com_elegy_guestapp_VirtualCamera_read},
    };
    return (*env)->RegisterNatives(env, target, methods, 4) == 0 ? JNI_TRUE : JNI_FALSE;
}
