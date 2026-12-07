#!/usr/bin/env python3
"""Check the Binder caller-slot resource and its policy coverage without an Android SDK."""

import ast
from collections import Counter
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[1]
JAVA = ROOT / "host/app/src/main/java/com/elegy/container/proxy"
REGISTRY = JAVA / "ServicePolicy.java"
GENERATOR = ROOT / "tools/generate_caller_slots.py"
TABLE = ROOT / "host/app/src/main/resources/com/elegy/container/proxy/caller-slots.txt"

ATTRIBUTION_OR_CUSTOM_ONLY = {
    # Its String package query on Android 12 names a profile-configuration subject.
    "android.bluetooth.IBluetoothManager": "caller identity is an AttributionSource",
}

BESPOKE_PROXIES = {
    "android.app.IActivityManager": "ActivityManagerProxy.java",
    "android.app.IActivityTaskManager": "ActivityManagerProxy.java",
    "android.content.pm.IPackageManager": "PackageManagerProxy.java",
}

IDENTIFIER = r"[A-Za-z_$][A-Za-z0-9_$]*"
CLASS = rf"{IDENTIFIER}(?:\.{IDENTIFIER})+"
OBJECT = rf"L{IDENTIFIER}(?:/{IDENTIFIER})*;"
FIELD = rf"\[*(?:[BCDFIJSZ]|{OBJECT})"
ROW = re.compile(
    rf"(?P<key>(?P<iface>{CLASS})#{IDENTIFIER}"
    rf"\((?P<params>(?:{FIELD})*)\)(?:V|{FIELD})) "
    r"(?P<mask>[0-9]+) (?P<guard>-1|[0-9]+)"
)
PARAMETER = re.compile(FIELD)
POLICY = re.compile(
    rf'([A-Z][A-Z_0-9]*)\(\s*[^,]+,\s*"({CLASS})"\s*'
    r'(?:,\s*(CALLER_REWRITE|GUEST_ISOLATED|SPECIALIZED))?'
    rf'(?:,\s*(?:{IDENTIFIER}\.)*{IDENTIFIER}::{IDENTIFIER})?\s*\)'
)


def policies():
    source = re.sub(r"/\*.*?\*/|//[^\n]*", "", REGISTRY.read_text(), flags=re.S)
    entries = source.split("enum ServicePolicy {", 1)[1].split(";", 1)[0].strip()
    result = {}
    while entries:
        entry = POLICY.match(entries)
        if not entry:
            raise ValueError(f"unrecognized ServicePolicy entry: {entries.splitlines()[0]}")
        name, iface, mode = entry.groups()
        if iface in result:
            raise ValueError(f"duplicate ServicePolicy descriptor: {iface}")
        # The handler-only constructor is guest isolation. The two-argument
        # constructor still installs a signature-verified caller rewrite policy.
        result[iface] = (name, mode or (
            "GUEST_ISOLATED" if "::" in entry[0] else "CALLER_REWRITE"
        ))
        entries = entries[entry.end():].strip()
        if entries and not entries.startswith(","):
            raise ValueError(f"missing comma after ServicePolicy.{name}")
        entries = entries[1:].strip()
    if not result:
        raise ValueError("ServicePolicy contains no entries")
    return result


def main():
    errors = []
    registry = policies()
    bespoke = set()
    for iface, proxy in BESPOKE_PROXIES.items():
        if f'"{iface}"' in (JAVA / proxy).read_text():
            bespoke.add(iface)
        else:
            errors.append(f"{iface} is absent from {proxy}")
    known = set(registry) | bespoke

    seen = {}
    counts = Counter()
    for number, line in enumerate(TABLE.read_text().splitlines(), 1):
        where = f"{TABLE.name}:{number}"
        row = ROW.fullmatch(line)
        if row is None:
            errors.append(f"{where}: invalid caller-slot row")
            continue
        key, iface = row["key"], row["iface"]
        mask, guard = int(row["mask"]), int(row["guard"])
        params = PARAMETER.findall(row["params"])
        if iface not in known:
            errors.append(f"{where}: unregistered interface {iface}")
        if key in seen:
            errors.append(f"{where}: duplicate/conflicting signature, first seen on line {seen[key]}")
        seen[key] = number
        if mask <= 0 or mask.bit_length() > min(63, len(params)):
            errors.append(f"{where}: mask must fit a positive Java long and the parameter count")
        if guard != -1 and (guard >= len(params) or params[guard] != "I"):
            errors.append(f"{where}: guard must be -1 or index an int parameter")
        counts[iface] += 1

    for iface, (name, mode) in registry.items():
        if mode == "CALLER_REWRITE" and not counts[iface] and iface not in ATTRIBUTION_OR_CUSTOM_ONLY:
            errors.append(f"ServicePolicy.{name}: {iface} has no caller slots")
    for iface in ATTRIBUTION_OR_CUSTOM_ONLY:
        if registry.get(iface, (None, None))[1] != "CALLER_REWRITE" or counts[iface]:
            errors.append(f"stale ATTRIBUTION_OR_CUSTOM_ONLY entry for {iface}")

    rules = ast.parse(GENERATOR.read_text())
    by_simple_name = Counter(iface.rsplit(".", 1)[-1] for iface in known)
    for name in ("SELF_OPERATIONS", "VERIFIED_CALLERS"):
        definitions = [
            node.value for node in rules.body if isinstance(node, ast.Assign)
            and any(isinstance(target, ast.Name) and target.id == name for target in node.targets)
        ]
        if len(definitions) != 1 or not isinstance(definitions[0], ast.Dict):
            errors.append(f"{GENERATOR.name}: expected one literal {name} mapping")
            continue
        for key in definitions[0].keys:
            if not isinstance(key, ast.Constant) or not isinstance(key.value, str):
                errors.append(f"{GENERATOR.name}:{key.lineno if key else '?'}: expected a literal interface name")
            elif key.value not in known and by_simple_name[key.value] != 1:
                errors.append(f"{GENERATOR.name}:{key.lineno}: unknown or ambiguous {name} interface {key.value}")

    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print(f"PASS caller slots: {len(seen)} signatures, {len(registry)} policies, "
          f"{len(ATTRIBUTION_OR_CUSTOM_ONLY)} zero-slot exceptions")
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, IndexError, ValueError, SyntaxError) as error:
        sys.exit(f"caller-slot self-test: {error}")
