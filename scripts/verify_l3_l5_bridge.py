#!/usr/bin/env python3
"""Exercise L3/L5 guest API bridges, restart stability and isolation on API 36."""

import argparse
from contextlib import ExitStack
import hashlib
import os
import re
import shlex
import subprocess
import time

from verify_sensor_bridge import ACTIVITY, GUEST, PKG, ROOT

PROFILE_ACTIVITY = PKG + ".debug.LocationProfileActivity"
SECOND = ROOT / "guest/app/build/outputs/apk/secondapp/debug/app-secondapp-debug.apk"
PACKAGES = ("com.elegy.guestapp", "com.elegy.guestapp2")
PROBE = "debug.container.l3l5_probe"
IDENTITY = "debug.container.identity"
POLICY = "debug.container.policy"
THREAD_PID = re.compile(r"^\S+\s+\S+\s+(\d+)\s+\d+\s")
FAILURE = re.compile(r"\b(?:VerifyError|FATAL EXCEPTION|GUEST_L3L5_API_FAIL)\b")


def check_log(log, run_id, pkg, enabled):
    begin = log.find(f"SMOKE BEGIN run_id={run_id} ")
    if begin < 0:
        return None
    log = log[log.rfind("\n", 0, begin) + 1:]
    if FAILURE.search(log):
        raise RuntimeError("guest probe or ART failed")
    if f"SMOKE END run_id={run_id}" not in log:
        return None
    marker = f"GUEST_L3L5_API pkg={pkg} ok=true"
    pid = next((m[1] for line in log.splitlines()
                if line.endswith(marker) and (m := THREAD_PID.match(line))), None)
    if pid is None:
        return None

    local = "\n".join(line for line in log.splitlines()
                      if (m := THREAD_PID.match(line)) and m[1] == pid)
    if not re.search(rf"POLICY_DETACH {re.escape(pkg)}\|[^|]+\|"
                     r"com\.elegy\.guestapp\.MainActivity instances=0 released$", local, re.M):
        return None
    for adapter, minimum in (("sensor", 4), ("audio", 24), ("camera", 20),
                             ("policy", 3), ("identity", 4)):
        sites = re.search(rf"DEX_ADAPT {adapter}_sites_rewritten=(\d+)$", local, re.M)
        if not sites or int(sites[1]) < minimum:
            raise RuntimeError(f"{adapter} DEX adaptation missing")
    for proof in (
        r"GUEST_L3_POLICY before=60 during=1060 after=60 reflection=ok geocoder=policy_and_platform location=consistent$",
        r"GUEST_L5_PROPS keys=6 legacy_long=[0-5] ok=true$",
        r"CONFIG_RECEIPT .*version=[1-9]\d* .*applied=true ",
        r"POLICY_GEOCODER mode=policy$",
        r"POLICY_GEOCODER mode=platform$",
    ):
        if not re.search(proof, local, re.M):
            raise RuntimeError(f"missing proof {proof}")
    if enabled:
        drm = re.search(r"GUEST_L5_DRM mode=virtual bytes=32 sha256=([0-9a-f]{64}) ok=true$", local, re.M)
        if drm is None:
            raise RuntimeError("missing virtual MediaDrm ID")
        return drm[1]
    if not re.search(r"GUEST_L5_DRM mode=platform bytes=\w+ string=\w+ ok=true$", local, re.M):
        raise RuntimeError("missing MediaDrm platform comparison")
    return "platform"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", nargs="?", help="ADB device serial")
    parser.add_argument("--probe", action="store_true", help="use the non-debuggable host with root adbd")
    args = parser.parse_args()
    adb = [os.environ.get("ADB", "adb")] + (["-s", args.serial] if args.serial else [])
    variant = "probe" if args.probe else "debug"
    host = ROOT / f"host/app/build/outputs/apk/{variant}/app-{variant}.apk"

    def run(*command, data=None, timeout=30):
        result = subprocess.run([*adb, *command], capture_output=True, input=data, timeout=timeout)
        out = result.stdout.decode(errors="replace").replace("\r", "").strip()
        if result.returncode:
            raise RuntimeError(f"adb {command[0]} failed: {out} {result.stderr.decode(errors='replace')}")
        return out

    def setprop(prop, value):
        run("shell", f"setprop {prop} {shlex.quote(value)}")
        if run("shell", "getprop", prop) != value:
            raise RuntimeError(f"{prop} readback failed")

    def start(target, *extras):
        response = run("shell", "content", "call", "--uri", "content://com.elegy.container.diag",
                       "--method", "mintLaunchNonce", "--extra", f"target:s:{target}")
        nonce = re.search(r"nonce=([0-9a-f]{64})", response)
        if not nonce:
            raise RuntimeError(f"launch nonce unavailable for {target}")
        result = run("shell", "am", "start", "-W", "-n", f"{PKG}/{target}",
                     "--es", "_c_diag_nonce", nonce[1], *extras)
        if "Status: ok" not in result:
            raise RuntimeError(result)

    if run("shell", "getprop", "ro.build.version.sdk") != "36" or (
            run("shell", "am", "get-current-user") != "0"):
        raise RuntimeError("requires an API 36 device with user 0 active")
    if args.probe and run("shell", "id", "-u") != "0":
        raise RuntimeError("--probe requires already-root adbd for APK staging")
    if not all(apk.is_file() for apk in (host, GUEST, SECOND)):
        raise RuntimeError(f"build :host:app:assemble{variant.title()} "
                           ":guest:app:assembleMainappDebug :guest:app:assembleSecondappDebug first")
    run("install", "-r", str(host), timeout=60)

    token = f"l3l5-{time.time_ns()}"
    out = ROOT / "artifacts" / token
    out.mkdir(parents=True)
    appdir = f"/data/user/0/{PKG}"

    def collect(since, *tags):
        return run("logcat", "-d", "-v", "threadtime", "-T", since, "-s", *tags)

    def stamp():
        return run("shell", "date '+%m-%d %H:%M:%S.000'")

    def profile(action, pkg):
        since = stamp()
        run_id = f"{token}-profile-{pkg}-{action}"
        extras = ("--ef", "speed_mps", "0") if action == "set" else ()
        start(PROFILE_ACTIVITY, "--es", "profile_pkg", pkg, "--es", "action", action,
              "--es", "run_id", run_id, *extras)
        result_re = re.compile(
            rf"SMOKE LOCPROFILE get pkg={re.escape(pkg)} ok=true found=(true|false).* run_id={run_id}$",
            re.M)
        status_re = re.compile(rf"SMOKE LOCPROFILE STATUS action={action} pkg={re.escape(pkg)} ok=(true|false)$",
                               re.M)
        deadline = time.monotonic() + 15
        while time.monotonic() < deadline:
            log = collect(since, "Container:I", "AndroidRuntime:E")
            if FAILURE.search(log):
                raise RuntimeError(f"profile {action} crashed for {pkg}")
            statuses = list(status_re.finditer(log))
            if statuses and statuses[-1][1] == "false":
                raise RuntimeError(f"profile {action} failed for {pkg}")
            if action == "get":
                result = result_re.search(log)
                if result:
                    return result[1] == "true"
            elif statuses:
                return True
            time.sleep(0.25)
        raise RuntimeError(f"profile {action} timed out for {pkg}")

    with ExitStack() as cleanup:
        staged = {}
        for index, (pkg, apk) in enumerate(zip(PACKAGES, (GUEST, SECOND))):
            path = f"files/{token}-{index}.apk"
            target = f"{appdir}/{path}"
            data = apk.read_bytes()
            stage = f"cd {appdir} && umask 077 && mkdir -p files && cat > {path} && chmod 400 {path}"
            remove = f"rm -f {target} && test ! -e {target}"
            if args.probe:
                stage += f" && chown $(stat -c %u:%g {appdir}) {path} && restorecon {target}"
            else:
                stage = f"run-as {PKG} sh -c {shlex.quote(stage)}"
                remove = f"run-as {PKG} sh -c {shlex.quote(remove)}"
            cleanup.callback(run, "shell", remove)
            run("shell", "-T", stage, data=data)
            staged[pkg] = (target, hashlib.sha256(data).hexdigest())

        for prop, value in ((PROBE, "1"), (POLICY, "0"), ("debug.container.nonio", "0"), (IDENTITY, "1")):
            cleanup.callback(setprop, prop, run("shell", "getprop", prop))
            setprop(prop, value)
        cleanup.callback(run, "shell", "am", "force-stop", PKG)
        results = {}
        created_profiles = set()
        for index, (pkg, enabled) in enumerate(((PACKAGES[0], True), (PACKAGES[0], True),
                                                (PACKAGES[1], True), (PACKAGES[0], False))):
            run_id = f"{token}-{index}"
            target, digest = staged[pkg]
            run("shell", "am", "force-stop", PKG)
            setprop(IDENTITY, "1" if enabled else "0")
            # :hs keeps the profile in memory, so force-stop requires a fresh profile.
            if not profile("get", pkg):
                if pkg not in created_profiles:
                    cleanup.callback(profile, "clear", pkg)
                    created_profiles.add(pkg)
                profile("set", pkg)
            since = stamp()
            start(ACTIVITY, "--es", "run_id", run_id, "--es", "guest_apk", target,
                  "--es", "guest_apk_sha256", digest, "--es", "guest_pkg", pkg,
                  "--ez", "load_guest", "true", "--ez", "launch_guest", "true")
            log_file = out / f"{index}-{pkg}.log"
            deadline = time.monotonic() + 70
            try:
                while time.monotonic() < deadline:
                    log = collect(since, "Container:I", "GuestApp:I", "AndroidRuntime:E")
                    log_file.write_text(log + "\n", encoding="utf-8")
                    proof = check_log(log, run_id, pkg, enabled)
                    if proof is not None:
                        results[index] = proof
                        print(f"PASS {pkg} identity={'1' if enabled else '0'} run={index}")
                        break
                    time.sleep(0.5)
                else:
                    raise RuntimeError("timed out awaiting guest completion and Activity detach")
            except RuntimeError as error:
                raise RuntimeError(f"{error}. See {log_file}") from error

        if results[0] != results[1] or results[0] == results[2]:
            raise RuntimeError(f"MediaDrm ID restart stability or package isolation failed. See {out}")

    print(f"PASS L3/L5 API 36. Logs: {out}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
        raise SystemExit(str(error)) from error
