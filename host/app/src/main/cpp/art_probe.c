/* 只读 ArtMethod 布局探测：把 jmethodID 前 64 字节里的指针值与
 * /proc/self/maps 的可执行区间比对，报告疑似 entry 偏移。 */
#define _GNU_SOURCE
#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <sys/uio.h>

typedef struct {
    uintptr_t start, end;
} exec_range;

static int load_exec_ranges(exec_range *out, int cap) {
    int fd = (int) syscall(SYS_openat, AT_FDCWD, "/proc/self/maps", O_RDONLY | O_CLOEXEC);
    if (fd < 0) return -1;
    static char buf[1 << 20];
    size_t off = 0;
    for (;;) {
        if (off + 1 >= sizeof(buf)) break;
        ssize_t n = read(fd, buf + off, sizeof(buf) - 1 - off);
        if (n <= 0) break;
        off += (size_t) n;
    }
    close(fd);
    if (off == 0) return -1;
    buf[off] = '\0';
    int count = 0;
    char *line = buf;
    while (line != NULL && *line != '\0' && count < cap) {
        char *nl = strchr(line, '\n');
        if (nl != NULL) *nl = '\0';
        unsigned long s = 0, e = 0;
        char perms[8] = {0};
        if (sscanf(line, "%lx-%lx %7s", &s, &e, perms) == 3 && strchr(perms, 'x') != NULL) {
            out[count].start = (uintptr_t) s;
            out[count].end = (uintptr_t) e;
            count++;
        }
        line = nl != NULL ? nl + 1 : NULL;
    }
    return count;
}

/* 返回 exec 区间内指针个数；offsets/vals 最多 cap 项。 */
int container_art_probe(void *method, int *offsets, unsigned long *vals, int cap) {
    if (method == NULL) return -1;
    /* 先安全读：process_vm_readv 失败返回 EFAULT 而不是 SIGSEGV。 */
    uintptr_t words[8];
    struct iovec local = {words, sizeof(words)};
    struct iovec remote = {method, sizeof(words)};
    ssize_t got = process_vm_readv(getpid(), &local, 1, &remote, 1, 0);
    if (got != (ssize_t) sizeof(words)) return -3;
    exec_range ranges[256];
    int n = load_exec_ranges(ranges, 256);
    if (n <= 0) return -2;
    int found = 0;
    for (int i = 0; i < 8 && found < cap; i++) {
        uintptr_t v = words[i];
        if (v < 0x1000) continue;
        for (int r = 0; r < n; r++) {
            if (v >= ranges[r].start && v < ranges[r].end) {
                offsets[found] = i;
                vals[found] = (unsigned long) v;
                found++;
                break;
            }
        }
    }
    return found;
}

static int safe_words(void *method, uintptr_t *words) {
    if (method == NULL) return 0;
    struct iovec local = {words, 8 * sizeof(uintptr_t)};
    struct iovec remote = {method, 8 * sizeof(uintptr_t)};
    ssize_t got = process_vm_readv(getpid(), &local, 1, &remote, 1, 0);
    return got == (ssize_t) (8 * sizeof(uintptr_t));
}

int container_art_probe_pair(void *cold, void *hot, int *entry_off,
                             unsigned long *cold_v, unsigned long *hot_v, int cap) {
    uintptr_t a[8], b[8];
    if (!safe_words(cold, a) || !safe_words(hot, b)) return -1;
    exec_range ranges[256];
    int n = load_exec_ranges(ranges, 256);
    if (n <= 0) return -2;
    int in_exec_a[8] = {0}, in_exec_b[8] = {0};
    for (int i = 0; i < 8; i++) {
        for (int r = 0; r < n; r++) {
            if (a[i] >= ranges[r].start && a[i] < ranges[r].end) in_exec_a[i] = 1;
            if (b[i] >= ranges[r].start && b[i] < ranges[r].end) in_exec_b[i] = 1;
        }
    }
    *entry_off = -1;
    int found = 0;
    for (int i = 0; i < 8 && found < cap; i++) {
        if (in_exec_a[i] && in_exec_b[i]) {
            cold_v[found] = (unsigned long) a[i];
            hot_v[found] = (unsigned long) b[i];
            if (*entry_off < 0 && a[i] != b[i]) *entry_off = i;
            found++;
        }
    }
    return found;
}

int container_art_probe_compare(void *native_m, void *java_m, int *offsets,
                                unsigned long *nv, unsigned long *jv, int cap) {
    uintptr_t a[8], b[8];
    if (!safe_words(native_m, a) || !safe_words(java_m, b)) return -1;
    exec_range ranges[256];
    int n = load_exec_ranges(ranges, 256);
    if (n <= 0) return -2;
    int found = 0;
    for (int i = 0; i < 8 && found < cap; i++) {
        int ea = 0, eb = 0;
        for (int r = 0; r < n; r++) {
            if (a[i] >= ranges[r].start && a[i] < ranges[r].end) ea = 1;
            if (b[i] >= ranges[r].start && b[i] < ranges[r].end) eb = 1;
        }
        if (ea || eb) {
            offsets[found] = i * 8 + (ea ? 1000 : 0) + (eb ? 2000 : 0);
            nv[found] = (unsigned long) a[i];
            jv[found] = (unsigned long) b[i];
            found++;
        }
    }
    return found;
}

/* 实测 API36：quick entry 位于 ArtMethod+56。安装前先安全读并确认落在
 * 可执行区间，否则拒绝写入，避免把非法值当入口。 */
#define ART_QUICK_ENTRY_OFF 56
static void *g_art_saved_entry;

static int write_word(void *addr, uintptr_t value) {
    struct iovec local = {&value, sizeof(value)};
    struct iovec remote = {addr, sizeof(value)};
    return process_vm_writev(getpid(), &local, 1, &remote, 1, 0) == (ssize_t) sizeof(value);
}

static int read_word(void *addr, uintptr_t *value) {
    struct iovec local = {value, sizeof(*value)};
    struct iovec remote = {addr, sizeof(*value)};
    return process_vm_readv(getpid(), &local, 1, &remote, 1, 0) == (ssize_t) sizeof(*value);
}

static int in_exec(uintptr_t v) {
    exec_range ranges[256];
    int n = load_exec_ranges(ranges, 256);
    for (int i = 0; i < n; i++) {
        if (v >= ranges[i].start && v < ranges[i].end) return 1;
    }
    return 0;
}

int container_art_java_hook_at(void *method, void *replacement, int install, int offset) {
    if (method == NULL) return -1;
    unsigned char *slot = (unsigned char *) method + offset;
    uintptr_t old;
    if (!read_word(slot, &old)) return -2;
    if (install) {
        if (!in_exec(old)) return -3;
        g_art_saved_entry = (void *) old;
        return write_word(slot, (uintptr_t) replacement) ? 1 : -4;
    }
    if (g_art_saved_entry == NULL) return -5;
    int ok = write_word(slot, (uintptr_t) g_art_saved_entry);
    g_art_saved_entry = NULL;
    return ok ? 1 : -6;
}
