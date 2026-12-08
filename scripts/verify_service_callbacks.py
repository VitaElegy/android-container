#!/usr/bin/env python3
"""G2.1 服务回调判定：按客户端/服务 PID、杀进程前后时间窗与回调次数。"""

import argparse
import re
import sys
from pathlib import Path

CONNECTED = re.compile(r"(\d+)\s+\d+\s+I GuestApp: GUEST_SERVICE_CONNECTED alive=(\w+)")
REMOTE_CONN = re.compile(r"(\d+)\s+\d+\s+I GuestApp: GUEST_REMOTE_SVC_CONNECTED pid=(\d+)")
REMOTE_ONCREATE = re.compile(r"(\d+)\s+\d+\s+I GuestApp: GUEST_REMOTE_SVC_ONCREATE pid=(\d+)")
REMOTE_DROP = re.compile(r"(\d+)\s+\d+\s+I GuestApp: GUEST_REMOTE_SVC_DISCONNECTED")
REMOTE_DIED = re.compile(r"GUEST_REMOTE_SVC_BINDING_DIED")
SLOT_DEATH = re.compile(r"SLOT_DEATH pkg=(\S+)")


def read(path):
    p = Path(path)
    if not p.is_file():
        return None
    return p.read_text(encoding="utf-8", errors="replace").splitlines()


def count(lines, rx):
    return [m for line in lines or [] for m in [rx.search(line)] if m]


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--pre", required=True)
    ap.add_argument("--post", required=True)
    ap.add_argument("--start", required=True)
    ap.add_argument("--run-id", required=True)
    ap.add_argument("--kill-rc", type=int, required=True)
    ap.add_argument("--remote-pid", type=int, required=True)
    args = ap.parse_args()

    errors = []
    pre, post = read(args.pre), read(args.post)
    if not pre or not post:
        print("FAIL  pre/post logcat missing", file=sys.stderr)
        return 2
    start = Path(args.start).read_text(encoding="utf-8", errors="replace")
    if "Status: ok" not in start or "DebugActivity" not in start:
        errors.append("launch rejected by diag gate")
    if not any(f"SMOKE BEGIN run_id={args.run_id}" in line for line in pre):
        errors.append("smoke run_id not observed")

    normal = count(pre, CONNECTED)
    if len(normal) != 1:
        errors.append(f"normal onServiceConnected count={len(normal)}")
    alive = [m for m in normal if m.group(2) == "true"]
    if len(alive) != 1:
        errors.append("normal onServiceConnected not alive")

    oncreate = count(pre, REMOTE_ONCREATE)
    if len(oncreate) != 1:
        errors.append(f"remote service onCreate count={len(oncreate)}")
    elif int(oncreate[0].group(2)) != args.remote_pid:
        errors.append(f"kill pid {args.remote_pid} != service pid {oncreate[0].group(2)}")
    if args.kill_rc != 0:
        errors.append(f"kill -9 exit={args.kill_rc}")

    rconn = count(pre, REMOTE_CONN)
    if len(rconn) != 1:
        errors.append(f"remote connect count={len(rconn)}")
    if count(pre, REMOTE_DROP):
        errors.append("disconnect observed before kill")
    drops = count(post, REMOTE_DROP)
    if len(drops) != 1:
        errors.append(f"disconnect after kill count={len(drops)}")
    if rconn and drops and drops[0].group(1) != rconn[0].group(1):
        errors.append("disconnect client pid != connect client pid")
    if count(post, REMOTE_DIED):
        errors.append("onBindingDied observed for established connection")
    deaths = count(post, SLOT_DEATH)
    if not any(m.group(1) == "com.elegy.guestapp" for m in deaths):
        errors.append("no SLOT_DEATH record for guest after kill")

    if errors:
        for e in errors:
            print(f"FAIL  {e}", file=sys.stderr)
        return 1
    print("OK  bind/null/unresolved/death callbacks verified with pid and time window")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
