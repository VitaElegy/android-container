#define _GNU_SOURCE
#include <jni.h>
#include <android/log.h>
#include <android/dlext.h>
#include <dirent.h>
#include <errno.h>
#include <dlfcn.h>
#include <elf.h>
#include <fcntl.h>
#include <link.h>
#include <stdarg.h>
#include <stdint.h>
#include <pthread.h>
#include <sys/system_properties.h>

#define FORTIFY_EXPORT __attribute__((visibility("default"), noinline))
#include <stdio.h>
#include <string.h>
#include <stdlib.h>
#include <limits.h>
#include <sys/mman.h>
#include <sys/inotify.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/time.h>
#include <sys/vfs.h>
#include <sys/wait.h>
#include <signal.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <utime.h>

#include "proc_view.h"
#include "seccomp_path.h"

#define TAG "ContainerNative"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

/*
 * dl_iterate_phdr 回调/ g_patch_mu 临界区内绝不可调 liblog：
 * liblog 的回调可能再次进入 linker 迭代，清空外层回滚账本。
 * 回调内只写 TLS 缓冲，解锁且离开 linker 回调后再统一打印。
 */
#define DEFER_LOG_MAX 16
#define DEFER_LOG_LEN 256
typedef struct {
    int prio;
    char msg[DEFER_LOG_LEN];
} DeferredLog;
static _Thread_local DeferredLog tls_defer_logs[DEFER_LOG_MAX];
static _Thread_local int tls_defer_count;
static _Thread_local int tls_iterating;
static _Thread_local int tls_flushing;

static void defer_log(int prio, const char *fmt, ...) {
    if (tls_flushing || tls_defer_count >= DEFER_LOG_MAX) {
        return;
    }
    DeferredLog *d = &tls_defer_logs[tls_defer_count];
    d->prio = prio;
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(d->msg, sizeof(d->msg), fmt, ap);
    va_end(ap);
    tls_defer_count++;
}

static void flush_defer_logs(void) {
    if (tls_flushing || tls_defer_count == 0) return;
    // Nested scans may reset the count; defer_log suppresses writes while flushing.
    int count = tls_defer_count;
    tls_flushing = 1;
    for (int i = 0; i < count; i++) {
        __android_log_write(tls_defer_logs[i].prio, TAG, tls_defer_logs[i].msg);
    }
    tls_defer_count = 0;
    tls_flushing = 0;
}

#define DLOGI(...) defer_log(ANDROID_LOG_INFO, __VA_ARGS__)
#define DLOGW(...) defer_log(ANDROID_LOG_WARN, __VA_ARGS__)

#define CONTAINER_PATH_MAX 4096
#define CONTAINER_PROP_VALUE_MAX 92
extern int __system_property_get(const char *name, char *value);

/* 客体路径前缀 -> 宿主 guests 目录 */
static char g_prefix_data[CONTAINER_PATH_MAX];   /* /data/data/<guest> */
static char g_prefix_user0[CONTAINER_PATH_MAX];  /* /data/user/0/<guest> */
static char g_prefix_userde[CONTAINER_PATH_MAX]; /* /data/user_de/0/<guest> */
static char g_guest_canonical[CONTAINER_PATH_MAX];
static char g_prefix_de_current[CONTAINER_PATH_MAX];
enum { EXT_DATA, EXT_OBB, EXT_MEDIA, EXT_KIND_COUNT, EXT_ALIAS_COUNT = 5 };
static char g_external[EXT_KIND_COUNT][EXT_ALIAS_COUNT][CONTAINER_PATH_MAX];
static char g_host_root[CONTAINER_PATH_MAX];
static char g_host_root_alias[CONTAINER_PATH_MAX]; /* /data/data 形式（内核 canonical） */
static char g_host_de_root[CONTAINER_PATH_MAX];
static char g_cmdline_path[CONTAINER_PATH_MAX];
static volatile int g_enabled = 0;
static size_t g_page_size = 0;

/* 真实函数（dlsym 取得，避免调用被 patch 的 GOT） */
static void *(*loader_dlopen)(const char *, int, const void *);
static void *(*loader_android_dlopen_ext)(const char *, int, const android_dlextinfo *, const void *);
static int (*real_execve)(const char *, char *const[], char *const[]);
static char *(*real_realpath)(const char *, char *);
static int (*real_faccessat)(int, const char *, int, int);
static int (*real_fchmodat)(int, const char *, mode_t, int);
static DIR *(*real_opendir)(const char *);

/* ------------------------------------------------------------------ 路径映射 */

static int has_prefix(const char *path, const char *prefix) {
    if (prefix[0] == '\0') {
        return 0;
    }
    size_t n = strlen(prefix);
    if (strncmp(path, prefix, n) != 0) {
        return 0;
    }
    return path[n] == '/' || path[n] == '\0';
}

/* Keep these aliases in sync with GuestExternalStorage.rules(). */
static void configure_external_paths(const char *pkg, unsigned user) {
    const char *dirs[] = {"data", "obb", "media"};
    for (size_t i = 0; i < EXT_KIND_COUNT; ++i) {
        char (*paths)[CONTAINER_PATH_MAX] = g_external[i];
        snprintf(paths[0], sizeof(paths[0]), "/storage/emulated/%u/Android/%s/%s", user, dirs[i], pkg);
        snprintf(paths[1], sizeof(paths[1]), "/storage/emulated/0/Android/%s/%s", dirs[i], pkg);
        snprintf(paths[2], sizeof(paths[2]), "/sdcard/Android/%s/%s", dirs[i], pkg);
        snprintf(paths[3], sizeof(paths[3]), "/storage/self/primary/Android/%s/%s", dirs[i], pkg);
        snprintf(paths[4], sizeof(paths[4]), "/mnt/user/%u/primary/Android/%s/%s", user, dirs[i], pkg);
    }
}

/* Resolves guest prefixes only, not the synthetic /proc cmdline file.
 * Returns 1 on success, 0 if unmatched, -1 if the host path will not fit.
 * preserved_tail is the number of trailing bytes copied from the input path.
 * out may alias path, so move the tail before replacing the prefix. */
static int map_guest_path(const char *path, char *out, size_t out_size,
                          size_t *preserved_tail) {
    if (path == NULL || path[0] != '/'
            || !__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) {
        return 0;
    }
    const char *prefixes[] = {g_prefix_data, g_prefix_user0, g_guest_canonical,
                              g_prefix_userde, g_prefix_de_current};
    const char *suffix = NULL;
    const char *root = g_host_root;
    const char *subdir = "";
    for (size_t i = 0; i < EXT_KIND_COUNT && suffix == NULL; ++i) {
        for (size_t j = 0; j < EXT_ALIAS_COUNT; ++j) {
            if (has_prefix(path, g_external[i][j])) {
                suffix = path + strlen(g_external[i][j]);
                subdir = i == EXT_MEDIA ? "/ext_media" : "/ext";
                break;
            }
        }
    }
    if (suffix == NULL) {
        for (size_t i = 0; i < sizeof(prefixes) / sizeof(prefixes[0]); ++i) {
            if (has_prefix(path, prefixes[i])) {
                suffix = path + strlen(prefixes[i]);
                if (prefixes[i] == g_prefix_userde || prefixes[i] == g_prefix_de_current)
                    root = g_host_de_root;
                break;
            }
        }
    }
    if (suffix == NULL) return 0;
    size_t parent_len = strlen(root);
    if (parent_len == 0) return 0;
    size_t subdir_len = strlen(subdir);
    size_t tail_len = strlen(suffix);
    if (parent_len + subdir_len >= out_size || tail_len >= out_size - parent_len - subdir_len)
        return -1;
    memmove(out + parent_len + subdir_len, suffix, tail_len + 1);
    memcpy(out, root, parent_len);
    memcpy(out + parent_len, subdir, subdir_len);
    if (preserved_tail != NULL) *preserved_tail = tail_len;
    return 1;
}

/* Used in SIGSYS with a kernel-copied, terminated pathname. No logging or
 * locks here. A miss deliberately does not synthesize proc or cmdline. */
int seccomp_path_rewrite(const char *path, char *out, size_t cap) {
    return map_guest_path(path, out, cap, NULL);
}

/*
 * 纯栈操作：hook 内不能 malloc / 调 JNI。
 * 命中返回 out（宿主路径），否则返回 NULL。
 */
static const char *redirect_path(const char *path, char *out, size_t out_size) {
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE) || path == NULL) {
        return NULL;
    }
    if (path[0] == '/' && strncmp(path, "/proc/", 6) == 0) {
        char self_pid_cmd[64];
        snprintf(self_pid_cmd, sizeof(self_pid_cmd), "/proc/%d/cmdline", (int) getpid());
        if (g_cmdline_path[0] != '\0'
                && (strcmp(path, "/proc/self/cmdline") == 0 || strcmp(path, self_pid_cmd) == 0)) {
            int n = snprintf(out, out_size, "%s", g_cmdline_path);
            if (n > 0 && (size_t) n < out_size) {
                return out;
            }
        }
        return NULL;
    }
    return map_guest_path(path, out, out_size, NULL) == 1 ? out : NULL;
}

/* 反向：宿主 guests 路径 -> 客体规范路径（readlink / getcwd 用）。 */
static int reverse_from_root(const char *path, const char *root, const char *guest,
                             char *out, size_t out_size) {
    size_t rl = strlen(root);
    if (rl == 0 || strncmp(path, root, rl) != 0) {
        return 0;
    }
    if (path[rl] != '/' && path[rl] != '\0') {
        return 0;
    }
    size_t gc = strlen(guest);
    size_t rest = strlen(path + rl);
    if (gc + rest + 1 > out_size) {
        return 0;
    }
    memcpy(out, guest, gc);
    memcpy(out + gc, path + rl, rest + 1);
    return 1;
}

static int reverse_path(const char *path, char *out, size_t out_size) {
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE) || path == NULL) {
        return 0;
    }
    return reverse_from_root(path, g_host_root, g_guest_canonical, out, out_size)
            || reverse_from_root(path, g_host_root_alias, g_guest_canonical, out, out_size)
            || reverse_from_root(path, g_host_de_root, g_prefix_de_current, out, out_size);
}

/* ------------------------------------------------------------------ GOT patch */

static void fortify_fatal(const char *msg) {
    /* Bionic 的 __fortify_fatal 是 LOCAL HIDDEN 变参符号，dlsym 不可达；
       这里用可观测日志 + abort，满足 FORTIFY 的“立即中止”语义。 */
    LOGE("CONTAINER_FORTIFY_FATAL: %s", msg);
    abort();
}

static int parse_maps_line(char *line, uintptr_t page, int *prot) {
    uintptr_t start = 0, end = 0;
    int i = 0;
    while (line[i] != '\0' && line[i] != '-') {
        int c = line[i];
        if (c >= '0' && c <= '9') start = start * 16 + (uintptr_t) (c - '0');
        else if (c >= 'a' && c <= 'f') start = start * 16 + (uintptr_t) (c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') start = start * 16 + (uintptr_t) (c - 'A' + 10);
        else return 0;
        i++;
    }
    if (line[i] != '-') return 0;
    i++;
    while (line[i] != '\0' && line[i] != ' ') {
        int c = line[i];
        if (c >= '0' && c <= '9') end = end * 16 + (uintptr_t) (c - '0');
        else if (c >= 'a' && c <= 'f') end = end * 16 + (uintptr_t) (c - 'a' + 10);
        else if (c >= 'A' && c <= 'F') end = end * 16 + (uintptr_t) (c - 'A' + 10);
        else return 0;
        i++;
    }
    if (line[i] != ' ' || page < start || page >= end) return 0;
    i++;
    int flags = 0;
    if (i + 4 > (int) strlen(line)) return 0;
    if (line[i] == 'r') flags |= PROT_READ;
    if (line[i + 1] == 'w') flags |= PROT_WRITE;
    if (line[i + 2] == 'x') flags |= PROT_EXEC;
    *prot = flags;
    return flags != 0 || line[i + 3] == 'p';
}

static int g_patch_ro_checked;
static int g_patch_ro_ok;
static int g_patch_failed;

typedef struct {
    void **slot;
    void *old;
    uintptr_t page;
    int prot;
} PatchRec;

/* Sized for the aggregate transaction, not the imports of a single module. */
static PatchRec g_patches[2048];
static int g_patch_count;
static int page_prot_from_maps(uintptr_t page, int *prot);
static int page_prot_from_maps_ex(uintptr_t page, int *prot, int use_cache);

static int rollback_patches(void) {
    int ok = 1;
    for (int i = g_patch_count - 1; i >= 0; i--) {
        PatchRec *r = &g_patches[i];
        if (mprotect((void *) r->page, g_page_size, PROT_READ | PROT_WRITE) != 0) {
            ok = 0;
            continue;
        }
        __atomic_store_n(r->slot, r->old, __ATOMIC_RELEASE);
        __builtin___clear_cache((char *) r->slot,
                                (char *) r->slot + sizeof(void *));
        if (mprotect((void *) r->page, g_page_size, r->prot) != 0) {
            ok = 0;
        } else {
            int verify = 0;
            if (!page_prot_from_maps_ex(r->page, &verify, 0) || verify != r->prot) {
                ok = 0;
            }
        }
    }
    g_patch_count = 0;
    return ok;
}

static int page_prot_from_maps_ex(uintptr_t page, int *prot, int use_cache) {
    (void) use_cache;
    int fd = (int) syscall(SYS_openat, AT_FDCWD, "/proc/self/maps", O_RDONLY | O_CLOEXEC);
    if (fd < 0) {
        return 0;
    }
    char buf[8192];
    char line[512];
    size_t ll = 0;
    int found = 0;
    int flags = 0;
    ssize_t n;
    while (!found && (n = read(fd, buf, sizeof(buf))) > 0) {
        for (ssize_t i = 0; i < n; i++) {
            char c = buf[i];
            if (c == '\n') {
                line[ll] = '\0';
                if (parse_maps_line(line, page, &flags)) {
                    found = 1;
                    break;
                }
                ll = 0;
            } else if (ll + 1 < sizeof(line)) {
                line[ll++] = c;
            }
        }
    }
    close(fd);
    if (found) {
        *prot = flags;
    }
    return found;
}

static int page_prot_from_maps(uintptr_t page, int *prot) {
    return page_prot_from_maps_ex(page, prot, 1);
}

static int patch_slot(void **slot, void *replacement) {
    if (g_patch_count >= (int) (sizeof(g_patches) / sizeof(g_patches[0]))) {
        __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
        return -1;
    }
    uintptr_t addr = (uintptr_t) slot;
    uintptr_t page = addr & ~((uintptr_t) g_page_size - 1);
    int orig = 0;
    if (!page_prot_from_maps(page, &orig) || (orig & PROT_EXEC) || !(orig & PROT_READ)) {
        __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
        return -1;
    }
    if (mprotect((void *) page, g_page_size, PROT_READ | PROT_WRITE) != 0) {
        __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
        return -1;
    }
    void *old = __atomic_load_n(slot, __ATOMIC_ACQUIRE);
    g_patches[g_patch_count].slot = slot;
    g_patches[g_patch_count].old = old;
    g_patches[g_patch_count].page = page;
    g_patches[g_patch_count].prot = orig;
    g_patch_count++;
    __atomic_store_n(slot, replacement, __ATOMIC_RELEASE);
    __builtin___clear_cache((char *) addr, (char *) addr + sizeof(void *));
    /* RELRO 等只读页写完立即恢复原权限，避免长期留下可写 GOT。 */
    if (!(orig & PROT_WRITE)) {
        if (mprotect((void *) page, g_page_size, orig) != 0) {
            __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
            return -1;
        }
        __atomic_add_fetch(&g_patch_ro_checked, 1, __ATOMIC_RELAXED);
    }
    /* 无条件按 maps 复核完整权限；读失败或与原权限不等即整笔失败。 */
    int now = 0;
    if (page_prot_from_maps_ex(page, &now, 0) != 1 || now != orig) {
        __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
        return -1;
    }
    if (!(orig & PROT_WRITE) && now == orig) {
        __atomic_add_fetch(&g_patch_ro_ok, 1, __ATOMIC_RELAXED);
    }
    return 0;
}

typedef struct {
    const char *name;
    void *fn;
} HookEntry;

static int hook_open(const char *path, int flags, ...);
static int hook_openat(int dirfd, const char *path, int flags, ...);
static int hook_access(const char *path, int mode);
static int hook_faccessat(int dirfd, const char *path, int mode, int flags);
static int hook_stat(const char *path, struct stat *st);
static int hook_lstat(const char *path, struct stat *st);
static int hook_fstatat(int dirfd, const char *path, struct stat *st, int flags);
static int hook_statx(int dirfd, const char *path, int flags, unsigned int mask, void *buf);
static int hook_fchmodat(int dirfd, const char *path, mode_t mode, int flags);
static int hook_fchmod(int fd, mode_t mode);
static int hook_chmod(const char *path, mode_t mode);
static FILE *hook_fopen(const char *path, const char *mode);
static FILE *hook_freopen(const char *path, const char *mode, FILE *stream);
static int hook_creat(const char *path, mode_t mode);
static int hook_remove(const char *path);
static int hook_rmdir(const char *path);
static int hook_chown(const char *path, uid_t owner, gid_t group);
static int hook_lchown(const char *path, uid_t owner, gid_t group);
static int hook_stat64(const char *path, struct stat64 *st);
static int hook_lstat64(const char *path, struct stat64 *st);
static int hook_fstatat64(int dirfd, const char *path, struct stat64 *st, int flags);
static int hook_statfs(const char *path, struct statfs *st);
static int hook_statvfs(const char *path, struct statvfs *st);
static int hook_truncate(const char *path, off_t length);
static int hook_truncate64(const char *path, off64_t length);
static int hook_utime(const char *path, const struct utimbuf *times);
static int hook_utimes(const char *path, const struct timeval times[2]);
static int hook_utimensat(int dirfd, const char *path, const struct timespec times[2], int flags);
static int hook_symlink(const char *target, const char *linkpath);
static int hook_symlinkat(const char *target, int dirfd, const char *linkpath);
static int hook_link(const char *old_path, const char *new_path);
static int hook_mkstemp(char *tmpl);
static char *hook_mkdtemp(char *tmpl);
static int hook_inotify_add_watch(int fd, const char *path, uint32_t mask);
static int hook_scandir(const char *path, struct dirent ***namelist,
                        int (*filter)(const struct dirent *),
                        int (*compare)(const struct dirent **, const struct dirent **));
static int hook_mkfifo(const char *path, mode_t mode);
static int hook_mknod(const char *path, mode_t mode, dev_t dev);
static int hook_renameat2(int olddirfd, const char *old_path, int newdirfd,
                          const char *new_path, unsigned int flags);
static DIR *hook_opendir(const char *path);
static int hook_chdir(const char *path);
FORTIFY_EXPORT int hook_open_2(const char *path, int flags);
FORTIFY_EXPORT int hook_openat_2(int dirfd, const char *path, int flags);
FORTIFY_EXPORT ssize_t hook_readlink_chk(const char *path, char *buf, size_t size, size_t buflen);
FORTIFY_EXPORT ssize_t hook_readlinkat_chk(int dirfd, const char *path, char *buf, size_t size,
                                   size_t buflen);
static char *hook_getcwd(char *buf, size_t size);
FORTIFY_EXPORT char *hook_getcwd_chk(char *buf, size_t size, size_t buflen);
FORTIFY_EXPORT char *hook_realpath_chk(const char *path, char *resolved, size_t resolved_len);
static int hook_mkdir(const char *path, mode_t mode);
static int hook_mkdirat(int dirfd, const char *path, mode_t mode);
static int hook_unlink(const char *path);
static int hook_unlinkat(int dirfd, const char *path, int flags);
static int hook_rename(const char *old_path, const char *new_path);
static int hook_renameat(int olddirfd, const char *old_path, int newdirfd, const char *new_path);
static ssize_t hook_readlink(const char *path, char *buf, size_t size);
static ssize_t hook_readlinkat(int dirfd, const char *path, char *buf, size_t size);
static int hook_execve(const char *path, char *const argv[], char *const envp[]);
static char *hook_realpath(const char *path, char *resolved);
static void *hook_dlopen(const char *filename, int flags);
static int (*real_dl_iterate_phdr)(int (*)(struct dl_phdr_info *, size_t, void *), void *);
static void *hook_android_dlopen_ext(const char *filename, int flags,
                                     const android_dlextinfo *extinfo);



typedef struct {
    int (*cb)(struct dl_phdr_info *, size_t, void *);
    void *data;
} phdr_iter_ctx;

static int phdr_iter_trampoline(struct dl_phdr_info *info, size_t size, void *data) {
    phdr_iter_ctx *ctx = (phdr_iter_ctx *) data;
    char mapped[PATH_MAX];
    if (size >= offsetof(struct dl_phdr_info, dlpi_name) + sizeof(info->dlpi_name)
            && info->dlpi_name != NULL && info->dlpi_name[0] == '/'
            && (reverse_path(info->dlpi_name, mapped, sizeof(mapped))
                || proc_view_rewrite_path(info->dlpi_name, mapped, sizeof(mapped)))) {
        struct dl_phdr_info copy = {0};
        size_t copied = size < sizeof(copy) ? size : sizeof(copy);
        memcpy(&copy, info, copied);
        copy.dlpi_name = mapped;
        return ctx->cb(&copy, copied, ctx->data);
    }
    return ctx->cb(info, size, ctx->data);
}

static int hook_dl_iterate_phdr(int (*cb)(struct dl_phdr_info *, size_t, void *), void *data) {
    phdr_iter_ctx ctx = {cb, data};
    return real_dl_iterate_phdr(phdr_iter_trampoline, &ctx);
}


/* L5：属性读取的第一跳。只改写白名单键，其余透传到真实符号。 */
static int (*real_system_property_get)(const char *, char *);
static char g_virtual_model[CONTAINER_PROP_VALUE_MAX] = "GuestModel";

static pthread_mutex_t g_model_mu = PTHREAD_MUTEX_INITIALIZER;

static void snapshot_model(char out[CONTAINER_PROP_VALUE_MAX]) {
    pthread_mutex_lock(&g_model_mu);
    memcpy(out, g_virtual_model, sizeof(g_virtual_model));
    pthread_mutex_unlock(&g_model_mu);
}

static int hook_system_property_get(const char *name, char *value) {
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) {
        return real_system_property_get != NULL ? real_system_property_get(name, value) : 0;
    }
    if (name != NULL && value != NULL && strcmp(name, "ro.product.model") == 0) {
        char model[CONTAINER_PROP_VALUE_MAX];
        snapshot_model(model);
        size_t n = strlen(model);
        memcpy(value, model, n + 1);
        return (int) n;
    }
    if (real_system_property_get == NULL) return 0;
    return real_system_property_get(name, value);
}


/* L4 时钟同源：debug.container.clock_offset_ms 设置后，对
 * CLOCK_MONOTONIC/CLOCK_BOOTTIME 叠加固定偏移，供虚拟传感器/轨迹使用。 */
static int (*real_clock_gettime)(clockid_t, struct timespec *);
static long long g_clock_offset_ns;
static pthread_once_t g_clock_once = PTHREAD_ONCE_INIT;

static void clock_offset_load_once(void) {
    char buf[CONTAINER_PROP_VALUE_MAX] = {0};
    if (real_system_property_get != NULL
            && real_system_property_get("debug.container.clock_offset_ms", buf) > 0) {
        long ms = strtol(buf, NULL, 10);
        if (ms > 0 && ms < 3600000L) g_clock_offset_ns = ms * 1000000LL;
    }
}

static long long clock_offset_ns(void) {
    pthread_once(&g_clock_once, clock_offset_load_once);
    return __atomic_load_n(&g_clock_offset_ns, __ATOMIC_ACQUIRE);
}

static int hook_clock_gettime(clockid_t id, struct timespec *tp) {
    int rc = real_clock_gettime != NULL ? real_clock_gettime(id, tp) : -1;
    if (rc == 0 && tp != NULL && __atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)
            && id == CLOCK_BOOTTIME) {
        long long off = clock_offset_ns();
        if (off > 0) {
            long long ns = (long long) tp->tv_sec * 1000000000LL + tp->tv_nsec + off;
            tp->tv_sec = (time_t) (ns / 1000000000LL);
            tp->tv_nsec = (long) (ns % 1000000000LL);
        }
    }
    return rc;
}


/* Java SystemProperties.get 走 find + read_callback；用一个稳定哨兵 pi 指向虚拟值。 */
static const char *(*real_system_property_find)(const char *);
static void (*real_system_property_read_callback)(const void *,
        void (*)(void *, const char *, const char *, uint32_t), void *);
static int (*real_system_property_read)(const void *, char *, char *);
static char g_fake_prop_info[64];

static int virtual_prop(const char *name) {
    return name != NULL
        && __atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)
        && strcmp(name, "ro.product.model") == 0;
}

static const void *hook_system_property_find(const char *name) {
    if (virtual_prop(name)) return (const void *) g_fake_prop_info;
    return real_system_property_find != NULL ? (const void *) real_system_property_find(name)
                                             : NULL;
}

static void hook_system_property_read_callback(const void *pi,
        void (*cb)(void *, const char *, const char *, uint32_t), void *cookie) {
    if (pi == (const void *) g_fake_prop_info && cb != NULL) {
        char model[CONTAINER_PROP_VALUE_MAX];
        snapshot_model(model);
        cb(cookie, "ro.product.model", model, 1u);
        return;
    }
    if (real_system_property_read_callback != NULL) {
        real_system_property_read_callback(pi, cb, cookie);
    }
}

static int hook_system_property_read(const void *pi, char *name, char *value) {
    if (pi == (const void *) g_fake_prop_info) {
        if (name != NULL) strcpy(name, "ro.product.model");
        char model[CONTAINER_PROP_VALUE_MAX];
        snapshot_model(model);
        size_t n = strlen(model);
        if (value != NULL) memcpy(value, model, n + 1);
        return (int) n;
    }
    return real_system_property_read != NULL ? real_system_property_read(pi, name, value) : 0;
}

static const HookEntry kHooks[] = {
        {"open",           (void *) hook_open},
        {"openat",         (void *) hook_openat},
        {"__openat",       (void *) hook_openat},
        {"access",         (void *) hook_access},
        {"faccessat",      (void *) hook_faccessat},
        {"stat",           (void *) hook_stat},
        {"lstat",          (void *) hook_lstat},
        {"fstatat",        (void *) hook_fstatat},
        {"statx",          (void *) hook_statx},
        {"fchmodat",       (void *) hook_fchmodat},
        {"renameat2",      (void *) hook_renameat2},
        {"opendir",        (void *) hook_opendir},
        {"chdir",          (void *) hook_chdir},
        {"__open_2",       (void *) hook_open_2},
        {"__openat_2",     (void *) hook_openat_2},
        {"__readlink_chk", (void *) hook_readlink_chk},
        {"__readlinkat_chk", (void *) hook_readlinkat_chk},
        {"getcwd",         (void *) hook_getcwd},
        {"__getcwd_chk",   (void *) hook_getcwd_chk},
        {"mkdir",          (void *) hook_mkdir},
        {"mkdirat",        (void *) hook_mkdirat},
        {"unlink",         (void *) hook_unlink},
        {"unlinkat",       (void *) hook_unlinkat},
        {"rename",         (void *) hook_rename},
        {"renameat",       (void *) hook_renameat},
        {"readlink",       (void *) hook_readlink},
        {"readlinkat",     (void *) hook_readlinkat},
        {"execve",         (void *) hook_execve},
        {"realpath",       (void *) hook_realpath},
        {"__realpath_chk", (void *) hook_realpath_chk},
        {"__system_property_get", (void *) hook_system_property_get},
        {"__system_property_find", (void *) hook_system_property_find},
        {"__system_property_read_callback", (void *) hook_system_property_read_callback},
        {"__system_property_read", (void *) hook_system_property_read},
        {"clock_gettime",  (void *) hook_clock_gettime},
        {"dl_iterate_phdr", (void *) hook_dl_iterate_phdr},
        {"dlopen",         (void *) hook_dlopen},
        {"android_dlopen_ext", (void *) hook_android_dlopen_ext},
        {"fopen",          (void *) hook_fopen},
        {"freopen",        (void *) hook_freopen},
        {"creat",          (void *) hook_creat},
        {"remove",         (void *) hook_remove},
        {"rmdir",          (void *) hook_rmdir},
        {"chmod",          (void *) hook_chmod},
        {"fchmod",         (void *) hook_fchmod},
        {"chown",          (void *) hook_chown},
        {"lchown",         (void *) hook_lchown},
        {"stat64",         (void *) hook_stat64},
        {"lstat64",        (void *) hook_lstat64},
        {"fstatat64",      (void *) hook_fstatat64},
        {"statfs",         (void *) hook_statfs},
        {"statvfs",        (void *) hook_statvfs},
        {"truncate",       (void *) hook_truncate},
        {"truncate64",     (void *) hook_truncate64},
        {"utime",          (void *) hook_utime},
        {"utimes",         (void *) hook_utimes},
        {"utimensat",      (void *) hook_utimensat},
        {"symlink",        (void *) hook_symlink},
        {"symlinkat",      (void *) hook_symlinkat},
        {"link",           (void *) hook_link},
        {"mkstemp",        (void *) hook_mkstemp},
        {"mkdtemp",        (void *) hook_mkdtemp},
        {"inotify_add_watch", (void *) hook_inotify_add_watch},
        {"scandir",        (void *) hook_scandir},
        {"mkfifo",         (void *) hook_mkfifo},
        {"mknod",          (void *) hook_mknod},
        /* nftw: requires callback path/FTW.base translation, including FTW_CHDIR.
         * execl: keep libc's variadic ABI and argument limits unchanged. */
};

/*
 * bionic 在重定位后可能把 DT_* 指针改成绝对地址；glibc 风格则仍是相对偏移。
 * 这里按“落在模块范围内即为绝对地址”自适应，避免二次加 base 后遍历垃圾 Rela。
 */
static int uaddr_add(uintptr_t a, uintptr_t b, uintptr_t *out) {
    return __builtin_add_overflow(a, b, out);
}

/* 1=已解析；0=标签值本身为 0；-1=非零但越界/非法。坏指针绝不能被当成缺项。 */
static int resolve_dyn_ptr_checked(uintptr_t base, uintptr_t end, uintptr_t value,
                                   uintptr_t *out) {
    *out = 0;
    if (value == 0) {
        return 0;
    }
    if (value >= base && value < end) {
        *out = value;
        return 1;
    }
    uintptr_t candidate = 0;
    if (uaddr_add(base, value, &candidate) != 0) {
        return -1;
    }
    if (candidate >= base && candidate < end) {
        *out = candidate;
        return 1;
    }
    return -1;
}

/* 默认只 hook 应用/客体自带的 .so；系统库（libEGL/libhwui 等）默认跳过，
   避免与渲染/图形栈互相干扰。debug.container.hooksystem=1 可放开。 */
static int is_openjdk_module(const char *name) {
    const char *basename = strrchr(name, '/');
    return strcmp(basename == NULL ? name : basename + 1, "libopenjdk.so") == 0;
}

static int should_patch_module(const char *name) {
    if (strstr(name, "/data/app/") || strstr(name, "/data/user/")
            || strstr(name, "/data/data/") || strstr(name, "!/lib/")) {
        return 1;
    }
    /* 系统 libsqlite 是数据库路径的下游调用方，默认纳入（图形栈仍排除）。 */
    if (strstr(name, "libsqlite.so")) {
        return 1;
    }
    /* System.loadLibrary 走 libnativeloader 的 android_dlopen_ext；
       只有 patch 它，新加载的客体 .so 才会被补 patch。 */
    if (strstr(name, "libnativeloader.so")) {
        return 1;
    }
    // File.mkdir/isDirectory/list use UnixFileSystem JNI, not Libcore.os.
    if (is_openjdk_module(name)) {
        return 1;
    }
    static int include_system = -1;
    if (include_system < 0) {
        char v[CONTAINER_PROP_VALUE_MAX];
        include_system = (__system_property_get("debug.container.hooksystem", v) > 0
                          && v[0] == '1') ? 1 : 0;
    }
    return include_system;
}

static int module_is_required(const char *name) {
    return strstr(name, "libnativeloader.so") != NULL
            || strstr(name, "libhooktest.so") != NULL
            || strstr(name, "/guests/") != NULL;
}

/*
 * 统一的模块筛选：phdr_cb 与 patch_module 必须使用同一个判定，
 * 避免“回调里认为未选中、装载时又打槽”或反之。
 */
static int module_selected(const char *name) {
    if (name == NULL || name[0] == '\0') {
        return 0;
    }
    if (module_is_required(name)) {
        return 1;
    }
    if (strstr(name, "libc.so") || strstr(name, "libdl.so")
            || strstr(name, "linker") || strstr(name, "libcontainer_native")) {
        return 0;
    }
    return should_patch_module(name);
}

/*
 * 所有进入 patch_module 的模块都已被模块过滤选中（未选中者在此之前就返回 0），
 * 因此坏动态段/坏符号表/坏字符串表/坏重定位表一律 fail-closed：置 g_patch_failed
 * 并返回 -1，由 phdr_cb 中止扫描并触发完整回滚，绝不返回 0 静默跳过。
 */
static int table_error(const char *name, const char *why) {
    DLOGW("io_hook table error %s: %s", name, why);
    __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
    return -1;
}

static int hard_table_error(const char *name, const char *why) {
    DLOGW("io_hook hard table error %s: %s", name, why);
    __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
    return -1;
}

static int in_load_segment(uintptr_t base, const ElfW(Phdr) *phdr, int phnum,
                           uintptr_t addr, size_t len) {
    for (int i = 0; i < phnum; i++) {
        const ElfW(Phdr) *ph = &phdr[i];
        if (ph->p_type != PT_LOAD || !(ph->p_flags & PF_R)) {
            continue;
        }
        if (ph->p_filesz > ph->p_memsz) {
            continue;
        }
        uintptr_t start = 0;
        uintptr_t stop = 0;
        if (uaddr_add(base, (uintptr_t) ph->p_vaddr, &start) != 0
                || uaddr_add(start, (uintptr_t) ph->p_filesz, &stop) != 0) {
            continue;
        }
        if (addr >= start && addr <= stop && len <= stop - addr) {
            return 1;
        }
    }
    return 0;
}

/*
 * 完整内存区间 [addr, addr + len) 必须落在某个带 PF_R 的 PT_LOAD 内存范围内。
 * 用 p_memsz 作为段边界，start+memsz 溢出即视为段非法并继续找下一段。
 */
static int range_in_readable_load(uintptr_t base, const ElfW(Phdr) *phdr, int phnum,
                                  uintptr_t addr, size_t len) {
    for (int i = 0; i < phnum; i++) {
        const ElfW(Phdr) *ph = &phdr[i];
        if (ph->p_type != PT_LOAD || !(ph->p_flags & PF_R)) {
            continue;
        }
        if (ph->p_filesz > ph->p_memsz) {
            continue;
        }
        uintptr_t start = 0;
        uintptr_t stop = 0;
        if (uaddr_add(base, (uintptr_t) ph->p_vaddr, &start) != 0
                || uaddr_add(start, (uintptr_t) ph->p_memsz, &stop) != 0) {
            continue;
        }
        if (addr >= start && addr < stop && len <= stop - addr) {
            return 1;
        }
    }
    return 0;
}

static int in_same_read_segment(uintptr_t base, const ElfW(Phdr) *phdr, int phnum,
                                uintptr_t addr1, size_t len1,
                                uintptr_t addr2, size_t len2) {
    for (int i = 0; i < phnum; i++) {
        const ElfW(Phdr) *ph = &phdr[i];
        if (ph->p_type != PT_LOAD || !(ph->p_flags & PF_R)
                || ph->p_filesz > ph->p_memsz) {
            continue;
        }
        uintptr_t start = 0;
        uintptr_t stop = 0;
        if (uaddr_add(base, (uintptr_t) ph->p_vaddr, &start) != 0
                || uaddr_add(start, (uintptr_t) ph->p_filesz, &stop) != 0) {
            continue;
        }
        if (addr1 >= start && addr1 <= stop && len1 <= stop - addr1
                && addr2 >= start && addr2 <= stop && len2 <= stop - addr2) {
            return 1;
        }
    }
    return 0;
}

static uintptr_t segment_stop_for(uintptr_t base, const ElfW(Phdr) *phdr, int phnum,
                                  uintptr_t addr) {
    for (int i = 0; i < phnum; i++) {
        const ElfW(Phdr) *ph = &phdr[i];
        if (ph->p_type != PT_LOAD || !(ph->p_flags & PF_R)
                || ph->p_filesz > ph->p_memsz) {
            continue;
        }
        uintptr_t start = 0;
        uintptr_t stop = 0;
        if (uaddr_add(base, (uintptr_t) ph->p_vaddr, &start) != 0
                || uaddr_add(start, (uintptr_t) ph->p_filesz, &stop) != 0) {
            continue;
        }
        if (addr >= start && addr < stop) {
            return stop;
        }
    }
    return 0;
}

/* GOT 槽位必须落在某个非可执行 PT_LOAD 内，避免 r_offset 异常时写坏代码/只读数据。 */
static int is_writable_data_addr(uintptr_t base, const ElfW(Phdr) *phdr, int phnum,
                                 uintptr_t addr) {
    for (int i = 0; i < phnum; i++) {
        const ElfW(Phdr) *ph = &phdr[i];
        if (ph->p_type != PT_LOAD || (ph->p_flags & PF_X)
                || !(ph->p_flags & PF_W)) {
            continue;
        }
        uintptr_t start = 0;
        uintptr_t end = 0;
        uintptr_t addr_end = 0;
        if (uaddr_add(base, (uintptr_t) ph->p_vaddr, &start) != 0
                || uaddr_add(start, (uintptr_t) ph->p_memsz, &end) != 0
                || uaddr_add(addr, sizeof(void *), &addr_end) != 0) {
            continue;
        }
        if (addr >= start && addr_end <= end) {
            return 1;
        }
    }
    return 0;
}

typedef struct {
    void **slot;
    const char *sym;
    void *fn;
} HookCand;

typedef struct {
    uintptr_t base;
    uintptr_t end;
    const ElfW(Phdr) *phdr;
    int phnum;
    uintptr_t symtab_addr;
    const char *strtab;
    size_t strsz;
    size_t max_syms;
    HookCand *cands;
    int *nc;
    int *invalid;
    int openjdk;
} RelocCtx;

static int consider_reloc(RelocCtx *c, uintptr_t r_offset, unsigned type,
                          unsigned sym_index) {
    if (*c->invalid) {
        return -1;
    }
    // 所有重定位都必须先校验符号索引与字符串 NUL，非 hook 目标也不例外。
    const char *sym_name = NULL;
    if (sym_index != 0) {
        if ((size_t) sym_index >= c->max_syms) {
            *c->invalid = 1;
            return -1;
        }
        uintptr_t sym_off = 0;
        uintptr_t sym_addr = 0;
        if (__builtin_mul_overflow((uintptr_t) sym_index,
                                   (uintptr_t) sizeof(ElfW(Sym)), &sym_off) != 0
                || uaddr_add(c->symtab_addr, sym_off, &sym_addr) != 0
                || !in_load_segment(c->base, c->phdr, c->phnum, sym_addr,
                                    sizeof(ElfW(Sym)))) {
            *c->invalid = 1;
            return -1;
        }
        const ElfW(Sym) *sym = (const ElfW(Sym) *) sym_addr;
        uint32_t name_off = sym->st_name;
        if (name_off >= c->strsz) {
            *c->invalid = 1;
            return -1;
        }
        uintptr_t name_addr = 0;
        if (uaddr_add((uintptr_t) c->strtab, (uintptr_t) name_off, &name_addr) != 0
                || !in_load_segment(c->base, c->phdr, c->phnum, name_addr, 1)
                || memchr((const char *) name_addr, '\0',
                          c->strsz - name_off) == NULL) {
            *c->invalid = 1;
            return -1;
        }
        sym_name = (const char *) name_addr;
    }
    if (type != R_AARCH64_JUMP_SLOT && type != R_AARCH64_GLOB_DAT
            && type != R_AARCH64_ABS64) {
        return 0;
    }
    if (sym_index == 0) {
        return 0;
    }
    // Keep Java canonicalization in the visible namespace. StorageManager uses canonical
    // paths for volume lookup and fixupAppDir; mapping them back to a data dir is incorrect.
    if (c->openjdk && (strcmp(sym_name, "realpath") == 0 || strcmp(sym_name, "__realpath_chk") == 0
            || strcmp(sym_name, "dlopen") == 0 || strcmp(sym_name, "android_dlopen_ext") == 0
            || strcmp(sym_name, "execve") == 0)) {
        return 0;
    }
    for (size_t k = 0; k < sizeof(kHooks) / sizeof(kHooks[0]); k++) {
        if (strcmp(sym_name, kHooks[k].name) == 0) {
            if (((kHooks[k].fn == (void *) hook_system_property_find
                        && real_system_property_find == NULL)
                    || (kHooks[k].fn == (void *) hook_system_property_read_callback
                        && real_system_property_read_callback == NULL)
                    || (kHooks[k].fn == (void *) hook_system_property_read
                        && real_system_property_read == NULL))
                    || ((kHooks[k].fn == (void *) hook_system_property_get
                        && real_system_property_get == NULL)
                    || (kHooks[k].fn == (void *) hook_clock_gettime
                        && real_clock_gettime == NULL))) {
                /* 真实符号缺失时宁可不装，避免关闭态/未命中返回 0 破坏透传。 */
                return 0;
            }
            if ((r_offset & 7u) != 0) {
                *c->invalid = 1;
                return -1;
            }
            uintptr_t slot_addr = 0;
            if (uaddr_add(c->base, r_offset, &slot_addr) != 0
                    || slot_addr < c->base || slot_addr >= c->end
                    || sizeof(void *) > c->end - slot_addr
                    || !is_writable_data_addr(c->base, c->phdr, c->phnum, slot_addr)) {
                *c->invalid = 1;
                return -1;
            }
            if (*c->nc >= 512) {
                *c->invalid = 1;
                return -1;
            }
            c->cands[*c->nc].slot = (void **) slot_addr;
            c->cands[*c->nc].sym = kHooks[k].name;
            c->cands[*c->nc].fn = kHooks[k].fn;
            (*c->nc)++;
            break;
        }
    }
    return 0;
}

/* SLEB128：最多 10 字节；第 10 字节只接受 0x00/0x7f，且不得继续。 */
static int read_sleb128(const unsigned char **pp, const unsigned char *end, int64_t *out) {
    const unsigned char *p = *pp;
    uint64_t result = 0;
    unsigned shift = 0;
    int bytes = 0;
    unsigned char b = 0;
    for (;;) {
        if (p >= end || bytes >= 10) {
            return -1;
        }
        b = *p++;
        bytes++;
        if (bytes == 10) {
            if (b != 0x00 && b != 0x7f) {
                return -1;
            }
            if ((b & 0x80) != 0) {
                return -1;
            }
        }
        if (shift < 64) {
            result |= ((uint64_t) (b & 0x7f)) << shift;
        }
        shift += 7;
        if ((b & 0x80) == 0) {
            break;
        }
        if (shift >= 64) {
            return -1;
        }
    }
    if (shift < 64 && (b & 0x40) != 0) {
        result |= (~(uint64_t) 0) << shift;
    }
    *out = (int64_t) result;
    *pp = p;
    return 0;
}

#define APS2_GROUPED_BY_INFO 1
#define APS2_GROUPED_BY_OFFSET_DELTA 2
#define APS2_GROUPED_BY_ADDEND 4
#define APS2_GROUP_HAS_ADDEND 8

static int android_rela_walk(RelocCtx *c, const char *name,
                             uintptr_t addr, size_t size) {
    if (size < 4 || addr == 0) {
        return hard_table_error(name, "APS2 short table");
    }
    uintptr_t end_addr = 0;
    if (uaddr_add(addr, size, &end_addr) != 0 || end_addr < addr) {
        return hard_table_error(name, "APS2 range overflow");
    }
    const unsigned char *p = (const unsigned char *) addr;
    const unsigned char *end = (const unsigned char *) end_addr;
    if (memcmp(p, "APS2", 4) != 0) {
        return hard_table_error(name, "APS2 magic");
    }
    p += 4;
    int64_t relocation_count = 0;
    int64_t relocation_offset = 0;
    if (read_sleb128(&p, end, &relocation_count) != 0
            || read_sleb128(&p, end, &relocation_offset) != 0
            || relocation_count < 0 || relocation_count > 1000000
            || relocation_offset < 0) {
        return hard_table_error(name, "APS2 header");
    }
    uintptr_t prev_offset = (uintptr_t) relocation_offset;
    int64_t prev_addend = 0;
    int64_t total_relocs = 0;
    while (p < end && total_relocs < relocation_count) {
        int64_t group_size = 0;
        int64_t group_flags = 0;
        if (read_sleb128(&p, end, &group_size) != 0
                || read_sleb128(&p, end, &group_flags) != 0) {
            return hard_table_error(name, "APS2 group header");
        }
        if (group_size <= 0 || group_size > 1000000
                || total_relocs + group_size > relocation_count
                || (group_flags & ~(int64_t) (APS2_GROUPED_BY_INFO
                        | APS2_GROUPED_BY_OFFSET_DELTA | APS2_GROUPED_BY_ADDEND
                        | APS2_GROUP_HAS_ADDEND)) != 0
                || ((group_flags & APS2_GROUPED_BY_ADDEND) != 0
                    && (group_flags & APS2_GROUP_HAS_ADDEND) == 0)) {
            return hard_table_error(name, "APS2 group range/flags");
        }
        int64_t group_info = 0;
        int64_t group_offset = 0;
        int64_t group_addend = 0;
        // Bionic APS2：grouped offset delta 在前，grouped info 在后。
        if ((group_flags & APS2_GROUPED_BY_OFFSET_DELTA) != 0
                && read_sleb128(&p, end, &group_offset) != 0) {
            return hard_table_error(name, "APS2 grouped offset");
        }
        if ((group_flags & APS2_GROUPED_BY_INFO) != 0
                && read_sleb128(&p, end, &group_info) != 0) {
            return hard_table_error(name, "APS2 grouped info");
        }
        const int has_addend = (group_flags & APS2_GROUP_HAS_ADDEND) != 0;
        const int grouped_addend = (group_flags & APS2_GROUPED_BY_ADDEND) != 0;
        if (grouped_addend && read_sleb128(&p, end, &group_addend) != 0) {
            return hard_table_error(name, "APS2 grouped addend");
        }
        if (!has_addend) {
            prev_addend = 0;
        } else if (grouped_addend
                && __builtin_add_overflow(prev_addend, group_addend,
                                          &prev_addend)) {
            return hard_table_error(name, "APS2 addend overflow");
        }
        for (int64_t i = 0; i < group_size; i++) {
            int64_t offset_delta = group_offset;
            int64_t info = group_info;
            int64_t addend_delta = 0;
            if ((group_flags & APS2_GROUPED_BY_OFFSET_DELTA) == 0
                    && read_sleb128(&p, end, &offset_delta) != 0) {
                return hard_table_error(name, "APS2 offset delta");
            }
            if ((group_flags & APS2_GROUPED_BY_INFO) == 0
                    && read_sleb128(&p, end, &info) != 0) {
                return hard_table_error(name, "APS2 info delta");
            }
            if (has_addend && !grouped_addend) {
                if (read_sleb128(&p, end, &addend_delta) != 0) {
                    return hard_table_error(name, "APS2 addend delta");
                }
                if (__builtin_add_overflow(prev_addend, addend_delta,
                                           &prev_addend)) {
                    return hard_table_error(name, "APS2 addend overflow");
                }
            }
            uintptr_t r_offset = 0;
            if (offset_delta < 0) {
                uint64_t d = (uint64_t) (-(offset_delta + 1)) + 1;
                if (d > prev_offset) {
                    return hard_table_error(name, "APS2 offset underflow");
                }
                r_offset = prev_offset - (uintptr_t) d;
            } else if (uaddr_add(prev_offset, (uintptr_t) offset_delta,
                                 &r_offset) != 0) {
                return hard_table_error(name, "APS2 offset overflow");
            }
            prev_offset = r_offset;
            uint64_t ri = (uint64_t) info;
            unsigned type = (unsigned) (ri & 0xffffffffu);
            unsigned sym = (unsigned) (ri >> 32);
            consider_reloc(c, r_offset, type, sym);
            if (*c->invalid) {
                return hard_table_error(name, "APS2 relocation");
            }
            total_relocs++;
        }
    }
    if (total_relocs != relocation_count) {
        return hard_table_error(name, "APS2 relocation count");
    }
    return 0;
}

static int patch_module(uintptr_t base, uintptr_t end, ElfW(Dyn) *dyn, uintptr_t dyn_end,
                        const char *name,
                        const ElfW(Phdr) *phdr, int phnum) {
    if (dyn == NULL || name == NULL) {
        return 0;
    }
    // 与 phdr_cb 使用同一筛选：未选中模块（含 libc/linker 自身）直接跳过。
    if (!module_selected(name)) {
        return 0;
    }

    uintptr_t symtab_addr = 0;
    uintptr_t strtab_addr = 0;
    uintptr_t jmprel_addr = 0;
    uintptr_t rela_addr = 0;
    uintptr_t hash_addr = 0;
    uintptr_t gnu_hash_addr = 0;
    uintptr_t android_rela_addr = 0;
    size_t pltrelsz = 0;
    size_t relasz = 0;
    size_t strsz = 0;
    size_t android_relasz = 0;
    size_t relaent = 0;
    size_t syment = 0;
    long pltrel = 0;
    /* 标签存在位：存在但指针非法时必须报坏表，不能归零后当缺项。 */
    int has_symtab = 0;
    int has_strtab = 0;
    int has_strsz = 0;
    int has_syment = 0;
    int has_hash = 0;
    int has_gnu_hash = 0;
    int has_jmprel = 0;
    int has_rela = 0;
    int has_android_rela = 0;
    int has_pltrelsz = 0;
    int has_relasz = 0;
    int has_android_relasz = 0;
    int has_relaent = 0;
    int has_pltrel = 0;

    if (dyn_end < (uintptr_t) dyn) {
        return table_error(name, "dynamic range");
    }
    uintptr_t dcount = (dyn_end - (uintptr_t) dyn) / sizeof(ElfW(Dyn));
    int saw_null = 0;
    for (uintptr_t di = 0; di < dcount; di++) {
        ElfW(Dyn) *d = &dyn[di];
        if (d->d_tag == DT_NULL) {
            saw_null = 1;
            break;
        }
        switch (d->d_tag) {
            case DT_SYMTAB:
                has_symtab = 1;
                if (resolve_dyn_ptr_checked(base, end, (uintptr_t) d->d_un.d_ptr,
                                            &symtab_addr) < 0) {
                    return hard_table_error(name, "bad DT_SYMTAB pointer");
                }
                break;
            case DT_STRTAB:
                has_strtab = 1;
                if (resolve_dyn_ptr_checked(base, end, (uintptr_t) d->d_un.d_ptr,
                                            &strtab_addr) < 0) {
                    return hard_table_error(name, "bad DT_STRTAB pointer");
                }
                break;
            case DT_HASH:
                has_hash = 1;
                if (resolve_dyn_ptr_checked(base, end, (uintptr_t) d->d_un.d_ptr,
                                            &hash_addr) < 0) {
                    return hard_table_error(name, "bad DT_HASH pointer");
                }
                break;
            case DT_GNU_HASH:
                has_gnu_hash = 1;
                if (resolve_dyn_ptr_checked(base, end, (uintptr_t) d->d_un.d_ptr,
                                            &gnu_hash_addr) < 0) {
                    return hard_table_error(name, "bad DT_GNU_HASH pointer");
                }
                break;
            case DT_JMPREL:
                has_jmprel = 1;
                if (resolve_dyn_ptr_checked(base, end, (uintptr_t) d->d_un.d_ptr,
                                            &jmprel_addr) < 0) {
                    return hard_table_error(name, "bad DT_JMPREL pointer");
                }
                break;
            case DT_PLTRELSZ:
                has_pltrelsz = 1;
                pltrelsz = (size_t) d->d_un.d_val;
                break;
            case DT_RELA:
                has_rela = 1;
                if (resolve_dyn_ptr_checked(base, end, (uintptr_t) d->d_un.d_ptr,
                                            &rela_addr) < 0) {
                    return hard_table_error(name, "bad DT_RELA pointer");
                }
                break;
            case DT_RELASZ:
                has_relasz = 1;
                relasz = (size_t) d->d_un.d_val;
                break;
            case DT_RELAENT:
                has_relaent = 1;
                relaent = (size_t) d->d_un.d_val;
                break;
            case DT_ANDROID_RELA:
                has_android_rela = 1;
                if (resolve_dyn_ptr_checked(base, end, (uintptr_t) d->d_un.d_ptr,
                                            &android_rela_addr) < 0) {
                    return hard_table_error(name, "bad DT_ANDROID_RELA pointer");
                }
                break;
            case DT_ANDROID_RELASZ:
                has_android_relasz = 1;
                android_relasz = (size_t) d->d_un.d_val;
                break;
            case DT_STRSZ:
                has_strsz = 1;
                strsz = (size_t) d->d_un.d_val;
                break;
            case DT_SYMENT:
                has_syment = 1;
                syment = (size_t) d->d_un.d_val;
                break;
            case DT_PLTREL:
                has_pltrel = 1;
                pltrel = (long) d->d_un.d_val;
                if (pltrel == DT_REL) {
                    return hard_table_error(name, "unsupported DT_PLTREL REL");
                }
                break;
            case DT_REL:
            case DT_RELSZ:
            case DT_RELENT:
            case DT_ANDROID_REL:
            case DT_ANDROID_RELSZ:
                return hard_table_error(name, "unsupported DT_REL format");
            default:
                break;
        }
    }
    if (!saw_null) {
        return table_error(name, "DT_NULL not found");
    }
    /* 标签存在但值为 0 也是坏表；只有标签本身缺席才允许 addr==0。 */
    if (has_symtab && symtab_addr == 0) {
        return hard_table_error(name, "DT_SYMTAB present but null");
    }
    if (has_strtab && strtab_addr == 0) {
        return hard_table_error(name, "DT_STRTAB present but null");
    }
    if (has_hash && hash_addr == 0) {
        return hard_table_error(name, "DT_HASH present but null");
    }
    if (has_gnu_hash && gnu_hash_addr == 0) {
        return hard_table_error(name, "DT_GNU_HASH present but null");
    }
    if (has_jmprel && jmprel_addr == 0) {
        return hard_table_error(name, "DT_JMPREL present but null");
    }
    if (has_rela && rela_addr == 0) {
        return hard_table_error(name, "DT_RELA present but null");
    }
    if (has_android_rela && android_rela_addr == 0) {
        return hard_table_error(name, "DT_ANDROID_RELA present but null");
    }
    /* 成对标签：地址标签与尺寸/格式标签必须同时存在且合法。 */
    if (has_strtab != has_strsz) {
        return hard_table_error(name, "DT_STRTAB/DT_STRSZ not paired");
    }
    /* DT_SYMENT 必须与 DT_SYMTAB 成对出现，且值等于真实 ElfW(Sym) 宽度。 */
    if (has_symtab != has_syment) {
        return hard_table_error(name, "DT_SYMTAB/DT_SYMENT not paired");
    }
    if (has_syment && syment != sizeof(ElfW(Sym))) {
        return hard_table_error(name, "DT_SYMENT invalid");
    }
    if (has_relaent && relaent != sizeof(ElfW(Rela))) {
        return hard_table_error(name, "DT_RELAENT invalid");
    }
    if (has_rela) {
        if (!has_relasz || !has_relaent) {
            return hard_table_error(name, "DT_RELA missing RELASZ/RELAENT");
        }
    } else if (has_relasz) {
        return hard_table_error(name, "DT_RELASZ without DT_RELA");
    }
    if (has_relaent && !has_rela && !has_jmprel && !has_android_rela) {
        return hard_table_error(name, "DT_RELAENT without RELA-family table");
    }
    if (has_jmprel) {
        if (!has_pltrelsz || !has_pltrel || pltrel != DT_RELA) {
            return hard_table_error(name, "DT_JMPREL missing/invalid PLTRELSZ/PLTREL");
        }
    } else if (has_pltrelsz || has_pltrel) {
        return hard_table_error(name, "DT_PLTRELSZ/PLTREL without DT_JMPREL");
    }
    if (has_android_rela) {
        if (!has_android_relasz) {
            return hard_table_error(name, "DT_ANDROID_RELA missing ANDROID_RELASZ");
        }
    } else if (has_android_relasz) {
        return hard_table_error(name, "DT_ANDROID_RELASZ without DT_ANDROID_RELA");
    }
    if (!has_rela && !has_jmprel && !has_android_rela) {
        /* Pure AOT/data objects can have no symbol-based relocations to patch.
         * Still reject dynamic pointers that fall in holes between readable segments. */
        if ((has_symtab && !in_load_segment(base, phdr, phnum, symtab_addr, sizeof(ElfW(Sym))))
                || (has_strtab && (strsz == 0
                        || !in_load_segment(base, phdr, phnum, strtab_addr, strsz)))
                || (has_hash && !in_load_segment(base, phdr, phnum, hash_addr, 8))
                || (has_gnu_hash && !in_load_segment(base, phdr, phnum, gnu_hash_addr, 16))) {
            return hard_table_error(name, "dynamic symbols outside PT_LOAD");
        }
        return 0;
    }
    /* 指针非零但不在任何可读 PT_LOAD 内（含零长空表）也是非法。 */
    if (has_jmprel && jmprel_addr != 0
            && !in_load_segment(base, phdr, phnum, jmprel_addr, 0)) {
        return hard_table_error(name, "DT_JMPREL pointer outside PT_LOAD");
    }
    if (has_rela && rela_addr != 0
            && !in_load_segment(base, phdr, phnum, rela_addr, 0)) {
        return hard_table_error(name, "DT_RELA pointer outside PT_LOAD");
    }
    if (has_android_rela && android_rela_addr != 0
            && !in_load_segment(base, phdr, phnum, android_rela_addr, 0)) {
        return hard_table_error(name, "DT_ANDROID_RELA pointer outside PT_LOAD");
    }
    if (symtab_addr == 0 || strtab_addr == 0) {
        return table_error(name, "missing dynamic tables");
    }
    if ((symtab_addr & 7u) != 0) {
        return table_error(name, "SYMTAB misaligned");
    }
    if (strsz == 0 || strtab_addr >= end || strsz > end - strtab_addr
            || !in_load_segment(base, phdr, phnum, strtab_addr, strsz)) {
        return table_error(name, "STRTAB out of range");
    }
    if (!in_load_segment(base, phdr, phnum, symtab_addr, sizeof(ElfW(Sym)))) {
        return table_error(name, "SYMTAB out of range");
    }
    // 标签缺席时 addr/size 均为 0；标签存在但 addr==0 已在上方判坏。
    // 地址非零且 size==0 是合法空表（跳过）；地址为 0 但 size!=0 也是坏表。
    if (pltrelsz != 0) {
        if (jmprel_addr == 0
                || (jmprel_addr & 7u) != 0
                || pltrelsz % sizeof(ElfW(Rela)) != 0
                || !in_load_segment(base, phdr, phnum, jmprel_addr, pltrelsz)) {
            return table_error(name, "JMPREL out of range/misaligned");
        }
        if (pltrel != DT_RELA) {
            return table_error(name, "unexpected PLTREL");
        }
    }
    if (relasz != 0) {
        if (rela_addr == 0 || (rela_addr & 7u) != 0
                || relasz % sizeof(ElfW(Rela)) != 0
                || !in_load_segment(base, phdr, phnum, rela_addr, relasz)) {
            return table_error(name, "RELA out of range/misaligned");
        }
    }
    if (android_relasz != 0) {
        if (android_rela_addr == 0 || (android_rela_addr & 3u) != 0
                || !in_load_segment(base, phdr, phnum, android_rela_addr,
                                    android_relasz)) {
            return table_error(name, "ANDROID_RELA out of range/misaligned");
        }
    }

    size_t max_syms = 0;
    if (hash_addr != 0) {
        if ((hash_addr & 3u) != 0
                || !in_load_segment(base, phdr, phnum, hash_addr, 8)) {
            return hard_table_error(name, "DT_HASH header");
        }
        const uint32_t *hh = (const uint32_t *) hash_addr;
        uint32_t nb = hh[0];
        uint32_t nchain = hh[1];
        if (nb == 0 || nchain == 0 || nchain > 1000000) {
            return hard_table_error(name, "DT_HASH counts");
        }
        uintptr_t buckets_bytes = 0;
        uintptr_t chains_bytes = 0;
        uintptr_t total = 0;
        if (__builtin_mul_overflow((uintptr_t) nb, (uintptr_t) 4, &buckets_bytes) != 0
                || __builtin_mul_overflow((uintptr_t) nchain, (uintptr_t) 4,
                                          &chains_bytes) != 0
                || uaddr_add(8, buckets_bytes, &total) != 0
                || uaddr_add(total, chains_bytes, &total) != 0
                || !in_load_segment(base, phdr, phnum, hash_addr, total)) {
            return hard_table_error(name, "DT_HASH full table");
        }
        uintptr_t buckets_addr = 0;
        uintptr_t chain_addr = 0;
        if (uaddr_add(hash_addr, 8, &buckets_addr) != 0
                || uaddr_add(buckets_addr, buckets_bytes, &chain_addr) != 0) {
            return hard_table_error(name, "DT_HASH address overflow");
        }
        const uint32_t *buckets = (const uint32_t *) buckets_addr;
        const uint32_t *chain = (const uint32_t *) chain_addr;
        for (uint32_t i = 0; i < nb; i++) {
            if (buckets[i] >= nchain) {
                return hard_table_error(name, "DT_HASH bucket");
            }
        }
        for (uint32_t i = 0; i < nchain; i++) {
            if (chain[i] >= nchain) {
                return hard_table_error(name, "DT_HASH chain");
            }
        }
        uintptr_t sym_bytes = 0;
        if (__builtin_mul_overflow((uintptr_t) nchain, (uintptr_t) sizeof(ElfW(Sym)),
                                   &sym_bytes) != 0
                || !in_same_read_segment(base, phdr, phnum, hash_addr, total,
                                         symtab_addr, sym_bytes)) {
            return hard_table_error(name, "DT_HASH dynsym range");
        }
        max_syms = nchain;
    }
    if (gnu_hash_addr != 0) {
        if ((gnu_hash_addr & 7u) != 0
                || !in_load_segment(base, phdr, phnum, gnu_hash_addr, 16)) {
            return hard_table_error(name, "GNU_HASH header");
        }
        const uint32_t *h = (const uint32_t *) gnu_hash_addr;
        uint32_t nb = h[0];
        uint32_t symoff = h[1];
        uint32_t bloom = h[2];
        if (nb == 0 || nb > 1000000 || symoff == 0 || bloom == 0
                || bloom > 100000 || (bloom & (bloom - 1)) != 0) {
            return hard_table_error(name, "GNU_HASH counts");
        }
        /*
         * GNU_HASH 本身不记录 dynsym 总数。优先用 DT_HASH 的 nchain；
         * 只有 GNU_HASH 时，必须用 dynsym 到 strtab 的可信布局界限，
         * 绝不退化到“用段尾估算符号数”。
         */
        uint64_t sym_capacity = 0;
        if (max_syms != 0) {
            sym_capacity = (uint64_t) max_syms;
        } else if (strtab_addr > symtab_addr
                && in_same_read_segment(base, phdr, phnum, symtab_addr, 1,
                                        strtab_addr, 1)) {
            sym_capacity = (uint64_t) ((strtab_addr - symtab_addr)
                                       / sizeof(ElfW(Sym)));
        }
        if (sym_capacity == 0 || sym_capacity > 1000000
                || (uint64_t) symoff > sym_capacity) {
            return hard_table_error(name, "GNU_HASH dynsym upper bound");
        }
        uintptr_t bloom_bytes = 0;
        uintptr_t buckets_bytes = 0;
        uintptr_t buckets_addr = 0;
        uintptr_t chains_addr = 0;
        if (__builtin_mul_overflow((uintptr_t) bloom, (uintptr_t) 8, &bloom_bytes) != 0
                || __builtin_mul_overflow((uintptr_t) nb, (uintptr_t) 4,
                                          &buckets_bytes) != 0
                || uaddr_add(gnu_hash_addr, 16, &buckets_addr) != 0
                || uaddr_add(buckets_addr, bloom_bytes, &buckets_addr) != 0
                || uaddr_add(buckets_addr, buckets_bytes, &chains_addr) != 0
                || (buckets_addr & 7u) != 0
                || (chains_addr & 3u) != 0
                || !in_same_read_segment(base, phdr, phnum, gnu_hash_addr, 16,
                                         buckets_addr, buckets_bytes)) {
            return hard_table_error(name, "GNU_HASH table range");
        }
        int any_bucket = 0;
        for (uint32_t i = 0; i < nb; i++) {
            if (((const uint32_t *) buckets_addr)[i] != 0) {
                any_bucket = 1;
                break;
            }
        }
        size_t gnu_syms = symoff;
        if (!any_bucket) {
            /* LLD 合法空链：全部 bucket 为 0，nsyms 就是 symoff。 */
            uintptr_t sym_bytes = 0;
            if (symoff == 0
                    || __builtin_mul_overflow((uintptr_t) symoff,
                                              (uintptr_t) sizeof(ElfW(Sym)),
                                              &sym_bytes) != 0
                    || !in_load_segment(base, phdr, phnum, symtab_addr, sym_bytes)) {
                return hard_table_error(name, "GNU_HASH empty dynsym range");
            }
            gnu_syms = symoff;
        } else {
            uintptr_t chain_stop = 0;
            if (strtab_addr > chains_addr
                    && in_same_read_segment(base, phdr, phnum, chains_addr, 1,
                                            strtab_addr, 1)) {
                chain_stop = strtab_addr;
            } else {
                chain_stop = segment_stop_for(base, phdr, phnum, chains_addr);
            }
            uint64_t chain_entries = chain_stop > chains_addr
                    ? (uint64_t) ((chain_stop - chains_addr) / 4) : 0;
            if (chain_entries == 0
                    || !in_same_read_segment(base, phdr, phnum, gnu_hash_addr,
                                             16, chains_addr, 4)) {
                return hard_table_error(name, "GNU_HASH chain table bound");
            }
            for (uint32_t i = 0; i < nb; i++) {
                uint32_t b = ((const uint32_t *) buckets_addr)[i];
                if (b == 0) {
                    continue;
                }
                if (b < symoff) {
                    return hard_table_error(name, "GNU_HASH bucket");
                }
                if ((uint64_t) b >= sym_capacity) {
                    return hard_table_error(name, "GNU_HASH bucket beyond symtab");
                }
                uint64_t start_idx = (uint64_t) (b - symoff);
                if (start_idx >= chain_entries) {
                    return hard_table_error(name, "GNU_HASH chain beyond table");
                }
                uint64_t chain_left = sym_capacity - (uint64_t) b;
                uint64_t table_left = chain_entries - start_idx;
                uint64_t bucket_left = chain_left < table_left ? chain_left : table_left;
                if (bucket_left == 0) {
                    return hard_table_error(name, "GNU_HASH chain upper bound");
                }
                uint32_t terminated = 0;
                for (uint64_t k = 0; k < bucket_left; k++) {
                    uint64_t idx = start_idx + k;
                    uintptr_t off = 0;
                    uintptr_t caddr = 0;
                    if (idx > (UINTPTR_MAX / 4)
                            || __builtin_mul_overflow((uintptr_t) idx,
                                                      (uintptr_t) 4, &off) != 0
                            || uaddr_add(chains_addr, off, &caddr) != 0
                            || !in_same_read_segment(base, phdr, phnum,
                                                     gnu_hash_addr, 16,
                                                     caddr, 4)) {
                        return hard_table_error(name, "GNU_HASH chain out of table");
                    }
                    uint32_t c = ((const uint32_t *) caddr)[0];
                    if ((c & 1u) != 0) {
                        uint64_t n = (uint64_t) b + k + 1;
                        if (n > gnu_syms) {
                            gnu_syms = (size_t) n;
                        }
                        terminated = 1;
                        break;
                    }
                }
                if (!terminated) {
                    return hard_table_error(name, "GNU_HASH chain unterminated");
                }
            }
            if ((uint64_t) gnu_syms > sym_capacity) {
                return hard_table_error(name, "GNU_HASH symbol count overflow");
            }
        }
        uintptr_t sym_bytes = 0;
        if (gnu_syms == 0
                || __builtin_mul_overflow((uintptr_t) gnu_syms,
                                          (uintptr_t) sizeof(ElfW(Sym)), &sym_bytes) != 0
                || !in_load_segment(base, phdr, phnum, symtab_addr, sym_bytes)) {
            return hard_table_error(name, "GNU_HASH dynsym range");
        }
        if (hash_addr == 0) {
            max_syms = gnu_syms;
        } else if (gnu_syms > max_syms) {
            max_syms = gnu_syms;
        }
    }
    if (hash_addr == 0 && gnu_hash_addr == 0) {
        return table_error(name, "no hash table");
    }
    if (max_syms == 0) {
        return table_error(name, "zero symbol count");
    }

    HookCand cands[512];
    int nc = 0;
    int invalid = 0;
    RelocCtx ctx;
    ctx.base = base;
    ctx.end = end;
    ctx.phdr = phdr;
    ctx.phnum = phnum;
    ctx.symtab_addr = symtab_addr;
    ctx.strtab = (const char *) strtab_addr;
    ctx.strsz = strsz;
    ctx.max_syms = max_syms;
    ctx.cands = cands;
    ctx.nc = &nc;
    ctx.invalid = &invalid;
    ctx.openjdk = is_openjdk_module(name);

    if (jmprel_addr != 0 && pltrelsz != 0) {
        size_t count = pltrelsz / sizeof(ElfW(Rela));
        const ElfW(Rela) *jmprel = (const ElfW(Rela) *) jmprel_addr;
        for (size_t i = 0; i < count && !invalid; i++) {
            const ElfW(Rela) *r = &jmprel[i];
            consider_reloc(&ctx, (uintptr_t) r->r_offset,
                           (unsigned) ELF64_R_TYPE(r->r_info),
                           (unsigned) ELF64_R_SYM(r->r_info));
        }
    }
    if (rela_addr != 0 && relasz != 0 && !invalid) {
        size_t count = relasz / sizeof(ElfW(Rela));
        const ElfW(Rela) *rela = (const ElfW(Rela) *) rela_addr;
        for (size_t i = 0; i < count && !invalid; i++) {
            const ElfW(Rela) *r = &rela[i];
            consider_reloc(&ctx, (uintptr_t) r->r_offset,
                           (unsigned) ELF64_R_TYPE(r->r_info),
                           (unsigned) ELF64_R_SYM(r->r_info));
        }
    }
    if (android_rela_addr != 0 && android_relasz != 0 && !invalid) {
        if (android_rela_walk(&ctx, name, android_rela_addr, android_relasz) != 0) {
            return -1;
        }
    }
    if (invalid) {
        return hard_table_error(name, "invalid relocation table");
    }

    int patched = 0;
    for (int i = 0; i < nc; i++) {
        if (__atomic_load_n(cands[i].slot, __ATOMIC_ACQUIRE) == cands[i].fn) {
            continue;
        }
        if (patch_slot(cands[i].slot, cands[i].fn) == 0) {
            patched++;
        } else {
            __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
            return -1;
        }
    }
    if (patched > 0) {
        DLOGI("io_hook patched %d slots in %s", patched, name);
    }
    return patched;
}

static pthread_mutex_t g_patch_mu;
static pthread_once_t g_patch_once = PTHREAD_ONCE_INIT;
static void init_patch_mu(void) {
    pthread_mutexattr_t a;
    pthread_mutexattr_init(&a);
    pthread_mutexattr_settype(&a, PTHREAD_MUTEX_RECURSIVE);
    pthread_mutex_init(&g_patch_mu, &a);
    pthread_mutexattr_destroy(&a);
}
static void patch_lock(void) {
    pthread_once(&g_patch_once, init_patch_mu);
    pthread_mutex_lock(&g_patch_mu);
}
static void patch_unlock(void) {
    pthread_mutex_unlock(&g_patch_mu);
}

/*
 * 事务状态。关键锁序：只有在 dl_iterate_phdr 回调内、Bionic linker
 * 锁已经持有之后，才获取 g_patch_mu，因此始终是 linker -> patch。
 * Bionic 的 __loader_dl_iterate_phdr 在整个 do_dl_iterate_phdr 外层
 * 持有 g_dl_mutex，回调之间不会释放，所以 patch 锁可以安全跨回调持有。
 * 失败回滚也在同一回调内、linker 锁释放之前完成，绝不会碰已卸载槽位。
 */
static _Thread_local int tls_patch_held;
static _Thread_local int tls_txn_failed;
static _Thread_local int tls_txn_rollback_ok;

static void txn_lock_in_linker(void) {
    if (tls_patch_held) {
        return;
    }
    patch_lock();
    tls_patch_held = 1;
    tls_txn_failed = 0;
    tls_txn_rollback_ok = 1;
    g_patch_count = 0;
    __atomic_store_n(&g_patch_failed, 0, __ATOMIC_RELEASE);
}

static void txn_fail_in_linker(void) {
    if (!tls_patch_held || tls_txn_failed) {
        return;
    }
    tls_txn_failed = 1;
    /* 仍在 g_patch_mu + linker 锁内：立即撤下 enabled 并置失败。 */
    __atomic_store_n(&g_patch_failed, 1, __ATOMIC_RELEASE);
    __atomic_store_n(&g_enabled, 0, __ATOMIC_RELEASE);
    /* 仍持有 linker 锁：逆序回滚并在释放前复验页权限。 */
    int ok = rollback_patches();
    tls_txn_rollback_ok = ok;
    if (!ok) {
        // 页权限恢复失败：绝不能带着残留可写 GOT 解锁返回。
        _exit(1);
    }
}

/* 已选模块（含已选非必选）坏 ELF 的统一失败出口：持锁回滚并返回 1。 */
static int fail_selected_module(const char *name, const char *why) {
    DLOGW("io_hook selected module error %s: %s", name, why);
    txn_fail_in_linker();
    return 1;
}

static int phdr_cb(struct dl_phdr_info *info, size_t size, void *data) {
    (void) size;
    (void) data;
    txn_lock_in_linker();
    const char *name = info->dlpi_name;
    if (name == NULL || name[0] == '\0') {
        return 0;
    }
    // P0-10: 统一模块筛选最先执行；只有已选模块才进入程序头/动态段校验。
    // 已选非必选模块与必选模块同一口径，坏 ELF 绝不再返回 0 绕过回滚。
    if (!module_selected(name)) {
        return 0;
    }
    ElfW(Dyn) *dyn = NULL;
    uintptr_t dyn_end = 0;
    uintptr_t end = info->dlpi_addr;
    int bad = 0;
    int dyn_count = 0;
    for (int i = 0; i < info->dlpi_phnum; i++) {
        const ElfW(Phdr) *ph = &info->dlpi_phdr[i];
        if (ph->p_type == PT_DYNAMIC) {
            dyn_count++;
            if (dyn_count > 1) {
                // 重复 PT_DYNAMIC 是坏 ELF，绝不静默覆盖最后一个。
                bad = 1;
                break;
            }
            uintptr_t dyn_addr = 0;
            if (ph->p_filesz == 0
                    || ph->p_filesz > ph->p_memsz
                    || (ph->p_filesz % sizeof(ElfW(Dyn))) != 0
                    || uaddr_add(info->dlpi_addr, (uintptr_t) ph->p_vaddr,
                                 &dyn_addr) != 0
                    || uaddr_add(dyn_addr, (uintptr_t) ph->p_filesz,
                                 &dyn_end) != 0
                    || (dyn_addr & 7u) != 0
                    || !range_in_readable_load((uintptr_t) info->dlpi_addr,
                                               info->dlpi_phdr, info->dlpi_phnum,
                                               dyn_addr, (size_t) ph->p_memsz)) {
                bad = 1;
                break;
            }
            dyn = (ElfW(Dyn) *) dyn_addr;
        }
        if (ph->p_type == PT_LOAD && ph->p_filesz > ph->p_memsz) {
            bad = 1;
            break;
        }
        uintptr_t seg_start = 0;
        uintptr_t seg_end = 0;
        if (uaddr_add(info->dlpi_addr, (uintptr_t) ph->p_vaddr, &seg_start) != 0
                || uaddr_add(seg_start, (uintptr_t) ph->p_memsz, &seg_end) != 0) {
            bad = 1;
            break;
        }
        if (seg_end > end) {
            end = seg_end;
        }
    }
    if (bad) {
        return fail_selected_module(name, "bad PT_LOAD/PT_DYNAMIC");
    }
    if (dyn == NULL) {
        return fail_selected_module(name, "missing PT_DYNAMIC");
    }
    if (dyn_end <= (uintptr_t) dyn
            || !in_load_segment((uintptr_t) info->dlpi_addr, info->dlpi_phdr,
                                info->dlpi_phnum, (uintptr_t) dyn,
                                dyn_end - (uintptr_t) dyn)) {
        return fail_selected_module(name, "PT_DYNAMIC out of segment");
    }
    int rc = patch_module((uintptr_t) info->dlpi_addr, end, dyn, dyn_end,
                          name, info->dlpi_phdr, info->dlpi_phnum);
    if (rc < 0 || __atomic_load_n(&g_patch_failed, __ATOMIC_ACQUIRE) != 0) {
        txn_fail_in_linker();
        return 1;
    }
    return 0;
}

/*
 * 单一事务：扫描、失败逆序回滚与权限复验都在 linker 锁内的
 * phdr_cb 路径完成；这里只负责在 dl_iterate_phdr 返回后释放 patch 锁。
 * publish_enabled 仅在安装入口置 1，并在锁内发布 g_enabled。
 * 返回 0 成功；-1 已回滚失败；-2 回滚未证实（进程应终止）。
 */
static int patch_transaction_ex(int publish_enabled) {
    if (tls_iterating) {
        // 同线程重入（典型为 liblog 回调）绝不能清空外层回滚上下文。
        return -2;
    }
    tls_iterating = 1;
    tls_defer_count = 0;
    tls_patch_held = 0;
    tls_txn_failed = 0;
    tls_txn_rollback_ok = 1;
    dl_iterate_phdr(phdr_cb, NULL);
    int failed = __atomic_load_n(&g_patch_failed, __ATOMIC_ACQUIRE);
    int did_fail = tls_txn_failed;
    int rollback_ok = tls_txn_rollback_ok;
    int scanned = tls_patch_held;
    if (tls_patch_held) {
        if (!failed) {
            if (publish_enabled) {
                __atomic_store_n(&g_enabled, 1, __ATOMIC_RELEASE);
                DLOGI("io_hook install slots=%d capacity=%zu", g_patch_count,
                      sizeof(g_patches) / sizeof(g_patches[0]));
            }
            g_patch_count = 0;
        }
        patch_unlock();
        tls_patch_held = 0;
    }
    // 已退出 linker 回调且释放 g_patch_mu，才允许真正写 liblog。
    tls_iterating = 0;
    flush_defer_logs();
    if (!failed) {
        return scanned ? 0 : -2;
    }
    if (!did_fail || !rollback_ok) {
        return -2;
    }
    return -1;
}

/*
 * g_enabled 的唯一锁外写入点就在这里，因此统一收进 g_patch_mu：
 * 全文件不允许在事务锁之外改写 g_enabled。调用者若已在事务内（重入），
 * 该锁是可重入的，仍然安全。
 */
static void disable_enabled_locked(void) {
    patch_lock();
    __atomic_store_n(&g_enabled, 0, __ATOMIC_RELEASE);
    patch_unlock();
}

/* 所有加载入口共用：失败即撤下 g_enabled，并统一 -1/-2 处理。 */
static int patch_rescan_or_disable_ex(const char *where, int publish_enabled) {
    int prc = patch_transaction_ex(publish_enabled);
    if (prc == 0) {
        return 0;
    }
    /* 同线程重入（典型为 liblog 回调）：状态清理完成后静默退出，
       绝不在重入/锁临界区内再调 liblog（否则会再次进入 linker 迭代）。 */
    int reentered = tls_iterating;
    disable_enabled_locked();
    if (!reentered) {
        LOGE("io_hook %s rescan failed rc=%d", where, prc);
    }
    if (prc == -2) {
        _exit(1);
    }
    return -1;
}

static int patch_rescan_or_disable(const char *where) {
    return patch_rescan_or_disable_ex(where, 0);
}

/* 安装串行化：路径规则表/真实函数指针只初始化一次，成功后才发布。 */
static pthread_mutex_t g_install_mu = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_install_cv = PTHREAD_COND_INITIALIZER;
static int g_install_state; /* 0=idle, 1=initializing, 2=done */
/* 路径规则表与 real_* 的一次性发布标志：置 1 后永不回退，由 g_install_mu 保护。 */
static int g_base_published;

/* 探针事务一致快照：所有统计字段在同一个 g_patch_mu 临界区内读取。 */
typedef struct {
    int enabled;
    int failed;
    int ro_checked;
    int ro_ok;
    int patch_count;
} PatchStats;

static void patch_stats_read(PatchStats *s) {
    patch_lock();
    s->enabled = __atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE);
    s->failed = __atomic_load_n(&g_patch_failed, __ATOMIC_ACQUIRE);
    s->ro_checked = __atomic_load_n(&g_patch_ro_checked, __ATOMIC_ACQUIRE);
    s->ro_ok = __atomic_load_n(&g_patch_ro_ok, __ATOMIC_ACQUIRE);
    s->patch_count = g_patch_count;
    patch_unlock();
}

/* ------------------------------------------------------------------ libc hooks */

static int needs_mode(int flags) {
    return (flags & O_CREAT) != 0 || (flags & O_TMPFILE) == O_TMPFILE;
}

static int openat_impl(int dirfd, const char *path, int flags, mode_t mode) {
    if (__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) {
        int kind = proc_view_kind(path);
        if (kind != PROC_VIEW_NONE) {
            (void) dirfd;
            (void) mode;
            return proc_view_open(kind, path, flags);
        }
    }
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_openat, p != NULL ? AT_FDCWD : dirfd,
                         p != NULL ? p : path, flags, mode);
}

static int hook_open(const char *path, int flags, ...) {
    mode_t mode = 0;
    if (needs_mode(flags)) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, mode_t);
        va_end(ap);
    }
    return openat_impl(AT_FDCWD, path, flags, mode);
}

static int hook_openat(int dirfd, const char *path, int flags, ...) {
    mode_t mode = 0;
    if (needs_mode(flags)) {
        va_list ap;
        va_start(ap, flags);
        mode = va_arg(ap, mode_t);
        va_end(ap);
    }
    return openat_impl(dirfd, path, flags, mode);
}

static int hook_access(const char *path, int mode) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_faccessat, AT_FDCWD, p != NULL ? p : path, mode);
}

static int hook_faccessat(int dirfd, const char *path, int mode, int flags) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    if (flags != 0) {
        if (real_faccessat != NULL) {
            return real_faccessat(p != NULL ? AT_FDCWD : dirfd, p != NULL ? p : path,
                                  mode, flags);
        }
#ifdef SYS_faccessat2
        return (int) syscall(SYS_faccessat2, p != NULL ? AT_FDCWD : dirfd,
                             p != NULL ? p : path, mode, flags);
#endif
        errno = EINVAL;
        return -1;
    }
    return (int) syscall(SYS_faccessat, p != NULL ? AT_FDCWD : dirfd, p != NULL ? p : path,
                         mode);
}

static int hook_stat(const char *path, struct stat *st) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_newfstatat, AT_FDCWD, p != NULL ? p : path, st, 0);
}

static int hook_lstat(const char *path, struct stat *st) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_newfstatat, AT_FDCWD, p != NULL ? p : path, st, AT_SYMLINK_NOFOLLOW);
}

static int hook_fstatat(int dirfd, const char *path, struct stat *st, int flags) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_newfstatat, p != NULL ? AT_FDCWD : dirfd, p != NULL ? p : path,
                         st, flags);
}

static int hook_statx(int dirfd, const char *path, int flags, unsigned int mask, void *buf) {
    char tmp[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, tmp, sizeof(tmp));
    return (int) syscall(SYS_statx, p != NULL ? AT_FDCWD : dirfd, p != NULL ? p : path,
                         flags, mask, buf);
}

static int dcl_fd_path(int fd, char *out, size_t size) {
    char proc[64];
    snprintf(proc, sizeof(proc), "/proc/self/fd/%d", fd);
    ssize_t n = syscall(SYS_readlinkat, AT_FDCWD, proc, out, size - 1);
    if (n <= 0 || (size_t) n >= size - 1) return 0;
    out[n] = '\0';
    return 1;
}

static const char *dcl_guest_suffix(const char *path) {
    const char *roots[] = {g_host_root, g_host_root_alias, g_host_de_root};
    for (size_t i = 0; i < sizeof(roots) / sizeof(roots[0]); i++) {
        if (has_prefix(path, roots[i])) return path + strlen(roots[i]);
    }
    return NULL;
}

static int dcl_name(const char *path) {
    const char *ext = strrchr(path, '.');
    return ext != NULL && (strcmp(ext, ".jar") == 0 || strcmp(ext, ".dex") == 0
                           || strcmp(ext, ".apk") == 0);
}

static int dcl_directory(const char *path) {
    const char *suffix = dcl_guest_suffix(path);
    return suffix != NULL && (has_prefix(suffix, "/app_tbs") || has_prefix(suffix, "/app_tinker")
            || has_prefix(suffix, "/code_cache") || has_prefix(suffix, "/dex"));
}

static int dcl_fd_sealed(int fd) {
    struct stat st;
    char actual[CONTAINER_PATH_MAX];
    return fstat(fd, &st) == 0 && S_ISREG(st.st_mode) && (st.st_mode & 0777) == 0444
            && dcl_fd_path(fd, actual, sizeof(actual)) && dcl_directory(actual)
            && dcl_name(actual);
}

/* Resolve the effective target, not just the caller's spelling. In particular,
 * a chmod through a symlink must see the sealed file rather than the symlink. */
static int dcl_path_sealed(int dirfd, const char *path, int flags) {
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE) || path == NULL) return 0;
    int saved_errno = errno;
    int sealed = 0;
    if (path[0] == '\0') {
        if ((flags & AT_EMPTY_PATH) != 0) sealed = dcl_fd_sealed(dirfd);
    } else {
        int open_flags = O_PATH | O_CLOEXEC;
        if ((flags & AT_SYMLINK_NOFOLLOW) != 0) open_flags |= O_NOFOLLOW;
        int fd = openat(dirfd, path, open_flags);
        if (fd >= 0) {
            sealed = dcl_fd_sealed(fd);
            close(fd);
        }
    }
    errno = saved_errno;
    return sealed;
}

static int hook_fchmod(int fd, mode_t mode) {
    if ((mode & 07777) != 0444 && __atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) {
        int saved_errno = errno;
        if (dcl_fd_sealed(fd)) {
            errno = EACCES;
            return -1;
        }
        errno = saved_errno;
    }
    return fchmod(fd, mode);
}

static int hook_fchmodat(int dirfd, const char *path, mode_t mode, int flags) {
    char tmp[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, tmp, sizeof(tmp));
    if (p != NULL) {
        path = p;
        dirfd = AT_FDCWD;
    }
    if ((mode & 07777) != 0444 && (flags & ~(AT_SYMLINK_NOFOLLOW | AT_EMPTY_PATH)) == 0
            && dcl_path_sealed(dirfd, path, flags)) {
        errno = EACCES;
        return -1;
    }
    if (flags != 0) {
        if (real_fchmodat != NULL) return real_fchmodat(dirfd, path, mode, flags);
        errno = EINVAL;
        return -1;
    }
    return (int) syscall(SYS_fchmodat, dirfd, path, mode);
}

static int hook_chmod(const char *path, mode_t mode) {
    return hook_fchmodat(AT_FDCWD, path, mode, 0);
}

/* Resolve the parent only for classification. The caller passes the effective
 * dirfd/path after redirection, and rename uses those same operands. */
static int dcl_destination(int dirfd, const char *path) {
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE) || path == NULL || !dcl_name(path)) {
        return 0;
    }
    char parent[CONTAINER_PATH_MAX];
    const char *slash = strrchr(path, '/');
    size_t n = slash == NULL ? 0 : (size_t) (slash - path);
    if (n >= sizeof(parent)) return 0;
    if (n == 0) {
        strcpy(parent, slash == NULL ? "." : "/");
    } else {
        memcpy(parent, path, n);
        parent[n] = '\0';
    }
    int fd = (int) syscall(SYS_openat, dirfd, parent, O_PATH | O_DIRECTORY | O_CLOEXEC, 0);
    if (fd < 0) return 0;
    int match = dcl_fd_path(fd, parent, sizeof(parent)) && dcl_directory(parent);
    syscall(SYS_close, fd);
    return match;
}

static int dcl_pin_source(int dirfd, const char *path) {
    if (path == NULL) return -1;
    int fd = (int) syscall(SYS_openat, dirfd, path,
                           O_RDONLY | O_NOFOLLOW | O_NONBLOCK | O_CLOEXEC, 0);
    if (fd < 0) return -1;
    struct stat st;
    char actual[CONTAINER_PATH_MAX];
    if (syscall(SYS_fstat, fd, &st) == 0 && S_ISREG(st.st_mode) && st.st_nlink == 1
            && dcl_fd_path(fd, actual, sizeof(actual)) && dcl_guest_suffix(actual) != NULL) {
        return fd;
    }
    syscall(SYS_close, fd);
    return -1;
}

static void dcl_finish_rename(int fd, int rc, int dirfd, const char *path) {
    if (fd < 0) return;
    struct stat src, dst;
    char actual[CONTAINER_PATH_MAX];
    if (rc == 0 && syscall(SYS_fstat, fd, &src) == 0 && src.st_nlink == 1
            && syscall(SYS_newfstatat, dirfd, path, &dst, AT_SYMLINK_NOFOLLOW) == 0
            && src.st_dev == dst.st_dev && src.st_ino == dst.st_ino
            && dcl_fd_path(fd, actual, sizeof(actual)) && dcl_directory(actual)
            && dcl_name(actual) && (src.st_mode & 0777) != 0444) {
        syscall(SYS_fchmod, fd, 0444);
    }
    syscall(SYS_close, fd);
}

static int rename_with_dcl(long nr, int oldfd, const char *old_path, int newfd,
                           const char *new_path, unsigned int flags) {
    int entry_errno = errno;
    int src = dcl_destination(newfd, new_path) ? dcl_pin_source(oldfd, old_path) : -1;
    int exchanged = nr == SYS_renameat2 && (flags & RENAME_EXCHANGE)
            && dcl_destination(oldfd, old_path) ? dcl_pin_source(newfd, new_path) : -1;
    errno = entry_errno;
    int rc = (int) syscall(nr, oldfd, old_path, newfd, new_path, flags);
    int saved_errno = errno;
    dcl_finish_rename(src, rc, newfd, new_path);
    dcl_finish_rename(exchanged, rc, oldfd, old_path);
    errno = saved_errno;
    return rc;
}

static int hook_renameat2(int olddirfd, const char *old_path, int newdirfd,
                          const char *new_path, unsigned int flags) {
    char b1[CONTAINER_PATH_MAX];
    char b2[CONTAINER_PATH_MAX];
    const char *p1 = redirect_path(old_path, b1, sizeof(b1));
    const char *p2 = redirect_path(new_path, b2, sizeof(b2));
    return rename_with_dcl(SYS_renameat2, p1 != NULL ? AT_FDCWD : olddirfd,
                         p1 != NULL ? p1 : old_path,
                         p2 != NULL ? AT_FDCWD : newdirfd,
                         p2 != NULL ? p2 : new_path, flags);
}

static DIR *hook_opendir(const char *path) {
    char tmp[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, tmp, sizeof(tmp));
    if (real_opendir == NULL) {
        return NULL;
    }
    return real_opendir(p != NULL ? p : path);
}

static int hook_mkdir(const char *path, mode_t mode) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_mkdirat, AT_FDCWD, p != NULL ? p : path, mode);
}

static int hook_mkdirat(int dirfd, const char *path, mode_t mode) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_mkdirat, p != NULL ? AT_FDCWD : dirfd, p != NULL ? p : path, mode);
}

static int hook_unlink(const char *path) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_unlinkat, AT_FDCWD, p != NULL ? p : path, 0);
}

static int hook_unlinkat(int dirfd, const char *path, int flags) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return (int) syscall(SYS_unlinkat, p != NULL ? AT_FDCWD : dirfd, p != NULL ? p : path, flags);
}

static int hook_rename(const char *old_path, const char *new_path) {
    char b1[CONTAINER_PATH_MAX];
    char b2[CONTAINER_PATH_MAX];
    const char *p1 = redirect_path(old_path, b1, sizeof(b1));
    const char *p2 = redirect_path(new_path, b2, sizeof(b2));
    return rename_with_dcl(SYS_renameat, AT_FDCWD, p1 != NULL ? p1 : old_path,
                         AT_FDCWD, p2 != NULL ? p2 : new_path, 0);
}

static int hook_renameat(int olddirfd, const char *old_path, int newdirfd, const char *new_path) {
    char b1[CONTAINER_PATH_MAX];
    char b2[CONTAINER_PATH_MAX];
    const char *p1 = redirect_path(old_path, b1, sizeof(b1));
    const char *p2 = redirect_path(new_path, b2, sizeof(b2));
    return rename_with_dcl(SYS_renameat, p1 != NULL ? AT_FDCWD : olddirfd,
                         p1 != NULL ? p1 : old_path,
                         p2 != NULL ? AT_FDCWD : newdirfd,
                         p2 != NULL ? p2 : new_path, 0);
}

/* Forward through the unpatched libc/own DSO, not another module's GOT.
 * No symbol lookup or logging here, including while the linker is iterating.
 * Let libc keep its stream semantics (especially freopen(NULL, ...)) and let
 * the kernel enforce 0444 on new writable opens, just as it does for openat. */
static const char *path_or_original(const char *path, char buf[CONTAINER_PATH_MAX]) {
    const char *p = redirect_path(path, buf, CONTAINER_PATH_MAX);
    return p != NULL ? p : path;
}

static FILE *hook_fopen(const char *path, const char *mode) {
    char buf[CONTAINER_PATH_MAX];
    return fopen(path_or_original(path, buf), mode);
}

static FILE *hook_freopen(const char *path, const char *mode, FILE *stream) {
    char buf[CONTAINER_PATH_MAX];
    return freopen(path_or_original(path, buf), mode, stream);
}

static int hook_creat(const char *path, mode_t mode) {
    char buf[CONTAINER_PATH_MAX];
    return creat(path_or_original(path, buf), mode);
}

static int hook_remove(const char *path) {
    char buf[CONTAINER_PATH_MAX];
    return remove(path_or_original(path, buf));
}

static int hook_rmdir(const char *path) {
    char buf[CONTAINER_PATH_MAX];
    return rmdir(path_or_original(path, buf));
}

static int hook_chown(const char *path, uid_t owner, gid_t group) {
    char buf[CONTAINER_PATH_MAX];
    return chown(path_or_original(path, buf), owner, group);
}

static int hook_lchown(const char *path, uid_t owner, gid_t group) {
    char buf[CONTAINER_PATH_MAX];
    return lchown(path_or_original(path, buf), owner, group);
}

/* Bionic builds both structs from the same AArch64 layout. Use the exact
 * stat64 prototypes regardless, without casting between distinct C types. */
static int hook_stat64(const char *path, struct stat64 *st) {
    char buf[CONTAINER_PATH_MAX];
    return stat64(path_or_original(path, buf), st);
}

static int hook_lstat64(const char *path, struct stat64 *st) {
    char buf[CONTAINER_PATH_MAX];
    return lstat64(path_or_original(path, buf), st);
}

static int hook_fstatat64(int dirfd, const char *path, struct stat64 *st, int flags) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return fstatat64(p != NULL ? AT_FDCWD : dirfd, p != NULL ? p : path, st, flags);
}

static int hook_statfs(const char *path, struct statfs *st) {
    char buf[CONTAINER_PATH_MAX];
    return statfs(path_or_original(path, buf), st);
}

static int hook_statvfs(const char *path, struct statvfs *st) {
    char buf[CONTAINER_PATH_MAX];
    return statvfs(path_or_original(path, buf), st);
}

static int hook_truncate64(const char *path, off64_t length) {
    char buf[CONTAINER_PATH_MAX];
    path = path_or_original(path, buf);
    if (length >= 0 && dcl_path_sealed(AT_FDCWD, path, 0)) {
        errno = EACCES;
        return -1;
    }
    return truncate64(path, length);
}

static int hook_truncate(const char *path, off_t length) {
    return hook_truncate64(path, length);
}

static int hook_utime(const char *path, const struct utimbuf *times) {
    char buf[CONTAINER_PATH_MAX];
    return utime(path_or_original(path, buf), times);
}

static int hook_utimes(const char *path, const struct timeval times[2]) {
    char buf[CONTAINER_PATH_MAX];
    return utimes(path_or_original(path, buf), times);
}

static int hook_utimensat(int dirfd, const char *path, const struct timespec times[2], int flags) {
    char buf[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, buf, sizeof(buf));
    return utimensat(p != NULL ? AT_FDCWD : dirfd, p != NULL ? p : path, times, flags);
}

static int map_link_operand(const char **path, char buf[CONTAINER_PATH_MAX]) {
    int rc = map_guest_path(*path, buf, CONTAINER_PATH_MAX, NULL);
    if (rc < 0) errno = ENAMETOOLONG;
    if (rc > 0) *path = buf;
    return rc;
}

static int hook_symlinkat(const char *target, int dirfd, const char *linkpath) {
    char target_buf[CONTAINER_PATH_MAX], link_buf[CONTAINER_PATH_MAX];
    /* target is link text. Map only absolute guest prefixes, never relative
     * text, unrelated absolute paths, or the synthetic /proc cmdline mapping. */
    if (map_link_operand(&target, target_buf) < 0) return -1;
    int mapped = map_link_operand(&linkpath, link_buf);
    if (mapped < 0) return -1;
    return symlinkat(target, mapped ? AT_FDCWD : dirfd, linkpath);
}

static int hook_symlink(const char *target, const char *linkpath) {
    return hook_symlinkat(target, AT_FDCWD, linkpath);
}

static int hook_link(const char *old_path, const char *new_path) {
    char old_buf[CONTAINER_PATH_MAX], new_buf[CONTAINER_PATH_MAX];
    if (map_link_operand(&old_path, old_buf) < 0
            || map_link_operand(&new_path, new_buf) < 0) return -1;
    /* link() does not follow the final source symlink. Refuse a new hard
     * alias of the sealed inode outside the reach of name-based DCL. */
    if (dcl_path_sealed(AT_FDCWD, old_path, AT_SYMLINK_NOFOLLOW)) {
        errno = EPERM;
        return -1;
    }
    return link(old_path, new_path);
}

enum { TEMP_SUFFIX_LEN = 6 };

/* No mapping: libc may modify the original buffer as usual. On a mapped
 * path, make sure all six placeholders belong to the unchanged input
 * suffix, not to the substituted host prefix. */
static int map_temp_template(const char *tmpl, char tmp[PATH_MAX]) {
    if (tmpl == NULL) {
        errno = EINVAL;
        return -1;
    }
    size_t tail = 0;
    int mapped = map_guest_path(tmpl, tmp, PATH_MAX, &tail);
    if (mapped < 0) {
        errno = ENAMETOOLONG;
        return -1;
    }
    if (mapped != 0) {
        /* Bionic replaces the entire trailing run of Xs. Reject its >6
         * extension on mapped paths, or the name on disk and the returned
         * template could disagree after the six-byte copy-back. */
        size_t len = strlen(tmp);
        if (tail < TEMP_SUFFIX_LEN
                || memcmp(tmp + len - TEMP_SUFFIX_LEN, "XXXXXX", TEMP_SUFFIX_LEN) != 0
                || (len > TEMP_SUFFIX_LEN && tmp[len - TEMP_SUFFIX_LEN - 1] == 'X')) {
            errno = EINVAL;
            return -1;
        }
    }
    return mapped;
}

static int hook_mkstemp(char *tmpl) {
    char tmp[PATH_MAX];
    int mapped = map_temp_template(tmpl, tmp);
    if (mapped <= 0) return mapped == 0 ? mkstemp(tmpl) : -1;
    size_t orig_len = strlen(tmpl), tmp_len = strlen(tmp);
    int fd = mkstemp(tmp);
    if (fd >= 0) {
        memcpy(tmpl + orig_len - TEMP_SUFFIX_LEN, tmp + tmp_len - TEMP_SUFFIX_LEN, TEMP_SUFFIX_LEN);
    }
    return fd;
}

static char *hook_mkdtemp(char *tmpl) {
    char tmp[PATH_MAX];
    int mapped = map_temp_template(tmpl, tmp);
    if (mapped <= 0) return mapped == 0 ? mkdtemp(tmpl) : NULL;
    size_t orig_len = strlen(tmpl), tmp_len = strlen(tmp);
    if (mkdtemp(tmp) == NULL) return NULL;
    memcpy(tmpl + orig_len - TEMP_SUFFIX_LEN, tmp + tmp_len - TEMP_SUFFIX_LEN, TEMP_SUFFIX_LEN);
    return tmpl;
}

static int hook_inotify_add_watch(int fd, const char *path, uint32_t mask) {
    char buf[CONTAINER_PATH_MAX];
    return inotify_add_watch(fd, path_or_original(path, buf), mask);
}

static int hook_scandir(const char *path, struct dirent ***namelist,
                        int (*filter)(const struct dirent *),
                        int (*compare)(const struct dirent **, const struct dirent **)) {
    char buf[CONTAINER_PATH_MAX];
    return scandir(path_or_original(path, buf), namelist, filter, compare);
}

static int hook_mkfifo(const char *path, mode_t mode) {
    char buf[CONTAINER_PATH_MAX];
    return mkfifo(path_or_original(path, buf), mode);
}

static int hook_mknod(const char *path, mode_t mode, dev_t dev) {
    char buf[CONTAINER_PATH_MAX];
    return mknod(path_or_original(path, buf), mode, dev);
}

/* readlink 语义：返回写入字节数（不含 NUL），缓冲不足时截断且不加 NUL。 */
static ssize_t readlink_common(int dirfd, const char *path, char *buf, size_t size) {
    if (size == 0) {
        errno = EINVAL;
        return -1;
    }
    if (size > (size_t) SSIZE_MAX) {
        errno = EINVAL;
        return -1;
    }
    char tmp[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, tmp, sizeof(tmp));
    char raw[PATH_MAX];
    ssize_t n = syscall(SYS_readlinkat, p != NULL ? AT_FDCWD : dirfd,
                        p != NULL ? p : path, raw, sizeof(raw) - 1);
    if (n < 0) {
        return n;
    }
    if (buf == NULL) {
        errno = EFAULT;
        return -1;
    }
    raw[n] = '\0';
    char out[PATH_MAX];
    const char *final = proc_view_fd_target_for(path, raw, (long) getpid());
    if (final == NULL) final = reverse_path(raw, out, sizeof(out)) ? out : raw;
    size_t len = strlen(final);
    if (len > size) {
        len = size;
    }
    int pfd[2];
    if (pipe2(pfd, O_CLOEXEC) != 0) {
        return -1;
    }
    /* Let the kernel validate the caller's output pointer, including PROT_NONE. */
    ssize_t wr = TEMP_FAILURE_RETRY(write(pfd[1], final, len));
    ssize_t rd = wr > 0 ? TEMP_FAILURE_RETRY(read(pfd[0], buf, (size_t) wr)) : wr;
    int saved = errno;
    close(pfd[1]);
    close(pfd[0]);
    if (rd < 0) errno = saved;
    return rd;
}

static ssize_t hook_readlink(const char *path, char *buf, size_t size) {
    return readlink_common(AT_FDCWD, path, buf, size);
}

static ssize_t hook_readlinkat(int dirfd, const char *path, char *buf, size_t size) {
    return readlink_common(dirfd, path, buf, size);
}

FORTIFY_EXPORT int hook_open_2(const char *path, int flags) {
    if (needs_mode(flags)) {
        fortify_fatal("open: called with O_CREAT/O_TMPFILE without mode");
    }
    return openat_impl(AT_FDCWD, path, flags, 0);
}

FORTIFY_EXPORT int hook_openat_2(int dirfd, const char *path, int flags) {
    if (needs_mode(flags)) {
        fortify_fatal("openat: called with O_CREAT/O_TMPFILE without mode");
    }
    return openat_impl(dirfd, path, flags, 0);
}

FORTIFY_EXPORT ssize_t hook_readlink_chk(const char *path, char *buf, size_t size,
                                         size_t buflen) {
    if (size > (size_t) SSIZE_MAX || size > buflen) {
        fortify_fatal("readlink: prevented write past end of buffer");
    }
    return hook_readlink(path, buf, size);
}

FORTIFY_EXPORT ssize_t hook_readlinkat_chk(int dirfd, const char *path, char *buf,
                                           size_t size, size_t buflen) {
    if (size > (size_t) SSIZE_MAX || size > buflen) {
        fortify_fatal("readlinkat: prevented write past end of buffer");
    }
    return hook_readlinkat(dirfd, path, buf, size);
}

static int hook_chdir(const char *path) {
    char tmp[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, tmp, sizeof(tmp));
    return (int) syscall(SYS_chdir, p != NULL ? p : path);
}

static char *hook_getcwd(char *buf, size_t size) {
    if (buf != NULL && size == 0) {
        errno = EINVAL;
        return NULL;
    }
    char tmp[PATH_MAX];
    long ret = syscall(SYS_getcwd, tmp, sizeof(tmp));
    if (ret <= 0) {
        if (errno == 0) {
            errno = ERANGE;
        }
        return NULL;
    }
    if ((size_t) ret > sizeof(tmp) || tmp[ret - 1] != '\0') {
        errno = ERANGE;
        return NULL;
    }
    char out[PATH_MAX];
    const char *final = tmp;
    if (reverse_path(tmp, out, sizeof(out))) {
        final = out;
    }
    size_t need = strlen(final) + 1;
    if (buf == NULL) {
        if (size > 0 && need > size) {
            errno = ERANGE;
            return NULL;
        }
        size_t alloc = size > 0 ? size : need;
        char *m = (char *) malloc(alloc);
        if (m == NULL) {
            errno = ENOMEM;
            return NULL;
        }
        memcpy(m, final, need);
        return m;
    }
    if (need > size) {
        errno = ERANGE;
        return NULL;
    }
    memcpy(buf, final, need);
    return buf;
}

static int hook_execve(const char *path, char *const argv[], char *const envp[]) {
    char tmp[CONTAINER_PATH_MAX];
    const char *p = redirect_path(path, tmp, sizeof(tmp));
    return real_execve(p != NULL ? p : path, argv, envp);
}

FORTIFY_EXPORT char *hook_getcwd_chk(char *buf, size_t size, size_t buflen) {
    if (size > buflen) {
        fortify_fatal("getcwd: prevented write past end of buffer");
    }
    return hook_getcwd(buf, size);
}

FORTIFY_EXPORT char *hook_realpath_chk(const char *path, char *resolved,
                                       size_t resolved_len) {
    if (resolved != NULL && resolved_len < PATH_MAX) {
        fortify_fatal("realpath: prevented write past end of buffer");
    }
    return hook_realpath(path, resolved);
}

static char *hook_realpath(const char *path, char *resolved) {
    char tmp[PATH_MAX];
    const char *p = redirect_path(path, tmp, sizeof(tmp));
    char *r = real_realpath(p != NULL ? p : path, resolved);
    if (r == NULL) {
        return NULL;
    }
    char out[PATH_MAX];
    if (!reverse_path(r, out, sizeof(out))) {
        return r;
    }
    size_t need = strlen(out) + 1;
    if (resolved != NULL) {
        if (need > PATH_MAX) {
            errno = ENAMETOOLONG;
            return NULL;
        }
        memcpy(resolved, out, need);
        return resolved;
    }
    char *dup = strdup(out);
    free(r);
    return dup;
}

static void *hook_dlopen(const char *filename, int flags) {
    const void *caller = __builtin_extract_return_addr(__builtin_return_address(0));
    char tmp[CONTAINER_PATH_MAX];
    const char *p = redirect_path(filename, tmp, sizeof(tmp));
    void *handle = loader_dlopen(p != NULL ? p : filename, flags, caller);
    if (handle != NULL && patch_rescan_or_disable("dlopen") != 0) {
        dlclose(handle);
        errno = ENOEXEC;
        return NULL;
    }
    return handle;
}

/* 把 linker 实际使用的 namespace 指针发布给同进程客体探针（只读文件）。 */
static void publish_namespace(uintptr_t ns) {
    if (ns == 0 || g_host_root[0] == '\0') {
        return;
    }
    char path[PATH_MAX];
    snprintf(path, sizeof(path), "%s/.ns_ptr", g_host_root);
    int fd = (int) syscall(SYS_openat, AT_FDCWD, path,
                           O_WRONLY | O_CREAT | O_TRUNC | O_CLOEXEC, 0600);
    if (fd < 0) {
        return;
    }
    char buf[32];
    int n = snprintf(buf, sizeof(buf), "%llx\n", (unsigned long long) ns);
    if (n > 0) {
        ssize_t w = syscall(SYS_write, fd, buf, (size_t) n);
        (void) w;
    }
    syscall(SYS_close, fd);
}

/*
 * 事务/重入临界区内绝不写 liblog：liblog 回调可能再次进入 linker 迭代，
 * 清空外层回滚上下文。所有 hook 内的日志必须先过这个守卫。
 */
static int hook_log_allowed(void) {
    return tls_iterating == 0 && !tls_flushing;
}

static void *hook_android_dlopen_ext(const char *filename, int flags,
                                     const android_dlextinfo *extinfo) {
    const void *caller = __builtin_extract_return_addr(__builtin_return_address(0));
    char tmp[PATH_MAX];
    const char *p = redirect_path(filename, tmp, sizeof(tmp));
    int has_fd = extinfo != NULL
            && (extinfo->flags & ANDROID_DLEXT_USE_LIBRARY_FD) != 0;
    int has_ns = extinfo != NULL
            && (extinfo->flags & ANDROID_DLEXT_USE_NAMESPACE) != 0;
    const char *original = filename != NULL ? filename : "<null>";
    const char *redirected = p != NULL ? p : "<none>";
    if (has_fd && hook_log_allowed()) {
        LOGI("GUEST_DLOPEN_FD filename=%s redirected=%s fd=%d flags=0x%llx passthrough=1",
             original, redirected, extinfo->library_fd,
             (unsigned long long) extinfo->flags);
    }
    if (has_ns) {
        if (hook_log_allowed()) {
            LOGI("GUEST_DLOPEN_NS filename=%s redirected=%s ns=0x%llx flags=0x%llx passthrough=%d",
                 original, redirected,
                 (unsigned long long) (uintptr_t) extinfo->library_namespace,
                 (unsigned long long) extinfo->flags,
                 has_fd || p == NULL);
        }
        publish_namespace((uintptr_t) extinfo->library_namespace);
    }
    /* An FD supplies the bytes and keeps its original linker name/offset. A namespace
     * selects a lookup scope, not a filename; redirect guest paths even in that mode. */
    const char *load_path = has_fd || p == NULL ? filename : p;
    void *handle = loader_android_dlopen_ext(load_path, flags, extinfo, caller);
    if (handle != NULL && patch_rescan_or_disable(has_fd ? "dlopen_ext fd" : "dlopen_ext") != 0) {
        dlclose(handle);
        errno = ENOEXEC;
        return NULL;
    }
    return handle;
}

/* 注意：数组顺序与上面的 hook 函数一一对应 */


/* ------------------------------------------------------------------ JNI */

static void bad_realpath_chk_local(void) {
    char buf[32];
    hook_realpath_chk("/", buf, 31);
}

static int run_abort_child(const char *sym) {
    void (*fn)(void) = NULL;
    if (strcmp(sym, "realpath") == 0) {
        fn = bad_realpath_chk_local;
    } else {
        void *h = dlopen("libhooktest.so", RTLD_NOW);
        fn = h != NULL ? (void (*)(void)) dlsym(h, sym) : NULL;
    }
    if (fn == NULL) {
        return -2;
    }
    pid_t pid = fork();
    if (pid == 0) {
        fn();
        _exit(0);
    }
    LOGI("FORTIFY_CHILD case=%s pid=%d", sym, (int) pid);
    if (pid < 0) {
        return -3;
    }
    int status = 0;
    if (waitpid(pid, &status, 0) < 0) {
        return -3;
    }
    return (WIFSIGNALED(status) && WTERMSIG(status) == SIGABRT) ? 1 : 0;
}

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativeFortifyNegative(JNIEnv *env, jclass clazz) {
    (void) clazz;
    /* 必须先 dlopen 目标库再全量 patch，否则 ht_* 调用的是未 hook 的 libc。 */
    dlopen("libhooktest.so", RTLD_NOW);
    if (patch_rescan_or_disable("fortify") != 0) {
        return (*env)->NewStringUTF(env, "FORTIFY_NEG_FAIL patch_transaction");
    }
    int getcwd = run_abort_child("ht_getcwd_chk_bad");
    int readlink = run_abort_child("ht_readlink_chk_bad");
    int readlinkat = run_abort_child("ht_readlinkat_chk_bad");
    int open2 = run_abort_child("ht_open_2_bad");
    int openat2 = run_abort_child("ht_openat_2_bad");
    int realpath = run_abort_child("realpath");
    PatchStats ps;
    patch_stats_read(&ps);
    char out[192];
    snprintf(out, sizeof(out),
             "getcwd=%d readlink=%d readlinkat=%d open_2=%d openat_2=%d "
             "realpath_handler=%d patched=%d got_ro=%d",
             getcwd, readlink, readlinkat, open2, openat2, realpath,
             ps.ro_checked,
             (ps.failed == 0 && ps.ro_checked > 0
              && ps.ro_ok == ps.ro_checked) ? 1 : 0);
    return (*env)->NewStringUTF(env, out);
}

static void copy_jstring(JNIEnv *env, jstring s, char *dst, size_t dst_size) {
    dst[0] = '\0';
    if (s == NULL) {
        return;
    }
    const char *utf = (*env)->GetStringUTFChars(env, s, NULL);
    if (utf == NULL) {
        return;
    }
    size_t n = strlen(utf);
    if (n >= dst_size) {
        n = dst_size - 1;
    }
    memcpy(dst, utf, n);
    dst[n] = '\0';
    (*env)->ReleaseStringUTFChars(env, s, utf);
}

static jboolean install_paths(JNIEnv *env, jstring host_root, jstring guest_pkg,
                              jstring de_root, jstring cmdline_path) {
    /*
     * 所有成功快路都必须先在 g_patch_mu 内确认 g_enabled == 1：
     * 事务失败会把 enabled 撤下，此时绝不能凭旧状态返回成功。
     */
    int enabled_fast = 0;
    patch_lock();
    enabled_fast = __atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE);
    patch_unlock();
    if (enabled_fast) {
        return JNI_TRUE;
    }
    pthread_mutex_lock(&g_install_mu);
    while (g_install_state == 1) {
        pthread_cond_wait(&g_install_cv, &g_install_mu);
    }
    if (g_install_state == 2) {
        int enabled_state = 0;
        patch_lock();
        enabled_state = __atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE);
        patch_unlock();
        if (enabled_state) {
            pthread_mutex_unlock(&g_install_mu);
            return JNI_TRUE;
        }
        // 已完成状态但 enabled 已被撤下：不返回成功，落回重试路径重新扫一遍。
        LOGE("io_hook install state=2 but enabled=0, retry");
    }
    g_install_state = 1;

    char pkg[256];
    char root[CONTAINER_PATH_MAX];
    copy_jstring(env, guest_pkg, pkg, sizeof(pkg));
    copy_jstring(env, host_root, root, sizeof(root));

    /*
     * 路径规则表与所有 real_* 函数指针只发布一次：首次 patch 失败后的重试
     * 只复用已发布的不可变规则与真实指针，绝不再重写任何已暴露给 hook 的
     * 函数指针或路径前缀（g_base_published 永不回退）。
     */
    if (!__atomic_load_n(&g_base_published, __ATOMIC_ACQUIRE)) {
        if (pkg[0] == '\0' || root[0] == '\0') {
            g_install_state = 0;
            pthread_cond_broadcast(&g_install_cv);
            pthread_mutex_unlock(&g_install_mu);
            return JNI_FALSE;
        }

        snprintf(g_prefix_data, sizeof(g_prefix_data), "/data/data/%s", pkg);
        snprintf(g_prefix_user0, sizeof(g_prefix_user0), "/data/user/0/%s", pkg);
        snprintf(g_prefix_userde, sizeof(g_prefix_userde), "/data/user_de/0/%s", pkg);

        unsigned user = (unsigned)getuid() / 100000U;
        snprintf(g_guest_canonical, sizeof(g_guest_canonical), "/data/user/%u/%s", user, pkg);
        snprintf(g_prefix_de_current, sizeof(g_prefix_de_current), "/data/user_de/%u/%s", user, pkg);
        configure_external_paths(pkg, user);
        memcpy(g_host_root, root, sizeof(g_host_root));
        copy_jstring(env, de_root, g_host_de_root, sizeof(g_host_de_root));
        if (g_host_de_root[0] == '\0') {
            snprintf(g_host_de_root, sizeof(g_host_de_root), "%s", root);
        }
        copy_jstring(env, cmdline_path, g_cmdline_path, sizeof(g_cmdline_path));
        g_host_root_alias[0] = '\0';
        if (strncmp(root, "/data/user/0/", 13) == 0) {
            snprintf(g_host_root_alias, sizeof(g_host_root_alias), "/data/data/%s",
                     root + 13);
        }
        proc_view_configure(g_host_root, g_host_root_alias, g_guest_canonical, pkg);
        long ps = sysconf(_SC_PAGESIZE);
        if (ps <= 0 || (ps & (ps - 1)) != 0) {
            LOGE("io_hook invalid page size %ld", ps);
            g_install_state = 0;
            pthread_cond_broadcast(&g_install_cv);
            pthread_mutex_unlock(&g_install_mu);
            return JNI_FALSE;
        }
        g_page_size = (size_t) ps;

        real_system_property_get = (int (*)(const char *, char *))
                dlsym(RTLD_DEFAULT, "__system_property_get");
        real_system_property_find = (const char *(*)(const char *))
                dlsym(RTLD_DEFAULT, "__system_property_find");
        real_system_property_read_callback = (void (*)(const void *,
                void (*)(void *, const char *, const char *, uint32_t), void *))
                dlsym(RTLD_DEFAULT, "__system_property_read_callback");
        real_system_property_read = (int (*)(const void *, char *, char *))
                dlsym(RTLD_DEFAULT, "__system_property_read");
        real_clock_gettime = (int (*)(clockid_t, struct timespec *))
                dlsym(RTLD_DEFAULT, "clock_gettime");
        if (real_system_property_get == NULL) {
            LOGW("io_hook __system_property_get unresolved; hook will pass through");
        }
        /* 注：SystemProperties.get 走 find+read_callback，本钩子只覆盖 __system_property_get。 */
        real_dl_iterate_phdr = (int (*)(int (*)(struct dl_phdr_info *, size_t, void *), void *))
                dlsym(RTLD_DEFAULT, "dl_iterate_phdr");
        /* The public libdl wrappers derive the namespace from their return PC.
         * Pass the original caller to the same linker entry points explicitly. */
        loader_dlopen = (void *(*)(const char *, int, const void *))
                dlsym(RTLD_DEFAULT, "__loader_dlopen");
        loader_android_dlopen_ext = (void *(*)(const char *, int, const android_dlextinfo *, const void *))
                dlsym(RTLD_DEFAULT, "__loader_android_dlopen_ext");
        if (loader_dlopen == NULL || loader_android_dlopen_ext == NULL) {
            /* On isolated classloaders the linker may only be visible as a
             * dependency of libdl, not in the RTLD_DEFAULT search group. */
            void *libdl = dlopen("libdl.so", RTLD_NOW | RTLD_NOLOAD);
            if (libdl != NULL) {
                loader_dlopen = dlsym(libdl, "__loader_dlopen");
                loader_android_dlopen_ext = dlsym(libdl, "__loader_android_dlopen_ext");
                dlclose(libdl);
            }
        }
        real_execve = (int (*)(const char *, char *const[], char *const[]))
                dlsym(RTLD_DEFAULT, "execve");
        real_realpath = (char *(*)(const char *, char *)) dlsym(RTLD_DEFAULT, "realpath");
        real_faccessat = (int (*)(int, const char *, int, int))
                dlsym(RTLD_DEFAULT, "faccessat");
        real_fchmodat = (int (*)(int, const char *, mode_t, int))
                dlsym(RTLD_DEFAULT, "fchmodat");
        real_opendir = (DIR *(*)(const char *)) dlsym(RTLD_DEFAULT, "opendir");
        if (loader_dlopen == NULL || loader_android_dlopen_ext == NULL
                || real_dl_iterate_phdr == NULL || real_execve == NULL
                || real_realpath == NULL || real_opendir == NULL) {
            LOGE("io_hook missing real function pointers");
            g_install_state = 0;
            pthread_cond_broadcast(&g_install_cv);
            pthread_mutex_unlock(&g_install_mu);
            return JNI_FALSE;
        }
        /* 规则表与真实指针全部就绪后才立起一次性发布标志。 */
        __atomic_store_n(&g_base_published, 1, __ATOMIC_RELEASE);
    }
    /* release 由事务成功后的 g_enabled 发布；重试不再触碰上述不可变状态。 */
    pthread_mutex_unlock(&g_install_mu);

    int prc = patch_rescan_or_disable_ex("install", 1);
    /*
     * 是否成功只认事务锁内读到的当前 g_enabled：并发失败可能已经把 enabled 撤下，
     * 此时绝不能凭 prc 的旧局部值返回成功。
     */
    int enabled_now = 0;
    patch_lock();
    enabled_now = __atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE);
    patch_unlock();
    pthread_mutex_lock(&g_install_mu);
    g_install_state = (prc == 0 && enabled_now) ? 2 : 0;
    pthread_cond_broadcast(&g_install_cv);
    pthread_mutex_unlock(&g_install_mu);
    if (prc != 0 || !enabled_now) {
        return JNI_FALSE;
    }
    LOGI("io_hook installed page=%zu root=%s guest=%s failed=0",
         g_page_size, g_host_root, pkg);
    if (seccomp_path_requested()) {
        int rc = seccomp_path_start();
        int error = rc == 0 ? 0 : errno;
        LOGI("L2_SECCOMP trap=%s errno=%d", rc == 0 ? "ok" : "unavailable", error);
    }
    return JNI_TRUE;
}

/* Keep the original JNI ABI for the Phase 4 probes and native ELF gate. */
/*
 * /proc 虚拟视图自检：从被 patch 的 libhooktest 走 open/read/readlink，
 * 统计宿主前缀残留。返回值只包含计数与首条样例，不落盘、不进日志。
 */
JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativeProcView(JNIEnv *env, jclass clazz) {
    (void) clazz;
    char result[320];
    snprintf(result, sizeof(result), "disabled");
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) {
        return (*env)->NewStringUTF(env, result);
    }

    void *handle = dlopen("libhooktest.so", RTLD_NOW);
    if (handle == NULL) {
        snprintf(result, sizeof(result), "dlopen_fail=%s", dlerror());
        return (*env)->NewStringUTF(env, result);
    }
    if (patch_rescan_or_disable("procview") != 0) {
        dlclose(handle);
        snprintf(result, sizeof(result), "probe_patch_fail");
        return (*env)->NewStringUTF(env, result);
    }
    int (*ht_open_ro)(const char *) = (int (*)(const char *)) dlsym(handle, "ht_open_ro");
    int (*ht_read_file)(const char *, char *, size_t) =
            (int (*)(const char *, char *, size_t)) dlsym(handle, "ht_read_file");
    ssize_t (*ht_readlink)(const char *, char *, size_t) =
            (ssize_t (*)(const char *, char *, size_t)) dlsym(handle, "ht_readlink");
    if (ht_open_ro == NULL || ht_read_file == NULL || ht_readlink == NULL) {
        dlclose(handle);
        snprintf(result, sizeof(result), "dlsym_fail");
        return (*env)->NewStringUTF(env, result);
    }

    size_t cap = 1u << 20;
    char *buf = (char *) malloc(cap);
    if (buf == NULL) {
        dlclose(handle);
        snprintf(result, sizeof(result), "oom");
        return (*env)->NewStringUTF(env, result);
    }
    int n = ht_read_file("/proc/self/maps", buf, cap);
    if (n <= 0) {
        free(buf);
        dlclose(handle);
        snprintf(result, sizeof(result), "read_fail=%d", n);
        return (*env)->NewStringUTF(env, result);
    }

    int lines = 0;
    int leaked = 0;
    char sample[96];
    sample[0] = '\0';
    int start = 0;
    for (int i = 0; i <= n; i++) {
        if (i != n && buf[i] != '\n') continue;
        int len = i - start;
        if (len > 0) {
            lines++;
            int hit = 0;
            for (int k = start; k + (int) strlen(g_host_root) <= i; k++) {
                if (memcmp(buf + k, g_host_root, strlen(g_host_root)) == 0) { hit = 1; break; }
            }
            if (hit) {
                leaked++;
                if (sample[0] == '\0') {
                    int copy = len < (int) sizeof(sample) - 1 ? len : (int) sizeof(sample) - 1;
                    memcpy(sample, buf + start, (size_t) copy);
                    sample[copy] = '\0';
                    for (int k = 0; k < copy; k++) {
                        if (sample[k] == '"') sample[k] = '\'';
                    }
                }
            }
        }
        start = i + 1;
    }

    /* readlink 反查：合成的 maps fd 必须回报 /proc/self/maps，而不是 memfd 名。 */
    int fd = ht_open_ro("/proc/self/maps");
    char link[128];
    link[0] = '\0';
    int link_ok = 0;
    if (fd >= 0) {
        char proc[64];
        snprintf(proc, sizeof(proc), "/proc/self/fd/%d", fd);
        ssize_t ln = ht_readlink(proc, link, sizeof(link) - 1);
        if (ln > 0) {
            link[ln] = '\0';
            link_ok = strcmp(link, "/proc/self/maps") == 0;
        }
        close(fd);
    }
    free(buf);
    int mounts_leak = 0;
    int mounts_lines = 0;
    char *mbuf = (char *) malloc(cap);
    if (mbuf != NULL) {
        int mn = ht_read_file("/proc/self/mounts", mbuf, cap);
        if (mn > 0) {
            int st = 0;
            for (int i = 0; i <= mn; i++) {
                if (i != mn && mbuf[i] != '\n') continue;
                if (i > st) {
                    mounts_lines++;
                    for (int k = st; k + (int) strlen(g_host_root) <= i; k++) {
                        if (memcmp(mbuf + k, g_host_root, strlen(g_host_root)) == 0) {
                            mounts_leak++;
                            break;
                        }
                    }
                }
                st = i + 1;
            }
        }
        free(mbuf);
    }
    dlclose(handle);
    snprintf(result, sizeof(result),
             "ok=1 lines=%d leak=%d readlink=%d mounts=%d leak_mounts=%d sample=%s",
             lines, leaked, link_ok, mounts_lines, mounts_leak, sample);
    return (*env)->NewStringUTF(env, result);
}

JNIEXPORT jint JNICALL
Java_com_elegy_container_core_NativeIo_nativeLinkerPrefixCount(JNIEnv *env, jclass clazz) {
    (void) env; (void) clazz;
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) return -1;
    void *h = dlopen("libhooktest.so", RTLD_NOW);
    if (h == NULL) return -2;
    if (patch_rescan_or_disable("linkercheck") != 0) { dlclose(h); return -3; }
    int (*f)(void) = (int (*)(void)) dlsym(h, "ht_iterate_host_prefix");
    int n = f != NULL ? f() : -4;
    dlclose(h);
    return n;
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeInstall(JNIEnv *env, jclass clazz,
                                                    jstring host_root, jstring guest_pkg) {
    (void) clazz;
    return install_paths(env, host_root, guest_pkg, NULL, NULL);
}

JNIEXPORT jboolean JNICALL
Java_com_elegy_container_core_NativeIo_nativeInstallPaths(JNIEnv *env, jclass clazz,
                                                          jstring host_root, jstring guest_pkg,
                                                          jstring de_root, jstring cmdline_path) {
    (void) clazz;
    return install_paths(env, host_root, guest_pkg, de_root, cmdline_path);
}

JNIEXPORT jstring JNICALL
Java_com_elegy_container_core_NativeIo_nativeProbe(JNIEnv *env, jclass clazz, jstring path) {
    (void) clazz;
    char tmp[CONTAINER_PATH_MAX];
    copy_jstring(env, path, tmp, sizeof(tmp));

    char result[512];
    snprintf(result, sizeof(result), "disabled");
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) {
        return (*env)->NewStringUTF(env, result);
    }

    void *handle = dlopen("libhooktest.so", RTLD_NOW);
    if (handle != NULL) {
        /* 探头库是在 libcontainer_native 内 dlopen 的，本库自身未被打 patch，
           这里显式对新模块做一次 PLT patch。 */
        if (patch_rescan_or_disable("probe") != 0) {
            dlclose(handle);
            snprintf(result, sizeof(result), "probe_patch_fail");
            return (*env)->NewStringUTF(env, result);
        }
    }
    if (handle == NULL) {
        snprintf(result, sizeof(result), "dlopen_fail=%s", dlerror());
        return (*env)->NewStringUTF(env, result);
    }
    int (*ht_open)(const char *) = (int (*)(const char *)) dlsym(handle, "ht_open");
    int (*ht_stat)(const char *, struct stat *) =
            (int (*)(const char *, struct stat *)) dlsym(handle, "ht_stat");
    if (ht_open == NULL || ht_stat == NULL) {
        dlclose(handle);
        snprintf(result, sizeof(result), "dlsym_fail");
        return (*env)->NewStringUTF(env, result);
    }
    int fd = ht_open(tmp);
    struct stat st;
    memset(&st, 0, sizeof(st));
    int sr = ht_stat(tmp, &st);

    int (*ht_fchmodat)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_fchmodat");
    int (*ht_statx)(const char *, void *) =
            (int (*)(const char *, void *)) dlsym(handle, "ht_statx");
    int (*ht_renameat2)(const char *, const char *) =
            (int (*)(const char *, const char *)) dlsym(handle, "ht_renameat2");
    int (*ht_opendir)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_opendir");

    int cr = ht_fchmodat != NULL ? ht_fchmodat(tmp) : -100;
    char statx_buf[512];
    memset(statx_buf, 0, sizeof(statx_buf));
    int xr = ht_statx != NULL ? ht_statx(tmp, statx_buf) : -100;

    char src[CONTAINER_PATH_MAX];
    char dst[CONTAINER_PATH_MAX];
    snprintf(src, sizeof(src), "%s.src", tmp);
    snprintf(dst, sizeof(dst), "%s.dst", tmp);
    int sfd = ht_open(src);
    if (sfd >= 0) {
        close(sfd);
    }
    int rr = ht_renameat2 != NULL ? ht_renameat2(src, dst) : -100;

    char parent[CONTAINER_PATH_MAX];
    snprintf(parent, sizeof(parent), "%s", tmp);
    char *slash = strrchr(parent, '/');
    if (slash != NULL) {
        *slash = '\0';
    }
    int dr = ht_opendir != NULL ? ht_opendir(parent) : -100;

    ssize_t (*ht_readlink)(const char *, char *, size_t) =
            (ssize_t (*)(const char *, char *, size_t)) dlsym(handle, "ht_readlink");
    int (*ht_chdir)(const char *) = (int (*)(const char *)) dlsym(handle, "ht_chdir");
    char *(*ht_getcwd)(char *, size_t) =
            (char *(*)(char *, size_t)) dlsym(handle, "ht_getcwd");
    int (*ht_getcwd_ret)(char *, size_t) =
            (int (*)(char *, size_t)) dlsym(handle, "ht_getcwd_ret");
    int (*ht_getcwd_exact)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_getcwd_exact");
    int (*ht_getcwd_under)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_getcwd_under");
    int (*ht_getcwd_null0)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_getcwd_null0");
    int (*ht_getcwd_null_exact)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_getcwd_null_exact");
    int (*ht_getcwd_null_small)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_getcwd_null_small");
    int (*ht_readlink_efault)(void) =
            (int (*)(void)) dlsym(handle, "ht_readlink_efault");
    int (*ht_readlinkat_long)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_readlinkat_long");
    int (*ht_readlinkat_trunc)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_readlinkat_trunc");
    int (*ht_readlinkat_efault)(void) =
            (int (*)(void)) dlsym(handle, "ht_readlinkat_efault");
    int (*ht_readlinkat_exact)(const char *, const char *, const char *) =
            (int (*)(const char *, const char *, const char *))
            dlsym(handle, "ht_readlinkat_exact");
    int (*ht_realpath_ok)(const char *, const char *) =
            (int (*)(const char *, const char *)) dlsym(handle, "ht_realpath_ok");
    int (*ht_getcwd_chk_ok)(const char *) =
            (int (*)(const char *)) dlsym(handle, "ht_getcwd_chk_ok");
    int (*ht_readlink_chk_ok)(void) =
            (int (*)(void)) dlsym(handle, "ht_readlink_chk_ok");
    int (*ht_readlinkat_chk_ok)(void) =
            (int (*)(void)) dlsym(handle, "ht_readlinkat_chk_ok");



    char fdpath_out[CONTAINER_PATH_MAX] = "";
    char cwd_out[CONTAINER_PATH_MAX] = "";
    int fdlink = -1;
    if (fd >= 0 && ht_readlink != NULL) {
        char fdpath[64];
        snprintf(fdpath, sizeof(fdpath), "/proc/self/fd/%d", fd);
        char lbuf[CONTAINER_PATH_MAX];
        ssize_t lr = ht_readlink(fdpath, lbuf, sizeof(lbuf) - 1);
        if (lr > 0) {
            lbuf[lr] = '\0';
            snprintf(fdpath_out, sizeof(fdpath_out), "%s", lbuf);
            fdlink = (strncmp(lbuf, "/data/user/0/", 13) == 0
                      && strstr(lbuf, "/probe.txt") != NULL) ? 1 : 0;
        }
        close(fd);
    }

    int cwd_ok = -1;
    int cwd_ret = -1;
    int cwd_exact = -1;
    int cwd_small = -1;
    int realpath_ok = -1;
    int getcwd_chk_ok = -1;
    int readlink_chk_ok = -1;
    int readlinkat_chk_ok = -1;
    int realpath_chk_ok = -1;
    int cwd_null0 = -1, cwd_null_exact = -1, cwd_null_small = -1;
    int readlinkat_exact = -1;
    int readlinkat_efault = -1;
    int readlink_efault = -1, readlink_trunc = -1, readlink_long = -1;
    int longcwd = -1;
    int got_ro = -1;
    if (ht_getcwd != NULL && ht_chdir != NULL) {
        char cwd0[CONTAINER_PATH_MAX];
        char cwd1[CONTAINER_PATH_MAX];
        if (ht_getcwd(cwd0, sizeof(cwd0)) != NULL && ht_chdir(parent) == 0) {
            if (ht_getcwd(cwd1, sizeof(cwd1)) != NULL) {
                snprintf(cwd_out, sizeof(cwd_out), "%s", cwd1);
                cwd_ok = strstr(cwd1, "/guests/") == NULL
                         && strncmp(cwd1, g_guest_canonical,
                                    strlen(g_guest_canonical)) == 0 ? 1 : 0;
                if (ht_getcwd_ret != NULL) {
                    char big[CONTAINER_PATH_MAX];
                    cwd_ret = ht_getcwd_ret(big, sizeof(big));
                }
                if (ht_getcwd_exact != NULL) {
                    cwd_exact = ht_getcwd_exact(cwd1);
                }
                if (ht_getcwd_under != NULL) {
                    cwd_small = ht_getcwd_under(cwd1);
                }
                if (ht_getcwd_null0 != NULL) cwd_null0 = ht_getcwd_null0(cwd1);
                if (ht_getcwd_null_exact != NULL) cwd_null_exact = ht_getcwd_null_exact(cwd1);
                if (ht_getcwd_null_small != NULL) cwd_null_small = ht_getcwd_null_small(cwd1);
                if (ht_readlinkat_efault != NULL) {
                    readlinkat_efault = ht_readlinkat_efault();
                }
                if (ht_readlink_efault != NULL) {
                    readlink_efault = ht_readlink_efault();
                }
                if (ht_readlinkat_trunc != NULL) {
                    readlink_trunc = ht_readlinkat_trunc(cwd1);
                }
                if (ht_readlinkat_long != NULL) {
                    readlink_long = ht_readlinkat_long(cwd1);
                }
                if (ht_readlinkat_exact != NULL && ht_chdir != NULL) {
                    char saved[PATH_MAX];
                    char expect[CONTAINER_PATH_MAX];
                    snprintf(expect, sizeof(expect), "%s/probe.txt", g_guest_canonical);
                    if (ht_getcwd(saved, sizeof(saved)) != NULL
                            && ht_chdir("/") == 0) {
                        readlinkat_exact = ht_readlinkat_exact(cwd1, "link_probe", expect);
                        ht_chdir(saved);
                    }
                }
                if (ht_chdir != NULL) {
                    char lp[PATH_MAX];
                    int off = snprintf(lp, sizeof(lp), "%s/long", g_guest_canonical);
                    for (int i = 0; i < 6 && off > 0 && (size_t) off < sizeof(lp); i++) {
                        off += snprintf(lp + off, sizeof(lp) - (size_t) off,
                                "/dir%02d_%0180d", i, 0);
                    }
                    if (off > 0 && ht_chdir(lp) == 0) {
                        char lb[PATH_MAX];
                        char eb[PATH_MAX];
                        char sb[PATH_MAX];
                        memset(lb, 0x5a, sizeof(lb));
                        memset(eb, 0x5a, sizeof(eb));
                        int full = ht_getcwd(lb, sizeof(lb)) != NULL
                                && lb[strlen(lp)] == '\0' && strcmp(lb, lp) == 0
                                && strlen(lb) > 1050;
                        int exact = ht_getcwd(eb, strlen(lp) + 1) != NULL
                                && eb[strlen(lp)] == '\0' && strcmp(eb, lp) == 0;
                        errno = 0;
                        int small = ht_getcwd(sb, strlen(lp)) == NULL && errno == ERANGE;
                        if (full && exact && small) {
                            longcwd = 1;
                        }
                        ht_chdir(cwd1);
                    }
                }
                if (ht_realpath_ok != NULL) {
                    realpath_ok = ht_realpath_ok(cwd1, g_guest_canonical);
                }
                if (ht_getcwd_chk_ok != NULL) {
                    getcwd_chk_ok = ht_getcwd_chk_ok(cwd1);
                }
                if (ht_readlink_chk_ok != NULL) {
                    readlink_chk_ok = ht_readlink_chk_ok();
                }
                if (ht_readlinkat_chk_ok != NULL) {
                    readlinkat_chk_ok = ht_readlinkat_chk_ok();
                }
                {
                    char rp[PATH_MAX];
                    char *rr = hook_realpath_chk(cwd1, rp, sizeof(rp));
                    realpath_chk_ok = (rr == rp && strncmp(rp, g_guest_canonical,
                            strlen(g_guest_canonical)) == 0) ? 1 : 0;
                }
                PatchStats ps;
                patch_stats_read(&ps);
                got_ro = (ps.failed == 0 && ps.ro_checked > 0
                          && ps.ro_ok == ps.ro_checked) ? 1 : 0;
            }
            ht_chdir(cwd0);
        }
    }

    snprintf(result, sizeof(result),
             "open=%d stat=%d size=%lld statx=%d chmod=%d rename=%d opendir=%d fdlink=%d "
             "cwd=%d getcwd_ret=%d getcwd_exact=%d getcwd_small=%d realpath=%d "
             "getcwd_chk=%d readlink_chk=%d readlinkat_chk=%d realpath_chk=%d got_ro=%d "
             "cwd_null0=%d cwd_null_exact=%d cwd_null_small=%d readlinkat_exact=%d "
             "longcwd=%d readlinkat_efault=%d readlink_efault=%d readlink_trunc=%d readlink_long=%d "
             "fdpath=%s cwdpath=%s",
             fd, sr, (long long) (sr == 0 ? st.st_size : -1), xr, cr, rr, dr, fdlink,
             cwd_ok, cwd_ret, cwd_exact, cwd_small, realpath_ok,
             getcwd_chk_ok, readlink_chk_ok, readlinkat_chk_ok, realpath_chk_ok, got_ro,
             cwd_null0, cwd_null_exact, cwd_null_small, readlinkat_exact, longcwd,
             readlinkat_efault, readlink_efault, readlink_trunc, readlink_long,
             fdpath_out, cwd_out);
    dlclose(handle);
    return (*env)->NewStringUTF(env, result);
}

int io_hook_rescan_loaded(const char *tag) {
    if (!__atomic_load_n(&g_enabled, __ATOMIC_ACQUIRE)) {
        return 0;
    }
    return patch_rescan_or_disable(tag);
}

JNIEXPORT void JNICALL
Java_com_elegy_container_core_NativeIo_nativeSetVirtualModel(JNIEnv *env, jclass clazz,
                                                             jstring model) {
    (void) clazz;
    if (model == NULL) return;
    const char *m = (*env)->GetStringUTFChars(env, model, NULL);
    if (m != NULL) {
        size_t n = strlen(m);
        if (n >= sizeof(g_virtual_model)) n = sizeof(g_virtual_model) - 1;
        pthread_mutex_lock(&g_model_mu);
        memcpy(g_virtual_model, m, n);
        g_virtual_model[n] = '\0';
        pthread_mutex_unlock(&g_model_mu);
        (*env)->ReleaseStringUTFChars(env, model, m);
    }
}
