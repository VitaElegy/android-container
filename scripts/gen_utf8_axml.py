#!/usr/bin/env python3
"""生成一个 UTF-8 字符串池的最小 AXML，供 BinaryManifest UTF-8 解码自测。"""
import struct
import sys

STRINGS = ["manifest", "package", "com.elegy.utf8test", "application",
           "label", "UTF8测试", "activity", "name", ".Utf8Activity"]

def idx(s):
    return STRINGS.index(s)

def pool_chunk():
    data = b""
    offsets = []
    for s in STRINGS:
        b = s.encode("utf-8")
        assert len(b) < 0x80 and len(s) < 0x80
        offsets.append(len(data))
        data += bytes([len(s), len(b)]) + b + b"\x00"
    start = 28 + 4 * len(STRINGS)
    hdr = struct.pack("<HHIIIIII", 0x0001, 28, start + len(data),
                      len(STRINGS), 0, 0x100, start, 0)
    return hdr + b"".join(struct.pack("<I", o) for o in offsets) + data

def _ext(name, count):
    return struct.pack("<IIHHHHHH", 0xFFFFFFFF, idx(name), 20, 20, count, 0, 0, 0)

def node(typ, name, attrs, line=1):
    body = struct.pack("<iI", line, 0xFFFFFFFF) + _ext(name, len(attrs))
    for k, v in attrs:
        body += struct.pack("<IIIHBBI", 0xFFFFFFFF, idx(k), idx(v), 8, 0, 0x03, idx(v))
    return struct.pack("<HHI", typ, 16, 8 + len(body)) + body

def end(typ, name):
    body = struct.pack("<iI", 1, 0xFFFFFFFF) + _ext(name, 0)
    return struct.pack("<HHI", typ, 16, 8 + len(body)) + body

def build():
    chunks = [pool_chunk(),
              node(0x0102, "manifest", [("package", "com.elegy.utf8test")]),
              node(0x0102, "application", [("label", "UTF8测试")]),
              node(0x0102, "activity", [("name", ".Utf8Activity")]),
              end(0x0103, "activity"),
              end(0x0103, "application"),
              end(0x0103, "manifest")]
    body = b"".join(chunks)
    return struct.pack("<HHI", 0x0003, 8, 8 + len(body)) + body

if __name__ == "__main__":
    out = sys.argv[1] if len(sys.argv) > 1 else "/tmp/utf8-axml.bin"
    open(out, "wb").write(build())
    print("wrote", out)
