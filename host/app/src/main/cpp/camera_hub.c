/* L4 virtual camera: NV21, with session-checked delivery. */
#define _GNU_SOURCE
#include "media_hubs.h"

#include <pthread.h>
#include <stdatomic.h>
#include <string.h>
#include <time.h>

#define CAM_MAX_DIM 4096

static pthread_mutex_t g_cam_lock = PTHREAD_MUTEX_INITIALIZER;
static _Atomic uint64_t g_cam_session;
static int g_cam_w, g_cam_h; /* Zero when stopped. All dimension/sequence access holds the lock. */
static uint64_t g_cam_seq, g_cam_delivered;

static int64_t cam_now_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_BOOTTIME, &ts) != 0) return 0;
    return (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

int container_camera_start(int w, int h) {
    if (w <= 0 || h <= 0 || w > CAM_MAX_DIM || h > CAM_MAX_DIM || (w & 1) || (h & 1)) {
        return 0; /* NV21 interleaves VU across 2x2 pixel blocks. Leave a valid session alone. */
    }
    pthread_mutex_lock(&g_cam_lock);
    g_cam_w = w;
    g_cam_h = h;
    g_cam_seq = g_cam_delivered = 0;
    atomic_fetch_add_explicit(&g_cam_session, 1, memory_order_relaxed);
    pthread_mutex_unlock(&g_cam_lock);
    return 1;
}

void container_camera_stop(void) {
    pthread_mutex_lock(&g_cam_lock);
    g_cam_w = g_cam_h = 0;
    atomic_fetch_add_explicit(&g_cam_session, 1, memory_order_relaxed);
    pthread_mutex_unlock(&g_cam_lock);
}

int container_camera_size(void) {
    pthread_mutex_lock(&g_cam_lock);
    int size = g_cam_w * g_cam_h * 3 / 2;
    pthread_mutex_unlock(&g_cam_lock);
    return size;
}

int container_camera_read(uint8_t *scratch, int cap, container_camera_sink sink, void *ctx) {
    if (!scratch || !sink || cap <= 0) return 0;
    pthread_mutex_lock(&g_cam_lock);
    int w = g_cam_w, h = g_cam_h, need = w * h * 3 / 2;
    if (!need || need > cap) {
        pthread_mutex_unlock(&g_cam_lock);
        return 0;
    }
    uint64_t session = atomic_load_explicit(&g_cam_session, memory_order_relaxed);
    uint64_t seq = ++g_cam_seq;
    pthread_mutex_unlock(&g_cam_lock);

    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            scratch[y * w + x] = (uint8_t) (x + y + seq * 17);
        }
    }
    memset(scratch + w * h, 128, (size_t) (w * h / 2));

    pthread_mutex_lock(&g_cam_lock);
    if (session != atomic_load_explicit(&g_cam_session, memory_order_relaxed)
            || seq <= g_cam_delivered) {
        pthread_mutex_unlock(&g_cam_lock);
        return 0;
    }
    g_cam_delivered = seq;
    sink(ctx, scratch, need, cam_now_ns());
    pthread_mutex_unlock(&g_cam_lock);
    return need;
}
