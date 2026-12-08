#ifndef CONTAINER_SECCOMP_PATH_H
#define CONTAINER_SECCOMP_PATH_H

#include <stddef.h>

/* Shared with the PLT hooks. Input is a trusted, terminated snapshot. */
int seccomp_path_rewrite(const char *path, char *out, size_t cap);

/* Called after native I/O rule publication, only for an opted-in slot. */
int seccomp_path_requested(void);
int seccomp_path_start(void);
int seccomp_path_probe(void);

#endif
