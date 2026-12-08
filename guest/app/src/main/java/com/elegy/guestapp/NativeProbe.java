package com.elegy.guestapp;

/** 客体自带 native 库入口，用于验证容器对客体 .so 的 IO 重定向。 */
public final class NativeProbe {

    static {
        System.loadLibrary("guestnative");
    }

    private NativeProbe() {
    }

    public static native String readProperty(String key, boolean callback);

    public static native int openSelf(String path);

    public static native int dlopenGuestPath(String path);

    public static native String dlopenGuestPathInfo(String path);

    public static native String ctorRecheck();

    public static native String dlopenFdProbe(String path);

    public static native String dlopenNsProbe(String path);

    public static native String l2Native(String packageName);
}
