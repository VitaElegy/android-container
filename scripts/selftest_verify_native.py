#!/usr/bin/env python3
"""坏 ELF 对抗自测：坏 dynsym/sh_link/st_value/符号名，均应 exit 1。"""
import os, shutil, struct, subprocess, sys, tempfile, zipfile

root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
apk = os.path.join(root, "host/app/build/outputs/apk/probe/app-probe.apk")
work = tempfile.mkdtemp(prefix="elf-selftest-")
for n in ("libcontainer_native.so", "libhooktest.so"):
    with zipfile.ZipFile(apk) as z:
        open(os.path.join(work, n), "wb").write(z.read("lib/arm64-v8a/" + n))
SRC = os.path.join(work, "libhooktest.so")

def parse(data):
    d = bytearray(data)
    e_shoff = struct.unpack_from("<Q", d, 40)[0]
    ent = struct.unpack_from("<H", d, 58)[0]
    num = struct.unpack_from("<H", d, 60)[0]
    secs = []
    for i in range(num):
        o = e_shoff + i * ent
        secs.append(dict(off=o, type=struct.unpack_from("<I", d, o + 4)[0],
                         addr=struct.unpack_from("<Q", d, o + 16)[0],
                         offset=struct.unpack_from("<Q", d, o + 24)[0],
                         size=struct.unpack_from("<Q", d, o + 32)[0],
                         link=struct.unpack_from("<I", d, o + 40)[0],
                         entsize=struct.unpack_from("<Q", d, o + 56)[0]))
    return d, secs

def find_sym(d, secs):
    dyn = next(s for s in secs if s["type"] == 11)
    strtab = secs[dyn["link"]]
    ent = dyn["entsize"] or 24
    for off in range(dyn["offset"], dyn["offset"] + dyn["size"], ent):
        no = struct.unpack_from("<I", d, off)[0]
        if no == 0:
            continue
        end = d.find(b"\0", strtab["offset"] + no)
        name = d[strtab["offset"] + no:end].decode("utf-8", "replace")
        if name in ("ht_open", "ht_stat"):
            return off, dyn, strtab
    raise SystemExit("symbol not found")

d0, secs0 = parse(open(SRC, "rb").read())
SYM, DYN, STRTAB = find_sym(d0, secs0)

def case(tag, mutate):
    d = bytearray(d0)
    mutate(d)
    td = tempfile.mkdtemp(prefix="elf-case-")
    open(os.path.join(td, "libhooktest.so"), "wb").write(d)
    shutil.copy(os.path.join(work, "libcontainer_native.so"), td)
    r = subprocess.run([sys.executable, os.path.join(root, "scripts/verify_native.py"), td],
                       capture_output=True, text=True)
    last = (r.stdout.strip().splitlines() or [""])[-1]
    print(f"{tag}: exit={r.returncode} {last}")
    shutil.rmtree(td, ignore_errors=True)
    return r.returncode == 1

def m_shndx(d):
    struct.pack_into("<H", d, SYM + 6, 0)

def m_value(d):
    struct.pack_into("<Q", d, SYM + 8, 0xdead0000)

def m_link(d):
    struct.pack_into("<I", d, DYN["off"] + 40, 999)

def m_name(d):
    no = struct.unpack_from("<I", d, SYM)[0]
    d[STRTAB["offset"] + no] = ord("X")

def m_nul_outside(d):
    end = STRTAB["offset"] + STRTAB["size"]
    d[end - 1] = ord("X")
    struct.pack_into("<I", d, SYM, STRTAB["size"] - 1)

def m_zero_size(d):
    struct.pack_into("<Q", d, SYM + 16, 0)

def m_bad_offset(d):
    shndx = struct.unpack_from("<H", d, SYM + 6)[0]
    shoff = struct.unpack_from("<Q", d, 40)[0]
    entsize = struct.unpack_from("<H", d, 58)[0]
    struct.pack_into("<Q", d, shoff + shndx * entsize + 24,
                     struct.unpack_from("<Q", d, shoff + shndx * entsize + 24)[0] + 1)

ok = True
for tag, fn in (("bad_shndx", m_shndx), ("bad_value", m_value),
                ("bad_link", m_link), ("bad_name", m_name),
                ("bad_nul_outside", m_nul_outside), ("bad_zero_size", m_zero_size),
                ("bad_section_offset", m_bad_offset)):
    ok &= case(tag, fn)
shutil.rmtree(work, ignore_errors=True)
sys.exit(0 if ok else 1)
