#!/usr/bin/env bash
# 构建一个只含 classes.dex 的 split APK，用于验证容器合并 base + splits 的 PathClassLoader。
set -euo pipefail
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
OUT="${1:-/tmp/config.dex.apk}"
WORK="$(mktemp -d /tmp/container-split.XXXXXX)"
mkdir -p "$WORK/src/com/elegy/guestapp" "$WORK/classes" "$WORK/dex"
cat > "$WORK/src/com/elegy/guestapp/SplitOnly.java" <<'JAVA'
package com.elegy.guestapp;

public final class SplitOnly {
    private SplitOnly() {
    }

    public static String value() {
        return "SPLIT_DEX_OK";
    }
}
JAVA
javac -source 17 -target 17 -d "$WORK/classes" "$WORK/src/com/elegy/guestapp/SplitOnly.java"
"$SDK/build-tools/36.0.0/d8" --lib "$SDK/platforms/android-36/android.jar" \
  --min-api 31 --output "$WORK/dex" "$WORK/classes/com/elegy/guestapp/SplitOnly.class"
(cd "$WORK/dex" && zip -q -X "$OUT" classes.dex)
rm -rf "$WORK"
echo "built $OUT"
