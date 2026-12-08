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
    private static final String TARGET = "debug.container.force_dispatch_target";

    private TestHooks() {
    }

    /** targetClass 为空表示只按开关；非空时仅注入到该客体组件，避免误伤 startService/其它绑定。 */
    public static boolean forceDispatchFailure(String targetClass) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getDeclaredMethod("get", String.class);
            get.setAccessible(true);
            Object v = get.invoke(null, PROP);
            boolean on = v instanceof String && ("1".equals(v) || "true".equals(v));
            if (!on) return false;
            Object t = get.invoke(null, TARGET);
            String want = t instanceof String ? (String) t : "";
            boolean match = !want.isEmpty() && want.equals(targetClass);
            if (match) Log.i(TAG, "TESTHOOK force_dispatch_fail=1 target=" + targetClass);
            return match;
        } catch (Throwable t) {
            return false;
        }
    }
}
