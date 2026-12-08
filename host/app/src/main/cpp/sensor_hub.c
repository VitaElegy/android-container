/* L4 虚拟传感器源：显式 start/stop，样本时间戳来自 CLOCK_BOOTTIME（与虚拟时钟同源）。 */
#define _GNU_SOURCE
#include <stdint.h>
#include <string.h>
#include <time.h>

static volatile int g_on;
static volatile int64_t g_period_ns = 50000000LL;
static volatile int64_t g_seq;

static int64_t now_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_BOOTTIME, &ts) != 0) return 0;
    return (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

void container_sensor_start(int64_t period_ms) {
    if (period_ms > 0) g_period_ns = period_ms * 1000000LL;
    __atomic_store_n(&g_seq, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_on, 1, __ATOMIC_RELEASE);
}

void container_sensor_stop(void) {
    __atomic_store_n(&g_on, 0, __ATOMIC_RELEASE);
}

int container_sensor_read(int64_t *ts, double *x, double *y, double *z) {
    if (!__atomic_load_n(&g_on, __ATOMIC_ACQUIRE)) return 0;
    int64_t seq = __atomic_add_fetch(&g_seq, 1, __ATOMIC_ACQ_REL);
    *ts = now_ns();
    *x = (double) seq * 0.5;
    *y = 0.25;
    *z = 9.8;
    return 1;
}
