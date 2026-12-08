#!/usr/bin/env bash
# G2.3 对照：extsender 应用内发起 VIEW（原生 vs 容器），含失败与浏览器 caller 对照。
set -uo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
PKG=com.elegy.container
EXT=com.elegy.extsender
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
GUEST="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
EXTAPK="$ROOT/tools/extsender/build/outputs/apk/debug/extsender-debug.apk"
TS="$(date +%Y%m%d-%H%M%S)"
OUT="$ROOT/artifacts/link-contrast-$TS"
if [[ -n "$SERIAL" ]]; then ADB="$ADB -s $SERIAL"; fi
die() { echo "FAIL  $*"; exit 1; }
mkdir -p "$OUT"
{
  echo "gate=link-contrast"
  echo "git_commit=$(git -C "$ROOT" rev-parse HEAD)"
  cp "$APK" "$OUT/installed-probe.apk"
  cp "$GUEST" "$OUT/installed-guest.apk"
  cp "$EXTAPK" "$OUT/installed-extsender.apk"
  echo "apk_sha256=$(shasum -a 256 "$APK" | cut -d' ' -f1)"
  echo "guest_sha256=$(shasum -a 256 "$GUEST" | cut -d' ' -f1)"
  echo "ext_sha256=$(shasum -a 256 "$EXTAPK" | cut -d' ' -f1)"
  echo "device_serial=${SERIAL:-default}"
} > "$OUT/meta.txt"

$ADB install -r -d "$APK" >/dev/null 2>&1 || die install-probe
$ADB install -r -d "$EXTAPK" >/dev/null 2>&1 || die install-ext
$ADB shell pm clear "$PKG" >/dev/null 2>&1 || die clear
$ADB push "$GUEST" /data/local/tmp/g1.apk >/dev/null 2>&1 || die push
$ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/g1.apk /data/data/$PKG/files/guest.apk; chown \$(stat -c %u:%g /data/data/$PKG) /data/data/$PKG/files/guest.apk; chmod 400 /data/data/$PKG/files/guest.apk; restorecon /data/data/$PKG/files/guest.apk" >/dev/null 2>&1 || die stage
$ADB shell am force-stop "$PKG" || true
$ADB logcat -c

send() { # case uri component
  local case="$1" uri="$2" comp="${3:-}"
  if [[ -n "$comp" ]]; then
    $ADB shell am start -W -n "$EXT/.SendViewActivity" --es case "$case" --es uri "$uri" --es component "$comp" >/dev/null 2>&1
  else
    $ADB shell am start -W -n "$EXT/.SendViewActivity" --es case "$case" --es uri "$uri" >/dev/null 2>&1
  fi
  sleep 12
}

send N1 "extsender://open?src=app"
send C1 "elegy://guest/open?src=app"
send C2 "elegy://guest/open?src=explicit" "com.elegy.guestapp/com.elegy.guestapp.LinkTargetActivity"
send C3 "elegy://unknown/x"
$ADB shell am start -a android.intent.action.VIEW -d "elegy://guest/open?src=browser" >/dev/null 2>&1 || true
sleep 12

$ADB logcat -d -s Container:I GuestApp:I ExtSender:I AndroidRuntime:E > "$OUT/log.txt" 2>&1 || die logcat
fail=0
ck() { local name="$1" pat="$2"; if grep -qE "$pat" "$OUT/log.txt"; then echo "PASS  $name"; else echo "FAIL  $name"; fail=1; fi; }
ck "N1 native app caller" "SEND_VIEW case=N1 .*result=ok"
ck "N1 native link caller-null" "EXT_LINK uri=extsender://open\?src=app caller=null action=android.intent.action.VIEW"
ck "C1 container ok" "SEND_VIEW case=C1 .*result=ok"
ck "C1 guest caller-null" "GUEST_LINK uri=elegy://guest/open\?src=app caller=null action=android.intent.action.VIEW"
ck "C2 explicit guest fails" "SEND_VIEW case=C2 .*result=fail:ActivityNotFoundException"
ck "C3 unknown host fails" "SEND_VIEW case=C3 .*result=fail:ActivityNotFoundException"
ck "B1 browser caller null" "GUEST_LINK uri=elegy://guest/open\?src=browser caller=null"
$ADB logcat -d -b crash > "$OUT/crash.txt" 2>&1 || true
if grep -q "FATAL EXCEPTION" "$OUT/crash.txt"; then echo "FAIL  fatal"; fail=1; fi
echo "exit=$fail" >> "$OUT/meta.txt"
echo "artifacts=$OUT"
exit "$fail"
