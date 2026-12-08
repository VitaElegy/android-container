/* /proc 虚拟视图（见 docs/14 §2.3）。
 *
 * 只做"把宿主路径换成客体路径"的逐行重写，不伪造 perms、不增删段。
 * 可移植部分不分配堆内存：16 KiB 读取块 + 8 KiB 行缓冲 + 调用方 sink。
 */
#include "proc_view.h"

#include <stdio.h>
#include <string.h>
#include <unistd.h>

static size_t cpy(char *dst, size_t cap, const char *src) {
    if (cap == 0) return 0;
    size_t n = strlen(src);
    if (n >= cap) n = cap - 1;
    memcpy(dst, src, n);
    dst[n] = '\0';
    return n;
}

static int has_prefix(const char *s, const char *p) {
    size_t n = strlen(p);
    return n > 0 && strncmp(s, p, n) == 0;
}

/* 目录前缀必须以 '/' 或结尾收束，避免 pkg 是另一个 pkg 的前缀时误命中。 */
static int has_dir_prefix(const char *s, const char *p) {
    size_t n = strlen(p);
    if (n == 0 || strncmp(s, p, n) != 0) return 0;
    return s[n] == '\0' || s[n] == '/';
}

static int is_digit(char c) {
    return c >= '0' && c <= '9';
}

/* /proc/self/task/<tid>/maps 与 /proc/<pid>/task/<tid>/maps 的数字段校验。 */
static int match_digits_then(const char *p, const char *suffix) {
    if (!is_digit(*p)) return 0;
    while (is_digit(*p)) p++;
    return strcmp(p, suffix) == 0;
}

static int kind_of_suffix(const char *suffix) {
    if (strcmp(suffix, "/maps") == 0) return PROC_VIEW_MAPS;
    if (strcmp(suffix, "/mounts") == 0) return PROC_VIEW_MOUNTS;
    if (strcmp(suffix, "/mountinfo") == 0) return PROC_VIEW_MOUNTINFO;
    return PROC_VIEW_NONE;
}

int proc_view_kind_for(const char *path, long pid) {
    if (path == NULL || path[0] != '/') return PROC_VIEW_NONE;
    char self[64];
    snprintf(self, sizeof(self), "/proc/%ld", pid);

    const char *rest = NULL;
    if (has_prefix(path, self)) rest = path + strlen(self);
    else if (has_prefix(path, "/proc/self")) rest = path + strlen("/proc/self");
    else if (has_prefix(path, "/proc/thread-self")) rest = path + strlen("/proc/thread-self");
    else return PROC_VIEW_NONE;

    int kind = kind_of_suffix(rest);
    if (kind != PROC_VIEW_NONE) return kind;

    /* /proc/<pid|self>/task/<tid>/{maps,mounts,mountinfo} */
    if (has_prefix(rest, "/task/")) {
        const char *tid = rest + strlen("/task/");
        if (match_digits_then(tid, "/maps")) return PROC_VIEW_MAPS;
        if (match_digits_then(tid, "/mounts")) return PROC_VIEW_MOUNTS;
        if (match_digits_then(tid, "/mountinfo")) return PROC_VIEW_MOUNTINFO;
    }
    return PROC_VIEW_NONE;
}

int proc_view_kind(const char *path) {
    return proc_view_kind_for(path, (long) getpid());
}

static void hash_token(const char *s, char out[23]) {
    unsigned long long h = 1469598103934665603ULL;
    for (; *s != '\0'; s++) {
        h ^= (unsigned char) *s;
        h *= 1099511628211ULL;
    }
    static const char alphabet[] = "0123456789abcdefghijklmnopqrstuvwxyz";
    for (int i = 21; i >= 0; i--) {
        out[i] = alphabet[h % 36];
        h /= 36;
    }
    out[22] = '\0';
}

static proc_view_rules g_rules;

int proc_view_configure(const char *host_root, const char *host_root_alias,
                        const char *guest_canonical, const char *guest_pkg) {
    if (host_root == NULL || guest_canonical == NULL || guest_pkg == NULL) return -1;
    memset(&g_rules, 0, sizeof(g_rules));
    cpy(g_rules.host_root, sizeof(g_rules.host_root), host_root);
    cpy(g_rules.host_root_alias, sizeof(g_rules.host_root_alias),
        host_root_alias != NULL ? host_root_alias : "");
    cpy(g_rules.guest_canonical, sizeof(g_rules.guest_canonical), guest_canonical);
    cpy(g_rules.guest_pkg, sizeof(g_rules.guest_pkg), guest_pkg);

    cpy(g_rules.host_data, sizeof(g_rules.host_data), host_root);
    char *guests = strstr(g_rules.host_data, "/guests/");
    if (guests != NULL) *guests = '\0';
    const char *slash = strrchr(g_rules.host_data, '/');
    if (slash != NULL && slash[1] != '\0') {
        cpy(g_rules.host_pkg, sizeof(g_rules.host_pkg), slash + 1);
    }

    char h1[23];
    char h2[23];
    hash_token(guest_pkg, h1);
    hash_token(guest_canonical, h2);
    snprintf(g_rules.guest_apk_dir, sizeof(g_rules.guest_apk_dir),
             "/data/app/~~%s/%s-%s", h1, guest_pkg, h2);
    return 0;
}

const proc_view_rules *proc_view_current(void) {
    return &g_rules;
}

/* path 去掉尾部 " (deleted)"，返回主体长度；内核会给已删除映射加这个后缀。 */
static size_t strip_deleted(const char *path, size_t len, int *deleted) {
    static const char suffix[] = " (deleted)";
    size_t n = sizeof(suffix) - 1;
    *deleted = 0;
    if (len > n && memcmp(path + len - n, suffix, n) == 0) {
        *deleted = 1;
        return len - n;
    }
    return len;
}

static const char *apk_relative(const char *path, const char *host_pkg, char *needle,
                                size_t needle_size) {
    snprintf(needle, needle_size, "/%s-", host_pkg);
    const char *p = strstr(path, needle);
    if (p == NULL) return NULL;
    p += strlen(needle);
    const char *slash = strchr(p, '/');
    return slash != NULL ? slash + 1 : NULL;
}

/* 把 maps 行尾的路径重写成客体视角；返回新长度，-1 表示放不下。 */
static long rewrite_path(const char *path, size_t len, char *out, size_t cap,
                         const proc_view_rules *r) {
    int deleted = 0;
    size_t core = strip_deleted(path, len, &deleted);

    char tmp[PROC_VIEW_LINE_MAX];
    if (core >= sizeof(tmp)) return -1;
    memcpy(tmp, path, core);
    tmp[core] = '\0';

    const char *rest = NULL;
    size_t base = 0;
    if (has_dir_prefix(tmp, r->host_root)) {
        rest = tmp + strlen(r->host_root);
        base = strlen(r->guest_canonical);
    } else if (has_dir_prefix(tmp, r->host_root_alias)) {
        rest = tmp + strlen(r->host_root_alias);
        base = strlen(r->guest_canonical);
    } else if (has_dir_prefix(tmp, r->host_data)) {
        rest = tmp + strlen(r->host_data);
        base = strlen(r->guest_canonical);
    }

    char rebuilt[PROC_VIEW_LINE_MAX];
    size_t used = 0;
    if (rest != NULL) {
        size_t tail_n = strlen(rest);
        if (base + tail_n + 1 > sizeof(rebuilt)) return -1;
        memcpy(rebuilt, r->guest_canonical, base);
        memcpy(rebuilt + base, rest, tail_n + 1);
        used = base + tail_n;
    } else if (has_prefix(tmp, "/data/app/") && r->host_pkg[0] != '\0') {
        char needle[300];
        const char *rel = apk_relative(tmp, r->host_pkg, needle, sizeof(needle));
        if (rel == NULL) return -1;
        int n = snprintf(rebuilt, sizeof(rebuilt), "%s/%s", r->guest_apk_dir, rel);
        if (n < 0 || (size_t) n >= sizeof(rebuilt)) return -1;
        used = (size_t) n;
    } else {
        if (core + 1 > sizeof(rebuilt)) return -1;
        memcpy(rebuilt, tmp, core + 1);
        used = core;
    }

    if (deleted) {
        static const char dsuffix[] = " (deleted)";
        size_t n = sizeof(dsuffix) - 1;
        if (used + n + 1 > sizeof(rebuilt)) return -1;
        memcpy(rebuilt + used, dsuffix, n + 1);
        used += n;
    }
    if (used + 1 > cap) return -1;
    memcpy(out, rebuilt, used + 1);
    return (long) used;
}

int proc_view_rewrite_path(const char *path, char *out, size_t cap) {
    if (path == NULL || out == NULL || cap == 0 || path[0] != '/') return 0;
    long n = rewrite_path(path, strlen(path), out, cap, &g_rules);
    return n >= 0 && strcmp(out, path) != 0;
}

static int replace_all(char *dst, size_t cap, const char *src, const char *needle,
                       const char *repl) {
    size_t nlen = strlen(needle);
    size_t rlen = strlen(repl);
    size_t o = 0;
    const char *p = src;
    if (cap == 0) return -1;
    while (*p != '\0') {
        const char *hit = nlen > 0 ? strstr(p, needle) : NULL;
        if (hit == NULL) {
            size_t tail = strlen(p);
            if (o + tail + 1 > cap) return -1;
            memcpy(dst + o, p, tail + 1);
            return 0;
        }
        size_t chunk = (size_t) (hit - p);
        if (o + chunk + rlen + 1 > cap) return -1;
        memcpy(dst + o, p, chunk);
        o += chunk;
        memcpy(dst + o, repl, rlen);
        o += rlen;
        p = hit + nlen;
    }
    dst[o] = '\0';
    return 0;
}

static long rewrite_line(int kind, const char *line, size_t len, char *out, size_t cap,
                         const proc_view_rules *r) {
    if (kind == PROC_VIEW_MAPS) {
        /* 段行：5 个字段后是路径；只有以 '/' 开头才可能是宿主路径。 */
        size_t spaces = 0;
        size_t i = 0;
        for (; i < len && spaces < 5; i++) {
            if (line[i] == ' ') spaces++;
        }
        while (i < len && line[i] == ' ') i++;
        if (spaces < 5 || i >= len || line[i] != '/') {
            if (len + 1 > cap) return -1;
            memcpy(out, line, len);
            out[len] = '\0';
            return (long) len;
        }
        size_t head = i;
        long tail = rewrite_path(line + head, len - head, out + head, cap - head, r);
        if (tail < 0) return -1;
        memcpy(out, line, head);
        return (long) (head + (size_t) tail);
    }

    char a[PROC_VIEW_LINE_MAX];
    char b[PROC_VIEW_LINE_MAX];
    if (len >= sizeof(a)) return -1;
    memcpy(a, line, len);
    a[len] = '\0';

    const char *cur = a;
    if (r->host_root[0] != '\0') {
        if (replace_all(b, sizeof(b), cur, r->host_root, r->guest_canonical) != 0) return -1;
        cur = b;
    }
    if (r->host_root_alias[0] != '\0') {
        if (replace_all(a, sizeof(a), cur, r->host_root_alias, r->guest_canonical) != 0) return -1;
        cur = a;
    }
    if (r->host_data[0] != '\0') {
        if (replace_all(b, sizeof(b), cur, r->host_data, r->guest_canonical) != 0) return -1;
        cur = b;
    }
    size_t used = strlen(cur);
    if (used + 1 > cap) return -1;
    memcpy(out, cur, used + 1);
    return (long) used;
}

int proc_view_pump(int kind, proc_view_source source, void *source_ctx,
                   const proc_view_rules *rules, proc_view_sink sink, void *sink_ctx) {
    if (kind == PROC_VIEW_NONE || source == NULL || rules == NULL || sink == NULL) {
        return -1;
    }
    char chunk[16384];
    char line[PROC_VIEW_LINE_MAX];
    char rewritten[PROC_VIEW_LINE_MAX];
    size_t line_len = 0;

    for (;;) {
        long got = source(source_ctx, chunk, sizeof(chunk));
        if (got < 0) return -1;
        if (got == 0) break;
        for (long i = 0; i < got; i++) {
            char c = chunk[i];
            if (c == '\n') {
                long n = rewrite_line(kind, line, line_len, rewritten, sizeof(rewritten), rules);
                if (n < 0) return -1;
                if (sink(sink_ctx, rewritten, (size_t) n) != 0) return -1;
                if (sink(sink_ctx, "\n", 1) != 0) return -1;
                line_len = 0;
                continue;
            }
            if (line_len + 1 >= sizeof(line)) return -1;
            line[line_len++] = c;
        }
    }
    if (line_len > 0) {
        long n = rewrite_line(kind, line, line_len, rewritten, sizeof(rewritten), rules);
        if (n < 0) return -1;
        if (sink(sink_ctx, rewritten, (size_t) n) != 0) return -1;
    }
    return 0;
}

typedef struct {
    const char *data;
    size_t size;
    size_t off;
} string_source;

static long string_read(void *ctx, char *buf, size_t cap) {
    string_source *s = (string_source *) ctx;
    size_t left = s->size - s->off;
    if (left == 0) return 0;
    size_t n = left < cap ? left : cap;
    memcpy(buf, s->data + s->off, n);
    s->off += n;
    return (long) n;
}

int proc_view_stream(int kind, const char *in, size_t in_len,
                     const proc_view_rules *rules, proc_view_sink sink, void *ctx) {
    string_source s = {in, in_len, 0};
    return proc_view_pump(kind, string_read, &s, rules, sink, ctx);
}

#ifdef __ANDROID__

#include <errno.h>
#include <fcntl.h>
#include <pthread.h>
#include <android/log.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <unistd.h>

#ifndef MFD_CLOEXEC
#define MFD_CLOEXEC 0x0001U
#endif

#define PROC_VIEW_FD_SLOTS 8

typedef struct {
    int fd;
    int kind;
    dev_t dev;
    ino_t ino;
} proc_fd_slot;

static proc_fd_slot g_slots[PROC_VIEW_FD_SLOTS];
static unsigned g_rotate;
static pthread_mutex_t g_slot_mu = PTHREAD_MUTEX_INITIALIZER;

static const char *kind_label(int kind) {
    switch (kind) {
        case PROC_VIEW_MAPS: return "/proc/self/maps";
        case PROC_VIEW_MOUNTS: return "/proc/self/mounts";
        case PROC_VIEW_MOUNTINFO: return "/proc/self/mountinfo";
        default: return NULL;
    }
}

static void track_fd(int fd, int kind) {
    struct stat st;
    if (fstat(fd, &st) != 0) return;
    pthread_mutex_lock(&g_slot_mu);
    proc_fd_slot *slot = &g_slots[g_rotate % PROC_VIEW_FD_SLOTS];
    g_rotate++;
    slot->fd = fd;
    slot->kind = kind;
    slot->dev = st.st_dev;
    slot->ino = st.st_ino;
    pthread_mutex_unlock(&g_slot_mu);
}

const char *proc_view_fd_label(int fd) {
    struct stat st;
    if (fstat(fd, &st) != 0) return NULL;
    const char *label = NULL;
    pthread_mutex_lock(&g_slot_mu);
    for (size_t i = 0; i < PROC_VIEW_FD_SLOTS; i++) {
        if (g_slots[i].fd == fd && g_slots[i].dev == st.st_dev && g_slots[i].ino == st.st_ino) {
            label = kind_label(g_slots[i].kind);
            break;
        }
    }
    pthread_mutex_unlock(&g_slot_mu);
    return label;
}

typedef struct {
    int fd;
} fd_sink;

static int write_sink(void *ctx, const char *data, size_t len) {
    fd_sink *s = (fd_sink *) ctx;
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(s->fd, data + off, len - off);
        if (n <= 0) {
            if (n < 0 && errno == EINTR) continue;
            return -1;
        }
        off += (size_t) n;
    }
    return 0;
}

typedef struct {
    int fd;
} fd_source;

static long fd_read(void *ctx, char *buf, size_t cap) {
    fd_source *s = (fd_source *) ctx;
    for (;;) {
        ssize_t n = read(s->fd, buf, cap);
        if (n >= 0) return (long) n;
        if (errno != EINTR) return -1;
    }
}

int proc_view_open(int kind, const char *path, int flags) {
    static int logged;
    if (!__atomic_exchange_n(&logged, 1, __ATOMIC_RELAXED)) {
        __android_log_print(ANDROID_LOG_INFO, "ContainerNative",
                            "PROC_VIEW active kind=%d path=%s", kind, path ? path : "");
    }
    if (kind == PROC_VIEW_NONE || path == NULL) {
        errno = EINVAL;
        return -1;
    }
    if ((flags & (O_WRONLY | O_RDWR | O_CREAT | O_TRUNC | O_APPEND | O_PATH)) != 0) {
        errno = EACCES;
        return -1;
    }
    if ((flags & O_DIRECTORY) != 0) {
        errno = EACCES;
        return -1;
    }
    int in = (int) syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
    if (in < 0) return -1;
    int out = (int) syscall(SYS_memfd_create, "container-proc", MFD_CLOEXEC);
    if (out < 0) {
        close(in);
        return -1;
    }

    fd_source src = {in};
    fd_sink dst = {out};
    int rc = proc_view_pump(kind, fd_read, &src, &g_rules, write_sink, &dst);
    close(in);
    if (rc != 0) {
        close(out);
        errno = EIO;
        return -1;
    }
    if (lseek(out, 0, SEEK_SET) != 0) {
        close(out);
        errno = EIO;
        return -1;
    }
    track_fd(out, kind);
    return out;
}

#endif /* __ANDROID__ */
