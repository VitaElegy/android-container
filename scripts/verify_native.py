#!/usr/bin/env python3
"""16 KiB 安全的 native 产物门禁（无第三方依赖）。

检查项：
  1. ELF64 / AArch64；
  2. 所有 PT_LOAD 的 p_align >= 16384（16 KiB 页兼容）；
  3. 不存在 RWX 段；
  4. p_vaddr 与 p_offset 对 p_align 同余；
  5. 必需符号存在（JNI 入口 / PLT 测试库导出）。

用法:
  python3 scripts/verify_native.py [lib_dir ...]
默认扫描 host/app/build/intermediates/merged_native_libs/debug/out/lib/arm64-v8a。
"""
import glob
import os
import struct
import sys

PT_LOAD = 1
PF_X = 0x1
PF_W = 0x2
SHT_DYNSYM = 11
PAGE_16K = 16384

REQUIRED = {
    "libcontainer_native.so": [
        "Java_com_elegy_container_core_NativeIo_nativeInstall",
        "Java_com_elegy_container_core_NativeIo_nativeProbe",
        "Java_com_elegy_container_core_HiddenApi_nativeExemptAll",
    ],
    "libhooktest.so": ["ht_open", "ht_stat"],
}


def u(fmt, data, off):
    return struct.unpack_from("<" + fmt, data, off)


def parse_elf(path):
    data = open(path, "rb").read()
    if data[:4] != b"\x7fELF":
        raise ValueError("not ELF")
    if data[4] != 2:
        raise ValueError("not ELF64")
    if data[5] != 1:
        raise ValueError("not little-endian")
    e_type = u("H", data, 16)[0]
    if e_type != 3:
        raise ValueError(f"e_type={e_type} != ET_DYN(3)")
    e_machine = u("H", data, 18)[0]
    e_phoff = u("Q", data, 32)[0]
    e_shoff = u("Q", data, 40)[0]
    e_phentsize = u("H", data, 54)[0]
    e_phnum = u("H", data, 56)[0]
    e_shentsize = u("H", data, 58)[0]
    if e_phentsize != 56 or e_shentsize != 64:
        raise ValueError(f"bad entry sizes {e_phentsize}/{e_shentsize}")
    e_shnum = u("H", data, 60)[0]

    if e_phoff + e_phnum * e_phentsize > len(data):
        raise ValueError("program headers out of file")
    phdrs = []
    for i in range(e_phnum):
        off = e_phoff + i * e_phentsize
        p_type, p_flags, p_offset, p_vaddr, p_paddr, p_filesz, p_memsz, p_align = \
            u("IIQQQQQQ", data, off)
        if p_filesz > p_memsz:
            raise ValueError(f"PT_LOAD p_filesz {p_filesz} > p_memsz {p_memsz}")
        if off >= len(data) or p_offset + p_filesz > len(data):
            raise ValueError(f"PT_LOAD file range {p_offset}+{p_filesz} out of file")
        phdrs.append(dict(type=p_type, flags=p_flags, offset=p_offset,
                          vaddr=p_vaddr, filesz=p_filesz, memsz=p_memsz,
                          align=p_align))

    sections = []
    for i in range(e_shnum):
        off = e_shoff + i * e_shentsize
        sh_name, sh_type, sh_flags, sh_addr, sh_offset, sh_size, sh_link, sh_info, \
            sh_addralign, sh_entsize = u("IIQQQQIIQQ", data, off)
        if sh_type != 8 and sh_offset + sh_size > len(data):
            raise ValueError(f"section {i} out of file")
        sections.append(dict(name_off=sh_name, type=sh_type, offset=sh_offset,
                             size=sh_size, link=sh_link, entsize=sh_entsize,
                             flags=sh_flags, addr=sh_addr))
    return data, e_machine, phdrs, sections


def section_by_type(sections, stype):
    for s in sections:
        if s["type"] == stype:
            return s
    return None


def symbols(data, sections):
    dynsym = section_by_type(sections, SHT_DYNSYM)
    if not dynsym:
        return {}
    if dynsym["entsize"] != 24 or dynsym["size"] % 24 != 0:
        raise ValueError("bad .dynsym entsize/size")
    if dynsym["link"] >= len(sections) or sections[dynsym["link"]]["type"] != 3:
        raise ValueError("bad .dynsym sh_link")
    strtab = sections[dynsym["link"]]
    out = {}
    ent = dynsym["entsize"] or 24
    for off in range(dynsym["offset"], dynsym["offset"] + dynsym["size"], ent):
        if off + 24 > len(data):
            break
        st_name = u("I", data, off)[0]
        if st_name == 0:
            continue
        s_off = strtab["offset"] + st_name
        end = data.find(b"\x00", s_off)
        if end < 0 or end >= strtab["offset"] + strtab["size"]:
            continue
        name = data[s_off:end].decode("utf-8", "replace")
        info = data[off + 4]
        st_shndx = u("H", data, off + 6)[0]
        st_value = u("Q", data, off + 8)[0]
        st_size = u("Q", data, off + 16)[0]
        out[name] = (st_shndx, info & 0xf, (info >> 4) & 0xf,
                     data[off + 5] & 0x3, st_value, st_size)
    return out


def check(path):
    name = os.path.basename(path)
    problems = []
    try:
        data, machine, phdrs, sections = parse_elf(path)
    except Exception as e:  # noqa: BLE001
        return [f"{name}: parse failed: {e}"]

    if machine != 183:
        problems.append(f"{name}: e_machine={machine} != AARCH64(183)")

    loads = [p for p in phdrs if p["type"] == PT_LOAD]
    if not loads:
        problems.append(f"{name}: no PT_LOAD")
    for p in loads:
        align = p["align"]
        if align < PAGE_16K:
            problems.append(f"{name}: PT_LOAD p_align={align} < 16384")
        elif align & (align - 1):
            problems.append(f"{name}: PT_LOAD p_align={align} is not a power of two")
        if p["align"] and (p["vaddr"] % p["align"]) != (p["offset"] % p["align"]):
            problems.append(f"{name}: PT_LOAD vaddr/offset not congruent mod p_align")
        if (p["flags"] & PF_W) and (p["flags"] & PF_X):
            problems.append(f"{name}: RWX PT_LOAD at 0x{p['vaddr']:x}")

    try:
        syms = symbols(data, sections)
    except Exception as e:  # noqa: BLE001
        problems.append(f"{name}: symbol parse failed: {e}")
        syms = {}

    for sym in REQUIRED.get(name, []):
        meta = syms.get(sym)
        if meta is None:
            problems.append(f"{name}: missing symbol {sym}")
            continue
        shndx, st_type, bind, vis, st_value, st_size = meta
        if shndx == 0:
            problems.append(f"{name}: symbol {sym} is UND")
        elif shndx >= len(sections) or sections[shndx]["type"] != 1 \
                or not (sections[shndx]["flags"] & 0x4):
            problems.append(f"{name}: symbol {sym} not in executable PROGBITS")
        else:
            sec = sections[shndx]
            if st_size == 0:
                problems.append(f"{name}: symbol {sym} has zero size")
            elif st_value < sec["addr"] or st_value + st_size > sec["addr"] + sec["size"]:
                problems.append(f"{name}: symbol {sym} value outside section")
            else:
                seg = next((p for p in loads if (p["flags"] & PF_X)
                            and p["vaddr"] <= sec["addr"]
                            and sec["addr"] + sec["size"] <= p["vaddr"] + p["filesz"]), None)
                if seg is None:
                    problems.append(f"{name}: section {shndx} outside PF_X file-backed load")
                elif sec["offset"] != seg["offset"] + (sec["addr"] - seg["vaddr"]):
                    problems.append(f"{name}: section/segment file offset mismatch")
                elif not (seg["vaddr"] <= st_value
                          and st_value + st_size <= seg["vaddr"] + seg["filesz"]):
                    problems.append(f"{name}: symbol {sym} outside PF_X file-backed PT_LOAD")
        if st_type != 2:
            problems.append(f"{name}: symbol {sym} type {st_type} != STT_FUNC")
        if bind not in (1, 2):
            problems.append(f"{name}: symbol {sym} bind {bind} not GLOBAL/WEAK")
        if vis != 0:
            problems.append(f"{name}: symbol {sym} visibility {vis} != DEFAULT")

    if not problems:
        print(f"PASS {name}: ELF64/AArch64, {len(loads)} PT_LOAD >= 16K, "
              f"{len(syms)} dynsyms, no RWX")
    return problems


def extract_from_apk(apk):
    import atexit
    import shutil
    import tempfile
    import zipfile

    tmp = tempfile.mkdtemp(prefix="container-verify-")
    atexit.register(shutil.rmtree, tmp, ignore_errors=True)
    files = []
    seen = set()
    with zipfile.ZipFile(apk) as z:
        for name in z.namelist():
            if not name.endswith(".so"):
                continue
            prefix = "lib/arm64-v8a/"
            rest = name[len(prefix):] if name.startswith(prefix) else ""
            if not rest or "/" in rest:
                raise ValueError(f"unexpected .so path {name}")
            base = os.path.basename(name)
            if base in seen:
                raise ValueError(f"duplicate .so member {name}")
            seen.add(base)
            info = z.getinfo(name)
            if info.compress_type != zipfile.ZIP_STORED:
                raise ValueError(f"{name} not stored (16K zip requirement)")
            raw = z.read(name)
            out = os.path.join(tmp, base)
            with open(out, "wb") as f:
                f.write(raw)
            with open(apk, "rb") as f:
                f.seek(info.header_offset)
                lh = f.read(30)
                if len(lh) != 30:
                    raise ValueError(f"{name} local header truncated")
                import struct
                _, _, _, _, _, _, _, _, _, fnlen, extralen = struct.unpack(
                    "<IHHHHHIIIHH", lh)
                data_off = info.header_offset + 30 + fnlen + extralen
                if data_off % PAGE_16K != 0:
                    raise ValueError(f"{name} data offset {data_off} not 16K aligned")
            files.append(out)
    missing = set(REQUIRED) - seen
    if missing:
        raise ValueError(f"missing apk members: {sorted(missing)}")
    print(f"APK {apk}: {len(files)} .so extracted")
    return files


def main():
    dirs = []
    args = sys.argv[1:]
    if len(args) >= 2 and args[0] == "--apk":
        try:
            files = extract_from_apk(args[1])
        except Exception as e:
            print(f"FAIL  APK parse error: {e}")
            return 1
    elif args:
        dirs = args
        files = []
    else:
        here = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
        base = os.path.join(here, "host/app/build/intermediates/merged_native_libs")
        dirs = sorted(glob.glob(os.path.join(base, "*", "*", "out", "lib", "arm64-v8a")))
        files = []
    candidates = []
    if files:
        candidates = files
    for d in (dirs if not files else []):
        if os.path.isdir(d):
            candidates.extend(glob.glob(os.path.join(d, "*.so")))
        elif os.path.isfile(d):
            candidates.append(d)
    # 同一库可能在多个变体目录里，取 mtime 最新的一份，避免读到旧产物
    newest = {}
    for f in candidates:
        base = os.path.basename(f)
        if base not in newest or os.path.getmtime(f) > os.path.getmtime(newest[base]):
            newest[base] = f
    files = [newest[k] for k in sorted(newest)]
    if not files:
        where = ", ".join(dirs) if dirs else (args[1] if len(args) >= 2 else "?")
        print("FAIL no .so found in: " + where)
        return 2

    present = {os.path.basename(f) for f in files}
    missing = sorted(set(REQUIRED) - present)
    if missing:
        print("FAIL missing required libs: " + ", ".join(missing)
              + " (present: " + ", ".join(sorted(present)) + ")")
        return 1

    problems = []
    for f in files:
        problems.extend(check(f))
    if problems:
        for p in problems:
            print("FAIL " + p)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
