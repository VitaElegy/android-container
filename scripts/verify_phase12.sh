#!/usr/bin/env bash
# Phase 1+2 验收：probe(非 debuggable) 包 -> 客体装载 -> 客体 Activity 双端编解码。
# 用法: scripts/verify_phase12.sh [serial]
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
. "$ROOT/scripts/logcat_archive_lib.sh" \
  || { echo "FAIL missing logcat_archive_lib.sh" >&2; exit 2; }
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
GUEST_APK="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
GUEST2_APK="$ROOT/guest/app/build/outputs/apk/secondapp/debug/app-secondapp-debug.apk"


# P5-REG-1：每次启动调试/重载 Activity 前铸造绑定精确类名的一次性 nonce。
# 只接受 :hs 门户返回的 64-hex nonce；失败即拒绝启动，绝不静默省略。
mint_diag_nonce() {
  local target="$1" out rc=0 nonce=""
  out="$($ADB shell content call --uri content://com.elegy.container.diag \
    --method mintLaunchNonce --extra "target:s:$target" 2>&1)" || rc=$?
  if (( rc != 0 )); then
    echo "FAIL mint nonce target=$target rc=$rc" >&2
    return 1
  fi
  nonce=""
  if [[ "$out" =~ nonce=([0-9a-f]{64}) ]]; then
    nonce="${BASH_REMATCH[1]}"
  fi
  if [[ -z "$nonce" ]]; then
    echo "FAIL mint nonce target=$target output=[$out]" >&2
    return 1
  fi
  printf '%s' "$nonce"
}

am_start() {
  local target="" a nonce=""
  for a in "$@"; do
    case "$a" in
      *com.elegy.container.debug.DebugActivity|*/.debug.DebugActivity)
        target="com.elegy.container.debug.DebugActivity" ;;
      *com.elegy.container.debug.ReloadActivity|*/.debug.ReloadActivity)
        target="com.elegy.container.debug.ReloadActivity" ;;
    esac
  done
  if [[ -n "$target" ]]; then
    nonce="$(mint_diag_nonce "$target")" || return 1
    set -- "$@" --es _c_diag_nonce "$nonce"
  fi
  if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
    $ADB shell am start "$@"
  else
    $ADB shell "su -c 'am start $*'"
  fi
}

PKG="com.elegy.container"
ACT="$PKG/.debug.DebugActivity"
TS="$(date +%Y%m%d-%H%M%S)"
OUT="$ROOT/artifacts/phase12-$TS"
mkdir -p "$OUT"

# P5-GATE P1：归档关键脚本与源码 SHA-256（写入失败即整轮失败）。
{
  for _f in "$APK" "$GUEST_APK" "$GUEST2_APK" \
      "$ROOT/scripts/verify_phase12.sh" "$ROOT/scripts/verify_split_res.sh" \
      "$ROOT/scripts/verify_hidden_api_negative.sh" \
      "$ROOT/scripts/verify_fortify_negative.sh" \
      "$ROOT/scripts/verify_location_consistency.sh" \
      "$ROOT/scripts/location_consistency_parse.py" \
      "$ROOT/scripts/redact_logcat.py" \
      "$ROOT/scripts/logcat_archive_lib.sh" \
      "$ROOT/scripts/expected_gates.txt" \
      "$ROOT/host/app/src/main/cpp/io_hook.c" \
      "$ROOT/host/app/src/main/java/com/elegy/container/debug/LocationConsistencyActivity.java" \
      "$ROOT/host/app/src/main/java/com/elegy/container/debug/LocationProxyProbeActivity.java" \
      "$ROOT/host/app/src/main/java/com/elegy/container/debug/LocationProfileActivity.java" \
      "$ROOT/host/app/src/main/java/com/elegy/container/debug/DiagGateProvider.java" \
      "$ROOT/host/app/src/main/java/com/elegy/container/location/LocationBinderProxy.java" \
      "$ROOT/guest/app/src/main/java/com/elegy/guestapp/LocationConsistencyProbe.java" \
      "$ROOT/host/app/build/outputs/apk/probe/app-probe.apk" \
      "$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk" \
      "$ROOT/guest/app/build/outputs/apk/secondapp/debug/app-secondapp-debug.apk"; do
    _h="$(shasum -a 256 "$_f" 2>/dev/null | awk 'NR==1{print $1}')" || exit 1
    [[ "$_h" =~ ^[0-9a-f]{64}$ ]] || { echo "FAIL provenance $_f"; exit 1; }
    printf '%s  %s\n' "$_h" "$_f"
  done
} > "$OUT/provenance_sha256.txt" || { echo "FAIL provenance write"; exit 1; }
exec 3>&1
exec > "$OUT/verify_stdout.txt" 2>&1
fail=0
GATES="$OUT/gates.tsv"
: > "$GATES"
gate_row() { printf '%s\t%s\t%s\n' "$1" "$2" "$3" >> "$GATES"; }
pass_gate() { echo "PASS  $2"; gate_row "$1" PASS "$2"; }
fail_gate() { echo "FAIL  $2"; gate_row "$1" FAIL "$2"; fail=1; }

# 从 dumpsys 行头精确解析唯一主 ActivityRecord（组件/ID/任务号）。
# 只认 topResumedActivity= 或 ResumedActivity: 行首的完整 record，避免正文夹带。
parse_top_record() {
  python3 - "$1" <<'PY'
import re, sys
path = sys.argv[1]
try:
    lines = open(path, errors="replace").read().splitlines()
except OSError:
    sys.exit(2)
top = re.compile(r'^\s*topResumedActivity=ActivityRecord\{([0-9a-f]+) u0 ([^ }]+)\}? (t[0-9]+)\}\s*$')
res = re.compile(r'^\s*ResumedActivity: ActivityRecord\{([0-9a-f]+) u0 ([^ }]+)\}? (t[0-9]+)\}\s*$')
def matches(pat):
    return [m for line in lines for m in [pat.match(line)] if m]
ms = matches(top)
if any("topResumedActivity=" in line for line in lines):
    # 有主记录行却无法按行头精确解析（夹带正文/重复/非唯一）一律拒绝。
    if len(ms) != 1:
        sys.exit(3)
else:
    ms = matches(res)
    if len(ms) != 1:
        sys.exit(3)
print("%s %s %s" % ms[0].groups())
PY
}

if [[ -n "$SERIAL" ]]; then
  ADB="$ADB -s $SERIAL"
fi

EXT_SENDER_PKG="com.elegy.extsender"
EXT_SENDER_INSTALLED=0
# 卸载清理不依赖安装标志；pm 包查询失败必须显式重试，最终无法复核“已不存在”直接判 FAIL。
# 返回 1 表示清理不可证实：最终 exit 前显式调用并把失败并入退出码，EXIT trap 兜底。
cleanup_extsender() {
  local _try _out _rc gone
  gone=0
  for _try in 1 2 3 4 5; do
    _rc=0
    _out="$($ADB shell pm list packages "$EXT_SENDER_PKG" 2>/dev/null | tr -d '\r')" || _rc=$?
    if [[ "$_rc" -ne 0 ]]; then
      echo "WARN  ExtSender pm query failed rc=$_rc (try $_try), retry"
      sleep 1
      continue
    fi
    if printf '%s\n' "$_out" | grep -qx "package:$EXT_SENDER_PKG"; then
      $ADB uninstall "$EXT_SENDER_PKG" >/dev/null 2>&1 || true
      sleep 1
      continue
    fi
    gone=1
    break
  done
  if [[ "$gone" -ne 1 ]]; then
    # 查询失败与“仍在”都不算清理完成，绝不放过可能残留的旧包。
    echo "FAIL  ExtSender cleanup unverified: pm query failed or package still present"
    fail=1
    EXT_SENDER_INSTALLED=0
    return 1
  fi
  EXT_SENDER_INSTALLED=0
  return 0
}
on_exit_cleanup() {
  local rc=$?
  cleanup_extsender || rc=1
  exit "$rc"
}
trap on_exit_cleanup EXIT

if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  GRADLE_BIN="$(ls -d "$HOME/.gradle/wrapper/dists/gradle-8.14.3-all/"*/gradle-8.14.3/bin/gradle 2>/dev/null | head -1)"
  if [[ -z "$GRADLE_BIN" ]]; then
    echo "FAIL gradle not found"; exit 4
  fi
  echo "== build probe + guest"
  "$GRADLE_BIN" --console=plain -q :host:app:assembleProbe \
    :guest:app:assembleMainappDebug :guest:app:assembleSecondappDebug || exit 4
fi

shasum -a 256 "$APK" "$GUEST_APK" "$GUEST2_APK" > "$OUT/apk_sha256.txt"

$ADB shell getconf PAGE_SIZE > "$OUT/page_size.txt" 2>/dev/null || true
MODEL="$($ADB shell getprop ro.product.model | tr -d '\r')"
SDK="$($ADB shell getprop ro.build.version.sdk | tr -d '\r')"
BTYPE="$($ADB shell getprop ro.build.type | tr -d '\r')"
ABI="$($ADB shell getprop ro.product.cpu.abi | tr -d '\r')"
PAGE="$($ADB shell getconf PAGE_SIZE | tr -d '\r')"
EXPECT_PAGE_SIZE="${EXPECT_PAGE_SIZE:-4096}"
RUN_ID="run-$(date +%s)-$$"
echo "== target: $MODEL / API $SDK / $BTYPE / $ABI / page=$PAGE run=$RUN_ID"
if [[ "$SDK" -lt 31 || "$SDK" -gt 36 ]]; then echo "FAIL unexpected API $SDK"; exit 1; fi
if [[ "$ABI" != "arm64-v8a" ]]; then echo "FAIL unexpected ABI $ABI"; exit 1; fi
if [[ "$PAGE" != "$EXPECT_PAGE_SIZE" ]]; then
  echo "FAIL page size $PAGE != expected $EXPECT_PAGE_SIZE"; exit 1
fi
echo "$RUN_ID" > "$OUT/run_id.txt"

[[ -f "$APK" ]] || { echo "missing $APK (run :host:app:assembleProbe)"; exit 2; }
[[ -f "$GUEST_APK" ]] || { echo "missing $GUEST_APK"; exit 2; }
[[ -f "$GUEST2_APK" ]] || { echo "missing $GUEST2_APK"; exit 2; }
GUEST_SHA="$(shasum -a 256 "$GUEST_APK" | awk 'NR==1{print $1}')" \
  || { echo "FAIL sha guest"; exit 1; }
GUEST2_SHA="$(shasum -a 256 "$GUEST2_APK" | awk 'NR==1{print $1}')" \
  || { echo "FAIL sha guest2"; exit 1; }

echo "== native artifact gate (16 KiB / no RWX / symbols)"
python3 "$ROOT/scripts/verify_native.py" --apk "$APK" | tee "$OUT/native_verify.txt"
for lib in libcontainer_native.so libhooktest.so; do
  if [[ "$lib" == "libcontainer_native.so" ]]; then
    nid=G_NATIVE_ELF_LIBCONTAINER
  else
    nid=G_NATIVE_ELF_LIBHOOKTEST
  fi
  nline="$(grep -E "^PASS +$lib:" "$OUT/native_verify.txt" | head -1 || true)"
  if [[ -n "$nline" ]]; then
    pass_gate "$nid" "$(printf '%s' "$nline" | sed -E 's/^PASS +//')"
  else
    fail_gate "$nid" "native ELF $lib missing"
  fi
done

SDK_DIR="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
ZIPALIGN="$SDK_DIR/build-tools/36.0.0/zipalign"
if [[ ! -x "$ZIPALIGN" ]]; then
  echo "FAIL  zipalign not found: $ZIPALIGN"
  exit 1
fi
if "$ZIPALIGN" -c -P 16 4 "$APK" >/dev/null 2>&1; then
  pass_gate G_APK_ZIPALIGN_16K "apk 16K zipalign"
else
  fail_gate G_APK_ZIPALIGN_16K "apk 16K zipalign"
  exit 1
fi

echo "== wait package manager ready"
for _i in $(seq 1 60); do
  if $ADB shell cmd package path android 2>/dev/null | grep -q "package:"; then
    break
  fi
  sleep 2
done

echo "== clean install probe apk"
$ADB uninstall "$PKG" >/dev/null 2>&1 || true
if ! $ADB install -r "$APK" >/dev/null 2>&1; then
  echo "-- install failed (cold boot?), settle 15s and retry"
  sleep 15
  $ADB install -r "$APK" >/dev/null || { echo "FAIL adb install"; exit 3; }
fi

echo "== grant POST_NOTIFICATIONS (after install)"
$ADB shell pm grant "$PKG" android.permission.POST_NOTIFICATIONS 2>/dev/null || true
$ADB shell dumpsys package "$PKG" | grep -q "POST_NOTIFICATIONS: granted=true" \
  && echo "PASS  POST_NOTIFICATIONS granted" \
  || echo "WARN  POST_NOTIFICATIONS not granted (pre-33 or policy)"

echo "== stage guest apk (read-only: ART 14+ rejects writable dex)"
GUEST_IN_APP="/data/data/$PKG/files/guest.apk"
$ADB push "$GUEST_APK" /data/local/tmp/guestapp.apk >/dev/null
stage_cmd="mkdir -p /data/data/$PKG/files; cp /data/local/tmp/guestapp.apk $GUEST_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $GUEST_IN_APP; chmod 400 $GUEST_IN_APP; restorecon $GUEST_IN_APP"
if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
  echo "-- adbd is root, staging directly"
  $ADB shell "$stage_cmd"
elif $ADB shell "su -c '$stage_cmd'" 2>/dev/null; then
  echo "-- staged via su"
else
  echo "WARN: root staging failed; trying run-as"
  $ADB shell "run-as $PKG sh -c 'cp /data/local/tmp/guestapp.apk files/guest.apk && chmod 400 files/guest.apk'"
fi
GUEST2_IN_APP="/data/data/$PKG/files/guest2.apk"
$ADB push "$GUEST2_APK" /data/local/tmp/guestapp2.apk >/dev/null
if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
  $ADB shell "cp /data/local/tmp/guestapp2.apk $GUEST2_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $GUEST2_IN_APP; chmod 400 $GUEST2_IN_APP; restorecon $GUEST2_IN_APP"
else
  $ADB shell "su -c 'cp /data/local/tmp/guestapp2.apk $GUEST2_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $GUEST2_IN_APP; chmod 400 $GUEST2_IN_APP; restorecon $GUEST2_IN_APP'"
fi
if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
  $ADB shell "ls -lZ $GUEST_IN_APP $GUEST2_IN_APP" | tee "$OUT/guest_apk.txt" || true
else
  $ADB shell "su -c 'ls -lZ $GUEST_IN_APP $GUEST2_IN_APP'" 2>/dev/null | tee "$OUT/guest_apk.txt" || true
fi
$ADB shell "sha256sum $GUEST_IN_APP $GUEST2_IN_APP" > "$OUT/device_staging_sha256.txt" 2>/dev/null || true
INSTALLED_APK="$($ADB shell pm path "$PKG" | sed -n 's/package://p' | head -1 | tr -d '\r')"
if [[ -n "$INSTALLED_APK" ]]; then
  DEV_SHA="$($ADB shell sha256sum "$INSTALLED_APK" | awk '{print $1}')"
  LOCAL_SHA="$(shasum -a 256 "$APK" | awk '{print $1}')"
  if [[ "$DEV_SHA" == "$LOCAL_SHA" ]]; then
    pass_gate G_APK_SHA_MATCH "installed apk sha matches"
  else
    fail_gate G_APK_SHA_MATCH "installed apk sha mismatch ($DEV_SHA vs $LOCAL_SHA)"
  fi
else
  fail_gate G_APK_SHA_MATCH "installed apk path missing"
fi

echo "== stage utf8 AXML"
if [[ "${SKIP_BUILD:-0}" != "1" || ! -f /tmp/utf8-axml.bin ]]; then
  python3 "$ROOT/scripts/gen_utf8_axml.py" /tmp/utf8-axml.bin >/dev/null
fi
$ADB push /tmp/utf8-axml.bin /data/local/tmp/utf8.bin >/dev/null
UTF8_IN_APP="/data/data/$PKG/files/utf8.bin"
if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
  $ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/utf8.bin $UTF8_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $UTF8_IN_APP; chmod 400 $UTF8_IN_APP; restorecon $UTF8_IN_APP"
else
  $ADB shell "su -c 'mkdir -p /data/data/$PKG/files; cp /data/local/tmp/utf8.bin $UTF8_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $UTF8_IN_APP; chmod 400 $UTF8_IN_APP; restorecon $UTF8_IN_APP'"
fi

echo "== build/stage dex split"
SPLIT_APK="/tmp/config.dex.apk"
if [[ "${SKIP_BUILD:-0}" != "1" || ! -f "$SPLIT_APK" ]]; then
  bash "$ROOT/scripts/build_dex_split.sh" "$SPLIT_APK" >/dev/null
fi
SPLIT_IN_APP="/data/data/$PKG/files/config.dex.apk"
$ADB push "$SPLIT_APK" /data/local/tmp/config.dex.apk >/dev/null
if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
  $ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/config.dex.apk $SPLIT_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $SPLIT_IN_APP; chmod 400 $SPLIT_IN_APP; restorecon $SPLIT_IN_APP"
else
  $ADB shell "su -c 'mkdir -p /data/data/$PKG/files; cp /data/local/tmp/config.dex.apk $SPLIT_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $SPLIT_IN_APP; chmod 400 $SPLIT_IN_APP; restorecon $SPLIT_IN_APP'"
fi



SMOKE_ATTEMPT=0
CRASH_READ_FAIL=0
run_smoke() {
  SMOKE_ATTEMPT=$((SMOKE_ATTEMPT + 1))
  local n=$SMOKE_ATTEMPT
  RUN_ID="${TS}_a${n}"
  $ADB logcat -c || { echo "FAIL logcat clear"; exit 1; }
  $ADB shell am force-stop "$PKG" || { echo "FAIL force-stop"; exit 1; }
  am_start -W -n "$ACT" \
    --es guest_apk "$GUEST_IN_APP" \
    --es guest2_apk "$GUEST2_IN_APP" \
    --es guest_apk_sha256 "$GUEST_SHA" \
    --es guest2_apk_sha256 "$GUEST2_SHA" \
    --es split_apk "$SPLIT_IN_APP" \
    --es split_apk_sha256 "$SPLIT_SHA" \
    --ez load_guest true \
    --ez launch_guest true --es run_id "$RUN_ID" | tee "$OUT/am_start_attempt$n.txt"
  sleep 20
  lrc=0
  logcat_capture "$OUT/logcat_attempt$n.txt" -d -s Container:I ContainerNative:I GuestApp:I System.err:W AndroidRuntime:E || lrc=$?
  if (( lrc != 0 )); then
    echo "FAIL  logcat read attempt$n rc=$lrc"
    fail=1
  fi
  crc=0
  logcat_capture "$OUT/crash_attempt$n.txt" -d -b crash || crc=$?
  if (( crc == 2 || crc == 4 )); then
    echo "FAIL  crash buffer read attempt$n rc=$crc"
    CRASH_READ_FAIL=1
    fail=1
  fi
  cp "$OUT/logcat_attempt$n.txt" "$OUT/logcat.txt"
}

SPLIT_SHA="$(shasum -a 256 "$SPLIT_APK" | awk '{print $1}')"
UTF8_SHA="$(shasum -a 256 /tmp/utf8-axml.bin | awk '{print $1}')"
cp /tmp/config.dex.apk "$OUT/fixture-config.dex.apk"
cp /tmp/utf8-axml.bin "$OUT/fixture-utf8.bin"
shasum -a 256 "$OUT/fixture-config.dex.apk" "$OUT/fixture-utf8.bin" > "$OUT/fixture_sha256.txt"
$ADB shell "sha256sum $SPLIT_IN_APP $UTF8_IN_APP" >> "$OUT/device_staging_sha256.txt" 2>/dev/null || true

echo "== utf8 axml parse self-test"
PARSE_RC=0
PARSE_BAD_RC=0
PARSE_START_RC=0
PARSE_BAD_START_RC=0
$ADB shell am force-stop "$PKG" || { echo "FAIL force-stop"; exit 1; }
$ADB logcat -c || { echo "FAIL logcat clear"; exit 1; }
am_start -W -n "$ACT" --es parse_axml "$UTF8_IN_APP" --es parse_axml_sha256 "$UTF8_SHA" >/dev/null 2>&1 || PARSE_START_RC=$?
sleep 4
prc=0
logcat_capture "$OUT/logcat_parse.txt" -d -s Container:I GuestApp:I || prc=$?
if (( prc != 0 )); then
  echo "FAIL  logcat read parse rc=$prc"; PARSE_RC=1; fail=1
fi

# 畸形 AXML：chunk size 超出文件，必须被 BinaryManifest 拒绝
python3 - <<'PY'
import struct
open('/tmp/bad-axml.bin','wb').write(struct.pack('<HHI',3,8,0x7ffffff0) + b'bad' * 16)
PY
BAD_IN_APP="/data/data/$PKG/files/bad-axml.bin"
$ADB push /tmp/bad-axml.bin /data/local/tmp/bad-axml.bin >/dev/null
BAD_SHA="$(shasum -a 256 /tmp/bad-axml.bin | awk '{print $1}')"
if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
  $ADB shell "cp /data/local/tmp/bad-axml.bin $BAD_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $BAD_IN_APP; chmod 400 $BAD_IN_APP; restorecon $BAD_IN_APP"
else
  $ADB shell "su -c 'cp /data/local/tmp/bad-axml.bin $BAD_IN_APP; chown \$(stat -c %u:%g /data/data/$PKG) $BAD_IN_APP; chmod 400 $BAD_IN_APP; restorecon $BAD_IN_APP'"
fi
$ADB shell am force-stop "$PKG" || { echo "FAIL force-stop"; exit 1; }
$ADB logcat -c || { echo "FAIL logcat clear"; exit 1; }
am_start -W -n "$ACT" --es parse_axml "$BAD_IN_APP" --es parse_axml_sha256 "$BAD_SHA" >/dev/null 2>&1 || PARSE_BAD_START_RC=$?
sleep 2
pbrc=0
logcat_capture "$OUT/logcat_parse_bad.txt" -d -s Container:I || pbrc=$?
if (( pbrc != 0 )); then
  echo "FAIL  logcat read parse_bad rc=$pbrc"; PARSE_BAD_RC=1; fail=1
fi

echo "== run smoke (load + guest startActivity e2e)"
run_smoke
if ! grep -q "GUEST_LOAD end ok=true" "$OUT/logcat.txt"; then
  echo "== cold boot / dexopt likely, settle 15s and retry once"
  sleep 15
  run_smoke
fi
if ! grep -qE "GUEST_ACTIVITY_ONCREATE pkg=com.elegy.guestapp2" "$OUT/logcat.txt" \
    || ! grep -qE "GUEST_SERVICE_ONDESTROY" "$OUT/logcat.txt"; then
  echo "== slow env: settle 8s and recapture"
  sleep 8
  lrc=0
  logcat_capture "$OUT/logcat_settle.txt" -d -s Container:I ContainerNative:I GuestApp:I System.err:W AndroidRuntime:E || lrc=$?
  if (( lrc != 0 )); then
    echo "FAIL  logcat read settle rc=$lrc"
    fail=1
  fi
  crc=0
  logcat_capture "$OUT/crash_settle.txt" -d -b crash || crc=$?
  if (( crc == 2 || crc == 4 )); then
    echo "FAIL  crash buffer read settle rc=$crc"
    CRASH_READ_FAIL=1
    fail=1
  fi
  cp "$OUT/logcat_settle.txt" "$OUT/logcat.txt"
fi
$ADB shell dumpsys activity activities > "$OUT/dumpsys_activities.txt" 2>/dev/null \
  || { echo "FAIL dumpsys activities"; exit 1; }
P2OK=0
P2ID=""; P2COMP=""; P2TASK=""
if P2INFO_OUT="$(parse_top_record "$OUT/dumpsys_activities.txt")"; then
  read -r P2ID P2COMP P2TASK <<< "$P2INFO_OUT"
  if [[ "$P2COMP" == "com.elegy.container/.stub.slot.P2Standard" ]]; then
    P2OK=1
    echo "PASS  P2 main ActivityRecord $P2ID $P2COMP $P2TASK"
  else
    echo "FAIL  P2 main ActivityRecord component=$P2COMP"; fail=1
  fi
else
  echo "FAIL  P2 main ActivityRecord not unique/parseable"; fail=1
fi

$ADB logcat -c || { echo "FAIL logcat clear"; exit 1; }
SEND_ID="ext-$(date +%s)-$$"
HOST_UID="$(grep -m1 "SMOKE process=com.elegy.container pid=" "$OUT/logcat.txt" | grep -oE "uid=[0-9]+" | head -1 | cut -d= -f2 || true)"
SENDER_PKG="$EXT_SENDER_PKG"
SENDER_UID=""
EXT_MARK_RC=0
EXT_RC=0
EXT_SENDER_APK="${EXT_SENDER_APK:-$ROOT/tools/extsender/build/outputs/apk/debug/extsender-debug.apk}"
EXT_INSTALL_RC=0
EXT_RUNAS_RC=0
RUNAS_UID=""
if [[ ! -f "$EXT_SENDER_APK" ]]; then
  echo "FAIL  ExtSender apk missing: $EXT_SENDER_APK (build :tools:extsender)"
  fail=1
else
  # 先移除可能残留的旧包：本轮结论绝不沿用设备上已有的旧组件。
  $ADB uninstall "$SENDER_PKG" >/dev/null 2>&1 || true
  $ADB install -r -t "$EXT_SENDER_APK" >/dev/null 2>&1 || EXT_INSTALL_RC=$?
  if [[ "$EXT_INSTALL_RC" -ne 0 ]]; then
    echo "FAIL  adb install $EXT_SENDER_APK rc=$EXT_INSTALL_RC (refuse stale package)"
    fail=1
  else
    EXT_SENDER_INSTALLED=1
    # 显式捕获 run-as 退出码：失败只记 FAIL，绝不让 set -e 提前终止而跳过收尾。
    RUNAS_UID="$($ADB shell "run-as $SENDER_PKG id -u" 2>/dev/null | tr -d '\r')" || EXT_RUNAS_RC=$?
    if [[ "$EXT_RUNAS_RC" -ne 0 ]]; then
      echo "FAIL  run-as $SENDER_PKG id -u rc=$EXT_RUNAS_RC"
      fail=1
      RUNAS_UID=""
    fi
    SENDER_UID="$RUNAS_UID"
  fi
fi
if [[ "$SENDER_UID" =~ ^[1-9][0-9]*$ ]] \
    && (( SENDER_UID >= 10000 )) \
    && [[ "$HOST_UID" =~ ^[1-9][0-9]*$ && "$SENDER_UID" != "$HOST_UID" ]]; then
  $ADB shell log -t Container "EXTERNAL_WINDOW_START send_id=$SEND_ID" >/dev/null 2>&1 || EXT_MARK_RC=$?
  EXT="$($ADB shell "run-as $SENDER_PKG am broadcast --user 0 -a com.elegy.guestapp.ACTION_RECEIVER --es send_id $SEND_ID" 2>&1)" || EXT_RC=$?
  sleep 2
  $ADB shell log -t Container "EXTERNAL_WINDOW_END send_id=$SEND_ID" >/dev/null 2>&1 || EXT_MARK_RC=$?
else
  EXT="ExtSender unavailable"; EXT_RC=99
  SENDER_UID="${SENDER_UID:-0}"
fi
printf 'send_id=%s sender_pkg=%s sender_uid=%s host_uid=%s rc=%s\n%s\n' \
  "$SEND_ID" "$SENDER_PKG" "$SENDER_UID" "${HOST_UID:-0}" "$EXT_RC" "$EXT" \
  > "$OUT/external_broadcast.txt"
EXT_RECEIPT_OK=0
EXT_RECEIPT="$(python3 - "$OUT/external_broadcast.txt" "$SEND_ID" "${HOST_UID:-}" <<'PY'
import re, sys
path, want_id, want_host = sys.argv[1:4]

def tokens(line):
    d = {}
    for t in line.split():
        if "=" not in t:
            continue
        k, v = t.split("=", 1)
        if k in d:
            return None
        d[k] = v
    return d

def canon(v):
    if v is None or not re.fullmatch(r"[1-9][0-9]*", v):
        return None
    return int(v)

try:
    lines = open(path, errors="replace").read().splitlines()
except OSError:
    print("FAIL receipt unreadable"); sys.exit(0)
first = lines[0] if lines else ""
d = tokens(first)
if d is None:
    print("FAIL duplicate key in receipt: " + first); sys.exit(0)
need = ("send_id", "sender_pkg", "sender_uid", "host_uid", "rc")
if any(k not in d for k in need):
    print("FAIL receipt fields missing: " + first); sys.exit(0)
if d["send_id"] != want_id:
    print("FAIL receipt send_id=%s want=%s" % (d["send_id"], want_id)); sys.exit(0)
if d["sender_pkg"] != "com.elegy.extsender":
    print("FAIL sender_pkg=%s" % d["sender_pkg"]); sys.exit(0)
sender = canon(d["sender_uid"])
host = canon(d["host_uid"])
if sender is None or host is None:
    print("FAIL non-canonical uid: sender=%s host=%s" % (d["sender_uid"], d["host_uid"]))
    sys.exit(0)
if want_host != d["host_uid"]:
    print("FAIL host_uid=%s want=%s" % (d["host_uid"], want_host)); sys.exit(0)
if sender < 10000 or sender == host:
    print("FAIL sender uid=%s host=%s not independent" % (sender, host)); sys.exit(0)
if d["rc"] != "0":
    print("FAIL broadcast rc=" + d["rc"]); sys.exit(0)
if "Broadcast completed: result=0" not in lines:
    print("FAIL no exact Broadcast completed: result=0"); sys.exit(0)
print("OK send_id=%s sender_pkg=%s sender_uid=%s host_uid=%s" % (
    d["send_id"], d["sender_pkg"], d["sender_uid"], d["host_uid"]))
PY
)"
if [[ "$EXT_RECEIPT" == OK* ]]; then
  EXT_RECEIPT_OK=1
  pass_gate G_EXT_BROADCAST_DELIVERED "external broadcast delivered ${EXT_RECEIPT#OK }"
else
  fail_gate G_EXT_BROADCAST_DELIVERED "external broadcast rejected: ${EXT_RECEIPT:-<none>} (rc=$EXT_RC)"
fi
sleep 2
EXT_LOG_RC=0
xrc=0
logcat_capture "$OUT/logcat_external.txt" -d || xrc=$?
if (( xrc != 0 )); then
  echo "FAIL  logcat read external rc=$xrc"; EXT_LOG_RC=1; fail=1
fi
# 测完不留脏包：带重试与复核的统一清理（安装失败残留的旧包同样会被移除）。
cleanup_extsender || true

echo "$RUN_ID" > "$OUT/run_id.txt"
python3 - "$OUT/logcat.txt" "$OUT/logcat_window.txt" "$RUN_ID" "$OUT/smoke_host_pid.txt" <<'PY2'
import re, sys
src, dst, want = sys.argv[1:4]
hostpid_path = sys.argv[4] if len(sys.argv) > 4 else None
lines = open(src, errors="replace").readlines()
POS_RE = re.compile(r"^[1-9][0-9]*$")

def parse(line):
    p = line.split(None, 6)
    if len(p) < 7:
        return None
    return p[2], p[3], p[5], p[6]

def smoke_anchor(line, kind):
    """精确 Container: 的 SMOKE BEGIN/END 锚点：run_id 必须唯一且等于本轮。"""
    x = parse(line)
    if not x:
        return None, None
    pid, tid, tag, msg = x
    if tag != "Container:":
        return None, None
    toks = msg.split()
    if len(toks) < 2 or toks[0] != "SMOKE" or toks[1] != kind:
        return None, None
    d = {}
    for t in toks[2:]:
        if "=" not in t:
            return None, "SMOKE %s has non k=v token: %s" % (kind, t)
        k, v = t.split("=", 1)
        if not k or not v:
            return None, "SMOKE %s has empty key/value: %s" % (kind, t)
        if k in d:
            return None, "SMOKE %s has duplicate key: %s" % (kind, k)
        d[k] = v
    if d.get("run_id") != want:
        return None, None
    # 两条锚点的日志头 PID 与 TID 都必须是规范正整数，校验通过后才允许发布宿主 PID。
    if not POS_RE.fullmatch(pid) or not POS_RE.fullmatch(tid):
        return None, "SMOKE %s has non-canonical header pid/tid: %s/%s" % (kind, pid, tid)
    return (pid, tid), None

begin = end = None
bcount = ecount = 0
for i, line in enumerate(lines):
    a, err = smoke_anchor(line, "BEGIN")
    if err:
        print("FAIL  " + err); sys.exit(1)
    if a is not None:
        bcount += 1
        begin = (i, a[0], a[1])
        continue
    a, err = smoke_anchor(line, "END")
    if err:
        print("FAIL  " + err); sys.exit(1)
    if a is not None:
        ecount += 1
        end = (i, a[0], a[1])
if bcount != 1 or ecount != 1 or begin is None or end is None \
        or begin[1:] != end[1:] or begin[0] > end[0]:
    print("FAIL  smoke window not unique/ordered")
    sys.exit(1)
# P0-13: 唯一可信宿主 PID 只能取自这两条已校验 Container: 日志的日志头 PID。
if not POS_RE.fullmatch(begin[1]):
    print("FAIL  smoke window header pid not canonical: " + begin[1])
    sys.exit(1)
if hostpid_path is not None:
    open(hostpid_path, "w").write(begin[1] + "\n")
open(dst, "w").writelines(lines[begin[0]:end[0] + 1])
PY2
if [[ $? -ne 0 ]]; then echo "FAIL  smoke window"; exit 1; fi
cp "$OUT/logcat.txt" "$OUT/logcat_full.txt"
cp "$OUT/logcat_window.txt" "$OUT/logcat.txt"

echo "== assertions"
# 窗口内 SLOT_BIND：必须来自 Container tag、同轮注册进程，且 pid 有真实 GUEST_LOAD 记录。
# REGISTRY_ONCREATE 发生在 SMOKE BEGIN 之前（nonce 消费会先拉起 :hs），
# 必须从完整未裁剪 logcat 取注册进程 PID，不能用窗口文件。
REG_SRC="$OUT/logcat_full.txt"
[[ -s "$REG_SRC" ]] || REG_SRC="$OUT/logcat.txt"
REG_PIDS="$(awk '$6=="Container:" && $7=="REGISTRY_ONCREATE" {for(i=8;i<=NF;i++) if ($i ~ /^pid=[0-9]+$/) {sub(/^pid=/,"",$i); print $i}}' "$REG_SRC" | sort -u)"
REG_CNT="$(printf '%s\n' "$REG_PIDS" | grep -cve '^$' || true)"
REG_PID="$(printf '%s\n' "$REG_PIDS" | grep -ve '^$' | head -1 || true)"
rm -f "$OUT"/guest_pids_*.txt
: > "$OUT/slot_bind.txt"
SLOT_BIND_OK=0
FULLLOG="$OUT/logcat_full.txt"
[[ -s "$FULLLOG" ]] || FULLLOG="$OUT/logcat.txt"
# P0-12: 严格逐字段解析 SLOT_BIND —— 精确 tag Container:、k=v 重复键拒绝、
# slot/gen/pid 规范十进制、同轮唯一注册 PID、真实 GUEST_LOAD 回溯。
# 只有完全合规的记录才写入 slot_bind.txt；任何一行非法即整条门禁 FAIL。
SLOT_BIND_RES="$(python3 - "$OUT/logcat.txt" "$FULLLOG" "$OUT/slot_bind.txt" "$OUT" "$REG_CNT" "$REG_PID" com.elegy.guestapp com.elegy.guestapp2 <<'PY'
import os, re, sys

log_path, full_path, out_path, out_dir = sys.argv[1:5]
regcnt, regpid = sys.argv[5], sys.argv[6]
allowed = sys.argv[7:]
SLOT_RE = re.compile(r"^(0|[1-9][0-9]*)$")
POS_RE = re.compile(r"^[1-9][0-9]*$")
fails = []
records = []

def fail(msg):
    fails.append(msg)

# 注册进程必须唯一且为规范正整数，否则本轮不存在可信的 SLOT_BIND 来源。
if regcnt != "1" or not POS_RE.fullmatch(regpid):
    fail("registry pid not unique/canonical: count=%s pid=%s"
         % (regcnt, regpid if regpid else "<none>"))

try:
    log_lines = open(log_path, errors="replace").read().splitlines()
    full_text = open(full_path, errors="replace").read()
except OSError:
    print("FAIL slot_bind log unreadable")
    sys.exit(0)

def kv(tokens):
    d = {}
    for t in tokens:
        if "=" not in t:
            return None, "token without '=': " + t
        k, v = t.split("=", 1)
        if not k or not v:
            return None, "empty key/value: " + t
        if k in d:
            return None, "duplicate key: " + k
        d[k] = v
    return d, None

def guest_load_index(text):
    """精确 Container: 的 GUEST_LOAD start 行索引：(pkg, slot_from_proc, body_pid)。

    只接受逐字段解析、行头 PID 与正文 pid= 相等的行；任何字段非法/重复的行
    都不能作为槽归属证明（也不存在退化为按 PID 归属的兜底）。
    同时维护 pid -> (pkg, slot) 反向唯一映射：同一 PID 对应两个槽归属即判 FAIL。
    """
    out = []
    rev = {}
    for line in text.splitlines():
        p = line.split(None, 6)
        if len(p) < 7 or p[5] != "Container:":
            continue
        toks = p[6].split()
        if len(toks) < 3 or toks[0] != "GUEST_LOAD" or toks[1] != "start":
            continue
        d, err = kv(toks[2:])
        if err is not None or d is None:
            continue
        m = re.fullmatch(r"com\.elegy\.container:p(0|[1-9][0-9]*)", d.get("proc", ""))
        body_pid = d.get("pid", "")
        header_pid = p[2]
        if (m is None or not POS_RE.fullmatch(body_pid)
                or not POS_RE.fullmatch(header_pid) or header_pid != body_pid):
            continue
        pair = (d.get("pkg"), m.group(1))
        prev = rev.get(body_pid)
        if prev is not None and prev != pair:
            fail("GUEST_LOAD pid %s maps to both %s and %s"
                 % (body_pid, prev, pair))
            continue
        rev[body_pid] = pair
        out.append((d.get("pkg"), m.group(1), body_pid))
    return out

guest_loads = guest_load_index(full_text)
pid_pair = {g[2]: (g[0], g[1]) for g in guest_loads}

for lineno, line in enumerate(log_lines, 1):
    p = line.split(None, 6)
    if len(p) < 7:
        continue
    # 精确 tag：Container:: / Container:extra 等一律不采信。
    if p[5] != "Container:":
        continue
    toks = p[6].split()
    if not toks or toks[0] != "SLOT_BIND":
        continue
    d, err = kv(toks[1:])
    if err is not None:
        fail("line %d %s: %s" % (lineno, err, p[6]))
        continue
    missing = [k for k in ("pkg", "slot", "gen", "pid") if k not in d]
    if missing:
        fail("line %d missing %s: %s" % (lineno, ",".join(missing), p[6]))
        continue
    if d["pkg"] not in allowed:
        fail("line %d unknown pkg=%s" % (lineno, d["pkg"]))
        continue
    # 规范十进制：slot=0abc / gen=1x / pid=007 等数字后缀或前导零一律拒绝。
    if not SLOT_RE.fullmatch(d["slot"]):
        fail("line %d non-canonical slot=%s" % (lineno, d["slot"]))
        continue
    if not POS_RE.fullmatch(d["gen"]):
        fail("line %d non-canonical gen=%s" % (lineno, d["gen"]))
        continue
    if not POS_RE.fullmatch(d["pid"]):
        fail("line %d non-canonical pid=%s" % (lineno, d["pid"]))
        continue
    if not POS_RE.fullmatch(p[2]):
        fail("line %d non-canonical log header pid=%s" % (lineno, p[2]))
        continue
    if p[2] != regpid:
        fail("line %d registry pid=%s want=%s" % (lineno, p[2], regpid or "<none>"))
        continue
    pkg, pid, slot = d["pkg"], d["pid"], d["slot"]
    # P0-12: 以精确 Container: 的 GUEST_LOAD 同时绑定 (pkg, slot, header_pid==body_pid)；
    # 不再有仅按 PID 认定归属的 STUB_PROVIDER/APP_ONCREATE 兜底。
    if not any(g[0] == pkg and g[1] == slot and g[2] == pid
               for g in guest_loads):
        fail("line %d pid %s not backed by exact GUEST_LOAD (pkg=%s slot=%s header==body pid)"
             % (lineno, pid, pkg, slot))
        continue
    # 反向唯一：同一 PID 在 GUEST_LOAD / SLOT_BIND 之间也只能对应一个 (pkg, slot)。
    prev = pid_pair.get(pid)
    if prev is not None and prev != (pkg, slot):
        fail("line %d pid %s maps to both %s and %s"
             % (lineno, pid, prev, (pkg, slot)))
        continue
    pid_pair[pid] = (pkg, slot)
    records.append((pkg, slot, d["gen"], pid))

seen = set()
pid_seen = {}
for r in records:
    if (r[0], r[1]) in seen:
        fail("duplicate slot record %s %s" % (r[0], r[1]))
    seen.add((r[0], r[1]))
    prev = pid_seen.get(r[3])
    if prev is not None and prev != (r[0], r[1]):
        fail("pid %s bound to both %s and %s" % (r[3], prev, (r[0], r[1])))
    pid_seen[r[3]] = (r[0], r[1])

try:
    with open(out_path, "w") as f:
        for r in records:
            f.write("%s %s %s %s\n" % r)
    for pkg in allowed:
        pids = sorted({r[3] for r in records if r[0] == pkg}, key=int)
        if pids:
            with open(os.path.join(out_dir, "guest_pids_" + pkg + ".txt"), "w") as f:
                f.write("\n".join(pids) + "\n")
except OSError:
    print("FAIL slot_bind output unwritable")
    sys.exit(0)

if fails:
    for m in fails:
        print("FAIL " + m)
else:
    print("OK records=%d" % len(records))
PY
)"
if [[ "$SLOT_BIND_RES" == OK* ]]; then
  SLOT_BIND_OK=1
else
  printf '%s\n' "$SLOT_BIND_RES"
fi
BIND_GOT="$(awk '{print $1" "$2}' "$OUT/slot_bind.txt" 2>/dev/null | sort || true)"
BIND_WANT="$(printf '%s\n' "com.elegy.guestapp 0" "com.elegy.guestapp 1" "com.elegy.guestapp2 2" "com.elegy.guestapp2 3" | sort)"
BIND_DUP="$(awk '{print $1" "$2}' "$OUT/slot_bind.txt" 2>/dev/null | sort | uniq -d || true)"
if [[ "$SLOT_BIND_OK" -ne 1 || -n "$BIND_DUP" || "$BIND_GOT" != "$BIND_WANT" ]]; then
  SLOT_BIND_OK=0
fi
guest_pids() {
  local f="$OUT/guest_pids_$1.txt"
  [[ -s "$f" ]] && sort -u "$f" | tr '\n' ' '
  return 0
}
pkg_hits() {
  local pkg="$1" pat="$2" pline ptok pok
  grep -E "$pat" "$OUT/logcat.txt" 2>/dev/null | while IFS= read -r pline; do
    pok=1
    while IFS= read -r ptok; do
      [[ "${ptok#pkg=}" == "$pkg" ]] || { pok=0; break; }
    done < <(printf '%s\n' "$pline" | grep -oE 'pkg=[^ ]+' || true)
    [[ "$pok" -eq 1 ]] && printf '%s\n' "$pline"
  done || true
}
guest_hits() {
  local pkg="$1" pat="$2"
  pkg_hits "$pkg" "$pat" | awk -v pids="$(guest_pids "$pkg")" 'BEGIN{n=split(pids,a," ");for(i=1;i<=n;i++)if(a[i]!="")ok[a[i]]=1} ok[$3]' || true
}
check() { local id="$1" pat="$2"; if grep -qE "$pat" "$OUT/logcat.txt"; then pass_gate "$id" "$pat"; else fail_gate "$id" "$pat"; fi; }
check_pkg() { local id="$1" pkg="$2" pat="$3"; if [[ -n "$(pkg_hits "$pkg" "$pat")" ]]; then pass_gate "$id" "$pat"; else fail_gate "$id" "$pat"; fi; }
check_guest() { local id="$1" pkg="$2" pat="$3"; if [[ -n "$(guest_hits "$pkg" "$pat")" ]]; then pass_gate "$id" "$pat"; else fail_gate "$id" "$pat"; fi; }
check_guest_count() { local id="$1" pkg="$2" pat="$3" want="$4" n; n="$(guest_hits "$pkg" "$pat" | wc -l | tr -d ' ')"; if [[ "$n" -eq "$want" ]]; then pass_gate "$id" "count($pat)==$want"; else fail_gate "$id" "count($pat)==$want (got $n)"; fi; }
check_parse() { local id="$1" pat="$2"; if [[ "$PARSE_RC" -eq 0 && "$PARSE_START_RC" -eq 0 ]] && grep -qE "$pat" "$OUT/logcat_parse.txt"; then pass_gate "$id" "parse: $pat"; else fail_gate "$id" "parse: $pat"; fi; }

BLINE="$(grep -n "SMOKE BEGIN run_id=$RUN_ID" "$OUT/logcat.txt" | head -1 || true)"
ELINE="$(grep -n "SMOKE END run_id=$RUN_ID" "$OUT/logcat.txt" | head -1 || true)"
BCNT="$(grep -c "SMOKE BEGIN run_id=$RUN_ID" "$OUT/logcat.txt" || true)"
ECNT="$(grep -c "SMOKE END run_id=$RUN_ID" "$OUT/logcat.txt" || true)"
BLN="${BLINE%%:*}"
ELN="${ELINE%%:*}"
BPID="$(echo "$BLINE" | awk '{print $3}')"
EPID="$(echo "$ELINE" | awk '{print $3}')"
if [[ "$BCNT" == "1" && "$ECNT" == "1" && -n "$BPID" && "$BPID" == "$EPID" \
      && -n "$BLN" && -n "$ELN" && "$BLN" -lt "$ELN" ]]; then
  pass_gate G_SMOKE_WINDOW "SMOKE BEGIN/END run_id=$RUN_ID pid=$BPID lines=$BLN/$ELN"
else
  fail_gate G_SMOKE_WINDOW "SMOKE BEGIN/END run_id=$RUN_ID cnt=$BCNT/$ECNT pid=$BPID/$EPID lines=$BLN/$ELN"
fi
check G_HIDDEN_API_EXEMPT "HIDDEN_API ensureExempt bypass=true nativeOk=true verified=true( |$)"
GPID="$(grep "GUEST_LOAD start .*proc=com.elegy.container:p0" "$OUT/logcat.txt" | head -1 | sed -E 's/.*pid=([0-9]+).*/\1/' || true)"
HIT=0
if [[ -n "$GPID" ]]; then
  HIT="$(awk -v p="$GPID" '$3==p' "$OUT/logcat.txt" | grep -cE "HIDDEN_API ensureExempt bypass=true nativeOk=true verified=true( |$)" || true)"
fi
if [[ -n "$GPID" && "$HIT" -gt 0 ]]; then
  pass_gate G_HIDDEN_API_P0_BOUND "hidden exempt verified bound to p0 pid=$GPID"
else
  fail_gate G_HIDDEN_API_P0_BOUND "hidden exempt verified missing for p0 pid=$GPID"
fi
check_guest G_GUEST_APPLICATION com.elegy.guestapp "GUEST_LOAD application=com.elegy.guestapp.GuestApp"
check_guest G_GUEST_APP_ONCREATE_MAIN com.elegy.guestapp "GUEST_APP_ONCREATE pkg=com.elegy.guestapp proc=com.elegy.guestapp "
check_guest G_GUEST_APP_ONCREATE_REMOTE com.elegy.guestapp "GUEST_APP_ONCREATE pkg=com.elegy.guestapp proc=com.elegy.guestapp:remote"
check_guest G_GUEST_APP_PM com.elegy.guestapp "GUEST_APP_PM pkg=com.elegy.guestapp ok=true"
check_guest G_GUEST_PM_RECEIVER com.elegy.guestapp "GUEST_PM_RECEIVER ok=true"
check_guest G_GUEST_REMOTE_EXTRA com.elegy.guestapp "GUEST_REMOTE_EXTRA value=hello cat=true"
check_parse G_MANIFEST_UTF8 "MANIFEST_UTF8 pkg=com.elegy.utf8test appLabel=UTF8测试 activity=com.elegy.utf8test.Utf8Activity"
if [[ "$PARSE_BAD_RC" -eq 0 && "$PARSE_BAD_START_RC" -eq 0 ]] \
    && grep -q "MANIFEST_UTF8_FAIL" "$OUT/logcat_parse_bad.txt"; then
  pass_gate G_MANIFEST_AXML_REJECT "malformed AXML rejected"
else
  fail_gate G_MANIFEST_AXML_REJECT "malformed AXML accepted"
fi
check_guest G_ACTIVITY_HOOKS com.elegy.guestapp "ACTIVITY_HOOKS installed pkg=com.elegy.guestapp"
check_guest G_PROXY_AM com.elegy.guestapp "PROXY_AM installed"
check_guest G_PROXY_ATMS com.elegy.guestapp "PROXY_ATMS installed"
check_guest G_PROXY_STUB_MAIN com.elegy.guestapp "PROXY_STUB com.elegy.guestapp/.MainActivity ->"
check_guest G_ACTIVITY_DECODE_MAIN com.elegy.guestapp "ACTIVITY_DECODE .* -> com.elegy.guestapp.MainActivity"
check_guest G_GUEST_ACTIVITY_ONCREATE com.elegy.guestapp "GUEST_ACTIVITY_ONCREATE pkg=com.elegy.guestapp"
check_guest G_NEW_INTENT_MUTATED com.elegy.guestapp "NEW_INTENT_MUTATED count=1"
check_guest G_SECOND_ONNEWINTENT com.elegy.guestapp "GUEST_SECOND_ONNEWINTENT action=com.elegy.guestapp.ACTION_REINTENT component=ComponentInfo\{com.elegy.guestapp/com.elegy.guestapp.SecondActivity\}"
check_guest G_SECOND_ONCREATE com.elegy.guestapp "GUEST_SECOND_ONCREATE pkg=com.elegy.guestapp action=null clip=1"
check_guest G_IMPLICIT_ONCREATE com.elegy.guestapp "GUEST_IMPLICIT_ONCREATE action=com.elegy.guestapp.ACTION_IMPLICIT"
check_guest G_IMPLICIT_NEG com.elegy.guestapp "GUEST_IMPLICIT_NEG ok=true"
check_guest G_GUEST_ACTIVITY_RES com.elegy.guestapp "GUEST_ACTIVITY_ONCREATE .*res=GUEST_RES_OK"
check_guest G_PROXY_PM com.elegy.guestapp "PROXY_PM installed"
check_guest G_GUEST_PM_SELF com.elegy.guestapp "GUEST_PM_SELF ok ver=1.7.0"
check_guest G_PROXY_PM_COMPONENTS com.elegy.guestapp "PROXY_PM manifest components=8"
check_guest G_RESOLVE_IMPLICIT com.elegy.guestapp "GUEST_RESOLVE_IMPLICIT com.elegy.guestapp.SecondActivity"
check_guest G_QUERY_IMPLICIT com.elegy.guestapp "GUEST_QUERY_IMPLICIT size=1"
check_guest G_QUERY_RECEIVERS com.elegy.guestapp "GUEST_QUERY_RECEIVERS size=1"
check_guest G_QUERY_PROVIDERS com.elegy.guestapp "GUEST_QUERY_PROVIDERS size=1"
check_guest G_SPLIT_DEX com.elegy.guestapp "GUEST_SPLIT_DEX value=SPLIT_DEX_OK"
RE_CHECK="$(python3 - "$OUT/logcat.txt" "$OUT/slot_bind.txt" com.elegy.guestapp com.elegy.guestapp2 <<'PY'
import sys
log, binds, p1, p2 = sys.argv[1:5]
pkgs = (p1, p2)

def canon(v):
    if v is None:
        return None
    v = v.strip()
    if not v or not v.isdigit():
        return None
    n = int(v)
    return n if str(n) == v else None

def tokens(msg):
    d = {}
    for t in msg.split()[1:]:
        if "=" not in t:
            continue
        k, v = t.split("=", 1)
        if k in d:
            return None
        d[k] = v
    return d

recs = {p: [] for p in pkgs}
try:
    for line in open(binds, errors="replace"):
        q = line.split()
        if len(q) != 4 or q[0] not in recs:
            continue
        s, g, pid = canon(q[1]), canon(q[2]), canon(q[3])
        if s is None or g is None or pid is None:
            print("FAIL non-canonical slot_bind record: " + line.strip()); sys.exit(0)
        recs[q[0]].append((s, g, pid))
    found = {p: [] for p in pkgs}
    for line in open(log, errors="replace"):
        q = line.split(None, 6)
        if len(q) < 7:
            continue
        sender, tid, tag, msg = q[2], q[3], q[5], q[6]
        if tag != "Container:" or not msg.startswith("REMOTE_ENSURE "):
            continue
        d = tokens(msg)
        if d is None:
            print("FAIL duplicate key in REMOTE_ENSURE: " + msg); sys.exit(0)
        if d.get("pkg") in found:
            found[d["pkg"]].append((canon(sender), tid, d))
except OSError:
    print("FAIL logcat/slot_bind unreadable"); sys.exit(0)

parts = []
for pkg in pkgs:
    rs = recs[pkg]
    if len(rs) != 2 or len({r[0] for r in rs}) != 2:
        print("FAIL want exactly 2 unique slot records for %s, got %d" % (pkg, len(rs)))
        sys.exit(0)
    lines = found[pkg]
    if len(lines) != 1:
        print("FAIL REMOTE_ENSURE count=%d want=1 for %s" % (len(lines), pkg)); sys.exit(0)
    sender, tid, d = lines[0]
    if sender is None or sender <= 0:
        print("FAIL non-canonical sender pid for " + pkg); sys.exit(0)
    if d.get("process") != pkg + ":remote":
        print("FAIL process=%s want=%s:remote" % (d.get("process"), pkg)); sys.exit(0)
    slot, gen, pid = canon(d.get("slot")), canon(d.get("gen")), canon(d.get("pid"))
    if slot is None or gen is None or pid is None or gen <= 0 or pid <= 0:
        print("FAIL non-canonical five-tuple for " + pkg); sys.exit(0)
    match = [r for r in rs if r == (slot, gen, pid)]
    if len(match) != 1:
        print("FAIL receipt (slot=%s gen=%s pid=%s) not the unique SLOT_BIND record for %s"
              % (slot, gen, pid, pkg)); sys.exit(0)
    other = [r for r in rs if r[0] != slot]
    if len(other) != 1:
        print("FAIL cannot derive primary slot for " + pkg); sys.exit(0)
    primary_slot, _, primary_pid = other[0]
    if slot <= primary_slot:
        print("FAIL receipt slot=%s is not the remote (higher) slot for %s"
              % (slot, pkg)); sys.exit(0)
    if sender != primary_pid:
        print("FAIL sender pid=%s != primary slot pid=%s for %s"
              % (sender, primary_pid, pkg)); sys.exit(0)
    if pid == sender:
        print("FAIL remote pid equals sender pid for " + pkg); sys.exit(0)
    parts.append("%s sender=%s primary_slot=%s remote_slot=%s gen=%s remote_pid=%s"
                 % (pkg, sender, primary_slot, slot, gen, pid))
print("OK " + " | ".join(parts))
PY
)"
if [[ "$RE_CHECK" == OK* ]]; then
  pass_gate G_REMOTE_ENSURE "REMOTE_ENSURE ${RE_CHECK#OK }"
else
  fail_gate G_REMOTE_ENSURE "REMOTE_ENSURE binding failed: ${RE_CHECK:-<none>}"
fi
check_guest G_REMOTE_DECODE com.elegy.guestapp "REMOTE_DECODE .*RemoteActivity"
check_guest G_REMOTE_ONCREATE com.elegy.guestapp "GUEST_REMOTE_ONCREATE .*proc=com.elegy.guestapp:remote"
check_guest G_REMOTE_SPLIT com.elegy.guestapp "GUEST_REMOTE_SPLIT value=SPLIT_DEX_OK"
check_guest G_RESOLVE_EXPLICIT com.elegy.guestapp "GUEST_RESOLVE_EXPLICIT com.elegy.guestapp.MainActivity"
check_guest G_PROXY_STUB_SECOND com.elegy.guestapp "PROXY_STUB com.elegy.guestapp/.SecondActivity ->"
check_guest G_PENDING com.elegy.guestapp "GUEST_PENDING sent"
check_guest G_SECOND_ONCREATE_PKG com.elegy.guestapp "GUEST_SECOND_ONCREATE pkg=com.elegy.guestapp"
if [[ "$SLOT_BIND_OK" -eq 1 ]]; then
  pass_gate G_SLOT_BIND "SLOT_BIND pkg=com.elegy.guestapp slot=0"
else
  fail_gate G_SLOT_BIND "SLOT_BIND pkg=com.elegy.guestapp slot=0 (window/tag/regpid/pid)"
fi
check_guest G_GUEST_WEBVIEW com.elegy.guestapp "GUEST_LOAD webview suffix=slot[0-9]+"
check_guest G_GUEST_IO com.elegy.guestapp "GUEST_IO installed=true probe=open=[0-9]+ stat=0 .*statx=0 chmod=0 rename=0 opendir=0 fdlink=1 cwd=1 getcwd_ret=1 getcwd_exact=1 getcwd_small=1 realpath=1 getcwd_chk=1 readlink_chk=1 readlinkat_chk=1 realpath_chk=1 got_ro=1 cwd_null0=1 cwd_null_exact=1 cwd_null_small=1 readlinkat_exact=1 longcwd=1 readlinkat_efault=1 readlink_efault=1 readlink_trunc=1 readlink_long=1 .*hostFile=true"
check_guest G_GUEST_EXTRACTED_NATIVE com.elegy.guestapp "GUEST_LOAD extracted native libs=2"
check_guest G_GUEST_NATIVE_OPEN com.elegy.guestapp "GUEST_NATIVE open=[0-9]+"
check_guest G_GUEST_NATIVE_AFTER_REMOTE com.elegy.guestapp "GUEST_NATIVE_AFTER_REMOTE pkg=com.elegy.guestapp open=[0-9]+"
check_guest G_GUEST_NATIVE_DLOPEN com.elegy.guestapp "GUEST_NATIVE_DLOPEN value=12345"
# P0-11: FD/namespace 原参透传 + 双客体 ctor 归属/时序（固定语义门禁）
# 双客体分别按同一次调用的同一 (pid, tid) 配对，拒绝跨 PID 拼接。
FD_CHECK="$(python3 - "$OUT/logcat.txt" "$OUT" <<'PY'
import sys
log, out = sys.argv[1:3]
pkgs = ("com.elegy.guestapp", "com.elegy.guestapp2")
recs = []
try:
    for i, line in enumerate(open(log, errors="replace")):
        p = line.split(None, 6)
        if len(p) >= 7:
            recs.append((i, p[2], p[3], p[5], p[6]))
except OSError:
    print("FAIL logcat unreadable"); sys.exit(0)
def toks(msg):
    d = {}
    for t in msg.split():
        if "=" in t:
            k, v = t.split("=", 1)
            d[k] = v
    return d
def pids_of(pkg):
    try:
        return {int(x) for x in open(out + "/guest_pids_" + pkg + ".txt").read().split()}
    except OSError:
        return set()
def find_pair(pkg, guest_prefix, host_prefix, keys, want_ns=False):
    pids = pids_of(pkg)
    if not pids:
        return None, pkg + " has no bound guest pid"
    guests, hosts = [], []
    for r in recs:
        i, pid, tid, tag, msg = r
        if tag == "GuestApp:" and msg.startswith(guest_prefix):
            d = toks(msg)
            if d.get("ok") == "1":
                guests.append((i, pid, tid, d))
        elif tag == "ContainerNative:" and msg.startswith(host_prefix):
            d = toks(msg)
            if d.get("passthrough") == "1":
                hosts.append((i, pid, tid, d))
    for gi, gpid, gtid, gd in guests:
        if int(gpid) not in pids:
            continue
        for hi, hpid, htid, hd in hosts:
            if (gpid, gtid) != (hpid, htid):
                continue
            if any(gd.get(k) is None or gd.get(k) != hd.get(k) for k in keys):
                continue
            if want_ns and gd.get("ns") in (None, "ns=0x0", "0x0"):
                continue
            return (gpid, gtid, gd, hd), None
    return None, pkg + " no same(pid,tid) pair"
parts = []
for pkg in pkgs:
    pair, err = find_pair(pkg, "GUEST_DLOPEN_FD_CALL ", "GUEST_DLOPEN_FD ",
                          ("fd", "flags", "filename"))
    if pair is None:
        print("FAIL " + err); sys.exit(0)
    gpid, gtid, gd, hd = pair
    if "/guests/" + pkg + "/" not in hd.get("redirected", ""):
        print("FAIL %s redirected=%s" % (pkg, hd.get("redirected"))); sys.exit(0)
    if gd.get("fd", "").isdigit() is False:
        print("FAIL %s fd invalid" % pkg); sys.exit(0)
    parts.append("%s fd=%s flags=%s pid=%s tid=%s" % (
        pkg, gd["fd"], gd["flags"], gpid, gtid))
print("OK " + " | ".join(parts))
PY
)"
if [[ "$FD_CHECK" == OK* ]]; then
  pass_gate G_GUEST_DLOPEN_FD_PASSTHROUGH "GUEST_DLOPEN_FD passthrough ${FD_CHECK#OK }"
else
  fail_gate G_GUEST_DLOPEN_FD_PASSTHROUGH "GUEST_DLOPEN_FD passthrough failed: ${FD_CHECK:-<none>}"
fi
NS_CHECK="$(python3 - "$OUT/logcat.txt" "$OUT" <<'PY'
import sys
log, out = sys.argv[1:3]
pkgs = ("com.elegy.guestapp", "com.elegy.guestapp2")
recs = []
try:
    for i, line in enumerate(open(log, errors="replace")):
        p = line.split(None, 6)
        if len(p) >= 7:
            recs.append((i, p[2], p[3], p[5], p[6]))
except OSError:
    print("FAIL logcat unreadable"); sys.exit(0)
def toks(msg):
    d = {}
    for t in msg.split():
        if "=" in t:
            k, v = t.split("=", 1)
            d[k] = v
    return d
def pids_of(pkg):
    try:
        return {int(x) for x in open(out + "/guest_pids_" + pkg + ".txt").read().split()}
    except OSError:
        return set()
parts = []
for pkg in pkgs:
    pids = pids_of(pkg)
    if not pids:
        print("FAIL %s has no bound guest pid" % pkg); sys.exit(0)
    guests, hosts = [], []
    for i, pid, tid, tag, msg in recs:
        if tag == "GuestApp:" and msg.startswith("GUEST_DLOPEN_NS_CALL "):
            d = toks(msg)
            if d.get("ok") == "1":
                guests.append((i, pid, tid, d))
        elif tag == "ContainerNative:" and msg.startswith("GUEST_DLOPEN_NS "):
            d = toks(msg)
            if d.get("passthrough") == "1" and d.get("filename") == "libdl.so":
                hosts.append((i, pid, tid, d))
    pair = None
    for gi, gpid, gtid, gd in guests:
        if int(gpid) not in pids or gd.get("ns") in (None, "0x0"):
            continue
        for hi, hpid, htid, hd in hosts:
            if (gpid, gtid) != (hpid, htid):
                continue
            if all(gd.get(k) is not None and gd.get(k) == hd.get(k) for k in ("ns", "flags", "filename")):
                pair = (gpid, gtid, gd)
                break
        if pair:
            break
    if pair is None:
        print("FAIL %s no same(pid,tid) namespace pair" % pkg); sys.exit(0)
    gpid, gtid, gd = pair
    parts.append("%s ns=%s flags=%s pid=%s tid=%s" % (
        pkg, gd["ns"], gd["flags"], gpid, gtid))
print("OK " + " | ".join(parts))
PY
)"
if [[ "$NS_CHECK" == OK* ]]; then
  pass_gate G_GUEST_DLOPEN_NS_PASSTHROUGH "GUEST_DLOPEN_NS passthrough ${NS_CHECK#OK }"
else
  fail_gate G_GUEST_DLOPEN_NS_PASSTHROUGH "GUEST_DLOPEN_NS passthrough failed: ${NS_CHECK:-<none>}"
fi
CTOR_CHECK="$(python3 - "$OUT/logcat.txt" <<'PY'
import re, sys
log = sys.argv[1]
pkgs = ("com.elegy.guestapp", "com.elegy.guestapp2")
recs = []
try:
    for i, line in enumerate(open(log, errors="replace")):
        p = line.split(None, 6)
        if len(p) >= 7:
            recs.append((i, p[2], p[3], p[5], p[6]))
except OSError:
    print("FAIL logcat unreadable"); sys.exit(0)
def toks(msg):
    d = {}
    for t in msg.split():
        if "=" in t:
            k, v = t.split("=", 1)
            d[k] = v
    return d
def num(d, k):
    v = d.get(k, "")
    return int(v) if v.isdigit() else None
def okpath(v, suffix):
    return v is not None and (v.startswith("/data/data/") or v.startswith("/data/user/0/")) and v.endswith(suffix)
out = []
for pkg in pkgs:
    lib = "/guests/%s/lib/libguestnative.so" % pkg
    probe = "/%s/probe.txt" % pkg
    ctors, rechecks, patches = [], [], []
    for i, pid, tid, tag, msg in recs:
        d = toks(msg)
        if tag == "GuestApp:" and msg.startswith("GUEST_NATIVE_CTOR "):
            if d.get("pkg") == pkg and d.get("seq") == "1" \
                    and okpath(d.get("src"), lib) and okpath(d.get("path"), probe) \
                    and d.get("fdpath") == "<none>" and num(d, "io") == 0:
                ctors.append((i, pid, tid, d))
        elif tag == "GuestApp:" and msg.startswith("GUEST_NATIVE_CTOR_RECHECK "):
            if d.get("pkg") == pkg and d.get("ok") == "1" \
                    and okpath(d.get("src"), lib) and okpath(d.get("path"), probe) \
                    and num(d, "dev") is not None and num(d, "ino") is not None \
                    and re.match(r"^/data/(user/0|data)/com\.elegy\.container/guests/%s/probe\.txt$" % re.escape(pkg),
                                 d.get("fdpath", "")):
                rechecks.append((i, pid, tid, d))
        elif tag == "ContainerNative:" and msg.startswith("io_hook patched "):
            m = re.match(r"^io_hook patched \d+ slots in (.+)$", msg)
            if m:
                patches.append((i, pid, tid, m.group(1)))
    hit = None
    for ci, cpid, ctid, cd in ctors:
        for pi, ppid, ptid, ppath in patches:
            if (cpid, ctid) != (ppid, ptid) or ppath != cd.get("src") or not (ci < pi):
                continue
            for ri, rpid, rtid, rd in rechecks:
                if (cpid, ctid) != (rpid, rtid) or rd.get("src") != cd.get("src") or not (pi < ri):
                    continue
                if num(rd, "ts_us") is None or num(cd, "ts_us") is None \
                        or num(rd, "ts_us") <= num(cd, "ts_us"):
                    continue
                hit = (cpid, ctid, cd, rd, ci, pi, ri)
                break
            if hit:
                break
        if hit:
            break
    if hit is None:
        print("FAIL %s ctor/patch/recheck not one pid+tid+lib in increasing line order" % pkg); sys.exit(0)
    cpid, ctid, cd, rd, ci, pi, ri = hit
    out.append("%s pid=%s tid=%s ts=%s->%s lines=%s<%s<%s" % (
        pkg, cpid, ctid, cd["ts_us"], rd["ts_us"], ci + 1, pi + 1, ri + 1))
print("OK " + " | ".join(out))
PY
)"
if [[ "$CTOR_CHECK" == OK* ]]; then
  pass_gate G_GUEST_NATIVE_CTOR_ATTRIB "GUEST_NATIVE_CTOR ${CTOR_CHECK#OK }"
else
  fail_gate G_GUEST_NATIVE_CTOR_ATTRIB "GUEST_NATIVE_CTOR attribution/order failed: ${CTOR_CHECK:-<none>}"
fi
check_guest G_DLOPEN_INFO_GUEST1 com.elegy.guestapp "GUEST_NATIVE_DLOPEN_INFO ok=true value=12345 path=/data/(user/0|data)/com\.elegy\.container/guests/com\.elegy\.guestapp/dlopen_probe\.so( |$)"
check_guest G_DLOPEN_INFO_GUEST2 com.elegy.guestapp2 "GUEST_NATIVE_DLOPEN_INFO ok=true value=12345 path=/data/(user/0|data)/com\.elegy\.container/guests/com\.elegy\.guestapp2/dlopen_probe\.so( |$)"
check_guest G_PROXY_APPOPS com.elegy.guestapp "PROXY_APPOPS installed"
check_guest G_PROXY_WINDOW com.elegy.guestapp "PROXY_WINDOW installed"
check_guest G_GUEST_APPOPS com.elegy.guestapp "GUEST_APPOPS mode=[0-3]"
check_guest G_GUEST_APPOP_CHECK com.elegy.guestapp "GUEST_APPOP_CHECK ok"
check_guest G_GUEST_ATTR_CHAIN com.elegy.guestapp "GUEST_ATTR_CHAIN result=0"
# 实测 API35/36 的 binder 参数是 AttributionSourceState（可验证 depth 第二跳），
# API31/33/34 是 AttributionSource（链式改写由 ATTR_CHAIN 日志证明）。
check_guest G_ATTR_REWRITE com.elegy.guestapp "ATTR_(STATE rewritten depth=1|CHAIN rewritten)"
check_guest G_PROXY_ALARM com.elegy.guestapp "PROXY_ALARM installed"
check_guest G_GUEST_ALARM com.elegy.guestapp "GUEST_ALARM set ok"
check_guest G_PROXY_NOTIFY com.elegy.guestapp "PROXY_NOTIFY installed"
check_guest G_GUEST_NOTIFY com.elegy.guestapp "GUEST_NOTIFY ok"
check_guest G_PROXY_JOB com.elegy.guestapp "PROXY_JOB installed"
check_guest G_GUEST_JOB com.elegy.guestapp "GUEST_JOB schedule=1"
check_guest G_STUB_JOB_START com.elegy.guestapp "STUB_JOB_START pkg=com.elegy.guestapp"
check_guest G_GUEST_JOB_ONSTART com.elegy.guestapp "GUEST_JOB_ONSTART"
check_guest G_GUEST_BROADCAST_REGISTERED com.elegy.guestapp "GUEST_BROADCAST registered=1"
check_guest G_GUEST_RECEIVER_ONRECEIVE com.elegy.guestapp "GUEST_RECEIVER_ONRECEIVE"
check_guest G_GUEST_BROADCAST_DISPATCH com.elegy.guestapp "GUEST_BROADCAST dispatch self=com.elegy.guestapp "
check_guest G_GUEST_CP_LOCAL com.elegy.guestapp "GUEST_CP_LOCAL com.elegy.guestapp.provider"
check_guest G_GUEST_CP_QUERY com.elegy.guestapp "GUEST_CP_QUERY count=1"
check_guest G_GUEST_SVC_STUB com.elegy.guestapp "GUEST_SVC_STUB com.elegy.guestapp/.GuestService"
check_guest G_GUEST_SERVICE_ONCREATE com.elegy.guestapp "GUEST_SERVICE_ONCREATE pkg=com.elegy.guestapp seq=1 app=true"
check_guest G_GUEST_SERVICE_START com.elegy.guestapp "GUEST_SERVICE_START intent=Intent \{ cmp=com.elegy.guestapp/\.GuestService \(has extras\) \} extra=start"
check_guest G_GUEST_SERVICE_ONBIND com.elegy.guestapp "GUEST_SERVICE_ONBIND extra=bind"
check_guest G_GUEST_SERVICE_CONNECTED com.elegy.guestapp "GUEST_SERVICE_CONNECTED alive=true"
check_guest G_GUEST_SERVICE_UNBIND com.elegy.guestapp "GUEST_SERVICE_UNBIND"
check_guest G_GUEST_SERVICE_ONDESTROY com.elegy.guestapp "GUEST_SERVICE_ONDESTROY"
check_guest_count G_COUNT_SERVICE_ONCREATE com.elegy.guestapp "GUEST_SERVICE_ONCREATE pkg=com.elegy.guestapp seq=1" 1
check_guest_count G_COUNT_DISPATCH_GUEST1 com.elegy.guestapp "GUEST_BROADCAST dispatch self=com.elegy.guestapp " 1
check_guest_count G_COUNT_DISPATCH_GUEST2 com.elegy.guestapp2 "GUEST_BROADCAST dispatch self=com.elegy.guestapp2 " 1
EXT_WINDOW_OK=0
EXT_WINDOW="$(python3 - "$OUT/logcat_external.txt" "$SEND_ID" <<'PY'
import re, sys
path, want = sys.argv[1:3]

def tokens(line):
    d = {}
    for t in line.split():
        if "=" not in t:
            continue
        k, v = t.split("=", 1)
        if k in d:
            return None
        d[k] = v
    return d

try:
    lines = open(path, errors="replace").read().splitlines()
except OSError:
    print("FAIL external window unreadable"); sys.exit(0)

def marker(kind):
    out = []
    for i, line in enumerate(lines):
        p = line.split(None, 6)
        if len(p) < 7 or p[5] != "Container:":
            continue
        msg = p[6]
        if not msg.startswith(kind + " "):
            continue
        d = tokens(msg)
        if d is None:
            return None, "duplicate key in " + kind
        out.append((i, d))
    return out, None

starts, err = marker("EXTERNAL_WINDOW_START")
if err: print("FAIL " + err); sys.exit(0)
ends, err = marker("EXTERNAL_WINDOW_END")
if err: print("FAIL " + err); sys.exit(0)
if len(starts) != 1 or len(ends) != 1:
    print("FAIL window marker counts start=%d end=%d want=1/1" % (len(starts), len(ends)))
    sys.exit(0)
si, sd = starts[0]
ei, ed = ends[0]
if sd.get("send_id") != want or ed.get("send_id") != want:
    print("FAIL window send_id mismatch"); sys.exit(0)
if not (si < ei):
    print("FAIL window start=%d not before end=%d" % (si, ei)); sys.exit(0)
# 两类日志检查都严格限定在 [start_line, end_line] 闭区间内：
# 窗口外的 AMS 记录不算数，窗口结束之后的投递也不得被误判为窗内投递。
window = lines[si:ei + 1]
ACTION = "com.elegy.guestapp.ACTION_RECEIVER"


def ams_intent(msg):
    """定位首个顶层 "Intent { ... }"，返回 (正文内顶层 act= 值列表, 匹配闭括号之后的尾部原文)。

    1) 消息里必须恰好存在一个 "Intent {"：出现第二个即返回 None，避免把后一个
       Intent 的零计数张冠李戴给前一个；
    2) 从 "Intent {" 起用花括号深度计数器找到同一层 Intent 的匹配闭括号 "}"，
       找不到（括号未闭合）返回 None；
    3) 正文内按花括号深度扫描，只统计深度 0 的 act= token；字段左侧必须恰好是空白
       （"Intent { act=" 的规范形态），值以空白结束，值里不得出现花括号，值也不得被
       "}" 直接收尾。任意一处 act= 形态不规范（act=X}、act=X}EXTRA、act={X、{act=X
       等花括号前后缀污染）都返回 None；
    4) 尾部原文交给调用方用 re.fullmatch 严格校验结尾（请求行到 "}" 结束，
       入队行必须是 ": <n>"），正文之外的杂文本不参与 act= 解析。
    """
    k = msg.find("Intent {")
    if k < 0:
        return None
    if msg.find("Intent {", k + 1) >= 0:
        return None
    start = k + len("Intent {")
    depth = 1
    i = start
    n = len(msg)
    end = -1
    while i < n:
        c = msg[i]
        if c == "{":
            depth += 1
        elif c == "}":
            depth -= 1
            if depth == 0:
                end = i
                break
        i += 1
    if end < 0:
        return None
    body = msg[start:end]
    tail = msg[end + 1:]
    vals = []
    depth = 0
    i = 0
    m = len(body)
    while i < m:
        c = body[i]
        if c == "{":
            depth += 1
            i += 1
            continue
        if c == "}":
            depth -= 1
            if depth < 0:
                return None
            i += 1
            continue
        if depth == 0 and body.startswith("act=", i):
            if i == 0 or body[i - 1] not in " \t":
                return None
            j = i + 4
            v = j
            while v < m and body[v] not in " \t}":
                v += 1
            if v >= m:
                return None
            val = body[j:v]
            if not val or "{" in val or "}" in val:
                return None
            vals.append(val)
            i = v
            continue
        i += 1
    return vals, tail


requests = 0
enqueues = []
for l in window:
    p = l.split(None, 6)
    # 只认精确 ActivityManager: 标签，其他标签的“类似 AMS”行一律不采信。
    if len(p) < 7 or p[5] != "ActivityManager:":
        continue
    msg = p[6]
    # 严格锚定 AMS 两种真实消息格式：请求行与入队行，其余形态一律不采信。
    is_req = msg.startswith("Broadcasting: Intent {")
    is_enq = msg.startswith("Enqueued broadcast Intent {")
    if not is_req and not is_enq:
        continue
    parsed = ams_intent(msg)
    if parsed is None:
        continue
    vals, tail = parsed
    # 匹配闭括号之后的尾部必须严格是全行结尾：请求行只能是空白，
    # 入队行必须是 ": <计数>"；畸形尾部（多余正文、第二个 Intent 等）整行不采信。
    if is_req:
        if re.fullmatch(r"\s*", tail) is None:
            continue
        count = None
    else:
        mtail = re.fullmatch(r":\s*([0-9]+)\s*", tail)
        if mtail is None:
            continue
        count = int(mtail.group(1))
    # 闭合 Intent 正文内必须恰有 1 个顶层 act=，且全值精确等于 ACTION；
    # 重复 act=、正文外 act=、无 Intent 正文、花括号污染一律不算命中。
    if len(vals) != 1 or vals[0] != ACTION:
        continue
    if is_req:
        requests += 1
    else:
        enqueues.append(count)
if requests < 1:
    print("FAIL no AMS broadcast request in window"); sys.exit(0)
if not enqueues:
    # 只有请求行、没有明确的入队记录，不能证明零入队。
    print("FAIL no explicit AMS enqueue record in window"); sys.exit(0)
if any(n != 0 for n in enqueues):
    print("FAIL AMS enqueued broadcast count=%s want=0" % enqueues); sys.exit(0)
for l in window:
    if "GUEST_BROADCAST dispatch" in l or "GUEST_RECEIVER_ONRECEIVE" in l:
        print("FAIL guest broadcast delivery in window: " + l); sys.exit(0)
print("OK send_id=%s zero-enqueue/zero-delivery window bound" % want)
PY
)"
if [[ "$EXT_LOG_RC" -eq 0 && "$EXT_MARK_RC" -eq 0 && "$EXT_RECEIPT_OK" -eq 1 && "$EXT_WINDOW" == OK* ]]; then
  EXT_WINDOW_OK=1
  pass_gate G_EXT_BROADCAST_REJECTED "external broadcast rejected (${EXT_WINDOW#OK } sender_uid=$SENDER_UID)"
else
  fail_gate G_EXT_BROADCAST_REJECTED "external broadcast rejection unproven: ${EXT_WINDOW:-<none>} log_rc=$EXT_LOG_RC mark_rc=$EXT_MARK_RC receipt_ok=$EXT_RECEIPT_OK (send_id=$SEND_ID)"
fi
check G_MULTI_LOAD "multi_load=ok=true slot=2"
check_guest G_GUEST2_APP_ONCREATE com.elegy.guestapp2 "GUEST_APP_ONCREATE pkg=com.elegy.guestapp2"
check_guest G_GUEST2_ACTIVITY_ONCREATE com.elegy.guestapp2 "GUEST_ACTIVITY_ONCREATE pkg=com.elegy.guestapp2"
check_guest G_GUEST_PROVIDER_ORDER com.elegy.guestapp "GUEST_PROVIDER_ORDER=com.elegy.guestapp.GuestProviderHigh,com.elegy.guestapp.GuestProvider"
check_guest G_GUEST_PROVIDER_SKIP com.elegy.guestapp "GUEST_PROVIDER_SKIP com.elegy.guestapp.GuestProvider process=com.elegy.guestapp current=com.elegy.guestapp:remote"
check_guest G_PROXY_WINDOW_DISPLAY com.elegy.guestapp "PROXY_WINDOW addToDisplayAsUser packageName com.elegy.guestapp -> com.elegy.container"
echo "== key lines"
grep -E "HIDDEN_API ensureExempt|GUEST_LOAD end|ACTIVITY_HOOKS installed|PROXY_(AM|ATMS) installed|PROXY_STUB|ACTIVITY_DECODE|GUEST_ACTIVITY_ONCREATE|PROXY_ICONTENT_PROVIDER" "$OUT/logcat.txt" || true
crash_hit=0
if [[ "$CRASH_READ_FAIL" -ne 0 ]]; then
  fail_gate G_NO_CRASH "no app crash in crash_attempt*.txt"
else
  for f in "$OUT"/crash_attempt*.txt "$OUT"/crash_settle.txt; do
    [[ -f "$f" ]] || continue
    base="$(basename "$f")" || base="?"
    if grep -q "com.elegy.container" "$f"; then
      crash_hit=1
      echo "FAIL  crash detected in $base"
    fi
  done
  if [[ "$crash_hit" -eq 0 ]]; then
    pass_gate G_NO_CRASH "no app crash in crash_attempt*.txt"
  else
    fail_gate G_NO_CRASH "no app crash in crash_attempt*.txt (crash detected)"
  fi
fi

echo "== notification check (dumpsys)"
$ADB shell dumpsys notification --noredact > "$OUT/dumpsys_notification.txt" 2>/dev/null \
  || { echo "FAIL dumpsys notification"; exit 1; }
awk '/Notification List:/{f=1;next} /mArchive|Historical Notifications|Snoozed/{if(f)exit} f' \
  "$OUT/dumpsys_notification.txt" > "$OUT/notification_active.txt"
if grep -qE "NotificationRecord\(.*pkg=com.elegy.container" "$OUT/notification_active.txt"; then
  pass_gate G_NOTIFICATION_HOST_RECORD "dumpsys notification shows host package record"
else
  fail_gate G_NOTIFICATION_HOST_RECORD "dumpsys notification missing host package record"
fi
check_guest G_GUEST_CANCEL_ALL com.elegy.guestapp "GUEST_CANCEL_ALL done"
if grep -q "tag=com.elegy.guestapp:cancel_all" "$OUT/notification_active.txt"; then
  fail_gate G_NOTIFICATION_CANCEL_ALL_REMOVED "guest cancel_all removed (still present)"
else
  pass_gate G_NOTIFICATION_CANCEL_ALL_REMOVED "guest cancel_all removed"
fi
if grep -q "tag=host_keep" "$OUT/notification_active.txt"; then
  pass_gate G_NOTIFICATION_HOST_SURVIVED "host notification survived guest cancelAll"
else
  fail_gate G_NOTIFICATION_HOST_SURVIVED "host notification removed by guest cancelAll"
fi

for pkg in com.elegy.guestapp com.elegy.guestapp2; do
  if [[ "$pkg" == "com.elegy.guestapp" ]]; then gid=G_NOTIFICATION_ACTIVE_GUEST1; else gid=G_NOTIFICATION_ACTIVE_GUEST2; fi
  if awk -v p="$pkg" 'index($0,"NotificationRecord(")&&index($0,"pkg=com.elegy.container")&&index($0,"tag="p":guest_tag")&&index($0,"channel="p":guest_channel"){f=1} END{exit(f?0:1)}' \
      "$OUT/notification_active.txt"; then
    pass_gate "$gid" "active notification $pkg (pkg+tag+channel same record)"
  else
    fail_gate "$gid" "active notification $pkg"
  fi
done

echo "== alarm check (dumpsys)"
$ADB shell dumpsys alarm > "$OUT/dumpsys_alarm.txt" 2>/dev/null \
  || { echo "FAIL dumpsys alarm"; exit 1; }
awk 'BEGIN{f=1} /App Alarm history|Past Alarms|History|Statistics/{exit} f{print}' \
  "$OUT/dumpsys_alarm.txt" > "$OUT/alarm_active.txt"
if grep -q "com.elegy.container/.stub.slot.P0Standard" "$OUT/alarm_active.txt"; then
  pass_gate G_ALARM_STUB "dumpsys alarm shows guest stub PendingIntent"
else
  fail_gate G_ALARM_STUB "dumpsys alarm missing guest stub PendingIntent"
fi

echo "== slot death recycle + reallocation"
LINE="$(grep -E "GUEST_LOAD start pkg=com.elegy.guestapp .*proc=com.elegy.container:p0" "$OUT/logcat.txt" | head -1 || true)"
echo "   death-line: $LINE"
PID="$(echo "$LINE" | sed -E 's/.*pid=([0-9]+).*/\1/')"
if [[ -z "$PID" ]]; then
  echo "FAIL  no :p0 pid found for slot recycle"
  fail=1
  fail_gate G_SLOT_DEATH_RECYCLED "SLOT_DEATH recycled (pid <none>)"
  fail_gate G_SLOT_REALLOCATED "freed slot atomic reallocation"
else
  PNAME="$($ADB shell "ps -A -o PID,NAME" 2>/dev/null | awk -v p="$PID" '$1==p {print $2}' | tr -d '\r')"
  if [[ "$PNAME" != "com.elegy.container:p0" ]]; then
    echo "FAIL  pid $PID name '$PNAME' != com.elegy.container:p0 (skip kill)"; fail=1
  else
    if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
      $ADB shell "kill -9 $PID" 2>/dev/null || { echo "FAIL kill pid $PID"; fail=1; }
    else
      $ADB shell "su -c 'kill -9 $PID'" 2>/dev/null || { echo "FAIL su kill pid $PID"; fail=1; }
    fi
  fi
  DEADLINE=""
  DEATH_LOG_RC=0
  CRASH_POST_DEATH_RC=0
  CRASH_REUSE_RC=0
  for _i in $(seq 1 12); do
    drc=0
    logcat_capture "$OUT/logcat_death.txt" -d -s Container:W Container:I || drc=$?
    if (( drc != 0 )); then
      echo "FAIL  logcat read death rc=$drc"; DEATH_LOG_RC=1; fail=1
    fi
    DEADLINE="$(grep -E "SLOT_DEATH pkg=com\.elegy\.guestapp .*slot=[0-9]+ gen=[0-9]+ pid=$PID " "$OUT/logcat_death.txt" | head -1 || true)"
    [[ -n "$DEADLINE" ]] && break
    sleep 1
  done
  DEAD_SLOT="$(printf '%s' "$DEADLINE" | grep -oE "slot=[0-9]+" | head -1 | cut -d= -f2 || true)"
  OLDGEN_LINE="$(printf '%s' "$DEADLINE" | grep -oE "gen=[0-9]+" | head -1 | cut -d= -f2 || true)"
  echo "   dead-slot: $DEAD_SLOT"
  grep "SLOT_DEATH" "$OUT/logcat_death.txt" | tail -2 || true
  ALIVE=1
  for _i in $(seq 1 10); do
    ST="$($ADB shell "ps -A -o PID,STAT" 2>/dev/null | awk -v p="$PID" '$1==p {print $2}' | tr -d '\r')"
    if [[ -z "$ST" || "$ST" == Z* ]]; then ALIVE=0; break; fi
    sleep 1
  done
  if [[ "$ALIVE" -ne 0 ]]; then
    echo "FAIL  old pid $PID still alive after kill"; fail=1
  fi
  cprc=0
  logcat_capture "$OUT/crash_post_death.txt" -d -b crash || cprc=$?
  if (( cprc == 2 || cprc == 4 )); then
    echo "FAIL  crash read post_death rc=$cprc"; CRASH_POST_DEATH_RC=1; fail=1
  fi
  BINDLINE="$(grep -E "SLOT_BIND pkg=com\.elegy\.guestapp .*slot=$DEAD_SLOT gen=$OLDGEN_LINE pid=$PID " "$OUT/logcat.txt" | head -1 || true)"
  if [[ "$DEATH_LOG_RC" -eq 0 && -n "$DEAD_SLOT" && -n "$OLDGEN_LINE" && -n "$BINDLINE" ]]; then
    pass_gate G_SLOT_DEATH_RECYCLED "SLOT_DEATH recycled (pid $PID, slot $DEAD_SLOT, gen $OLDGEN_LINE)"
  else
    fail_gate G_SLOT_DEATH_RECYCLED "SLOT_DEATH recycled (pid $PID)"
  fi

  # 回收后的槽位必须能再次分配（重新加载同一客体）
  REUSE_LOG_RC=0
  RELOAD_START_RC=0
  $ADB logcat -c || { echo "FAIL logcat clear"; exit 1; }
  RELOAD_RUN_ID="reload-$(date +%s)-$$"
  # P0-13: 可信宿主 PID 只取自本轮已校验的 SMOKE BEGIN/END 两条精确 Container: 日志头，
  # 绝不再从可伪造的 SMOKE 消息体取 pid。
  RELOAD_HOST_PID="$(head -1 "$OUT/smoke_host_pid.txt" 2>/dev/null | tr -d '\r' || true)"
  if [[ ! "$RELOAD_HOST_PID" =~ ^[1-9][0-9]*$ ]]; then
    echo "FAIL  trusted host pid unavailable from SMOKE BEGIN/END headers"
    fail=1
    RELOAD_HOST_PID=""
  fi
  am_start -n "$PKG/.debug.ReloadActivity" \
    --es guest_apk "$GUEST_IN_APP" --es guest_apk_sha256 "$GUEST_SHA" \
    --es split_apk "$SPLIT_IN_APP" --es split_apk_sha256 "$SPLIT_SHA" \
    --es run_id "$RELOAD_RUN_ID" >/dev/null || RELOAD_START_RC=$?
  for _i in $(seq 1 12); do
    sleep 1
    REUSE_LOG_RC=0
    rrc=0
    logcat_capture "$OUT/logcat_reuse.txt" -d -s Container:I GuestApp:I || rrc=$?
    if (( rrc != 0 )); then
      echo "FAIL  logcat read reuse rc=$rrc"; REUSE_LOG_RC=1; fail=1
    fi
    if grep -q "RELOAD load_guest=ok=true slot=$DEAD_SLOT" "$OUT/logcat_reuse.txt"; then
      sleep 2
      rrc=0
      logcat_capture "$OUT/logcat_reuse.txt" -d -s Container:I GuestApp:I || rrc=$?
      if (( rrc != 0 )); then
        echo "FAIL  logcat read reuse rc=$rrc"; REUSE_LOG_RC=1; fail=1
      fi
      break
    fi
  done
  crc2=0
  logcat_capture "$OUT/crash_reuse.txt" -d -b crash || crc2=$?
  if (( crc2 == 2 || crc2 == 4 )); then
    echo "FAIL  crash read reuse rc=$crc2"; CRASH_REUSE_RC=1; fail=1
  fi
  OLDGEN="$OLDGEN_LINE"
  # P0-13: 用本轮 apk 标识、行序、宿主 PID 与 RELOAD_THREAD 工作线程 TID 绑定完成记录。
  RELOAD_BIND="$(python3 - "$OUT/logcat_reuse.txt" "$GUEST_IN_APP" "$DEAD_SLOT" "$OLDGEN" "$RELOAD_RUN_ID" "$RELOAD_HOST_PID" <<'PY'
import sys
path, apk, slot, oldgen, runid, hostpid = sys.argv[1:7]

def canon(v):
    if v is None:
        return None
    v = v.strip()
    if not v or not v.isdigit():
        return None
    n = int(v)
    return n if str(n) == v else None

def tokens(msg):
    d = {}
    for t in msg.split():
        if "=" not in t:
            continue
        k, v = t.split("=", 1)
        if k in d:
            return None
        d[k] = v
    return d

if canon(hostpid) is None or canon(hostpid) <= 0:
    print("FAIL non-canonical trusted host pid: " + str(hostpid)); sys.exit(0)
if canon(slot) is None or canon(oldgen) is None:
    print("FAIL non-canonical slot/oldgen"); sys.exit(0)

recs = []
try:
    for i, line in enumerate(open(path, errors="replace")):
        p = line.split(None, 6)
        if len(p) >= 7:
            recs.append((i, p[2], p[3], p[5], p[6]))
except OSError:
    print("FAIL reload log unreadable"); sys.exit(0)

def collect(head, second=None):
    """按独立 token 精确匹配事件；second 必须是完整 token（禁止前缀放行 start_noise）。"""
    out = []
    for i, pid, tid, tag, msg in recs:
        if tag != "Container:":
            continue
        toks = msg.split()
        if not toks or toks[0] != head:
            continue
        if second is not None:
            if len(toks) < 2 or toks[1] != second:
                # 出现带噪声后缀的同名事件：直接判失败，绝不静默当作未发生。
                print("FAIL %s token=%s want=%s" % (head, toks[1] if len(toks) > 1 else "<none>", second))
                sys.exit(0)
        d = tokens(msg)
        if d is None:
            print("FAIL duplicate key in " + head); sys.exit(0)
        out.append((i, pid, tid, d))
    return out

enters = collect("RELOAD_ENTER")
threads = collect("RELOAD_THREAD", "start")
dones = collect("RELOAD", "load_guest=ok=true")
if len(enters) != 1 or len(threads) != 1 or len(dones) != 1:
    print("FAIL RELOAD event counts enter=%d thread=%d result=%d want=1/1/1"
          % (len(enters), len(threads), len(dones))); sys.exit(0)

ei, epid, etid, ed = enters[0]
ti, tpid, ttid, td = threads[0]
ri, rpid, rtid, rd = dones[0]
for name, d in (("enter", ed), ("thread", td), ("result", rd)):
    if d.get("run_id") != runid:
        print("FAIL %s run_id=%s want=%s" % (name, d.get("run_id"), runid)); sys.exit(0)
if ed.get("apk") != apk:
    print("FAIL RELOAD_ENTER apk=%s want=%s" % (ed.get("apk"), apk)); sys.exit(0)
if epid != hostpid or tpid != hostpid or rpid != hostpid:
    print("FAIL RELOAD host pid enter=%s thread=%s result=%s want=%s"
          % (epid, tpid, rpid, hostpid)); sys.exit(0)
if canon(ttid) is None or canon(ttid) <= 0:
    print("FAIL non-canonical worker tid: " + str(ttid)); sys.exit(0)
if rtid != ttid:
    print("FAIL result tid=%s != thread tid=%s" % (rtid, ttid)); sys.exit(0)
# 事件日志头 TID 必须是规范正整数：tid=0 或非数字一律拒绝。
if canon(etid) is None or canon(etid) <= 0:
    print("FAIL non-canonical enter tid: " + str(etid)); sys.exit(0)
if not (ei < ti < ri):
    print("FAIL RELOAD line order enter=%d thread=%d result=%d" % (ei, ti, ri)); sys.exit(0)
if rd.get("slot") != slot:
    print("FAIL result slot=%s want=%s" % (rd.get("slot"), slot)); sys.exit(0)
newgen = canon(rd.get("generation"))
newpid = canon(rd.get("pid"))
if newgen is None or newpid is None or newgen <= 0 or newpid <= 0:
    print("FAIL non-canonical result generation/pid"); sys.exit(0)
if newgen != canon(oldgen) + 1:
    print("FAIL generation=%s want=%s" % (newgen, canon(oldgen) + 1)); sys.exit(0)
if newpid == canon(hostpid):
    print("FAIL reload reused host pid"); sys.exit(0)
print("OK %d %d %s %s %d %d %d" % (newpid, newgen, hostpid, ttid, ei + 1, ti + 1, ri + 1))
PY
)"
  RELOAD_BIND_OK=0
  NEWPID=""
  NEWGEN=""
  if [[ "$RELOAD_BIND" == OK\ * ]]; then
    read -r _ NEWPID NEWGEN RB_HOST RB_TID RB_ELN RB_TLN RB_RLN <<< "$RELOAD_BIND"
    RELOAD_BIND_OK=1
  else
    echo "FAIL  reload binding: ${RELOAD_BIND:-<none>}"; fail=1
  fi
  if [[ -n "$NEWPID" && "$NEWPID" == "$PID" ]]; then
    echo "FAIL  reload reused dead pid $PID"; fail=1
  fi
  if [[ -z "$NEWPID" ]] || ! grep -q "GUEST_LOAD start .*pid=$NEWPID" "$OUT/logcat_reuse.txt"; then
    echo "FAIL  new pid $NEWPID lacks GUEST_LOAD"; fail=1
  fi
  REUSE_OK=0
  if [[ "$REUSE_LOG_RC" -eq 0 && "$CRASH_POST_DEATH_RC" -eq 0 && "$CRASH_REUSE_RC" -eq 0 \
      && "$RELOAD_START_RC" -eq 0 && "$RELOAD_BIND_OK" -eq 1 \
      && -n "$DEAD_SLOT" && -n "$NEWPID" && "$NEWPID" != "$PID" \
      && -n "$NEWGEN" && -n "$OLDGEN" && "$NEWGEN" -gt "$OLDGEN" ]] \
      && grep -q "RELOAD load_guest=ok=true slot=$DEAD_SLOT generation=$NEWGEN pid=$NEWPID" "$OUT/logcat_reuse.txt" \
      && [[ "$(awk -v p="$NEWPID" '$3==p' "$OUT/logcat_reuse.txt" | grep -c "GUEST_LOAD end ok=true" || true)" -gt 0 ]] \
      && $ADB shell "ps -A -o PID" | awk '{print $1}' | grep -qx "$NEWPID"; then
    REUSE_OK=1
  fi
  for f in "$OUT"/crash_post_death.txt "$OUT"/crash_reuse.txt; do
    [[ -f "$f" ]] || continue
    base="$(basename "$f")" || base="?"
    if grep -q "com.elegy.container" "$f"; then
      echo "FAIL  crash after slot death/reuse in $base"; fail=1
      REUSE_OK=0
    fi
  done
  if [[ "$REUSE_OK" -eq 1 ]]; then
    pass_gate G_SLOT_REALLOCATED "slot $DEAD_SLOT atomically reallocated (old $PID -> new $NEWPID)"
  else
    fail_gate G_SLOT_REALLOCATED "freed slot atomic reallocation"
  fi
fi

AFTER_DEATH_RC=0
if ! $ADB shell dumpsys activity activities > "$OUT/dumpsys_after_death.txt" 2>/dev/null; then
  echo "FAIL  dumpsys after death"; AFTER_DEATH_RC=1; fail=1
fi
P2_AFTER_OK=0
if [[ "$P2OK" -eq 1 && "$AFTER_DEATH_RC" -eq 0 ]]; then
  if AFTER_INFO="$(parse_top_record "$OUT/dumpsys_after_death.txt")" \
      && [[ "$AFTER_INFO" == "$P2ID $P2COMP $P2TASK" ]]; then
    P2_AFTER_OK=1
  fi
fi
if [[ "$P2_AFTER_OK" -eq 1 ]]; then
  pass_gate G_P2_ALIVE_AFTER_P0_DEATH "P2 ActivityRecord $P2ID alive after P0 death"
else
  fail_gate G_P2_ALIVE_AFTER_P0_DEATH "P2 ActivityRecord ${P2ID:-<none>} missing after P0 death"
fi

echo "== task check"
grep -E "topResumedActivity|guestapp" "$OUT/dumpsys_activities.txt" | head -5 || true

GATE_TOTAL=$(wc -l < "$GATES" | tr -d ' ')
GATE_UNIQ=$(cut -f1 "$GATES" | sort -u | wc -l | tr -d ' ')
if [[ "$GATE_TOTAL" != "$GATE_UNIQ" ]]; then
  echo "FAIL  duplicate gate IDs ($GATE_TOTAL vs $GATE_UNIQ)"; fail=1
fi
EXPECTED_GATE_FILE="$ROOT/scripts/expected_gates.txt"
if [[ ! -s "$EXPECTED_GATE_FILE" ]]; then
  echo "FAIL  expected_gates.txt missing"; exit 1
fi
EXPECTED_HARD_GATES="$(grep -cve '^$' "$EXPECTED_GATE_FILE")"
EXPECTED_GATE_UNIQ="$(sort -u "$EXPECTED_GATE_FILE" | grep -cve '^$' || true)"
if [[ "$EXPECTED_HARD_GATES" != "$EXPECTED_GATE_UNIQ" ]]; then
  echo "FAIL  expected_gates.txt has duplicate IDs ($EXPECTED_HARD_GATES vs $EXPECTED_GATE_UNIQ)"; fail=1
fi
if diff -q <(cut -f1 "$GATES") "$EXPECTED_GATE_FILE" >/dev/null; then
  echo "PASS  gate ID set matches expected"
else
  echo "FAIL  gate ID set differs from expected"; fail=1
fi
opt_pass=$(grep -c '^PASS  POST_NOTIFICATIONS granted' "$OUT/verify_stdout.txt" 2>/dev/null || true)
opt_warn=$(grep -c '^WARN  POST_NOTIFICATIONS' "$OUT/verify_stdout.txt" 2>/dev/null || true)
all_pass=$(awk -F'\t' '$2=="PASS"{c++} END{print c+0}' "$OUT/gates.tsv" 2>/dev/null || echo 0)
hard_fail=$(awk -F'\t' '$2=="FAIL"{c++} END{print c+0}' "$OUT/gates.tsv" 2>/dev/null || echo 0)
hard_pass=$all_pass
echo "SUMMARY hard_pass=$hard_pass hard_fail=$hard_fail opt_pass=$opt_pass opt_warn=$opt_warn"
if [[ "$hard_pass" -ne "$EXPECTED_HARD_GATES" ]]; then
  echo "FAIL  hard gate count $hard_pass != expected $EXPECTED_HARD_GATES"; fail=1
fi
# R32: 最终清理与存在性复核必须在最终退出码确定之前完成（EXIT trap 兜底）。
cleanup_extsender || true
exec >&3 2>&3
cat "$OUT/verify_stdout.txt"
exit $fail
