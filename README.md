# android-container

在普通 Android 应用进程中装载和运行客体 APK，无需 root。宿主 `com.elegy.container` 用预先声明的组件和进程槽位承接系统调度，为客体提供组件路由、文件路径映射和可配置的系统 API 行为。

**Android 12–16 · arm64-v8a · minSdk 31 · targetSdk 36 · 16 KiB 页对齐 · 0 RWX 段**

Android 17（API 37）已适配部分系统服务接口，完整设备验收矩阵覆盖 API 31–36。

[快速开始](#快速开始) · [五层架构](#五层架构) · [运行验证](#运行验证) · [验收基线](#验收基线) · [文档索引](#文档索引)

> [!WARNING]
> **客体与宿主共用 UID。** 客体代码可能访问宿主数据并使用宿主已获授权的能力。进程分槽和路径映射不提供独立的操作系统或 SELinux 安全边界。请仅在受控环境中运行可信、已获授权的 APK，切勿用它隔离恶意样本。

## 快速开始

### 1. 准备环境

安装 JDK 17、Gradle 8.14.3、Android SDK Platform 36、Build Tools 36.0.0、Platform Tools、NDK 28.0.13004108 和 CMake 3.31.6。仓库未附 Gradle Wrapper，以下命令使用 PATH 中的 `gradle`、Bash 和 Python 3。

在仓库根目录执行以下命令。已有 `local.properties` 时保留原配置。

```bash
cp -n local.properties.example local.properties
export ANDROID_HOME="/path/to/Android/sdk"
export ADB="$ANDROID_HOME/platform-tools/adb"
```

将上面的示例路径和 `local.properties` 中的 `sdk.dir` 都改为本机 SDK 的绝对路径。Gradle 读取 `sdk.dir`，验证脚本使用 `ANDROID_HOME` 和 `ADB`。

[配置模板](local.properties.example)中的高德 Web 服务、OTA 清单、诊断上报地址和令牌均可留空。`local.properties` 已被 Git 忽略，但配置值会编入 APK，分发前请检查其中是否包含私密凭据。

### 2. 构建宿主和测试 APK

```bash
gradle :host:app:assembleProbe \
  :guest:app:assembleMainappDebug :guest:app:assembleSecondappDebug \
  :tools:extsender:assembleDebug
```

宿主产物为 `host/app/build/outputs/apk/probe/app-probe.apk`。`probe` 使用调试签名并关闭 `debuggable`。两个客体样本用于跨进程和跨应用测试，外部发送器用于验证广播等组件行为。

### 3. 在普通设备上运行样本

连接已开启 USB 调试的 arm64 测试设备，确认 ADB 授权后执行以下命令。此步骤无需 root。

```bash
"$ADB" devices
SERIAL='<serial>'  # 替换为上一步列出的设备序列号
"$ADB" -s "$SERIAL" install -r host/app/build/outputs/apk/probe/app-probe.apk
"$ADB" -s "$SERIAL" push guest/app/build/outputs/apk/mainapp/debug/app-mainapp-debug.apk /sdcard/Download/
```

打开「容器实验台」，选择「导入本地 APK」，从下载目录导入 `app-mainapp-debug.apk`，再从「空间」启动它。样本页面应显示 `pkg=com.elegy.guestapp`、资源标记、类加载器和数据目录。

## 五层架构

从 [GuestLoader](host/app/src/main/java/com/elegy/container/guest/GuestLoader.java) 可以追踪一次客体装载。下表按职责划分，各层会在装载和运行期间协作。

| 层级 | 职责 | 源码入口 |
| --- | --- | --- |
| L1 · 组件与 Binder | 按客体包名和进程分配槽位（`:p0`–`:p7`），路由四大组件，代理系统服务调用。 | [RegistryProvider](host/app/src/main/java/com/elegy/container/core/RegistryProvider.java) · [proxy](host/app/src/main/java/com/elegy/container/proxy/) |
| L2 · Native I/O | 通过 PLT/GOT 映射路径，解析 APS2 压缩重定位，构造部分 `/proc` 视图。可选 seccomp-bpf 路径处理默认关闭。 | [io_hook.c](host/app/src/main/cpp/io_hook.c) · [proc_view.c](host/app/src/main/cpp/proc_view.c) · [seccomp_path.c](host/app/src/main/cpp/seccomp_path.c) |
| L3 · DEX 改写 | 装载时按方法签名改写匹配的调用点，保留原 APK。通过文件锁和原子重命名实现多进程共享的逐 DEX 磁盘缓存。 | [GuestDexAdapters](host/app/src/main/java/com/elegy/container/guest/GuestDexAdapters.java) · [DexCallSiteRewriter](host/app/src/main/java/com/elegy/container/guest/DexCallSiteRewriter.java) |
| L4 · 媒体与定位 | 为选定的 Camera、Audio、Sensor API 提供合成数据，让 Location、GNSS、基站和 Wi-Fi 使用同一定位配置。 | [媒体桥接](host/app/src/main/java/com/elegy/container/guest/) · [定位引擎](host/app/src/main/java/com/elegy/container/location/) |
| L5 · 运行时身份与配置 | 按客体维护身份快照，通过带版本号的配置同步各槽位的运行策略。 | [GuestIdentityBridge](host/app/src/main/java/com/elegy/container/guest/GuestIdentityBridge.java) · [VirtualConfigStore](host/app/src/main/java/com/elegy/container/core/VirtualConfigStore.java) |

## 目录结构

| 路径 | 内容 |
| --- | --- |
| [host/app/](host/app/) | 宿主界面、客体装载、服务代理、原生库与单元测试 |
| [guest/app/](guest/app/) | 两个客体变体及组件、多进程、媒体和原生探针 |
| [scripts/](scripts/) | 离线自测、ADB 验收、日志脱敏和发布脚本 |
| [tools/](tools/) | 占位组件、Binder 参数表和 OTA 清单生成器，外部发送器应用 |
| [docs/](docs/) | 设计说明、验收证据、兼容性记录和知识库 |

## 运行验证

### 离线自测

前三项只需 Python 3 和 Bash，无需设备或 APK。原生源码测试还需本机 Clang 和 C 编译环境。

```bash
python3 scripts/selftest_caller_slots.py
python3 scripts/redact_logcat.py --selftest
bash scripts/verify_location_consistency.sh --selftest

python3 scripts/selftest_io_hooks.py
python3 scripts/selftest_proc_view.py
bash scripts/selftest_media_hubs.sh
```

完成构建后，可直接检查 probe APK 内的原生库，并用损坏的 ELF 样本验证检查器。

```bash
python3 scripts/verify_native.py --apk host/app/build/outputs/apk/probe/app-probe.apk
python3 scripts/selftest_verify_native.py
```

### 设备验收

> [!CAUTION]
> 验收脚本会卸载或重新安装测试包、清空 logcat、调整权限并写入测试数据。请使用专用测试设备。完整验收需要额外的设备权限来部署样本和采集证据。

沿用快速开始中的变量和四个 APK。核心脚本接受 API 31–36 的 arm64 设备，需要 root adbd 或可用的 `su`。默认页大小为 4 KiB，16 KiB 设备需在第一条命令前加 `EXPECT_PAGE_SIZE=16384`。定位验收默认要求真机，运行前须已安装 probe 宿主。

```bash
SKIP_BUILD=1 bash scripts/verify_phase12.sh "$SERIAL"
bash scripts/verify_location_consistency.sh "$SERIAL"
```

在已解锁、当前用户为 0、adbd 已具备 root 权限的 API 36 测试设备上，可进一步运行 L2–L5 专项探针。传感器测试需要可用的加速度计。

```bash
python3 scripts/verify_l2_native.py --probe --skip-build "$SERIAL"
python3 scripts/verify_l3_l5_bridge.py --probe "$SERIAL"
python3 scripts/verify_camera_bridge.py --probe "$SERIAL"
python3 scripts/verify_audio_bridge.py --probe "$SERIAL"
python3 scripts/verify_sensor_bridge.py --probe "$SERIAL"
```

核心和定位脚本将结果写入 `artifacts/` 下各自的 `gates.tsv`。归档可能包含设备序列号、系统指纹、路径和日志，分享前请逐项脱敏。

## 验收基线

**R49 / lock50** 的记录对应 2026-12-06 冻结的 probe APK。源码仓库不含该 APK 或原始验收归档，哈希与逐项结果见[交付验收总账](docs/04-交付验收总账.md)。

| 检查范围 | 归档结果 |
| --- | --- |
| API 34、API 35（4 KiB / 16 KiB）模拟器，API 36 真机 | 四个环境各 **103/103** |
| API 31、32、33 模拟器 | 分别为 102/103、101/103、101/103，未通过项集中在外部广播 |
| 宿主原生库与 APK | ELF `PT_LOAD` 对齐至少 16 KiB，**0 RWX** 段，APK 通过 16 KiB zipalign |
| 定位一致性 | API 36 真机 **24/24**，模拟器抽检存在差异 |

**v0.9.5+ 专项验证**覆盖 L2 原生路径、L3/L5 调用桥接与身份一致性、L4 相机、音频和传感器。上面的专项脚本独立于 R49 的 [103 项清单](scripts/expected_gates.txt)，各版本结果需按对应构建复测。

## 文档索引

| 阅读主题 | 文档 |
| --- | --- |
| 从装载到系统服务 | [实现与证据](docs/01-Phase1-2-实现与证据.md) · [架构知识库](docs/knowledge-base/README.md) · [技术路线比较](docs/knowledge-base/06-技术路线对比与选型论证.md) |
| 原生与存储 | [Native I/O](docs/03-Phase4-native-IO.md) · [外部存储与路径对齐](docs/13-客体外部存储隔离与路径对齐说明.md) |
| 定位与媒体 | [定位同源引擎](docs/06-Phase5-定位同源引擎.md) · [音频桥接](docs/l4-audio-bridge.md) · [传感器桥接](docs/l4-sensor-bridge.md) |
| 验收与边界 | [逐项矩阵](docs/02-验收矩阵.md) · [交付总账](docs/04-交付验收总账.md) · [审计整改](docs/05-审计整改对照与边界.md) |
| 兼容性 | [Android 12–16 适配](docs/07-Android12-16-深度兼容与多进程应用适配总账.md) · [应用清单](docs/12-已特殊兼容应用清单.md) · [多进程差距分析](docs/14-面向复杂多进程应用的细粒度技术差距分析.md) · [台账](docs/14-差距台账.csv) |
| 诊断与发布 | [崩溃排查](docs/09-深度崩溃隐患排查与修复清单.md) · [ANR 与系统服务](docs/11-系统性防ANR与全服务兼容改造说明.md) · [诊断上报](docs/10-错误传递与细粒度诊断日志上报说明.md) · [自动更新](docs/08-架构解耦与自动更新说明.md) |

## 许可证与免责声明

本项目采用 [MIT 许可证](LICENSE)，版权归 VitaElegy 所有。第三方依赖和客体应用遵循各自的许可条款。

本项目用于技术研究、兼容性工程和受控测试。请在授权范围内使用，遵守适用法律和应用服务条款。不同 ROM、系统版本和应用实现可能产生不同结果，项目不保证兼容性或安全隔离。
