/* L4 虚拟相机帧源：NV21 帧，显式 start/stop，帧序号与时间戳单调。 */
#define _GNU_SOURCE
#include <stdint.h>
#include <string.h>
#include <time.h>

static volatile int g_cam_on;
static volatile int g_cam_w, g_cam_h;
static volatile int64_t g_cam_seq;

static int64_t cam_now_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_BOOTTIME, &ts) != 0) return 0;
    return (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

void container_camera_start(int w, int h) {
    g_cam_w = w;
    g_cam_h = h;
    __atomic_store_n(&g_cam_seq, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_cam_on, 1, __ATOMIC_RELEASE);
}

void container_camera_stop(void) {
    __atomic_store_n(&g_cam_on, 0, __ATOMIC_RELEASE);
}

int container_camera_size(void) {
    return g_cam_w * g_cam_h * 3 / 2;
}

int container_camera_read(uint8_t *dst, int cap, int64_t *ts) {
    if (!__atomic_load_n(&g_cam_on, __ATOMIC_ACQUIRE) || dst == NULL) return 0;
    int need = container_camera_size();
    if (cap < need) return 0;
    int64_t seq = __atomic_add_fetch(&g_cam_seq, 1, __ATOMIC_ACQ_REL);
    int w = g_cam_w, h = g_cam_h;
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            dst[y * w + x] = (uint8_t) ((x + y + seq * 17) & 0xff);
        }
    }
    memset(dst + w * h, 128, (size_t) (w * h / 2));
    *ts = cam_now_ns();
    return need;
}
