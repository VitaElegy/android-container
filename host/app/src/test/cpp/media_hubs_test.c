#include "media_hubs.h"

#include <assert.h>
#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t changed = PTHREAD_COND_INITIALIZER;
static int in_generator, resume_generator;
static _Thread_local int block_once;

/* Test-only interposition, immediately after reserving the camera/audio snapshot. */
static void generator_gate(void) {
    if (!block_once) return;
    block_once = 0;
    pthread_mutex_lock(&lock);
    in_generator = 1;
    pthread_cond_broadcast(&changed);
    while (!resume_generator) pthread_cond_wait(&changed, &lock);
    pthread_mutex_unlock(&lock);
}

double media_test_sin(double x) {
    generator_gate();
    return sin(x);
}

void *media_test_memset(void *dst, int byte, size_t len) {
    generator_gate();
    return memset(dst, byte, len);
}

static void wait_until_reserved(void) {
    pthread_mutex_lock(&lock);
    while (!in_generator) pthread_cond_wait(&changed, &lock);
    pthread_mutex_unlock(&lock);
}

static void resume(void) {
    pthread_mutex_lock(&lock);
    resume_generator = 1;
    pthread_cond_broadcast(&changed);
    pthread_mutex_unlock(&lock);
}

static void camera_sink(void *out, const uint8_t *data, int size, int64_t ns) {
    assert(ns > 0);
    memcpy(out, data, (size_t) size);
}

enum { CAMERA_CAP = 8 * 6 * 3 / 2, AUDIO_FRAMES = 31, AUDIO_READERS = 8 };
struct camera_result {
    uint64_t session;
    uint8_t data[CAMERA_CAP];
    int size;
};

static void *old_camera_read(void *arg) {
    struct camera_result *out = arg;
    uint8_t scratch[CAMERA_CAP];
    block_once = 1;
    out->size = container_camera_read(out->session, scratch, sizeof(scratch), camera_sink, out->data);
    return NULL;
}

static void test_camera(void) {
    assert(!container_camera_open(3, 6));
    assert(!container_camera_open(8, 5));
    assert(!container_camera_open(0, 0));
    assert(!container_camera_open(4098, 8));
    uint64_t first = container_camera_open(8, 6);
    uint64_t second = container_camera_open(4, 8);
    assert(first && second && first != second);

    pthread_t read;
    struct camera_result stale = {.session = first};
    assert(!pthread_create(&read, NULL, old_camera_read, &stale));
    wait_until_reserved();
    container_camera_close(first);
    uint8_t scratch[CAMERA_CAP], out[CAMERA_CAP];
    assert(!container_camera_read(first, scratch, sizeof(scratch), camera_sink, out));
    assert(!container_camera_read(second, scratch, 47, camera_sink, out));
    assert(container_camera_read(second, scratch, sizeof(scratch), camera_sink, out) == 48);
    assert(out[0] == 17 && out[3] == 20 && out[4] == 18 && out[31] == 27);
    for (int i = 32; i < 48; i++) assert(out[i] == 128);
    resume();
    assert(!pthread_join(read, NULL));
    assert(stale.size == 0 && stale.data[0] == 0);
    assert(container_camera_read(second, scratch, sizeof(scratch), camera_sink, out) == 48);
    assert(out[0] == 34);
    container_camera_close(second);
    assert(!container_camera_read(second, scratch, sizeof(scratch), camera_sink, out));
}

static void audio_sink(void *out, const int16_t *data, int frames) {
    memcpy(out, data, (size_t) frames * sizeof(*data));
}

struct audio_result {
    int16_t data[AUDIO_FRAMES];
    int frames;
    int block;
    uint64_t session;
};

static void *audio_read(void *arg) {
    struct audio_result *out = arg;
    int16_t scratch[AUDIO_FRAMES];
    block_once = out->block;
    out->frames = out->session
            ? container_audio_session_read(out->session, scratch, AUDIO_FRAMES, audio_sink, out->data)
            : container_audio_read(scratch, AUDIO_FRAMES, audio_sink, out->data);
    return NULL;
}

static void test_audio(void) {
    struct audio_result reference[AUDIO_READERS] = {{0}};
    container_audio_start();
    for (int i = 0; i < AUDIO_READERS; i++) {
        audio_read(&reference[i]);
        assert(reference[i].frames == AUDIO_FRAMES);
        for (int j = 0; j < i; j++) {
            assert(memcmp(reference[i].data, reference[j].data, sizeof(reference[i].data)));
        }
    }

    // Hold the first reservation in flight while subsequent reads reserve other intervals.
    in_generator = resume_generator = 0;
    container_audio_start();
    pthread_t readers[AUDIO_READERS];
    struct audio_result concurrent[AUDIO_READERS] = {{0}};
    concurrent[0].block = 1;
    assert(!pthread_create(&readers[0], NULL, audio_read, &concurrent[0]));
    wait_until_reserved();
    for (int i = 1; i < AUDIO_READERS; i++) {
        assert(!pthread_create(&readers[i], NULL, audio_read, &concurrent[i]));
    }
    for (int i = 1; i < AUDIO_READERS; i++) assert(!pthread_join(readers[i], NULL));
    resume();
    assert(!pthread_join(readers[0], NULL));
    unsigned intervals = 0;
    for (int i = 0; i < AUDIO_READERS; i++) {
        assert(concurrent[i].frames == AUDIO_FRAMES);
        int found = -1;
        for (int j = 0; j < AUDIO_READERS; j++) {
            if (!memcmp(concurrent[i].data, reference[j].data, sizeof(reference[j].data))) found = j;
        }
        assert(found >= 0 && !(intervals & (1u << found)));
        intervals |= 1u << found;
    }

    in_generator = resume_generator = 0;
    struct audio_result stale = {.block = 1}, fresh = {0};
    assert(!pthread_create(&readers[0], NULL, audio_read, &stale));
    wait_until_reserved();
    container_audio_stop();
    audio_read(&fresh);
    assert(fresh.frames == 0);
    container_audio_start();
    audio_read(&fresh);
    assert(fresh.frames == AUDIO_FRAMES && !memcmp(fresh.data, reference[0].data, sizeof(fresh.data)));
    resume();
    assert(!pthread_join(readers[0], NULL));
    assert(stale.frames == 0 && stale.data[1] == 0);
    audio_read(&fresh);
    assert(fresh.frames == AUDIO_FRAMES && !memcmp(fresh.data, reference[1].data, sizeof(fresh.data)));
    container_audio_stop();
}

static void test_audio_sessions(void) {
    uint64_t a = container_audio_session_open(48000);
    uint64_t b = container_audio_session_open(48000);
    uint64_t c = container_audio_session_open(44100);
    assert(a && b && c && a != b && b != c);
    assert(!container_audio_session_open(0));
    struct audio_result first = {.session = a}, second = {.session = b}, other = {.session = c};
    audio_read(&first);
    audio_read(&second);
    audio_read(&other);
    assert(first.frames == AUDIO_FRAMES && second.frames == AUDIO_FRAMES && other.frames == AUDIO_FRAMES);
    assert(!memcmp(first.data, second.data, sizeof(first.data)));
    assert(memcmp(first.data, other.data, sizeof(first.data)));

    in_generator = resume_generator = 0;
    struct audio_result stale = {.session = a, .block = 1};
    pthread_t reader;
    assert(!pthread_create(&reader, NULL, audio_read, &stale));
    wait_until_reserved();
    container_audio_session_close(a);
    container_audio_stop(); // Legacy state cannot cancel any independent session.
    uint64_t d = container_audio_session_open(48000);
    assert(d && d != a);
    struct audio_result restarted = {.session = d};
    audio_read(&restarted);
    assert(restarted.frames == AUDIO_FRAMES && !memcmp(first.data, restarted.data, sizeof(first.data)));
    resume();
    assert(!pthread_join(reader, NULL));
    assert(stale.frames == 0 && stale.data[1] == 0);

    audio_read(&second);
    assert(second.frames == AUDIO_FRAMES && memcmp(first.data, second.data, sizeof(first.data)));
    container_audio_session_close(b);
    container_audio_session_close(c);
    container_audio_session_close(d);
    container_audio_session_close(a); // stale closes are harmless
}

int main(void) {
    alarm(10);
    test_camera();
    test_audio();
    test_audio_sessions();
    puts("PASS media hub generation, NV21 dimensions and audio interval/session isolation");
    return 0;
}
