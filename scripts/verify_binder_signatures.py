#!/usr/bin/env python3
"""Binder 关键回调签名表校验与设备日志对账（docs/14 v2 §2.1）。

严格判定：空日志、缺 ACTUAL/OK、未知键、表外 descriptor、DRIFT/THROW、
未命中 --require 的键，一律非零退出。只有正向证据齐全才返回 0。
"""

import argparse
import re
import sys
from pathlib import Path

TABLE = Path(__file__).resolve().parent.parent / (
    "host/app/src/main/resources/com/elegy/container/proxy/binder-signatures.txt"
)

DESC = re.compile(
    r"^\((?:\[*(?:[ZBCSIJFD]|L[^;]+;))*\)(?:V|\[*(?:[ZBCSIJFD]|L[^;]+;))$"
)


def params_of(desc: str) -> int:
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


def parse(text: str):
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


def check_log(text: str, table, required=()):
    """返回错误列表；空列表表示通过。"""
    errors = []
    lines = text.splitlines()
    if not lines:
        return ["empty logcat"]
    actual, ok, drift, throws = {}, [], [], []
    for line in lines:
        if "BINDER_SIG_ACTUAL " in line:
            tail = line.split("BINDER_SIG_ACTUAL ", 1)[1].strip()
            key, _, rest = tail.partition(" ")
            descs = [d for d in rest.strip().strip("[]").split(", ") if d]
            actual.setdefault(key, set()).update(descs)
        elif "BINDER_SIG_OK " in line:
            tail = line.split("BINDER_SIG_OK ", 1)[1].strip()
            key, _, desc = tail.partition(" ")
            ok.append((key, desc.strip()))
        elif "BINDER_SIGNATURE_DRIFT" in line:
            drift.append(line.strip())
        elif "BINDER_SIG_THROW" in line or "BINDER_SIG_INVOKE_FAIL" in line:
            throws.append(line.strip())

    if not actual:
        errors.append("no BINDER_SIG_ACTUAL (signature path not exercised)")
    for key in actual:
        if key not in table:
            errors.append(f"actual key not in table: {key}")
    if not ok:
        errors.append("no BINDER_SIG_OK (no known signature matched)")
    for key, desc in ok:
        if key not in table:
            errors.append(f"ok key not in table: {key}")
            continue
        if desc not in table[key]:
            errors.append(f"ok descriptor not in table: {key} {desc}")
        if key in actual and desc not in actual[key]:
            errors.append(f"ok descriptor absent from actual: {key} {desc}")
    for d in drift:
        errors.append(f"drift: {d}")
    for t in throws:
        errors.append(f"invoke failure: {t}")
    for key in required:
        if not any(k == key for k, _ in ok):
            errors.append(f"required key not exercised: {key}")
    return errors


def selftest() -> int:
    table = {"a#b": ["(Landroid/os/IBinder;Z)V"]}
    key = "a#b"
    desc = "(Landroid/os/IBinder;Z)V"
    cases = {
        "good": (f"BINDER_SIG_ACTUAL {key} [{desc}]\nBINDER_SIG_OK {key} {desc}\n", True),
        "empty": ("", False),
        "drift only": (f"BINDER_SIGNATURE_DRIFT {key} want=[{desc}] actual=[]\n", False),
        "ok without actual": (f"BINDER_SIG_OK {key} {desc}\n", False),
        "wrong descriptor": (f"BINDER_SIG_ACTUAL {key} [(Z)V]\nBINDER_SIG_OK {key} (Z)V\n", False),
        "unknown key": ("BINDER_SIG_ACTUAL x#y [(Z)V]\nBINDER_SIG_OK x#y (Z)V\n", False),
        "throw only": (f"BINDER_SIG_THROW {key}\n", False),
    }
    failed = 0
    for name, (text, expect_ok) in cases.items():
        errs = check_log(text, table)
        ok = not errs
        if ok != expect_ok:
            print(f"FAIL selftest {name}: ok={ok} errs={errs}", file=sys.stderr)
            failed += 1
    if failed:
        return 1
    print(f"selftest OK ({len(cases)} cases)")
    return 0


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--logcat")
    ap.add_argument("--require", action="append", default=[])
    args = ap.parse_args()

    table, errors = parse(TABLE.read_text(encoding="utf-8"))
    if errors:
        for e in errors:
            print(f"FAIL table: {e}", file=sys.stderr)
        return 1

    if args.selftest:
        return selftest()
    if args.logcat:
        path = Path(args.logcat)
        if not path.is_file():
            print(f"FAIL logcat missing: {path}", file=sys.stderr)
            return 2
        errs = check_log(path.read_text(encoding="utf-8", errors="replace"), table,
                         tuple(args.require))
        if errs:
            for e in errs:
                print(f"FAIL {e}", file=sys.stderr)
            return 1
        print(f"OK signatures verified (required={list(args.require)})")
        return 0

    total = sum(len(v) for v in table.values())
    print(f"OK interfaces={len(table)} signatures={total}")
    for key, descs in sorted(table.items()):
        print(f"  {key}: {descs}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
