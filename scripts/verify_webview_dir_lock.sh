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
fail=0
DIFF_N=0 SAME_N=0
DIFF_N=$(grep -c "WV_INIT case=diff-.* ok=true" "$OUT/diff.log" 2>/dev/null | head -1)
SAME_N=$(grep -c "WV_INIT case=same-.* ok=true" "$OUT/same.log" 2>/dev/null | head -1)
if [ "$DIFF_N" -eq 2 ]; then echo "PASS  diff both initialized"; else echo "FAIL  diff ok=$DIFF_N"; fail=1; fi
echo "same ok=$SAME_N"
if [ "$SAME_N" -gt 1 ]; then echo "FAIL  same-dir both succeeded"; fail=1;
elif [ "$SAME_N" -eq 1 ]; then echo "PASS  same-dir rejected one process";
else echo "FAIL  same-dir no successful init"; fail=1; fi
echo "exit=$fail" >> "$OUT/meta.txt"
echo "artifacts=$OUT"
exit "$fail"
