/* UNSAFE-UNTIL-FIXED: 监督线程在装过滤器之后创建，会继承过滤器；
 * 超时后工作线程仍可能持有栈上 probe_state（UAF），listener 未关闭。
 * 冷启动不调用本探针；启用前必须先完成堆所有权与监督端隔离改造。 */
#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/prctl.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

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

typedef struct {
    int lfd;
    int ok_notif, ok_addfd, ok_continue;
} child_ctx;

static void *supervisor(void *arg) {
    child_ctx *c = (child_ctx *) arg;
    struct seccomp_notif req;
    memset(&req, 0, sizeof(req));
    if (ioctl(c->lfd, SECCOMP_IOCTL_NOTIF_RECV, &req) != 0) return NULL;
    if (req.data.nr != __NR_openat) return NULL;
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

typedef struct {
    int done;
    child_ctx child;
    pthread_mutex_t mu;
    pthread_cond_t cv;
} probe_state;

static void *filter_thread(void *arg) {
    probe_state *st = (probe_state *) arg;
    int lfd = -1;
    if (install_notify(&lfd) == 0) {
        st->child.lfd = lfd;
        pthread_t th;
        if (pthread_create(&th, NULL, supervisor, &st->child) == 0) {
            int fd = open("/system/etc/hosts", O_RDONLY | O_CLOEXEC);
            if (fd >= 0) close(fd);
            pthread_join(th, NULL);
        }
    }
    pthread_mutex_lock(&st->mu);
    st->done = 1;
    pthread_cond_broadcast(&st->cv);
    pthread_mutex_unlock(&st->mu);
    return NULL;
}

const char *container_seccomp_probe(char *out, size_t cap) {
    if (syscall(__NR_seccomp, SECCOMP_GET_ACTION_AVAIL, 0,
                (void *) &(uint32_t){SECCOMP_RET_USER_NOTIF}) != 0) {
        snprintf(out, cap, "user_notif=unavailable errno=%d", errno);
        return out;
    }
    probe_state st;
    memset(&st, 0, sizeof(st));
    pthread_mutex_init(&st.mu, NULL);
    pthread_cond_init(&st.cv, NULL);
    pthread_t t;
    if (pthread_create(&t, NULL, filter_thread, &st) != 0) {
        snprintf(out, cap, "user_notif=ok thread_create_failed");
        return out;
    }
    struct timespec ts;
    clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += 6;
    pthread_mutex_lock(&st.mu);
    while (!st.done) {
        if (pthread_cond_timedwait(&st.cv, &st.mu, &ts) == ETIMEDOUT) break;
    }
    int done = st.done;
    int n = st.child.ok_notif, f = st.child.ok_addfd, c = st.child.ok_continue;
    pthread_mutex_unlock(&st.mu);
    if (done) pthread_join(t, NULL);
    snprintf(out, cap, "user_notif=ok thread=%s openat_notify=%d addfd=%d continue=%d",
             done ? "done" : "timeout", n, f, c);
    return out;
}
