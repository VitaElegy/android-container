#!/usr/bin/env python3
"""service 回调门禁判定（G2.1-a/b/c）。

严格模式：场景未命中、日志为空、启动被拒、回调次数不符、出现非预期回调
一律非零退出；只有全部断言成立才返回 0。
"""

import argparse
import re
import sys
from pathlib import Path


class Checker:
    def __init__(self, lines):
        self.lines = lines
        self.failed = []

    def count(self, needle):
        return sum(1 for line in self.lines if needle in line)

    def require(self, name, needle, expected=None, at_least=None):
        n = self.count(needle)
        ok = True
        if expected is not None:
            ok = n == expected
            want = f"=={expected}"
        else:
            ok = n >= (at_least or 1)
            want = f">={at_least or 1}"
        print(f"{'PASS' if ok else 'FAIL'}  {name} ({n} {want})")
        if not ok:
            self.failed.append(name)
        return n

    def forbid(self, name, needle):
        n = self.count(needle)
        ok = n == 0
        print(f"{'PASS' if ok else 'FAIL'}  {name} ({n} hits)")
        if not ok:
            self.failed.append(name)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--logcat", required=True)
    ap.add_argument("--start", required=True, help="am start -W 输出")
    ap.add_argument("--run-id", required=True)
    ap.add_argument("--remote-pid", type=int, default=0)
    args = ap.parse_args()

    log = Path(args.logcat)
    if not log.is_file():
        print(f"FAIL  logcat missing: {log}", file=sys.stderr)
        return 2
    text = log.read_text(encoding="utf-8", errors="replace")
    lines = text.splitlines()
    if not lines:
        print("FAIL  logcat empty", file=sys.stderr)
        return 2

    start = Path(args.start).read_text(encoding="utf-8", errors="replace")
    ok_start = "Status: ok" in start and "DebugActivity" in start
    print(f"{'PASS' if ok_start else 'FAIL'}  launch accepted by diag gate")
    failed = [] if ok_start else ["launch"]

    c = Checker(lines)
    c.require("smoke run_id matched", f"SMOKE BEGIN run_id={args.run_id}", expected=1)
    c.require("guest activity entered", "GUEST_ACTIVITY_ONCREATE pkg=com.elegy.guestapp", at_least=1)
    c.require("G2.1-a normal onServiceConnected",
              "GUEST_SERVICE_CONNECTED alive=true", expected=1)
    c.require("G2.1-b bind accepted (AUTO_CREATE)",
              "GUEST_NULLBIND_BIND ret=true", expected=1)
    c.require("G2.1-b real null binding -> onNullBinding", "GUEST_NULLBIND_HIT", expected=1)
    c.forbid("G2.1-b null service must not connect", "GUEST_NULLBIND_CONNECTED_UNEXPECTED")
    c.require("G2.1-c unresolved component bind fails",
              "GUEST_SVC_UNRESOLVED_BIND ret=false", expected=1)
    c.forbid("G2.1-c unresolved must not callback", "GUEST_SVC_UNRESOLVED_CALLBACK")
    c.require("G2.1-d remote service connected", "GUEST_REMOTE_SVC_CONNECTED pid=", at_least=1)

    drop = [i for i, line in enumerate(lines) if "GUEST_REMOTE_SVC_DISCONNECTED" in line]
    conn = [i for i, line in enumerate(lines) if "GUEST_REMOTE_SVC_CONNECTED pid=" in line]
    order_ok = bool(drop) and bool(conn) and min(conn) < min(drop)
    print(f"{'PASS' if order_ok else 'FAIL'}  G2.1-d death -> onServiceDisconnected after connect")
    if not order_ok:
        failed.append("disconnect order")
    c.forbid("G2.1-d must not report onBindingDied", "GUEST_REMOTE_SVC_BINDING_DIED")
    c.forbid("no diag launch reject", "LOC_DEBUG_LAUNCH_REJECT")
    c.forbid("no diag gate failure", "DIAG_GATE_FAIL")
    c.forbid("no smoke staging reject", "SMOKE_REJECT_STAGING")
    c.forbid("no guest crash", "FATAL EXCEPTION")

    if args.remote_pid:
        m = re.search(r"GUEST_REMOTE_SVC_ONCREATE pid=(\d+)", text)
        if not m or int(m.group(1)) != args.remote_pid:
            print(f"FAIL  remote pid mismatch: log={m.group(1) if m else None} killed={args.remote_pid}")
            failed.append("remote pid")
        else:
            print(f"PASS  killed remote pid={args.remote_pid}")

    failed.extend(c.failed)
    return 0 if not failed else 1


if __name__ == "__main__":
    raise SystemExit(main())
