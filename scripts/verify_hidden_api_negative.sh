#!/usr/bin/env bash
# Hidden API 阴性对照：反射阴性 + 仅 JNI 调 setHiddenApiExemptions 被 ART 拒绝。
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
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
OUT="$ROOT/artifacts/hiddenapi-neg-$(date +%Y%m%d-%H%M%S)"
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

reset() {
  RESTORE_OK=0
  if [[ "${ORIG_NB:-}" == "" ]]; then
    $ADB shell setprop debug.container.nobypass '""' >/dev/null 2>&1 || return 0
  else
    $ADB shell setprop debug.container.nobypass "$ORIG_NB" >/dev/null 2>&1 || return 0
  fi
  local check
  check="$($ADB shell getprop debug.container.nobypass | tr -d '\r')" || return 0
  if [[ "$check" == "${ORIG_NB:-}" ]]; then RESTORE_OK=1; fi
  $ADB shell am force-stop "$PKG" >/dev/null 2>&1 || true
}

if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  SDK_DIR="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
  GRADLE_BIN="$(ls -d "$HOME/.gradle/wrapper/dists/gradle-8.14.3-all/"*/gradle-8.14.3/bin/gradle | head -1)"
  ANDROID_HOME="$SDK_DIR" "$GRADLE_BIN" --console=plain -q :host:app:assembleProbe >/dev/null
fi
$ADB install -r "$APK" >/dev/null || { echo "FAIL install"; exit 1; }
shasum -a 256 "$APK" > "$OUT/apk_sha256.txt" || { echo "FAIL apk sha write"; exit 1; }
ORIG_NB="$($ADB shell getprop debug.container.nobypass | tr -d '\r')" \
  || { echo "FAIL original getprop"; exit 1; }
trap reset EXIT INT TERM
echo "orig_nobypass=${ORIG_NB:-<unset>}" > "$OUT/prop_before.txt"
$ADB shell setprop debug.container.nobypass 1 \
  || { echo "FAIL setprop nobypass"; exit 1; }
CUR="$($ADB shell getprop debug.container.nobypass | tr -d '\r')" \
  || { echo "FAIL nobypass readback rc"; exit 1; }
[[ "$CUR" == "1" ]] || { echo "FAIL nobypass readback=$CUR"; exit 1; }

# 1) 反射阴性
$ADB logcat -c || true
$ADB shell am force-stop "$PKG" || true
am_start -W -n "$PKG/.debug.DebugActivity" >/dev/null 2>&1 || true
sleep 6
rrc=0
logcat_capture "$OUT/logcat_reflect.txt" -d -s Container:I System.err:W || rrc=$?
if (( rrc != 0 )); then
  echo "FAIL  logcat read reflect rc=$rrc"; exit 1
fi

# 2) 仅 JNI 阴性
$ADB shell am force-stop "$PKG" || true
$ADB logcat -c || true
am_start -W -n "$PKG/.debug.DebugActivity" --ez jni_negative true >/dev/null 2>&1 || true
sleep 6
jrc=0
logcat_capture "$OUT/logcat_jni.txt" -d || jrc=$?
if (( jrc != 0 )); then
  echo "FAIL  logcat read jni rc=$jrc"; exit 1
fi

fail=0
RPID="$(grep "HIDDEN_API ensureExempt skipped" "$OUT/logcat_reflect.txt" | head -1 | awk '{print $3}')"
JPID="$(grep -E "HIDDEN_API_JNI_DENIED result=false([[:space:]]|$)" "$OUT/logcat_jni.txt" | head -1 | awk '{print $3}')"
if [[ -z "$RPID" || -z "$JPID" ]]; then
  echo "FAIL  cannot lock hidden probe pid"; exit 1
fi
awk -v p="$RPID" '$3==p' "$OUT/logcat_reflect.txt" > "$OUT/logcat_reflect_pid.txt"
awk -v p="$JPID" '$3==p' "$OUT/logcat_jni.txt" > "$OUT/logcat_jni_pid.txt"
check_reflect() {
  if grep -qE "$1" "$OUT/logcat_reflect_pid.txt"; then echo "PASS  reflect: $1"; else echo "FAIL  reflect: $1"; fail=1; fi
}
check_jni() {
  if grep -qE "$1" "$OUT/logcat_jni_pid.txt"; then echo "PASS  jni: $1"; else echo "FAIL  jni: $1"; fail=1; fi
}
check_reflect "HIDDEN_API ensureExempt skipped by debug.container.nobypass"
check_reflect "HIDDEN_API ensureExempt bypass=false nativeOk=false verified=false([[:space:]]|$)"
SDK="$($ADB shell getprop ro.build.version.sdk | tr -d '\r')"
if [[ "$SDK" -ge 33 ]]; then
  check_reflect "HIDDEN_API blocked_probe failed: java.lang.NoSuchFieldException: No field sApplications in class Landroid/app/LoadedApk;"
else
  check_reflect "HIDDEN_API blocked_probe failed: java.lang.NoSuchMethodException: dalvik\.system\.VMRuntime\.setHiddenApiExemptions[[:space:]]*\["
fi
if [[ -n "$RPID" ]] && grep -qE "blocked_probe failed" "$OUT/logcat_reflect_pid.txt" \
    && grep -qE "verified=false([[:space:]]|$)" "$OUT/logcat_reflect_pid.txt"; then
  echo "PASS  reflect probe same pid ($RPID)"
else
  echo "FAIL  reflect probe pid filter ($RPID)"; fail=1
fi
check_jni "HIDDEN_API_JNI_DENIED result=false([[:space:]]|$)"
if [[ -n "$JPID" ]] && grep -qE "(using JNI: denied|JNI, denied)" "$OUT/logcat_jni_pid.txt" \
    && grep -q "setHiddenApiExemptions" "$OUT/logcat_jni_pid.txt"; then
  echo "PASS  jni probe same pid ($JPID)"
else
  echo "FAIL  jni probe pid filter ($JPID)"; fail=1
fi
check_jni "Ldalvik/system/VMRuntime;->setHiddenApiExemptions\(\[Ljava/lang/String;\)V.*(using JNI: denied|JNI, denied)"
reset
trap - EXIT INT TERM
PROP_AFTER="$($ADB shell getprop debug.container.nobypass | tr -d '\r')" \
  || { echo "FAIL final getprop"; exit 1; }
printf 'after=%s\n' "${PROP_AFTER:-<unset>}" > "$OUT/prop_after.txt"
if [[ "${RESTORE_OK:-0}" -eq 1 && "${PROP_AFTER:-}" == "${ORIG_NB:-}" ]]; then
  echo "PASS  hidden prop restored"
else
  echo "FAIL  hidden prop not restored (${PROP_AFTER:-} != ${ORIG_NB:-})"; fail=1
fi
echo "artifacts: $OUT"
exit $fail
