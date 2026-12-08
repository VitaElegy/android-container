#!/usr/bin/env python3
"""G2.2-g：同进程并发 WebView 初始化 + 二次后缀设置负对照（含离线反例）。"""

import argparse
import re
import sys
from pathlib import Path

RUN = re.compile(r"SMOKE BEGIN run_id=(\S+)")
LOAD = re.compile(r"GUEST_LOAD start pkg=(\S+)")
INIT = re.compile(r"^\s*\S+\s+\S+\s+(\d+)\s+\d+\s+[A-Z]\s+GuestApp: "
                  r"GUEST_WEBVIEW_MAIN_INIT pid=(\d+)")
SUF = re.compile(r"^\s*\S+\s+\S+\s+(\d+)\s+\d+\s+[A-Z]\s.*webview suffix=(slot\w+)")
CONC = re.compile(r"GUEST_WEBVIEW_MAIN_CONCURRENCY done=(\d+) fail=(\d+)")
LOCK = re.compile(r"GUEST_WEBVIEW_MAIN_SUFFIX_LOCK ok=(true|false)")


def check(text, run_id, threads):
    lines = (text or "").splitlines()
    errors = []
    ids = [m.group(1) for line in lines for m in [RUN.search(line)] if m]
    if ids != [run_id]:
        errors.append(f"run_id {ids} != {run_id}")
    if not any(LOAD.search(l) for l in lines):
        errors.append("load receipt missing")
    conc = [m for l in lines for m in [CONC.search(l)] if m]
    if len(conc) != 1:
        errors.append(f"concurrency line count={len(conc)}")
    elif (int(conc[0].group(1)), int(conc[0].group(2))) != (threads, 0):
        errors.append(f"concurrency done/fail={conc[0].group(1)}/{conc[0].group(2)}")
    lock = [m for l in lines for m in [LOCK.search(l)] if m]
    if len(lock) != 1 or lock[0].group(1) != "true":
        errors.append(f"suffix lock negative control {[m.group(1) for m in lock]}")
    init = [m for l in lines for m in [INIT.search(l)] if m]
    pids = {}
    for line in lines:
        m = SUF.search(line)
        if m:
            pids.setdefault(int(m.group(1)), []).append(m.group(2))
    for pid, list_ in pids.items():
        if len(list_) != 1:
            errors.append(f"pid {pid} suffix count={len(list_)}")
    if len(init) != 1:
        errors.append(f"main init count={len(init)}")
    elif int(init[0].group(1)) not in pids:
        errors.append(f"main init pid {init[0].group(1)} has no suffix log")
    elif int(init[0].group(1)) != int(init[0].group(2)):
        errors.append("main init header pid != message pid")
    if "FATAL EXCEPTION" in text:
        errors.append("FATAL EXCEPTION")
    return errors


def selftest():
    good = "\n".join([
        "12-08 10:00:00.000  100  100 I Container: SMOKE BEGIN run_id=r1",
        "12-08 10:00:00.010  100  100 I Container: GUEST_LOAD start pkg=com.elegy.guestapp",
        "12-08 10:00:00.020  100  100 I Container: GUEST_LOAD webview suffix=slotA",
        "12-08 10:00:00.025  100  100 I GuestApp: GUEST_WEBVIEW_MAIN_INIT pid=100",
        "12-08 10:00:00.030  100  100 I GuestApp: GUEST_WEBVIEW_MAIN_CONCURRENCY done=8 fail=0",
        "12-08 10:00:00.040  100  100 I GuestApp: GUEST_WEBVIEW_MAIN_SUFFIX_LOCK ok=true",
    ])
    cases = {"good": (good, True)}
    for name, text in {
        "no run id": good.replace("run_id=r1", "run_id=x"),
        "no concurrency": "\n".join(l for l in good.splitlines() if "CONCURRENCY" not in l),
        "fail>0": good.replace("fail=0", "fail=1"),
        "lock false": good.replace("ok=true", "ok=false"),
        "dup suffix": good + "\n12-08 10:00:00.050  100  100 I Container: GUEST_LOAD webview suffix=slotB",
        "fatal": good + "\nFATAL EXCEPTION: main",
    }.items():
        cases[name] = (text, False)
    failed = 0
    for name, (text, expect_ok) in cases.items():
        errs = check(text, "r1", 8)
        if (not errs) != expect_ok:
            print(f"FAIL selftest {name}: {errs}", file=sys.stderr)
            failed += 1
    if failed:
        return 1
    print(f"selftest OK ({len(cases)} cases)")
    return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--log")
    ap.add_argument("--run-id", default="")
    ap.add_argument("--threads", type=int, default=8)
    a = ap.parse_args()
    if a.selftest:
        return selftest()
    p = Path(a.log)
    if not p.is_file():
        print("FAIL log missing", file=sys.stderr)
        return 2
    errs = check(p.read_text(encoding="utf-8", errors="replace"), a.run_id, a.threads)
    for e in errs:
        print(f"FAIL {e}", file=sys.stderr)
    if errs:
        return 1
    print("OK  concurrent init and suffix-lock negative control")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
