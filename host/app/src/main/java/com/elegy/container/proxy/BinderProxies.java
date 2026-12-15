package com.elegy.container.proxy;

import com.elegy.container.diag.DiagRecorder;

import android.util.Log;

import com.elegy.container.guest.GuestRuntime;

import java.lang.reflect.Method;

/**
 * 核心 Binder 代理：出站把客体包名改为宿主、Activity 换壳；
 * 回站由 ActivityHooks 还原。
 */
public final class BinderProxies {

    private static final String TAG = "Container";

    private BinderProxies() {
    }

    /**
     * @return true 表示定位/无线两套代理都已真实安装并注册监听器；false 表示至少
     * 一套未安装，调用方不得据此推进 location profile 的 applied 水位。
     */
    public static boolean install(GuestRuntime rt) {
        DiagRecorder.beginProxyInstall();
        try {
            ActivityManagerProxy.installActivityManager(rt);
            DiagRecorder.recordProxyStatus("AM", true, "");
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("AM", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_AM_FAIL", t);
        }
        OemExtProxies.install(rt);
        try {
            ActivityManagerProxy.installActivityTaskManager(rt);
            DiagRecorder.recordProxyStatus("ATMS", true, "");
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("ATMS", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_ATMS_FAIL", t);
        }
        try {
            PackageManagerProxy.installPackageManager(rt);
            DiagRecorder.recordProxyStatus("PM", true, "");
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("PM", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_PM_FAIL", t);
        }
        try {
            LegacyStoragePermissions.install(rt);
        } catch (Exception | LinkageError e) {
            Log.w(TAG, "Legacy permission proxy unavailable", e);
        }
        for (ServicePolicy policy : ServicePolicy.values()) {
            policy.install(rt);
        }
        // Phase 5：默认走原生服务；只有 :hs 显式 enabled 的客体才返回合成数据。
        boolean locationOk = false;
        try {
            com.elegy.container.location.LocationBinderProxy.install(rt);
            locationOk = true;
            DiagRecorder.recordProxyStatus("LOCATION", true, "");
        } catch (Throwable t) {
            DiagRecorder.recordProxyFailureIfAbsent("LOCATION", DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_LOCATION_FAIL", t);
        }
        boolean wirelessOk = false;
        try {
            com.elegy.container.location.WirelessBinderProxy.install(rt);
            wirelessOk = com.elegy.container.location.WirelessBinderProxy.isInstalled(rt);
            if (wirelessOk) DiagRecorder.recordProxyStatus("WIRELESS", true, "");
            else DiagRecorder.recordProxyFailureIfAbsent("WIRELESS", "无线代理未完成安装");
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WIRELESS", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_WIRELESS_FAIL", t);
        }
        return locationOk && wirelessOk;
    }

    /** 供 location/wireless 代理复用：把真实 IBinder 包成本地接口代理。 */
    public static Object wrapBinder(Object binder, Object local, String descriptor) {
        return wrapBinder(binder, local, descriptor, null);
    }

    /**
     * P5-PROXY-4：稳定包装器 + 动态委托。
     *
     * <p>{@code resolver} 在每次委托调用前解析“当前仍然存活的原生 IBinder”。
     * ServiceManager.sCache / Manager.mService 里持有的是这个稳定包装器，服务重连
     * 后无需替换包装器：transact / isBinderAlive / pingBinder / queryLocalInterface
     * 全部转发到 resolver 返回的最新真身，绝不再继续转发给已死亡的旧 Binder。</p>
     */
    public static Object wrapBinder(Object binder, Object local, String descriptor,
                                    java.util.function.Supplier<Object> resolver) {
        return ProxySupport.wrapBinder(binder, local, descriptor, resolver);
    }

    /** Translate only a known AIDL caller-package slot. Payload strings and UID stay untouched. */
    public static Object[] callerPackageArgs(GuestRuntime rt, Method method, Object[] args, int pkg) {
        return ProxySupport.callerPackageArgs(rt, method, args, pkg);
    }

    /** For AIDL methods ending in (callingPackageName, attributionTag), across SDK signatures. */
    public static Object[] callerPackageBeforeTag(GuestRuntime rt, Method method, Object[] args) {
        return ProxySupport.callerPackageBeforeTag(rt, method, args);
    }

    /**
     * P5-PROXY-4：该对象是否本进程生成的稳定包装器。任何原生委托捕获都不得把
     * 包装器自身当成原生 Binder（否则会形成包装器套包装器 / 自重入）。
     */
    public static boolean isOwnWrapper(Object o) {
        return ProxySupport.isOwnWrapper(o);
    }
}
