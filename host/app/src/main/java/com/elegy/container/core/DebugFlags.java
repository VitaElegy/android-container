package com.elegy.container.core;

/** 仅用于 A/B 排查的运行时开关（adb shell setprop debug.container.xxx 1）。 */
public final class DebugFlags {

    private DebugFlags() {
    }

    public static boolean on(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object v = sp.getMethod("get", String.class).invoke(null, key);
            return "1".equals(v);
        } catch (Throwable t) {
            return false;
        }
    }
}
