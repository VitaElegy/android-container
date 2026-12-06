#!/usr/bin/env python3
"""Generate latest.json beside the release APK, ready to publish together."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import tempfile
from urllib.parse import quote, urlsplit


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    parser.add_argument("--version-code", required=True, type=int)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--changelog", required=True)
    parser.add_argument("--force", action="store_true")
    args = parser.parse_args()
    if not (0 < args.version_code <= 2_100_000_000) or not args.version_name.strip():
        parser.error("provide a valid Android version code and a non-empty version name")
    base = urlsplit(args.base_url)
    if (not base.hostname or base.username is not None or base.query or base.fragment
            or not (base.scheme == "https" or
                    (base.scheme == "http" and base.hostname in ("127.0.0.1", "localhost")))):
        parser.error("--base-url must be an HTTPS directory URL or an HTTP loopback URL")
    if not args.apk.is_file() or args.apk.suffix.lower() != ".apk":
        parser.error("expected an APK file")

    sha = hashlib.sha256()
    size = 0
    with args.apk.open("rb") as apk:
        for chunk in iter(lambda: apk.read(1024 * 1024), b""):
            size += len(chunk)
            sha.update(chunk)
    if not size:
        parser.error("APK is empty")
    manifest = {
        "versionCode": args.version_code,
        "versionName": args.version_name,
        "apkUrl": args.base_url.rstrip("/") + "/" + quote(args.apk.name),
        "sha256": sha.hexdigest(),
        "sizeBytes": size,
        "changelog": args.changelog,
        "forceUpdate": args.force,
    }
    output = args.apk.with_name("latest.json")
    with tempfile.NamedTemporaryFile(dir=output.parent, mode="w", encoding="utf-8", delete=False) as temp:
        try:
            json.dump(manifest, temp, ensure_ascii=False, indent=2)
            temp.write("\n")
            temp.close()
            os.chmod(temp.name, 0o644)
            os.replace(temp.name, output)
        finally:
            Path(temp.name).unlink(missing_ok=True)
    print(output)


if __name__ == "__main__":
    main()
