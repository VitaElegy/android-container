#!/usr/bin/env python3
"""G2.2 同槽复用判定：A 回收后 B 占用同一槽，A profile 保留且后缀不共用。"""

import argparse
import re
import sys
from pathlib import Path

TS = re.compile(r"^(\d\d-\d\d \d\d:\d\d:\d\d\.\d\d\d)")
SLOT = re.compile(r"SMOKE load_guest=ok=true slot=(\d+)")
SUFFIX = re.compile(r"(\d+)\s+\d+\s+I Container: .*webview suffix=(slot\w+)")
PROBE = re.compile(r"(\d+)\s+\d+\s+I GuestApp: (GUEST_WEBVIEW_MAIN|GUEST_WEBVIEW_REMOTE) "
                   r"cookie_before=(\S*) cookie_after=(\S*)")


def read(path):
    p = Path(path)
    return None if not p.is_file() else p.read_text(encoding="utf-8", errors="replace").splitlines()


def parse(lines):
    slot, suffix, probes = None, {}, []
    for line in lines or []:
        m = TS.match(line)
        ts = m.group(1) if m else ""
        m = SLOT.search(line)
        if m:
            slot = int(m.group(1))
            continue
        m = SUFFIX.search(line)
        if m:
            suffix.setdefault(int(m.group(1)), []).append((ts, m.group(2)))
            continue
        m = PROBE.search(line)
        if m:
            probes.append({"pid": int(m.group(1)), "tag": m.group(2), "ts": ts,
                           "before": m.group(3), "after": m.group(4)})
    return {"slot": slot, "suffix": suffix, "probes": probes}


def main():
    ap = argparse.ArgumentParser()
    for n in ("run1", "run2", "run3", "runB", "dirsA", "dirsB"):
        ap.add_argument(f"--{n}", required=True)
    ap.add_argument("--pkgA", default="com.elegy.guestapp")
    ap.add_argument("--pkgB", default="com.elegy.guestapp2")
    a = ap.parse_args()

    errors = []
    runs = {}
    for name in ("run1", "run2", "run3", "runB"):
        lines = read(getattr(a, name))
        if not lines:
            errors.append(f"{name}: log missing/empty")
        runs[name] = parse(lines or [])

    def mains(run, pkg):
        return [p for p in runs[run]["probes"]
                if p["tag"] == "GUEST_WEBVIEW_MAIN" and p["after"] == f"who={pkg}"]

    def webs(run, pkg):
        return [p for p in runs[run]["probes"]
                if p["tag"] == "GUEST_WEBVIEW_REMOTE" and p["after"] == f"who={pkg}"]

    def check_proc(run, pkg, tag, entries):
        if len(entries) != 1:
            errors.append(f"{run}: {pkg} {tag} count={len(entries)}")
            return None
        e = entries[0]
        sfx = runs[run]["suffix"].get(e["pid"], [])
        if len(sfx) != 1:
            errors.append(f"{run}: {pkg} {tag} suffix log count={len(sfx)}")
            return None
        sts, name = sfx[0]
        if not (sts < e["ts"]):
            errors.append(f"{run}: {pkg} {tag} suffix not before WebView init")
        return name

    dirs_a = "\n".join(read(a.dirsA) or [])
    dirs_b = "\n".join(read(a.dirsB) or [])

    # run1: both guests, both processes, fresh
    sfx = {}
    for pkg, label in ((a.pkgA, "A"), (a.pkgB, "B")):
        m, w = mains("run1", pkg), webs("run1", pkg)
        if m and m[0]["before"] not in ("null", ""):
            errors.append(f"run1: {label} cookie store not fresh: {m[0]['before']}")
        sm = check_proc("run1", pkg, "main", m)
        sw = check_proc("run1", pkg, "web", w)
        if sm and sw and sm == sw:
            errors.append(f"run1: {label} main and :web share suffix")
        if sm:
            sfx[label] = sm
            if f"app_webview_{sm}" not in dirs_a:
                errors.append(f"run1: dir missing for {label} {sm}")
    if len(sfx) == 2 and sfx["A"] == sfx["B"]:
        errors.append("run1: guests share suffix")

    # run2/run3: A retention, pid must change
    pids = []
    for run in ("run1", "run2", "run3"):
        m = mains(run, a.pkgA)
        if len(m) != 1:
            errors.append(f"{run}: A main count={len(m)}")
            continue
        pids.append(m[0]["pid"])
        if run != "run1" and m[0]["before"] != f"who={a.pkgA}":
            errors.append(f"{run}: A cookie lost: {m[0]['before']}")
    if len(set(pids)) != len(pids):
        errors.append(f"A pid did not change across restarts: {pids}")

    # runB: same slot as A, B fresh, A dir retained
    slot_a = runs["run3"]["slot"]
    slot_b = runs["runB"]["slot"]
    if slot_a is None or slot_b is None:
        errors.append("slot receipt missing")
    elif slot_a != slot_b:
        errors.append(f"slot not reused: A={slot_a} B={slot_b}")
    mb = mains("runB", a.pkgB)
    if len(mb) != 1:
        errors.append(f"runB: B main count={len(mb)}")
    else:
        if mb[0]["before"] not in ("null", "", f"who={a.pkgB}"):
            errors.append(f"runB: B saw foreign cookie {mb[0]['before']}")
        sb = check_proc("runB", a.pkgB, "main", mb)
        if sb and "A" in sfx and sb == sfx["A"]:
            errors.append(f"runB: B reused A suffix {sb}")
        if sb and f"app_webview_{sb}" not in dirs_b:
            errors.append("runB: B profile dir missing")
    if "A" in sfx and f"app_webview_{sfx['A']}" not in dirs_b:
        errors.append("runB: A profile dir was removed by slot recycle")

    if errors:
        for e in errors:
            print(f"FAIL  {e}", file=sys.stderr)
        return 1
    print(f"OK  same-slot reuse: A slot={slot_a} profile kept, B fresh, suffixes distinct")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
