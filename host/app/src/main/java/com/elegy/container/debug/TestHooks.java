package com.elegy.container.debug;

import android.util.Log;

import java.lang.reflect.Method;

/**
 * 仅用于设备门禁的故障注入开关，默认关闭。
 *
 * <p>{@code debug.container.force_dispatch_fail=1}（shell 可写）时，跨进程服务绑定的
 * 乐观异步派发会在真正到达 AMS 前失败，用于验证容器的失败回调语义与 Binder 签名对账。
 * 生产路径不读该属性以外的任何测试状态。</p>
 */
public final class TestHooks {

    private static final String TAG = "Container";
    private static final String PROP = "debug.container.force_dispatch_fail";

    private TestHooks() {
    }

    public static boolean forceDispatchFailure() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("get", String.class);
            get.setAccessible(true);
            Object v = get.invoke(null, PROP);
            boolean on = v instanceof String && ("1".equals(v) || "true".equals(v));
            if (on) Log.i(TAG, "TESTHOOK force_dispatch_fail=1");
            return on;
        } catch (Throwable t) {
            return false;
        }
    }
}
