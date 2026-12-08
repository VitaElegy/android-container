#!/usr/bin/env bash
# G2.2-f：保持同一 :hs，回收 A → 首次装载 B → A 回读。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
PKG="com.elegy.container"; ACT="$PKG/.debug.DebugActivity"
TARGET="com.elegy.container.debug.DebugActivity"
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
G1="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
G2="$ROOT/guest/app/build/outputs/apk/secondapp/debug/app-secondapp-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"; OUT="$ROOT/artifacts/webview-hs-$TS"
[[ -n "$SERIAL" ]] && ADB="$ADB -s $SERIAL"
die() { echo "FAIL  $*"; exit 1; }
step() { echo "== $*"; }
mkdir -p "$OUT"
{
  echo "gate=webview-hs-reuse"; echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  echo "git_status=$(git -C "$ROOT" status --porcelain | tr '\n' ';')"
  git -C "$ROOT" diff --stat | sed 's/^/diff: /'
  echo "device_serial=${SERIAL:-default}"; echo "started_at=$(date -u +%FT%TZ)"
  echo "apk_sha256=$(shasum -a 256 "$APK" | cut -d' ' -f1)"
  echo "guestA_sha256=$(shasum -a 256 "$G1" | cut -d' ' -f1)"
  echo "guestB_sha256=$(shasum -a 256 "$G2" | cut -d' ' -f1)"
  cp "$APK" "$OUT/installed-probe.apk" 2>/dev/null || true
  cp "$G1" "$OUT/installed-guest.apk" 2>/dev/null || true
  cp "$G2" "$OUT/installed-guest2.apk" 2>/dev/null || true
  git -C "$ROOT" diff > "$OUT/worktree.diff" 2>/dev/null || true
} > "$OUT/meta.txt"

step "install + fresh"
$ADB install -r -d "$APK" > "$OUT/install.txt" 2>&1; [[ $? -eq 0 ]] || die "install"
$ADB shell pm clear "$PKG" >/dev/null 2>&1; [[ $? -eq 0 ]] || die "pm clear"
$ADB shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
$ADB push "$G1" /data/local/tmp/g1.apk >/dev/null 2>&1 || die "push A"
$ADB push "$G2" /data/local/tmp/g2.apk >/dev/null 2>&1 || die "push B"
$ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/g1.apk /data/data/$PKG/files/guest.apk; cp /data/local/tmp/g2.apk /data/data/$PKG/files/guest2.apk; chown \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG/files/guest*.apk; chmod 400 /data/data/$PKG/files/guest*.apk; restorecon /data/data/$PKG/files/guest*.apk" > "$OUT/stage.txt" 2>&1 || die "stage"

mint() {
  $ADB shell content call --uri content://com.elegy.container.diag \
    --method mintLaunchNonce --extra "target:s:$TARGET" 2>&1 \
    | sed -n 's/.*nonce=\([0-9a-f]\{64\}\).*/\1/p'
}

launch() { # log rid apk sha pkg
  local log="$1" rid="$2" apk="$3" sha="$4" gpkg="$5" nonce
  nonce="$(mint)"; [[ -n "$nonce" ]] || die "nonce ($rid)"
  $ADB logcat -c || die "logcat clear"
  $ADB shell am start -W -n "$ACT" -f 0x10008000 --es guest_apk "$apk" --es guest_apk_sha256 "$sha" \
    --es guest_pkg "$gpkg" --ez load_guest true --ez launch_guest true --es run_id "$rid" \
    --es _c_diag_nonce "$nonce" > "$OUT/am_$rid.txt" 2>&1 || die "am start ($rid)"
  grep -q "Status: ok" "$OUT/am_$rid.txt" || die "launch rejected ($rid)"
  sleep 18
  $ADB logcat -d -s Container:I ContainerNative:I GuestApp:I AndroidRuntime:E > "$log" 2>&1 || die "logcat ($rid)"
  grep -q "SMOKE load_guest=ok=true" "$log" || die "load receipt ($rid)"
}

kill_pids() { $ADB shell "kill -9 $*" >/dev/null 2>&1 || true; }

host_pid() { sed -n 's/.*SMOKE process=com.elegy.container pid=\([0-9]*\).*/\1/p' "$1" | head -1; }
hs_pid() { sed -n 's/.*registry_ping=ok=true proc=com.elegy.container:hs pid=\([0-9]*\).*/\1/p' "$1" | head -1; }
slot_pid() { sed -n 's/.*GUEST_WEBVIEW_MAIN_INIT pid=\([0-9]*\).*/\1/p' "$1" | head -1; }
web_pid() { sed -n 's/.*GUEST_WEBVIEW_REMOTE_INIT pid=\([0-9]*\).*/\1/p' "$1" | head -1; }

wait_death() { # pkg baseline
  local base="$2" n
  for _ in $(seq 1 20); do
    n="$($ADB logcat -d -s Container:I | grep -c "SLOT_DEATH pkg=$1" || true)"
    [[ "${n:-0}" -gt "$base" ]] && return 0
    sleep 1
  done
  return 1
}

step "A1 cold (fresh :hs)"
$ADB shell am force-stop "$PKG" || true
launch "$OUT/a1.log" "$TS-a1" /data/data/$PKG/files/guest.apk "$(shasum -a 256 "$G1"|cut -d' ' -f1)" com.elegy.guestapp
HS0="$(hs_pid "$OUT/a1.log")"; [[ -n "$HS0" ]] || die "no :hs pid"

for i in 2 3 4; do
  step "A$i cold (keep :hs $HS0)"
  H="$(host_pid "$OUT/a$((i-1)).log")"; S="$(slot_pid "$OUT/a$((i-1)).log")"
  W="$(web_pid "$OUT/a$((i-1)).log")"
  BASE="$($ADB logcat -d -s Container:I | grep -c 'SLOT_DEATH pkg=com.elegy.guestapp' || true)"
  kill_pids "$H" "$S" "$W"
  wait_death com.elegy.guestapp "$BASE" || echo "WARN  no SLOT_DEATH for A$i"
  launch "$OUT/a$i.log" "$TS-a$i" /data/data/$PKG/files/guest.apk "$(shasum -a 256 "$G1"|cut -d' ' -f1)" com.elegy.guestapp
  HSi="$(hs_pid "$OUT/a$i.log")"
  [[ "$HSi" == "$HS0" ]] || die ":hs changed at A$i: $HS0 -> $HSi"
done
$ADB shell "ls /data/data/$PKG" > "$OUT/dirsA.txt" 2>&1 || die "ls A"

step "recycle A, first-load B in same :hs"
H="$(host_pid "$OUT/a4.log")"; S="$(slot_pid "$OUT/a4.log")"
W="$(web_pid "$OUT/a4.log")"
BASE="$($ADB logcat -d -s Container:I | grep -c 'SLOT_DEATH pkg=com.elegy.guestapp' || true)"
kill_pids "$S" "$W"
wait_death com.elegy.guestapp "$BASE" || die "no SLOT_DEATH after A recycle"
launch "$OUT/b.log" "$TS-b" /data/data/$PKG/files/guest2.apk "$(shasum -a 256 "$G2"|cut -d' ' -f1)" com.elegy.guestapp2
[[ "$(hs_pid "$OUT/b.log")" == "$HS0" ]] || die ":hs changed at B"
$ADB shell "ls /data/data/$PKG" > "$OUT/dirsB.txt" 2>&1 || die "ls B"

step "recycle B, A readback (A5)"
S="$(slot_pid "$OUT/b.log")"
W="$(web_pid "$OUT/b.log")"
BASE="$($ADB logcat -d -s Container:I | grep -c 'SLOT_DEATH pkg=com.elegy.guestapp2' || true)"
kill_pids "$S" "$W"
wait_death com.elegy.guestapp2 "$BASE" || die "no SLOT_DEATH after B recycle"
launch "$OUT/a5.log" "$TS-a5" /data/data/$PKG/files/guest.apk "$(shasum -a 256 "$G1"|cut -d' ' -f1)" com.elegy.guestapp
[[ "$(hs_pid "$OUT/a5.log")" == "$HS0" ]] || die ":hs changed at A5"

step "assert"
python3 "$ROOT/scripts/verify_webview_hs_reuse.py" \
  --a1 "$OUT/a1.log" --a2 "$OUT/a2.log" --a3 "$OUT/a3.log" \
  --a4 "$OUT/a4.log" --b "$OUT/b.log" --a5 "$OUT/a5.log" --dirs "$OUT/dirsB.txt" \
  --prefix "$TS" | tee "$OUT/assert.txt"
RC=${PIPESTATUS[0]}
$ADB logcat -d -b crash > "$OUT/crash.txt" 2>&1 || RC=1
grep -q "FATAL EXCEPTION" "$OUT/crash.txt" && RC=1
echo "hs_pid=$HS0" >> "$OUT/meta.txt"; echo "exit=$RC" >> "$OUT/meta.txt"
echo "artifacts=$OUT"; exit "$RC"
