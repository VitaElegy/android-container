#!/usr/bin/env python3
"""Run the path hook and seccomp cBPF unit tests without an Android device."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile


def main():
    root = Path(__file__).resolve().parent.parent
    source = (root / "host/app/src/main/cpp/io_hook.c").read_text()
    # Compile the actual path code without pulling Android JNI/ELF code or
    # test-only conditionals into the production translation unit.
    sections = [
        ("#define CONTAINER_PATH_MAX", "static size_t g_page_size"),
        ("static int has_prefix(", "static int reverse_from_root("),
        ("static int dcl_fd_path(", "static int dcl_destination("),
        ("static const char *path_or_original(", "static ssize_t readlink_common("),
    ]
    with tempfile.TemporaryDirectory(prefix="container-io-path-test-") as temp:
        base = Path(temp)
        fixture = base / "io_hook_host.inc"
        parts = ["static int (*real_fchmodat)(int, const char *, mode_t, int);\n"]
        for start, end in sections:
            pos = source.index(start)
            parts.append(source[pos:source.index(end, pos)])
        fixture.write_text("\n".join(parts))
        binary = base / "io_hook_paths_test"
        test = root / "host/app/src/test/native/io_hook_paths_test.c"
        platform_flags = []
        compiler = "clang"
        sanitizers = "address,undefined"
        if sys.platform == "darwin":
            compiler = "/usr/bin/clang"
            sanitizers = "undefined"
            sdk = subprocess.check_output(
                ["xcrun", "--sdk", "macosx", "--show-sdk-path"], text=True,
            ).strip()
            platform_flags = ["-isysroot", sdk]
        subprocess.run([
            os.environ.get("CC", compiler), *platform_flags, "-std=c11", "-O1", "-g",
            "-Wall", "-Wextra", "-Wno-unused-function", "-Wno-unused-variable", "-Werror",
            f"-fsanitize={sanitizers}", "-fno-sanitize-recover=all", "-I", temp,
            str(test), "-o", str(binary),
        ], check=True, timeout=60)
        host = base / "mapped-host-directory"
        host.mkdir()
        subprocess.run([str(binary), str(host)], check=True, timeout=15)
        seccomp = base / "seccomp_filter_test"
        subprocess.run([
            os.environ.get("CC", compiler), *platform_flags, "-std=c11", "-O1", "-g",
            "-Wall", "-Wextra", "-Werror", f"-fsanitize={sanitizers}",
            "-fno-sanitize-recover=all", str(test.with_name("seccomp_filter_test.c")),
            "-o", str(seccomp),
        ], check=True, timeout=60)
        subprocess.run([str(seccomp)], check=True, timeout=15)


if __name__ == "__main__":
    main()
