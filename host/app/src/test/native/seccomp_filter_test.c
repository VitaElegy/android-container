/* Exercise the production cBPF program on macOS without loading a Linux filter. */
#include <assert.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>

enum {
    SYS_openat = 56, SYS_faccessat = 48, SYS_newfstatat = 79,
    SYS_readlinkat = 78, SYS_statx = 291,
    BPF_LD = 0x00, BPF_W = 0x00, BPF_ABS = 0x20,
    BPF_JMP = 0x05, BPF_JEQ = 0x10, BPF_K = 0x00, BPF_RET = 0x06,
    SECCOMP_RET_TRAP = 0x00030000, SECCOMP_RET_ALLOW = 0x7fff0000,
};
#define AUDIT_ARCH_AARCH64 UINT32_C(0xc00000b7)
#define BPF_STMT(code, k) {(code), 0, 0, (k)}
#define BPF_JUMP(code, k, jt, jf) {(code), (jt), (jf), (k)}

struct sock_filter {
    uint16_t code;
    uint8_t jt, jf;
    uint32_t k;
};
struct seccomp_data {
    uint32_t nr, arch;
    uint64_t instruction_pointer;
    uint64_t args[6];
};

#include "../../main/cpp/seccomp_path_filter.h"

static uint32_t run_filter(uint32_t arch, uint32_t nr, uint64_t ip) {
    const uint64_t resume = 0x123400005678000cULL;
    struct sock_filter code[] = {SECCOMP_PATH_FILTER(resume)};
    uint32_t seccomp_words[] = {nr, arch, (uint32_t)ip, (uint32_t)(ip >> 32)};
    uint32_t a = 0;
    for (size_t pc = 0; pc < sizeof(code) / sizeof(code[0]); pc++) {
        struct sock_filter insn = code[pc];
        switch (insn.code) {
            case BPF_LD | BPF_W | BPF_ABS:
                assert(insn.k % 4 == 0 && insn.k < sizeof(seccomp_words));
                a = seccomp_words[insn.k / 4];
                break;
            case BPF_JMP | BPF_JEQ | BPF_K:
                pc += a == insn.k ? insn.jt : insn.jf;
                break;
            case BPF_RET | BPF_K:
                return insn.k;
            default:
                assert(!"unexpected cBPF instruction");
        }
    }
    assert(!"cBPF branch outside program");
    return 0;
}

int main(void) {
    const uint32_t path_calls[] = {SYS_openat, SYS_faccessat, SYS_newfstatat, SYS_readlinkat, SYS_statx};
    const uint64_t resume = 0x123400005678000cULL;
    for (size_t i = 0; i < sizeof(path_calls) / sizeof(path_calls[0]); i++) {
        uint32_t nr = path_calls[i];
        assert(run_filter(AUDIT_ARCH_AARCH64, nr, resume) == SECCOMP_RET_ALLOW);
        assert(run_filter(AUDIT_ARCH_AARCH64, nr, resume - 4) ==
               (SECCOMP_RET_TRAP | SECCOMP_PATH_COOKIE));
        assert(run_filter(AUDIT_ARCH_AARCH64, nr, resume ^ (UINT64_C(1) << 32)) ==
               (SECCOMP_RET_TRAP | SECCOMP_PATH_COOKIE));
        assert(run_filter(0, nr, resume - 4) == SECCOMP_RET_ALLOW);
    }
    assert(run_filter(AUDIT_ARCH_AARCH64, 63 /* read */, resume - 4) == SECCOMP_RET_ALLOW);
    assert(run_filter(AUDIT_ARCH_AARCH64, 64 /* write */, resume - 4) == SECCOMP_RET_ALLOW);
    puts("PASS seccomp cBPF: five traps, exact RX resume PC and passthrough");
    return 0;
}
