#ifndef CONTAINER_MEDIA_HUBS_H
#define CONTAINER_MEDIA_HUBS_H

#include <stdint.h>

/* Sinks publish data while the session lock is held. They must not re-enter the hub. */
typedef void (*container_camera_sink)(void *, const uint8_t *, int, int64_t);
typedef void (*container_audio_sink)(void *, const int16_t *, int);

uint64_t container_camera_open(int w, int h);
void container_camera_close(uint64_t id);
int container_camera_read(uint64_t id, uint8_t *scratch, int cap,
                          container_camera_sink sink, void *ctx);

void container_audio_start(void);
void container_audio_stop(void);
int container_audio_read(int16_t *scratch, int frames, container_audio_sink sink, void *ctx);
/* A nonzero handle owns an independent PCM cursor until close. Handles are never reused. */
uint64_t container_audio_session_open(int sample_rate);
void container_audio_session_close(uint64_t id);
int container_audio_session_read(uint64_t id, int16_t *scratch, int frames,
                                 container_audio_sink sink, void *ctx);

#endif
