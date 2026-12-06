#!/usr/bin/env bash
# 准备 16 KiB 页模拟器镜像与 AVD（无 sdkmanager 时的手工路径）。
# 产物: $SDK/system-images/android-35/google_apis_ps16k/arm64-v8a/ 与 AVD Ps16k_API35
set -euo pipefail

SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
DEST="$SDK/system-images/android-35/google_apis_ps16k"
URL="https://dl.google.com/android/repository/sys-img/google_apis/arm64-v8a-ps16k-35_r05.zip"
AVD="$HOME/.android/avd/Ps16k_API35"

if [[ ! -f "$DEST/arm64-v8a/system.img" ]]; then
  echo "== download 16K image (1.7GB)"
  curl -L --fail -o /tmp/ps16k35.zip "$URL"
  mkdir -p "$DEST"
  unzip -q -o /tmp/ps16k35.zip -d "$DEST"
  rm -f /tmp/ps16k35.zip
fi

if [[ ! -f "$AVD.avd/config.ini" ]]; then
  echo "== create AVD"
  mkdir -p "$AVD.avd"
  cp "$HOME/.android/avd/Pixel_6_Pro_API_35.avd/config.ini" "$AVD.avd/config.ini"
  python3 - "$AVD.avd/config.ini" <<'PY'
import re, sys
p = sys.argv[1]
s = open(p).read()
repl = {
    "AvdId": "Ps16k_API35",
    "avd.ini.displayname": "Ps16k API35",
    "image.sysdir.1": "system-images/android-35/google_apis_ps16k/arm64-v8a/",
    "tag.id": "google_apis_ps16k",
    "tag.ids": "google_apis_ps16k",
    "hw.ramSize": "3072",
}
for k, v in repl.items():
    s = re.sub(rf"^{re.escape(k)}\s*=.*$", f"{k} = {v}", s, flags=re.M)
open(p, "w").write(s)
PY
  printf 'avd.ini.encoding=UTF-8\npath=%s.avd\npath.rel=avd/Ps16k_API35.avd\ntarget=android-35\n' "$AVD" > "$AVD.ini"
fi

echo "OK: image=$DEST/arm64-v8a avd=$AVD"
