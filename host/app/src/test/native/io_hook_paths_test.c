/* Host: scripts/selftest_io_hooks.py.
 * Device: compile this file with NDK aarch64-linux-android31-clang -std=c11
 * -llog -ldl, then pass an empty disposable absolute directory to the binary.
 * The device build includes the full production source and compares types
 * against the NDK declarations before running the same path tests.
 */
#define _GNU_SOURCE
#include <assert.h>
#include <stddef.h>

#if defined(__ANDROID__)
#include <ftw.h>
#include "../../main/cpp/io_hook.c"

#define CHECK_ABI(sym) \
    _Static_assert(__builtin_types_compatible_p(__typeof__(&hook_##sym), __typeof__(&sym)), #sym)
CHECK_ABI(fopen);
CHECK_ABI(freopen);
CHECK_ABI(creat);
CHECK_ABI(remove);
CHECK_ABI(rmdir);
CHECK_ABI(chmod);
CHECK_ABI(fchmod);
CHECK_ABI(fchmodat);
CHECK_ABI(chown);
CHECK_ABI(lchown);
CHECK_ABI(stat64);
CHECK_ABI(lstat64);
CHECK_ABI(fstatat64);
CHECK_ABI(statfs);
CHECK_ABI(statvfs);
CHECK_ABI(truncate);
CHECK_ABI(truncate64);
CHECK_ABI(utime);
CHECK_ABI(utimes);
CHECK_ABI(utimensat);
CHECK_ABI(symlink);
CHECK_ABI(symlinkat);
CHECK_ABI(link);
CHECK_ABI(mkstemp);
CHECK_ABI(mkdtemp);
CHECK_ABI(inotify_add_watch);
CHECK_ABI(scandir);
CHECK_ABI(mkfifo);
CHECK_ABI(mknod);
typedef int (*nftw_abi)(const char *, int (*)(const char *, const struct stat *, int, struct FTW *),
                        int, int);
typedef int (*execl_abi)(const char *, const char *, ...);
_Static_assert(__builtin_types_compatible_p(__typeof__(&nftw), nftw_abi), "nftw");
_Static_assert(__builtin_types_compatible_p(__typeof__(&execl), execl_abi), "execl");
_Static_assert(sizeof(struct stat) == sizeof(struct stat64), "stat64 size");
_Static_assert(_Alignof(struct stat) == _Alignof(struct stat64), "stat64 alignment");
#define CHECK_STAT_FIELD(field) \
    _Static_assert(offsetof(struct stat, field) == offsetof(struct stat64, field), #field)
CHECK_STAT_FIELD(st_dev);
CHECK_STAT_FIELD(st_ino);
CHECK_STAT_FIELD(st_mode);
CHECK_STAT_FIELD(st_nlink);
CHECK_STAT_FIELD(st_uid);
CHECK_STAT_FIELD(st_gid);
CHECK_STAT_FIELD(st_rdev);
CHECK_STAT_FIELD(st_size);
CHECK_STAT_FIELD(st_blksize);
CHECK_STAT_FIELD(st_blocks);
CHECK_STAT_FIELD(st_atim);
CHECK_STAT_FIELD(st_mtim);
CHECK_STAT_FIELD(st_ctim);
_Static_assert(sizeof(off_t) == 8 && sizeof(off64_t) == 8, "truncate64 offset width");
#else
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <stdarg.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <sys/time.h>
#include <unistd.h>
#include <utime.h>

#if defined(__APPLE__)
#include <sys/mount.h>
/* Host exercise of POSIX path behavior, not an emulation of the bionic ABI. */
#define O_PATH O_NONBLOCK
#define AT_EMPTY_PATH 0x1000
#define stat64 stat
#define lstat64 lstat
#define fstatat64 fstatat
#define off64_t off_t
#define truncate64 truncate
#define st_mtim st_mtimespec
enum { SYS_readlinkat, SYS_fchmodat };

static long host_syscall(int nr, ...) {
    va_list args;
    va_start(args, nr);
    int dirfd = va_arg(args, int);
    long result = -1;
    if (nr == SYS_fchmodat) {
        const char *path = va_arg(args, const char *);
        mode_t mode = (mode_t) va_arg(args, int);
        result = fchmodat(dirfd, path, mode, 0);
    } else {
        int fd;
        char *proc = va_arg(args, char *);
        char *out = va_arg(args, char *);
        size_t limit = va_arg(args, size_t);
        char actual[PATH_MAX];
        if (sscanf(proc, "/proc/self/fd/%d", &fd) == 1 && fcntl(fd, F_GETPATH, actual) == 0) {
            size_t n = strlen(actual);
            if (n > limit) n = limit;
            memcpy(out, actual, n);
            result = (long) n;
        }
    }
    va_end(args);
    return result;
}
#define syscall host_syscall
static int inotify_add_watch(int fd, const char *path, uint32_t mask) {
    (void) fd;
    (void) path;
    (void) mask;
    errno = ENOSYS;
    return -1;
}
#else
#include <sys/inotify.h>
#include <sys/syscall.h>
#include <sys/vfs.h>
#endif
#include "io_hook_host.inc"
#endif

#define GUEST "/data/data/fixture"

static void join(char out[PATH_MAX], const char *name) {
    int n = snprintf(out, PATH_MAX, "%s/%s", g_host_root, name);
    assert(n > 0 && n < PATH_MAX);
}

static void test_stdio_and_remove(void) {
    char host[PATH_MAX];
    FILE *f = hook_fopen(GUEST "/file", "w");
    assert(f && fputs("data", f) >= 0 && fclose(f) == 0);
    join(host, "file");
    f = fopen(host, "r");
    assert(f && fgetc(f) == 'd');
    assert(hook_freopen(GUEST "/reopened", "w+", f) == f);
    assert(fputs("other", f) >= 0);
#if defined(__ANDROID__)
    assert(hook_freopen(NULL, "r", f) == f && fgetc(f) == 'o');
#endif
    assert(fclose(f) == 0);
    int fd = hook_creat(GUEST "/reopened", 0600);
    struct stat st;
    assert(fd >= 0 && fstat(fd, &st) == 0 && st.st_size == 0 && close(fd) == 0);
    join(host, "dir");
    assert(mkdir(host, 0700) == 0 && hook_remove(GUEST "/dir") == 0);
    assert(mkdir(host, 0700) == 0 && hook_rmdir(GUEST "/dir") == 0);
    assert(hook_remove(GUEST "/reopened") == 0);
    assert(hook_remove(GUEST "/reopened") == -1 && errno == ENOENT);
}

static void test_links_stat_time(int dirfd) {
    char target[PATH_MAX], buf[PATH_MAX];
    join(target, "file");
    assert(hook_link(GUEST "/file", GUEST "/hard") == 0);
    assert(hook_symlink(GUEST "/file", GUEST "/absolute") == 0);
    assert(hook_symlinkat("file", dirfd, "relative") == 0);
    assert(hook_symlinkat("/proc/self/cmdline", -1, GUEST "/unmapped") == 0);
    assert(readlinkat(dirfd, "absolute", buf, sizeof(buf)) == (ssize_t) strlen(target));
    assert(memcmp(buf, target, strlen(target)) == 0);
    assert(readlinkat(dirfd, "relative", buf, sizeof(buf)) == 4 && memcmp(buf, "file", 4) == 0);
    assert(readlinkat(dirfd, "unmapped", buf, sizeof(buf)) == (ssize_t) strlen("/proc/self/cmdline"));
    assert(memcmp(buf, "/proc/self/cmdline", strlen("/proc/self/cmdline")) == 0);

    struct stat64 st, original;
    assert(hook_stat64(GUEST "/file", &original) == 0 && original.st_size == 4);
    assert(hook_stat64(GUEST "/hard", &st) == 0 && st.st_ino == original.st_ino);
    assert(hook_stat64(GUEST "/absolute", &st) == 0 && st.st_ino == original.st_ino);
    assert(hook_lstat64(GUEST "/absolute", &st) == 0 && S_ISLNK(st.st_mode));
    assert(hook_fstatat64(dirfd, "relative", &st, AT_SYMLINK_NOFOLLOW) == 0
            && S_ISLNK(st.st_mode));
    assert(hook_fstatat64(-1, GUEST "/absolute", &st, 0) == 0 && st.st_ino == original.st_ino);
#if defined(__ANDROID__)
    struct stat64 by_fd;
    assert(hook_fstatat64(dirfd, "", &by_fd, AT_EMPTY_PATH) == 0 && S_ISDIR(by_fd.st_mode));
    ssize_t n = hook_readlink(GUEST "/absolute", buf, sizeof(buf));
    assert(n == (ssize_t) strlen(GUEST "/file") && memcmp(buf, GUEST "/file", (size_t) n) == 0);
#endif
    int cwd = open(".", O_RDONLY | O_DIRECTORY);
    assert(cwd >= 0 && fchdir(dirfd) == 0);
    assert(hook_fstatat64(AT_FDCWD, "file", &st, 0) == 0 && st.st_ino == original.st_ino);
    assert(fchdir(cwd) == 0 && close(cwd) == 0);

    struct timespec times[2] = {{0, UTIME_OMIT}, {123456789, 7654321}};
    assert(hook_utimensat(dirfd, "relative", times, AT_SYMLINK_NOFOLLOW) == 0);
    assert(hook_fstatat64(dirfd, "relative", &st, AT_SYMLINK_NOFOLLOW) == 0
            && st.st_mtim.tv_sec == times[1].tv_sec);
    assert(hook_utimensat(-1, GUEST "/absolute", times, 0) == 0);
    assert(stat64(target, &original) == 0 && original.st_mtim.tv_sec == times[1].tv_sec);
    assert(hook_truncate(GUEST "/file", 2) == 0 && stat64(target, &st) == 0 && st.st_size == 2);
    const off64_t big = ((off64_t) 1 << 32) + 17;
    assert(hook_truncate64(GUEST "/file", big) == 0);
    assert(hook_stat64(GUEST "/file", &st) == 0 && st.st_size == big);
    assert(hook_truncate(GUEST "/file", 2) == 0);
    assert(hook_remove(GUEST "/absolute") == 0);
    assert(hook_remove(GUEST "/relative") == 0);
    assert(hook_remove(GUEST "/unmapped") == 0);
    assert(hook_remove(GUEST "/hard") == 0);
}

static int fifo_filter(const struct dirent *entry) {
    return strcmp(entry->d_name, "fifo") == 0;
}

static void test_other_path_calls(void) {
    struct statfs fs;
    struct statvfs vfs;
    assert(hook_statfs(GUEST, &fs) == 0 && fs.f_bsize > 0);
    assert(hook_statvfs(GUEST, &vfs) == 0 && vfs.f_bsize > 0);

    const struct utimbuf seconds = {123456788, 123456789};
    assert(hook_utime(GUEST "/file", &seconds) == 0);
    struct stat64 st;
    assert(hook_stat64(GUEST "/file", &st) == 0 && st.st_mtim.tv_sec == seconds.modtime);
    const struct timeval micros[2] = {{123456788, 0}, {123456790, 0}};
    assert(hook_utimes(GUEST "/file", micros) == 0);
    assert(hook_stat64(GUEST "/file", &st) == 0 && st.st_mtim.tv_sec == micros[1].tv_sec);

    assert(hook_mkfifo(GUEST "/fifo", 0600) == 0);
    assert(hook_lstat64(GUEST "/fifo", &st) == 0 && S_ISFIFO(st.st_mode));
    struct dirent **entries = NULL;
    assert(hook_scandir(GUEST, &entries, fifo_filter, NULL) == 1);
    assert(strcmp(entries[0]->d_name, "fifo") == 0);
    free(entries[0]);
    free(entries);
    assert(hook_remove(GUEST "/fifo") == 0);

#if !defined(__APPLE__)
    int fd = inotify_init1(IN_CLOEXEC);
    assert(fd >= 0 && hook_inotify_add_watch(fd, GUEST, IN_CREATE | IN_ONLYDIR) >= 0);
    assert(close(fd) == 0);
#endif
}

static void test_temp(void) {
    static const char prototype[] = GUEST "/temp-XXXXXX";
    struct {
        char value[sizeof(prototype)];
        unsigned char after[16];
    } x;
    for (int directory = 0; directory < 2; ++directory) {
        memcpy(x.value, prototype, sizeof(prototype));
        memset(x.after, 0xa5, sizeof(x.after));
        int fd = -1;
        if (directory) assert(hook_mkdtemp(x.value) == x.value);
        else assert((fd = hook_mkstemp(x.value)) >= 0);
        assert(memcmp(x.value, prototype, sizeof(x.value) - 7) == 0);
        assert(memcmp(x.value + sizeof(x.value) - 7, "XXXXXX", 6) != 0);
        assert(x.value[sizeof(x.value) - 1] == '\0');
        for (size_t i = 0; i < sizeof(x.after); ++i) assert(x.after[i] == 0xa5);
        struct stat64 st;
        struct stat opened;
        assert(hook_stat64(x.value, &st) == 0);
        if (directory) assert(S_ISDIR(st.st_mode));
        else assert(fstat(fd, &opened) == 0
                    && S_ISREG(st.st_mode) && st.st_ino == opened.st_ino && close(fd) == 0);
        assert(hook_remove(x.value) == 0);
    }
    char missing[] = GUEST "/missing/temp-XXXXXX";
    assert(hook_mkstemp(missing) == -1 && errno == ENOENT);
    assert(strcmp(missing, GUEST "/missing/temp-XXXXXX") == 0);
    assert(hook_mkdtemp(missing) == NULL && errno == ENOENT);
    assert(strcmp(missing, GUEST "/missing/temp-XXXXXX") == 0);
    char excess[] = GUEST "/temp-XXXXXXX";
    assert(hook_mkdtemp(excess) == NULL && errno == EINVAL);
    assert(hook_mkstemp(excess) == -1 && errno == EINVAL);
    assert(strcmp(excess, GUEST "/temp-XXXXXXX") == 0);
    char too_long[PATH_MAX];
    memcpy(too_long, GUEST "/", sizeof(GUEST "/") - 1);
    memset(too_long + sizeof(GUEST "/") - 1, 'z', sizeof(too_long) - sizeof(GUEST "/") - 6);
    memcpy(too_long + sizeof(too_long) - 7, "XXXXXX", 7);
    assert(hook_mkstemp(too_long) == -1 && errno == ENAMETOOLONG);
    assert(hook_mkdtemp(too_long) == NULL && errno == ENAMETOOLONG);
}

static void test_dcl(int dirfd) {
    assert(mkdirat(dirfd, "code_cache", 0700) == 0);
    int fd = hook_creat(GUEST "/dcl-stage", 0600);
    assert(fd >= 0 && write(fd, "dex", 3) == 3 && close(fd) == 0);
#if defined(__ANDROID__)
    assert(hook_rename(GUEST "/dcl-stage", GUEST "/code_cache/sealed.dex") == 0);
#else
    assert(renameat(dirfd, "dcl-stage", dirfd, "code_cache/sealed.dex") == 0);
    assert(fchmodat(dirfd, "code_cache/sealed.dex", 0444, 0) == 0);
#endif
    assert(hook_symlink(GUEST "/code_cache/sealed.dex", GUEST "/alias") == 0);
    assert(hook_chmod(GUEST "/file", 0640) == 0);
    assert(hook_chmod(GUEST "/code_cache/sealed.dex", 0444) == 0);
    assert(hook_chmod(GUEST "/code_cache/sealed.dex", 0400) == -1 && errno == EACCES);
    assert(hook_chmod(GUEST "/alias", 0644) == -1 && errno == EACCES);
    assert(hook_fchmodat(dirfd, "alias", 0644, 0) == -1 && errno == EACCES);
    assert(hook_truncate(GUEST "/alias", 0) == -1 && errno == EACCES);
    assert(hook_link(GUEST "/code_cache/sealed.dex", GUEST "/sealed-alias") == -1 && errno == EPERM);
    assert((fd = openat(dirfd, "alias", O_RDONLY)) >= 0);
    assert(hook_fchmod(fd, 0644) == -1 && errno == EACCES);
    if (geteuid() != 0) {
        assert(hook_fopen(GUEST "/alias", "w") == NULL && errno == EACCES);
        assert(hook_creat(GUEST "/alias", 0600) == -1 && errno == EACCES);
        FILE *f = hook_fopen(GUEST "/file", "r");
        assert(f && hook_freopen(GUEST "/alias", "w", f) == NULL && errno == EACCES);
    }
    struct stat st;
    assert(fstat(fd, &st) == 0 && st.st_size == 3 && (st.st_mode & 07777) == 0444 && close(fd) == 0);
    assert(hook_remove(GUEST "/alias") == 0);
    assert(hook_remove(GUEST "/code_cache/sealed.dex") == 0);
    assert(hook_rmdir(GUEST "/code_cache") == 0);
}

static void test_external_aliases(void) {
    char mapped[PATH_MAX], expected[PATH_MAX];
    configure_external_paths("example.guest", 12);
    join(expected, "ext/files/data");
    assert(map_guest_path("/storage/emulated/12/Android/data/example.guest/files/data",
                          mapped, sizeof(mapped), NULL) == 1 && strcmp(mapped, expected) == 0);
    assert(map_guest_path("/sdcard/Android/obb/example.guest/files/data",
                          mapped, sizeof(mapped), NULL) == 1 && strcmp(mapped, expected) == 0);
    strcpy(mapped, "/sdcard/Android/obb/example.guest/files/data");
    assert(seccomp_path_rewrite(mapped, mapped, sizeof(mapped)) == 1
           && strcmp(mapped, expected) == 0);
    strcpy(mapped, "/proc/self/maps");
    assert(seccomp_path_rewrite(mapped, mapped, sizeof(mapped)) == 0
           && strcmp(mapped, "/proc/self/maps") == 0);
    join(expected, "ext_media");
    assert(map_guest_path("/mnt/user/12/primary/Android/media/example.guest",
                          mapped, sizeof(mapped), NULL) == 1 && strcmp(mapped, expected) == 0);
    assert(map_guest_path("/storage/self/primary/Android/media/example.guest",
                          mapped, sizeof(mapped), NULL) == 1 && strcmp(mapped, expected) == 0);
    assert(map_guest_path("/storage/emulated/13/Android/data/example.guest",
                          mapped, sizeof(mapped), NULL) == 0);
    assert(map_guest_path("/storage/emulated/12/Android/data/example.guest.other",
                          mapped, sizeof(mapped), NULL) == 0);
}

int main(int argc, char **argv) {
    char host[PATH_MAX];
    assert(argc == 2 && realpath(argv[1], host) != NULL);
    assert(strlen(host) > strlen(GUEST) && strlen(host) < sizeof(g_host_root));
    strcpy(g_host_root, host);
    strcpy(g_prefix_data, GUEST);
    strcpy(g_guest_canonical, GUEST);
    strcpy(g_cmdline_path, host);
    real_fchmodat = fchmodat;
    __atomic_store_n(&g_enabled, 1, __ATOMIC_RELEASE);
    int dirfd = open(g_host_root, O_RDONLY | O_DIRECTORY);
    assert(dirfd >= 0);
    test_stdio_and_remove();
    test_links_stat_time(dirfd);
    test_other_path_calls();
    test_temp();
    test_dcl(dirfd);
    test_external_aliases();
    assert(hook_remove(GUEST "/file") == 0 && close(dirfd) == 0);
    puts("PASS io_hook stdio/remove, links/stat/time/truncate, temp canaries, DCL");
    return 0;
}
