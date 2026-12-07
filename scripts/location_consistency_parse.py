#!/usr/bin/env python3
"""Phase 5 R41 L01-L08 / disabled / lifecycle 严格解析器。

设计原则（任何一条不满足即拒收，绝不轻信客体自报结论）：

* 每个输入文件**只读一次**：崩溃扫描与协议解析复用同一份内存字节/事件，
  二次读取失败绝不可能静默放行崩溃。
* GATE-13：在丢弃任何未封装行之前，先对**完整原始文本**做统一隐私与保留
  命名空间扫描；消息体开头空白被规范化后再识别 `LOC_*`（含 vendor tag）。
* GATE-14：崩溃判定直接调用 `redact_logcat.crash_marker`，与脱敏器/shell
  共用同一实现，绝不维护第二套 A/F/E 规则。
* GATE-7：采集纪元必须来自 runner 独立记录的 `--epoch-anchor`（真实 UTC
  epoch + 设备时区偏移）；解析器只用该锚点校验数据，禁止从样本反推时区。
* header() 保留完整日历日期 (month, day) 与时间；PID 必须为正；同时间不同
  日期一律拒绝。
* 保留协议命名空间 `LOC_*`：所有模式、diag/logcat 双通道、START 之前一律
  拒绝未知事件名；无关 Container 日志不解析键值对，不因重复键误拒。
* 宿主协议行只允许来自受保护 :hs 遥测，且诊断头 PID 必须等于本轮 logcat 观测
  到的唯一 `DIAG_GATE_ONCREATE ... :hs pid=N`。
* 宿主握手精确 1 组有序 START -> SLOT* -> SNAPSHOT -> RESULT -> CLEANUP* -> DONE；
  客体 LOC_SNAPSHOT / LOC_MAIN_REF 各精确 1 条，禁止 last-write-wins。
* 全部 guest 规则结果（L01..L08）与受保护 cell/wifi/gnss 证据都必须早于
  对应的 `LOC_SUMMARY_DONE` / `LOC_HOST_DONE` 阶段边界。
* 所有 wallMs / locTimeMs / guest/host snapshot 锚定到独立 UTC 锚点的统一
  时区/UTC 时刻窗口（不只是同一天，整体 6 小时偏移必拒）；所有 epoch 字段在
  int() 前都经过 <=24 位的有界整数解析器。
* NMEA 逐周期校验合并为单一共享函数：帧格式、GSV 分页 <= 4、GSA/GSV 不得
  串入下一周期 cb、航向 < 360、VTG km/h 与节一致、RMC 速度/航向对照
  ref_time_rmc；RMC 与 GGA 按**完整 GPS epoch**绑定同一 fix，RMC 日期+时间
  始终联合比对。
* GNSS 回调 cbSeq 严格递增；GLONASS 按 G1 信道栅格校验载波；失配场景直接
  比对 GPS/BeiDou/GLONASS 三星座精确预期 SVID 列表。
* 无线电（LTE / WifiInfo / 扫描）重复或冲突在规则评估**之前**拒绝；WifiInfo
  的 scanSeq / scanTimestampUs / scanAgeUs 与其 LOC_WIFI_RAW 行逐字段一致；
  每条 RAW 的观测时钟 bootNs 与行号都必须严格先于 CONN；bootNs 锚定到同场景
  定位/GNSS 窗口。
* 槽位清理回执必须与权威 `LOC_PROFILE_CLEAR` 的版本/gen 及预期 slot 身份
  精确 join，并显式拒绝 `appliedActive=true`。
* 代理两通道都必须绑定 probe PID；阶段顺序、replacement generation 内的
  sibling 交付与 `LOC_RETIRE_RAW` 退役事件逐项核对。
* 崩溃检测按 threadtime 记录级判定；普通 SIGBUS handler 注册与 ANR 计数器
  信息日志不误拒。
* 隐私扫描覆盖完整 logcat 的全部 Tag、全部记录与全部匹配字段：保留 LOC_*
  命名空间、scanTimestampUs、NMEA 原文、IP/MAC 与测量字段一律拒绝；原始
  IP/MAC 必须已由 `scripts/redact_logcat.py` 在归档前脱敏。
* 任何必需字段解析失败立即登记错误码并丢弃该畸形记录，绝不让 None 进入评估
  容器。
* `--selftest` 100% 纯内存、0 磁盘写入，逐条断言精确结构化错误码。

用法：
  location_consistency_parse.py --mode scene --scene coherent --run-id ID \
      --epoch-anchor anchor.txt --diag diag.txt --log logcat.txt --crash crash.txt
  location_consistency_parse.py --mode disabled --run-id ID ...
  location_consistency_parse.py --mode lifecycle --run-id ID ...
  location_consistency_parse.py --selftest
"""
import argparse
import datetime
import math
import os
import re
import sys

# GATE-14：Bash/Python 共用的崩溃规则只存在于 redact_logcat.py。
sys.dont_write_bytecode = True
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
try:
    import redact_logcat as _redact_lib
except ImportError as _exc:  # pragma: no cover - 部署缺失必须 fail-closed
    raise SystemExit("FAIL missing shared redact_logcat.py: %s" % _exc)

# ---------------------------------------------------------------- 常量

RULES = ["L01", "L02", "L03", "L04", "L05", "L06", "L07", "L08"]
SCENES = ["coherent", "neg_mock_flag", "neg_divergent_provider", "neg_jump",
          "neg_bad_nmea_checksum", "neg_gnss_cell_mismatch"]
NEG_TARGET = {
    "neg_mock_flag": "L01",
    "neg_divergent_provider": "L03",
    "neg_jump": "L05",
    "neg_bad_nmea_checksum": "L07",
    "neg_gnss_cell_mismatch": "L08",
}
ROLE_PKG = {
    "main": "com.elegy.guestapp",
    "remote": "com.elegy.guestapp",
    "guest2": "com.elegy.guestapp2",
}
ROLE_PROCESS = {
    "main": "com.elegy.guestapp",
    "remote": "com.elegy.guestapp:remote",
    "guest2": "com.elegy.guestapp2",
}
SCENE_ROLES = {"coherent": ["main", "remote", "guest2"]}
SCENE_CLEANUP = {"coherent": ["com.elegy.guestapp", "com.elegy.guestapp2"]}
for _neg in NEG_TARGET:
    SCENE_ROLES[_neg] = ["main"]
    SCENE_CLEANUP[_neg] = ["com.elegy.guestapp"]

SCENE_FAULT = {"coherent": "none"}
for _neg in NEG_TARGET:
    SCENE_FAULT[_neg] = _neg[4:]

HOST_PKG = "com.elegy.container"
HS_PROCESS = HOST_PKG + ":hs"
PROBE_PKG = "com.elegy.locprobe"

MAIN_WIFI = {
    "ssid": "Beijing-Lab-5G",
    "bssid": "8C:1A:BF:2E:10:01",
    "freq": 5180,
    "rssi": -58,
    "neighbors": [
        ("Beijing-Lab-2.4G", "8C:1A:BF:2E:10:02", 2437, -71),
        ("CMCC-Office-BJ", "8C:1A:BF:2E:10:03", 5745, -77),
        ("ChinaNet-BJ", "8C:1A:BF:2E:10:04", 2412, -83),
    ],
}
GUEST2_WIFI = {
    "ssid": "Shanghai-Lab-5G",
    "bssid": "D0:17:69:3A:20:01",
    "freq": 5745,
    "rssi": -61,
    "neighbors": [
        ("Shanghai-Lab-2.4G", "D0:17:69:3A:20:02", 2437, -69),
        ("CMCC-Office-SH", "D0:17:69:3A:20:03", 5180, -75),
        ("ChinaNet-SH", "D0:17:69:3A:20:04", 2462, -80),
    ],
}
CELL = {
    "main": dict(mcc=460, mnc=0, tac=46821, ci=21847231, pci=178,
                 earfcn=1850, rsrp=-93),
    "guest2": dict(mcc=460, mnc=0, tac=12345, ci=998877, pci=201,
                   earfcn=38950, rsrp=-91),
}
CELL["remote"] = CELL["main"]
BASE = {
    "main": dict(lat=39.9087, lon=116.3975, geoid=-8.5),
    "remote": dict(lat=39.9087, lon=116.3975, geoid=-8.5),
    "guest2": dict(lat=31.2304, lon=121.4737, geoid=12.3),
}
CITY_RADIUS_M = 5000.0
GEOID_TOL_M = 0.2
NMEA_MAX = 256
GNSS_MAX_CYCLES = 8
SNAPSHOT_TOL_DEG = 1e-9
CROSS_DIST_TOL_M = 0.1
SATELLITE_WINDOW_NS = 15_000_000_000
CYCLE_PAIR_TOL_MS = 2_000
EVIDENCE_BEFORE_HOST_DONE = {
    "LOC_SAMPLE", "LOC_NMEA_RAW", "LOC_GNSS_CYCLE", "LOC_GNSS_SAT",
    "LOC_CELL_RAW", "LOC_WIFI_CONN", "LOC_WIFI_RAW",
    # GATE-5：受保护的跨客体 coherence / isolation 证据同样必须在 DONE 之前。
    "REMOTE_LOC_COHERENT", "DUAL_GUEST_LOC_ISOLATED",
}
RADIO_BOOT_SLACK_NS = 15_000_000_000
CAPTURE_SKEW_MS = 10_000
DIVERGENT_MIN_M = 40_000.0
DIVERGENT_MAX_M = 60_000.0
GPS_PROVIDER_TOL_M = 60.0

# 失配注入：与 VirtualLocationEngine.mismatchBssid() 的 (b & 0xfe) 完全一致。
MISMATCH_WIFI = {
    "ssid": "TamperedNet",
    "bssid": "02:fe:fe:00:00:00",
    "freq": 5180,
    "rssi": -58,
    "neighbors": [
        ("TamperedNet-0", "02:00:00:00:00:00", 2437, -71),
        ("TamperedNet-1", "02:00:02:00:00:00", 5745, -77),
        ("TamperedNet-2", "02:00:04:00:00:00", 2412, -83),
    ],
}
SHIFT = {1: 7, 5: 10, 3: 5}
SVID_MAX = {1: 32, 5: 63, 3: 24}
GPS_SV = [(2, 48.16, 289.70, 33.76), (5, 47.60, 16.82, 31.51),
          (7, 70.32, 220.75, 33.86), (9, 19.62, 157.23, 32.19),
          (13, 46.21, 278.60, 33.04), (15, 28.24, 331.87, 38.68),
          (20, 69.85, 88.16, 41.41), (24, 75.75, 244.47, 35.67)]
BDS_SV = [(5, 23.98, 300.78, 32.87), (6, 26.24, 84.41, 38.37)]
GLO_SV = [(3, 32.68, 301.57, 37.35), (4, 37.66, 60.10, 34.66)]
CARRIER = {1: 1575420032.0, 5: 1561097984.0, 3: 1602562560.0}
GLO_CARRIER_2 = 1604249984.0
GLO_GRID = (1602.0e6, 0.5625e6, -7, 6, 0.5e3)

HEADER_RE = re.compile(
    r"^([0-9]{2})-([0-9]{2}) ([0-9]{2}):([0-9]{2}):([0-9]{2})\.([0-9]{3})"
    r" +([0-9]{1,7}) +([0-9]{1,7}) +([VDIWEFA]) +(GuestApp|Container): (.*)$",
    re.ASCII | re.S)
PROTO_TAG_RE = re.compile(r"^(GuestApp:|Container:)")
ANY_HEADER_RE = re.compile(
    r"^([0-9]{2})-([0-9]{2}) ([0-9]{2}):([0-9]{2}):([0-9]{2})\.([0-9]{3})"
    r" +([0-9]{1,7}) +([0-9]{1,7}) +([VDIWEFA]) +(.*)$",
    re.ASCII | re.S)
TAG_SPLIT_RE = re.compile(r"([^:]*?): (.*)$", re.S)
TOKEN_RE = re.compile(r"(?<![A-Za-z0-9_])([A-Za-z_][A-Za-z0-9_]*)=([^ \t]+)",
                      re.ASCII)
INT_RE = re.compile(r"^[+-]?[0-9]+$", re.ASCII)
FLOAT_RE = re.compile(r"^[+-]?(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)$", re.ASCII)
BSSID_RE = re.compile(r"^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$", re.ASCII)
HEX_RE = re.compile(r"^(?:[0-9A-Fa-f]{2})+$", re.ASCII)
RUN_ID_RE = re.compile(r"^[A-Za-z0-9_.-]{1,80}$", re.ASCII)
MAC_RE = re.compile(
    r"(?<![0-9A-Fa-f])(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}"
    r"(?![0-9A-Fa-f])", re.ASCII)
LOCATION_STR_RE = re.compile(
    r"Location\[[a-z]+\s+-?[0-9]{1,3}\.[0-9]{3,},-?[0-9]{1,3}\.[0-9]{3,}",
    re.ASCII)

HOST_PROTO = {
    "LOC_HOST_START", "LOC_HOST", "LOC_HOST_SNAPSHOT", "LOC_HOST_RESULT",
    "LOC_HOST_CLEANUP", "LOC_HOST_DONE",
}
GUEST_RAW = {
    "LOC_SAMPLE", "LOC_NMEA_RAW", "LOC_GNSS_CYCLE", "LOC_GNSS_SAT",
    "LOC_CELL_RAW", "LOC_WIFI_CONN", "LOC_WIFI_RAW", "LOC_SNAPSHOT",
    "LOC_MAIN_REF", "REMOTE_LOC_COHERENT", "DUAL_GUEST_LOC_ISOLATED",
}
LOG_GUEST = {"LOC_PROBE", "LOC_COLLECT", "LOC_NMEA"}
PROXY = {"LOC_PROXY_CLEANUP", "LOC_PROXY_LIFECYCLE", "LOC_CURRENT_CANCELLED",
         "LOC_CURRENT_DELIVERED", "LOC_STATE_CHANGED",
         "LOC_REG_PASSTHROUGH", "LOC_UNREG_PASSTHROUGH"}
# 允许出现在 logcat/诊断通道、但不属于场景协议的运行日志（与 Java 源码字面量
# 一一对应：scripts/audit 静态抽取，未知 LOC_* 仍一律拒绝）。
OPERATIONAL = {
    "LOC_ACTIVITY_TOKEN_FAIL", "LOC_AM_SERVICE_FAIL", "LOC_ATM_SERVICE_FAIL",
    "LOC_CELL_CTOR_FAIL", "LOC_CELL_FIELD_MISMATCH", "LOC_CELL_IDENTITY_FAIL",
    "LOC_CELL_NULL", "LOC_CELL_TYPE_FAIL", "LOC_CELL_VALIDATE_FAIL",
    "LOC_COLLECT_CURRENT_FAIL", "LOC_COLLECT_DRAIN_INTERRUPTED",
    "LOC_COLLECT_DRAIN_TIMEOUT", "LOC_COLLECT_GNSS_REG_FAIL",
    "LOC_COLLECT_GNSS_SNAPSHOT_FAIL", "LOC_COLLECT_GNSS_UNREG_FAIL",
    "LOC_COLLECT_LAST_FAIL", "LOC_COLLECT_LOC_REG_FAIL",
    "LOC_COLLECT_LOC_UNREG_FAIL", "LOC_COLLECT_NMEA_REG_FAIL",
    "LOC_COLLECT_NMEA_UNREG_FAIL",
    "LOC_DEBUG_LAUNCH_OK", "LOC_DEBUG_LAUNCH_REJECT",
    "LOC_DEBUG_REDELIVERY_OK", "LOC_DEBUG_REDELIVERY_REJECT",
    "LOC_DEBUG_UI_DISABLED", "LOC_DIAG_STORE_FAIL",
    "LOC_HOST_CALL_FAIL", "LOC_HOST_CALL_REJECT",
    "LOC_HOST_CLEANUP_COVER_FAIL", "LOC_HOST_CLEANUP_FAIL",
    "LOC_HOST_DIAG_LINES_MISSING",
    "LOC_HOST_FAIL", "LOC_HOST_PROBE_TIMEOUT", "LOC_HOST_PROFILE",
    "LOC_LAUNCHED_PKG_PUBLIC_FAIL", "LOC_LAUNCHED_PKG_UNAVAILABLE",
    "LOC_LAUNCHED_UID_UNAVAILABLE", "LOC_MOCK_FLAG_FAIL", "LOC_MSL_FAIL",
    "LOC_NATIVE_UNREG", "LOC_NEW_INSTANCE_FAIL", "LOC_PROBE_CELL_FAIL",
    "LOC_PROBE_FAIL", "LOC_PROBE_HOST_FAIL", "LOC_PROBE_REJECT",
    "LOC_PROBE_WIFI_FAIL", "LOC_PROFILE_ACTIVE", "LOC_PROFILE_CLEAR",
    "LOC_PROFILE_DISABLED", "LOC_PROFILE_GET_UNBOUND",
    "LOC_PROFILE_APPLY_BUSY", "LOC_PROFILE_LISTENER_FAIL",
    "LOC_PROFILE_LOCAL", "LOC_PROFILE_PUSH",
    "LOC_PROFILE_PUSH_APPLY_FAIL", "LOC_PROFILE_REFRESH",
    "LOC_PROFILE_REFRESH_FAIL", "LOC_PROFILE_REFRESH_PKG_REJECT",
    "LOC_PROFILE_REFRESH_SUBMIT_FAIL", "LOC_PROFILE_REFRESH_UNAVAILABLE",
    "LOC_PROFILE_SEED", "LOC_PROFILE_SEED_APPLIED", "LOC_PROFILE_SEED_CLEAR",
    "LOC_PROFILE_SEED_CLEAR_FAIL", "LOC_PROFILE_SEED_FAIL",
    "LOC_PROFILE_SEED_NOT_APPLIED",
    "LOC_PROFILE_SEED_REJECT", "LOC_PROFILE_SEQ_READ_FAIL",
    "LOC_PROFILE_SEQ_READ_INVALID", "LOC_PROFILE_SET", "LOC_PROFILE_STALE",
    "LOC_PROFILE_LISTENER_STALE", "LOC_PROFILE_PUBLISH",
    "LOC_PROFILE_PUSH_FAIL", "LOC_PROFILE_REQUIRED_LISTENER_MISSING",
    "LOC_HOST_PROFILE_PUBLISH", "LOC_HOST_PROFILE_PUBLISH_FAIL",
    "LOC_NATIVE_REGISTER_PENDING", "LOC_NATIVE_REREGISTER_PENDING",
    "LOC_UNREG_DEFERRED", "LOC_UNREG_RETRY", "LOC_UNREG_RETRY_PENDING",
    "LOC_RETIRE_RAW",
    "LOC_PROXY", "LOC_PUSH", "LOC_PUSH_STOPPED", "LOC_REG_LISTENER",
    "LOC_REMOTE_CALLBACK_NOT_BINDER", "LOC_REMOTE_CALLBACK_NO_CTOR",
    "LOC_SCANRESULT_CTOR_FAIL", "LOC_SCAN_BSSID_INVALID",
    "LOC_SELFTEST", "LOC_SELFTEST_CHECK",
    "LOC_SCAN_DUP_BSSID", "LOC_SCAN_FIELD_MISMATCH", "LOC_SCAN_INVALID",
    "LOC_SCAN_SSID_BYTES_MISMATCH", "LOC_SCAN_SSID_FAIL",
    "LOC_SCAN_SSID_MISMATCH", "LOC_SCAN_TS", "LOC_SCAN_WIFISSID_MISSING_FIELD",
    "LOC_SCAN_WIFISSID_NOT_STORED", "LOC_SCAN_WIFISSID_VERIFY_FAIL",
    "LOC_SNAPSHOT_FAIL", "LOC_UNREG", "LOC_WIFI_CTOR_FAIL",
    "LOC_WIFI_READBACK_MISMATCH", "LOC_WIFI_SSID_CLASS_FAIL",
    "LOC_WIFI_SSID_FACTORY_FAIL", "LOC_WIFI_SSID_READBACK_FAIL",
    "LOC_WIFI_SSID_UNAVAILABLE",
    "LOC_SUMMARY_START", "LOC_SUMMARY_SNAPSHOT", "LOC_SUMMARY_RESULT",
    "LOC_SUMMARY_DONE", "LOC_SUMMARY_SLOT", "LOC_SUMMARY_CLEANUP",
}
SCENE_EVENTS = {"LOC_SCENE_START", "LOC_SCENE_END"}
KNOWN_ALL = (HOST_PROTO | GUEST_RAW | LOG_GUEST | PROXY | OPERATIONAL
             | SCENE_EVENTS)
PROTO_PREFIXES = ("LOC_", "REMOTE_LOC_", "DUAL_GUEST_")

# GATE-14：崩溃匹配只有 redact_logcat.crash_marker/find_crashes 一个实现，
# 解析器不再定义任何本地 SIG/tombstone/级别关键字集合。
PRIVACY_KEYS = _redact_lib.PRIVACY_KEYS
# GATE-13：IP/MAC 与数值别名扫描全部复用共享脱敏器的唯一实现——解析器绝不
# 维护第二套边界/标点规则（`10.0.0.1.`、`addr:2001:db8::1` 等同步覆盖）。
IPV4_RE = _redact_lib.IPV4_RE
IPV6_SPAN_RE = _redact_lib.IPV6_SPAN_RE
MAC_RE = _redact_lib.MAC_RE
PRIVACY_KEY_RE = _redact_lib.PRIVACY_KEY_RE
# 全部 NMEA talker（GP/GN/GL/GA/GB/BD/QZ...）+ 句名，绝不只认 GP。
NMEA_RAW_RE = re.compile(r"\$[A-Z]{2}[A-Z0-9]{3},[^*\r\n]{1,200}\*[0-9A-Fa-f]{2}",
                         re.ASCII)
NAMESPACE_TOKEN_RE = re.compile(
    r"(?<![A-Za-z0-9_])(LOC_[A-Z0-9_]+|REMOTE_LOC_[A-Z0-9_]+|"
    r"DUAL_GUEST_[A-Z0-9_]+)(?![A-Za-z0-9_])", re.ASCII)
SSID_MARKERS = ("Beijing-Lab", "Shanghai-Lab", "TamperedNet",
                "CMCC-Office", "ChinaNet")

DENY_CLEAR = "clearLocationProfile_denied:_caller_is_not_host_main_process"
DENY_SET = "setLocationProfile_denied:_caller_is_not_host_main_process"
PROXY_STREAM_FIELDS = ("locationPushes", "gnssPushes", "nmeaPushes",
                       "afterRemove", "afterDrain", "gnssAfterUnreg",
                       "nmeaAfterUnreg", "gnssAfterDrain", "nmeaAfterDrain")
PROXY_FLAG_FIELDS = ("pushThreadAlive", "streamsStable", "disabledSilent",
                     "noException", "drainOk", "cancelOk")
PROXY_TEARDOWN_EXPECT = {"pushThreadAlive": "false", "streamsStable": "true",
                         "disabledSilent": "true", "noException": "true",
                         "drainOk": "true", "cancelOk": "true"}
LIFECYCLE_COUNTS = ("enabledPushes", "clearBefore", "afterClear", "clearAfter",
                    "afterReenable", "afterReplace", "cancelDelivered",
                    "siblingDelivered", "budgetPushes")
# 受保护 diag 生命周期行实际携带的标志（与共享 logcat 双向核对）。
LIFECYCLE_DIAG_FLAGS = ("clearPushThreadAlive", "sameManagers",
                        "replacedFixOk", "replacedWifiOk",
                        "replacedPeriodicOk", "replacedCellOk",
                        "replacedScanOk", "siblingOk", "ok",
                        "cancelAOk", "cancelBOk", "unregOk", "drainOk",
                        "noException", "teardownOk")
LIFECYCLE_LOG_FLAGS = ("sameManagers", "replacedFixOk", "replacedWifiOk",
                       "replacedPeriodicOk", "replacedCellOk",
                       "replacedScanOk", "siblingOk", "ok",
                       "clearSilent", "cancelOk", "budgetOk", "durationOk",
                       "cancelAOk", "cancelBOk", "unregOk", "drainOk",
                       "noException", "teardownOk")
MAX_RETIRE_RE = re.compile(
    r"^regId_([1-9][0-9]*)_kind_([a-z]+)_provider_([a-z]+)"
    r"_reason_maxUpdates_deliveries_([0-9]+)_gen_([0-9]+)$", re.ASCII)
DUR_RETIRE_RE = re.compile(
    r"^regId_([1-9][0-9]*)_kind_([a-z]+)_provider_([a-z]+)"
    r"_reason_duration_deliveries_([0-9]+)_gen_([0-9]+)$", re.ASCII)


class Event(object):
    __slots__ = ("src", "line_no", "mon", "day", "pid", "tid", "level",
                 "tag", "msg", "tod")

    def __init__(self, src, line_no, mon, day, pid, tid, level, tag, msg, tod):
        self.src = src
        self.line_no = line_no
        self.mon = mon
        self.day = day
        self.pid = pid
        self.tid = tid
        self.level = level
        self.tag = tag
        self.msg = msg
        self.tod = tod

    def where(self):
        return "%s:%d" % (self.src, self.line_no)


class Nmea(object):
    __slots__ = ("type", "body", "checksum_ok", "checksum_declared",
                 "checksum_calc", "fields", "lat", "lon",
                 "alt", "geoid", "knots", "course", "sats", "tod", "date",
                 "quality", "units_ok", "status", "gsv_total", "gsv_frame",
                 "prns", "gsv_sats", "gsv_tuples", "vtg_course", "vtg_knots",
                 "vtg_kmh",
                 "vtg_units_ok", "gsa_mode", "gsa_fix", "hdop")

    def __init__(self):
        self.type = None
        self.body = None
        self.checksum_ok = False
        self.checksum_declared = None
        self.checksum_calc = None
        self.fields = []
        self.lat = None
        self.lon = None
        self.alt = None
        self.geoid = None
        self.knots = None
        self.course = None
        self.sats = None
        self.tod = None
        self.date = None
        self.quality = None
        self.units_ok = False
        self.status = None
        self.gsv_total = None
        self.gsv_frame = None
        self.prns = []
        self.gsv_sats = []
        self.gsv_tuples = 0
        self.vtg_course = None
        self.vtg_knots = None
        self.vtg_kmh = None
        self.vtg_units_ok = False
        self.gsa_mode = None
        self.gsa_fix = None
        self.hdop = None


class Sample(object):
    __slots__ = ("seq", "source", "req", "ret", "wall", "boot", "time",
                 "elapsed", "lat", "lon", "alt", "has_msl", "msl", "acc",
                 "speed", "bearing", "is_mock", "from_mock", "extra_mock",
                 "tod", "line")

    def __init__(self):
        self.seq = None


class RoleData(object):
    def __init__(self, role, pid):
        self.role = role
        self.pid = pid
        self.samples = []
        self.nmea = []          # (seq, cb, raw, Nmea)
        self.gnss = {}          # cbSeq -> dict
        self.gnss_order = []
        self.cell = None
        self.wifi_conn = None
        self.wifi_aps = []
        self.snapshot = None
        self.snapshot_count = 0
        self.main_ref = None
        self.main_ref_count = 0
        self.marker = None
        self.marker_count = 0
        self.marker_kind = None
        self.collect = None
        self.nmea_summary = None
        self.probes = {}
        self.probe_done = 0
        self.cycles = []
        self.pairs = []
        self.gsv = {}
        self.refs = None
        self.tz = None
        self.boot_lo = None
        self.boot_hi = None
        self.radio_boot = []


# ---------------------------------------------------------------- 基础解析

def header(line):
    """严格 ASCII threadtime；返回 (mon, day, pid, tid, level, tag, msg, tod_ms)。"""
    m = HEADER_RE.match(line)
    if not m:
        return None
    mo, da, hh, mi, ss, ms, pid_s, tid_s, level, tag, msg = m.groups()
    try:
        mo, da, hh, mi, ss, ms = (int(mo), int(da), int(hh), int(mi),
                                  int(ss), int(ms))
        pid = int(pid_s)
        tid = int(tid_s)
        # 2024 为闰年：允许 02-29，但拒绝 02-30 / 04-31 / 13-01。
        datetime.date(2024, mo, da)
    except (ValueError, OverflowError):
        return None
    if pid <= 0 or tid < 0 or hh > 23 or mi > 59 or ss > 59 or ms > 999:
        return None
    tod = ((hh * 60 + mi) * 60 + ss) * 1000 + ms
    return mo, da, pid, tid, level, tag, msg, tod


def any_header(line):
    """宽松 threadtime 头：用于崩溃记录级判定与全 Tag 隐私扫描。"""
    m = ANY_HEADER_RE.match(line)
    if not m:
        return None
    mo, da, hh, mi, ss, ms, pid_s, tid_s, level, rest = m.groups()
    try:
        mo, da, hh, mi, ss, ms = (int(mo), int(da), int(hh), int(mi),
                                  int(ss), int(ms))
        pid = int(pid_s)
        tid = int(tid_s)
        datetime.date(2024, mo, da)
    except (ValueError, OverflowError):
        return None
    if pid <= 0 or tid < 0 or hh > 23 or mi > 59 or ss > 59 or ms > 999:
        return None
    tod = ((hh * 60 + mi) * 60 + ss) * 1000 + ms
    tag = ""
    msg = rest
    tm = TAG_SPLIT_RE.match(rest)
    if tm is not None:
        tag = tm.group(1).strip()
        msg = tm.group(2)
    return mo, da, pid, tid, level, tag, msg, tod


def event_name(msg):
    return msg.split(" ", 1)[0] if msg else ""


def events_from_text(text, src):
    """把整份文本解析成事件；同时返回头部/协议形态错误。文件只读一次。

    GATE-13：先对**完整原始文本**做统一隐私与保留命名空间扫描，再丢弃任何
    未封装行；消息体开头空白先规范化，避免带前导空格的 vendor `LOC_*` 漏网。
    GATE-14：崩溃扫描直接复用 redact_logcat.find_crashes，不再维护第二套规则。
    """
    events = []
    errs = []
    for i, line in enumerate(text.split("\n"), 1):
        # 完整原始文本扫描（含随后会被丢弃的未封装行）。
        for m in NAMESPACE_TOKEN_RE.finditer(line):
            if m.group(1) not in KNOWN_ALL:
                errs.append("unknown_loc_event:%s:%s:%d"
                            % (m.group(1), src, i))
        if src == "log":
            for hit in _privacy_hits(line):
                errs.append("privacy_leak:raw:%s" % hit)
            for marker in SSID_MARKERS:
                if marker in line:
                    errs.append("privacy_leak:raw:ssid")
                    break
        # NMEA 帧规则：至多 1 个尾随 \r（其后紧跟 \n 或行尾）；双 \r\r 直接判帧错误。
        trailing_cr = len(line) - len(line.rstrip("\r"))
        if trailing_cr > 1 and "sentence=" in line:
            errs.append("nmea_frame:%s:%d" % (src, i))
        line = line.rstrip("\r")
        h = header(line)
        if h is not None:
            ev = Event(src, i, h[0], h[1], h[2], h[3], h[4], h[5],
                       h[6].lstrip(" \t"), h[7])
            if ev.tag in ("GuestApp", "Container"):
                name = event_name(ev.msg)
                if name.startswith(PROTO_PREFIXES) and not ev.msg.isascii():
                    errs.append("non_ascii_protocol:%s" % ev.where())
            events.append(ev)
            continue
        s = line.strip("\r\n")
        if not s:
            continue
        if (PROTO_TAG_RE.match(s) or " GuestApp: " in s
                or " Container: " in s or " GuestApp:: " in s
                or " Container:: " in s):
            errs.append("bad_header:%s:%d" % (src, i))
            continue
        h = any_header(line)
        if h is not None:
            events.append(Event(src, i, h[0], h[1], h[2], h[3], h[4], h[5],
                                h[6].lstrip(" \t"), h[7]))
            continue
        if src == "diag":
            errs.append("bad_header:%s:%d" % (src, i))
            continue
    crash_src = {"crash": "crashbuf", "log": "logcat"}.get(src, src)
    for kind in _redact_lib.find_crashes(text):
        errs.append("crash_record:%s:%s"
                    % (crash_src, kind.split(":")[-1]))
    return events, errs


def tokens(msg, tail_key=None):
    """解析 key=value；tail_key 的值取到行尾（NMEA 原文绝不按空格截断）。"""
    tail = None
    body = msg
    if tail_key is not None:
        needle = " " + tail_key + "="
        idx = msg.find(needle)
        if idx >= 0:
            body = msg[:idx]
            tail = msg[idx + len(needle):]
        elif msg.startswith(tail_key + "="):
            body = ""
            tail = msg[len(tail_key) + 1:]
    pairs = TOKEN_RE.findall(body + " ")
    keys = [k for k, _ in pairs]
    if len(keys) != len(set(keys)):
        dup = sorted({k for k in keys if keys.count(k) > 1})
        return {}, tail, "duplicate_key:" + ",".join(dup)
    return dict(pairs), tail, None


def as_int(toks, key, errs, where, lo=None, hi=None):
    v = toks.get(key)
    if v is None:
        errs.append("missing_%s:%s" % (key, where))
        return None
    if len(v) > 24:
        errs.append("field_len_%s:%s" % (key, where))
        return None
    if not INT_RE.match(v):
        errs.append("field_fmt_%s:%s=%s" % (key, where, v))
        return None
    n = int(v)
    if lo is not None and n < lo:
        errs.append("field_range_%s:%s=%s" % (key, where, v))
        return None
    if hi is not None and n > hi:
        errs.append("field_range_%s:%s=%s" % (key, where, v))
        return None
    return n


def as_float(toks, key, errs, where, lo=None, hi=None):
    v = toks.get(key)
    if v is None:
        errs.append("missing_%s:%s" % (key, where))
        return None
    if len(v) > 24:
        errs.append("field_len_%s:%s" % (key, where))
        return None
    if v in ("nan", "NaN", "inf", "-inf"):
        errs.append("field_fmt_%s:%s=%s" % (key, where, v))
        return None
    if not FLOAT_RE.match(v):
        errs.append("field_fmt_%s:%s=%s" % (key, where, v))
        return None
    f = float(v)
    if not math.isfinite(f):
        errs.append("field_nonfinite_%s:%s" % (key, where))
        return None
    if lo is not None and f < lo:
        errs.append("field_range_%s:%s=%s" % (key, where, v))
        return None
    if hi is not None and f > hi:
        errs.append("field_range_%s:%s=%s" % (key, where, v))
        return None
    return f


def as_bool(toks, key, errs, where):
    v = toks.get(key)
    if v is None:
        errs.append("missing_%s:%s" % (key, where))
        return None
    if v == "true":
        return True
    if v == "false":
        return False
    errs.append("field_bool_%s:%s=%s" % (key, where, v))
    return None


def decode_hex_text(s, errs, where):
    if s is None:
        errs.append("missing_ssidHex:%s" % where)
        return None
    if s == "null":
        errs.append("ssid_null:%s" % where)
        return None
    if len(s) > 256 or len(s) % 2 or not HEX_RE.match(s):
        errs.append("ssid_hex:%s" % where)
        return None
    try:
        return bytes.fromhex(s).decode("utf-8")
    except (ValueError, UnicodeDecodeError):
        errs.append("ssid_utf8:%s" % where)
        return None


def unquote_wifi_info(s):
    if s is not None and len(s) >= 2 and s.startswith('"') and s.endswith('"'):
        return s[1:-1]
    return s


def xor_sum(body):
    cs = 0
    for ch in body:
        cs ^= ord(ch) & 0xFF
    return cs


def xor_ok(body, declared):
    return xor_sum(body) == declared


def nmea_coord(value, hemi, errs, where, axis="lat"):
    if value is None or len(value) > 24 or not FLOAT_RE.match(value):
        errs.append("nmea_coord:%s" % where)
        return None
    v = float(value)
    if not math.isfinite(v) or v < 0:
        errs.append("nmea_coord:%s" % where)
        return None
    deg = int(v / 100.0)
    minute = v - deg * 100.0
    if minute < 0 or minute >= 60.0:
        errs.append("nmea_coord_minute:%s" % where)
        return None
    allowed = ("N", "S") if axis == "lat" else ("E", "W")
    if hemi not in allowed:
        errs.append("nmea_hemi:%s" % where)
        return None
    out = deg + minute / 60.0
    if hemi in ("S", "W"):
        out = -out
    return out


def parse_utc_ms(s, errs, where):
    if not s or len(s) > 16 or not re.fullmatch(
            r"[0-9]{6}(?:\.[0-9]{1,3})?", s, re.ASCII):
        errs.append("nmea_time:%s" % where)
        return None
    h, m, sec = int(s[0:2]), int(s[2:4]), int(s[4:6])
    if h > 23 or m > 59 or sec > 59:
        errs.append("nmea_time_range:%s" % where)
        return None
    ms = 0
    if "." in s:
        frac = s.split(".", 1)[1]
        while len(frac) < 3:
            frac += "0"
        ms = int(frac[:3])
    return ((h * 60 + m) * 60 + sec) * 1000 + ms


def parse_nmea(raw, errs, where):
    """严格 `$BODY*HH`：整行原文，`*` 后恰好两位十六进制。"""
    n = Nmea()
    if raw is None or len(raw) < 9 or len(raw) > 512:
        errs.append("nmea_frame:%s" % where)
        return None
    if not raw.isascii() or not raw.startswith("$"):
        errs.append("nmea_ascii:%s" % where)
        return None
    # 只允许至多 1 个尾随 \r（其后紧跟 \n 或行尾）；双 \r 或内嵌换行一律拒绝。
    body_raw = raw
    if body_raw.endswith("\r\n"):
        body_raw = body_raw[:-2]
    elif body_raw.endswith("\r"):
        body_raw = body_raw[:-1]
    if any(c in body_raw for c in "\r\n\t "):
        errs.append("nmea_frame:%s" % where)
        return None
    raw = body_raw
    if any(ord(c) < 0x20 or ord(c) > 0x7e for c in raw):
        # 末尾 ASCII 0x1C 等控制字符绝不允许混入帧。
        errs.append("nmea_control:%s" % where)
        return None
    if raw.count("*") != 1:
        errs.append("nmea_frame:%s" % where)
        return None
    star = raw.rfind("*")
    if star <= 1 or star + 3 != len(raw):
        errs.append("nmea_frame:%s" % where)
        return None
    hexpart = raw[star + 1:]
    if not re.fullmatch(r"[0-9A-Fa-f]{2}", hexpart, re.ASCII):
        errs.append("nmea_checksum_hex:%s" % where)
        return None
    body = raw[1:star]
    if not re.fullmatch(r"[A-Z0-9]{5}(?:,[ -~]*)?", body, re.ASCII) \
            or "*" in body or "$" in body:
        errs.append("nmea_body_ascii:%s" % where)
        return None
    n.body = body
    n.type = body.split(",", 1)[0]
    if n.type not in ("GPGGA", "GPRMC", "GPGSA", "GPGSV", "GPVTG"):
        errs.append("nmea_type_unknown:%s:%s" % (where, n.type))
        return None
    n.checksum_declared = int(hexpart, 16)
    n.checksum_calc = xor_sum(body)
    n.checksum_ok = n.checksum_declared == n.checksum_calc
    f = body.split(",")
    n.fields = f
    try:
        if n.type == "GPGGA":
            if len(f) != 15:
                errs.append("nmea_gga_fields:%s" % where)
                return None
            n.tod = parse_utc_ms(f[1], errs, where)
            n.lat = nmea_coord(f[2], f[3], errs, where, "lat")
            n.lon = nmea_coord(f[4], f[5], errs, where, "lon")
            if not re.fullmatch(r"[0-9]{1,2}", f[6], re.ASCII):
                errs.append("nmea_gga_quality:%s" % where)
                return None
            n.quality = int(f[6])
            if not re.fullmatch(r"[0-9]{1,2}", f[7], re.ASCII):
                errs.append("nmea_gga_sats:%s" % where)
                return None
            n.sats = int(f[7])
            n.hdop = _nmea_float(f[8], errs, where, "gga_hdop")
            n.alt = _nmea_float(f[9], errs, where, "gga_alt")
            n.units_ok = f[10] == "M" and f[12] == "M"
            n.geoid = _nmea_float(f[11], errs, where, "gga_geoid")
            if f[13] != "" or f[14] != "":
                errs.append("nmea_gga_tail:%s" % where)
                return None
        elif n.type == "GPRMC":
            if len(f) != 13:
                errs.append("nmea_rmc_fields:%s" % where)
                return None
            n.tod = parse_utc_ms(f[1], errs, where)
            n.status = f[2]
            n.lat = nmea_coord(f[3], f[4], errs, where, "lat")
            n.lon = nmea_coord(f[5], f[6], errs, where, "lon")
            n.knots = _nmea_float(f[7], errs, where, "rmc_knots")
            if n.status != "A":
                # 即使 XOR 合法，RMC 的 V（无效）状态也绝不允许。
                errs.append("nmea_rmc_status:%s:%s" % (where, n.status))
            n.course = _nmea_float(f[8], errs, where, "rmc_course")
            if n.knots is not None and n.knots < 0:
                errs.append("nmea_rmc_knots:%s" % where)
            if n.course is not None and not (0.0 <= n.course < 360.0):
                errs.append("nmea_course_range:%s" % where)
            n.date = f[9]
            if not re.fullmatch(r"[0-9]{6}", n.date or "", re.ASCII):
                errs.append("nmea_rmc_date:%s" % where)
                return None
            try:
                datetime.date(2000 + int(n.date[4:6]), int(n.date[2:4]),
                              int(n.date[0:2]))
            except (ValueError, OverflowError):
                errs.append("nmea_rmc_date_calendar:%s" % where)
                return None
        elif n.type == "GPVTG":
            if len(f) != 10:
                errs.append("nmea_vtg_fields:%s" % where)
                return None
            n.vtg_course = _nmea_float(f[1], errs, where, "vtg_course")
            n.vtg_knots = _nmea_float(f[5], errs, where, "vtg_knots")
            n.vtg_kmh = _nmea_float(f[7], errs, where, "vtg_kmh")
            n.vtg_units_ok = (f[2] == "T" and f[6] == "N" and f[8] == "K"
                              and f[9] == "A")
            if n.vtg_course is not None and not (0.0 <= n.vtg_course < 360.0):
                errs.append("nmea_course_range:%s" % where)
            if (n.vtg_knots is not None and n.vtg_knots < 0) \
                    or (n.vtg_kmh is not None and n.vtg_kmh < 0):
                errs.append("nmea_vtg_negative:%s" % where)
            if n.vtg_knots is not None and n.vtg_kmh is not None:
                if abs(n.vtg_kmh - n.vtg_knots * 1.852) > 0.01:
                    errs.append("nmea_vtg_kmh:%s" % where)
        elif n.type == "GPGSA":
            if len(f) != 18:
                errs.append("nmea_gsa_fields:%s" % where)
                return None
            n.gsa_mode = f[1]
            n.gsa_fix = f[2]
            for i in range(3, 15):
                if f[i]:
                    if not re.fullmatch(r"[0-9]{1,2}", f[i], re.ASCII):
                        errs.append("nmea_gsa_prn:%s" % where)
                        return None
                    v = int(f[i])
                    if not 1 <= v <= 32:
                        errs.append("nmea_gsa_prn_range:%s" % where)
                        return None
                    n.prns.append(v)
        elif n.type == "GPGSV":
            if len(f) < 8 or (len(f) - 4) % 4 != 0:
                errs.append("nmea_gsv_fields:%s" % where)
                return None
            if not all(re.fullmatch(r"[0-9]{1,2}", f[i], re.ASCII)
                       for i in (1, 2, 3)):
                errs.append("nmea_gsv_head:%s" % where)
                return None
            n.gsv_total = int(f[1])
            n.gsv_frame = int(f[2])
            n.sats = int(f[3])
            # 每条 GSV 严格至多 4 组卫星 4 元组；空元组同样计入，绝不放行第 5 组。
            n.gsv_tuples = (len(f) - 4) // 4
            if not (1 <= n.gsv_total <= 16 and 1 <= n.gsv_frame <= n.gsv_total
                    and 0 <= n.sats <= 32):
                errs.append("nmea_gsv_range:%s" % where)
                return None
            for i in range(4, len(f), 4):
                if not f[i]:
                    continue
                if not (re.fullmatch(r"[0-9]{1,2}", f[i], re.ASCII)
                        and re.fullmatch(r"[0-9]{1,2}", f[i + 1], re.ASCII)
                        and re.fullmatch(r"[0-9]{1,3}", f[i + 2], re.ASCII)
                        and re.fullmatch(r"[0-9]{1,2}", f[i + 3], re.ASCII)):
                    errs.append("nmea_gsv_sv:%s" % where)
                    return None
                prn = int(f[i])
                elev = float(f[i + 1])
                azim = float(f[i + 2])
                cn0 = float(f[i + 3])
                if not (1 <= prn <= 32 and 0 <= elev <= 90
                        and 0 <= azim < 360 and 0 <= cn0 <= 99):
                    errs.append("nmea_gsv_sv_range:%s" % where)
                    return None
                n.prns.append(prn)
                n.gsv_sats.append((prn, elev, azim, cn0))
    except (ValueError, OverflowError, IndexError):
        errs.append("nmea_field:%s" % where)
        return None
    return n


def _nmea_float(s, errs, where, tag):
    if s is None or len(s) > 24 or not FLOAT_RE.match(s):
        errs.append("nmea_%s:%s" % (tag, where))
        return None
    v = float(s)
    if not math.isfinite(v):
        errs.append("nmea_%s:%s" % (tag, where))
        return None
    return v


# ---------------------------------------------------------------- 几何

def vincenty(lat1, lon1, lat2, lon2):
    a = 6378137.0
    f = 1.0 / 298.257223563
    b = (1.0 - f) * a
    if abs(lat1 - lat2) < 1e-12 and abs(lon1 - lon2) < 1e-12:
        return 0.0
    L = math.radians(lon2 - lon1)
    U1 = math.atan((1.0 - f) * math.tan(math.radians(lat1)))
    U2 = math.atan((1.0 - f) * math.tan(math.radians(lat2)))
    sinU1, cosU1 = math.sin(U1), math.cos(U1)
    sinU2, cosU2 = math.sin(U2), math.cos(U2)
    lam = L
    sinSigma = cosSigma = sigma = sinAlpha = cos2Alpha = cos2SigmaM = 0.0
    for _ in range(200):
        sinLam, cosLam = math.sin(lam), math.cos(lam)
        sinSigma = math.hypot(cosU2 * sinLam,
                              cosU1 * sinU2 - sinU1 * cosU2 * cosLam)
        if sinSigma == 0:
            return 0.0
        cosSigma = sinU1 * sinU2 + cosU1 * cosU2 * cosLam
        sigma = math.atan2(sinSigma, cosSigma)
        sinAlpha = cosU1 * cosU2 * sinLam / sinSigma
        cos2Alpha = 1.0 - sinAlpha * sinAlpha
        cos2SigmaM = (cosSigma - 2.0 * sinU1 * sinU2 / cos2Alpha
                      if cos2Alpha != 0 else 0.0)
        C = f / 16.0 * cos2Alpha * (4.0 + f * (4.0 - 3.0 * cos2Alpha))
        lamPrev = lam
        lam = L + (1.0 - C) * f * sinAlpha * (
            sigma + C * sinSigma * (cos2SigmaM + C * cosSigma
                                    * (-1.0 + 2.0 * cos2SigmaM ** 2)))
        if abs(lam - lamPrev) < 1e-13:
            break
    u2 = cos2Alpha * (a * a - b * b) / (b * b)
    A = 1.0 + u2 / 16384.0 * (4096.0 + u2 * (-768.0 + u2
                                             * (320.0 - 175.0 * u2)))
    B = u2 / 1024.0 * (256.0 + u2 * (-128.0 + u2 * (74.0 - 47.0 * u2)))
    dSigma = B * sinSigma * (cos2SigmaM + B / 4.0 * (
        cosSigma * (-1.0 + 2.0 * cos2SigmaM ** 2)
        - B / 6.0 * cos2SigmaM * (-3.0 + 4.0 * sinSigma ** 2)
        * (-3.0 + 4.0 * cos2SigmaM ** 2)))
    return b * A * (sigma - dSigma)


def distance_m(lat1, lon1, lat2, lon2):
    try:
        d = vincenty(lat1, lon1, lat2, lon2)
        return d if math.isfinite(d) else None
    except (ValueError, OverflowError, ZeroDivisionError):
        return None


def angle_diff(a, b):
    if a is None or b is None or not math.isfinite(a) or not math.isfinite(b):
        return 180.0
    return abs(((a - b + 180.0) % 360.0 + 360.0) % 360.0 - 180.0)


def tod_of(epoch_ms):
    return int(epoch_ms) % 86_400_000


def circ_ms_diff(a, b):
    d = abs(int(a) - int(b)) % 86_400_000
    return min(d, 86_400_000 - d)


def utc_date_of(epoch_ms):
    try:
        return datetime.datetime.fromtimestamp(
            epoch_ms / 1000.0, datetime.timezone.utc).date()
    except (ValueError, OverflowError, OSError):
        return None


def nmea_date_to_date(s):
    try:
        return datetime.date(2000 + int(s[4:6]), int(s[2:4]), int(s[0:2]))
    except (ValueError, TypeError, OverflowError):
        return None


def legal_svid(con, svid):
    if con not in SVID_MAX:
        return False
    return 1 <= svid <= SVID_MAX[con]


def carrier_ok(con, f):
    if f is None or not math.isfinite(f) or f <= 0:
        return False
    if con == 1:
        return abs(f - 1575.42e6) <= 1.0e3
    if con == 5:
        return abs(f - 1561.098e6) <= 1.0e3
    if con == 3:
        base, step, kmin, kmax, tol = GLO_GRID
        k = round((f - base) / step)
        return kmin <= k <= kmax and abs(f - (base + k * step)) <= tol
    return False


def shift_svid(con, svid):
    if con not in SHIFT:
        return svid
    return ((svid + SHIFT[con] - 1) % SVID_MAX[con]) + 1


def unshift_svid(con, svid):
    if con not in SHIFT:
        return svid
    return ((svid - SHIFT[con] - 1) % SVID_MAX[con]) + 1


def expected_svid_sets():
    """失配场景的精确注入 SVID 列表（直接对观测值比对，绝不反移再移回）。"""
    sets = {1: set(), 5: set(), 3: set()}
    for con, arr in ((1, GPS_SV), (5, BDS_SV), (3, GLO_SV)):
        for sv, _, _, _ in arr:
            sets[con].add(shift_svid(con, sv))
    return sets


EXPECTED_MISMATCH_SVID = expected_svid_sets()


def tz_offset_for(header_tod, wall_ms, tol_ms=5000):
    """由 (头部时刻, wall 时刻) 推导时区偏移；必须是 15 分钟整数倍。"""
    raw = (header_tod - tod_of(wall_ms)) % 86_400_000
    best = None
    for cand in (raw - 86_400_000, raw):
        off = int(round(cand / 900_000.0)) * 900_000
        resid = abs(cand - off)
        if resid <= tol_ms and abs(off) <= 14 * 3_600_000:
            if best is None or resid < best[0]:
                best = (resid, off)
    return None if best is None else best[1]


def _date_delta(d, log_date):
    try:
        base = datetime.date(d.year, log_date[0], log_date[1])
    except ValueError:
        return 99
    return abs((d - base).days)


def local_date(wall_ms, off_ms):
    return utc_date_of(wall_ms + off_ms)


def is_midnight_edge(wall_ms, off_ms):
    tod = tod_of(wall_ms + off_ms)
    return tod <= 120_000 or tod >= 86_280_000


# ---------------------------------------------------------------- 通用校验

def _record_ok(errs, before):
    return len(errs) == before


def _all_present(values):
    for v in values:
        if v is None:
            return False
    return True


def _check_namespace(events, errs):
    """全 Tag 保留命名空间：任何 tag 下的未知 LOC_* 事件一律拒绝。"""
    for ev in events:
        name = event_name(ev.msg)
        if name.startswith(PROTO_PREFIXES) and name not in KNOWN_ALL:
            errs.append("unknown_loc_event:%s:%s" % (name, ev.where()))


# ---- 权威采集纪元：以 run_id 内的 YYYYMMDD-HHMMSS 为唯一基锚
RUN_WINDOW_MS = 60 * 60 * 1000
RUN_ANCHOR_RE = re.compile(
    r"(?<![0-9])([0-9]{4})([0-9]{2})([0-9]{2})-([0-9]{2})([0-9]{2})([0-9]{2})"
    r"(?![0-9])", re.ASCII)
_UTC_TZ = datetime.timezone.utc


def bounded_int(value, max_len=24):
    """有界十进制整数解析：长度上限内才 int()，杜绝超长字段触发 ValueError。"""
    if not isinstance(value, str) or len(value) > max_len:
        return None
    if not INT_RE.match(value):
        return None
    try:
        return int(value)
    except ValueError:
        return None


def _run_anchor(run_id):
    """从 run_id 解析权威采集纪元（精确到年月日时分秒）；无日期返回 None。"""
    m = RUN_ANCHOR_RE.search(run_id or "")
    if m is None:
        return None
    try:
        return datetime.datetime(int(m.group(1)), int(m.group(2)),
                                 int(m.group(3)), int(m.group(4)),
                                 int(m.group(5)), int(m.group(6)),
                                 tzinfo=_UTC_TZ)
    except (ValueError, OverflowError):
        return None


def _epoch_ms(dt):
    try:
        return int(dt.timestamp() * 1000)
    except (ValueError, OverflowError, OSError):
        return None


def _mon_day_in_anchor_window(mon, day, tod, anchor):
    """(mon, day, tod) 是否落在 anchor 的权威采集窗口内。

    年份严格取 anchor 年：+1 天/+1 年/上一年一律拒绝；只有真正的零点跨越
    （anchor 本身贴近零点）才允许相邻日历日。
    """
    if anchor is None or mon is None or day is None or tod is None:
        return False
    try:
        d = datetime.date(anchor.year, mon, day)
    except (ValueError, OverflowError):
        return False
    anchor_tod = ((anchor.hour * 60 + anchor.minute) * 60
                  + anchor.second) * 1000 + anchor.microsecond // 1000
    if circ_ms_diff(tod, anchor_tod) > RUN_WINDOW_MS:
        return False
    delta_days = (d - anchor.date()).days
    if delta_days == 0:
        return True
    if abs(delta_days) == 1:
        # 仅当 anchor 本身贴近零点时才承认跨日采集。
        return min(anchor_tod, 86_400_000 - anchor_tod) <= RUN_WINDOW_MS
    return False


class CaptureAnchor(object):
    """GATE-7：runner 独立记录的采集纪元（真实 UTC epoch + 设备时区偏移）。"""

    __slots__ = ("utc_ms", "offset_ms", "run_id", "serial", "source",
                 "timezone")

    def __init__(self, utc_ms, offset_ms, run_id, serial="", source="",
                 timezone=""):
        self.utc_ms = utc_ms
        self.offset_ms = offset_ms
        self.run_id = run_id
        self.serial = serial
        self.source = source
        self.timezone = timezone


ANCHOR_KEYS = ("schema", "source", "run_id", "serial", "utc_epoch_ms",
               "offset_minutes", "device_timezone")


def _load_anchor_text(text):
    """严格解析 epoch_anchor.txt；返回 (CaptureAnchor, error)。"""
    vals = {}
    for i, line in enumerate(text.split("\n"), 1):
        line = line.rstrip("\r")
        if line == "":
            continue
        if "=" not in line:
            return None, "anchor_format:%d" % i
        key, val = line.split("=", 1)
        if key not in ANCHOR_KEYS or key in vals:
            return None, "anchor_key:%s" % key
        vals[key] = val
    for key in ("schema", "run_id", "serial", "utc_epoch_ms",
                "offset_minutes"):
        if key not in vals:
            return None, "anchor_missing:" + key
    if vals["schema"] != "1":
        return None, "anchor_schema"
    if not RUN_ID_RE.match(vals["run_id"]):
        return None, "anchor_run_id"
    if not re.fullmatch(r"[A-Za-z0-9_.-]{0,80}", vals["serial"]):
        return None, "anchor_serial"
    epoch = bounded_int(vals["utc_epoch_ms"])
    if epoch is None or epoch <= 0:
        return None, "anchor_epoch"
    off_min = bounded_int(vals["offset_minutes"])
    if off_min is None or off_min % 15 != 0 or abs(off_min) > 14 * 60:
        return None, "anchor_offset"
    return CaptureAnchor(epoch, off_min * 60_000, vals["run_id"],
                         vals["serial"], vals.get("source", ""),
                         vals.get("device_timezone", "")), None


def _load_anchor(path):
    text, err = _read_text(path)
    if err:
        return None, "anchor_" + err
    return _load_anchor_text(text)


def _epoch_fields(ev):
    """从一条 diag 记录提取 (字段名, 绝对 epoch ms) 列表（有界解析）。"""
    name = event_name(ev.msg)
    t, _, terr = tokens(ev.msg)
    if terr:
        return []
    keys = ()
    if name == "LOC_SAMPLE":
        keys = ("wallMs", "locTimeMs")
    elif name in ("LOC_HOST_SNAPSHOT", "LOC_SNAPSHOT"):
        keys = ("locTimeMs",)
    elif name == "LOC_MAIN_REF":
        keys = ("wallMs",)
    elif name == "LOC_GNSS_CYCLE":
        keys = ("recvWallMs",)
    elif name == "LOC_NMEA_RAW":
        keys = ("cbTimeMs",)
    out = []
    for key in keys:
        val = bounded_int(t.get(key))
        if val is not None:
            out.append((key, val))
    return out


def _check_capture_epoch(log_events, diag_events, run_id, anchor, errs):
    """所有时间戳必须锚定到 runner 独立记录的 UTC 锚点与设备时区偏移。

    GATE-7：绝不再从样本 epoch + 头部时间反推时区（那样“整体 +6 小时”会
    自洽通过）。锚点缺失/不匹配/偏移非法一律 fail-closed；返回权威偏移。
    """
    run_dt = _run_anchor(run_id)
    if run_dt is None:
        errs.append("run_id_no_date")
        return None
    if anchor is None:
        errs.append("epoch_anchor_missing")
        return None
    if anchor.run_id != run_id:
        errs.append("capture_epoch:anchor_run_id")
        return None
    off = anchor.offset_ms
    run_ms = _epoch_ms(run_dt)
    if run_ms is None:
        errs.append("run_id_anchor_unparsable")
        return None
    anchor_local = anchor.utc_ms + off
    if abs(run_ms - anchor_local) > RUN_WINDOW_MS:
        errs.append("capture_epoch:run_id_mismatch")
        return None
    local_dt = utc_date_of(anchor_local)
    if local_dt is None:
        errs.append("capture_epoch:anchor_date")
        return None
    local_dt = datetime.datetime(local_dt.year, local_dt.month, local_dt.day,
                                 tzinfo=_UTC_TZ) + datetime.timedelta(
                                     milliseconds=anchor_local % 86_400_000)
    # 头部（设备本地时间）窗口：只对协议记录判定，避免厂商日志干扰。
    for src, events in (("log", log_events), ("diag", diag_events)):
        for ev in events:
            if src == "log" and ev.tag not in ("Container", "GuestApp"):
                continue
            if not _mon_day_in_anchor_window(ev.mon, ev.day, ev.tod, local_dt):
                errs.append("capture_epoch:%s:%s" % (src, ev.where()))
                return None
    # 所有绝对 epoch 必须落在独立 UTC 锚点窗口内；偏移不接受数据反推。
    epochs = []
    for ev in diag_events:
        for key, epoch in _epoch_fields(ev):
            if epoch <= 0:
                errs.append("capture_epoch:%s:%s" % (key, ev.where()))
                return None
            epochs.append((key, epoch, ev))
    anchor_date = utc_date_of(anchor.utc_ms)
    if anchor_date is None:
        errs.append("capture_epoch:anchor_date")
        return None
    for key, epoch, ev in epochs:
        if abs(epoch - anchor.utc_ms) > RUN_WINDOW_MS:
            errs.append("capture_epoch:%s_%s" % (key, ev.where()))
            return None
        d = utc_date_of(epoch)
        if d is None or abs((d - anchor_date).days) > 1:
            errs.append("capture_epoch:%s_date" % key)
            return None
    return off


def _event_epoch_near(ev, ref_ms):
    """把 (mon, day, tod) 归一化到参考时刻附近，返回绝对毫秒。"""
    if ref_ms is None:
        return None
    d0 = utc_date_of(ref_ms)
    year = d0.year if d0 else 2026
    best = None
    for y in (year - 1, year, year + 1):
        try:
            dt = datetime.datetime(y, ev.mon, ev.day, tzinfo=_UTC_TZ) \
                + datetime.timedelta(milliseconds=ev.tod)
        except (ValueError, OverflowError):
            continue
        v = _epoch_ms(dt)
        if v is None:
            continue
        d = abs(v - ref_ms)
        if best is None or d < best[0]:
            best = (d, v)
    return best[1] if best else None


def _check_capture_date(log_events, errs, label):
    """所有协议事件共享同一日历日期；返回该 (mon, day)。"""
    dates = set()
    for ev in log_events:
        if ev.tag not in ("Container", "GuestApp"):
            continue
        name = event_name(ev.msg)
        if name.startswith(PROTO_PREFIXES):
            dates.add((ev.mon, ev.day))
    if len(dates) != 1:
        errs.append("%s_dates=%s" % (label, sorted(dates)))
        return None
    return next(iter(dates))


_PRIVACY_FLOAT_ALIAS = {
    "lat": "lat", "lon": "lon", "alt": "alt", "acc": "acc",
    "accuracy": "acc", "speed": "speed", "speedMps": "speed",
    "bearing": "bearing", "bearingDeg": "bearing",
    "ownLat": "lat", "peerLat": "lat", "ownLon": "lon", "peerLon": "lon",
    "distMeters": "alt",
}
_PRIVACY_INT_ALIAS = {"locTimeMs", "elapsedNs", "freq", "frequency", "earfcn",
                      "ci", "tac", "scanTsUs", "ageUs", "scanTimestampUs"}


def _privacy_value_ok(key, value):
    if key in _PRIVACY_FLOAT_ALIAS:
        key = _PRIVACY_FLOAT_ALIAS[key]
        if not FLOAT_RE.match(value):
            return False
        try:
            f = float(value)
        except ValueError:
            return False
        if not math.isfinite(f):
            return False
        if key == "lat":
            return -90.0 <= f <= 90.0
        if key == "lon":
            return -180.0 <= f <= 180.0
        return True
    if key in _PRIVACY_INT_ALIAS:
        return bool(INT_RE.match(value))
    if key == "bssid":
        return bool(BSSID_RE.match(value))
    return False


def _v6_spans(text):
    """GATE-1/GATE-13：与脱敏器共用同一套 IPv6 跨度解析（含尾随标点剥离）。"""
    return _redact_lib.ipv6_spans(text)


def _privacy_hits(msg):
    """全字段匹配：每一处别名命中都要检出，绝不只看第一个匹配。"""
    hits = []
    for m in PRIVACY_KEY_RE.finditer(msg):
        if _privacy_value_ok(m.group(1), m.group(2)):
            hits.append(m.group(1))
    if LOCATION_STR_RE.search(msg):
        hits.append("Location[")
    if IPV4_RE.search(msg):
        hits.append("ipv4")
    v6_spans = _v6_spans(msg)
    if v6_spans:
        hits.append("ipv6")
    for m in MAC_RE.finditer(msg):
        if any(a <= m.start() < b for a, b in v6_spans):
            continue
        hits.append("mac")
        break
    if NMEA_RAW_RE.search(msg):
        hits.append("nmea_raw")
    return hits


def _check_privacy(events, errs):
    """全 Tag 扫描全部记录与全部匹配字段（IP/MAC/测量字段/NMEA）。"""
    for ev in events:
        for hit in _privacy_hits(ev.msg):
            errs.append("privacy_leak:%s:%s" % (ev.tag, hit))
        for marker in SSID_MARKERS:
            if marker in ev.msg:
                errs.append("privacy_leak:%s:ssid" % ev.tag)
                break


def _hs_pid(log_events, errs):
    """受保护诊断头必须绑定本轮唯一观测到的 :hs PID。"""
    seen = []
    for ev in log_events:
        if ev.tag != "Container" or not ev.msg.startswith("DIAG_GATE_ONCREATE "):
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            errs.append("hs_pid_" + terr)
            continue
        if as_int(t, "pid", errs, "hs_pid", lo=1) != ev.pid:
            errs.append("hs_pid_header:%s" % ev.where())
        if t.get("process") != HS_PROCESS:
            errs.append("hs_process:%s" % t.get("process"))
        seen.append(ev.pid)
    if len(seen) != 1:
        errs.append("hs_pid_count=%d" % len(seen))
        return None
    return seen[0]


def _check_diag_pid(diag_events, hs_pid, host_pid, guest_pids, errs):
    if hs_pid is None:
        return
    for ev in diag_events:
        if ev.tag != "Container":
            errs.append("diag_tag:%s" % ev.where())
            continue
        if ev.pid != hs_pid:
            errs.append("diag_pid_mismatch:%s:%d/%d"
                        % (ev.where(), ev.pid, hs_pid))
    if host_pid is not None and hs_pid == host_pid:
        errs.append("diag_pid_equals_host")
    if hs_pid in guest_pids:
        errs.append("diag_pid_is_guest")


def _check_diag_date(log_date, diag_events, errs):
    if log_date is None:
        return
    for ev in diag_events:
        if (ev.mon, ev.day) != log_date:
            errs.append("diag_date:%s" % ev.where())
            return


# ---------------------------------------------------------------- 场景解析

def _tokens_or_err(ev, errs, who, tail_key=None):
    t, tail, terr = tokens(ev.msg, tail_key)
    if terr:
        errs.append("%s_%s:%s" % (who, terr, ev.where()))
    return t, tail, terr


def _run_scene(t, run_id, scene, errs, where):
    if t.get("run_id") != run_id:
        errs.append("event_run_id:%s" % where)
    if t.get("scene") != scene:
        errs.append("event_scene:%s" % where)


def _parse_host_result(msg, errs, where):
    """解析 main/remote/guest2 三段摘要；返回 role -> dict 或 None。"""
    out = {}
    marks = [(m.group(1), m.start()) for m in
             re.finditer(r"(?:^| )(main|remote|guest2)=", msg, re.ASCII)]
    if not marks:
        errs.append("host_result_empty:" + where)
        return out
    if [m[0] for m in marks] != ["main", "remote", "guest2"]:
        errs.append("host_result_roles:%s" % [m[0] for m in marks])
    for i, (role, pos) in enumerate(marks):
        end = marks[i + 1][1] if i + 1 < len(marks) else len(msg)
        chunk = msg[pos:end].rstrip()
        chunk = chunk.split("=", 1)[1] if "=" in chunk else chunk
        if chunk == "null":
            out[role] = None
            continue
        m = re.fullmatch(
            r"ok=(true|false),L01=(CLEAR|HIT|UNKNOWN),"
            r"L02=(CLEAR|HIT|UNKNOWN),L03=(CLEAR|HIT|UNKNOWN),"
            r"L04=(CLEAR|HIT|UNKNOWN),L05=(CLEAR|HIT|UNKNOWN),"
            r"L06=(CLEAR|HIT|UNKNOWN),L07=(CLEAR|HIT|UNKNOWN),"
            r"L08=(CLEAR|HIT|UNKNOWN)", chunk, re.ASCII)
        if not m:
            errs.append("host_result_format:%s:%s" % (role, where))
            continue
        g = m.groups()
        out[role] = dict(ok=g[0] == "true",
                         **{RULES[k]: g[k + 1] for k in range(8)})
    return out


def _parse_sample(t, tod, role_pid, errs, where, line):
    before = len(errs)
    s = Sample()
    s.tod = tod
    s.line = line
    s.source = t.get("source")
    s.req = t.get("reqProvider")
    s.ret = t.get("retProvider")
    s.seq = as_int(t, "seq", errs, where, lo=1)
    s.wall = as_int(t, "wallMs", errs, where, lo=1)
    s.boot = as_int(t, "bootNs", errs, where, lo=1)
    s.time = as_int(t, "locTimeMs", errs, where, lo=1)
    s.elapsed = as_int(t, "locElapsedNs", errs, where, lo=1)
    s.lat = as_float(t, "lat", errs, where, lo=-90.0, hi=90.0)
    s.lon = as_float(t, "lon", errs, where, lo=-180.0, hi=180.0)
    s.alt = as_float(t, "alt", errs, where)
    s.has_msl = as_bool(t, "hasMslAlt", errs, where)
    msl = t.get("mslAlt")
    if msl is None:
        errs.append("missing_mslAlt:%s" % where)
        s.msl = None
    elif msl == "nan":
        s.msl = None
    else:
        s.msl = as_float(t, "mslAlt", errs, where)
    s.acc = as_float(t, "acc", errs, where, lo=0.0)
    s.speed = as_float(t, "speed", errs, where, lo=0.0, hi=100.0)
    s.bearing = as_float(t, "bearing", errs, where, lo=0.0, hi=360.0)
    s.is_mock = as_bool(t, "isMock", errs, where)
    s.from_mock = as_bool(t, "isFromMockProvider", errs, where)
    s.extra_mock = as_bool(t, "extraMock", errs, where)
    if s.source not in ("last", "current", "listener"):
        errs.append("sample_source:%s:%s" % (s.source, where))
    if s.req not in ("gps", "fused", "network", "passive"):
        errs.append("sample_req:%s:%s" % (s.req, where))
    if s.ret not in ("gps", "fused", "network", "passive", "none"):
        errs.append("sample_ret:%s:%s" % (s.ret, where))
    if s.ret != s.req:
        errs.append("sample_ret_provider_mismatch:%s:%s/%s"
                    % (where, s.req, s.ret))
    if s.lat == 0.0 and s.lon == 0.0:
        errs.append("sample_zero_coordinate:" + where)
    if s.acc is not None and s.acc <= 0:
        errs.append("sample_acc_nonpositive:" + where)
    if s.has_msl is True and s.msl is None:
        errs.append("sample_msl_missing:" + where)
    if s.has_msl is False and s.msl is not None:
        errs.append("sample_msl_unexpected:" + where)
    if s.has_msl is False:
        errs.append("sample_msl_absent:" + where)
    if s.bearing is not None and not (0.0 <= s.bearing <= 360.0):
        errs.append("sample_bearing:" + where)
    if s.boot is not None and s.elapsed is not None:
        age = s.boot - s.elapsed
        if age < 0 or age > 10_000_000_000:
            errs.append("sample_elapsed_age:" + where)
    if s.seq is not None and role_pid is not None and role_pid <= 0:
        errs.append("sample_role_pid:" + where)
    required = (s.seq, s.wall, s.boot, s.time, s.elapsed, s.lat, s.lon,
                s.alt, s.acc, s.speed, s.bearing, s.is_mock, s.from_mock,
                s.extra_mock, s.has_msl)
    if not _record_ok(errs, before) or not _all_present(required):
        errs.append("invalid_record:LOC_SAMPLE:%s" % where)
        return None
    if abs(s.wall - s.time) > 10_000:
        errs.append("sample_wall_loc_skew:" + where)
        return None
    return s


def _parse_gnss_sat(t, rd, errs, where):
    before = len(errs)
    cbseq = as_int(t, "cbSeq", errs, where, lo=1)
    wall = as_int(t, "recvWallMs", errs, where, lo=1)
    boot = as_int(t, "recvBootNs", errs, where, lo=1)
    con = as_int(t, "constellation", errs, where, lo=1, hi=7)
    svid = as_int(t, "svid", errs, where, lo=1, hi=64)
    used = as_bool(t, "usedInFix", errs, where)
    cn0 = as_float(t, "cn0", errs, where, lo=0.0, hi=63.0)
    elev = as_float(t, "elev", errs, where, lo=-90.0, hi=90.0)
    azim = as_float(t, "azim", errs, where, lo=0.0, hi=360.0)
    has = as_bool(t, "hasCarrierFreq", errs, where)
    carrier = None
    if has is True:
        carrier = as_float(t, "carrierFreqHz", errs, where,
                           lo=1.0e6, hi=2.0e9)
    elif t.get("carrierFreqHz") != "nan":
        errs.append("gnss_carrier_unexpected:" + where)
    if not _record_ok(errs, before):
        errs.append("invalid_record:LOC_GNSS_SAT:%s" % where)
        return
    if None in (cbseq, con, svid):
        return
    cyc = rd.gnss.get(cbseq)
    if cyc is None:
        errs.append("gnss_sat_without_cycle:" + where)
        return
    if cyc["wall"] != wall or cyc["boot"] != boot:
        errs.append("gnss_sat_clock_mismatch:" + where)
    if not legal_svid(con, svid):
        errs.append("gnss_svid_range:%s" % where)
    if has is not True or carrier is None or not carrier_ok(con, carrier):
        errs.append("gnss_carrier_wrong:%s" % where)
    for other in cyc["sats"]:
        if other["con"] == con and other["svid"] == svid:
            errs.append("gnss_dup_svid:%s" % where)
    cyc["sats"].append(dict(con=con, svid=svid, used=bool(used),
                            cn0=cn0, elev=elev, azim=azim,
                            carrier=carrier))


def _parse_guest_raw(ev, name, t, tail, rd, errs):
    where = ev.where()
    role = t.get("role")
    tpid = as_int(t, "pid", errs, where, lo=1)
    if role != rd.role:
        errs.append("guest_role_mismatch:%s" % where)
    if tpid != rd.pid and rd.pid is not None:
        errs.append("guest_pid_mismatch:%s" % where)
    if t.get("pkg") != ROLE_PKG[rd.role]:
        errs.append("guest_pkg_mismatch:%s" % where)
    if name == "LOC_SAMPLE":
        s = _parse_sample(t, ev.tod, rd.pid, errs, where, ev.line_no)
        if s is not None:
            rd.samples.append(s)
    elif name == "LOC_NMEA_RAW":
        before = len(errs)
        seq = as_int(t, "seq", errs, where, lo=1)
        cb = as_int(t, "cbTimeMs", errs, where, lo=1)
        if tail is None or tail == "":
            errs.append("nmea_sentence_missing:" + where)
            return
        n = parse_nmea(tail, errs, where)
        if not _record_ok(errs, before) or n is None:
            errs.append("invalid_record:LOC_NMEA_RAW:%s" % where)
            return
        if len(rd.nmea) >= NMEA_MAX:
            errs.append("nmea_over_cap:" + where)
            return
        if seq is not None and rd.nmea and seq <= rd.nmea[-1][0]:
            errs.append("nmea_seq_order:" + where)
        rd.nmea.append((seq, cb, tail, n))
    elif name == "LOC_GNSS_CYCLE":
        before = len(errs)
        cbseq = as_int(t, "cbSeq", errs, where, lo=1)
        wall = as_int(t, "recvWallMs", errs, where, lo=1)
        boot = as_int(t, "recvBootNs", errs, where, lo=1)
        count = as_int(t, "count", errs, where, lo=0, hi=64)
        gps = as_int(t, "gps", errs, where, lo=0, hi=64)
        used = as_int(t, "used", errs, where, lo=0, hi=64)
        if not _record_ok(errs, before):
            errs.append("invalid_record:LOC_GNSS_CYCLE:%s" % where)
            return
        if cbseq in rd.gnss:
            errs.append("gnss_cycle_dup:%s" % where)
            return
        if len(rd.gnss) >= GNSS_MAX_CYCLES:
            errs.append("gnss_cycle_over_cap:" + where)
            return
        if rd.gnss_order:
            prev = rd.gnss[rd.gnss_order[-1]]
            if cbseq <= rd.gnss_order[-1] or wall <= prev["wall"] \
                    or boot <= prev["boot"]:
                errs.append("gnss_order:%s" % where)
        rd.gnss[cbseq] = dict(seq=cbseq, wall=wall, boot=boot,
                              count=count, gps=gps, used=used, sats=[])
        rd.gnss_order.append(cbseq)
        rd.radio_boot.append(boot)
    elif name == "LOC_GNSS_SAT":
        _parse_gnss_sat(t, rd, errs, where)
    elif name == "LOC_CELL_RAW":
        before = len(errs)
        rec = dict(
            mcc=as_int(t, "mcc", errs, where, lo=0, hi=999),
            mnc=as_int(t, "mnc", errs, where, lo=0, hi=999),
            tac=as_int(t, "tac", errs, where, lo=0, hi=65535),
            ci=as_int(t, "ci", errs, where, lo=0, hi=268435455),
            pci=as_int(t, "pci", errs, where, lo=0, hi=503),
            earfcn=as_int(t, "earfcn", errs, where, lo=0, hi=262143),
            rsrp=as_int(t, "rsrp", errs, where, lo=-140, hi=-44),
            ts=as_int(t, "timestampNs", errs, where, lo=1),
            boot=as_int(t, "bootNs", errs, where, lo=1),
        )
        if rd.cell is not None:
            errs.append("cell_duplicate:%s" % where)
            return
        if not _record_ok(errs, before) or not _all_present(rec.values()):
            errs.append("invalid_record:LOC_CELL_RAW:%s" % where)
            return
        rd.cell = rec
        rd.radio_boot.append(rec["boot"])
    elif name == "LOC_WIFI_CONN":
        before = len(errs)
        rec = dict(
            ssid=unquote_wifi_info(decode_hex_text(t.get("ssidHex"), errs, where)),
            bssid=t.get("bssid"),
            freq=as_int(t, "freq", errs, where, lo=0),
            rssi=as_int(t, "rssi", errs, where, lo=-127, hi=0),
            seq=as_int(t, "scanSeq", errs, where, lo=1),
            scan_ts=as_int(t, "scanTimestampUs", errs, where, lo=1),
            scan_age=as_int(t, "scanAgeUs", errs, where, lo=0),
            boot=as_int(t, "bootNs", errs, where, lo=1),
            pos=ev.line_no,
            tod=ev.tod,
        )
        if rd.wifi_conn is not None:
            errs.append("wifi_conn_duplicate:%s" % where)
            return
        if not _record_ok(errs, before) or not _all_present(rec.values()) \
                or not BSSID_RE.match(rec.get("bssid") or ""):
            errs.append("invalid_record:LOC_WIFI_CONN:%s" % where)
            return
        rd.wifi_conn = rec
        rd.radio_boot.append(rec["boot"])
    elif name == "LOC_WIFI_RAW":
        before = len(errs)
        rec = dict(
            seq=as_int(t, "seq", errs, where, lo=1),
            ssid=decode_hex_text(t.get("ssidHex"), errs, where),
            bssid=t.get("bssid"),
            freq=as_int(t, "freq", errs, where, lo=0),
            rssi=as_int(t, "rssi", errs, where, lo=-127, hi=0),
            ts=as_int(t, "timestampUs", errs, where, lo=1),
            boot=as_int(t, "bootNs", errs, where, lo=1),
            age=as_int(t, "ageUs", errs, where, lo=0),
            pos=ev.line_no,
            tod=ev.tod,
        )
        if len(rd.wifi_aps) >= 64:
            errs.append("wifi_over_cap:" + where)
            return
        if not _record_ok(errs, before) or not _all_present(rec.values()) \
                or not BSSID_RE.match(rec.get("bssid") or ""):
            errs.append("invalid_record:LOC_WIFI_RAW:%s" % where)
            return
        for other in rd.wifi_aps:
            if other["bssid"].upper() == rec["bssid"].upper():
                errs.append("wifi_ap_duplicate:%s:%s"
                            % (where, rec["bssid"]))
                return
        rd.wifi_aps.append(rec)
        rd.radio_boot.append(rec["boot"])
    elif name == "LOC_SNAPSHOT":
        rd.snapshot_count += 1
        if rd.snapshot_count > 1:
            errs.append("snapshot_duplicate:%s" % where)
            return
        before = len(errs)
        rec = dict(
            lat=as_float(t, "lat", errs, where, lo=-90.0, hi=90.0),
            lon=as_float(t, "lon", errs, where, lo=-180.0, hi=180.0),
            alt=as_float(t, "alt", errs, where),
            elapsed=as_int(t, "elapsedNanos", errs, where, lo=1),
            time=as_int(t, "locTimeMs", errs, where, lo=1),
            acc=as_float(t, "acc", errs, where, lo=0.0),
            seq=as_int(t, "seq", errs, where, lo=1),
            slot=as_int(t, "slot", errs, where, lo=0, hi=7),
            gen=as_int(t, "gen", errs, where, lo=1),
            source=t.get("source"),
        )
        if t.get("ok") != "true":
            errs.append("snapshot_failed:%s" % where)
            return
        if not _record_ok(errs, before) or not _all_present(rec.values()):
            errs.append("invalid_record:LOC_SNAPSHOT:%s" % where)
            return
        if rec["source"] != "snapshot" or rec["seq"] != 1:
            errs.append("snapshot_seq_source:" + where)
            return
        if rec["acc"] <= 0:
            errs.append("snapshot_acc:" + where)
            return
        rd.snapshot = rec
    elif name == "LOC_MAIN_REF":
        rd.main_ref_count += 1
        if rd.main_ref_count > 1:
            errs.append("main_ref_duplicate:%s" % where)
            return
        before = len(errs)
        rec = dict(
            lat=as_float(t, "lat", errs, where, lo=-90.0, hi=90.0),
            lon=as_float(t, "lon", errs, where, lo=-180.0, hi=180.0),
            alt=as_float(t, "alt", errs, where),
            elapsed=as_int(t, "elapsedNanos", errs, where, lo=1),
            wall=as_int(t, "wallMs", errs, where, lo=1),
            seq=as_int(t, "seq", errs, where, lo=1),
            line=ev.line_no,
        )
        if not _record_ok(errs, before) or not _all_present(rec.values()):
            errs.append("invalid_record:LOC_MAIN_REF:%s" % where)
            return
        rd.main_ref = rec
    elif name in ("REMOTE_LOC_COHERENT", "DUAL_GUEST_LOC_ISOLATED"):
        rd.marker_count += 1
        if rd.marker_count > 1:
            errs.append("marker_duplicate:%s" % where)
            return
        before = len(errs)
        rec = dict(
            ok=t.get("ok"),
            dist=as_float(t, "distMeters", errs, where, lo=0.0),
            dt=as_int(t, "dtMs", errs, where, lo=0),
            own_lat=as_float(t, "ownLat", errs, where, lo=-90.0, hi=90.0),
            own_lon=as_float(t, "ownLon", errs, where, lo=-180.0, hi=180.0),
            own_elapsed=as_int(t, "ownElapsedNs", errs, where, lo=1),
            peer_lat=as_float(t, "peerLat", errs, where, lo=-90.0, hi=90.0),
            peer_lon=as_float(t, "peerLon", errs, where, lo=-180.0, hi=180.0),
            peer_elapsed=as_int(t, "peerElapsedNs", errs, where, lo=1),
        )
        if not _record_ok(errs, before) or not _all_present(rec.values()):
            errs.append("invalid_record:%s:%s" % (name, where))
            return
        rd.marker = rec
        rd.marker_kind = name


def _parse_log_guest(ev, name, t, rd, errs, state):
    where = ev.where()
    if t.get("run_id") != state["run_id"] or t.get("scene") != state["scene"]:
        errs.append("guest_log_run_scene:" + where)
    if t.get("role") != rd.role:
        errs.append("guest_log_role:" + where)
    tpid = as_int(t, "pid", errs, where, lo=1)
    if tpid != rd.pid:
        errs.append("guest_log_pid:" + where)
    if ev.pid != rd.pid:
        errs.append("guest_log_origin_pid:" + where)
    if t.get("pkg") != ROLE_PKG[rd.role]:
        errs.append("guest_log_pkg:" + where)
    if name == "LOC_COLLECT":
        if rd.collect is not None:
            errs.append("collect_duplicate:" + where)
        rd.collect = dict(t)
        for key in ("samples", "updates", "nmea", "gnssCycles"):
            as_int(t, key, errs, where, lo=0, hi=100000)
        if t.get("diag") != "true":
            errs.append("collect_diag_false:" + where)
    elif name == "LOC_NMEA":
        if rd.nmea_summary is not None:
            errs.append("nmea_summary_duplicate:" + where)
        rd.nmea_summary = dict(t)
        for key in ("types", "lines", "invalid"):
            as_int(t, key, errs, where, lo=0, hi=100000)
    elif name == "LOC_PROBE":
        m = re.search(r"(?:^| )(L0[1-8]) state=(CLEAR|HIT|UNKNOWN) "
                      r"eligible=([0-9]{1,6})(?: |$)", ev.msg, re.ASCII)
        if m is None:
            if re.search(r"(?:^| )DONE ok=(true|false)(?: |$)", ev.msg,
                         re.ASCII):
                if " ok=true" not in ev.msg:
                    errs.append("probe_done_not_ok:" + where)
                rd.probe_done += 1
            else:
                errs.append("probe_line_format:" + where)
            return
        rule, st, elig = m.group(1), m.group(2), int(m.group(3))
        if rule in rd.probes:
            errs.append("probe_rule_dup:%s" % where)
        rd.probes[rule] = (st, elig)


def parse_scene(scene, run_id, diag_events, log_events, crash_events,
                anchor=None):
    errs = []
    if scene not in SCENES:
        return ["unknown_scene:%s" % scene]
    if run_id is None or not RUN_ID_RE.match(run_id):
        return ["bad_run_id_arg"]
    if _run_anchor(run_id) is None:
        return ["run_id_no_date"]
    roles = SCENE_ROLES[scene]
    cleanup_pkgs = SCENE_CLEANUP[scene]
    state = {"run_id": run_id, "scene": scene}

    _check_namespace(diag_events, errs)
    _check_namespace(log_events, errs)
    _check_privacy(log_events, errs)

    log_date = _check_capture_date(log_events, errs, "log")
    _check_diag_date(log_date, diag_events, errs)
    tz_off = _check_capture_epoch(log_events, diag_events, run_id, anchor,
                                  errs)
    hs_pid = _hs_pid(log_events, errs)

    # ---- 场景窗口（只从完整 logcat 读取）
    starts, ends = [], []
    for idx, ev in enumerate(log_events):
        if ev.tag != "Container":
            continue
        name = event_name(ev.msg)
        if name not in ("LOC_SCENE_START", "LOC_SCENE_END"):
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            errs.append("window_%s:%s" % (terr, ev.where()))
            continue
        if t.get("run_id") != run_id or t.get("scene") != scene:
            errs.append("window_foreign:%s" % ev.where())
            continue
        (starts if name.endswith("START") else ends).append((idx, ev, t))
    if len(starts) != 1:
        return errs + ["scene_start_count=%d" % len(starts)]
    if len(ends) != 1:
        return errs + ["scene_end_count=%d" % len(ends)]
    si, start_ev, start_t = starts[0]
    ei, end_ev, end_t = ends[0]
    if si >= ei:
        return errs + ["scene_window_order"]
    if start_ev.pid != end_ev.pid:
        errs.append("scene_window_host_pid")
    host_pid = start_ev.pid
    if as_int(start_t, "pid", errs, "scene_start", lo=1) != host_pid:
        errs.append("scene_start_pid_mismatch")
    if end_t.get("ok") != "true":
        errs.append("scene_end_not_ok")
    window = log_events[si:ei + 1]
    after_end = log_events[ei + 1:]
    # START 之前同样不得出现任何宿主协议行（受保护通道只允许 diag）。
    for ev in log_events[:si]:
        if ev.tag == "Container" and event_name(ev.msg) in HOST_PROTO:
            errs.append("host_channel_leak_before_start:%s" % ev.where())
            break

    # ---- 聚合的 logcat 收尾必须成功
    summary_done = []
    for ev in window:
        if ev.tag == "Container" \
                and event_name(ev.msg) == "LOC_SUMMARY_DONE":
            t, _, terr = tokens(ev.msg)
            if terr:
                errs.append("summary_done_" + terr)
                continue
            if t.get("run_id") != run_id or t.get("scene") != scene:
                errs.append("summary_done_foreign:%s" % ev.where())
                continue
            summary_done.append((ev, t))
    if len(summary_done) != 1:
        errs.append("summary_done_count=%d" % len(summary_done))
        summary_done_ev = None
    else:
        summary_done_ev = summary_done[0][0]
        if summary_done[0][1].get("ok") != "true" \
                or summary_done[0][1].get("cleanupOk") != "true":
            errs.append("summary_done_not_ok")

    # GATE-5：SUMMARY_DONE 必须严格晚于全部 guest 结果与全部清理完成回执。
    if summary_done_ev is not None:
        done_line = summary_done_ev.line_no
        for ev in window:
            if ev.tag == "GuestApp":
                nm = event_name(ev.msg)
                is_result = (nm == "LOC_PROBE"
                             and (re.search(r"(?:^| )DONE ", ev.msg)
                                  or re.search(r"(?:^| )L0[1-8] state=",
                                               ev.msg))) \
                    or nm in ("LOC_COLLECT", "LOC_NMEA",
                              "REMOTE_LOC_COHERENT",
                              "DUAL_GUEST_LOC_ISOLATED")
                if is_result and ev.line_no >= done_line:
                    errs.append("summary_done_before_guest_result:%s"
                                % ev.where())
            elif ev.tag == "Container" \
                    and event_name(ev.msg) == "LOC_SUMMARY_CLEANUP":
                if ev.line_no >= done_line:
                    errs.append("summary_done_before_cleanup:%s" % ev.where())
        for ev in diag_events:
            nm = event_name(ev.msg)
            # 跨进程 threadtime 只有毫秒精度：同一毫秒不算“晚于”；严格先后
            # 由同一 logcat 文件内的 LOC_SUMMARY_CLEANUP 行号保证。
            if nm == "LOC_HOST_CLEANUP" and ev.tod > summary_done_ev.tod:
                errs.append("summary_done_before_host_cleanup:%s"
                            % ev.where())
            elif nm == "LOC_HOST_DONE" and ev.tod > summary_done_ev.tod:
                errs.append("summary_done_before_host_done:%s" % ev.where())
    summary_starts = [(idx, ev) for idx, ev in enumerate(window)
                      if ev.tag == "Container"
                      and event_name(ev.msg) == "LOC_SUMMARY_START"]
    if len(summary_starts) != 1:
        errs.append("summary_start_count=%d" % len(summary_starts))
    else:
        sidx, sev = summary_starts[0]
        if sev.pid != host_pid:
            errs.append("summary_start_pid")
        didx = next((idx for idx, ev in enumerate(window)
                     if ev.tag == "Container"
                     and event_name(ev.msg) == "LOC_SUMMARY_DONE"), None)
        if didx is not None and didx < sidx:
            errs.append("summary_done_early")
    for ev in window:
        if ev.tag == "Container" and event_name(ev.msg) == "LOC_SUMMARY_DONE" \
                and ev.pid != host_pid:
            errs.append("summary_done_pid:%d/%d" % (ev.pid, host_pid))

    # ---- 通道约束：宿主协议只允许受保护 diag；客体原始数据不得进 logcat
    for ev in diag_events:
        name = event_name(ev.msg)
        if name in LOG_GUEST:
            errs.append("wrong_channel:%s:%s" % (name, ev.where()))
        elif name not in (HOST_PROTO | GUEST_RAW):
            if name == "LOC_HOST_FAIL":
                errs.append("host_fail_line:%s" % ev.where())
            elif name in OPERATIONAL:
                errs.append("diag_nonprotocol:%s:%s" % (name, ev.where()))
    for ev in window:
        name = event_name(ev.msg)
        if name in HOST_PROTO:
            errs.append("host_channel_leak:%s:%s" % (name, ev.where()))
        elif name in ("REMOTE_LOC_COHERENT", "DUAL_GUEST_LOC_ISOLATED"):
            # 共享 logd 只允许 marker + 关联 ID，绝不允许携带原始数据。
            t, _, terr = tokens(ev.msg)
            if terr:
                errs.append("guest_marker_log_%s:%s" % (terr, ev.where()))
            else:
                for key in ("lat", "lon", "ownLat", "peerLat", "ownLon",
                            "peerLon", "distMeters", "bssid", "ssid",
                            "sentence", "mcc", "mnc", "tac", "ci", "earfcn"):
                    if key in t:
                        errs.append("guest_marker_log_raw:%s:%s"
                                    % (key, ev.where()))
                if t.get("diag") != "true":
                    errs.append("guest_marker_log_diag:%s" % ev.where())
        elif name in GUEST_RAW:
            errs.append("wrong_channel:%s:%s" % (name, ev.where()))
        elif name == "LOC_PROBE_FAIL":
            errs.append("guest_probe_fail:%s" % ev.where())
    for ev in after_end:
        name = event_name(ev.msg)
        if name in LOG_GUEST or name in GUEST_RAW or name in HOST_PROTO:
            errs.append("protocol_after_scene_end:%s" % ev.where())

    # ---- 宿主事件：精确序列
    host = []
    for pos, ev in enumerate(diag_events):
        name = event_name(ev.msg)
        if name in HOST_PROTO:
            t, _, terr = _tokens_or_err(ev, errs, name)
            if terr:
                continue
            _run_scene(t, run_id, scene, errs, ev.where())
            # 受保护 diag 通道的唯一写者就是 :hs；外来 PID 由 _check_diag_pid 统一拒绝，
            # 这里只校验回执自身的一致性（逐条 clear 不得缺失/矛盾）。
            host.append((name, ev, t, pos))
    want = (["LOC_HOST_START"] + ["LOC_HOST"] * len(roles)
            + ["LOC_HOST_SNAPSHOT", "LOC_HOST_RESULT"]
            + ["LOC_HOST_CLEANUP"] * len(cleanup_pkgs) + ["LOC_HOST_DONE"])
    got = [x[0] for x in host]
    if got != want:
        errs.append("host_order:got=%s" % ",".join(got))
    host_start = next((x for x in host if x[0] == "LOC_HOST_START"), None)
    host_snapshot = next((x for x in host if x[0] == "LOC_HOST_SNAPSHOT"), None)
    host_result = next((x for x in host if x[0] == "LOC_HOST_RESULT"), None)
    host_done = next((x for x in host if x[0] == "LOC_HOST_DONE"), None)
    if None in (host_start, host_snapshot, host_result, host_done):
        errs.append("host_required_event_missing")
    if host_start is not None:
        if host_start[2].get("dual") != ("true" if scene == "coherent" else "false"):
            errs.append("host_start_dual")
        if host_start[2].get("fault") != SCENE_FAULT[scene]:
            errs.append("host_start_fault")
    host_roles = {}
    for name, ev, t, pos in host:
        if name != "LOC_HOST":
            continue
        role = t.get("role")
        if role not in ROLE_PKG:
            errs.append("host_role_bad:%s" % role)
            continue
        if role in host_roles:
            errs.append("host_role_dup:%s" % role)
        pid = as_int(t, "pid", errs, "host_role", lo=1)
        slot = as_int(t, "slot", errs, "host_role", lo=0, hi=7)
        gen = as_int(t, "generation", errs, "host_role", lo=1)
        if t.get("pkg") != ROLE_PKG[role]:
            errs.append("host_role_pkg:%s" % role)
        if t.get("process") != ROLE_PROCESS[role]:
            errs.append("host_role_process:%s" % role)
        host_roles[role] = dict(pid=pid, slot=slot, gen=gen, pos=pos,
                                tod=ev.tod)
    if sorted(host_roles) != sorted(roles):
        errs.append("host_roles=%s" % sorted(host_roles))
    slots = [v["slot"] for v in host_roles.values() if v["slot"] is not None]
    pids = [v["pid"] for v in host_roles.values() if v["pid"] is not None]
    if len(slots) != len(set(slots)):
        errs.append("host_slot_not_unique")
    if len(pids) != len(set(pids)):
        errs.append("host_pid_not_unique")
    if host_pid in pids or (hs_pid is not None and hs_pid in pids):
        errs.append("host_pid_collision")

    # 快照
    if host_snapshot is not None:
        t = host_snapshot[2]
        if t.get("role") != "main":
            errs.append("host_snapshot_role")
        before = len(errs)
        hs = dict(
            pid=as_int(t, "pid", errs, "host_snapshot", lo=1),
            slot=as_int(t, "slot", errs, "host_snapshot", lo=0, hi=7),
            gen=as_int(t, "generation", errs, "host_snapshot", lo=1),
            elapsed=as_int(t, "elapsedNanos", errs, "host_snapshot", lo=1),
            lat=as_float(t, "lat", errs, "host_snapshot", lo=-90.0, hi=90.0),
            lon=as_float(t, "lon", errs, "host_snapshot", lo=-180.0, hi=180.0),
            alt=as_float(t, "alt", errs, "host_snapshot"),
            time=as_int(t, "locTimeMs", errs, "host_snapshot", lo=1),
            acc=as_float(t, "acc", errs, "host_snapshot", lo=0.0),
            seq=as_int(t, "seq", errs, "host_snapshot", lo=1),
            source=t.get("source"),
        )
        if not _record_ok(errs, before) or not _all_present(hs.values()):
            errs.append("invalid_record:LOC_HOST_SNAPSHOT")
            hs = None
        elif hs["seq"] != 1 or hs["source"] != "snapshot":
            errs.append("host_snapshot_seq_source")
        elif hs["acc"] <= 0:
            errs.append("host_snapshot_acc")
        main_role = host_roles.get("main")
        if hs is not None and main_role is not None \
                and None not in (hs["pid"], hs["slot"], hs["gen"]):
            if hs["pid"] != main_role["pid"] or hs["slot"] != main_role["slot"] \
                    or hs["gen"] != main_role["gen"]:
                errs.append("host_snapshot_slot_binding")
    else:
        hs = None

    # 结果
    if host_result is not None:
        res = _parse_host_result(host_result[1].msg, errs,
                                 host_result[1].where())
        want_roles = set(roles)
        for role in set(res) - want_roles:
            if res[role] is not None:
                errs.append("host_result_extra_role:%s" % role)
        for role in want_roles:
            item = res.get(role)
            if item is None:
                errs.append("host_result_null:%s" % role)
            elif not item["ok"]:
                errs.append("host_result_not_ok:%s" % role)
    else:
        res = {}

    # 清理回执（每个活跃槽位/包都必须有精确 clear 确认）
    cleanups = []
    for name, ev, t, pos in host:
        if name != "LOC_HOST_CLEANUP":
            continue
        cleanups.append((t.get("pkg"), t.get("ok"), t.get("existed"),
                         as_int(t, "targets", errs, "host_cleanup", lo=0),
                         as_int(t, "expected", errs, "host_cleanup", lo=0),
                         ev, pos))
    if sorted([c[0] for c in cleanups if c[0] is not None]) \
            != sorted(cleanup_pkgs):
        errs.append("cleanup_pkgs=%s" % [c[0] for c in cleanups])
    for pkg, ok, existed, _targets, _expected, ev, _pos in cleanups:
        if ok != "true" or existed != "true":
            errs.append("cleanup_receipt:%s:%s/%s"
                        % (pkg, ok, existed))
    summary_cleanup = {}
    for ev in window:
        if ev.tag != "Container" \
                or event_name(ev.msg) != "LOC_SUMMARY_CLEANUP":
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            errs.append("summary_cleanup_" + terr)
            continue
        pkg = t.get("pkg")
        if pkg is None:
            # 缺失 pkg 的回执先记错误并剔除出排序/评估，绝不让 None 参与
            # sorted() 而抛 TypeError（未捕获异常会直接判整轮失败）。
            errs.append("summary_cleanup_pkg:%s" % ev.where())
            continue
        if pkg in summary_cleanup:
            errs.append("summary_cleanup_dup:%s" % pkg)
        if ev.pid != host_pid:
            errs.append("summary_cleanup_pid:%s" % ev.where())
        # GATE-6：summary 的清理计数也必须核对（不只看 ok）。
        summary_cleanup[pkg] = dict(
            ok=t.get("ok"),
            targets=as_int(t, "targets", errs, "summary_cleanup", lo=0),
            expected=as_int(t, "expected", errs, "summary_cleanup", lo=0),
        )
        if t.get("run_id") != run_id or t.get("scene") != scene:
            errs.append("summary_cleanup_foreign:%s" % ev.where())
    if sorted(summary_cleanup) != sorted(cleanup_pkgs):
        errs.append("summary_cleanup_pkgs=%s" % sorted(summary_cleanup))
    for pkg, rec in summary_cleanup.items():
        if rec["ok"] != "true":
            errs.append("summary_cleanup_ok:%s" % pkg)
        want = sum(1 for role in host_roles if ROLE_PKG[role] == pkg)
        if rec["targets"] is None or rec["expected"] is None \
                or rec["targets"] != rec["expected"] \
                or rec["expected"] != want:
            errs.append("summary_cleanup_targets:%s:%s/%s/%s"
                        % (pkg, rec["targets"], rec["expected"], want))
    for pkg, ok, existed, targets, expected, ev, pos in cleanups:
        rec = summary_cleanup.get(pkg)
        if rec is None:
            continue
        if rec["targets"] is not None and targets is not None \
                and rec["targets"] != targets:
            errs.append("summary_cleanup_host_split:%s:%s/%s"
                        % (pkg, rec["targets"], targets))
        if rec["expected"] is not None and expected is not None \
                and rec["expected"] != expected:
            errs.append("summary_cleanup_host_split:%s:%s/%s"
                        % (pkg, rec["expected"], expected))
    pushes = _parse_profile_pushes(log_events, errs)
    clears_by_pkg = _parse_profile_clears(log_events, hs_pid, errs)
    _check_slot_cleanup(cleanups, clears_by_pkg, log_events, si, ei,
                        host_roles, pushes, summary_done_ev, host_pid, errs)
    if host_done is not None:
        if host_done[2].get("ok") != "true":
            errs.append("host_done_ok")
        if host_done[2].get("cleanupOk") != "true":
            errs.append("host_done_cleanup")
        if host_done[2].get("diagOk") != "true":
            errs.append("host_done_diag")

    # ---- 客体原始事件
    roles_data = {}
    for role in roles:
        roles_data[role] = RoleData(role, None)
    guest_pids = {}
    snapshot_pos = None
    main_ref_pos = None
    for pos, ev in enumerate(diag_events):
        name = event_name(ev.msg)
        if name not in GUEST_RAW:
            continue
        t, tail, terr = _tokens_or_err(ev, errs, name,
                                       "sentence" if name == "LOC_NMEA_RAW" else None)
        if terr:
            continue
        _run_scene(t, run_id, scene, errs, ev.where())
        role = t.get("role")
        if role not in ROLE_PKG:
            errs.append("guest_role_bad:%s" % role)
            continue
        if role not in roles:
            errs.append("guest_unexpected_role:%s" % role)
            continue
        tpid = as_int(t, "pid", errs, "guest", lo=1)
        if tpid is None:
            continue
        if role in guest_pids and guest_pids[role] != tpid:
            errs.append("guest_pid_changed:%s" % role)
        guest_pids[role] = tpid
        rd = roles_data[role]
        rd.pid = tpid
        if tpid == host_pid or (hs_pid is not None and tpid == hs_pid):
            errs.append("guest_pid_collision:%s" % role)
        _parse_guest_raw(ev, name, t, tail, rd, errs)
        if name == "LOC_SNAPSHOT":
            snapshot_pos = pos
        elif name == "LOC_MAIN_REF":
            main_ref_pos = pos
    if sorted(guest_pids) != sorted(roles):
        errs.append("guest_roles=%s" % sorted(guest_pids))
        for role in roles:
            if role not in guest_pids:
                roles_data[role].pid = -1
    if len(set(guest_pids.values())) != len(guest_pids):
        errs.append("guest_pid_not_unique")
    if host_pid in guest_pids.values():
        errs.append("guest_pid_equals_host")
    _check_diag_pid(diag_events, hs_pid, host_pid, set(guest_pids.values()),
                    errs)
    for role in roles:
        if role in host_roles and role in guest_pids \
                and host_roles[role]["pid"] != guest_pids[role]:
            errs.append("role_pid_mismatch:%s" % role)

    # LOG_SNAPSHOT / LOC_MAIN_REF 精确 1 条 + 顺序
    main_rd = roles_data.get("main")
    if main_rd is not None:
        if main_rd.snapshot_count != 1:
            errs.append("snapshot_count=%d" % main_rd.snapshot_count)
        if main_rd.main_ref_count != 1:
            errs.append("main_ref_count=%d" % main_rd.main_ref_count)
        for role in roles:
            if role != "main":
                rd = roles_data[role]
                if rd.snapshot_count:
                    errs.append("snapshot_role:%s" % role)
                if rd.main_ref_count:
                    errs.append("main_ref_role:%s" % role)
    done_pos = host_done[3] if host_done is not None else None
    # GATE-5：受保护 cell/wifi/gnss（以及 sample/NMEA/coherence/isolation）
    # 必须**同时**满足：文件行序严格早于 LOC_HOST_DONE，且诊断时间戳
    # <= LOC_HOST_DONE 时间戳；同一毫秒由文件行序打破平局（行序已严格更早）。
    # 绝不接受“先收尾再补证据”，也不接受行序在前但时间戳在后的伪造。
    if done_pos is not None:
        done_ev = host_done[1]
        for pos, ev in enumerate(diag_events):
            if event_name(ev.msg) not in EVIDENCE_BEFORE_HOST_DONE:
                continue
            if pos >= done_pos:
                errs.append("evidence_after_host_done:%s" % ev.where())
                break
            if ev.tod > done_ev.tod:
                errs.append("evidence_time_after_host_done:%s" % ev.where())
                break
    snap_pos_host = host_snapshot[3] if host_snapshot is not None else None
    result_pos = host_result[3] if host_result is not None else None
    if snapshot_pos is not None and done_pos is not None \
            and snapshot_pos > done_pos:
        errs.append("snapshot_after_done:%d" % snapshot_pos)
    if main_ref_pos is not None and done_pos is not None \
            and main_ref_pos > done_pos:
        errs.append("main_ref_after_done:%d" % main_ref_pos)
    if main_ref_pos is not None and result_pos is not None \
            and main_ref_pos > result_pos:
        errs.append("main_ref_after_result:%d" % main_ref_pos)
    if snapshot_pos is not None and snap_pos_host is not None \
            and snapshot_pos > snap_pos_host:
        errs.append("snapshot_after_host:%d/%d" % (snapshot_pos, snap_pos_host))
    start_pos_host = host_start[3] if host_start is not None else None
    if snapshot_pos is not None and start_pos_host is not None \
            and snapshot_pos < start_pos_host:
        errs.append("snapshot_before_host_start:%d/%d"
                    % (snapshot_pos, start_pos_host))
    if main_ref_pos is not None and start_pos_host is not None \
            and main_ref_pos < start_pos_host:
        errs.append("main_ref_before_host_start:%d/%d"
                    % (main_ref_pos, start_pos_host))
    if main_ref_pos is not None and snapshot_pos is not None \
            and main_ref_pos < snapshot_pos:
        errs.append("main_ref_before_snapshot:%d/%d"
                    % (main_ref_pos, snapshot_pos))
    if main_rd is not None and main_rd.snapshot is not None \
            and main_rd.main_ref is not None:
        se = main_rd.snapshot.get("elapsed")
        re_ = main_rd.main_ref.get("elapsed")
        if se is not None and re_ is not None and re_ < se:
            errs.append("main_ref_before_snapshot_sample")

    # SUMMARY_DONE 不得明显早于全部样本（跨通道时间对照，20 s 容差）。
    max_wall = max([s.wall for rd in roles_data.values() for s in rd.samples
                    if s.wall is not None] or [0])
    if max_wall > 0:
        for ev in window:
            if ev.tag == "Container" \
                    and event_name(ev.msg) == "LOC_SUMMARY_DONE":
                e = _event_epoch_near(ev, max_wall)
                if e is not None and e + 20_000 < max_wall:
                    errs.append("summary_done_early")

    # ---- 客体规则报告（logcat GuestApp）
    for ev in window:
        if ev.tag != "GuestApp":
            continue
        name = event_name(ev.msg)
        if name not in LOG_GUEST:
            continue
        t, _, terr = _tokens_or_err(ev, errs, name)
        if terr:
            continue
        role = t.get("role")
        if role not in roles_data or roles_data[role].pid is None:
            errs.append("guest_log_unbound:%s" % role)
            continue
        _parse_log_guest(ev, name, t, roles_data[role], errs, state)

    # ---- 绑定 / 逐周期校验 / 重算
    _bind_snapshots(roles_data, hs, host_roles, errs)
    for role in roles:
        rd = roles_data[role]
        if rd.pid is None or rd.pid < 0:
            continue
        _prepare_role(scene, role, rd, log_date, hs, tz_off, errs)
        recomputed = _recompute_role(scene, role, rd, errs)
        _check_reports(scene, role, rd, recomputed, errs)
        _check_host_result(role, recomputed, res, errs)
        _check_scene_expected(scene, role, recomputed, errs)
        _check_scene_streams(scene, role, rd, errs)
    return errs


def _prepare_role(scene, role, rd, log_date, hs, tz_off, errs):
    _check_samples(rd, scene, errs, log_date, tz_off)
    _check_radio_identity(scene, role, rd, errs)
    cycles = _build_nmea_cycles(rd, errs)
    rd.cycles = cycles
    _check_nmea_cycles(rd, scene, errs)
    _check_gnss_cycles(rd, scene, errs)


# ---------------------------------------------------------------- 槽位清理证明

def _parse_profile_pushes(log_events, errs):
    """解析槽位 LOC_PROFILE_PUSH：所有字段强类型，重复键由 tokens() 拒绝。"""
    out = []
    for idx, ev in enumerate(log_events):
        if ev.tag != "Container" \
                or event_name(ev.msg) != "LOC_PROFILE_PUSH":
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            errs.append("profile_push_" + terr)
            continue
        before = len(errs)
        rec = dict(
            idx=idx, line=ev.line_no, tod=ev.tod, pid=ev.pid,
            process=t.get("process"), pkg=t.get("pkg"),
            gen=as_int(t, "gen", errs, "profile_push", lo=0),
            registry=as_int(t, "registryVersion", errs, "profile_push", lo=0),
            applied=as_int(t, "appliedVersion", errs, "profile_push", lo=0),
            found=as_bool(t, "found", errs, "profile_push"),
            enabled=as_bool(t, "enabled", errs, "profile_push"),
            changed=as_bool(t, "changed", errs, "profile_push"),
            applied_ok=as_bool(t, "applied", errs, "profile_push"),
            teardown=as_bool(t, "teardownOk", errs, "profile_push"),
        )
        if not _record_ok(errs, before) or not _all_present(rec.values()):
            errs.append("invalid_record:LOC_PROFILE_PUSH:%s" % ev.where())
            continue
        aa = t.get("appliedActive")
        if aa is None:
            # GATE-6：appliedActive 必须显式出现；省略绝不等于 false。
            errs.append("profile_push_applied_active_missing:%s" % ev.where())
            continue
        if aa == "true":
            rec["applied_active"] = True
        elif aa == "false":
            rec["applied_active"] = False
        else:
            errs.append("invalid_record:LOC_PROFILE_PUSH:appliedActive:%s"
                        % ev.where())
            continue
        out.append(rec)
    return out


def _parse_profile_clears(log_events, hs_pid, errs):
    """权威 LOC_PROFILE_CLEAR：清理版本/gen/found 的唯一来源。"""
    out = {}
    for idx, ev in enumerate(log_events):
        if ev.tag != "Container" \
                or event_name(ev.msg) != "LOC_PROFILE_CLEAR":
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            errs.append("profile_clear_" + terr)
            continue
        before = len(errs)
        rec = dict(
            idx=idx, line=ev.line_no, tod=ev.tod, pid=ev.pid,
            pkg=t.get("pkg"),
            gen=as_int(t, "gen", errs, "profile_clear", lo=1),
            registry=as_int(t, "registryVersion", errs, "profile_clear",
                            lo=1),
            found=as_bool(t, "found", errs, "profile_clear"),
            profile_hash=t.get("profileHash"),
            fault_mask=as_int(t, "faultMask", errs, "profile_clear", lo=0),
        )
        if not _record_ok(errs, before) or not _all_present(
                (rec["pkg"], rec["gen"], rec["registry"], rec["found"],
                 rec["profile_hash"], rec["fault_mask"])):
            errs.append("invalid_record:LOC_PROFILE_CLEAR:%s" % ev.where())
            continue
        if t.get("enabled") != "false":
            errs.append("profile_clear_enabled:%s" % ev.where())
        if not re.fullmatch(r"(?:[0-9A-Fa-f]{6,64}|none)",
                            rec["profile_hash"] or "", re.ASCII):
            errs.append("profile_clear_hash:%s" % ev.where())
        # RegistryProvider 常驻受保护 :hs 进程；权威 clear 必须来自该进程。
        if hs_pid is not None and ev.pid != hs_pid:
            errs.append("profile_clear_pid:%s" % ev.where())
        out.setdefault(rec["pkg"], []).append(rec)
    return out


def _check_slot_cleanup(cleanups, clears_by_pkg, log_events, window_si,
                        window_ei, host_roles, pushes, summary_done_ev,
                        host_pid, errs):
    """GATE-6：清理回执 join 权威 LOC_PROFILE_CLEAR 版本/gen 与槽位身份。"""
    by_pkg = {}
    for role, info in host_roles.items():
        by_pkg.setdefault(ROLE_PKG[role], []).append(role)
    in_window = [p for p in pushes if window_si <= p["idx"] <= window_ei]
    for pkg, ok, existed, targets, expected, ev, pos in cleanups:
        roles = sorted(by_pkg.get(pkg, []))
        if ok != "true" or existed != "true":
            continue  # 已有 cleanup_receipt 错误
        if targets is None or expected is None:
            errs.append("cleanup_targets_missing:%s" % pkg)
            continue
        if expected != len(roles) or targets != expected:
            errs.append("cleanup_targets:%s:%s/%s/%s"
                        % (pkg, targets, expected, len(roles)))
        receipt_tod = ev.tod
        # 权威清理版本：本场景必须恰好一条 LOC_PROFILE_CLEAR(pkg)。
        auth = clears_by_pkg.get(pkg, [])
        if len(auth) != 1:
            errs.append("cleanup_clear_count:%s=%d" % (pkg, len(auth)))
            continue
        ac = auth[0]
        # GATE-6：权威 clear 必须位于本场景时间窗口内；场景开始之前的 clear
        # 不能作为本轮任何槽位的清理证明。
        if not (window_si <= ac["idx"] <= window_ei):
            errs.append("cleanup_clear_outside_window:%s" % pkg)
            continue
        # GATE-6：package 清理回执必须晚于权威 clear；回执先于 clear 意味着
        # “先宣布清理成功、后才真正清理”，必须拒绝。跨缓冲同一毫秒无法再
        # 分先后（生产实测 clear 与回执可能同 ms），只拒绝严格更晚的 clear。
        if ac["tod"] is None or ac["tod"] > receipt_tod:
            errs.append("cleanup_receipt_before_clear:%s" % pkg)
        if summary_done_ev is not None \
                and ac["line"] >= summary_done_ev.line_no:
            errs.append("cleanup_clear_after_receipt:%s" % pkg)
        if ac["found"] is not True:
            errs.append("cleanup_clear_found:%s" % pkg)
        auth_version = ac["registry"]
        auth_gen = ac["gen"]
        pkg_clears = [p for p in in_window
                      if p["pkg"] == pkg and not p["found"]
                      and not p["enabled"] and p["registry"] is not None]
        if pkg_clears and {p["registry"] for p in pkg_clears} \
                != {auth_version}:
            errs.append("cleanup_push_version_split:%s" % pkg)
        # GATE-6：场景窗口内的精确因果顺序必须是
        # 权威 LOC_PROFILE_CLEAR -> 每个匹配 slot 的 LOC_PROFILE_PUSH ->
        # package 清理回执。把 clear 移到 slot pushes 之后，或把 slot push
        # 移到回执之后，都必须拒绝。
        clear_after = any(p["idx"] <= ac["idx"] for p in pkg_clears)
        # 同一毫秒的 push/receipt 在生产中真实存在（跨 logcat/diag 缓冲无法
        # 再分先后），因此只拒绝严格晚于回执的 push。
        push_after_receipt = any(
            p["tod"] is not None and p["tod"] > receipt_tod
            for p in pkg_clears)
        if clear_after:
            errs.append("cleanup_clear_after_push:%s" % pkg)
        if push_after_receipt:
            errs.append("cleanup_push_after_receipt:%s" % pkg)
        clear_versions = set()
        for role in roles:
            info = host_roles.get(role) or {}
            pid = info.get("pid")
            gen = info.get("gen")
            proc = ROLE_PROCESS[role]
            if pid is None:
                errs.append("cleanup_slot_unbound:%s" % role)
                continue
            if gen is not None and auth_gen < gen:
                errs.append("cleanup_clear_gen:%s:%s/%s"
                            % (role, auth_gen, gen))
            active = [p for p in in_window
                      if p["pid"] == pid and p["process"] == proc
                      and p["pkg"] == pkg and p["found"] and p["enabled"]
                      and p["applied_ok"] and p["registry"] is not None
                      and p["registry"] > 0
                      and p["registry"] == p["applied"]
                      and p["applied_active"] is not False]
            clears = [p for p in in_window
                      if p["pid"] == pid and p["process"] == proc
                      and p["pkg"] == pkg and not p["found"]
                      and not p["enabled"] and p["applied_ok"]
                      and p["teardown"] and p["changed"]
                      and p["registry"] == auth_version
                      and p["applied"] == auth_version
                      and p["gen"] == auth_gen
                      and p["applied_active"] is False
                      and (gen is None or p["gen"] is None
                           or p["gen"] >= gen)]
            if not active:
                errs.append("cleanup_push_inactive:%s" % role)
            for p in in_window:
                # 只对 clear 推送拒绝 appliedActive=true；活跃推送天然为 true。
                if p["pkg"] == pkg and not p["found"] \
                        and p["applied_active"] is True:
                    errs.append("cleanup_applied_active:%s" % role)
                    break
            if len(clears) != 1:
                errs.append("cleanup_push_clear_count:%s=%d"
                            % (role, len(clears)))
                continue
            clear = clears[0]
            if active and max(a["registry"] for a in active) \
                    >= clear["registry"]:
                errs.append("cleanup_push_version:%s" % role)
            load_tod = info.get("tod")
            if load_tod is not None and clear["tod"] is not None \
                    and clear["tod"] < load_tod:
                errs.append("cleanup_push_before_load:%s" % role)
            if summary_done_ev is not None \
                    and clear["line"] >= summary_done_ev.line_no:
                errs.append("cleanup_push_after_done:%s" % role)
            clear_versions.add(clear["registry"])
        if len(clear_versions) > 1:
            errs.append("cleanup_push_version_split:%s" % pkg)
        elif clear_versions and clear_versions != {auth_version}:
            errs.append("cleanup_push_clear_version:%s" % pkg)


# ---------------------------------------------------------------- 绑定

def _last_by_provider(rd):
    out = {}
    for s in rd.samples:
        if s.source == "last":
            out[s.req] = s
    return out


def _gps_samples(rd):
    return [s for s in rd.samples if s.req == "gps"]


def _one_shot_gps(rd):
    return [s for s in _gps_samples(rd) if s.source != "listener"]


def _nmea_epoch(nmea):
    """由 NMEA 的 (UTC 日期, UTC 时刻) 组成完整 GPS epoch（毫秒）。"""
    if nmea is None or nmea.date is None or nmea.tod is None:
        return None
    d = nmea_date_to_date(nmea.date)
    if d is None:
        return None
    try:
        return _epoch_ms(datetime.datetime(d.year, d.month, d.day,
                                           tzinfo=_UTC_TZ)
                         + datetime.timedelta(milliseconds=nmea.tod))
    except (ValueError, OverflowError):
        return None


def _align_epoch(gps, epoch_ms, tol_ms):
    """按**完整 epoch**（不是 time-of-day）绑定最近 GPS fix。"""
    if epoch_ms is None or epoch_ms <= 0 or not gps:
        return None
    best = None
    best_d = None
    for s in gps:
        if s.time is None:
            continue
        d = abs(s.time - epoch_ms)
        if best_d is None or d < best_d:
            best_d, best = d, s
    return best if best_d is not None and best_d <= tol_ms else None


def _align_centisecond_fix(gps, epoch_ms):
    """GATE-8：按 GeoMath.java:278 的精确厘秒截断绑定唯一 GPS fix。

    NMEA 时间字段只有 hhmmss.ss（厘秒）精度，生产端用
    `int(millis / 10) * 10` 截断生成；匹配端必须复现这一非对称规则，绝不
    使用 ±10 ms 对称容差（否则 `fix - 10 ms` 会被错误接收）。同一厘秒内
    可能有多个合法候选（它们本就属于同一截断类），此时取实际时间最接近
    NMEA fix 的一条；仍不接受任何截断类之外的样本。
    """
    if epoch_ms is None or epoch_ms <= 0 or not gps:
        return None
    matches = [s for s in gps
               if s.time is not None and (s.time // 10) * 10 == epoch_ms]
    if not matches:
        return None
    if len(matches) == 1:
        return matches[0]
    return min(matches, key=lambda s: (abs(s.time - epoch_ms), s.time))


def _bind_snapshots(roles_data, hs, host_roles, errs):
    main = roles_data.get("main")
    if main is None:
        return
    if main.snapshot is None:
        errs.append("guest_snapshot_missing")
    for role, rd in roles_data.items():
        if role != "main" and rd.snapshot is not None:
            errs.append("guest_snapshot_role:%s" % role)
        if role == "main" and rd.marker is not None:
            errs.append("main_marker_unexpected")
        if role != "main" and rd.main_ref is not None:
            errs.append("main_ref_role:%s" % role)
    if hs is None or main.snapshot is None:
        return
    g = main.snapshot
    for key in ("lat", "lon", "alt", "acc"):
        if g.get(key) is None or hs.get(key) is None:
            continue
        if abs(g[key] - hs[key]) > SNAPSHOT_TOL_DEG:
            errs.append("snapshot_%s_mismatch" % key)
    for key in ("elapsed", "time"):
        if g.get(key) is not None and hs.get(key) is not None \
                and g[key] != hs[key]:
            errs.append("snapshot_%s_mismatch" % key)
    if hs.get("slot") is not None and g.get("slot") != hs["slot"]:
        errs.append("snapshot_slot_mismatch:%s/%s" % (g.get("slot"), hs["slot"]))
    if hs.get("gen") is not None and g.get("gen") != hs["gen"]:
        errs.append("snapshot_gen_mismatch:%s/%s" % (g.get("gen"), hs["gen"]))
    mr = host_roles.get("main")
    if mr and hs.get("pid") is not None and hs["pid"] != main.pid:
        errs.append("snapshot_host_pid_mismatch")

    gps = _last_by_provider(main).get("gps")
    if main.main_ref is None:
        errs.append("main_ref_missing")
    elif gps is None:
        errs.append("main_ref_no_gps")
    else:
        r = main.main_ref
        for key, want, tol in (("lat", gps.lat, 1e-9),
                               ("lon", gps.lon, 1e-9),
                               ("alt", gps.alt, 1e-6)):
            if r.get(key) is None or want is None or abs(r[key] - want) > tol:
                errs.append("main_ref_%s_mismatch" % key)
        if r.get("elapsed") != gps.elapsed:
            errs.append("main_ref_elapsed_mismatch")
        if r.get("wall") != gps.time:
            errs.append("main_ref_wall_mismatch")
        if r.get("seq") != gps.seq:
            errs.append("main_ref_seq_mismatch")
        want_line = None
        if r.get("seq") is not None:
            matches = [x for x in main.samples
                       if x.seq == r["seq"] and x.req == "gps"]
            if len(matches) != 1:
                errs.append("main_ref_sample_unbound:%d" % len(matches))
            else:
                want_line = matches[0].line
                if want_line is None or r.get("line") is None \
                        or want_line >= r["line"]:
                    errs.append("main_ref_before_sample:%s/%s"
                                % (want_line, r.get("line")))

    for role in ("remote", "guest2"):
        rd = roles_data.get(role)
        if rd is None:
            continue
        if rd.marker is None:
            errs.append("marker_missing:%s" % role)
            continue
        want_kind = "DUAL_GUEST_LOC_ISOLATED" if role == "guest2" \
            else "REMOTE_LOC_COHERENT"
        if rd.marker_kind != want_kind:
            errs.append("marker_kind:%s" % role)
        own = _last_by_provider(rd).get("gps")
        if own is None:
            errs.append("marker_no_gps:%s" % role)
            continue
        m = rd.marker
        if m.get("ok") != "true":
            errs.append("marker_not_ok:%s" % role)
        if abs(m["own_lat"] - own.lat) > 1e-9 \
                or abs(m["own_lon"] - own.lon) > 1e-9 \
                or m["own_elapsed"] != own.elapsed:
            errs.append("marker_own_sample_mismatch:%s" % role)
        if abs(m["peer_lat"] - hs["lat"]) > 1e-9 \
                or abs(m["peer_lon"] - hs["lon"]) > 1e-9 \
                or m["peer_elapsed"] != hs["elapsed"]:
            errs.append("marker_peer_snapshot_mismatch:%s" % role)
        expect = distance_m(m["own_lat"], m["own_lon"],
                            m["peer_lat"], m["peer_lon"])
        if expect is None or abs(m["dist"] - expect) > CROSS_DIST_TOL_M:
            errs.append("marker_dist_mismatch:%s" % role)
        expect_dt = abs(m["own_elapsed"] - m["peer_elapsed"]) // 1_000_000
        if m["dt"] != expect_dt:
            errs.append("marker_dt_mismatch:%s" % role)
        if role == "guest2":
            if not m["dist"] > 100_000.0:
                errs.append("dual_not_isolated")
        else:
            if not (m["dist"] < 30.0 and m["dt"] < 5000):
                errs.append("remote_not_coherent")


# ---------------------------------------------------------------- 采样 / 时钟

def _listener_sample_count(scene):
    # The four-cycle GNSS fault scene still requires an independent GPS timestamp
    # for each complete NMEA cycle. Keep exact cardinality in every scene.
    return 4 if scene == "neg_gnss_cell_mismatch" else 3


def _check_samples(rd, scene, errs, log_date, tz_off):
    seqs = [s.seq for s in rd.samples]
    if seqs != list(range(1, len(seqs) + 1)):
        errs.append("sample_seq:%s" % seqs)
    counts = {}
    for s in rd.samples:
        counts[(s.source, s.req)] = counts.get((s.source, s.req), 0) + 1
    expected = {("last", "gps"): 1, ("last", "fused"): 1,
                ("last", "network"): 1, ("last", "passive"): 1,
                ("current", "gps"): 1, ("current", "fused"): 1,
                ("listener", "gps"): _listener_sample_count(scene)}
    if counts != expected:
        errs.append("sample_cardinality:%s" % counts)
    walls = [s.wall for s in rd.samples]
    if not walls:
        errs.append("sample_missing:%s" % rd.role)
        return
    rd.boot_lo = min(s.boot for s in rd.samples)
    rd.boot_hi = max(s.boot for s in rd.samples)
    if max(walls) - min(walls) > 60_000:
        errs.append("sample_window_too_long")
    for s in rd.samples:
        if not (min(walls) - CAPTURE_SKEW_MS
                <= s.time <= max(walls) + CAPTURE_SKEW_MS):
            errs.append("sample_time_outside_window")
            break
    lasts = [s for s in rd.samples if s.source == "last"]
    if len(lasts) == 4 and all(s.lat == lasts[0].lat and s.lon == lasts[0].lon
                               and s.acc == lasts[0].acc for s in lasts):
        errs.append("sample_last_bit_identical")

    # ---- 采集历元锚定：头部日历时间 <-> 原始 wallMs / locTimeMs
    if log_date is None:
        return
    if tz_off is None:
        # 根因已由 _check_capture_epoch 登记，绝不重复制造噪声错误。
        return
    rd.tz = tz_off
    # GATE-7：每条样本的 (头部时刻, wallMs) 必须与 runner 独立记录的偏移
    # 精确一致；整体平移 wallMs 会立刻破坏该等式。
    for s in rd.samples:
        off = tz_offset_for(s.tod, s.wall)
        if off is None or off != tz_off:
            errs.append("clock_anchor:%d" % s.seq)
            return
    for s in rd.samples:
        d = local_date(s.wall, tz_off)
        if d is None or (d.month, d.day) != log_date:
            if d is not None and is_midnight_edge(s.wall, tz_off) \
                    and _date_delta(d, log_date) <= 1:
                pass
            else:
                errs.append("capture_date:%d" % s.seq)
                break
        d2 = local_date(s.time, tz_off)
        if d2 is None or (d2.month, d2.day) != log_date:
            errs.append("capture_time_date:%d" % s.seq)
            break


# ---------------------------------------------------------------- NMEA

def _build_nmea_cycles(rd, errs):
    cycles = []
    cur = None
    for seq, cb, raw, n in rd.nmea:
        if n is None:
            continue
        if n.type == "GPGGA":
            cur = dict(gga=n, rmc=None, gsa=None, vtg=None, gsv=[],
                       cb=cb, seq=seq, order=["GPGGA"])
            cycles.append(cur)
            continue
        if cur is None:
            errs.append("nmea_without_gga:%d" % seq)
            continue
        if cb != cur["cb"]:
            errs.append("nmea_cb_mixed:%d" % seq)
            continue
        if n.type == "GPRMC":
            if cur["rmc"] is not None:
                errs.append("nmea_rmc_duplicate:%d" % seq)
            cur["rmc"] = n
        elif n.type == "GPGSA":
            if cur["gsa"] is not None:
                errs.append("nmea_gsa_duplicate:%d" % seq)
            cur["gsa"] = n
        elif n.type == "GPVTG":
            if cur["vtg"] is not None:
                errs.append("nmea_vtg_duplicate:%d" % seq)
            cur["vtg"] = n
        elif n.type == "GPGSV":
            cur["gsv"].append(n)
        cur["order"].append(n.type)
    for i, cyc in enumerate(cycles):
        for key, code in (("rmc", "nmea_rmc_missing"), ("gsa", "nmea_gsa_missing"),
                          ("vtg", "nmea_vtg_missing")):
            if cyc[key] is None:
                errs.append("%s:%d" % (code, i + 1))
        if not cyc["gsv"]:
            errs.append("nmea_gsv_missing:%d" % (i + 1))
        want = ["GPGGA", "GPRMC", "GPGSA"] + ["GPGSV"] * len(cyc["gsv"]) \
            + ["GPVTG"]
        if cyc["order"] != want:
            errs.append("nmea_order:%d:%s" % (i + 1, ",".join(cyc["order"])))
    if not (2 <= len(cycles) <= 8):
        errs.append("nmea_cycle_count:%d" % len(cycles))
    return cycles


def _gsv_cycle(cyc, errs, where):
    total = None
    declared = None
    frames = set()
    prns = set()
    sats = []
    prev_prn = 0
    seq_no = 0
    for n in cyc["gsv"]:
        if n is None:
            continue
        seq_no += 1
        if total is None:
            total = n.gsv_total
            declared = n.sats
        if n.gsv_total != total or n.sats != declared:
            errs.append("nmea_gsv_total_mismatch:%s" % where)
        # PROBE-4：页号必须按出现顺序从 1 连续递增，绝不接受乱序/互换。
        if n.gsv_frame != seq_no:
            errs.append("nmea_gsv_page_order:%s:%d/%d"
                        % (where, n.gsv_frame, seq_no))
        if n.gsv_frame in frames:
            errs.append("nmea_gsv_duplicate_page:%s" % where)
        frames.add(n.gsv_frame)
        if n.gsv_tuples > 4 or len(n.gsv_sats) > 4:
            errs.append("nmea_gsv_page_size:%s" % where)
        # PROBE-4：页体归属——第 N 页必须精确携带该页声明的卫星数
        # (min(4, declared-4(N-1)))，把页体整体互换会立即破坏该等式。
        if declared is not None:
            want = max(0, min(4, declared - (n.gsv_frame - 1) * 4))
            if len(n.gsv_sats) != want:
                errs.append("nmea_gsv_page_owner:%s:%d/%d"
                            % (where, len(n.gsv_sats), want))
        elif n.gsv_frame < n.gsv_total and len(n.gsv_sats) != 4:
            errs.append("nmea_gsv_page_size:%s" % where)
        for prn, elev, azim, cn0 in n.gsv_sats:
            if prn in prns:
                errs.append("nmea_gsv_duplicate_prn:%s" % where)
            # PROBE-4：页体内容必须按 PRN 严格递增排列（跨页连续），页体互换
            # 或页内重排都会破坏顺序，不能只靠集合相等放行。
            if prn <= prev_prn:
                errs.append("nmea_gsv_page_body:%s:%d" % (where, prn))
            prev_prn = prn
            prns.add(prn)
            sats.append((prn, elev, azim, cn0))
    if total is None or not (1 <= total <= 16):
        errs.append("nmea_gsv_total:%s" % where)
        return None
    complete = frames == set(range(1, total + 1))
    if not complete:
        errs.append("nmea_gsv_incomplete:%s" % where)
    if declared is None or declared != len(prns):
        errs.append("nmea_gsv_declared:%s" % where)
    if total != (declared + 3) // 4:
        errs.append("nmea_gsv_pages:%s" % where)
    return dict(total=total, declared=declared, complete=complete,
                prns=prns, sats=sats, frames=frames)


def _check_nmea_cycles(rd, scene, errs):
    seqs = [x[0] for x in rd.nmea]
    if seqs != list(range(1, len(seqs) + 1)):
        errs.append("nmea_seq:%s" % seqs)
    all_gps = _gps_samples(rd)
    pos_gps = _one_shot_gps(rd) if scene == "neg_jump" else all_gps
    pos_tol = 6000 if scene == "neg_jump" else 2000
    refs = dict(all=all_gps, pos=pos_gps, tol=pos_tol)
    rd.refs = refs
    walls = [s.wall for s in rd.samples]
    for cyc in rd.cycles:
        cyc["gsv_info"] = _gsv_cycle(cyc, errs, "seq%d" % cyc["seq"])
        rd.gsv[cyc["seq"]] = cyc["gsv_info"]
        if cyc["cb"] is None:
            continue
        if walls and not (min(walls) - CAPTURE_SKEW_MS <= cyc["cb"]
                          <= max(walls) + CAPTURE_SKEW_MS):
            errs.append("nmea_cb_window:%d" % cyc["seq"])
        if cyc["gga"] is not None and cyc["gga"].tod is not None \
                and circ_ms_diff(tod_of(cyc["cb"]), cyc["gga"].tod) > 2_000:
            errs.append("nmea_utc_mismatch:%d" % cyc["seq"])
        if cyc["rmc"] is not None and cyc["rmc"].tod is not None:
            # RMC UTC 必须与该周期 cbTimeMs 对齐（<= 1.5 s），拒绝整周期时分秒错位。
            if circ_ms_diff(tod_of(cyc["cb"]), cyc["rmc"].tod) > 1_500:
                errs.append("nmea_rmc_utc:%d" % cyc["seq"])
            # GATE-8：RMC 日期+时间**始终联合比对**。同月同日但年份不同 ->
            # nmea_rmc_year；日期不同只在“真实跨午夜且联合 epoch 命中”时放行，
            # 因此“午夜前一天日期”必然拒绝（绝不因贴近零点整体跳过）。
            rmc_date = nmea_date_to_date(cyc["rmc"].date) \
                if cyc["rmc"].date is not None else None
            want_date = utc_date_of(cyc["cb"])
            combined = _nmea_epoch(cyc["rmc"])
            if rmc_date is None or want_date is None or combined is None:
                errs.append("nmea_rmc_datetime:%d" % cyc["seq"])
            elif rmc_date.year != want_date.year \
                    and (rmc_date.month, rmc_date.day) \
                    == (want_date.month, want_date.day):
                errs.append("nmea_rmc_year:%d" % cyc["seq"])
            elif rmc_date != want_date:
                if abs(combined - cyc["cb"]) > 2_000:
                    errs.append("nmea_date_shift:%d" % cyc["seq"])
            elif abs(combined - cyc["cb"]) > 2_000:
                errs.append("nmea_rmc_datetime:%d" % cyc["seq"])
        _validate_cycle(rd, cyc, scene, errs)
    # 每个完整周期的 cbTimeMs 必须严格递增（拒绝两周期复用同一时间戳）。
    cbs = [c["cb"] for c in rd.cycles if c["cb"] is not None]
    if cbs != sorted(cbs) or len(cbs) != len(set(cbs)):
        errs.append("nmea_cb_duplicate:%s" % cbs)
    # 校验和故障场景：全部周期的全部语句都必须呈现**精确的 XOR 0xFF** 故障，
    # 而不是任意坏校验和（全帧 XOR 0x01 仍必须拒绝）。
    if scene == "neg_bad_nmea_checksum":
        total = sum(1 for (_, _, _, n) in rd.nmea if n is not None)
        bad = sum(1 for (_, _, _, n) in rd.nmea
                  if n is not None and not n.checksum_ok)
        exact = sum(1 for (_, _, _, n) in rd.nmea
                    if n is not None and not n.checksum_ok
                    and n.checksum_declared is not None
                    and n.checksum_calc is not None
                    and n.checksum_declared == (n.checksum_calc ^ 0xFF))
        if total == 0 or bad != total or exact != total:
            errs.append("nmea_checksum_scene:%d/%d/%d"
                        % (bad, exact, total))


def _validate_cycle(rd, cyc, scene, errs):
    """单一共享的逐周期 NMEA 语义校验（所有调用点复用同一参考点）。"""
    gga, rmc, vtg = cyc["gga"], cyc["rmc"], cyc["vtg"]
    if None in (gga, rmc, vtg):
        return
    where = "seq%d" % cyc["seq"]
    refs = rd.refs
    all_gps, pos_gps, pos_tol = refs["all"], refs["pos"], refs["tol"]
    # GATE-8：RMC 与 GGA 必须指向同一个完整 epoch 的 GPS fix。UTC 字段按
    # 输出精度（hhmmss.ss -> ms）直接比对，1.4 s 漂移也必然拒绝。
    if gga.tod is None or rmc.tod is None:
        errs.append("nmea_fix_time_missing:" + where)
        return
    if gga.tod != rmc.tod:
        errs.append("nmea_rmc_gga_time:%s:%s/%s"
                    % (where, gga.tod, rmc.tod))
        return
    gga_epoch = _nmea_epoch(rmc)
    if gga_epoch is None:
        errs.append("nmea_fix_time_missing:" + where)
        return
    # 完整 epoch 的位置参考（neg_jump 仍取 one-shot，避免注入跳变污染本底）。
    ref_pos = _align_epoch(pos_gps, gga_epoch, pos_tol)
    ref_rmc = _align_epoch(pos_gps, _nmea_epoch(rmc), pos_tol)
    # RMC/GGA 的完整 epoch 必须与本周期的 NMEA 回调时刻（cbTimeMs）复现
    # 生产端精确厘秒截断；不再使用 ±10 ms 对称容差。两者同时漂移 1.4 s 时
    # 该等式必然失败。
    if cyc.get("cb") is None \
            or (cyc["cb"] // 10) * 10 != gga_epoch:
        errs.append("nmea_fix_time_mismatch:" + where)
        return
    # 时间参考必须与**独立观测到的 GPS fix 时间**（LOC_SAMPLE.locTimeMs）
    # 按生产端的精确厘秒截断命中——不是 ±10 ms 对称容差。把 GPS fix 时间
    # 提前 10 ms（或整体移动 1.4 s）而 NMEA/cb 不变时必然拒绝。
    ref_time = _align_centisecond_fix(all_gps, gga_epoch)
    ref_time_rmc = _align_centisecond_fix(all_gps, _nmea_epoch(rmc))
    if ref_pos is None or ref_rmc is None:
        errs.append("nmea_position_unaligned:" + where)
        return
    if ref_time is None or ref_time_rmc is None:
        errs.append("nmea_utc_misaligned:" + where)
        return
    if ref_pos is not ref_rmc or ref_time is not ref_time_rmc:
        errs.append("nmea_fix_split:" + where)
    d = distance_m(ref_pos.lat, ref_pos.lon, gga.lat, gga.lon)
    if d is None or d > 25.0:
        errs.append("nmea_position_mismatch:" + where)
    d = distance_m(ref_rmc.lat, ref_rmc.lon, rmc.lat, rmc.lon)
    if d is None or d > 25.0:
        errs.append("nmea_rmc_position_mismatch:" + where)
    if gga.alt is None or gga.geoid is None or ref_time.alt is None:
        errs.append("nmea_alt_missing:" + where)
    else:
        if abs(ref_time.alt - (gga.alt + gga.geoid)) > GEOID_TOL_M:
            errs.append("nmea_geoid_eq:" + where)
        if not ref_time.has_msl or ref_time.msl is None \
                or abs(ref_time.msl - gga.alt) > GEOID_TOL_M:
            errs.append("nmea_msl_eq:" + where)
    # RMC 速度/航向一律对照 ref_time_rmc（不是 GGA 参考点）。
    if rmc.knots is None or ref_time_rmc.speed is None \
            or abs(ref_time_rmc.speed - rmc.knots / 1.9438444924406) > 1.5:
        errs.append("nmea_speed:" + where)
    if vtg.vtg_knots is None or ref_time_rmc.speed is None \
            or abs(ref_time_rmc.speed - vtg.vtg_knots / 1.9438444924406) > 1.5:
        errs.append("nmea_vtg_speed:" + where)
    if rmc.course is None or ref_time_rmc.bearing is None \
            or angle_diff(rmc.course, ref_time_rmc.bearing) > 5.0:
        errs.append("nmea_bearing:" + where)
    if vtg.vtg_course is None or ref_time_rmc.bearing is None \
            or angle_diff(vtg.vtg_course, ref_time_rmc.bearing) > 5.0:
        errs.append("nmea_vtg_bearing:" + where)
    if rmc.course is not None and vtg.vtg_course is not None \
            and angle_diff(rmc.course, vtg.vtg_course) > 0.05:
        errs.append("nmea_course_mismatch:" + where)
    if gga.quality != 1:
        errs.append("nmea_gga_quality:" + where)
    if not gga.units_ok or not vtg.vtg_units_ok:
        errs.append("nmea_unit:" + where)
    if gga.hdop is None or not (0.5 <= gga.hdop <= 10.0):
        errs.append("nmea_hdop:" + where)


def _gnss_clock_offset_ms(rd):
    """同场景 GPS 样本的 (wallMs - bootNs/1e6) 基准偏移（毫秒）。"""
    vals = [s.wall - s.boot / 1e6 for s in rd.samples
            if s.req == "gps" and s.wall is not None and s.boot]
    if not vals:
        return None
    vals.sort()
    return vals[len(vals) // 2]


def _check_gnss_cycles(rd, scene, errs):
    ref_off = _gnss_clock_offset_ms(rd)
    for cbseq in rd.gnss_order:
        cyc = rd.gnss[cbseq]
        sats = cyc["sats"]
        # GNSS boot 时钟与 GPS 样本必须是同一 (wall - boot) 偏移（<= 500 ms）：
        # 拒绝“boot 相对不变的 wall 偏移 6 秒”这类伪造。
        if ref_off is not None and cyc["wall"] is not None \
                and cyc["boot"] is not None:
            off = cyc["wall"] - cyc["boot"] / 1e6
            if abs(off - ref_off) > 500.0:
                errs.append("gnss_boot_offset:%d" % cbseq)
        if cyc["count"] is None or cyc["count"] != len(sats):
            errs.append("gnss_cycle_count:%d" % cbseq)
        if not sats:
            errs.append("gnss_cycle_empty:%d" % cbseq)
        if cyc["gps"] != sum(1 for s in sats if s["con"] == 1):
            errs.append("gnss_cycle_gps:%d" % cbseq)
        if cyc["used"] != sum(1 for s in sats if s["used"]):
            errs.append("gnss_cycle_used:%d" % cbseq)
        if rd.boot_lo is not None and cyc["boot"] is not None:
            if not (rd.boot_lo - RADIO_BOOT_SLACK_NS
                    <= cyc["boot"] <= rd.boot_hi + RADIO_BOOT_SLACK_NS):
                errs.append("gnss_boot_window:%d" % cbseq)
        for s in sats:
            if not legal_svid(s["con"], s["svid"]):
                errs.append("gnss_svid_range:%d" % cbseq)
            if not carrier_ok(s["con"], s["carrier"]):
                errs.append("gnss_carrier_grid:%d" % cbseq)
        if not (scene == "neg_gnss_cell_mismatch" and rd.role == "main"):
            # 标称场景必须三个星座同时存在且非空（拒绝删光 BeiDou/GLONASS）。
            for con in (1, 5, 3):
                if not any(s["con"] == con for s in sats):
                    errs.append("gnss_constellation_missing:%d:%d"
                                % (cbseq, con))
        if scene == "neg_gnss_cell_mismatch" and rd.role == "main":
            got = {(s["con"], s["svid"]) for s in sats}
            want = {(con, svid) for con, svids in EXPECTED_MISMATCH_SVID.items()
                    for svid in svids}
            if got != want:
                errs.append("gnss_svid_injection:%d" % cbseq)
            for con in (1, 5, 3):
                gcon = {svid for c, svid in got if c == con}
                wcon = EXPECTED_MISMATCH_SVID[con]
                if gcon != wcon:
                    errs.append("gnss_svid_injection:%d:%d" % (cbseq, con))
    # 逐周期配对：按时间最近贪心、唯一、容差 2s
    cands = []
    for cyc in rd.cycles:
        if cyc["gga"] is None or cyc["cb"] is None:
            continue
        for cbseq in rd.gnss_order:
            d = abs(cyc["cb"] - rd.gnss[cbseq]["wall"])
            if d <= CYCLE_PAIR_TOL_MS:
                cands.append((d, cyc["seq"], cbseq))
    cands.sort()
    used_cyc = set()
    used_gnss = set()
    for d, cseq, cbseq in cands:
        if cseq in used_cyc or cbseq in used_gnss:
            continue
        used_cyc.add(cseq)
        used_gnss.add(cbseq)
        rd.pairs.append((cseq, cbseq, d))
    if len(used_cyc) != len(rd.cycles):
        errs.append("gnss_cycle_unmapped:%d/%d"
                    % (len(used_cyc), len(rd.cycles)))
    for cseq, cbseq, d in rd.pairs:
        cyc = next((c for c in rd.cycles if c["seq"] == cseq), None)
        gcyc = rd.gnss[cbseq]
        if cyc is None:
            continue
        _check_cycle_pair(scene, cyc, gcyc, rd, errs)


def _check_cycle_pair(scene, cyc, gcyc, rd, errs):
    where = "seq%d" % cyc["seq"]
    gga, rmc, gsa, vtg = cyc["gga"], cyc["rmc"], cyc["gsa"], cyc["vtg"]
    if None in (gga, rmc, gsa, vtg):
        return
    gsv = cyc.get("gsv_info")
    if gsv is None:
        return
    mismatch = scene == "neg_gnss_cell_mismatch" and rd.role == "main"
    sats = [s for s in gcyc["sats"] if s["con"] is not None]
    nominal = []
    for s in sats:
        con, svid = s["con"], s["svid"]
        if mismatch:
            svid = unshift_svid(con, svid)
        nominal.append((con, svid, s))
    gps_vis = {svid for con, svid, _ in nominal if con == 1}
    gps_used = {svid for con, svid, s in nominal if con == 1 and s["used"]}
    if gga.sats is None or gga.sats <= 0:
        errs.append("nmea_gga_sats_zero:" + where)
        return
    if gsa.gsa_mode != "A" or gsa.gsa_fix != "3":
        errs.append("nmea_gsa_fix:" + where)
    if len(gsa.prns) != len(set(gsa.prns)):
        errs.append("nmea_gsa_dup_prn:" + where)
    if len(gsa.prns) != gga.sats:
        errs.append("nmea_gga_gsa_count:" + where)
    if gsv["declared"] != gga.sats or len(gsv["prns"]) != gga.sats:
        errs.append("nmea_gga_gsv_count:" + where)
    if gsv["prns"] != gps_vis:
        errs.append("nmea_gsv_prn_mismatch:" + where)
    if set(gsa.prns) != gps_used:
        errs.append("nmea_gsa_prn_mismatch:" + where)
    by_key = {(con, svid): s for con, svid, s in nominal}
    for prn, elev, azim, cn0 in gsv["sats"]:
        s = by_key.get((1, prn))
        if s is None:
            errs.append("nmea_gsv_unknown_prn:" + where)
            continue
        if abs(elev - s["elev"]) > 1.0 or abs(azim - s["azim"]) > 1.0 \
                or abs(cn0 - s["cn0"]) > 1.0:
            errs.append("nmea_gsv_sv_mismatch:" + where)


# ---------------------------------------------------------------- 无线电

def _check_radio_identity(scene, role, rd, errs):
    """所有场景都无条件核对精确 LTE/Wi-Fi 身份；重复/冲突前置拒绝。"""
    cell_exp, wifi_exp = _radio_expected(scene, role)
    gps = _last_by_provider(rd).get("gps")
    if gps is None:
        errs.append("l08_gps_missing:%s" % role)
    else:
        d = distance_m(gps.lat, gps.lon, BASE[role]["lat"], BASE[role]["lon"])
        if d is None or d > CITY_RADIUS_M:
            errs.append("l08_city_mismatch:%s" % role)
    cell = rd.cell
    if cell is None:
        errs.append("l08_cell_missing:%s" % role)
    else:
        for key in ("mcc", "mnc", "tac", "ci", "pci", "rsrp", "earfcn"):
            if cell.get(key) != cell_exp[key]:
                errs.append("l08_cell_%s:%s:%s/%s"
                            % (key, role, cell.get(key), cell_exp[key]))
        if not (0 <= cell["boot"] - cell["ts"] <= 5_000_000_000):
            errs.append("l08_cell_time:%s" % role)
    conn = rd.wifi_conn
    if conn is None:
        errs.append("l08_wifi_conn_missing:%s" % role)
    else:
        if conn.get("ssid") != wifi_exp["ssid"]:
            errs.append("l08_wifi_ssid:%s" % role)
        if (conn.get("bssid") or "").lower() != wifi_exp["bssid"].lower():
            errs.append("l08_wifi_bssid:%s" % role)
        if conn.get("freq") != wifi_exp["freq"] \
                or conn.get("rssi") != wifi_exp["rssi"]:
            errs.append("l08_wifi_radio:%s" % role)
        # 同一 scanSeq 绝不允许绑定到不同 BSSID（扫描序号必须一一对应）。
        seq_map = {}
        for a in rd.wifi_aps:
            seq_map.setdefault(a["seq"], set()).add(
                (a.get("bssid") or "").upper())
        for seq, bssids in seq_map.items():
            if len(bssids) > 1:
                errs.append("wifi_scan_seq_dup:%s:%s" % (role, seq))
                break
        # 连接采样时间不得早于其绑定扫描时间戳（反事实未来扫描）。
        if conn.get("boot") is not None and conn.get("scan_ts") is not None \
                and conn["boot"] // 1000 < conn["scan_ts"]:
            errs.append("wifi_conn_scan_future:%s" % role)
        ap = next((a for a in rd.wifi_aps if a["seq"] == conn["seq"]), None)
        if ap is None:
            errs.append("wifi_conn_scan_unbound:%s" % role)
        else:
            # GATE-9：全部 LOC_WIFI_RAW 的日志行号与观测时间都必须严格先于
            # LOC_WIFI_CONN；不只校验被绑定的那一条 AP。
            ordered = True
            for a in rd.wifi_aps:
                if a.get("pos") is None or conn.get("pos") is None \
                        or a["pos"] >= conn["pos"]:
                    errs.append("wifi_raw_after_conn:%s" % role)
                    ordered = False
                    break
                # GATE-9：真实观测时钟 bootNs 必须严格先于 CONN；仅比较日志
                # 发布头时间戳不够（同一毫秒内仍可能倒序/伪造）。
                if a.get("boot") is None or conn.get("boot") is None \
                        or a["boot"] >= conn["boot"]:
                    errs.append("wifi_raw_boot_after_conn:%s" % role)
                    ordered = False
                    break
                if a.get("tod") is None or conn.get("tod") is None \
                        or a["tod"] > conn["tod"]:
                    errs.append("wifi_raw_time_after_conn:%s" % role)
                    ordered = False
                    break
            if ordered:
                for key, ckey in (("bssid", "bssid"), ("freq", "freq"),
                                  ("rssi", "rssi"), ("ts", "scan_ts"),
                                  ("age", "scan_age")):
                    if ap[key] != conn[ckey]:
                        errs.append("wifi_conn_scan_%s:%s" % (key, role))
                if ap["ssid"] != conn["ssid"]:
                    errs.append("wifi_conn_scan_ssid:%s" % role)
    exp_aps = [(wifi_exp["ssid"], wifi_exp["bssid"], wifi_exp["freq"],
                wifi_exp["rssi"])] + list(wifi_exp["neighbors"])
    if not rd.wifi_aps:
        errs.append("l08_wifi_scan_missing:%s" % role)
    else:
        got = {(ap.get("bssid") or "").upper(): ap for ap in rd.wifi_aps}
        want = {a[1].upper(): a for a in exp_aps}
        if set(got) != set(want):
            errs.append("l08_wifi_scan_set:%s" % role)
        for key, (ssid, bssid, freq, rssi) in want.items():
            ap = got.get(key)
            if ap is None or ap.get("ssid") != ssid \
                    or ap.get("freq") != freq or ap.get("rssi") != rssi:
                errs.append("l08_wifi_ap:%s:%s" % (role, bssid))
                continue
            age = ap["boot"] // 1000 - ap["ts"]
            if ap["age"] != age or age < 0 or age > 10_000_000:
                errs.append("l08_wifi_time:%s:%s" % (role, bssid))
    # 无线电时钟锚定：bootNs 必须落在同场景定位/GNSS 观测窗口内
    if rd.boot_lo is not None:
        for boot in rd.radio_boot:
            if not (rd.boot_lo - RADIO_BOOT_SLACK_NS
                    <= boot <= rd.boot_hi + RADIO_BOOT_SLACK_NS):
                errs.append("radio_boot_window:%s" % role)
                break


def _radio_expected(scene, role):
    base = dict(MAIN_WIFI if role in ("main", "remote") else GUEST2_WIFI)
    cell = dict(CELL[role])
    if scene == "neg_gnss_cell_mismatch" and role == "main":
        cell["mcc"] = 999
        cell["mnc"] = 99
        base = dict(MISMATCH_WIFI)
    return cell, base


# ---------------------------------------------------------------- 规则重算

def _recompute_role(scene, role, rd, errs):
    out = {}
    samples = rd.samples
    now_boot = max([s.boot for s in samples if s.boot is not None] or [0]) \
        + 1_000_000_000
    now_wall = max([s.wall for s in samples if s.wall is not None] or [0]) + 1000

    # L01
    eligible = len(samples)
    hit = any(s.is_mock or s.from_mock or s.extra_mock for s in samples)
    out["L01"] = ("UNKNOWN" if eligible < 6 else ("HIT" if hit else "CLEAR"),
                  eligible)

    # L02
    valid = 0
    bad = False
    jitter = False
    prev = None
    for s in samples:
        if s.lat == 0.0 and s.lon == 0.0:
            bad = True
            continue
        if not (s.acc > 0):
            bad = True
            continue
        if abs(s.wall - now_wall) >= 10_000:
            bad = True
        if s.boot <= 0 or now_boot - s.boot < 0 or now_boot - s.boot > 1e10:
            bad = True
        if abs(s.wall - s.time) > 10_000:
            bad = True
        age = s.boot - s.elapsed
        if age < 0 or age > 1e10:
            bad = True
        if prev is not None:
            if s.elapsed <= prev.elapsed:
                bad = True
            d = distance_m(prev.lat, prev.lon, s.lat, s.lon)
            if d is None or d > 0.001 or s.lat != prev.lat \
                    or s.lon != prev.lon or abs(s.acc - prev.acc) > 0.001:
                jitter = True
        prev = s
        valid += 1
    if valid < 6:
        out["L02"] = ("UNKNOWN", valid)
    elif bad:
        out["L02"] = ("HIT", valid)
    elif not jitter:
        out["L02"] = ("HIT", valid)
    else:
        out["L02"] = ("CLEAR", valid)

    # L03
    lastp = _last_by_provider(rd)
    names = ["gps", "network", "fused", "passive"]
    arr = [lastp.get(n) for n in names]
    eligible = 0
    bad = False
    non_equal = False
    for s in arr:
        if s is None:
            bad = True
            continue
        if s.elapsed is None or now_boot - s.elapsed < 0 \
                or now_boot - s.elapsed > 1e10:
            bad = True
    for i in range(4):
        for j in range(i + 1, 4):
            a, b = arr[i], arr[j]
            if a is None or b is None or a.elapsed is None or b.elapsed is None \
                    or a.acc is None or b.acc is None or a.lat is None \
                    or b.lat is None:
                continue
            if abs(a.elapsed - b.elapsed) > 5_000_000_000:
                bad = True
                continue
            eligible += 1
            d = distance_m(a.lat, a.lon, b.lat, b.lon)
            if d is None or d > max(60.0, 3.0 * (a.acc + b.acc)):
                bad = True
            if a.lat != b.lat or a.lon != b.lon or a.acc != b.acc:
                non_equal = True
    if eligible < 6:
        out["L03"] = ("UNKNOWN", eligible)
    elif bad or not non_equal:
        out["L03"] = ("HIT", eligible)
    else:
        out["L03"] = ("CLEAR", eligible)

    # L04
    last = lastp.get("gps")
    current = next((s for s in samples if s.source == "current"
                    and s.req == "gps"), None)
    update = next((s for s in samples if s.source == "listener"), None)
    arr = [last, current, update]
    eligible = 0
    bad = False
    for i in range(3):
        for j in range(i + 1, 3):
            a, b = arr[i], arr[j]
            if a is None or b is None or a.elapsed is None \
                    or b.elapsed is None or a.acc is None or b.acc is None \
                    or a.lat is None or b.lat is None:
                continue
            eligible += 1
            d = distance_m(a.lat, a.lon, b.lat, b.lon)
            if d is None or d > max(60.0, 3.0 * (a.acc + b.acc)) \
                    or abs(a.elapsed - b.elapsed) > 5_000_000_000:
                bad = True
    out["L04"] = ("UNKNOWN" if eligible < 2
                  else ("HIT" if bad else "CLEAR"), eligible)

    # L05
    updates = [s for s in samples if s.source == "listener"]
    eligible = 0
    bad = False
    for i in range(1, len(updates)):
        a, b = updates[i - 1], updates[i]
        dt_ns = b.elapsed - a.elapsed
        if dt_ns <= 0:
            bad = True
            continue
        dt = dt_ns / 1e9
        d = distance_m(a.lat, a.lon, b.lat, b.lon)
        implied = (d / dt) if d is not None else float("inf")
        reported = max(0.0, (a.speed + b.speed) / 2.0)
        tol = max(3.0, 0.5 * reported)
        eligible += 1
        if implied > 50.0:
            bad = True
        elif abs(implied - reported) > tol:
            bad = True
    out["L05"] = ("UNKNOWN" if len(updates) < 3
                  else ("HIT" if bad else "CLEAR"), eligible)

    # L06
    cycles = rd.cycles
    eligible = 0
    checks = 0
    bad = False
    for cyc in cycles:
        gga, rmc, gsa, vtg = (cyc["gga"], cyc["rmc"], cyc["gsa"], cyc["vtg"])
        if gga is None or rmc is None:
            continue
        eligible += 1
        if cyc.get("gsv_info") is None:
            bad = True
            continue
        use = _align_epoch(rd.refs["all"], _nmea_epoch(rmc), 2000)
        if use is None:
            bad = True
            continue
        checks += 1
        hsum = None if None in (gga.alt, gga.geoid) else gga.alt + gga.geoid
        if hsum is None or use.alt is None or abs(use.alt - hsum) > GEOID_TOL_M:
            bad = True
        elif use.has_msl and use.msl is not None \
                and abs(use.msl - gga.alt) > GEOID_TOL_M:
            bad = True
        checks += 1
        if rmc.knots is None or use.speed is None \
                or abs(use.speed - rmc.knots / 1.9438444924406) > 1.5:
            bad = True
        checks += 1
        if vtg is None or vtg.vtg_knots is None or use.speed is None \
                or abs(use.speed - vtg.vtg_knots / 1.9438444924406) > 1.5:
            bad = True
        checks += 1
        bearing = rmc.course if rmc.course is not None \
            else (vtg.vtg_course if vtg else None)
        if bearing is None or use.bearing is None \
                or angle_diff(bearing, use.bearing) > 5.0:
            bad = True
        checks += 1
        gsv = cyc.get("gsv_info")
        gsa_count = len(gsa.prns) if gsa is not None else -1
        gsv_count = gsv["declared"] if gsv is not None else -1
        if gga.sats is None or gga.sats <= 0 or gga.sats != gsa_count \
                or gga.sats != gsv_count or gsv is None or not gsv["complete"]:
            bad = True
    out["L06"] = ("UNKNOWN" if (eligible == 0 or checks < 4)
                  else ("HIT" if bad else "CLEAR"), eligible)

    # L07
    parsed = [n for (_, _, _, n) in rd.nmea if n is not None]
    types = {n.type for n in parsed}
    invalid = sum(1 for (_, _, _, n) in rd.nmea
                  if n is None or not n.checksum_ok)
    lines = len(rd.nmea)
    if lines < 10 or len(types) < 5 or lines != len(parsed):
        out["L07"] = ("UNKNOWN", lines)
    elif invalid > 0:
        out["L07"] = ("HIT", lines)
    else:
        out["L07"] = ("CLEAR", lines)

    # L08：直接复用逐周期匹配好的 (NMEA, GNSS) 周期对
    cell_exp, wifi_exp = _radio_expected(scene, role)
    checks = 0
    bad = False
    gps = lastp.get("gps")
    checks += 1
    if gps is None:
        bad = True
    else:
        d = distance_m(gps.lat, gps.lon, BASE[role]["lat"], BASE[role]["lon"])
        if d is None or d > CITY_RADIUS_M:
            bad = True
    if not rd.pairs:
        bad = True
        checks += 1
        nmea_cycle = None
        nominal_vis, nominal_used, sv_by_key = set(), set(), {}
    else:
        cseq, cbseq, _d = rd.pairs[-1]
        nmea_cycle = next((c for c in rd.cycles if c["seq"] == cseq), None)
        gcyc = rd.gnss[cbseq]
        checks += 1
        sats = gcyc["sats"]
        if not sats:
            bad = True
        sv_by_key = {}
        gps_vis, gps_used = set(), set()
        for s in sats:
            key = (s["con"], s["svid"])
            if key in sv_by_key:
                bad = True
            sv_by_key[key] = s
            if s["con"] == 1:
                gps_vis.add(s["svid"])
                if s["used"]:
                    gps_used.add(s["svid"])
        nominal_vis = set(gps_vis)
        nominal_used = set(gps_used)
    checks += 1
    gsv = rd.gsv.get(nmea_cycle["seq"]) if nmea_cycle is not None else None
    if gsv is None:
        bad = True
    else:
        if not gsv["complete"] or gsv["prns"] != nominal_vis:
            bad = True
        for prn, elev, azim, cn0 in gsv["sats"]:
            sat = None
            for key, cand in sv_by_key.items():
                if key[0] != 1:
                    continue
                if key[1] == prn:
                    sat = cand
                    break
            if sat is None:
                bad = True
                continue
            if abs(elev - sat["elev"]) > 1.0 or abs(azim - sat["azim"]) > 1.0 \
                    or abs(cn0 - sat["cn0"]) > 1.0:
                bad = True
    checks += 1
    gsa = nmea_cycle["gsa"] if nmea_cycle is not None else None
    if gsa is None or not gsa.prns or set(gsa.prns) != nominal_used:
        bad = True
    checks += 1
    cell = rd.cell
    if cell is None:
        bad = True
    else:
        for key in ("mcc", "mnc", "tac", "ci", "pci", "rsrp", "earfcn"):
            if cell.get(key) != cell_exp[key]:
                bad = True
        if not (0 <= cell["boot"] - cell["ts"] <= 5_000_000_000):
            bad = True
    checks += 1
    conn = rd.wifi_conn
    if conn is None:
        bad = True
    else:
        if conn.get("ssid") != wifi_exp["ssid"] \
                or (conn.get("bssid") or "").lower() != wifi_exp["bssid"].lower() \
                or conn.get("freq") != wifi_exp["freq"] \
                or conn.get("rssi") != wifi_exp["rssi"]:
            bad = True
        if conn.get("scan_ts") is None or conn["scan_ts"] <= 0 \
                or conn.get("scan_age") is None or conn["scan_age"] < 0:
            bad = True
    checks += 1
    aps = rd.wifi_aps
    exp_aps = [(wifi_exp["ssid"], wifi_exp["bssid"], wifi_exp["freq"],
                wifi_exp["rssi"])] + list(wifi_exp["neighbors"])
    if not aps:
        bad = True
    else:
        bssids = set()
        by_bssid = {}
        for ap in aps:
            key = (ap.get("bssid") or "").upper()
            if not key or key in bssids:
                bad = True
                continue
            bssids.add(key)
            by_bssid[key] = ap
            age = ap["boot"] // 1000 - ap["ts"]
            if ap["age"] != age or age < 0 or age > 10_000_000:
                bad = True
        if bssids != {a[1].upper() for a in exp_aps}:
            bad = True
        for ssid, bssid, freq, rssi in exp_aps:
            ap = by_bssid.get(bssid.upper())
            if ap is None or ap.get("ssid") != ssid \
                    or ap.get("freq") != freq or ap.get("rssi") != rssi:
                bad = True
    # 与客体 evalL08 的计数口径对齐：1 次城市 + 每周期 3 次（gnss/gsv/gsa）
    # + 3 次（LTE / WifiInfo / 扫描）。
    checks = 4 + 3 * len(rd.cycles)
    out["L08"] = ("UNKNOWN" if len(rd.cycles) == 0
                  else ("HIT" if bad else "CLEAR"), checks)

    # 场景级硬要求：neg_jump 必须存在真实 >=5000 m 的 listener 跳变。
    if scene == "neg_jump" and role == "main":
        max_d = 0.0
        for i in range(1, len(updates)):
            d = distance_m(updates[i - 1].lat, updates[i - 1].lon,
                           updates[i].lat, updates[i].lon)
            if d is not None and d > max_d:
                max_d = d
        if max_d < 5000.0:
            errs.append("neg_jump_not_kilometric:%f" % max_d)
    return out


def _check_reports(scene, role, rd, rec, errs):
    if rd.collect is None:
        errs.append("collect_missing:%s" % role)
    if rd.nmea_summary is None:
        errs.append("nmea_summary_missing:%s" % role)
    if rd.probe_done != 1:
        errs.append("probe_done_count:%s=%d" % (role, rd.probe_done))
    if sorted(rd.probes) != RULES:
        errs.append("probe_rules:%s" % sorted(rd.probes))
    for rule in RULES:
        if rule not in rec or rule not in rd.probes:
            continue
        state, eligible = rec[rule]
        rstate, relig = rd.probes[rule]
        if relig != eligible:
            errs.append("probe_eligible:%s:%s:%s/%s"
                        % (role, rule, relig, eligible))
        if rstate != state:
            errs.append("probe_state:%s:%s:%s/%s"
                        % (role, rule, rstate, state))
    if rd.collect is not None:
        want = {
            "samples": len(rd.samples),
            "updates": sum(1 for s in rd.samples if s.source == "listener"),
            "nmea": len(rd.nmea),
            "gnssCycles": len(rd.gnss),
        }
        for key, val in want.items():
            got = as_int(rd.collect, key, [], "collect")
            if got != val:
                errs.append("collect_%s:%s:%s/%s" % (role, key, got, val))
    if rd.nmea_summary is not None:
        parsed = [n for (_, _, _, n) in rd.nmea if n is not None]
        types = len({n.type for n in parsed})
        invalid = sum(1 for (_, _, _, n) in rd.nmea
                      if n is None or not n.checksum_ok)
        for key, val in (("types", types), ("lines", len(rd.nmea)),
                         ("invalid", invalid)):
            got = as_int(rd.nmea_summary, key, [], "nmea")
            if got != val:
                errs.append("nmea_summary_%s:%s:%s/%s"
                            % (role, key, got, val))


def _check_host_result(role, rec, res, errs):
    item = res.get(role)
    if item is None:
        return
    for rule in RULES:
        if rule in rec and item.get(rule) != rec[rule][0]:
            errs.append("host_result_state:%s:%s:%s/%s"
                        % (role, rule, item.get(rule), rec[rule][0]))


def _check_scene_expected(scene, role, rec, errs):
    target = NEG_TARGET.get(scene)
    for rule in RULES:
        if rule not in rec:
            continue
        want = "HIT" if (target is not None and role == "main"
                         and rule == target) else "CLEAR"
        if rec[rule][0] != want:
            errs.append("scene_state:%s:%s:%s/%s"
                        % (role, rule, rec[rule][0], want))


def _check_scene_streams(scene, role, rd, errs):
    """负例必须发生在精确目标流上，不接受把偏移挪到别的 provider。"""
    lastp = _last_by_provider(rd)
    gps = lastp.get("gps")
    if gps is None:
        return
    if scene == "neg_divergent_provider" and role == "main":
        net = lastp.get("network")
        if net is None:
            errs.append("neg_divergent_missing_stream")
            return
        d_net = distance_m(gps.lat, gps.lon, net.lat, net.lon)
        if d_net is None or not (DIVERGENT_MIN_M <= d_net <= DIVERGENT_MAX_M):
            errs.append("neg_divergent_stream:%s" % (
                "none" if d_net is None else "%.0f" % d_net))
        for name in ("fused", "passive"):
            s = lastp.get(name)
            if s is None:
                continue
            d = distance_m(gps.lat, gps.lon, s.lat, s.lon)
            if d is None or d > GPS_PROVIDER_TOL_M:
                errs.append("neg_divergent_wrong_stream:%s" % name)
    if scene == "neg_jump" and role == "main":
        updates = [s for s in rd.samples if s.source == "listener"]
        # 引擎契约（VirtualLocationEngine.jumpFor）：周期性样本越过阈值后**全部**
        # 叠加同一米制突变。因此必须恰好一个公里级台阶，且其前后相邻步长都回到本底；
        # 拒绝“只在某一个 listener fix 上孤立造假”的破坏契约写法。
        if len(updates) >= 3:
            steps = []
            for i in range(1, len(updates)):
                steps.append(distance_m(updates[i - 1].lat, updates[i - 1].lon,
                                        updates[i].lat, updates[i].lon))
            # GATE-10：跳变必须严格发生在 callback 1 -> 2（steps[0]），且
            # callback 3 保持同一偏移（steps[1] 回到本底）。
            if steps[0] is None or steps[0] < 5000.0:
                if any(d is not None and d >= 5000.0 for d in steps[1:]):
                    errs.append("neg_jump_late")
                else:
                    errs.append("neg_jump_step:none")
            else:
                for i in range(1, len(steps)):
                    if steps[i] is None or steps[i] > 120.0:
                        errs.append("neg_jump_not_persistent:%d" % i)
                        break
        fused = lastp.get("fused")
        net = lastp.get("network")
        for name, s in (("fused", fused), ("network", net)):
            if s is None:
                continue
            d = distance_m(gps.lat, gps.lon, s.lat, s.lon)
            if d is None or d > GPS_PROVIDER_TOL_M:
                errs.append("neg_jump_wrong_stream:%s" % name)
        if len(updates) >= 3:
            d = distance_m(updates[0].lat, updates[0].lon,
                           updates[2].lat, updates[2].lon)
            if d is None or d < 5000.0:
                errs.append("neg_jump_not_kilometric")


# ---------------------------------------------------------------- disabled / lifecycle

def _smoke(ev):
    """解析 `SMOKE LOC_PROXY ...`；返回 (sub, tokens) 或 None。"""
    m = re.match(r"^SMOKE LOC_PROXY ([a-zA-Z0-9_]+)(?: (.*))?$", ev.msg)
    if not m:
        return None
    t, _, terr = tokens("x " + (m.group(2) or ""))
    return m.group(1), ({} if terr else t)


def _all_smoke(log_events, errs):
    out = []
    for ev in log_events:
        if ev.tag != "Container":
            continue
        got = _smoke(ev)
        if got is None:
            continue
        name, t = got
        out.append((name, ev, t))
    return out


def _find_smoke(log_events, sub, run_id):
    out = []
    for ev in log_events:
        if ev.tag != "Container":
            continue
        got = _smoke(ev)
        if got is None:
            continue
        name, t = got
        if name == sub and t.get("run_id") == run_id:
            out.append((ev, t))
    return out


def _state_changes(log_events):
    out = []
    for ev in log_events:
        if ev.tag != "Container":
            continue
        if event_name(ev.msg) != "LOC_STATE_CHANGED":
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            continue
        out.append((ev, t))
    return out


def _check_states(states, disabled, info, errs):
    """LOC_STATE_CHANGED 全量类型化校验（多条并发状态记录）；语义由 diag 汇总兜底。"""
    if not states:
        errs.append("proxy_state_count=0")
        return
    parsed = []
    for ev, t in states:
        before = len(errs)
        active = as_bool(t, "active", errs, "state")
        gen = as_int(t, "gen", errs, "state", lo=0)
        regs = as_int(t, "regs", errs, "state", lo=0, hi=64)
        migrated = t.get("migratedOk")
        if migrated is not None and as_bool(t, "migratedOk", errs, "state") is not True:
            errs.append("proxy_state_migrated")
        if info is not None and ev.pid != info["pid"]:
            errs.append("proxy_state_pid")
        if not _record_ok(errs, before) or not _all_present((active, gen, regs)):
            errs.append("invalid_record:LOC_STATE_CHANGED:%s" % ev.where())
            continue
        parsed.append((ev, active, gen, regs))
    if not parsed:
        return
    if disabled:
        for _ev, active, gen, regs in parsed:
            if active:
                errs.append("proxy_state_active_in_disabled")
                break
        for _ev, _active, gen, regs in parsed:
            if gen != 0 or regs not in (0, 1):
                errs.append("proxy_state_gen")
                break
        # 首个状态必须为空（尚未注册）；最后一次 NMEA unreg 之后 syncState
        # 可能不再落日志，因此不要求末条 regs=0，只要求确实出现过注册态。
        if parsed[0][3] != 0 or not any(r == 1 for _e, _a, _g, r in parsed):
            errs.append("proxy_state_gen")
        return
    if not any(active for _e, active, _g, _r in parsed):
        errs.append("lifecycle_state_seq:no_active")
    if not any(not active for _e, active, _g, _r in parsed):
        errs.append("lifecycle_state_seq:no_clear")
    if not parsed[-1][1]:
        errs.append("lifecycle_state_seq:last_not_active")
    if max(gen for _e, _a, gen, _r in parsed) < 4:
        errs.append("lifecycle_gen_order:max=%d"
                    % max(gen for _e, _a, gen, _r in parsed))


def _passthrough(log_events):
    regs, unregs = [], []
    for idx, ev in enumerate(log_events):
        if ev.tag != "Container":
            continue
        name = event_name(ev.msg)
        if name not in ("LOC_REG_PASSTHROUGH", "LOC_UNREG_PASSTHROUGH"):
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            continue
        item = (idx, t.get("kind"), t.get("cb"), t.get("count"))
        if name == "LOC_REG_PASSTHROUGH":
            regs.append(item)
        else:
            unregs.append(item)
    return regs, unregs


def _proxy_identity(log_events, run_id, disabled, errs):
    """start/installed/done/cleanup 精确唯一 + mode/pkg/pid 绑定。"""
    start = _find_smoke(log_events, "start", run_id)
    installed = _find_smoke(log_events, "installed", run_id)
    done = _find_smoke(log_events, "done", run_id)
    cleanup = _find_smoke(log_events, "cleanup", run_id)
    for name, got in (("start", start), ("installed", installed),
                      ("done", done), ("cleanup", cleanup)):
        if len(got) != 1:
            errs.append("proxy_%s_count=%d" % (name, len(got)))
    # 拒绝外来 run 的第二次 START
    all_starts = [(ev, t) for (nm, ev, t) in _all_smoke(log_events, errs)
                  if nm == "start"]
    if len(all_starts) != 1:
        errs.append("proxy_start_total=%d" % len(all_starts))
    for ev, t in all_starts:
        if t.get("run_id") != run_id:
            errs.append("proxy_start_foreign:%s" % t.get("run_id"))
    if not start or not installed or not done or not cleanup:
        return None
    st, st_t = start[0]
    inst, inst_t = installed[0]
    dn, dn_t = done[0]
    cl, cl_t = cleanup[0]
    pid = as_int(st_t, "pid", errs, "proxy_start", lo=1)
    if st_t.get("disabled") != ("true" if disabled else "false"):
        errs.append("proxy_start_disabled")
    if inst_t.get("mode") != ("disabled" if disabled else "enabled"):
        errs.append("proxy_installed_mode")
    if inst_t.get("pkg") != PROBE_PKG:
        errs.append("proxy_pkg:%s" % inst_t.get("pkg"))
    for label, t in (("installed", inst_t), ("done", dn_t),
                     ("cleanup", cl_t)):
        if as_int(t, "pid", errs, "proxy_" + label, lo=1) != pid:
            errs.append("proxy_%s_pid" % label)
    for label, ev in (("start", st), ("installed", inst), ("done", dn),
                      ("cleanup", cl)):
        if ev.pid != pid:
            errs.append("proxy_event_pid:%s" % label)
        if (ev.mon, ev.day) != (st.mon, st.day):
            errs.append("proxy_event_date:%s" % label)
    # GATE-12：shared 清理行的全部 teardown 标志逐项核对。
    for key, want in PROXY_TEARDOWN_EXPECT.items():
        if cl_t.get(key) != want:
            errs.append("proxy_teardown:%s=%s/%s"
                        % (key, cl_t.get(key), want))
    if cl_t.get("ok") != "true" or dn_t.get("ok") != "true":
        errs.append("proxy_cleanup_not_ok")
    # GATE-11：完整阶段顺序 start < installed < cleanup < done；拒绝任何倒序
    # （含 installed 在 DONE 之后）。
    if not (st.line_no < inst.line_no):
        errs.append("proxy_phase_order:installed")
    if not (inst.line_no < cl.line_no):
        errs.append("proxy_phase_order:cleanup")
    if not (cl.line_no < dn.line_no):
        errs.append("proxy_cleanup_after_done")
    for name, ev, t in _all_smoke(log_events, errs):
        if name in ("registry", "start", "installed", "done", "cleanup"):
            continue
        if t.get("run_id") not in (None, run_id):
            errs.append("proxy_foreign_event:%s" % name)
    if disabled:
        if as_int(cl_t, "locationPushes", errs, "proxy_cleanup", lo=0) != 0:
            errs.append("proxy_location_pushes_nonzero")
        if as_int(cl_t, "afterRemove", errs, "proxy_cleanup", lo=0) != 0:
            errs.append("proxy_after_remove_nonzero")
        if as_int(cl_t, "afterDrain", errs, "proxy_cleanup", lo=0) != 0:
            errs.append("proxy_after_drain_nonzero")
    else:
        if (as_int(cl_t, "locationPushes", errs, "proxy_cleanup", lo=0)
                or 0) <= 0:
            errs.append("proxy_location_pushes_zero")
    return dict(start=st_t, installed=inst_t, done=dn_t, cleanup=cl_t,
                pid=pid, order=cl.line_no, done_order=dn.line_no,
                start_tod=st.tod, done_tod=dn.tod, cleanup_tod=cl.tod,
                start_line=st.line_no, installed_line=inst.line_no,
                done_line=dn.line_no)


def _proxy_diag(diag_events, run_id, disabled, hs_pid, info, errs):
    cleans = []
    lifes = []
    for pos, ev in enumerate(diag_events):
        name = event_name(ev.msg)
        if name not in ("LOC_PROXY_CLEANUP", "LOC_PROXY_LIFECYCLE"):
            continue
        if hs_pid is not None and ev.pid != hs_pid:
            errs.append("proxy_diag_pid:%s" % ev.where())
        t, _, terr = tokens(ev.msg)
        if terr:
            errs.append("proxy_diag_" + terr)
            continue
        (cleans if name == "LOC_PROXY_CLEANUP" else lifes).append((pos, t))
    if len(cleans) != 1:
        errs.append("proxy_diag_cleanup_count=%d" % len(cleans))
        return None
    pos, t = cleans[0]
    if t.get("run_id") != run_id:
        errs.append("proxy_diag_run_id")
    if t.get("disabled") != ("true" if disabled else "false"):
        errs.append("proxy_diag_disabled")
    if t.get("ok") != "true":
        errs.append("proxy_diag_not_ok")
    if t.get("pushThreadAlive") != "false":
        errs.append("proxy_diag_push_thread")
    if t.get("streamsStable") != "true":
        errs.append("proxy_diag_streams_unstable")
    if t.get("disabledSilent") != "true":
        errs.append("proxy_diag_silent")
    for key, want in PROXY_TEARDOWN_EXPECT.items():
        if t.get(key) != want:
            errs.append("proxy_diag_teardown:%s=%s/%s"
                        % (key, t.get(key), want))
    vals = {}
    for key in PROXY_STREAM_FIELDS:
        vals[key] = as_int(t, key, errs, "proxy_diag", lo=0)
    if disabled and vals["locationPushes"] != 0:
        errs.append("proxy_diag_location_pushes")
    if not disabled and (vals["locationPushes"] is None
                         or vals["locationPushes"] <= 0):
        errs.append("proxy_diag_location_pushes_zero")
    if not disabled and (vals["gnssPushes"] is None or vals["gnssPushes"] <= 0
                         or vals["nmeaPushes"] is None
                         or vals["nmeaPushes"] <= 0):
        errs.append("proxy_diag_stream_totals_zero")
    if vals["afterDrain"] != vals["locationPushes"]:
        errs.append("proxy_diag_after_drain")
    # GATE-12：完整计数链 total == unregister == drain（GNSS / NMEA）。
    for prefix in ("gnss", "nmea"):
        total = vals.get(prefix + "Pushes")
        unreg = vals.get(prefix + "AfterUnreg")
        drain = vals.get(prefix + "AfterDrain")
        if total is None or unreg is None or drain is None \
                or not (total == unreg == drain):
            errs.append("proxy_diag_%s_chain:%s/%s/%s"
                        % (prefix, total, unreg, drain))
    if vals["afterRemove"] != vals["locationPushes"]:
        errs.append("proxy_diag_after_remove")
    # 与共享 logcat 三流计数双向一致
    if info is not None:
        for key in PROXY_STREAM_FIELDS:
            shared = as_int(info["cleanup"], key, [], "proxy_cleanup")
            if shared != vals[key]:
                errs.append("proxy_crosscheck:%s:%s/%s"
                            % (key, shared, vals[key]))
        for key in PROXY_FLAG_FIELDS:
            shared = info["cleanup"].get(key)
            if shared != t.get(key):
                errs.append("proxy_crosscheck_flag:%s" % key)
        if info["cleanup"].get("ok") != t.get("ok"):
            errs.append("proxy_crosscheck_flag:ok")
    return dict(pos=pos, tokens=t, life=lifes,
                tod=diag_events[pos].tod, line=diag_events[pos].line_no)


def parse_disabled(run_id, diag_events, log_events, crash_events,
                   anchor=None):
    errs = []
    if run_id is None or not RUN_ID_RE.match(run_id):
        return ["bad_run_id_arg"]
    if _run_anchor(run_id) is None:
        return ["run_id_no_date"]
    _check_namespace(diag_events, errs)
    _check_namespace(log_events, errs)
    _check_privacy(log_events, errs)
    log_date = _check_capture_date(log_events, errs, "log")
    _check_diag_date(log_date, diag_events, errs)
    _check_capture_epoch(log_events, diag_events, run_id, anchor, errs)
    hs_pid = _hs_pid(log_events, errs)
    info = _proxy_identity(log_events, run_id, True, errs)
    diag = _proxy_diag(diag_events, run_id, True, hs_pid, info, errs)
    _check_diag_pid(diag_events, hs_pid, info["pid"] if info else None,
                    set(), errs)
    if diag is not None and len(diag["life"]):
        errs.append("proxy_lifecycle_in_disabled")
    if diag is not None and info is not None \
            and diag["tod"] > info["done_tod"]:
        errs.append("disabled_cleanup_after_done")
    # 授权拒绝：精确 clear 拒绝码（不是泛化 denied/host），且不得有 set 拒绝。
    reg = _find_smoke(log_events, "registry", run_id)
    if len(reg) != 1:
        errs.append("proxy_registry_count=%d" % len(reg))
    else:
        t = reg[0][1]
        if info is not None and reg[0][0].pid != info["pid"]:
            errs.append("proxy_registry_pid")
        # GATE-11：registry 记录也必须在 start 之后、cleanup/done 之前。
        if info is not None:
            if reg[0][0].line_no <= info["start_line"]:
                errs.append("proxy_registry_before_start")
            if reg[0][0].line_no >= info["order"]:
                errs.append("proxy_registry_after_cleanup")
            if reg[0][0].line_no >= info["done_line"]:
                errs.append("proxy_registry_after_done")
        if t.get("clearDenied") != "true":
            errs.append("proxy_clear_not_denied")
        if t.get("clearErr") != DENY_CLEAR:
            errs.append("proxy_clear_err:%s" % t.get("clearErr"))
        if t.get("mode") != "disabled":
            errs.append("proxy_registry_mode")
        if "setDenied" in t or "setErr" in t:
            errs.append("proxy_set_denied_in_disabled")
    # 状态：停用态每条记录都必须是 active=false / gen=0，且首尾 regs=0。
    states = _state_changes(log_events)
    _check_states(states, True, info, errs)
    # 三类 passthrough 精确有序 1 对 1 + 回调身份精确匹配
    regs, unregs = _passthrough(log_events)
    if info is not None:
        # 停用态的回调/注销行绝不允许来自外来 PID。
        for idx, kind, cb, count in list(regs) + list(unregs):
            if log_events[idx].pid != info["pid"]:
                errs.append("proxy_passthrough_pid:%s" % kind)
                break
    order = []
    for kind in ("location", "gnss", "nmea"):
        r = [x for x in regs if x[1] == kind]
        u = [x for x in unregs if x[1] == kind]
        if len(r) != 1 or len(u) != 1:
            errs.append("proxy_passthrough_count:%s:%d/%d"
                        % (kind, len(r), len(u)))
            continue
        if not r[0][2] or not u[0][2]:
            errs.append("proxy_passthrough_cb:%s" % kind)
        elif r[0][2] != u[0][2]:
            errs.append("proxy_passthrough_cb_mismatch:%s" % kind)
        if r[0][0] >= u[0][0]:
            errs.append("proxy_passthrough_order:%s" % kind)
        if u[0][3] != "1":
            errs.append("proxy_passthrough_unreg_count:%s" % kind)
        order.append((r[0][0], kind, "reg"))
        order.append((u[0][0], kind, "unreg"))
    for idx, kind, cb, count in list(regs) + list(unregs):
        if kind not in ("location", "gnss", "nmea"):
            errs.append("proxy_passthrough_unknown_kind:%s" % kind)
    if info is not None:
        for idx, kind, cb, count in list(regs) + list(unregs):
            line_no = log_events[idx].line_no
            if line_no <= info["start_line"]:
                errs.append("disabled_before_start:%s" % kind)
            # GATE-11：passthrough 只能发生在代理真正 installed 之后。
            if line_no <= info["installed_line"]:
                errs.append("disabled_before_installed:%s" % kind)
            if line_no >= info["order"]:
                errs.append("disabled_after_cleanup:%s" % kind)
                break
            if line_no >= info["done_line"]:
                errs.append("disabled_after_done:%s" % kind)
                break
        for ev, t in states:
            if ev.line_no <= info["start_line"]:
                errs.append("disabled_state_before_start")
            if ev.line_no >= info["order"]:
                errs.append("disabled_state_after_cleanup")
                break
            if ev.line_no >= info["done_line"]:
                errs.append("disabled_state_after_done")
                break
    known = {"location": (0, 2), "gnss": (2, 4), "nmea": (4, 6)}
    if len(regs) == 3 and len(unregs) == 3:
        seq = [(kind, phase) for _, kind, phase in sorted(order)]
        want = [("location", "reg"), ("location", "unreg"),
                ("gnss", "reg"), ("gnss", "unreg"),
                ("nmea", "reg"), ("nmea", "unreg")]
        if seq != want:
            errs.append("proxy_passthrough_sequence:%s" % seq)
    return errs


def _parse_retire_raw(log_events, errs):
    """GATE-12：独立原始退役事件 LOC_RETIRE_RAW（类型化 regId/reason/...）。"""
    out = {}
    for idx, ev in enumerate(log_events):
        if ev.tag != "Container" \
                or event_name(ev.msg) != "LOC_RETIRE_RAW":
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            errs.append("retire_raw_" + terr)
            continue
        before = len(errs)
        rec = dict(
            idx=idx, line=ev.line_no, pid=ev.pid,
            reg_id=as_int(t, "regId", errs, "retire_raw", lo=1),
            reason=t.get("reason"), kind=t.get("kind"),
            provider=t.get("provider"),
            deliveries=as_int(t, "deliveries", errs, "retire_raw", lo=0),
            gen=as_int(t, "gen", errs, "retire_raw", lo=0),
        )
        if not _record_ok(errs, before) or not _all_present(
                (rec["reg_id"], rec["reason"], rec["kind"],
                 rec["provider"], rec["deliveries"], rec["gen"])):
            errs.append("invalid_record:LOC_RETIRE_RAW:%s" % ev.where())
            continue
        out.setdefault(rec["reg_id"], []).append(rec)
    return out


def _parse_unreg_receipts(log_events, errs):
    """LOC_UNREG 的 regId 形态必须与 LOC_RETIRE_RAW 独立一致。"""
    out = {}
    for idx, ev in enumerate(log_events):
        if ev.tag != "Container" or event_name(ev.msg) != "LOC_UNREG":
            continue
        t, _, terr = tokens(ev.msg)
        if terr or "regId" not in t:
            continue
        before = len(errs)
        rec = dict(
            idx=idx, line=ev.line_no, pid=ev.pid,
            reg_id=as_int(t, "regId", errs, "unreg", lo=1),
            reason=t.get("reason"), kind=t.get("kind"),
            provider=t.get("provider"),
            deliveries=as_int(t, "deliveries", errs, "unreg", lo=0),
            gen=as_int(t, "gen", errs, "unreg", lo=0),
        )
        if not _record_ok(errs, before) or not _all_present(
                (rec["reg_id"], rec["reason"], rec["kind"],
                 rec["provider"], rec["deliveries"], rec["gen"])):
            errs.append("invalid_record:LOC_UNREG:%s" % ev.where())
            continue
        out.setdefault(rec["reg_id"], []).append(rec)
    return out


def parse_lifecycle(run_id, diag_events, log_events, crash_events,
                    anchor=None):
    errs = []
    if run_id is None or not RUN_ID_RE.match(run_id):
        return ["bad_run_id_arg"]
    if _run_anchor(run_id) is None:
        return ["run_id_no_date"]
    _check_namespace(diag_events, errs)
    _check_namespace(log_events, errs)
    _check_privacy(log_events, errs)
    log_date = _check_capture_date(log_events, errs, "log")
    _check_diag_date(log_date, diag_events, errs)
    _check_capture_epoch(log_events, diag_events, run_id, anchor, errs)
    hs_pid = _hs_pid(log_events, errs)
    info = _proxy_identity(log_events, run_id, False, errs)
    diag = _proxy_diag(diag_events, run_id, False, hs_pid, info, errs)
    _check_diag_pid(diag_events, hs_pid, info["pid"] if info else None,
                    set(), errs)
    if diag is not None and len(diag["life"]) != 1:
        errs.append("lifecycle_diag_count=%d" % len(diag["life"]))
    if diag is not None and diag["life"]:
        if diag["life"][0][0] > diag["pos"]:
            errs.append("lifecycle_diag_after_cleanup")
    if diag is not None and info is not None \
            and diag["tod"] > info["done_tod"]:
        errs.append("lifecycle_cleanup_after_done")

    # 授权拒绝：精确 set 拒绝码 + 空读 + 不得有 clear 拒绝。
    reg = _find_smoke(log_events, "registry", run_id)
    if len(reg) != 1:
        errs.append("lifecycle_registry_count=%d" % len(reg))
    else:
        t = reg[0][1]
        # GATE-11：lifecycle registry 记录必须绑定 probe PID，且位于 start 之后、
        # cleanup/done 之前；异 PID 记录绝不放行。
        if info is not None:
            if reg[0][0].pid != info["pid"]:
                errs.append("lifecycle_registry_pid")
            if reg[0][0].line_no <= info["start_line"]:
                errs.append("lifecycle_registry_before_start")
            if reg[0][0].line_no >= info["order"]:
                errs.append("lifecycle_registry_after_cleanup")
            if reg[0][0].line_no >= info["done_line"]:
                errs.append("lifecycle_registry_after_done")
        if t.get("setDenied") != "true" or t.get("readEmpty") != "true":
            errs.append("lifecycle_registry_denied")
        if t.get("setErr") != DENY_SET:
            errs.append("lifecycle_set_err:%s" % t.get("setErr"))
        if t.get("scope") != "unbound":
            errs.append("lifecycle_scope")
        if "clearDenied" in t:
            errs.append("lifecycle_clear_denied_present")

    # 状态：并发 LOC_STATE_CHANGED 全量类型化；语义序列由生命周期汇总兜底。
    states = _state_changes(log_events)
    _check_states(states, False, info, errs)

    life_log = _find_smoke(log_events, "lifecycle", run_id)
    if len(life_log) != 1:
        errs.append("lifecycle_log_count=%d" % len(life_log))
    else:
        lt = life_log[0][1]
        if info is not None and as_int(lt, "pid", errs, "lifecycle_log",
                                       lo=1) != info["pid"]:
            errs.append("lifecycle_log_pid")
        if info is not None and life_log[0][0].pid != info["pid"]:
            errs.append("lifecycle_log_event_pid")
        # GATE-11：lifecycle 结果必须晚于 installed，且早于 cleanup
        # （更必须早于 DONE）；完整阶段边界 start < installed < lifecycle
        # < cleanup < done 缺一不可。
        if info is not None \
                and life_log[0][0].line_no <= info["installed_line"]:
            errs.append("lifecycle_log_before_installed")
        if info is not None and life_log[0][0].line_no >= info["order"]:
            errs.append("lifecycle_log_after_cleanup")
        if info is not None and life_log[0][0].line_no >= info["done_line"]:
            errs.append("lifecycle_log_after_done")
        for key in LIFECYCLE_LOG_FLAGS:
            if lt.get(key) != "true":
                errs.append("lifecycle_log_%s" % key)
        for key in LIFECYCLE_COUNTS:
            if as_int(lt, key, errs, "lifecycle_log", lo=0) is None:
                errs.append("lifecycle_log_%s" % key)
        lv = {}
        for k in ("enabledPushes", "clearBefore", "afterClear", "clearAfter",
                  "afterReenable", "afterReplace", "budgetPushes"):
            lv[k] = as_int(lt, k, errs, "lifecycle_log", lo=0)
        if None not in lv.values():
            if not (lv["enabledPushes"] > 0
                    and lv["clearBefore"] == lv["afterClear"] == lv["clearAfter"]
                    and lv["afterReenable"] > lv["afterClear"]
                    and lv["afterReplace"] > lv["afterReenable"]):
                errs.append("lifecycle_push_sequence")
            # maxUpdates=2 的独立预算断言：恰好交付 2 次。
            if lv["budgetPushes"] != 2:
                errs.append("lifecycle_budget:%s" % lv["budgetPushes"])
        if lt.get("clearPushThreadAlive") != "false":
            errs.append("lifecycle_clear_thread_alive")
        if lt.get("cancelDelivered") != "0":
            errs.append("lifecycle_cancel_delivered")
        if as_int(lt, "siblingDelivered", errs, "lifecycle_log", lo=1) is None:
            errs.append("lifecycle_sibling_missing")
        if lt.get("clearBefore") != lt.get("clearAfter"):
            errs.append("lifecycle_clear_counter")
        # Turn 1 新增：原地替换必须在周期回调/LTE/Wi-Fi 三域同时成立。
        for key in ("replacedPeriodicOk", "replacedCellOk", "replacedScanOk"):
            if lt.get(key) != "true":
                errs.append("lifecycle_log_%s" % key)
        # 独立预算断言：maxUpdates=2 必须恰好 2 次并由 max_updates 退休；
        # durationMillis 必须由 duration 退休。
        dp = as_int(lt, "durationPushes", errs, "lifecycle_log", lo=0)
        if dp is not None and not (1 <= dp <= 3):
            errs.append("lifecycle_duration:%s" % dp)
        if lt.get("durationOk") != "true":
            errs.append("lifecycle_log_durationOk")
        max_r = lt.get("maxRetireReason") or ""
        dur_r = lt.get("durRetireReason") or ""
        mm = MAX_RETIRE_RE.match(max_r)
        dm = DUR_RETIRE_RE.match(dur_r)
        if mm is None:
            errs.append("lifecycle_max_retire:%s" % max_r)
        if dm is None:
            errs.append("lifecycle_dur_retire:%s" % dur_r)
        if mm is not None and dm is not None:
            m_reg, m_kind, m_prov, m_del, m_gen = mm.groups()
            d_reg, d_kind, d_prov, d_del, d_gen = dm.groups()
            if m_kind != "location" or m_prov != "gps" \
                    or d_kind != "location" or d_prov != "gps":
                errs.append("lifecycle_retire_kind:%s/%s" % (m_kind, d_kind))
            if m_reg == d_reg:
                errs.append("lifecycle_retire_regid_dup:%s" % m_reg)
            m_del_n = bounded_int(m_del)
            d_del_n = bounded_int(d_del)
            if m_del_n is None or m_del_n != lv.get("budgetPushes"):
                errs.append("lifecycle_max_retire_delivered:%s/%s"
                            % (m_del, lv.get("budgetPushes")))
            if d_del_n is None or d_del_n != dp:
                errs.append("lifecycle_dur_retire_delivered:%s/%s"
                            % (d_del, dp))

    # GATE-12：独立原始退役事件必须存在，且 regId/reason/deliveries 与 probe
    # 声明逐一精确一致；删除原始事件或篡改 regId 必然拒绝。
    raw_retires = _parse_retire_raw(log_events, errs)
    unreg_receipts = _parse_unreg_receipts(log_events, errs)
    # GATE-12：退役/注销必须 join 到**活跃代中已观测到的 registration**。
    # `LOC_STATE_CHANGED active=true regs>=1` 是独立观测到的注册证据；退役
    # generation 未在其中出现时，绝不允许仅凭自报 gen 通过。
    active_reg_gens = set()
    active_reg_lines = {}
    for _ev, _t in states:
        _act = _t.get("active")
        _gen = bounded_int(_t.get("gen"))
        _regs = bounded_int(_t.get("regs"))
        if _act == "true" and _gen is not None and _regs is not None \
                and _regs >= 1:
            active_reg_gens.add(_gen)
            active_reg_lines.setdefault(_gen, []).append(_ev.line_no)
    for _reg in raw_retires:
        if len(unreg_receipts.get(_reg, [])) != 1:
            errs.append("retire_unreg_pair:%d" % _reg)
    # GATE-12：退役/注销记录必须绑定 probe PID，严格位于 START 之后、
    # lifecycle summary 之前（更必须早于 DONE），且 generation 必须已观测；
    # 还必须严格晚于该活跃代的第一条 registration 记录。
    for _kind, _table in (("raw", raw_retires), ("unreg", unreg_receipts)):
        for _reg, _recs in _table.items():
            if len(_recs) != 1:
                errs.append("retire_%s_dup:%d" % (_kind, _reg))
            for _rec in _recs:
                if info is not None and _rec["pid"] != info["pid"]:
                    errs.append("retire_%s_pid:%d" % (_kind, _reg))
                if _rec["gen"] not in active_reg_gens:
                    errs.append("retire_%s_generation:%d"
                                % (_kind, _reg))
                elif not any(_ln < _rec["line"]
                             for _ln in active_reg_lines.get(_rec["gen"], [])):
                    errs.append("retire_%s_before_registration:%d"
                                % (_kind, _reg))
                if info is not None:
                    if _rec["line"] <= info["start_line"]:
                        errs.append("retire_%s_before_start:%d"
                                    % (_kind, _reg))
                    if _rec["line"] >= info["done_line"]:
                        errs.append("retire_%s_after_done:%d"
                                    % (_kind, _reg))
                if len(life_log) == 1 \
                        and _rec["line"] >= life_log[0][0].line_no:
                    errs.append("retire_%s_after_summary:%d"
                                % (_kind, _reg))
    if len(life_log) == 1:
        _lt = life_log[0][1]
        for _label, _pat, _reason, _key in (
                ("max", MAX_RETIRE_RE, "maxUpdates", "maxRetireReason"),
                ("dur", DUR_RETIRE_RE, "duration", "durRetireReason")):
            _m = _pat.match(_lt.get(_key) or "")
            if _m is None:
                continue
            _reg = int(_m.group(1))
            _want_del = int(_m.group(4))
            _want_gen = int(_m.group(5))
            _recs = raw_retires.get(_reg, [])
            if len(_recs) != 1:
                errs.append("retire_raw_count:%s=%d"
                            % (_label, len(_recs)))
                continue
            _rec = _recs[0]
            if _rec["kind"] != "location" or _rec["provider"] != "gps":
                errs.append("retire_raw_identity:%s" % _label)
            if _rec["gen"] != _want_gen:
                errs.append("retire_raw_gen:%s" % _label)
            if _rec["reason"] != _reason \
                    or _rec["deliveries"] != _want_del:
                errs.append("retire_raw_mismatch:%s" % _label)
            _urs = unreg_receipts.get(_reg, [])
            if len(_urs) != 1:
                errs.append("retire_unreg_count:%s=%d"
                            % (_label, len(_urs)))
            elif (_urs[0]["reason"], _urs[0]["kind"],
                  _urs[0]["provider"], _urs[0]["deliveries"],
                  _urs[0]["gen"], _urs[0]["pid"]) \
                    != (_rec["reason"], _rec["kind"],
                        _rec["provider"], _rec["deliveries"],
                        _rec["gen"], _rec["pid"]):
                errs.append("retire_unreg_mismatch:%s" % _label)

    # 受保护遥测里的同名字段必须与共享日志一致
    if diag is not None and len(diag["life"]) == 1 and life_log:
        dt = diag["life"][0][1]
        lt = life_log[0][1]
        if dt.get("run_id") != run_id:
            errs.append("lifecycle_run_id")
        for key in LIFECYCLE_COUNTS + ("durationPushes",):
            a = as_int(dt, key, errs, "lifecycle_diag", lo=0)
            b = as_int(lt, key, [], "lifecycle_log")
            if a != b:
                errs.append("lifecycle_crosscheck:%s:%s/%s" % (key, a, b))
        for key in ("maxRetireReason", "durRetireReason"):
            a = dt.get(key)
            b = lt.get(key)
            if a is None or b is None or a != b:
                errs.append("lifecycle_crosscheck:%s" % key)
        for key in LIFECYCLE_DIAG_FLAGS:
            if dt.get(key) != lt.get(key):
                errs.append("lifecycle_crosscheck_flag:%s" % key)
        for key in ("sameManagers", "replacedFixOk", "replacedWifiOk",
                    "replacedPeriodicOk", "replacedCellOk", "replacedScanOk",
                    "siblingOk", "ok"):
            if dt.get(key) != "true":
                errs.append("lifecycle_diag_%s" % key)

    # 代理取消回执：reqId + generation + cause=explicit_cancel + ok=true
    cancels = []
    delivers = []
    for pos, ev in enumerate(log_events):
        if ev.tag != "Container":
            continue
        name = event_name(ev.msg)
        if name not in ("LOC_CURRENT_CANCELLED", "LOC_CURRENT_DELIVERED"):
            continue
        t, _, terr = tokens(ev.msg)
        if terr:
            continue
        (cancels if name.endswith("CANCELLED") else delivers).append((pos, t))
    if len(cancels) != 1:
        errs.append("lifecycle_cancel_receipts=%d" % len(cancels))
    else:
        ct = cancels[0][1]
        req = as_int(ct, "reqId", errs, "cancel", lo=1)
        gen = as_int(ct, "generation", errs, "cancel", lo=1)
        if ct.get("cause") != "explicit_cancel":
            errs.append("lifecycle_cancel_cause:%s" % ct.get("cause"))
        if ct.get("provider") != "gps":
            errs.append("lifecycle_cancel_provider")
        if diag is not None and len(diag["life"]) == 1:
            dt = diag["life"][0][1]
            summary = dt.get("cancelReqId")
            want = "reqId=%s_generation=%s_cause=explicit_cancel" % (req, gen)
            if summary != want:
                errs.append("lifecycle_cancel_reqid:%s/%s" % (summary, want))
            if dt.get("clearPushThreadAlive") != "false":
                errs.append("lifecycle_clear_thread_alive")
            if dt.get("clearBefore") != dt.get("afterClear") \
                    or dt.get("afterClear") != dt.get("clearAfter"):
                errs.append("lifecycle_clear_counter")
    for _pos, t in delivers:
        if t.get("provider") != "gps":
            errs.append("lifecycle_delivery_provider")
            break
    if len(delivers) < 2:
        errs.append("lifecycle_deliveries=%d" % len(delivers))
    if cancels and delivers and cancels[0][0] >= delivers[-1][0]:
        errs.append("lifecycle_cancel_order")
    if cancels:
        creq = cancels[0][1].get("reqId")
        cgen = cancels[0][1].get("generation")
        # 取消之后到达的“兄弟”交付必须换用不同 reqId 且同代际。
        late = [(pos, t) for pos, t in delivers if pos > cancels[0][0]]
        if any(t.get("reqId") == creq for _, t in late):
            errs.append("lifecycle_sibling_same_reqid:%s" % creq)
        for pos, t in late:
            if t.get("generation") not in (None, cgen):
                errs.append("lifecycle_sibling_gen:%s/%s"
                            % (t.get("generation"), cgen))
                break
    if info is not None:
        for pos, t in delivers:
            if log_events[pos].pid != info["pid"]:
                errs.append("lifecycle_deliver_pid")
                break
        for pos, t in cancels:
            if log_events[pos].pid != info["pid"]:
                errs.append("lifecycle_cancel_pid")
                break
    sibling = [d for d in delivers
               if cancels and d[1].get("reqId") != cancels[0][1].get("reqId")]
    # GATE-11：replacement generation 必须是**实际观测到**的最高 generation
    # （本轮 lifecycle 为 4），绝不把取消时的 generation 当作唯一依据；同代
    # sibling 还必须显式 nonNull=true（省略/false 一律拒绝）。
    observed_gens = [as_int(t, "gen", [], "state") for _ev, t in states]
    replacement_gen = max([g for g in observed_gens if g is not None] or [0])
    # GATE-11：sibling 交付必须落在代理真正 installed 之后、cleanup 之前；
    # installed 之前、cleanup 之后（DONE 之前/之后）一律拒绝。整个实际观测到
    # 的 replacement generation 阶段都计入，不只 cancellation 之后。
    sib_exact = []
    if cancels and replacement_gen >= 1:
        creq = cancels[0][1].get("reqId")
        for pos, t in delivers:
            if as_int(t, "generation", [], "deliver") != replacement_gen:
                continue
            if t.get("provider") != "gps":
                continue
            if t.get("reqId") == creq:
                continue
            if t.get("nonNull") != "true":
                errs.append("lifecycle_sibling_nonnull:%s" % t.get("nonNull"))
                continue
            if info is not None:
                line_no = log_events[pos].line_no
                if line_no <= info["installed_line"]:
                    errs.append("lifecycle_sibling_before_installed")
                    continue
                if line_no >= info["order"]:
                    if line_no < info["done_line"]:
                        errs.append("lifecycle_sibling_between_cleanup_done")
                    else:
                        errs.append("lifecycle_sibling_after_done")
                    continue
            sib_exact.append((pos, t))
    if len(sib_exact) != 1:
        errs.append("lifecycle_sibling_exact:%d" % len(sib_exact))
    if info is not None and life_log:
        sd = as_int(life_log[0][1], "siblingDelivered", [], "lifecycle")
        if sd != 1:
            errs.append("lifecycle_sibling_delivered:%s" % sd)
    if not sibling:
        errs.append("lifecycle_sibling_missing")
    # diag 交付汇总必须与 logcat 实际交付一一对应（跨通道矛盾即拒绝）。
    if diag is not None and len(diag["life"]) == 1 and len(sib_exact) == 1:
        dt = diag["life"][0][1]
        sib = sib_exact[0][1]
        want = "reqId=%s_generation=%s" % (sib.get("reqId"),
                                           sib.get("generation"))
        if dt.get("deliverReqId") != want:
            errs.append("lifecycle_deliver_crosscheck:%s/%s"
                        % (dt.get("deliverReqId"), want))
    # lifecycle 阶段记录不得晚于 DONE。
    if info is not None:
        for ev in log_events:
            if ev.pid != info["pid"]:
                continue
            nm = event_name(ev.msg)
            sm = _smoke(ev)
            is_life = nm in ("LOC_STATE_CHANGED", "LOC_CURRENT_CANCELLED",
                             "LOC_CURRENT_DELIVERED", "LOC_REG_PASSTHROUGH",
                             "LOC_UNREG_PASSTHROUGH")
            if sm is not None:
                is_life = sm[0] == "lifecycle"
            if is_life and ev.line_no > info["done_order"]:
                errs.append("lifecycle_after_done:%s" % nm)
                break
    for pos, t in delivers:
        if as_int(t, "reqId", [], "deliver", lo=1) is None:
            errs.append("lifecycle_deliver_reqid")
            break
        if as_int(t, "generation", [], "deliver", lo=1) is None:
            errs.append("lifecycle_deliver_generation")
            break
    # 启用态不得出现 passthrough 注册
    regs, _unregs = _passthrough(log_events)
    if regs:
        errs.append("lifecycle_passthrough_present")
    return errs


# ---------------------------------------------------------------- CLI

def main(argv):
    ap = argparse.ArgumentParser(add_help=True)
    ap.add_argument("--mode", default="scene",
                    choices=("scene", "disabled", "lifecycle"))
    ap.add_argument("--scene")
    ap.add_argument("--run-id")
    ap.add_argument("--diag")
    ap.add_argument("--log")
    ap.add_argument("--crash")
    ap.add_argument("--epoch-anchor")
    ap.add_argument("--selftest", action="store_true")
    args = ap.parse_args(argv)
    if args.selftest:
        return run_selftest()
    if not args.log or not args.crash:
        print("usage: --mode scene|disabled|lifecycle --epoch-anchor A "
              "--diag D --log L --crash C")
        return 2
    if args.mode == "scene" and not args.scene:
        print("scene mode requires --scene")
        return 2
    if not args.epoch_anchor:
        print("FAIL epoch_anchor_missing")
        return 1
    errs = []
    anchor, aerr = _load_anchor(args.epoch_anchor)
    if aerr:
        errs.append(aerr)
    diag_events, crash_events = [], []
    if args.diag:
        diag_text, derr = _read_text(args.diag)
        if derr:
            errs.append("diag_" + derr)
        else:
            diag_events, derrs = events_from_text(diag_text, "diag")
            errs.extend(derrs)
    else:
        errs.append("diag_missing")
    log_text, lerr = _read_text(args.log)
    if lerr:
        errs.append("log_" + lerr)
        log_events = []
    else:
        # 只读一次：协议解析与崩溃扫描复用同一份文本/事件。
        log_events, lerrs = events_from_text(log_text, "log")
        errs.extend(lerrs)
    crash_text, cerr = _read_text(args.crash)
    if cerr:
        errs.append("crash_" + cerr)
    else:
        crash_events, cerrs = events_from_text(crash_text, "crash")
        errs.extend(cerrs)
    if args.mode == "scene":
        errs += parse_scene(args.scene, args.run_id, diag_events, log_events,
                            crash_events, anchor)
    elif args.mode == "disabled":
        errs += parse_disabled(args.run_id, diag_events, log_events,
                               crash_events, anchor)
    else:
        errs += parse_lifecycle(args.run_id, diag_events, log_events,
                                crash_events, anchor)
    if errs:
        for e in errs[:60]:
            print("FAIL " + e)
        print("RESULT FAIL mode=%s scene=%s errors=%d"
              % (args.mode, args.scene, len(errs)))
        return 1
    print("RESULT PASS mode=%s scene=%s" % (args.mode, args.scene))
    return 0


def _read_text(path):
    try:
        with open(path, "rb") as f:
            raw = f.read()
    except OSError as e:
        return None, "unreadable:%s" % e
    return raw.decode("utf-8", "replace"), None


# ---------------------------------------------------------------- 纯内存自测

def _nmea(body):
    cs = 0
    for ch in body:
        cs ^= ord(ch) & 0xFF
    return "$%s*%02X" % (body, cs)


def _corrupt(sentence):
    body = sentence[1:sentence.rindex("*")]
    cs = 0
    for ch in body:
        cs ^= ord(ch) & 0xFF
    return "$%s*%02X" % (body, cs ^ 0xFF)


def _refresh_checksum(sentence):
    star = sentence.rfind("*")
    if star < 0:
        return sentence
    return _nmea(sentence[1:star])


def _coord(value, width, axis="lat"):
    if axis == "lat":
        hemi = "N" if value >= 0 else "S"
    else:
        hemi = "E" if value >= 0 else "W"
    a = abs(value)
    deg = int(a)
    minute = (a - deg) * 60.0
    return "%0*d%07.4f" % (width, deg, minute), hemi


def _nmea_time(epoch_ms):
    tod = tod_of(epoch_ms)
    hh, mm = tod // 3_600_000, (tod % 3_600_000) // 60_000
    ss, cs = (tod % 60_000) // 1000, (tod % 1000) // 10
    return "%02d%02d%02d.%02d" % (hh, mm, ss, cs)


def _nmea_date(epoch_ms):
    d = utc_date_of(epoch_ms)
    return d.strftime("%d%m%y") if d else "051226"


def _gga_line(epoch_ms, lat, lon, msl, geoid, sats):
    la, lh = _coord(lat, 2, "lat")
    lo, oh = _coord(lon, 3, "lon")
    body = ("GPGGA,%s,%s,%s,%s,%s,1,%02d,1.0,%.1f,M,%.1f,M,,"
            % (_nmea_time(epoch_ms), la, lh, lo, oh, sats, msl, geoid))
    return _nmea(body)


def _rmc_line(epoch_ms, lat, lon, speed, course, status="A"):
    la, lh = _coord(lat, 2, "lat")
    lo, oh = _coord(lon, 3, "lon")
    body = ("GPRMC,%s,%s,%s,%s,%s,%s,%.3f,%.1f,%s,,,A"
            % (_nmea_time(epoch_ms), status, la, lh, lo, oh,
               speed * 1.9438444924406, course, _nmea_date(epoch_ms)))
    return _nmea(body)


def _vtg_line(speed, course):
    body = ("GPVTG,%.1f,T,,M,%.3f,N,%.3f,K,A"
            % (course, speed * 1.9438444924406, speed * 3.6))
    return _nmea(body)


def _gsa_line(prns):
    slots = ["%02d" % p for p in prns] + [""] * (12 - len(prns))
    return _nmea("GPGSA,A,3," + ",".join(slots) + ",1.8,1.0,1.4")


def _gsv_line(frame, total, declared, chunk):
    body = "GPGSV,%d,%d,%02d" % (total, frame, declared)
    for prn, elev, azim, cn0 in chunk:
        body += ",%02d,%.0f,%.0f,%.0f" % (prn, elev, azim, cn0)
    return _nmea(body)


class Synth(object):
    START_TOD = 10 * 3600 * 1000
    BASE_WALL = int(datetime.datetime(
        2026, 12, 5, 10, 0, 0, tzinfo=datetime.timezone.utc).timestamp() * 1000)
    BASE_BOOT = 900_000_000_000
    HOST_PID = 4100
    DIAG_PID = 4000
    ROLE_PID = {"main": 5100, "remote": 5200, "guest2": 5300}

    def __init__(self, scene="coherent", run_id=None):
        self.scene = scene
        self.run_id = run_id or ("loc-20261205-100000-" + scene)
        self.diag = []
        self.log = []
        self.tod = self.START_TOD + 100
        self.roles = SCENE_ROLES[scene]
        self.dual = scene == "coherent"
        self.samples = {}
        self.snapshot = None
        self._build()

    # -- 时间 / 行格式
    def _stamp(self, tod):
        epoch = self.BASE_WALL + (tod - self.START_TOD)
        dt = datetime.datetime.fromtimestamp(epoch / 1000.0,
                                             datetime.timezone.utc)
        return dt.strftime("%m-%d %H:%M:%S.") + "%03d" % (epoch % 1000)

    def _h(self, tod, pid, tid, tag, msg):
        return "%s  %5d  %5d I %s: %s" % (
            self._stamp(tod), pid, tid, tag, msg)

    def _d(self, msg):
        self.tod += 2
        self.diag.append(self._h(self.tod, self.DIAG_PID, self.DIAG_PID + 1,
                                 "Container", msg))

    def _l(self, msg, role=None, level="I", pid=None):
        self.tod += 1
        if pid is None:
            pid = self.ROLE_PID[role] if role else self.HOST_PID
        tag = "GuestApp" if role else "Container"
        self.log.append("%s  %5d  %5d %s %s: %s" % (
            self._stamp(self.tod), pid, pid + 1, level, tag, msg))

    def _wall(self, offset_ms):
        return self.BASE_WALL + offset_ms

    def _locel(self, wall, seq=0):
        return self.BASE_BOOT + (wall - self.BASE_WALL) * 1_000_000 \
            + seq * 1000

    def _boot(self, wall, seq=0):
        return self._locel(wall, seq) + 1_000_000

    def _ell(self, role):
        return BASE[role]["geoid"] + self._msl(role)

    def _msl(self, role):
        return 8.5 if role == "guest2" else 43.3

    # -- 组装
    def _build(self):
        rid, sc = self.run_id, self.scene
        self._l("DIAG_GATE_ONCREATE process=com.elegy.container:hs pid=%d "
                "uid=10440" % self.DIAG_PID, pid=self.DIAG_PID)
        self._l("LOC_SCENE_START run_id=%s scene=%s pid=%d"
                % (rid, sc, self.HOST_PID))
        self._l("LOC_SUMMARY_START run_id=%s scene=%s dual=%s fault=%s"
                % (rid, sc, "true" if self.dual else "false", SCENE_FAULT[sc]))
        self._d("LOC_HOST_START run_id=%s scene=%s dual=%s fault=%s"
                % (rid, sc, "true" if self.dual else "false", SCENE_FAULT[sc]))
        for i, role in enumerate(self.roles):
            self._d("LOC_HOST run_id=%s scene=%s role=%s pkg=%s pid=%d slot=%d "
                    "generation=1 process=%s"
                    % (rid, sc, role, ROLE_PKG[role], self.ROLE_PID[role], i,
                       ROLE_PROCESS[role]))
            self._l("LOC_SUMMARY_SLOT run_id=%s scene=%s role=%s pkg=%s pid=%d "
                    "slot=%d generation=1"
                    % (rid, sc, role, ROLE_PKG[role], self.ROLE_PID[role], i))
            self._push(role, active=True, gen=1)
        self._build_role_data()
        self._guest_lines("main")
        for role in self.roles:
            if role != "main":
                self._guest_lines(role)
        hs = self.snapshot
        self._d("LOC_HOST_SNAPSHOT run_id=%s scene=%s role=main pid=%d slot=0 "
                "generation=1 elapsedNanos=%d lat=%.8f lon=%.8f alt=%.3f "
                "locTimeMs=%d acc=%.3f seq=1 source=snapshot"
                % (rid, sc, self.ROLE_PID["main"], hs["elapsed"], hs["lat"],
                   hs["lon"], hs["alt"], hs["time"], hs["acc"]))
        self._l("LOC_SUMMARY_SNAPSHOT run_id=%s scene=%s role=main pid=%d "
                "slot=0 generation=1 ok=true"
                % (rid, sc, self.ROLE_PID["main"]))
        self._d("LOC_HOST_RESULT run_id=%s scene=%s %s"
                % (rid, sc, self._result_text()))
        self._l("LOC_SUMMARY_RESULT run_id=%s scene=%s %s"
                % (rid, sc, self._result_text()))
        for pkg in SCENE_CLEANUP[sc]:
            pkg_roles = [r for r in self.roles if ROLE_PKG[r] == pkg]
            ver = self._version(pkg_roles[0]) + 100000
            # 权威清理回执（RegistryProvider.clearLocationProfile）。
            self._l("LOC_PROFILE_CLEAR pkg=%s enabled=false gen=2 "
                    "registryVersion=%d profileHash=09e08dfc386c "
                    "faultMask=1 found=true" % (pkg, ver),
                    pid=self.DIAG_PID)
            for role in pkg_roles:
                self._push(role, active=False, gen=2)
            self._d("LOC_HOST_CLEANUP run_id=%s scene=%s pkg=%s ok=true "
                    "existed=true targets=%d expected=%d"
                    % (rid, sc, pkg, len(pkg_roles), len(pkg_roles)))
            self._l("LOC_SUMMARY_CLEANUP run_id=%s scene=%s pkg=%s ok=true "
                    "targets=%d expected=%d"
                    % (rid, sc, pkg, len(pkg_roles), len(pkg_roles)))
        self._d("LOC_HOST_DONE run_id=%s scene=%s ok=true cleanupOk=true "
                "diagOk=true" % (rid, sc))
        self._l("LOC_SUMMARY_DONE run_id=%s scene=%s ok=true cleanupOk=true"
                % (rid, sc))
        self.tod = self.START_TOD + 20_000
        self._l("LOC_SCENE_END run_id=%s scene=%s ok=true" % (rid, sc))

    def _version(self, role):
        return 1796445569008000 if ROLE_PKG[role] == "com.elegy.guestapp2" \
            else 1796445569000000

    def _push(self, role, active, gen):
        pkg = ROLE_PKG[role]
        ver = self._version(role) + (0 if active else 100000)
        self._l("LOC_PROFILE_PUSH process=%s pkg=%s found=%s enabled=%s "
                "gen=%d registryVersion=%d pendingVersion=%d "
                "publishedVersion=%d appliedVersion=%d appliedActive=%s "
                "profileHash=%s faultMask=%d changed=%s applied=true "
                "teardownOk=%s"
                % (ROLE_PROCESS[role], pkg,
                   "true" if active else "false",
                   "true" if active else "false", gen, ver, ver, ver, ver,
                   "true" if active else "false",
                   "09e08dfc386c" if active else "none",
                   1 if active else 0,
                   "false" if active else "true",
                   "false" if active else "true"),
                pid=self.ROLE_PID[role])

    def _sample(self, role, source, req, seq, wall, lat, lon, acc,
                mock=False):
        common = ("run_id=%s scene=%s role=%s pid=%d pkg=%s"
                  % (self.run_id, self.scene, role, self.ROLE_PID[role],
                     ROLE_PKG[role]))
        ell = self._ell(role)
        msl = self._msl(role)
        locel = self._locel(wall, seq)
        boot = locel + 1_000_000
        return ("LOC_SAMPLE %s source=%s reqProvider=%s retProvider=%s seq=%d "
                "wallMs=%d bootNs=%d locTimeMs=%d locElapsedNs=%d lat=%.8f "
                "lon=%.8f alt=%.3f hasMslAlt=true mslAlt=%.3f acc=%.3f "
                "speed=1.3500 bearing=42.00 isMock=%s "
                "isFromMockProvider=false extraMock=false"
                % (common, source, req, req, seq, wall, boot, wall, locel,
                   lat, lon, ell, msl, acc,
                   "true" if mock else "false"))

    def _build_role_data(self):
        for role in self.roles:
            base = BASE[role]
            items = []
            seq = 0
            specs = [("last", "gps", 0, 0.0, 0.0, 4.2),
                     ("last", "fused", 10, 0.000004, 0.000005, 4.3),
                     ("last", "network", 20, -0.000006, -0.000004, 16.0),
                     ("last", "passive", 30, 0.000002, 0.000003, 4.4),
                     ("current", "gps", 1000, 0.000001, 0.000001, 4.2),
                     ("current", "fused", 1010, 0.000003, 0.000004, 4.3)]
            for k in range(1, _listener_sample_count(self.scene) + 1):
                specs.append(("listener", "gps", 1000 + k * 1000,
                              0.00001 * k, 0.000013 * k, 4.2))
            for source, req, off, dlat, dlon, acc in specs:
                seq += 1
                lat, lon = base["lat"] + dlat, base["lon"] + dlon
                if self.scene == "neg_divergent_provider" \
                        and source == "last" and req == "network":
                    lat += 0.45
                # 引擎契约 VirtualLocationEngine.jumpFor：reg.samples 从 1 起，
                # sampleIndex>=2 即第 2、3 个 listener 回调全部叠加 11 km 突变，
                # 因此大跳变严格发生在 callback 1 -> 2 且 callback 3 保持偏移。
                if self.scene == "neg_jump" and source == "listener" \
                        and off >= 3000:
                    lat += 0.1
                mock = self.scene == "neg_mock_flag" and seq == 1
                items.append(dict(seq=seq, source=source, req=req,
                                  wall=self._wall(off), lat=lat, lon=lon,
                                  acc=acc, line=self._sample(
                                      role, source, req, seq, self._wall(off),
                                      lat, lon, acc, mock)))
            self.samples[role] = items
            if role == "main":
                g = [x for x in items if x["source"] == "last"
                     and x["req"] == "gps"][0]
                self.snapshot = dict(lat=g["lat"], lon=g["lon"],
                                     alt=self._ell("main"),
                                     elapsed=self._locel(g["wall"], g["seq"]),
                                     time=g["wall"], acc=4.2)

    def _guest_lines(self, role):
        rid, sc = self.run_id, self.scene
        pid = self.ROLE_PID[role]
        pkg = ROLE_PKG[role]
        common = "run_id=%s scene=%s role=%s pid=%d pkg=%s" % (rid, sc, role,
                                                                pid, pkg)
        if role == "main":
            hs = self.snapshot
            self._d("LOC_SNAPSHOT %s slot=0 gen=1 ok=true lat=%.8f lon=%.8f "
                    "alt=%.3f elapsedNanos=%d locTimeMs=%d acc=%.3f seq=1 "
                    "source=snapshot"
                    % (common, hs["lat"], hs["lon"], hs["alt"], hs["elapsed"],
                       hs["time"], hs["acc"]))
        for s in self.samples[role]:
            self._d(s["line"])
        bad = sc == "neg_bad_nmea_checksum"
        updates = _listener_sample_count(sc)
        nseq = 0
        for k in range(1, updates + 1):
            wall = self._wall(1000 + k * 1000)
            base = BASE[role]
            gga = _gga_line(wall, base["lat"] + 0.00001 * k,
                            base["lon"] + 0.000013 * k, self._msl(role),
                            BASE[role]["geoid"], 8)
            rmc = _rmc_line(wall, base["lat"] + 0.00001 * k,
                            base["lon"] + 0.000013 * k, 1.35, 42.0)
            entries = [gga, rmc, _gsa_line([p[0] for p in GPS_SV]),
                       _gsv_line(1, 2, 8, GPS_SV[:4]),
                       _gsv_line(2, 2, 8, GPS_SV[4:]), _vtg_line(1.35, 42.0)]
            for sent in entries:
                if bad:
                    sent = _corrupt(sent)
                nseq += 1
                self._d("LOC_NMEA_RAW %s seq=%d cbTimeMs=%d sentence=%s"
                        % (common, nseq, wall, sent))
        for k in range(1, 5):
            wall = self._wall(1000 * (k + (1 if updates == 4 else 0)))
            boot = self._boot(wall, 9) + 5_000_000
            self._d("LOC_GNSS_CYCLE %s cbSeq=%d recvWallMs=%d recvBootNs=%d "
                    "count=12 gps=8 used=8" % (common, k, wall, boot))
            for con, arr, carrier in ((1, GPS_SV, CARRIER[1]),
                                      (5, BDS_SV, CARRIER[5]),
                                      (3, GLO_SV, CARRIER[3])):
                for idx, (sv, elev, azim, cn0) in enumerate(arr):
                    shown = shift_svid(con, sv) \
                        if sc == "neg_gnss_cell_mismatch" and role == "main" else sv
                    cf = carrier if con != 3 or idx == 0 else GLO_CARRIER_2
                    self._d("LOC_GNSS_SAT %s cbSeq=%d recvWallMs=%d "
                            "recvBootNs=%d constellation=%d svid=%d "
                            "usedInFix=%s cn0=%.2f elev=%.2f azim=%.2f "
                            "hasCarrierFreq=true carrierFreqHz=%.1f"
                            % (common, k, wall, boot, con, shown,
                               "true" if con == 1 else "false", cn0, elev,
                               azim, cf))
        cell, wifi = _radio_expected(sc, role)
        cb = self._boot(self._wall(8000), 30)
        self._d("LOC_CELL_RAW %s mcc=%d mnc=%d tac=%d ci=%d pci=%d earfcn=%d "
                "rsrp=%d timestampNs=%d bootNs=%d"
                % (common, cell["mcc"], cell["mnc"], cell["tac"], cell["ci"],
                   cell["pci"], cell["earfcn"], cell["rsrp"], cb - 100_000_000,
                   cb))
        quoted = '"' + wifi["ssid"] + '"'
        aps = [(wifi["ssid"], wifi["bssid"], wifi["freq"], wifi["rssi"])] \
            + list(wifi["neighbors"])
        first_ts = cb // 1000 - 50_000
        # 与真实探针一致：先输出全部 LOC_WIFI_RAW（扫描结果），再输出绑定后的
        # LOC_WIFI_CONN；绑定用的 scanSeq 指向第 1 个 AP。
        for i, (ssid, bssid, freq, rssi) in enumerate(aps, 1):
            self._d("LOC_WIFI_RAW %s seq=%d ssidHex=%s bssid=%s freq=%d "
                    "rssi=%d timestampUs=%d bootNs=%d ageUs=50000"
                    % (common, i, ssid.encode("utf-8").hex(), bssid, freq,
                       rssi, first_ts, cb))
        self._d("LOC_WIFI_CONN %s ssidHex=%s bssid=%s freq=%d rssi=%d "
                "scanSeq=1 scanTimestampUs=%d scanAgeUs=50000 bootNs=%d"
                % (common, quoted.encode("utf-8").hex(), wifi["bssid"],
                   wifi["freq"], wifi["rssi"], first_ts, cb + 1000))
        if role == "main":
            g = [x for x in self.samples[role] if x["source"] == "last"
                 and x["req"] == "gps"][0]
            self._d("LOC_MAIN_REF %s lat=%.8f lon=%.8f alt=%.3f "
                    "elapsedNanos=%d wallMs=%d seq=%d"
                    % (common, g["lat"], g["lon"], self._ell("main"),
                       self._locel(g["wall"], g["seq"]), g["wall"], g["seq"]))
        else:
            g = [x for x in self.samples[role] if x["source"] == "last"
                 and x["req"] == "gps"][0]
            own_el = self._locel(g["wall"], g["seq"])
            peer = self.snapshot
            dist = distance_m(g["lat"], g["lon"], peer["lat"], peer["lon"])
            dt = abs(own_el - peer["elapsed"]) // 1_000_000
            marker = "DUAL_GUEST_LOC_ISOLATED" if role == "guest2" \
                else "REMOTE_LOC_COHERENT"
            note = "different_city" if role == "guest2" else "near_main"
            self._d("%s %s diag=true ok=true distMeters=%.3f dtMs=%d note=%s "
                    "ownLat=%.8f ownLon=%.8f ownElapsedNs=%d peerLat=%.8f "
                    "peerLon=%.8f peerElapsedNs=%d"
                    % (marker, common, dist, dt, note, g["lat"], g["lon"],
                       own_el, peer["lat"], peer["lon"], peer["elapsed"]))
            self._l("%s %s diag=true" % (marker, common), role)
        samples = len(self.samples[role])
        invalid = nseq if bad else 0
        self._l("LOC_COLLECT %s samples=%d updates=%d nmea=%d gnssCycles=4 "
                "diag=true" % (common, samples, updates, nseq), role)
        self._l("LOC_NMEA %s types=5 lines=%d invalid=%d"
                % (common, nseq, invalid), role)
        elig = dict(L01=samples, L02=samples, L03=6, L04=3, L05=updates - 1,
                    L06=updates, L07=nseq, L08=3 * updates + 4)
        target = NEG_TARGET.get(sc)
        for rule in RULES:
            st = "HIT" if (target == rule and role == "main") else "CLEAR"
            self._l("LOC_PROBE %s %s state=%s eligible=%d note=ok"
                    % (common, rule, st, elig[rule]), role)
        self._l("LOC_PROBE %s DONE ok=true" % common, role)

    def _result_text(self):
        target = NEG_TARGET.get(self.scene)
        parts = []
        for role in ("main", "remote", "guest2"):
            if role not in self.roles:
                parts.append(role + "=null")
                continue
            states = []
            for rule in RULES:
                st = "HIT" if (target == rule and role == "main") else "CLEAR"
                states.append("%s=%s" % (rule, st))
            parts.append("%s=ok=true,%s" % (role, ",".join(states)))
        return " ".join(parts)

    def crash_receipt(self, kind, pid=5100):
        """生成真实 threadtime 崩溃/无害日志行（供崩溃与隐私自测）。"""
        stamp = self._stamp(self.START_TOD + 5000)
        if kind == "tombstone":
            msg = "*** *** *** *** *** *** *** *** *** *** *** ***"
            return "%s  %5d  %5d F DEBUG   : %s" % (stamp, pid, pid, msg)
        if kind == "fatal":
            return "%s  %5d  %5d E AndroidRuntime: FATAL EXCEPTION: main" \
                % (stamp, pid, pid)
        if kind == "signal":
            return "%s  %5d  %5d F libc    : Fatal signal 11 (SIGSEGV), " \
                   "code 1" % (stamp, pid, pid)
        if kind == "anr":
            return "%s  %5d  %5d E ActivityManager: ANR in " \
                   "com.elegy.container" % (stamp, 1891, 1891)
        if kind == "sigbus_info":
            return "%s  %5d  %5d I libc    : SIGBUS handler registered" \
                % (stamp, pid, pid)
        if kind == "anr_counter":
            return "%s  %5d  %5d I ActivityManager: ANR counter reset to 0" \
                % (stamp, 1891, 1891)
        raise KeyError(kind)


class ProxySynth(object):
    START_TOD = 10 * 3600 * 1000
    BASE_WALL = Synth.BASE_WALL
    PID = 6000
    DIAG_PID = 4000

    def __init__(self, mode, run_id=None):
        self.mode = mode
        self.run_id = run_id or ("loc-20261205-100000-" + mode)
        self.diag = []
        self.log = []
        self.tod = self.START_TOD + 100
        self._build()

    def _stamp(self, tod):
        epoch = self.BASE_WALL + (tod - self.START_TOD)
        dt = datetime.datetime.fromtimestamp(epoch / 1000.0,
                                             datetime.timezone.utc)
        return dt.strftime("%m-%d %H:%M:%S.") + "%03d" % (epoch % 1000)

    def _d(self, msg):
        self.tod += 2
        self.diag.append("%s  %5d  %5d I Container: %s"
                         % (self._stamp(self.tod), self.DIAG_PID,
                            self.DIAG_PID + 1, msg))

    def _l(self, msg, pid=None):
        self.tod += 1
        pid = self.PID if pid is None else pid
        self.log.append("%s  %5d  %5d I Container: %s"
                        % (self._stamp(self.tod), pid, pid + 1, msg))

    def cleanup_tokens(self):
        if self.mode == "disabled":
            return ("pushThreadAlive=false locationPushes=0 gnssPushes=1 "
                    "nmeaPushes=21 beforeRemove=0 afterRemove=0 afterDrain=0 "
                    "gnssAfterUnreg=1 nmeaAfterUnreg=21 gnssAfterDrain=1 "
                    "nmeaAfterDrain=21 streamsStable=true disabledSilent=true "
                    "noException=true drainOk=true cancelOk=true")
        return ("pushThreadAlive=false locationPushes=3 gnssPushes=1 "
                "nmeaPushes=18 beforeRemove=3 afterRemove=3 afterDrain=3 "
                "gnssAfterUnreg=1 nmeaAfterUnreg=18 gnssAfterDrain=1 "
                "nmeaAfterDrain=18 streamsStable=true disabledSilent=true "
                "noException=true drainOk=true cancelOk=true")

    def _build(self):
        rid = self.run_id
        disabled = self.mode == "disabled"
        self._l("DIAG_GATE_ONCREATE process=com.elegy.container:hs pid=%d "
                "uid=10440" % self.DIAG_PID, pid=self.DIAG_PID)
        if disabled:
            body = self.cleanup_tokens()
            self._d("LOC_PROXY_CLEANUP run_id=%s disabled=true %s ok=true"
                    % (rid, body))
            self._l("SMOKE LOC_PROXY start run_id=%s pid=%d disabled=true "
                    "diag=true" % (rid, self.PID))
            self._l("SMOKE LOC_PROXY registry clearDenied=true "
                    "clearErr=%s mode=disabled run_id=%s"
                    % (DENY_CLEAR, rid))
            self._l("SMOKE LOC_PROXY installed pkg=com.elegy.locprobe "
                    "mode=disabled run_id=%s pid=%d" % (rid, self.PID))
            self._l("LOC_STATE_CHANGED active=false gen=0 regs=0 "
                    "migratedOk=true")
            for kind in ("location", "gnss", "nmea"):
                self._l("LOC_REG_PASSTHROUGH kind=%s cb=android.location.X"
                        % kind)
                self._l("LOC_STATE_CHANGED active=false gen=0 regs=1 "
                        "migratedOk=true")
                self._l("LOC_UNREG_PASSTHROUGH kind=%s cb=android.location.X "
                        "count=1" % kind)
                self._l("LOC_STATE_CHANGED active=false gen=0 regs=0 "
                        "migratedOk=true")
            self._l("SMOKE LOC_PROXY cleanup %s ok=true run_id=%s pid=%d"
                    % (body, rid, self.PID))
            self._l("SMOKE LOC_PROXY done sdk=36 run_id=%s pid=%d ok=true"
                    % (rid, self.PID))
        else:
            life = ("enabledPushes=2 clearBefore=2 afterClear=2 clearAfter=2 "
                    "clearPushThreadAlive=false afterReenable=4 afterReplace=5 "
                    "sameManagers=true replacedFixOk=true replacedWifiOk=true "
                    "cancelDelivered=0 siblingDelivered=1 siblingOk=true "
                    "budgetPushes=2 durationPushes=2 "
                    "replacedPeriodicOk=true replacedCellOk=true "
                    "replacedScanOk=true "
                    "maxRetireReason=regId_101_kind_location_provider_gps_"
                    "reason_maxUpdates_deliveries_2_gen_4 "
                    "durRetireReason=regId_102_kind_location_provider_gps_"
                    "reason_duration_deliveries_2_gen_4 "
                    "ok=true clearSilent=true cancelOk=true "
                    "budgetOk=true durationOk=true cancelAOk=true "
                    "cancelBOk=true unregOk=true drainOk=true "
                    "noException=true teardownOk=true")
            self._d("LOC_PROXY_LIFECYCLE run_id=%s %s "
                    "cancelReqId=reqId=3_generation=4_cause=explicit_cancel "
                    "deliverReqId=reqId=2_generation=4" % (rid, life))
            self._d("LOC_PROXY_CLEANUP run_id=%s disabled=false %s ok=true"
                    % (rid, self.cleanup_tokens()))
            self._l("SMOKE LOC_PROXY start run_id=%s pid=%d disabled=false "
                    "diag=true" % (rid, self.PID))
            self._l("SMOKE LOC_PROXY registry setDenied=true "
                    "setErr=%s readEmpty=true "
                    "scope=unbound run_id=%s" % (DENY_SET, rid))
            self._l("SMOKE LOC_PROXY installed pkg=com.elegy.locprobe "
                    "mode=enabled run_id=%s pid=%d" % (rid, self.PID))
            self._l("LOC_CURRENT_DELIVERED provider=gps reqId=1 generation=1 "
                    "nonNull=true")
            for active, gen, regs in ((True, 1, 0), (False, 2, 1),
                                      (True, 3, 1), (True, 4, 1)):
                self._l("LOC_STATE_CHANGED active=%s gen=%d regs=%d"
                        % ("true" if active else "false", gen, regs))
            self._l("LOC_CURRENT_CANCELLED provider=gps reqId=3 "
                    "generation=4 cause=explicit_cancel")
            self._l("LOC_CURRENT_DELIVERED provider=gps reqId=2 generation=4 "
                    "nonNull=true")
            self._l("LOC_RETIRE_RAW regId=101 reason=maxUpdates deliveries=2 "
                    "gen=4 kind=location provider=gps")
            self._l("LOC_UNREG regId=101 reason=maxUpdates deliveries=2 "
                    "gen=4 kind=location provider=gps")
            self._l("LOC_RETIRE_RAW regId=102 reason=duration deliveries=2 "
                    "gen=4 kind=location provider=gps")
            self._l("LOC_UNREG regId=102 reason=duration deliveries=2 "
                    "gen=4 kind=location provider=gps")
            self._l("SMOKE LOC_PROXY lifecycle run_id=%s pid=%d %s"
                    % (rid, self.PID, life))
            self._l("SMOKE LOC_PROXY cleanup %s ok=true run_id=%s pid=%d"
                    % (self.cleanup_tokens(), rid, self.PID))
            self._l("SMOKE LOC_PROXY done sdk=36 run_id=%s pid=%d ok=true"
                    % (rid, self.PID))


def _events(lines, src):
    return events_from_text("\n".join(lines) + "\n", src)


def _map_sentences(lines, fn):
    out = []
    for ln in lines:
        if " sentence=$" in ln:
            prefix, sent = ln.split("sentence=", 1)
            out.append(prefix + "sentence=" + fn(sent))
        else:
            out.append(ln)
    return out


def _refresh_sentences(lines):
    return _map_sentences(lines, _refresh_checksum)


def _add_to_field(lines, needle, field, delta):
    out = []
    pat = re.compile(r"(?<![A-Za-z0-9_])%s=(-?[0-9]+)" % re.escape(field))
    for ln in lines:
        if "LOC_SAMPLE" in ln and needle in ln:
            ln = pat.sub(lambda m: "%s=%d" % (field, int(m.group(1)) + delta),
                         ln, count=1)
        out.append(ln)
    return out


def _replace_in_first(lines, needle, old, new):
    out = []
    done = False
    for ln in lines:
        if not done and needle in ln and old in ln:
            out.append(ln.replace(old, new, 1))
            done = True
        else:
            out.append(ln)
    return out


def _drop_first(lines, needle):
    out = []
    done = False
    for ln in lines:
        if not done and needle in ln:
            done = True
            continue
        out.append(ln)
    return out


def _shift_gga_rmc_time(lines, delta_ms):
    """同时平移 GGA 与 RMC 的 UTC 时刻（模拟“两者一起漂移”）。"""
    out = []
    for ln in lines:
        if "sentence=$GPGGA," not in ln and "sentence=$GPRMC," not in ln:
            out.append(ln)
            continue
        prefix, sent = ln.split("sentence=", 1)
        star = sent.rindex("*")
        suffix = sent[star + 3:]
        body = sent[1:star]
        parts = body.split(",")
        tod = parts[1]
        if len(tod) < 6:
            out.append(ln)
            continue
        total = (int(tod[0:2]) * 3600 + int(tod[2:4]) * 60
                 + float(tod[4:]) + delta_ms / 1000.0) % 86400.0
        parts[1] = "%02d%02d%05.2f" % (int(total // 3600),
                                       int(total % 3600 // 60), total % 60)
        out.append(prefix + "sentence=" + _nmea(",".join(parts)) + suffix)
    return out


def _shift_rmc_time(lines, delta_ms):
    out = []
    for ln in lines:
        if "sentence=$GPRMC," not in ln:
            out.append(ln)
            continue
        prefix, sent = ln.split("sentence=", 1)
        star = sent.rindex("*")
        suffix = sent[star + 3:]
        body = sent[1:star]
        parts = body.split(",")
        tod = parts[1]
        if len(tod) < 6:
            out.append(ln)
            continue
        total = (int(tod[0:2]) * 3600 + int(tod[2:4]) * 60
                 + float(tod[4:]) + delta_ms / 1000.0) % 86400.0
        parts[1] = "%02d%02d%05.2f" % (int(total // 3600),
                                       int(total % 3600 // 60), total % 60)
        out.append(prefix + "sentence=" + _nmea(",".join(parts)) + suffix)
    return out


def _shift_header_time(lines, needle, delta_ms):
    pat = re.compile(r"^([0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\."
                     r"([0-9]{3}))")
    out = []
    for ln in lines:
        if needle not in ln:
            out.append(ln)
            continue
        m = pat.match(ln)
        if not m:
            out.append(ln)
            continue
        # P1-17：显式年份，绝不使用无年份 strptime（3.13+ DeprecationWarning）。
        base = m.group(1)[:14]
        dt = datetime.datetime(2026, int(base[0:2]), int(base[3:5]),
                               int(base[6:8]), int(base[9:11]),
                               int(base[12:14]))
        epoch = (dt + datetime.timedelta(milliseconds=int(m.group(2))
                                         + delta_ms))
        out.append(epoch.strftime("%m-%d %H:%M:%S.")
                   + "%03d" % (epoch.microsecond // 1000) + ln[18:])
    return out


def _replace_first(lines, old, new):
    out = []
    done = False
    for ln in lines:
        if not done and old in ln:
            out.append(ln.replace(old, new, 1))
            done = True
        else:
            out.append(ln)
    return out


def _replace_in(lines, needle, old, new):
    return [ln.replace(old, new, 1) if needle in ln else ln for ln in lines]


def _replace_all(lines, old, new):
    return [ln.replace(old, new) for ln in lines]


def _drop(lines, needle):
    return [ln for ln in lines if needle not in ln]


def _dup(lines, needle):
    out = []
    for ln in lines:
        out.append(ln)
        if needle in ln:
            out.append(ln)
    return out


def _move_after(lines, needle, anchor):
    """把含 needle 的行整体移动到含 anchor 的行之后。"""
    moved = [ln for ln in lines if needle in ln]
    rest = [ln for ln in lines if needle not in ln]
    out = []
    for ln in rest:
        out.append(ln)
        if anchor in ln:
            out.extend(moved)
    return out


def _shift_sample_lat(lines, needle, delta):
    out = []
    for ln in lines:
        if "LOC_SAMPLE" in ln and needle in ln:
            m = re.search(r" lat=(-?[0-9.]+)", ln)
            if m:
                ln = ln[:m.start()] + " lat=%.8f" % (float(m.group(1)) + delta) \
                    + ln[m.end():]
        out.append(ln)
    return out


def _set_field_in_line(lines, needle, field, value):
    out = []
    pat = re.compile(r"(?<![A-Za-z0-9_])%s=[^ \t]+" % re.escape(field))
    for ln in lines:
        if needle in ln:
            ln = pat.sub("%s=%s" % (field, value), ln, count=1)
        out.append(ln)
    return out


def _bump_nth_cb(lines, nth, delta):
    n = 0
    out = []
    for ln in lines:
        if "LOC_NMEA_RAW" in ln:
            m = re.search(r"cbTimeMs=([0-9]+)", ln)
            if m:
                n += 1
                if n == nth:
                    ln = ln[:m.start()] + "cbTimeMs=%d" % (
                        int(m.group(1)) + delta) + ln[m.end():]
        out.append(ln)
    return out


def _swap_first_lines(lines, a, b):
    ia = ib = None
    for i, ln in enumerate(lines):
        if ia is None and a in ln:
            ia = i
        elif ib is None and b in ln:
            ib = i
    if ia is None or ib is None:
        return lines
    out = list(lines)
    out[ia], out[ib] = out[ib], out[ia]
    return out


def _swap_cycle_lines(lines):
    """交换前两条 LOC_GNSS_CYCLE 行（保留各自 wall/boot），制造乱序。"""
    idx = [i for i, ln in enumerate(lines) if "LOC_GNSS_CYCLE" in ln]
    if len(idx) < 2:
        return lines
    out = list(lines)
    out[idx[0]], out[idx[1]] = out[idx[1]], out[idx[0]]
    return out


def _wifi_raw_boot_offset_from_conn(lines, delta_ns):
    """把所有 LOC_WIFI_RAW 的 bootNs 设为 CONN bootNs + delta_ns。"""
    conn_boot = None
    for ln in lines:
        if "LOC_WIFI_CONN" in ln:
            m = re.search(r"bootNs=([0-9]+)", ln)
            if m:
                conn_boot = int(m.group(1))
    if conn_boot is None:
        return lines
    out = []
    for ln in lines:
        if "LOC_WIFI_RAW" in ln:
            ln = re.sub(r"bootNs=[0-9]+", "bootNs=%d" % (conn_boot + delta_ns),
                        ln, count=1)
        out.append(ln)
    return out


def _cell_boot_plus(lines, delta_ns):
    out = []
    for ln in lines:
        if "LOC_CELL_RAW" in ln:
            ln = re.sub(r"bootNs=([0-9]+)",
                        lambda m: "bootNs=%d" % (int(m.group(1)) + delta_ns), ln)
        out.append(ln)
    return out


def _append_gsv_sat(s):
    star = s.rfind("*")
    if star < 0 or not s.startswith("$GPGSV,2,1,"):
        return s
    return _nmea(s[1:star] + ",13,46,279,33")


def _swap_gsv_bodies(lines):
    """交换前两页 GPGSV 的**页体**，保留各自页头（total/frame/declared）。"""
    idx = [i for i, ln in enumerate(lines) if "sentence=$GPGSV," in ln]
    if len(idx) < 2:
        return lines

    def parts_of(ln):
        prefix, sent = ln.split("sentence=", 1)
        star = sent.rindex("*")
        body = sent[1:star].split(",")
        return prefix, sent[star + 3:], body[:4], body[4:]

    a = parts_of(lines[idx[0]])
    b = parts_of(lines[idx[1]])
    out = list(lines)
    out[idx[0]] = a[0] + "sentence=" + _nmea(",".join(a[2] + b[3])) + a[1]
    out[idx[1]] = b[0] + "sentence=" + _nmea(",".join(b[2] + a[3])) + b[1]
    return out


def _xor_sentences(lines, mask):
    """把全部 NMEA 语句重算正确校验和后再 XOR mask（模拟错误的故障掩码）。"""
    def fix(sent):
        star = sent.rindex("*")
        body = sent[1:star]
        return "$" + body + "*%02X" % (xor_sum(body) ^ mask) + sent[star + 3:]

    return _map_sentences(lines, fix)


def _insert_after(lines, anchor, new):
    out = []
    done = False
    for ln in lines:
        out.append(ln)
        if not done and anchor in ln:
            out.append(new)
            done = True
    return out


def _vtg_kmh_bad(s):
    return _refresh_checksum(re.sub(
        r",([0-9.]+),K,A",
        lambda m: ",%.3f,K,A" % (float(m.group(1)) * 2.0), s))


def _shift_all_wall(lines, delta_ms):
    out = []
    for ln in lines:
        if "LOC_SAMPLE" in ln:
            ln = re.sub(r"wallMs=([0-9]+)",
                        lambda m: "wallMs=%d" % (int(m.group(1)) + delta_ms), ln)
            ln = re.sub(r"locTimeMs=([0-9]+)",
                        lambda m: "locTimeMs=%d" % (int(m.group(1)) + delta_ms), ln)
        if "LOC_SNAPSHOT" in ln or "LOC_HOST_SNAPSHOT" in ln:
            ln = re.sub(r"locTimeMs=([0-9]+)",
                        lambda m: "locTimeMs=%d" % (int(m.group(1)) + delta_ms), ln)
        if "LOC_MAIN_REF" in ln:
            ln = re.sub(r"wallMs=([0-9]+)",
                        lambda m: "wallMs=%d" % (int(m.group(1)) + delta_ms), ln)
        out.append(ln)
    return out


def _shift_sample_time(lines, needle, delta_ms):
    """平移单条 LOC_SAMPLE 的头部时间与 wallMs/locTimeMs。

    三者同步移动，保证 `clock_anchor` 自洽；用于证明 GPS fix 时间本身的
    厘秒截断匹配，而不是靠头部时间或 ±10 ms 容差蒙混。
    """
    out = []
    for ln in lines:
        if "LOC_SAMPLE" in ln and needle in ln:
            ln = _shift_header_time([ln], "LOC_SAMPLE", delta_ms)[0]
            ln = re.sub(r"wallMs=([0-9]+)",
                        lambda m: "wallMs=%d" % (int(m.group(1)) + delta_ms), ln)
            ln = re.sub(r"locTimeMs=([0-9]+)",
                        lambda m: "locTimeMs=%d" % (int(m.group(1)) + delta_ms),
                        ln)
        out.append(ln)
    return out


def _shift_all_epochs(lines, delta_ms):
    """整体平移全部绝对 epoch 字段（GNSS recvWall / NMEA cb 也一并平移）。"""
    out = _shift_all_wall(lines, delta_ms)
    moved = []
    for ln in out:
        if "LOC_GNSS_CYCLE" in ln or "LOC_GNSS_SAT" in ln:
            ln = re.sub(r"recvWallMs=([0-9]+)",
                        lambda m: "recvWallMs=%d" % (int(m.group(1)) + delta_ms), ln)
        if "LOC_NMEA_RAW" in ln:
            ln = re.sub(r"cbTimeMs=([0-9]+)",
                        lambda m: "cbTimeMs=%d" % (int(m.group(1)) + delta_ms), ln)
        moved.append(ln)
    return moved


def _shift_rmc_dates_all(lines, days=1):
    def bump(sent):
        m = re.search(r",([0-9]{2})([0-9]{2})([0-9]{2}),,,A", sent)
        if not m:
            return sent
        d = datetime.date(2000 + int(m.group(3)), int(m.group(2)),
                          int(m.group(1))) + datetime.timedelta(days=days)
        new = "%02d%02d%02d" % (d.day, d.month, d.year % 100)
        return _refresh_checksum(sent[:m.start(1)] + new + sent[m.end(3):])
    return _map_sentences(lines, bump)


def _shift_headers(lines, delta_ms):
    """只平移 threadtime 头时间（保留消息体），用于头时间锚定反证。"""
    out = []
    for ln in lines:
        m = re.match(r"^(\d{2})-(\d{2}) (\d{2}):(\d{2}):(\d{2})\.(\d{3})",
                     ln)
        if not m:
            out.append(ln)
            continue
        mo, da, hh, mi, ss, ms = (int(x) for x in m.groups())
        base = int(datetime.datetime(2026, mo, da, tzinfo=_UTC_TZ)
                   .timestamp() * 1000) + ((hh * 60 + mi) * 60 + ss) * 1000 + ms
        v = base + delta_ms
        dt = datetime.datetime.fromtimestamp(v / 1000.0, _UTC_TZ)
        out.append(dt.strftime("%m-%d %H:%M:%S.") + "%03d" % (v % 1000)
                   + ln[m.end():])
    return out


def _move_before_once(lines, needle, anchor):
    moved = [ln for ln in lines if needle in ln]
    rest = [ln for ln in lines if needle not in ln]
    out = []
    placed = False
    for ln in rest:
        if not placed and anchor in ln:
            out.extend(moved)
            placed = True
        out.append(ln)
    if not placed:
        out.extend(moved)
    return out


def _move_before(lines, needle, anchor):
    moved = [ln for ln in lines if needle in ln]
    rest = [ln for ln in lines if needle not in ln]
    out = []
    for ln in rest:
        if anchor in ln:
            out.extend(moved)
        out.append(ln)
    return out


def _append_gsv_empty5(sent):
    """在第 4 组卫星后追加一个完全空的第 5 组（4 个空字段），必须被拒绝。"""
    star = sent.rfind("*")
    if star < 0 or not sent.startswith("$GPGSV,2,1,"):
        return sent
    return _nmea(sent[1:star] + ",,,,")


def _set_cycle_cb_to_first(lines, cycle_n):
    """把第 cycle_n 个完整 NMEA 周期的全部语句 cbTimeMs 改成第 1 个周期的值。"""
    vals = []
    order = []
    for ln in lines:
        if " sentence=$" in ln:
            m = re.search(r"cbTimeMs=([0-9]+)", ln)
            if m:
                v = int(m.group(1))
                if not vals or vals[-1] != v:
                    vals.append(v)
                order.append(v)
    if len(vals) < cycle_n:
        return lines
    first = vals[0]
    target = vals[cycle_n - 1]
    out = []
    for ln in lines:
        if "cbTimeMs=%d" % target in ln and " sentence=$" in ln:
            ln = ln.replace("cbTimeMs=%d" % target, "cbTimeMs=%d" % first)
        out.append(ln)
    return out


def _set_nth_cb_to_first(lines, nth):
    vals = []
    for ln in lines:
        if "LOC_NMEA_RAW" in ln:
            m = re.search(r"cbTimeMs=([0-9]+)", ln)
            if m:
                vals.append(int(m.group(1)))
    if len(vals) < nth:
        return lines
    first = vals[0]
    n = 0
    out = []
    for ln in lines:
        if "LOC_NMEA_RAW" in ln:
            m = re.search(r"cbTimeMs=([0-9]+)", ln)
            if m:
                n += 1
                if n == nth:
                    ln = ln[:m.start()] + "cbTimeMs=%d" % first + ln[m.end():]
        out.append(ln)
    return out


def _repair_first_sentence(lines):
    done = []
    out = []
    for ln in lines:
        if not done and "sentence=$" in ln:
            idx = ln.index("sentence=")
            head, tail = ln[:idx], ln[idx + len("sentence="):]
            out.append(head + "sentence=" + _refresh_checksum(tail))
            done.append(True)
            continue
        out.append(ln)
    return out


def _shift_gnss_wall(lines, cbseq, delta_ms):
    out = []
    for ln in lines:
        if ("LOC_GNSS_CYCLE" in ln or "LOC_GNSS_SAT" in ln) \
                and ("cbSeq=%d " % cbseq) in ln:
            ln = re.sub(r"recvWallMs=([0-9]+)",
                        lambda m: "recvWallMs=%d" % (int(m.group(1)) + delta_ms),
                        ln)
        out.append(ln)
    return out


def _drop_constellation(lines, con):
    return [ln for ln in lines if ("constellation=%d " % con) not in ln]


def _insert_line_before(lines, anchor, new):
    out = []
    done = False
    for ln in lines:
        if not done and anchor in ln:
            out.append(new)
            done = True
        out.append(ln)
    return out


def _replace_last_line(lines, needle, old, new):
    idx = None
    for i, ln in enumerate(lines):
        if needle in ln and old in ln:
            idx = i
    if idx is None:
        return lines
    out = list(lines)
    out[idx] = out[idx].replace(old, new, 1)
    return out


def _append_listener_unjumped(lines, base_seq, new_seq):
    """追加一个“未跳变”的 listener 样本（保持合法 wall），破坏 jump 契约。"""
    src = None
    for ln in lines:
        if "LOC_SAMPLE" in ln and "source=listener" in ln \
                and (" seq=%d " % base_seq) in ln:
            src = ln
            break
    if src is None:
        return lines
    ln = src.replace(" seq=%d " % base_seq, " seq=%d " % new_seq)
    return list(lines) + [ln]


def _err_matches(err, expect):
    code = expect[0]
    head = re.split(r"[:=]", err, maxsplit=1)[0]
    if head != code and not head.startswith(code + "="):
        return False
    fields = set(re.split(r"[:=]", err))
    return all(f in fields for f in expect[1:])


_ANCHOR_DEFAULT = object()


def _selftest_anchor(run_id, utc_ms=None, offset_minutes=0):
    return CaptureAnchor(
        Synth.BASE_WALL if utc_ms is None else utc_ms,
        offset_minutes * 60_000, run_id, "selftest", "selftest", "UTC")


def _run_case(name, scene, diag_lines, log_lines, expect, should_fail=True,
              crash_lines=None, run_id=None, anchor=_ANCHOR_DEFAULT):
    de, derr = _events(diag_lines, "diag")
    le, lerr = _events(log_lines, "log")
    ce, cerr = _events(crash_lines or [], "crash")
    errs = derr + lerr + cerr
    rid = run_id or ("loc-20261205-100000-" + scene)
    mode = "scene" if scene in SCENES else scene
    try:
        if anchor is _ANCHOR_DEFAULT:
            anchor = _selftest_anchor(rid)
        if mode == "scene":
            errs += parse_scene(scene, rid, de, le, ce, anchor)
        elif mode == "disabled":
            errs += parse_disabled(rid, de, le, ce, anchor)
        elif mode == "lifecycle":
            errs += parse_lifecycle(rid, de, le, ce, anchor)
        else:
            return False, "unknown_scene:%s" % scene
    except Exception as e:  # noqa: BLE001 - 自测必须把未捕获异常判失败
        ident = dict(name=name, mode=mode, run_id=rid, expect=expect)
        return False, "uncaught:%s:%s" % (type(e).__name__, e), ident
    if should_fail:
        if expect is None:
            ok, why = False, "negative case without explicit expect"
        elif not errs:
            ok, why = False, "expected failure but passed"
        elif not any(_err_matches(e, expect) for e in errs):
            ok, why = False, "missing %r in %s" % (expect, errs[:8])
        else:
            ok, why = True, ""
    elif errs:
        ok, why = False, "expected pass: %s" % (errs[:8],)
    else:
        ok, why = True, ""
    # 真实执行身份：由实际 dispatch 分支与 run_id 生成，供外层与独立声明的
    # 期望有序列表逐项比对（非循环自证）。
    ident = dict(name=name, mode=mode, run_id=rid, expect=expect)
    return ok, why, ident


SELFTEST_CASE_IDS = (
    "baseline_coherent",
    "baseline_neg_mock_flag",
    "baseline_neg_divergent_provider",
    "baseline_neg_jump",
    "baseline_neg_bad_nmea_checksum",
    "baseline_neg_gnss_cell_mismatch",
    "baseline_disabled",
    "baseline_lifecycle",
    "epoch_plus_one_day_neg",
    "epoch_plus_one_year_neg",
    "epoch_prev_year_neg",
    "epoch_dated_baseline_ok",
    "epoch_clock_skew_neg",
    "epoch_old_replay_neg",
    "epoch_wall_epoch_one",
    "epoch_all_fields_plus_six",
    "epoch_headers_plus_six",
    "epoch_anchor_missing",
    "epoch_anchor_offset_wrong",
    "epoch_undated",
    "epoch_wall_plus_six_hours",
    "epoch_wall_huge_int",
    "summary_done_before_cleanup",
    "main_ref_before_sample",
    "nmea_double_cr",
    "nmea_single_cr_ok",
    "nmea_rmc_status_v",
    "nmea_rmc_year_only",
    "nmea_rmc_utc_cycle",
    "nmea_cb_dup",
    "nmea_vtg_negative",
    "gsv_fifth_empty_tuple",
    "bad_checksum_partial",
    "glonass_grid_750hz",
    "gnss_bds_missing",
    "gnss_boot_offset_6s",
    "wifi_scan_seq_reused",
    "wifi_raw_after_conn",
    "neg_jump_only_third",
    "summary_done_foreign_pid",
    "summary_done_before_start",
    "host_line_before_scene_start",
    "snapshot_before_host_start",
    "main_ref_before_snapshot",
    "summary_cleanup_pkg_missing",
    "disabled_foreign_state",
    "disabled_foreign_passthrough",
    "lifecycle_after_done",
    "lifecycle_sibling_same_reqid",
    "lifecycle_deliver_crosscheck",
    "lifecycle_duration_pushes",
    "lifecycle_max_retire_wrong",
    "lifecycle_replaced_cell",
    "crash_assert_level",
    "privacy_speed_alias",
    "header_feb30",
    "header_jun31",
    "header_fullwidth",
    "header_nbsp",
    "header_double_colon",
    "header_pid_zero",
    "date_same_time_wrong_day",
    "unknown_event_diag",
    "unknown_event_log",
    "unrelated_container_ok",
    "hs_pid_two",
    "hs_process_wrong",
    "diag_pid_not_hs",
    "host_line_in_logcat",
    "summary_done_false",
    "cleanup_slot_missing",
    "diag_nonprotocol",
    "snapshot_dup",
    "snapshot_after_done",
    "main_ref_dup",
    "snapshot_slot_gen",
    "snapshot_loc_time_one",
    "host_snapshot_slot_binding",
    "capture_date_shift_all",
    "neg_divergent_wrong_stream",
    "neg_jump_wrong_stream",
    "sample_missing_acc",
    "sample_seq_text",
    "cell_missing",
    "wifi_conn_missing",
    "nmea_embedded_star",
    "nmea_control_char",
    "nmea_course_360",
    "nmea_vtg_kmh",
    "nmea_bearing",
    "nmea_speed",
    "nmea_date_shift",
    "nmea_bad_checksum",
    "gsv_page_five",
    "gsv_total_mismatch",
    "gsv_bad_pages",
    "nmea_cb_next_cycle",
    "gnss_order_swap",
    "glonass_grid_bad",
    "mismatch_bds_unshifted",
    "mismatch_glo_unshifted",
    "mismatch_missing_fourth_gps_fix",
    "gnss_empty_cycle",
    "cell_dup",
    "wifi_conn_dup",
    "wifi_ap_dup",
    "wifi_scan_unbound",
    "wifi_scan_ts_zero",
    "radio_boot_outside",
    "privacy_vendor_bssid",
    "privacy_location_string",
    "privacy_nic_mac_leak",
    "privacy_ipv4_vendor",
    "privacy_ipv6_vendor",
    "privacy_scan_ts_vendor",
    "privacy_nmea_vendor",
    "privacy_multi_alias",
    "namespace_vendor_loc",
    "crash_tombstone",
    "crash_fatal_exception",
    "crash_fatal_signal",
    "crash_anr",
    "crash_sigbus_info_ok",
    "crash_abort_lower_a",
    "crash_check_failed_a",
    "crash_check_failed_log",
    "crash_anr_counter_ok",
    "disabled_start_foreign",
    "disabled_set_err",
    "disabled_generic_clear",
    "disabled_passthrough_cb",
    "disabled_passthrough_unknown",
    "disabled_active",
    "disabled_cleanup_after_done",
    "disabled_diag_pid",
    "disabled_diag_not_ok",
    "disabled_lifecycle_present",
    "disabled_crosscheck",
    "lifecycle_fifth_state",
    "lifecycle_clear_counter",
    "lifecycle_clear_thread",
    "lifecycle_cancel_reqid",
    "lifecycle_cancel_cause",
    "lifecycle_budget",
    "lifecycle_managers",
    "lifecycle_passthrough",
    "lifecycle_crosscheck",
    "lifecycle_cleanup_missing",
    "cleanup_push_inactive",
    "cleanup_targets_mismatch",
    "cleanup_applied_active",
    "cleanup_clear_found_false",
    "cleanup_clear_missing",
    "cleanup_summary_targets",
    "cleanup_host_targets",
    "rule_result_after_summary_done",
    "evidence_after_host_done",
    "cleanup_version_split",
    "nmea_rmc_drift_14",
    "nmea_rmc_gga_dual_drift_14",
    "nmea_rmc_prev_day",
    "wifi_raw_time_after_conn",
    "wifi_raw_boot_after_conn_1ns",
    "wifi_raw_boot_equal_conn",
    "neg_jump_delayed",
    "disabled_passthrough_after_done",
    "disabled_passthrough_between_cleanup_done",
    "proxy_installed_after_done",
    "lifecycle_header_pid_wrong",
    "lifecycle_delivery_provider_wrong",
    "proxy_diag_noexception_false",
    "proxy_shared_drain_false",
    "lifecycle_duration_ok_false",
    "lifecycle_cancel_a_false",
    "lifecycle_retire_raw_missing",
    "lifecycle_retire_raw_regid",
    "lifecycle_retire_raw_deliveries",
    "lifecycle_retire_raw_gen",
    "lifecycle_retire_unreg_missing",
    "privacy_unparsed_line",
    "privacy_alias_punct",
    "privacy_nmea_talker_gn",
    "namespace_leading_space_vendor",
    "crash_assertion_tag_shared_ok",
    "lifecycle_sibling_dup",
    "lifecycle_retire_regid_dup",
    "proxy_gnss_chain",
    "coherence_after_host_done",
    "isolation_after_host_done",
    "cleanup_applied_active_missing",
    "cleanup_clear_before_scene",
    "nmea_fix_time_shift_14",
    "disabled_passthrough_before_installed",
    "lifecycle_registry_pid_wrong",
    "lifecycle_log_after_cleanup",
    "lifecycle_sibling_gen3",
    "lifecycle_sibling_nonnull_missing",
    "lifecycle_retire_raw_pid",
    "lifecycle_retire_raw_after_done",
    "lifecycle_unreg_pid",
    "lifecycle_drain_false",
    "lifecycle_noexception_false",
    "lifecycle_cancel_b_false",
    "gsv_page_order",
    "gsv_page_body_swap",
    "nmea_checksum_wrong_mask",
    "privacy_alias_trailing_dot",
    "privacy_ip_trailing_dot",
    "privacy_ipv6_label",
    "privacy_mac_hyphen",
    "privacy_mac_cisco_dotted",
    "crash_internal_cr_assert",
    "crash_cr_tombstone_not_record",
    "evidence_time_after_host_done",
    "cleanup_clear_after_push",
    "cleanup_push_after_receipt",
    "cleanup_receipt_before_clear",
    "nmea_fix_minus_10ms",
    "lifecycle_log_before_installed",
    "lifecycle_sibling_before_cancel_dup",
    "lifecycle_sibling_between_cleanup_done",
    "lifecycle_sibling_before_installed",
    "lifecycle_retire_raw_before_start",
    "lifecycle_retire_raw_after_summary",
    "lifecycle_retire_raw_unobserved_gen",
    "lifecycle_unreg_after_summary",
    "privacy_ipv6_hex_label",
    "privacy_alias_plus_sign",
)


def run_selftest():
    cases = []

    def add(name, scene, mutate_diag=None, mutate_log=None,
            crash_lines=None, expect=None, should_fail=True, run_id=None,
            anchor=_ANCHOR_DEFAULT):
        if run_id is not None:
            s = Synth(scene, run_id) if scene in SCENES else ProxySynth(scene,
                                                                       run_id)
        elif scene in SCENES:
            s = Synth(scene)
        else:
            s = ProxySynth(scene)
        d = list(s.diag)
        l = list(s.log)
        if mutate_diag:
            d = mutate_diag(d)
        if mutate_log:
            l = mutate_log(l)
        cases.append((name, scene, d, l, expect, should_fail, crash_lines,
                      s.run_id, anchor))

    # ---- 基线：1 正例 + 5 负例 + disabled/lifecycle（全部 0 错误）
    add("baseline_coherent", "coherent", should_fail=False)
    for scene in SCENES[1:]:
        add("baseline_" + scene, scene, should_fail=False)
    add("baseline_disabled", "disabled", should_fail=False)
    add("baseline_lifecycle", "lifecycle", should_fail=False)

    # ---- R42：run_id 权威纪元锚定（精确到年月日时分秒）
    DATED = "loc-20261205-100000-1"
    add("epoch_plus_one_day_neg", "coherent", run_id="loc-20261206-100000-1",
        expect=("capture_epoch",))
    add("epoch_plus_one_year_neg", "coherent",
        run_id="loc-20271205-100000-1", expect=("capture_epoch",))
    add("epoch_prev_year_neg", "coherent", run_id="loc-20251205-100000-1",
        expect=("capture_epoch",))
    add("epoch_dated_baseline_ok", "coherent", run_id=DATED, should_fail=False)
    add("epoch_clock_skew_neg", "coherent", run_id=DATED,
        mutate_log=lambda ls: _shift_headers(ls, 4 * 3600 * 1000),
        expect=("capture_epoch",))
    add("epoch_old_replay_neg", "coherent", run_id=DATED,
        mutate_log=lambda ls: _shift_headers(ls, -3 * 3600 * 1000),
        expect=("capture_epoch",))
    add("epoch_wall_epoch_one", "coherent", run_id=DATED,
        mutate_diag=lambda ls: _set_field_in_line(
            ls, "LOC_SAMPLE", "wallMs", "1"),
        expect=("capture_epoch",))

    # ---- R44 GATE-7 独立 UTC 锚点：整体 6 小时偏移绝不允许自洽通过
    add("epoch_all_fields_plus_six", "coherent", run_id=DATED,
        mutate_diag=lambda ls: _shift_all_epochs(ls, 6 * 3600 * 1000),
        expect=("capture_epoch",))
    add("epoch_headers_plus_six", "coherent", run_id=DATED,
        mutate_log=lambda ls: _shift_headers(ls, 6 * 3600 * 1000),
        expect=("capture_epoch",))
    add("epoch_anchor_missing", "coherent", run_id=DATED, anchor=None,
        expect=("epoch_anchor_missing",))
    add("epoch_anchor_offset_wrong", "coherent", run_id=DATED,
        anchor=_selftest_anchor(DATED, offset_minutes=120),
        expect=("capture_epoch",))

    # ---- R43 GATE-7 无日期 / 6 小时偏移 / 有界整数
    add("epoch_undated", "coherent", run_id="loc-nodate-1",
        expect=("run_id_no_date",))
    add("epoch_wall_plus_six_hours", "coherent", run_id=DATED,
        mutate_diag=lambda ls: _add_to_field(
            ls, "seq=1 ", "wallMs", 6 * 3600 * 1000),
        expect=("capture_epoch",))
    add("epoch_wall_huge_int", "coherent", run_id=DATED,
        mutate_diag=lambda ls: _set_field_in_line(
            ls, "LOC_SAMPLE", "wallMs", "9" * 30),
        expect=("field_len_wallMs",))

    # ---- R43 GATE-5 场景事件顺序
    add("summary_done_before_cleanup", "coherent",
        mutate_log=lambda ls: _move_before_once(
            ls, "LOC_SUMMARY_DONE", "LOC_SUMMARY_CLEANUP"),
        expect=("summary_done_before_cleanup",))
    add("main_ref_before_sample", "coherent",
        mutate_diag=lambda ls: _move_before_once(
            ls, "LOC_MAIN_REF ", "retProvider=gps"),
        expect=("main_ref_before_sample",))

    # ---- R42：NMEA 严苛帧 / 逐周期
    add("nmea_double_cr", "coherent",
        mutate_diag=lambda ls: _map_sentences(ls, lambda x: x + "\r\r"),
        expect=("nmea_frame",))
    add("nmea_single_cr_ok", "coherent",
        mutate_diag=lambda ls: _map_sentences(ls, lambda x: x + "\r"),
        should_fail=False)
    add("nmea_rmc_status_v", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda x: _refresh_checksum(x.replace(",A,", ",V,", 1))
            if x.startswith("$GPRMC,") else x),
        expect=("nmea_rmc_status",))
    add("nmea_rmc_year_only", "coherent", run_id="loc-20261205-100000-1",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda x: _refresh_checksum(
                x.replace(",051226,", ",051227,"))
            if x.startswith("$GPRMC,") else x),
        expect=("nmea_rmc_year",))
    add("nmea_rmc_utc_cycle", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda x: _refresh_checksum(
                x.replace("$GPRMC,100004", "$GPRMC,100034"))
            if x.startswith("$GPRMC,") else x),
        expect=("nmea_rmc_utc",))
    add("nmea_cb_dup", "coherent",
        mutate_diag=lambda ls: _set_cycle_cb_to_first(ls, 2),
        expect=("nmea_cb_duplicate",))
    add("nmea_vtg_negative", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda x: _refresh_checksum(
                re.sub(r",([0-9.]+),N", lambda m: ",-%s,N" % m.group(1), x))
            if x.startswith("$GPVTG,") else x),
        expect=("nmea_vtg_negative",))
    add("gsv_fifth_empty_tuple", "coherent",
        mutate_diag=lambda ls: _map_sentences(ls, _append_gsv_empty5),
        expect=("nmea_gsv_page_size",))
    add("bad_checksum_partial", "neg_bad_nmea_checksum",
        mutate_diag=_repair_first_sentence,
        expect=("nmea_checksum_scene",))

    # ---- R42：GNSS 栅格 / 星座 / boot 偏移
    add("glonass_grid_750hz", "coherent",
        mutate_diag=lambda ls: _set_field_in_line(
            ls, "constellation=3 svid=3", "carrierFreqHz", "1602000750.0"),
        expect=("gnss_carrier_grid",))
    add("gnss_bds_missing", "coherent",
        mutate_diag=lambda ls: _drop_constellation(ls, 5),
        expect=("gnss_constellation_missing",))
    add("gnss_boot_offset_6s", "coherent",
        mutate_diag=lambda ls: _shift_gnss_wall(ls, 2, 6_000),
        expect=("gnss_boot_offset",))

    # ---- R42：Wi-Fi 扫描序号 / 绑定顺序
    add("wifi_scan_seq_reused", "coherent",
        mutate_diag=lambda ls: _set_field_in_line(ls, "LOC_WIFI_RAW",
                                                 "seq", "1"),
        expect=("wifi_scan_seq_dup",))
    add("wifi_raw_after_conn", "coherent",
        mutate_diag=lambda ls: _move_after(ls, "LOC_WIFI_RAW", "LOC_WIFI_CONN"),
        expect=("wifi_raw_after_conn",))

    # ---- R42：neg_jump 契约（跳变必须从第 3 个起持续存在）
    add("neg_jump_only_third", "neg_jump",
        mutate_diag=lambda ls: _append_listener_unjumped(ls, 7, 10),
        expect=("neg_jump_not_persistent",))

    # ---- R42：场景顺序与作用域
    add("summary_done_foreign_pid", "coherent",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_SUMMARY_DONE", "  4100   4101", "  6100   6101"),
        expect=("summary_done_pid",))
    add("summary_done_before_start", "coherent",
        mutate_log=lambda ls: _move_before(ls, "LOC_SUMMARY_DONE",
                                           "LOC_SUMMARY_START"),
        expect=("summary_done_early",))
    add("host_line_before_scene_start", "coherent",
        mutate_log=lambda ls: _insert_line_before(
            ls, "LOC_SCENE_START",
            "12-05 10:00:01.000   4100   4101 I Container: LOC_HOST_RESULT "
            "run_id=loc-20261205-100000-coherent scene=coherent main=null remote=null "
            "guest2=null"),
        expect=("host_channel_leak_before_start",))
    add("snapshot_before_host_start", "coherent",
        mutate_diag=lambda ls: _move_before(ls, "LOC_SNAPSHOT ",
                                            "LOC_HOST_START"),
        expect=("snapshot_before_host_start",))
    add("main_ref_before_snapshot", "coherent",
        mutate_diag=lambda ls: _move_before(ls, "LOC_MAIN_REF ",
                                            "LOC_SNAPSHOT "),
        expect=("main_ref_before_snapshot",))
    add("summary_cleanup_pkg_missing", "coherent",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_SUMMARY_CLEANUP", "pkg=com.elegy.guestapp2", "pkq=gone"),
        expect=("summary_cleanup_pkg",))

    # ---- R42：disabled 外来 PID
    add("disabled_foreign_state", "disabled",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   6100   6101 I Container: "
            "LOC_STATE_CHANGED active=false gen=0 regs=0"],
        expect=("proxy_state_pid",))
    add("disabled_foreign_passthrough", "disabled",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   6100   6101 I Container: "
            "LOC_UNREG_PASSTHROUGH kind=location cb=android.location.X count=1"],
        expect=("proxy_passthrough_pid",))

    # ---- R42：lifecycle 新契约
    add("lifecycle_after_done", "lifecycle",
        mutate_log=lambda ls: _move_after(ls, "SMOKE LOC_PROXY lifecycle",
                                          "SMOKE LOC_PROXY done"),
        expect=("lifecycle_after_done",))
    add("lifecycle_sibling_same_reqid", "lifecycle",
        mutate_log=lambda ls: _replace_last_line(
            ls, "LOC_CURRENT_DELIVERED", "reqId=2", "reqId=3"),
        expect=("lifecycle_sibling_same_reqid",))
    add("lifecycle_deliver_crosscheck", "lifecycle",
        mutate_diag=lambda ls: _replace_in(
            ls, "LOC_PROXY_LIFECYCLE", "deliverReqId=reqId=2_generation=4",
            "deliverReqId=reqId=7_generation=4"),
        expect=("lifecycle_deliver_crosscheck",))
    add("lifecycle_duration_pushes", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "durationPushes=2",
            "durationPushes=9"),
        expect=("lifecycle_duration",))
    add("lifecycle_max_retire_wrong", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "reason_maxUpdates",
            "reason_duration"),
        expect=("lifecycle_max_retire",))
    add("lifecycle_replaced_cell", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "replacedCellOk=true",
            "replacedCellOk=false"),
        expect=("lifecycle_log_replacedCellOk",))

    # ---- R42：A（Assert）优先级崩溃 / 隐私别名
    add("crash_assert_level", "coherent",
        crash_lines=["12-05 10:00:02.000  5100  5100 A DEBUG   : "
                     "Assertion failed: state==READY"],
        expect=("crash_record", "assert"))
    add("privacy_speed_alias", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I WifiHal: speedMps=9.500"],
        expect=("privacy_leak", "speedMps"))

    # ---- GATE-9 日历 / PID / 命名空间
    add("header_feb30", "coherent",
        mutate_log=lambda ls: _replace_in(ls, "LOC_SCENE_START", "12-05", "02-30"),
        expect=("bad_header",))
    add("header_jun31", "coherent",
        mutate_log=lambda ls: _replace_in(ls, "LOC_SCENE_START", "12-05", "06-31"),
        expect=("bad_header",))
    add("header_fullwidth", "coherent",
        mutate_log=lambda ls: _replace_in(ls, "LOC_SCENE_START", "12-05", "１２-05"),
        expect=("bad_header",))
    add("header_nbsp", "coherent",
        mutate_log=lambda ls: _replace_in(ls, "LOC_SCENE_START", "12-05",
                                          "12-05\u00a0"),
        expect=("bad_header",))
    add("header_double_colon", "coherent",
        mutate_log=lambda ls: _replace_first(ls, " GuestApp: ", " GuestApp:: "),
        expect=("bad_header",))
    add("header_pid_zero", "coherent",
        mutate_diag=lambda ls: _replace_first(ls, " 4000   4001", " 0000   4001"),
        expect=("bad_header",))
    add("date_same_time_wrong_day", "coherent",
        mutate_log=lambda ls: _replace_in(ls, "LOC_SCENE_END", "12-05", "12-06"),
        expect=("log_dates",))
    add("unknown_event_diag", "coherent",
        mutate_diag=lambda ls: ls + [
            "12-05 10:00:09.000   4000   4001 I Container: LOC_SAMPLEX x=1"],
        expect=("unknown_loc_event",))
    add("unknown_event_log", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   4100   4101 I Container: "
            "LOC_SCENE_START_EXTRA run_id=x"],
        expect=("unknown_loc_event",))
    add("unrelated_container_ok", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   4100   4101 I Container: REGISTRY_CALL "
            "method=ping ok=true costMs=0"],
        should_fail=False)

    # ---- GATE-10 受保护 :hs 绑定 / 通道 / 汇总
    add("hs_pid_two", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   4001   4001 I Container: DIAG_GATE_ONCREATE "
            "process=com.elegy.container:hs pid=4001 uid=10440"],
        expect=("hs_pid_count",))
    add("hs_process_wrong", "coherent",
        mutate_log=lambda ls: _replace_first(
            ls, "com.elegy.container:hs pid=4000",
            "com.elegy.container:locprobe pid=4000"),
        expect=("hs_process",))
    add("diag_pid_not_hs", "coherent",
        mutate_diag=lambda ls: _replace_first(
            ls, " 4000   4001", " 4002   4001"),
        expect=("diag_pid_mismatch",))
    add("host_line_in_logcat", "coherent",
        mutate_log=lambda ls: _insert_after(
            ls, "LOC_SCENE_START",
            "12-05 10:00:01.000   4100   4101 I Container: LOC_HOST_RESULT "
            "run_id=loc-20261205-100000-coherent scene=coherent main=null remote=null "
            "guest2=null"),
        expect=("host_channel_leak",))
    add("summary_done_false", "coherent",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_SUMMARY_DONE", "ok=true cleanupOk=true",
            "ok=false cleanupOk=true"),
        expect=("summary_done_not_ok",))
    add("cleanup_slot_missing", "coherent",
        mutate_diag=lambda ls: _drop(ls, "pkg=com.elegy.guestapp2"),
        expect=("host_order",))
    add("diag_nonprotocol", "coherent",
        mutate_diag=lambda ls: ls + [
            "12-05 10:00:09.000   4000   4001 I Container: LOC_PROFILE_SET "
            "pkg=x found=true"],
        expect=("diag_nonprotocol",))

    # ---- GATE-11 快照 / MAIN_REF 唯一与顺序
    add("snapshot_dup", "coherent",
        mutate_diag=lambda ls: _dup(ls, "LOC_SNAPSHOT "),
        expect=("snapshot_duplicate",))
    add("snapshot_after_done", "coherent",
        mutate_diag=lambda ls: _move_after(ls, "LOC_SNAPSHOT ", "LOC_HOST_DONE"),
        expect=("snapshot_after_done",))
    add("main_ref_dup", "coherent",
        mutate_diag=lambda ls: _dup(ls, "LOC_MAIN_REF "),
        expect=("main_ref_duplicate",))
    add("snapshot_slot_gen", "coherent",
        mutate_diag=lambda ls: _replace_first(
            ls, "LOC_SNAPSHOT run_id=loc-20261205-100000-coherent scene=coherent role=main "
            "pid=5100 pkg=com.elegy.guestapp slot=0 gen=1",
            "LOC_SNAPSHOT run_id=loc-20261205-100000-coherent scene=coherent role=main "
            "pid=5100 pkg=com.elegy.guestapp slot=1 gen=1"),
        expect=("snapshot_slot_mismatch",))
    add("snapshot_loc_time_one", "coherent",
        mutate_diag=lambda ls: _set_field_in_line(
            ls, "LOC_SNAPSHOT ", "locTimeMs", "1"),
        expect=("snapshot_time_mismatch",))
    add("host_snapshot_slot_binding", "coherent",
        mutate_diag=lambda ls: _replace_first(
            ls, "LOC_HOST_SNAPSHOT run_id=loc-20261205-100000-coherent scene=coherent role=main "
            "pid=5100 slot=0", "LOC_HOST_SNAPSHOT run_id=loc-20261205-100000-coherent "
            "scene=coherent role=main pid=5199 slot=0"),
        expect=("host_snapshot_slot_binding",))

    # ---- GATE-12 采集历元 + 精确负例流
    add("capture_date_shift_all", "coherent",
        mutate_diag=lambda ls: _shift_rmc_dates_all(_shift_all_wall(ls, 86_400_000)),
        expect=("capture_epoch",))
    add("neg_divergent_wrong_stream", "neg_divergent_provider",
        mutate_diag=lambda ls: _shift_sample_lat(
            _shift_sample_lat(ls, "source=last reqProvider=network", -0.45),
            "source=last reqProvider=fused", 0.45),
        expect=("neg_divergent_stream",))
    add("neg_jump_wrong_stream", "neg_jump",
        mutate_diag=lambda ls: _shift_sample_lat(
            ls, "source=last reqProvider=fused", 0.1),
        expect=("neg_jump_wrong_stream",))

    # ---- GATE-13 畸形记录必须丢弃且不再抛异常
    add("sample_missing_acc", "coherent",
        mutate_diag=lambda ls: _replace_in(
            ls, "LOC_SAMPLE", " acc=4.200 ", " "),
        expect=("missing_acc",))
    add("sample_seq_text", "coherent",
        mutate_diag=lambda ls: _replace_first(ls, " seq=1 wallMs", " seq=x wallMs"),
        expect=("field_fmt_seq",))
    add("cell_missing", "coherent",
        mutate_diag=lambda ls: _drop(ls, "LOC_CELL_RAW"),
        expect=("l08_cell_missing",))
    add("wifi_conn_missing", "coherent",
        mutate_diag=lambda ls: _drop(ls, "LOC_WIFI_CONN"),
        expect=("l08_wifi_conn_missing",))

    # ---- GATE-14 NMEA 帧格式 / 参考点
    add("nmea_embedded_star", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda s: s + "*00"),
        expect=("nmea_frame",))
    add("nmea_control_char", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda s: s + "\x1c"),
        expect=("nmea_control",))
    add("nmea_course_360", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda s: _refresh_checksum(
                s.replace(",2.624,42.0,", ",2.624,360.0,"))),
        expect=("nmea_course_range",))
    add("nmea_vtg_kmh", "coherent",
        mutate_diag=lambda ls: _map_sentences(ls, _vtg_kmh_bad),
        expect=("nmea_vtg_kmh",))
    add("nmea_bearing", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda s: _refresh_checksum(
                s.replace(",2.624,42.0,", ",2.624,99.0,"))),
        expect=("nmea_bearing",))
    add("nmea_speed", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda s: _refresh_checksum(
                s.replace(",2.624,42.0,", ",7.624,42.0,"))),
        expect=("nmea_speed",))
    add("nmea_date_shift", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda s: _refresh_checksum(
                s.replace(",051226,", ",061226,"))),
        expect=("nmea_date_shift",))
    add("nmea_bad_checksum", "coherent",
        mutate_diag=lambda ls: _map_sentences(ls, _corrupt),
        expect=("scene_state", "main", "L07"))

    # ---- GATE-15 GSV/GSA/GLONASS/SVID
    add("gsv_page_five", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, _append_gsv_sat),
        expect=("nmea_gsv_page_size",))
    add("gsv_total_mismatch", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda s: _refresh_checksum(s.replace("GPGSV,2,2", "GPGSV,3,2"))),
        expect=("nmea_gsv_total_mismatch",))
    add("gsv_bad_pages", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda s: _refresh_checksum(s.replace("GPGSV,2,", "GPGSV,5,"))),
        expect=("nmea_gsv_incomplete",))
    add("nmea_cb_next_cycle", "coherent",
        mutate_diag=lambda ls: _bump_nth_cb(ls, 3, 1000),
        expect=("nmea_cb_mixed",))
    add("gnss_order_swap", "coherent",
        mutate_diag=lambda ls: _swap_cycle_lines(ls),
        expect=("gnss_order",))
    add("glonass_grid_bad", "coherent",
        mutate_diag=lambda ls: _set_field_in_line(
            ls, "constellation=3 svid=3", "carrierFreqHz", "1598500000.0"),
        expect=("gnss_carrier_wrong",))
    add("mismatch_bds_unshifted", "neg_gnss_cell_mismatch",
        mutate_diag=lambda ls: _replace_all(
            _replace_all(ls, "constellation=5 svid=15", "constellation=5 svid=5"),
            "constellation=5 svid=16", "constellation=5 svid=6"),
        expect=("gnss_svid_injection",))
    add("mismatch_glo_unshifted", "neg_gnss_cell_mismatch",
        mutate_diag=lambda ls: _replace_all(
            _replace_all(ls, "constellation=3 svid=8", "constellation=3 svid=3"),
            "constellation=3 svid=9", "constellation=3 svid=4"),
        expect=("gnss_svid_injection",))
    add("mismatch_missing_fourth_gps_fix", "neg_gnss_cell_mismatch",
        mutate_diag=lambda ls: _drop(
            ls, "source=listener reqProvider=gps retProvider=gps seq=10 "),
        expect=("nmea_utc_misaligned", "seq19"))
    add("gnss_empty_cycle", "coherent",
        mutate_diag=lambda ls: [x for x in ls
                                if not ("LOC_GNSS_SAT" in x
                                        and "cbSeq=1 " in x)],
        expect=("gnss_cycle_empty",))

    # ---- GATE-16 无线电重复 / 扫描绑定 / 时钟
    add("cell_dup", "coherent",
        mutate_diag=lambda ls: _dup(ls, "LOC_CELL_RAW"),
        expect=("cell_duplicate",))
    add("wifi_conn_dup", "coherent",
        mutate_diag=lambda ls: _dup(ls, "LOC_WIFI_CONN"),
        expect=("wifi_conn_duplicate",))
    add("wifi_ap_dup", "coherent",
        mutate_diag=lambda ls: _dup(ls, "LOC_WIFI_RAW"),
        expect=("wifi_ap_duplicate",))
    add("wifi_scan_unbound", "coherent",
        mutate_diag=lambda ls: _replace_first(
            ls, "scanSeq=1", "scanSeq=2"),
        expect=("wifi_conn_scan_bssid",))
    add("wifi_scan_ts_zero", "coherent",
        mutate_diag=lambda ls: _set_field_in_line(
            ls, "LOC_WIFI_CONN", "scanTimestampUs", "0"),
        expect=("field_range_scanTimestampUs",))
    add("radio_boot_outside", "coherent",
        mutate_diag=lambda ls: _cell_boot_plus(ls, 3_600_000_000_000),
        expect=("radio_boot_window",))

    # ---- GATE-7 隐私（全 Tag）
    add("privacy_vendor_bssid", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I WifiHal: bssid=8C:1A:BF:2E:10:01"],
        expect=("privacy_leak", "bssid"))
    add("privacy_location_string", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Container: Location[gps "
            "39.908700,116.397500 hAcc=3.5]"],
        expect=("privacy_leak", "Location["))
    add("privacy_nic_mac_leak", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000  3490  3586 E Tethering: ERROR dstMac: "
            "02:00:00:00:00:01, ethSrcMac: 02:00:00:00:00:02"],
        expect=("privacy_leak", "mac"))
    add("privacy_ipv4_vendor", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I XcdnEngine-N: peer=192.0.2.53"],
        expect=("privacy_leak", "ipv4"))
    add("privacy_ipv6_vendor", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I NetworkMonitor/100: dst "
            "[2001:db8::1]:443"],
        expect=("privacy_leak", "ipv6"))
    add("privacy_scan_ts_vendor", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I System.err: "
            "scanTimestampUs=123456789"],
        expect=("privacy_leak", "scanTimestampUs"))
    add("privacy_nmea_vendor", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I GnssLog: "
            "$GPGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47"],
        expect=("privacy_leak", "nmea_raw"))
    add("privacy_multi_alias", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: lat=39.9 bssid="
            "8C:1A:BF:2E:10:01"],
        expect=("privacy_leak", "bssid"))
    add("namespace_vendor_loc", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: LOC_NOT_A_REAL_EVENT"],
        expect=("unknown_loc_event",))

    # ---- GATE-6 记录级崩溃
    add("crash_tombstone", "coherent",
        crash_lines=["12-05 10:00:02.000  5100  5100 F DEBUG   : "
                     "*** *** *** *** *** *** ***"],
        expect=("crash_record", "crashbuf"))
    add("crash_fatal_exception", "coherent",
        crash_lines=["12-05 10:00:02.000  5100  5100 E AndroidRuntime: "
                     "FATAL EXCEPTION: main"],
        expect=("crash_record", "crashbuf"))
    add("crash_fatal_signal", "coherent",
        crash_lines=["12-05 10:00:02.000  5100  5100 F libc    : "
                     "Fatal signal 11 (SIGSEGV), code 1"],
        expect=("crash_record", "crashbuf"))
    add("crash_anr", "coherent",
        crash_lines=["12-05 10:00:02.000  1891  1891 E ActivityManager: "
                     "ANR in com.elegy.container"],
        expect=("crash_record", "crashbuf"))
    add("crash_sigbus_info_ok", "coherent",
        crash_lines=["12-05 10:00:02.000  5100  5100 I libc    : "
                     "SIGBUS handler registered"],
        should_fail=False)
    add("crash_abort_lower_a", "coherent",
        crash_lines=["12-05 10:00:02.000  5100  5100 A DEBUG   : "
                     "abort message: not enough memory"],
        expect=("crash_record", "crashbuf"))
    add("crash_check_failed_a", "coherent",
        crash_lines=["12-05 10:00:02.000  5100  5100 A DEBUG   : "
                     "Check failed: state == READY"],
        expect=("crash_record", "crashbuf"))
    add("crash_check_failed_log", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000  5100  5100 A DEBUG   : "
            "Check failed: state == READY"],
        expect=("crash_record", "logcat"))
    add("crash_anr_counter_ok", "coherent",
        crash_lines=["12-05 10:00:02.000  1891  1891 I ActivityManager: "
                     "ANR counter reset to 0"],
        should_fail=False)

    # ---- GATE-4 disabled 强校验
    add("disabled_start_foreign", "disabled",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   6100   6100 I Container: SMOKE LOC_PROXY "
            "start run_id=other pid=6100 disabled=true"],
        expect=("proxy_start_total",))
    add("disabled_set_err", "disabled",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY registry",
            "clearErr=" + DENY_CLEAR,
            "clearErr=" + DENY_SET),
        expect=("proxy_clear_err",))
    add("disabled_generic_clear", "disabled",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY registry",
            "clearErr=" + DENY_CLEAR, "clearErr=none"),
        expect=("proxy_clear_err",))
    add("disabled_passthrough_cb", "disabled",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_UNREG_PASSTHROUGH kind=location",
            "cb=android.location.X", "cb=android.location.Y"),
        expect=("proxy_passthrough_cb_mismatch",))
    add("disabled_passthrough_unknown", "disabled",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   6000   6001 I Container: "
            "LOC_REG_PASSTHROUGH kind=wifi cb=android.location.X"],
        expect=("proxy_passthrough_unknown_kind",))
    add("disabled_active", "disabled",
        mutate_log=lambda ls: _replace_first(
            ls, "LOC_STATE_CHANGED active=false", "LOC_STATE_CHANGED active=true"),
        expect=("proxy_state_active_in_disabled",))
    add("disabled_cleanup_after_done", "disabled",
        mutate_log=lambda ls: _move_after(ls, "SMOKE LOC_PROXY cleanup",
                                         "SMOKE LOC_PROXY done"),
        expect=("proxy_cleanup_after_done",))
    add("disabled_diag_pid", "disabled",
        mutate_diag=lambda ls: _replace_first(ls, " 4000   4001", " 4002   4001"),
        expect=("proxy_diag_pid",))
    add("disabled_diag_not_ok", "disabled",
        mutate_diag=lambda ls: _replace_first(ls, " ok=true", " ok=false"),
        expect=("proxy_diag_not_ok",))
    add("disabled_lifecycle_present", "disabled",
        mutate_diag=lambda ls: ls + [
            "12-05 10:00:09.000   4000   4001 I Container: "
            "LOC_PROXY_LIFECYCLE run_id=loc-20261205-100000-disabled enabledPushes=2 "
            "clearBefore=2 afterClear=2 clearAfter=2 clearPushThreadAlive=false "
            "afterReenable=4 afterReplace=5 sameManagers=true "
            "replacedFixOk=true replacedWifiOk=true cancelDelivered=0 "
            "siblingDelivered=1 siblingOk=true budgetPushes=3 ok=true"],
        expect=("proxy_lifecycle_in_disabled",))
    add("disabled_crosscheck", "disabled",
        mutate_diag=lambda ls: _replace_first(
            ls, "locationPushes=0", "locationPushes=5"),
        expect=("proxy_crosscheck",))

    # ---- GATE-5 lifecycle 强校验
    add("lifecycle_fifth_state", "lifecycle",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   6000   6001 I Container: "
            "LOC_STATE_CHANGED active=false gen=5 regs=0"],
        expect=("lifecycle_state_seq",))
    add("lifecycle_clear_counter", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "clearBefore=2", "clearBefore=3"),
        expect=("lifecycle_push_sequence",))
    add("lifecycle_clear_thread", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle",
            "clearPushThreadAlive=false", "clearPushThreadAlive=true"),
        expect=("lifecycle_clear_thread_alive",))
    add("lifecycle_cancel_reqid", "lifecycle",
        mutate_diag=lambda ls: _replace_in(
            ls, "LOC_PROXY_LIFECYCLE", "cancelReqId=reqId=3",
            "cancelReqId=reqId=9"),
        expect=("lifecycle_cancel_reqid",))
    add("lifecycle_cancel_cause", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_CURRENT_CANCELLED", "cause=explicit_cancel",
            "cause=timeout"),
        expect=("lifecycle_cancel_cause",))
    add("lifecycle_budget", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "budgetPushes=2", "budgetPushes=5"),
        expect=("lifecycle_budget",))
    add("lifecycle_managers", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "sameManagers=true",
            "sameManagers=false"),
        expect=("lifecycle_log_sameManagers",))
    add("lifecycle_passthrough", "lifecycle",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   6000   6001 I Container: "
            "LOC_REG_PASSTHROUGH kind=gps cb=android.location.X"],
        expect=("lifecycle_passthrough_present",))
    add("lifecycle_crosscheck", "lifecycle",
        mutate_diag=lambda ls: _replace_in(
            ls, "LOC_PROXY_LIFECYCLE", "afterReplace=5", "afterReplace=6"),
        expect=("lifecycle_crosscheck",))
    add("lifecycle_cleanup_missing", "lifecycle",
        mutate_diag=lambda ls: _drop(ls, "LOC_PROXY_CLEANUP"),
        expect=("proxy_diag_cleanup_count",))

    # ---- R43 GATE-6 槽位清理证明
    add("cleanup_push_inactive", "coherent",
        mutate_log=lambda ls: _drop_first(ls, "LOC_PROFILE_PUSH process="
                                         "com.elegy.guestapp:remote"),
        expect=("cleanup_push_inactive",))
    add("cleanup_targets_mismatch", "coherent",
        mutate_diag=lambda ls: _replace_first(
            ls, "targets=2 expected=2", "targets=1 expected=2"),
        expect=("cleanup_targets",))
    # ---- R44 GATE-6 权威清理版本 join / appliedActive / summary 计数
    add("cleanup_applied_active", "coherent",
        mutate_log=lambda ls: _replace_in_first(
            ls, "LOC_PROFILE_PUSH process=com.elegy.guestapp pkg="
                "com.elegy.guestapp found=false",
            "appliedActive=false", "appliedActive=true"),
        expect=("cleanup_applied_active",))
    add("cleanup_clear_found_false", "coherent",
        mutate_log=lambda ls: _replace_in_first(
            ls, "LOC_PROFILE_CLEAR pkg=com.elegy.guestapp ",
            "found=true", "found=false"),
        expect=("cleanup_clear_found",))
    add("cleanup_clear_missing", "coherent",
        mutate_log=lambda ls: _drop_first(
            ls, "LOC_PROFILE_CLEAR pkg=com.elegy.guestapp "),
        expect=("cleanup_clear_count",))
    add("cleanup_summary_targets", "coherent",
        mutate_log=lambda ls: _replace_in_first(
            ls, "LOC_SUMMARY_CLEANUP run_id=loc-20261205-100000-coherent "
                "scene=coherent pkg=com.elegy.guestapp ",
            "targets=2 expected=2", "targets=1 expected=2"),
        expect=("summary_cleanup_targets",))
    add("cleanup_host_targets", "coherent",
        mutate_diag=lambda ls: _replace_in_first(
            ls, "pkg=com.elegy.guestapp ok=true existed=true",
            "targets=2 expected=2", "targets=1 expected=2"),
        expect=("cleanup_targets",))
    # ---- R44 GATE-5 全部规则结果 / 受保护证据的阶段边界
    add("rule_result_after_summary_done", "coherent",
        mutate_log=lambda ls: _move_after(ls, "L08 state=",
                                          "LOC_SUMMARY_DONE"),
        expect=("summary_done_before_guest_result",))
    add("evidence_after_host_done", "coherent",
        mutate_diag=lambda ls: _move_after(ls, "LOC_CELL_RAW ",
                                           "LOC_HOST_DONE"),
        expect=("evidence_after_host_done",))
    add("cleanup_version_split", "coherent",
        mutate_log=lambda ls: _replace_in_first(
            ls, "LOC_PROFILE_PUSH process=com.elegy.guestapp pkg="
                "com.elegy.guestapp found=false",
            "registryVersion=1796445569100000 pendingVersion="
            "1796445569100000 publishedVersion=1796445569100000 "
            "appliedVersion=1796445569100000",
            "registryVersion=1796445569199000 pendingVersion="
            "1796445569199000 publishedVersion=1796445569199000 "
            "appliedVersion=1796445569199000"),
        expect=("cleanup_push_version_split",))
    # ---- R43 GATE-8 RMC/GGA 同 fix
    add("nmea_rmc_drift_14", "coherent",
        mutate_diag=lambda ls: _shift_rmc_time(ls, 1400),
        expect=("nmea_rmc_gga_time",))
    add("nmea_rmc_gga_dual_drift_14", "coherent",
        mutate_diag=lambda ls: _shift_gga_rmc_time(ls, 1400),
        expect=("nmea_fix_time_mismatch",))
    add("nmea_rmc_prev_day", "coherent",
        mutate_diag=lambda ls: _map_sentences(
            ls, lambda x: _refresh_checksum(x.replace(",051226,", ",041226,"))
            if x.startswith("$GPRMC,") else x),
        expect=("nmea_date_shift",))
    # ---- R43 GATE-9 扫描观测时间先序
    add("wifi_raw_time_after_conn", "coherent",
        mutate_diag=lambda ls: _shift_header_time(
            ls, "LOC_WIFI_CONN", -1500),
        expect=("wifi_raw_time_after_conn",))
    add("wifi_raw_boot_after_conn_1ns", "coherent",
        mutate_diag=lambda ls: _wifi_raw_boot_offset_from_conn(ls, 1),
        expect=("wifi_raw_boot_after_conn",))
    add("wifi_raw_boot_equal_conn", "coherent",
        mutate_diag=lambda ls: _wifi_raw_boot_offset_from_conn(ls, 0),
        expect=("wifi_raw_boot_after_conn",))
    # ---- R43 GATE-10 跳变时机
    add("neg_jump_delayed", "neg_jump",
        mutate_diag=lambda ls: _shift_sample_lat(ls, "seq=8", -0.1),
        expect=("neg_jump_late",))
    # ---- R43 GATE-11 代理阶段先后序 / sibling 精确性
    add("disabled_passthrough_after_done", "disabled",
        mutate_log=lambda ls: _move_after(
            ls, "LOC_REG_PASSTHROUGH kind=location", "SMOKE LOC_PROXY done"),
        expect=("disabled_after_cleanup",))
    add("disabled_passthrough_between_cleanup_done", "disabled",
        mutate_log=lambda ls: _move_after(
            ls, "LOC_REG_PASSTHROUGH kind=location",
            "SMOKE LOC_PROXY cleanup"),
        expect=("disabled_after_cleanup",))
    add("proxy_installed_after_done", "disabled",
        mutate_log=lambda ls: _move_after(
            ls, "SMOKE LOC_PROXY installed", "SMOKE LOC_PROXY done"),
        expect=("proxy_phase_order",))
    add("lifecycle_header_pid_wrong", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "  6000   6001",
            "  6100   6101"),
        expect=("lifecycle_log_event_pid",))
    add("lifecycle_delivery_provider_wrong", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_CURRENT_DELIVERED", "provider=gps", "provider=network"),
        expect=("lifecycle_delivery_provider",))
    add("proxy_diag_noexception_false", "disabled",
        mutate_diag=lambda ls: _replace_in(
            ls, "LOC_PROXY_CLEANUP", "noException=true",
            "noException=false"),
        expect=("proxy_diag_teardown",))
    add("proxy_shared_drain_false", "disabled",
        mutate_log=lambda ls: _replace_last_line(
            ls, "SMOKE LOC_PROXY cleanup", "drainOk=true", "drainOk=false"),
        expect=("proxy_teardown",))
    add("lifecycle_duration_ok_false", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "durationOk=true",
            "durationOk=false"),
        expect=("lifecycle_log_durationOk",))
    add("lifecycle_cancel_a_false", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "cancelAOk=true",
            "cancelAOk=false"),
        expect=("lifecycle_log_cancelAOk",))
    add("lifecycle_retire_raw_missing", "lifecycle",
        mutate_log=lambda ls: _drop(
            ls, "LOC_RETIRE_RAW regId=101 "),
        expect=("retire_raw_count",))
    add("lifecycle_retire_raw_regid", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_RETIRE_RAW regId=101 ", "regId=101", "regId=999"),
        expect=("retire_raw_count",))
    add("lifecycle_retire_raw_deliveries", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_RETIRE_RAW regId=101 ", "deliveries=2", "deliveries=3"),
        expect=("retire_raw_mismatch",))
    add("lifecycle_retire_raw_gen", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_RETIRE_RAW regId=101 ", "gen=4", "gen=5"),
        expect=("retire_raw_gen",))
    add("lifecycle_retire_unreg_missing", "lifecycle",
        mutate_log=lambda ls: _drop(ls, "LOC_UNREG regId=102 "),
        expect=("retire_unreg_count",))
    # ---- R44 GATE-13/14：完整原始文本扫描 / 前导空格 / 标点 / talker / 共享崩溃
    add("privacy_unparsed_line", "coherent",
        mutate_log=lambda ls: ls + ["vendor dump: lat=39.9087"],
        expect=("privacy_leak", "lat"))
    add("privacy_alias_punct", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: "
            "scanTimestampUs=123456]"],
        expect=("privacy_leak", "scanTimestampUs"))
    add("privacy_nmea_talker_gn", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I GnssLog: $GNRMC,123519,A,"
            "4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A"],
        expect=("privacy_leak", "nmea_raw"))
    add("namespace_leading_space_vendor", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor:   LOC_NOT_A_REAL_EVENT"],
        expect=("unknown_loc_event",))
    add("crash_assertion_tag_shared_ok", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000  5100  5100 A Assertion: normal message"],
        should_fail=False)
    add("lifecycle_sibling_dup", "lifecycle",
        mutate_log=lambda ls: _dup(ls, "LOC_CURRENT_DELIVERED provider=gps "
                                      "reqId=2"),
        expect=("lifecycle_sibling_exact",))
    add("lifecycle_retire_regid_dup", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "regId_101_", "regId_102_"),
        expect=("lifecycle_retire_regid_dup",))
    # ---- R43 GATE-12 流计数闭环
    add("proxy_gnss_chain", "lifecycle",
        mutate_diag=lambda ls: _replace_in(
            ls, "LOC_PROXY_CLEANUP", "gnssAfterUnreg=1", "gnssAfterUnreg=0"),
        expect=("proxy_diag_gnss_chain",))

    # ---- R45 GATE-5：受保护的 coherence / isolation 证据必须早于 HOST_DONE
    add("coherence_after_host_done", "coherent",
        mutate_diag=lambda ls: _move_after(
            ls, "REMOTE_LOC_COHERENT ", "LOC_HOST_DONE"),
        expect=("evidence_after_host_done",))
    add("isolation_after_host_done", "coherent",
        mutate_diag=lambda ls: _move_after(
            ls, "DUAL_GUEST_LOC_ISOLATED ", "LOC_HOST_DONE"),
        expect=("evidence_after_host_done",))

    # ---- R45 GATE-6：appliedActive 必须显式；权威 clear 必须在场景窗口内
    add("cleanup_applied_active_missing", "coherent",
        mutate_log=lambda ls: _replace_in_first(
            ls, "LOC_PROFILE_PUSH process=com.elegy.guestapp pkg="
                "com.elegy.guestapp found=false",
            " appliedActive=false", ""),
        expect=("profile_push_applied_active_missing",))
    add("cleanup_clear_before_scene", "coherent",
        mutate_log=lambda ls: _move_before(
            ls, "LOC_PROFILE_CLEAR pkg=com.elegy.guestapp ",
            "LOC_SCENE_START "),
        expect=("cleanup_clear_outside_window",))

    # ---- R45 GATE-8：GPS fix 时间及其回显整体移动 1.4 s，NMEA 不变
    add("nmea_fix_time_shift_14", "coherent",
        mutate_diag=lambda ls: _shift_all_wall(ls, 1400),
        expect=("nmea_utc_misaligned",))

    # ---- R45 GATE-11：paired 阶段 / registry PID / replacement generation
    add("disabled_passthrough_before_installed", "disabled",
        mutate_log=lambda ls: _move_before(
            ls, "LOC_REG_PASSTHROUGH kind=location",
            "SMOKE LOC_PROXY installed "),
        expect=("disabled_before_installed",))
    add("lifecycle_registry_pid_wrong", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY registry", "  6000   6001", "  6100   6101"),
        expect=("lifecycle_registry_pid",))
    add("lifecycle_log_after_cleanup", "lifecycle",
        mutate_log=lambda ls: _move_after(
            ls, "SMOKE LOC_PROXY lifecycle", "SMOKE LOC_PROXY cleanup "),
        expect=("lifecycle_log_after_cleanup",))
    add("lifecycle_sibling_gen3", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_CURRENT_DELIVERED provider=gps reqId=2 generation=4",
            "generation=4 nonNull=true", "generation=3 nonNull=true"),
        expect=("lifecycle_sibling_exact",))
    add("lifecycle_sibling_nonnull_missing", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_CURRENT_DELIVERED provider=gps reqId=2 generation=4",
            "nonNull=true", ""),
        expect=("lifecycle_sibling_nonnull",))

    # ---- R45 GATE-12：退役/注销记录 PID + DONE 前阶段 + 全量 teardown 标志
    add("lifecycle_retire_raw_pid", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_RETIRE_RAW regId=101 ", "  6000   6001", "  6100   6101"),
        expect=("retire_raw_pid",))
    add("lifecycle_retire_raw_after_done", "lifecycle",
        mutate_log=lambda ls: _move_after(
            ls, "LOC_RETIRE_RAW regId=101 ", "SMOKE LOC_PROXY done "),
        expect=("retire_raw_after_done",))
    add("lifecycle_unreg_pid", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_UNREG regId=102 ", "  6000   6001", "  6100   6101"),
        expect=("retire_unreg_pid",))
    add("lifecycle_drain_false", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "drainOk=true", "drainOk=false"),
        expect=("lifecycle_log_drainOk",))
    add("lifecycle_noexception_false", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "noException=true",
            "noException=false"),
        expect=("lifecycle_log_noException",))
    add("lifecycle_cancel_b_false", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "SMOKE LOC_PROXY lifecycle", "cancelBOk=true",
            "cancelBOk=false"),
        expect=("lifecycle_log_cancelBOk",))

    # ---- R45 PROBE-4：GSV 页序与页体归属
    add("gsv_page_order", "coherent",
        mutate_diag=lambda ls: _swap_first_lines(
            ls, "sentence=$GPGSV,2,1", "sentence=$GPGSV,2,2"),
        expect=("nmea_gsv_page_order",))
    add("gsv_page_body_swap", "coherent",
        mutate_diag=_swap_gsv_bodies,
        expect=("nmea_gsv_page_body",))

    # ---- R45 PROBE-6：阴性故障必须是精确 XOR 0xFF
    add("nmea_checksum_wrong_mask", "neg_bad_nmea_checksum",
        mutate_diag=lambda ls: _xor_sentences(ls, 0x01),
        expect=("nmea_checksum_scene",))

    # ---- R45 GATE-13：尾随标点 / 标签冒号 / 连字符与点分 MAC
    add("privacy_alias_trailing_dot", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: scanTimestampUs=123456."],
        expect=("privacy_leak", "scanTimestampUs"))
    add("privacy_ip_trailing_dot", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: peer 10.0.0.1."],
        expect=("privacy_leak", "ipv4"))
    add("privacy_ipv6_label", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: addr:2001:db8::1"],
        expect=("privacy_leak", "ipv6"))
    add("privacy_mac_hyphen", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: mac aa-bb-cc-dd-ee-ff"],
        expect=("privacy_leak", "mac"))
    add("privacy_mac_cisco_dotted", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: mac aabb.ccdd.eeff"],
        expect=("privacy_leak", "mac"))

    # ---- R45 GATE-14：内部 CR 的同一条记录边界
    add("crash_internal_cr_assert", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000  5100  5100 A DEBUG   : "
            "Assertion failed\rcontinued"],
        expect=("crash_record", "assert"))
    add("crash_cr_tombstone_not_record", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000  5100  5100 I Foo     : normal\r"
            "*** *** ***"],
        should_fail=False)

    # ---- R46 GATE-5：受保护证据必须同时满足行序与诊断时间戳 <= DONE
    add("evidence_time_after_host_done", "coherent",
        mutate_diag=lambda ls: _shift_header_time(ls, "LOC_CELL_RAW ", 30000),
        expect=("evidence_time_after_host_done",))

    # ---- R46 GATE-6：权威 clear -> 匹配 slot pushes -> package receipt
    add("cleanup_clear_after_push", "coherent",
        mutate_log=lambda ls: _move_after(
            ls, "LOC_PROFILE_CLEAR pkg=com.elegy.guestapp ",
            "LOC_PROFILE_PUSH process=com.elegy.guestapp:remote pkg="
            "com.elegy.guestapp found=false"),
        expect=("cleanup_clear_after_push",))
    add("cleanup_push_after_receipt", "coherent",
        mutate_log=lambda ls: _shift_header_time(
            ls, "LOC_PROFILE_PUSH process=com.elegy.guestapp pkg="
                "com.elegy.guestapp found=false", 30000),
        expect=("cleanup_push_after_receipt",))
    add("cleanup_receipt_before_clear", "coherent",
        mutate_diag=lambda ls: _shift_header_time(
            ls, "LOC_HOST_CLEANUP ", -30000),
        expect=("cleanup_receipt_before_clear",))

    # ---- R46 GATE-8：GPS fix 提前 10 ms 必须被精确厘秒截断拒绝
    add("nmea_fix_minus_10ms", "coherent",
        mutate_diag=lambda ls: _shift_sample_time(
            ls, "source=listener reqProvider=gps retProvider=gps seq=7 ", -10),
        expect=("nmea_utc_misaligned",))

    # ---- R46 GATE-11：lifecycle 阶段边界 / 全 replacement 代 sibling 计数
    add("lifecycle_log_before_installed", "lifecycle",
        mutate_log=lambda ls: _move_before(
            ls, "SMOKE LOC_PROXY lifecycle", "SMOKE LOC_PROXY installed "),
        expect=("lifecycle_log_before_installed",))
    add("lifecycle_sibling_before_cancel_dup", "lifecycle",
        mutate_log=lambda ls: _insert_line_before(
            ls, "LOC_CURRENT_CANCELLED",
            "12-05 10:00:08.000  6000  6001 I Container: "
            "LOC_CURRENT_DELIVERED provider=gps reqId=2 generation=4 "
            "nonNull=true"),
        expect=("lifecycle_sibling_exact",))
    add("lifecycle_sibling_between_cleanup_done", "lifecycle",
        mutate_log=lambda ls: _move_after(
            ls, "LOC_CURRENT_DELIVERED provider=gps reqId=2",
            "SMOKE LOC_PROXY cleanup "),
        expect=("lifecycle_sibling_between_cleanup_done",))
    add("lifecycle_sibling_before_installed", "lifecycle",
        mutate_log=lambda ls: _move_before(
            ls, "LOC_CURRENT_DELIVERED provider=gps reqId=2",
            "SMOKE LOC_PROXY installed "),
        expect=("lifecycle_sibling_before_installed",))

    # ---- R46 GATE-12：退役/注销 join 活跃 registration + START/summary 边界
    add("lifecycle_retire_raw_before_start", "lifecycle",
        mutate_log=lambda ls: _move_before(
            ls, "LOC_RETIRE_RAW regId=101 ", "SMOKE LOC_PROXY start "),
        expect=("retire_raw_before_start",))
    add("lifecycle_retire_raw_after_summary", "lifecycle",
        mutate_log=lambda ls: _move_after(
            ls, "LOC_RETIRE_RAW regId=101 ", "SMOKE LOC_PROXY lifecycle "),
        expect=("retire_raw_after_summary",))
    add("lifecycle_retire_raw_unobserved_gen", "lifecycle",
        mutate_log=lambda ls: _replace_in(
            ls, "LOC_RETIRE_RAW regId=101 ", "gen=4", "gen=2"),
        expect=("retire_raw_generation",))
    add("lifecycle_unreg_after_summary", "lifecycle",
        mutate_log=lambda ls: _move_after(
            ls, "LOC_UNREG regId=102 ", "SMOKE LOC_PROXY lifecycle "),
        expect=("retire_unreg_after_summary",))

    # ---- R46 GATE-1/13：标签后裸 IPv6 / 显式正号数值别名
    add("privacy_ipv6_hex_label", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: "
            "face:2001:db8:0:0:0:0:0:1"],
        expect=("privacy_leak", "ipv6"))
    add("privacy_alias_plus_sign", "coherent",
        mutate_log=lambda ls: ls + [
            "12-05 10:00:09.000   900   900 I Vendor: "
            "scanTimestampUs=+123456. lat=+39.9087"],
        expect=("privacy_leak", "scanTimestampUs"))

    failed = 0
    pair_fail = 0
    names = [c[0] for c in cases]
    if len(set(names)) != len(names):
        pair_fail += 1
        print("SELFTEST_PAIR_FAIL duplicate_case_names")
    # P1-17：独立声明的用例 ID 有序清单（SELFTEST_CASE_IDS 是写死的常量，
    # 不从 cases 推导）。删掉任一用例、改名或调序都会使长度/逐项比较失败。
    declared_ids = list(SELFTEST_CASE_IDS)
    if len(set(declared_ids)) != len(declared_ids):
        pair_fail += 1
        print("SELFTEST_PAIR_FAIL declared_case_ids_duplicate")
    if names != declared_ids:
        pair_fail += 1
        print("SELFTEST_PAIR_FAIL case_ids got=%d want=%d first=%s"
              % (len(names), len(declared_ids),
                 next((a for a, b in zip(names, declared_ids) if a != b),
                      "none")))
    # 独立构造预期顺序（执行前），绝不在循环里用自身索引自证。
    # 独立声明的期望有序身份列表（执行前构造）：(index, name, mode, run_id,
    # expect)。_run_case 返回它**实际执行**的身份，两者必须逐项一致。
    def _mode_of(scene_name):
        return "scene" if scene_name in SCENES else scene_name

    want_order = [(i, c[0], _mode_of(c[1]), c[7], c[4])
                  for i, c in enumerate(cases)]
    executed = [None] * len(cases)
    for idx, (name, scene, d, l, expect, should_fail, crash, rid, anchor) in \
            enumerate(cases):
        ok, why, ident = _run_case(name, scene, d, l, expect, should_fail,
                                   crash, rid, anchor)
        executed[idx] = (idx, ident["name"], ident["mode"], ident["run_id"],
                         ident["expect"], ok)
        if not ok:
            failed += 1
            print("SELFTEST_FAIL %s: %s" % (name, why))
    if any(x is None for x in executed):
        pair_fail += 1
        print("SELFTEST_PAIR_FAIL missing_slot")
    got_order = [x[:5] for x in executed if x is not None]
    if got_order != want_order:
        pair_fail += 1
        print("SELFTEST_PAIR_FAIL identity got=%s want=%s"
              % (len(got_order), len(want_order)))
    executed_ids = [x[1] for x in executed if x is not None]
    if executed_ids != declared_ids:
        pair_fail += 1
        print("SELFTEST_PAIR_FAIL executed_ids got=%d want=%d"
              % (len(executed_ids), len(declared_ids)))
    # 有效正例/负例对照：证明 runner 不是恒真，也不是恒假。
    ctl = Synth("coherent")
    ctl_ok, _ctl_why, _ctl_id = _run_case(
        "ctl_positive", "coherent", list(ctl.diag), list(ctl.log), None, False,
        None, ctl.run_id)
    ctl_bad, _ctl_why, _ctl_id = _run_case(
        "ctl_negative", "coherent", list(ctl.diag), list(ctl.log),
        ("definitely_absent",), True, None, ctl.run_id)
    if not ctl_ok or ctl_bad:
        pair_fail += 1
        print("SELFTEST_PAIR_FAIL control:%s/%s" % (ctl_ok, ctl_bad))

    if failed or pair_fail:
        print("SELFTEST FAIL failed=%d pair=%d total=%d"
              % (failed, pair_fail, len(cases)))
        return 1
    print("SELFTEST PASS cases=%d temp_files=0" % len(cases))
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main(sys.argv[1:]))
    except SystemExit:
        raise
    except BaseException as e:
        print("FAIL uncaught:%s: %s" % (type(e).__name__, e))
        sys.exit(1)
