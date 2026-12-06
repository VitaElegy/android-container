#!/usr/bin/env bash
# 共享 logcat 归档 helper：5 个验收脚本统一走「私有临时原始流 -> 崩溃扫描 ->
# 全标签脱敏 -> 发布前逐字节复扫 -> 零泄露才原子发布」的 fail-closed 路径。
#
# 依赖调用方已设置 ROOT 与 ADB（可含 "-s <serial>"）。source 后使用：
#   logcat_capture <dest> [logcat 参数...]     # 采集并发布；崩溃返回 3
#   logcat_capture_to <dest> <cmd...>          # 采集任意命令输出并发布
#   logcat_publish <raw> <dest>                # 发布既有原始流
#   logcat_scan <dest>                         # 归档后复扫（2=泄露）
#   logcat_raw_open / logcat_raw_close         # 私有临时原始流（700 目录）
#
# 任何发布路径（含 4 个 cleanup_{clear,get}_*.txt）都不得把原始流直接写进
# 归档目录：必须先落 LOGCAT_RAW_FILE，再由 redact_logcat.py 复扫后发布。
#
# 退出码：0 干净；2 检出泄露（未发布，归档路径已清除）；3 原始流检出崩溃
# （脱敏副本仍已发布）；4 工具/IO/嵌套调用失败；其它为被采集命令的原始返回码。
set -uo pipefail

LOG_REDACT_TOOL="${LOG_REDACT_TOOL:-$ROOT/scripts/redact_logcat.py}"
LOGCAT_RAW_DIR=""
LOGCAT_RAW_FILE=""

logcat_raw_open() {
  # 同一时刻只允许一个私有原始流，防止采集器与清理捕获互相覆盖。
  [[ -z "${LOGCAT_RAW_DIR:-}" ]] || return 4
  LOGCAT_RAW_DIR="$(mktemp -d "${TMPDIR:-/tmp}/loc-logcat-raw.XXXXXX")" \
    || { LOGCAT_RAW_DIR=""; return 4; }
  chmod 700 "$LOGCAT_RAW_DIR" || { logcat_raw_close; return 4; }
  LOGCAT_RAW_FILE="$LOGCAT_RAW_DIR/raw.txt"
  return 0
}

logcat_raw_close() {
  if [[ -n "${LOGCAT_RAW_DIR:-}" ]]; then
    rm -rf -- "$LOGCAT_RAW_DIR"
  fi
  LOGCAT_RAW_DIR=""
  LOGCAT_RAW_FILE=""
}

logcat_publish() {
  local raw="$1" dest="$2" rc=0
  python3 -B "$LOG_REDACT_TOOL" --raw "$raw" --out "$dest" || rc=$?
  if (( rc == 2 )); then
    # 复扫失败即 fail-closed：归档路径绝不允许残留旧文件。
    rm -f -- "$dest" 2>/dev/null || true
  fi
  return "$rc"
}

logcat_scan() {
  local dest="$1"
  python3 -B "$LOG_REDACT_TOOL" --scan "$dest"
}

# 采集 logcat 到私有临时文件，崩溃扫描/脱敏/发布前复扫后原子发布到 dest。
logcat_capture() {
  local dest="$1" rc=0 prc=0
  shift
  logcat_raw_open || return 4
  if [[ "${LOGCAT_ADB_CMD+set}" == "set" ]]; then
    "${LOGCAT_ADB_CMD[@]}" logcat "$@" > "$LOGCAT_RAW_FILE" 2>&1 || rc=$?
  else
    $ADB logcat "$@" > "$LOGCAT_RAW_FILE" 2>&1 || rc=$?
  fi
  if (( rc != 0 )); then
    logcat_raw_close
    return "$rc"
  fi
  logcat_publish "$LOGCAT_RAW_FILE" "$dest" || prc=$?
  logcat_raw_close
  return "$prc"
}

# 采集任意命令的原始输出到同一个私有临时文件并走同一发布通道。
logcat_capture_to() {
  local dest="$1" rc=0 prc=0
  shift
  logcat_raw_open || return 4
  "$@" > "$LOGCAT_RAW_FILE" 2>&1 || rc=$?
  if (( rc == 0 )); then
    logcat_publish "$LOGCAT_RAW_FILE" "$dest" || prc=$?
  fi
  logcat_raw_close
  (( rc != 0 )) && return "$rc"
  return "$prc"
}
