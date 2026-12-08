#!/usr/bin/env python3
"""Run portable /proc projection tests, plus real memfd lifecycle on Linux."""

import os
from pathlib import Path
import subprocess
import sys
import tempfile


def main() -> int:
    root = Path(__file__).resolve().parent.parent
    source = root / "host/app/src/main/cpp/proc_view.c"
    test = root / "host/app/src/test/native/proc_view_test.c"
    if not source.is_file() or not test.is_file():
        print("missing proc_view sources", file=sys.stderr)
        return 2

    with tempfile.TemporaryDirectory(prefix="container-proc-view-test-") as temp:
        base = Path(temp)
        binary = base / "proc_view_test"
        compiler = os.environ.get("CC", "clang")
        flags = ["-std=c11", "-O1", "-g", "-Wall", "-Wextra", "-Werror"]
        if sys.platform == "darwin":
            compiler = os.environ.get("CC", "/usr/bin/clang")
            sdk = subprocess.check_output(
                ["xcrun", "--sdk", "macosx", "--show-sdk-path"], text=True
            ).strip()
            flags += ["-isysroot", sdk, "-fsanitize=undefined", "-fno-sanitize-recover=all"]
        else:
            flags += ["-fsanitize=address,undefined", "-fno-sanitize-recover=all"]
        subprocess.run(
            [compiler, *flags, "-I", str(source.parent), str(source), str(test), "-o", str(binary)],
            check=True,
            timeout=120,
        )
        subprocess.run([str(binary)], check=True, timeout=60)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
