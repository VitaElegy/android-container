#!/usr/bin/env bash
# 离线回放：给定归档，要求 RELOAD 的新 PID 必须不同于死亡 PID 且新 PID 有 GUEST_LOAD。
set -uo pipefail
D="${1:?usage: selftest_recycle.sh <artifact-dir>}"
[[ -d "$D" ]] || { echo "FAIL missing dir $D"; exit 2; }
DPID="$(grep -oE "SLOT_DEATH .*pid=[0-9]+" "$D/logcat_death.txt" 2>/dev/null | grep -oE "[0-9]+$" | head -1)"
if [[ -z "$DPID" ]]; then
  DPID="$(grep -oE "GUEST_LOAD start .*pid=[0-9]+ proc=com.elegy.container:p0" "$D/logcat_death.txt" 2>/dev/null | grep -oE "pid=[0-9]+" | grep -oE "[0-9]+" | head -1)"
fi
RPID="$(grep -oE "RELOAD load_guest=ok=true .*pid=[0-9]+" "$D/logcat_reuse.txt" 2>/dev/null | grep -oE "pid=[0-9]+" | grep -oE "[0-9]+" | head -1)"
if [[ -z "$DPID" || -z "$RPID" ]]; then
  echo "FAIL selftest: missing death/reload pid ($D)"; exit 1
fi
if [[ "$DPID" == "$RPID" ]]; then
  echo "FAIL selftest: reused dead pid $DPID ($D)"; exit 1
fi
if ! grep -q "GUEST_LOAD start .*pid=$RPID" "$D/logcat_reuse.txt" 2>/dev/null; then
  echo "FAIL selftest: new pid $RPID lacks GUEST_LOAD"; exit 1
fi
echo "PASS selftest: old $DPID -> new $RPID"
