#!/usr/bin/env python3
"""用真实归档做离线正例/反例回放，证明校验器不会假通过。"""

import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
PY = sys.executable


def run(cmd):
    return subprocess.run(cmd, capture_output=True, text=True)


def mutate(text, drops=(), swaps=()):
    lines = text.splitlines()
    lines = [l for l in lines if not any(d in l for d in drops)]
    for old, new in swaps:
        lines = [l.replace(old, new) for l in lines]
    return "\n".join(lines) + "\n"


def expect(name, rc, want):
    ok = rc == want
    print(f"{'PASS' if ok else 'FAIL'}  {name} (rc={rc} want={want})")
    return ok


def main():
    ok = True
    # 1) 校验器自测
    for s in ("verify_binder_signatures.py", "verify_service_callbacks.py",
              "verify_webview_isolation.py", "verify_webview_hs_reuse.py",
              "verify_webview_concurrency.py"):
        r = run([PY, str(ROOT / "scripts" / s), "--selftest"])
        ok &= expect(f"{s} --selftest", r.returncode, 0)

    # 2) 真实归档：service 142130（正例）
    svc = ROOT / "artifacts/service-callbacks-20261208-142130"
    pre, post = svc / "logcat.txt", svc / "logcat_final.txt"
    if pre.is_file() and post.is_file():
        meta = svc / "env.txt" if (svc / "env.txt").is_file() else svc / "meta.txt"
        run_id = ""
        for line in meta.read_text(errors="replace").splitlines():
            if line.startswith("run_id="):
                run_id = line.split("=", 1)[1]
        SVC = str(ROOT / "scripts/verify_service_callbacks.py")
        base = [PY, SVC, "--pre", str(pre), "--post", str(post), "--run-id", run_id]
        ok &= expect("service 142130 positive", run(base).returncode, 0)
        with tempfile.TemporaryDirectory() as tmp:
            mut = Path(tmp) / "pre.txt"
            mut.write_text(mutate(pre.read_text(errors="replace"),
                                  drops=("GUEST_NULLBIND_HIT",)))
            r = run([PY, SVC, "--pre", str(mut), "--post", str(post), "--run-id", run_id])
            ok &= expect("service drop null-bind", r.returncode, 1)
            import re as _re
            post_text = post.read_text(errors="replace")
            dm = _re.search(r"SLOT_DEATH .*?pid=(\d+)", post_text)
            sm = _re.search(r"SLOT_DEATH .*?slot=(\d+)", post_text)
            gm = _re.search(r"SLOT_DEATH .*?gen=(\d+)", post_text)
            disp = [l for l in post_text.splitlines() if "REMOTE_SVC_DISCONNECTED" in l][0]
            dpid = disp.split()[1]
            for name, swaps in {
                "unresolved bind true": (("GUEST_SVC_UNRESOLVED_BIND ret=false",
                                          "GUEST_SVC_UNRESOLVED_BIND ret=true"),),
                "wrong connect class": ((".P1Service", ".P0Service"),),
                "strip header": (("21854 21854 I GuestApp: GUEST_REMOTE_SVC_CONNECTED",
                                  "GuestApp: GUEST_REMOTE_SVC_CONNECTED"),),
            }.items():
                mut2 = Path(tmp) / "pre.txt"
                mut2.write_text(mutate(pre.read_text(errors="replace"), swaps=swaps))
                r = run([PY, SVC, "--pre", str(mut2), "--post", str(post),
                         "--run-id", run_id])
                ok &= expect(f"service tamper {name}", r.returncode, 1)
            for name, swaps in {
                "SLOT_DEATH slot": ((f" slot={sm.group(1)} ", f" slot={int(sm.group(1)) + 1} "),),
                "SLOT_DEATH pid": ((f"pid={dm.group(1)}", "pid=1"),),
                "SLOT_DEATH gen": ((f"gen={gm.group(1)}", "gen=99"),),
                "disconnect component": ((".P1Service", ".P0Service"),),
                "header pid": ((f" {dpid} {dpid} I", " 9999 9999 I"),),
            }.items():
                mut2 = Path(tmp) / "post.txt"
                mut2.write_text(mutate(post.read_text(errors="replace"), swaps=swaps))
                r = run([PY, SVC, "--pre", str(pre), "--post", str(mut2),
                         "--run-id", run_id])
                ok &= expect(f"service tamper {name}", r.returncode, 1)
    else:
        print("FAIL  service archive missing"); ok = False

    # 3) 真实归档：isolation 142717（正例）
    wv = ROOT / "artifacts/webview-20261208-142717"
    r1, r2, dirs = wv / "run1.log", wv / "run2.log", wv / "dirs.txt"
    if r1.is_file() and r2.is_file():
        run_id = ""
        for line in (wv / "env.txt").read_text(errors="replace").splitlines() \
                if (wv / "env.txt").is_file() else []:
            if line.startswith("run_id="):
                run_id = line.split("=", 1)[1]
        WV = str(ROOT / "scripts/verify_webview_isolation.py")
        run_id = run_id if run_id.endswith("-r1") else run_id + "-r1"
        base = [PY, WV, "--run1", str(r1), "--run2", str(r2), "--dirs", str(dirs),
                "--run-id-1", run_id]
        ok &= expect("webview 142717 positive", run(base).returncode, 0)
        with tempfile.TemporaryDirectory() as tmp:
            mut = Path(tmp) / "run2.txt"
            mut.write_text("")
            r = run([PY, WV, "--run1", str(r1), "--run2", str(mut), "--dirs", str(dirs),
                     "--run-id-1", run_id])
            ok &= expect("webview delete run2", r.returncode, 1)
            mut.write_text(mutate(r1.read_text(errors="replace"),
                                  swaps=(("MAIN_INIT pid=", "MAIN_INIT pid=9"),)))
            r = run([PY, WV, "--run1", str(mut), "--run2", str(r2), "--dirs", str(dirs),
                     "--run-id-1", run_id])
            ok &= expect("webview tamper INIT pid", r.returncode, 1)
    else:
        print("FAIL  webview archive missing"); ok = False

    # 4) 144749 四参正例；用仅三参的临时表回放 144435 必须失败
    opt = ROOT / "artifacts/optimistic-20261208-144749"
    if (opt / "log.txt").is_file():
        rid = ""
        for line in (opt / "meta.txt").read_text(errors="replace").splitlines():
            pass
        logp = opt / "log.txt"
        pid = ""
        for line in logp.read_text(errors="replace").splitlines():
            if "GUEST_DISPATCH_BINDING_DIED" in line:
                pid = line.split()[2]
                break
        run4 = run([PY, str(ROOT / "scripts/verify_binder_signatures.py"), "--logcat",
                    str(logp), "--run-id", "20261208-144749", "--expect-pid", pid,
                    "--require", "android.app.IServiceConnection#connected"])
        ok &= expect("signature 144749 four-arg positive", run4.returncode, 0)
        with tempfile.TemporaryDirectory() as tmp:
            t = Path(tmp) / "three.txt"
            t.write_text("android.app.IServiceConnection#connected "
                         "(Landroid/content/ComponentName;Landroid/os/IBinder;Z)V name,service,dead\n")
            r = run([PY, str(ROOT / "scripts/verify_binder_signatures.py"), "--logcat",
                     str(logp), "--run-id", "20261208-144749", "--expect-pid", pid,
                     "--table", str(t)])
            ok &= expect("signature drift with three-arg table", r.returncode, 1)
    else:
        print("FAIL  optimistic archive missing", file=sys.stderr)
        ok = False

    # 5) 无 framework 证据时签名对账必须非零
    r = run([PY, str(ROOT / "scripts/verify_binder_signatures.py"),
             "--logcat", str(pre), "--run-id", "20261208-142130"]) if pre.is_file() else None
    if r:
        ok &= expect("signature without framework evidence", r.returncode, 1)
    return 0 if ok else 1


if __name__ == "__main__":
    raise SystemExit(main())
