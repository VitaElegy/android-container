#!/usr/bin/env bash
# G2.2-g 双进程目录锁：同后缀并发 vs 异后缀并发。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
APK="$ROOT/tools/extsender/build/outputs/apk/debug/extsender-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"
OUT="$ROOT/artifacts/webview-dirlock-$TS"
if [[ -n "$SERIAL" ]]; then ADB="$ADB -s $SERIAL"; fi
die() { echo "FAIL  $*"; exit 1; }
mkdir -p "$OUT"
{
  echo "gate=webview-dirlock"
  echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  cp "$APK" "$OUT/extsender.apk" 2>/dev/null || true
  echo "apk_sha256=$(shasum -a 256 "$APK" | cut -d' ' -f1)"
  echo "device_serial=${SERIAL:-default}"
} > "$OUT/meta.txt"
$ADB install -r -d "$APK" >/dev/null 2>&1 || die install
run_mode() {
  local mode="$1" log="$2"
  $ADB shell am force-stop com.elegy.extsender >/dev/null 2>&1 || true
  $ADB logcat -c
  $ADB shell am start -W -n com.elegy.extsender/.WvProbeActivity --es mode "$mode" >/dev/null 2>&1 || die "start $mode"
  sleep 12
  $ADB logcat -d -s ExtSender:I AndroidRuntime:E > "$log" 2>&1 || die "log $mode"
  $ADB logcat -d -b crash > "$OUT/crash-$mode.txt" 2>&1 || true
}
run_mode diff "$OUT/diff.log"
run_mode same "$OUT/same.log"
python3 "$ROOT/scripts/verify_webview_dirlock.py" --diff "$OUT/diff.log" --same "$OUT/same.log" | tee "$OUT/assert.txt"
RC=${PIPESTATUS[0]}
echo "exit=$RC" >> "$OUT/meta.txt"
echo "artifacts=$OUT"
exit "$RC"
