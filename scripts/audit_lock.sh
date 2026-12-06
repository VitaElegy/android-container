#!/usr/bin/env bash
# 离线复核 lock 归档：SHA 一致、固定门禁集、四类专项结论、暂存摘要。
# 用法: audit_lock.sh <expected-sha> [artifact-root]   (LOCK_DIR=<dir> 可显式指定锁归档)
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
EXPECT="${1:?usage: audit_lock.sh <expected-sha> [artifact-root]}"
BASE="${2:-$ROOT/artifacts}"
OUT="$ROOT/artifacts/lock-audit-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$OUT"
fail=0
ok() { echo "PASS  $*"; }
bad() { echo "FAIL  $*"; fail=1; }

EXPECTED_GATES="$ROOT/scripts/expected_gates.txt"
EXPECTED_GATE_COUNT=0
if [[ -s "$EXPECTED_GATES" ]]; then
  EXPECTED_GATE_COUNT="$(grep -cve '^$' "$EXPECTED_GATES" || true)"
  EXPECTED_GATE_UNIQ="$(sort -u "$EXPECTED_GATES" | grep -cve '^$' || true)"
  if [[ "$EXPECTED_GATE_COUNT" -gt 0 && "$EXPECTED_GATE_COUNT" == "$EXPECTED_GATE_UNIQ" ]]; then
    ok "expected gate ids ($EXPECTED_GATE_COUNT unique)"
  else
    bad "expected_gates.txt invalid/count=$EXPECTED_GATE_COUNT uniq=$EXPECTED_GATE_UNIQ"
  fi
else
  bad "expected_gates.txt missing"
fi

# 锁归档按 EXPECT 选择，避免同名多份时误选最新一份。
LOCKDIR="${LOCK_DIR:-}"
if [[ -z "$LOCKDIR" ]]; then
  MATCHES=()
  for d in "$ROOT"/artifacts/lock[0-9]*; do
    [[ -d "$d" ]] || continue
    s="$(awk 'NF>=2 {n=$2; sub(/^\*/,"",n); sub(/^.*\//,"",n); if (n=="app-probe.apk") print $1}' \
      "$d/SHA256SUMS" 2>/dev/null | sort -u)"
    [[ "$s" == "$EXPECT" ]] && MATCHES[${#MATCHES[@]}]="$d"
  done
  if [[ "${#MATCHES[@]}" -eq 1 ]]; then
    LOCKDIR="${MATCHES[0]}"
  elif [[ "${#MATCHES[@]}" -gt 1 ]]; then
    bad "multiple lock archives match expected sha"
    LOCKDIR="${MATCHES[0]}"
  else
    LOCKDIR="$(ls -dt "$ROOT"/artifacts/lock[0-9]* 2>/dev/null | head -1)"
  fi
fi
if [[ -z "$LOCKDIR" || ! -d "$LOCKDIR" || ! -f "$LOCKDIR/app-probe.apk" ]]; then
  bad "lock archive missing"
  LOCKDIR=""
else
  a="$(shasum -a 256 "$LOCKDIR/app-probe.apk" | awk '{print $1}')"
  [[ "$a" == "$EXPECT" ]] && ok "archived lock apk sha" || bad "archived lock apk sha=$a"
  for f in app-mainapp-debug.apk app-secondapp-debug.apk config.dex.apk utf8.bin SHA256SUMS; do
    [[ -s "$LOCKDIR/$f" ]] && ok "archived $f" || bad "archived $f missing"
  done
fi

# SHA256SUMS: 归一文件名、拒重复、逐项核对真实摘要。
: > "$OUT/lock_sums.tsv"
if [[ -n "$LOCKDIR" && -s "$LOCKDIR/SHA256SUMS" ]]; then
  SUM_BAD="$(awk 'NF<2 || $1 !~ /^[0-9a-f]+$/ || length($1)!=64 {c++} END{print c+0}' "$LOCKDIR/SHA256SUMS")"
  [[ "$SUM_BAD" == "0" ]] && ok "SHA256SUMS format" || bad "SHA256SUMS malformed lines=$SUM_BAD"
  awk 'NF>=2 {d=$1; n=$2; sub(/^\*/,"",n); sub(/^.*\//,"",n); if (d ~ /^[0-9a-f]{64}$/ && n!="") print n"\t"d}' \
    "$LOCKDIR/SHA256SUMS" > "$OUT/lock_sums.tsv"
  DUPES="$(cut -f1 "$OUT/lock_sums.tsv" | sort | uniq -d | tr '\n' ' ')"
  [[ -z "$DUPES" ]] && ok "SHA256SUMS normalized names unique" || bad "duplicate SHA256SUMS names: $DUPES"
  for f in app-probe.apk app-mainapp-debug.apk app-secondapp-debug.apk config.dex.apk utf8.bin; do
    CNT="$(awk -F'\t' -v n="$f" '$1==n' "$OUT/lock_sums.tsv" | wc -l | tr -d ' ')"
    WANT="$(awk -F'\t' -v n="$f" '$1==n{print $2}' "$OUT/lock_sums.tsv")"
    GOT="$(shasum -a 256 "$LOCKDIR/$f" 2>/dev/null | awk '{print $1}')"
    if [[ "$CNT" == "1" && -n "$WANT" && "$WANT" == "$GOT" ]]; then
      ok "lock digest $f"
    else
      bad "lock digest $f count=$CNT"
    fi
  done
else
  bad "SHA256SUMS missing"
fi

lock_digest() { awk -F'\t' -v n="$1" '$1==n{print $2}' "$OUT/lock_sums.tsv"; }
dir_sha() { awk 'NR==1{print $1}' "$1/apk_sha256.txt" 2>/dev/null; }
select_special() {
  local cls="$1" d pick="" count=0
  for d in "$BASE/$cls"-*; do
    [[ -d "$d" ]] || continue
    [[ "$(dir_sha "$d")" == "$EXPECT" ]] || continue
    count=$((count + 1))
    [[ -z "$pick" ]] && pick="$d"
  done
  SPECIAL_PICK="$pick"
  if [[ "$count" -eq 1 ]]; then
    ok "$cls exactly 1 by lock sha"
  else
    bad "$cls exactly 1 by lock sha (got $count)"
  fi
}

# 选择 7 份主档与 4 类专项；manifest 与无 manifest 分支合并到同一套校验。
PHASE_DIRS=()
SPLIT_DIR=""; HIDDEN_DIR=""; FORTIFY_DIR=""; NATIVE_DIR=""
if [[ -f "$BASE/lock_manifest.txt" ]]; then
  MENTRIES="$(grep -ve '^$' "$BASE/lock_manifest.txt")"
  MC="$(printf '%s\n' "$MENTRIES" | grep -cve '^$' || true)"
  MU="$(printf '%s\n' "$MENTRIES" | sort -u | grep -cve '^$' || true)"
  P7="$(printf '%s\n' "$MENTRIES" | grep -c '^phase12-' || true)"
  S4="$(printf '%s\n' "$MENTRIES" | grep -cE '^(splitres|hiddenapi-neg|fortify-neg|native-negative)-' || true)"
  [[ "$MC" == "11" ]] && ok "manifest 11 entries" || bad "manifest entries=$MC"
  [[ "$MU" == "11" ]] && ok "manifest unique" || bad "manifest duplicates"
  [[ "$P7" == "7" ]] && ok "manifest 7 main" || bad "manifest main=$P7"
  [[ "$S4" == "4" ]] && ok "manifest 4 specials" || bad "manifest specials=$S4"
  for cls in splitres hiddenapi-neg fortify-neg native-negative; do
    CNT="$(printf '%s\n' "$MENTRIES" | grep -c "^$cls-" || true)"
    [[ "$CNT" == "1" ]] && ok "$cls exactly 1" || bad "$cls count=$CNT"
  done
  while IFS= read -r name; do
    [[ -n "$name" ]] || continue
    case "$name" in
      phase12-*) PHASE_DIRS[${#PHASE_DIRS[@]}]="$BASE/$name" ;;
      splitres-*)  [[ -z "$SPLIT_DIR" ]] && SPLIT_DIR="$BASE/$name" ;;
      hiddenapi-neg-*) [[ -z "$HIDDEN_DIR" ]] && HIDDEN_DIR="$BASE/$name" ;;
      fortify-neg-*) [[ -z "$FORTIFY_DIR" ]] && FORTIFY_DIR="$BASE/$name" ;;
      native-negative-*) [[ -z "$NATIVE_DIR" ]] && NATIVE_DIR="$BASE/$name" ;;
      *) bad "manifest unknown entry: $name" ;;
    esac
  done <<< "$MENTRIES"
else
  for d in $(ls -dt "$BASE"/phase12-* 2>/dev/null | head -7); do
    PHASE_DIRS[${#PHASE_DIRS[@]}]="$d"
  done
  select_special splitres;        SPLIT_DIR="$SPECIAL_PICK"
  select_special hiddenapi-neg;   HIDDEN_DIR="$SPECIAL_PICK"
  select_special fortify-neg;     FORTIFY_DIR="$SPECIAL_PICK"
  select_special native-negative; NATIVE_DIR="$SPECIAL_PICK"
fi

if [[ "${#PHASE_DIRS[@]}" == "7" ]]; then
  ok "7 main archives selected"
else
  bad "main archives selected=${#PHASE_DIRS[@]}"
fi
for d in "$SPLIT_DIR" "$HIDDEN_DIR" "$FORTIFY_DIR" "$NATIVE_DIR"; do
  [[ -n "$d" && -d "$d" ]] || bad "special archive missing: ${d:-<none>}"
done
if [[ "${#PHASE_DIRS[@]}" -gt 0 ]]; then
  ENVS="$(for d in "${PHASE_DIRS[@]}"; do
    awk -F'/| ' '/^== target:/{for(i=1;i<=NF;i++){if($i=="API")api=$(i+1);if($i ~ /^page=/){split($i,a,"=");print api"/"a[2]}}}' "$d/verify_stdout.txt" 2>/dev/null
  done | sort -u)"
  EN="$(printf '%s\n' "$ENVS" | grep -cve '^$' || true)"
  [[ "$EN" == "7" ]] && ok "7 unique API/page env" || bad "unique env=$EN"
else
  bad "unique env=0"
fi

# ---- 主档：SHA / SUMMARY / 固定门禁集 / 暂存四项 ----
validate_main() {
  local d="$1" name sha cnt uniq stf dupes pair needle lockname got want c
  name="$(basename "$d")"
  [[ -d "$d" ]] || { bad "missing $d"; return; }
  sha="$(dir_sha "$d")"
  [[ "$sha" == "$EXPECT" ]] && ok "sha $name" || bad "sha $name=$sha"
  grep -q "SUMMARY hard_pass=$EXPECTED_GATE_COUNT hard_fail=0" "$d/verify_stdout.txt" 2>/dev/null \
    && ok "gates summary $name" || bad "gates summary $name"
  cnt="$(wc -l < "$d/gates.tsv" 2>/dev/null | tr -d ' ')"
  [[ "$cnt" == "$EXPECTED_GATE_COUNT" ]] && ok "gates count $name" || bad "gates count $name=$cnt"
  uniq="$(cut -f1 "$d/gates.tsv" 2>/dev/null | sort -u | wc -l | tr -d ' ')"
  [[ "$uniq" == "$EXPECTED_GATE_COUNT" ]] && ok "gate ids unique $name" || bad "gate ids duplicate $name"
  if awk -F'\t' 'NF<3{exit 1}' "$d/gates.tsv" 2>/dev/null \
      && diff -q <(cut -f1 "$d/gates.tsv" 2>/dev/null | sort) <(sort "$EXPECTED_GATES") >/dev/null 2>&1; then
    ok "gate id set $name"
  else
    bad "gate id set $name"
  fi
  if awk -F'\t' '$2!="PASS"{exit 1}' "$d/gates.tsv" 2>/dev/null; then
    ok "all gates PASS $name"
  else
    bad "non-PASS gate $name"
  fi
  ST="$d/device_staging_sha256.txt"
  stf="$OUT/staging_$name.tsv"
  : > "$stf"
  if [[ ! -s "$ST" ]]; then
    bad "device_staging_sha256 missing $name"
    return
  fi
  awk 'NF>=2 {d=$1; n=$2; sub(/^.*\//,"",n); if (n!="") print n"\t"d}' "$ST" > "$stf"
  cnt="$(grep -cve '^$' "$stf" || true)"
  [[ "$cnt" == "4" ]] && ok "staging 4 records $name" || bad "staging records $name=$cnt"
  dupes="$(cut -f1 "$stf" | sort | uniq -d | tr '\n' ' ')"
  [[ -z "$dupes" ]] && ok "staging unique names $name" || bad "staging duplicate $name: $dupes"
  for pair in "guest.apk:app-mainapp-debug.apk" "guest2.apk:app-secondapp-debug.apk" \
              "config.dex.apk:config.dex.apk" "utf8.bin:utf8.bin"; do
    needle="${pair%%:*}"; lockname="${pair##*:}"
    c="$(awk -F'\t' -v n="$needle" '$1==n' "$stf" | wc -l | tr -d ' ')"
    got="$(awk -F'\t' -v n="$needle" '$1==n{print $2}' "$stf")"
    want="$(lock_digest "$lockname")"
    if [[ "$c" == "1" && -n "$want" && "$got" == "$want" ]]; then
      ok "staging $needle $name"
    else
      bad "staging $needle $name count=$c"
    fi
  done
}

# ---- 四类专项：按真实结论判定 ----
validate_split() {
  local d="$1" name
  name="$(basename "$d")"
  [[ "$(dir_sha "$d")" == "$EXPECT" ]] && ok "sha $name" || bad "sha $name"
  [[ -s "$d/logcat.txt" && -s "$d/logcat_no_fr.txt" ]] || { bad "split logs missing $name"; return; }
  grep -q "GUEST_LOAD end ok=true" "$d/logcat.txt" \
    && ok "splitres load $name" || bad "splitres load $name"
  grep -qE "GUEST_SPLIT_RES value=LOCALE_FR_SPLIT$" "$d/logcat.txt" \
    && ok "splitres fr marker $name" || bad "splitres fr marker $name"
  grep -qE "GUEST_SPLIT_RES value=LOCALE_BASE$" "$d/logcat_no_fr.txt" \
    && ok "splitres base marker $name" || bad "splitres base marker $name"
  for c in crash_logcat.txt crash_logcat_no_fr.txt; do
    if [[ -f "$d/$c" && ! -s "$d/$c" ]]; then
      ok "splitres empty $c $name"
    else
      bad "splitres crash buffer $c $name"
    fi
  done
}

validate_hidden() {
  local d="$1" name before after hfiles hf hrc
  name="$(basename "$d")"
  [[ "$(dir_sha "$d")" == "$EXPECT" ]] && ok "sha $name" || bad "sha $name"
  [[ -s "$d/logcat_reflect.txt" && -s "$d/logcat_jni.txt" ]] || { bad "hidden logs missing $name"; return; }
  grep -q "HIDDEN_API ensureExempt skipped by debug.container.nobypass" "$d/logcat_reflect.txt" \
    && ok "hidden skipped $name" || bad "hidden skipped $name"
  grep -qE "HIDDEN_API ensureExempt bypass=false nativeOk=false verified=false([[:space:]]|$)" "$d/logcat_reflect.txt" \
    && ok "hidden reflect denied $name" || bad "hidden reflect denied $name"
  grep -q "blocked_probe failed" "$d/logcat_reflect.txt" \
    && ok "hidden probe failed $name" || bad "hidden probe failed $name"
  grep -qE "HIDDEN_API_JNI_DENIED result=false([[:space:]]|$)" "$d/logcat_jni.txt" \
    && ok "hidden jni denied $name" || bad "hidden jni denied $name"
  grep -q "setHiddenApiExemptions" "$d/logcat_jni.txt" \
    && ok "hidden jni method $name" || bad "hidden jni method $name"
  if grep -qE "ensureExempt .*verified=true" "$d"/logcat_reflect.txt "$d"/logcat_jni.txt 2>/dev/null; then
    bad "hidden negative unexpectedly verified $name"
  fi
  hfiles=("$d/logcat_reflect.txt" "$d/logcat_jni.txt" "$d/logcat_reflect_pid.txt" "$d/logcat_jni_pid.txt")
  for hf in "${hfiles[@]}"; do
    [[ -s "$hf" ]] && ok "hidden log $(basename "$hf") $name" || bad "hidden log missing $(basename "$hf") $name"
  done
  for hf in "$d"/*.txt; do
    [[ -e "$hf" ]] || continue
    case " ${hfiles[*]} " in
      *" $hf "*) ;;
      *) hfiles+=("$hf") ;;
    esac
  done
  grep -nE '^(FAIL|FAIL  )' "${hfiles[@]}" > "$OUT/hidden_fail_$name.txt" 2>/dev/null
  hrc=$?
  if [[ "$hrc" -eq 0 ]]; then
    bad "hidden failure line $name"
  elif [[ "$hrc" -eq 1 ]]; then
    ok "hidden no failure line $name"
  else
    bad "hidden failure scan error rc=$hrc $name"
  fi
  for ff in "$d"/fail*; do
    if [[ -e "$ff" && -s "$ff" ]]; then bad "hidden fail marker $(basename "$ff") $name"; fi
  done
  before="$(sed -n 's/^orig_nobypass=//p' "$d/prop_before.txt" 2>/dev/null | head -1)"
  after="$(sed -n 's/^after=//p' "$d/prop_after.txt" 2>/dev/null | head -1)"
  if [[ -n "$before" && "$before" == "$after" ]]; then
    ok "hidden prop restored $name"
  else
    bad "hidden prop restored $name ($before != $after)"
  fi
}

validate_fortify() {
  local d="$1" name line k
  name="$(basename "$d")"
  [[ "$(dir_sha "$d")" == "$EXPECT" ]] && ok "sha $name" || bad "sha $name"
  line="$(grep "FORTIFY_NEG " "$d/fortify.txt" 2>/dev/null | head -1)"
  if [[ -z "$line" ]]; then bad "fortify result missing $name"; return; fi
  for k in getcwd readlink readlinkat open_2 openat_2 realpath_handler; do
    grep -qE "(^| )$k=1( |$)" <<< "$line" \
      && ok "fortify $k $name" || bad "fortify $k $name"
  done
  grep -qE "(^| )got_ro=1( |$)" <<< "$line" \
    && ok "fortify got_ro $name" || bad "fortify got_ro $name"
  local cases
  cases="$(grep -c "FORTIFY_CHILD case=" "$d/fortify.txt" 2>/dev/null || true)"
  [[ "$cases" -ge 6 ]] && ok "fortify 6 child cases $name" || bad "fortify child cases=$cases $name"
  grep -q "FORTIFY_NEG_FAIL" "$d/fortify.txt" 2>/dev/null \
    && bad "fortify NEG_FAIL $name" || ok "fortify no NEG_FAIL $name"
  [[ -f "$d/child_crash.txt" ]] && ok "fortify crash buffer $name" || bad "fortify crash buffer $name"
}

validate_native() {
  local d="$1" name
  name="$(basename "$d")"
  [[ "$(dir_sha "$d")" == "$EXPECT" ]] && ok "sha $name" || bad "sha $name"
  if python3 - "$d/verify_native_negative.txt" <<'PY'
import sys
path = sys.argv[1]
try:
    lines = open(path, errors="replace").read().splitlines()
except OSError:
    print("cannot read " + path)
    sys.exit(1)
secs = []
cur = None
for line in lines:
    if line.startswith("== "):
        cur = {"name": line[3:].strip(), "exit": None, "exits": 0, "pass": 0, "fail": 0, "libs": set()}
        secs.append(cur)
    elif cur is None:
        if line.strip():
            print("content before first section")
            sys.exit(1)
    elif line.startswith("exit="):
        cur["exits"] += 1
        try:
            cur["exit"] = int(line[5:].strip())
        except ValueError:
            print("bad exit line in " + cur["name"])
            sys.exit(1)
    elif line.startswith("PASS "):
        cur["pass"] += 1
        for lib in ("libcontainer_native.so", "libhooktest.so"):
            if lib in line:
                cur["libs"].add(lib)
    elif line.startswith("FAIL "):
        cur["fail"] += 1

ALIASES = {
    "positive": ("positive", "positive (locked probe)"),
    "missing": ("missing", "missing lib", "missing required lib"),
    "badalign": ("badalign", "bad align", "non-power-of-two p_align"),
    "empty": ("empty", "empty dir"),
}

def kind(label):
    s = label.strip().lower()
    for k, aliases in ALIASES.items():
        if s in aliases:
            return k
    return None

found = {}
for sec in secs:
    k = kind(sec["name"])
    if k is None:
        continue
    if k in found:
        print("duplicate section " + k)
        sys.exit(1)
    found[k] = sec
for sec in secs:
    if kind(sec["name"]) is None and sec["exits"] > 0:
        print("unknown section with exit records: " + sec["name"])
        sys.exit(1)
for k in ("positive", "missing", "badalign", "empty"):
    if k not in found:
        print("missing section " + k)
        sys.exit(1)
    if found[k]["exits"] != 1:
        print("%s section exit records=%s (want exactly 1)" % (k, found[k]["exits"]))
        sys.exit(1)
pos = found["positive"]
if pos["exit"] != 0 or pos["fail"] or pos["pass"] < 2 or len(pos["libs"]) != 2:
    print("positive section not fully PASS exit=%s pass=%s fail=%s" % (pos["exit"], pos["pass"], pos["fail"]))
    sys.exit(1)
for k, want in (("missing", 1), ("badalign", 1), ("empty", 2)):
    sec = found[k]
    if sec["exit"] != want or sec["fail"] < 1:
        print("%s section exit=%s fail=%s want exit=%s" % (k, sec["exit"], sec["fail"], want))
        sys.exit(1)
print("native positive + 3 negatives ok")
sys.exit(0)
PY
  then
    ok "native positive+negatives $name"
  else
    bad "native result $name"
  fi
}

if [[ "${#PHASE_DIRS[@]}" -gt 0 ]]; then
  for d in "${PHASE_DIRS[@]}"; do validate_main "$d"; done
fi
[[ -n "$SPLIT_DIR" && -d "$SPLIT_DIR" ]] && validate_split "$SPLIT_DIR"
[[ -n "$HIDDEN_DIR" && -d "$HIDDEN_DIR" ]] && validate_hidden "$HIDDEN_DIR"
[[ -n "$FORTIFY_DIR" && -d "$FORTIFY_DIR" ]] && validate_fortify "$FORTIFY_DIR"
[[ -n "$NATIVE_DIR" && -d "$NATIVE_DIR" ]] && validate_native "$NATIVE_DIR"

if "$ROOT/scripts/selftest_recycle.sh" "$BASE/phase12-20261203-232936" > "$OUT/r2_selftest.txt" 2>&1; then
  bad "R2 recycle sample unexpectedly accepted"
else
  ok "R2 recycle sample rejected"
fi
if grep -q "reused dead pid" "$OUT/r2_selftest.txt"; then
  ok "R2 reused-pid diagnostic present"
else
  bad "R2 diagnostic missing"
fi

echo "artifacts: $OUT"
exit $fail
