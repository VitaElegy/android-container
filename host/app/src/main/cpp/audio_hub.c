/* L4 synthetic mono PCM with disjoint reservations within each session. */
#define _GNU_SOURCE
#include "media_hubs.h"

#include <math.h>
#include <pthread.h>
#include <stdlib.h>

#define AUDIO_RATE 48000

static pthread_mutex_t g_audio_lock = PTHREAD_MUTEX_INITIALIZER;
struct audio_session {
    uint64_t id;
    uint64_t cursor;
    int rate;
    struct audio_session *next;
};
static struct audio_session *g_sessions;
static uint64_t g_last_id;
static struct audio_session g_legacy = {.rate = AUDIO_RATE};
static uint64_t g_legacy_generation;
static int g_legacy_on;

void container_audio_start(void) {
    pthread_mutex_lock(&g_audio_lock);
    g_legacy.cursor = 0;
    g_legacy_on = 1;
    ++g_legacy_generation;
    pthread_mutex_unlock(&g_audio_lock);
}

void container_audio_stop(void) {
    pthread_mutex_lock(&g_audio_lock);
    g_legacy_on = 0;
    ++g_legacy_generation;
    pthread_mutex_unlock(&g_audio_lock);
}

uint64_t container_audio_session_open(int sample_rate) {
    if (sample_rate < 4000 || sample_rate > 192000) return 0;
    struct audio_session *session = calloc(1, sizeof(*session));
    if (!session) return 0;
    session->rate = sample_rate;
    pthread_mutex_lock(&g_audio_lock);
    uint64_t id = 0;
    if (g_last_id < INT64_MAX) {
        id = ++g_last_id;
        session->id = id;
        session->next = g_sessions;
        g_sessions = session;
    }
    pthread_mutex_unlock(&g_audio_lock);
    if (!id) free(session);
    return id;
}

void container_audio_session_close(uint64_t id) {
    if (!id) return;
    pthread_mutex_lock(&g_audio_lock);
    struct audio_session **p = &g_sessions;
    while (*p && (*p)->id != id) p = &(*p)->next;
    struct audio_session *session = *p;
    if (session) *p = session->next;
    pthread_mutex_unlock(&g_audio_lock);
    free(session);
}

/* Called only with g_audio_lock held. Never retain the pointer across an unlock. */
static struct audio_session *find_session(uint64_t id) {
    if (!id) return g_legacy_on ? &g_legacy : NULL;
    for (struct audio_session *candidate = g_sessions; candidate; candidate = candidate->next) {
        if (candidate->id == id) return candidate;
    }
    return NULL;
}

static int sine_period(int rate) {
    int a = rate, b = 440;
    while (b) {
        int remainder = a % b;
        a = b;
        b = remainder;
    }
    return rate / a;
}

static int read_session(uint64_t id, int16_t *scratch, int frames,
                        container_audio_sink sink, void *ctx) {
    if (!scratch || !sink || frames <= 0) return 0;
    pthread_mutex_lock(&g_audio_lock);
    struct audio_session *session = find_session(id);
    if (!session || UINT64_MAX - session->cursor < (uint64_t) frames) {
        pthread_mutex_unlock(&g_audio_lock);
        return 0;
    }
    uint64_t generation = g_legacy_generation;
    uint64_t phase = session->cursor;
    int rate = session->rate;
    /* One indivisible reservation with the generation snapshot, never a write-back. */
    session->cursor += (uint64_t) frames;
    pthread_mutex_unlock(&g_audio_lock);

    int period = sine_period(rate);
    for (int i = 0; i < frames; i++) {
        double t = (double) ((phase + (uint64_t) i) % (uint64_t) period) / rate;
        scratch[i] = (int16_t) (12000.0 * sin(2.0 * M_PI * 440.0 * t));
    }

    pthread_mutex_lock(&g_audio_lock);
    if (!find_session(id) || (!id && generation != g_legacy_generation)) {
        pthread_mutex_unlock(&g_audio_lock);
        return 0;
    }
    sink(ctx, scratch, frames);
    pthread_mutex_unlock(&g_audio_lock);
    return frames;
}

int container_audio_read(int16_t *scratch, int frames, container_audio_sink sink, void *ctx) {
    return read_session(0, scratch, frames, sink, ctx);
}

int container_audio_session_read(uint64_t id, int16_t *scratch, int frames,
                                 container_audio_sink sink, void *ctx) {
    return id ? read_session(id, scratch, frames, sink, ctx) : 0;
}
