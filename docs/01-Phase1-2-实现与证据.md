# Phase 1–2 实现与证据

> R49 验收日期：2026-12-06
> 设备：Android 16 arm64 实机（API 36，LineageOS userdebug，root，序列号 `<serial>`）
> 模拟器：API31/32/33/34/35 4 KiB + API35 16 KiB（`Ps16k_API35`，均 arm64）
> 工具链：SDK 36、NDK 28.0.13004108、AGP 8.13.0、Gradle 8.14.3、JDK 17
> 客体样本：`com.elegy.guestapp` 1.7.0（targetSdk 36，未安装，APK 直接装载）

## 0. 冻结基线与结论摘要

| 对象 | 值 |
| --- | --- |
| 锁定 APK `app-probe.apk` | `52fdea3f12abd5e5c574b5dab7407ad86aa8482842a3701d77b975c20c9c7a0d` |
| Native `io_hook.c` | `4ed3404e319c393af5fd7f15cd91332666135ad195d055a2dc43cf588b81d95f` |
| 门禁清单 `expected_gates.txt` | `7d08c62cda7cb6e7e7caf8587a2a73345518a4f8065abe2bc872905ddc2c4a4a`（103 条唯一硬门禁） |
| 冻结清单 | `artifacts/r49-freeze-20261206-014721/frozen_sha256.txt`（112 项，复核 112/112 OK、0 警告） |
| 锁归档 | `artifacts/lock50/`（`SHA256SUMS` 10 项 + `lock_manifest.txt`） |

### 0.1 R49 七环境

| 环境 | 设备/镜像 | page | 归档 | 结果 |
| --- | --- | ---: | --- | --- |
| API36 真机 | Android 16 arm64（`<serial>`） | 4096 | `artifacts/phase12-20261206-014749` | **103/103 PASS** |
| API35 16 KiB | `Ps16k_API35` | 16384 | `artifacts/phase12-20261206-023303` | **103/103 PASS** |
| API35 4 KiB | `Pixel_6_Pro_API_35` | 4096 | `artifacts/phase12-20261206-023115` | **103/103 PASS** |
| API34 | `Pixel_6_Pro_API_34` | 4096 | `artifacts/phase12-20261206-022954` | **103/103 PASS** |
| API33 | 模拟器 | 4096 | `artifacts/phase12-20261206-022833` | 101/103 |
| API32 | 模拟器 | 4096 | `artifacts/phase12-20261206-022647` | 101/103 |
| API31 | 模拟器 | 4096 | `artifacts/phase12-20261206-022503` | 102/103 |

全部共享 `52fdea3f…7a0d`，0 意外崩溃。锁归档检查 `artifacts/lock-audit-20261206-024153` 录得 **135 PASS / 6 FAIL（退出码 1）**，6 条 FAIL 全部源自 API31/32/33 的上述门禁。5 个专项（`splitres` / `hiddenapi-neg` / `fortify-neg` / `native-negative` / `location-consistency` 真机 24/24）全部 PASS；跨 API 定位模拟器抽检为 API35-16K **20/1**（`neg_gnss_cell_mismatch` 缺 GPS/Wi-Fi/CellInfo 证据）、API31 **8/3**（27 条原始样本均因 `sample_msl_absent` 拒收致 `sample_cardinality:{}`）与 **1/1**（`DiagGateProvider unreachable`）。Phase 5 唯一 P1 留项为受保护 `diag_*.txt` 中的 40 处合成预设 BSSID（标准 `logcat_*.txt` / `cleanup_*.txt` / `cleanup.txt` 均为 0 泄露）。

### 0.2 两条环境可观测性门禁失败

- **`G_EXT_BROADCAST_REJECTED`（API31/32/33）**：AOSP 12/13 不打印 `ActivityManager: Broadcasting:` 日志。API31 设置 `log.tag.ActivityManager=VERBOSE` 并重启 framework 后该行仍为 0；同一跑法在 API34/35/36 恒为 1 行。脚本要求该行存在才判 PASS。
- **`G_EXT_BROADCAST_DELIVERED`（API32/33）**：root `adbd` 下 SELinux 拒绝 `runas_app → su` 的 `ioctl(TCGETS)`，`run-as` 发送返回 `rc=255`；同一设备 shell 直发 `am broadcast` 正常 `result=0`，说明发送代理未真正发出。
- 这两条使用同一版 `scripts/verify_phase12.sh` 运行，API31–33 的失败项保留在矩阵中。

### 0.3 五专项

| 专项 | 归档 | 结果 |
| --- | --- | --- |
| splitres | `artifacts/splitres-20261206-014837` | PASS（22/22） |
| hiddenapi-neg | `artifacts/hiddenapi-neg-20261206-014923` | PASS（8/8） |
| fortify-neg | `artifacts/fortify-neg-20261206-014940` | PASS（7/7；6 个预期 `SIGABRT`） |
| native-negative | `artifacts/native-negative-20261206-021751` | PASS（positive + missing/badalign/empty） |
| location-consistency | `artifacts/location-consistency-20261206-015541-29583` | PASS（24/24） |

### 0.4 能力结论

| 项 | 状态 | 证据 |
| --- | --- | --- |
| JNI 直调 hidden 方法（ActivityThread） | 已证实 | `jni_probe_atm=true`（probe 包，目标 36） |
| `VMRuntime.setHiddenApiExemptions` 经 JNI | **被拒** | `using JNI: denied` + `NoSuchMethodError` |
| 通用反射兼容层 | 已落地 | HiddenApiBypass 6.1，`bypass=true`；`LoadedApk.sApplications` 由不可见变可见 |
| 客体装载（LoadedApk/ClassLoader/Resources） | 已证实（七环境） | `GUEST_LOAD end ok=true`，资源 `GUEST_RES_OK` |
| 客体 Application / ContentProvider | 已证实（七环境） | `GUEST_APP_ONCREATE`、`GUEST_PROVIDER_INSTALLED` |
| Activity 出站换壳 | 已证实（七环境） | `PROXY_STUB ... -> ...P0Standard token=c1` |
| Activity 回站还原 + 启动 | 已证实（七环境） | `ACTIVITY_DECODE`、`GUEST_ACTIVITY_ONCREATE`、窗口获得焦点 |
| API 31–36 同链路 | 已证实（七环境） | 7 个 `phase12-*` 归档，核心容器门禁全 PASS |
| 多槽位并发（:p0–:p3） | 已证实（七环境） | `:p0/:p1` 承载 guestapp 主进程/`:remote`，`:p2/:p3` 承载 guestapp2 主进程/`:remote` |
| 客体 Provider（进程内） | 已证实（七环境） | `GUEST_CP_LOCAL` + `GUEST_CP_QUERY count=1`；外部访问不支持 |
| 普通 Service 生命周期 | 已证实（七环境） | `GUEST_SERVICE_ONCREATE/START/ONBIND/CONNECTED alive=true/UNBIND/ONDESTROY` |
| native `getcwd` 契约 | 已证实（七环境） | 返回 `buf`；小缓冲 `NULL`+`ERANGE`（`getcwd_ret/getcwd_small=1`） |
| 通知（干净安装） | 已证实（七环境） | 卸载重装后授权，`NotificationRecord` 严格匹配 |
| 静态广播受控分发 | 已证实（七环境） | 客体 receiver 过滤网注册到宿主，`GUEST_BROADCAST registered=1` + `GUEST_RECEIVER_ONRECEIVE` |
| 客体多进程（`:remote`） | 已证实（七环境） | 按 (pkg, process) 独立槽位；`REMOTE_DECODE` + `GUEST_REMOTE_ONCREATE proc=...:remote` |
| split（dex + 资源 + native） | 已证实（七环境） | dex split 全通过；资源 split 在 36/31/16K 读到 `LOCALE_FR_SPLIT`，native split 的 .so 生效 |
| 16 KiB 页运行时 | 已证实（模拟器） | `Ps16k_API35`，`PAGE_SIZE=16384`，103 条断言 + native IO 全通过 |
| FORTIFY 语义 | 已证实 | `__getcwd_chk`/`__readlink_chk`/`__readlinkat_chk` 越界触发 `CONTAINER_FORTIFY_FATAL`+SIGABRT |
| GOT RELRO 恢复 | 已证实 | 写后恢复原权限，探针 `got_ro=1` |
| 客体路径 dlopen | 已证实 | `GUEST_NATIVE_DLOPEN value=12345` |
| 跨进程 .so 覆写竞态 | 已修 | 同目录临时文件 + 原子 rename；`GUEST_NATIVE_AFTER_REMOTE` PASS；R49 崩溃扫描 0 命中 |
| 生产 `user` 正式签名版 ROM | 未覆盖 | 未做 user 镜像对照；本机证据是 blocked 成员 bypass 前被拦、bypass 后可读写 |

## 1. Hidden API：三条路径的实测与取舍

### 1.1 JNI 可以直接调用部分 hidden 方法

在非 debuggable 的 probe 包（targetSdk 36）里，`nativeProbeActivityThread()` 用
`FindClass + GetStaticMethodID + CallStaticObjectMethod` 调
`ActivityThread.currentActivityThread()` 成功：

```
I ContainerNative: JNI probe currentActivityThread -> 0x726f32a005
I Container: SMOKE jni_probe_atm=true
```

说明 JNI 方法解析至少对 `unsupported` 级别成员不受反射过滤影响。**但这不构成通用方案**：
容器需要几十处字段读写（`mBoundApplication`、`mPackages`、`LoadedApk.sApplications`…），
全部下沉 JNI 不现实。

### 1.2 `setHiddenApiExemptions` 在 API 36 被特别封禁

native 侧 `GetMethodID("setHiddenApiExemptions")` 直接被拒：

```
E elegy.container: hiddenapi: Accessing hidden method
  Ldalvik/system/VMRuntime;->setHiddenApiExemptions([Ljava/lang/String;)V
  (runtime_flags=CorePlatformApi, domain=core-platform, api=blocked,core-platform-api)
  from Lcom/elegy/container/core/HiddenApi; (domain=app, TargetSdkVersion=36)
  using JNI: denied
W System.err: java.lang.NoSuchMethodError: no non-static method
  "Ldalvik/system/VMRuntime;.setHiddenApiExemptions([Ljava/lang/String;)V"
```

即 31–36 常见的「调 `VMRuntime` 全量豁免」路径已经不可用，必须换 ArtMethod/ART hook 方案。

### 1.3 本机允许的是 `unsupported`，不能据此说「ROM 整体放宽」

probe 包（targetSdk 36）在真机上调用 `ActivityThread.currentActivityThread()` 时，
hiddenapi 日志是：

```
runtime_flags=0, domain=platform, api=unsupported ... using reflection: allowed
```

`unsupported` 成员按 Android 规则本来就允许访问（只记日志），所以这条日志**不能**证明
enforcement policy 被关闭；`settings put global hidden_api_policy 2` 后仍是 allowed，
同样不能推出「设置无效」。

真正可用的对照是 `blocked` 成员：`LoadedApk.sApplications` 在兼容层生效前
`getDeclaredField` 直接 `NoSuchFieldException`，`bypass=true` 后可读写。这证明本机
**blocked 成员确实被拦**，兼容层解除了拦截；但量产 `user` 正式签名版 ROM 下的同类对照仍未做。

### 1.4 采用的兼容层

`HiddenApi.ensureExempt()` 顺序：

1. `org.lsposed.hiddenapibypass:hiddenapibypass:6.1`（Apache-2.0）的
   `addHiddenApiExemptions("L")`：通过 ArtMethod 指针构造调用，绕过过滤拿到 `VMRuntime`；
2. JNI 直调（保留作对照，当前必然失败）；
3. 普通反射验证。

实测（probe 包）：

```
I Container: HIDDEN_API ensureExempt bypass=true nativeOk=true verified=true
```

`bypass=true` 后 `LoadedApk.sApplications` 从 `NoSuchFieldException` 变为可读写——
这是 Activity 链路能继续的前提。长期计划：Phase 4 用 ART inline hook 替换该依赖
（`ShouldDenyAccessToMember`/`GetMemberAction`），或自带精简 ArtMethod 绕过实现。

## 2. API 31–36 差异台账

| 差异点 | 31–34 | 35–36 | 本工程处理 |
| --- | --- | --- | --- |
| `ClientTransaction` 取 item | `mActivityCallbacks` + `mLifecycleStateRequest` | `getTransactionItems()` | `ActivityHooks.transactionItems()` 先试方法、回退字段 |
| `LaunchActivityItem` 组件字段 | `mIntent` / `mInfo` | 同左 | 反射读写字段，未依赖 setter |
| `LoadedApk` 构造器 | 可反射 | **`getDeclaredConstructors()` 返回空**（hiddenapi 过滤） | 改走 `ActivityThread.getPackageInfoNoCheck(ai, compat)` |
| `ActivityThread.addApplication` | 存在 | 存在但被列入 blocked 隐藏名单，反射调用被拒 | 直接维护 `mAllApplications` |
| `CompatibilityInfo` 包名 | `android.content.res` | 同左 | 曾误写 `android.content.pm`，已修正 |
| ART 动态 dex | 可写路径可加载 | **拒绝 writable dex** | 客体 APK 一律 `chmod 400` |
| `Handler.mCallback` | final 字段 | final 字段 | 反射 set，挂 EXECUTE_TRANSACTION(159) |
| `AttributionSource` | API 31 引入 | 校验更严 | 代理层 `withPackageName(host)` 递归改写 |
| `ClientTransaction.preExecute` 时机 | **31/32 实测 record=true**（`scheduleTransaction()` 在 Binder 线程预建）；**33/34/35/36 实测 record=false**（`execute()` 时才建） | 35/36 无 `mLaunchingActivities` 字段 | 31/32 需要 patch 预建 record；33+ 仅改 item 即可 |
| `LoadedApk.sApplications` | 31/32 不存在 | 33+ 存在 | 低版本靠 `GuestInstrumentation` 去重 |

## 3. `:hs` 台账进程

`RegistryProvider`（`android:process=":hs"`）只走 `ContentProvider.call()`，不走 Cursor：

| method | 作用 | 实测 |
| --- | --- | --- |
| `ping` | 进程存活/身份 | `ok=true proc=com.elegy.container:hs pid=...` |
| `queryPackageMeta` | 单包元数据：`sourceDir`、`splitSourceDirs`、`manifestJson`、uid/targetSdk | R49 `bytes~2060` / `costMs=8`（`bytes~` 为 Bundle.toString().length()） |
| `listPackages` | 第三方包列表 | 已实现 |
| `loadGuestInSlot` | 分配槽位并拉起 `:pK` 装载 | `SLOT_LOAD ... ok=true pid=...` |
| `launchGuestInSlot` | 让客体 Context 发 startActivity | `PROXY_STUB` 闭环 |

设计意图：`splitSourcePaths` 与 `manifestJson` 走 Bundle，天然避开 CursorWindow 2 MB 上限；
`manifestJson` 优先走 `BinaryManifest.parseApk()`（含 intent-filter），失败时回退 `PackageInfo` 组装。

## 4. 占坑进程池与客体装载

### 4.1 占坑矩阵

`tools/gen_stubs.py` 生成 4 个槽位 ×（5 种 Activity 壳 + Service + Provider + JobService）= 32 个类，
manifest 同步生成：

- Activity 壳：`P{n}Standard / SingleTop / SingleTask / SingleInstance / Dialog`
  （前四个对应 launchMode，Dialog 用透明弹窗主题）
- Service 壳：预声明 `foregroundServiceType="camera|microphone|location"`
- Provider 壳：authority `com.elegy.container.slot.p{n}`，作为 `:p{n}` 的拉活入口

### 4.2 冷启绑定链（`:p0`，R49 真机）

```
I Container: STUB_PROVIDER_ONCREATE class=...P0Provider process=com.elegy.container:p0 pid=16903 uid=10481
I Container: GUEST_LOAD start pkg=com.elegy.guestapp apk=/data/data/.../files/staged/<sha> pid=16903 proc=com.elegy.container:p0 splits=1
I Container: GUEST_LOAD classloader dex=inmemory:3 buffers=3 parent=...
I Container: GUEST_LOAD resources=android.content.res.Resources@...
I Container: GUEST_LOAD application=com.elegy.guestapp.GuestApp ctxPkg=com.elegy.guestapp dataDir=/data/user/0/com.elegy.container/guests/com.elegy.guestapp
I GuestApp:  GUEST_PROVIDER_ONCREATE authority=com.elegy.guestapp.provider proc=com.elegy.guestapp
I GuestApp:  GUEST_APP_ONCREATE pkg=com.elegy.guestapp proc=com.elegy.guestapp pid=16903
I Container: GUEST_LOAD end ok=true cost=60ms
```

关键实现（`GuestLoader.load`）：

1. `getPackageArchiveInfo` 解析未安装 APK；
2. 复制 `ApplicationInfo`：`sourceDir=apk`、`dataDir=host/guests/<pkg>`、`nativeLibraryDir=dataDir/lib`、
   `uid=Process.myUid()`、`processName=客体包名`（多进程时为目标进程名，如 `pkg:remote`）；
3. **先**设置 WebView 数据目录后缀（`setDataDirectorySuffix`），**再**用 `ActivityThread.getPackageInfoNoCheck(ai, compat)` 拿 LoadedApk（绕开被过滤的构造器）；
4. `PathClassLoader(apk[:splits], libDir, systemLoader)`，反射写入 `mClassLoader`；
5. `getResources()` 由 ResourcesManager 按客体 APK 建独立 AssetManager；
6. `ContextImpl.createAppContext` + `Instrumentation.newApplication` 手工建 Application
   （避开 `makeApplication` 内的 `initializeJavaContextClassLoader`，后者要求包已安装）；
7. 写 `mBoundApplication`、`mPackages`、`LoadedApk.sApplications`，装 `ActivityHooks`（`mH` 回调）与 `BinderProxies`；
8. 按 `initOrder` 安装客体 Provider，再 `callApplicationOnCreate`，最后注册静态广播。

### 4.3 Activity 双端编解码

出站（`:p0` → system_server，`IActivityTaskManager` 动态代理）：

```
I Container: PROXY_STUB com.elegy.guestapp/.MainActivity -> com.elegy.container/.stub.slot.P0Standard token=c1
```

真实 Intent 存入槽位进程内 token 表，壳 Intent 只带 `_c_token`，避免把客体 Parcelable
塞进 system_server 再回来。

回站（`mH` 的 EXECUTE_TRANSACTION=159）：

```
I Container: ACTIVITY_DECODE stub=com.elegy.container.stub.slot.P0Standard token=c1
             -> com.elegy.guestapp.MainActivity record=false intent=Intent { flg=0x10000000 xflg=0x4 cmp=... }
I GuestApp:  GUEST_ACTIVITY_ONCREATE pkg=com.elegy.guestapp res=GUEST_RES_OK
             class=dalvik.system.InMemoryDexClassLoader[...]
             dataDir=/data/user/0/com.elegy.container/guests/com.elegy.guestapp
```

系统侧与窗口侧：

```
topResumedActivity=ActivityRecord{... u0 com.elegy.container/.stub.slot.P0Standard t...}
windows=[Window{... u0 com.elegy.guestapp/com.elegy.guestapp.MainActivity}]
mCurrentFocus=Window{... com.elegy.guestapp/com.elegy.guestapp.MainActivity}
```

## 5. Phase 3 已落地的最小集

| 代理 | 状态 | 说明 |
| --- | --- | --- |
| `IActivityManager` 单例 | 已装 | `callingPackage` guest→host；ContentProviderHolder 包一层 |
| `IActivityTaskManager` 单例 | 已装 | `startActivity*` 换壳 + token |
| `IContentProvider` | 已装 | `AttributionSource.withPackageName(host)` |
| `AttributionSource` 递归 | 已装（31–36） | 同时处理 `AttributionSource` 与 `AttributionSourceState`：顶层包名 + `next` 链递归；35/36（含 35-16K）走 `AttributionSourceState`（depth=0/1），31/32/33/34 走 `AttributionSource` 链 |
| `IAppOpsService` | 已装（七环境） | 两级挂载：`AppOpsManager.sService` + `ServiceManager.sCache["appops"]` 的 binder 包装（`queryLocalInterface` 返回代理，覆盖 API33/34 的 `SystemServiceRegistry` 路径）。身份校验实测：`AppOpsManager.checkPackage(uid, guestPkg)` 经代理改写后通过（`GUEST_APPOP_CHECK ok`）；关闭代理则抛 `Package ... does not belong to uid`（历史负对照 `artifacts/appops-neg-check-20261203-011554/`）。`noteOp` 的 mode 仍只当 op 策略结果 |
| `IJobScheduler` | 已装（七环境） | `ServiceManager.sCache["jobscheduler"]` binder 包装；`schedule` 的 JobInfo.service 换成 `P{slot}JobService`，真实类名放 transientExtras；回站实例化客体 JobService。`GUEST_JOB schedule=1` → `STUB_JOB_START` → `GUEST_JOB_ONSTART` |
| `INotificationManager` | 已装（七环境） | `ServiceManager.sCache["notification"]` binder 包装；`enqueueNotificationWithTag`/`createNotificationChannels` 改宿主包名。负对照抛 `not owned by uid`；正例 `dumpsys notification` 可见 host 记录 |
| `IAlarmManager` | 已装（七环境） | `ServiceManager.sCache["alarm"]` binder 包装 + `AlarmManager.sService`；`set` 的 callingPackage 改宿主。负对照抛 `Package ... does not belong to the calling uid`；正例 `dumpsys alarm` 可见 stub PendingIntent |
| `IWindowSession` | 已装（最小集） | 替换 `WindowManagerGlobal.sWindowSession`；`LayoutParams.packageName` guest→host |
| `IPackageManager` | 已装（含 intent-filter） | `getPackageInfo`/`getApplicationInfo`/`getPackageUid`、`resolveIntent`/`resolveService`、`queryIntentActivities`/`Services`/`Receivers`/`ContentProviders` 命中客体台账，其余透传 |

`Settings.Global` 的调用链完整暴露了这个问题：

```
getContentProvider(callingPackage=com.elegy.guestapp) -> SecurityException:
  Given calling package com.elegy.guestapp does not match caller's uid 10166
（改包名后）
SettingsProvider.getCallingPackage -> AppOpsManager.checkPackage:
  Package com.elegy.guestapp does not belong to 10166
（IContentProvider 改写 AttributionSource 后通过）
```

## 5.1 BinaryManifest 与 PM 解析

`PackageInfo` 不暴露 intent-filter，容器因此自带 AXML 解析器
`host/app/src/main/java/com/elegy/container/manifest/BinaryManifest.java`：

- 直接读 APK 内 `AndroidManifest.xml`，解析 string pool / start element / 属性 typed value；
- 输出 package、application、process、components（activity/service/receiver/provider）、
  `authorities`、`launchMode`、`exported`、`permission` 以及每个 `intent-filter` 的
  actions/categories/data(scheme/host/port/path*/mimeType)；
- `:hs` 的 `manifestJson` 对 APK 路径优先使用解析结果（失败回退 PackageInfo 组装）。

`IPackageManager` 代理用它回答（未命中一律透传系统 PM）：

| 方法 | 行为 |
| --- | --- |
| `resolveIntent` / `resolveService` | 显式 guest component 直接返回；隐式按 filter 匹配 |
| `queryIntentActivities` / `queryIntentServices` | 返回 `ParceledListSlice<ResolveInfo>`（反射构造） |
| `getPackageInfo` / `getApplicationInfo` / `getPackageUid` | 命中 guest 台账 |

客体实测（API 36，`com.elegy.guestapp` 含 `SecondActivity`，filter action=`com.elegy.guestapp.ACTION_TEST`）：

```
PROXY_PM manifest components=8 pkg=com.elegy.guestapp
PROXY_PM hit resolveIntent Intent { act=com.elegy.guestapp.ACTION_TEST cat=[android.intent.category.DEFAULT] }
GUEST_RESOLVE_IMPLICIT com.elegy.guestapp.SecondActivity
GUEST_QUERY_IMPLICIT size=1 first=com.elegy.guestapp.SecondActivity
GUEST_RESOLVE_EXPLICIT com.elegy.guestapp.MainActivity
```

API 31/32/33/34/35 与 16 KiB 同样通过；上述日志是最小样本，验收脚本最终断言 103 条门禁。

## 5.2 PendingIntent 换壳

`IActivityManager.getIntentSender*` 的 `Intent`/`Intent[]` 参数复用同一套换壳逻辑：
真实 Intent 存 token，系统侧只看到 `StubActivity + _c_token`；PendingIntent 由发送方
（含外部 App）触发时，系统按创建者身份启动宿主 StubActivity，回站再由 mH 解码成客体组件。
实测：

```
PROXY_STUB com.elegy.guestapp/.SecondActivity -> com.elegy.container/.stub.slot.P0Standard token=c2
PROXY_OUT  getIntentSenderWithFeature pkg->com.elegy.container args=11
GUEST_PENDING created PendingIntent{...}
GUEST_PENDING sent
ACTIVITY_DECODE ... -> com.elegy.guestapp.SecondActivity
GUEST_SECOND_ONCREATE pkg=com.elegy.guestapp
```

同样在七环境通过。

## 6. 复现与产物

```bash
SERIAL='<serial>'  # 替换为 adb devices 显示的序列号
gradle :host:app:assembleProbe :guest:app:assembleMainappDebug :guest:app:assembleSecondappDebug
SKIP_BUILD=1 ./scripts/verify_phase12.sh "$SERIAL"
```

产物目录：`artifacts/phase12-<ts>/`（`logcat.txt`、`dumpsys_activities.txt`、`guest_apk.txt`、`am_start_attempt1.txt`、`gates.tsv`、`verify_stdout.txt`）。R49 七环境路径见 §0.1。

## 6.1 Activity record 差异（R49 逐环境日志）

- **API31/32 实测 `record=true`**：`ActivityThread.scheduleTransaction()` 在 Binder 线程就调用
  `ClientTransaction.preExecute()`，`LaunchActivityItem.preExecute` 用壳的 `mInfo` 建好
  `ActivityClientRecord` 放进 `mLaunchingActivities`。只改 `LaunchActivityItem.mIntent/mInfo`
  时，`execute()` 仍取旧 record，会回落到 `StubActivity`。
  修复：解码时按 `ClientTransaction.getActivityToken()` 找到 record，改写
  `intent/activityInfo/packageInfo`。
- **API31/32 record.packageInfo 是宿主**：preExecute 已把壳的 `ApplicationInfo` 解析成宿主 LoadedApk，
  只换 `activityInfo` 会导致 Activity 的 Context 仍是宿主；补写 `packageInfo=客体 LoadedApk` 后恢复为
  `pkg=com.elegy.guestapp / res=GUEST_RES_OK`。
- **API33/34/35/36 实测 `record=false`**：`LaunchActivityItem.execute()` 才建记录，只改 item 即可；
  35/36 无 `mLaunchingActivities` 字段，日志出现 `ACTIVITY_DECODE_RECORD_SKIP NoSuchFieldException` 属预期。
- 两条路径并存由 `patchLaunchingRecord()` 的返回值区分；R49 七环境 Activity 门禁全部 PASS。

## 7. 风险与下一步

1. **hidden API**：LSPosed 依赖仍是开发环境方案，需替换为自有 ART hook 或在 `user` 正式签名版 ROM 验证；
2. **PM 覆盖**：已补 `getActivityInfo/getServiceInfo/getProviderInfo/getReceiverInfo/
   resolveContentProvider`；更多 PM 方法与 userId/多用户场景未覆盖；
3. **AttributionSource**：31–36 两跳链已实测；API32 已随七环境覆盖，但仍无零售 API32 真机；
4. **窗口身份**：`IWindowSession` 包名改写已在七环境通过；更多 ROM/横竖屏/弹窗未回归；
5. **进程池**：4 槽位可被「主客体 + remote + 第二客体 + remote」占满，扩槽需改生成器；
6. **外部可见性**：外部 App 访问客体 Provider/广播仍不可达（需 system_server 侧支持）；
7. **16 KiB**：模拟器镜像已验证，零售 16K 真机未测；
8. **能力层**：仅覆盖应用层容器 + Binder / Native I/O（D1–D3）；不覆盖内核/HAL、基带、
   服务端 IP 地理核验、Play Integrity 硬件证明（D4–D7）。
