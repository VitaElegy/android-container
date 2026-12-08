/* Debug JNI diagnostics. The previous f6e7510 USER_NOTIF experiment has been
 * replaced by an isolated probe of the same TRAP path used by guest slots. */
#include "seccomp_path.h"
#include <stdio.h>

const char *container_seccomp_probe2(char *out, size_t cap) {
    if (!seccomp_path_requested()) {
        snprintf(out, cap, "trap=disabled");
    } else {
        int error = seccomp_path_probe();
        snprintf(out, cap, "trap=%s errno=%d", error == 0 ? "ok" : "unavailable", error);
    }
    return out;
}

const char *container_seccomp_probe(char *out, size_t cap) {
    return container_seccomp_probe2(out, cap);
}
