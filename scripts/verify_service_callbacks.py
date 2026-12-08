#!/usr/bin/env python3
"""G2.1 服务回调判定：组件/槽位/PID/时间窗/次数，含离线反例自测。"""

import argparse
import re
import sys
from pathlib import Path

HDR_TT = re.compile(r"^\s*\S+\s+\S+\s+(\d+)\s+\d+\s+[A-Z]\s")
HDR_EPOCH = re.compile(r"^\s*\d+(?:\.\d+)?\s+(\d+)\s+\d+\s+[A-Z]\s")


def header_pid(line):
    m = HDR_EPOCH.match(line) or HDR_TT.match(line)
    return int(m.group(1)) if m else None


def line_epoch(line):
    m = re.match(r"^\s*(\d+(?:\.\d+)?)\s", line)
    return float(m.group(1)) * 1000.0 if m else None
CONN = re.compile(r"GUEST_SERVICE_CONNECTED name=(\S+) pid=(\d+) alive=(\w+)")
REMOTE_CONN = re.compile(r"GUEST_REMOTE_SVC_CONNECTED name=(\S+) pid=(\d+) alive=(\w+)")
REMOTE_ONCREATE = re.compile(r"GUEST_REMOTE_SVC_ONCREATE pid=(\d+)")
DROP = re.compile(r"GUEST_REMOTE_SVC_DISCONNECTED name=(\S+)")
DIED = re.compile(r"GUEST_REMOTE_SVC_BINDING_DIED")
NULL_HIT = re.compile(r"GUEST_NULLBIND_HIT name=(\S+)")
NULL_CONN = re.compile(r"GUEST_NULLBIND_CONNECTED_UNEXPECTED")
UNRESOLVED_BIND = re.compile(r"GUEST_SVC_UNRESOLVED_BIND ret=(\w+)")
UNRESOLVED_CB = re.compile(r"GUEST_SVC_UNRESOLVED_CALLBACK")
DISABLED_BIND = re.compile(r"GUEST_DISABLED_BIND ret=(\w+)")
DISABLED_CB = re.compile(r"GUEST_DISABLED_CALLBACK")
SLOT_BIND = re.compile(r"SLOT_BIND pkg=(\S+) slot=(\d+) gen=(\d+) pid=(\d+)")
SLOT_DEATH = re.compile(r"SLOT_DEATH pkg=(\S+) .*slot=(\d+) gen=(\d+) pid=(\d+)")
LOAD = re.compile(r"SMOKE load_guest=ok=true slot=(\d+) pkg=(\S+)")
RUN = re.compile(r"SMOKE BEGIN run_id=(\S+)")
STUB = re.compile(r"com\.elegy\.container[^\s]*/com\.elegy\.container\.stub\.slot\.P(\d+)Service")


def read(p):
    f = Path(p)
    return None if not f.is_file() else f.read_text(encoding="utf-8", errors="replace").splitlines()


def one(lines, rx):
    hits = [m for line in lines for m in [rx.search(line)] if m]
    return hits[0] if len(hits) == 1 else None


def check(pre, post, run_id, kill_rc, before_ms, after_ms):
    errors = []
    pids = [m.group(1) for line in pre for m in [RUN.search(line)] if m]
    if pids != [run_id]:
        errors.append(f"run_id seen={pids} expected={run_id}")
    if kill_rc != 0:
        errors.append(f"kill exit={kill_rc}")

    load = one(pre, LOAD)
    slot = int(load.group(1)) if load else -1
    if not load:
        errors.append("load receipt missing/duplicated")

    conn = one(pre, CONN)
    if not conn:
        errors.append("normal connected not unique")
    else:
        stub = STUB.search(conn.group(1))
        if not stub:
            errors.append(f"connected ComponentName is not host stub: {conn.group(1)}")
        elif int(stub.group(1)) != slot:
            errors.append(f"connected stub slot {stub.group(1)} != load slot {slot}")
        if conn.group(3) != "true":
            errors.append("binder not alive")
        hp = [header_pid(line) for line in pre if "GUEST_SERVICE_CONNECTED" in line]
        hp = [h for h in hp if h is not None]
        if not hp:
            errors.append("connected line has no logcat header pid")
        elif hp[0] != int(conn.group(2)):
            errors.append("connected header pid != message pid")

    if not one(pre, NULL_HIT):
        errors.append("onNullBinding missing/duplicated")
    if any(NULL_CONN.search(line) for line in pre):
        errors.append("null service produced onServiceConnected")
    if not (one(pre, UNRESOLVED_BIND) and one(pre, UNRESOLVED_BIND).group(1) == "false"):
        errors.append("unresolved bind did not fail")
    if any(UNRESOLVED_CB.search(line) for line in pre):
        errors.append("unresolved component produced callback")
    if not (one(pre, DISABLED_BIND) and one(pre, DISABLED_BIND).group(1) == "false"):
        errors.append("disabled bind did not fail")
    if any(DISABLED_CB.search(line) for line in pre):
        errors.append("disabled component produced callback")

    rc = one(pre, REMOTE_CONN)
    oncreate = one(pre, REMOTE_ONCREATE)
    if not rc or not oncreate:
        errors.append("remote connect/onCreate missing or duplicated")
        rslot = None
    else:
        stub = STUB.search(rc.group(1))
        rslot = int(stub.group(1)) if stub else None
        if rslot is None:
            errors.append(f"remote ComponentName is not host stub: {rc.group(1)}")
        if int(oncreate.group(1)) == int(rc.group(2)):
            errors.append("remote service and client share one pid")
    if rc:
        hp = [header_pid(line) for line in pre if "GUEST_REMOTE_SVC_CONNECTED" in line]
        hp = [h for h in hp if h is not None]
        if not hp:
            errors.append("remote connect line has no logcat header pid")
        elif hp[0] != int(rc.group(2)):
            errors.append("remote connect header pid != message pid")
    if any(DROP.search(line) for line in pre):
        errors.append("disconnect before kill")

    bind = None
    if oncreate:
        for line in pre:
            m = SLOT_BIND.search(line)
            if m and int(m.group(4)) == int(oncreate.group(1)):
                bind = m
                break
    if bind is None:
        errors.append("no SLOT_BIND record for service pid")
    death = one(post, SLOT_DEATH)
    if not death:
        errors.append("SLOT_DEATH missing/duplicated")
    else:
        if rslot is not None and int(death.group(2)) != rslot:
            errors.append(f"SLOT_DEATH slot {death.group(2)} != remote stub slot {rslot}")
        if death.group(1) != "com.elegy.guestapp":
            errors.append(f"SLOT_DEATH pkg {death.group(1)}")
        if bind is not None:
            if int(death.group(4)) != int(bind.group(4)):
                errors.append(f"SLOT_DEATH pid {death.group(4)} != SLOT_BIND pid {bind.group(4)}")
            if int(death.group(3)) != int(bind.group(3)):
                errors.append(f"SLOT_DEATH gen {death.group(3)} != SLOT_BIND gen {bind.group(3)}")
            if int(death.group(2)) != int(bind.group(2)):
                errors.append(f"SLOT_DEATH slot {death.group(2)} != SLOT_BIND slot {bind.group(2)}")

    drops = [m for line in post for m in [DROP.search(line)] if m]
    if drops and rc and drops[0].group(1) != rc.group(1):
        errors.append(f"disconnect ComponentName {drops[0].group(1)} != connect {rc.group(1)}")
    if drops and before_ms and line_epoch(next(l for l in post if "GUEST_REMOTE_SVC_DISCONNECTED" in l)) is None:
        errors.append("disconnect line lacks epoch timestamp")
    drop_epoch = None
    for line in post:
        if "GUEST_REMOTE_SVC_DISCONNECTED" in line:
            drop_epoch = line_epoch(line)
            break
    post_conn = []
    early_conn = []
    for i, line in enumerate(post):
        if "GUEST_REMOTE_SVC_CONNECTED" not in line:
            continue
        ts = line_epoch(line)
        if drop_epoch is not None and ts is not None:
            if ts > drop_epoch:
                post_conn.append(i)
            elif before_ms and ts >= before_ms:
                early_conn.append(i)
        elif before_ms and ts is not None and ts >= before_ms:
            post_conn.append(i)
    if early_conn:
        errors.append(f"reconnect before disconnect in kill window: {len(early_conn)}")
    drop_idx = [i for i, line in enumerate(post) if "GUEST_REMOTE_SVC_DISCONNECTED" in line]
    if len(post_conn) > 1:
        errors.append(f"duplicate reconnect after kill: {len(post_conn)}")
    if post_conn and drop_idx and post_conn[0] < drop_idx[0]:
        errors.append("reconnect observed before disconnect in post window")
    if len(drops) != 1:
        errors.append(f"disconnect after kill count={len(drops)}")
    if rc:
        hp = [header_pid(line) for line in post if "GUEST_REMOTE_SVC_DISCONNECTED" in line]
        hp = [h for h in hp if h is not None]
        if not hp:
            errors.append("disconnect line has no logcat header pid")
        elif hp[0] != int(rc.group(2)):
            errors.append("disconnect header pid != connect client pid")
    if any(DIED.search(line) for line in post):
        errors.append("onBindingDied for established connection")
    if before_ms and after_ms:
        ts = []
        for line in post:
            if "GUEST_REMOTE_SVC_DISCONNECTED" in line:
                m = re.match(r"^\s*(\d+(?:\.\d+)?)\s", line)
                if m:
                    ts.append(float(m.group(1)) * 1000.0)
        if not ts:
            errors.append("disconnect line lacks epoch timestamp (logcat -v epoch?)")
        elif not (before_ms <= ts[0] <= after_ms):
            errors.append(f"disconnect {ts[0]:.0f} outside kill window [{before_ms},{after_ms}]")
    return errors


def selftest():
    pre = [
        "12-08 10:00:00.000  7  7 I Container: SMOKE BEGIN run_id=r1",
        "12-08 10:00:00.100  7  7 I Container: SMOKE load_guest=ok=true slot=0 pkg=com.elegy.guestapp",
        "12-08 10:00:00.200 100 100 I GuestApp: GUEST_SERVICE_CONNECTED "
        "name=com.elegy.container/com.elegy.container.stub.slot.P0Service pid=100 alive=true",
        "12-08 10:00:00.300 100 100 I GuestApp: GUEST_NULLBIND_HIT name=com.elegy.container/.P0Service",
        "12-08 10:00:00.400 100 100 I GuestApp: GUEST_SVC_UNRESOLVED_BIND ret=false",
        "12-08 10:00:00.500 100 100 I GuestApp: GUEST_DISABLED_BIND ret=false",
        "12-08 10:00:00.600 100 100 I GuestApp: GUEST_REMOTE_SVC_CONNECTED "
        "name=com.elegy.container/com.elegy.container.stub.slot.P2Service pid=100 alive=true",
        "12-08 10:00:00.700 200 200 I GuestApp: GUEST_REMOTE_SVC_ONCREATE pid=200",
    ]
    post = [
        "1759912345.100  7  7 I Container: SLOT_DEATH pkg=com.elegy.guestapp key=k slot=2 gen=1 pid=200 recycled",
        "1759912343.500 100 100 I GuestApp: GUEST_REMOTE_SVC_DISCONNECTED name=com.elegy.container/.P2Service",
    ]
    before, after = 1759912340_000, 1759912350_000
    base = check(pre, post, "r1", 0, before, after)
    cases = {"good": (pre, post, base == [])}
    deletions = [
        ("no null bind", [l for l in pre if "GUEST_NULLBIND_HIT" not in l], post),
        ("no unresolved", [l for l in pre if "GUEST_SVC_UNRESOLVED_BIND" not in l], post),
        ("no disabled", [l for l in pre if "GUEST_DISABLED_BIND" not in l], post),
        ("no slot death", pre, [l for l in post if "SLOT_DEATH" not in l]),
        ("wrong death slot", pre, [l.replace("slot=2", "slot=3") for l in post]),
    ]
    for name, p, q in deletions:
        cases[name] = (p, q, False)
    tampered = [l.replace("pid=100 alive=true", "pid=999 alive=true") for l in pre]
    cases["pid tamper"] = (tampered, post, False)
    cases["run id"] = ([l.replace("run_id=r1", "run_id=r2") for l in pre], post, False)
    failed = 0
    for name, (p, q, expect_ok) in cases.items():
        errs = check(p, q, "r1", 0, before, after)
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
    ap.add_argument("--pre")
    ap.add_argument("--post")
    ap.add_argument("--run-id", default="")
    ap.add_argument("--kill-rc", type=int, default=0)
    ap.add_argument("--before-ms", type=int, default=0)
    ap.add_argument("--after-ms", type=int, default=0)
    a = ap.parse_args()
    if a.selftest:
        return selftest()
    if not a.pre or not a.post:
        print("FAIL --pre/--post required", file=sys.stderr)
        return 2
    pre, post = read(a.pre), read(a.post)
    if not pre or not post:
        print("FAIL pre/post logcat missing", file=sys.stderr)
        return 2
    errs = check(pre, post, a.run_id, a.kill_rc, a.before_ms, a.after_ms)
    for e in errs:
        print(f"FAIL {e}", file=sys.stderr)
    if errs:
        return 1
    print("OK  callbacks bound to component/slot/pid/time window")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
