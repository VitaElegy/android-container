#!/usr/bin/env python3
"""不同槽双客体 WebView 判定（含离线反例自测）。"""

import argparse
import re
import sys
from pathlib import Path

RUN = re.compile(r"SMOKE BEGIN run_id=(\S+)")
LOAD = re.compile(r"GUEST_LOAD start pkg=(\S+)")
END = re.compile(r"GUEST_LOAD end ok=(\w+)")
SUF = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s.*webview suffix=(slot\w+)")
INIT = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s+GuestApp: "
                  r"(GUEST_WEBVIEW_(?:MAIN|REMOTE))_INIT pid=(\d+)")
PROBE = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s+GuestApp: "
                   r"(GUEST_WEBVIEW_(?:MAIN|REMOTE)) cookie_before=(\S*) cookie_after=(\S*)")


def parse(text):
    r = {"run": None, "loads": [], "ends": [], "suffix": {}, "init": {}, "probe": [],
         "init_bad": []}
    for line in (text or "").splitlines():
        m = RUN.search(line)
        if m:
            r["run"] = m.group(1)
            continue
        m = LOAD.search(line)
        if m:
            r["loads"].append(m.group(1))
            continue
        m = END.search(line)
        if m:
            r["ends"].append(m.group(1))
            continue
        m = SUF.search(line)
        if m:
            r["suffix"].setdefault(int(m.group(2)), []).append((m.group(1), m.group(3)))
            continue
        m = INIT.search(line)
        if m:
            if int(m.group(4)) != int(m.group(2)):
                r["init_bad"].append(f"{m.group(3)} pid header {m.group(2)} != message {m.group(4)}")
            r["init"].setdefault(int(m.group(2)), []).append(m.group(1))
            continue
        m = PROBE.search(line)
        if m:
            r["probe"].append({"pid": int(m.group(2)), "tag": m.group(3),
                               "ts": m.group(1), "before": m.group(4), "after": m.group(5)})
    return r


def check(run1, run2, dirs, pkg1, pkg2, run_id1, crash=""):
    errors = []
    if crash is not None:
        if "FATAL EXCEPTION" in crash:
            errors.append("FATAL EXCEPTION in crash buffer")
    r1, r2 = parse(run1), parse(run2)
    errors.extend(f"run1: {b}" for b in r1["init_bad"])
    if r1["run"] != run_id1:
        errors.append(f"run1 id {r1['run']} != {run_id1}")
    if "false" in r1["ends"]:
        errors.append("run1 has failed GUEST_LOAD end")
    if pkg1 not in r1["loads"]:
        errors.append("run1 missing load receipt for guest1")
    if pkg2 not in r1["loads"]:
        errors.append("run1 missing load receipt for guest2")
    expect2 = run_id1[:-2] + "r2" if run_id1.endswith("r1") else run_id1 + "-r2"
    if r2["run"] != expect2:
        errors.append(f"run2 id {r2['run']} != {expect2}")
    if pkg1 not in r2["loads"]:
        errors.append("run2 missing load receipt for guest1")

    def main(run, pkg):
        return [p for p in run["probe"] if p["tag"] == "GUEST_WEBVIEW_MAIN"
                and p["after"] == f"who={pkg}"]

    def web(run, pkg):
        return [p for p in run["probe"] if p["tag"] == "GUEST_WEBVIEW_REMOTE"
                and p["after"] == f"who={pkg}"]

    sfx = {}
    for pkg, label in ((pkg1, "A"), (pkg2, "B")):
        m, w = main(r1, pkg), web(r1, pkg)
        if len(m) != 1 or len(w) != 1:
            errors.append(f"run1 {label}: probe count main={len(m)} web={len(w)}")
            continue
        if m[0]["before"] not in ("null", ""):
            errors.append(f"run1 {label}: not fresh {m[0]['before']}")
        for tag, e in (("main", m[0]), ("web", w[0])):
            s = r1["suffix"].get(e["pid"], [])
            i = r1["init"].get(e["pid"], [])
            if len(s) != 1:
                errors.append(f"run1 {label} {tag}: suffix count={len(s)}")
                continue
            if len(i) != 1:
                errors.append(f"run1 {label} {tag}: init count={len(i)}")
                continue
            if not (i[0] < e["ts"]):
                errors.append(f"run1 {label} {tag}: init after cookie")
            if not (s[0][0] < i[0]):
                errors.append(f"run1 {label} {tag}: suffix not before init")
            if tag == "main":
                sfx[label] = s[0][1]
                if f"app_webview_{s[0][1]}" not in dirs:
                    errors.append(f"run1 {label}: dir missing {s[0][1]}")
    if len(sfx) == 2 and sfx["A"] == sfx["B"]:
        errors.append("run1 guests share suffix")

    m2 = main(r2, pkg1)
    if len(m2) != 1:
        errors.append(f"run2 A probe count={len(m2)}")
    elif m2[0]["before"] != f"who={pkg1}":
        errors.append(f"run2 A cookie lost: {m2[0]['before']}")
    if m2 and "A" in sfx and r1["suffix"].get(m2[0]["pid"], []) == [sfx["A"]]:
        pass
    return errors


def selftest():
    h = "12-08 10:00:00.000  100  100 I "
    run1 = "\n".join([
        h + "Container: SMOKE BEGIN run_id=r1",
        h + "Container: GUEST_LOAD start pkg=com.elegy.guestapp",
        h + "Container: GUEST_LOAD end ok=true",
        h + "Container: GUEST_LOAD start pkg=com.elegy.guestapp2",
        "12-08 10:00:00.100  100  100 I Container: GUEST_LOAD webview suffix=slotA",
        "12-08 10:00:00.150  300  300 I Container: GUEST_LOAD webview suffix=slotA2",
        "12-08 10:00:00.200  100  100 I GuestApp: GUEST_WEBVIEW_MAIN_INIT pid=100",
        "12-08 10:00:00.300  100  100 I GuestApp: GUEST_WEBVIEW_MAIN cookie_before=null cookie_after=who=com.elegy.guestapp",
        "12-08 10:00:00.400  300  300 I GuestApp: GUEST_WEBVIEW_REMOTE_INIT pid=300",
        "12-08 10:00:00.500  300  300 I GuestApp: GUEST_WEBVIEW_REMOTE cookie_before=null cookie_after=who=com.elegy.guestapp",
        "12-08 10:00:00.600  200  200 I Container: GUEST_LOAD webview suffix=slotB",
        "12-08 10:00:00.650  400  400 I Container: GUEST_LOAD webview suffix=slotB2",
        "12-08 10:00:00.700  200  200 I GuestApp: GUEST_WEBVIEW_MAIN_INIT pid=200",
        "12-08 10:00:00.800  200  200 I GuestApp: GUEST_WEBVIEW_MAIN cookie_before=null cookie_after=who=com.elegy.guestapp2",
        "12-08 10:00:00.850  400  400 I GuestApp: GUEST_WEBVIEW_REMOTE_INIT pid=400",
        "12-08 10:00:00.900  400  400 I GuestApp: GUEST_WEBVIEW_REMOTE cookie_before=null cookie_after=who=com.elegy.guestapp2",
    ])
    run2 = "\n".join([
        h + "Container: SMOKE BEGIN run_id=r2",
        h + "Container: GUEST_LOAD start pkg=com.elegy.guestapp",
        h + "Container: GUEST_LOAD end ok=true",
        h + "GuestApp: GUEST_WEBVIEW_MAIN cookie_before=who=com.elegy.guestapp cookie_after=who=com.elegy.guestapp",
        "12-08 10:00:01.000  100  100 I GuestApp: GUEST_WEBVIEW_MAIN_INIT pid=100",
    ])
    dirs = ("app_webview_slotA\napp_webview_slotA2\napp_webview_slotB\n"
            "app_webview_slotB2\n")
    good = check(run1, run2, dirs, "com.elegy.guestapp", "com.elegy.guestapp2", "r1")
    if good:
        print("DEBUG good errors:", good, file=sys.stderr)
    cases = {"good": good == []}
    mutations = {
        "no run id": run1.replace("run_id=r1", "run_id=x"),
        "no guest2 receipt": run1.replace(
            h + "Container: GUEST_LOAD start pkg=com.elegy.guestapp2\n", ""),
        "no suffix": "\n".join(l for l in run1.splitlines() if "suffix=slotA" not in l),
        "no init": "\n".join(l for l in run1.splitlines() if "MAIN_INIT" not in l),
        "no web probe": "\n".join(l for l in run1.splitlines() if "REMOTE" not in l),
        "shared suffix": run1.replace("slotB", "slotA"),
    }
    for name, text in mutations.items():
        cases[name] = check(text, run2, dirs, "com.elegy.guestapp",
                            "com.elegy.guestapp2", "r1") != []
    failed = 0
    for name, ok in cases.items():
        if not ok:
            print(f"FAIL selftest {name}", file=sys.stderr)
            failed += 1
    if failed:
        return 1
    print(f"selftest OK ({len(cases)} cases)")
    return 0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--selftest", action="store_true")
    ap.add_argument("--run1")
    ap.add_argument("--run2")
    ap.add_argument("--dirs")
    ap.add_argument("--crash")
    ap.add_argument("--run-id-1", default="")
    ap.add_argument("--pkg1", default="com.elegy.guestapp")
    ap.add_argument("--pkg2", default="com.elegy.guestapp2")
    a = ap.parse_args()
    if a.selftest:
        return selftest()
    if not (a.run1 and a.run2 and a.dirs):
        print("FAIL missing args", file=sys.stderr)
        return 2
    read = lambda p: Path(p).read_text(encoding="utf-8", errors="replace")
    try:
        crash = read(a.crash) if a.crash else ""
        errs = check(read(a.run1), read(a.run2), read(a.dirs), a.pkg1, a.pkg2,
                     a.run_id_1, crash)
    except OSError as e:
        print(f"FAIL read: {e}", file=sys.stderr)
        return 2
    for e in errs:
        print(f"FAIL {e}", file=sys.stderr)
    if errs:
        return 1
    print("OK  WebView isolation/retention/multi-process")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
