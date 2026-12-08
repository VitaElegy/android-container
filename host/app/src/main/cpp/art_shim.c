#include <stdint.h>
#include <string.h>

extern void *art_shim_entry;

static volatile int g_dispatch_count;
static void *g_backup;

__attribute__((visibility("default")))
void *art_dispatch(uint64_t *frame) {
    (void) frame;
    __atomic_add_fetch(&g_dispatch_count, 1, __ATOMIC_RELAXED);
    return g_backup;
}

static long backup_eight(long a, long b, long c, long d, long e, long f, long g, long h) {
    return a + b + c + d + e + f + g + h;
}

/* JNI 自检：以 8 个整数参数直接调用静态 shim，验证分发与原函数尾跳。 */
int container_art_shim_test(void) {
    g_dispatch_count = 0;
    g_backup = (void *) backup_eight;
    long (*fn)(long, long, long, long, long, long, long, long) =
            (long (*)(long, long, long, long, long, long, long, long)) &art_shim_entry;
    long r = fn(1, 2, 3, 4, 5, 6, 7, 8);
    return (r == 36 && g_dispatch_count == 1) ? 1 : 0;
}
