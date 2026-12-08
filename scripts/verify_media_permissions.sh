#!/usr/bin/env bash
# G2.5 媒体权限三态 + Picker 可见性 + 撤权重启。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
PKG=com.elegy.container
ACT="$PKG/.debug.DebugActivity"
TARGET=com.elegy.container.debug.DebugActivity
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
GUEST="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"
OUT="$ROOT/artifacts/media-perms-$TS"
if [[ -n "$SERIAL" ]]; then ADB="$ADB -s $SERIAL"; fi
die() { echo "FAIL  $*"; exit 1; }
mkdir -p "$OUT"
{ echo "gate=media-perms"; echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  cp "$APK" "$OUT/installed-probe.apk"; cp "$GUEST" "$OUT/installed-guest.apk"
  echo "apk_sha256=$(shasum -a 256 "$APK" | cut -d' ' -f1)"
  echo "guest_sha256=$(shasum -a 256 "$GUEST" | cut -d' ' -f1)"
  echo "device_serial=${SERIAL:-default}"
  echo "sdk=$($ADB shell getprop ro.build.version.sdk | tr -d '\r')" } > "$OUT/meta.txt"
$ADB install -r -d "$APK" >/dev/null 2>&1 || die install
$ADB shell pm clear "$PKG" >/dev/null 2>&1 || die clear
$ADB push "$GUEST" /data/local/tmp/g1.apk >/dev/null 2>&1 || die push
SHA="$(shasum -a 256 "$GUEST" | cut -d' ' -f1)"
$ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/g1.apk /data/data/$PKG/files/guest.apk; chown \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG/files/guest.apk; chmod 400 /data/data/$PKG/files/guest.apk; restorecon /data/data/$PKG/files/guest.apk" >/dev/null 2>&1 || die stage

launch() {
  local log="$1" rid="$2" nonce
  $ADB shell am force-stop "$PKG" >/dev/null 2>&1 || true
  nonce="$($ADB shell content call --uri content://com.elegy.container.diag --method mintLaunchNonce --extra "target:s:$TARGET" | sed -n 's/.*nonce=\([0-9a-f]\{64\}\).*/\1/p')"
  [[ -n "$nonce" ]] || die "nonce $rid"
  $ADB logcat -c
  $ADB shell am start -W -n "$ACT" --es guest_apk /data/data/$PKG/files/guest.apk --es guest_apk_sha256 "$SHA" --es guest_pkg com.elegy.guestapp --ez load_guest true --ez launch_guest true --es run_id "$rid" --es _c_diag_nonce "$nonce" >/dev/null 2>&1 || die "am $rid"
  sleep 12
  $ADB logcat -d -s Container:I GuestApp:I AndroidRuntime:E > "$log" 2>&1 || die "log $rid"
}

perm() { $ADB shell pm "$1" "$PKG" "android.permission.$2" >/dev/null 2>&1 || true; }
fail=0
ck() { local n="$1" p="$2" f="$3"; if grep -qE "$p" "$f"; then echo "PASS  $n"; else echo "FAIL  $n"; fail=1; fi; }

perm revoke READ_MEDIA_IMAGES; perm revoke READ_MEDIA_VISUAL_USER_SELECTED
launch "$OUT/denied.log" "$TS-denied"
ck "denied: img" "GUEST_MEDIA img=denied" "$OUT/denied.log"
ck "denied: vis" "GUEST_MEDIA .*vis=denied" "$OUT/denied.log"
ck "denied: picker visible" "GUEST_MEDIA .*picker=[^n]" "$OUT/denied.log"

perm revoke READ_MEDIA_IMAGES; perm grant READ_MEDIA_VISUAL_USER_SELECTED
launch "$OUT/partial.log" "$TS-partial"
ck "partial: img denied" "GUEST_MEDIA img=denied" "$OUT/partial.log"
ck "partial: vis granted" "GUEST_MEDIA .*vis=granted" "$OUT/partial.log"

perm grant READ_MEDIA_IMAGES
launch "$OUT/granted.log" "$TS-granted"
ck "granted: img" "GUEST_MEDIA img=granted" "$OUT/granted.log"
ck "granted: query ok" "GUEST_MEDIA .*query=(-?[0-9]+) err=none" "$OUT/granted.log"

perm revoke READ_MEDIA_IMAGES
launch "$OUT/revoked.log" "$TS-revoked"
ck "revoked+restart: img denied" "GUEST_MEDIA img=denied" "$OUT/revoked.log"
ck "revoked+restart: vis kept" "GUEST_MEDIA .*vis=granted" "$OUT/revoked.log"

if grep -q "FATAL EXCEPTION" "$OUT"/*.log; then echo "FAIL  fatal"; fail=1; fi
echo "exit=$fail" >> "$OUT/meta.txt"
echo "artifacts=$OUT"; exit "$fail"
