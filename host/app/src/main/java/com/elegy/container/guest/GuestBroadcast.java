package com.elegy.container.guest;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.manifest.BinaryManifest;

/**
 * 把客体 manifest 里的静态 receiver 过滤网注册到宿主进程，
 * 收到广播后回投客体 BroadcastReceiver 实例（静态广播的受控分发）。
 */
public final class GuestBroadcast {

    private static final String TAG = "Container";
    private static final java.util.List<Reg> REGS = new java.util.ArrayList<>();

    private static final class Reg {
        GuestRuntime rt;
        BroadcastReceiver receiver;
        IntentFilter filter;
        String component;
        String permission;
        boolean exported;
        boolean hasFilter;
    }

    private GuestBroadcast() {
    }

    public static boolean isPrivateTarget(GuestRuntime rt, Intent intent) {
        if (rt.manifest == null
                || (intent.getPackage() != null && !rt.pkg.equals(intent.getPackage()))
                || (intent.getComponent() != null && !rt.pkg.equals(intent.getComponent().getPackageName()))) {
            return false;
        }
        if (intent.getComponent() != null) {
            for (BinaryManifest.Component c : rt.manifest.ofType("receiver")) {
                if (c.name.equals(intent.getComponent().getClassName())) {
                    return true;
                }
            }
            return false;
        }
        String action = intent.getAction();
        if (action != null) {
            for (BinaryManifest.Component c : rt.manifest.ofType("receiver")) {
                for (BinaryManifest.Filter f : c.filters) {
                    if (f.actions.contains(action)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** 仅在本进程内路由，不向系统注册 receiver，外部 App 无法触达。 */
    public static boolean dispatchLocal(GuestRuntime rt, Intent intent) {
        // 只接受本容器代理写入的可信发送方身份；外部 App 不经过该入口。
        final String senderPkg = intent.getStringExtra("_c_sender_pkg");
        final String senderToken = intent.getStringExtra("_c_sender_token");
        final boolean samePkgSender = rt.pkg.equals(senderPkg)
                && rt.senderToken != null && rt.senderToken.equals(senderToken);
        if (senderPkg == null || senderToken == null) {
            Log.w("Container", "GUEST_BROADCAST_DENY reason=missing_sender action="
                    + intent.getAction());
            return true;
        }
        final java.util.List<Reg> hit = new java.util.ArrayList<>();
        final java.util.Set<String> delivered = new java.util.HashSet<>();
        boolean handled = false;
        synchronized (REGS) {
            for (Reg r : REGS) {
                if (r.rt != rt) {
                    continue;
                }
                if (intent.getComponent() != null
                        && (!intent.getComponent().getPackageName().equals(rt.pkg)
                        || !intent.getComponent().getClassName().equals(r.component))) {
                    continue;
                }
                if (delivered.contains(r.component)) {
                    continue;
                }
                if (intent.getComponent() != null) {
                    // 显式组件直达：不再被 filter 拒绝
                } else if (r.hasFilter) {
                    if (r.filter.match(rt.appContext.getContentResolver(), intent,
                            false, "Container") < 0) {
                        continue;
                    }
                } else {
                    continue;
                }
                // exported 必须在包过滤之前判定，不能被“包名等于客体”提前覆盖。
                if (!r.exported && !samePkgSender) {
                    Log.w("Container", "GUEST_BROADCAST_DENY reason=not_exported component="
                            + r.component + " sender=" + senderPkg);
                    continue;
                }
                if (intent.getPackage() != null && !intent.getPackage().equals(rt.pkg)) {
                    continue;
                }
                if (r.permission != null) {
                    // manifest 声明只是前提；还必须核验该权限在容器实际授权模型中
                    // 确实已授予（宿主进程/宿主包的实际 grant），不能仅凭 uses-permission。
                    boolean declared = samePkgSender && rt.manifest != null
                            && rt.manifest.usesPermissions.contains(r.permission);
                    boolean granted = declared && permissionActuallyGranted(rt, r.permission);
                    if (!granted) {
                        Log.w("Container", "GUEST_BROADCAST_DENY reason=permission component="
                                + r.component + " permission=" + r.permission
                                + " declared=" + declared + " sender=" + senderPkg);
                        handled = true;
                        continue;
                    }
                }
                if (!rt.components.enabled(r.component)) continue;
                hit.add(r);
                delivered.add(r.component);
                handled = true;
            }
        }
        if (hit.isEmpty()) {
            return handled;
        }
        android.os.Handler h = new android.os.Handler(
                android.os.Looper.getMainLooper());
        h.post(() -> {
            for (Reg r : hit) {
                try {
                    Intent copy = new Intent(intent);
                    copy.removeExtra("_c_sender_pkg");
                    copy.removeExtra("_c_sender_token");
                    Log.i("Container", "GUEST_BROADCAST dispatch self=" + rt.pkg
                            + " send_id=" + intent.getStringExtra("send_id"));
                    copy.setExtrasClassLoader(rt.cl);
                    deliverLocal(rt, r.receiver, copy);
                } catch (Throwable t) {
                    Log.e("Container", "GUEST_BROADCAST_FAIL", t);
                }
            }
        });
        return true;
    }

    /** Local unordered delivery has no corresponding AMS broadcast record to acknowledge. */
    static void deliverLocal(GuestRuntime rt, BroadcastReceiver receiver, Intent intent) throws Exception {
        Class<BroadcastReceiver.PendingResult> type = BroadcastReceiver.PendingResult.class;
        BroadcastReceiver.PendingResult result = type.getConstructor(int.class, String.class,
                android.os.Bundle.class, int.class, boolean.class, boolean.class,
                android.os.IBinder.class, int.class, int.class).newInstance(
                        0, null, null, 2 /* TYPE_UNREGISTERED */, false, false, null,
                        rt.userId, intent.getFlags());
        HiddenApi.call(receiver, null, "setPendingResult", new Class<?>[]{type}, result);
        try {
            receiver.onReceive(rt.appContext, intent);
        } finally {
            // goAsync() detaches the result and transfers ownership to the guest.
            if (receiver.goAsync() != null) result.finish();
        }
    }

    /** 容器按客体包维护的实际授权表：只记录容器真正授予该客体的权限。 */
    private static final java.util.Map<String, java.util.Set<String>> GRANTS =
            new java.util.HashMap<>();

    /** 装载时按容器策略生成本包授权集合（与宿主 grant 完全解耦）。 */
    private static void buildGrants(GuestRuntime rt) {
        java.util.Set<String> granted = new java.util.HashSet<>();
        java.util.List<String> denied = new java.util.ArrayList<>();
        android.content.pm.PackageManager pm = rt.appContext.getPackageManager();
        if (rt.manifest != null) {
            for (String p : rt.manifest.usesPermissions) {
                if (containerGrants(pm, p)) {
                    granted.add(p);
                } else {
                    denied.add(p);
                }
            }
        }
        synchronized (GRANTS) {
            GRANTS.put(rt.pkg, granted);
        }
        Log.i("Container", "GUEST_PERMS pkg=" + rt.pkg + " granted=" + granted
                + " denied=" + denied);
    }

    /** 容器授权策略：只授予系统定义为 normal 的权限；dangerous/signature/自定义一律不授予。 */
    private static boolean containerGrants(android.content.pm.PackageManager pm,
                                           String permission) {
        try {
            android.content.pm.PermissionInfo pi = pm.getPermissionInfo(permission, 0);
            int level = pi.protectionLevel
                    & android.content.pm.PermissionInfo.PROTECTION_MASK_BASE;
            return level == android.content.pm.PermissionInfo.PROTECTION_NORMAL;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 实际授权：只认容器授权表，绝不用宿主 checkSelfPermission/checkPermission 代替客体授权。 */
    private static boolean permissionActuallyGranted(GuestRuntime rt, String permission) {
        synchronized (GRANTS) {
            java.util.Set<String> set = GRANTS.get(rt.pkg);
            return set != null && set.contains(permission);
        }
    }

    public static int install(GuestRuntime rt) {
        buildGrants(rt);
        if (rt.manifest == null) {
            return 0;
        }
        int count = 0;
        int skipped = 0;
        for (BinaryManifest.Component c : rt.manifest.ofType("receiver")) {
            String resolved = c.process == null || c.process.isEmpty() ? rt.pkg
                    : (c.process.startsWith(":") ? rt.pkg + c.process : c.process);
            if (rt.ai.processName != null && !rt.ai.processName.equals(resolved)) {
                skipped++;
                continue;
            }
            if (c.filters.isEmpty()) {
                try {
                    Reg reg = new Reg();
                    reg.rt = rt;
                    reg.receiver = (BroadcastReceiver)
                            Class.forName(c.name, true, rt.cl).newInstance();
                    reg.filter = new IntentFilter();
                    reg.component = c.name;
                    reg.permission = c.permission;
                    reg.exported = c.exported;
                    reg.hasFilter = false;
                    synchronized (REGS) {
                        REGS.add(reg);
                    }
                    count++;
                } catch (ClassNotFoundException | NoClassDefFoundError missing) {
                    Log.i(TAG, "GUEST_BROADCAST skip missing class=" + c.name);
                } catch (Throwable t) {
                    Log.w("Container", "GUEST_BROADCAST explicit register failed", t);
                }
                continue;
            }
            for (BinaryManifest.Filter f : c.filters) {
                IntentFilter filter = toFilter(f);
                if (filter.countActions() == 0) {
                    continue;
                }
                try {
                    BroadcastReceiver guest = (BroadcastReceiver)
                            Class.forName(c.name, true, rt.cl).newInstance();
                    final Reg reg = new Reg();
                    reg.rt = rt;
                    reg.receiver = guest;
                    reg.filter = filter;
                    reg.component = c.name;
                    reg.permission = c.permission;
                    reg.exported = c.exported;
                    reg.hasFilter = true;
                    synchronized (REGS) {
                        REGS.add(reg);
                    }
                    count++;
                    Log.i("Container", "GUEST_BROADCAST registered " + c.name
                            + " filter=" + f.actions);
                } catch (ClassNotFoundException | NoClassDefFoundError missing) {
                    Log.i(TAG, "GUEST_BROADCAST skip missing class=" + c.name);
                    break; // The remaining filters still need the same receiver class.
                } catch (Throwable t) {
                    Log.w("Container", "GUEST_BROADCAST register failed " + c.name, t);
                }
            }
        }
        return count;
    }

    private static IntentFilter toFilter(BinaryManifest.Filter f) {
        IntentFilter filter = new IntentFilter();
        for (String a : f.actions) {
            filter.addAction(a);
        }
        for (String c : f.categories) {
            filter.addCategory(c);
        }
        for (BinaryManifest.Data d : f.data) {
            if (d.scheme != null) {
                filter.addDataScheme(d.scheme);
            }
            if (d.host != null) {
                filter.addDataAuthority(d.host, d.port);
            }
            if (d.path != null) {
                filter.addDataPath(d.path, android.os.PatternMatcher.PATTERN_LITERAL);
            }
            if (d.pathPrefix != null) {
                filter.addDataPath(d.pathPrefix, android.os.PatternMatcher.PATTERN_PREFIX);
            }
            if (d.pathPattern != null) {
                try {
                    filter.addDataPath(d.pathPattern,
                            android.os.PatternMatcher.PATTERN_SIMPLE_GLOB);
                } catch (Throwable ignored) {
                }
            }
            if (d.mimeType != null) {
                try {
                    filter.addDataType(d.mimeType);
                } catch (Throwable ignored) {
                }
            }
        }
        return filter;
    }

    /** Full filter matching for a new private PendingIntent route, not the legacy send gate. */
    public static boolean matchesFilter(GuestRuntime rt, BinaryManifest.Filter f, Intent intent) {
        return toFilter(f).match(rt.appContext.getContentResolver(), intent,
                true, "Container") >= 0;
    }
}
