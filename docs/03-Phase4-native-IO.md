# Phase 4：Native IO 重定向（PLT/GOT）

> 目标：解决 MMKV、SQLite/WCDB、Chromium/WebView、日志库直接用客体包名拼路径调 libc 的问题。
>
> 当前状态：**R49 锁定 APK（`app-probe.apk` SHA-256 `52fdea3f12abd5e5c574b5dab7407ad86aa8482842a3701d77b975c20c9c7a0d`）已在 7 环境完成实测：API34 / API35-4K / API35-16K / API36 真机均为 `103/103 PASS`，API31 为 `102/103`、API32/33 为 `101/103`（仅 `G_EXT_BROADCAST_*` 模拟器可观测性差异），Native IO 门禁 7 环境全 PASS。**
> 锁定基线：`io_hook.c` = `4ed3404e319c393af5fd7f15cd91332666135ad195d055a2dc43cf588b81d95f`；`expected_gates.txt` = `7d08c62cda7cb6e7e7caf8587a2a73345518a4f8065abe2bc872905ddc2c4a4a`（103 条）；冻结清单 `artifacts/r49-freeze-20261206-014721/frozen_sha256.txt`（112/112 OK，0 警告）；锁审计 `artifacts/lock-audit-20261206-024153` 录得 `135 PASS / 6 FAIL`（退出码 1，6 条 FAIL 全部源自 API31–33 外部广播可观测性）。
> 5 专项全部 PASS（`splitres` / `hiddenapi-neg` / `fortify-neg` / `native-negative` / `location-consistency` 真机 24/24，R49 Phase 5 安全审计 `5/5 PASS`，唯一 P1 为受保护 `diag_*.txt` 中 40 处合成预设 BSSID，标准 logcat/cleanup 0 泄露）；跨 API 模拟器定位抽检为 API35-16K `20/1`、API31 `8/3` 与 `1/1`。边界：D1–D3 容器/Binder/Native I/O（不覆盖 D4–D7 内核/HAL/服务端 IP/Play Integrity），16 KiB 仅模拟器 `Ps16k_API35` 验证，`user` 正式签名版 ROM 未覆盖。

## 1. 设计约束

- **不引入第三方 hook 库**：自己解析 `dl_iterate_phdr` + `PT_DYNAMIC` + `DT_JMPREL`，只做 PLT/GOT。
- **16 KiB 安全**：页大小一律 `sysconf(_SC_PAGESIZE)`，不硬编码 4096；mprotect 按实际页大小对齐。
- **路径映射主路径以栈缓冲为主**：常见 IO 重定向不分配；`realpath(NULL)` 与 `guest_native` 诊断会分配，装载器扫描路径存在锁与 `dl_iterate_phdr` 串行化，不能概括为“零分配、不拿锁”。
- **避免递归**：`open/openat/stat/...` 的替换实现直接走 `syscall(SYS_*)`，不回跳 libc；
  `execve/realpath/dlopen` 用安装前 `dlsym` 保存的真实函数。
- **白名单直通**：只重写客体三套前缀，`/system`、`/vendor`、`/apex`、`/data/app` 等一律不动。

## 2. 路径映射

| 客体路径前缀 | 宿主任目录 |
| --- | --- |
| `/data/data/<guest>` | `<host dataDir>/guests/<guest>` |
| `/data/user/0/<guest>` | 同上 |
| `/data/user_de/0/<guest>` | 同上 |

例如 `/data/data/com.elegy.guestapp/probe.txt` →
`/data/user/0/com.elegy.container/guests/com.elegy.guestapp/probe.txt`。

## 3. 拦截集（当前实现）

| 类别 | 符号 |
| --- | --- |
| 打开/访问 | `open`、`openat`、`__openat`、`access`、`faccessat` |
| 元数据 | `stat`、`lstat`、`fstatat`、`statx` |
| 目录/文件操作 | `mkdir`、`mkdirat`、`unlink`、`unlinkat`、`rename`、`renameat`、`renameat2`、`fchmodat`、`opendir` |
| 链接 | `readlink`、`readlinkat`、`realpath` |
| 执行/装载 | `execve`、`dlopen`、`android_dlopen_ext` |

`dlopen` 钩子在真实加载完成后重扫模块，让**新加载的客体 .so** 也拿到 patch。

`getcwd`/`readlink`/`realpath` 均已实现反向还原；`getcwd` 按 POSIX 契约处理 exact-fit 与小缓冲。FORTIFY 侧按 Bionic 实际导出：`__getcwd_chk`/`__readlink_chk`/`__readlinkat_chk` 经 PLT/GOT 进 hook；Bionic 不导出 `__realpath_chk`（`realpath` 是编译期检查），`hook_realpath_chk` 仅作 handler 单测。`execve` 的 argv[0]/env 批量改写仍未做。

## 4. 关键实现点

1. **DT_* 指针自适应**（踩过大坑）：
   bionic 重定位后 `DT_SYMTAB/DT_STRTAB/DT_JMPREL` 可能是**绝对地址**，再 `+base` 会遍历垃圾
   `Rela` 并写坏 GOT。实测 API 31 上表现为 RenderThread 在 `libEGL` 里 `strstr` 崩溃：

   ```
   F libc: Fatal signal 11 ... fault addr 0x43006500630060
   #00 __strchr_aarch64
   #01 strstr
   #02 android::egl_display_t::initialize(int*, int*)
   ```

   修复：`resolve_dyn_ptr()` 判断值是否已落在 `[base, end)`，否则才加 base；并校验
   `JMPREL` 范围、`r_offset` 对齐、符号索引上界。
2. **模块范围**：`end = max(p_vaddr + p_memsz)`，所有表/槽位必须落在范围内。
3. **跳过自身与核心库**：`libc.so`、`libdl.so`、`linker`、`libcontainer_native` 不打 patch。
   **默认只 hook 应用/客体 .so**（`/data/app`、`/data/user`、`base.apk!/lib/…`）与
   `libsqlite.so`、`libnativeloader.so`；系统图形库（libEGL/libhwui 等）默认跳过，可用
   `debug.container.hooksystem=1` 放开。
4. **符号表上界**：`.dynsym` 无显式计数，用 `DT_STRSZ` 与 `.dynstr - .dynsym` 距离做上界，
   并要求槽位落在非可执行 `PT_LOAD` 内，避免越界读到垃圾符号名后误改 GOT。
5. **GOT/RELRO 页写入后恢复原权限**：写前读 `/proc/self/maps` 记录原权限，非可写页
   写完立即 `mprotect` 还原，运行期断言 `got_ro=1`；历史排查经过保留在 §5.3。

## 5. 验证

### 5.1 静态门禁 `scripts/verify_native.py`

检查 ELF64/AArch64、所有 `PT_LOAD.p_align >= 16384`、无 RWX 段、`vaddr/offset` 同余、
必需符号（JNI 入口 / `ht_open` / `ht_stat`）。R49 锁定 APK 输出：

```
PASS libcontainer_native.so: ELF64/AArch64, 4 PT_LOAD >= 16K, 63 dynsyms, no RWX
PASS libhooktest.so: ELF64/AArch64, 3 PT_LOAD >= 16K, 64 dynsyms, no RWX
```

门禁已绑定到**实际装机 APK**：`verify_native.py --apk <apk>` 从 APK 解出 `.so` 再检查，
不再按 mtime 取构建中间产物。负例 `native-negative-20261206-021751` 覆盖 missing/badalign/empty
（exit 1/1/2），正例从 `artifacts/lock50/app-probe.apk` 解出两库并 PASS。

APK 内 `.so` 的 zip 对齐单独用 `zipalign -c -P 16 4` 校验（脚本已接入）：

```
$ zipalign -c -P 16 4 artifacts/lock50/app-probe.apk
$ echo $?
0
```

R49 锁定 APK 通过；脚本按退出码判定，不依赖具体 load offset 文本。

### 5.2 动态验证（七环境）

`libhooktest.so` 是独立的“客体 native 库”样本，`ht_open/ht_stat` 通过 PLT 调 libc：

```
io_hook patched 17 slots in .../libhooktest.so
GUEST_IO installed=true probe=open=87 stat=0 size=0 statx=0 chmod=0 rename=0 opendir=0 fdlink=1 cwd=1 getcwd_ret=1 getcwd_exact=1 getcwd_small=1 realpath=1 getcwd_chk=1 readlink_chk=1 readlinkat_chk=1 realpath_chk=1 got_ro=1 ... hostFile=true
```

宿主目录实际落盘：

```
-rw------- u0_a... u0_a... ... /data/data/com.elegy.container/guests/com.elegy.guestapp/probe.txt
```

R49 七环境（API31/32/33/34/35/35-16K/36）`G_GUEST_IO` 全部 PASS；验收脚本已把
`getcwd_ret/getcwd_exact/getcwd_small`、`cwd_null0/cwd_null_exact/cwd_null_small`、
`readlinkat_exact/longcwd/readlink_trunc/readlink_long`、`readlinkat_efault/readlink_efault` 等
边界探针纳入 103 条门禁；另有 `GUEST_NATIVE_AFTER_REMOTE` 回归跨进程 .so 竞态。

### 5.3 两次真实崩溃与修复

1. **相对/绝对指针混用**（API 31）：`DT_JMPREL` 已是绝对地址又加 base，遍历垃圾 `Rela`
   写坏 libEGL GOT → `strstr` SIGSEGV（fault addr 0x43006500630060）。修复：`resolve_dyn_ptr` 自适应 + 范围校验。
2. **越界符号 + 全量系统库 patch**（API 33/34）：`.dynsym` 越界读到垃圾符号名，偶发命中
   `open` 后改写非 open 槽位。关闭 Native IO 的 A/B 让第二个 Activity 恢复，说明触发条件
   在 Native IO 对系统库的处理；收窄到「应用 .so + libsqlite + libnativeloader」后崩溃消失。
   需要保留的边界：崩溃发生在 `SecondActivity.onCreate` 打印后约 166 ms 的 RenderThread，
   只 grep 启动日志会漏掉；验收脚本因此新增 crash buffer 采集与断言。
   当时把「GOT 页改回只读」也一起改了，但单独回退该改动并不能修复，**懒绑定归因未证实**。

### 5.4 客体自带 .so 的加载与重定向

1. `GuestLoader.extractNativeLibs()` 解压 APK 内 `lib/arm64-v8a/*.so` 到
   `<host>/guests/<pkg>/lib`，并授予可读/可执行；
2. `PathClassLoader` 的 librarySearchPath 指向该目录，客体 `System.loadLibrary("guestnative")` 正常加载；
3. `System.loadLibrary` 走 **libnativeloader** 的 `android_dlopen_ext`，因此把
   `libnativeloader.so` 加入允许列表；新加载的客体 .so 会被补 patch；
4. 客体 .so 内 `open("/data/data/com.elegy.guestapp/native_probe.txt")` 被重定向：

```
GUEST_LOAD extracted native libs=1
GUEST_NATIVE open=98
-rw------- ... /data/data/com.elegy.container/guests/com.elegy.guestapp/native_probe.txt
```

API 31/32/33/34/35/36 与 16K 模拟器全部通过（主脚本 `verify_native.py` 与 `GUEST_IO` 门禁）。

### 5.5 FORTIFY / RELRO / dlopen 终验

- `__getcwd_chk`、`__readlink_chk`、`__readlinkat_chk` 越界时打印
  `CONTAINER_FORTIFY_FATAL: ...` 并 `abort()`；负例崩溃栈在 `libcontainer_native.so`，
  不是 libc 的 `__*_chk`。`realpath` 在 Bionic 无 `__realpath_chk`（编译期检查），
  `hook_realpath_chk` 仅做 handler 单测（`realpath_handler=1`）。
- `patch_slot` 写入后按 `/proc/self/maps` 恢复原页权限，探针 `got_ro=1`。
- 客体以自身路径 dlopen 被重定向，`GUEST_NATIVE_DLOPEN value=12345`；FD/namespace 透传用例
  `G_GUEST_DLOPEN_FD_PASSTHROUGH` / `G_GUEST_DLOPEN_NS_PASSTHROUGH` 在七环境 PASS。
- R49 `fortify-neg-20261206-014940`：`getcwd/readlink/readlinkat/open_2/openat_2/realpath_handler`
  全 PASS，6 个预期子进程 `SIGABRT` 全部绑定 PID/APK，0 意外崩溃。

终验 dynsym：`libcontainer_native.so=63`、`libhooktest.so=64`（`verify_native.py` 正例）。

### 5.6 L2 Native 专项验收

- `/proc/self/{maps,mounts,mountinfo}` 走密封、以 `O_RDONLY` 重开的 memfd。FD 反查从内核
  返回的 memfd 名称识别视图类型，原 FD 关闭后仍可查询副本，不需要维护 FD 表。
  宿主的 GOT 页权限检查仍走原始 `SYS_openat`，读取真实 maps。
- 二次加载向 linker64 传递 PLT 调用点的原始返回地址。路径加载用客体真实路径，
  FD/offset 和显式 namespace 请求保留原参。`dl_iterate_phdr` 只投影对客体回调可见的名称。
- `debug.container.seccomp=1` 仅在槽位初始化时启用额外的 ARM64 TRAP 过滤器。
  `SIGSYS` 处理器在原线程重放五个路径调用，保留 dirfd 和输出缓冲语义。
  过滤器不代替 Android 的 app 策略，也不处理 raw `/proc` 视图合成。关闭开关须重启进程。
  该调试模式不支持 `execve` 切换到新进程映像，因为过滤器会继承而信号处理器不会。

在已解锁的 API 36 arm64 设备上运行下列命令。脚本先构建 APK 并检查三份 ELF，
再用不同槽位进程分别验证开关关闭和开启，并保存 logcat。默认用 debug APK 和
`run-as`，不要求设备 root。`--probe` 可换成非 debuggable 宿主 APK，仅 staging 需要
已经是 root 的 adbd，客体仍在非 root 应用域执行。

```bash
python3 scripts/verify_l2_native.py [serial]
```

## 6. 剩余工作

1. pthread 并发 patch 的暂停方案；
2. 零售 16 KiB 真机（模拟器 `Ps16k_API35` 已通过）；
3. `execve` 的 argv[0]/env 路径改写；
4. 用 ART inline hook 替换 LSPosed 依赖（hidden API 长期方案）；
5. 能力边界：Native IO 属应用层兼容层（D3），不覆盖内核/HAL、基带、服务端 IP 地理核验、
   Play Integrity 硬件证明（D4–D7）；`user` 正式签名版 ROM 未覆盖。
