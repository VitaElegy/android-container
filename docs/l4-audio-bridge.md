# L4 标准音频 API 桥接

`GuestLoader` 在加载客体 DEX 前依次运行 Sensor 和 Audio 改写。两组规则复用 `DexCallSiteRewriter`，只重定向精确匹配的普通和 range 虚调用，不改写构造器调用，也不修改原 APK。属性 `debug.container.audio=1` 在新客体槽位进程启用合成音频。未设置或为 `0` 时，每个被桥接的调用都交还同一个 Android 对象及同一个系统重载。改变属性后需重启槽位进程。

## AudioRecord

普通 `AudioRecord.Builder.build()` 在合成模式按 Builder 格式创建不连接原生录音设备的 `AudioRecord` 对象。它依赖 AOSP 路由代理使用的 `AudioRecord(long)` 和容器已初始化的 framework 反射兼容层。隐藏成员不兼容时，构建明确失败，不回落到真实麦克风。旧式公开构造器仍由 Android 执行参数校验和初始化。在 AOSP API 36，录音权限被拒时，旧式构造器会留下一个配置已填入、未初始化的 Java 对象，桥接接管其生命周期。旧式构造器并不保证完全避开设备初始化，推荐 Builder 路径。参见 [AOSP Android 16 AudioRecord](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/android-16.0.0_r1/media/java/android/media/AudioRecord.java)。

每次开始录音打开独立 native 会话。默认是 48 kHz，波形是 440 Hz 正弦，PCM16 峰值 12000。每个实例拥有独立的相位和游标，停止或释放不影响别的实例。以完整帧读取，处理数组偏移和直接缓冲区容量，不移动 `ByteBuffer` 的 position/limit。合成数据可立即生成，不模拟真实采集设备的阻塞时序、路由、同步事件或回放捕获。

## MediaRecorder

公开构造器保留，合成音频配置不进入原生录音链路。支持仅音频的 AAC-LC / MPEG-4（建议 .m4a），默认 48 kHz 单声道，也可指定编码器支持的采样率和单、双声道。支持路径、`File` 和可写且可 seek 的 `FileDescriptor`。在 `prepare()` 返回后，调用者可以关闭自己的 FD。后台线程按采样率生成 PCM，通过标准 `MediaCodec` 编码，用 `MediaMuxer` 写音轨。时间戳由已提交帧数计算。`stop()` 和录制中的 `release()` 提交 EOS 并等待封装完成。混合音视频、其他编码器和容器不在合成范围内。参见 [Android MediaMuxer API](https://developer.android.com/reference/android/media/MediaMuxer)。

## 验收

```sh
gradle :host:app:testDebugUnitTest --tests '*DexCallSiteRewriterTest'
bash scripts/selftest_media_hubs.sh
gradle :host:app:assembleDebug :guest:app:assembleMainappDebug
python3 scripts/verify_audio_bridge.py [serial]
```

普通启动不执行音频探针。脚本为两个进程分别设置 `debug.container.audio`，用 `debug.container.audio_probe=1` 触发客体探针，并在验收后恢复修改过的属性和权限授予状态。模式 1 在没有 `RECORD_AUDIO` 时验证 Builder 和旧式构造、六个读重载的 PCM、生命周期、两个独立会话和三种输出目标的 AAC 元数据及样本。模式 0 验证相同调用进入系统并在无权限时被拒。脚本检查同一客体进程中的 DEX 改写日志、拒绝 `VerifyError` 和 `FATAL EXCEPTION`，并在 `artifacts/` 保存证据。用已 root 的 adbd 验证非 debuggable 宿主时可将构建任务改为 `assembleProbe` 并传入 `--probe`。
