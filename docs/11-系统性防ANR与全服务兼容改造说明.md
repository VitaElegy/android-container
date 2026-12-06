# 系统性防 ANR 与全服务兼容改造说明

Android 17 / ColorOS 17 实机的 v0.2.2 报告中，第三方客体应用 8.0.80 已经进入 WelcomeActivity。等待焦点事件的五秒内，主线程与三个工作线程都停在跨进程的 ensureGuestProcess，目标槽位正在准备 209 个原生库和 21 个 DEX。这次改动同时处理发起方的等待、注册进程的重复校验和目标槽位的主线程占用。Android 的输入超时诊断也要求沿同步 Binder 调用检查对端线程。[Android 输入分发超时诊断](https://developer.android.com/topic/performance/anrs/diagnose-and-fix-anrs)

## 四层兼容架构

| 层 | 已接入的路径 |
| --- | --- |
| 槽位与装载 | 八个槽位按客体包、逻辑进程和内容摘要分配。固定 FD 快照、后台准备和 READY 回执共同约束装载与复用。 |
| 槽内服务与 Provider | 同一客体的不同进程按声明的 authority 转发 Provider 调用。注册进程验证来源和目标槽。存在 OEM Ext 服务时复用同一权限检查，缺失时保留平台入口。 |
| Binder 适配 | `ServicePolicy` 声明服务与接口，`CallerArguments` 区分调用包和业务参数。AM 和 `uri_grants` 的授权、撤销路径复用文件 URI 映射。 |
| 外部交付与恢复（Layer 3） | 系统相机和分享目标获得宿主文件 URI。通知点击按当前槽重新派发，JobScheduler 持久化路由字段，GPS 和 NMEA 使用同一个定位历元。 |

`GuestFileProvider` 仅通过 URI grant 对外开放。文件路径在签发和访问时均按包和共享目录校验。实际打开时逐级固定目录 FD，禁止跟随符号链接。客体外部存储的 files/cache 对应 I/O 层的 `guests/<pkg>/ext/`，系统无需解析客体 authority。

JobInfo 将包、服务类和原 jobId 放入 `PersistableBundle`。系统可以将这三个字段随任务写盘。只有非空的瞬态业务数据才触发持久任务降级。JobService 优先读取持久字段，旧任务仍可通过 transient extras 分发。系统在客体装载前投递持久任务时，壳服务请求调度器按退避策略重试；实际执行仍需要相应物理槽已装载该客体。

定位分发在每轮捕获一个 Fix。GPS 的 wall time、elapsed realtime、GGA/RMC 厘秒字段和 NMEA 回调毫秒值均取自该 Fix。探针先订阅 GPS，再订阅 NMEA，使首个被记录的句子也有对应的 GPS 观测。

## 一次冷绑定如何完成

```mermaid
sequenceDiagram
    participant UI as 来源槽主线程
    participant D as 来源槽服务派发线程
    participant HS as 注册进程
    participant P as 目标槽准备线程
    participant M as 目标槽主线程
    UI->>D: 排队 bind，保存 Intent 副本和原连接
    UI-->>UI: 返回 1，继续分发输入
    D->>HS: ensureGuestProcess
    HS->>P: 鉴权派发 loadGuest
    P->>P: 固定 FD 校验、包解析、原生库缓存、DEX 和 ApkAssets
    P->>M: 绑定 LoadedApk，安装代理，运行客体生命周期
    M-->>P: 装载结果
    P-->>HS: FD 复核、代次与摘要回执
    HS->>HS: 核对位置配置的 applied 水位，提交 READY
    HS-->>D: 槽位、代次、PID、摘要和存活凭据
    D->>D: 用实际槽位壳调用 AMS，连接沿原回调交付
```

- **来源槽**按客体运行时和逻辑进程缓存 READY 回执。目标槽与注册进程各提供独立的存活 Binder。任一死亡或内容摘要发生变化都会使回执失效。发往壳 Service 的 Intent 继续携带 PID、代次和摘要，目标端复核后才交付。首次请求由同进程调用者共享。
- **注册进程**按包、逻辑进程和已发布摘要合并在途请求，在一次固定快照校验后装载。每个等待者分别复核自己的调用资格、当前版本和目标 READY 记录。散列、目标进程启动与等待队列都在全局状态锁外执行。换版时旧版在途预留标记过期，握手负责收尾。
- **目标槽**由串行准备线程从固定的只读 FD 解析包与清单，按 base、split 和 DEX 序号构造直接缓冲区与 InMemoryDexClassLoader。读取 DEX 使用 64 KiB 临时缓冲区。主线程负责 LoadedApk、Resources 缓存登记、Binder 代理、Provider 与 Application 生命周期。位置配置的 ThreadLocal 种子在消费它的主线程写入。
- **超时与所有权**仍沿用一次性票据和终态提交。等待中的任务取消后由调用方关闭描述符，已经运行的任务持有描述符直到绑定完成。取消后的任务不能提交可复用摘要。装载前后均检查固定 FD，READY 仍需通过身份、版本、活体以及位置配置回执校验。

## 原生库何时需要重写

每个客体的槽位共用 `guests/<pkg>/lib/.extract.lock`。持锁后读取 `.extract_stamp`，其中保存 ABI 与有序 base/split 摘要链的 SHA-256，以及上次安装的库数。命中时完全跳过原生库 ZIP 遍历、解压和探针准备。测量耗时仍包含加锁和读取标记。

未命中时，写入者先使旧标记失效，按归档顺序解压所选 ABI。每个库先写临时文件，完成同步后原子替换旧 inode。旧映射可以继续持有原 inode。写入者通过 `.extract_owned` 记录自己发布的库，在换版时只清理这份记录中已移除的库。完成清理后，最后一步才原子发布新标记。中断后下次装载重做。当前宿主使用 arm64-v8a。

`GUEST_LOAD extracted native libs=N` 保留既有验收格式，N 表示已准备好的库数。实际执行解压时另有 `GUEST_NATIVE_EXTRACT_WRITE`。诊断步骤 `SO_EXTRACT_DONE` 记录整段耗时。

## 服务调用的同步语义

同进程服务和已缓存的远端服务可以直接构造实际槽位壳。主线程首次启动或绑定已声明且启用的远端服务时，派发线程完成 ensure 和真实 AMS 调用。处于同一进程队列中的后续调用依序发送。绑定尚在排队时收到的 unbind 也会排到对应绑定之后。工作线程直接发起的启动或绑定仍可取得实际 AMS 结果。

冷绑定返回 1 表示已排队。AMS 拒绝或装载失败时记录 `GUEST_SERVICE_DISPATCH_FAIL`，若有连接则回调空绑定。冷启动立即返回解析出的**客体 Service ComponentName**。此时物理槽号仍由注册进程分配，后台取得 READY 回执后使用真实壳组件。调用者无法同步收到稍后发生的启动失败。[Android Context 服务接口](https://developer.android.com/reference/android/content/Context#startService(android.content.Intent))

## Binder 调用方与业务参数

| 入口 | 处理方式 |
| --- | --- |
| 音频、账号、显示、用户、Telecom、DropBox、传感器隐私、蓝牙管理、使用统计 | 独立探测服务和接口描述符。通过 ServiceManager 缓存安装代理，并更新已知的框架单例引用。安装状态进入诊断报告。 |
| Power、Vibrator、MediaSession、Shortcut、Autofill、Connectivity、Netstats | 使用统一参数处理，保留已有的唤醒锁、振动 UID、快捷方式写操作、Autofill 回调与网络调用适配。 |
| Clipboard、输入法、存储、Alarm、JobScheduler、Window、AppOps | 在原代理上处理调用参数。保留窗口和 EditorInfo、JobInfo、闹钟及 AppOps 委托链的既有行为。 |
| AM、ATMS、PM、通知 | 按参数角色处理 caller。广播 feature、绑定实例名、通知标识和标签各自保留语义。包查询支持 int/long flags，当前用户的自身 UID 可映射回客体。权限检查需客体声明权限并由系统判定宿主是否获授。客体请求自身退出历史时返回空列表，宿主诊断继续按物理槽位、PID 和时间窗查询。 |

`CallerArguments` 按实际声明接口、方法名及完整 JVM 描述符缓存参数角色。当前 292 条已知签名取自 API 32、33、34、36 框架代理。对于新增重载，运行时如果保留 callingPackage、opPackageName 等参数名，就按其角色处理。缺少语义信息的未知 String 透传。例如查询某账号类型对某包的可见性时，目标包与调用包都可以是同一串文本，只有调用包位置可以改写。表可通过仓库中的生成器和相应版本的框架 JAR 重建。[签名表生成器](../tools/generate_caller_slots.py)

类型明确的 AttributionSource 按自身 UID 与客体包名双重匹配，复制调用节点，保留 token、tag 和委托链。WorkSource 只替换匹配的 UID 与包名对，保留其他计费对象及工作链。AppOps 沿用既有的同 UID 委托链兼容路径。平台拒绝的权限请求仍由系统裁决。

## 验证范围

| 检查 | 本次结果 |
| --- | --- |
| Java 17 和 D8 | 宿主和两个客体变体按项目 SDK 36 编译，D8 最低 API 31。宿主另用 SDK 37 桩编译检查。 |
| 原生库缓存 | 四个独立 JVM 竞争同一目录，一次写入。另覆盖二次命中、split 顺序、ABI、失败重试和等长库换版。 |
| 远端服务与 Binder 参数 | 在 Robolectric API 32、33、34、36 上，阻塞注册回执时，主线程的启动和绑定均已返回；解除阻塞后，真实端点收到带正确代次与 PID 的壳。另校验新服务的调用包、标签、查询目标、外部 UID 和 WorkSource。 |
| 全量 JUnit | 152 项中 151 项通过。诊断上传测试 gzipPostToLoopbackServer 在绑定本地监听套接字时被沙箱拒绝。更新器测试使用项目默认的 versionCode 1，以匹配其版本 2 升级夹具。 |
| 位置离线自测 | `verify_location_consistency.sh --selftest` 通过 227 项解析器用例、120 项 shell 用例。 |
| 设备验收 | 验证环境限制 ADB 建立本地监听。该构建未复测 Phase 1–2 的 103 项门禁、24 项定位门禁或 ColorOS 17 的输入延迟。 |

Phase 12 的远端活动、GuestService、原生库及归属链日志门禁沿用原脚本。真机复测时，需在同一 PID 的日志和 ANR trace 中核对 WelcomeActivity 输入分发、远端 Service 的实际连接结果及冷、热两次抽取耗时。离线结果没有测量 ColorOS 的毫秒级延迟，也没有执行客体自身的 Application.onCreate。

### 槽位死亡后的 Activity 恢复边界

`:hs` 收到控制 Binder 死亡通知后撤销槽位凭据。普通冷壳继续记录 `STUB_ACTIVITY_REJECTED` 并结束自身。注册进程从已校验的 APK 文件描述符建立 Activity 索引，只有活体客体槽能为自身已声明的组件申请通知票据。客体 Activity 通知点击进入未导出的 `GuestPendingActivity`。它核对原系统 PendingIntent 仍有效，再由宿主主进程向 `:hs` 兑换票据。注册进程复核包、类和摘要，返回当前 READY 槽或执行 ensure。客体返回栈中的各 Activity 按序绑定新槽号、代次、PID 和摘要。换版或注册进程丢失票据后，旧通知无法触发装载。

`verify_phase12.sh` 的相关门禁为 `G_SLOT_DEATH_RECYCLED`、`G_SLOT_REALLOCATED` 和 `G_P2_ALIVE_AFTER_P0_DEATH`。它们要求死亡回收、可信重载后代次恰好加一，以及同任务 P2 ActivityRecord 保持存活。脚本没有按 `STUB_ACTIVITY_REJECTED` 日志文字计数。
