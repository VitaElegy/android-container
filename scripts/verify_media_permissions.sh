#!/usr/bin/env bash
# 唯一权威入口：三态媒体权限门禁由 Python 实现（verify_media_permissions.py）。
set -euo pipefail
DIR="$(cd "$(dirname "$0")" && pwd)"
exec python3 "$DIR/verify_media_permissions.py" "$@"
