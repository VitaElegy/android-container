package com.elegy.container.core;

import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Hidden API 访问层。
 *
 * 方案 A（首选，无需改系统设置）：通过 JNI 调用
 * dalvik.system.VMRuntime#setHiddenApiExemptions(new String[]{"L"})。
 * JNI 的方法解析不经过 hiddenapi 的反射过滤，因此在 targetSdk 36 默认拦截下依然可用。
 *
 * 方案 B（兜底/对照）：userdebug 设备上 `settings put global hidden_api_policy 1`。
 *
 * 所有通过本类的反射调用都必须在 ensureExempt() 成功之后进行。
 */
public final class HiddenApi {

    private static final String TAG = "Container";

    private static final Object LOCK = new Object();
    private static volatile int sState = 0; // 0=未尝试 1=成功 -1=失败
    private static volatile String sDetail = "";
    private static volatile boolean sLibLoaded;

    private HiddenApi() {
    }

    static {
        preload();
    }

    public static void preload() {
        if (sLibLoaded) {
            return;
        }
        synchronized (LOCK) {
            if (sLibLoaded) {
                return;
            }
            try {
                System.loadLibrary("container_native");
                sLibLoaded = true;
                Log.i(TAG, "HIDDEN_API native lib loaded");
            } catch (Throwable t) {
                Log.e(TAG, "HIDDEN_API native lib load failed: " + t);
            }
        }
    }

    /** JNI 入口：设置 hiddenapi 全量豁免（前缀 "L"）。 */
    private static native boolean nativeExemptAll();

    /** 只走 JNI 的 setHiddenApiExemptions 探针（绕过 Java 兼容层）。 */
    public static boolean nativeOnlyProbe() {
        preload();
        try {
            return nativeExemptAll();
        } catch (Throwable t) {
            Log.w(TAG, "HIDDEN_API nativeOnlyProbe failed: " + t);
            return false;
        }
    }

    /** 仅用于自检：返回 native 层编译 ABI 信息。 */
    public static native String nativeBuildInfo();

    /** 纯 JNI 路径探针：直接调用 ActivityThread.currentActivityThread()。 */
    public static native boolean nativeProbeActivityThread();

    private static boolean blockMemberProbe() {
        try {
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                java.lang.reflect.Field f = Class.forName("android.app.LoadedApk")
                        .getDeclaredField("sApplications");
                f.setAccessible(true);
                return f.get(null) != null;
            }
            java.lang.reflect.Method m = Class.forName("dalvik.system.VMRuntime")
                    .getDeclaredMethod("setHiddenApiExemptions", String[].class);
            m.setAccessible(true);
            return true;
        } catch (Throwable t) {
            sDetail = String.valueOf(t);
            Log.e(TAG, "HIDDEN_API blocked_probe failed: " + t);
            return false;
        }
    }

    public static boolean ensureExempt() {
        if (sState == 1) {
            return true;
        }
        if (DebugFlags.on("debug.container.nobypass")) {
            Log.i(TAG, "HIDDEN_API ensureExempt skipped by debug.container.nobypass");
            boolean ok = blockMemberProbe();
            sState = ok ? 1 : -1;
            Log.i(TAG, "HIDDEN_API ensureExempt bypass=false nativeOk=false verified=" + ok
                    + " detail=" + sDetail);
            return ok;
        }
        synchronized (LOCK) {
            if (sState == 1) {
                return true;
            }
            preload();
            // 1) LSPosed 兼容层：通过 ArtMethod 绕过取到 VMRuntime 并设置全量豁免
            boolean bypassOk = false;
            try {
                bypassOk = org.lsposed.hiddenapibypass.HiddenApiBypass
                        .addHiddenApiExemptions("L");
            } catch (Throwable t) {
                Log.e(TAG, "HIDDEN_API bypass failed: " + t);
            }
            boolean nativeOk = false;
            if (sLibLoaded) {
                try {
                    nativeOk = nativeExemptAll();
                } catch (Throwable t) {
                    Log.e(TAG, "HIDDEN_API nativeExemptAll threw: " + t);
                }
            }

            // 用一次真实反射验证豁免是否生效
            boolean verified = blockMemberProbe();

            // 兜底：直接反射设置（在 hidden_api_policy=1 的设备上会成功）
            if (!verified) {
                try {
                    Class<?> vmr = Class.forName("dalvik.system.VMRuntime");
                    Object rt = vmr.getDeclaredMethod("getRuntime").invoke(null);
                    Method m = vmr.getDeclaredMethod("setHiddenApiExemptions", String[].class);
                    m.invoke(rt, (Object) new String[]{"L"});
                    verified = blockMemberProbe();
                } catch (Throwable t) {
                    sDetail = sDetail + " | reflectFallback: " + t;
                }
            }

            sState = verified ? 1 : -1;
            Log.i(TAG, "HIDDEN_API ensureExempt bypass=" + bypassOk + " nativeOk=" + nativeOk
                    + " verified=" + verified + " detail=" + sDetail);
            return verified;
        }
    }

    public static boolean isExempt() {
        return sState == 1;
    }

    public static String status() {
        return "state=" + sState + " native=" + sLibLoaded + " detail=" + sDetail;
    }

    // ---------------------------------------------------------------- 反射工具

    public static Class<?> cls(String name) throws ClassNotFoundException {
        return Class.forName(name);
    }

    public static Object callStatic(String className, String method, Class<?>[] sig, Object... args)
            throws Exception {
        Class<?> c = Class.forName(className);
        Method m = c.getDeclaredMethod(method, sig);
        m.setAccessible(true);
        try {
            return m.invoke(null, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }

    public static Object call(Object target, String className, String method,
                              Class<?>[] sig, Object... args) throws Exception {
        Class<?> c = target != null ? target.getClass() : Class.forName(className);
        Method m = findMethod(c, method, sig);
        m.setAccessible(true);
        try {
            return m.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof Exception) {
                throw (Exception) cause;
            }
            throw e;
        }
    }

    private static Method findMethod(Class<?> c, String name, Class<?>[] sig)
            throws NoSuchMethodException {
        Class<?> cur = c;
        while (cur != null) {
            try {
                return cur.getDeclaredMethod(name, sig);
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        throw new NoSuchMethodException(c.getName() + "." + name);
    }

    public static Object getStaticField(String className, String name) throws Exception {
        Class<?> c = Class.forName(className);
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    public static void setStaticField(String className, String name, Object value) throws Exception {
        Class<?> c = Class.forName(className);
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        f.set(null, value);
    }

    public static Object getField(Object target, String name) throws Exception {
        Field f = findField(target.getClass(), name);
        f.setAccessible(true);
        return f.get(target);
    }

    public static void setField(Object target, String name, Object value) throws Exception {
        Field f = findField(target.getClass(), name);
        f.setAccessible(true);
        f.set(target, value);
    }

    public static void setFieldType(Object target, String name, Class<?> type, Object value)
            throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                if (type.isAssignableFrom(f.getType()) || f.getType().isAssignableFrom(type)) {
                    f.setAccessible(true);
                    f.set(target, value);
                    return;
                }
            } catch (NoSuchFieldException ignored) {
            }
            c = c.getSuperclass();
        }
        throw new NoSuchFieldException(name);
    }

    private static Field findField(Class<?> c, String name) throws NoSuchFieldException {
        while (c != null) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
