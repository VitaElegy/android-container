#define _GNU_SOURCE
/* /proc 虚拟视图（见 docs/14 §2.3）。
 *
 * 只做"把宿主路径换成客体路径"的逐行重写，不伪造 perms、不增删段。
 * 每次流式重写共用一个有界堆缓冲区。
 */
#include "proc_view.h"

#include <errno.h>
#include <stdio.h>
#include <stdlib.h>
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

static const char *own_proc_suffix(const char *path, long pid) {
    if (path == NULL) return NULL;
    static const char *const aliases[] = {"/proc/self", "/proc/thread-self"};
    for (size_t i = 0; i < sizeof(aliases) / sizeof(aliases[0]); i++) {
        if (has_dir_prefix(path, aliases[i])) return path + strlen(aliases[i]);
    }
    char self[64];
    snprintf(self, sizeof(self), "/proc/%ld", pid);
    return has_dir_prefix(path, self) ? path + strlen(self) : NULL;
}

/* The names live on the memfd inode, not on an FD number. dup*, fcntl dup
 * and descriptor reuse require no bookkeeping and no close hooks. */
#define PROC_MEMFD_PREFIX "elegy-container-proc:"
#define PROC_MEMFD_MAPS PROC_MEMFD_PREFIX "maps"
#define PROC_MEMFD_MOUNTS PROC_MEMFD_PREFIX "mounts"
#define PROC_MEMFD_MOUNTINFO PROC_MEMFD_PREFIX "mountinfo"

const char *proc_view_fd_target_for(const char *path, const char *target, long pid) {
    const char *rest = own_proc_suffix(path, pid);
    if (rest == NULL || !has_prefix(rest, "/fd/")
            || !match_digits_then(rest + sizeof("/fd/") - 1, "")) return NULL;
    if (strcmp(target, "/memfd:" PROC_MEMFD_MAPS " (deleted)") == 0) return "/proc/self/maps";
    if (strcmp(target, "/memfd:" PROC_MEMFD_MOUNTS " (deleted)") == 0) return "/proc/self/mounts";
    if (strcmp(target, "/memfd:" PROC_MEMFD_MOUNTINFO " (deleted)") == 0) return "/proc/self/mountinfo";
    return NULL;
}

static int kind_of_suffix(const char *suffix) {
    if (strcmp(suffix, "/maps") == 0) return PROC_VIEW_MAPS;
    if (strcmp(suffix, "/mounts") == 0) return PROC_VIEW_MOUNTS;
    if (strcmp(suffix, "/mountinfo") == 0) return PROC_VIEW_MOUNTINFO;
    return PROC_VIEW_NONE;
}

int proc_view_kind_for(const char *path, long pid) {
    const char *rest = own_proc_suffix(path, pid);
    if (rest == NULL) return PROC_VIEW_NONE;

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
        snprintf(g_rules.host_data_alias, sizeof(g_rules.host_data_alias),
                 "/data/data/%s", g_rules.host_pkg);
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

/* The input is NUL-terminated. Keep the kernel's " (deleted)" suffix verbatim. */
static long rewrite_path(const char *path, size_t len, char *out, size_t cap,
                         const proc_view_rules *r) {
    static const char deleted[] = " (deleted)";
    const char *rest = path;
    const char *base = "";
    const char *roots[] = {r->host_root, r->host_root_alias, r->host_data, r->host_data_alias};
    for (size_t i = 0; i < sizeof(roots) / sizeof(roots[0]); ++i) {
        size_t n = strlen(roots[i]);
        if (n && n <= len && memcmp(path, roots[i], n) == 0
                && (path[n] == '/' || path[n] == '\0' || strcmp(path + n, deleted) == 0)) {
            base = r->guest_canonical;
            rest = path + n;
            break;
        }
    }
    if (rest == path && has_prefix(path, "/data/app/") && r->host_pkg[0]) {
        const char *pkg = path + sizeof("/data/app/") - 1;
        if (has_prefix(pkg, "~~")) {
            const char *slash = strchr(pkg, '/');
            if (slash != NULL) pkg = slash + 1;
        }
        size_t n = strlen(r->host_pkg);
        if (strncmp(pkg, r->host_pkg, n) == 0 && pkg[n] == '-') {
            const char *slash = strchr(pkg + n, '/');
            if (slash != NULL) {
                base = r->guest_apk_dir;
                rest = slash;
            }
        }
    }
    size_t head = strlen(base);
    size_t tail = len - (size_t) (rest - path);
    if (head >= cap || tail >= cap - head) return -1;
    memcpy(out, base, head);
    memcpy(out + head, rest, tail + 1);
    return (long) (head + tail);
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

static long rewrite_line(int kind, char *line, size_t len, char *out, size_t cap,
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

    const char *roots[] = {r->host_root, r->host_root_alias, r->host_data};
    char *cur = line;
    for (size_t i = 0; i < sizeof(roots) / sizeof(roots[0]); ++i) {
        if (roots[i][0] == '\0') continue;
        char *next = cur == line ? out : line;
        if (replace_all(next, cap, cur, roots[i], r->guest_canonical) != 0) return -1;
        cur = next;
    }
    size_t used = strlen(cur);
    if (cur != out) memcpy(out, cur, used + 1);
    return (long) used;
}

typedef struct {
    char chunk[16384];
    char line[PROC_VIEW_LINE_MAX];
    char rewritten[PROC_VIEW_LINE_MAX];
} proc_scratch;

static int pump_lines(int kind, proc_view_source source, void *source_ctx,
                      const proc_view_rules *rules, proc_view_sink sink, void *sink_ctx,
                      proc_scratch *scratch) {
    char *line = scratch->line;
    char *rewritten = scratch->rewritten;
    size_t line_len = 0;

    for (;;) {
        long got = source(source_ctx, scratch->chunk, sizeof(scratch->chunk));
        if (got < 0) return -1;
        if (got == 0) break;
        for (long i = 0; i < got; i++) {
            char c = scratch->chunk[i];
            if (c == '\n') {
                line[line_len] = '\0';
                long n = rewrite_line(kind, line, line_len, rewritten, sizeof(scratch->rewritten), rules);
                if (n < 0) return -1;
                if (sink(sink_ctx, rewritten, (size_t) n) != 0) return -1;
                if (sink(sink_ctx, "\n", 1) != 0) return -1;
                line_len = 0;
                continue;
            }
            if (line_len + 1 >= sizeof(scratch->line)) return -1;
            line[line_len++] = c;
        }
    }
    if (line_len > 0) {
        line[line_len] = '\0';
        long n = rewrite_line(kind, line, line_len, rewritten, sizeof(scratch->rewritten), rules);
        if (n < 0) return -1;
        if (sink(sink_ctx, rewritten, (size_t) n) != 0) return -1;
    }
    return 0;
}

int proc_view_pump(int kind, proc_view_source source, void *source_ctx,
                   const proc_view_rules *rules, proc_view_sink sink, void *sink_ctx) {
    if (kind == PROC_VIEW_NONE || source == NULL || rules == NULL || sink == NULL) return -1;
    proc_scratch *scratch = malloc(sizeof(*scratch));
    if (scratch == NULL) return -ENOMEM;
    int rc = pump_lines(kind, source, source_ctx, rules, sink, sink_ctx, scratch);
    free(scratch);
    return rc;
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

#if defined(__linux__)

#include <fcntl.h>
#include <linux/memfd.h>
#include <sys/syscall.h>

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
    const char *name;
    switch (kind) {
        case PROC_VIEW_MAPS: name = PROC_MEMFD_MAPS; break;
        case PROC_VIEW_MOUNTS: name = PROC_MEMFD_MOUNTS; break;
        case PROC_VIEW_MOUNTINFO: name = PROC_MEMFD_MOUNTINFO; break;
        default: errno = EINVAL; return -1;
    }
    if ((flags & O_DIRECTORY) != 0) {
        errno = ENOTDIR;
        return -1;
    }
    if ((flags & (O_ACCMODE | O_CREAT | O_TRUNC | O_APPEND | O_PATH)) != O_RDONLY) {
        errno = EACCES;
        return -1;
    }
    int in = (int) syscall(SYS_openat, AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0);
    if (in < 0) return -1;
    int out = (int) syscall(SYS_memfd_create, name, MFD_CLOEXEC | MFD_ALLOW_SEALING);
    if (out < 0) {
        int saved = errno;
        close(in);
        errno = saved;
        return -1;
    }

    fd_source src = {in};
    fd_sink dst = {out};
    int rc = proc_view_pump(kind, fd_read, &src, &g_rules, write_sink, &dst);
    close(in);
    int result = -1;
    if (rc != 0) {
        errno = rc == -ENOMEM ? ENOMEM : EIO;
    } else if (fcntl(out, F_ADD_SEALS, F_SEAL_WRITE | F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL) == 0) {
        char fdlink[64];
        snprintf(fdlink, sizeof(fdlink), "/proc/thread-self/fd/%d", out);
        /* Prefer a fresh O_RDONLY file description when SELinux allows reopening memfd;
         * otherwise fall back to the write-sealed memfd itself (write() fails with EPERM). */
        result = (int) syscall(SYS_openat, AT_FDCWD, fdlink, O_RDONLY | (flags & O_CLOEXEC), 0);
        if (result < 0) {
            if (lseek(out, 0, SEEK_SET) == 0) {
                if ((flags & O_CLOEXEC) == 0) {
                    (void) fcntl(out, F_SETFD, 0);
                }
                return out;
            }
        }
    }
    int saved = errno;
    close(out);
    if (result < 0) errno = saved;
    return result;
}

#endif /* __linux__ */
