package com.elegy.guestapp;

import android.util.Log;

/** 只调 Java SystemProperties 的探针，用于与 Native 读值对照。 */
public final class SysPropProbe {
    public static void run() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            java.lang.reflect.Method get = sp.getDeclaredMethod("get", String.class);
            get.setAccessible(true);
            Object v = get.invoke(null, "ro.product.model");
            Log.i("GuestApp", "GUEST_SP java=" + v);
        } catch (Throwable t) {
            Log.e("GuestApp", "GUEST_SP_FAIL", t);
        }
    }
}
