#!/usr/bin/env bash
# 启动指定 AVD -> 等系统/存储就绪 -> 跑 verify_phase12.sh -> 只关停本次模拟器。
set -uo pipefail
AVD="${1:?usage: emu_verify.sh <avd> <even-port>}"
PORT="${2:?usage: emu_verify.sh <avd> <even-port>}"
if [[ ! "$PORT" =~ ^[1-9][0-9]{3}$ ]] || (( 10#$PORT % 2 != 0 || 10#$PORT < 5554 || 10#$PORT > 5584 )); then
  echo "FAIL console port must be even in 5554..5584, got $PORT"; exit 2
fi
LOCKDIR="/tmp/emu-port-$PORT.lock"
if ! mkdir "$LOCKDIR" 2>/dev/null; then
  echo "FAIL port $PORT already locked by another run"; exit 2
fi
KEEP_LOCK=0
trap 'if [[ "$KEEP_LOCK" -eq 0 ]]; then rmdir "$LOCKDIR" 2>/dev/null || true; fi' EXIT
ADB="$HOME/Library/Android/sdk/platform-tools/adb -s emulator-$PORT"
EMU="$HOME/Library/Android/sdk/emulator/emulator"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
LOG="/tmp/emu-$AVD-$PORT.log"
if [[ ! -d "$(dirname "$EMU")" ]]; then
  echo "FAIL emulator directory missing: $(dirname "$EMU")"; exit 2
fi
real_exe() {
  python3 -c 'import os,sys
try:
    print(os.path.realpath(sys.argv[1]))
except OSError:
    sys.exit(1)' "$1" 2>/dev/null
}
EMU_DIR="$(cd "$(dirname "$EMU")" && pwd -P)" || { echo "FAIL emulator dir path"; exit 2; }
EMU_REAL="$(real_exe "$EMU")" || { echo "FAIL emulator realpath: $EMU"; exit 2; }
if [[ ! -f "$EMU_REAL" || ! -x "$EMU_REAL" ]]; then
  echo "FAIL emulator not executable: $EMU_REAL"; exit 2
fi

# 预先锁定该 AVD 唯一预期的 QEMU 可执行文件（宿主架构 + AVD ABI + -no-window 决定 headless）。
# 启动后首次观测与所有信号前都只认这两个精确路径，不再按文件名白名单放行 SDK 内其它 QEMU。
case "$(uname -s)-$(uname -m)" in
  Darwin-arm64) QEMU_SUBDIR="darwin-aarch64"; HOST_GUEST="aarch64" ;;
  Darwin-x86_64) QEMU_SUBDIR="darwin-x86_64"; HOST_GUEST="x86_64" ;;
  Linux-x86_64) QEMU_SUBDIR="linux-x86_64"; HOST_GUEST="x86_64" ;;
  Linux-aarch64|Linux-arm64) QEMU_SUBDIR="linux-aarch64"; HOST_GUEST="aarch64" ;;
  *) echo "FAIL unsupported host $(uname -s)/$(uname -m)"; exit 2 ;;
esac
AVD_HOME="${ANDROID_AVD_HOME:-$HOME/.android/avd}"
AVD_INI="$AVD_HOME/$AVD.ini"
if [[ ! -f "$AVD_INI" ]]; then
  echo "FAIL AVD ini missing: $AVD_INI"; exit 2
fi
AVD_DIR="$(sed -n 's/^[[:space:]]*path[[:space:]]*=[[:space:]]*//p' "$AVD_INI" | tail -1 | tr -d '\r' | sed 's/[[:space:]]*$//')"
if [[ -z "$AVD_DIR" ]]; then AVD_DIR="$AVD_HOME/$AVD.avd"; fi
AVD_ABI="$(sed -n 's/^[[:space:]]*abi\.type[[:space:]]*=[[:space:]]*//p' "$AVD_DIR/config.ini" 2>/dev/null | tail -1 | tr -d '\r ')"
if [[ -z "$AVD_ABI" ]]; then
  AVD_ABI="$(sed -n 's/^[[:space:]]*hw\.cpu\.arch[[:space:]]*=[[:space:]]*//p' "$AVD_DIR/config.ini" 2>/dev/null | tail -1 | tr -d '\r ')"
fi
case "$AVD_ABI" in
  arm64-v8a|arm64) AVD_QEMU_ARCH="aarch64" ;;
  armeabi-v7a|armeabi|arm) AVD_QEMU_ARCH="armel" ;;
  x86_64|x86-64) AVD_QEMU_ARCH="x86_64" ;;
  x86) AVD_QEMU_ARCH="i386" ;;
  *) echo "FAIL unknown AVD ABI '$AVD_ABI' for $AVD"; exit 2 ;;
esac
if [[ "$HOST_GUEST" == "aarch64" && "$AVD_QEMU_ARCH" != "aarch64" ]]; then
  echo "FAIL arm64 host cannot run AVD ABI $AVD_ABI"; exit 2
elif [[ "$HOST_GUEST" == "x86_64" && "$AVD_QEMU_ARCH" == "aarch64" ]]; then
  echo "FAIL x86_64 host cannot run AVD ABI $AVD_ABI"; exit 2
fi
# 启动参数固定含 -no-window，emulator 因此选择 -headless 变体（已对该二进制确认）。
QEMU_EXPECTED="$EMU_DIR/qemu/$QEMU_SUBDIR/qemu-system-$AVD_QEMU_ARCH-headless"
QEMU_REAL="$(real_exe "$QEMU_EXPECTED")" || { echo "FAIL qemu path: $QEMU_EXPECTED"; exit 2; }
QEMU_DIR_REAL="$(cd "$EMU_DIR/qemu/$QEMU_SUBDIR" 2>/dev/null && pwd -P)" \
  || { echo "FAIL qemu dir: $EMU_DIR/qemu/$QEMU_SUBDIR"; exit 2; }
if [[ ! -f "$QEMU_REAL" || ! -x "$QEMU_REAL" || "${QEMU_REAL%/*}" != "$QEMU_DIR_REAL" ]]; then
  echo "FAIL expected qemu not executable under $QEMU_DIR_REAL: $QEMU_REAL"; exit 2
fi
listeners_of() {
  local p="$1" out_f err_f
  LISTEN_RC=90; LISTEN_BYTES=0; LISTEN_ERR_BYTES=0; OWNERS=""; LISTEN_ERRTXT=""
  out_f="$(mktemp)" || return 90
  err_f="$(mktemp)" || { rm -f "$out_f"; return 90; }
  lsof -nP -iTCP:"$p" -sTCP:LISTEN -t >"$out_f" 2>"$err_f"
  LISTEN_RC=$?
  LISTEN_BYTES="$(wc -c <"$out_f" | tr -d '[:space:]')" || { rm -f "$out_f" "$err_f"; LISTEN_RC=91; return 91; }
  LISTEN_ERR_BYTES="$(wc -c <"$err_f" | tr -d '[:space:]')" || { rm -f "$out_f" "$err_f"; LISTEN_RC=91; return 91; }
  [[ "$LISTEN_BYTES" =~ ^[0-9]+$ && "$LISTEN_ERR_BYTES" =~ ^[0-9]+$ ]] \
    || { rm -f "$out_f" "$err_f"; LISTEN_RC=91; return 91; }
  OWNERS="$(cat "$out_f")"
  LISTEN_ERRTXT="$(cat "$err_f")"
  rm -f "$out_f" "$err_f"
  return "$LISTEN_RC"
}
require_single_listener() {
  local p="$1" o
  listeners_of "$p"
  if [[ "$LISTEN_RC" -eq 1 && "$LISTEN_BYTES" -eq 0 && "$LISTEN_ERR_BYTES" -eq 0 ]]; then
    echo "FAIL port $p has no listener"
    return 1
  fi
  if [[ "$LISTEN_RC" -ne 0 || "$LISTEN_BYTES" -eq 0 || "$LISTEN_ERR_BYTES" -ne 0 ]]; then
    echo "FAIL port $p listener query error rc=$LISTEN_RC out_bytes=$LISTEN_BYTES err_bytes=$LISTEN_ERR_BYTES out=${OWNERS:-<empty>} err=${LISTEN_ERRTXT:-<empty>}"
    return 1
  fi
  for o in $OWNERS; do
    if [[ "$o" != "$EMU_PID" ]]; then
      echo "FAIL port $p listener=$o != emu_pid=$EMU_PID"
      return 1
    fi
  done
  return 0
}

to() {
  local secs="$1"; shift
  python3 -c 'import subprocess,sys
try:
    r=subprocess.run(sys.argv[2:],timeout=float(sys.argv[1]),capture_output=True,text=True)
    sys.stdout.write(r.stdout)
    sys.exit(r.returncode)
except subprocess.TimeoutExpired:
    sys.exit(124)' "$secs" "$@" 2>/dev/null
}

for p in "$PORT" "$((PORT + 1))"; do
  listeners_of "$p"
  if [[ "$LISTEN_RC" -eq 1 && "$LISTEN_BYTES" -eq 0 && "$LISTEN_ERR_BYTES" -eq 0 ]]; then
    :
  elif [[ "$LISTEN_RC" -eq 0 && "$LISTEN_BYTES" -gt 0 && "$LISTEN_ERR_BYTES" -eq 0 ]]; then
    echo "FAIL port $p already in use"; exit 2
  else
    echo "FAIL port $p listener query error rc=$LISTEN_RC out_bytes=$LISTEN_BYTES err_bytes=$LISTEN_ERR_BYTES out=${OWNERS:-<empty>} err=${LISTEN_ERRTXT:-<empty>}"
    KEEP_LOCK=1; exit 2
  fi
done


"$EMU" -avd "$AVD" -no-window -no-audio -no-boot-anim \
  -gpu swiftshader_indirect -no-snapshot -memory 3072 -cores 4 -port "$PORT" \
  > "$LOG" 2>&1 &
EMU_PID=$!
START_TIME="$(date +%s)"
owned() {
  local cmd lst comm argv0 exe base comm_exe
  cmd="$(ps -p "$EMU_PID" -o args= 2>/dev/null)" || return 1
  comm="$(ps -p "$EMU_PID" -o comm= 2>/dev/null)" || return 1
  lst="$(ps -p "$EMU_PID" -o lstart= 2>/dev/null | sed 's/^ *//')" || return 1
  [[ -n "$cmd" && -n "$comm" && -n "$lst" && -n "$EMU_LSTART" && "$lst" == "$EMU_LSTART" ]] || return 1
  argv0="${cmd%%[[:space:]]*}"
  [[ -n "$argv0" ]] || return 1
  exe="$(real_exe "$argv0")" || return 1
  [[ -n "$exe" && -f "$exe" && -x "$exe" ]] || return 1
  # 只认启动前锁定的规范路径：emulator 启动器本身，或该 AVD 唯一预期的 QEMU realpath。
  [[ "$exe" == "$EMU_REAL" || "$exe" == "$QEMU_REAL" ]] || return 1
  base="${exe##*/}"
  if [[ "$comm" == */* ]]; then
    comm_exe="$(real_exe "$comm")" || return 1
    [[ "$comm_exe" == "$exe" ]] || return 1
  else
    [[ "${comm##*/}" == "$base" ]] || return 1
  fi
  [[ "$cmd" =~ (^| )-avd[[:space:]]+"$AVD"( |$) ]] \
    && [[ "$cmd" =~ (^| )-port[[:space:]]+"$PORT"( |$) ]]
}

cleanup() {
  local rc=$?
  trap - EXIT INT TERM
  if owned; then
    kill -0 "$EMU_PID" 2>/dev/null
    if owned; then kill "$EMU_PID" 2>/dev/null || true; fi
    for _i in $(seq 1 20); do
      kill -0 "$EMU_PID" 2>/dev/null || break
      sleep 1
    done
    if owned; then kill -9 "$EMU_PID" 2>/dev/null || true; fi
  else
    echo "FAIL emu identity lost; refuse signal pid=$EMU_PID"; rc=1
  fi
  EXITED=0
  for _i in $(seq 1 20); do
    if ! kill -0 "$EMU_PID" 2>/dev/null; then EXITED=1; break; fi
    sleep 1
  done
  [[ "$EXITED" -eq 1 ]] || { echo "FAIL emu wait timeout"; rc=1; }
  for p in "$PORT" "$((PORT + 1))"; do
    listeners_of "$p"
    if [[ "$LISTEN_RC" -eq 1 && "$LISTEN_BYTES" -eq 0 && "$LISTEN_ERR_BYTES" -eq 0 ]]; then
      : # 仅双流皆空的 rc=1 视为无监听
    elif [[ "$LISTEN_RC" -eq 0 && "$LISTEN_BYTES" -gt 0 && "$LISTEN_ERR_BYTES" -eq 0 ]]; then
      echo "FAIL port $p still listening after cleanup"; rc=1
    else
      echo "FAIL port $p listener query error rc=$LISTEN_RC out_bytes=$LISTEN_BYTES err_bytes=$LISTEN_ERR_BYTES out=${OWNERS:-<empty>} err=${LISTEN_ERRTXT:-<empty>}"; rc=1
    fi
  done
  if [[ "$rc" -eq 0 ]]; then
    rmdir "$LOCKDIR" 2>/dev/null || true
  else
    echo "FAIL lock retained due cleanup rc=$rc"
  fi
  echo "cleanup emu_pid=$EMU_PID avd=$AVD ports=$PORT/$((PORT+1)) started=$START_TIME rc=$rc"
  exit "$rc"
}
EMU_LSTART=""
trap cleanup EXIT INT TERM
LSTART_RAW="$(ps -p "$EMU_PID" -o lstart= 2>/dev/null)" \
  || { echo "FAIL emu lstart capture pid=$EMU_PID"; exit 1; }
EMU_LSTART="$(printf '%s' "$LSTART_RAW" | sed 's/^ *//')"
if [[ -z "$EMU_LSTART" ]]; then
  echo "FAIL emu lstart empty pid=$EMU_PID"; exit 1
fi
if ! owned; then
  echo "FAIL emu identity at start pid=$EMU_PID"; exit 1
fi
for _i in $(seq 1 60); do
  ok=1
  for p in "$PORT" "$((PORT + 1))"; do
    listeners_of "$p"
    if [[ "$LISTEN_RC" -eq 1 && "$LISTEN_BYTES" -eq 0 && "$LISTEN_ERR_BYTES" -eq 0 ]]; then
      ok=0
    elif [[ "$LISTEN_RC" -eq 0 && "$LISTEN_BYTES" -gt 0 && "$LISTEN_ERR_BYTES" -eq 0 ]]; then
      for o in $OWNERS; do [[ "$o" == "$EMU_PID" ]] || ok=0; done
    else
      echo "FAIL port $p listener query error rc=$LISTEN_RC out_bytes=$LISTEN_BYTES err_bytes=$LISTEN_ERR_BYTES out=${OWNERS:-<empty>} err=${LISTEN_ERRTXT:-<empty>}"; exit 1
    fi
  done
  [[ "$ok" -eq 1 ]] && break
  sleep 1
done
for p in "$PORT" "$((PORT + 1))"; do
  require_single_listener "$p" || exit 1
done




echo "== boot $AVD on $PORT (pid $EMU_PID)"
for _i in $(seq 1 60); do
  [[ -n "$(to 15 $ADB shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" ]] && break
  sleep 5
done
b=""
for _i in $(seq 1 40); do
  b=$(to 15 $ADB shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')
  [ "$b" = "1" ] && break
  sleep 5
done
if [[ "$b" != "1" ]]; then echo "FAIL boot timeout"; exit 1; fi
for p in "$PORT" "$((PORT + 1))"; do
  require_single_listener "$p" || exit 1
done
ROOT_OK=0
for _i in $(seq 1 5); do
  if to 20 $ADB root >/dev/null 2>&1; then ROOT_OK=1; break; fi
  sleep 3
done
[[ "$ROOT_OK" -eq 1 ]] || { echo "FAIL adb root"; exit 1; }
sleep 4
to 10 $ADB shell id 2>/dev/null | grep -q "uid=0" \
  || { echo "FAIL adbd not root"; exit 1; }
s=""
for _i in $(seq 1 40); do
  s=$(to 20 $ADB shell dumpsys mount 2>/dev/null | grep -A3 "VolumeInfo{emulated;0}" \
        | grep -o "state=[A-Z_]*" | head -1)
  [ "$s" = "state=MOUNTED" ] && break
  sleep 5
done
if [[ "$s" != "state=MOUNTED" ]]; then echo "FAIL volume timeout"; exit 1; fi
echo "boot=$b volume=$s"

export SKIP_BUILD=1
if [[ "$AVD" == *16k* || "$AVD" == *16K* ]]; then
  export EXPECT_PAGE_SIZE=16384
else
  export EXPECT_PAGE_SIZE=4096
fi
"$ROOT/scripts/verify_phase12.sh" "emulator-$PORT" 2>&1 | grep -E "PASS|FAIL|SUMMARY|artifacts" | tail -60
rc=${PIPESTATUS[0]}
exit "$rc"
