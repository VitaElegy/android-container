# 07 · Android 12–16 深度兼容与大型多进程应用适配总账

> **宿主环境**：`com.elegy.container`（`minSdk=31` / `targetSdk=36`，ARM64，16 KiB ELF 对齐）  
> **典型重型客体**：大型多进程应用 `com.example.heavyapp` v5.0.16（`versionCode=87399`，`targetSdk=31`，507 MB，21 DEX，206 个 arm64 `.so`，含 MMKV / TBS X5 / Tinker / RTC / WorkManager / 多进程）  
> **实机验证基线**：Android 16 arm64 实机（API 36，序列号 `<serial>`），`verify_phase12.sh` **103/103 PASS**，`verify_location_consistency.sh` **24/24 PASS**。

---

## 一、兼容适配总览表

| 编号 | 领域 | 触发机制（Android 12–16 / `targetSdk=36`） | 典型症状（大型多进程应用等客体） | 核心落点文件 |
|---|---|---|---|---|
| **C-01** | **APK 解析与二进制 Manifest** | 507 MB 大包节点/字符串数超常规阈值 | `BinaryManifest` 解析溢出/加载失败 | `manifest/BinaryManifest.java` |
| **C-02** | **流式 DEX 与 `.so` 解包** | 21 DEX 一次性读入 Java 堆导致 OOM | 191 MB DEX 分配触发 OOM 崩溃 | `guest/GuestLoader.java` |
| **C-03** | **系统 Legacy 类库父类加载** | API 28+ 默认不挂载 `org.apache.http.legacy` / `android.test.base` | `ClassNotFoundException: junit.framework.Assert` | `guest/GuestLoader.java`、`AndroidManifest.xml` |
| **C-04** | **CE/DE 存储分离与 Direct Boot** | API 31+ `WorkManager` 校验 `credentialProtectedDataDir` | `Cannot initialize WorkManager in direct boot mode` | `guest/GuestLoader.java`、`cpp/io_hook.c` |
| **C-05** | **Native ELF GOT 重定位兼容** | C++ 动态库（如 `libmmkv.so`）非标准重定位段 | `UnsatisfiedLinkError`（`io_hook hard table error`） | `cpp/io_hook.c` |
| **C-06** | **进程身份与伪 `/proc/self/cmdline`** | 客体校验主进程名；严禁调用 `Process.setArgV0()`（会破坏槽位死亡回收门禁） | `AssertionError: not main process use native interface:com.elegy.container:p0` | `guest/GuestLoader.java`、`guest/JavaIoHook.java`、`cpp/io_hook.c`、`proxy/BinderProxies.java` |
| **C-07** | **外置存储与 `IStorageManager`** | API 30+ Scoped Storage 拦截客体包名写 `/Android/data/<pkg>` | `CppMailPluginImpl` `SIGABRT`、`IStorageManager.mkdirs` `SecurityException` | `guest/JavaIoHook.java`、`cpp/io_hook.c`、`proxy/BinderProxies.java` |
| **C-08** | **签名校验信息透传** | 客体自检 `PackageInfo.signatures` / `signingInfo` | 启动 `LoginWxAuthActivity` 16 ms 后自杀（`SIGKILL`） | `guest/GuestLoader.java`、`proxy/BinderProxies.java` |
| **C-09** | **Activity `singleTop` 撞壳与 URI 授权** | 同槽 `singleTop` 物理壳把新页面吞成 `onNewIntent`；跨壳丢失 `ClipData`/URI grant | `LaunchSplashActivity → LoginWxAuthActivity` 跳转失效、附件授权失败 | `guest/GuestRuntime.java`、`guest/ActivityHooks.java`、`proxy/BinderProxies.java` |
| **C-10** | **Service 多 Binder 冲突与 `onUnbind`** | AMS `Intent.filterEquals` 忽略 extras 导致不同 AIDL 服务复用同一 Binder | `Parcel.enforceInterface() expected IRemoteRtcService but read AIDL_IPCInvokeBridge` | `proxy/BinderProxies.java`、`stub/BaseStubService.java` |
| **C-11** | **动态代码加载（DCL）只读保护（Java + Native）** | API 34+ `SaferDynamicCodeLoading` 禁止加载可写 `.jar/.dex/.apk` | `TBSOneThread` 抛 `SecurityException: Writable dex file ... is not allowed` | `guest/JavaIoHook.java`、`cpp/io_hook.c`、`core/NativeIo.java` |
| **C-12** | **前台服务（FGS）换壳、类型收敛与 API 35+ 超时** | API 34+ 强校验 FGS 类型与对应权限；API 35+ `dataSync` 6 小时配额超时 | `ForegroundServiceDidNotStartInTimeException`、双参 `startForeground` 误触相机/麦克风校验 | `proxy/BinderProxies.java`、`stub/BaseStubService.java`、`AndroidManifest.xml` |
| **C-13** | **统一通知消毒器与渠道隔离** | API 36 FGS 找不到渠道直接杀进程；客体 `SmallIcon` 资源在 SystemUI 无法解析 | `CannotPostForegroundServiceNotificationException`、`BadNotificationException` | `proxy/BinderProxies.java` |
| **C-14** | **动态广播注册边界（API 33–36）** | API 33+ 非 null receiver 必选导出标志；API 34+ `RECEIVER_VISIBLE_TO_INSTANT_APPS` 与 `NOT_EXPORTED` 互斥 | `SecurityException: One of RECEIVER_EXPORTED or RECEIVER_NOT_EXPORTED` | `proxy/BinderProxies.java`、`guest/GuestBroadcast.java` |
| **C-15** | **`PendingIntent` 按类型路由（API 34+）** | API 34+ 禁止无目标 `FLAG_MUTABLE` 隐式 Intent；原先所有类型均误套 Activity 壳 | 快捷回复/闹钟/广播 `PendingIntent` 抛 `IllegalArgumentException` 或失效 | `proxy/BinderProxies.java`、`stub/StubPendingReceiver.java`、`guest/GuestRuntime.java` |
| **C-16** | **WorkManager / `JobScheduler` 异步完成链** | `BaseStubJobService` 未初始化 `JobServiceEngine` 导致 `jobFinished()` NPE | 后台任务完成时崩溃或无法确认结束 | `stub/BaseStubJobService.java`、`proxy/BinderProxies.java` |
| **C-17** | **Android 14–16 软键盘输入法代理** | API 34+ `InputMethodManager` 改为读取 `IInputMethodManagerGlobalInvoker.sServiceCache` | 点击输入框无键盘，`InputMethodManagerService` 报 `Rejecting this client ... package=com.example.heavyapp` | `proxy/BinderProxies.java` |
| **C-18** | **网络明文通道、Connectivity/Wi-Fi/Telephony 包归属与 WebView 目录隔离** | API 28+ 默认禁明文 HTTP（拦第三方 MMTLS 短链 IP）；Connectivity/Wi-Fi/Telephony 透传带客体包名被 `AppOps` 拒绝；32 位哈希 WebView 目录易碰撞 | 验证码/登录发不出（`Cleartext HTTP traffic not permitted`）、`Package com.example.heavyapp does not belong to uid` | `AndroidManifest.xml`、`tools/gen_stubs.py`、`proxy/BinderProxies.java`、`location/WirelessBinderProxy.java`、`location/LocationBinderProxy.java`、`guest/GuestLoader.java` |
| **C-19** | **精准闹钟降级与剪贴板/输入法基础权限** | API 31–34 无 `SCHEDULE_EXACT_ALARM` 调精准闹钟抛异常；剪贴板包名校验 | `SecurityException` 导致后台心跳或复制粘贴异常 | `proxy/BinderProxies.java`、`AndroidManifest.xml` |

---

## 二、关键技术细节与设计约束

### 1. 进程加载与存储（C-01 ~ C-08）
- **`BinaryManifest.java`**：将上限提升至 `MAX_NODES=32768`、`MAX_STRINGS=65536`、`MAX_XML_BYTES=8 MiB`，完整解析大型多进程应用等超大 APK 清单。
- **`GuestLoader.java`**：
  - 逐个流式将 DEX 读入 `DirectByteBuffer` 并交给 `InMemoryDexClassLoader`，消除大包 OOM；`.so` 解压使用 128 KiB 缓冲；修复 `dupRewound()` 在 `lseek` 异常时的 FD 泄漏；
  - 在 `instantiateApplication()` **之前**安装 `BinderProxies`，确保客体 `Application.<clinit>` / `attachBaseContext` 阶段的所有系统调用已受代理保护；
  - 通过 `HiddenApi.setField` 设置 `credentialProtectedDataDir`（CE）与 `deviceProtectedDataDir`（DE）分离，并在 `io_hook.c` 同步将 `/data/user_de/0/<pkg>` 映射到客体 DE 目录；
  - 读取 APK 时显式附带 `GET_SIGNATURES | GET_SIGNING_CERTIFICATES`；
  - 逻辑进程名确定后按槽位原子写入独立 `.proc_cmdline` 供 `JavaIoHook` 与 `io_hook.c` 伪装 `/proc/self/cmdline`（**严禁调用 `Process.setArgV0()`**，以保证 `pkill -9 -f com.elegy.container:p0` 槽位回收门禁有效）。

### 2. DCL 动态代码加载只读保护（C-11）
- **Java 层（`JavaIoHook.java`）**：
  - 移除 `stat`/`lstat`/`access` 上的 `chmod` 副作用，避免误伤普通可写文件；
  - 仅跟踪以写模式（`O_WRONLY | O_RDWR | O_CREAT | O_TRUNC`）打开的 DCL 候选文件（`.jar`/`.dex`/`.apk` 和内含 `classes.dex` 的 `.zip`，排除 `.odex`/`.vdex`），在 `close(fd)` **之前**核对 inode 并调用 `Os.fchmod(fd, 0444)`，彻底消除关后竞态与 FD 复用风险；
  - `rename()` 发布 DCL 产物时同步只读封存；启动时仅扫描 `app_tbs`、`app_tinker`、`code_cache` 且不跟随符号链接。
- **Native 层（`io_hook.c` + `NativeIo.java`）**：
  - 在 `rename`/`renameat`/`renameat2` 发布客体 DCL 文件后封存已固定的源 inode，保留 Phase 4 GOT 重定位事务与 16 KiB ELF 对齐。

### 3. 组件、通知、输入法与网络（C-09 ~ C-19）
- **前台服务 & 通知**：拦截 `setServiceForeground`、`stopServiceToken`、`getForegroundServiceType` 翻译真实物理壳 `ComponentName + token`；API 34+ 双参 `startForeground()` 自动收敛为 `FOREGROUND_SERVICE_TYPE_DATA_SYNC`；普通通知与 FGS 通知共用副本消毒器（统一渠道前缀、安全 `SmallIcon` 兜底、按 `(tag, id)` 追踪撤销并保留宿主隔离）；`BaseStubService` 实现 API 35+ `onTimeout(int, int)`。
- **`PendingIntent` 与广播**：按 `ACTIVITY / BROADCAST / SERVICE / FOREGROUND_SERVICE` 分流重写，广播走非导出 `StubPendingReceiver` + 运行时令牌校验；覆盖旧 `registerReceiver` 与 `registerReceiverWithFeature`，保留 `null` receiver sticky 查询，避免 `RECEIVER_VISIBLE_TO_INSTANT_APPS` 与 `RECEIVER_NOT_EXPORTED` 冲突。
- **WorkManager**：`BaseStubJobService` 初始化客体 `JobServiceEngine`，打通异步 `jobFinished()` 回调并记录 `getStopReason()`。
- **输入法（API 34–36）**：除替换 `ServiceManager.sCache["input_method"]` 与 `InputMethodManager.mService` 外，同步替换 `IInputMethodManagerGlobalInvoker.sServiceCache`，在 `EditorInfo.packageName` 改写为宿主包名后即可正常弹起系统软键盘。
- **网络与 WebView**：
  - `AndroidManifest.xml` 与 `tools/gen_stubs.py` 开启 `android:usesCleartextTraffic="true"`、声明 `CHANGE_NETWORK_STATE` 与可选 `org.apache.http.legacy`；
  - 补齐 `IConnectivityManager`、`INetworkStatsService` 及 `WirelessBinderProxy` / `LocationBinderProxy` 透传原生服务时的调用方包名改写；
  - `WebView.setDataDirectorySuffix()` 改为基于完整「客体包名 + 逻辑进程名」派生，消除 32 位哈希碰撞。

---

## 三、不可破坏的硬门禁（红线）

任何后续解耦或功能迭代均须满足以下全部门禁：
1. `SKIP_BUILD=1 ./scripts/verify_phase12.sh <serial>`：**103/103 PASS**（`hard_fail=0`）
2. `SKIP_BUILD=1 ./scripts/verify_location_consistency.sh <serial>`：**24/24 PASS**（`scenes=6, fail=0`）
3. `verify_native.py`：ARM64 `libcontainer_native.so` / `libhooktest.so` 满足 16 KiB `PT_LOAD` 对齐且无 RWX
4. R49 安全不变量 `P5-REG-1`..`P5-REG-6`：`LauncherActivity` 不信任外部 Intent extras、固定只读 PFD staging、generation/digest/location-applied 围栏、通知撤销宿主隔离、外部广播拒绝
5. 严禁调用 `Process.setArgV0()`、严禁把 `local.properties`（含高德 API Key）提交到 Git 仓库
