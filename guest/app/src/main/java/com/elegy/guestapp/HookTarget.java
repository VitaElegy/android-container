package com.elegy.guestapp;

/** L3 插桩目标：native 方法由宿主 libcontainer_native 注册/替换/恢复。 */
public class HookTarget {
    public native int value();

    public static native boolean installHooks();

    public static native boolean removeHooks();
}
