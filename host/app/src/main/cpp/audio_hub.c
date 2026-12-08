/* L4 virtual audio: 48 kHz mono sine PCM with disjoint reservations per session. */
#define _GNU_SOURCE
#include "media_hubs.h"

#include <math.h>
#include <pthread.h>
#include <stdatomic.h>

#define AUDIO_RATE 48000

static pthread_mutex_t g_audio_lock = PTHREAD_MUTEX_INITIALIZER;
static _Atomic uint64_t g_audio_session;
static int g_audio_on;
static uint64_t g_audio_cursor;

void container_audio_start(void) {
    pthread_mutex_lock(&g_audio_lock);
    g_audio_cursor = 0;
    g_audio_on = 1;
    atomic_fetch_add_explicit(&g_audio_session, 1, memory_order_relaxed);
    pthread_mutex_unlock(&g_audio_lock);
}

void container_audio_stop(void) {
    pthread_mutex_lock(&g_audio_lock);
    g_audio_on = 0;
    atomic_fetch_add_explicit(&g_audio_session, 1, memory_order_relaxed);
    pthread_mutex_unlock(&g_audio_lock);
}

int container_audio_read(int16_t *scratch, int frames, container_audio_sink sink, void *ctx) {
    if (!scratch || !sink || frames <= 0) return 0;
    pthread_mutex_lock(&g_audio_lock);
    if (!g_audio_on || UINT64_MAX - g_audio_cursor < (uint64_t) frames) {
        pthread_mutex_unlock(&g_audio_lock);
        return 0;
    }
    uint64_t session = atomic_load_explicit(&g_audio_session, memory_order_relaxed);
    uint64_t phase = g_audio_cursor;
    /* One indivisible reservation with the generation snapshot, never a write-back. */
    g_audio_cursor += (uint64_t) frames;
    pthread_mutex_unlock(&g_audio_lock);

    for (int i = 0; i < frames; i++) {
        /* 440 / 48000 = 11 / 1200. Wrapping the sample index avoids long-run drift. */
        double t = (double) ((phase + (uint64_t) i) % (AUDIO_RATE / 40)) / AUDIO_RATE;
        scratch[i] = (int16_t) (12000.0 * sin(2.0 * M_PI * 440.0 * t));
    }

    pthread_mutex_lock(&g_audio_lock);
    if (session != atomic_load_explicit(&g_audio_session, memory_order_relaxed)) {
        pthread_mutex_unlock(&g_audio_lock);
        return 0;
    }
    sink(ctx, scratch, frames);
    pthread_mutex_unlock(&g_audio_lock);
    return frames;
}
