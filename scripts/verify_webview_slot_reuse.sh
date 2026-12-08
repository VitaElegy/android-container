#!/usr/bin/env bash
# G2.2 同槽复用：A 跑三次冷启动 → 回收（保留 profile）→ B 占用同一槽。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
PKG="com.elegy.container"; ACT="$PKG/.debug.DebugActivity"
TARGET="com.elegy.container.debug.DebugActivity"
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
G1="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
G2="$ROOT/guest/app/build/outputs/apk/secondapp/debug/app-secondapp-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"; OUT="$ROOT/artifacts/webview-slot-$TS"
[[ -n "$SERIAL" ]] && ADB="$ADB -s $SERIAL"
die() { echo "FAIL  $*"; exit 1; }
step() { echo "== $*"; }
mkdir -p "$OUT"
{
  echo "gate=webview-slot-reuse"; echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  echo "git_dirty=$(git -C "$ROOT" status --porcelain | wc -l | tr -d ' ')"
  echo "device_serial=${SERIAL:-default}"; echo "started_at=$(date -u +%FT%TZ)"
  echo "apk_sha256=$(shasum -a 256 "$APK" | cut -d' ' -f1)"
  echo "guestA_sha256=$(shasum -a 256 "$G1" | cut -d' ' -f1)"
  echo "guestB_sha256=$(shasum -a 256 "$G2" | cut -d' ' -f1)"
} > "$OUT/meta.txt"

step "install + fresh"
$ADB install -r -d "$APK" > "$OUT/install.txt" 2>&1 || die "install failed"
$ADB shell pm clear "$PKG" >/dev/null 2>&1 || die "pm clear failed"
$ADB shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
$ADB push "$G1" /data/local/tmp/g1.apk >/dev/null 2>&1 || die "push A failed"
$ADB push "$G2" /data/local/tmp/g2.apk >/dev/null 2>&1 || die "push B failed"
$ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/g1.apk /data/data/$PKG/files/guest.apk; cp /data/local/tmp/g2.apk /data/data/$PKG/files/guest2.apk; chown \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG/files/guest*.apk; chmod 400 /data/data/$PKG/files/guest*.apk; restorecon /data/data/$PKG/files/guest*.apk" > "$OUT/stage.txt" 2>&1 || die "stage failed"

run_one() { # apk sha log rid pkg [extra args...]
  local apk="$1" sha="$2" log="$3" rid="$4" gpkg="$5"; shift 5
  local nonce
  $ADB shell am force-stop "$PKG" || true
  nonce="$($ADB shell content call --uri content://com.elegy.container.diag \
    --method mintLaunchNonce --extra "target:s:$TARGET" 2>&1 \
    | sed -n 's/.*nonce=\([0-9a-f]\{64\}\).*/\1/p')"
  [[ -n "$nonce" ]] || die "mint nonce failed ($rid)"
  $ADB logcat -c || die "logcat clear failed"
  $ADB shell am start -W -n "$ACT" --es guest_apk "$apk" --es guest_apk_sha256 "$sha" \
    --es guest_pkg "$gpkg" --ez load_guest true --ez launch_guest true --es run_id "$rid" \
    --es _c_diag_nonce "$nonce" "$@" > "$OUT/am_$rid.txt" 2>&1 || die "am start failed ($rid)"
  grep -q "Status: ok" "$OUT/am_$rid.txt" || die "launch rejected ($rid)"
  sleep 18
  $ADB logcat -d -s Container:I ContainerNative:I GuestApp:I AndroidRuntime:E > "$log" 2>&1 || die "logcat failed ($rid)"
  [[ -s "$log" ]] || die "logcat empty ($rid)"
  grep -q "SMOKE load_guest=ok=true" "$log" || die "load receipt missing ($rid)"
}

step "A cold #1 (both guests)"
run_one /data/data/$PKG/files/guest.apk "$(shasum -a 256 "$G1" | cut -d' ' -f1)" "$OUT/run1.log" "$TS-r1" com.elegy.guestapp \
  --es guest2_apk /data/data/$PKG/files/guest2.apk --es guest2_apk_sha256 "$(shasum -a 256 "$G2" | cut -d' ' -f1)"
step "A cold #2"
run_one /data/data/$PKG/files/guest.apk "$(shasum -a 256 "$G1" | cut -d' ' -f1)" "$OUT/run2.log" "$TS-r2" com.elegy.guestapp
step "A cold #3"
run_one /data/data/$PKG/files/guest.apk "$(shasum -a 256 "$G1" | cut -d' ' -f1)" "$OUT/run3.log" "$TS-r3" com.elegy.guestapp
$ADB shell "ls /data/data/$PKG" > "$OUT/dirsA.txt" 2>&1 || die "ls A failed"

step "recycle A slot (profile retained)"
SLOT_PID="$(sed -n 's/.*GUEST_WEBVIEW_MAIN cookie_before=.*/&/p' "$OUT/run3.log" | head -1 | awk '{print $3}')"
[[ -n "$SLOT_PID" ]] || die "cannot find A slot pid"
echo "kill slot pid=$SLOT_PID" | tee -a "$OUT/meta.txt"
$ADB shell "kill -9 $SLOT_PID" > "$OUT/slotkill.txt" 2>&1 || die "kill slot failed"
DEAD=0
for _i in $(seq 1 10); do
  $ADB logcat -d -s Container:I | grep -q "SLOT_DEATH pkg=com.elegy.guestapp" && { DEAD=1; break; }
  sleep 1
done
[[ $DEAD -eq 1 ]] || die "no SLOT_DEATH for A"
# 阻止恢复重启占用槽位；随后 B 走正常的冷装载路径。
$ADB shell am force-stop "$PKG" || true
sleep 2
$ADB logcat -d -s Container:I | grep -m1 "SLOT_DEATH pkg=com.elegy.guestapp" >> "$OUT/meta.txt" || true

step "B cold into recycled slot"
run_one /data/data/$PKG/files/guest2.apk "$(shasum -a 256 "$G2" | cut -d' ' -f1)" "$OUT/runB.log" "$TS-rb" com.elegy.guestapp2
$ADB shell "ls /data/data/$PKG" > "$OUT/dirsB.txt" 2>&1 || die "ls B failed"

step "assert"
python3 "$ROOT/scripts/verify_webview_slot_reuse.py" \
  --run1 "$OUT/run1.log" --run2 "$OUT/run2.log" --run3 "$OUT/run3.log" --runB "$OUT/runB.log" \
  --dirsA "$OUT/dirsA.txt" --dirsB "$OUT/dirsB.txt" | tee "$OUT/assert.txt"
RC=${PIPESTATUS[0]}
$ADB logcat -d -b crash > "$OUT/crash.txt" 2>&1 || true
grep -q "FATAL EXCEPTION" "$OUT/crash.txt" && RC=1
echo "exit=$RC" >> "$OUT/meta.txt"
echo "artifacts=$OUT"; exit "$RC"
