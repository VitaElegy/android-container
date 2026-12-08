#!/usr/bin/env bash
# G2.2 设备门禁：同一安装内双客体 WebView 隔离 / 同身份冷重启保留 / 双进程独立后缀。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
PKG="com.elegy.container"; ACT="$PKG/.debug.DebugActivity"
TARGET="com.elegy.container.debug.DebugActivity"
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
G1="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
G2="$ROOT/guest/app/build/outputs/apk/secondapp/debug/app-secondapp-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"; OUT="$ROOT/artifacts/webview-$TS"
[[ -n "$SERIAL" ]] && ADB="$ADB -s $SERIAL"
die() { echo "FAIL  $*"; exit 1; }
step() { echo "== $*"; }
mkdir -p "$OUT"
{
  echo "gate=webview-isolation"; echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  echo "git_dirty=$(git -C "$ROOT" status --porcelain | wc -l | tr -d ' ')"
  echo "device_serial=${SERIAL:-default}"; echo "started_at=$(date -u +%FT%TZ)"
  cp "$APK" "$OUT/installed-probe.apk" 2>/dev/null || true
  cp "$G1" "$OUT/installed-guest.apk" 2>/dev/null || true
  cp "$G2" "$OUT/installed-guest2.apk" 2>/dev/null || true
  git -C "$ROOT" diff > "$OUT/worktree.diff" 2>/dev/null || true
} > "$OUT/meta.txt"

S0="$(shasum -a 256 "$APK" | cut -d' ' -f1)"
S1="$(shasum -a 256 "$G1" | cut -d' ' -f1)"
S2="$(shasum -a 256 "$G2" | cut -d' ' -f1)"

step "environment"
{
  echo "run_id=$TS"
  echo "device=$($ADB shell getprop ro.product.model | tr -d '\r')"
  echo "sdk=$($ADB shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "fingerprint=$($ADB shell getprop ro.build.fingerprint | tr -d '\r')"
  echo "page_size=$($ADB shell getconf PAGE_SIZE | tr -d '\r')"
  echo "webview=$($ADB shell dumpsys webviewupdate | grep -m1 'Current WebView package' | tr -d '\r')"
  echo "apk_sha256=$S0"
  echo "guest1_sha256=$S1"
  echo "guest2_sha256=$S2"
} | tee "$OUT/env.txt"

step "install + fresh data"
$ADB install -r -d "$APK" > "$OUT/install.txt" 2>&1 || die "install failed"
$ADB shell pm clear "$PKG" > /dev/null 2>&1 || die "pm clear failed"
$ADB shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

step "stage both guests"
$ADB push "$G1" /data/local/tmp/g1.apk > /dev/null 2>&1 || die "push g1 failed"
$ADB push "$G2" /data/local/tmp/g2.apk > /dev/null 2>&1 || die "push g2 failed"
$ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/g1.apk /data/data/$PKG/files/guest.apk; cp /data/local/tmp/g2.apk /data/data/$PKG/files/guest2.apk; chown \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG/files/guest*.apk; chmod 400 /data/data/$PKG/files/guest*.apk; restorecon /data/data/$PKG/files/guest*.apk" > "$OUT/stage.txt" 2>&1 || die "stage failed"

run_pair() { # run_pair <log> <run_id>
  local log="$1" rid="$2" nonce
  $ADB shell am force-stop "$PKG" || true
  nonce="$($ADB shell content call --uri content://com.elegy.container.diag \
    --method mintLaunchNonce --extra "target:s:$TARGET" 2>&1 \
    | sed -n 's/.*nonce=\([0-9a-f]\{64\}\).*/\1/p')"
  [[ -n "$nonce" ]] || die "mint nonce failed ($rid)"
  $ADB logcat -c || die "logcat clear failed"
  $ADB shell am start -W -n "$ACT" \
    --es guest_apk /data/data/$PKG/files/guest.apk --es guest_apk_sha256 "$S1" \
    --es guest2_apk /data/data/$PKG/files/guest2.apk --es guest2_apk_sha256 "$S2" \
    --ez load_guest true --ez launch_guest true --es run_id "$rid" \
    --es _c_diag_nonce "$nonce" > "$OUT/am_$rid.txt" 2>&1 || die "am start failed ($rid)"
  grep -q "Status: ok" "$OUT/am_$rid.txt" || die "launch rejected ($rid)"
  grep -q "SMOKE load_guest=ok=true" "$OUT/logcat_probe_$rid.txt" 2>/dev/null || true
  sleep 20
  $ADB logcat -d -s Container:I ContainerNative:I GuestApp:I AndroidRuntime:E > "$log" 2>&1 || die "logcat failed ($rid)"
  [[ -s "$log" ]] || die "logcat empty ($rid)"
  grep -q "SMOKE load_guest=ok=true" "$log" || die "load receipt missing ($rid)"
}

step "run1 (cold, both guests)"
run_pair "$OUT/run1.log" "$TS-r1"
step "run2 (restart, cookie retention)"
run_pair "$OUT/run2.log" "$TS-r2"

step "collect profile dirs"
$ADB shell "ls /data/data/$PKG" > "$OUT/dirs.txt" 2>&1 || die "ls data dir failed"
grep -q "app_webview_" "$OUT/dirs.txt" || die "no webview profile dir created"

step "assert"
python3 "$ROOT/scripts/verify_webview_isolation.py" \
  --run1 "$OUT/run1.log" --run2 "$OUT/run2.log" --dirs "$OUT/dirs.txt" \
  --run-id-1 "$TS-r1" | tee "$OUT/assert.txt"
RC=${PIPESTATUS[0]}
$ADB logcat -d -b crash > "$OUT/crash.txt" 2>&1 || RC=1
grep -q "FATAL EXCEPTION" "$OUT/crash.txt" && RC=1
echo "exit=$RC" >> "$OUT/meta.txt"
echo "artifacts=$OUT"
exit "$RC"
