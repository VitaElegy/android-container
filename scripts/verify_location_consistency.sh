#!/usr/bin/env bash
# Phase 5 R41 L01-L08 / disabled / lifecycle 定位一致性验收（真机）。
#
# 用法:
#   scripts/verify_location_consistency.sh <serial>
#   scripts/verify_location_consistency.sh --selftest       # 离线对抗自测（0 设备变更/0 磁盘）
#
# 归档 artifacts/location-consistency-<ts>-<pid>/：
#   device_info.txt / apk_sha256.txt / provenance_sha256.txt
#   logcat_<scene>.txt / crash_<scene>.txt / diag_<scene>.txt / parse_<scene>.txt
#   cleanup.txt / cleanup_<action>_<pkg>.txt
#   cleanup_proxy_disabled.txt / cleanup_proxy_lifecycle.txt
#   diag_clear_<scene>.txt / selftest.txt / gates.tsv / staging.txt
#
# 设计要点（P5-GATE R44）：
#   * 全标签 IP/MAC 脱敏：所有 logcat/cleanup 捕获（含 4 个 cleanup_*.txt）
#     都先落私有临时流，崩溃扫描/脱敏后写非发布副本并逐字节复扫，零泄露才
#     原子发布；任何残留立即 fail-closed（共享 logcat_archive_lib.sh）。
#   * 崩溃规则只存在于 redact_logcat.py；shell 直接调用 --scan-crash，绝无漂移。
#   * 精确路径无覆盖发布：先 ls -d 明确区分 ENOENT 与其他查找错误；只剥离
#     行尾 CR，路径中间嵌入 CR 即 ERROR。
#   * 单条强类型回执：marker 锚定消息体开头，每个类型化字段恰好一次；只规范化
#     行尾 CR，拒绝嵌入 CR / 重复 STATUS / 截断第二条 get 帧。
#   * 归属只认绑定 (runId, scene, hostPid, registryVersion, pushed) 的发布回执；
#     每个退出路径都按该回执核对客体清理状态，绝不使用未绑定子串。
#   * runner 独立记录真实 UTC epoch + 设备时区偏移；解析器只信该锚点。
#   * 清理只在安装成功（首次已确认设备变更）后武装；只登记本轮触达的客体包；
#     trap 先停采集器、补跑未完成 diag_clear、再清 profile/归属路径；任一
#     清理门禁失败都必须返回非零并传播到最终退出码。
#   * 每轮 -T 游标 + logcat -c；1 秒尾窗后采集器必须仍存活。
#   * 设备三态分类 emulator/physical/unknown，正向前提不足即 fail-closed。
set -uo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
. "$ROOT/scripts/logcat_archive_lib.sh" \
  || { echo "FAIL missing logcat_archive_lib.sh" >&2; exit 2; }
REDACT_TOOL="$ROOT/scripts/redact_logcat.py"
ADB="${ADB:-$HOME/Library/Android/sdk/platform-tools/adb}"
PKG="com.elegy.container"
ACT="$PKG/.debug.LocationConsistencyActivity"
PROBE_ACT="$PKG/.debug.LocationProxyProbeActivity"
PROFILE_ACT="$PKG/.debug.LocationProfileActivity"
CLASS_ACT="com.elegy.container.debug.LocationConsistencyActivity"
CLASS_PROBE="com.elegy.container.debug.LocationProxyProbeActivity"
CLASS_PROFILE="com.elegy.container.debug.LocationProfileActivity"
APK="$ROOT/host/app/build/outputs/apk/probe/app-probe.apk"
G1_APK="$ROOT/guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk"
G2_APK="$ROOT/guest/app/build/outputs/apk/secondapp/debug/app-secondapp-debug.apk"
PARSER="$ROOT/scripts/location_consistency_parse.py"

OUT=""
STAGED=""
G1_STAGED=""
G2_STAGED=""
G1_SHA=""
G2_SHA=""
OWNED_PATHS=()
TOUCHED_PKGS=()
PENDING_DIAG=()
CLEANUP_ARMED=0
CLEANED=0
COLLECTOR_PID=""
COLLECTOR_RAW=""
COLLECTOR_SCENE=""
COLLECTOR_DEST=""
LOG_CURSOR=""
fail=0
RUN_ID=""
SERIAL=""
ADB_CMD=()
GATES=""
CRASH=""
CLEANUP_LOG=""
CLEANUP_LOG_FAIL=0
DIAG_CLEAR_FAIL=0
PUBLISH_TRACK_FAIL=0
DEVICE_TYPE=""

# ---------------------------------------------------------------- 纯函数

sha_valid() { [[ "${1:-}" =~ ^[0-9a-f]{64}$ ]]; }
sha_match() { sha_valid "${1:-}" && sha_valid "${2:-}" && [[ "$1" == "$2" ]]; }

# GATE-4：门禁报告行与 shell selftest 输出统一走这一个带返回值检查的 writer。
# stdout 在真机运行中已重定向到 verify_stdout.txt；写失败必须让门禁失败，
# 绝不丢弃写入状态。
write_stdout() {
  local fmt="$1"
  shift
  printf "$fmt\n" "$@" || {
    fail=1
    printf 'VERIFY_STDOUT_WRITE_FAIL fmt=%s\n' "$fmt" >&2 2>/dev/null || true
    return 1
  }
  return 0
}

# GATE-14：崩溃判定只有一个实现——直接调用 redact_logcat.py 的共享入口。
# 返回 0=发现崩溃 1=干净 2=工具失败。Bash 绝不维护第二套匹配规则。
crash_scan_stream() {
  local rc=0
  python3 -B "$REDACT_TOOL" --scan-crash - >/dev/null 2>&1 || rc=$?
  case "$rc" in
    3) return 0 ;;
    0) return 1 ;;
    *) return 2 ;;
  esac
}

crash_scan_file() {
  local f="$1" rc=0
  [[ -f "$f" && -r "$f" ]] || return 2
  crash_scan_stream < "$f" || rc=$?
  case "$rc" in
    0) return 0 ;;
    1) return 1 ;;
    *) return 2 ;;
  esac
}

# 单条强类型 profile 回执（stdin）：唯一一行完整 threadtime + Container tag 的
# 成功帧，唯一 STATUS companion 帧（action/pkg/ok=true），且全文件无 fail 帧。
#
# GATE-2：marker 必须锚定在消息体**精确开头**；每类字段恰好一次（重复
# STATUS action/pkg、嵌入的第二条 marker 一律拒绝）；只规范化行尾 CR，任何
# 嵌入式 CR 都拒绝；成功帧的 run_id 必须是整行最后一个 token。
profile_receipt_stream() {
  local pkg="$1" action="$2" rid="$3"
  awk -v act="$action" -v pkg="$pkg" -v rid="$rid" '
    function msg_of(line,   n) {
      if (line !~ /^[0-9][0-9]-[0-9][0-9] [0-9][0-9]:[0-9][0-9]:[0-9][0-9]\.[0-9][0-9][0-9] +[0-9]+ +[0-9]+ +[VDIWEFA] +Container: /) return ""
      n = index(line, "Container: ")
      return substr(line, n + length("Container: "))
    }
    function count_sub(s, needle,   c, i) {
      c = 0
      while ((i = index(s, needle)) > 0) {
        c++
        s = substr(s, i + length(needle))
      }
      return c
    }
    BEGIN { receipts = 0; status = 0; fail_seen = 0; bad = 0; residual = 0 }
    {
      line = $0
      if (line ~ /\r$/) line = substr(line, 1, length(line) - 1)
      if (index(line, "\r") > 0) { bad = 1; next }
      if (line ~ /^[[:space:]]*$/) next
      msg = msg_of(line)
      if (msg == "") {
        if (index(line, "SMOKE LOCPROFILE") > 0) bad = 1
        next
      }
      if (index(msg, "SMOKE LOCPROFILE") == 0) next
      if (index(msg, "SMOKE LOCPROFILE") != 1) { bad = 1; next }
      if (count_sub(msg, "SMOKE LOCPROFILE") != 1) { bad = 1; next }
      if (substr(msg, 1, 23) == "SMOKE LOCPROFILE fail") { fail_seen = 1; next }
      if (index(msg, "SMOKE LOCPROFILE STATUS ") == 1) {
        status++
        rest = substr(msg, length("SMOKE LOCPROFILE STATUS ") + 1)
        n = split(rest, a, " ")
        na = 0; nk = 0; no = 0; other = 0
        for (i = 1; i <= n; i++) {
          if (a[i] == "action=" act) na++
          else if (a[i] == "pkg=" pkg) nk++
          else if (a[i] == "ok=true") no++
          else if (a[i] != "") other = 1
        }
        if (na != 1 || nk != 1 || no != 1 || other) bad = 1
        next
      }
      marker = "SMOKE LOCPROFILE " act " "
      if (index(msg, marker) != 1) { bad = 1; next }
      receipts++
      rest = substr(msg, length(marker) + 1)
      n = split(rest, a, " ")
      np = 0; nok = 0; nrid = 0; nfound = 0; nexisted = 0; nactive = 0
      nnone = 0; nother = 0; conflict = 0
      ok_true = 0; pkg_ok = 0; rid_ok = 0; found_false = 0; existed_ok = 0
      active_false = 0
      for (i = 1; i <= n; i++) {
        if (a[i] ~ /^pkg=/) { np++; if (a[i] == "pkg=" pkg) pkg_ok++ }
        else if (a[i] ~ /^ok=/) {
          nok++
          if (a[i] == "ok=true") ok_true++
          else conflict = 1
        } else if (a[i] ~ /^run_id=/) {
          nrid++
          if (a[i] == "run_id=" rid) rid_ok++
        } else if (a[i] ~ /^found=/) {
          nfound++
          if (a[i] == "found=false") found_false++
          else residual = 1
        } else if (a[i] ~ /^existed=/) {
          nexisted++
          if (a[i] ~ /^existed=(true|false)$/) existed_ok++
        } else if (a[i] ~ /^appliedActive=/) {
          nactive++
          if (a[i] == "appliedActive=false") active_false++
        } else if (a[i] == "none") {
          nnone++
        } else if (a[i] != "") {
          nother = 1
        }
      }
      if (np != 1 || pkg_ok != 1 || nok != 1 || ok_true != 1 || \
          nrid != 1 || rid_ok != 1 || conflict) { bad = 1; next }
      if (nactive != 0 && (nactive != 1 || active_false != 1)) {
        # GATE-6：显式拒绝 appliedActive=true。
        bad = 1
        next
      }
      if (act == "get") {
        if (nfound != 1 || found_false != 1 || nexisted != 0 \
            || nnone != 1 || nother) { bad = 1; next }
      } else {
        if (nexisted != 1 || existed_ok != 1 || nfound != 0 \
            || nnone != 0 || nother) { bad = 1; next }
      }
      # 身份/计数字段必须唯一，且必须是整行最后一个 token（拒绝截断）。
      if (n < 2 || a[n] != "run_id=" rid) { bad = 1 }
    }
    END {
      exit (receipts == 1 && status == 1 && fail_seen == 0 && bad == 0 \
            && residual == 0) ? 0 : 1
    }'
}

# 单条强类型 diag 清理回执（stdin）：文件只允许唯一一行完整 Result Bundle 帧；
# 同一帧内 run_id/scene/ok/removed 各恰好一次，拒绝裸失败行与截断 companion。
# GATE-2：只剥离一个行尾 CR；key 中间嵌入 CR 一律拒绝。
diag_receipt_stream() {
  local rid="$1" scene="$2"
  awk -v rid="$rid" -v scene="$scene" '
    BEGIN { lines = 0; frames = 0; bad = 0 }
    {
      line = $0
      if (line ~ /\r$/) line = substr(line, 1, length(line) - 1)
      if (index(line, "\r") > 0) { bad = 1; next }
      if (line ~ /^[[:space:]]*$/) next
      lines++
      if (lines > 1) { bad = 1; next }
      if (line !~ /^Result: Bundle\[\{.*\}\]$/) { bad = 1; next }
      body = line
      sub(/^Result: Bundle\[\{/, "", body)
      sub(/\}\]$/, "", body)
      n = split(body, a, ", ")
      seen = " "; nrid = 0; nscene = 0; nok = 0; nrem = 0
      for (i = 1; i <= n; i++) {
        if (a[i] !~ /^[A-Za-z_][A-Za-z0-9_]*=/) { bad = 1; continue }
        k = a[i]; sub(/=.*/, "", k)
        if (k != "ok" && k != "run_id" && k != "scene" && k != "removed") bad = 1
        if (index(seen, " " k " ") > 0) bad = 1
        seen = seen k " "
        if (a[i] == "ok=true") nok++
        else if (a[i] == "ok=false") bad = 1
        else if (a[i] == "run_id=" rid) nrid++
        else if (a[i] == "scene=" scene) nscene++
        else if (a[i] ~ /^removed=[0-9]+$/) nrem++
      }
      frames++
      if (nrid != 1 || nscene != 1 || nok != 1 || nrem != 1) bad = 1
    }
    END { exit (lines == 1 && frames == 1 && bad == 0) ? 0 : 1 }'
}

# ---------------------------------------------------------------- 发布回执

# 单条发布回执（stdin）：LOC_HOST_PROFILE_PUBLISH + LOC_PROFILE_PUBLISH +
# LOC_HOST_PROFILE 三条记录必须精确绑定同一 (runId, scene, hostPid, pkg,
# registryVersion, pushed)。
#
# GATE-3：这是“本轮确实发布过该客体配置”的**唯一**所有权证据；绝不使用未
# 绑定的 LOC_HOST_PROFILE 子串推断。
#
# 返回：0=恰好一条有效发布；1=该 pkg/run/scene 从未发布；2=畸形/歧义（fail）。
publish_receipt_stream() {
  local pkg="$1" rid="$2" scn="$3"
  awk -v pkg="$pkg" -v rid="$rid" -v scn="$scn" \
      -v hsproc="com.elegy.container:hs" '
    function msg_of(line,   n) {
      if (line !~ /^[0-9][0-9]-[0-9][0-9] [0-9][0-9]:[0-9][0-9]:[0-9][0-9]\.[0-9][0-9][0-9] +[0-9]+ +[0-9]+ +[VDIWEFA] +Container: /) return ""
      n = index(line, "Container: ")
      return substr(line, n + length("Container: "))
    }
    function fld(s, key,   n, a, i, seen, v) {
      seen = 0; v = ""
      n = split(s, a, " ")
      for (i = 1; i <= n; i++) {
        if (index(a[i], key "=") == 1) { seen++; v = substr(a[i], length(key) + 2) }
      }
      if (seen > 1) FIELDDUP = 1
      return v
    }
    function line_pid(line,   a, n) {
      n = split(line, a, " ")
      return (n >= 3 && a[3] ~ /^[0-9]+$/) ? (a[3] + 0) : 0
    }
    BEGIN {
      bad = 0; starts = 0; host = 0
      hpub_ok = 0; hpub_fail = 0; hpub_bad = 0
      ppub_ok = 0; ppub_bad = 0
      hprof_ok = 0; hprof_bad = 0
      hs_count = 0; hs_pid = 0; hs_bad = 0
      commit_pid = 0; commit_hostpid = 0
    }
    {
      line = $0
      if (line ~ /\r$/) line = substr(line, 1, length(line) - 1)
      frame_bad = (index(line, "\r") > 0)
      FIELDDUP = 0
      msg = msg_of(line)
      if (msg == "") next
      if (index(msg, "DIAG_GATE_ONCREATE ") == 1) {
        pr = fld(msg, "process"); pp = fld(msg, "pid")
        if (pr != hsproc) next
        if (FIELDDUP || pp !~ /^[0-9]+$/ || pp + 0 <= 0) { hs_bad = 1; next }
        if (line_pid(line) != pp + 0) { hs_bad = 1; next }
        hs_count++
        hs_pid = pp + 0
        next
      }
      if (index(msg, "LOC_SCENE_START ") == 1) {
        r = fld(msg, "run_id"); s = fld(msg, "scene")
        p = fld(msg, "pid")
        if (!(r == rid && s == scn)) next
        if (frame_bad || FIELDDUP || p !~ /^[0-9]+$/) { bad = 1; next }
        if (line_pid(line) != p + 0) { bad = 1; next }
        starts++
        host = p + 0
        next
      }
      if (index(msg, "LOC_HOST_PROFILE_PUBLISH_FAIL ") == 1) {
        r = fld(msg, "run_id"); s = fld(msg, "scene"); p = fld(msg, "pkg")
        if (!(r == rid && s == scn && p == pkg)) next
        if (frame_bad || FIELDDUP) { bad = 1; next }
        hpub_fail++
        next
      }
      if (index(msg, "LOC_HOST_PROFILE_PUBLISH ") == 1) {
        r = fld(msg, "run_id"); s = fld(msg, "scene"); p = fld(msg, "pkg")
        if (!(r == rid && s == scn && p == pkg)) next
        if (frame_bad) { hpub_bad++; next }
        ok = fld(msg, "ok"); v = fld(msg, "registryVersion")
        pu = fld(msg, "pushed"); hp = fld(msg, "hostPid")
        if (FIELDDUP || ok != "true" || v !~ /^[0-9]+$/ || v + 0 <= 0 \
            || pu !~ /^[0-9]+$/ || hp !~ /^[0-9]+$/) { hpub_bad++; next }
        if (line_pid(line) != hp + 0) { hpub_bad++; next }
        if (host != 0 && hp + 0 != host) { hpub_bad++; next }
        hv = v + 0; hpu = pu + 0; hpp = hp + 0
        hpub_ok++
        next
      }
      if (index(msg, "LOC_PROFILE_PUBLISH ") == 1) {
        p = fld(msg, "pkg"); r = fld(msg, "runId"); s = fld(msg, "scene")
        if (!(p == pkg && r == rid && s == scn)) next
        if (frame_bad) { ppub_bad++; next }
        v = fld(msg, "registryVersion"); hp = fld(msg, "hostPid")
        en = fld(msg, "enabled"); ap = fld(msg, "applied")
        gen = fld(msg, "gen"); ph = fld(msg, "profileHash")
        fm = fld(msg, "faultMask")
        if (FIELDDUP || v !~ /^[0-9]+$/ || v + 0 <= 0 \
            || hp !~ /^[0-9]+$/ || en != "true" || ap != "true" \
            || gen !~ /^[0-9]+$/ || ph !~ /^[0-9A-Fa-f]{6,64}$/ \
            || fm !~ /^[0-9]+$/) { ppub_bad++; next }
        # GATE-3：LOC_PROFILE_PUBLISH 由 :hs RegistryProvider 发射。header
        # PID 与 hostPid 仅自洽还不够，最终还必须等于独立观测到的 :hs PID。
        if (line_pid(line) != hp + 0) { ppub_bad++; next }
        pv = v + 0; pp = hp + 0; pgen = gen + 0; pph = ph; pfm = fm + 0
        commit_pid = line_pid(line); commit_hostpid = hp + 0
        ppub_ok++
        next
      }
      if (index(msg, "LOC_HOST_PROFILE ") == 1) {
        p = fld(msg, "pkg"); r = fld(msg, "run_id")
        if (!(p == pkg && r == rid)) next
        if (frame_bad) { hprof_bad++; next }
        en = fld(msg, "enabled"); v = fld(msg, "registryVersion")
        pu = fld(msg, "pushed"); ph = fld(msg, "profileHash")
        fm = fld(msg, "faultMask")
        if (FIELDDUP || en != "true" || v !~ /^[0-9]+$/ || v + 0 <= 0 \
            || pu !~ /^[0-9]+$/ || ph !~ /^[0-9A-Fa-f]{6,64}$/ \
            || fm !~ /^[0-9]+$/) { hprof_bad++; next }
        if (host != 0 && line_pid(line) != host) { hprof_bad++; next }
        hv2 = v + 0; hpu2 = pu + 0; hph = ph; hfm = fm + 0
        hprof_ok++
        next
      }
    }
    END {
      if (bad) exit 2
      if (starts == 0) {
        # 场景根本没启动：只要没有本 pkg 的发布回执，就不属于本轮所有权。
        # 无关帧的内部 CR 不会被计入 bad，因此不会伪造所有权状态。
        if (hpub_fail || hpub_ok || hprof_ok || ppub_ok) exit 2
        exit 1
      }
      if (starts != 1 || host <= 0) exit 2
      if (hpub_fail || hpub_bad || ppub_bad || hprof_bad) exit 2
      if (hpub_ok == 0 && ppub_ok == 0 && hprof_ok == 0) exit 1
      if (hpub_ok > 1 || ppub_ok > 1 || hprof_ok > 1) exit 2
      # GATE-3：权威 commit 必须绑定独立观测到的唯一 :hs PID，且精确绑定
      # (pkg, runId, scene)；header PID 与 hostPid 自洽不能替代真实 :hs 观测。
      if (ppub_ok == 1) {
        if (hs_bad || hs_count != 1 || hs_pid <= 0) exit 2
        if (commit_pid != hs_pid || commit_hostpid != hs_pid) exit 2
      }
      # GATE-3：LOC_PROFILE_PUBLISH 是 :hs 的权威 registry commit。后续 fan-out
      # 回执缺失时，只要这条 commit 唯一且合法，本轮所有权仍然成立（清理必须
      # 执行）；畸形/失败/重复回执仍返回 2，由调用方保守登记清理。
      if (hpub_ok == 1 && ppub_ok == 1 && hv != pv) exit 2
      if (hprof_ok == 1 && ppub_ok == 1 \
          && (hv2 != pv || pph != hph || pfm != hfm)) exit 2
      if (hpub_ok == 1 && hprof_ok == 1 && hpu != hpu2) exit 2
      if (ppub_ok == 1) exit 0
      exit 2
    }'
}

# 清理捕获的精确 join（stdin，单次 clear action 的 logcat）：
#   * 唯一 LOC_PROFILE_CLEAR(pkg) == 权威版本 V/gen G/found F；
#   * 该 pkg 的每条 LOC_PROFILE_PUSH 都 join (V, G)，found=false/enabled=false/
#     applied=true/teardownOk=true，且显式 appliedActive=false（如出现）；
#   * SMOKE clear 回执的 existed 必须等于 LOC_PROFILE_CLEAR 的 found。
# 返回 0=精确一致；1=不一致/缺失。
profile_clear_join_stream() {
  local pkg="$1" rid="$2"
  awk -v pkg="$pkg" -v rid="$rid" '
    function msg_of(line,   n) {
      if (line !~ /^[0-9][0-9]-[0-9][0-9] [0-9][0-9]:[0-9][0-9]:[0-9][0-9]\.[0-9][0-9][0-9] +[0-9]+ +[0-9]+ +[VDIWEFA] +Container: /) return ""
      n = index(line, "Container: ")
      return substr(line, n + length("Container: "))
    }
    function fld(s, key,   n, a, i, seen, v) {
      seen = 0; v = ""
      n = split(s, a, " ")
      for (i = 1; i <= n; i++) {
        if (index(a[i], key "=") == 1) { seen++; v = substr(a[i], length(key) + 2) }
      }
      if (seen > 1) FIELDDUP = 1
      return v
    }
    function line_pid(line,   a, n) {
      n = split(line, a, " ")
      return (n >= 3 && a[3] ~ /^[0-9]+$/) ? (a[3] + 0) : 0
    }
    BEGIN { bad = 0; clears = 0; pushes = 0; smokes = 0; clear_pid = 0 }
    {
      line = $0
      if (line ~ /\r$/) line = substr(line, 1, length(line) - 1)
      if (index(line, "\r") > 0) { bad = 1; next }
      FIELDDUP = 0
      msg = msg_of(line)
      if (msg == "") next
      if (index(msg, "LOC_PROFILE_CLEAR ") == 1) {
        p = fld(msg, "pkg"); en = fld(msg, "enabled")
        g = fld(msg, "gen"); v = fld(msg, "registryVersion")
        f = fld(msg, "found")
        hsh = fld(msg, "profileHash"); fm = fld(msg, "faultMask")
        if (p != pkg || FIELDDUP || en != "false" \
            || g !~ /^[0-9]+$/ || g + 0 < 1 \
            || v !~ /^[0-9]+$/ || v + 0 <= 0 \
            || !(f == "true" || f == "false") \
            || hsh !~ /^([0-9A-Fa-f]{6,64}|none)$/ \
            || fm !~ /^[0-9]+$/) { bad = 1; next }
        clears++
        cv = v + 0; cg = g + 0; cf = f; clear_pid = line_pid(line)
        next
      }
      if (index(msg, "LOC_PROFILE_PUSH ") == 1) {
        p = fld(msg, "pkg")
        if (p != pkg) { bad = 1; next }
        proc = fld(msg, "process")
        fo = fld(msg, "found"); en = fld(msg, "enabled")
        g = fld(msg, "gen"); v = fld(msg, "registryVersion")
        pv = fld(msg, "pendingVersion"); uv = fld(msg, "publishedVersion")
        av = fld(msg, "appliedVersion"); ap = fld(msg, "applied")
        td = fld(msg, "teardownOk"); aa = fld(msg, "appliedActive")
        if (FIELDDUP || !(proc == pkg || proc == pkg ":remote") \
            || fo != "false" || en != "false" \
            || g !~ /^[0-9]+$/ || v !~ /^[0-9]+$/ \
            || pv !~ /^[0-9]+$/ || uv !~ /^[0-9]+$/ \
            || av !~ /^[0-9]+$/ || ap != "true" || td != "true") {
          bad = 1
          next
        }
        # GATE-6：clear 回执必须显式 appliedActive=false，省略不放行。
        if (aa != "false") { bad = 1; next }
        pushes++
        push_v[pushes] = v + 0
        push_g[pushes] = g + 0
        push_pv[pushes] = pv + 0
        push_uv[pushes] = uv + 0
        push_av[pushes] = av + 0
        next
      }
      if (index(msg, "SMOKE LOCPROFILE clear ") == 1) {
        rest = substr(msg, length("SMOKE LOCPROFILE clear ") + 1)
        p = fld(rest, "pkg"); ok = fld(rest, "ok")
        ex = fld(rest, "existed"); r = fld(rest, "run_id")
        if (p != pkg) next
        if (FIELDDUP || ok != "true" || !(ex == "true" || ex == "false") \
            || r != rid) { bad = 1; next }
        smokes++
        sx = ex
        next
      }
    }
    END {
      # force-stop 之后槽位已死，clear 可能没有任何 LOC_PROFILE_PUSH；此时
      # 仅以权威 LOC_PROFILE_CLEAR + SMOKE 回执核对，真实的逐槽 join 由场景
      # 解析器在 force-stop 之前的 logcat 上完成。
      if (bad || clears != 1 || smokes != 1) exit 1
      if (sx != cf) exit 1
      for (i = 1; i <= pushes; i++) {
        if (push_v[i] != cv || push_g[i] != cg || push_pv[i] != cv \
            || push_uv[i] != cv || push_av[i] != cv) exit 1
      }
      exit 0
    }'
}

# ---------------------------------------------------------------- 归档脱敏

# 发布脱敏副本并强制二次复扫：0 干净；2 发布后仍泄露（fail-closed）；3 崩溃。
publish_redacted_logcat() {
  local raw="$1" dest="$2" rc=0
  logcat_publish "$raw" "$dest" || rc=$?
  case "$rc" in
    0) ;;
    2) echo "LOGCAT_REDACT_LEAK dest=$dest" >&2 ;;
    3) echo "LOGCAT_CRASH dest=$dest" >&2 ;;
    *) echo "LOGCAT_REDACT_FAIL dest=$dest rc=$rc" >&2 ;;
  esac
  return "$rc"
}

# 唯一一次三态分类：emulator / physical / unknown。
# 空 qemu + 任意硬件名不足以判 physical，必须有正向真机特征。
classify_device() {
  local serial="$1" qemu="$2" boot_qemu="$3" hw="$4" chars="$5"
  local prod_chars="$6" platform="$7" boot_serial="$8" model="$9"
  local emu=0 positive=0
  case "$serial" in emulator-*) emu=1 ;; esac
  [[ "$qemu" == "1" || "$boot_qemu" == "1" ]] && emu=1
  case "$hw" in ranchu|goldfish|cutf_cvm|vbox*) emu=1 ;; esac
  case "$platform" in goldfish|ranchu) emu=1 ;; esac
  case "$chars:$prod_chars" in *emulator*) emu=1 ;; esac
  # qemu 属性只允许空/0/1；其它值无法判定。
  case "$qemu" in ""|0|1) ;; *) printf 'unknown'; return 0 ;; esac
  case "$boot_qemu" in ""|0|1) ;; *) printf 'unknown'; return 0 ;; esac
  if (( emu == 1 )); then
    printf 'emulator'
    return 0
  fi
  [[ -n "$boot_serial" && "$boot_serial" == "$serial" \
     && "$boot_serial" =~ ^[A-Za-z0-9]{4,32}$ ]] && positive=$((positive + 1))
  [[ -n "$model" && "$model" != sdk* && "$model" != "Android SDK"* ]] \
    && positive=$((positive + 1))
  [[ -n "$platform" ]] && positive=$((positive + 1))
  [[ -n "$hw" ]] && positive=$((positive + 1))
  if (( positive == 4 )); then
    printf 'physical'
  else
    printf 'unknown'
  fi
}

# 精确路径探测分类（纯函数）：PRESENT / MISSING / TRANSPORT / ERROR。
#
# rc=0 与 rc!=0 一律先校验“唯一一条记录、精确目标路径”的输出：
#   * rc=0 只接受唯一一条记录恰好等于目标路径；权限/IO/传输错误或多余记录都是 ERROR。
#   * rc!=0 只接受唯一一条纯 ENOENT；adb 传输错误先归 TRANSPORT，绝不当作 MISSING。
#   * P1-15：保留原始捕获记录边界，只剥离末尾**单个** LF 或 CRLF；路径后附加
#     空白行、空 CRLF 记录或裸 CR 一律保留并因此精确匹配失败。
# 结果写入 PROBE_NORM 全局变量（不能用 $(...) 回传：命令替换会再次裁掉
# 尾随换行，恰好把要保留的“空记录”吞掉）。
normalize_probe_output() {
  local text="$1"
  if [[ "$text" == *$'\r\n' ]]; then
    text="${text%$'\r\n'}"
  elif [[ "$text" == *$'\n' ]]; then
    text="${text%$'\n'}"
  fi
  PROBE_NORM="$text"
}

classify_probe_output() {
  local p="$1" rc="$2" out="$3" norm nl rest
  normalize_probe_output "$out"
  norm="$PROBE_NORM"
  if printf '%s' "$norm" | grep -Eqi 'error: device|device offline|no devices|more than one device|cannot connect|protocol fault|failed to get feature set|adb server|transport error'; then
    PROBE_KIND=TRANSPORT
    return 0
  fi
  if printf '%s' "$norm" | grep -Eqi 'permission denied|operation not permitted|i/o error|input/output error|read-only file system|not a directory|device or resource busy|too many levels of symbolic links|invalid argument|function not implemented|cross-device link'; then
    PROBE_KIND=ERROR
    return 0
  fi
  # 记录数：空捕获=0；保留的每个 LF 都分隔一条独立记录（末尾 LF 后的空
  # 记录同样计数）。绝不像 awk NR 那样把 "x\n" 当成 1 条记录。
  if [[ -z "$norm" ]]; then
    nl=0
  else
    nl=1
    rest="$norm"
    while [[ "$rest" == *$'\n'* ]]; do
      nl=$((nl + 1))
      rest="${rest#*$'\n'}"
    done
  fi
  if [[ "$nl" != "1" ]]; then
    PROBE_KIND=ERROR
    return 0
  fi
  if (( rc == 0 )); then
    case "$norm" in
      "$p"|"'$p'"|"\"$p\"")
        PROBE_KIND=PRESENT
        ;;
      *)
        PROBE_KIND=ERROR
        ;;
    esac
    return 0
  fi
  case "$norm" in
    "ls: $p: No such file or directory"|"$p: No such file or directory"|\
    "ls: '$p': No such file or directory"|"'$p': No such file or directory"|\
    "ls: \"$p\": No such file or directory")
      PROBE_KIND=MISSING
      ;;
    *)
      PROBE_KIND=ERROR
      ;;
  esac
}

probe_path_exact() {
  local p="$1" raw mark
  # 在命令替换内追回原始记录边界：先发一个哨兵再写入退出码，随后整体剥离，
  # 不依赖 $(...) 对尾随换行的裁剪（那会把空 CRLF 记录静默吞掉）。
  raw="$("${ADB_CMD[@]}" shell "ls -d '$p'" 2>&1; \
    _rc=$?; printf '\037%d' "$_rc"; exit "$_rc")"
  PROBE_RC=$?
  mark="${raw##*$'\037'}"
  PROBE_OUT="${raw%$'\037'*}"
  if [[ ! "$mark" =~ ^[0-9]+$ ]]; then
    PROBE_RC=255
    PROBE_OUT="$raw"
  fi
  classify_probe_output "$p" "$PROBE_RC" "$PROBE_OUT"
}

gate() {
  local id="$1" ok="$2" msg="$3" wrt=0
  # GATE-4：失败门禁先置 fail=1，绝不依赖证据写入是否成功。
  if [[ "$ok" != "PASS" ]]; then
    fail=1
  fi
  printf '%s\t%s\t%s\n' "$id" "$ok" "$msg" >> "$GATES" || wrt=1
  if (( wrt != 0 )); then
    fail=1
    echo "GATE_WRITE_FAIL id=$id" >&2
    return 1
  fi
  if [[ "$ok" == "PASS" ]]; then
    write_stdout 'PASS  %s' "$msg" || return 1
  else
    write_stdout 'FAIL  %s' "$msg" || return 1
  fi
  return 0
}

fail_now() {
  gate "$1" FAIL "$2"
  exit 1
}

# ---------------------------------------------------------------- adb 封装

adb_run() {
  local desc="$1" rc=0
  shift
  "${ADB_CMD[@]}" "$@" >/dev/null 2>&1 || rc=$?
  if (( rc != 0 )); then
    fail_now G_LOC_ADB_FAIL "adb $desc exited $rc"
  fi
}

adb_text() {
  local desc="$1" rc=0 out=""
  shift
  out="$("${ADB_CMD[@]}" "$@" 2>/dev/null)" || rc=$?
  if (( rc != 0 )); then
    echo "ADB_FAIL desc=$desc rc=$rc" >&2
    return "$rc"
  fi
  printf '%s' "${out//$'\r'/}"
}

# ---------------------------------------------------------------- 采集纪元

# GATE-7：runner 独立记录真实 UTC 启动 epoch 与设备时区偏移，作为解析器唯一
# 权威锚点。解析器禁止再从样本数据反推时区（否则整体 6 小时偏移可自洽通过）。
EPOCH_ANCHOR=""

# 纯函数：`date +%z` 的 ±HHMM 偏移 -> 分钟；非法或越界即失败。
tz_offset_minutes() {
  local s="${1:-}" sign hh mm
  [[ "$s" =~ ^[+-][0-9]{4}$ ]] || return 1
  sign="${s:0:1}"
  hh="${s:1:2}"
  mm="${s:3:2}"
  (( 10#$hh <= 14 && 10#$mm < 60 )) || return 1
  local out=$(( 10#$hh * 60 + 10#$mm ))
  [[ "$sign" == "-" ]] && out=$(( -out ))
  printf '%s' "$out"
}

record_epoch_anchor() {
  local utc_s="" offset_s="" tzname="" offset_min=""
  utc_s="$(adb_text "utc epoch" shell date -u +%s)" || return 1
  offset_s="$(adb_text "device tz" shell date +%z)" || return 1
  tzname="$(adb_text "device tz name" shell getprop persist.sys.timezone)" \
    || tzname=""
  [[ "$utc_s" =~ ^[0-9]{9,12}$ ]] \
    || { echo "EPOCH_ANCHOR_BAD utc=$utc_s" >&2; return 1; }
  offset_min="$(tz_offset_minutes "$offset_s")" \
    || { echo "EPOCH_ANCHOR_BAD tz=$offset_s" >&2; return 1; }
  : > "$OUT/epoch_anchor.txt" || return 1
  local _ms=$(( 10#$utc_s * 1000 ))
  append_evidence "$OUT/epoch_anchor.txt" '%s\n' "schema=1" || return 1
  append_evidence "$OUT/epoch_anchor.txt" '%s\n' "source=adb-date" || return 1
  append_evidence "$OUT/epoch_anchor.txt" '%s\n' "run_id=$RUN_ID" || return 1
  append_evidence "$OUT/epoch_anchor.txt" '%s\n' "serial=$SERIAL" || return 1
  append_evidence "$OUT/epoch_anchor.txt" '%s\n' \
    "utc_epoch_ms=$_ms" || return 1
  append_evidence "$OUT/epoch_anchor.txt" '%s\n' \
    "offset_minutes=$offset_min" || return 1
  append_evidence "$OUT/epoch_anchor.txt" '%s\n' \
    "device_timezone=${tzname:-unknown}" || return 1
  EPOCH_ANCHOR="$OUT/epoch_anchor.txt"
  printf 'utc_epoch_ms=%s offset_minutes=%s tz=%s' \
    "$(( 10#$utc_s * 1000 ))" "$offset_min" "${tzname:-unknown}"
  return 0
}

# 逐条证据写入：每条都必须返回 0，绝不把多条写入成组只测最后一条。
append_evidence() {
  local file="$1"
  shift
  printf "$@" >> "$file" \
    || { echo "EVIDENCE_WRITE_FAIL file=$file" >&2; fail=1; return 1; }
  return 0
}

# ---------------------------------------------------------------- 清理日志

clog() {
  printf '%s\n' "$*" >> "$CLEANUP_LOG" || CLEANUP_LOG_FAIL=1
}

pending_add() {
  local s="$1" x
  for x in ${PENDING_DIAG[@]+"${PENDING_DIAG[@]}"}; do
    [[ "$x" == "$s" ]] && return 0
  done
  PENDING_DIAG+=("$s")
}

pending_remove() {
  local s="$1" out=()
  local x
  for x in ${PENDING_DIAG[@]+"${PENDING_DIAG[@]}"}; do
    [[ "$x" == "$s" ]] || out+=("$x")
  done
  PENDING_DIAG=(${out[@]+"${out[@]}"})
}

# ---------------------------------------------------------------- nonce / 遥测

mint_diag_nonce() {
  local target="$1" out="" rc=0 nonce=""
  out="$("${ADB_CMD[@]}" shell content call \
    --uri content://com.elegy.container.diag \
    --method mintLaunchNonce --extra "target:s:$target" 2>&1)" || rc=$?
  if (( rc != 0 )); then
    echo "MINT_NONCE_FAIL target=$target rc=$rc out=[$out]" >&2
    return 1
  fi
  if [[ "$out" =~ nonce=([0-9a-f]{64}) ]]; then
    nonce="${BASH_REMATCH[1]}"
  fi
  if [[ -z "$nonce" ]]; then
    echo "MINT_NONCE_FAIL target=$target out=[$out]" >&2
    return 1
  fi
  printf '%s' "$nonce"
}

# 清理指定 diag 场景并归档回执；成功后从待清理台账移除。
diag_clear_scene() {
  local scene="$1" file="$2" rc=0
  "${ADB_CMD[@]}" shell content call \
    --uri content://com.elegy.container.diag --method clearDiag \
    --extra "run_id:s:$RUN_ID" --extra "scene:s:$scene" >"$file" 2>&1 || rc=$?
  if (( rc != 0 )) || ! diag_receipt_stream "$RUN_ID" "$scene" < "$file"; then
    clog "DIAG_CLEAR_FAIL scene=$scene rc=$rc file=$file"
    DIAG_CLEAR_FAIL=1
    return 1
  fi
  pending_remove "$scene"
  return 0
}

# ---------------------------------------------------------------- 采集器

device_stamp() {
  local out="" rc=0
  out="$("${ADB_CMD[@]}" shell "date '+%m-%d %H:%M:%S.000'" 2>/dev/null)" || rc=$?
  if (( rc != 0 )); then
    echo "COLLECTOR_STAMP_FAIL rc=$rc" >&2
    return 1
  fi
  printf '%s' "${out//$'\r'/}"
}

start_collector() {
  local dest="$1" scene="$2" rc=0
  COLLECTOR_DEST="$dest"
  COLLECTOR_SCENE="$scene"
  if [[ -n "${COLLECTOR_RAW:-}" ]]; then
    logcat_raw_close
    COLLECTOR_RAW=""
  fi
  logcat_raw_open || return 1
  COLLECTOR_RAW="$LOGCAT_RAW_FILE"
  : > "$COLLECTOR_RAW" || { logcat_raw_close; COLLECTOR_RAW=""; return 1; }
  LOG_CURSOR="$(device_stamp)" \
    || { logcat_raw_close; COLLECTOR_RAW=""; return 1; }
  sleep 1
  # 协议行全部在 main 缓冲；`-b all` 会引入大量 events/system 噪音并抬高
  # logd 丢弃关键首行的概率（曾丢过 LOC_SCENE_START）。crash 缓冲单独采集。
  "${ADB_CMD[@]}" logcat -b main -v threadtime -T "$LOG_CURSOR" \
    >"$COLLECTOR_RAW" 2>&1 &
  COLLECTOR_PID=$!
  sleep 0.4
  if ! kill -0 "$COLLECTOR_PID" 2>/dev/null; then
    COLLECTOR_PID=""
    logcat_raw_close
    COLLECTOR_RAW=""
    return 1
  fi
  return 0
}

collector_alive() {
  [[ -n "${COLLECTOR_PID:-}" ]] || return 1
  kill -0 "$COLLECTOR_PID" 2>/dev/null
}

# 返回 0=正常停止；1=采集器提前退出/等待失败；2=发布后泄露；3=崩溃；
# 4=脱敏工具失败。无论哪种路径都先把非公开原始流脱敏发布。
stop_collector() {
  local rc=0 prc=0 died=0
  if [[ -n "${COLLECTOR_PID:-}" ]]; then
    if ! kill -0 "$COLLECTOR_PID" 2>/dev/null; then
      clog "COLLECTOR_DIED pid=$COLLECTOR_PID cursor=$LOG_CURSOR"
      COLLECTOR_PID=""
      died=1
    else
      kill -TERM "$COLLECTOR_PID" 2>/dev/null || true
      wait "$COLLECTOR_PID" || rc=$?
      COLLECTOR_PID=""
      if (( rc != 0 && rc != 143 )); then
        clog "COLLECTOR_EXIT rc=$rc"
        died=1
      fi
    fi
  fi
  if [[ -n "${COLLECTOR_RAW:-}" ]]; then
    # GATE-3：丢弃私有捕获之前先按本轮 runId 的权威 registry commit 登记归属；
    # 即使随后归档发布失败，两个 guest 的清理核对也不会漏。
    track_published_guests "$COLLECTOR_RAW" "$COLLECTOR_SCENE" || true
    publish_redacted_logcat "$COLLECTOR_RAW" "$COLLECTOR_DEST" || prc=$?
    logcat_raw_close
    COLLECTOR_RAW=""
  fi
  (( prc != 0 )) && return "$prc"
  (( died != 0 )) && return 1
  return 0
}

# 证据采集（如 crash 缓冲）：脱敏发布成功即可，崩溃本身由调用方判定。
capture_evidence() {
  local dest="$1" rc=0
  shift
  logcat_capture "$dest" "$@" || rc=$?
  if (( rc == 2 || rc == 4 )); then
    echo "EVIDENCE_REDACT_FAIL dest=$dest rc=$rc" >&2
    return 1
  fi
  return 0
}

wait_marker() {
  local file="$1" needle="$2" timeout="$3"
  local src="${COLLECTOR_RAW:-$file}" deadline=$((SECONDS + timeout))
  while (( SECONDS < deadline )); do
    if [[ -n "$src" && -f "$src" ]] && grep -qF "$needle" "$src"; then
      return 0
    fi
    sleep 1
  done
  return 1
}

# ---------------------------------------------------------------- 归属

register_owned() {
  local p="$1" x
  [[ -n "$p" ]] || return 0
  for x in ${OWNED_PATHS[@]+"${OWNED_PATHS[@]}"}; do
    [[ "$x" == "$p" ]] && return 0
  done
  OWNED_PATHS+=("$p")
}

touch_pkg() {
  local p="$1" x
  for x in ${TOUCHED_PKGS[@]+"${TOUCHED_PKGS[@]}"}; do
    [[ "$x" == "$p" ]] && return 0
  done
  TOUCHED_PKGS+=("$p")
}

# 精确路径独占创建：先 ENOENT 探测，再 shell noclobber 原子创建；成功后才登记归属。
# 绝不 push/cp 覆盖既有对象，也绝不把“仅准备失败的路径”计入本轮清理。
exclusive_create() {
  local path="$1" rc=0
  probe_path_exact "$path"
  case "$PROBE_KIND" in
    MISSING) ;;
    PRESENT) echo "EXCLUSIVE_EXISTS path=$path" >&2; return 1 ;;
    *) echo "EXCLUSIVE_PROBE_$PROBE_KIND path=$path rc=$PROBE_RC out=[$PROBE_OUT]" >&2; return 1 ;;
  esac
  "${ADB_CMD[@]}" shell "set -C; : > '$path'" >/dev/null 2>&1 || rc=$?
  if (( rc != 0 )); then
    echo "EXCLUSIVE_CREATE_FAIL path=$path rc=$rc" >&2
    return 1
  fi
  register_owned "$path"
  return 0
}

stage_apk() {
  local src="$1" outvar="$2" sha name tmp dst got rc=0
  sha="$(shasum -a 256 "$src" 2>/dev/null | awk 'NR==1{print $1}')" || return 1
  sha_valid "$sha" || return 1
  name="/data/local/tmp/loc-$RUN_ID-$sha.apk"
  tmp="$STAGED/.tmp-$sha-$RUN_ID-$$"
  dst="$STAGED/$sha"

  # 1) 上传路径：本轮独占创建后才 push；push 失败时该空文件仍归本轮清理。
  exclusive_create "$name" || return 1
  rc=0
  "${ADB_CMD[@]}" push "$src" "$name" >/dev/null 2>&1 || rc=$?
  (( rc == 0 )) || { echo "STAGE_PUSH_FAIL path=$name rc=$rc" >&2; return 1; }
  got="$(adb_text "pushed sha" shell sha256sum "$name" | awk 'NR==1{print $1}')"
  [[ "$got" == "$sha" ]] || { echo "STAGE_PUSH_SHA path=$name" >&2; return 1; }

  # 2) 目标快照：同 sha 已存在且逐字节一致才复用；否则独占创建临时路径。
  probe_path_exact "$dst"
  case "$PROBE_KIND" in
    PRESENT)
      got="$(adb_text "staged sha" shell sha256sum "$dst" | awk 'NR==1{print $1}')"
      if [[ "$got" == "$sha" ]]; then
        printf -v "$outvar" '%s' "$dst"
        clog "STAGE_REUSE path=$dst sha=$sha"
        return 0
      fi
      echo "STAGE_EXIST_MISMATCH path=$dst got=$got want=$sha" >&2
      return 1
      ;;
    MISSING)
      ;;
    *)
      echo "STAGE_PROBE_ERROR path=$dst kind=$PROBE_KIND rc=$PROBE_RC out=[$PROBE_OUT]" >&2
      return 1
      ;;
  esac

  exclusive_create "$tmp" || return 1
  rc=0
  "${ADB_CMD[@]}" shell "cp '$name' '$tmp' && chown $APP_UID '$tmp' \
    && chmod 400 '$tmp' && restorecon '$tmp'" >/dev/null 2>&1 || rc=$?
  (( rc == 0 )) || { echo "STAGE_COPY_FAIL path=$tmp rc=$rc" >&2; return 1; }
  got="$(adb_text "tmp sha" shell sha256sum "$tmp" | awk 'NR==1{print $1}')"
  [[ "$got" == "$sha" ]] || { echo "STAGE_TMP_SHA path=$tmp" >&2; return 1; }

  # 3) ln 原子且拒绝覆盖已有 inode；成功后才登记目标归属。
  rc=0
  "${ADB_CMD[@]}" shell "ln '$tmp' '$dst'" >/dev/null 2>&1 || rc=$?
  if (( rc != 0 )); then
    echo "STAGE_LINK_FAIL path=$dst rc=$rc" >&2
    return 1
  fi
  register_owned "$dst"
  "${ADB_CMD[@]}" shell "rm -f '$tmp'" >/dev/null 2>&1 || true
  got="$(adb_text "dst sha" shell sha256sum "$dst" | awk 'NR==1{print $1}')"
  [[ "$got" == "$sha" ]] || { echo "STAGE_DST_SHA path=$dst" >&2; return 1; }
  clog "STAGE_CREATE path=$dst sha=$sha"
  printf -v "$outvar" '%s' "$dst"
  return 0
}

# ---------------------------------------------------------------- 清理

cleanup_profile() {
  local pkg="$1" action="$2" rc=0 nonce="" cap=0
  local file="$OUT/cleanup_${action}_${pkg}.txt"
  "${ADB_CMD[@]}" logcat -c >/dev/null 2>&1 || rc=$?
  if (( rc != 0 )); then
    clog "CLEANUP_LOGCAT_CLEAR_FAIL pkg=$pkg action=$action rc=$rc"
    return 1
  fi
  nonce="$(mint_diag_nonce "$CLASS_PROFILE")" \
    || { clog "CLEANUP_NONCE_FAIL pkg=$pkg action=$action"; return 1; }
  "${ADB_CMD[@]}" shell am start -W -n "$PROFILE_ACT" \
    --es action "$action" --es profile_pkg "$pkg" --es run_id "$RUN_ID" \
    --ez diagLog true --es _c_diag_nonce "$nonce" >/dev/null 2>&1 || rc=$?
  if (( rc != 0 )); then
    clog "CLEANUP_START_FAIL pkg=$pkg action=$action rc=$rc"
    return 1
  fi
  sleep 2
  # GATE-1/REG-4：cleanup_* 捕获与 logcat_* 走同一条私有临时流 -> 崩溃扫描
  # -> 脱敏 -> 发布前复扫 -> 零泄露才发布通道；绝无直接写归档路径的分支。
  logcat_capture_to "$file" "${ADB_CMD[@]}" logcat -v threadtime -d \
    || cap=$?
  if (( cap != 0 )); then
    clog "CLEANUP_LOGCAT_READ_FAIL pkg=$pkg action=$action rc=$cap"
    return 1
  fi
  if ! profile_receipt_stream "$pkg" "$action" "$RUN_ID" < "$file"; then
    clog "CLEANUP_RECEIPT_FAIL pkg=$pkg action=$action file=$file"
    return 1
  fi
  if [[ "$action" == "clear" ]] \
      && ! profile_clear_join_stream "$pkg" "$RUN_ID" < "$file"; then
    # GATE-6：清理回执必须与权威 LOC_PROFILE_CLEAR 的版本/slot 精确 join。
    clog "CLEANUP_CLEAR_JOIN_FAIL pkg=$pkg file=$file"
    return 1
  fi
  clog "PROFILE_CLEANUP_OK pkg=$pkg action=$action"
  return 0
}

# GATE-3：按 (runId, scene, hostPid) 绑定的发布回执精确判定本轮发布过哪些客体。
# 绝不使用未绑定的 LOC_HOST_PROFILE 子串推断所有权。
GUEST_PKGS=(com.elegy.guestapp com.elegy.guestapp2)
SCENES=(coherent neg_mock_flag neg_divergent_provider neg_jump
        neg_bad_nmea_checksum neg_gnss_cell_mismatch)

# GATE-3：权威 registry commit（:hs 的 LOC_PROFILE_PUBLISH）单独判定所有权。
# 它先于 fan-out 发生，因此即使 Activity 侧回执缺失/畸形，也必须据此清理。
# 返回 0=恰好一条绑定 (pkg, runId, scene) 且绑定独立观测 :hs PID 的合法
# commit；1=无；2=相关 commit 畸形/重复。
registry_commit_stream() {
  local pkg="$1" rid="$2" scn="$3"
  awk -v pkg="$pkg" -v rid="$rid" -v scn="$scn" \
      -v hsproc="com.elegy.container:hs" '
    function msg_of(line,   n) {
      if (line !~ /^[0-9][0-9]-[0-9][0-9] [0-9][0-9]:[0-9][0-9]:[0-9][0-9]\.[0-9][0-9][0-9] +[0-9]+ +[0-9]+ +[VDIWEFA] +Container: /) return ""
      n = index(line, "Container: ")
      return substr(line, n + length("Container: "))
    }
    function fld(s, key,   n, a, i, seen, v) {
      seen = 0; v = ""
      n = split(s, a, " ")
      for (i = 1; i <= n; i++) {
        if (index(a[i], key "=") == 1) { seen++; v = substr(a[i], length(key) + 2) }
      }
      if (seen > 1) FIELDDUP = 1
      return v
    }
    function line_pid(line,   a, n) {
      n = split(line, a, " ")
      return (n >= 3 && a[3] ~ /^[0-9]+$/) ? (a[3] + 0) : 0
    }
    BEGIN {
      bad = 0; ok = 0
      hs_count = 0; hs_pid = 0; hs_bad = 0
      commit_pid = 0; commit_hostpid = 0
    }
    {
      line = $0
      if (line ~ /\r$/) line = substr(line, 1, length(line) - 1)
      frame_bad = (index(line, "\r") > 0)
      FIELDDUP = 0
      msg = msg_of(line)
      if (msg == "") next
      if (index(msg, "DIAG_GATE_ONCREATE ") == 1) {
        pr = fld(msg, "process"); pp = fld(msg, "pid")
        if (pr != hsproc) next
        if (FIELDDUP || pp !~ /^[0-9]+$/ || pp + 0 <= 0) { hs_bad = 1; next }
        if (line_pid(line) != pp + 0) { hs_bad = 1; next }
        hs_count++
        hs_pid = pp + 0
        next
      }
      if (index(msg, "LOC_PROFILE_PUBLISH ") != 1) next
      p = fld(msg, "pkg"); r = fld(msg, "runId"); s = fld(msg, "scene")
      if (p != pkg) next
      # 其它轮次/场景的 commit 不属于本轮的畸形记录，直接忽略；无关行的
      # 内部 CR 也不得把所有权状态改写成“畸形 owned”。
      if (r != rid) next
      if (s != scn) next
      if (frame_bad) { bad = 1; next }
      v = fld(msg, "registryVersion"); hp = fld(msg, "hostPid")
      en = fld(msg, "enabled"); ap = fld(msg, "applied")
      gen = fld(msg, "gen"); ph = fld(msg, "profileHash")
      fm = fld(msg, "faultMask")
      if (FIELDDUP || v !~ /^[0-9]+$/ || v + 0 <= 0 \
          || hp !~ /^[0-9]+$/ || en != "true" || ap != "true" \
          || gen !~ /^[0-9]+$/ || ph !~ /^[0-9A-Fa-f]{6,64}$/ \
          || fm !~ /^[0-9]+$/) { bad = 1; next }
      if (line_pid(line) != hp + 0) { bad = 1; next }
      commit_pid = line_pid(line); commit_hostpid = hp + 0
      ok++
    }
    END {
      if (bad || ok > 1) exit 2
      if (ok == 1) {
        if (hs_bad || hs_count != 1 || hs_pid <= 0) exit 2
        if (commit_pid != hs_pid || commit_hostpid != hs_pid) exit 2
        exit 0
      }
      exit 1
    }'
}

# 在丢弃私有原始捕获之前，按权威 commit 登记本轮已发布客体；任何畸形/重复
# commit 都保守地登记为“owned”并置失败标志，绝不提前中止或漏清理。
track_published_guests() {
  local src="$1" scn="$2" pkg rc=0 bad=0
  if [[ -z "$src" || ! -f "$src" || ! -r "$src" ]]; then
    clog "PUBLISH_TRACK_SOURCE_MISSING src=$src"
    PUBLISH_TRACK_FAIL=1
    return 1
  fi
  for pkg in "${GUEST_PKGS[@]}"; do
    registry_commit_stream "$pkg" "$RUN_ID" "$scn" < "$src"
    rc=$?
    case "$rc" in
      0) touch_pkg "$pkg" ;;
      1) ;;
      *) touch_pkg "$pkg"
         clog "PUBLISH_TRACK_INVALID pkg=$pkg src=$src"
         bad=1 ;;
    esac
  done
  (( bad == 0 )) || PUBLISH_TRACK_FAIL=1
  return "$bad"
}

wait_publish_receipt() {
  local dest="$1" pkg="$2" scene="$3" timeout="$4"
  local deadline=$((SECONDS + timeout)) src="" rc=1 bad=0
  while (( SECONDS < deadline )); do
    src="${COLLECTOR_RAW:-$dest}"
    if [[ -n "$src" && -f "$src" ]]; then
      publish_receipt_stream "$pkg" "$RUN_ID" "$scene" < "$src"
      rc=$?
      case "$rc" in
        0) return 0 ;;
        # 采集中的最后一行可能尚未写完整：短暂重试，超时后仍畸形才 fail。
        2) bad=1 ;;
      esac
    fi
    sleep 1
  done
  (( bad == 1 )) && return 2
  return 1
}

collect_published_guests() {
  local scene log pkg rc=1 bad=0
  for scene in "${SCENES[@]}"; do
    log="$OUT/logcat_${scene}.txt"
    if [[ ! -f "$log" ]]; then
      # 归档失败也不能提前结束：所有权已由 stop_collector 在私有流上登记。
      clog "PUBLISH_LOG_MISSING scene=$scene"
      bad=1
      continue
    fi
    for pkg in "${GUEST_PKGS[@]}"; do
      publish_receipt_stream "$pkg" "$RUN_ID" "$scene" < "$log"
      rc=$?
      case "$rc" in
        0) touch_pkg "$pkg" ;;
        1) ;;
        *)
          # 畸形/歧义回执保守地视为已发布，继续核对另一个 guest。
          touch_pkg "$pkg"
          clog "PUBLISH_RECEIPT_INVALID pkg=$pkg scene=$scene"
          bad=1
          ;;
      esac
    done
  done
  return "$bad"
}

do_cleanup() {
  if (( CLEANED == 1 )); then
    return 0
  fi
  CLEANED=1
  local cok=1 pkg p rc=0 src=0
  clog "== cleanup run_id=$RUN_ID serial=$SERIAL"
  if (( CLEANUP_ARMED == 0 )); then
    clog "CLEANUP_SKIPPED not_armed"
    return 0
  fi
  # 1) 先停采集器（保持缓冲完整）；脱敏/复扫/崩溃任何非零都算清理失败。
  src=0
  stop_collector || src=$?
  (( src == 0 )) || { clog "COLLECTOR_STOP_FAIL rc=$src"; cok=0; }
  # 1.5) GATE-3：等本轮全部场景归档完成后，按绑定发布回执精确计算归属客体；
  #      私有流上的权威 commit 登记失败或回执畸形也让本轮清理门禁失败。
  collect_published_guests || cok=0
  (( PUBLISH_TRACK_FAIL == 0 )) || cok=0
  # 2) 再补跑全部未完成 diag_clear（必须在 force-stop 之前，否则 :hs 缓存丢失）。
  for p in ${PENDING_DIAG[@]+"${PENDING_DIAG[@]}"}; do
    diag_clear_scene "$p" "$OUT/diag_clear_${p}.txt" || cok=0
  done
  (( DIAG_CLEAR_FAIL == 0 )) || cok=0
  # 3) force-stop 宿主与本轮触达客体（绝不含预期被拒的 :locprobe）。
  rc=0
  "${ADB_CMD[@]}" shell am force-stop "$PKG" >/dev/null 2>&1 || rc=$?
  (( rc == 0 )) || { clog "FORCE_STOP_FAIL pkg=$PKG rc=$rc"; cok=0; }
  for pkg in ${TOUCHED_PKGS[@]+"${TOUCHED_PKGS[@]}"}; do
    [[ "$pkg" == "$PKG" ]] && continue
    rc=0
    "${ADB_CMD[@]}" shell am force-stop "$pkg" >/dev/null 2>&1 || rc=$?
    (( rc == 0 )) || { clog "FORCE_STOP_FAIL pkg=$pkg rc=$rc"; cok=0; }
  done
  # 4) 逐包 clear + get(found=false) 回执；两条回执逐条检查返回值。
  for pkg in ${TOUCHED_PKGS[@]+"${TOUCHED_PKGS[@]}"}; do
    [[ "$pkg" == "$PKG" ]] && continue
    cleanup_profile "$pkg" clear || cok=0
    cleanup_profile "$pkg" get || cok=0
  done
  # 5) 归属路径：rm 后逐条显式 ENOENT 探测。
  for p in ${OWNED_PATHS[@]+"${OWNED_PATHS[@]}"}; do
    rc=0
    "${ADB_CMD[@]}" shell "rm -f '$p'" >/dev/null 2>&1 || rc=$?
    (( rc == 0 )) || { clog "RM_FAIL path=$p rc=$rc"; cok=0; }
    probe_path_exact "$p"
    if [[ "$PROBE_KIND" == "MISSING" ]]; then
      clog "ABSENT code=$PROBE_RC enoent=1 path=$p out=[$PROBE_OUT]"
    else
      clog "NOT_ABSENT kind=$PROBE_KIND rc=$PROBE_RC path=$p out=[$PROBE_OUT]"
      cok=0
    fi
  done
  clog "OWNED_COUNT=${#OWNED_PATHS[@]}"
  (( ${#OWNED_PATHS[@]} > 0 )) || cok=0
  (( CLEANUP_LOG_FAIL == 0 )) || cok=0
  if (( cok == 1 )); then
    gate G_LOC_CLEANUP PASS "profiles cleared and this-round owned paths removed" \
      || cok=0
    gate G_LOC_CLEANUP_VERIFY PASS "explicit ENOENT receipts (OWNED_COUNT=${#OWNED_PATHS[@]})" \
      || cok=0
  else
    gate G_LOC_CLEANUP FAIL "profile/path cleanup failed" || cok=0
    gate G_LOC_CLEANUP_VERIFY FAIL "residual config or owned path" || cok=0
  fi
  # GATE-4：任意清理门禁/写入失败都必须向上传播到调用方与最终退出码。
  if (( cok == 1 )); then
    return 0
  fi
  return 1
}

on_exit() {
  local rc=$?
  trap - EXIT INT TERM
  if (( CLEANUP_ARMED == 1 )); then
    do_cleanup || fail=1
  fi
  if (( fail != 0 && rc == 0 )); then
    rc=1
  fi
  exit "$rc"
}

on_signal() {
  local sig="$1" code="$2"
  echo "ABORT signal=$sig"
  fail=1
  exit "$code"
}

trap on_exit EXIT
trap 'on_signal INT 130' INT
trap 'on_signal TERM 143' TERM

# ---------------------------------------------------------------- 脚本自测

script_selftest() {
  local n=0 bad=0
  chk() {
    n=$((n + 1))
    if eval "$1"; then
      write_stdout 'PASS  %s' "$2" || bad=1
    else
      write_stdout 'FAIL  %s' "$2" || bad=1
      bad=1
    fi
  }
  GOOD_SHA="$(printf 'a%.0s' {1..64})"
  chk '! sha_valid ""' "reject empty sha"
  chk '! sha_valid "xyz"' "reject malformed sha"
  chk 'sha_valid "$GOOD_SHA"' "accept 64-hex sha"
  chk 'sha_match "$GOOD_SHA" "$GOOD_SHA"' "accept equal sha"

  # ---- 共享脱敏器（纯内存，0 磁盘写入）
  chk 'python3 -W error -B "$REDACT_TOOL" --selftest >/dev/null' \
    "shared redactor selftest (all-tag ip/mac + A/F/E)"

  chk 'printf "FATAL EXCEPTION: main\n" | crash_scan_stream' \
    "detect record-level FATAL EXCEPTION"
  chk 'printf "12-05 10:00:02.000  5100  5100 F DEBUG   : *** *** *** ***\n" | crash_scan_stream' \
    "detect tombstone header"
  chk 'printf "12-05 10:00:02.000  5100  5100 F libc    : Fatal signal 11 (SIGSEGV)\n" | crash_scan_stream' \
    "detect fatal signal"
  chk 'printf "12-05 10:00:02.000  1891  1891 E ActivityManager: ANR in com.elegy.container\n" | crash_scan_stream' \
    "detect ANR in"
  chk '! printf "12-05 10:00:02.000  5100  5100 I libc    : SIGBUS handler registered\n" | crash_scan_stream' \
    "ignore harmless SIGBUS handler"
  chk '! printf "12-05 10:00:02.000  1891  1891 I ActivityManager: ANR counter reset to 0\n" | crash_scan_stream' \
    "ignore harmless ANR counter"
  chk '! printf "crash_dump=disabled\n" | crash_scan_stream' \
    "ignore crash_dump=disabled"
  chk '! printf "" | crash_scan_stream' "empty crash buffer clean"
  chk 'crash_scan_file "/nonexistent/loc-crash" ; (( $? == 2 ))' \
    "missing crash buffer -> 2"

  # ---- R42/R43：A 优先级与 Python/redactor 共用规则（含小写 abort / Check failed）
  chk 'printf "12-05 10:00:02.000  5100  5100 A DEBUG   : Assertion failed: state==READY\n" | crash_scan_stream' \
    "detect A-priority assertion"
  chk 'printf "12-05 10:00:02.000  5100  5100 A DEBUG   : abort message: not enough memory\n" | crash_scan_stream' \
    "detect A-priority lowercase abort message"
  chk 'printf "12-05 10:00:02.000  5100  5100 A DEBUG   : Check failed: state == READY\n" | crash_scan_stream' \
    "detect A-priority Check failed"
  chk 'printf "12-05 10:00:02.000  5100  5100 F libc    : Abort message: bad fd\n" | crash_scan_stream' \
    "detect F-priority Abort message"
  chk '! printf "12-05 10:00:02.000  5100  5100 A libc    : SIGBUS handler registered\n" | crash_scan_stream' \
    "ignore harmless A-priority info"
  chk 'printf "12-05 10:00:02.000  1891  1891 A ActivityManager: ANR in com.elegy.container\n" | crash_scan_stream' \
    "detect A-priority ANR"

  # ---- 严格路径分类（P1-15：rc=0/rc!=0 都校验唯一精确输出）
  chk 'classify_probe_output /x 0 "/x" && [[ "$PROBE_KIND" == PRESENT ]]' \
    "probe rc=0 exact output -> PRESENT"
  chk 'classify_probe_output /x 0 "ls: /x: Permission denied" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe rc=0 error text -> ERROR"
  chk 'classify_probe_output /x 0 "/x
/y" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe rc=0 multiple lines -> ERROR"
  chk 'classify_probe_output /x 0 "" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe rc=0 empty -> ERROR"
  chk 'classify_probe_output /x 1 "ls: /x: No such file or directory" && [[ "$PROBE_KIND" == MISSING ]]' \
    "probe exact ENOENT -> MISSING"
  chk 'classify_probe_output /x 1 "adb: device offline" && [[ "$PROBE_KIND" == TRANSPORT ]]' \
    "probe transport error -> TRANSPORT"
  chk 'classify_probe_output /x 1 "ls: /x: No such file or directory
ls: /y: Permission denied" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe ENOENT+Permission denied -> ERROR"
  chk 'classify_probe_output /x 1 "ls: /x: Permission denied" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe permission only -> ERROR"
  chk 'classify_probe_output /x 1 "ls: /x: No such file or directory
ls: /z: No such file or directory" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe two lines -> ERROR"
  chk 'classify_probe_output /x 1 "" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe empty output rc!=0 -> ERROR"
  chk 'classify_probe_output /x 2 "ls: /x: I/O error" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe io error -> ERROR"

  # ---- 强类型 profile 回执：完整 threadtime + Container tag + 唯一 STATUS 伴随帧
  local ST='12-05 00:00:00.000  9  9 I Container: SMOKE LOCPROFILE '
  chk "printf '%sget pkg=p1 ok=true found=false none run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "accept typed found=false + STATUS"
  chk "! printf '%sget pkg=p1 ok=true found=false none run_id=r2\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject wrong run_id"
  chk "! printf '%sget pkg=p1 ok=true found=false none run_id=r1x\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject run_id suffix"
  chk "! printf '%sget pkg=p1 ok=true found=true x run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject residual profile"
  chk "! printf '%sget pkg=p1 ok=true found=true x run_id=r1\\n%sget pkg=p1 ok=true found=false x run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject contradictory found records"
  chk "! printf '%sget pkg=p1 ok=true found=false run_id=r1\\n%sget pkg=p1 ok=true found=false run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject duplicate receipts"
  chk "! printf '%sget pkg=p1 ok=true ok=false found=false run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject same-line ok conflict"
  # P1-17：先断言正例基线本身 PASS（含 get 必需的 none token），再注入
  # 矛盾 fail 帧断言 FAIL；否则“正例”本身就是无效帧，反例等于没测。
  chk "printf '%sget pkg=p1 ok=true found=false none run_id=r1\n%sSTATUS action=get pkg=p1 ok=true\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "accept valid success baseline for fail-frame control"
  chk "! printf '%sget pkg=p1 ok=true found=false none run_id=r1\n%sSTATUS action=get pkg=p1 ok=true\n%sfail action=get pkg=p1 err=ERR\n' \"\$ST\" \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject success receipt plus fail frame (valid positive baseline)"
  chk "! printf '%sget pkg=p1 ok=true found=false run_id=r1\\n%sget pkg=p1 ok=false found=false run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject second conflicting receipt"
  chk "! printf '%sget pkg=p1 ok=true found=false\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject truncated receipt without run_id"
  chk "! printf '%sget pkg=p1 ok=true found=false run_id=r1\\n' \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject missing STATUS companion"
  chk "! printf '%sget pkg=p1 ok=true found=false run_id=r1\\n%sSTATUS action=get pkg=p1 ok\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject truncated STATUS frame"
  chk "! printf '%sget pkg=p1 ok=true found=false run_id=r1\\n%sSTATUS action=get pkg=p1 ok=false\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject failed STATUS frame"
  chk "! printf 'SMOKE LOCPROFILE get pkg=p1 ok=true found=false run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject receipt without threadtime header"
  chk "! printf '12-05 00:00:00.000  9  9 I GuestApp: SMOKE LOCPROFILE get pkg=p1 ok=true found=false run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject receipt from wrong tag"
  chk "! printf '%sget pkg=p1 pkg=p2 ok=true found=false run_id=r1\\n%sSTATUS action=get pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "reject duplicate identity field"
  chk "printf '%sclear pkg=p1 ok=true existed=false run_id=r1\\n%sSTATUS action=clear pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 clear r1" \
    "accept clear receipt with typed existed"
  chk "! printf '%sclear pkg=p1 ok=true run_id=r1\\n%sSTATUS action=clear pkg=p1 ok=true\\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 clear r1" \
    "reject clear receipt without existed"

  # ---- 强类型 diag 回执：只允许唯一完整 Result Bundle 帧
  chk 'printf "Result: Bundle[{run_id=r1, ok=true, scene=s, removed=0}]\n" | diag_receipt_stream r1 s' \
    "accept typed diag receipt"
  chk '! printf "Result: Bundle[{run_id=r1, ok=false, scene=s, removed=0}]\n" | diag_receipt_stream r1 s' \
    "reject failed diag receipt"
  chk '! printf "Result: Bundle[{run_id=r1, ok=true, scene=t, removed=0}]\n" | diag_receipt_stream r1 s' \
    "reject wrong diag scene"
  chk '! printf "Result: Bundle[{run_id=r1x, ok=true, scene=s, removed=0}]\n" | diag_receipt_stream r1 s' \
    "reject diag run_id suffix"
  chk '! printf "Result: Bundle[{run_id=r1, ok=true, scene=s, removed=none}]\n" | diag_receipt_stream r1 s' \
    "reject malformed removed"
  chk '! printf "Result: Bundle[{run_id=r1, ok=true, scene=s, removed=0}]\nResult: Bundle[{run_id=r1, ok=true, scene=s, removed=0}]\n" | diag_receipt_stream r1 s' \
    "reject duplicate diag receipts"
  chk '! printf "Result: Bundle[{run_id=r1, ok=true, scene=s, removed=0}\n" | diag_receipt_stream r1 s' \
    "reject truncated diag receipt"
  chk '! printf "Result: Bundle[{run_id=r1, ok=true, ok=false, scene=s, removed=0}]\n" | diag_receipt_stream r1 s' \
    "reject diag ok conflict"
  chk '! printf "Result: Bundle[{run_id=r1, ok=true, scene=s, removed=0}]\nError: java.lang.SecurityException\n" | diag_receipt_stream r1 s' \
    "reject bare failure line companion"

  chk '[[ "$(classify_device 01234567 "" "" test-hw default "" test-board 01234567 TestPhone)" == "physical" ]]' \
    "classify mock handset as physical"
  chk '[[ "$(classify_device 01234567 1 "" test-hw default "" test-board 01234567 TestPhone)" == "emulator" ]]' \
    "qemu=1 -> emulator"
  chk '[[ "$(classify_device emulator-5554 "" "" ranchu default "" test-board x TestPhone)" == "emulator" ]]' \
    "emulator serial -> emulator"
  chk '[[ "$(classify_device 01234567 "" "" test-hw default "" "" 01234567 "")" == "unknown" ]]' \
    "missing positive features -> unknown"
  chk '[[ "$(classify_device 01234567 "" "" test-hw default "" test-board other TestPhone)" == "unknown" ]]' \
    "serial mismatch -> unknown"
  chk '[[ "$(classify_device 01234567 maybe "" test-hw default "" test-board 01234567 TestPhone)" == "unknown" ]]' \
    "unparsable qemu -> unknown"

  # ---- GATE-2：marker 锚定消息体开头 / 字段恰好一次 / 仅规范化行尾 CR
  chk "printf '%sget pkg=p1 ok=true found=false none run_id=r1\r\n%sSTATUS action=get pkg=p1 ok=true\r\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "profile receipt: trailing CR normalized"
  chk "! printf '12-05 00:00:00.000  9  9 I Container: noise %sget pkg=p1 ok=true found=false none run_id=r1\n%sSTATUS action=get pkg=p1 ok=true\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "profile receipt: embedded marker rejected"
  chk "! printf '%sget pkg=p1 ok=true found=false none run_id=r1\n%sSTATUS action=get action=get pkg=p1 ok=true\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "profile receipt: duplicate STATUS action rejected"
  chk "! printf '%sget pkg=p1 ok=true found=false none run_id=r1\n%sSTATUS action=get pkg=p1 ok=true\rX\n' \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "profile receipt: embedded CR rejected"
  chk "! printf '%sget pkg=p1 ok=true found=false none run_id=r1\n%sget pkg=p1 ok=true found=false none\n%sSTATUS action=get pkg=p1 ok=true\n' \"\$ST\" \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "profile receipt: truncated second get rejected"
  chk "! printf '%sget pkg=p1 ok=true found=false none run_id=r1\n%sSTATUS action=get pkg=p1 ok=true\n%sSTATUS action=get pkg=p1 ok=true\n' \"\$ST\" \"\$ST\" \"\$ST\" | profile_receipt_stream p1 get r1" \
    "profile receipt: duplicate STATUS frame rejected"
  chk "printf 'Result: Bundle[{run_id=r1, ok=true, scene=s, removed=0}]\r\n' | diag_receipt_stream r1 s" \
    "diag receipt: trailing CR normalized"
  chk "! printf 'Result: Bundle[{run_id=r1, ok=true, sc\rene=s, removed=0}]\n' | diag_receipt_stream r1 s" \
    "diag receipt: embedded CR rejected"

  # ---- GATE-3：绑定 (runId, scene, hostPid) 的发布回执所有权
  local D_H='12-05 00:00:00.000  4000  4001 I Container: DIAG_GATE_ONCREATE process=com.elegy.container:hs pid=4000 uid=10440'
  local P_ST='12-05 00:00:00.000  4100  4101 I Container: LOC_SCENE_START run_id=r1 scene=s pid=4100'
  local P_H='12-05 00:00:00.000  4100  4101 I Container: LOC_HOST_PROFILE_PUBLISH run_id=r1 scene=s pkg=com.elegy.guestapp ok=true registryVersion=100 pushed=1 hostPid=4100'
  local P_R='12-05 00:00:00.000  4000  4001 I Container: LOC_PROFILE_PUBLISH pkg=com.elegy.guestapp gen=1 registryVersion=100 enabled=true hostPid=4000 runId=r1 scene=s profileHash=abcdef123456 faultMask=1 applied=true'
  local P_R4100='12-05 00:00:00.000  4100  4101 I Container: LOC_PROFILE_PUBLISH pkg=com.elegy.guestapp gen=1 registryVersion=100 enabled=true hostPid=4100 runId=r1 scene=s profileHash=abcdef123456 faultMask=1 applied=true'
  local P_P='12-05 00:00:00.000  4100  4101 I Container: LOC_HOST_PROFILE pkg=com.elegy.guestapp enabled=true faultMask=1 profileHash=abcdef123456 run_id=r1 registryVersion=100 pushed=1'
  chk "printf '%s\n%s\n%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\$P_H\" \"\$P_R\" \"\$P_P\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: bound triple across activity/:hs accepted"
  chk "! printf '%s\n%s\n%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\$P_H\" \"\${P_R/ 4000  4001/ 4100  4101}\" \"\$P_P\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: registry header/PID mismatch rejected"
  chk "! printf '%s\n%s\n%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\$P_H\" \"\$P_R\" \"\${P_P/ 4100  4101/ 4000  4001}\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: activity header PID mismatch rejected"
  chk "! printf '%s\n%s\n%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\${P_H/4100/4101}\" \"\$P_R\" \"\$P_P\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: wrong hostPid rejected"
  chk "! printf '%s\n%s\n%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\${P_H/ok=true/ok=false}\" \"\$P_R\" \"\$P_P\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: failed publish rejected"
  chk "! printf '%s\n%s\n%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\$P_H\" \"\$P_R\" \"\${P_P/enabled=true/enabled=false}\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: disabled profile rejected"
  chk "! printf '%s\n%s\n%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\${P_H/registryVersion=100/registryVersion=101}\" \"\$P_R\" \"\$P_P\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: version split rejected"
  chk 'printf "%s\n" "$P_ST" | publish_receipt_stream com.elegy.guestapp r1 s; (( $? == 1 ))' \
    "publish receipt: no publish -> not owned"
  chk 'printf "" | publish_receipt_stream com.elegy.guestapp r1 s; (( $? == 1 ))' \
    "publish receipt: empty log -> not owned"
  chk "! printf '12-05 00:00:00.000  4100  4101 I Container: LOC_HOST_PROFILE_PUBLISH run_id=r1 scene=s pkg=com.elegy.guestapp ok=true registryVersion=100 pushed=1 hostPid=4100\n' | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: missing scene start rejected"
  # GATE-3：fan-out 回执缺失时，唯一合法的 :hs registry commit 仍是权威所有权。
  chk "printf '%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\$P_R\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: authoritative registry commit alone -> owned"
  # GATE-3：commit 必须绑定独立观测到的 :hs PID；header/hostPid 仅自洽不够。
  chk "! printf '%s\n%s\n%s\n' \"\$D_H\" \"\$P_ST\" \"\$P_R4100\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: commit PID not observed :hs rejected"
  chk "! printf '%s\n%s\n' \"\$P_ST\" \"\$P_R\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: missing :hs observation rejected"
  chk "! printf '%s\n%s\n%s\n%s\n' \"\$D_H\" \"\$D_H\" \"\$P_ST\" \"\$P_R\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: duplicate :hs observation rejected"
  # REG-4/GATE-3：无关帧的内部 CR 不得被当作所有权状态。
  local P_BADCR=$'12-05 00:00:00.000   900   901 I Vendor: normal\rcontinuation'
  chk "printf '%s\n%s\n%s\n%s\n' \"\$P_BADCR\" \"\$D_H\" \"\$P_ST\" \"\$P_R\" | publish_receipt_stream com.elegy.guestapp r1 s" \
    "publish receipt: unrelated embedded CR ignored"
  chk 'printf "%s\n" "$P_BADCR" | publish_receipt_stream com.elegy.guestapp r1 s; (( $? == 1 ))' \
    "publish receipt: unrelated CR alone -> not owned"
  chk "! { printf '%s\n' \"\$D_H\"; printf '%s\rX\n' \"\$P_R\"; } | registry_commit_stream com.elegy.guestapp r1 s" \
    "registry commit: own embedded CR -> malformed"
  chk "printf '%s\n%s\n' \"\$P_BADCR\" \"\$D_H\" \"\$P_R\" | registry_commit_stream com.elegy.guestapp r1 s 2>/dev/null; (( \$? == 0 ))" \
    "registry commit: unrelated embedded CR ignored"
  chk "printf '%s\n%s\n' \"\$D_H\" \"\$P_R\" | registry_commit_stream com.elegy.guestapp r1 s" \
    "registry commit: bound pkg/runId/scene + :hs accepted"
  chk "printf '%s\n%s\n' \"\$D_H\" \"\${P_R/ 4000  4001/ 4100  4101}\" | registry_commit_stream com.elegy.guestapp r1 s; (( \$? == 2 ))" \
    "registry commit: header PID not observed :hs -> malformed"
  chk "printf '%s\n' \"\$P_R\" | registry_commit_stream com.elegy.guestapp r1 s; (( \$? == 2 ))" \
    "registry commit: missing :hs observation -> malformed"
  chk "printf '%s\n%s\n' \"\$D_H\" \"\${P_R/scene=s/scene=t}\" | registry_commit_stream com.elegy.guestapp r1 s; (( \$? == 1 ))" \
    "registry commit: wrong scene -> none"
  chk "printf '%s\n%s\n' \"\$D_H\" \"\${P_R/runId=r1/runId=r2}\" | registry_commit_stream com.elegy.guestapp r1 s; (( \$? == 1 ))" \
    "registry commit: wrong runId -> none"
  chk "printf '%s\n%s\n' \"\$D_H\" \"\${P_R/pkg=com.elegy.guestapp/pkg=com.elegy.guestapp2}\" | registry_commit_stream com.elegy.guestapp r1 s; (( \$? == 1 ))" \
    "registry commit: foreign pkg -> none"
  chk "! printf '%s\n%s\n%s\n' \"\$D_H\" \"\$P_R\" \"\$P_R\" | registry_commit_stream com.elegy.guestapp r1 s" \
    "registry commit: duplicate -> malformed"
  chk "! printf '%s\n%s\n' \"\$D_H\" \"\${P_R/applied=true/applied=false}\" | registry_commit_stream com.elegy.guestapp r1 s" \
    "registry commit: applied=false -> malformed"
  chk "! printf '%s\n%s\n' \"\$D_H\" \"\${P_R/ 4000  4001/ 4100  4101}\" | registry_commit_stream com.elegy.guestapp r1 s" \
    "registry commit: header/hostPid mismatch -> malformed"

  # ---- GATE-6：清理捕获与权威 LOC_PROFILE_CLEAR 版本/slot 精确 join
  local C_CLR='12-05 00:00:00.000  4100  4101 I Container: LOC_PROFILE_CLEAR pkg=com.elegy.guestapp enabled=false gen=2 registryVersion=200 profileHash=abcdef123456 faultMask=1 found=true'
  local C_PSH='12-05 00:00:00.000  5100  5101 I Container: LOC_PROFILE_PUSH process=com.elegy.guestapp pkg=com.elegy.guestapp found=false enabled=false gen=2 registryVersion=200 pendingVersion=200 publishedVersion=200 appliedVersion=200 appliedActive=false profileHash=none faultMask=0 changed=true applied=true teardownOk=true'
  local C_SMK='12-05 00:00:00.000  4100  4101 I Container: SMOKE LOCPROFILE clear pkg=com.elegy.guestapp ok=true existed=true run_id=r1'
  chk "printf '%s\n%s\n%s\n' \"\$C_CLR\" \"\$C_PSH\" \"\$C_SMK\" | profile_clear_join_stream com.elegy.guestapp r1" \
    "clear join: authoritative version/slot accepted"
  chk "! printf '%s\n%s\n%s\n' \"\$C_CLR\" \"\${C_PSH/appliedVersion=200/appliedVersion=201}\" \"\$C_SMK\" | profile_clear_join_stream com.elegy.guestapp r1" \
    "clear join: slot version mismatch rejected"
  chk "! printf '%s\n%s\n%s\n' \"\$C_CLR\" \"\${C_PSH/appliedActive=false/appliedActive=true}\" \"\$C_SMK\" | profile_clear_join_stream com.elegy.guestapp r1" \
    "clear join: appliedActive=true rejected"
  # GATE-6：显式缺失 appliedActive 绝不按 false 放行。
  chk "! printf '%s\n%s\n%s\n' \"\$C_CLR\" \"\${C_PSH/ appliedActive=false/}\" \"\$C_SMK\" | profile_clear_join_stream com.elegy.guestapp r1" \
    "clear join: missing appliedActive rejected"
  chk "! printf '%s\n%s\n%s\n' \"\${C_CLR/found=true/found=false}\" \"\$C_PSH\" \"\$C_SMK\" | profile_clear_join_stream com.elegy.guestapp r1" \
    "clear join: found mismatch rejected"
  chk "printf '%s\n%s\n' \"\${C_CLR/found=true/found=false}\" \"\${C_SMK/existed=true/existed=false}\" | profile_clear_join_stream com.elegy.guestapp r1" \
    "clear join: zero live slots accepted"
  chk "! printf '%s\n%s\n%s\n' \"\$C_CLR\" \"\$C_PSH\" \"\${C_SMK/existed=true/existed=false}\" | profile_clear_join_stream com.elegy.guestapp r1" \
    "clear join: smoke existed mismatch rejected"

  # ---- P1-15：保留原始记录边界，只剥离末尾单个 LF/CRLF
  local P_CRLF=$'/x\r\n'
  local P_CR=$'/x\r'
  local P_BLANK=$'/x\n\n'
  local P_BLANK_CRLF=$'/x\r\n\r\n'
  local P_EMBED=$'/x\rY'
  local P_ENOENT_CRLF=$'ls: /x: No such file or directory\r\n'
  local P_ENOENT_CR=$'ls: /x: No such file or directory\r'
  chk 'classify_probe_output /x 0 "$P_CRLF" && [[ "$PROBE_KIND" == PRESENT ]]' \
    "probe trailing CRLF -> PRESENT"
  chk 'classify_probe_output /x 0 "$P_CR" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe bare trailing CR -> ERROR"
  chk 'classify_probe_output /x 0 "$P_EMBED" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe embedded CR -> ERROR"
  chk 'classify_probe_output /x 0 "$P_BLANK" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe trailing blank LF record -> ERROR"
  chk 'classify_probe_output /x 0 "$P_BLANK_CRLF" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe trailing empty CRLF record -> ERROR"
  chk 'classify_probe_output /x 1 "$P_ENOENT_CRLF" && [[ "$PROBE_KIND" == MISSING ]]' \
    "probe ENOENT trailing CRLF -> MISSING"
  chk 'classify_probe_output /x 1 "$P_ENOENT_CR" && [[ "$PROBE_KIND" == ERROR ]]' \
    "probe ENOENT bare CR -> ERROR"

  # ---- GATE-7：时区偏移纯解析
  chk '[[ "$(tz_offset_minutes +0800)" == "480" ]]' "tz +0800 -> 480"
  chk '[[ "$(tz_offset_minutes -0530)" == "-330" ]]' "tz -0530 -> -330"
  chk '! tz_offset_minutes +1500 >/dev/null 2>&1' "tz +1500 rejected"
  chk '! tz_offset_minutes 0800 >/dev/null 2>&1' "tz without sign rejected"

  # ---- GATE-14：Bash 与解析器/脱敏器共用同一崩溃实现
  chk 'printf "12-05 10:00:02.000  5100  5100 A libc    : abort caught SIGABRT\n" | crash_scan_stream' \
    "shared crash: abort caught sigabrt"
  chk '! printf "12-05 10:00:02.000  5100  5100 A Assertion: normal message\n" | crash_scan_stream' \
    "shared crash: Assertion tag is not a crash"

  write_stdout 'SCRIPT_SELFTEST %s cases=%d' \
    "$([[ $bad -eq 0 ]] && echo PASS || echo FAIL)" "$n" || bad=1
  (( bad == 0 ))
}

if [[ "${1:-}" == "--selftest" ]]; then
  python3 -W error -B "$PARSER" --selftest || exit 1
  script_selftest || exit 1
  exit 0
fi

SERIAL="${1:-}"
if [[ -z "$SERIAL" ]]; then
  echo "usage: $0 <serial> | --selftest" >&2
  exit 2
fi

TS="$(date +%Y%m%d-%H%M%S)"
RUN_ID="loc-$TS-$$"
OUT="$ROOT/artifacts/location-consistency-$TS-$$"
mkdir "$OUT" || { echo "archive dir exists: $OUT" >&2; exit 2; }
VERIFY_STDOUT="$OUT/verify_stdout.txt"
: > "$VERIFY_STDOUT" || { echo "verify_stdout unwritable: $OUT" >&2; exit 2; }
# GATE-4：重定向本身也要可验证——写探针失败立即退出，绝不静默丢报告。
exec > "$VERIFY_STDOUT" 2>&1
write_stdout 'VERIFY_STDOUT_OPEN ok=1 path=%s' "$VERIFY_STDOUT" || exit 2
GATES="$OUT/gates.tsv"
: > "$GATES" || { echo "GATES unwritable" >&2; exit 2; }
CRASH="$OUT/crash.txt"
: > "$CRASH" || { echo "CRASH unwritable" >&2; exit 2; }
CLEANUP_LOG="$OUT/cleanup.txt"
: > "$CLEANUP_LOG" || { echo "CLEANUP_LOG unwritable" >&2; exit 2; }
ADB_CMD=("$ADB" -s "$SERIAL")
LOGCAT_ADB_CMD=("${ADB_CMD[@]}")

write_stdout '== location consistency run_id=%s serial=%s' \
  "$RUN_ID" "$SERIAL" || exit 1
for f in "$ADB" "$APK" "$G1_APK" "$G2_APK" "$PARSER"; do
  [[ -f "$f" ]] || fail_now G_LOC_INPUT "missing $f"
done

# ---- 离线自测（0 设备变更、0 磁盘写入）
if python3 -W error -B "$PARSER" --selftest > "$OUT/selftest.txt" 2>&1 \
    && script_selftest >> "$OUT/selftest.txt" 2>&1; then
  gate G_LOC_PARSER_SELFTEST PASS "offline adversarial parser + script selftest"
else
  gate G_LOC_PARSER_SELFTEST FAIL "offline adversarial parser selftest"
  exit 1
fi

# ---- 设备准入（任何设备变更之前，唯一一次三态分类）
DEV_STATE="$(adb_text "get-state" get-state)" || exit 1
[[ "$DEV_STATE" == "device" ]] || fail_now G_LOC_DEVICE "adb state=$DEV_STATE"
QEMU_RAW="$(adb_text "ro.kernel.qemu" shell getprop ro.kernel.qemu)" || exit 1
BOOT_QEMU="$(adb_text "ro.boot.qemu" shell getprop ro.boot.qemu)" || exit 1
HW="$(adb_text "ro.hardware" shell getprop ro.hardware)" || exit 1
CHARS="$(adb_text "ro.build.characteristics" shell getprop ro.build.characteristics)" || exit 1
PROD_CHARS="$(adb_text "ro.product.characteristics" shell getprop ro.product.characteristics)" || exit 1
PLATFORM="$(adb_text "ro.board.platform" shell getprop ro.board.platform)" || exit 1
BOOT_SERIAL="$(adb_text "ro.boot.serialno" shell getprop ro.boot.serialno)" || exit 1
MODEL="$(adb_text "ro.product.model" shell getprop ro.product.model)" || exit 1
BUILD_ID="$(adb_text "ro.build.id" shell getprop ro.build.id)" || exit 1
API="$(adb_text "sdk" shell getprop ro.build.version.sdk)" || exit 1
PAGE="$(adb_text "page" shell getconf PAGE_SIZE)" || exit 1
SHELL_ID="$(adb_text "id -u" shell id -u)" || exit 1
[[ "$SHELL_ID" == "0" || "$SHELL_ID" == "2000" ]] \
  || fail_now G_LOC_DEVICE "shell uid=$SHELL_ID (need 0/2000)"
[[ "$API" =~ ^[0-9]+$ ]] || fail_now G_LOC_DEVICE "api invalid: $API"
[[ "$PAGE" =~ ^[0-9]+$ ]] || fail_now G_LOC_DEVICE "page size invalid: $PAGE"
[[ "$(adb_text "tmp writable" shell 'test -w /data/local/tmp && echo WRITABLE')" \
  == "WRITABLE" ]] || fail_now G_LOC_DEVICE "shell /data/local/tmp not writable"
[[ "$(adb_text "package manager" shell 'pm list packages >/dev/null && echo PM_OK')" \
  == "PM_OK" ]] || fail_now G_LOC_DEVICE "package manager precheck failed"

DEVICE_TYPE="$(classify_device "$SERIAL" "$QEMU_RAW" "$BOOT_QEMU" "$HW" \
  "$CHARS" "$PROD_CHARS" "$PLATFORM" "$BOOT_SERIAL" "$MODEL")"
case "$DEVICE_TYPE" in
  physical)
    ;;
  emulator)
    # 只有明确判定为 emulator 才允许 ALLOW_EMULATOR=1 放行。
    [[ "${ALLOW_EMULATOR:-0}" == "1" ]] \
      || fail_now G_LOC_DEVICE "emulator forbidden (ALLOW_EMULATOR!=1)"
    ;;
  *)
    fail_now G_LOC_DEVICE "device classification unknown (fail-closed)"
    ;;
esac
PROBE_NONCE="$(mint_diag_nonce "$CLASS_PROBE")" \
  || fail_now G_LOC_DEVICE "DiagGateProvider unreachable"
sha_valid "$PROBE_NONCE" || fail_now G_LOC_DEVICE "DiagGateProvider nonce malformed"
: > "$OUT/device_info.txt" || fail_now G_LOC_EVIDENCE "device_info.txt create failed"
for _pair in "serial=$SERIAL" "device_type=$DEVICE_TYPE" "api=$API" \
    "page_size=$PAGE" "qemu=${QEMU_RAW:-absent}" \
    "boot_qemu=${BOOT_QEMU:-absent}" "hardware=$HW" \
    "characteristics=$CHARS" "product_characteristics=${PROD_CHARS:-absent}" \
    "board_platform=$PLATFORM" \
    "boot_serialno_present=$([[ -n "$BOOT_SERIAL" ]] && echo 1 || echo 0)" \
    "shell_uid=$SHELL_ID" "model=$MODEL" "build_id=$BUILD_ID" \
    "allow_emulator=${ALLOW_EMULATOR:-0}" "diag_provider=reachable" \
    "run_id=$RUN_ID"; do
  append_evidence "$OUT/device_info.txt" '%s\n' "$_pair" \
    || fail_now G_LOC_EVIDENCE "device_info.txt write failed"
done
unset _pair
gate G_LOC_DEVICE PASS "$DEVICE_TYPE serial=$SERIAL api=$API page=$PAGE uid=$SHELL_ID"

# GATE-7：在任何场景启动前记录独立 UTC epoch + 设备时区偏移。
# 注意：必须在**当前 shell**调用（不能放进 $(...) 子 shell），否则
# EPOCH_ANCHOR 不会传回父进程，后续 --epoch-anchor 会变成空串。
record_epoch_anchor || fail_now G_LOC_EPOCH_ANCHOR \
  "independent utc/tz anchor failed"
[[ -n "$EPOCH_ANCHOR" && -s "$EPOCH_ANCHOR" ]] \
  || fail_now G_LOC_EPOCH_ANCHOR "epoch anchor file missing"
gate G_LOC_EPOCH_ANCHOR PASS "anchor file=$EPOCH_ANCHOR"
# 降低高负载下 logd 丢弃协议首行的概率；失败只告警，不改变判定。
"${ADB_CMD[@]}" logcat -G 8M >/dev/null 2>&1 \
  || echo "LOGCAT_BUFFER_SET_FAIL" >&2

# ---- 安装 / SHA（安装成功是首次已确认设备变更，随后才武装清理）
adb_run "install host" install -r "$APK"
# 安装成功即已确认设备变更：立即武装 trap，后续任何失败都必须清理。
CLEANUP_ARMED=1
touch_pkg "$PKG"
LOCAL_SHA="$(shasum -a 256 "$APK" 2>/dev/null | awk 'NR==1{print $1}')"
sha_valid "$LOCAL_SHA" || fail_now G_LOC_APK_SHA "empty/malformed host local sha"
INSTALLED_APK="$(adb_text "pm path" shell pm path "$PKG" \
  | sed -n 's/^package://p' | sed -n '1p')"
[[ -n "$INSTALLED_APK" ]] || fail_now G_LOC_APK_SHA "installed apk path missing"
DEV_SHA="$(adb_text "apk sha" shell sha256sum "$INSTALLED_APK" \
  | awk 'NR==1{print $1}')"
sha_match "$LOCAL_SHA" "$DEV_SHA" \
  || fail_now G_LOC_APK_SHA "host sha mismatch: local=$LOCAL_SHA dev=$DEV_SHA"
gate G_LOC_APK_SHA PASS "host apk sha=$LOCAL_SHA local==installed"

# ---- 权限
PERMS=(ACCESS_FINE_LOCATION ACCESS_COARSE_LOCATION READ_PHONE_STATE)
(( API >= 33 )) && PERMS+=(POST_NOTIFICATIONS)
for perm in "${PERMS[@]}"; do
  adb_run "grant $perm" shell pm grant "$PKG" "android.permission.$perm"
done
gate G_LOC_PERMISSIONS PASS "granted: ${PERMS[*]} (api=$API)"

# ---- staging（父 shell 直接调用，归属保留）
DATA_DIR="/data/data/$PKG"
APP_UID="$(adb_text "app uid" shell "stat -c %u:%g $DATA_DIR")"
[[ "$APP_UID" =~ ^[0-9]+:[0-9]+$ ]] || fail_now G_LOC_STAGE "bad app uid: $APP_UID"
STAGED="$DATA_DIR/files/staged"
adb_run "mkdir staged" shell mkdir -p "$STAGED"
stage_apk "$G1_APK" G1_STAGED || fail_now G_LOC_STAGE "stage guestapp"
stage_apk "$G2_APK" G2_STAGED || fail_now G_LOC_STAGE "stage guestapp2"
G1_SHA="$(shasum -a 256 "$G1_APK" 2>/dev/null | awk 'NR==1{print $1}')"
G2_SHA="$(shasum -a 256 "$G2_APK" 2>/dev/null | awk 'NR==1{print $1}')"
sha_valid "$G1_SHA" && sha_valid "$G2_SHA" || fail_now G_LOC_GUEST_SHA "guest local sha malformed"
[[ "$(basename "$G1_STAGED")" == "$G1_SHA" ]] || fail_now G_LOC_GUEST_SHA "guest1 staged name"
[[ "$(basename "$G2_STAGED")" == "$G2_SHA" ]] || fail_now G_LOC_GUEST_SHA "guest2 staged name"
gate G_LOC_STAGE PASS "guest apks staged atomically as staged/<sha256>"
gate G_LOC_GUEST_SHA PASS "guest apks sha matched: g1=$G1_SHA g2=$G2_SHA"
: > "$OUT/apk_sha256.txt" || fail_now G_LOC_EVIDENCE "apk_sha256.txt create failed"
append_evidence "$OUT/apk_sha256.txt" '%s  %s\n' "$LOCAL_SHA" "$APK" \
  || fail_now G_LOC_EVIDENCE "apk_sha256.txt write failed"
append_evidence "$OUT/apk_sha256.txt" '%s  %s\n' "$G1_SHA" "$G1_APK" \
  || fail_now G_LOC_EVIDENCE "apk_sha256.txt write failed"
append_evidence "$OUT/apk_sha256.txt" '%s  %s\n' "$G2_SHA" "$G2_APK" \
  || fail_now G_LOC_EVIDENCE "apk_sha256.txt write failed"
append_evidence "$OUT/apk_sha256.txt" '%s  %s\n' "$DEV_SHA" "$INSTALLED_APK" \
  || fail_now G_LOC_EVIDENCE "apk_sha256.txt write failed"
append_evidence "$OUT/apk_sha256.txt" '%s  %s\n' "$(basename "$G1_STAGED")" \
  "$G1_STAGED" || fail_now G_LOC_EVIDENCE "apk_sha256.txt write failed"
append_evidence "$OUT/apk_sha256.txt" '%s  %s\n' "$(basename "$G2_STAGED")" \
  "$G2_STAGED" || fail_now G_LOC_EVIDENCE "apk_sha256.txt write failed"
: > "$OUT/provenance_sha256.txt" \
  || fail_now G_LOC_PROVENANCE "provenance sha256 create failed"
for f in "$ROOT/scripts/verify_location_consistency.sh" "$PARSER" \
    "$REDACT_TOOL" "$ROOT/scripts/logcat_archive_lib.sh" \
    "$ROOT/host/app/src/main/cpp/io_hook.c" \
    "$ROOT/scripts/expected_gates.txt" \
    "$ROOT/host/app/src/main/java/com/elegy/container/debug/LocationConsistencyActivity.java" \
    "$ROOT/host/app/src/main/java/com/elegy/container/debug/LocationProxyProbeActivity.java" \
    "$ROOT/host/app/src/main/java/com/elegy/container/debug/LocationProfileActivity.java" \
    "$ROOT/host/app/src/main/java/com/elegy/container/debug/DiagGateProvider.java" \
    "$ROOT/host/app/src/main/java/com/elegy/container/location/LocationBinderProxy.java" \
    "$ROOT/guest/app/src/main/java/com/elegy/guestapp/LocationConsistencyProbe.java"; do
  s="$(shasum -a 256 "$f" 2>/dev/null | awk 'NR==1{print $1}')" \
    || fail_now G_LOC_PROVENANCE "provenance sha fail: $f"
  sha_valid "$s" || fail_now G_LOC_PROVENANCE "provenance sha invalid: $f"
  append_evidence "$OUT/provenance_sha256.txt" '%s  %s\n' "$s" "$f" \
    || fail_now G_LOC_PROVENANCE "provenance sha256 write failed"
done
unset f s
: > "$OUT/staging.txt" || fail_now G_LOC_EVIDENCE "staging.txt create failed"
append_evidence "$OUT/staging.txt" '%s\n' "staged_g1=$G1_STAGED" \
  || fail_now G_LOC_EVIDENCE "staging.txt write failed"
append_evidence "$OUT/staging.txt" '%s\n' "staged_g2=$G2_STAGED" \
  || fail_now G_LOC_EVIDENCE "staging.txt write failed"
append_evidence "$OUT/staging.txt" '%s\n' "publish=ln-noclobber-only-on-enoent" \
  || fail_now G_LOC_EVIDENCE "staging.txt write failed"
append_evidence "$OUT/staging.txt" '%s\n' "temp=exclusive-per-run" \
  || fail_now G_LOC_EVIDENCE "staging.txt write failed"
append_evidence "$OUT/staging.txt" '%s\n' "owned_count=${#OWNED_PATHS[@]}" \
  || fail_now G_LOC_EVIDENCE "staging.txt write failed"

# ---------------------------------------------------------------- 场景

run_scene() {
  local scene="$1" dual="$2" fault="$3" nonce="" args=() src=0 crc=0
  write_stdout '== scene %s run_id=%s dual=%s fault=%s' \
    "$scene" "$RUN_ID" "$dual" "$fault" || exit 1
  pending_add "$scene"
  adb_run "force-stop $scene" shell am force-stop "$PKG"
  adb_run "logcat clear $scene" logcat -c
  adb_run "crash clear $scene" logcat -b crash -c
  start_collector "$OUT/logcat_$scene.txt" "$scene" \
    || fail_now "G_LOC_SCENE_${scene}" "collector start failed"
  nonce="$(mint_diag_nonce "$CLASS_ACT")" \
    || fail_now "G_LOC_SCENE_${scene}" "nonce mint failed"
  # PROBE-2：LocationConsistencyActivity 的 diagLog 默认 false，必须显式开启。
  args=(--es action "$scene" --es scene "$scene" --es run_id "$RUN_ID"
        --ez dual "$dual"
        --ez diagLog true --es fault_mode "$fault" --es guest_apk "$G1_STAGED"
        --es _c_diag_nonce "$nonce")
  [[ "$dual" == "true" ]] && args+=(--es guest2_apk "$G2_STAGED")
  adb_run "am start $scene" shell am start -W -n "$ACT" "${args[@]}"

  # GATE-3：只有观测到**绑定的、带版本的**发布回执
  # (LOC_HOST_PROFILE_PUBLISH + LOC_PROFILE_PUBLISH + LOC_HOST_PROFILE) 才把
  # 客体登记为“本轮已确认变更”；未绑定的 LOC_HOST_PROFILE 子串不再作为证据。
  local prc=0
  wait_publish_receipt "$OUT/logcat_$scene.txt" com.elegy.guestapp "$scene" 30
  prc=$?
  case "$prc" in
    0) touch_pkg com.elegy.guestapp ;;
    2) fail_now "G_LOC_SCENE_${scene}" "malformed publish receipt guestapp" ;;
  esac
  if [[ "$dual" == "true" ]]; then
    wait_publish_receipt "$OUT/logcat_$scene.txt" com.elegy.guestapp2 \
      "$scene" 30
    prc=$?
    case "$prc" in
      0) touch_pkg com.elegy.guestapp2 ;;
      2) fail_now "G_LOC_SCENE_${scene}" "malformed publish receipt guestapp2" ;;
    esac
  fi

  if ! wait_marker "$OUT/logcat_$scene.txt" \
      "LOC_SCENE_END run_id=$RUN_ID scene=$scene " 150; then
    src=0
    stop_collector || src=$?
    if (( src == 2 || src == 4 )); then
      fail_now "G_LOC_SCENE_${scene}_REDACT" "logcat redaction/scan failed rc=$src"
    fi
    if (( src == 3 )); then
      fail_now "G_LOC_SCENE_${scene}_CRASH" "raw logcat crash detected"
    fi
    # 超时后同样只按绑定发布回执认定归属；日志已发布，可精确复核。
    collect_published_guests \
      || clog "PUBLISH_RECEIPT_INVALID scene=$scene timeout=1"
    fail_now "G_LOC_SCENE_${scene}_DONE" "LOC_SCENE_END timeout"
  fi
  sleep 1
  if ! collector_alive; then
    clog "COLLECTOR_PREMATURE_EXIT scene=$scene"
    src=0
    stop_collector || src=$?
    fail_now "G_LOC_SCENE_${scene}" "collector exited before 1s tail rc=$src"
  fi
  src=0
  stop_collector || src=$?
  if (( src == 2 || src == 4 )); then
    fail_now "G_LOC_SCENE_${scene}_REDACT" "logcat redaction/scan failed rc=$src"
  fi
  if (( src == 3 )); then
    fail_now "G_LOC_SCENE_${scene}_CRASH" "raw logcat crash detected"
  fi
  (( src == 0 )) || fail_now "G_LOC_SCENE_${scene}" "collector stop failed rc=$src"
  capture_evidence "$OUT/crash_$scene.txt" -b crash -v threadtime -d \
    || fail_now "G_LOC_SCENE_${scene}" "crash buffer capture/redaction failed"
  cat "$OUT/crash_$scene.txt" >> "$CRASH" \
    || fail_now "G_LOC_SCENE_${scene}" "crash aggregate write failed"
  "${ADB_CMD[@]}" shell content read \
    --uri "content://com.elegy.container.diag/diag/$RUN_ID/$scene" \
    > "$OUT/diag_$scene.txt" 2>&1 \
    || fail_now "G_LOC_SCENE_${scene}" "diag read failed"
  [[ -s "$OUT/diag_$scene.txt" ]] \
    || fail_now "G_LOC_SCENE_${scene}" "diag telemetry empty"
  grep -qF "DIAG_GATE_ONCREATE process=com.elegy.container:hs" \
    "$OUT/logcat_$scene.txt" \
    || fail_now "G_LOC_SCENE_${scene}" "hs identity line missing"

  crash_scan_file "$OUT/crash_$scene.txt"; crc=$?
  (( crc == 1 )) || fail_now "G_LOC_SCENE_${scene}_CRASH" "crash buffer rc=$crc"
  crash_scan_file "$OUT/logcat_$scene.txt"
  crc=$?
  (( crc == 1 )) || fail_now "G_LOC_SCENE_${scene}_CRASH" "logcat crash rc=$crc"
  # 全标签 IP/MAC 脱敏已由共享工具完成，并已在发布后复扫（0 泄露才 0 退出）。
  gate "G_LOC_SCENE_${scene}_REDACT" PASS \
    "all-tag ipv4/ipv6/mac redacted; post-publish rescan clean" \
    || fail_now "G_LOC_SCENE_${scene}_REDACT" "redaction gate write failed"

  if python3 -B "$PARSER" --mode scene --scene "$scene" --run-id "$RUN_ID" \
      --epoch-anchor "$EPOCH_ANCHOR" \
      --diag "$OUT/diag_$scene.txt" --log "$OUT/logcat_$scene.txt" \
      --crash "$OUT/crash_$scene.txt" > "$OUT/parse_$scene.txt" 2>&1; then
    gate "G_LOC_SCENE_$scene" PASS "$scene L01-L08 + raw evidence + cleanup"
  else
    cat "$OUT/parse_$scene.txt"
    fail_now "G_LOC_SCENE_$scene" "$scene strict contract"
  fi
  diag_clear_scene "$scene" "$OUT/diag_clear_${scene}.txt" \
    || fail_now "G_LOC_SCENE_$scene" "diag clear failed"
}

run_scene coherent true none
run_scene neg_mock_flag false mock_flag
run_scene neg_divergent_provider false divergent_provider
run_scene neg_jump false jump
run_scene neg_bad_nmea_checksum false bad_nmea_checksum
run_scene neg_gnss_cell_mismatch false gnss_cell_mismatch

# ---------------------------------------------------------------- disabled / lifecycle

run_proxy() {
  local mode="$1" nonce="" args=() timeout=150 disabled="false" MODE_UC=""
  local src=0 crc=0
  [[ "$mode" == "disabled" ]] && disabled="true"
  MODE_UC="$(printf '%s' "$mode" | tr '[:lower:]' '[:upper:]')"
  write_stdout '== %s passthrough' "$mode" || exit 1
  pending_add "proxy"
  adb_run "force-stop $mode" shell am force-stop "$PKG"
  adb_run "logcat clear $mode" logcat -c
  adb_run "crash clear $mode" logcat -b crash -c
  start_collector "$OUT/logcat_$mode.txt" "$mode" \
    || fail_now "G_LOC_${MODE_UC}" "collector start failed"
  nonce="$(mint_diag_nonce "$CLASS_PROBE")" \
    || fail_now "G_LOC_${MODE_UC}" "nonce mint failed"
  args=(--es action "$mode" --ez disabled "$disabled" --es run_id "$RUN_ID"
        --ez diagLog true --es _c_diag_nonce "$nonce")
  adb_run "am start $mode" shell am start -W -n "$PROBE_ACT" "${args[@]}"
  if ! wait_marker "$OUT/logcat_$mode.txt" \
      "SMOKE LOC_PROXY done sdk=" "$timeout"; then
    src=0
    stop_collector || src=$?
    if (( src == 2 || src == 4 )); then
      fail_now "G_LOC_${MODE_UC}_REDACT" "$mode redaction/scan failed rc=$src"
    fi
    if (( src == 3 )); then
      fail_now "G_LOC_${MODE_UC}_CRASH" "$mode raw logcat crash"
    fi
    fail_now "G_LOC_${MODE_UC}" "$mode probe timeout"
  fi
  if ! grep -qF "run_id=$RUN_ID" "${COLLECTOR_RAW:-$OUT/logcat_$mode.txt}"; then
    stop_collector || true
    fail_now "G_LOC_${MODE_UC}" "$mode probe run_id missing"
  fi
  sleep 1
  if ! collector_alive; then
    clog "COLLECTOR_PREMATURE_EXIT mode=$mode"
    src=0
    stop_collector || src=$?
    fail_now "G_LOC_${MODE_UC}" "collector exited before 1s tail rc=$src"
  fi
  src=0
  stop_collector || src=$?
  if (( src == 2 || src == 4 )); then
    fail_now "G_LOC_${MODE_UC}_REDACT" "logcat redaction/scan failed rc=$src"
  fi
  if (( src == 3 )); then
    fail_now "G_LOC_${MODE_UC}_CRASH" "raw logcat crash detected"
  fi
  (( src == 0 )) || fail_now "G_LOC_${MODE_UC}" "collector stop failed rc=$src"
  capture_evidence "$OUT/crash_$mode.txt" -b crash -v threadtime -d \
    || fail_now "G_LOC_${MODE_UC}" "crash buffer capture/redaction failed"
  cat "$OUT/crash_$mode.txt" >> "$CRASH" \
    || fail_now "G_LOC_${MODE_UC}" "crash aggregate write failed"
  "${ADB_CMD[@]}" shell content read \
    --uri "content://com.elegy.container.diag/diag/$RUN_ID/proxy" \
    > "$OUT/diag_$mode.txt" 2>&1 \
    || fail_now "G_LOC_${MODE_UC}" "diag read failed"
  [[ -s "$OUT/diag_$mode.txt" ]] \
    || fail_now "G_LOC_${MODE_UC}" "diag telemetry empty"
  grep -qF "DIAG_GATE_ONCREATE process=com.elegy.container:hs" \
    "$OUT/logcat_$mode.txt" \
    || fail_now "G_LOC_${MODE_UC}" "hs identity line missing"
  crash_scan_file "$OUT/crash_$mode.txt"; crc=$?
  (( crc == 1 )) || fail_now "G_LOC_${MODE_UC}" "crash buffer rc=$crc"
  crash_scan_file "$OUT/logcat_$mode.txt"
  crc=$?
  (( crc == 1 )) || fail_now "G_LOC_${MODE_UC}" "logcat crash rc=$crc"
  if python3 -B "$PARSER" --mode "$mode" --run-id "$RUN_ID" \
      --epoch-anchor "$EPOCH_ANCHOR" \
      --diag "$OUT/diag_$mode.txt" --log "$OUT/logcat_$mode.txt" \
      --crash "$OUT/crash_$mode.txt" > "$OUT/parse_$mode.txt" 2>&1; then
    if [[ "$mode" == "disabled" ]]; then
      gate G_LOC_DISABLED_PASSTHROUGH PASS \
        "disabled passthrough + 3 paired unreg + stable zero callbacks"
    else
      gate G_LOC_LIFECYCLE PASS \
        "enable->clear->re-enable + cancellable getCurrentLocation"
    fi
  else
    cat "$OUT/parse_$mode.txt"
    fail_now "G_LOC_${MODE_UC}" "$mode strict contract"
  fi
  diag_clear_scene "proxy" "$OUT/cleanup_proxy_${mode}.txt" \
    || fail_now "G_LOC_${MODE_UC}" "diag clear failed"
}

run_proxy disabled
run_proxy lifecycle

# ---------------------------------------------------------------- 最终清理 + 复核

do_cleanup || fail=1
crash_scan_file "$CRASH"; CRC=$?
if (( CRC == 1 )); then
  gate G_LOC_CRASH PASS "no fatal/native crash in any scene/disabled/lifecycle" \
    || true
else
  gate G_LOC_CRASH FAIL "aggregated crash scan rc=$CRC" || true
fi

pass_count="$(awk -F'\t' '$2=="PASS"{n++} END{print n+0}' "$GATES")" || {
  echo "SUMMARY_READ_FAIL pass_count" >&2; fail=1; pass_count=""; }
fail_count="$(awk -F'\t' '$2=="FAIL"{n++} END{print n+0}' "$GATES")" || {
  echo "SUMMARY_READ_FAIL fail_count" >&2; fail=1; fail_count=""; }
[[ "$pass_count" =~ ^[0-9]+$ ]] || { echo "SUMMARY_READ_FAIL pass_count_value" >&2; fail=1; }
[[ "$fail_count" =~ ^[0-9]+$ ]] || { echo "SUMMARY_READ_FAIL fail_count_value" >&2; fail=1; }
# GATE-4：最终 summary 只通过唯一的 checked writer 写入一次；写入失败
# （重定向失败/磁盘满）必须让整轮门禁失败。
write_stdout 'SUMMARY scenes=6 proxy=2 pass=%s fail=%s run_id=%s archive=%s' \
  "$pass_count" "$fail_count" "$RUN_ID" "$OUT" \
  || { echo "SUMMARY_WRITE_FAIL stdout" >&2; fail=1; }
if (( fail != 0 )); then
  exit 1
fi
exit 0
