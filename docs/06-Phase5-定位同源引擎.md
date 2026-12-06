# Phase 5：宿主侧定位同源引擎与 Binder 代理

> 范围：`host/app/src/main/java/com/elegy/container/location/` 与 `:hs` 配置同步、
> API31–36 的 location/phone/wifi 代理。Phase 1–4 的 `18/18 FIXED` 与
> `verify_phase12.sh` 103 项门禁不变。
>
> 锁定基线：`app-probe.apk` = `52fdea3f12abd5e5c574b5dab7407ad86aa8482842a3701d77b975c20c9c7a0d`；
> `io_hook.c` = `4ed3404e319c393af5fd7f15cd91332666135ad195d055a2dc43cf588b81d95f`；
> `expected_gates.txt` = `7d08c62cda7cb6e7e7caf8587a2a73345518a4f8065abe2bc872905ddc2c4a4a`（103 条唯一硬门禁）；
> 冻结清单：`artifacts/r49-freeze-20261206-014721/frozen_sha256.txt`（112 项，复核 112/112 OK、0 警告）。
>
> R49 安全审计 **`5/5 PASS`**（`P5-REG` / `P5-ENG` /
> `P5-PROXY` / `P5-PROBE` / `P5-GATE`，全部 0 P0）；唯一 P1 为 `diag_*.txt` 诊断快照的
> 40 处合成预设 BSSID（标准 logcat/cleanup 0 泄露）。

## 1. 默认关闭、身份隔离与包隔离

- 没有 `:hs` profile 或 `enabled=false` 时，三个服务代理全部原样调用原始 Binder。
- `RegistryProvider` 配置接口：
  - `M_SET_LOCATION_PROFILE = "setLocationProfile"`
  - `M_GET_LOCATION_PROFILE = "getLocationProfile"`
  - `M_CLEAR_LOCATION_PROFILE = "clearLocationProfile"`
  - `M_AUTH_HOST_CONTROL = "authHostControl"`（仅宿主主进程）
- **写/清除/注错**：只接受宿主主进程。`:hs` 校验调用 PID 的 `/proc/<pid>/cmdline`
  恰为宿主包名、PID 不在 `:p0..:p3` 槽位表，并校验 `authHostControl` 下发的
  一次性随机令牌（`:hs` 只存 SHA-256，令牌不落盘/不写日志）。auth 成功时把
  可信主进程 PID + `/proc/<pid>/stat` starttime 钉住；钉住的主进程仍存活时，
  其它 PID 的 auth 一律拒绝，管理调用也必须在钉住的 PID 上。
  槽位进程（客体）与 `:locprobe` 的写/清除/注错一律 `SecurityException`。
- **读取**：按 `Binder.getCallingPid()` 反查内部槽位表的真实
  `(pkg, slot, generation)`，只返回调用方所属客体自己的配置；来参 `pkg` 与自身
  不一致直接拒绝。未绑定槽位的非宿主进程返回 `ok=true / found=false /
  enabled=false`。宿主主进程调试读取才允许显式指定 `pkg`。
- **探针入口**（`runLocationProbe` / `locationSnapshot`）：与 `loadGuest` 一致，
  在槽位进程内用 `GuestRuntime` 复核
  `(slot, processName, generation, pkg)` 四元组；缺项、错包、错代次一律拒绝。
- 装载时 `loadGuest` 仍把该包 profile 随 Bundle 下传，槽位进程无需在 `:hs`
  同步等待装载时反向 call 回去。

## 2. 同源生成

`VirtualLocationEngine` 以 `SystemClock.elapsedRealtimeNanos()` 和 profile 的
`anchorElapsedNanos` 计算 `dt`；位置由单一连续可微轨迹函数
`positionAt(t) = (lat, lon, alt)` 给出，`speed`/`bearing` 用同一函数在
`dt=0.05s` 上的中心差分位移矢量计算（锚点处退化为前向差分），不再与位置无关地
伪造。四种 provider 在同一 `nowNanos` 上只允许精度包络内的确定性偏移：

| provider | accuracy |
|---|---|
| gps | 3.8–5.4 m |
| fused | 4.5–6.8 m |
| network | 12.0–18.5 m |
| passive | 跟随 gps/fused 精度 |

GNSS 可见 12 星：8 GPS + 2 BDS + 2 GLONASS；NMEA 只发 GP 语句，因此
`usedInFix` 仅 8 颗 GPS，`GGA` 星数、`GSA` 12 槽中的参与星、`GSV` 全部可见
GPS、`Location` extras `satellites` 全部严格等于 8。星座编码按 AOSP
`GnssStatus`：GPS SVID 1–32 / L1 1575.42 MHz；BDS SVID 1–63 / B1I
1561.098 MHz；GLONASS SVID 1–24 / L1 `1602.0 MHz + fcn * 0.5625 MHz`。

NMEA 五类语句同源：GGA/RMC/VTG 共用同一 Fix；GSA 只列参与解算的 GPS PRN；
GSV 多帧完整覆盖全部可见 GPS 的 PRN/仰角/方位角/CN0；每条 `$...*XX\r\n` 的 XX
为 `$` 与 `*` 之间全部 ASCII 字节 XOR。

高程遵循 NOAA/NGS `h(椭球) = H(MSL) + N(大地水准面差距)`：中国东部
`N = -1.2 m`，故 `H = h - N = h + 1.2`。`Location.getAltitude()` 为椭球高，
`getMslAltitudeMeters()`、GGA 海拔字段与 GGA 大地水准面差距使用同一 `N` 与
同一 MSL 值，符号/数值完全自洽。

CellInfoLte 用 `CellIdentityLte` 的 12 参构造显式写入 `"460"/"00"`；`mTimeStamp`
填 `elapsedRealtimeNanos()`（**纳秒**）。Wi-Fi 使用 `WifiSsid` + `ScanResult`：
API 33+ 走 `fromBytes`，API 31/32 走旧版 `createFromByteArray` /
`createFromAsciiEncoded`，构造后回读字节与文本双重校验，绝不静默退化为
`<unknown ssid>`。`ScanResult.timestamp` 按 AOSP 保持微秒。

`getScanResults` 按原方法返回类型适配：API 31–34 `List`，API 35–36
`ParceledListSlice`（含 wifi 模块重打包类），构造后用 `getList()` 回读校验。

## 3. faultMode（仅阴性反证）

| 模式 | 行为 | 预期 |
|---|---|---|
| `mock_flag` | `Location.setMock(true)`/反射 mMock | L01 HIT |
| `divergent_provider` | network 纬度 +0.45° | L03 HIT |
| `jump` | 单个监听流第 2 次及以后样本 +0.10° | L05 HIT |
| `bad_nmea_checksum` | 校验和 XOR 0xFF | L07 HIT |
| `gnss_cell_mismatch` | GnssStatus 星座内换号 + Cell MCC/CI + Wi-Fi SSID/BSSID 破坏 | 仅 L08 HIT |

`jump` 的计数保存在每个注册实例（`LocReg.samples`）内，引擎不再持有跨流全局
计数器。`gnss_cell_mismatch` 不改变 GGA/RMC/GSA/GSV 的经纬度、海拔、速度、
校验和，也不改变星数/usedInFix/CN0/仰角/方位角/载频，只改变 status 的 SVID
与 Cell/Wi-Fi 标识，因此 GGA 星数仍等于 usedInFix、GSV 总数仍等于 GPS 可见数，
L06 不命中，只有 L08 的 PRN/Cell/Wi-Fi 一致性检查命中。

## 4. 代理注册生命周期（P5-PROXY）

- 注册表按 `listener.asBinder()` 身份建键，并与配置代次 `generation` 绑定。
  停用/换代时在同一把锁内清理合成注册、取消已调度任务并关闭
  `container-loc-push` 线程；投递前在锁内复核“注册仍是当前对象 + 代次未变 +
  仍启用”。
- 停用期间收到真实注册时按原生 Binder 下发并记录；重新启用时先真实
  `unregister` 再迁移为合成注册，避免原生/合成双路推送。注销时真实
  `unregister` 始终下发（未注册过则吞掉框架的 IllegalArgumentException）。
- `IRemoteCallback` 使用系统 `android.os.RemoteCallback` 生成的真实
  `IRemoteCallback.Stub`（Binder）；不可用时向 AIDL 的 `@nullable` 第二参传
  `null`，绝不传非 Binder 的 Java Proxy 空壳。
- 电话代理只在 `enabled=true` 时改写 `ServiceManager` 缓存并清空
  `TelephonyManager.sITelephony`（强制重新经缓存解析），停用即恢复原生缓存；
  `linkToDeath` 直接转发给真实 Binder，服务死亡后清缓存并重新解析/包装，
  保持原生重连语义。
- `OnNmeaMessageListener.onNmeaReceived(String, long)` 的时间戳使用
  `engine.wallTimeMs()`（与 `Location.getTime()` 同一 Unix 纪元毫秒），不再把
  `elapsedRealtimeNanos` 当 Unix 毫秒。

## 5. 验证入口（真机，非模拟器）

```bash
export ANDROID_HOME=$HOME/Library/Android/sdk
GRADLE=$(ls -d $HOME/.gradle/wrapper/dists/gradle-8.14.3-all/*/gradle-8.14.3/bin/gradle)
$GRADLE :host:app:assembleProbe        # 本仓库无 assembleProbeDebug 变体
# 本仓库另有别名：:host:app:assembleProbeDebug -> assembleProbe

adb shell am start -n com.elegy.container/.debug.LocationProfileActivity \
  --es action selftest                 # SMOKE LOC_SELFTEST：引擎级
adb shell am start -n com.elegy.container/.debug.LocationProxyProbeActivity
                                       # SMOKE LOC_PROXY：:locprobe 进程 Binder 级
adb shell pm grant com.elegy.container android.permission.ACCESS_FINE_LOCATION
adb shell pm grant com.elegy.container android.permission.READ_PHONE_STATE
```

`LocationProxyProbeActivity` 在独立 `:locprobe` 进程构造最小 `GuestRuntime`，
配置只来自本进程 seed（`localProfileOnly=true`），并验证向 :hs 写配置被拒绝、
读取为空，证明管理入口隔离生效。随后验证 `getLastKnownLocation`、
`getCurrentLocation`、listener 周期推送、GNSS/NMEA 回调、Wi-Fi/Cell，以及
unregister 后 `container-loc-push` 线程退出。

## 6. R49 验证结果

### 6.1 Android 16 arm64 实机（`<serial>`）24/24

归档 `artifacts/location-consistency-20261206-015541-29583`：

- `SUMMARY scenes=6 proxy=2 pass=24 fail=0`；`gates.tsv` 24 条全 PASS。
- 覆盖 6 场景（coherent + `mock_flag` / `divergent_provider` / `jump` /
  `bad_nmea_checksum` / `gnss_cell_mismatch`）+ `disabled` 透传 + `lifecycle`
  enable→clear→re-enable/cancellable `getCurrentLocation`。
- 8/8 回放一致；跨 4 份归档的 30 文件全量脱敏重扫（`artifacts/r49-turn2-20261206-014749/leak_scan.txt`，其中本定位归档占 15 个文件：8 个 `logcat_*.txt`、6 个 `cleanup_*.txt`、1 个 `cleanup.txt`）录得 `leaks=0`、`scan_errors=0`，0 原始 IP/MAC 泄露。
- 关联总账：其余 4 项专项（`splitres-20261206-014837` / `hiddenapi-neg-20261206-014923` / `fortify-neg-20261206-014940` / `native-negative-20261206-021751`）全部 PASS；锁归档检查 `artifacts/lock-audit-20261206-024153` 录得 `135 PASS / 6 FAIL`（退出码 1，6 条 FAIL 全部源自 API31–33 外部广播可观测性限制）。
- 自测：Python 解析器 **227 项** + Bash 脚本 **120 项**，`0 警告`（`-W error`）。
- 引擎证据：GNSS `count=12 gps=8 used=8`；5 类 NMEA 同源；`acc=3.543/4.479/16.667`；
  `hasMslAlt=true mslAlt=43.300`；carrier `1575420032.0 Hz`；Wi-Fi/Cell 时间戳对齐。
- 阴性：5 种 faultMode 的 L01–L08 预期命中/不命中全部符合定义，0 意外崩溃。

### 6.2 16 KiB 模拟器抽检

归档 `artifacts/location-consistency-20261206-023744-86507`（`Ps16k_API35`，page=16384）：

- `gates.tsv` **20 PASS / 1 FAIL**；`coherent` 与 4 个负向场景全部 PASS，
  仅 `neg_gnss_cell_mismatch` 失败（缺失 GPS、Wi-Fi 与 CellInfo 证据，归档不足以单一归因于无小区信息）。
- 在 16 KiB 上验证了 `WifiSsid` / `ParceledListSlice` 所在的 coherent L01–L08 契约。
- 该失败表现为负向场景输入证据缺失（GPS/Wi-Fi/CellInfo 均缺），不能据此宣称 16 KiB 定位全量通过。

### 6.3 API31 模拟器抽检

- `artifacts/location-consistency-20261206-023641-84884`：8 PASS / 3 FAIL；归档共录得
  27 条原始定位样本（含 15 条 GPS 标记样本），因 API31 缺少 API34+ `Location.hasMslAltitude()`，
  全部被解析器以 `sample_msl_absent` 拒收，最终接受样本为空（`sample_cardinality:{}`），
  后续门禁连带失败。
- `artifacts/location-consistency-20261206-024103-90214`：重试运行，1 PASS / 1 FAIL，
  失败于 `DiagGateProvider unreachable`
  （`Could not find provider: com.elegy.container.diag`），不是定位结论。
- 因此 API31 模拟器未能完成全量实测；这不影响 API36 真机与 16 KiB 的上述结论。

### 6.4 R49 安全审计

| 项 | 结论 |
| --- | --- |
| `P5-REG`（管理入口/身份隔离） | PASS，0 P0 |
| `P5-ENG`（轨迹/星座/高程/NMEA 同源） | PASS，0 P0 |
| `P5-PROXY`（API31/32 SSID 工厂、单位、生命周期） | PASS，0 P0 |
| `P5-PROBE`（L01–L08 客体侧探针） | PASS，0 P0 |
| `P5-GATE`（门禁/回放/脱敏） | PASS，0 P0 |

汇总：**5/5 PASS，0 P0**；1 项 P1（40 处 `diag_*.txt` 合成 BSSID）见 §7。

## 7. 边界与 P1

- **P1（保留）**：`diag_*.txt` 受保护诊断快照保留 40 处合成预设 BSSID，分布在 6 个文件；
  标准 `logcat_*.txt` / `cleanup_*.txt` 均为 0 泄露。保留是为了 L08 的 PRN/Cell/Wi-Fi
  一致性反证可复现。
- **16 KiB**：仅在模拟器 `Ps16k_API35` 验证，尚无零售 16 KiB 真机；`user` 正式签名版
  ROM 尚未覆盖。
- **API31 定位**：`023641-84884` 录得的 27 条原始样本（含 15 条 GPS 标记样本）因缺少 API34+ `Location.hasMslAltitude()` 均被解析器以 `sample_msl_absent` 拒收致 `sample_cardinality:{}`，重试 `024103-90214` 失败于 `DiagGateProvider unreachable`，未能完成全量实测。
- **能力层**：应用层容器 + Binder / Native I/O（D1–D3）；不覆盖内核/HAL（D4）、基带（D5）、
  服务端 IP 地理核验（D6）、Play Integrity 硬件证明（D7）。同源定位是应用层兼容能力，
  不能替代真实 GNSS/基站信号或服务端风控。
- **回归**：Phase 5 代码不修改 `io_hook.c`；R49 七环境 `verify_phase12.sh` 仍为
  103/103（API36/34/35/35-16K）与 102/103、101/103、101/103（API31/32/33，原因见 `02`）。
