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

#define CAM_MAX_DIM 4096
void container_camera_start(int w, int h) {
    if (w <= 0 || h <= 0 || w > CAM_MAX_DIM || h > CAM_MAX_DIM) {
        g_cam_w = 0;
        g_cam_h = 0;
        __atomic_store_n(&g_cam_on, 0, __ATOMIC_RELEASE);
        return;
    }
    g_cam_w = w;
    g_cam_h = h;
    __atomic_store_n(&g_cam_seq, 0, __ATOMIC_RELEASE);
    __atomic_store_n(&g_cam_on, 1, __ATOMIC_RELEASE);
}

void container_camera_stop(void) {
    __atomic_store_n(&g_cam_on, 0, __ATOMIC_RELEASE);
}

int container_camera_size(void) {
    int64_t w = g_cam_w, h = g_cam_h;
    int64_t n = w * h * 3 / 2;
    return n > 0 && n <= (int64_t) (64 * 1024 * 1024) ? (int) n : 0;
}

int container_camera_read(uint8_t *dst, int cap, int64_t *ts) {
    if (!__atomic_load_n(&g_cam_on, __ATOMIC_ACQUIRE) || dst == NULL) return 0;
    int w = g_cam_w, h = g_cam_h;
    int64_t need64 = (int64_t) w * h * 3 / 2;
    if (need64 <= 0 || need64 > cap) return 0;
    int need = (int) need64;
    int64_t seq = __atomic_add_fetch(&g_cam_seq, 1, __ATOMIC_ACQ_REL);
    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            dst[y * w + x] = (uint8_t) ((x + y + seq * 17) & 0xff);
        }
    }
    memset(dst + w * h, 128, (size_t) (w * h / 2));
    *ts = cam_now_ns();
    return need;
}
