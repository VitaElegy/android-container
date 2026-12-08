/* API 36 seccomp 边界探针：在 fork 子进程里安装 USER_NOTIF 过滤器，验证
 * openat 通知、ADDFD 可用性与 CONTINUE 放行；不影响主进程。 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>
#include <pthread.h>
#include <signal.h>

static int install_notify(int *listen_fd) {
    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)),
        BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, __NR_openat, 0, 1),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_USER_NOTIF),
        BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW),
    };
    struct sock_fprog prog = {(unsigned short) (sizeof(filter) / sizeof(filter[0])), filter};
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) return -1;
    int fd = (int) syscall(__NR_seccomp, SECCOMP_SET_MODE_FILTER,
                           SECCOMP_FILTER_FLAG_NEW_LISTENER, &prog);
    if (fd < 0) return -1;
    *listen_fd = fd;
    return 0;
}

typedef struct {
    int lfd;
    pid_t self;
    int ok_notif, ok_addfd, ok_continue;
} child_ctx;

static void *supervisor(void *arg) {
    child_ctx *c = (child_ctx *) arg;
    struct seccomp_notif req;
    memset(&req, 0, sizeof(req));
    if (ioctl(c->lfd, SECCOMP_IOCTL_NOTIF_RECV, &req) != 0) return NULL;
    if (req.pid != (unsigned) c->self || req.data.nr != __NR_openat) return NULL;
    c->ok_notif = 1;
    int src = open("/system/etc/hosts", O_RDONLY | O_CLOEXEC);
    if (src >= 0) {
        struct seccomp_notif_addfd addfd;
        memset(&addfd, 0, sizeof(addfd));
        addfd.id = req.id;
        addfd.flags = SECCOMP_ADDFD_FLAG_SEND;
        addfd.srcfd = (unsigned) src;
        addfd.newfd_flags = O_CLOEXEC;
        int fd = ioctl(c->lfd, SECCOMP_IOCTL_NOTIF_ADDFD, &addfd);
        if (fd >= 0) { c->ok_addfd = 1; close(fd); }
        close(src);
    }
    struct seccomp_notif_resp resp;
    memset(&resp, 0, sizeof(resp));
    resp.id = req.id;
    resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
    if (ioctl(c->lfd, SECCOMP_IOCTL_NOTIF_SEND, &resp) == 0) c->ok_continue = 1;
    return NULL;
}

static void child_run(int *ok_notif, int *ok_addfd, int *ok_continue) {
    int lfd = -1;
    *ok_notif = *ok_addfd = *ok_continue = 0;
    if (install_notify(&lfd) != 0) return;
    child_ctx c = {lfd, getpid(), 0, 0, 0};
    pthread_t th;
    if (pthread_create(&th, NULL, supervisor, &c) != 0) return;
    alarm(5);
    int fd = open("/system/etc/hosts", O_RDONLY | O_CLOEXEC);
    if (fd >= 0) close(fd);
    pthread_join(th, NULL);
    *ok_notif = c.ok_notif;
    *ok_addfd = c.ok_addfd;
    *ok_continue = c.ok_continue;
}

const char *container_seccomp_probe(char *out, size_t cap) {
    int a = -1;
    if (syscall(__NR_seccomp, SECCOMP_GET_ACTION_AVAIL, 0,
                (void *) &(uint32_t){SECCOMP_RET_USER_NOTIF}) != 0) {
        snprintf(out, cap, "user_notif=unavailable errno=%d", errno);
        return out;
    }
    int p[2];
    if (pipe(p) != 0) {
        snprintf(out, cap, "pipe_fail errno=%d", errno);
        return out;
    }
    pid_t pid = fork();
    if (pid == 0) {
        int n = 0, f = 0, c = 0;
        child_run(&n, &f, &c);
        int msg[3] = {n, f, c};
        ssize_t w = write(p[1], msg, sizeof(msg));
        (void) w;
        _exit(0);
    }
    close(p[1]);
    int msg[3] = {0, 0, 0};
    ssize_t r = read(p[0], msg, sizeof(msg));
    close(p[0]);
    int st = 0;
    waitpid(pid, &st, 0);
    if (r != sizeof(msg)) {
        snprintf(out, cap, "user_notif=ok child_no_result");
        return out;
    }
    snprintf(out, cap, "user_notif=ok openat_notify=%d addfd=%d continue=%d",
             msg[0], msg[1], msg[2]);
    return out;
}
