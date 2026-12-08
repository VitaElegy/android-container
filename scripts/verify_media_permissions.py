#!/usr/bin/env python3
"""G2.5 媒体权限三态 + Picker 可见性 + 撤权重启（设备门禁）。"""

import hashlib
import shutil
import subprocess
import sys
import time
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ADB = str(Path.home() / "Library/Android/sdk/platform-tools/adb")
PKG = "com.elegy.container"
ACT = f"{PKG}/.debug.DebugActivity"
TARGET = "com.elegy.container.debug.DebugActivity"
APK = ROOT / "host/app/build/outputs/apk/probe/app-probe.apk"
GUEST = ROOT / "guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"


def run(args, **kw):
    return subprocess.run(args, capture_output=True, text=True, **kw)


def main() -> int:
    serial = sys.argv[1] if len(sys.argv) > 1 else ""
    adb = [ADB] + (["-s", serial] if serial else [])
    ts = datetime.now().strftime("%Y%m%d-%H%M%S")
    out = ROOT / "artifacts" / f"media-perms-{ts}"
    out.mkdir(parents=True, exist_ok=True)
    sha = hashlib.sha256(GUEST.read_bytes()).hexdigest()
    (out / "meta.txt").write_text(
        f"gate=media-perms\ngit_commit={run(['git','-C',str(ROOT),'rev-parse','HEAD']).stdout.strip()}\n"
        f"apk_sha256={hashlib.sha256(APK.read_bytes()).hexdigest()}\n"
        f"guest_sha256={sha}\ndevice_serial={serial or 'default'}\n")
    shutil.copy(APK, out / "installed-probe.apk")
    shutil.copy(GUEST, out / "installed-guest.apk")

    if run(adb + ["install", "-r", "-d", str(APK)]).returncode != 0:
        print("FAIL install"); return 1
    run(adb + ["shell", "pm", "clear", PKG])
    run(adb + ["push", str(GUEST), "/data/local/tmp/g1.apk"])
    stage = run(adb + ["shell",
        f"mkdir -p /data/data/{PKG}/files; cp /data/local/tmp/g1.apk /data/data/{PKG}/files/guest.apk; "
        f"chown $(stat -c %u:%g /data/data/{PKG}) /data/data/{PKG}/files/guest.apk; "
        f"chmod 400 /data/data/{PKG}/files/guest.apk; restorecon /data/data/{PKG}/files/guest.apk"])
    if stage.returncode != 0:
        print("FAIL stage", stage.stderr); return 1

    def perm(action, name):
        run(adb + ["shell", "pm", action, PKG, f"android.permission.{name}"])

    def mint():
        r = run(adb + ["shell", "content", "call", "--uri",
                       "content://com.elegy.container.diag", "--method", "mintLaunchNonce",
                       "--extra", f"target:s:{TARGET}"])
        import re as _re
        m = _re.search(r"nonce=([0-9a-f]{64})", r.stdout)
        return m.group(1) if m else None

    def launch(tag):
        run(adb + ["shell", "am", "force-stop", PKG])
        nonce = mint()
        if not nonce:
            print(f"FAIL nonce {tag}"); return ""
        run(adb + ["logcat", "-c"])
        rid = f"{ts}-{tag}"
        a = run(adb + ["shell", "am", "start", "-W", "-n", ACT,
                       "--es", "guest_apk", f"/data/data/{PKG}/files/guest.apk",
                       "--es", "guest_apk_sha256", sha, "--es", "guest_pkg", "com.elegy.guestapp",
                       "--ez", "load_guest", "true", "--ez", "launch_guest", "true",
                       "--es", "run_id", rid, "--es", "_c_diag_nonce", nonce])
        if a.returncode != 0 or "Status: ok" not in a.stdout:
            print(f"FAIL launch {tag}"); return ""
        time.sleep(12)
        log = run(adb + ["logcat", "-d", "-s", "Container:I", "GuestApp:I", "AndroidRuntime:E"])
        text = log.stdout
        (out / f"{tag}.log").write_text(text)
        crash = run(adb + ["logcat", "-d", "-b", "crash"])
        (out / f"crash-{tag}.txt").write_text(crash.stdout)
        if f"SMOKE BEGIN run_id={rid}" not in text:
            print(f"FAIL {tag}: no SMOKE BEGIN"); return ""
        if "GUEST_LOAD start pkg=com.elegy.guestapp" not in text:
            print(f"FAIL {tag}: no load receipt"); return ""
        if "FATAL EXCEPTION" in crash.stdout:
            print(f"FAIL {tag}: fatal"); return ""
        return text

    checks = []

    import re as _re

    def expect(name, text, needle):
        ok = needle if isinstance(needle, bool) else (needle in text)
        print(f"{'PASS' if ok else 'FAIL'}  {name}")
        checks.append(ok)

    def expect_re(name, text, pattern):
        ok = _re.search(pattern, text) is not None
        print(f"{'PASS' if ok else 'FAIL'}  {name}")
        checks.append(ok)

    perm("revoke", "READ_MEDIA_IMAGES"); perm("revoke", "READ_MEDIA_VISUAL_USER_SELECTED")
    t = launch("denied")
    expect("denied: img", t, "GUEST_MEDIA img=denied")
    expect("denied: vis denied", t, "vis=denied")
    expect("denied: picker resolved", t,
           "picker=com.android.providers.media.module/")
    expect("denied: query filtered", t, "err=none")
    expect("denied: no media read", t, "read=-1")
    expect("denied: no FAIL", "GUEST_MEDIA_FAIL" not in t, True)

    perm("revoke", "READ_MEDIA_IMAGES"); perm("grant", "READ_MEDIA_VISUAL_USER_SELECTED")
    t = launch("partial")
    expect("partial: img denied", t, "GUEST_MEDIA img=denied")
    expect("partial: vis granted", t, "vis=granted")
    expect("partial: query 0", t, "query=0")

    perm("grant", "READ_MEDIA_IMAGES")
    t = launch("granted")
    expect("granted: img", t, "GUEST_MEDIA img=granted")
    expect("granted: query rows", t, "query=1")
    expect("granted: no error", t, "err=none")
    expect_re("granted: positive bytes", t, r"read=[1-9][0-9]*")

    perm("revoke", "READ_MEDIA_IMAGES")
    t = launch("revoked")
    expect("revoked+restart: img denied", t, "GUEST_MEDIA img=denied")
    expect("revoked+restart: vis kept", t, "vis=granted")
    expect("revoked+restart: query 0", t, "query=0")

    (out / "assert.txt").write_text("\n".join(str(x) for x in checks))
    rc = 0 if all(checks) else 1
    with (out / "meta.txt").open("a") as f:
        f.write(f"exit={rc}\n")
    print(f"artifacts={out}")
    return rc


if __name__ == "__main__":
    raise SystemExit(main())
