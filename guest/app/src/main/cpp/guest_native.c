#include <jni.h>
#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
#include <fcntl.h>
#include <unistd.h>
#include <android/log.h>
#include <android/dlext.h>
#include <dlfcn.h>
#include <limits.h>
#include <stdint.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <sys/syscall.h>
#include <time.h>

#define GTAG "GuestApp"
#define GLOGI(...) __android_log_print(ANDROID_LOG_INFO, GTAG, __VA_ARGS__)

struct property_read {
    JNIEnv *env;
    jstring value;
};

static void read_property_callback(void *cookie, const char *name, const char *value, uint32_t serial) {
    (void) name;
    (void) serial;
    struct property_read *read = cookie;
    read->value = (*read->env)->NewStringUTF(read->env, value);
}

JNIEXPORT jstring JNICALL
Java_com_elegy_guestapp_NativeProbe_readProperty(JNIEnv *env, jclass clazz, jstring key, jboolean callback) {
    (void) clazz;
    const char *name = (*env)->GetStringUTFChars(env, key, NULL);
    if (name == NULL) return NULL;
    jstring result;
    if (callback) {
        struct property_read read = {env, NULL};
        const prop_info *info = __system_property_find(name);
        if (info != NULL) __system_property_read_callback(info, read_property_callback, &read);
        result = info == NULL ? (*env)->NewStringUTF(env, "") : read.value;
    } else {
        char value[PROP_VALUE_MAX] = {0};
        __system_property_get(name, value);
        result = (*env)->NewStringUTF(env, value);
    }
    (*env)->ReleaseStringUTFChars(env, key, name);
    return result;
}

/*
 * 客体自带 native 库：用客体包名拼路径直接 open，
 * 宿主装 PLT hook 后应被重定向到 guests/<pkg>/。
 */
JNIEXPORT jint JNICALL
Java_com_elegy_guestapp_NativeProbe_openSelf(JNIEnv *env, jclass clazz, jstring path) {
    (void) clazz;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (p == NULL) {
        return -1;
    }
    int fd = open(p, O_CREAT | O_WRONLY, 0600);
    int err = errno;
    (*env)->ReleaseStringUTFChars(env, path, p);
    return fd >= 0 ? fd : -err;
}

__attribute__((visibility("default"))) int guest_dlopen_probe_value(void) {
    return 12345;
}

JNIEXPORT jint JNICALL
Java_com_elegy_guestapp_NativeProbe_dlopenGuestPath(JNIEnv *env, jclass clazz,
                                                    jstring jpath) {
    (void) clazz;
    const char *p = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (p == NULL) {
        return -1;
    }
    void *h = dlopen(p, RTLD_NOW | RTLD_LOCAL);
    if (h == NULL) {
        int err = errno;
        (*env)->ReleaseStringUTFChars(env, jpath, p);
        return -err;
    }
    int (*fn)(void) = (int (*)(void)) dlsym(h, "guest_dlopen_probe_value");
    int value = fn != NULL ? fn() : -1000;
    dlclose(h);
    (*env)->ReleaseStringUTFChars(env, jpath, p);
    return value;
}

JNIEXPORT jstring JNICALL
Java_com_elegy_guestapp_NativeProbe_dlopenGuestPathInfo(JNIEnv *env, jclass clazz,
                                                        jstring jpath) {
    (void) clazz;
    char out[1024];
    const char *p = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (p == NULL) {
        return (*env)->NewStringUTF(env, "ok=false err=GetStringUTFChars");
    }
    void *h = dlopen(p, RTLD_NOW | RTLD_LOCAL);
    if (h == NULL) {
        const char *e = dlerror();
        snprintf(out, sizeof(out), "ok=false err=%s", e != NULL ? e : "unknown");
        (*env)->ReleaseStringUTFChars(env, jpath, p);
        return (*env)->NewStringUTF(env, out);
    }
    int (*fn)(void) = (int (*)(void)) dlsym(h, "guest_dlopen_probe_value");
    if (fn == NULL) {
        const char *e = dlerror();
        snprintf(out, sizeof(out), "ok=false err=dlsym:%s", e != NULL ? e : "unknown");
        dlclose(h);
        (*env)->ReleaseStringUTFChars(env, jpath, p);
        return (*env)->NewStringUTF(env, out);
    }
    int value = fn();
    Dl_info di;
    if (dladdr((void *) fn, &di) == 0 || di.dli_fname == NULL) {
        const char *e = dlerror();
        snprintf(out, sizeof(out), "ok=false err=dladdr:%s", e != NULL ? e : "unknown");
        dlclose(h);
        (*env)->ReleaseStringUTFChars(env, jpath, p);
        return (*env)->NewStringUTF(env, out);
    }
    snprintf(out, sizeof(out), "ok=true value=%d path=%s", value, di.dli_fname);
    dlclose(h);
    (*env)->ReleaseStringUTFChars(env, jpath, p);
    return (*env)->NewStringUTF(env, out);
}

static uint64_t now_us(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (uint64_t) ts.tv_sec * 1000000u + (uint64_t) (ts.tv_nsec / 1000);
}

/*
 * 从自身 .so 的加载路径解析当前客体包名：
 *   /data/user/0/com.elegy.container/guests/<pkg>/lib/libguestnative.so
 * 同时返回 src 供门禁区分原始库与 dlopen_probe.so 副本。
 */
static void guest_lib_info(char *pkg, size_t pkg_size, char *src, size_t src_size) {
    pkg[0] = '\0';
    src[0] = '\0';
    Dl_info di;
    if (dladdr((void *) (uintptr_t) guest_dlopen_probe_value, &di) != 0
            && di.dli_fname != NULL) {
        snprintf(src, src_size, "%s", di.dli_fname);
        const char *g = strstr(di.dli_fname, "/guests/");
        if (g != NULL) {
            g += 8;
            const char *e = strchr(g, '/');
            if (e != NULL && (size_t) (e - g) < pkg_size) {
                memcpy(pkg, g, (size_t) (e - g));
                pkg[e - g] = '\0';
            }
        }
    }
    if (pkg[0] == '\0') {
        snprintf(pkg, pkg_size, "%s", "unknown");
    }
}

static void fd_path(int fd, char *out, size_t out_size) {
    out[0] = '\0';
    if (fd < 0) {
        return;
    }
    char link[64];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    // 原始系统调用：绕过被 hook 的 readlink，避免宿主路径被反向映射回客体路径。
    long n = syscall(SYS_readlinkat, AT_FDCWD, link, out, out_size - 1);
    if (n > 0) {
        out[n] = '\0';
    } else {
        out[0] = '\0';
    }
}

__attribute__((constructor)) static void guest_native_ctor(void) {
    char pkg[256];
    char src[PATH_MAX];
    char path[PATH_MAX];
    char fdpath[PATH_MAX];
    guest_lib_info(pkg, sizeof(pkg), src, sizeof(src));
    // 首次 ctor IO 只做只读探测，不自行建文件；补扫后复查同一路径。
    snprintf(path, sizeof(path), "/data/data/%s/probe.txt", pkg);
    uint64_t t = now_us();
    errno = 0;
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    int err = errno;
    fd_path(fd, fdpath, sizeof(fdpath));
    struct stat st;
    unsigned long long dev = 0, ino = 0;
    if (fd >= 0 && fstat(fd, &st) == 0) {
        dev = (unsigned long long) st.st_dev;
        ino = (unsigned long long) st.st_ino;
    }
    GLOGI("GUEST_NATIVE_CTOR seq=1 ts_us=%llu pkg=%s src=%s path=%s io=%d errno=%d "
          "dev=%llu ino=%llu fdpath=%s",
          (unsigned long long) t, pkg, src, path, fd >= 0 ? 1 : 0, err, dev, ino,
          fdpath[0] != '\0' ? fdpath : "<none>");
    if (fd >= 0) {
        close(fd);
    }
}

JNIEXPORT jstring JNICALL
Java_com_elegy_guestapp_NativeProbe_ctorRecheck(JNIEnv *env, jclass clazz) {
    (void) clazz;
    char out[2048];
    char pkg[256];
    char src[PATH_MAX];
    char path[PATH_MAX];
    char fdpath[PATH_MAX];
    guest_lib_info(pkg, sizeof(pkg), src, sizeof(src));
    snprintf(path, sizeof(path), "/data/data/%s/probe.txt", pkg);
    uint64_t t = now_us();
    errno = 0;
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    int err = errno;
    fd_path(fd, fdpath, sizeof(fdpath));
    struct stat st;
    unsigned long long dev = 0, ino = 0;
    if (fd >= 0 && fstat(fd, &st) == 0) {
        dev = (unsigned long long) st.st_dev;
        ino = (unsigned long long) st.st_ino;
    }
    if (fd >= 0) {
        close(fd);
    }
    snprintf(out, sizeof(out),
             "ok=%d ts_us=%llu pkg=%s src=%s path=%s dev=%llu ino=%llu "
             "fdpath=%s errno=%d",
             fd >= 0 ? 1 : 0, (unsigned long long) t, pkg, src, path, dev, ino,
             fdpath[0] != '\0' ? fdpath : "<none>", err);
    GLOGI("GUEST_NATIVE_CTOR_RECHECK %s", out);
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT jstring JNICALL
Java_com_elegy_guestapp_NativeProbe_dlopenFdProbe(JNIEnv *env, jclass clazz, jstring jpath) {
    (void) clazz;
    char out[2048];
    char path[PATH_MAX];
    char fdpath[PATH_MAX];
    const char *p = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (p == NULL) {
        return (*env)->NewStringUTF(env, "ok=0 err=GetStringUTFChars");
    }
    snprintf(path, sizeof(path), "%s", p);
    (*env)->ReleaseStringUTFChars(env, jpath, p);

    errno = 0;
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    int oerr = errno;
    if (fd < 0) {
        snprintf(out, sizeof(out), "ok=0 fd=-1 flags=0x%llx errno=%d path=%s",
                 (unsigned long long) ANDROID_DLEXT_USE_LIBRARY_FD, oerr, path);
        GLOGI("GUEST_DLOPEN_FD_CALL %s", out);
        return (*env)->NewStringUTF(env, out);
    }
    fd_path(fd, fdpath, sizeof(fdpath));
    android_dlextinfo info;
    memset(&info, 0, sizeof(info));
    info.flags = ANDROID_DLEXT_USE_LIBRARY_FD;
    info.library_fd = fd;
    uint64_t t = now_us();
    errno = 0;
    void *h = android_dlopen_ext(path, RTLD_NOW | RTLD_LOCAL, &info);
    int derr = errno;
    snprintf(out, sizeof(out),
             "ok=%d fd=%d flags=0x%llx errno=%d ts_us=%llu filename=%s path=%s fdpath=%s",
             h != NULL ? 1 : 0, fd, (unsigned long long) info.flags, derr,
             (unsigned long long) t, path, path, fdpath[0] != '\0' ? fdpath : "<none>");
    GLOGI("GUEST_DLOPEN_FD_CALL %s", out);
    if (h != NULL) {
        dlclose(h);
    }
    close(fd);
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT jstring JNICALL
Java_com_elegy_guestapp_NativeProbe_dlopenNsProbe(JNIEnv *env, jclass clazz, jstring jpath) {
    (void) clazz;
    char out[2048];
    char path[PATH_MAX];
    const char *p = (*env)->GetStringUTFChars(env, jpath, NULL);
    if (p == NULL) {
        return (*env)->NewStringUTF(env, "ok=0 err=GetStringUTFChars");
    }
    snprintf(path, sizeof(path), "%s", p);
    (*env)->ReleaseStringUTFChars(env, jpath, p);

    typedef struct android_namespace_t *(*get_ns_fn)(const char *);
    get_ns_fn getns = (get_ns_fn) dlsym(RTLD_DEFAULT, "android_get_exported_namespace");
    if (getns == NULL) {
        getns = (get_ns_fn) dlsym(RTLD_DEFAULT,
                                  "__loader_android_get_exported_namespace");
    }
    struct android_namespace_t *ns = NULL;
    const char *ns_src = "null";
    // 优先读取宿主 hook 在 System.loadLibrary 时抓到的有效 namespace 指针。
    char pkg[256];
    char src[PATH_MAX];
    guest_lib_info(pkg, sizeof(pkg), src, sizeof(src));
    const char *roots[] = {
            "/data/user/0/com.elegy.container/guests/%s/.ns_ptr",
            "/data/data/com.elegy.container/guests/%s/.ns_ptr",
    };
    for (size_t ri = 0; ri < sizeof(roots) / sizeof(roots[0]) && ns == NULL; ri++) {
        char nspath[PATH_MAX];
        snprintf(nspath, sizeof(nspath), roots[ri], pkg);
        int nfd = (int) syscall(SYS_openat, AT_FDCWD, nspath, O_RDONLY | O_CLOEXEC);
        if (nfd >= 0) {
            char nb[64];
            long rn = (long) syscall(SYS_read, nfd, nb, sizeof(nb) - 1);
            syscall(SYS_close, nfd);
            if (rn > 0) {
                nb[rn] = '\0';
                unsigned long long v = strtoull(nb, NULL, 16);
                if (v != 0) {
                    ns = (struct android_namespace_t *) (uintptr_t) v;
                    ns_src = "host-hook";
                }
            }
        }
    }
    if (ns == NULL && getns != NULL) {
        ns = getns("default");
        if (ns != NULL) {
            ns_src = "exported-default";
        } else {
            ns = getns("classloader-namespace");
            if (ns != NULL) {
                ns_src = "exported-classloader";
            }
        }
    }
    android_dlextinfo info;
    memset(&info, 0, sizeof(info));
    info.flags = ANDROID_DLEXT_USE_NAMESPACE;
    info.library_namespace = ns;
    uint64_t t = now_us();
    errno = 0;
    // 用 namespace 内可解析的系统库验证原参透传；不会因客体绝对路径被 namespace 拒绝。
    const char *ns_path = "libdl.so";
    void *h = android_dlopen_ext(ns_path, RTLD_NOW | RTLD_LOCAL, &info);
    int derr = errno;
    snprintf(out, sizeof(out),
             "ok=%d ns=0x%llx flags=0x%llx ns_src=%s errno=%d ts_us=%llu filename=%s path=%s",
             h != NULL ? 1 : 0, (unsigned long long) (uintptr_t) ns,
             (unsigned long long) info.flags,
             ns_src, derr, (unsigned long long) t, ns_path, ns_path);
    GLOGI("GUEST_DLOPEN_NS_CALL %s", out);
    if (h != NULL) {
        dlclose(h);
    }
    return (*env)->NewStringUTF(env, out);
}
