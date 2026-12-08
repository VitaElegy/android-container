#!/usr/bin/env bash
# G2.3 容器侧外部路由：宿主 exported 入口 → 冷装载 → 客体目标页。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
PKG=com.elegy.container
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
G1="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
G2="$ROOT/guest/app/build/outputs/apk/secondapp/debug/app-secondapp-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"
OUT="$ROOT/artifacts/link-entry-$TS"
if [[ -n "$SERIAL" ]]; then ADB="$ADB -s $SERIAL"; fi
die() { echo "FAIL  $*"; exit 1; }
mkdir -p "$OUT"
{
  echo "gate=link-entry"
  echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  cp "$APK" "$OUT/installed-probe.apk"
  cp "$G1" "$OUT/installed-guest.apk"
  cp "$G2" "$OUT/installed-guest2.apk"
  echo "apk_sha256=$(shasum -a 256 "$APK" | cut -d' ' -f1)"
  echo "guest_sha256=$(shasum -a 256 "$G1" | cut -d' ' -f1)"
  echo "guest2_sha256=$(shasum -a 256 "$G2" | cut -d' ' -f1)"
  echo "device_serial=${SERIAL:-default}"
} > "$OUT/meta.txt"

$ADB install -r -d "$APK" >/dev/null 2>&1 || die install
$ADB shell pm clear "$PKG" >/dev/null 2>&1 || die clear
$ADB push "$G1" /data/local/tmp/g1.apk >/dev/null 2>&1 || die push1
$ADB push "$G2" /data/local/tmp/g2.apk >/dev/null 2>&1 || die push2
$ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/g1.apk /data/data/$PKG/files/guest.apk; cp /data/local/tmp/g2.apk /data/data/$PKG/files/guest2.apk; chown \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG/files/guest*.apk; chmod 400 /data/data/$PKG/files/guest*.apk; restorecon /data/data/$PKG/files/guest*.apk" >/dev/null 2>&1 || die stage

$ADB shell am force-stop "$PKG" || true
$ADB logcat -c
$ADB shell am start -W -a android.intent.action.VIEW -d "elegy://guest/open?x=1" > "$OUT/am_positive.txt" 2>&1 || die "positive am start"
sleep 15
$ADB logcat -d -s Container:I GuestApp:I AndroidRuntime:E > "$OUT/log.txt" 2>&1 || die logcat
grep -q "LINK_ENTRY host=guest" "$OUT/log.txt" || die "no LINK_ENTRY"
grep -q "GUEST_LINK uri=elegy://guest/open?x=1" "$OUT/log.txt" || die "no GUEST_LINK uri"
grep -q "load=true launch=true" "$OUT/log.txt" || die "load/launch not both true"

$ADB shell am start -W -a android.intent.action.VIEW -d "elegy://guest2/open?x=2" > "$OUT/am_guest2.txt" 2>&1 || die "guest2 am start"
sleep 15
$ADB logcat -d -s Container:I GuestApp:I AndroidRuntime:E > "$OUT/log2.txt" 2>&1 || die logcat2
grep -q "LINK_ENTRY host=guest2 pkg=com.elegy.guestapp2" "$OUT/log2.txt" || die "no guest2 LINK_ENTRY"
grep -q "GUEST_LINK uri=elegy://guest2/open?x=2" "$OUT/log2.txt" || die "no guest2 GUEST_LINK"

NEG="$($ADB shell am start -a android.intent.action.VIEW -d "elegy://unknown/x" 2>&1)"
echo "$NEG" > "$OUT/am_negative.txt"
if ! echo "$NEG" | grep -qiE "Error|Exception|not found"; then die "unknown host accepted"; fi

$ADB logcat -d -b crash > "$OUT/crash.txt" 2>&1 || true
if grep -q "FATAL EXCEPTION" "$OUT/crash.txt"; then die "fatal"; fi
echo "PASS  LINK_ENTRY: $(grep -m1 LINK_ENTRY "$OUT/log.txt")"
echo "PASS  GUEST_LINK: $(grep -m1 GUEST_LINK "$OUT/log.txt")"
echo "PASS  unknown host rejected"
echo "artifacts=$OUT"
