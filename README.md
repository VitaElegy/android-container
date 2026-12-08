# android-container

Android 应用层容器，在宿主槽位进程中装载客体 APK，提供组件路由、系统服务兼容和原生 I/O 映射。宿主包为 `com.elegy.container`，最低 API 31，目标 API 36，原生库支持 arm64。客体与宿主共用 UID，容器不是系统级安全沙箱。

## 目录

| 路径 | 用途 |
| --- | --- |
| `host/app/` | 宿主、客体装载和槽位管理、系统服务代理、原生 I/O、定位、诊断和更新 |
| `guest/app/` | 两个客体样本及探针，覆盖组件、多进程、split 和原生库 |
| `scripts/` | 构建辅助、离线自测、设备验收和发版 |
| `tools/` | 壳组件、Binder 参数表和 OTA 清单生成器，以及外部广播测试应用 |
| `docs/` | 实现说明、验收矩阵和兼容记录 |

## 快速开始

使用 JDK 17、Gradle 8.14.3、Android SDK 36、NDK 28.0.13004108 和 CMake 3.31.6。通过 `ANDROID_HOME` 或未跟踪的 `local.properties` 指定 SDK，确保 `adb` 在 PATH 中。

```bash
gradle :host:app:assembleProbe :guest:app:assembleMainappDebug :guest:app:assembleSecondappDebug
adb devices
SERIAL='<serial>'  # 替换为 adb devices 显示的序列号
SKIP_BUILD=1 bash scripts/verify_phase12.sh "$SERIAL"
```

`probe` 使用调试签名，但不启用 `debuggable`。冒烟脚本会卸载并重新安装测试包，覆盖装载、组件分发、槽位回收和原生 I/O。设备要求及模拟器限制见[验收矩阵](docs/02-验收矩阵.md)。

以下自测无需连接设备。原生校验自测读取上一步构建的 probe APK。

```bash
bash scripts/verify_location_consistency.sh --selftest
python3 scripts/selftest_verify_native.py
python3 scripts/redact_logcat.py --selftest
```

OTA 与诊断上报地址通过 `local.properties` 或 Gradle `-P` 参数在编译期注入（默认留空）。配置与发布步骤见[自动更新](docs/08-架构解耦与自动更新说明.md)和[诊断上报](docs/10-错误传递与细粒度诊断日志上报说明.md)。

## R49 验收基线

Android 16 arm64 实机和 API 34 / 35 模拟器通过全部 **103 项**门禁，API 35 同时覆盖 4 KiB 和 16 KiB 页。API 31 为 102/103，API 32 和 33 各为 101/103，未通过项均为旧版 AOSP 的外部广播门禁。七个环境均无意外崩溃。

五项专项均通过，定位一致性在 Android 16 实机为 **24/24**。Phase 1–4 的 18 项 P0 已关闭，Phase 5 安全审计 **5/5 PASS**，无 P0。唯一 P1 是受保护诊断快照保留 40 处合成 BSSID，标准 logcat 和清理日志未检出泄露。

验收结果对应 R49 / lock50 的归档 APK。归档未随源码提交，哈希、旧版模拟器失败明细和未验证范围见[交付验收总账](docs/04-交付验收总账.md)。

## 文档索引

- [Phase 1–2 实现与证据](docs/01-Phase1-2-实现与证据.md)
- [验收矩阵](docs/02-验收矩阵.md)
- [Phase 4 原生 I/O](docs/03-Phase4-native-IO.md)
- [交付验收总账](docs/04-交付验收总账.md)
- [审计整改与边界](docs/05-审计整改对照与边界.md)
- [Phase 5 定位同源引擎](docs/06-Phase5-定位同源引擎.md)
- [Android 12–16 和大型多进程应用兼容](docs/07-Android12-16-深度兼容与多进程应用适配总账.md)
- [架构与自动更新](docs/08-架构解耦与自动更新说明.md)
- [崩溃排查与修复](docs/09-深度崩溃隐患排查与修复清单.md)
- [诊断日志与上报](docs/10-错误传递与细粒度诊断日志上报说明.md)
- [ANR 与系统服务兼容](docs/11-系统性防ANR与全服务兼容改造说明.md)
- [已验证的第三方应用](docs/12-已特殊兼容应用清单.md)
- [客体外部存储隔离与路径对齐](docs/13-客体外部存储隔离与路径对齐说明.md)
- [兼容性差距与验证计划（校正版 v2）](docs/14-面向复杂多进程应用的细粒度技术差距分析.md)（[差距台账](docs/14-差距台账.csv)）
- [项目知识库、工作流、预期与产物总览](docs/knowledge-base/README.md)
