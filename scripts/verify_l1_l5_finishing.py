#!/usr/bin/env python3
"""L1/L5 acceptance on a dedicated, unlocked API 36 test device with root adbd.

Uses real permission UI and the system Photo Picker. Follow the three on-device
prompts; selecting a different image fails SHA-256 verification. Installs the probe
APKs, resets the container's media grants and writes a test model configuration.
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
import time

ROOT = Path(__file__).resolve().parents[1]
HOST = "com.elegy.container"
GUEST = "com.elegy.guestapp"
EXT = "com.elegy.extsender"
DEBUG = HOST + ".debug.DebugActivity"
FIXTURE = ".GrantProbeActivity"
PROBE = "debug.container.l1l5_probe"
STEP = "debug.container.l1l5_step"
READ_MEDIA = ("READ_MEDIA_IMAGES", "READ_MEDIA_VISUAL_USER_SELECTED")
DIGEST = "ee841fdb82864c0c0ea40e5371c8a95841b4ecce28b19ad7d59fd702c90c2b60"
DOC_FLAGS = 0x08080000
CRASH = re.compile(r"\bVerifyError\b|FATAL EXCEPTION")


def expect(ok, reason):
    if not ok:
        raise RuntimeError(reason)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("serial", nargs="?", help="ADB device serial")
    args = parser.parse_args()
    adb = [os.environ.get("ADB", "adb")] + (["-s", args.serial] if args.serial else [])
    host_apk = ROOT / "host/app/build/outputs/apk/probe/app-probe.apk"
    guest_apk = ROOT / "guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
    ext_apk = ROOT / "tools/extsender/build/outputs/apk/debug/extsender-debug.apk"

    def shell(*argv, data=None, timeout=35):
        return run_adb("shell", "-T", shlex.join(argv), data=data, timeout=timeout)

    def run_adb(*argv, data=None, timeout=35):
        res = subprocess.run([*adb, *argv], input=data, capture_output=True, timeout=timeout)
        stdout = res.stdout.decode(errors="replace").replace("\r", "").strip()
        if res.returncode:
            raise RuntimeError(f"adb {argv[0]} failed: {stdout} {res.stderr.decode(errors='replace')}")
        return stdout

    def prop(name, value):
        shell("setprop", name, value)
        expect(shell("getprop", name) == value, f"property did not apply: {name}")

    def start(component, *extras):
        out = shell("am", "start", "-W", "-f", "0x18000000", "-n", component, *extras)
        expect("Status: ok" in out and not re.search(r"\b(?:Error|Warning):", out), out)

    def debug(run_id, *extras):
        nonce = shell("content", "call", "--uri", "content://" + HOST + ".diag",
                      "--method", "mintLaunchNonce", "--extra", "target:s:" + DEBUG)
        match = re.search(r"nonce=([0-9a-f]{64})", nonce)
        expect(match, "debug launch nonce unavailable")
        start(f"{HOST}/{DEBUG}", "--es", "_c_diag_nonce", match[1], "--es", "run_id", run_id, *extras)

    def permissions_reset():
        for name in READ_MEDIA:
            permission = "android.permission." + name
            shell("pm", "revoke", HOST, permission)
            shell("pm", "clear-permission-flags", HOST, permission, "user-set", "user-fixed")

    expect(shell("getprop", "ro.build.version.sdk") == "36", "requires Android API 36")
    expect(shell("id", "-u") == "0" and shell("am", "get-current-user") == "0",
           "requires root adbd and Android user 0")
    expect(all(p.is_file() for p in (host_apk, guest_apk, ext_apk)),
           "build :host:app:assembleProbe :guest:app:assembleMainappDebug :tools:extsender:assembleDebug first")
    for apk in (host_apk, ext_apk):
        expect("Success" in run_adb("install", "-r", str(apk), timeout=90), f"install failed: {apk.name}")

    run_id = "l1l5" + secrets.token_hex(6)
    model = "CustomModelV2-" + run_id[-8:]
    data = guest_apk.read_bytes()
    sha = hashlib.sha256(data).hexdigest()
    directory = f"/data/user/0/{HOST}"
    path = f"{directory}/files/{run_id}.apk"
    out = ROOT / "artifacts" / run_id
    out.mkdir(parents=True)
    logfile = out / "logcat.txt"
    stamp = shell("date", "+%m-%d %H:%M:%S.000")
    prefix = rf"L1L5 {run_id} "

    def logs():
        text = run_adb("logcat", "-d", "-b", "main", "-b", "system", "-b", "crash",
                       "-v", "threadtime", "-T", stamp)
        if text:
            logfile.write_text(text + "\n", encoding="utf-8")
        return text

    def checked():
        text = logs()
        bad = CRASH.search(text) or re.search(prefix + r"FAIL\b|FAIL run=" + run_id, text)
        expect(not bad, f"device error ({bad[0] if bad else ''}), see {logfile}")
        for payload in re.finditer(prefix + r"URI stage=(result|relay) source=(\w+) bytes=(\d+) "
                                   r"sha256=([0-9a-f]{64})", text):
            expect(payload[3] == "338" and payload[4] == DIGEST,
                   f"wrong test image for {payload[1]}/{payload[2]}, see {logfile}")
        return text

    def wait(pattern, timeout=75):
        pattern = re.compile(pattern, re.M)
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            match = pattern.search(checked())
            if match:
                return match
            time.sleep(0.5)
        raise RuntimeError(f"missing {pattern.pattern}, see {logfile}")

    def fixture(operation):
        start(f"{EXT}/{FIXTURE}", "--es", "run", run_id, "--es", "operation", operation)

    def launch(lap):
        debug(run_id + "-" + lap, "--es", "guest_apk", path, "--es", "guest_apk_sha256", sha,
              "--es", "guest_pkg", GUEST, "--ez", "load_guest", "true",
              "--ez", "launch_guest", "true")

    def setstep(step):
        prop(STEP, step)

    def tidy(fn, *argv):
        try:
            fn(*argv)
        except (OSError, RuntimeError, subprocess.TimeoutExpired) as error:
            print(f"cleanup: {error}", flush=True)

    with ExitStack() as cleanup:
        cleanup.callback(tidy, logs)
        cleanup.callback(tidy, shell, "rm", "-f", path)
        for name, value in ((PROBE, run_id), (STEP, ""), ("debug.container.nonio", "0"),
                            ("debug.container.l3l5_probe", "0")):
            cleanup.callback(tidy, prop, name, shell("getprop", name))
            prop(name, value)
        cleanup.callback(tidy, permissions_reset)
        cleanup.callback(tidy, shell, "am", "force-stop", HOST)
        cleanup.callback(tidy, fixture, "cleanup")
        stage = (
            f"umask 077 && mkdir -p {directory}/files && cat > {path}"
            f" && chown $(stat -c %u:%g {directory}) {path} && chmod 400 {path}"
            f" && restorecon {path}"
        )
        shell("sh", "-c", stage, data=data)
        permissions_reset()
        shell("am", "force-stop", HOST)
        fixture("seed")
        wait(rf"SEEDED run={run_id}$")

        launch("live")
        main = wait(prefix + rf"MAIN task=(\d+) pid=(\d+) proc={re.escape(GUEST)}$")
        main_task, main_pid = map(int, main.groups())
        setstep("warm")
        remote = wait(prefix + r"NORMAL step=warm task=(\d+) flags=([0-9a-f]+) pid=(\d+) proc=\S+:l1probe$")
        remote_task, remote_flags, remote_pid = int(remote[1]), int(remote[2], 16), int(remote[3])
        expect(remote_pid != main_pid and remote_task == main_task and not (remote_flags & DOC_FLAGS),
               "ordinary cross-slot Activity did not share the source task")
        slots = set()
        for pid in (main_pid, remote_pid):
            loaded = wait(rf"SLOT_LOAD pkg={re.escape(GUEST)} slot=(\d+) gen=(\d+) ok=true pid={pid}$")
            slots.add((loaded[1], loaded[2]))
        expect(len({slot for slot, _ in slots}) == 2, "expected two distinct active slots")
        initial_versions = {}
        for slot, gen in slots:
            initial = wait(rf"CONFIG_READBACK slot={slot} gen={gen} version=(\d+) model=.+$")
            initial_versions[slot] = int(initial[1])

        debug(run_id + "-set", "--es", "config_model", model)
        update = wait(rf"CONFIG_SET model={model} version=(\d+) ok=(true|false) targets=(\d+) run_id={run_id}-set$")
        version = int(update[1])
        expect(update[2] == "true" and int(update[3]) == len(slots)
               and all(version > old for old in initial_versions.values()),
               "configuration commit did not advance and cover both slots")
        for slot, gen in slots:
            wait(rf"CONFIG_ACK phase=hot slot={slot} gen={gen} version={version} ok=true$")
            wait(rf"CONFIG_READBACK slot={slot} gen={gen} version={version} model={model}$")
        setstep("model")
        for role, pid in (("main", main_pid), ("remote", remote_pid)):
            wait(prefix + rf"MODEL step=model role={role} build={model} property={model} pid={pid} proc=\S+$")
        print(f"PASS L5 version {version} acknowledged and observed in {len(slots)} live slots", flush=True)

        tasks = {}
        for step, event, mask, data_key in (
            ("always1", "create", DOC_FLAGS, "same"),
            ("always2", "create", DOC_FLAGS, "same"),
            ("into1", "create", 0x80000, "same"),
            ("into2", "new", 0x80000, "same"),
            ("intoOther", "create", 0x80000, "same"),
            ("into3", "create", 0x80000, "different"),
            ("never", "create", 0, "same"),
        ):
            setstep(step)
            result = wait(prefix + rf"DOC step={step} event=(\w+) task=(\d+) flags=([0-9a-f]+)"
                          rf" data=elegy://document/{data_key} pid={remote_pid} proc=\S+:l1probe$")
            expect(result[1] == event and int(result[3], 16) & DOC_FLAGS == mask,
                   f"wrong event or flags for {step}: {result[0]}")
            tasks[step] = int(result[2])
        expect(tasks["never"] == main_task and tasks["into1"] == tasks["into2"]
               and len({main_task, tasks["always1"], tasks["always2"], tasks["into1"],
                        tasks["intoOther"], tasks["into3"]}) == 6,
               f"unexpected real Android task IDs: {tasks}")
        print("PASS L1 document tasks and regular cross-slot route", flush=True)

        print("On the device, tap Don't allow on the container's media permission prompt.", flush=True)
        setstep("deny")
        wait(prefix + r"PERMISSION step=deny req=761 exact=true results=\[-1,-1\]$", 120)

        for source, req in (("provider", None), ("picker", 763)):
            if req is not None:
                print(f"In the system Photo Picker, select {run_id}.png "
                      "(new pink/turquoise checkerboard).", flush=True)
            setstep(source)
            if req is not None:
                wait(prefix + rf"PICKER_START req={req}$")
            sources = ("provider", "mediastore") if source == "provider" else ("picker",)
            for stage_name, pid in (("result", main_pid), ("relay", remote_pid)):
                for kind in sources:
                    wait(prefix + rf"URI stage={stage_name} source={kind} bytes=338 sha256={DIGEST}"
                         rf" readFlag=true pid={pid} proc=\S+$", 120)
        print("PASS L1 provider, MediaStore and Photo Picker bytes match in both slots", flush=True)

        print("On the device, tap Allow all on the container's media permission prompt.", flush=True)
        setstep("allow")
        wait(prefix + r"PERMISSION step=allow req=761 exact=true results=\[0,(?:0|-1)\]$", 120)
        fixture("revoke")
        wait(rf"REVOKED run={run_id}$")
        permissions_reset()
        shell("am", "force-stop", HOST)
        setstep("cold")
        launch("cold")
        cold = wait(prefix + r"COLD permissions=-1,-1 pid=(\d+) proc=\S+$")
        expect(int(cold[1]) not in (main_pid, remote_pid), "cold check used an old slot PID")
        for kind in ("provider", "mediastore", "picker"):
            wait(prefix + rf"URI stage=cold source={kind} denied=(?:SecurityException|FileNotFoundException)"
                 rf" pid={cold[1]} proc=\S+$")
        wait(prefix + r"COLD_DONE$")
        wait(rf"SMOKE END run_id={run_id}-cold$")
        checked()
        print(f"PASS L1/L5 API 36, including cold revoke and zero VerifyError/FATAL EXCEPTION. Logs: {out}")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.TimeoutExpired) as err:
        raise SystemExit(str(err)) from err
