#!/usr/bin/env bash
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"; SERIAL="${1:-}"
PKG=com.elegy.container; ACT="$PKG/.debug.DebugActivity"; TARGET=com.elegy.container.debug.DebugActivity
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
GUEST="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"; OUT="$ROOT/artifacts/pi-semantics-$TS"
[[ -n "$SERIAL" ]] && ADB="$ADB -s $SERIAL"
die() { echo "FAIL  $*"; exit 1; }; step() { echo "== $*"; }
mkdir -p "$OUT"
{ echo "gate=pi-semantics"; echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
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
fail=0
ck() { local n="$1" p="$2"; if grep -qE "$p" "$OUT/log.txt"; then echo "PASS  $n"; else echo "FAIL  $n"; fail=1; fi; }
ck "immutable sent" "GUEST_PI_SENT mode=immutable"
ck "immutable ignores fill-in" "GUEST_PI_TARGET mode=immutable v=imm x=null"
ck "mutable sent" "GUEST_PI_SENT mode=mutable"
ck "mutable keeps v, fills x" "GUEST_PI_TARGET mode=mutable v=mut x=fill"
ck "NO_CREATE before/after/cancel" "GUEST_PI_MATRIX_NOCREATE before=false after=true afterCancel=false"
ck "UPDATE_CURRENT replaces extras" "GUEST_PI_TARGET mode=update v=2"
ck "cross-process PI sent" "GUEST_PI_MATRIX_REMOTE sent"
ck "cross-process target got extra" "GUEST_REMOTE_EXTRA value=pi-cross"
ck "missing data filled" "GUEST_PI_TARGET mode=fill-missing .*data=https://fill.example/missing"
ck "existing data kept" "GUEST_PI_TARGET mode=keep-existing .*data=https://base.example/keep"
ck "immutable ignores data fill" "GUEST_PI_TARGET mode=immutable-ignore .*data=null"
if grep -q "GUEST_PI_FAIL" "$OUT/log.txt"; then echo "FAIL  PI failure"; fail=1; fi
$ADB logcat -d -b crash > "$OUT/crash.txt" 2>&1 || true
if grep -q "FATAL EXCEPTION" "$OUT/crash.txt"; then echo "FAIL  fatal"; fail=1; fi
echo "exit=$fail" >> "$OUT/meta.txt"
echo "artifacts=$OUT"
exit "$fail"
