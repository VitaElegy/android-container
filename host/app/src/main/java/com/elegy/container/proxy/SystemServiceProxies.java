package com.elegy.container.proxy;

import com.elegy.container.diag.DiagRecorder;

import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.AttributionSource;
import android.content.ComponentName;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestExternalStorage;
import com.elegy.container.guest.GuestRuntime;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

final class SystemServiceProxies {

    private static final String TAG = "Container";
    private SystemServiceProxies() {}

    static void installAppOps(GuestRuntime rt) throws Exception {
        if (com.elegy.container.core.DebugFlags.on("debug.container.noappops")) {
            DiagRecorder.recordProxyStatus("APPOPS", false, "by debug.container.noappops");
            GuestRuntime.log("PROXY_APPOPS skipped by debug.container.noappops");
            return;
        }
        Object base = HiddenApi.callStatic("android.app.AppOpsManager",
                "getService", new Class<?>[0]);
        Object proxy = ProxySupport.newProxy("com.android.internal.app.IAppOpsService",
                new ServiceHandler(rt, base));
        HiddenApi.setStaticField("android.app.AppOpsManager", "sService", proxy);
        DiagRecorder.recordProxyStatus("APPOPS", true, "");
        // API 33/34 的 SystemServiceRegistry 从 ServiceManager 直接取 binder 构造 AppOpsManager，
        // 不经过 sService；这里替换缓存 binder，让 queryLocalInterface 返回我们的代理。
        try {
            Object binder = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                    new Class<?>[]{String.class}, "appops");
            if (binder != null) {
                if (ProxySupport.replaceCachedService("appops", binder, proxy,
                        "com.android.internal.app.IAppOpsService")) {
                    GuestRuntime.log("PROXY_APPOPS binder cache replaced");
                    Object b2 = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                            new Class<?>[]{String.class}, "appops");
                    Class<?> stub = Class.forName("com.android.internal.app.IAppOpsService$Stub");
                    Object iface = stub.getMethod("asInterface",
                            Class.forName("android.os.IBinder")).invoke(null, b2);
                    GuestRuntime.log("PROXY_APPOPS asInterface -> "
                            + (iface == null ? "null" : iface.getClass().getName()));
                }
            }
        } catch (Throwable t) {
            DiagRecorder.recordProxyStatus("APPOPS", false, DiagRecorder.describe(t));
            Log.w(TAG, "PROXY_APPOPS binder wrap failed", t);
        }
        GuestRuntime.log("PROXY_APPOPS installed base=" + base.getClass().getName());
    }

    /** The framework creates per-context managers from this cache, including Activity contexts. */
    static void installContextService(GuestRuntime rt, ServicePolicy policy) {
        String name = policy.service;
        String descriptor = policy.descriptor;
        try {
            Object binder = HiddenApi.callStatic("android.os.ServiceManager", "checkService",
                    new Class<?>[]{String.class}, name);
            if (binder == null) {
                if (policy == ServicePolicy.FINGERPRINT) return;
                if (policy == ServicePolicy.NFC || policy == ServicePolicy.USB
                        || policy == ServicePolicy.WIFI_AWARE || policy == ServicePolicy.WIFI_RTT) {
                    DiagRecorder.recordProxyStatus(policy.name(), false, "optional service absent");
                    Log.i(TAG, "PROXY_SERVICE skipped service=" + name + " reason=absent");
                    return;
                }
                throw new IllegalStateException("missing service " + name);
            }
            Class<?> api = Class.forName(descriptor);
            if (!descriptor.equals(((android.os.IBinder) binder).getInterfaceDescriptor())) {
                throw new IllegalStateException("unexpected service descriptor " + name);
            }
            Object base = Class.forName(descriptor + "$Stub", true, api.getClassLoader())
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, binder);
            Object local = Proxy.newProxyInstance(api.getClassLoader(), new Class<?>[]{api},
                    (proxy, method, args) -> invokeContextService(rt, policy, base, method, args));
            ProxySupport.replaceRequiredCachedService(name, binder, local, descriptor);
            reconnectCachedManager(name, local);
            DiagRecorder.recordProxyStatus(policy.name(), true, "");
            GuestRuntime.log("PROXY_SERVICE installed service=" + name);
        } catch (Exception | LinkageError e) {
            DiagRecorder.recordProxyStatus(policy.name(), false, DiagRecorder.describe(e));
            Log.w(TAG, "PROXY_SERVICE install failed service=" + name, e);
        }
    }

    private static void reconnectCachedManager(String service, Object proxy) throws Exception {
        // These framework singletons can outlive their original ServiceManager lookup.
        // Per-context managers created after this point resolve the wrapped binder.
        try {
            switch (service) {
                case "appwidget":
                    String host = "android.appwidget.AppWidgetHost";
                    synchronized (HiddenApi.getStaticField(host, "sServiceLock")) {
                        if (HiddenApi.getStaticField(host, "sService") != null) {
                            HiddenApi.setStaticField(host, "sService", proxy);
                        }
                    }
                    break;
                case "uri_grants":
                    Object singleton = HiddenApi.getStaticField("android.app.UriGrantsManager",
                            "IUriGrantsManagerSingleton");
                    HiddenApi.setField(singleton, "mInstance", proxy);
                    break;
                case "audio":
                    HiddenApi.setStaticField("android.media.AudioManager", "sService", proxy);
                    break;
                case "content":
                    HiddenApi.setStaticField("android.content.ContentResolver", "sContentService", proxy);
                    break;
                case "telecom":
                    HiddenApi.setStaticField("android.telecom.TelecomManager", "sTelecomService", proxy);
                    break;
                case "display":
                    replaceSingletonService("android.hardware.display.DisplayManagerGlobal", "sInstance", "mDm", proxy);
                    break;
                case "sensor_privacy":
                    replaceSingletonService("android.hardware.SensorPrivacyManager", "sInstance", "mService", proxy);
                    break;
                case "nfc":
                    if (HiddenApi.getStaticField("android.nfc.NfcAdapter", "sService") != null) {
                        HiddenApi.setStaticField("android.nfc.NfcAdapter", "sService", proxy);
                    }
                    break;
                case "bluetooth_manager":
                    replaceSingletonService("android.bluetooth.BluetoothAdapter", "sAdapter", "mManagerService", proxy);
                    break;
            }
        } catch (NoSuchFieldException ignored) {
            // Some platform versions have no singleton at this location.
        }
    }

    private static void replaceSingletonService(String type, String singleton, String field, Object proxy)
            throws Exception {
        Object manager = HiddenApi.getStaticField(type, singleton);
        if (manager != null) HiddenApi.setField(manager, field, proxy);
    }

    private static final Object PASSTHROUGH = new Object();

    static Object invokeContextService(GuestRuntime rt, ServicePolicy policy, Object base,
                                       Method method, Object[] args) throws Throwable {
        if (policy.isolation != null && method.getDeclaringClass() != Object.class
                && !"asBinder".equals(method.getName())) {
            Object result = policy.isolation.handle(rt, method, args);
            if (result != PASSTHROUGH) return result;
        }
        return ProxySupport.invoke(base, method, policy.callerArgs(rt, method, args));
    }

    // Locale state belongs to the guest package. The framework owns the system locale list.
    private static final java.util.concurrent.ConcurrentHashMap<String, android.os.LocaleList> sGuestLocales =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Object> sGuestLocaleConfigs =
            new java.util.concurrent.ConcurrentHashMap<>();

    static Object handleGuestLocale(GuestRuntime rt, Method method, Object[] args) {
        if (args == null || args.length < 2 || !rt.pkg.equals(args[0])
                || !(args[1] instanceof Integer userId) || !rt.isCurrentUser(userId)) {
            return PASSTHROUGH;
        }
        return switch (method.getName()) {
            case "getApplicationLocales" -> sGuestLocales.getOrDefault(
                    rt.pkg, android.os.LocaleList.getEmptyLocaleList());
            case "setApplicationLocales" -> {
                if (args.length >= 3 && args[2] instanceof android.os.LocaleList locales) {
                    if (locales.isEmpty()) sGuestLocales.remove(rt.pkg);
                    else sGuestLocales.put(rt.pkg, locales);
                }
                yield null;
            }
            case "getOverrideLocaleConfig" -> sGuestLocaleConfigs.get(rt.pkg);
            case "setOverrideLocaleConfig" -> {
                if (args.length == 3) {
                    if (args[2] == null) sGuestLocaleConfigs.remove(rt.pkg);
                    else sGuestLocaleConfigs.put(rt.pkg, args[2]);
                }
                yield null;
            }
            default -> PASSTHROUGH;
        };
    }

    /** Managed restrictions belong to the installed package; guests have no managed policy store. */
    static Object handleGuestRestrictions(GuestRuntime rt, Method method, Object[] args) {
        if (args == null) return PASSTHROUGH;
        return switch (method.getName()) {
            case "getApplicationRestrictions" -> args.length == 1 && rt.pkg.equals(args[0])
                    ? new Bundle() : PASSTHROUGH;
            case "getApplicationRestrictionsForUser" -> args.length == 2 && rt.pkg.equals(args[0])
                    && args[1] instanceof Integer userId && rt.isCurrentUser(userId)
                    ? new Bundle() : PASSTHROUGH;
            case "getApplicationRestrictionsPerAdminForUser" -> args.length == 2 && rt.pkg.equals(args[1])
                    && args[0] instanceof Integer userId && rt.isCurrentUser(userId)
                    ? java.util.Collections.emptyList() : PASSTHROUGH;
            default -> PASSTHROUGH;
        };
    }

    static Object handleGuestUiMode(GuestRuntime rt, Method method, Object[] args) {
        if ("getForceInvertOverrideState".equals(method.getName()) && method.getReturnType() == int.class
                && args != null && args.length == 2 && args[0] instanceof Integer userId
                && rt.isCurrentUser(userId) && rt.pkg.equals(args[1])) {
            return 0; // API 37 UiModeManager.FORCE_INVERT_PACKAGE_ALLOWED (no package override).
        }
        return PASSTHROUGH;
    }

    /** Widget IDs and callbacks are owned by the host UID, even on calls without a package. */
    static Object handleGuestAppWidget(GuestRuntime rt, Method method, Object[] args) {
        if ("getMaxBitmapMemory".equals(method.getName())) return PASSTHROUGH;
        Class<?> ret = method.getReturnType();
        if (ret == int[].class) return new int[0];
        if (ret == int.class) return android.appwidget.AppWidgetManager.INVALID_APPWIDGET_ID;
        if (ret == boolean.class) return false;
        if (ret == Bundle.class) return new Bundle();
        if (ret.getName().equals("android.content.pm.ParceledListSlice")) {
            return ProxySupport.parceledSlice(java.util.Collections.emptyList(), ret);
        }
        return null;
    }

    static Object handleGuestShortcut(GuestRuntime rt, Method method, Object[] args) throws Exception {
        String name = method.getName();
        Class<?> ret = method.getReturnType();
        Object value = switch (name) {
            case "setDynamicShortcuts", "addDynamicShortcuts", "updateShortcuts" -> true;
            case "getShortcuts", "getShareTargets" -> ProxySupport.parceledSlice(
                    java.util.Collections.emptyList(), Class.forName("android.content.pm.ParceledListSlice"));
            case "getRemainingCallCount" -> 0;
            case "getRateLimitResetTime" -> 0L;
            case "getIconMaxDimensions", "getMaxShortcutCountPerActivity" -> PASSTHROUGH;
            case "requestPinShortcut", "isRequestPinItemSupported", "hasShareTargets" -> false;
            default -> null;
        };
        if ("com.android.internal.infra.AndroidFuture".equals(ret.getName())) {
            return ret.getMethod("completedFuture", Object.class).invoke(null, value);
        }
        // Android 13/14 pass the pin/result future as an out parameter.
        if (ret == void.class && args != null && args.length > 0
                && args[args.length - 1] instanceof java.util.concurrent.CompletableFuture<?> future) {
            HiddenApi.call(future, null, "complete", new Class<?>[]{Object.class},
                    "requestPinShortcut".equals(name) ? "false" : value);
            return null;
        }
        return value;
    }

    static Object handleGuestAutofill(GuestRuntime rt, Method method, Object[] args) throws Exception {
        if (completeGuestAutofill(rt, method, args)) return null;
        // No guest session or client is registered. Preserve lifecycle calls for real
        // framework clients, but never expose the host UID's service data to the slot.
        switch (method.getName()) {
            case "disableOwnedAutofillServices", "setUserData" -> { return null; }
            case "isServiceEnabled", "getFillEventHistory", "getUserData", "getUserDataId",
                 "isFieldClassificationEnabled", "getAutofillServiceComponentName",
                 "getAvailableFieldClassificationAlgorithms", "getDefaultFieldClassificationAlgorithm",
                 "setAugmentedAutofillWhitelist" -> { /* complete the one-way query below */ }
            default -> { return PASSTHROUGH; }
        }
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if (types[i].getName().equals("com.android.internal.os.IResultReceiver") && args[i] != null) {
                int result = "setAugmentedAutofillWhitelist".equals(method.getName()) ? -1 : 0;
                HiddenApi.call(args[i], null, "send", new Class<?>[]{int.class, Bundle.class}, result, null);
            }
        }
        return null;
    }

    /** Autofill credentials are scoped to an installed Activity. Complete the framework's
     * one-way request locally so the UI thread does not wait for a rejected session. */
    static boolean completeGuestAutofill(GuestRuntime rt, Method method, Object[] args) throws Exception {
        int component;
        int reply;
        int result;
        switch (method.getName()) {
            case "addClient":
                component = 1;
                reply = 3; // API 36 appends credmanRequested after the receiver.
                result = 0; // No enabled or augmented-autofill flags.
                break;
            case "startSession":
                component = 8;
                reply = 10;
                result = Integer.MAX_VALUE; // AutofillManager.NO_SESSION
                break;
            default:
                return false;
        }
        if (args == null || args.length <= reply || !(args[component] instanceof ComponentName)
                || !rt.pkg.equals(((ComponentName) args[component]).getPackageName())
                || args[reply] == null || !method.getParameterTypes()[reply].getName()
                        .equals("com.android.internal.os.IResultReceiver")) return false;
        HiddenApi.call(args[reply], null, "send", new Class<?>[]{int.class, Bundle.class}, result, null);
        return true;
    }

    static Object[] powerArgs(GuestRuntime rt, Method method, Object[] args) {
        switch (method.getName()) {
            case "acquireWakeLock":
            case "acquireWakeLockAsync":
            case "acquireWakeLockWithUid":
                // token, flags, tag, caller package, then version-specific blame/callback data.
                return ProxySupport.callerPackageArgs(rt, method, args, 3);
            default:
                return args;
        }
    }

    static Object[] vibratorArgs(GuestRuntime rt, Method method, Object[] args) {
        if (!"vibrate".equals(method.getName()) || args == null || args.length < 3
                || !Integer.valueOf(android.os.Process.myUid()).equals(args[0])) return args;
        // Android 12 has (uid, opPkg, effect). Newer versions insert a display/device ID.
        int pkg = method.getParameterTypes()[1] == int.class ? 2 : 1;
        return ProxySupport.callerPackageArgs(rt, method, args, pkg);
    }

    static Object[] mediaSessionArgs(GuestRuntime rt, Method method, Object[] args) {
        switch (method.getName()) {
            case "createSession":
            case "getMediaKeyEventSession":
            case "getMediaKeyEventSessionPackageName":
                return ProxySupport.callerPackageArgs(rt, method, args, 0);
            default:
                return args;
        }
    }

    static Object[] networkArgs(GuestRuntime rt, Method method, Object[] args) {
        switch (method.getName()) {
            case "requestNetwork":
            case "listenForNetwork":
            case "pendingRequestForNetwork":
            case "pendingListenForNetwork":
            case "getNetworkCapabilities":
            case "getDefaultNetworkCapabilitiesForUser":
            case "requestRouteToHostAddress":
                return ProxySupport.callerPackageBeforeTag(rt, method, args);
            case "registerConnectivityDiagnosticsCallback":
                return ProxySupport.callerPackageArgs(rt, method, args, 2);
            case "openSessionForUsageStats":
                return ProxySupport.callerPackageArgs(rt, method, args, 1);
            case "registerUsageCallback":
                return ProxySupport.callerPackageArgs(rt, method, args, 0);
            default:
                return args;
        }
    }

    static void installAlarm(GuestRuntime rt) throws Exception {
        if (com.elegy.container.core.DebugFlags.on("debug.container.noalarm")) {
            DiagRecorder.recordProxyStatus("ALARM", false, "by debug.container.noalarm");
            GuestRuntime.log("PROXY_ALARM skipped by debug.container.noalarm");
            return;
        }
        Class<?> binderCls = Class.forName("android.os.IBinder");
        Object binder = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "alarm");
        if (binder == null) {
            throw new IllegalStateException("alarm service null");
        }
        Class<?> stub = Class.forName("android.app.IAlarmManager$Stub");
        Object base = stub.getMethod("asInterface", binderCls).invoke(null, binder);
        Object proxy = ProxySupport.newProxy("android.app.IAlarmManager", new ServiceHandler(rt, base));
        boolean cached = ProxySupport.replaceCachedService("alarm", binder, proxy, "android.app.IAlarmManager");
        DiagRecorder.recordProxyStatus("ALARM", cached, "ServiceManager.sCache unavailable");
        try {
            HiddenApi.setStaticField("android.app.AlarmManager", "sService", proxy);
        } catch (Throwable ignored) {
            // 部分版本没有该字段，ServiceManager 包装已覆盖
        }
        GuestRuntime.log("PROXY_ALARM installed base=" + base.getClass().getName());
    }

    static void installJobScheduler(GuestRuntime rt) throws Exception {
        if (com.elegy.container.core.DebugFlags.on("debug.container.nojob")) {
            DiagRecorder.recordProxyStatus("JOB", false, "by debug.container.nojob");
            GuestRuntime.log("PROXY_JOB skipped by debug.container.nojob");
            return;
        }
        Class<?> binderCls = Class.forName("android.os.IBinder");
        Object binder = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "jobscheduler");
        if (binder == null) {
            throw new IllegalStateException("jobscheduler service null");
        }
        Class<?> stub = Class.forName("android.app.job.IJobScheduler$Stub");
        Object base = stub.getMethod("asInterface", binderCls).invoke(null, binder);
        GuestJobScheduler jobs = new GuestJobScheduler(rt, base);
        Object proxy = ProxySupport.newProxy("android.app.job.IJobScheduler",
                (p, method, args) -> invokeJobScheduler(rt, jobs, p, method, args));
        boolean cached = ProxySupport.replaceCachedService("jobscheduler", binder, proxy, "android.app.job.IJobScheduler");
        DiagRecorder.recordProxyStatus("JOB", cached, "ServiceManager.sCache unavailable");
        GuestRuntime.log("PROXY_JOB installed base=" + base.getClass().getName());
    }

    private static Object invokeJobScheduler(GuestRuntime rt, GuestJobScheduler jobs, Object proxy,
                                             Method method, Object[] args) throws Throwable {
        String name = method.getName();
        Class<?>[] types = method.getParameterTypes();
        if (method.getReturnType() == int.class && (name.equals("schedule") || name.equals("enqueue"))) {
            // Before namespaces the job is first. On API 34+ the first String is a
            // namespace, not a package. Leave all ID allocation and ownership to the job proxy.
            int index = types.length > 0 && types[0] == String.class ? 1 : 0;
            if (index >= types.length || types[index] != JobInfo.class) return JobScheduler.RESULT_FAILURE;
            if (!(args[index] instanceof JobInfo job) || job.getService() == null
                    || !rt.pkg.equals(job.getService().getPackageName())) return JobScheduler.RESULT_FAILURE;
            try {
                return jobs.invoke(proxy, method, args);
            } catch (SecurityException | IllegalArgumentException denied) {
                Log.i(TAG, "PROXY_JOB rejected " + name + " " + denied.getClass().getSimpleName());
                return JobScheduler.RESULT_FAILURE;
            }
        }
        if (method.getReturnType() == boolean.class && (name.equals("canRunUserInitiatedJobs")
                || name.equals("hasRunUserInitiatedJobsPermission"))) {
            int pkg = uniqueParameter(types, String.class);
            int user = uniqueParameter(types, int.class);
            if (selfPackage(rt, args, pkg) && (name.equals("canRunUserInitiatedJobs")
                    || (user >= 0 && rt.isCurrentUser((Integer) args[user])))) {
                try {
                    return jobs.invoke(proxy, method, ProxySupport.callerPackageArgs(rt, method, args, pkg));
                } catch (SecurityException | IllegalArgumentException denied) {
                    return false;
                }
            }
        }
        // In particular, don't change the delegated source package in scheduleAsPackage.
        return jobs.invoke(proxy, method, args);
    }

    static void installWindowSession(GuestRuntime rt) throws Exception {
        if (com.elegy.container.core.DebugFlags.on("debug.container.nowin")) {
            DiagRecorder.recordProxyStatus("WINDOW", false, "debug.container.nowin");
            GuestRuntime.log("PROXY_WINDOW skipped by debug.container.nowin");
            return;
        }
        Object base = HiddenApi.callStatic("android.view.WindowManagerGlobal",
                "getWindowSession", new Class<?>[0]);
        Object proxy = ProxySupport.newProxy("android.view.IWindowSession",
                new WindowHandler(rt, base));
        HiddenApi.setStaticField("android.view.WindowManagerGlobal", "sWindowSession", proxy);
        GuestRuntime.log("PROXY_WINDOW installed base=" + base.getClass().getName());
        DiagRecorder.recordProxyStatus("WINDOW", true, "");
    }

    /** 改写 InputMethodManager 的 EditorInfo.packageName 为宿主包名，确保容器内输入框能正常唤起键盘。 */
    static void installInputMethodManager(GuestRuntime rt) throws Exception {
        Class<?> binderCls = Class.forName("android.os.IBinder");
        Object binder = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "input_method");
        if (binder == null) {
            DiagRecorder.recordProxyStatus("IMM", false, "input_method service null");
            GuestRuntime.log("PROXY_IMM skipped: input_method service null");
            return;
        }
        Class<?> stub = Class.forName("com.android.internal.view.IInputMethodManager$Stub");
        Object base = stub.getMethod("asInterface", binderCls).invoke(null, binder);
        Object proxy = ProxySupport.newProxy("com.android.internal.view.IInputMethodManager",
                (p, method, args) -> {
                    if (args != null) {
                        for (int i = 0; i < args.length; i++) {
                            if (args[i] instanceof android.view.inputmethod.EditorInfo) {
                                android.view.inputmethod.EditorInfo ei =
                                        (android.view.inputmethod.EditorInfo) args[i];
                                if (rt.pkg.equals(ei.packageName)) {
                                    ei.packageName = rt.hostPkg;
                                }
                            }
                        }
                    }
                    try {
                        return method.invoke(base, CallerArguments.rewrite(rt, method, args));
                    } catch (java.lang.reflect.InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
        boolean cached = ProxySupport.replaceCachedService("input_method", binder, proxy, "com.android.internal.view.IInputMethodManager");
        DiagRecorder.recordProxyStatus("IMM", cached, "ServiceManager.sCache unavailable");
        try {
            HiddenApi.setStaticField("android.view.inputmethod.IInputMethodManagerGlobalInvoker",
                    "sServiceCache", proxy);
        } catch (Throwable ignored) {
        }
        try {
            Object imm = rt.appContext.getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                HiddenApi.setField(imm, "mService", proxy);
            }
        } catch (Throwable ignored) {
        }
        GuestRuntime.log("PROXY_IMM installed base=" + base.getClass().getName());
    }

    /** ContextImpl must not send app-specific guest paths to vold under the host UID. */
    static void installStorageManager(GuestRuntime rt) throws Exception {
        Class<?> binderCls = Class.forName("android.os.IBinder");
        Object binder = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "mount");
        if (binder == null) {
            DiagRecorder.recordProxyStatus("STORAGE", false, "mount service null");
            return;
        }
        Class<?> stub = Class.forName("android.os.storage.IStorageManager$Stub");
        Object base = stub.getMethod("asInterface", binderCls).invoke(null, binder);
        var external = new GuestExternalStorage(
                rt.pkg, android.os.Process.myUid() / 100000, rt.ai.dataDir);
        Object proxy = ProxySupport.newProxy("android.os.storage.IStorageManager",
                (p, method, args) -> {
                    if (handleGuestStorageDirectory(external, rt.pkg, rt.hostPkg, method, args)) {
                        return null;
                    }
                    return ProxySupport.invoke(base, method, CallerArguments.rewrite(rt, method, args));
                });
        boolean cached = ProxySupport.replaceCachedService("mount", binder, proxy, "android.os.storage.IStorageManager");
        // The app Context may have acquired the manager before ServiceManager's cache was replaced.
        android.os.storage.StorageManager manager =
                rt.appContext.getSystemService(android.os.storage.StorageManager.class);
        if (manager != null) {
            HiddenApi.setField(manager, "mStorageManager", proxy);
        }
        DiagRecorder.recordProxyStatus("STORAGE", cached, "ServiceManager.sCache unavailable");
        GuestRuntime.log("PROXY_STORAGE installed base=" + base.getClass().getName());
    }

    static boolean handleGuestStorageDirectory(GuestExternalStorage external,
                                               String guest, String host, Method method,
                                               Object[] args) {
        if (args == null || method.getReturnType() != void.class) return false;
        // StorageManager uses Context.getOpPackageName(), which is normally the host package.
        // fixupAppDir has no caller slot. Match the guest's path before servicing either RPC.
        if ("mkdirs".equals(method.getName()) && args.length == 2
                && (guest.equals(args[0]) || host.equals(args[0]))
                && args[1] instanceof String path) {
            return external.ensureDirectory(path);
        }
        if ("fixupAppDir".equals(method.getName()) && args.length == 1
                && args[0] instanceof String path) {
            return external.ensureDirectory(path);
        }
        return false;
    }

    /** 代理 IClipboard（clipboard）：将调用方包名改写为宿主，保障容器内复制/粘贴可用。 */
    static void installClipboard(GuestRuntime rt) throws Exception {
        Class<?> binderCls = Class.forName("android.os.IBinder");
        Object binder = HiddenApi.callStatic("android.os.ServiceManager", "getService",
                new Class<?>[]{String.class}, "clipboard");
        if (binder == null) {
            DiagRecorder.recordProxyStatus("CLIPBOARD", false, "clipboard service null");
            return;
        }
        Class<?> stub = Class.forName("android.content.IClipboard$Stub");
        Object base = stub.getMethod("asInterface", binderCls).invoke(null, binder);
        Object proxy = ProxySupport.newProxy("android.content.IClipboard",
                (p, method, args) -> {
                    try {
                        return method.invoke(base, CallerArguments.rewrite(rt, method, args));
                    } catch (InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
        boolean cached = ProxySupport.replaceCachedService("clipboard", binder, proxy, "android.content.IClipboard");
        DiagRecorder.recordProxyStatus("CLIPBOARD", cached, "ServiceManager.sCache unavailable");
        GuestRuntime.log("PROXY_CLIPBOARD installed base=" + base.getClass().getName());
    }

    static int uniqueParameter(Class<?>[] types, Class<?> type) {
        int found = -1;
        for (int i = 0; i < types.length; i++) {
            if (types[i] != type) continue;
            if (found >= 0) return -1;
            found = i;
        }
        return found;
    }

    static boolean selfPackage(GuestRuntime rt, Object[] args, int index) {
        return args != null && index >= 0 && index < args.length
                && (rt.pkg.equals(args[index]) || rt.hostPkg.equals(args[index]));
    }

    private static int appOpsPackage(Method method, Class<?>[] types, Object[] args) {
        int pkg = switch (method.getName()) {
            case "checkPackage", "getOpsForPackage" -> 1;
            case "checkOperation", "checkOperationRaw", "checkOperationForDevice", "checkOperationRawForDevice",
                 "noteOperation", "noteOperationForDevice", "isOperationActive" -> 2;
            case "startOperation", "startOperationForDevice", "finishOperation", "finishOperationForDevice" ->
                    types.length > 0 && types[0] == IBinder.class ? 3 : -1;
            case "checkAudioOperation" -> 3;
            // These calls have no UID argument. Their payload strings are not package names.
            case "reportRuntimeAppOpAccessMessageAndGetConfig" ->
                    types.length >= 2 && types[1].getName().equals("android.app.SyncNotedAppOp") ? 0 : -1;
            case "collectNoteOpCallsForValidation" ->
                    types.length >= 4 && types[0] == String.class && types[1] == int.class
                            && types[3] == long.class ? 2 : -1;
            case "startWatchingAsyncNoted", "stopWatchingAsyncNoted", "extractAsyncOps" ->
                    uniqueParameter(types, String.class);
            default -> -1;
        };
        if (pkg < 0 || pkg >= types.length || types[pkg] != String.class) return -1;
        switch (method.getName()) {
            case "reportRuntimeAppOpAccessMessageAndGetConfig", "collectNoteOpCallsForValidation",
                 "startWatchingAsyncNoted", "stopWatchingAsyncNoted", "extractAsyncOps" -> { return pkg; }
            default -> {
                // For these methods the UID immediately precedes the package. Verify the
                // complete prefix before relying on it for an unlisted overload.
                for (int i = types[0] == IBinder.class ? 1 : 0; i < pkg; i++) {
                    if (types[i] != int.class) return -1;
                }
                return Integer.valueOf(Process.myUid()).equals(args[pkg - 1]) ? pkg : -1;
            }
        }
    }

    private static int alarmWindow(Class<?>[] types) {
        // The window is the middle of (type, trigger, window, interval, flags).
        // Don't change a random long if a new overload inserts leading arguments.
        for (int i = 1; i + 4 < types.length; i++) {
            if (types[i] == int.class && types[i + 1] == long.class && types[i + 2] == long.class
                    && types[i + 3] == long.class && types[i + 4] == int.class) return i + 2;
        }
        return -1;
    }

    private static int alarmPackage(Method method, Class<?>[] types, int window) {
        return switch (method.getName()) {
            case "set" -> window < 0 ? -1 : uniqueParameter(
                    java.util.Arrays.copyOf(types, window - 2), String.class);
            case "canScheduleExactAlarms", "hasScheduleExactAlarm" -> uniqueParameter(types, String.class);
            default -> -1;
        };
    }

    private static final class ServiceHandler implements InvocationHandler {
        private final GuestRuntime mRt;
        private final Object mBase;

        ServiceHandler(GuestRuntime rt, Object base) {
            mRt = rt;
            mBase = base;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            if (args == null || args.length == 0) return ProxySupport.invoke(mBase, method, args);
            // AppOps' existing delegated attribution contract also translates matching
            // nodes in the chain. Other services only translate the caller at its head.
            String descriptor = method.getDeclaringClass().getName();
            boolean appOps = descriptor.equals("com.android.internal.app.IAppOpsService");
            boolean alarm = descriptor.equals("android.app.IAlarmManager");
            if (appOps) {
                Object legacyOp = LegacyStoragePermissions.appOpResult(mRt, method, args);
                if (legacyOp != LegacyStoragePermissions.UNHANDLED) return legacyOp;
            }
            Object[] translated = args;
            if (appOps) {
                for (int i = 0; i < args.length; i++) {
                    if (args[i] instanceof AttributionSource
                            || (args[i] != null && args[i].getClass().getName().equals("android.content.AttributionSourceState"))) {
                        if (translated == args) translated = args.clone();
                        ProxySupport.rewriteCaller(mRt, translated, i);
                    }
                }
            }
            Class<?>[] types = method.getParameterTypes();
            int window = alarm && name.equals("set") ? alarmWindow(types) : -1;
            int pkg = appOps ? appOpsPackage(method, types, args) : alarmPackage(method, types, window);
            translated = ProxySupport.callerPackageArgs(mRt, method, translated, pkg);
            translated = CallerArguments.rewrite(mRt, method, translated);
            if (translated != args) ProxySupport.logRewrite(mRt, name, translated);
            try {
                return ProxySupport.invoke(mBase, method, translated);
            } catch (SecurityException | IllegalArgumentException denied) {
                if (appOps && selfPackage(mRt, args, pkg)) {
                    switch (name) {
                        case "collectNoteOpCallsForValidation", "startWatchingAsyncNoted", "stopWatchingAsyncNoted" -> {
                            if (method.getReturnType() == void.class) return null;
                        }
                        case "extractAsyncOps" -> {
                            if (method.getReturnType() == java.util.List.class) return java.util.Collections.emptyList();
                        }
                        case "reportRuntimeAppOpAccessMessageAndGetConfig" -> {
                            if (method.getReturnType().getName().equals("com.android.internal.app.MessageSamplingConfig")) {
                                // AppOpsManager immediately dereferences this config. Disable optional
                                // sampling without changing the result of any permission check or op.
                                return method.getReturnType().getConstructor(int.class, int.class, long.class)
                                        .newInstance(-1, 0, Long.MAX_VALUE);
                            }
                        }
                    }
                }
                if (alarm && selfPackage(mRt, args, pkg)) {
                    if (name.equals("canScheduleExactAlarms") && method.getReturnType() == boolean.class) return false;
                    String message = denied.getMessage();
                    if (window >= 0 && Long.valueOf(0L).equals(translated[window])
                            && denied instanceof SecurityException && message != null
                            && (message.contains("SCHEDULE_EXACT_ALARM") || message.contains("USE_EXACT_ALARM"))) {
                        Object[] retry = translated.clone();
                        retry[window] = -1L; // AlarmManager.WINDOW_HEURISTIC
                        Object result = ProxySupport.invoke(mBase, method, retry);
                        Log.i(TAG, "PROXY_ALARM exact downgraded to inexact");
                        return result;
                    }
                }
                throw denied;
            }
        }

    }

    /** 窗口身份：LayoutParams.packageName 一律改成宿主，避免 WMS 按 uid 校验包名。 */
    private static final class WindowHandler implements InvocationHandler {

        private final GuestRuntime mRt;
        private final Object mBase;
        private int mRewrites = 0;

        WindowHandler(GuestRuntime rt, Object base) {
            mRt = rt;
            mBase = base;
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            if (args != null) {
                for (Object a : args) {
                    if (a instanceof android.view.WindowManager.LayoutParams) {
                        android.view.WindowManager.LayoutParams lp =
                                (android.view.WindowManager.LayoutParams) a;
                        if (mRt.pkg.equals(lp.packageName)) {
                            lp.packageName = mRt.hostPkg;
                            if (mRewrites++ < 8) {
                                Log.i(TAG, "PROXY_WINDOW " + method.getName()
                                        + " packageName " + mRt.pkg + " -> " + mRt.hostPkg);
                            }
                        }
                    }
                }
            }
            try {
                return method.invoke(mBase, CallerArguments.rewrite(mRt, method, args));
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }
}
