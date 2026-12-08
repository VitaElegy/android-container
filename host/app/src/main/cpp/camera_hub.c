/* L4 synthetic NV21, with independent streams and session-checked delivery. */
#define _GNU_SOURCE
#include "media_hubs.h"

#include <pthread.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define CAM_MAX_DIM 4096

struct camera_session {
    uint64_t id, seq, delivered;
    int width, height;
    struct camera_session *next;
};

static pthread_mutex_t g_cam_lock = PTHREAD_MUTEX_INITIALIZER;
static struct camera_session *g_sessions;
static uint64_t g_last_id;

static int64_t cam_now_ns(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_BOOTTIME, &ts) != 0) return 0;
    return (int64_t) ts.tv_sec * 1000000000LL + ts.tv_nsec;
}

uint64_t container_camera_open(int w, int h) {
    if (w <= 0 || h <= 0 || w > CAM_MAX_DIM || h > CAM_MAX_DIM || (w & 1) || (h & 1)) {
        return 0; /* NV21 interleaves VU across 2x2 pixel blocks. */
    }
    struct camera_session *session = calloc(1, sizeof(*session));
    if (!session) return 0;
    session->width = w;
    session->height = h;
    pthread_mutex_lock(&g_cam_lock);
    uint64_t id = 0;
    if (g_last_id < INT64_MAX) {
        id = ++g_last_id;
        session->id = id;
        session->next = g_sessions;
        g_sessions = session;
    }
    pthread_mutex_unlock(&g_cam_lock);
    if (!id) free(session);
    return id;
}

void container_camera_close(uint64_t id) {
    pthread_mutex_lock(&g_cam_lock);
    struct camera_session **p = &g_sessions;
    while (*p && (*p)->id != id) p = &(*p)->next;
    struct camera_session *session = *p;
    if (session) *p = session->next;
    pthread_mutex_unlock(&g_cam_lock);
    free(session);
}

/* Hold g_cam_lock for lookup and for any use of the returned pointer. */
static struct camera_session *find_session(uint64_t id) {
    for (struct camera_session *p = g_sessions; p; p = p->next) {
        if (p->id == id) return p;
    }
    return NULL;
}

int container_camera_read(uint64_t id, uint8_t *scratch, int cap,
                          container_camera_sink sink, void *ctx) {
    if (!scratch || !sink || cap <= 0) return 0;
    pthread_mutex_lock(&g_cam_lock);
    struct camera_session *session = find_session(id);
    if (!session || session->width * session->height * 3 / 2 > cap) {
        pthread_mutex_unlock(&g_cam_lock);
        return 0;
    }
    int w = session->width, h = session->height;
    uint64_t seq = ++session->seq;
    pthread_mutex_unlock(&g_cam_lock);

    for (int y = 0; y < h; y++) {
        for (int x = 0; x < w; x++) {
            scratch[y * w + x] = (uint8_t) (x + y + seq * 17);
        }
    }
    memset(scratch + w * h, 128, (size_t) (w * h / 2));

    pthread_mutex_lock(&g_cam_lock);
    session = find_session(id);
    if (!session || seq <= session->delivered) {
        pthread_mutex_unlock(&g_cam_lock);
        return 0;
    }
    session->delivered = seq;
    int need = w * h * 3 / 2;
    sink(ctx, scratch, need, cam_now_ns());
    pthread_mutex_unlock(&g_cam_lock);
    return need;
}
