/* L4 虚拟音频源：48 kHz 单声道正弦 PCM，显式 start/stop。 */
#define _GNU_SOURCE
#include <math.h>
#include <stdint.h>

#define AUDIO_RATE 48000
static volatile int g_audio_on;
static volatile int g_audio_session;
static volatile int64_t g_phase;

void container_audio_start(void) {
    __atomic_store_n(&g_phase, 0, __ATOMIC_RELEASE);
    __atomic_add_fetch(&g_audio_session, 1, __ATOMIC_ACQ_REL);
    __atomic_store_n(&g_audio_on, 1, __ATOMIC_RELEASE);
}

void container_audio_stop(void) {
    __atomic_store_n(&g_audio_on, 0, __ATOMIC_RELEASE);
    __atomic_add_fetch(&g_audio_session, 1, __ATOMIC_ACQ_REL);
}

int container_audio_read(int16_t *dst, int frames) {
    if (!__atomic_load_n(&g_audio_on, __ATOMIC_ACQUIRE) || dst == NULL || frames <= 0) return 0;
    int session = __atomic_load_n(&g_audio_session, __ATOMIC_ACQUIRE);
    int64_t phase = __atomic_load_n(&g_phase, __ATOMIC_RELAXED);
    for (int i = 0; i < frames; i++) {
        double t = (double) (phase + i) / AUDIO_RATE;
        dst[i] = (int16_t) (12000.0 * sin(2.0 * M_PI * 440.0 * t));
    }
    if (__atomic_load_n(&g_audio_session, __ATOMIC_ACQUIRE) != session
            || !__atomic_load_n(&g_audio_on, __ATOMIC_ACQUIRE)) {
        return 0; /* 会话已切换，丢弃在途帧。 */
    }
    __atomic_store_n(&g_phase, phase + frames, __ATOMIC_RELEASE);
    return frames;
}
