#!/usr/bin/env python3
"""Binder 回调签名对账（严格，按 PID/来源）。

只接受 framework 来源的 ACTUAL/OK：本地自测（SELFTEST_*）不计入设备对账。
缺 ACTUAL/OK、表外 descriptor、跨 PID 拼接、DRIFT/THROW 一律非零退出。
"""

import argparse
import re
import sys
from pathlib import Path

TABLE = Path(__file__).resolve().parent.parent / (
    "host/app/src/main/resources/com/elegy/container/proxy/binder-signatures.txt"
)
DESC = re.compile(r"^\((?:\[*(?:[ZBCSIJFD]|L[^;]+;))*\)(?:V|\[*(?:[ZBCSIJFD]|L[^;]+;))$")
ACTUAL = re.compile(r"BINDER_SIG_ACTUAL (\S+) pid=(\d+) src=framework \[(.*)\]")
OK = re.compile(r"BINDER_SIG_OK (\S+) pid=(\d+) src=framework (\S+)")
HEADER = re.compile(r"^\s*\S+\s+\S+\s+(\d+)\s+\d+\s+[A-Z]\s")
RUN = re.compile(r"SMOKE BEGIN run_id=(\S+)")


def params_of(desc):
    body = desc[1:desc.rindex(")")]
    count = i = 0
    while i < len(body):
        while i < len(body) and body[i] == "[":
            i += 1
        if i >= len(body):
            break
        if body[i] == "L":
            i = body.index(";", i) + 1
        else:
            i += 1
        count += 1
    return count


def parse(text):
    table, errors = {}, []
    for lineno, raw in enumerate(text.splitlines(), 1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split(None, 2)
        if len(parts) < 3:
            errors.append(f"line {lineno}: need key, descriptor, roles")
            continue
        key, desc, roles = parts
        if "#" not in key:
            errors.append(f"line {lineno}: key must be iface#method")
            continue
        if not DESC.match(desc):
            errors.append(f"line {lineno}: bad descriptor {desc}")
            continue
        names = [r for r in roles.split(",") if r]
        if len(names) != params_of(desc):
            errors.append(f"line {lineno}: {len(names)} roles for {params_of(desc)} params")
            continue
        if key in table and desc in table[key]:
            errors.append(f"line {lineno}: duplicate {key} {desc}")
            continue
        table.setdefault(key, []).append(desc)
    return table, errors


def check_log(text, table, required=(), run_id="", expect_pids=()):
    lines = text.splitlines()
    if not lines:
        return ["empty logcat"]
    if not run_id:
        return ["--run-id is required for device reconciliation"]
    ids = [m.group(1) for line in lines for m in [RUN.search(line)] if m]
    if ids != [run_id]:
        return [f"run_id mismatch: seen={ids} expected={run_id}"]

    errors = []
    begin_idx = next((i for i, l in enumerate(lines) if RUN.search(l)), None)
    actual, order, ok, bad = {}, {}, [], []
    ok_idx = {}
    for i, line in enumerate(lines):
        hdr = HEADER.match(line)
        m = ACTUAL.search(line)
        if m:
            if hdr and int(hdr.group(1)) != int(m.group(2)):
                errors.append(f"header pid {hdr.group(1)} != message pid {m.group(2)}")
            key, pid = m.group(1), int(m.group(2))
            descs = [d for d in m.group(3).split(", ") if d]
            actual.setdefault((key, pid), set()).update(descs)
            order[(key, pid)] = i
            continue
        m = OK.search(line)
        if m:
            if hdr and int(hdr.group(1)) != int(m.group(2)):
                errors.append(f"header pid {hdr.group(1)} != message pid {m.group(2)}")
            ok.append((m.group(1), int(m.group(2)), m.group(3)))
            ok_idx[(m.group(1), int(m.group(2)))] = i
            continue
        if "BINDER_SIGNATURE_DRIFT" in line or "BINDER_SIG_THROW" in line \
                or "BINDER_SIG_INVOKE_FAIL" in line:
            bad.append(line.strip())

    errors.extend(f"drift/failure: {b}" for b in bad)
    if not actual:
        errors.append("no framework BINDER_SIG_ACTUAL (dispatch path not exercised)")
    if not ok:
        errors.append("no framework BINDER_SIG_OK")
    for (key, pid), descs in actual.items():
        if key not in table:
            errors.append(f"actual key not in table: {key} pid={pid}")
            continue
        for d in descs:
            if d not in table[key]:
                errors.append(f"actual descriptor not in table: {key} pid={pid} {d}")
    ok_seen = {}
    for key, pid, desc in ok:
        if key not in table:
            errors.append(f"ok key not in table: {key} pid={pid}")
            continue
        if desc not in table[key]:
            errors.append(f"ok descriptor not in table: {key} pid={pid} {desc}")
        if (key, pid) not in actual:
            errors.append(f"ok pid={pid} has no ACTUAL for {key} (cross-pid stitch)")
        elif desc not in actual[(key, pid)]:
            errors.append(f"ok desc not in same pid ACTUAL: {key} pid={pid} {desc}")
        ok_seen[(key, pid)] = max(ok_seen.get((key, pid), -1), 0)
    for (key, pid), idx in order.items():
        if begin_idx is not None and idx < begin_idx:
            errors.append(f"ACTUAL before SMOKE BEGIN: {key} pid={pid}")
        if (key, pid) in ok_idx and ok_idx[(key, pid)] < idx:
            errors.append(f"OK before ACTUAL: {key} pid={pid}")
    for (key, pid) in actual:
        if (key, pid) not in ok_seen:
            errors.append(f"ACTUAL without OK: {key} pid={pid}")
    for (key, pid), _ in ok_seen.items():
        if (key, pid) not in actual:
            errors.append(f"OK without ACTUAL: {key} pid={pid}")
    pids = {pid for (_, pid) in actual} | {pid for (_, pid, _) in ok}
    if expect_pids:
        want = {int(p) for p in expect_pids}
        if pids != want:
            errors.append(f"pid set {sorted(pids)} != expected {sorted(want)}")
    keys = {k for k, _, _ in ok}
    for key in required:
        if key not in keys:
            errors.append(f"required key not exercised by framework: {key}")
    return errors


def selftest():
    table = {"a#b": ["(Landroid/os/IBinder;Z)V"]}
    k, d = "a#b", "(Landroid/os/IBinder;Z)V"
    hdr = "12-08 10:00:00.000  7  7 I Container: "
    good = ("12-08 10:00:00.000  7  7 I Container: SMOKE BEGIN run_id=r1\n"
            f"{hdr}BINDER_SIG_ACTUAL {k} pid=7 src=framework [{d}]\n"
            f"{hdr}BINDER_SIG_OK {k} pid=7 src=framework {d}\n")
    cases = {
        "good": (good, True),
        "empty": ("", False),
        "selftest only": (f"{hdr}BINDER_SIG_SELFTEST_OK {k} pid=7 src=selftest {d}\n", False),
        "cross pid": (f"{hdr}BINDER_SIG_ACTUAL {k} pid=8 src=framework [{d}]\n"
                      f"{hdr}BINDER_SIG_OK {k} pid=7 src=framework {d}\n", False),
        "extra descriptor": (f"{hdr}BINDER_SIG_ACTUAL {k} pid=7 src=framework [{d}, (Z)V]\n"
                             f"{hdr}BINDER_SIG_OK {k} pid=7 src=framework {d}\n", False),
        "unknown key": (f"{hdr}BINDER_SIG_ACTUAL x#y pid=1 src=framework [(Z)V]\n"
                        f"{hdr}BINDER_SIG_OK x#y pid=1 src=framework (Z)V\n", False),
        "drift": (f"{hdr}BINDER_SIGNATURE_DRIFT {k} pid=7\n", False),
        "actual only pid": (f"{hdr}BINDER_SIG_ACTUAL {k} pid=7 src=framework [{d}]\n"
                            f"{hdr}BINDER_SIG_ACTUAL {k} pid=9 src=framework [{d}]\n"
                            f"{hdr}BINDER_SIG_OK {k} pid=7 src=framework {d}\n", False),
        "header pid mismatch": ("12-08 10:00:00.000  8  8 I Container: "
                                f"BINDER_SIG_ACTUAL {k} pid=7 src=framework [{d}]\n", False),
        "run id mismatch": (good.replace("run_id=r1", "run_id=r2"), False),
        "ok before actual": ("12-08 10:00:00.000  7  7 I Container: SMOKE BEGIN run_id=r1\n"
                             f"{hdr}BINDER_SIG_OK {k} pid=7 src=framework {d}\n"
                             f"{hdr}BINDER_SIG_ACTUAL {k} pid=7 src=framework [{d}]\n", False),
        "event before begin": (f"{hdr}BINDER_SIG_ACTUAL {k} pid=7 src=framework [{d}]\n"
                               f"{hdr}BINDER_SIG_OK {k} pid=7 src=framework {d}\n"
                               "12-08 10:00:00.000  7  7 I Container: SMOKE BEGIN run_id=r1\n", False),
    }
    failed = 0
    for name, (text, expect_ok) in cases.items():
        errs = check_log(text, table, run_id="r1")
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
    ap.add_argument("--logcat")
    ap.add_argument("--table")
    ap.add_argument("--require", action="append", default=[])
    ap.add_argument("--run-id", default="")
    ap.add_argument("--expect-pid", action="append", default=[])
    args = ap.parse_args()

    table_path = Path(args.table) if args.table else TABLE
    table, errors = parse(table_path.read_text(encoding="utf-8"))
    if errors:
        for e in errors:
            print(f"FAIL table: {e}", file=sys.stderr)
        return 1
    if args.selftest:
        return selftest()
    if args.logcat:
        p = Path(args.logcat)
        if not p.is_file():
            print(f"FAIL logcat missing: {p}", file=sys.stderr)
            return 2
        errs = check_log(p.read_text(encoding="utf-8", errors="replace"), table,
                         tuple(args.require), args.run_id, tuple(args.expect_pid))
        for e in errs:
            print(f"FAIL {e}", file=sys.stderr)
        return 1 if errs else 0

    total = sum(len(v) for v in table.values())
    print(f"OK interfaces={len(table)} signatures={total}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
