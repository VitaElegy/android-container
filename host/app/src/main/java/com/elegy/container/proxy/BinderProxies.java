package com.elegy.container.proxy;

import com.elegy.container.diag.DiagRecorder;

import android.content.Context;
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
            SystemServiceProxies.installAppOps(rt);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("APPOPS", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_APPOPS_FAIL", t);
        }
        SystemServiceProxies.installContextService(rt, "CONNECTIVITY", Context.CONNECTIVITY_SERVICE, "android.net.IConnectivityManager");
        SystemServiceProxies.installContextService(rt, "NETSTATS", Context.NETWORK_STATS_SERVICE, "android.net.INetworkStatsService");
        SystemServiceProxies.installContextService(rt, "POWER", Context.POWER_SERVICE, "android.os.IPowerManager");
        SystemServiceProxies.installContextService(rt, "VIBRATOR", Context.VIBRATOR_MANAGER_SERVICE,
                "android.os.IVibratorManagerService");
        SystemServiceProxies.installContextService(rt, "SHORTCUT", Context.SHORTCUT_SERVICE,
                "android.content.pm.IShortcutService");
        SystemServiceProxies.installContextService(rt, "APPWIDGET", Context.APPWIDGET_SERVICE,
                "com.android.internal.appwidget.IAppWidgetService");
        SystemServiceProxies.installContextService(rt, "DEVICE_POLICY", Context.DEVICE_POLICY_SERVICE,
                "android.app.admin.IDevicePolicyManager");
        SystemServiceProxies.installContextService(rt, "LOCALE", "locale",
                "android.app.ILocaleManager");
        SystemServiceProxies.installContextService(rt, "UIMODE", Context.UI_MODE_SERVICE,
                "android.app.IUiModeManager");
        SystemServiceProxies.installContextService(rt, "STORAGESTATS", Context.STORAGE_STATS_SERVICE,
                "android.app.usage.IStorageStatsManager");
        SystemServiceProxies.installContextService(rt, "MEDIA_ROUTER", Context.MEDIA_ROUTER_SERVICE,
                "android.media.IMediaRouterService");
        SystemServiceProxies.installContextService(rt, "LAUNCHERAPPS", Context.LAUNCHER_APPS_SERVICE,
                "android.content.pm.ILauncherApps");
        SystemServiceProxies.installContextService(rt, "WALLPAPER", Context.WALLPAPER_SERVICE,
                "android.app.IWallpaperManager");
        SystemServiceProxies.installContextService(rt, "BIOMETRIC", "biometric",
                "android.hardware.biometrics.IBiometricService");
        SystemServiceProxies.installContextService(rt, "AUTH", "auth",
                "android.hardware.biometrics.IAuthService");
        SystemServiceProxies.installContextService(rt, "CREDENTIAL", "credential",
                "android.credentials.ICredentialManager");
        SystemServiceProxies.installContextService(rt, "CROSSPROFILEAPPS", "crossprofileapps",
                "android.content.pm.ICrossProfileApps");
        SystemServiceProxies.installContextService(rt, "RESTRICTIONS", Context.RESTRICTIONS_SERVICE,
                "android.content.IRestrictionsManager");
        SystemServiceProxies.installContextService(rt, "GAME", "game",
                "android.app.IGameManagerService");
        SystemServiceProxies.installContextService(rt, "NSD", Context.NSD_SERVICE,
                "android.net.nsd.INsdManager");
        SystemServiceProxies.installContextService(rt, "NFC", Context.NFC_SERVICE,
                "android.nfc.INfcAdapter");
        SystemServiceProxies.installContextService(rt, "AUTOFILL", "autofill",
                "android.view.autofill.IAutoFillManager");
        SystemServiceProxies.installContextService(rt, "MEDIA_SESSION", Context.MEDIA_SESSION_SERVICE,
                "android.media.session.ISessionManager");
        SystemServiceProxies.installContextService(rt, "AUDIO", "audio",
                "android.media.IAudioService");
        SystemServiceProxies.installContextService(rt, "ACCOUNT", "account",
                "android.accounts.IAccountManager");
        SystemServiceProxies.installContextService(rt, "DISPLAY", "display",
                "android.hardware.display.IDisplayManager");
        SystemServiceProxies.installContextService(rt, "USER", "user",
                "android.os.IUserManager");
        SystemServiceProxies.installContextService(rt, "TELECOM", "telecom",
                "com.android.internal.telecom.ITelecomService");
        SystemServiceProxies.installContextService(rt, "DROPBOX", "dropbox",
                "com.android.internal.os.IDropBoxManagerService");
        SystemServiceProxies.installContextService(rt, "SENSOR_PRIVACY", "sensor_privacy",
                "android.hardware.ISensorPrivacyManager");
        SystemServiceProxies.installContextService(rt, "BLUETOOTH_MANAGER", "bluetooth_manager",
                "android.bluetooth.IBluetoothManager");
        SystemServiceProxies.installContextService(rt, "USAGESTATS", "usagestats",
                "android.app.usage.IUsageStatsManager");
        try {
            SystemServiceProxies.installAlarm(rt);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("ALARM", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_ALARM_FAIL", t);
        }
        try {
            NotificationProxy.installNotification(rt);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("NOTIFY", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_NOTIFY_FAIL", t);
        }
        try {
            SystemServiceProxies.installJobScheduler(rt);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("JOB", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_JOB_FAIL", t);
        }
        try {
            if (!com.elegy.container.core.DebugFlags.on("debug.container.nowin")) {
                SystemServiceProxies.installWindowSession(rt);
                DiagRecorder.recordProxyStatus("WINDOW", true, "");
            } else {
                DiagRecorder.recordProxyStatus("WINDOW", false, "debug.container.nowin");
                GuestRuntime.log("PROXY_WINDOW skipped by debug.container.nowin");
            }
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("WINDOW", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_WINDOW_FAIL", t);
        }
        try {
            SystemServiceProxies.installInputMethodManager(rt);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("IMM", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_IMM_FAIL", t);
        }
        try {
            SystemServiceProxies.installStorageManager(rt);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("STORAGE", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_STORAGE_FAIL", t);
        }
        try {
            SystemServiceProxies.installClipboard(rt);
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("CLIPBOARD", false, DiagRecorder.describe(t));
            Log.e(TAG, "PROXY_CLIPBOARD_FAIL", t);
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
