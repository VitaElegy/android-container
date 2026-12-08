#ifndef CONTAINER_SECCOMP_PATH_FILTER_H
#define CONTAINER_SECCOMP_PATH_FILTER_H

/* Linux cBPF rules kept independent of the signal/Android glue so the host
 * test can exercise their exact branch offsets and 64-bit PC comparison. */
#define SECCOMP_PATH_COOKIE 0x4c32
#define SECCOMP_PATH_CALLS(each) \
    each(SYS_openat) each(SYS_faccessat) each(SYS_newfstatat) each(SYS_readlinkat) each(SYS_statx)
#define SECCOMP_PATH_TRAP_IF(nr) \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, nr, 0, 1), \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_TRAP | SECCOMP_PATH_COOKIE),
#define SECCOMP_PATH_FILTER(resume) \
    BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, arch)), \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, AUDIT_ARCH_AARCH64, 1, 0), \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW), \
    BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, instruction_pointer)), \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)(resume), 0, 3), \
    BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, instruction_pointer) + 4), \
    BPF_JUMP(BPF_JMP | BPF_JEQ | BPF_K, (uint32_t)((resume) >> 32), 0, 1), \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW), \
    BPF_STMT(BPF_LD | BPF_W | BPF_ABS, offsetof(struct seccomp_data, nr)), \
    SECCOMP_PATH_CALLS(SECCOMP_PATH_TRAP_IF) \
    BPF_STMT(BPF_RET | BPF_K, SECCOMP_RET_ALLOW)

#endif
