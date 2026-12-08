#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
TMP="$(mktemp -d)"
trap 'rm -r "$TMP"' EXIT
src="$ROOT/host/app/src/main/cpp"
flags=(-std=c17 -Wall -Wextra -Werror -pthread -I"$src")
clock=()
# Android uses CLOCK_BOOTTIME. The macOS host test does not exercise suspend semantics.
if [[ "$(uname -s)" == Darwin ]]; then clock=(-DCLOCK_BOOTTIME=CLOCK_MONOTONIC); fi
"${CC:-cc}" "${flags[@]}" "${clock[@]}" -U_FORTIFY_SOURCE -D_FORTIFY_SOURCE=0 -Dmemset=media_test_memset -c "$src/camera_hub.c" -o "$TMP/camera.o"
"${CC:-cc}" "${flags[@]}" -Dsin=media_test_sin -c "$src/audio_hub.c" -o "$TMP/audio.o"
"${CC:-cc}" "${flags[@]}" "$ROOT/host/app/src/test/cpp/media_hubs_test.c" \
    "$TMP/camera.o" "$TMP/audio.o" -lm -o "$TMP/media_hubs_test"
"$TMP/media_hubs_test"
