package com.elegy.container.core;

/** native IO 重定向（PLT/GOT hook）入口。 */
public final class NativeIo {

    static {
        System.loadLibrary("container_native");
    }

    private NativeIo() {
    }

    /**
     * 安装 libc IO hook。
     *
     * @param hostRoot 客体在宿主私有目录下的根（/data/user/0/<host>/guests/<pkg>）
     * @param guestPkg 客体包名（用于生成 /data/data|/data/user/0|/data/user_de/0 前缀）
     */
    public static native boolean nativeInstall(String hostRoot, String guestPkg);

    /** 客体路径表，CE/DE 与进程级 cmdline 由 GuestLoader 一次性提供。 */
    public static native boolean nativeInstallPaths(String hostRoot, String guestPkg,
                                                    String deRoot, String cmdlinePath);

    /** 通过独立 libhooktest.so 走 PLT 调用 open/stat，验证重定向是否生效。 */
    public static native String nativeProbe(String path);

    /** FORTIFY 越界负例：子进程中分别触发 getcwd/readlink/realpath 的 SIGABRT。 */
    public static native String nativeFortifyNegative();

    /** /proc 虚拟视图自检：ok/lines/leak/readlink/sample。 */
    public static native String nativeProcView();

    /** dl_iterate_phdr 投影后仍含宿主前缀的条目数；<0 表示探针不可用。 */
    public static native int nativeLinkerPrefixCount();

    /** API 36 seccomp 边界探针（隔离子进程）：user_notif/openat/addfd/continue。 */
    public static native String nativeSeccompProbe();

    /** seccomp v2：监督端不继承过滤器，ADDFD/CONTINUE 分离验证。 */
    public static native String nativeSeccompProbe2();

    /** L5：设置 __system_property_get 返回的虚拟型号（与 Build 覆盖同源）。 */
    public static native void nativeSetVirtualModel(String model);

    /** L3 静态入口 shim 自检：分发一次并尾跳到 backup（返回 1 表示通过）。 */
    public static native int nativeArtShimTest();

    /** L5 属性探针：经 PLT 调用 __system_property_get，返回读到的值。 */
    public static native String nativePropProbe(String name);

    /** L4 时钟同源探针：虚拟/真实 MONOTONIC 差值。 */
    public static native String nativeClockProbe();

    /** L3：注册原始 native 实现 / 安装替换 / 卸载恢复。 */
    public static native boolean nativeEnsureHookTarget(Class<?> target);

    public static native boolean nativeInstallHook(Class<?> target);

    public static native boolean nativeRemoveHook(Class<?> target);

    /** 在宿主侧把 value/installHooks/removeHooks 注册到客体 HookTarget 类。 */
    public static native boolean nativeRegisterHookTarget(Class<?> target);

    /** L3 SDK 适配点：注册客体 SdkLocation 的取值入口。 */
    public static native boolean nativeRegisterSdkAdapter(Class<?> target);

    /** L4：注册客体虚拟传感器入口（start/stop/read）。 */
    public static native boolean nativeRegisterSensor(Class<?> target);

    /** L4：注册客体虚拟音频入口（start/stop/read）。 */
    public static native boolean nativeRegisterAudio(Class<?> target);

    /** L4 synthetic PCM sessions owned by the standard audio API bridge. */
    public static native long nativeAudioOpen(int sampleRate);
    public static native void nativeAudioClose(long session);
    public static native int nativeAudioRead(long session, short[] out, int frames);

    /** L4 synthetic NV21 streams owned by the standard camera API bridge. */
    public static native long nativeCameraOpen(int width, int height);
    public static native void nativeCameraClose(long session);
    public static native int nativeCameraRead(long session, byte[] out);

    /** 只读 ArtMethod 布局探测：返回可执行区间内的疑似 entry 偏移。 */
    public static native String nativeArtProbe(java.lang.reflect.Method m);

    /** 冷/热两个方法的入口对比，返回不同偏移（即 quick entry 候选）。 */
    public static native String nativeArtPairProbe(java.lang.reflect.Method cold,
                                                   java.lang.reflect.Method hot);

    /** 原生方法 vs Java 方法的 ArtMethod 字段对比（定位 entry_jni/entry_quick）。 */
    public static native String nativeArtCompare(java.lang.reflect.Method javaMethod,
                                                 java.lang.reflect.Method nativeMethod);

    /** L3：对自有 Java 方法替换 quick entry（install=true）或恢复。 */
    public static native int nativeHookJavaMethodAt(java.lang.reflect.Method m,
                                                    boolean install, int offset);
}
