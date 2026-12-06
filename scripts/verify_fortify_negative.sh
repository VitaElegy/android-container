#!/usr/bin/env bash
set -euo pipefail
# FORTIFY 越界负例：子进程调用钩子后的 __getcwd_chk/__readlink_chk/realpath_chk
# 越界必须 SIGABRT；本脚本独立运行，避免 debuggerd 污染主冒烟 crash 缓冲。
set -uo pipefail
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
[[ -n "$SERIAL" ]] && ADB="$ADB -s $SERIAL"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
. "$ROOT/scripts/logcat_archive_lib.sh" \
  || { echo "FAIL missing logcat_archive_lib.sh" >&2; exit 2; }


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

PKG=com.elegy.container
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
OUT="$ROOT/artifacts/fortify-neg-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

# P5-GATE P1：归档关键脚本与源码 SHA-256（写入失败即整轮失败）。
{
  for _f in "$APK" \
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

if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  SDK_DIR="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  GRADLE_BIN="$(ls -d "$HOME/.gradle/wrapper/dists/gradle-8.14.3-all/"*/gradle-8.14.3/bin/gradle | head -1)"
  ANDROID_HOME="$SDK_DIR" "$GRADLE_BIN" --console=plain -q :host:app:assembleProbe >/dev/null \
    || { echo "FAIL build"; exit 1; }
fi
$ADB install -r "$APK" >/dev/null || { echo "FAIL install"; exit 1; }
shasum -a 256 "$APK" > "$OUT/apk_sha256.txt" || { echo "FAIL apk sha write"; exit 1; }

$ADB logcat -c || { echo "FAIL logcat clear"; exit 1; }
$ADB shell am force-stop "$PKG" || { echo "FAIL force-stop"; exit 1; }
am_start -W -n "$PKG/.debug.DebugActivity" --ez fortify_negative true >/dev/null 2>&1 \
  || { echo "FAIL start fortify"; exit 1; }
for _i in $(seq 1 20); do
  frc=0
  logcat_capture "$OUT/fortify.txt" -d -s Container:I ContainerNative:I || frc=$?
  # 2/4：发布后仍泄露或工具失败，必须立即失败；3：崩溃证据（本负例要求子进程
  # SIGABRT），由 check_fortify.py 精确判定，不在此处吞掉。
  if (( frc == 2 || frc == 4 )); then
    echo "FAIL logcat fortify rc=$frc"; exit 1
  fi
  if [[ "$(grep -c "FORTIFY_CHILD case=" "$OUT/fortify.txt" || true)" -ge 6 ]] \
      && grep -q "FORTIFY_NEG " "$OUT/fortify.txt"; then
    break
  fi
  sleep 1
done
crc=0
logcat_capture "$OUT/child_crash.txt" -d -b crash || crc=$?
if (( crc == 2 || crc == 4 )); then
  echo "FAIL logcat crash rc=$crc"; exit 1
fi

fail=0
if grep -qE "FORTIFY_NEG getcwd=1 readlink=1 readlinkat=1 open_2=1 openat_2=1 realpath_handler=1 .*got_ro=1" "$OUT/fortify.txt"; then
  echo "PASS  FORTIFY_NEG getcwd/readlink/readlinkat/open_2/openat_2 + realpath_handler"
else
  echo "FAIL  FORTIFY_NEG (see fortify.txt)"
  fail=1
fi
python3 "$ROOT/scripts/check_fortify.py" "$OUT/fortify.txt" "$OUT/child_crash.txt" "$ROOT" "$APK" || fail=1
if grep -q "FORTIFY_NEG_FAIL" "$OUT/fortify.txt"; then
  echo "FAIL  FORTIFY_NEG_FAIL observed"; fail=1
fi
echo "artifacts: $OUT"
exit $fail
