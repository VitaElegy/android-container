/* 宿主侧单测：macOS/Linux 验证投影，Linux 另验证内核 memfd 生命周期。
 * 运行：python3 scripts/selftest_proc_view.py
 */
#define _GNU_SOURCE
#include <assert.h>
#include <stdio.h>
#include <string.h>

#include "../../main/cpp/proc_view.h"

#ifdef __linux__
#include <errno.h>
#include <fcntl.h>
#include <unistd.h>
#endif

#define HOST_ROOT "/data/user/0/com.elegy.container/guests/com.example.heavyapp"
#define HOST_ALIAS "/data/data/com.elegy.container/guests/com.example.heavyapp"
#define GUEST "/data/user/0/com.example.heavyapp"

typedef struct {
    char buf[65536];
    size_t len;
} sink_buf;

static int sink_append(void *ctx, const char *data, size_t len) {
    sink_buf *s = (sink_buf *) ctx;
    if (s->len + len >= sizeof(s->buf)) return -1;
    memcpy(s->buf + s->len, data, len);
    s->len += len;
    s->buf[s->len] = '\0';
    return 0;
}

static void expect_contains(const char *haystack, const char *needle) {
    if (strstr(haystack, needle) == NULL) {
        fprintf(stderr, "missing: %s\nin:\n%s\n", needle, haystack);
        assert(0);
    }
}

static void expect_absent(const char *haystack, const char *needle) {
    if (strstr(haystack, needle) != NULL) {
        fprintf(stderr, "unexpected: %s\nin:\n%s\n", needle, haystack);
        assert(0);
    }
}

static void test_kind(void) {
    assert(proc_view_kind_for("/proc/self/maps", 4242) == PROC_VIEW_MAPS);
    assert(proc_view_kind_for("/proc/4242/maps", 4242) == PROC_VIEW_MAPS);
    assert(proc_view_kind_for("/proc/4243/maps", 4242) == PROC_VIEW_NONE);
    assert(proc_view_kind_for("/proc/self/task/91/maps", 4242) == PROC_VIEW_MAPS);
    assert(proc_view_kind_for("/proc/4242/task/91/mountinfo", 4242) == PROC_VIEW_MOUNTINFO);
    assert(proc_view_kind_for("/proc/self/mounts", 4242) == PROC_VIEW_MOUNTS);
    assert(proc_view_kind_for("/proc/self/fd/3", 4242) == PROC_VIEW_NONE);
    assert(proc_view_kind_for("/proc/self/cmdline", 4242) == PROC_VIEW_NONE);
    assert(proc_view_kind_for("/data/local/tmp/maps", 4242) == PROC_VIEW_NONE);
}

static void test_fd_target(void) {
    const char *maps = "/memfd:elegy-container-proc:maps (deleted)";
    const char *mounts = "/memfd:elegy-container-proc:mounts (deleted)";
    assert(strcmp(proc_view_fd_target_for("/proc/self/fd/1034", maps, 7), "/proc/self/maps") == 0);
    assert(strcmp(proc_view_fd_target_for("/proc/7/fd/0", mounts, 7), "/proc/self/mounts") == 0);
    assert(strcmp(proc_view_fd_target_for("/proc/thread-self/fd/12", maps, 7), "/proc/self/maps") == 0);
    assert(proc_view_fd_target_for("/proc/77/fd/12", maps, 7) == NULL);
    assert(proc_view_fd_target_for("/proc/self/fd/12/extra", maps, 7) == NULL);
    assert(proc_view_fd_target_for("/proc/self/fd/12", "/dev/null", 7) == NULL);
    assert(proc_view_fd_target_for("/not/proc/fd/12", mounts, 7) == NULL);
    assert(proc_view_fd_target_for("/proc/self/fd/12",
                                   "/memfd:elegy-container-proc:maps (deleted)x", 7) == NULL);
}

static void test_maps(void) {
    const char *in =
            "7f0000000000-7f0000001000 r-xp 00000000 fd:01 11 " HOST_ROOT "/lib/arm64/libmmkv.so\n"
            "7f0000002000-7f0000003000 r-xp 00000000 fd:01 12 /data/app/~~abc123/com.elegy.container-xyz/base.apk\n"
            "7f0000004000-7f0000005000 r--p 00000000 fd:01 13 /data/app/~~abc123/com.elegy.container-xyz/lib/arm64/libfoo.so\n"
            "7f0000006000-7f0000007000 rw-p 00000000 00:00 0 [anon:dalvik-main space]\n"
            "7f0000008000-7f0000009000 rw-p 00000000 fd:01 14 " HOST_ALIAS "/files/x.bin (deleted)\n"
            "7f000000a000-7f000000b000 r--p 00000000 fd:01 15 /data/user/0/com.elegy.container/app_webview_slot1/GPUCache/data_0\n"
            "7f000000c000-7f000000d000 r-xp 00000000 fd:01 16 /system/lib64/libc.so\n"
            "7f000000e000-7f000000f000 r-xp 00000000 fd:01 17 /data/data/com.elegy.container/lib/libhost.so\n";

    sink_buf out = {{0}, 0};
    proc_view_rules r;
    assert(proc_view_configure(HOST_ROOT, HOST_ALIAS, GUEST, "com.example.heavyapp") == 0);
    memcpy(&r, proc_view_current(), sizeof(r));

    assert(proc_view_stream(PROC_VIEW_MAPS, in, strlen(in), &r, sink_append, &out) == 0);
    expect_absent(out.buf, "com.elegy.container");
    expect_contains(out.buf, GUEST "/lib/arm64/libmmkv.so");
    expect_contains(out.buf, r.guest_apk_dir);
    expect_contains(out.buf, "/base.apk\n");
    expect_contains(out.buf, "/lib/arm64/libfoo.so\n");
    expect_contains(out.buf, "[anon:dalvik-main space]");
    expect_contains(out.buf, GUEST "/files/x.bin (deleted)");
    expect_contains(out.buf, GUEST "/app_webview_slot1/GPUCache/data_0");
    expect_contains(out.buf, GUEST "/lib/libhost.so");
    expect_contains(out.buf, "/system/lib64/libc.so");
    /* 权限位与段数必须原样保留。 */
    expect_contains(out.buf, " r-xp ");
    assert(strstr(out.buf, "rwx") == NULL);
}

static void test_mounts(void) {
    const char *in =
            "/dev/block/dm-4 /data ext4 rw,seclabel,relatime 0 0\n"
            "tmpfs " HOST_ROOT "/cache tmpfs rw,seclabel,nosuid,nodev 0 0\n";
    sink_buf out = {{0}, 0};
    proc_view_rules r;
    memcpy(&r, proc_view_current(), sizeof(r));
    assert(proc_view_stream(PROC_VIEW_MOUNTS, in, strlen(in), &r, sink_append, &out) == 0);
    expect_absent(out.buf, "com.elegy.container");
    expect_contains(out.buf, GUEST "/cache tmpfs rw");
    /* 无关挂载项必须原样保留。 */
    expect_contains(out.buf, "/dev/block/dm-4 /data ext4 rw");
}

static int sink_fail(void *ctx, const char *data, size_t len) {
    (void) ctx;
    (void) data;
    (void) len;
    return -1;
}

static void test_limits(void) {
    proc_view_rules r;
    memcpy(&r, proc_view_current(), sizeof(r));

    char big[9216];
    memset(big, 'a', sizeof(big) - 1);
    big[sizeof(big) - 1] = '\0';
    sink_buf out = {{0}, 0};
    /* 超过行上限必须报错，不能截断后冒充完整内容。 */
    assert(proc_view_stream(PROC_VIEW_MOUNTS, big, strlen(big), &r, sink_append, &out) == -1);

    const char *one = "x\n";
    assert(proc_view_stream(PROC_VIEW_MOUNTS, "x\n", strlen(one), &r, sink_fail, &out) == -1);
}

#ifdef __linux__
static const char *read_proc_label(int fd, char target[128]) {
    char path[64];
    snprintf(path, sizeof(path), "/proc/self/fd/%d", fd);
    ssize_t n = readlink(path, target, 127);
    if (n < 0) return NULL;
    target[n] = '\0';
    return proc_view_fd_target_for(path, target, getpid());
}

static void test_memfd(void) {
    const char *const paths[] = {"/proc/self/maps", "/proc/self/mounts"};
    int fds[24];
    for (size_t i = 0; i < sizeof(fds) / sizeof(fds[0]); i++) {
        const char *path = paths[i % 2];
        int kind = proc_view_kind(path);
        assert(proc_view_open(kind, path, O_RDONLY | O_DIRECTORY) == -1 && errno == ENOTDIR);
        fds[i] = proc_view_open(kind, path, O_RDONLY | (i % 2 ? O_CLOEXEC : 0));
        assert(fds[i] >= 0);
        assert((fcntl(fds[i], F_GETFL) & O_ACCMODE) == O_RDONLY);
        assert(fcntl(fds[i], F_GETFD) == (i % 2 ? FD_CLOEXEC : 0));
        assert((fcntl(fds[i], F_GET_SEALS) & F_SEAL_WRITE) != 0);
        char first;
        assert(read(fds[i], &first, 1) == 1);
        assert(write(fds[i], "x", 1) == -1 && errno == EBADF);
    }
    for (size_t i = 0; i < sizeof(fds) / sizeof(fds[0]); i++) {
        int copy = fcntl(fds[i], F_DUPFD_CLOEXEC, 0);
        assert(copy >= 0);
        close(fds[i]);
        char target[128];
        const char *label = read_proc_label(copy, target);
        assert(label != NULL && strcmp(label, paths[i % 2]) == 0);
        assert(close(copy) == 0);
        assert(read_proc_label(copy, target) == NULL && errno == ENOENT);
    }
}
#endif

int main(void) {
    test_kind();
    test_fd_target();
    test_maps();
    test_mounts();
    test_limits();
    puts("proc_view: 5 portable groups OK");
#ifdef __linux__
    test_memfd();
    puts("proc_view: Linux memfd lifetime OK");
#endif
    return 0;
}
