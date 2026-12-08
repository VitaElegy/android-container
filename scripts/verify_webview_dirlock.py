#!/usr/bin/env python3
"""G2.2-g 双进程目录锁判定（含离线反例）。"""

import argparse
import re
import sys
from pathlib import Path

INIT = re.compile(r"WV_INIT case=(diff|same)-([AB]) suffix=(\S+) pid=(\d+) ok=(true|false)"
                  r"(?: err=(.*))?")


def parse(text):
    out = []
    for line in (text or "").splitlines():
        m = INIT.search(line)
        if m:
            out.append({"mode": m.group(1), "arm": m.group(2), "suffix": m.group(3),
                        "pid": int(m.group(4)), "ok": m.group(5) == "true",
                        "err": m.group(6) or ""})
    return out


def check(diff, same):
    errors = []
    d, s = parse(diff), parse(same)
    if len(d) != 2 or {x["arm"] for x in d} != {"A", "B"}:
        errors.append(f"diff init count={len(d)}")
    if len(s) != 2 or {x["arm"] for x in s} != {"A", "B"}:
        errors.append(f"same init count={len(s)}")
    if len({x["pid"] for x in d}) != 2:
        errors.append("diff pids not unique")
    if len({x["pid"] for x in s}) != 2:
        errors.append("same pids not unique")
    if {x["suffix"] for x in d} != {"probe-a", "probe-b"}:
        errors.append(f"diff suffixes {[x['suffix'] for x in d]}")
    if {x["suffix"] for x in s} != {"probe-same"}:
        errors.append(f"same suffixes {[x['suffix'] for x in s]}")
    if not all(x["ok"] for x in d):
        errors.append("diff not both ok")
    oks = [x for x in s if x["ok"]]
    bads = [x for x in s if not x["ok"]]
    if len(oks) != 1 or len(bads) != 1:
        errors.append(f"same ok={len(oks)} fail={len(bads)}")
    else:
        owner = oks[0]
        bad = bads[0]
        if "more than one process" not in bad["err"]:
            errors.append(f"same reject reason: {bad['err']}")
        m = re.search(r"lock owner .*pid (\d+)", bad["err"])
        if not m:
            errors.append("same reject lacks lock owner pid")
        elif int(m.group(1)) != owner["pid"]:
            errors.append(f"lock owner {m.group(1)} != ok pid {owner['pid']}")
    return errors


def selftest():
    d = ("WV_INIT case=diff-A suffix=probe-a pid=10 ok=true\n"
         "WV_INIT case=diff-B suffix=probe-b pid=11 ok=true\n")
    s = ("WV_INIT case=same-A suffix=probe-same pid=20 ok=true\n"
         "WV_INIT case=same-B suffix=probe-same pid=21 ok=false err=RuntimeException:"
         "Using WebView from more than one process at once with the same data directory "
         "is not supported. lock owner com.elegy.extsender:wvA (pid 20) is alive\n")
    cases = {"good": (d, s, True)}
    cases["missing fail line"] = (d, s.splitlines()[0] + "\n", False)
    cases["same pid"] = (d.replace("pid=11", "pid=10"), s, False)
    cases["no owner"] = (d, s.replace("lock owner com.elegy.extsender:wvA (pid 20)", "x"), False)
    cases["owner mismatch"] = (d, s.replace("(pid 20)", "(pid 99)"), False)
    cases["both ok"] = (d, s.replace("ok=false", "ok=true"), False)
    failed = 0
    for name, (dd, ss, want) in cases.items():
        ok = not check(dd, ss)
        if ok != want:
            print(f"FAIL selftest {name}", file=sys.stderr)
            failed += 1
    if failed:
        return 1
    print(f"selftest OK ({len(cases)} cases)")
    return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--diff")
    ap.add_argument("--same")
    a = ap.parse_args()
    if a.selftest:
        return selftest()
    read = lambda p: Path(p).read_text(encoding="utf-8", errors="replace")
    errs = check(read(a.diff), read(a.same))
    for e in errs:
        print(f"FAIL {e}", file=sys.stderr)
    if errs:
        return 1
    print("OK  dir lock: two pids, exact suffixes, owner rejection")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
