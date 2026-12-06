#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""严格按子 PID 关联 FORTIFY fatal、tombstone、返回地址符号化。"""
import glob, os, re, shutil, subprocess, sys

fortify, crash, root, apk = sys.argv[1:5]
txt = open(fortify, errors="replace").read()
crash_txt = open(crash, errors="replace").read()
cases = {
    "ht_getcwd_chk_bad": ("getcwd", "hook_getcwd_chk"),
    "ht_readlink_chk_bad": ("readlink", "hook_readlink_chk"),
    "ht_readlinkat_chk_bad": ("readlinkat", "hook_readlinkat_chk"),
    "ht_open_2_bad": ("open", "hook_open_2"),
    "ht_openat_2_bad": ("openat", "hook_openat_2"),
    "realpath": ("realpath", "hook_realpath_chk"),
}
libs = glob.glob(os.path.join(root, "host/app/build/intermediates/cxx/*/*/obj/arm64-v8a/libcontainer_native.so"))
lib = max(libs, key=os.path.getmtime) if libs else None
addr2line = os.path.join(os.environ.get("ANDROID_HOME", ""),
                         "ndk/28.0.13004108/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-addr2line")
if not os.path.exists(addr2line):
    addr2line = shutil.which("llvm-addr2line") or addr2line
import zipfile, tempfile
build_id = None
try:
    with zipfile.ZipFile(apk) as z:
        raw = z.read("lib/arm64-v8a/libcontainer_native.so")
    tf = tempfile.NamedTemporaryFile(delete=False, suffix=".so")
    tf.write(raw); tf.close()
    readelf = os.path.join(os.environ.get("ANDROID_HOME", ""),
        "ndk/28.0.13004108/toolchains/llvm/prebuilt/darwin-x86_64/bin/llvm-readelf")
    out = subprocess.run([readelf, "-n", tf.name], capture_output=True, text=True).stdout
    m = re.search(r"Build ID: ([0-9a-f]+)", out)
    build_id = m.group(1) if m else None
except Exception as e:
    print(f"FAIL  cannot read APK Build ID: {e}")
    sys.exit(1)
if not build_id:
    print("FAIL  APK libcontainer_native.so Build ID missing")
    sys.exit(1)
bad = 0
for case, (tag, wrapper) in cases.items():
    pids = re.findall(r"FORTIFY_CHILD case=%s pid=(\d+)" % re.escape(case), txt)
    if len(set(pids)) != 1:
        print(f"FAIL  fortify case {case}: child pids {sorted(set(pids))}"); bad += 1; continue
    pid = pids[0]
    line = None
    for ln in txt.splitlines():
        if re.search(r"\s%s\s+%s\s+" % (pid, pid), ln) \
            and re.search(r" (ContainerNative|DEBUG|libc)\s*:", ln) \
            and f"CONTAINER_FORTIFY_FATAL: {tag}:" in ln:
            line = ln
            break
    if line is None:
        print(f"FAIL  fortify case {case} pid={pid}: exact fatal line missing"); bad += 1; continue
    blocks = [b for b in crash_txt.split("*** *** ***") if f"pid: {pid}," in b]
    if len(blocks) != 1:
        print(f"FAIL  fortify case {case} pid={pid}: tombstone blocks={len(blocks)}"); bad += 1; continue
    b = blocks[0]
    if "SIGABRT" not in b or "libcontainer_native.so" not in b:
        print(f"FAIL  fortify case {case} pid={pid}: SIGABRT/native missing"); bad += 1; continue
    frame01 = next((ln for ln in b.splitlines() if "#01" in ln), "")
    if "libcontainer_native.so" not in frame01:
        print(f"FAIL  fortify case {case} pid={pid}: #01 wrong module"); bad += 1; continue
    bm = re.search(r"BuildId: ([0-9a-f]+)\)", frame01)
    if not bm or bm.group(1) != build_id:
        print(f"FAIL  fortify case {case} pid={pid}: #01 BuildId mismatch"); bad += 1; continue
    wm = re.search(r"\(([A-Za-z0-9_]+)\+\d+\)", frame01)
    allowed = {wrapper} | ({"bad_realpath_chk_local"} if case == "realpath" else set())
    if not wm or wm.group(1) not in allowed:
        print(f"FAIL  fortify case {case} pid={pid}: #01 wrapper "
              f"{wm.group(1) if wm else '?'} != {wrapper}"); bad += 1; continue
    if re.search(r"libc\.so \(__(getcwd|readlink|readlinkat|open|openat)_?chk|libc\.so \(__open_2", b):
        print(f"FAIL  fortify case {case} pid={pid}: libc fortify frame"); bad += 1; continue
    print(f"PASS  fortify case {case} pid={pid} {tag} + {wrapper}")
sys.exit(0 if bad == 0 else 1)
