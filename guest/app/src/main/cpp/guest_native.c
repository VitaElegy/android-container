#define _GNU_SOURCE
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
#include <link.h>
#include <linux/stat.h>
#include <stdint.h>
#include <string.h>
#include <sys/mman.h>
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

#if defined(__aarch64__)
/* No libc syscall() or PLT relocation at these call sites. Keep Linux's raw
 * negative errno so the verifier can distinguish an unmapped call from EFAULT. */
static inline long l2_svc(long nr, long a, long b, long c, long d, long e) {
    register long x0 __asm__("x0") = a;
    register long x1 __asm__("x1") = b;
    register long x2 __asm__("x2") = c;
    register long x3 __asm__("x3") = d;
    register long x4 __asm__("x4") = e;
    register long x8 __asm__("x8") = nr;
    __asm__ volatile("svc #0" : "+r"(x0) : "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x8)
                     : "memory", "cc");
    return x0;
}

static int l2_fd_label(int fd, const char *want) {
    char link[64], target[128];
    snprintf(link, sizeof(link), "/proc/self/fd/%d", fd);
    size_t len = strlen(want);
    ssize_t n = readlink(link, target, sizeof(target));
    return n == (ssize_t)len && memcmp(target, want, len) == 0;
}

static int l2_proc_dups(int fd, const char *label) {
    int copies[] = {
        dup(fd), open("/dev/null", O_RDONLY | O_CLOEXEC),
        open("/dev/null", O_RDONLY), fcntl(fd, F_DUPFD, 0),
        fcntl(fd, F_DUPFD_CLOEXEC, 0),
    };
    int ok = copies[1] >= 0 && dup2(fd, copies[1]) == copies[1]
          && copies[2] >= 0 && dup3(fd, copies[2], O_CLOEXEC) == copies[2];
    for (size_t i = 0; i < sizeof(copies) / sizeof(copies[0]); i++) {
        if (copies[i] < 0 || !l2_fd_label(copies[i], label)) ok = 0;
        if (copies[i] >= 0) close(copies[i]);
    }
    return ok;
}

static int l2_proc_view(void) {
    const char *const paths[] = {"/proc/self/maps", "/proc/self/mounts"};
    int fds[12];
    int ok = 1;
    for (size_t i = 0; i < sizeof(fds) / sizeof(fds[0]); i++) {
        const char *path = paths[i % 2];
        int fd = fds[i] = open(path, O_RDONLY | O_CLOEXEC);
        if (fd < 0) {
            ok = 0;
            continue;
        }
        char sample, fdpath[128];
        fd_path(fd, fdpath, sizeof(fdpath));
        int flags = fcntl(fd, F_GETFL);
        int fdflags = fcntl(fd, F_GETFD);
        int seals = fcntl(fd, F_GET_SEALS);
        if (read(fd, &sample, 1) != 1 || flags < 0 || (flags & O_ACCMODE) != O_RDONLY
                || fdflags < 0 || !(fdflags & FD_CLOEXEC)
                || seals < 0 || !(seals & F_SEAL_WRITE)
                || strncmp(fdpath, "/memfd:", 7) != 0) ok = 0;
        errno = 0;
        if (write(fd, "x", 1) != -1 || (errno != EBADF && errno != EPERM)) ok = 0;
    }
    for (size_t i = 0; i < sizeof(fds) / sizeof(fds[0]); i++) {
        if (fds[i] >= 0 && !l2_fd_label(fds[i], paths[i % 2])) ok = 0;
    }
    for (size_t i = 0; i < 2; i++) {
        errno = 0;
        int dir = open(paths[i], O_RDONLY | O_DIRECTORY | O_CLOEXEC);
        if (dir != -1 || errno != ENOTDIR) ok = 0;
        if (dir >= 0) close(dir);
        if (fds[i] >= 0 && !l2_proc_dups(fds[i], paths[i])) ok = 0;
    }

    long pagesize = sysconf(_SC_PAGESIZE);
    void *guard = pagesize > 0 ? mmap(NULL, (size_t)pagesize, PROT_NONE,
                                    MAP_PRIVATE | MAP_ANONYMOUS, -1, 0) : MAP_FAILED;
    if (guard == MAP_FAILED || fds[0] < 0) {
        ok = 0;
    } else {
        char link[64], short_out[4] = {'?', '?', '?', '?'};
        snprintf(link, sizeof(link), "/proc/self/fd/%d", fds[0]);
        errno = 0;
        if (readlink(link, guard, 8) != -1 || errno != EFAULT) ok = 0;
        errno = 0;
        if (readlinkat(AT_FDCWD, link, guard, 8) != -1 || errno != EFAULT) ok = 0;
        if (readlink(link, short_out, 3) != 3 || memcmp(short_out, "/pr?", 4) != 0) ok = 0;
    }
    if (guard != MAP_FAILED) munmap(guard, (size_t)pagesize);

    if (fds[0] >= 0) {
        int kept = dup(fds[0]);
        int reuse = open("/dev/null", O_RDONLY | O_CLOEXEC);
        int original = fds[0];
        /* Replace the original atomically; don't close and race another thread
         * for the now unowned FD number. The duplicate must still project. */
        if (reuse < 0 || dup2(reuse, original) != original || !l2_fd_label(original, "/dev/null")) {
            ok = 0;
        }
        if (kept < 0 || !l2_fd_label(kept, paths[0])) ok = 0;
        if (reuse >= 0) close(reuse);
        if (kept >= 0) close(kept);
    }
    for (size_t i = 0; i < sizeof(fds) / sizeof(fds[0]); i++) {
        if (fds[i] >= 0) close(fds[i]);
    }
    return ok;
}

struct l2_phdr {
    uintptr_t base;
    const char *suffix;
    int found;
    unsigned leaks;
};

static int l2_phdr_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void)size;
    struct l2_phdr *probe = data;
    const char *name = info->dlpi_name;
    if (name == NULL) return 0;
    if (strstr(name, "/com.elegy.container/") != NULL
            || strstr(name, "/com.elegy.container-") != NULL) probe->leaks++;
    if (info->dlpi_addr == probe->base && name[0] == '/'
            && strstr(name, probe->suffix) != NULL) probe->found++;
    return 0;
}

static int l2_check_library(void *handle, const char *suffix, unsigned *leaks) {
    if (handle == NULL) {
        const char *err = dlerror();
        GLOGI("L2_NATIVE dlopen failed: %s", err != NULL ? err : "unknown");
        return 0;
    }
    int (*fn)(void) = (int (*)(void))dlsym(handle, "l2_aux_value");
    Dl_info di;
    int ok = fn != NULL && fn() == 64231 && dladdr((void *)fn, &di) != 0;
    if (ok) {
        struct l2_phdr probe = {(uintptr_t)di.dli_fbase, suffix, 0, 0};
        dl_iterate_phdr(l2_phdr_cb, &probe);
        *leaks += probe.leaks;
        ok = probe.found == 1;
    }
    if (dlclose(handle) != 0) ok = 0;
    return ok;
}

static int l2_write_all(int fd, const char *buf, size_t len) {
    while (len > 0) {
        ssize_t n = TEMP_FAILURE_RETRY(write(fd, buf, len));
        if (n <= 0) return 0;
        buf += n;
        len -= (size_t)n;
    }
    return 1;
}

#define L2_AUX "libguest_l2_aux.so"
#define L2_LIBRARY_OFFSET 16384

static int l2_make_offset_file(int src, const char *offset_path) {
    int dst = open(offset_path, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0600);
    if (dst < 0) return -1;
    char buf[4096];
    int ok = lseek(dst, L2_LIBRARY_OFFSET, SEEK_SET) == L2_LIBRARY_OFFSET;
    while (ok) {
        ssize_t n = TEMP_FAILURE_RETRY(read(src, buf, sizeof(buf)));
        if (n <= 0) {
            ok = n == 0;
            break;
        }
        ok = l2_write_all(dst, buf, (size_t)n);
    }
    if (ok) ok = fchmod(dst, 0500) == 0;
    if (close(dst) != 0) ok = 0;
    if (ok) {
        int fd = open(offset_path, O_RDONLY | O_CLOEXEC);
        if (fd >= 0) return fd;
    }
    unlink(offset_path);
    return -1;
}

static void l2_loader(const char *root, int result[5], unsigned *leaks) {
    const int flags = RTLD_NOW | RTLD_LOCAL;
    char path[PATH_MAX], offset_path[PATH_MAX], nonexistent[PATH_MAX];
    snprintf(path, sizeof(path), "%s/lib/" L2_AUX, root);
    snprintf(nonexistent, sizeof(nonexistent), "%s/lib/l2-logical-name.so", root);
    char offset_name[64];
    snprintf(offset_name, sizeof(offset_name), ".l2-%d-offset.so", (int)getpid());
    snprintf(offset_path, sizeof(offset_path), "%s/cache/%s", root, offset_name);

    /* Only the guest classloader namespace has the extracted guest lib dir
     * on its search path. Test the soname before any absolute-path load. */
    result[0] = l2_check_library(dlopen(L2_AUX, flags), "/lib/" L2_AUX, leaks);
    result[1] = l2_check_library(dlopen(path, flags), "/lib/" L2_AUX, leaks);
    result[2] = l2_check_library(android_dlopen_ext(path, flags, NULL), "/lib/" L2_AUX, leaks);
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return;
    android_dlextinfo ext = {.flags = ANDROID_DLEXT_USE_LIBRARY_FD, .library_fd = fd};
    result[3] = l2_check_library(android_dlopen_ext(nonexistent, flags, &ext),
                                 "/lib/" L2_AUX, leaks);

    int offset = l2_make_offset_file(fd, offset_path);
    close(fd);
    if (offset < 0) return;
    ext.flags |= ANDROID_DLEXT_USE_LIBRARY_FD_OFFSET;
    ext.library_fd = offset;
    ext.library_fd_offset = L2_LIBRARY_OFFSET;
    result[4] = l2_check_library(android_dlopen_ext(nonexistent, flags, &ext),
                                 offset_name, leaks);
    close(offset);
    unlink(offset_path);
}

static const char l2_payload[] = "L2-native-path-fixture\n";

static int l2_read_payload(long fd) {
    if (fd < 0) return (int)fd;
    char buf[sizeof(l2_payload)] = {0};
    ssize_t n = TEMP_FAILURE_RETRY(read((int)fd, buf, sizeof(buf)));
    close((int)fd);
    return n == (ssize_t)(sizeof(l2_payload) - 1) && memcmp(buf, l2_payload, (size_t)n) == 0 ? 0 : -EIO;
}

struct l2_raw_result {
    int fixture;
    int libc_io;
    int invalid;
    int boundary;
    int relative;
    long openat, stat, access, link, statx;
};

static void l2_raw_paths(const char *root, struct l2_raw_result *result) {
    char path[PATH_MAX], link[PATH_MAX], cache[PATH_MAX];
    char file[64];
    snprintf(file, sizeof(file), ".l2-%d-raw.txt", (int)getpid());
    snprintf(cache, sizeof(cache), "%s/cache", root);
    snprintf(path, sizeof(path), "%s/%s", cache, file);
    snprintf(link, sizeof(link), "%s.link", path);
    int fd = open(path, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, 0600);
    if (fd < 0) return;
    int wrote = l2_write_all(fd, l2_payload, sizeof(l2_payload) - 1);
    close(fd);
    if (!wrote || symlink(file, link) != 0) {
        unlink(path);
        return;
    }
    result->fixture = 1;
    fd = open(path, O_RDONLY | O_CLOEXEC);
    result->libc_io = fd >= 0 && l2_read_payload(fd) == 0;

    result->openat = l2_read_payload(l2_svc(SYS_openat, AT_FDCWD, (long)path, O_RDONLY | O_CLOEXEC, 0, 0));
    struct stat st = {0};
    result->stat = l2_svc(SYS_newfstatat, AT_FDCWD, (long)path, (long)&st, 0, 0);
    if (result->stat == 0 && st.st_size != sizeof(l2_payload) - 1) result->stat = -EIO;
    result->access = l2_svc(SYS_faccessat, AT_FDCWD, (long)path, R_OK, 0, 0);
    char target[128];
    result->link = l2_svc(SYS_readlinkat, AT_FDCWD, (long)link, (long)target, sizeof(target), 0);
    if (result->link >= 0) {
        result->link = result->link == (long)strlen(file)
                && memcmp(file, target, (size_t)result->link) == 0 ? 0 : -EIO;
    }
    struct statx stx = {0};
    result->statx = l2_svc(SYS_statx, AT_FDCWD, (long)path, 0, STATX_SIZE, (long)&stx);
    if (result->statx == 0 && (!(stx.stx_mask & STATX_SIZE)
            || stx.stx_size != sizeof(l2_payload) - 1)) result->statx = -EIO;

    int dir = open(cache, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir >= 0) {
        result->relative = l2_read_payload(l2_svc(SYS_openat, dir, (long)file, O_RDONLY | O_CLOEXEC, 0, 0)) == 0;
        close(dir);
    }
    long page = sysconf(_SC_PAGESIZE);
    char *edge = page > 0 ? mmap(NULL, (size_t)page * 2, PROT_READ | PROT_WRITE,
                                 MAP_PRIVATE | MAP_ANONYMOUS, -1, 0) : MAP_FAILED;
    if (edge != MAP_FAILED) {
        char *guard = edge + page;
        if (mprotect(guard, (size_t)page, PROT_NONE) == 0) {
            size_t len = strlen(path) + 1;
            memcpy(guard - len, path, len);
            result->boundary = l2_read_payload(l2_svc(SYS_openat, AT_FDCWD,
                                        (long)(guard - len), O_RDONLY | O_CLOEXEC, 0, 0));
            /* Absolute unmapped control paths work with/without seccomp.
             * Keep the fault check independent of whether fixture mapping is on. */
            result->invalid =
                l2_svc(SYS_openat, AT_FDCWD, (long)guard, O_RDONLY, 0, 0) == -EFAULT
                && l2_svc(SYS_newfstatat, AT_FDCWD, (long)"/dev/null", (long)guard, 0, 0) == -EFAULT
                && l2_svc(SYS_readlinkat, AT_FDCWD, (long)"/proc/self/exe", (long)guard, 16, 0) == -EFAULT
                && l2_svc(SYS_statx, AT_FDCWD, (long)"/dev/null", 0, STATX_SIZE, (long)guard) == -EFAULT;
        }
        munmap(edge, (size_t)page * 2);
    }
    unlink(link);
    unlink(path);
}
#endif

JNIEXPORT jstring JNICALL
Java_com_elegy_guestapp_NativeProbe_l2Native(JNIEnv *env, jclass clazz, jstring package_name) {
    (void)clazz;
#if defined(__aarch64__)
    const char *pkg = (*env)->GetStringUTFChars(env, package_name, NULL);
    if (pkg == NULL) return NULL;
    char root[512];
    int n = snprintf(root, sizeof(root), "/data/data/%s", pkg);
    (*env)->ReleaseStringUTFChars(env, package_name, pkg);
    if (n <= 0 || (size_t)n >= sizeof(root)) return (*env)->NewStringUTF(env, "bad package");

    int proc = l2_proc_view();
    int loads[5] = {0};
    unsigned leaks = 0;
    l2_loader(root, loads, &leaks);
    struct l2_raw_result raw = {.boundary = -EIO};
    l2_raw_paths(root, &raw);
    char out[400];
    snprintf(out, sizeof(out),
             "uid=%d proc=%d soname=%d dlopen=%d ext=%d fd=%d offset=%d phdr_leaks=%u "
             "fixture=%d libc=%d invalid=%d relative=%d boundary=%d "
             "openat=%ld newfstatat=%ld faccessat=%ld readlinkat=%ld statx=%ld",
             (int)getuid(), proc, loads[0], loads[1], loads[2], loads[3], loads[4], leaks,
             raw.fixture, raw.libc_io, raw.invalid, raw.relative, raw.boundary,
             raw.openat, raw.stat, raw.access, raw.link, raw.statx);
    return (*env)->NewStringUTF(env, out);
#else
    (void)package_name;
    return (*env)->NewStringUTF(env, "arm64 required");
#endif
}
