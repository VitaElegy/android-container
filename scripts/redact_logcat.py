#!/usr/bin/env python3
"""共享 logcat 脱敏、泄露复扫与崩溃检测器（验收脚本统一调用）。

契约（P5-GATE-1/GATE-13/GATE-14）：

* 输入永远是**非公开临时原始流**。本工具先对原始流做全量崩溃扫描，再对完整
  原始文本做统一隐私扫描，随后脱敏，写入**非发布临时文件**并再次复扫；只有
  复扫为零泄露时才原子 move 到调用方给定的归档路径。复扫发现任何泄露时
  **绝不发布**（目标路径不产生文件），只报告计数与类型，绝不回显泄露值。
* 脱敏对**所有 tag** 生效：IPv4（含 :port、/prefix、括号/引号/等号紧邻）、
  IPv6（含 `[addr]:port`、`[::]:443`、压缩 `::`、zone `%iface`、`/prefix`、
  内嵌 IPv4 的 `::ffff:192.0.2.1`）与 MAC 一律替换为 `<REDACTED_IP>` /
  `<REDACTED_MAC>`。没有标签白名单/黑名单。
* 隐私字段别名匹配允许紧邻标点/引号（如 `scanTimestampUs]`、`lat="39.9"`），
  覆盖全部 NMEA talker（`GPRMC`/`GNRMC`/`GLRMC`/`GARMC`/`GB*` 等）。
* 崩溃匹配（`crash_marker`）与 `location_consistency_parse.py` 共用同一实现；
  shell 侧通过 `--scan-crash` 直接调用本入口，Bash 不再维护第二套规则。

退出码：0 干净；2 检出泄露/复扫失败（未发布）；3 原始流检出崩溃（脱敏副本
已发布）；4 工具/IO 失败。崩溃与泄露同时出现时优先返回 2。
"""
import argparse
import ipaddress
import math
import os
import re
import sys
import tempfile

HEADER_RE = re.compile(
    r"^([0-9]{2})-([0-9]{2}) ([0-9]{2}):([0-9]{2}):([0-9]{2})\.([0-9]{3})"
    r" +([0-9]{1,7}) +([0-9]{1,7}) +([VDIWEFA]) +(.*)$", re.ASCII)
TAG_SPLIT_RE = re.compile(r"([^:]*?): (.*)$", re.S)

# GATE-1：MAC 三种合法形态都要命中——冒号分隔、连字符分隔、点分 Cisco。
# 前导只排除十六进制字符：`dstMac:02:00:...` 这类紧邻冒号的 MAC 必须命中；
# 合法的 8 组 IPv6 会先被 IPv6 规则整体吃掉，不会误伤。
MAC_RE = re.compile(
    r"(?<![0-9A-Fa-f])(?:"
    r"(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}"
    r"|[0-9A-Fa-f]{4}\.[0-9A-Fa-f]{4}\.[0-9A-Fa-f]{4}"
    r")(?![0-9A-Fa-f])", re.ASCII)
_OCTET = r"(?:25[0-5]|2[0-4][0-9]|1[0-9]{2}|[1-9]?[0-9])"
# GATE-1：IP 后紧跟句号/标点必须仍命中（`10.0.0.1.`）；前导仍拒绝点号，
# 避免从更长的点分串中间截断。
IPV4_RE = re.compile(
    r"(?<![0-9A-Za-z.])" + _OCTET + r"(?:\." + _OCTET + r"){3}"
    r"(?![0-9A-Za-z])(?!\.[0-9A-Za-z])", re.ASCII)
# 候选跨度：括号形式（可带 :port）、裸形式（可带 %zone 与 /prefix）。
# GATE-1：允许紧跟字段标签冒号（`addr:2001:db8::1`）；合法性由
# ipaddress.IPv6Address 判定，尾随标点由 `_ipv6_span` 逐个剥离后重试。
# 括号内容至少两个冒号才是地址形态（`[face]:...` 只是十六进制标签，绝不能
# 让括号分支吞掉紧随其后的真实地址）；port 后若还接地址字符则数字属于地址
# 分组，不能当 port 消费。
IPV6_SPAN_RE = re.compile(
    r"(?<![0-9A-Za-z.])(?:"
    r"\[[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]*\]"
    r"(?::[0-9]{1,5}(?![0-9A-Fa-f:.]))?"
    r"|[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]+(?:%[A-Za-z0-9_.-]+)?"
    r"(?:/[0-9]{1,3})?)", re.ASCII)

SIGNAL_RE = re.compile(r"\bSIG(?:SEGV|ABRT|BUS|FPE|ILL)\b", re.ASCII)
TOMBSTONE_HEAD = "*** *** ***"

# 禁露测量字段（与 location_consistency_parse.py 的 PRIVACY_KEYS 同义）。
PRIVACY_FLOAT = {"lat": "lat", "lon": "lon", "alt": "alt", "acc": "acc",
                 "accuracy": "acc", "speed": "speed", "speedMps": "speed",
                 "bearing": "bearing", "bearingDeg": "bearing",
                 "ownLat": "lat", "peerLat": "lat", "ownLon": "lon",
                 "peerLon": "lon", "distMeters": "alt"}
PRIVACY_INT = {"locTimeMs", "elapsedNs", "freq", "frequency", "earfcn",
               "ci", "tac", "scanTsUs", "ageUs", "scanTimestampUs"}
PRIVACY_KEYS = tuple(sorted(set(PRIVACY_FLOAT) | set(PRIVACY_INT) | {"bssid"}))
# GATE-13：数值别名扫描与后续标点分离——数值只吃到最后一个数字，尾随句号
# 绝不被吞进值里（`scanTimestampUs=123456.` 仍必须命中）；显式正号 `+` 与
# 负号同等识别（`scanTimestampUs=+123456.`）。bssid 单独按 MAC 形态捕获。
# 脱敏器与解析器共享同一套键/值正则，绝不维护第二份。
PRIVACY_VALUE_PATTERN = (
    r"(?:[+-]?[0-9]+(?:\.[0-9]+)?|[+-]?\.[0-9]+"
    r"|(?:[0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2})")
PRIVACY_KEY_RE = re.compile(
    r"""(?<![A-Za-z0-9_])(%s)=["']?(%s)(?![0-9A-Za-z_])"""
    % ("|".join(PRIVACY_KEYS), PRIVACY_VALUE_PATTERN), re.ASCII)
BSSID_RE = re.compile(r"^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$", re.ASCII)
INT_RE = re.compile(r"^[+-]?[0-9]+$", re.ASCII)
FLOAT_RE = re.compile(r"^[+-]?(?:[0-9]+(?:\.[0-9]+)?|\.[0-9]+)$", re.ASCII)
LOCATION_STR_RE = re.compile(
    r"Location\[[a-z]+\s+-?[0-9]{1,3}\.[0-9]{3,},-?[0-9]{1,3}\.[0-9]{3,}",
    re.ASCII)
# 全部 NMEA talker（GP/GN/GL/GA/GB/BD/QZ...）+ 句名，绝不只认 GP。
NMEA_RAW_RE = re.compile(r"\$[A-Z]{2}[A-Z0-9]{3},[^*\r\n]{1,200}\*[0-9A-Fa-f]{2}",
                         re.ASCII)
SSID_MARKERS = ("Beijing-Lab", "Shanghai-Lab", "TamperedNet",
                "CMCC-Office", "ChinaNet")

LEAK_TYPES = ("ipv4", "ipv6", "mac", "field", "location", "ssid", "nmea")


def _ipv6_span_ok(span):
    """严格合法 IPv6 跨度：剥括号/zone/prefix 后交给 ipaddress 判定。"""
    text = span
    if text.startswith("["):
        end = text.find("]")
        if end < 0:
            return False
        text = text[1:end]
    else:
        text = text.split("%", 1)[0]
    text = text.split("/", 1)[0]
    if not text or ":" not in text:
        return False
    try:
        ipaddress.IPv6Address(text)
    except ValueError:
        return False
    return True


def _ipv6_span(span):
    """返回跨度中**可替换的合法前缀**；尾随 `.`/`:` 标点逐个剥离后重试。

    `2001:db8::1.` 的候选跨度会吞掉句号，整体不是合法地址；剥离句号后
    必须仍按 IPv6 脱敏，绝不能因为尾随标点而漏掉地址本身。
    """
    text = span
    while text:
        if _ipv6_span_ok(text):
            return text
        if text[-1] in ".:":
            text = text[:-1]
            continue
        return None
    return None


def ipv6_spans(text):
    """合法 IPv6 的实际替换跨度（尾随标点不计入），按起点排序。

    GATE-1：候选跨度可能把标签一起吞进来（`face:2001:db8:0:0:0:0:0:1`、
    `"ip":2001:db8::1`、`[face]:2001:db8::1`）。整体解析失败时绝不允许
    跳过整段：必须在每个标签分隔符 `:` 之后重试地址后缀。
    """
    out = []
    for m in IPV6_SPAN_RE.finditer(text):
        start, end = m.start(), m.end()
        got = _ipv6_span(text[start:end])
        if got is not None:
            out.append((start, start + len(got)))
            continue
        for idx in range(start, end):
            if text[idx] != ":":
                continue
            got = _ipv6_span(text[idx + 1:end])
            if got is not None:
                out.append((idx + 1, idx + 1 + len(got)))
                break
    return out


def _span_list(pattern, text, accept):
    out = []
    for m in pattern.finditer(text):
        if accept(m.group(0)):
            out.append((m.start(), m.end()))
    return out


def _replace_spans(text, spans, repl):
    """按非重叠跨度替换；调用方保证 spans 已按起点排序。"""
    out = []
    pos = 0
    for start, end in sorted(spans):
        if start < pos:
            continue
        out.append(text[pos:start])
        out.append(repl)
        pos = end
    out.append(text[pos:])
    return "".join(out)


def _redact_fields(text):
    """测量字段值一律替换（保留 key 便于诊断），系统 Wi-Fi/telephony 日志同样生效。"""
    def repl(m):
        if _privacy_value_ok(m.group(1), m.group(2)):
            return m.group(1) + "=<REDACTED>"
        return m.group(0)

    return PRIVACY_KEY_RE.sub(repl, text)


def _redact_ssids(text):
    for marker in SSID_MARKERS:
        text = text.replace(marker, "<REDACTED_SSID>")
    return text


def _redact_text(text):
    # 顺序：IPv6 -> IPv4 -> MAC -> 测量字段 -> SSID 标记。IPv6 必须先删，否则
    # 8 组地址的尾部会被 MAC 规则切走一半；6 组裸 MAC 不是合法 IPv6。
    v6 = ipv6_spans(text)
    ip6 = len(v6)
    text = _replace_spans(text, v6, "<REDACTED_IP>")
    ip4 = len(IPV4_RE.findall(text))
    text = IPV4_RE.sub("<REDACTED_IP>", text)
    mac = len(MAC_RE.findall(text))
    text = MAC_RE.sub("<REDACTED_MAC>", text)
    text = _redact_fields(text)
    text = _redact_ssids(text)
    return text, ip4, mac, ip6


def _privacy_value_ok(key, value):
    if key in PRIVACY_FLOAT:
        kind = PRIVACY_FLOAT[key]
        if not FLOAT_RE.match(value):
            return False
        try:
            f = float(value)
        except ValueError:
            return False
        if not math.isfinite(f):
            return False
        if kind == "lat":
            return -90.0 <= f <= 90.0
        if kind == "lon":
            return -180.0 <= f <= 180.0
        return True
    if key in PRIVACY_INT:
        return bool(INT_RE.match(value))
    if key == "bssid":
        return bool(BSSID_RE.match(value))
    return False


def find_leaks(text):
    """返回泄露**类型**列表；空列表表示干净。绝不返回原始泄露值。"""
    hits = []
    for _s, _e in ipv6_spans(text):
        hits.append("ipv6")
    for _m in IPV4_RE.finditer(text):
        hits.append("ipv4")
    for _m in MAC_RE.finditer(text):
        hits.append("mac")
    for line in text.splitlines():
        for m in PRIVACY_KEY_RE.finditer(line):
            if _privacy_value_ok(m.group(1), m.group(2)):
                hits.append("field")
        if LOCATION_STR_RE.search(line):
            hits.append("location")
        for marker in SSID_MARKERS:
            if marker in line:
                hits.append("ssid")
                break
        if NMEA_RAW_RE.search(line):
            hits.append("nmea")
    return hits


def leak_types(hits):
    """把命中列表压成稳定顺序的类型集合（只含类型名）。"""
    return [kind for kind in LEAK_TYPES if kind in hits]


def crash_marker(level, msg):
    """与 Python/shell 共用 A/F/E 崩溃规则；返回 fatal/anr/assert/None。"""
    low = msg.lower()
    if level == "F":
        if TOMBSTONE_HEAD in msg or "fatal signal" in low \
                or "abort message:" in low or "fatal exception" in low:
            return "fatal"
        if SIGNAL_RE.search(msg) and ("signal" in low or "tombstone" in low
                                      or "crash" in low):
            return "fatal"
        return None
    if level in ("E", "A"):
        if "fatal exception" in low:
            return "fatal"
        if "anr in " in low:
            return "anr"
        if "fatal signal" in low:
            return "fatal"
        if level == "A" and (TOMBSTONE_HEAD in msg
                             or "abort message:" in low
                             or "assertion" in low
                             or "check failed:" in low):
            return "assert"
        if level == "A" and SIGNAL_RE.search(msg) \
                and ("signal" in low or "crash" in low or "abort" in low):
            return "fatal"
    return None


def find_crashes(text):
    """GATE-14：只按 LF 划分 threadtime 记录，仅剥离每行**末尾一个** CR。

    绝不用 str.splitlines()（它还会在内部 CR/垂直制表等处分行）：消息体里
    内嵌的 CR 属于同一条记录，原始捕获、归档复扫与离线回放必须看到完全
    相同的记录边界与分类结果。
    """
    hits = []
    for line in text.split("\n"):
        if line.endswith("\r"):
            line = line[:-1]
        m = HEADER_RE.match(line)
        if m:
            level = m.group(9)
            body = m.group(10)
            tm = TAG_SPLIT_RE.match(body)
            msg = tm.group(2) if tm else body
            kind = crash_marker(level, msg)
            if kind is not None:
                hits.append("%s:%s" % (level, kind))
            continue
        s = line.strip()
        for marker in ("Fatal signal", TOMBSTONE_HEAD, "FATAL EXCEPTION",
                       "ANR in "):
            if s.startswith(marker):
                hits.append("raw:" + marker.replace(" ", "_"))
                break
    return hits


def _read(path):
    with open(path, "rb") as fh:
        return fh.read().decode("utf-8", "surrogateescape")


def _prepare(raw):
    """纯函数：崩溃扫描 + 脱敏 + 预发布复扫决策。"""
    crashes = find_crashes(raw)
    redacted, ip4, mac, ip6 = _redact_text(raw)
    leaks = find_leaks(redacted)
    return dict(crashes=crashes, text=redacted, ip4=ip4, ip6=ip6, mac=mac,
                leaks=leaks)


def _publish(path, text):
    """写非发布临时文件 -> 逐字节复扫 -> 零泄露才原子 move。

    返回临时副本上检出的泄露类型列表；非空表示**未发布**且临时文件已清理。
    """
    parent = os.path.dirname(os.path.abspath(path)) or "."
    os.makedirs(parent, exist_ok=True)
    tmpd = tempfile.mkdtemp(prefix=".redact-tmp-", dir=parent)
    tmp = os.path.join(tmpd, "payload")
    try:
        os.chmod(tmpd, 0o700)
        fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
        with os.fdopen(fd, "wb") as fh:
            fh.write(text.encode("utf-8", "surrogateescape"))
            fh.flush()
            os.fsync(fh.fileno())
        # 复扫的是即将发布的**字节副本**，而不是内存字符串。
        leaks = find_leaks(_read(tmp))
        if leaks:
            os.unlink(tmp)
            os.rmdir(tmpd)
            return leaks
        os.replace(tmp, path)
        os.rmdir(tmpd)
        return []
    except BaseException:
        for victim in (tmp, tmpd):
            try:
                if os.path.isdir(victim):
                    os.rmdir(victim)
                else:
                    os.unlink(victim)
            except OSError:
                pass
        raise


def _fmt_leaks(hits):
    kinds = leak_types(hits)
    return "leaks=%d types=%s" % (len(hits), ",".join(kinds) or "none")


def _read_stdin():
    data = sys.stdin.buffer.read()
    return data.decode("utf-8", "surrogateescape")


def main(argv):
    ap = argparse.ArgumentParser(add_help=True)
    ap.add_argument("--raw")
    ap.add_argument("--out")
    ap.add_argument("--scan")
    ap.add_argument("--crash")
    ap.add_argument("--scan-crash")
    ap.add_argument("--selftest", action="store_true")
    args = ap.parse_args(argv)
    if args.selftest:
        return _selftest()
    try:
        if args.scan:
            hits = find_leaks(_read(args.scan))
            print("SCAN " + _fmt_leaks(hits))
            return 2 if hits else 0
        if args.scan_crash is not None:
            text = _read_stdin() if args.scan_crash == "-" \
                else _read(args.scan_crash)
            hits = find_crashes(text)
            print("CRASH hits=%d kinds=%s"
                  % (len(hits), ",".join(sorted({h.split(":")[-1]
                                                 for h in hits})) or "none"))
            return 3 if hits else 0
        if args.crash:
            hits = find_crashes(_read(args.crash))
            print("CRASH hits=%d kinds=%s"
                  % (len(hits), ",".join(sorted({h.split(":")[-1]
                                                 for h in hits})) or "none"))
            return 3 if hits else 0
        if not args.raw or not args.out:
            print("usage: --raw R --out O | --scan F | --scan-crash F|- | "
                  "--crash F")
            return 4
        plan = _prepare(_read(args.raw))
        summary = ("REDACT out=%s ipv4=%d ipv6=%d mac=%d crash=%d"
                   % (args.out, plan["ip4"], plan["ip6"], plan["mac"],
                      len(plan["crashes"])))
        if plan["leaks"]:
            # fail-closed：预发布复扫有泄露就绝不发布。
            print(summary + " leak=%d" % len(plan["leaks"]))
            print("REDACT_LEAK_BLOCKED " + _fmt_leaks(plan["leaks"]))
            return 2
        post = _publish(args.out, plan["text"])
        print(summary + " leak=%d" % len(post))
        if post:
            print("REDACT_LEAK_BLOCKED " + _fmt_leaks(post))
            return 2
        if plan["crashes"]:
            kinds = sorted({h.split(":")[-1] for h in plan["crashes"]})
            print("REDACT_CRASH hits=%d kinds=%s"
                  % (len(plan["crashes"]), ",".join(kinds)))
            return 3
        return 0
    except (OSError, ValueError) as exc:
        print("REDACT_FAIL %s: %s" % (type(exc).__name__, exc))
        return 4


def _selftest():
    """纯内存自测：全标签 IP/MAC、IPv6 形态、隐私别名、NMEA talker、崩溃。"""
    bad = 0
    total = 0

    def chk(label, cond):
        nonlocal bad, total
        total += 1
        if not cond:
            bad += 1
            print("REDACT_SELFTEST_FAIL %s" % label)

    line = ("12-05 10:00:00.000  3490  3586 E Tethering: dstMac: "
            "02:00:00:00:00:01 src4: /192.0.2.42 src46: /fe80::1 "
            "v6 [2001:db8::1]:443 if fe80::1%wlan0 net 192.168.0.0/24")
    out, ip4, mac, ip6 = _redact_text(line)
    chk("mac", "<REDACTED_MAC>" in out and mac == 1)
    chk("ipv4", "<REDACTED_IP>" in out and ip4 == 2)
    chk("ipv6-count", ip6 == 3)
    chk("no-raw-mac", not MAC_RE.search(out))
    chk("no-raw-ip", not IPV4_RE.search(out))
    chk("no-raw-ip6", not ipv6_spans(out))
    chk("no-raw-port", ":443" not in out and "wlan0" not in out)

    # GATE-1：完整 IPv6 形态（含 [::]:443 / 压缩 :: / zone / prefix / 内嵌 IPv4）
    for text in ("[::]:443", "::", "fe80::1%wlan0", "2001:db8::1/64",
                 "::ffff:192.168.0.1", "[2001:db8::1]:443",
                 "2001:0db8:0000:0000:0000:ff00:0042:8329"):
        red, _i4, _mac, n6 = _redact_text("x %s y" % text)
        chk("v6-" + text, n6 == 1 and "<REDACTED_IP>" in red
            and not find_leaks(red))

    # GATE-1：紧跟句号/标点或字段标签冒号的地址必须 100% 捕获。
    for text in ("10.0.0.1.", "peer 10.0.0.1, next", "2001:db8::1.",
                 "addr:2001:db8::1", "ip:fe80::1"):
        red, _i4, _mac, n6 = _redact_text("x %s y" % text)
        chk("punct-" + text, "<REDACTED_IP>" in red and not find_leaks(red))
    chk("punct-ipv4-leak", "ipv4" in find_leaks("x 10.0.0.1. y"))
    chk("punct-ipv6-leak", "ipv6" in find_leaks("x 2001:db8::1. y"))
    chk("label-ipv6-leak", "ipv6" in find_leaks("x addr:2001:db8::1 y"))
    # GATE-1/REG-4：标签前缀（纯十六进制/引号/括号）不得吞掉后续真实地址；
    # 整体解析失败后必须在标签分隔符之后重试，且仍只报告计数不回显泄露值。
    for text in ("face:2001:db8:0:0:0:0:0:1",
                 '"ip":2001:db8::1', "[addr]:2001:db8::1",
                 "[face]:2001:db8::1"):
        red, _i4, _mac, n6 = _redact_text("x %s y" % text)
        chk("v6-label-" + text, n6 == 1 and "2001:db8" not in red
            and not find_leaks(red))
        chk("v6-label-leak-" + text, "ipv6" in find_leaks("x %s y" % text))

    # GATE-1：连字符与点分 Cisco MAC 必须脱敏并复扫为零。
    for text in ("aa-bb-cc-dd-ee-ff", "AA-BB-CC-DD-EE-FF",
                 "aabb.ccdd.eeff"):
        red, _i4, mac, _n6 = _redact_text("x %s y" % text)
        chk("mac-form-" + text, mac == 1 and "<REDACTED_MAC>" in red
            and not find_leaks(red) and "mac" in find_leaks("x %s y" % text))

    # GATE-13：数值别名与其后的句号/标点必须分离。
    for text in ("scanTimestampUs=123456.", "scanTimestampUs=123456]",
                 "lat=39.9087.", 'lat="39.9087"'):
        chk("alias-punct-" + text, "field" in find_leaks("x " + text))
    red, _i4, _mac, _n6 = _redact_text("x scanTimestampUs=123456. y")
    chk("alias-punct-redact", "123456" not in red and "field" not in
        find_leaks("x " + red))
    # GATE-13：显式正号与负号同等识别，尾随标点仍留在匹配之外。
    for text in ("scanTimestampUs=+123456.", "scanTimestampUs=-123456.",
                 "lat=+39.9087.", "lat=-39.9087."):
        chk("alias-sign-" + text, "field" in find_leaks("x " + text))
    red, _i4, _mac, _n6 = _redact_text("x scanTimestampUs=+123456. y")
    chk("alias-plus-redact", "+123456" not in red and "<REDACTED>." in red
        and "field" not in find_leaks("x " + red))

    # 时间/版本/裸 MAC 不误判为 IPv6
    for text in ("12:39:26.047", "10:20:30", "E001.10.20.30",
                 "AU.VENDOR.23.4.0.11.00"):
        red, _i4, _mac, n6 = _redact_text(text)
        chk("v6-neg-" + text, n6 == 0 and red == text)

    for tag in ("XcdnEngine-N", "NetworkMonitor/100", "System.err", "WifiHal"):
        text = "12-05 10:00:00.000  9  9 I %s: peer=192.0.2.53 mac=aa:bb:cc:dd:ee:ff" % tag
        out, _i4, _mac, _i6 = _redact_text(text)
        chk("alltag-" + tag, "192.0.2.53" not in out
            and "aa:bb:cc:dd:ee:ff" not in out)

    keep = ("12-05 10:00:00.000  9  9 I AdrenoGLES-0: E001.10.20.30 "
            "branch AU.VENDOR.23.4.0.11.00 12:39:26.047 10:20:30")
    out, _i4, _mac, _i6 = _redact_text(keep)
    chk("version-time-untouched", "E001.10.20.30" in out
        and "AU.VENDOR.23.4.0.11.00" in out and "12:39:26.047" in out)

    crash_cases = [
        ("F", "*** *** *** *** *** ***", True),
        ("F", "Fatal signal 11 (SIGSEGV)", True),
        ("E", "FATAL EXCEPTION: main", True),
        ("E", "ANR in com.elegy.container", True),
        ("A", "abort message: not enough memory", True),
        ("A", "Check failed: state == READY", True),
        ("A", "Assertion failed: x", True),
        ("I", "SIGBUS handler registered", False),
        ("I", "ANR counter reset to 0", False),
        # GATE-14：tag 名恰好是 Assertion、级别 A 的普通消息不是崩溃。
        ("A", "normal message", False),
    ]
    for level, msg, want in crash_cases:
        got = crash_marker(level, msg) is not None
        chk("crash-%s-%s" % (level, msg.split()[0]), got == want)
    tag_line = ("12-05 10:00:02.000  5100  5100 A Assertion: normal message")
    chk("crash-tag-not-message", not find_crashes(tag_line))
    chk("crash-shared-sigabrt", bool(find_crashes(
        "12-05 10:00:02.000  5100  5100 A libc    : abort caught SIGABRT")))
    # GATE-14：只按 LF 划分记录；消息体内嵌 CR 的封装断言行仍属同一条
    # A 级记录，必须按 A 级断言判定；CR 后面的 markdown 文本不得另起记录。
    chk("crash-embedded-cr", bool(find_crashes(
        "12-05 10:00:02.000  5100  5100 A DEBUG   : "
        "Assertion failed: state\rcontinuation line")))
    chk("crash-cr-continuation-not-raw", not find_crashes(
        "12-05 10:00:02.000  5100  5100 I Foo     : normal message\r"
        "*** *** ***"))

    leak = "12-05 10:00:00.000  9  9 I Evil: bssid=8C:1A:BF:2E:10:01"
    chk("leak-field", bool(find_leaks(leak)))
    chk("leak-mac", bool(find_leaks("x aa:bb:cc:dd:ee:ff y")))
    chk("clean-redacted", not find_leaks(
        "x <REDACTED_MAC> <REDACTED_IP> bssid=<REDACTED_MAC>"))

    # GATE-13：紧邻标点/引号的测量别名必须命中。
    chk("leak-punct", bool(find_leaks("12-05 x y I V: scanTimestampUs=123456]")))
    chk("leak-quoted", bool(find_leaks('12-05 x y I V: lat="39.9087"')))
    chk("leak-paren", bool(find_leaks("12-05 x y I V: bssid=8C:1A:BF:2E:10:01)")))

    # GATE-13：全部 NMEA talker。
    for sent in ("$GPRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A",
                 "$GNRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A",
                 "$GLRMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A",
                 "$GARMC,123519,A,4807.038,N,01131.000,E,022.4,084.4,230394,003.1,W*6A",
                 "$GBGGA,123519,4807.038,N,01131.000,E,1,08,0.9,545.4,M,46.9,M,,*47",
                 "$BDGSV,1,1,01,01,40,083,46*4F"):
        chk("nmea-talker-" + sent[1:6], bool(find_leaks("x " + sent + " y")))

    # REG-4：泄露报告只含类型，绝不回显原始值。
    hits = find_leaks("peer=192.0.2.53 mac=aa:bb:cc:dd:ee:ff "
                      "bssid=8C:1A:BF:2E:10:01 lat=39.9")
    blob = " ".join(hits) + " " + _fmt_leaks(hits)
    chk("no-leak-echo", "192.0.2.53" not in blob
        and "aa:bb:cc:dd:ee:ff" not in blob
        and "8C:1A:BF:2E:10:01" not in blob and "39.9" not in blob)
    chk("leak-kinds", set(leak_types(hits)) == {"ipv4", "mac", "field"})

    # REG-4：预发布复扫 -> 可脱敏的字段/SSID/IP/MAC 一律替换；不可脱敏的
    # NMEA 原文仍必须拦截发布。
    field = _prepare("x freq=5180 rssi=-58 bssid=8C:1A:BF:2E:10:01 y")
    chk("redact-field", "freq=<REDACTED>" in field["text"]
        and "5180" not in field["text"] and not field["leaks"])
    ssid = _prepare("x Beijing-Lab-5G ChinaNet-BJ y")
    chk("redact-ssid", "<REDACTED_SSID>" in ssid["text"]
        and "Beijing-Lab" not in ssid["text"] and not ssid["leaks"])
    plan = _prepare("x $GPRMC,123519,A,4807.038,N,01131.000,E,022.4,"
                    "084.4,230394,003.1,W*6A y")
    chk("publish-blocked", bool(plan["leaks"]))
    ip_plan = _prepare("x peer=192.0.2.53 y")
    chk("publish-ip-redacted", not ip_plan["leaks"])
    clean = _prepare("x <REDACTED_IP> y")
    chk("publish-clean", not clean["leaks"])

    print("REDACT_SELFTEST %s cases=%d" % ("PASS" if bad == 0 else "FAIL",
                                           total))
    return 0 if bad == 0 else 1


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
