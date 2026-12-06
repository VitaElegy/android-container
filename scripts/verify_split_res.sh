#!/usr/bin/env bash
# 资源 split 验收：AAB -> bundletool -> base-master + base-fr + base-arm64_v8a
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
. "$ROOT/scripts/logcat_archive_lib.sh" \
  || { echo "FAIL missing logcat_archive_lib.sh" >&2; exit 2; }
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
SERIAL="${1:-}"
[[ -n "$SERIAL" ]] && ADB="$ADB -s $SERIAL"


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
OUT="$ROOT/artifacts/splitres-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"

# P5-GATE P1：归档关键脚本与源码 SHA-256（写入失败即整轮失败）。
{
  for _f in "$ROOT/host/app/build/outputs/apk/probe/app-probe.apk" \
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

SDK_DIR="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
export ANDROID_HOME="$SDK_DIR"
GRADLE_BIN="$(ls -d "$HOME/.gradle/wrapper/dists/gradle-8.14.3-all/"*/gradle-8.14.3/bin/gradle | head -1)"
if [[ "${SKIP_BUILD:-0}" != "1" ]]; then
  "$GRADLE_BIN" --console=plain -q :guest:app:bundleMainappDebug :host:app:assembleProbe
fi

AAB="$ROOT/guest/app/build/outputs/bundle/mainappDebug/app-mainapp-debug.aab"
BT=/tmp/bundletool-all.jar
[[ -f "$BT" ]] || curl -L --fail -o "$BT" https://github.com/google/bundletool/releases/download/1.18.3/bundletool-all-1.18.3.jar

rm -rf /tmp/splitres /tmp/guest.apks && mkdir -p /tmp/splitres
java -jar "$BT" build-apks --bundle="$AAB" --output=/tmp/guest.apks \
  --ks="$HOME/.android/debug.keystore" --ks-pass=pass:android \
  --ks-key-alias=androiddebugkey --key-pass=pass:android >/dev/null
unzip -q -o /tmp/guest.apks -d /tmp/splitres
BASE=/tmp/splitres/splits/base-master.apk
FR=/tmp/splitres/splits/base-fr.apk
ABI=/tmp/splitres/splits/base-arm64_v8a.apk
for f in "$BASE" "$FR" "$ABI"; do [[ -f "$f" ]] || { echo "missing $f"; exit 2; }; done
BSH="$(shasum -a 256 "$BASE" | awk 'NR==1{print $1}')" || { echo "FAIL sha base"; exit 1; }
FSH="$(shasum -a 256 "$FR" | awk 'NR==1{print $1}')" || { echo "FAIL sha fr"; exit 1; }
ASH="$(shasum -a 256 "$ABI" | awk 'NR==1{print $1}')" || { echo "FAIL sha abi"; exit 1; }

$ADB install -r "$ROOT/host/app/build/outputs/apk/probe/app-probe.apk" >/dev/null
shasum -a 256 "$ROOT/host/app/build/outputs/apk/probe/app-probe.apk" "$BASE" "$FR" "$ABI" > "$OUT/apk_sha256.txt" \
  || { echo "FAIL apk sha write"; exit 1; }

stage() {
  local src="$1" dst="$2"
  $ADB push "$src" /data/local/tmp/"$(basename "$dst")" >/dev/null
  if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
    $ADB shell "mkdir -p /data/data/$PKG/files; cp /data/local/tmp/$(basename "$dst") $dst; chown \$(stat -c %u:%g /data/data/$PKG) $dst; chmod 400 $dst; restorecon $dst"
  else
    $ADB shell "su -c 'mkdir -p /data/data/$PKG/files; cp /data/local/tmp/$(basename "$dst") $dst; chown \$(stat -c %u:%g /data/data/$PKG) $dst; chmod 400 $dst; restorecon $dst'"
  fi
}
stage "$BASE" "/data/data/$PKG/files/guest_res.apk"
stage "$FR" "/data/data/$PKG/files/base-fr.apk"
stage "$ABI" "/data/data/$PKG/files/base-arm64.apk"

fail=0
check_device_sha() { # round path expected
  local round="$1" path="$2" want="$3" got n base
  base="$(basename "$path")" || base="?"
  n="$(awk -v p="$path" '$2==p{c++} END{print c+0}' "$OUT/device_split_sha_$round.txt" 2>/dev/null || true)"
  n="${n:-0}"
  got="$(awk -v p="$path" '$2==p{print $1}' "$OUT/device_split_sha_$round.txt" 2>/dev/null || true)"
  if [[ "$n" -eq 1 && -n "$got" && "$got" == "$want" ]]; then
    echo "PASS  device sha $round $base"
    return 0
  fi
  echo "FAIL  device sha $round $base records=$n got=${got:-<missing>} want=$want"
  fail=1
  return 1
}
verify_round_sha() { # round path:sha ...
  local round="$1" pair path want
  shift
  for pair in "$@"; do
    path="${pair%%|*}"
    want="${pair##*|}"
    check_device_sha "$round" "$path" "$want" || true
  done
}

run_case() {
  local fr="$1" out="$2" round paths=() pairs=() path want
  if [[ "$fr" == "yes" ]]; then
    round=fr
    paths=("/data/data/$PKG/files/guest_res.apk" "/data/data/$PKG/files/base-fr.apk" "/data/data/$PKG/files/base-arm64.apk")
    pairs=("/data/data/$PKG/files/guest_res.apk|$BSH" "/data/data/$PKG/files/base-fr.apk|$FSH" "/data/data/$PKG/files/base-arm64.apk|$ASH")
  else
    round=no_fr
    paths=("/data/data/$PKG/files/guest_res.apk" "/data/data/$PKG/files/base-arm64.apk")
    pairs=("/data/data/$PKG/files/guest_res.apk|$BSH" "/data/data/$PKG/files/base-arm64.apk|$ASH")
  fi
  $ADB logcat -c || { echo "FAIL  logcat clear $round"; exit 1; }
  $ADB shell am force-stop "$PKG" || true
  if [[ "$fr" == "no" ]]; then
    # ABI-only 对照：清空客体提取目录，确保 .so 来自 ABI split 而非旧缓存
    if $ADB shell id 2>/dev/null | grep -q "uid=0"; then
      $ADB shell "rm -rf /data/data/$PKG/guests/com.elegy.guestapp" || true
    else
      $ADB shell "su -c 'rm -rf /data/data/$PKG/guests/com.elegy.guestapp'" || true
    fi
  fi
  if [[ "$fr" == "yes" ]]; then
    am_start -W -n "$PKG/.debug.DebugActivity" \
      --es guest_apk "/data/data/$PKG/files/guest_res.apk" --es guest_apk_sha256 "$BSH" \
      --es guest_pkg com.elegy.guestapp \
      --es split_apk "/data/data/$PKG/files/base-fr.apk" --es split_apk_sha256 "$FSH" \
      --es split_apk2 "/data/data/$PKG/files/base-arm64.apk" --es split_apk2_sha256 "$ASH" \
      --ez load_guest true --ez launch_guest true >/dev/null
  else
    am_start -W -n "$PKG/.debug.DebugActivity" \
      --es guest_apk "/data/data/$PKG/files/guest_res.apk" --es guest_apk_sha256 "$BSH" \
      --es guest_pkg com.elegy.guestapp \
      --es split_apk "/data/data/$PKG/files/base-arm64.apk" --es split_apk_sha256 "$ASH" \
      --ez load_guest true --ez launch_guest true >/dev/null
  fi
  sleep 12
  if ! $ADB shell "sha256sum ${paths[*]}" > "$OUT/device_split_sha_$round.txt"; then
    echo "FAIL  device sha read $round"
    fail=1
  fi
  verify_round_sha "$round" "${pairs[@]}"
  lrc=0
  logcat_capture "$out" -d -s Container:I ContainerNative:I GuestApp:I System.err:W AndroidRuntime:E || lrc=$?
  if (( lrc != 0 )); then
    echo "FAIL  logcat read $(basename "$out") rc=$lrc"
    fail=1
  fi
  crc=0
  logcat_capture "$OUT/crash_$(basename "$out")" -d -b crash || crc=$?
  if (( crc == 2 || crc == 4 )); then
    echo "FAIL  crash buffer read $(basename "$out") rc=$crc"
    fail=1
  fi
}

run_case no "$OUT/logcat_no_fr.txt"
run_case yes "$OUT/logcat.txt"
for f in "$OUT/crash_logcat.txt" "$OUT/crash_logcat_no_fr.txt"; do
  [[ -f "$f" ]] || { base="$(basename "$f")" || base="?"; echo "FAIL missing $base"; fail=1; }
done
for f in "$OUT"/crash_logcat*.txt; do
  base="$(basename "$f")" || base="?"
  if grep -q "com.elegy.container" "$f" 2>/dev/null; then
    echo "FAIL  native crash in $base"; fail=1
  fi
done


check() {
  if grep -qE "$1" "$OUT/logcat.txt"; then echo "PASS  $1"; else echo "FAIL  $1"; fail=1; fi
}
check_no_fr() {
  if grep -qE "$1" "$OUT/logcat_no_fr.txt"; then echo "PASS  no-fr: $1"; else echo "FAIL  no-fr: $1"; fail=1; fi
}
# P0-04：逐行精确解析两轮的资产记录（Python，禁止正则子串匹配）：
#   日志 tag 必须精确为 GuestApp:；消息按空白切成 k=v；
#   键 pathLeak 必须恰出现 1 次、且值严格等于 "0"；
#   重复 pathLeak、冲突值、相似键名（xpathLeak/pathLeak2…）、缺失一律 FAIL；
#   每轮 GUEST_RES_ASSETS / GUEST_SPLIT_RES_ASSETS 各至少 1 条。
assert_fd_assets() { # file label
  local rc=0
  python3 - "$1" "$2" <<'PY' || rc=1
import sys

TAGS = ("GUEST_RES_ASSETS", "GUEST_SPLIT_RES_ASSETS")
path, label = sys.argv[1], sys.argv[2]
try:
    with open(path, errors="replace") as fh:
        lines = fh.read().splitlines()
except OSError:
    print("FAIL  %s: unreadable %s" % (label, path))
    sys.exit(1)

counts = {t: 0 for t in TAGS}
bad = []
for line in lines:
    p = line.split(None, 6)
    # 只认精确 GuestApp: 标签，且消息首 token 必须精确等于目标 tag。
    if len(p) < 7 or p[5] != "GuestApp:":
        continue
    parts = p[6].split()
    if not parts or parts[0] not in TAGS:
        continue
    tag = parts[0]
    counts[tag] += 1
    leaks = []
    similar = False
    for tok in parts[1:]:
        if "=" not in tok:
            continue
        key, val = tok.split("=", 1)
        if key == "pathLeak":
            leaks.append(val)
        elif "pathLeak" in key:
            similar = True
    if similar or len(leaks) != 1 or leaks[0] != "0":
        bad.append((tag, p[6]))

ok = True
for tag in TAGS:
    if counts[tag] < 1:
        print("FAIL  %s: %s records=0" % (label, tag))
        ok = False
    else:
        print("PASS  %s: %s records=%d" % (label, tag, counts[tag]))
for tag, msg in bad:
    print("FAIL  %s: %s bad record: %s" % (label, tag, msg))
    ok = False
sys.exit(0 if ok else 1)
PY
  [[ "$rc" -eq 0 ]] || fail=1
}
check "GUEST_LOAD end ok=true"
check "GUEST_SPLIT_RES value=LOCALE_FR_SPLIT$"
check "GUEST_NATIVE open=[0-9]+"
# P0-04：Activity / 配置上下文的资源必须全部来自固定 FD 的 ApkAssets
# （loadApkAssets 缓存命中，assetPath 为空；pathLeak 非 0 即说明框架按路径重开了 APK）。
check "GUEST_RES_FD_CACHE ok=true pinned=[1-9][0-9]*"
check "GUEST_RES_ASSETS guest=[1-9][0-9]* pathLeak=0 "
check "GUEST_SPLIT_RES_ASSETS guest=[1-9][0-9]* pathLeak=0 "
check_no_fr "GUEST_SPLIT_RES value=LOCALE_BASE$"
check_no_fr "GUEST_RES_FD_CACHE ok=true pinned=[1-9][0-9]*"
check_no_fr "GUEST_RES_ASSETS guest=[1-9][0-9]* pathLeak=0 "
assert_fd_assets "$OUT/logcat.txt" "FR"
assert_fd_assets "$OUT/logcat_no_fr.txt" "no-FR"
check_no_fr "GUEST_LOAD extracted native libs=[1-9][0-9]*"
check_no_fr "GUEST_NATIVE open=[0-9]+"
assert_no_fr_no_split() { # file label
  local f="$1" label="$2"
  if grep -qE "LOCALE_FR_SPLIT$" "$f"; then
    echo "FAIL  $label: split resource leaked into no-FR run"
    fail=1
  else
    echo "PASS  $label: no split resource"
  fi
}
assert_no_fr_no_split "$OUT/logcat_no_fr.txt" "no-FR"
if grep -q "com.elegy.container" "$OUT/crash_logcat.txt" "$OUT/crash_logcat_no_fr.txt" 2>/dev/null; then
  echo "FAIL  native crash"; fail=1
else
  echo "PASS  no crash"
fi
echo "artifacts: $OUT"
exit $fail
