/* API 36 seccomp 边界探针 v2：监督线程在装过滤器之前创建（不继承过滤器），
 * 堆状态 + 条件变量交接；ADDFD 与 CONTINUE 各用一次独立请求验证。 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <unistd.h>

typedef struct {
    int listen_fd;
    int ready;          /* main 已装好过滤器 */
    int done;
    int notify_ok;
    int addfd_ok;
    int continue_ok;
    pid_t self;
    pthread_mutex_t mu;
    pthread_cond_t cv;
} probe_ctx;

static int install_notify(int *listen_fd) {
    struct sock_filter filter[] = {
        BPF_STMT(BPF_LD | BPF_W | BPF_ABS, 0),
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

static void *supervisor(void *arg) {
    probe_ctx *c = (probe_ctx *) arg;
    pthread_mutex_lock(&c->mu);
    while (!c->ready && !c->done) pthread_cond_wait(&c->cv, &c->mu);
    pthread_mutex_unlock(&c->mu);
    if (c->listen_fd < 0) return NULL;

    for (int i = 0; i < 2; i++) {
        struct seccomp_notif req;
        memset(&req, 0, sizeof(req));
        if (ioctl(c->listen_fd, SECCOMP_IOCTL_NOTIF_RECV, &req) != 0) break;
        if (req.pid != (unsigned) c->self || req.data.nr != __NR_openat) { i--; continue; }
        if (i == 0) {
            c->notify_ok = 1;
            int src = open("/system/etc/hosts", O_RDONLY | O_CLOEXEC);
            if (src >= 0) {
                struct seccomp_notif_addfd addfd;
                memset(&addfd, 0, sizeof(addfd));
                addfd.id = req.id;
                addfd.flags = SECCOMP_ADDFD_FLAG_SEND;
                addfd.srcfd = (unsigned) src;
                addfd.newfd_flags = O_CLOEXEC;
                int fd = ioctl(c->listen_fd, SECCOMP_IOCTL_NOTIF_ADDFD, &addfd);
                if (fd >= 0) { c->addfd_ok = 1; close(fd); }
                close(src);
            }
            if (!c->addfd_ok) {
                struct seccomp_notif_resp resp;
                memset(&resp, 0, sizeof(resp));
                resp.id = req.id;
                resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
                if (ioctl(c->listen_fd, SECCOMP_IOCTL_NOTIF_SEND, &resp) == 0) c->continue_ok = 1;
            }
        } else {
            c->notify_ok++;
            struct seccomp_notif_resp resp;
            memset(&resp, 0, sizeof(resp));
            resp.id = req.id;
            resp.flags = SECCOMP_USER_NOTIF_FLAG_CONTINUE;
            if (ioctl(c->listen_fd, SECCOMP_IOCTL_NOTIF_SEND, &resp) == 0) c->continue_ok = 1;
        }
    }
    return NULL;
}

const char *container_seccomp_probe2(char *out, size_t cap) {
    if (syscall(__NR_seccomp, SECCOMP_GET_ACTION_AVAIL, 0,
                (void *) &(uint32_t){SECCOMP_RET_USER_NOTIF}) != 0) {
        snprintf(out, cap, "user_notif=unavailable errno=%d", errno);
        return out;
    }
    probe_ctx *c = (probe_ctx *) calloc(1, sizeof(*c));
    if (c == NULL) { snprintf(out, cap, "oom"); return out; }
    c->listen_fd = -1;
    c->self = getpid();
    pthread_mutex_init(&c->mu, NULL);
    pthread_cond_init(&c->cv, NULL);

    pthread_t th;
    if (pthread_create(&th, NULL, supervisor, c) != 0) {
        free(c);
        snprintf(out, cap, "user_notif=ok supervisor_create_failed");
        return out;
    }
    int lfd = -1;
    int rc = install_notify(&lfd);
    pthread_mutex_lock(&c->mu);
    c->listen_fd = lfd;
    c->ready = 1;
    pthread_cond_broadcast(&c->cv);
    pthread_mutex_unlock(&c->mu);
    if (rc == 0) {
        int a = open("/system/etc/hosts", O_RDONLY | O_CLOEXEC);
        if (a >= 0) close(a);
        int b = open("/system/etc/hosts", O_RDONLY | O_CLOEXEC);
        if (b >= 0) close(b);
    }
    pthread_join(th, NULL);
    pthread_mutex_lock(&c->mu);
    c->done = 1;
    pthread_cond_broadcast(&c->cv);
    pthread_mutex_unlock(&c->mu);
    if (lfd >= 0) close(lfd);
    snprintf(out, cap, "user_notif=ok setup=%s notify=%d addfd=%d continue=%d",
             rc == 0 ? "ok" : "fail", c->notify_ok, c->addfd_ok, c->continue_ok);
    pthread_mutex_destroy(&c->mu);
    pthread_cond_destroy(&c->cv);
    free(c);
    return out;
}

/* 兼容旧 JNI 入口。 */
const char *container_seccomp_probe(char *out, size_t cap) {
    return container_seccomp_probe2(out, cap);
}
