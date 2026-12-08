/* Optional application-local interposition, layered over (not replacing) the
 * Android app filter. No mutable guest pointers are dereferenced in SIGSYS. */
#define _GNU_SOURCE
#include "seccomp_path.h"
#include "seccomp_path_filter.h"

#include <errno.h>
#include <fcntl.h>
#include <linux/audit.h>
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <pthread.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/prctl.h>
#include <sys/system_properties.h>
#include <sys/syscall.h>
#include <ucontext.h>
#include <unistd.h>

int seccomp_path_requested(void) {
    char value[PROP_VALUE_MAX];
    return __system_property_get("debug.container.seccomp", value) == 1 && value[0] == '1';
}

#if defined(__aarch64__)

/* seccomp_data.instruction_pointer is the resume PC (after SVC on arm64).
 * Use one statically linked RX site. No generated trampoline or W+X mapping. */
__asm__(
    ".pushsection .text.seccomp_path_gate,\"ax\",%progbits\n"
    ".balign 4\n"
    ".hidden seccomp_path_gate\n"
    ".type seccomp_path_gate,%function\n"
    "seccomp_path_gate:\n"
    "hint #34\n"               /* BTI c on devices that enforce it */
    "mov x8, x6\n"
    "svc #0\n"
    ".hidden seccomp_path_resume\n"
    "seccomp_path_resume:\n"
    "ret\n"
    ".size seccomp_path_gate, .-seccomp_path_gate\n"
    ".popsection\n");
extern long seccomp_path_gate(long, long, long, long, long, long, long);
extern const char seccomp_path_resume[];

enum { SYS_SECCOMP_CODE = 1, COPY_WINDOW = 4096 };

static pthread_mutex_t g_setup_mu = PTHREAD_MUTEX_INITIALIZER;
static struct sigaction g_previous_sigsys;
static int g_active;
static int g_probe_hit;

/* Use an empty nonblocking pipe as a bounded kernel copy-in. In particular,
 * do not read through PROT_NONE (as /proc/self/mem can) or assume that the
 * caller's pathname extends into the next page. No pipe is shared between
 * traps. COPY_WINDOW divides all supported arm64 Linux base page sizes. */
static int snapshot_path(uintptr_t addr, char out[COPY_WINDOW]) {
    int fd[2];
    if (addr == 0 || seccomp_path_gate((long)fd, O_CLOEXEC | O_NONBLOCK,
                                     0, 0, 0, 0, SYS_pipe2) < 0) return -1;
    int result = -1;
    for (size_t offset = 0; offset < COPY_WINDOW;) {
        uintptr_t start = addr + offset;
        size_t len = COPY_WINDOW - (start & (COPY_WINDOW - 1));
        if (len > COPY_WINDOW - offset) len = COPY_WINDOW - offset;
        long n = seccomp_path_gate(fd[1], (long)start, len, 0, 0, 0, SYS_write);
        if (n <= 0) break;
        if (seccomp_path_gate(fd[0], (long)(out + offset), n, 0, 0, 0, SYS_read) != n) break;
        if (memchr(out + offset, '\0', (size_t)n) != NULL) {
            result = 0;
            break;
        }
        offset += (size_t)n;
    }
    seccomp_path_gate(fd[1], 0, 0, 0, 0, 0, SYS_close);
    seccomp_path_gate(fd[0], 0, 0, 0, 0, 0, SYS_close);
    return result;
}

static int is_path_call(int nr) {
    switch (nr) {
#define PATH_CASE(n) case n:
        SECCOMP_PATH_CALLS(PATH_CASE)
#undef PATH_CASE
            return 1;
        default:
            return 0;
    }
}

static void chain_sigsys(int sig, siginfo_t *info, void *opaque) {
    if (g_previous_sigsys.sa_handler == SIG_IGN) return;
    if (g_previous_sigsys.sa_handler == SIG_DFL) {
        sigaction(SIGSYS, &g_previous_sigsys, NULL);
        long pid = seccomp_path_gate(0, 0, 0, 0, 0, 0, SYS_getpid);
        long tid = seccomp_path_gate(0, 0, 0, 0, 0, 0, SYS_gettid);
        seccomp_path_gate(pid, tid, SIGSYS, 0, 0, 0, SYS_tgkill);
    } else if (g_previous_sigsys.sa_flags & SA_SIGINFO) {
        g_previous_sigsys.sa_sigaction(sig, info, opaque);
    } else {
        g_previous_sigsys.sa_handler(sig);
    }
}

static void handle_sigsys(int sig, siginfo_t *info, void *opaque) {
    if (info->si_code != SYS_SECCOMP_CODE || info->si_errno != SECCOMP_PATH_COOKIE
            || (unsigned)info->si_arch != AUDIT_ARCH_AARCH64 || !is_path_call(info->si_syscall)) {
        chain_sigsys(sig, info, opaque);
        return;
    }
    ucontext_t *uc = opaque;
    /* If a vendor kernel rejects the RX exemption, the throwaway probe must
     * fail instead of recursively replaying the replay. */
    if (uc->uc_mcontext.pc == (uintptr_t)seccomp_path_resume) {
        uc->uc_mcontext.regs[0] = (uint64_t)-ENOSYS;
        return;
    }
    if (__atomic_load_n(&g_probe_hit, __ATOMIC_RELAXED) == -1) {
        __atomic_store_n(&g_probe_hit, 1, __ATOMIC_RELAXED);
    }
    long dirfd = (long)uc->uc_mcontext.regs[0];
    long path = (long)uc->uc_mcontext.regs[1];
    char mapped[COPY_WINDOW];
    if (snapshot_path((uintptr_t)path, mapped) == 0 && mapped[0] == '/') {
        int rewrite = seccomp_path_rewrite(mapped, mapped, sizeof(mapped));
        if (rewrite < 0) {
            uc->uc_mcontext.regs[0] = (uint64_t)-ENAMETOOLONG;
            return;
        }
        if (rewrite > 0) {
            dirfd = AT_FDCWD;
            path = (long)mapped;
        }
    }
    /* Replaying in the same thread preserves cwd, credentials, dirfd and the
     * output arguments. For invalid/unrelated paths the kernel sees the
     * original pointer and owns errno/validation order. */
    uc->uc_mcontext.regs[0] = (uint64_t)seccomp_path_gate(dirfd, path,
            (long)uc->uc_mcontext.regs[2], (long)uc->uc_mcontext.regs[3],
            (long)uc->uc_mcontext.regs[4], (long)uc->uc_mcontext.regs[5], info->si_syscall);
}

static int register_handler(void) {
    struct sigaction action = {0};
    if (sigaction(SIGSYS, NULL, &g_previous_sigsys) != 0) return -1;
    action.sa_sigaction = handle_sigsys;
    /* The handler owns no shared resources. Allow nested traps if another
     * signal handler does I/O, and preserve the caller's interruptibility. */
    action.sa_flags = SA_SIGINFO | SA_ONSTACK | SA_NODEFER;
    sigemptyset(&action.sa_mask);
    return sigaction(SIGSYS, &action, NULL);
}

static int install_filter(unsigned flags) {
    uint32_t trap = SECCOMP_RET_TRAP;
    if (syscall(SYS_seccomp, SECCOMP_GET_ACTION_AVAIL, 0, &trap) != 0) return -1;
    if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) return -1;
    uint64_t resume = (uintptr_t)seccomp_path_resume;
    struct sock_filter filter[] = {SECCOMP_PATH_FILTER(resume)};
    struct sock_fprog prog = {sizeof(filter) / sizeof(filter[0]), filter};
    long rc = syscall(SYS_seccomp, SECCOMP_SET_MODE_FILTER, flags, &prog);
    /* TSYNC can return a positive incompatible TID with no filter installed. */
    if (rc > 0) errno = EBUSY;
    return rc == 0 ? 0 : -1;
}

/* f6e7510 kept a supervisor outside the probe filter. Here the caller still
 * stays unfiltered: only a disposable worker installs a per-thread probe
 * filter. The call completes without a listener, blocking ioctls or injection. */
static void *probe_worker(void *opaque) {
    int *result = opaque;
    if (install_filter(0) != 0) {
        *result = errno;
        return NULL;
    }
    int fd = (int)syscall(SYS_openat, AT_FDCWD, "/dev/null", O_RDONLY | O_CLOEXEC, 0);
    *result = fd < 0 ? errno : (__atomic_load_n(&g_probe_hit, __ATOMIC_RELAXED) == 1 ? 0 : EIO);
    if (fd >= 0) close(fd);
    return NULL;
}

/* Requires g_setup_mu and a registered handler. The worker owns its result
 * between pthread_create and pthread_join, and its filter dies with it. */
static int run_probe(void) {
    pthread_t worker;
    int result = 0;
    __atomic_store_n(&g_probe_hit, -1, __ATOMIC_RELAXED);
    int error = pthread_create(&worker, NULL, probe_worker, &result);
    if (error == 0) {
        pthread_join(worker, NULL);
        error = result;
    }
    __atomic_store_n(&g_probe_hit, 0, __ATOMIC_RELAXED);
    return error;
}

int seccomp_path_start(void) {
    pthread_mutex_lock(&g_setup_mu);
    int rc = 0;
    if (!g_active) {
        rc = register_handler();
        if (rc == 0) {
            int error = run_probe();
            if (error == 0) {
                rc = install_filter(SECCOMP_FILTER_FLAG_TSYNC);
                error = rc == 0 ? 0 : errno;
            }
            if (error != 0) {
                sigaction(SIGSYS, &g_previous_sigsys, NULL);
                errno = error;
                rc = -1;
            } else {
                g_active = 1;
            }
        }
    }
    pthread_mutex_unlock(&g_setup_mu);
    return rc;
}

int seccomp_path_probe(void) {
    pthread_mutex_lock(&g_setup_mu);
    int error = 0;
    if (!g_active) {
        if (register_handler() != 0) {
            error = errno;
        } else {
            error = run_probe();
            sigaction(SIGSYS, &g_previous_sigsys, NULL);
        }
    }
    pthread_mutex_unlock(&g_setup_mu);
    return error;
}

#else
int seccomp_path_start(void) { errno = ENOTSUP; return -1; }
int seccomp_path_probe(void) { return ENOTSUP; }
#endif
