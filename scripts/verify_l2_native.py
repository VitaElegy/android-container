#!/usr/bin/env python3
"""Build, install and run the L2 native acceptance on an unlocked API 36 arm64 device.

Default host variant is debug for run-as staging on stock devices. --probe
uses the non-debuggable host and requires already-root adbd for staging only.
Both variants run the guest probe under the app UID, never as root.
"""

import argparse
from contextlib import ExitStack
import hashlib
import os
from pathlib import Path
import re
import secrets
import shlex
import subprocess
import tempfile
import time
import zipfile

from verify_native import check as check_elf

ROOT = Path(__file__).resolve().parents[1]
HOST = "com.elegy.container"
GUEST = "com.elegy.guestapp"
DEBUG = HOST + ".debug.DebugActivity"
RUN = "debug.container.l2_run"
SECCOMP = "debug.container.seccomp"
CALLS = ("openat", "newfstatat", "faccessat", "readlinkat", "statx", "boundary")
CHECKS = ("proc", "soname", "dlopen", "ext", "fd", "offset",
          "fixture", "libc", "invalid", "relative")


def expect(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def check_apks(host_apk, guest_apk):
    with tempfile.TemporaryDirectory(prefix="container-l2-elf-") as temp:
        for apk, names in (
            (host_apk, ("libcontainer_native.so",)),
            (guest_apk, ("libguestnative.so", "libguest_l2_aux.so")),
        ):
            with zipfile.ZipFile(apk) as archive:
                for name in names:
                    path = Path(temp) / name
                    path.write_bytes(archive.read(f"lib/arm64-v8a/{name}"))
                    errors = check_elf(str(path))
                    expect(not errors, "\n".join(errors))


def check_result(message, enabled):
    values = dict(re.findall(r"\b(\w+)=(-?\d+)\b", message))
    expect(all(k in values for k in (*CHECKS, *CALLS, "pid", "uid", "phdr_leaks")),
           f"incomplete native report: {message}")
    result = {key: int(value) for key, value in values.items()}
    expect(result["uid"] >= 10000, f"not running under an app UID: {message}")
    expect(all(result[k] == 1 for k in CHECKS) and result["phdr_leaks"] == 0,
           f"proc/linker/fixture or EFAULT regression: {message}")
    expect(all(result[k] == 0 if enabled else result[k] in (-2, -13) for k in CALLS),
           f"incorrect raw svc results with seccomp {'on' if enabled else 'off'}: {message}")
    return result["pid"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", nargs="?", help="ADB device serial")
    parser.add_argument("--probe", action="store_true", help="use the non-debuggable host APK")
    parser.add_argument("--skip-build", action="store_true", help="reuse existing APKs")
    args = parser.parse_args()
    adb = [os.environ.get("ADB", "adb")] + (["-s", args.serial] if args.serial else [])
    variant = "probe" if args.probe else "debug"
    host_apk = ROOT / f"host/app/build/outputs/apk/{variant}/app-{variant}.apk"
    guest_apk = ROOT / "guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"

    def run_adb(*argv, data=None, timeout=35):
        proc = subprocess.run([*adb, *argv], input=data, capture_output=True, timeout=timeout)
        out = proc.stdout.decode(errors="replace").replace("\r", "").strip()
        expect(proc.returncode == 0,
               f"adb {argv[0]} failed: {out} {proc.stderr.decode(errors='replace')}")
        return out

    def shell(*argv, data=None, timeout=35):
        return run_adb("shell", "-T", shlex.join(argv), data=data, timeout=timeout)

    def prop(name, value):
        shell("setprop", name, value)
        expect(shell("getprop", name) == value, f"property did not apply: {name}")

    expect(shell("getprop", "ro.build.version.sdk") == "36"
           and "arm64-v8a" in shell("getprop", "ro.product.cpu.abilist64").split(",")
           and shell("am", "get-current-user") == "0", "requires API 36 arm64, Android user 0")
    if args.probe:
        expect(shell("id", "-u") == "0", "--probe requires already-root adbd for staging")

    if not args.skip_build:
        subprocess.run([os.environ.get("GRADLE", "gradle"), f":host:app:assemble{variant.title()}",
                        ":guest:app:assembleMainappDebug"], cwd=ROOT, check=True, timeout=900)
    expect(host_apk.is_file() and guest_apk.is_file(), "missing host or guest APK; build without --skip-build")
    check_apks(host_apk, guest_apk)
    expect("Success" in run_adb("install", "-r", str(host_apk), timeout=90), "host APK install failed")

    run = "l2" + secrets.token_hex(6)
    out_dir = ROOT / "artifacts" / run
    out_dir.mkdir(parents=True)
    print(f"Logs: {out_dir}", flush=True)
    filename = run + ".apk"
    appdir = f"/data/user/0/{HOST}"
    stage = f"{appdir}/files/{filename}"
    guest_bytes = guest_apk.read_bytes()
    sha = hashlib.sha256(guest_bytes).hexdigest()
    app_shell = () if args.probe else ("run-as", HOST)

    def tidy(fn, *params):
        try:
            fn(*params)
        except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
            print(f"Cleanup failed: {error}", flush=True)

    with ExitStack() as cleanup:
        cleanup.callback(tidy, prop, RUN, shell("getprop", RUN))
        cleanup.callback(tidy, prop, SECCOMP, shell("getprop", SECCOMP))
        cleanup.callback(tidy, shell, *app_shell, "rm", "-f", stage)
        cleanup.callback(tidy, shell, "am", "force-stop", HOST)
        shell(*app_shell, "mkdir", "-p", f"{appdir}/files")
        # -T leaves stdin binary. Data never traverses a shell argument or external storage.
        shell(*app_shell, "sh", "-c", 'umask 077; cat > "$1" && chmod 400 "$1"',
              "l2-stage", stage, data=guest_bytes, timeout=60)
        if args.probe:
            owner = shell("stat", "-c", "%u:%g", appdir)
            expect(re.fullmatch(r"\d+:\d+", owner), f"invalid app data owner: {owner}")
            shell("chown", owner, stage)
            shell("restorecon", stage)

        pids = []
        for enabled in (False, True):
            mode = "on" if enabled else "off"
            token = f"{run}-{mode}"
            shell("am", "force-stop", HOST)
            prop(SECCOMP, "1" if enabled else "0")
            prop(RUN, token)
            stamp = shell("date", "+%m-%d %H:%M:%S.000")
            nonce = shell("content", "call", "--uri", f"content://{HOST}.diag",
                          "--method", "mintLaunchNonce", "--extra", f"target:s:{DEBUG}")
            match = re.search(r"nonce=([0-9a-f]{64})", nonce)
            expect(match, f"debug launch nonce unavailable: {nonce}")
            launch = shell("am", "start", "-W", "-f", "0x18000000", "-n", f"{HOST}/{DEBUG}",
                           "--es", "_c_diag_nonce", match[1], "--es", "run_id", token,
                           "--es", "guest_apk", stage, "--es", "guest_apk_sha256", sha,
                           "--es", "guest_pkg", GUEST, "--ez", "load_guest", "true",
                           "--ez", "launch_guest", "true", timeout=60)
            expect("Status: ok" in launch, launch)

            logfile = out_dir / f"{mode}.log"
            prefix = f"L2_NATIVE {token} "
            deadline = time.monotonic() + 75
            while time.monotonic() < deadline:
                logs = run_adb("logcat", "-d", "-b", "main", "-b", "system", "-b", "crash",
                               "-v", "threadtime", "-T", stamp, "-s", "Container:I",
                               "ContainerNative:I", "GuestApp:I", "AndroidRuntime:E", "libc:F")
                logfile.write_text(logs + "\n", encoding="utf-8")
                expect(prefix + "FAIL" not in logs, f"guest probe raised an exception, see {logfile}")
                found = re.search(re.escape(prefix) + r"([^\n]+)", logs)
                if found:
                    pid = check_result(found[1].strip(), enabled)
                    statuses = re.findall(rf"^\S+\s+\S+\s+{pid}\s+\d+\s+\S\s+"
                                          r"ContainerNative:\s+L2_SECCOMP (.+)$", logs, re.M)
                    expect(statuses == (["trap=ok errno=0"] if enabled else []),
                           f"incorrect slot seccomp install state {statuses}, see {logfile}")
                    crash = re.search(rf"^\S+\s+\S+\s+{pid}\s+\d+.*"
                                      r"(?:FATAL EXCEPTION|Fatal signal)", logs, re.M)
                    expect(not crash, f"guest slot crashed, see {logfile}")
                    pids.append(pid)
                    print(f"PASS {mode} {found[1].strip()}", flush=True)
                    break
                time.sleep(0.5)
            else:
                raise RuntimeError(f"no guest probe result for {mode}; see {logfile}")
        expect(pids[0] != pids[1], "on/off runs did not use distinct cold slot processes")
    print("PASS L2 native API 36")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, KeyError, subprocess.SubprocessError, zipfile.BadZipFile) as error:
        raise SystemExit(str(error)) from error
