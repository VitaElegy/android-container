#!/usr/bin/env python3
"""G2.2-f：同一 :hs 内回收 A → 首次装载 B → A 回读（含离线反例自测）。"""

import argparse
import re
import sys
from pathlib import Path

RUN = re.compile(r"SMOKE BEGIN run_id=(\S+)")
HOST = re.compile(r"SMOKE process=com\.elegy\.container pid=(\d+)")
HS = re.compile(r"registry_ping=ok=true proc=com\.elegy\.container:hs pid=(\d+)")
LOAD = re.compile(r"GUEST_LOAD start pkg=(\S+)")
SLOT = re.compile(r"SMOKE load_guest=ok=true slot=(\d+) pkg=(\S+)")
SUF = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s.*webview suffix=(slot\w+)")
BIND = re.compile(r"SLOT_BIND pkg=(\S+) slot=(\d+) gen=(\d+) pid=(\d+)")
INIT = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s+GuestApp: "
                  r"(GUEST_WEBVIEW_(?:MAIN|REMOTE))_INIT pid=(\d+)")
PROBE = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s+GuestApp: "
                   r"(GUEST_WEBVIEW_(?:MAIN|REMOTE)) cookie_before=(\S*) cookie_after=(\S*)")


def parse(text):
    r = {"run": None, "host": None, "hs": None, "load": None, "slot": None,
         "suffix": {}, "init": {}, "probe": [], "bind": []}
    for line in (text or "").splitlines():
        m = RUN.search(line)
        if m:
            r["run"] = m.group(1)
            continue
        m = HOST.search(line)
        if m:
            r["host"] = int(m.group(1))
            continue
        m = HS.search(line)
        if m:
            r["hs"] = int(m.group(1))
            continue
        m = LOAD.search(line)
        if m:
            r["load"] = m.group(1)
            continue
        m = SLOT.search(line)
        if m:
            r["slot"] = int(m.group(1))
            continue
        m = BIND.search(line)
        if m:
            r["bind"].append((int(m.group(2)), int(m.group(3)), int(m.group(4))))
            continue
        m = SUF.search(line)
        if m:
            r["suffix"].setdefault(int(m.group(2)), []).append((m.group(1), m.group(3)))
            continue
        m = INIT.search(line)
        if m:
            r["init"].setdefault(int(m.group(2)), []).append(m.group(1))
            continue
        m = PROBE.search(line)
        if m:
            r["probe"].append({"pid": int(m.group(2)), "tag": m.group(3),
                               "ts": m.group(1), "before": m.group(4), "after": m.group(5)})
    return r


def check(runs, dirs, pkgA, pkgB, prefix=""):
    errors = []
    hs = set()
    for name, r in runs.items():
        if prefix and not (r["run"] or "").startswith(prefix):
            errors.append(f"{name}: run prefix {r['run']} != {prefix}")
        if r["run"] != name and not (r["run"] or "").endswith("-" + name):
            errors.append(f"{name}: run_id {r['run']}")
        if r["hs"] is None:
            errors.append(f"{name}: :hs pid missing")
        else:
            hs.add(r["hs"])
        pkg = pkgA if name.startswith("a") else pkgB
        if r["load"] != pkg:
            errors.append(f"{name}: load pkg {r['load']} != {pkg}")
        if r["slot"] is None:
            errors.append(f"{name}: load success receipt missing")
        mains = [p for p in r["probe"] if p["tag"] == "GUEST_WEBVIEW_MAIN"]
        webs = [p for p in r["probe"] if p["tag"] == "GUEST_WEBVIEW_REMOTE"]
        if len(mains) != 1 or len(webs) != 1:
            errors.append(f"{name}: probes main={len(mains)} web={len(webs)}")
            continue
        for tag, e in (("main", mains[0]), ("web", webs[0])):
            s = r["suffix"].get(e["pid"], [])
            i = r["init"].get(e["pid"], [])
            if len(s) != 1 or len(i) != 1:
                errors.append(f"{name}: {tag} suffix={len(s)} init={len(i)}")
                continue
            if not (i[0] < e["ts"]):
                errors.append(f"{name}: {tag} init after cookie")
            if not (s[0][0] < i[0]):
                errors.append(f"{name}: {tag} suffix not before init")
            if f"app_webview_{s[0][1]}" not in dirs:
                errors.append(f"{name}: dir missing {s[0][1]}")
            if not any(b[2] == e["pid"] and b[1] >= 1 for b in r["bind"]):
                errors.append(f"{name}: {tag} no SLOT_BIND/gen for pid {e['pid']}")
    b = runs.get("b")
    if b:
        web = [x for x in b["probe"] if x["tag"] == "GUEST_WEBVIEW_REMOTE"]
        if len(web) != 1:
            errors.append(f"b: :web probe count={len(web)}")
        elif web[0]["before"] not in ("null", ""):
            errors.append(f"b: :web saw foreign cookie {web[0]['before']}")
    for name, r in runs.items():
        if r and "FATAL EXCEPTION" in str(r):
            errors.append(f"{name}: FATAL in log")
    if len(hs) != 1:
        errors.append(f":hs changed during reuse: {sorted(hs)}")
    a_pids = [runs[n]["host"] for n in ("a1", "a2", "a3", "a4") if runs[n]["host"]]
    if len(set(a_pids)) != 4:
        errors.append(f"host pid did not change: {a_pids}")
    want = {"a1": None, "a2": f"who={pkgA}", "a3": f"who={pkgA}", "a4": f"who={pkgA}",
            "a5": f"who={pkgA}", "b": "null"}
    for name, expect in want.items():
        m = [p for p in runs[name]["probe"] if p["tag"] == "GUEST_WEBVIEW_MAIN"]
        if not m:
            continue
        before = m[0]["before"]
        if expect is None and before not in ("null", ""):
            errors.append(f"{name}: unexpected cookie {before}")
        if expect and before != expect:
            errors.append(f"{name}: cookie {before} != {expect}")
    def main_suffix(name):
        m = [p for p in runs[name]["probe"] if p["tag"] == "GUEST_WEBVIEW_MAIN"]
        if not m:
            return None
        lst = runs[name]["suffix"].get(m[0]["pid"], [])
        return lst[0] if len(lst) == 1 else None
    sa, sb = main_suffix("a4"), main_suffix("b")
    if sa and sb and sa == sb:
        errors.append(f"A/B share suffix {sa}")
    slots = [runs[n]["slot"] for n in ("a4", "b", "a5")]
    if None in slots or len(set(slots)) != 1:
        errors.append(f"slot not reused: {slots}")
    return errors


def selftest():
    def mk(run, hs, host, pkg, slot, main_pid, web_pid, sfx1, sfx2, before):
        return "\n".join([
            f"12-08 10:00:00.000   {host}  {host} I Container: SMOKE BEGIN run_id={run}",
            f"12-08 10:00:00.010   {host}  {host} I Container: SMOKE process=com.elegy.container pid={host}",
            f"12-08 10:00:00.020   {host}  {host} I Container: registry_ping=ok=true proc=com.elegy.container:hs pid={hs}",
            f"12-08 10:00:00.030   {host}  {host} I Container: SMOKE load_guest=ok=true slot={slot} pkg={pkg}",
            f"12-08 10:00:00.040   {host}  {host} I Container: GUEST_LOAD start pkg={pkg}",
            f"12-08 10:00:00.060   {host}  {host} I Container: SLOT_BIND pkg={pkg} slot={slot} gen=1 pid={main_pid}",
            f"12-08 10:00:00.070   {host}  {host} I Container: SLOT_BIND pkg={pkg} slot={slot + 1} gen=1 pid={web_pid}",
            f"12-08 10:00:00.100   {main_pid}  {main_pid} I Container: GUEST_LOAD webview suffix={sfx1}",
            f"12-08 10:00:00.110   {web_pid}  {web_pid} I Container: GUEST_LOAD webview suffix={sfx2}",
            f"12-08 10:00:00.120   {main_pid}  {main_pid} I GuestApp: GUEST_WEBVIEW_MAIN_INIT pid={main_pid}",
            f"12-08 10:00:00.130   {web_pid}  {web_pid} I GuestApp: GUEST_WEBVIEW_REMOTE_INIT pid={web_pid}",
            f"12-08 10:00:00.140   {main_pid}  {main_pid} I GuestApp: GUEST_WEBVIEW_MAIN cookie_before={before} cookie_after=who={pkg}",
            f"12-08 10:00:00.150   {web_pid}  {web_pid} I GuestApp: GUEST_WEBVIEW_REMOTE cookie_before={before} cookie_after=who={pkg}",
        ])
    A, B = "com.elegy.guestapp", "com.elegy.guestapp2"
    runs = {
        "a1": parse(mk("a1", 9, 100, A, 0, 200, 201, "slotA", "slotA2", "null")),
        "a2": parse(mk("a2", 9, 101, A, 0, 210, 211, "slotA", "slotA2", f"who={A}")),
        "a3": parse(mk("a3", 9, 102, A, 0, 220, 221, "slotA", "slotA2", f"who={A}")),
        "a4": parse(mk("a4", 9, 103, A, 0, 230, 231, "slotA", "slotA2", f"who={A}")),
        "b": parse(mk("b", 9, 104, B, 0, 240, 241, "slotB", "slotB2", "null")),
        "a5": parse(mk("a5", 9, 105, A, 0, 250, 251, "slotA", "slotA2", f"who={A}")),
    }
    dirs = "\n".join(f"app_webview_{s}" for s in ("slotA", "slotA2", "slotB", "slotB2"))
    good = check(runs, dirs, A, B)
    if good:
        print("DEBUG:", good, file=sys.stderr)
    cases = {"good": good == []}
    import copy
    for name, mut in {
        "no bind gen": lambda r: r["a3"].update({"bind": []}),
        "b web foreign cookie": lambda r: r["b"]["probe"][1].update({"before": "who=A"}),
        "fatal": lambda r: r["a2"].update({"run": r["a2"]["run"] + " FATAL EXCEPTION"}),
        "cross run prefix": lambda r: r["a2"].update({"run": "x"}),
        "wrong receipt pkg": lambda r: r["b"].update({"load": "com.elegy.guestapp"}),
        "suffix after init": lambda r: r["a3"]["suffix"].update(
            {220: [("12-08 10:00:09.000", "slotA")]}),
        "hs restart": lambda r: r["b"].update({"hs": 10}),
        "slot change": lambda r: r["b"].update({"slot": 1}),
        "lost cookie": lambda r: r["a4"]["probe"][0].update({"before": "null"}),
        "no init": lambda r: r["a3"]["init"].pop(220, None),
        "same suffix": lambda r: r["b"].update({"suffix": {230: ["slotA"], 231: ["slotB2"]}}),
    }.items():
        rr = copy.deepcopy(runs)
        mut(rr)
        errs2 = check(rr, dirs, A, B)
        cases[name] = errs2 != []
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
    for n in ("a1", "a2", "a3", "a4", "b", "a5", "dirs"):
        ap.add_argument(f"--{n}")
    ap.add_argument("--prefix", default="")
    a = ap.parse_args()
    if a.selftest:
        return selftest()
    read = lambda p: Path(p).read_text(encoding="utf-8", errors="replace")
    runs = {n: parse(read(getattr(a, n))) for n in ("a1", "a2", "a3", "a4", "b", "a5")}
    errs = check(runs, read(a.dirs), "com.elegy.guestapp", "com.elegy.guestapp2", a.prefix)
    for e in errs:
        print(f"FAIL {e}", file=sys.stderr)
    if errs:
        return 1
    print("OK  same-:hs reuse with profile retention")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
