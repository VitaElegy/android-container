package com.elegy.guestapp;

/** 模拟第三方定位 SDK：native 取值，由容器适配点改写。 */
public class SdkLocation {
    public native double latitude();

    public static native boolean installAdapter();

    public static native boolean removeAdapter();
}
