package com.elegy.container.proxy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import android.os.Looper;

import android.app.Notification;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import com.elegy.container.core.ActivityStubPool;
import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.DocumentLaunchRoute;
import com.elegy.container.core.GuestRestart;
import com.elegy.container.core.SystemRecordLock;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.guest.GuestBroadcast;
import com.elegy.container.guest.GuestRuntime;
import com.elegy.container.manifest.BinaryManifest;
import com.elegy.container.stub.BaseStubService;
import com.elegy.container.provider.GuestFileGrants;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

final class ActivityManagerProxy implements InvocationHandler {

    private static final String TAG = "Container";
    // Hidden ActivityManager.INTENT_SENDER_* constants, stable across API 31–36.
    private static final int PI_BROADCAST = 1;
    private static final int PI_ACTIVITY = 2;
    private static final int PI_SERVICE = 4;
    private static final int PI_FOREGROUND_SERVICE = 5;

    private final GuestRuntime mRt;
    private final Object mBase;

    private final java.util.WeakHashMap<IBinder, java.lang.ref.WeakReference<Object>> mWrapped =
            new java.util.WeakHashMap<>();

    // OEM acquisitions can report death through the regular AMS proxy. Keep tokens
    // recognizable for late callbacks, without retaining discarded framework holders.
    private static final java.util.Map<IBinder, Runnable> syntheticConnections =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    // AMS orders a bind before its unbind. Preserve that order across deferred calls,
    // including callers unbinding from another thread before the cold slot is ready.
    private static volatile Thread serviceThread;
    private static final Executor SERVICE_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                serviceThread = new Thread(r, "guest-service-dispatch");
                return serviceThread;
            });
    private final java.util.Map<Object, Integer> pendingServices = new java.util.HashMap<>();

    ActivityManagerProxy(GuestRuntime rt, Object base) {
        mRt = rt;
        mBase = base;
    }

    static void installActivityManager(GuestRuntime rt) throws Exception {
        Object singleton = HiddenApi.getStaticField(
                "android.app.ActivityManager", "IActivityManagerSingleton");
        Object base = HiddenApi.call(singleton, null, "get", new Class<?>[0]);
        Object proxy = ProxySupport.newProxy("android.app.IActivityManager",
                new ActivityManagerProxy(rt, base));
        HiddenApi.setField(singleton, "mInstance", proxy);
        GuestRuntime.log("PROXY_AM installed base=" + base.getClass().getName());
    }

    static void installActivityTaskManager(GuestRuntime rt) throws Exception {
        Object singleton = HiddenApi.getStaticField(
                "android.app.ActivityTaskManager", "IActivityTaskManagerSingleton");
        Object base = HiddenApi.call(singleton, null, "get", new Class<?>[0]);
        Object proxy = ProxySupport.newProxy("android.app.IActivityTaskManager",
                new ActivityManagerProxy(rt, base));
        HiddenApi.setField(singleton, "mInstance", proxy);
        GuestRuntime.log("PROXY_ATMS installed base=" + base.getClass().getName());
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        String name = method.getName();
        if (("checkPermission".equals(name) || "checkPermissionForDevice".equals(name))
                && args != null && args.length >= 3 && args[0] instanceof String permission
                && args[2] instanceof Integer uid && LegacyStoragePermissions.mapUidCheck(mRt, permission, uid)) {
            return LegacyStoragePermissions.check(mRt, permission);
        }
        if ("unbindService".equals(name) && args != null && args.length == 1) {
            synchronized (pendingServices) {
                if (pendingServices.containsKey(args[0])) {
                    enqueueService(null, args[0], method, args.clone(), -1, null, true);
                    return true;
                }
            }
        }
        if (("unstableProviderDied".equals(name) || "removeContentProvider".equals(name)
                || "refContentProvider".equals(name)) && args != null && args.length > 0) {
            Runnable invalidate = syntheticConnections.get(args[0]);
            if (invalidate != null) {
                if ("unstableProviderDied".equals(name)) invalidate.run();
                return method.getReturnType() == boolean.class ? Boolean.TRUE : null;
            }
        }
        boolean regularProvider = "getContentProvider".equals(name) && args != null && args.length == 5;
        boolean externalProvider = "getContentProviderExternal".equals(name) && args != null && args.length == 4;
        if (regularProvider || externalProvider) {
            return acquireProvider(method, args, regularProvider ? 2 : 0, regularProvider ? 1 : -1);
        }
        if (name.startsWith("getContentProvider")) return ProxySupport.invoke(mBase, method, args);
        if ("getHistoricalProcessExitReasons".equals(name) && args != null && args.length == 4
                && (args[0] == null || mRt.pkg.equals(args[0])) && args[3] instanceof Integer && mRt.isCurrentUser((int) args[3])) {
            // System history belongs to the host UID and includes other guests. There is
            // no persistent guest-generation mapping for historical AMS records.
            return ProxySupport.parceledSlice(java.util.Collections.emptyList(), method.getReturnType());
        }
        args = GuestFileGrants.grantArguments(mRt, method, args);
        args = CallerArguments.rewrite(mRt, method, args);
        if ("cancelIntentSender".equals(name) && args != null && args.length == 1
                && args[0] instanceof android.os.IInterface sender) {
            Object[] call = args;
            try {
                return SystemRecordLock.BROADCASTS.run(() -> {
                    Object result = method.invoke(mBase, call);
                    revokeBroadcast(sender.asBinder());
                    return result;
                });
            } catch (IOException | IllegalAccessException ex) {
                throw new IllegalStateException("Unable to cancel broadcast PendingIntent", ex);
            } catch (InvocationTargetException ex) {
                throw ex.getCause();
            }
        }
        if (name.startsWith("getIntentSender") && args != null && args.length > 0
                && Integer.valueOf(PI_BROADCAST).equals(args[0])) {
            for (int i = 1; i + 2 < args.length; i++) {
                if (!(args[i] instanceof Intent[] intents) || intents.length != 1 || intents[0] == null
                        || intents[0].getSelector() != null) continue;
                BinaryManifest.Component receiver = resolveGuestComponent(intents[0], "receiver");
                if (receiver != null) return broadcastSender(method, args, i, receiver);
            }
        }
        ComponentName logicalService = rewriteServiceRecord(name, args);
        boolean rewritten = logicalService != null;
        PendingRewrite pendingRoute = rewritePendingIntents(name, args);
        if (pendingRoute == PendingRewrite.MISSING) return null;
        boolean pending = pendingRoute == PendingRewrite.REWRITTEN;
        rewritten |= pending;
        if (args != null) {
            for (int i = 0; i < args.length; i++) {
                Object a = args[i];
                if (a instanceof Intent) {
                    if (name.startsWith("startActivit")
                            && !name.contains("IntentSender")) {
                        String resolvedType = i + 1 < args.length && args[i + 1] instanceof String
                                ? (String) args[i + 1] : null;
                        if (LegacyStoragePermissions.request(mRt, args, i)) return 0; // START_SUCCESS
                        if (args[i] != a) {
                            rewritten = true;
                            continue;
                        }
                        Intent replacement = assetStub((Intent) a, resolvedType);
                        if (replacement != null) {
                            args[i] = replacement;
                            rewritten = true;
                        }
                    } else if (name.startsWith("broadcastIntent")) {
                        Intent broadcast = (Intent) a;
                        if (com.elegy.container.guest.GuestBroadcast.isPrivateTarget(
                                mRt, broadcast)) {
                            android.os.Bundle bex = broadcast.getExtras() != null
                                    ? new android.os.Bundle(broadcast.getExtras())
                                    : new android.os.Bundle();
                            bex.putString("_c_sender_pkg", mRt.pkg);
                            bex.putString("_c_sender_token", mRt.senderToken);
                            broadcast.putExtras(bex);
                            com.elegy.container.guest.GuestBroadcast.dispatchLocal(
                                    mRt, broadcast);
                            Log.i(TAG, "BROADCAST_LOCAL_INTERCEPT sender="
                                    + mRt.pkg + " " + broadcast);
                            return 0;
                        }
                    } else if (name.startsWith("startService")
                            || name.equals("startForegroundService")
                            || name.startsWith("bindService")
                            || name.startsWith("bindIsolatedService")
                            || name.startsWith("stopService")) {
                        Intent service = (Intent) a;
                        if ((service.getComponent() != null
                                && mRt.pkg.equals(service.getComponent().getPackageName()))
                                || mRt.pkg.equals(service.getPackage())) {
                            return invokeGuestService(method, args, i, service);
                        }
                    }
                } else if (a instanceof Intent[]) {
                    if (name.startsWith("startActivit") && !name.contains("IntentSender")) {
                        Intent[] arr = ((Intent[]) a).clone();
                        String[] types = i + 1 < args.length && args[i + 1] instanceof String[]
                                ? (String[]) args[i + 1] : null;
                        for (int k = 0; k < arr.length; k++) {
                            Intent replacement = assetStub(arr[k],
                                    types != null && k < types.length ? types[k] : null);
                            if (replacement != null) {
                                arr[k] = replacement;
                                args[i] = arr;
                                rewritten = true;
                            }
                        }
                    }
                }
            }
        }
        // Keep resultTo and requestCode intact. Android dispatches both
        // @android:requestPermissions: and normal ActivityResult on the guest Activity
        // bound to that shell token, and records URI grants for the actual host UID.
        if (rewritten) ProxySupport.logRewrite(mRt, name, args);
        applyReceiverFlags(method, args);
        Object result = ProxySupport.invoke(mBase, method, args);
        if (pending) NotificationActivityIntents.remember(mRt, name, args, result);
        if (logicalService != null && "setServiceForeground".equals(name)) {
            BaseStubService.foregroundChanged(logicalService, (IBinder) args[1],
                    args[3] instanceof Notification && (Integer) args[2] != 0);
        }
        if ("getRunningAppProcesses".equals(name) && result instanceof java.util.List) {
            int myPid = android.os.Process.myPid();
            for (Object o : (java.util.List<?>) result) {
                if (o instanceof android.app.ActivityManager.RunningAppProcessInfo) {
                    android.app.ActivityManager.RunningAppProcessInfo info =
                            (android.app.ActivityManager.RunningAppProcessInfo) o;
                    if (info.pid == myPid) {
                        info.processName = mRt.ai.processName;
                        info.pkgList = new String[]{mRt.pkg};
                    }
                }
            }
        }
        return result;
    }

    private ComponentName rewriteServiceRecord(String name, Object[] args) throws Exception {
        if (!"setServiceForeground".equals(name) && !"stopServiceToken".equals(name)
                && !"getForegroundServiceType".equals(name)) return null;
        if (args == null || args.length < 2 || !(args[0] instanceof ComponentName)
                || !(args[1] instanceof IBinder)) return null;
        ComponentName logical = (ComponentName) args[0];
        if (!mRt.pkg.equals(logical.getPackageName())) return null;
        ComponentName physical = BaseStubService.physicalComponent(logical, (IBinder) args[1]);
        if (physical == null) return null;
        if ("setServiceForeground".equals(name) && args.length >= 6
                && args[3] instanceof Notification) {
            args[3] = NotificationProxy.sanitizeNotification(mRt, (Notification) args[3], true);
            int type = (Integer) args[5];
            if (type == ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST
                    || (type == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE && Build.VERSION.SDK_INT >= 34)) {
                ServiceInfo target = serviceInfo(logical.getClassName());
                if (target == null) throw new IllegalStateException("Missing running service declaration");
                int declared = target.getForegroundServiceType();
                if (declared == ServiceInfo.FOREGROUND_SERVICE_TYPE_NONE && Build.VERSION.SDK_INT >= 34) {
                    args[5] = ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
                } else if (type == ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST) {
                    args[5] = declared;
                }
            }
        }
        args[0] = physical; // The token is already the physical ServiceRecord's token.
        return logical;
    }

    private static void applyReceiverFlags(Method method, Object[] args) {
        String name = method.getName();
        if (Build.VERSION.SDK_INT < 33 || args == null
                || (!"registerReceiver".equals(name) && !"registerReceiverWithFeature".equals(name))) {
            return;
        }
        Class<?>[] types = method.getParameterTypes();
        int flagsIndex = types.length - 1;
        if (flagsIndex < 1 || types[flagsIndex] != int.class) return;
        for (int i = 0; i < flagsIndex; i++) {
            if (!"android.content.IIntentReceiver".equals(types[i].getName())) continue;
            if (args[i] == null) return; // Sticky query, not a receiver registration.
            int flags = (Integer) args[flagsIndex];
            int explicit = Context.RECEIVER_EXPORTED | Context.RECEIVER_NOT_EXPORTED
                    | Context.RECEIVER_VISIBLE_TO_INSTANT_APPS;
            if ((flags & explicit) == 0 && !(args[i + 1] instanceof IntentFilter filter
                    && onlyProtectedBroadcasts(filter))) {
                args[flagsIndex] = flags | Context.RECEIVER_NOT_EXPORTED;
            }
            return;
        }
    }

    private static boolean onlyProtectedBroadcasts(IntentFilter filter) {
        if (filter.countActions() == 0) return false;
        try {
            Object pm = HiddenApi.callStatic("android.app.ActivityThread", "getPackageManager", new Class<?>[0]);
            for (int i = 0; i < filter.countActions(); i++) {
                if (!Boolean.TRUE.equals(HiddenApi.call(pm, null, "isProtectedBroadcast",
                        new Class<?>[]{String.class}, filter.getAction(i)))) return false;
            }
            return true;
        } catch (Exception | LinkageError unavailable) {
            return false;
        }
    }

    private enum PendingRewrite { UNCHANGED, REWRITTEN, MISSING }

    private PendingRewrite rewritePendingIntents(String name, Object[] args) {
        if (!name.startsWith("getIntentSender") || args == null || args.length < 2
                || !(args[0] instanceof Integer)) return PendingRewrite.UNCHANGED;
        int type = (Integer) args[0];
        for (int i = 1; i < args.length; i++) {
            if (!(args[i] instanceof Intent[])) continue;
            Intent[] intents = ((Intent[]) args[i]).clone();
            boolean changed = false;
            for (int j = 0; j < intents.length; j++) {
                Intent real = intents[j];
                if (real == null || real.getSelector() != null) continue;
                Intent stub;
                switch (type) {
                    case PI_ACTIVITY:
                        if (!isGuestActivity(real)) {
                            Intent external = GuestFileGrants.outbound(mRt, real, this::keepGuestUris);
                            stub = external == real ? null : external;
                            break;
                        }
                        ComponentName activity = real.getComponent();
                        if (activity == null) {
                            BinaryManifest.Component target = resolveGuestComponent(real, "activity");
                            if (target == null) continue;
                            activity = new ComponentName(mRt.pkg, target.name);
                        }
                        boolean immutable = i + 2 < args.length && args[i + 2] instanceof Integer senderFlags
                                && (senderFlags & android.app.PendingIntent.FLAG_IMMUTABLE) != 0;
                        stub = assetStub(new Intent(real).setComponent(activity), true, immutable);
                        if (stub != null) {
                            stub.setIdentifier(pendingIdentifier("activity", activity.getClassName(),
                                    stub.getIntExtra("_c_target_gen", -1), real));
                        }
                        break;
                    case PI_SERVICE:
                    case PI_FOREGROUND_SERVICE:
                        BinaryManifest.Component service = resolveGuestComponent(real, "service");
                        if (service == null) continue;
                        boolean lookup = i + 2 < args.length && args[i + 2] instanceof Integer flags
                                && (flags & android.app.PendingIntent.FLAG_NO_CREATE) != 0;
                        stub = pendingService(real, service.name, lookup);
                        if (lookup && stub == null) return PendingRewrite.MISSING;
                        break;
                    default:
                        continue; // Includes activity result; its token already identifies the target.
                }
                if (stub != null) {
                    intents[j] = stub;
                    changed = true;
                }
            }
            if (changed) {
                args[i] = intents;
                // Keep reply/fill-in payloads mutable without letting the sender replace
                // the private physical destination. Never opt into unsafe implicit PIs.
                if (i + 2 < args.length && args[i + 2] instanceof Integer) {
                    args[i + 2] = (Integer) args[i + 2]
                            & ~(Intent.FILL_IN_COMPONENT | Intent.FILL_IN_PACKAGE | Intent.FILL_IN_SELECTOR);
                }
            }
            return changed ? PendingRewrite.REWRITTEN : PendingRewrite.UNCHANGED;
        }
        return PendingRewrite.UNCHANGED;
    }

    private BinaryManifest.Component resolveGuestComponent(Intent intent, String kind) {
        ComponentName explicit = intent.getComponent();
        if (mRt.manifest == null
                || (explicit != null && !mRt.pkg.equals(explicit.getPackageName()))
                || (intent.getPackage() != null && !mRt.pkg.equals(intent.getPackage()))) return null;
        BinaryManifest.Component match = null;
        for (BinaryManifest.Component component : mRt.manifest.ofType(kind)) {
            if (!mRt.components.enabled(component.name)) continue;
            if (explicit != null) {
                if (component.name.equals(explicit.getClassName())) return component;
                continue;
            }
            for (BinaryManifest.Filter filter : component.filters) {
                if ("activity".equals(kind) && !filter.categories.contains(Intent.CATEGORY_DEFAULT)) {
                    continue;
                }
                if (GuestBroadcast.matchesFilter(mRt, filter, intent)) {
                    if ("activity".equals(kind)) return component;
                    if (match != null && ("service".equals(kind)
                            || !processOf(match).equals(processOf(component)))) return null;
                    match = component;
                    break;
                }
            }
        }
        return match;
    }

    private String processOf(BinaryManifest.Component component) {
        String p = component.process;
        if (p == null || p.isEmpty()) return mRt.pkg;
        return p.startsWith(":") ? mRt.pkg + p : p;
    }

    /** Populate the fence from a current slot or :hs receipt, not from guest extras. */
    private int targetSlot(Intent stub, String process) {
        Bundle receipt = process.equals(mRt.ai.processName) ? null : mRt.ensureProcessInfo(process);
        return targetSlot(stub, process, receipt);
    }

    private int targetSlot(Intent stub, String process, Bundle target) {
        int slot = mRt.slot;
        int generation = mRt.generation;
        int pid = android.os.Process.myPid();
        String digest = mRt.contentDigest;
        if (!process.equals(mRt.ai.processName)) {
            if (target == null || !target.getBoolean("ok")) return -1;
            slot = target.getInt("slot", -1);
            generation = target.getInt("generation", -1);
            pid = target.getInt("pid", -1);
            digest = target.getString("contentDigest");
            if (digest == null) return -1;
        }
        if (slot < 0 || generation <= 0 || pid <= 0) return -1;
        stub.putExtra("_c_pi_gen", generation);
        stub.putExtra("_c_pi_pid", pid);
        if (digest != null) stub.putExtra("_c_pi_digest", digest);
        return slot;
    }

    private Intent pendingService(Intent real, String cls, boolean lookup) {
        ServiceInfo target = declaredService(cls);
        if (target == null) return null;
        String process = serviceProcess(target);
        Bundle receipt = null;
        if (!process.equals(mRt.ai.processName)) {
            receipt = lookup ? readyServiceProcess(process) : mRt.ensureProcessInfo(process);
        }
        Intent stub = serviceStub(real, target, receipt);
        if (stub == null) return null;
        stub.setIdentifier(pendingIdentifier(
                "service", target.name, stub.getIntExtra("_c_pi_gen", -1), real));
        return stub;
    }

    private Object broadcastSender(Method method, Object[] args, int index, BinaryManifest.Component target)
            throws Throwable {
        Intent real = ((Intent[]) args[index])[0];
        boolean implicit = real.getComponent() == null;
        int flags = (int) args[index + 2]
                & ~(Intent.FILL_IN_COMPONENT | Intent.FILL_IN_PACKAGE | Intent.FILL_IN_SELECTOR);
        int requestCode = (int) args[index - 1];
        int identityFlags = flags & ~(android.app.PendingIntent.FLAG_NO_CREATE
                | android.app.PendingIntent.FLAG_UPDATE_CURRENT | android.app.PendingIntent.FLAG_CANCEL_CURRENT);
        String nonce = java.util.UUID.randomUUID().toString();
        Intent stub = ProxySupport.copyGuestIntent(real);
        // Keep guest Parcelables lazy while the cold router reads its SDK-only header.
        Bundle payload = stub.getExtras();
        stub.replaceExtras((Bundle) null);
        if (payload != null) stub.putExtra("_c_pi_payload", payload);
        if (args[index + 1] instanceof String[] types && types.length == 1 && types[0] != null
                && !types[0].equals(real.getType())) {
            stub.putExtra("_c_pi_restore_type", true);
            stub.putExtra("_c_pi_type", real.getType());
            stub.setDataAndType(stub.getData(), types[0]);
        }
        stub.setPackage(mRt.hostPkg);
        stub.setClassName(mRt.hostPkg, com.elegy.container.stub.StubPendingReceiver.Router.class.getName());
        // Independent of physical slot/generation, including FLAG_NO_CREATE lookups after recycling.
        stub.setIdentifier("pi:broadcast:" + mRt.pkg + ":" + (implicit ? "filter" : target.name)
                + ":" + (real.getIdentifier() == null ? "" : "id:" + real.getIdentifier()));
        stub.putExtra("_c_pi_pkg", mRt.pkg);
        stub.putExtra("_c_pi_receiver", target.name);
        stub.putExtra("_c_pi_implicit", implicit);
        stub.putExtra("_c_pi_ticket", nonce);
        stub.putExtra("_c_pi_request", requestCode);
        stub.putExtra("_c_pi_flags", identityFlags);
        stub.putExtra("_c_pi_filter", stub.cloneFilter());
        if (method.getName().equals("getIntentSenderWithFeature"))
            stub.putExtra("_c_pi_feature", (String) args[2]);
        stub.putExtra("_c_pi_orig_id", real.getIdentifier());
        Object[] call = args.clone();
        call[index] = new Intent[]{stub};
        call[index + 2] = flags;
        try {
            return SystemRecordLock.BROADCASTS.run(() -> {
                boolean cancel = (flags & android.app.PendingIntent.FLAG_CANCEL_CURRENT) != 0;
                boolean update = (flags & android.app.PendingIntent.FLAG_UPDATE_CURRENT) != 0;
                if (cancel || !update) {
                    Object[] lookup = call.clone();
                    lookup[index + 2] = identityFlags | android.app.PendingIntent.FLAG_NO_CREATE;
                    Object old = method.invoke(mBase, lookup);
                    if (cancel && old instanceof android.os.IInterface sender) {
                        revokeBroadcast(sender.asBinder());
                    } else if (!cancel && (old != null || (flags & android.app.PendingIntent.FLAG_NO_CREATE) != 0)) {
                        return old;
                    }
                }
                Object result = method.invoke(mBase, call);
                if (result instanceof android.os.IInterface sender) {
                    Bundle in = slotCaller(mRt.ai.processName);
                    in.putString("cls", target.name);
                    in.putBoolean("implicit", implicit);
                    in.putString("ticket", nonce);
                    in.putBinder("sender", sender.asBinder());
                    in.putInt("flags", flags);
                    try {
                        Bundle reply = RegistryProvider.callFromSlot(mRt.appContext,
                                RegistryProvider.M_BROADCAST_TICKET, null, in);
                        if (reply == null || !reply.getBoolean("ok")) throw new SecurityException("Unregistered broadcast");
                    } catch (Exception failure) {
                        // The system record contains the new nonce. Retire it if registration
                        // failed, so a later get cannot reuse a sender with unverifiable extras.
                        try {
                            method.getDeclaringClass().getMethod("cancelIntentSender", method.getReturnType())
                                    .invoke(mBase, sender);
                        } catch (Exception rollback) {
                            failure.addSuppressed(rollback);
                        }
                        throw failure;
                    }
                }
                return result;
            });
        } catch (IOException | IllegalAccessException ex) {
            throw new IllegalStateException("Unable to create broadcast PendingIntent", ex);
        } catch (InvocationTargetException ex) {
            throw ex.getCause();
        }
    }

    private Bundle slotCaller(String process) {
        Bundle in = new Bundle();
        in.putString("pkg", mRt.pkg);
        in.putString("process", process);
        in.putInt("callerSlot", mRt.slot);
        in.putInt("callerGeneration", mRt.generation);
        return in;
    }

    private void revokeBroadcast(IBinder sender) throws android.os.RemoteException {
        Bundle in = slotCaller(mRt.ai.processName);
        in.putBinder("sender", sender);
        RegistryProvider.callFromSlot(mRt.appContext, RegistryProvider.M_BROADCAST_REVOKE, null, in);
    }

    private String pendingIdentifier(String kind, String cls, int generation, Intent real) {
        // Extras aren't part of PendingIntentRecord identity; distinct logical targets
        // may use the same physical stub, requestCode and action.
        return "pi:" + kind + ":" + mRt.pkg + ":" + cls + ":g" + generation + ":"
                + (real.getIdentifier() == null ? "" : "id:" + real.getIdentifier());
    }

    private com.elegy.container.manifest.BinaryManifest.Component resolveGuestActivity(
            Intent intent) {
        if (mRt.manifest == null) {
            return null;
        }
        for (com.elegy.container.manifest.BinaryManifest.Component c
                : mRt.manifest.ofType("activity")) {
            if (!mRt.components.enabled(c.name)) continue;
            for (com.elegy.container.manifest.BinaryManifest.Filter f : c.filters) {
                if (com.elegy.container.manifest.BinaryManifest.matches(f, intent)) {
                    return c;
                }
            }
        }
        return null;
    }

    private Object invokeGuestService(Method method, Object[] args, int index, Intent intent) throws Throwable {
        ServiceInfo target = resolveService(intent);
        Object unavailable = method.getReturnType() == int.class ? Integer.valueOf(0) : null;
        if (target == null) return unavailable;
        String process = serviceProcess(target);
        Bundle receipt = null;
        if (!process.equals(mRt.ai.processName)) {
            boolean stop = "stopService".equals(method.getName());
            receipt = stop ? readyServiceProcess(process) : mRt.cachedProcessInfo(process);
            if (stop && receipt == null) return unavailable;
            boolean main = Looper.myLooper() == Looper.getMainLooper();
            CompletableFuture<Object> queued = null;
            synchronized (pendingServices) {
                if ((main && receipt == null)
                        || (pendingServices.containsKey(process) && Thread.currentThread() != serviceThread)) {
                    Object[] deferred = args.clone();
                    Intent snapshot = ProxySupport.copyParcelable(intent, Intent.CREATOR);
                    snapshot.setExtrasClassLoader(mRt.cl);
                    deferred[index] = snapshot;
                    queued = enqueueService(process, connection(method, args), method, deferred, index, target, main);
                    if (main) {
                        if (method.getReturnType() == int.class) return 1;
                        // The physical slot is only assigned inside the queued registry call.
                        return new ComponentName(mRt.pkg, target.name);
                    }
                }
            }
            if (queued != null) {
                try {
                    return queued.get();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("Interrupted waiting for guest service dispatch", e);
                } catch (ExecutionException e) {
                    throw e.getCause();
                }
            }
            if (receipt == null) receipt = mRt.ensureProcessInfo(process);
        }
        Intent stub = serviceStub(intent, target, receipt);
        if (stub == null) return unavailable;
        args[index] = stub;
        ProxySupport.logRewrite(mRt, method.getName(), args);
        return ProxySupport.invoke(mBase, method, args);
    }

    private Object connection(Method method, Object[] args) {
        Class<?>[] types = method.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            if ("android.app.IServiceConnection".equals(types[i].getName())) return args[i];
        }
        return null;
    }

    private void trackPending(Object key, int delta) {
        if (key == null) return;
        int count = pendingServices.getOrDefault(key, 0) + delta;
        if (count == 0) pendingServices.remove(key);
        else pendingServices.put(key, count);
    }

    /** Called with pendingServices held. The worker holds no lock across registry or AMS IPC. */
    private CompletableFuture<Object> enqueueService(
            String process, Object connection, Method method, Object[] args,
            int intentIndex, ServiceInfo target, boolean optimistic) {
        CompletableFuture<Object> completion = new CompletableFuture<>();
        trackPending(process, 1);
        trackPending(connection, 1);
        SERVICE_EXECUTOR.execute(() -> {
            try {
                // 设备门禁专用：debug.container.force_dispatch_fail=1 时在派发前失败，
                // 触发下面的 connected(name, null, true) 失败回调（onBindingDied）。
                if (optimistic && method.getName().startsWith("bind")
                        && forceDispatchFailure(target != null ? target.name : null)) {
                    throw new IllegalStateException("injected dispatch failure");
                }
                if (target != null) {
                    Bundle receipt = "stopService".equals(method.getName())
                            ? readyServiceProcess(process) : mRt.ensureProcessInfo(process);
                    Intent stub = receipt == null ? null : serviceStub((Intent) args[intentIndex], target, receipt);
                    if (stub == null) {
                        if (optimistic) throw new IllegalStateException("secondary service unavailable");
                        completion.complete(method.getReturnType() == int.class ? Integer.valueOf(0) : null);
                        return;
                    }
                    args[intentIndex] = stub;
                }
                Object result = ProxySupport.invoke(mBase, method, args);
                if (optimistic && rejectedServiceResult(result)) {
                    throw new IllegalStateException("AMS rejected deferred " + method.getName());
                }
                completion.complete(result);
            } catch (Throwable failure) {
                completion.completeExceptionally(failure);
                Log.w(TAG, "GUEST_SERVICE_DISPATCH_FAIL " + method.getName(), failure);
                if (optimistic && target != null && connection != null) {
                    // 乐观派发失败没有等价的框架回调。connected(null, dead=true) 在
                    // Android 16 LoadedApk 中落到 onBindingDied，不是 onServiceDisconnected
                    // （后者只用于已建立连接的断开）。null+false 才是 onNullBinding。
                    boolean delivered = BinderSignatures.serviceConnected(connection,
                            new ComponentName(mRt.pkg, target.name), true);
                    Log.w(TAG, "SERVICE_DISPATCH_FAIL " + method.getName()
                            + " callback=" + (delivered ? "bindingDied" : "dropped"));
                }
            } finally {
                synchronized (pendingServices) {
                    trackPending(process, -1);
                    trackPending(connection, -1);
                }
            }
        });
        return completion;
    }

    /** 仅 probe 变体带 TestHooks；非 probe 产物通过反射找不到该类，恒为 false。 */
    private static boolean forceDispatchFailure(String targetClass) {
        try {
            Class<?> c = Class.forName("com.elegy.container.debug.TestHooks");
            java.lang.reflect.Method m = c.getDeclaredMethod(
                    "forceDispatchFailure", String.class);
            Object r = m.invoke(null, targetClass);
            return r instanceof Boolean && (Boolean) r;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean rejectedServiceResult(Object result) {
        if (result instanceof ComponentName) {
            String pkg = ((ComponentName) result).getPackageName();
            return "!".equals(pkg) || "!!".equals(pkg) || "?".equals(pkg);
        }
        return result == null || Boolean.FALSE.equals(result) || (result instanceof Integer && (int) result <= 0);
    }

    private ServiceInfo resolveService(Intent real) {
        ComponentName cn = real.getComponent();
        if (cn != null) return mRt.pkg.equals(cn.getPackageName()) ? declaredService(cn.getClassName()) : null;
        if (!mRt.pkg.equals(real.getPackage())) return null;
        BinaryManifest.Component target = resolveGuestComponent(real, "service");
        return target == null ? null : declaredService(target.name);
    }

    private ServiceInfo declaredService(String cls) {
        if (!mRt.components.enabled(cls)) return null;
        return serviceInfo(cls);
    }

    private ServiceInfo serviceInfo(String cls) {
        if (mRt.pi.services == null) return null;
        for (ServiceInfo info : mRt.pi.services) {
            if (cls.equals(info.name) && (info.flags & ServiceInfo.FLAG_ISOLATED_PROCESS) == 0) return info;
        }
        return null;
    }

    private String serviceProcess(ServiceInfo target) {
        String process = target.processName;
        if (process == null || process.isEmpty()) return mRt.pkg;
        return process.startsWith(":") ? mRt.pkg + process : process;
    }

    private Bundle readyServiceProcess(String process) {
        Bundle cached = mRt.cachedProcessInfo(process);
        if (cached != null) return cached;
        Bundle request = slotCaller(process);
        request.putBoolean("readyOnly", true);
        try {
            Bundle reply = RegistryProvider.callFromSlot(mRt.appContext,
                    RegistryProvider.M_ENSURE_GUEST_PROCESS, null, request);
            return reply != null && reply.getBoolean("ok") ? reply : null;
        } catch (android.os.RemoteException unavailable) {
            return null;
        }
    }

    private Intent serviceStub(Intent real, ServiceInfo declared, Bundle receipt) {
        String cls = declared.name;
        Intent stub = ProxySupport.copyGuestIntent(real);
        int slot = targetSlot(stub, serviceProcess(declared), receipt);
        if (slot < 0) return null;
        stub.setPackage(mRt.hostPkg);
        String origId = real.getIdentifier();
        if (origId != null) {
            stub.putExtra("_c_svc_orig_id", origId);
        }
        stub.setComponent(new ComponentName(mRt.hostPkg,
                mRt.hostPkg + ".stub.slot.P" + slot + "Service"));
        // 关键：AMS 用 Intent.filterEquals() 缓存 bindService 的 IBinder（忽略 extras，但比较 identifier）。
        // 按 (pkg, cls, generation) 设稳定 identifier，彻底消除多个客体 Service 绑定串台。
        stub.setIdentifier("svc:" + mRt.pkg + ":" + cls + ":g" + stub.getIntExtra("_c_pi_gen", -1));
        stub.putExtra("_c_svc_pkg", mRt.pkg);
        stub.putExtra("_c_svc_cls", cls);
        Log.i(TAG, "GUEST_SVC_STUB " + new ComponentName(mRt.pkg, cls).flattenToShortString());
        return stub;
    }

    /** Shared by AMS and OEM transports. A denied guest lookup must never reach the system. */
    Object acquireProvider(Method method, Object[] args, int authorityIndex, int callerIndex) throws Throwable {
        String authority = (String) args[authorityIndex];
        int user = (int) args[authorityIndex + 1];
        if (GuestRuntime.isHostAuthority(mRt.hostPkg, authority)) {
            if (callerIndex < 0 || !RegistryProvider.AUTHORITY.equals(authority)
                    || !mRt.isCurrentUser(user) || !RegistryProvider.isSlotRegistryLookup()) return null;
        } else {
            android.content.pm.ProviderInfo declared = mRt.providerInfoFor(authority);
            if (declared != null) {
                if (!mRt.isCurrentUser(user) || !mRt.components.enabled(declared.name)) return null;
                return guestProviderHolder(authority, declared);
            }
            if (mRt.manifestProvider(authority) != null) return null;
        }
        Object holder = ProxySupport.invoke(mBase, method,
                ProxySupport.callerPackageArgs(mRt, method, args, callerIndex));
        if (holder != null && (callerIndex >= 0 || "media".equals(authority))) {
            wrapHolderProvider(holder, "downloads".equals(authority), "media".equals(authority));
        }
        return holder;
    }

    private Object guestProviderHolder(String authority, android.content.pm.ProviderInfo info) {
        try {
            android.content.ContentProvider local = mRt.providerFor(authority);
            Object transport;
            if (local != null) {
                transport = HiddenApi.call(local, null, "getIContentProvider", new Class<?>[0]);
                Log.i(TAG, "GUEST_CP_LOCAL " + authority);
            } else {
                info = mRt.declaredProvider(authority);
                if (info == null || info.processName.equals(mRt.ai.processName)) return null;
                Bundle reply = mRt.acquireRemoteProvider(info);
                if (reply == null || !reply.getBoolean("ok")) return null;
                android.content.pm.ProviderInfo remote = reply.getParcelable("info");
                IBinder binder = reply.getBinder("provider");
                if (remote == null || !info.packageName.equals(remote.packageName)
                        || !info.name.equals(remote.name) || !info.authority.equals(remote.authority)
                        || !info.processName.equals(remote.processName) || binder == null || !binder.isBinderAlive()) {
                    return null;
                }
                transport = HiddenApi.callStatic("android.content.ContentProviderNative", "asInterface",
                        new Class<?>[]{IBinder.class}, binder);
            }
            if (transport == null) return null;
            Class<?> type = Class.forName("android.app.ContentProviderHolder");
            Object holder = type.getConstructor(android.content.pm.ProviderInfo.class).newInstance(info);
            type.getField("provider").set(holder, transport);
            type.getField("noReleaseNeeded").setBoolean(holder, true);
            if (local == null) {
                IBinder provider = ((android.os.IInterface) transport).asBinder();
                Binder connection = new Binder();
                type.getField("connection").set(holder, connection);
                syntheticConnections.put(connection, () -> {
                    synchronized (mWrapped) { mWrapped.remove(provider); }
                });
                wrapHolderProvider(holder, false);
            }
            return holder;
        } catch (Exception e) {
            Log.w(TAG, "GUEST_CP_ACQUIRE_FAIL", e);
            return null;
        }
    }

    /** 把 AMS 返回的 IContentProvider 包一层，校正本 UID 的调用方归属，保留委托链。 */
    private void wrapHolderProvider(Object holder, boolean downloads) {
        wrapHolderProvider(holder, downloads, false);
    }

    private void wrapHolderProvider(Object holder, boolean downloads, boolean media) {
        try {
            java.lang.reflect.Field f = holder.getClass().getField("provider");
            Object provider = f.get(holder);
            if (provider == null) {
                return;
            }
            IBinder binder = ((android.os.IInterface) provider).asBinder();
            synchronized (mWrapped) {
                java.lang.ref.WeakReference<Object> ref = mWrapped.get(binder);
                Object cached = ref == null ? null : ref.get();
                if (cached != null) {
                    f.set(holder, cached);
                    return;
                }
                Object wrapped = Proxy.newProxyInstance(
                        provider.getClass().getClassLoader(),
                        new Class<?>[]{Class.forName("android.content.IContentProvider")},
                        (p, m, a) -> {
                            Object[] call = providerArguments(mRt, m, a);
                            if (downloads) call = downloadArguments(mRt, m, call);
                            if (media) call = MediaStoreArgs.normalize(m, call);
                            return ProxySupport.invoke(provider, m, call);
                        });
                mWrapped.put(binder, new java.lang.ref.WeakReference<>(wrapped));
                f.set(holder, wrapped);
                Log.i(TAG, "PROXY_ICONTENT_PROVIDER wrapped " + provider);
            }
        } catch (Throwable t) {
            Log.w(TAG, "PROXY_ICONTENT_FAIL " + t);
        }
    }

    static Object[] providerArguments(GuestRuntime rt, Method method, Object[] args) {
        if (args == null || args.length == 0) return args;
        if (args[0] instanceof android.content.AttributionSource source) {
            android.content.AttributionSource caller = rt.callerAttribution(source);
            if (source == caller) return args;
            Object[] copy = args.clone();
            copy[0] = caller;
            return copy;
        }
        // IContentProvider still exposes deprecated default methods with a callingPkg.
        return switch (method.getName()) {
            case "insert", "bulkInsert", "update", "delete", "call", "query",
                    "openFile", "openAssetFile", "openTypedAssetFile" ->
                    ProxySupport.callerPackageArgs(rt, method, args, 0);
            default -> args;
        };
    }

    /** DownloadManager puts Context.getPackageName() in its public enqueue insert. */
    static Object[] downloadArguments(GuestRuntime rt, Method method, Object[] args) {
        if (!"insert".equals(method.getName()) || args == null || args.length != 4
                || !(args[0] instanceof android.content.AttributionSource caller)
                || caller.getUid() != android.os.Process.myUid()
                || !(rt.hostPkg.equals(caller.getPackageName()) || rt.pkg.equals(caller.getPackageName()))
                || !(args[1] instanceof Uri uri) || !"content".equals(uri.getScheme())
                || !"downloads".equals(uri.getHost()) || !"/my_downloads".equals(uri.getPath())
                || !(args[2] instanceof ContentValues values)
                || !Boolean.TRUE.equals(values.getAsBoolean("is_public_api"))
                || !rt.pkg.equals(values.getAsString("notificationpackage"))) {
            return args;
        }
        ContentValues translated = new ContentValues(values);
        translated.put("notificationpackage", rt.hostPkg);
        Object[] out = args.clone();
        out[2] = translated;
        return out;
    }

    /** 出站换壳：客体 Activity -> 宿主 StubActivity，真实 Intent 暂存 token。 */
    private Intent assetStub(Intent real, String resolvedType) {
        if (real == null) return null;
        String action = real.getAction();
        boolean imagePicker = (Intent.ACTION_PICK.equals(action) || Intent.ACTION_GET_CONTENT.equals(action))
                && ((resolvedType != null && resolvedType.startsWith("image/"))
                    || (real.getType() != null && real.getType().startsWith("image/"))
                    || android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI.equals(real.getData()));
        if ((android.provider.MediaStore.ACTION_PICK_IMAGES.equals(action) || imagePicker)
                && real.getComponent() == null && real.getPackage() == null && real.getSelector() == null) {
            return null;
        }
        Intent guest = assetStub(real, false);
        if (guest != null) return guest;
        Intent target = GuestRuntime.activityResolutionTarget(real);
        ComponentName component = target.getComponent();
        String pkg = component == null ? target.getPackage() : component.getPackageName();
        if (!mRt.pkg.equals(pkg) && !mRt.hostPkg.equals(pkg) && !"android".equals(pkg)
                && (pkg != null || resolveGuestActivity(target) == null)) {
            Intent cross = crossGuestStub(real, resolvedType, pkg);
            if (cross != null) return cross;
        }
        Intent mapped = GuestFileGrants.outbound(mRt, real, this::keepGuestUris);
        return mapped == real ? null : mapped;
    }

    private Intent crossGuestStub(Intent real, String resolvedType, String targetPkg) {
        Bundle route = mRt.resolveCrossGuestActivity(real, resolvedType);
        boolean matched = route != null && route.getBoolean("matched");
        if (route == null || !route.getBoolean("ok")) {
            String error = route == null ? "registry unavailable" : route.getString("error", "route unavailable");
            if ("ERR_DENIED:permission".equals(error) || "ERR_DENIED:not_exported".equals(error)) {
                throw new SecurityException(error);
            }
            if (!matched && !mRt.isKnownVirtualGuest(targetPkg)) return null;
            if ("ERR_DENIED:security".equals(error)
                    || "SecurityException".equals(error) || "java.lang.SecurityException".equals(error)) {
                throw new SecurityException(error);
            }
            // Older registries used one code for both an absent target and a permission denial.
            if (matched && "ERR_DENIED:target".equals(error)) {
                Bundle query = mRt.queryCrossGuestActivities(real, resolvedType,
                        android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
                if (query != null && query.getBoolean("ok")) {
                    java.util.List<?> activities = query.getParcelableArrayList("activities");
                    if (activities != null && !activities.isEmpty()) throw new SecurityException(error);
                }
            }
            throw new ActivityNotFoundException("Cross-guest Activity route unavailable (" + error + ")");
        }
        if (!matched) return null;
        String pkg = route.getString("pkg");
        String cls = route.getString("cls");
        String physical = route.getString("stub");
        String process = route.getString("process");
        String digest = route.getString("contentDigest");
        int slot = route.getInt("slot", -1);
        int gen = route.getInt("gen", -1);
        int pid = route.getInt("pid", -1);
        if (pkg == null || pkg.equals(mRt.pkg) || cls == null
                || gen <= 0 || pid <= 0 || process == null || digest == null || slot == mRt.slot
                || !ActivityStubPool.isActivityStub(mRt.hostPkg, slot, physical)) {
            throw new android.content.ActivityNotFoundException("Cross-guest Activity route unavailable");
        }
        Intent stub = ProxySupport.copyGuestIntent(real);
        Bundle payload = stub.getExtras();
        stub.replaceExtras((Bundle) null);
        stub.setSelector(null);
        stub.setPackage(null);
        stub.setComponent(new ComponentName(mRt.hostPkg, physical));
        int flags = DocumentLaunchRoute.flags(route.getInt("documentLaunchMode"), real.getFlags());
        if (route.getBoolean("singleTopFallback") && (flags & Intent.FLAG_ACTIVITY_SINGLE_TOP) != 0) {
            stub.putExtra("_c_flags", flags);
            flags &= ~Intent.FLAG_ACTIVITY_SINGLE_TOP;
        }
        stub.setFlags(flags);
        if (payload != null) stub.putExtra("_c_payload", payload);
        stub.putExtra("_c_cross_guest", true);
        stub.putExtra("_c_pkg", pkg);
        stub.putExtra("_c_cls", cls);
        stub.putExtra("_c_gen", gen);
        stub.putExtra("_c_target_slot", slot);
        stub.putExtra("_c_target_proc", process);
        stub.putExtra("_c_target_gen", gen);
        stub.putExtra("_c_target_pid", pid);
        stub.putExtra("_c_target_digest", digest);
        DocumentLaunchRoute.encode(stub, new ComponentName(pkg, cls), gen, pid);
        return stub;
    }

    private boolean keepGuestUris(Intent intent) {
        if (isGuestActivity(intent)) return true;
        Intent target = intent.getSelector() == null ? intent : intent.getSelector();
        String pkg = target.getComponent() == null ? target.getPackage() : target.getComponent().getPackageName();
        if (pkg == null) return false;
        try {
            // A virtual-only package has no external recipient in system PMS.
            mRt.appContext.getPackageManager().getApplicationInfo(pkg, 0);
            return false;
        } catch (android.content.pm.PackageManager.NameNotFoundException unavailable) {
            return true;
        }
    }

    private boolean isGuestActivity(Intent intent) {
        Intent target = intent.getSelector() == null ? intent : intent.getSelector();
        ComponentName component = target.getComponent();
        String pkg = component == null ? target.getPackage() : component.getPackageName();
        if (pkg != null) return mRt.pkg.equals(pkg) || mRt.hostPkg.equals(pkg);
        return resolveGuestActivity(target) != null;
    }

    private Intent assetStub(Intent real, boolean pending) {
        return assetStub(real, pending, !pending);
    }

    private Intent assetStub(Intent real, boolean pending, boolean stableDocumentData) {
        if (real == null) return null;
        ComponentName cn = real.getComponent();
        if (cn != null && !mRt.pkg.equals(cn.getPackageName())) {
            return null;
        }
        if (cn == null && real.getPackage() != null
                && !mRt.pkg.equals(real.getPackage())) {
            return null;
        }
        if (cn == null) {
            com.elegy.container.manifest.BinaryManifest.Component mc =
                    resolveGuestActivity(real);
            if (mc == null) {
                return null;
            }
            cn = new ComponentName(mRt.pkg, mc.name);
            real = new Intent(real).setComponent(cn);
        }
        ActivityInfo guest = mRt.findActivity(cn);
        if (guest == null) {
            return null;
        }
        String targetProc = mRt.rawProcess(cn);
        Intent stub = null;
        int targetSlot = mRt.slot;
        int targetGen = mRt.generation;
        int targetPid = android.os.Process.myPid();
        String targetDigest = mRt.contentDigest;
        // 暂存/换壳之前先深拷贝并彻底剥离客体自带的全部 _c_* 保留字段：
        // 注意 AOSP Intent.getExtras() 返回的是副本，清洗后必须 replaceExtras 写回，
        // 否则暂存和 putExtras 合并仍会携带客体原有的 _c_*。
        Intent clean = ProxySupport.copyGuestIntent(real);
        int flags = DocumentLaunchRoute.flags(guest.documentLaunchMode, clean.getFlags());
        clean.setFlags(flags);
        if (targetProc != null && !targetProc.equals(mRt.ai.processName)) {
            android.os.Bundle tgt = mRt.ensureProcessInfo(targetProc);
            if (tgt != null && tgt.getBoolean("ok")) {
                targetSlot = tgt.getInt("slot", -1);
                targetGen = tgt.getInt("generation", -1);
                targetPid = tgt.getInt("pid", -1);
                targetDigest = tgt.getString("contentDigest");
            } else {
                targetSlot = -1;
                targetGen = -1;
            }
            if (targetSlot >= 0 && targetGen > 0) {
                String physical = requireActivityStub(guest, targetSlot, targetProc,
                        targetGen, targetPid, targetDigest);
                stub = new Intent();
                stub.setComponent(new ComponentName(mRt.hostPkg, physical));
                stub.putExtra("_c_pkg", mRt.pkg);
                stub.putExtra("_c_cls", cn.getClassName());
                stub.putExtra("_c_gen", targetGen);
                if (pending) stub.setAction(real.getAction());
                if (real.getAction() != null) {
                    stub.putExtra("_c_action", real.getAction());
                }
                stub.putExtra("_c_flags", flags);
                if (real.getCategories() != null) {
                    for (String cat : real.getCategories()) {
                        stub.addCategory(cat);
                    }
                }
                Log.i(TAG, "REMOTE_STUB " + cn.flattenToShortString()
                        + " proc=" + targetProc + " slot=" + targetSlot
                        + " gen=" + targetGen);
            }
        } else {
            targetProc = mRt.ai.processName;
            if (guest.launchMode == ActivityInfo.LAUNCH_SINGLE_TASK
                    || (flags & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0) {
                targetDigest = mRt.activityRoutingDigest();
            }
            String physical = requireActivityStub(guest, targetSlot, targetProc,
                    targetGen, targetPid, targetDigest);
            // A PI can be sent repeatedly with fill-in data. Restore each delivered
            // payload via the fenced fallback, not a one-shot copy from creation.
            String token = pending ? null : mRt.stash(clean);
            stub = new Intent(clean);
            stub.replaceExtras((Bundle) null);
            stub.setComponent(new ComponentName(mRt.hostPkg, physical));
            if (token != null) stub.putExtra("_c_token", token);
            String proof = mRt.restartProof;
            if (!pending && proof != null) stub.putExtra(GuestRestart.PROOF, proof);
            stub.putExtra("_c_fb_pkg", mRt.pkg);
            stub.putExtra("_c_fb_cls", cn.getClassName());
            stub.putExtra("_c_gen", mRt.generation);
            Log.i(TAG, "PROXY_STUB " + real.getComponent().flattenToShortString()
                    + " -> " + stub.getComponent().flattenToShortString()
                    + " token=" + token);
        }
        if (stub == null) {
            if (guest.launchMode == ActivityInfo.LAUNCH_SINGLE_TASK) {
                throw new android.content.ActivityNotFoundException("Guest task route unavailable");
            }
            return null;
        }
        // UriGrantsManager only inspects the outer intent, including cross-slot starts.
        stub.setDataAndType(real.getData(), real.getType());
        stub.setClipData(real.getClipData());
        stub.addFlags(flags & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION
                // documentLaunchMode/多任务语义必须随壳传递，否则会被壳吞掉。
                | Intent.FLAG_ACTIVITY_NEW_DOCUMENT
                | Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                | Intent.FLAG_ACTIVITY_RETAIN_IN_RECENTS
                | Intent.FLAG_ACTIVITY_NEW_TASK));
        // A mutable PendingIntent may receive its data/ClipData at send time.
        // Do not occupy those fill-in fields with the shell's stable task key.
        if (stableDocumentData) DocumentLaunchRoute.encode(stub, cn, targetGen, targetPid);
        if (real.getPackage() != null) stub.setPackage(mRt.hostPkg);
        // clean 已在暂存/换壳前剥离全部 _c_*；这里只做合并，目标三元组字段最后统一写入。
        android.os.Bundle guestExtras = clean.getExtras();
        // On S, reading any top-level routing key can unmarshal the whole outer
        // Bundle. Keep custom Parcelables inside a lazy Bundle until the slot is verified.
        stub.putExtra("_c_payload", guestExtras == null ? new Bundle() : guestExtras);
        stub.putExtra("_c_gen", targetGen);
        stub.putExtra("_c_target_slot", targetSlot);
        stub.putExtra("_c_target_proc", targetProc);
        stub.putExtra("_c_target_gen", targetGen);
        stub.putExtra("_c_target_pid", targetPid);
        if (targetDigest != null) {
            stub.putExtra("_c_target_digest", targetDigest);
        }
        return stub;
    }

    private String requireActivityStub(ActivityInfo info, int slot, String process,
                                       int generation, int pid, String digest) {
        String physical = mRt.stubClassForSlot(info, slot, process, generation, pid, digest);
        // A rejected guest route must not fall through to a real installation of the same package.
        if (physical == null) throw new android.content.ActivityNotFoundException("Guest task route unavailable");
        return physical;
    }
}
