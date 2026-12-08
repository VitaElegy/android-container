#!/usr/bin/env bash
# G2.1 设备门禁：正常绑定 / 真实空绑定 / 组件未解析 / 已连服务死亡 / 签名对账。
# 用法：bash scripts/verify_service_callbacks.sh [serial]
# 退出码非 0 表示门禁失败；artifacts/ 下保留日志、环境与哈希。
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-${ANDROID_SERIAL:-}}"
PKG="com.elegy.container"
ACT="$PKG/.debug.DebugActivity"
TARGET="com.elegy.container.debug.DebugActivity"
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
GUEST_APK="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"
OUT="$ROOT/artifacts/service-callbacks-$TS"

if [[ -n "$SERIAL" ]]; then ADB="$ADB -s $SERIAL"; fi
fail=0
step() { echo "== $*"; }
die() { echo "FAIL  $*"; exit 1; }

[[ -f "$APK" && -f "$GUEST_APK" ]] || die "missing apk"
mkdir -p "$OUT"
{
  echo "gate=service-callbacks"
  echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  echo "git_status=$(git -C "$ROOT" status --porcelain | tr '\n' ';')"
  git -C "$ROOT" diff --stat | sed 's/^/diff: /' 
  echo "device_serial=${SERIAL:-default}"
  echo "started_at=$(date -u +%FT%TZ)"
  cp "$APK" "$OUT/installed-probe.apk" 2>/dev/null || true
  cp "$GUEST_APK" "$OUT/installed-guest.apk" 2>/dev/null || true
  git -C "$ROOT" diff > "$OUT/worktree.diff" 2>/dev/null || true
} > "$OUT/meta.txt"

APK_SHA="$(shasum -a 256 "$APK" | cut -d' ' -f1)"
GUEST_SHA="$(shasum -a 256 "$GUEST_APK" | cut -d' ' -f1)"

step "record environment"
{
  echo "run_id=$TS"
  echo "device=$($ADB shell getprop ro.product.model | tr -d '\r')"
  echo "sdk=$($ADB shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "fingerprint=$($ADB shell getprop ro.build.fingerprint | tr -d '\r')"
  echo "page_size=$($ADB shell getconf PAGE_SIZE | tr -d '\r')"
  echo "webview=$($ADB shell dumpsys webviewupdate | grep -m1 'Current WebView package' | tr -d '\r')"
  echo "apk=$APK"
  echo "apk_sha256=$APK_SHA"
  echo "guest_apk=$GUEST_APK"
  echo "guest_sha256=$GUEST_SHA"
} | tee "$OUT/env.txt"

step "install probe apk (downgrade allowed)"
$ADB install -r -d "$APK" > "$OUT/install.txt" 2>&1 || die "install failed: $(tail -1 "$OUT/install.txt")"
$ADB shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true

step "stage guest apk"
$ADB push "$GUEST_APK" /data/local/tmp/guestapp.apk > /dev/null 2>&1 || die "push failed"
GUEST_IN_APP="/data/data/$PKG/files/guest.apk"
$ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/guestapp.apk $GUEST_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $GUEST_IN_APP; chmod 400 $GUEST_IN_APP; restorecon $GUEST_IN_APP" \
  > "$OUT/stage.txt" 2>&1 || die "stage failed"
$ADB shell "ls -l $GUEST_IN_APP" >> "$OUT/stage.txt" 2>&1 || die "stage verify failed"
grep -q "guest.apk" "$OUT/stage.txt" || die "staged file missing"

# 与 verify_phase12.sh 一致：最后一次 force-stop 之后才签发 nonce，
# 否则 :hs 进程重启会清空内存中的 nonce。
step "force-stop then mint diag nonce"
$ADB shell am force-stop "$PKG" || true
NONCE="$($ADB shell content call --uri content://com.elegy.container.diag \
  --method mintLaunchNonce --extra "target:s:$TARGET" 2>&1 \
  | sed -n 's/.*nonce=\([0-9a-f]\{64\}\).*/\1/p')"
[[ -n "$NONCE" ]] || die "mint nonce failed"

step "launch guest"
$ADB logcat -c || die "logcat clear failed"
$ADB shell am start -W -n "$ACT" \
  --es guest_apk "$GUEST_IN_APP" --es guest_apk_sha256 "$GUEST_SHA" \
  --ez load_guest true --ez launch_guest true --es run_id "$TS" \
  --es _c_diag_nonce "$NONCE" > "$OUT/am_start.txt" 2>&1
START_RC=$?
[[ $START_RC -eq 0 ]] || die "am start rc=$START_RC"
sleep 20

step "capture logcat (before kill)"
$ADB logcat -d -s Container:I ContainerNative:I GuestApp:I AndroidRuntime:E \
  > "$OUT/logcat.txt" 2>&1 || die "logcat capture failed"
[[ -s "$OUT/logcat.txt" ]] || die "logcat empty"

REMOTE_PID="$(sed -n 's/.*GUEST_REMOTE_SVC_ONCREATE pid=\([0-9][0-9]*\).*/\1/p' "$OUT/logcat.txt" | head -1)"
KILL_RC=1
BEFORE_MS="$($ADB shell date +%s%3N | tr -d '\r')"
if [[ -n "$REMOTE_PID" ]]; then
  step "kill remote service process pid=$REMOTE_PID"
  $ADB shell "kill -9 $REMOTE_PID" > "$OUT/kill.txt" 2>&1
  KILL_RC=$?
else
  echo "FAIL  remote service never connected"
  fail=1
fi
sleep 6
AFTER_MS="$($ADB shell date +%s%3N | tr -d '\r')"
[[ -n "$BEFORE_MS" && -n "$AFTER_MS" ]] || die "device time markers failed"

step "capture logcat (after kill)"
$ADB logcat -d -v epoch -s Container:I ContainerNative:I GuestApp:I AndroidRuntime:E \
  > "$OUT/logcat_final.txt" 2>&1 || die "final logcat capture failed"
$ADB logcat -d -b crash > "$OUT/crash.txt" 2>&1 || fail=1

step "assert"
python3 "$ROOT/scripts/verify_service_callbacks.py" \
  --pre "$OUT/logcat.txt" --post "$OUT/logcat_final.txt" \
  --run-id "$TS" --kill-rc "$KILL_RC" \
  --before-ms "$BEFORE_MS" --after-ms "$AFTER_MS" | tee "$OUT/assert.txt"
[[ ${PIPESTATUS[0]} -eq 0 ]] || fail=1

# G2.1-f 需要真实 framework 派发路径的 ACTUAL/OK，当前未触发，仅校验表结构。
python3 "$ROOT/scripts/verify_binder_signatures.py" --selftest | tee "$OUT/signatures.txt"
[[ ${PIPESTATUS[0]} -eq 0 ]] || fail=1

echo "exit=$fail" >> "$OUT/meta.txt"
echo "artifacts=$OUT"
exit "$fail"
