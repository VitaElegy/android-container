#include <dirent.h>
#include <sys/mman.h>
#include <errno.h>
#include <limits.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#include <sys/syscall.h>
#include <unistd.h>
#include <time.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <link.h>
#include <fcntl.h>
#include <dlfcn.h>
#include <sys/stat.h>
#include <unistd.h>

extern int statx(int dirfd, const char *pathname, int flags, unsigned int mask, void *buf);
extern int renameat2(int olddirfd, const char *oldpath, int newdirfd,
                     const char *newpath, unsigned int flags);

/*
 * 独立的“客体 native 库”样本：通过 PLT 调用 libc。
 * 容器 hook 安装后，它的 GOT 槽位应被替换，路径被重定向。
 */
int ht_open(const char *path) {
    return open(path, O_CREAT | O_RDWR, 0600);
}

int ht_stat(const char *path, struct stat *st) {
    return stat(path, st);
}

int ht_mkdir(const char *path) {
    return mkdir(path, 0700);
}

int ht_fchmodat(const char *path) {
    return fchmodat(AT_FDCWD, path, 0600, 0);
}

int ht_statx(const char *path, void *buf) {
    return statx(AT_FDCWD, path, 0, 0x7ffu, buf);
}

int ht_renameat2(const char *from, const char *to) {
    return renameat2(AT_FDCWD, from, AT_FDCWD, to, 0);
}

int ht_opendir(const char *path) {
    DIR *d = opendir(path);
    if (d == NULL) {
        return -1;
    }
    closedir(d);
    return 0;
}

ssize_t ht_readlink(const char *path, char *buf, size_t size) {
    return readlink(path, buf, size);
}

int ht_chdir(const char *path) {
    return chdir(path);
}

char *ht_getcwd(char *buf, size_t size) {
    return getcwd(buf, size);
}

int ht_getcwd_ret(char *buf, size_t size) {
    return getcwd(buf, size) == buf ? 1 : 0;
}

int ht_getcwd_small(void) {
    char small[2];
    errno = 0;
    char *r = getcwd(small, sizeof(small));
    return (r == NULL && errno == ERANGE) ? 1 : 0;
}

int ht_getcwd_exact(const char *expected) {
    char buf[PATH_MAX];
    size_t n = strlen(expected) + 1;
    errno = 0;
    char *r = getcwd(buf, n);
    return (r == buf && strcmp(buf, expected) == 0) ? 1 : 0;
}

int ht_getcwd_under(const char *expected) {
    char buf[PATH_MAX];
    size_t n = strlen(expected);
    errno = 0;
    char *r = getcwd(buf, n);
    return (r == NULL && errno == ERANGE) ? 1 : 0;
}

int ht_realpath_ok(const char *path, const char *prefix) {
    char buf[PATH_MAX];
    char *r = realpath(path, buf);
    return (r == buf && strncmp(buf, prefix, strlen(prefix)) == 0) ? 1 : 0;
}

int ht_getcwd_chk_ok(const char *expected) {
    char buf[PATH_MAX];
    char *r = __getcwd_chk(buf, sizeof(buf), sizeof(buf));
    return (r == buf && strcmp(buf, expected) == 0) ? 1 : 0;
}

int ht_readlink_chk_ok(void) {
    char buf[PATH_MAX];
    ssize_t n = __readlink_chk("/proc/self/exe", buf, sizeof(buf), sizeof(buf));
    return n > 0 ? 1 : 0;
}

int ht_readlinkat_chk_ok(void) {
    char buf[PATH_MAX];
    ssize_t n = __readlinkat_chk(AT_FDCWD, "/proc/self/exe", buf, sizeof(buf), sizeof(buf));
    return n > 0 ? 1 : 0;
}

int ht_open_2_bad(void) {
    __open_2("/data/local/tmp/container_fortify", O_CREAT);
    return 0;
}

int ht_openat_2_bad(void) {
    __openat_2(AT_FDCWD, "/data/local/tmp/container_fortify", O_CREAT);
    return 0;
}

int ht_readlinkat_chk_bad(void) {
    char buf[8];
    __readlinkat_chk(AT_FDCWD, "/", buf, sizeof(buf), 1);
    return 0;
}

int ht_getcwd_chk_bad(void) {
    char buf[8];
    __getcwd_chk(buf, sizeof(buf), 1);
    return 0;
}

int ht_readlink_chk_bad(void) {
    char buf[8];
    __readlink_chk("/", buf, sizeof(buf), 1);
    return 0;
}




int ht_getcwd_null0(const char *expected) {
    char *p = getcwd(NULL, 0);
    if (p == NULL) return 0;
    int ok = strcmp(p, expected) == 0;
    free(p);
    return ok;
}

int ht_getcwd_null_exact(const char *expected) {
    char *p = getcwd(NULL, strlen(expected) + 1);
    if (p == NULL) return 0;
    int ok = strcmp(p, expected) == 0;
    free(p);
    return ok;
}

int ht_getcwd_null_small(const char *expected) {
    errno = 0;
    char *p = getcwd(NULL, strlen(expected));
    if (p != NULL) { free(p); return 0; }
    return errno == ERANGE ? 1 : 0;
}

int ht_readlinkat_exact(const char *dir, const char *rel, const char *expected) {
    int fd = open(dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return -1;
    char buf[PATH_MAX];
    memset(buf, 0x7f, sizeof(buf));
    size_t cap = 256;
    ssize_t n = __readlinkat_chk(fd, rel, buf, cap, cap);
    int ok = (n == (ssize_t) strlen(expected)
              && memcmp(buf, expected, (size_t) n) == 0
              && (unsigned char) buf[n] == 0x7f) ? 1 : 0;
    close(fd);
    return ok;
}

int ht_readlinkat_efault(void) {
    errno = 0;
    ssize_t n = readlinkat(AT_FDCWD, "/proc/self/exe", NULL, 16);
    return (n == -1 && errno == EFAULT) ? 1 : 0;
}

int ht_readlink_efault(void) {
    long pg = sysconf(_SC_PAGESIZE);
    void *p = mmap(NULL, (size_t) pg, PROT_NONE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (p == MAP_FAILED) return 0;
    errno = 0;
    ssize_t n = readlink("/proc/self/exe", (char *) p, 16);
    int ok = (n == -1 && errno == EFAULT) ? 1 : 0;
    munmap(p, (size_t) pg);
    return ok;
}

int ht_readlinkat_trunc(const char *dir) {
    int fd = open(dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return 0;
    char buf[16];
    memset(buf, 0x7f, sizeof(buf));
    ssize_t n = readlinkat(fd, "link_probe", buf, 6);
    int ok = (n == 6 && (unsigned char) buf[6] == 0x7f) ? 1 : 0;
    close(fd);
    return ok;
}


int ht_readlinkat_long(const char *dir) {
    int fd = open(dir, O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0) return 0;
    char full[4096];
    ssize_t fn = readlinkat(fd, "link_long", full, sizeof(full) - 1);
    if (fn < 3900) { close(fd); return 0; }
    char buf[300];
    memset(buf, 0x7f, sizeof(buf));
    ssize_t n = readlinkat(fd, "link_long", buf, 256);
    int ok = (n == 256 && (unsigned char) buf[256] == 0x7f) ? 1 : 0;
    close(fd);
    return ok;
}

/* /proc 虚拟视图探针：必须经 PLT 走到容器的 open/read/readlink。 */
int ht_open_ro(const char *path) {
    return open(path, O_RDONLY | O_CLOEXEC);
}

int ht_read_file(const char *path, char *buf, size_t cap) {
    int fd = open(path, O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    size_t off = 0;
    for (;;) {
        if (off >= cap) break;
        ssize_t n = read(fd, buf + off, cap - off);
        if (n < 0) {
            close(fd);
            return -1;
        }
        if (n == 0) break;
        off += (size_t) n;
    }
    close(fd);
    return (int) off;
}

static int phdr_count(struct dl_phdr_info *info, size_t size, void *data) {
    (void) size;
    int *hits = (int *) data;
    if (info->dlpi_name != NULL && strstr(info->dlpi_name, "com.elegy.container") != NULL) {
        (*hits)++;
    }
    return 0;
}

int ht_iterate_host_prefix(void) {
    int hits = 0;
    dl_iterate_phdr(phdr_count, &hits);
    return hits;
}

extern int __system_property_get(const char *name, char *value);

int ht_getprop(const char *name, char *value) {
    return __system_property_get(name, value);
}

long long ht_clock_ns(int id) {
    struct timespec ts;
    if (clock_gettime((clockid_t) id, &ts) != 0) return -1;
    return (long long) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}
