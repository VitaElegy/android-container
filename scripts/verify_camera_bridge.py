#!/usr/bin/env python3
"""Verify standard guest Camera2 and Camera1 APIs on an API 36 device without CAMERA."""
import argparse
from contextlib import ExitStack
import hashlib
import os
import re
import shlex
import subprocess
import time

from verify_sensor_bridge import ACTIVITY, GUEST, PKG, ROOT

PROP = "debug.container.camera"
PROBE_PROP = "debug.container.camera_probe"
PERMISSION = "android.permission.CAMERA"
THREADTIME_PID = re.compile(r"^\S+\s+\S+\s+(\d+)\s+\d+\s")


def check_log(log, run_id, enabled):
    begin = log.find(f"SMOKE BEGIN run_id={run_id} ")
    if begin < 0:
        return False
    log = log[log.rfind("\n", 0, begin) + 1:]
    if re.search(r"\b(?:VerifyError|FATAL EXCEPTION|GUEST_CAMERA_API_FAIL)\b", log):
        raise RuntimeError("guest camera probe or ART failed")
    if f"SMOKE END run_id={run_id}" not in log:
        return False

    mode = "synthetic" if enabled else "platform"
    proof = f"GUEST_CAMERA_API mode={mode} permission=denied ok=true"
    match = next((THREADTIME_PID.match(line) for line in log.splitlines()
                  if line.endswith(proof)), None)
    if not match:
        return False
    pid = match[1]
    local = "\n".join(line for line in log.splitlines()
                      if (m := THREADTIME_PID.match(line)) and m[1] == pid)

    def require(ok, detail):
        if not ok:
            raise RuntimeError(f"mode={mode}: {detail}")

    for adapter, minimum in (("camera", 20), ("sensor", 4), ("audio", 24)):
        sites = re.search(rf"DEX_ADAPT {adapter}_sites_rewritten=(\d+)$", local, re.M)
        require(sites and int(sites[1]) >= minimum, f"{adapter} DEX adaptation missing")
    for entry in ("CameraManager.getCameraIdList", "CameraManager.getCameraCharacteristics",
                  "CameraManager.openCamera", "Camera.open", "Camera.open(int)"):
        require(f"CAMERA_API entry={entry} mode={mode}" in local, f"{entry} dispatch missing")

    if enabled:
        camera2 = re.findall(r"GUEST_CAMERA2 close=(session|device) frames=(\d+) "
                             r"format=YUV_420_888 pattern=ok ts=elapsed_realtime late=0$", local, re.M)
        require({name for name, frames in camera2 if int(frames) >= 3} == {"device", "session"},
                "Camera2 YUV, timestamps or close checks missing")
        camera1 = re.findall(r"GUEST_CAMERA1 buffered=(true|false) frames=(\d+) format=NV21 "
                             r"pattern=ok jpeg=(\d+) size=320x240 late_stop=0 late_release=0$", local, re.M)
        require({buffered for buffered, frames, size in camera1 if int(frames) >= 3 and int(size) > 4}
                == {"true", "false"}, "Camera1 NV21, JPEG or lifecycle checks missing")
    else:
        require(not re.search(r"(?:CAMERA_API .*mode=synthetic|GUEST_CAMERA[12] )", local),
                "synthetic camera path ran in platform mode")
        require(re.search(r"GUEST_CAMERA_PLATFORM ids=[1-9]\d* "
                          r"camera2=(?:\w+Exception|error_\d+|disconnected) "
                          r"camera1=\w+Exception indexed=\w+Exception$", local, re.M),
                "missing platform enumeration or permission denial")
    return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", nargs="?", help="ADB device serial")
    parser.add_argument("--probe", action="store_true",
                        help="test the non-debuggable probe APK (requires already-root adbd)")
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

    def setprop(prop, value):
        run("shell", f"setprop {prop} {shlex.quote(value)}")
        if run("shell", "getprop", prop) != value:
            raise RuntimeError(f"{prop} failed readback")

    def permission_granted():
        package = run("shell", "dumpsys", "package", PKG)
        user = re.search(r"^\s*User 0:.*?(?=^\s*User \d+:|\Z)", package, re.M | re.S)
        if not user:
            raise RuntimeError(f"Cannot read user 0 permission state for {PKG}")
        return bool(re.search(rf"{re.escape(PERMISSION)}:\s+granted=true\b", user[0]))

    if run("shell", "getprop", "ro.build.version.sdk") != "36" or (
            run("shell", "am", "get-current-user") != "0"):
        raise RuntimeError("requires an API 36 device with user 0 active")
    if args.probe and run("shell", "id", "-u") != "0":
        raise RuntimeError("--probe requires an already-root adbd for APK staging")
    if not host.is_file() or not GUEST.is_file():
        raise RuntimeError(f"build :host:app:assemble{variant.title()} :guest:app:assembleMainappDebug first")
    run("install", "-r", str(host), timeout=60)

    data = GUEST.read_bytes()
    digest = hashlib.sha256(data).hexdigest()
    token = f"camera-{time.time_ns()}"
    out = ROOT / "artifacts" / token
    out.mkdir(parents=True)
    appdir = f"/data/user/0/{PKG}"
    source = f"files/{token}.apk"
    target = f"{appdir}/{source}"
    stage = (f"cd {appdir} && umask 077 && mkdir -p files && cat > {source}"
             f" && chmod 400 {source}")
    cleanup = f"rm -f {target}"
    if args.probe:
        stage += f" && chown $(stat -c %u:%g {appdir}) {source} && restorecon {target}"
    else:
        stage = f"run-as {PKG} sh -c {shlex.quote(stage)}"
        cleanup = f"run-as {PKG} {cleanup}"

    with ExitStack() as restore:
        restore.callback(run, "shell", cleanup)
        if permission_granted():
            restore.callback(run, "shell", "pm", "grant", "--user", "0", PKG, PERMISSION)
            run("shell", "pm", "revoke", "--user", "0", PKG, PERMISSION)
        if permission_granted():
            raise RuntimeError("CAMERA must be denied for both probe modes")
        for prop in (PROP, PROBE_PROP):
            restore.callback(setprop, prop, run("shell", "getprop", prop))
        restore.callback(run, "shell", "am", "force-stop", PKG)

        run("shell", "-T", stage, data=data)
        setprop(PROBE_PROP, "1")
        for enabled in (True, False):
            flag = "1" if enabled else "0"
            run_id = f"{token}-{flag}"
            run("shell", "am", "force-stop", PKG)
            setprop(PROP, flag)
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
            deadline = time.monotonic() + 45
            logfile = out / f"mode-{flag}.log"
            try:
                while True:
                    log = run("logcat", "-d", "-v", "threadtime", "-T", since, "-s",
                              "Container:I", "GuestApp:I", "AndroidRuntime:E")
                    logfile.write_text(log + "\n", encoding="utf-8")
                    if check_log(log, run_id, enabled):
                        print(f"PASS {PROP}={flag} (CAMERA denied)")
                        break
                    if time.monotonic() >= deadline:
                        raise RuntimeError("timed out waiting for guest and smoke results")
                    time.sleep(0.5)
            except RuntimeError as e:
                raise RuntimeError(f"{e}. See {logfile}") from e
    print(f"Logs: {out}")


if __name__ == "__main__":
    main()
