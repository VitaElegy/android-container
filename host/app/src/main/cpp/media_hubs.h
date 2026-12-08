#ifndef CONTAINER_MEDIA_HUBS_H
#define CONTAINER_MEDIA_HUBS_H

#include <stdint.h>

/* Sinks publish data while the session lock is held. They must not re-enter the hub. */
typedef void (*container_camera_sink)(void *, const uint8_t *, int, int64_t);
typedef void (*container_audio_sink)(void *, const int16_t *, int);

int container_camera_start(int w, int h);
void container_camera_stop(void);
int container_camera_size(void);
int container_camera_read(uint8_t *scratch, int cap, container_camera_sink sink, void *ctx);

void container_audio_start(void);
void container_audio_stop(void);
int container_audio_read(int16_t *scratch, int frames, container_audio_sink sink, void *ctx);

#endif
