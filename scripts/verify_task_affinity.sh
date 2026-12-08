#!/usr/bin/env bash
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"; SERIAL="${1:-}"
PKG=com.elegy.container; ACT="$PKG/.debug.DebugActivity"; TARGET=com.elegy.container.debug.DebugActivity
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
GUEST="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"; OUT="$ROOT/artifacts/task-affinity-$TS"
[[ -n "$SERIAL" ]] && ADB="$ADB -s $SERIAL"
die() { echo "FAIL  $*"; exit 1; }; step() { echo "== $*"; }
mkdir -p "$OUT"
{ echo "gate=task-affinity"; echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  cp "$APK" "$OUT/installed-probe.apk"; cp "$GUEST" "$OUT/installed-guest.apk"
  git -C "$ROOT" diff > "$OUT/worktree.diff" 2>/dev/null || true; } > "$OUT/meta.txt"

$ADB install -r -d "$APK" >/dev/null 2>&1 || die install
$ADB shell pm clear "$PKG" >/dev/null 2>&1 || die clear
$ADB shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
$ADB push "$GUEST" /data/local/tmp/g1.apk >/dev/null 2>&1 || die push
SHA="$(shasum -a 256 "$GUEST" | cut -d' ' -f1)"
$ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/g1.apk /data/data/$PKG/files/guest.apk; chown \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG/files/guest.apk; chmod 400 /data/data/$PKG/files/guest.apk; restorecon /data/data/$PKG/files/guest.apk" >/dev/null 2>&1 || die stage

$ADB shell am force-stop "$PKG" || true
NONCE="$($ADB shell content call --uri content://com.elegy.container.diag --method mintLaunchNonce --extra "target:s:$TARGET" | sed -n 's/.*nonce=\([0-9a-f]\{64\}\).*/\1/p')"
[[ -n "$NONCE" ]] || die nonce
$ADB logcat -c
$ADB shell am start -W -n "$ACT" --es guest_apk /data/data/$PKG/files/guest.apk --es guest_apk_sha256 "$SHA" \
  --es guest_pkg com.elegy.guestapp --ez load_guest true --ez launch_guest true --es run_id "$TS" \
  --es _c_diag_nonce "$NONCE" > "$OUT/am.txt" 2>&1 || die am
grep -q "Status: ok" "$OUT/am.txt" || die reject
sleep 15
$ADB logcat -d -s Container:I ContainerNative:I GuestApp:I AndroidRuntime:E > "$OUT/log.txt" 2>&1 || die logcat
N=$(grep -c "GUEST_AFFINITY index=" "$OUT/log.txt" | head -1)
fail=0
if [ "$N" -eq 16 ]; then echo "PASS  16 distinct buckets created (17 affinities)"; else echo "FAIL  affinity count=$N (expected 16)"; fail=1; fi
if grep -q "TASK_BUCKET_FULL guest=com.elegy.guestapp key=com.elegy.guestapp.aff16" "$OUT/log.txt"; then
  echo "PASS  17th affinity diagnosed as bucket exhaustion"
else
  echo "FAIL  no bucket exhaustion for 17th affinity"; fail=1
fi
if grep -q "FATAL EXCEPTION" "$OUT/log.txt"; then echo "FAIL  fatal"; fail=1; fi
echo "exit=$fail" >> "$OUT/meta.txt"
echo "artifacts=$OUT"
exit "$fail"
