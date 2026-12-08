#!/usr/bin/env bash
# 原生对照基线：正常安装的 extsender 接收 VIEW。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
APK="$ROOT/tools/extsender/build/outputs/apk/debug/extsender-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"
OUT="$ROOT/artifacts/extsender-native-$TS"
if [[ -n "$SERIAL" ]]; then ADB="$ADB -s $SERIAL"; fi
die() { echo "FAIL  $*"; exit 1; }
mkdir -p "$OUT"
{
  echo "gate=extsender-native"
  echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  cp "$APK" "$OUT/extsender.apk" 2>/dev/null || true
  echo "apk_sha256=$(shasum -a 256 "$APK" | cut -d' ' -f1)"
  echo "device_serial=${SERIAL:-default}"
} > "$OUT/meta.txt"
$ADB install -r -d "$APK" >/dev/null 2>&1 || die install
$ADB logcat -c
$ADB shell am start -W -a android.intent.action.VIEW -d "extsender://open?x=1" > "$OUT/am.txt" 2>&1 || die am
sleep 3
$ADB logcat -d -s ExtSender:I AndroidRuntime:E > "$OUT/log.txt" 2>&1 || die logcat
grep -q "EXT_LINK uri=extsender://open?x=1" "$OUT/log.txt" || die "no EXT_LINK"
NEG="$($ADB shell am start -a android.intent.action.VIEW -d "extsender://nope" 2>&1)"
echo "$NEG" > "$OUT/negative.txt"
if ! echo "$NEG" | grep -qiE "Error|Exception|not found"; then die "negative scheme accepted"; fi
echo "PASS  native VIEW delivered: $(grep -m1 EXT_LINK "$OUT/log.txt")"
echo "PASS  unauthorized host rejected"
echo "artifacts=$OUT"
