package com.elegy.container.proxy;

import com.elegy.container.diag.DiagRecorder;

import android.content.ComponentName;
import android.os.Bundle;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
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
        Object proxy = ProxySupport.newProxy("android.app.job.IJobScheduler", new GuestJobScheduler(rt, base));
        boolean cached = ProxySupport.replaceCachedService("jobscheduler", binder, proxy, "android.app.job.IJobScheduler");
        DiagRecorder.recordProxyStatus("JOB", cached, "ServiceManager.sCache unavailable");
        GuestRuntime.log("PROXY_JOB installed base=" + base.getClass().getName());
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

    /** 代理 IStorageManager（mount）：本地处理客体外置目录 mkdirs，避免 Scoped Storage 包名校验失败。 */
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
        final String extRoot = new java.io.File(rt.ai.dataDir, "ext").getAbsolutePath();
        final String p1 = "/storage/emulated/0/Android/data/" + rt.pkg;
        final String p2 = "/sdcard/Android/data/" + rt.pkg;
        Object proxy = ProxySupport.newProxy("android.os.storage.IStorageManager",
                (p, method, args) -> {
                    String mName = method.getName();
                    if ("mkdirs".equals(mName) && args != null && args.length >= 2
                            && args[0] instanceof String && args[1] instanceof String) {
                        String callPkg = (String) args[0];
                        String appPath = (String) args[1];
                        if (rt.pkg.equals(callPkg)) {
                            String suffix = null;
                            if (appPath.equals(p1) || appPath.startsWith(p1 + "/")) {
                                suffix = appPath.substring(p1.length());
                            } else if (appPath.equals(p2) || appPath.startsWith(p2 + "/")) {
                                suffix = appPath.substring(p2.length());
                            }
                            if (suffix != null) {
                                java.io.File target = new java.io.File(extRoot + suffix);
                                //noinspection ResultOfMethodCallIgnored
                                target.mkdirs();
                                if (target.isDirectory()) {
                                    return null;
                                }
                            }
                        }
                    }
                    try {
                        return method.invoke(base, CallerArguments.rewrite(rt, method, args));
                    } catch (InvocationTargetException ite) {
                        throw ite.getTargetException();
                    }
                });
        boolean cached = ProxySupport.replaceCachedService("mount", binder, proxy, "android.os.storage.IStorageManager");
        DiagRecorder.recordProxyStatus("STORAGE", cached, "ServiceManager.sCache unavailable");
        GuestRuntime.log("PROXY_STORAGE installed base=" + base.getClass().getName());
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
            // AppOps' existing delegated attribution contract also translates matching
            // nodes in the chain. Other services only translate the caller at its head.
            boolean appOps = method.getDeclaringClass().getName().equals("com.android.internal.app.IAppOpsService");
            if (appOps && args != null) {
                for (int i = 0; i < args.length; i++) {
                    if (args[i] instanceof android.content.AttributionSource
                            || (args[i] != null && args[i].getClass().getName().equals("android.content.AttributionSourceState"))) {
                        ProxySupport.rewriteCaller(mRt, args, i);
                    }
                }
            }
            Object[] translated = CallerArguments.rewrite(mRt, method, args);
            boolean rewritten = translated != args;
            args = translated;
            if (rewritten) ProxySupport.logRewrite(mRt, name, args);
            Object result;
            try {
                result = method.invoke(mBase, args);
            } catch (InvocationTargetException e) {
                Throwable cause = e.getCause();
                // API 31+/34+：精确闹钟无 SCHEDULE_EXACT_ALARM 权限时，安全降级为非精确窗口重试一次。
                if ("set".equals(name) && cause instanceof SecurityException
                        && cause.getMessage() != null
                        && cause.getMessage().contains("SCHEDULE_EXACT_ALARM")
                        && args != null && args.length >= 5 && args[3] instanceof Long
                        && ((Long) args[3]) == 0L) {
                    args[3] = -1L; // AlarmManager.WINDOW_HEURISTIC
                    try {
                        result = method.invoke(mBase, args);
                        Log.i(TAG, "PROXY_ALARM exact downgraded to inexact");
                    } catch (InvocationTargetException retryEx) {
                        Throwable rc = retryEx.getCause();
                        throw rc != null ? rc : retryEx;
                    }
                } else {
                    throw cause != null ? cause : e;
                }
            }
            return result;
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
