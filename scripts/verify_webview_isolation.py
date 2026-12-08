#!/usr/bin/env python3
"""G2.2 WebView 判定：同安装双客体隔离 / 同身份冷重启保留 / 双进程独立后缀。"""

import argparse
import re
import sys
from pathlib import Path

SUFFIX = re.compile(r"^\S+\s+\S+\s+(\d+)\s+\d+\s+I Container: .*webview suffix=(slot\w+)")
RUN = re.compile(r"SMOKE BEGIN run_id=(\S+)")
COOKIE = re.compile(r"(\d+)\s+\d+\s+I GuestApp: (GUEST_WEBVIEW_MAIN|GUEST_WEBVIEW_REMOTE) "
                    r"cookie_before=(\S*) cookie_after=(\S*)")


def lines_of(path):
    p = Path(path)
    if not p.is_file():
        return None
    return p.read_text(encoding="utf-8", errors="replace").splitlines()


def parse(lines):
    cookies, suffixes = [], {}
    for line in lines or []:
        m = SUFFIX.match(line)
        if m:
            suffixes.setdefault(int(m.group(1)), []).append(m.group(2))
            continue
        c = COOKIE.search(line)
        if c:
            cookies.append({"pid": int(c.group(1)), "tag": c.group(2),
                            "before": c.group(3), "after": c.group(4)})
    return cookies, suffixes


def pkg_of(entry):
    after = entry["after"]
    return after[4:] if after.startswith("who=") else None


def main() -> int:
    ap = argparse.ArgumentParser()
    for name in ("run1", "run2", "dirs"):
        ap.add_argument(f"--{name}", required=True)
    ap.add_argument("--run-id-1", default="")
    ap.add_argument("--pkg1", default="com.elegy.guestapp")
    ap.add_argument("--pkg2", default="com.elegy.guestapp2")
    args = ap.parse_args()

    errors = []
    r1, r2 = lines_of(args.run1), lines_of(args.run2)
    dirs = "\n".join(lines_of(args.dirs) or [])
    pkgs = (args.pkg1, args.pkg2)

    parsed = {}
    for name, lines in (("run1", r1), ("run2", r2)):
        if not lines:
            errors.append(f"{name}: log missing or empty")
            continue
        parsed[name] = parse(lines)

    def main_entries(run, pkg):
        return [c for c in parsed.get(run, ([], {}))[0]
                if c["tag"] == "GUEST_WEBVIEW_MAIN" and pkg_of(c) == pkg]

    def remote_entries(run, pkg):
        return [c for c in parsed.get(run, ([], {}))[0]
                if c["tag"] == "GUEST_WEBVIEW_REMOTE" and pkg_of(c) == pkg]

    suffix_all = {}
    for run in ("run1", "run2"):
        if run not in parsed:
            continue
        cookies, suffixes = parsed[run]
        for pkg in pkgs:
            mains = main_entries(run, pkg)
            if len(mains) != 1:
                errors.append(f"{run}: {pkg} main probe count={len(mains)}")
                continue
            m = mains[0]
            if run == "run1" and m["before"] not in ("null", ""):
                errors.append(f"run1: {pkg} not fresh: before={m['before']}")
            if run == "run2" and m["before"] != f"who={pkg}":
                errors.append(f"run2: {pkg} cookie lost: before={m['before']}")
            msfx_list = suffixes.get(m["pid"], [])
            if len(msfx_list) != 1:
                errors.append(f"{run}: {pkg} main pid {m['pid']} suffix count={len(msfx_list)}")
                continue
            msfx = msfx_list[0]
            if not msfx:
                errors.append(f"{run}: {pkg} main pid {m['pid']} has no suffix log")
                continue
            suffix_all[(run, pkg, "main")] = msfx
            remotes = remote_entries(run, pkg)
            if len(remotes) != 1:
                errors.append(f"{run}: {pkg} :web probe count={len(remotes)}")
                continue
            rsfx_list = suffixes.get(remotes[0]["pid"], [])
            if len(rsfx_list) != 1:
                errors.append(f"{run}: {pkg} :web pid {remotes[0]['pid']} suffix count={len(rsfx_list)}")
                continue
            rsfx = rsfx_list[0]
            if not rsfx:
                errors.append(f"{run}: {pkg} :web pid {remotes[0]['pid']} has no suffix log")
                continue
            suffix_all[(run, pkg, "web")] = rsfx
            if msfx == rsfx:
                errors.append(f"{run}: {pkg} main and :web share suffix {msfx}")
            if remotes[0]["pid"] == m["pid"]:
                errors.append(f"{run}: {pkg} :web reuses main pid")
            for sfx in (msfx, rsfx):
                if f"app_webview_{sfx}" not in dirs:
                    errors.append(f"{run}: profile dir missing for {pkg} {sfx}")

    if ("run2", args.pkg1, "main") in suffix_all and ("run2", args.pkg2, "main") in suffix_all:
        if suffix_all[("run2", args.pkg1, "main")] == suffix_all[("run2", args.pkg2, "main")]:
            errors.append("two guests share the same main suffix")

    for name, lines in (("run1", r1), ("run2", r2)):
        for line in lines or []:
            if "GUEST_WEBVIEW_" in line and "_FAIL" in line:
                errors.append(f"{name}: probe failure: {line.strip()}")

    if args.run_id_1 and r1:
        found = [m.group(1) for line in r1 for m in [RUN.search(line)] if m]
        if args.run_id_1 not in found:
            errors.append(f"run1: run_id {args.run_id_1} not observed")
    if r1 and r2:
        p1 = [m["pid"] for m in main_entries("run1", args.pkg1)]
        p2 = [m["pid"] for m in main_entries("run2", args.pkg1)]
        if p1 and p2 and p1[0] == p2[0]:
            errors.append("guestapp pid did not change across restart")

    if errors:
        for e in errors:
            print(f"FAIL  {e}", file=sys.stderr)
        return 1
    print("OK  WebView: fresh, retention, per-process suffix, cross-guest isolation")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
