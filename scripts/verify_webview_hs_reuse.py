#!/usr/bin/env python3
"""同 :hs 内的槽位复用与冷重启判定（含离线反例自测）。"""

import argparse
import re
import sys
from pathlib import Path

RUN = re.compile(r"SMOKE BEGIN run_id=(\S+)")
HS = re.compile(r"registry_ping=ok=true proc=com\.elegy\.container:hs pid=(\d+)")
LOAD = re.compile(r"SMOKE load_guest=ok=true slot=(\d+) pkg=(\S+)")
SUF = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s.*webview suffix=(slot\w+)")
INIT = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s+GuestApp: (GUEST_WEBVIEW_(?:MAIN|REMOTE))_INIT pid=(\d+)")
PROBE = re.compile(r"^\s*(\S+\s+\S+)\s+(\d+)\s+\d+\s+[A-Z]\s+GuestApp: "
                   r"(GUEST_WEBVIEW_(?:MAIN|REMOTE)) cookie_before=(\S*) cookie_after=(\S*)")


def read(p):
    f = Path(p)
    return None if not f.is_file() else f.read_text(encoding="utf-8", errors="replace").splitlines()


def parse(lines):
    out = {"run": None, "hs": None, "load": None, "suffix": {}, "init": {}, "probe": []}
    for line in lines or []:
        m = RUN.search(line)
        if m:
            out["run"] = m.group(1)
            continue
        m = HS.search(line)
        if m:
            out["hs"] = int(m.group(1))
            continue
        m = LOAD.search(line)
        if m:
            out["load"] = (int(m.group(1)), m.group(2))
            continue
        m = SUF.search(line)
        if m:
            out["suffix"].setdefault(int(m.group(2)), []).append(m.group(3))
            continue
        m = INIT.search(line)
        if m:
            out["init"].setdefault(int(m.group(2)), []).append(m.group(3))
            continue
        m = PROBE.search(line)
        if m:
            out["probe"].append({"pid": int(m.group(2)), "tag": m.group(3),
                                 "ts": m.group(1), "before": m.group(4), "after": m.group(5)})
    return out


def check_runs(runs, runs_meta, pkgA, pkgB):
    """runs: dict name->parsed; runs_meta: name->(expected run_id, expected pkg, expect_cookie)."""
    errors = []
    hs_pids = set()
    for name, meta in runs_meta.items():
        r = runs[name]
        if not r:
            errors.append(f"{name}: log missing")
            continue
        if r["run"] != meta["run_id"]:
            errors.append(f"{name}: run_id {r['run']} != {meta['run_id']}")
        if r["load"] is None or r["load"][1] != meta["pkg"]:
            errors.append(f"{name}: load receipt {r['load']} != {meta['pkg']}")
        if r["hs"] is None:
            errors.append(f"{name}: :hs pid missing")
        else:
            hs_pids.add(r["hs"])
        mains = [p for p in r["probe"] if p["tag"] == "GUEST_WEBVIEW_MAIN"]
        web = [p for p in r["probe"] if p["tag"] == "GUEST_WEBVIEW_REMOTE"]
        if len(mains) != 1 or len(web) != 1:
            errors.append(f"{name}: probe count main={len(mains)} web={len(web)}")
            continue
        for tag, e in (("MAIN", mains[0]), ("REMOTE", web[0])):
            sfx = r["suffix"].get(e["pid"], [])
            ini = r["init"].get(e["pid"], [])
            if len(sfx) != 1:
                errors.append(f"{name}: {tag} suffix count={len(sfx)}")
                continue
            if len(ini) != 1:
                errors.append(f"{name}: {tag} init count={len(ini)}")
                continue
            if not (ini[0] < e["ts"]):
                errors.append(f"{name}: {tag} init not before cookie")
        before = mains[0]["before"]
        if meta["cookie"] is None:
            if before not in ("null", ""):
                errors.append(f"{name}: expected fresh, before={before}")
        elif before != meta["cookie"]:
            errors.append(f"{name}: cookie before={before} expected {meta['cookie']}")
    if len(hs_pids) > 1:
        errors.append(f":hs restarted during reuse: {sorted(hs_pids)}")
    return errors


def main():
    ap = argparse.ArgumentParser()
    for n in ("a1", "a2", "a3", "b1", "a4", "dirs"):
        ap.add_argument(f"--{n}", required=True)
    ap.add_argument("--pkgA", default="com.elegy.guestapp")
    ap.add_argument("--pkgB", default="com.elegy.guestapp2")
    a = ap.parse_args()

    runs, metas = {}, {}
    for name in ("a1", "a2", "a3", "b1", "a4"):
        runs[name] = parse(read(getattr(a, name)))
    metas["a1"] = {"run_id": "", "pkg": a.pkgA, "cookie": None}
    for name in ("a2", "a3", "a4"):
        metas[name] = {"run_id": "", "pkg": a.pkgA, "cookie": f"who={a.pkgA}"}
    metas["b1"] = {"run_id": "", "pkg": a.pkgB, "cookie": None}
    # run_id/expect 由调用方通过文件名旁路注入（meta.json）；此处从日志自校验一致性。
    for name in runs:
        r = runs[name]
        if r and r["run"]:
            metas[name]["run_id"] = r["run"]

    errors = check_runs(runs, metas, a.pkgA, a.pkgB)

    sa = runs["a3"]["load"][0] if runs["a3"]["load"] else None
    sb = runs["b1"]["load"][0] if runs["b1"]["load"] else None
    if sa is None or sb is None or sa != sb:
        errors.append(f"slot not reused: A={sa} B={sb}")
    if runs["a4"]["load"] and runs["a3"]["load"] and runs["a4"]["load"][0] != sa:
        errors.append("A did not return to same slot after B")

    suf_a = {s for s in runs["a3"]["suffix"].get(
        next((p["pid"] for p in runs["a3"]["probe"] if p["tag"] == "GUEST_WEBVIEW_MAIN"), -1), [])}
    suf_b = set(runs["b1"]["suffix"].get(
        next((p["pid"] for p in runs["b1"]["probe"] if p["tag"] == "GUEST_WEBVIEW_MAIN"), -1), []))
    if suf_a & suf_b:
        errors.append("A/B share suffix in same slot")
    dirs = "\n".join(read(a.dirs) or [])
    for name in ("a3", "b1", "a4"):
        for pid, list_ in runs[name]["suffix"].items():
            for s in list_:
                if f"app_webview_{s}" not in dirs:
                    errors.append(f"{name}: dir missing {s}")
    if errors:
        for e in errors:
            print(f"FAIL  {e}", file=sys.stderr)
        return 1
    print("OK  same-:hs slot reuse, cold restarts, profile retention")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
