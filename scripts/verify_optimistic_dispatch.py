#!/usr/bin/env python3
"""G2.1-e：乐观派发失败必须由客体实际收到 onBindingDied，且 ComponentName 为客体组件。"""

import argparse
import re
import sys
from pathlib import Path

RUN = re.compile(r"SMOKE BEGIN run_id=(\S+)")
DIED = re.compile(r"GUEST_DISPATCH_BINDING_DIED name=(\S+)")
CONN = re.compile(r"GUEST_DISPATCH_CONNECTED_UNEXPECTED")
FAIL = re.compile(r"SERVICE_DISPATCH_FAIL (\S+) callback=(\w+)")
HDR = re.compile(r"^\s*\S+\s+\S+\s+(\d+)\s+\d+\s+[A-Z]\s")
OK = re.compile(r"BINDER_SIG_OK (\S+) pid=(\d+) src=framework (\S+)")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--log", required=True)
    ap.add_argument("--run-id", required=True)
    ap.add_argument("--pkg", default="com.elegy.guestapp")
    a = ap.parse_args()
    p = Path(a.log)
    if not p.is_file():
        print("FAIL log missing", file=sys.stderr)
        return 2
    lines = p.read_text(encoding="utf-8", errors="replace").splitlines()
    errors = []
    ids = [m.group(1) for line in lines for m in [RUN.search(line)] if m]
    if ids != [a.run_id]:
        errors.append(f"run_id {ids} != {a.run_id}")
    died = [m for line in lines for m in [DIED.search(line)] if m]
    if len(died) != 1:
        errors.append(f"onBindingDied count={len(died)}")
    else:
        name = died[0].group(1)
        if not (name.startswith(a.pkg + "/") or name.startswith("ComponentInfo{" + a.pkg + "/")):
            errors.append(f"bindingDied ComponentName is not guest name: {name}")
        hdr = [m for line in lines for m in [HDR.search(line)]
               if m and "GUEST_DISPATCH_BINDING_DIED" in line]
        oks = [m for line in lines for m in [OK.search(line)] if m]
        if not oks:
            errors.append("no framework BINDER_SIG_OK")
        if hdr and oks and int(hdr[0].group(1)) != int(oks[0].group(2)):
            errors.append("bindingDied pid != signature pid")
    if any(CONN.search(line) for line in lines):
        errors.append("remote service still reported connected")
    fails = [m for line in lines for m in [FAIL.search(line)] if m]
    if len(fails) != 1 or fails[0].group(2) != "bindingDied":
        errors.append(f"dispatch fail log {[(m.group(1), m.group(2)) for m in fails]}")
    if errors:
        for e in errors:
            print(f"FAIL {e}", file=sys.stderr)
        return 1
    print("OK  optimistic failure delivered onBindingDied with guest ComponentName")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
