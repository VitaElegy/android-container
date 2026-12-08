#!/usr/bin/env python3
"""API 36 device gate for the guest's ordinary SensorManager calls."""
import argparse
import hashlib
import os
from pathlib import Path
import re
import shlex
import subprocess
import time

ROOT = Path(__file__).resolve().parents[1]
PKG = "com.elegy.container"
ACTIVITY = PKG + ".debug.DebugActivity"
PROP = "debug.container.sensor"
GUEST = ROOT / "guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
RESULT = re.compile(
    r"^\S+\s+\S+\s+(\d+)\s+\d+ .*GUEST_SENSOR_API path=(default|handler) "
    r"accepted=true samples=(\d+) patterned=(\d+) event_checks=true late=0$", re.M
)


def check_log(log, run_id, enabled):
    begin = log.find(f"SMOKE BEGIN run_id={run_id} ")
    if begin < 0:
        return False
    # Keep the complete first line so the threadtime format remains parseable.
    log = log[log.rfind("\n", 0, begin) + 1:]
    results = {path: (pid, int(samples), int(patterned))
               for pid, path, samples, patterned in RESULT.findall(log)}
    if set(results) != {"default", "handler"}:
        return False
    pid = results["default"][0]
    adapted = re.search(
        rf"^\S+\s+\S+\s+{pid}\s+\d+ .*DEX_ADAPT sensor_sites_rewritten=([0-9]+)$", log, re.M
    )
    if not adapted or int(adapted[1]) < 4 or re.search(r"\b(?:VerifyError|FATAL EXCEPTION)\b", log):
        return False
    for proc, count, pattern in results.values():
        if proc != pid or (enabled and (count < 3 or pattern != count)):
            return False
        if not enabled and (count < 1 or pattern != 0):
            return False
    return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", nargs="?", help="ADB device serial")
    parser.add_argument("--probe", action="store_true",
                        help="test the non-debuggable probe APK (device already running root adbd)")
    args = parser.parse_args()
    adb = [os.environ.get("ADB", "adb")] + (["-s", args.serial] if args.serial else [])
    variant = "probe" if args.probe else "debug"
    host = ROOT / f"host/app/build/outputs/apk/{variant}/app-{variant}.apk"

    def run(*command, data=None, timeout=30):
        result = subprocess.run([*adb, *command], capture_output=True, input=data, timeout=timeout)
        out = result.stdout.decode(errors="replace").replace("\r", "")
        if result.returncode:
            raise RuntimeError(f"adb {command[0]} failed: {out}{result.stderr.decode(errors='replace')}")
        return out.strip()

    api = run("shell", "getprop", "ro.build.version.sdk")
    if api != "36" or run("shell", "am", "get-current-user") != "0":
        raise RuntimeError("requires an API 36 device with user 0 active")
    if args.probe and run("shell", "id", "-u") != "0":
        raise RuntimeError("--probe requires an already-root adbd for APK staging; omit it for run-as")
    if not host.is_file() or not GUEST.is_file():
        raise RuntimeError(f"build :host:app:assemble{variant.title()} :guest:app:assembleMainappDebug first")

    run("install", "-r", str(host), timeout=60)
    data = GUEST.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    original = run("shell", "getprop", PROP)
    token = f"sensor-{time.time_ns()}"
    source = f"files/{token}.apk"
    appdir = f"/data/user/0/{PKG}"
    target = f"{appdir}/{source}"
    # Keep logcat intact and save only the window for this run.
    out = ROOT / "artifacts" / token
    out.mkdir(parents=True)
    stage = (f"cd {appdir} && umask 077 && mkdir -p files && cat > {source}"
             f" && chmod 400 {source}")
    cleanup = f"rm -f {target}"
    if args.probe:
        stage += f" && chown $(stat -c %u:%g {appdir}) {source} && restorecon {target}"
    else:
        stage = f"run-as {PKG} sh -c {shlex.quote(stage)}"
        cleanup = f"run-as {PKG} {cleanup}"

    try:
        run("shell", "-T", stage, data=data)
        for enabled in (True, False):
            flag = "1" if enabled else "0"
            run_id = f"{token}-{flag}"
            run("shell", "am", "force-stop", PKG)
            run("shell", "setprop", PROP, flag)
            if run("shell", "getprop", PROP) != flag:
                raise RuntimeError(f"{PROP} failed readback")
            nonce = run("shell", "content", "call", "--uri", "content://com.elegy.container.diag",
                        "--method", "mintLaunchNonce", "--extra", f"target:s:{ACTIVITY}")
            match = re.search(r"nonce=([0-9a-f]{64})", nonce)
            if not match:
                raise RuntimeError("DebugActivity launch nonce unavailable")
            since = run("shell", "date '+%m-%d %H:%M:%S.000'")
            launch = run("shell", "am", "start", "-W", "-n", f"{PKG}/{ACTIVITY}",
                         "--es", "_c_diag_nonce", match[1], "--es", "run_id", run_id,
                         "--es", "guest_apk", target, "--es", "guest_apk_sha256", digest,
                         "--es", "guest_pkg", "com.elegy.guestapp",
                         "--ez", "load_guest", "true", "--ez", "launch_guest", "true")
            if "Status: ok" not in launch:
                raise RuntimeError(launch)
            deadline = time.monotonic() + 30
            while True:
                log = run("logcat", "-d", "-v", "threadtime", "-T", since, "-s",
                          "Container:I", "GuestApp:I", "AndroidRuntime:E")
                (out / f"mode-{flag}.log").write_text(log + "\n", encoding="utf-8")
                if check_log(log, run_id, enabled):
                    print(f"PASS mode={flag} default and handler samples, timestamps and cancellation")
                    break
                if time.monotonic() >= deadline:
                    raise RuntimeError(f"mode={flag} failed; see {out}")
                time.sleep(0.5)
    finally:
        try:
            run("shell", "am", "force-stop", PKG)
        finally:
            try:
                run("shell", f"setprop {PROP} {shlex.quote(original)}")
            finally:
                run("shell", cleanup)
    print(f"Logs: {out}")


if __name__ == "__main__":
    main()
