package com.elegy.container.proxy;

import android.Manifest;
import android.app.Activity;
import android.app.AppOpsManager;
import android.app.SyncNotedAppOp;
import android.content.AttributionSource;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Process;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.guest.GuestRuntime;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.LinkedHashSet;

/** Legacy guest view of scoped storage. The kernel and MediaProvider still enforce host access. */
public final class LegacyStoragePermissions {
    private static final String READ = Manifest.permission.READ_EXTERNAL_STORAGE;
    private static final String WRITE = Manifest.permission.WRITE_EXTERNAL_STORAGE;
    private static final String IMAGES = Manifest.permission.READ_MEDIA_IMAGES;
    private static final String SELECTED = Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED;
    private static final String ACTION = "android.content.pm.action.REQUEST_PERMISSIONS";
    private static final String NAMES = "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES";
    private static final String RESULTS = "android.content.pm.extra.REQUEST_PERMISSIONS_RESULTS";
    private static final String WHO = "@android:requestPermissions:";
    private static final String MARKER = "#container-storage#";

    private LegacyStoragePermissions() {}

    public static boolean isLegacy(String permission) {
        return READ.equals(permission) || WRITE.equals(permission);
    }

    public static boolean applies(GuestRuntime rt) {
        return rt != null && rt.pi != null && rt.pi.applicationInfo != null
                && rt.pi.applicationInfo.targetSdkVersion <= 32;
    }

    private static boolean declared(GuestRuntime rt, String permission) {
        return rt.pi.requestedPermissions != null
                && Arrays.asList(rt.pi.requestedPermissions).contains(permission);
    }

    private static boolean canRead(Context ctx) {
        if (Build.VERSION.SDK_INT < 33) return ctx.checkSelfPermission(READ) == PackageManager.PERMISSION_GRANTED;
        return ctx.checkSelfPermission(IMAGES) == PackageManager.PERMISSION_GRANTED
                || (Build.VERSION.SDK_INT >= 34 && ctx.checkSelfPermission(SELECTED) == PackageManager.PERMISSION_GRANTED);
    }

    static boolean granted(GuestRuntime rt, String permission) {
        return declared(rt, permission) && (WRITE.equals(permission)
                || (READ.equals(permission) && canRead(rt.appContext)));
    }

    static int check(GuestRuntime rt, String permission) {
        return granted(rt, permission) ? PackageManager.PERMISSION_GRANTED
                : PackageManager.PERMISSION_DENIED;
    }

    static final Object UNHANDLED = new Object();
    private static volatile int sOpRead = -2;
    private static volatile int sOpWrite = -2;

    private static int resolveOp(String opStr, int fallback) {
        try {
            Object v = HiddenApi.callStatic("android.app.AppOpsManager", "strOpToOp",
                    new Class<?>[]{String.class}, opStr);
            if (v instanceof Integer code && code >= 0) return code;
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static int opRead() {
        int v = sOpRead;
        if (v == -2) {
            v = resolveOp(AppOpsManager.OPSTR_READ_EXTERNAL_STORAGE, 59);
            sOpRead = v;
        }
        return v;
    }

    private static int opWrite() {
        int v = sOpWrite;
        if (v == -2) {
            v = resolveOp(AppOpsManager.OPSTR_WRITE_EXTERNAL_STORAGE, 60);
            sOpWrite = v;
        }
        return v;
    }

    private static SyncNotedAppOp makeSyncNoted(int mode, int opCode, String attributionTag, String pkg) {
        try {
            return SyncNotedAppOp.class
                    .getConstructor(int.class, int.class, String.class, String.class)
                    .newInstance(mode, opCode, attributionTag, pkg);
        } catch (Throwable ignored) {
            return new SyncNotedAppOp(opCode, attributionTag);
        }
    }

    /**
     * Translates legacy storage AppOps checks/notes (OP_READ_EXTERNAL_STORAGE /
     * OP_WRITE_EXTERNAL_STORAGE) for targetSdk<=32 guests on API 31–36.
     * Covers obfuscated PermissionChecker and direct AppOpsManager calls.
     */
    static Object appOpResult(GuestRuntime rt, Method method, Object[] args) {
        if (!applies(rt) || args == null || args.length < 2) return UNHANDLED;
        String name = method.getName();
        int opIdx;
        boolean selfUid;
        String tag = null;
        switch (name) {
            case "checkOperation", "checkOperationRaw", "checkOperationForDevice",
                 "checkOperationRawForDevice" -> {
                opIdx = 0;
                selfUid = Integer.valueOf(Process.myUid()).equals(args[1]);
            }
            case "noteOperation", "noteOperationForDevice" -> {
                opIdx = 0;
                selfUid = Integer.valueOf(Process.myUid()).equals(args[1]);
                if (args.length > 3 && args[3] instanceof String s) tag = s;
            }
            case "noteProxyOperation", "noteProxyOperationForDevice" -> {
                opIdx = 0;
                if (args[1] instanceof AttributionSource src) {
                    selfUid = src.getUid() == Process.myUid();
                    tag = src.getAttributionTag();
                } else {
                    selfUid = false;
                }
            }
            case "startOperation", "startOperationForDevice" -> {
                if (args.length < 3) return UNHANDLED;
                opIdx = 1;
                selfUid = Integer.valueOf(Process.myUid()).equals(args[2]);
                if (args.length > 4 && args[4] instanceof String s) tag = s;
            }
            default -> { return UNHANDLED; }
        }
        if (!selfUid || !(args[opIdx] instanceof Integer code)) return UNHANDLED;
        String perm = null;
        if (Build.VERSION.SDK_INT >= 33 && code == opRead()) {
            perm = READ;
        } else if (code == opWrite()) {
            perm = WRITE;
        }
        if (perm == null) return UNHANDLED;
        int mode = granted(rt, perm) ? AppOpsManager.MODE_ALLOWED : AppOpsManager.MODE_IGNORED;
        Class<?> ret = method.getReturnType();
        if (ret == int.class) return mode;
        if (ret == SyncNotedAppOp.class) return makeSyncNoted(mode, code, tag, rt.hostPkg);
        return UNHANDLED;
    }

    // ContextImpl -> PermissionManager -> IActivityManager. On S/Sv2 READ is a real
    // host permission, so never map it recursively through canRead().
    static boolean mapUidCheck(GuestRuntime rt, String permission, int uid) {
        return uid == Process.myUid() && applies(rt)
                && (WRITE.equals(permission) || (Build.VERSION.SDK_INT >= 33 && READ.equals(permission)));
    }

    static void install(GuestRuntime rt) throws Exception {
        if (!applies(rt)) return;
        String thread = "android.app.ActivityThread";
        String descriptor = "android.permission.IPermissionManager";
        Object base = HiddenApi.callStatic(thread, "getPermissionManager", new Class<?>[0]);
        if (!(base instanceof IInterface service) || service.asBinder() == null) return;
        Object proxy = permissionService(rt, base);
        HiddenApi.setStaticField(thread, "sPermissionManager", proxy);
        // Per-context PermissionManager instances also acquire this service directly.
        ProxySupport.replaceCachedService("permissionmgr", service.asBinder(), proxy, descriptor);
        // Discard pre-bind host answers once. Keep normal system invalidation on grant/revoke.
        for (String field : new String[]{"sPermissionCache", "sPackageNamePermissionCache",
                "sPermissionRequestStateCache"}) {
            try {
                Object cache = HiddenApi.getStaticField("android.permission.PermissionManager", field);
                if (cache != null) HiddenApi.call(cache, null, "clear", new Class<?>[0]);
            } catch (NoSuchFieldException ignored) {
                // Request-state cache is new in Android 16.
            }
        }
    }

    static Object permissionService(GuestRuntime rt, Object base) throws ClassNotFoundException {
        return ProxySupport.newProxy("android.permission.IPermissionManager", (p, method, args) -> {
            if (args == null || args.length < 3 || !(args[1] instanceof String permission)
                    || !(args[args.length - 1] instanceof Integer last)) {
                return ProxySupport.invoke(base, method, args);
            }
            boolean guest = rt.pkg.equals(args[0]);
            switch (method.getName()) {
                case "checkPermission" -> {
                    // API 35+: package, permission, persistentDeviceId, userId.
                    if (guest && args.length == 4 && rt.isCurrentUser(last)) {
                        if (!declared(rt, permission)) return PackageManager.PERMISSION_DENIED;
                        if (isLegacy(permission)) return check(rt, permission);
                        args[0] = rt.hostPkg;
                    }
                }
                case "shouldShowRequestPermissionRationale" -> {
                    if (guest && rt.isCurrentUser(last)) {
                        if (isLegacy(permission)) {
                            if (!declared(rt, permission) || granted(rt, permission)) return false;
                            if (Build.VERSION.SDK_INT >= 33) args[1] = IMAGES;
                        }
                        args[0] = rt.hostPkg;
                    }
                }
                case "getPermissionRequestState" -> {
                    // Android 16 can complete Activity.requestPermissions before ATMS.
                    // ContextImpl passes the op package and a device ID (not a user ID).
                    if (args.length == 3 && (guest || rt.hostPkg.equals(args[0]))) {
                        if (isLegacy(permission)) {
                            if (!declared(rt, permission)) return 2; // denied, not requestable
                            return granted(rt, permission) ? 0 : 1; // granted / requestable
                        }
                        args[0] = rt.hostPkg;
                    }
                }
            }
            return ProxySupport.invoke(base, method, args);
        });
    }

    /** Returns true only when a local ActivityResult has already been scheduled. */
    static boolean request(GuestRuntime rt, Object[] args, int index) {
        Intent request = (Intent) args[index];
        if (!ACTION.equals(request.getAction()) || !applies(rt) || index + 4 >= args.length
                || !(args[index + 2] instanceof IBinder token)
                || !(args[index + 3] instanceof String who) || !who.startsWith(WHO)
                || !(args[index + 4] instanceof Integer code) || code < 0) return false;
        String[] original = request.getStringArrayExtra(NAMES);
        if (original == null || Arrays.stream(original).noneMatch(LegacyStoragePermissions::isLegacy)) {
            return false;
        }
        LinkedHashSet<String> sent = new LinkedHashSet<>();
        for (String name : original) {
            if (name == null || name.contains(",") || name.contains(MARKER)) return false;
            if (!isLegacy(name)) {
                sent.add(name);
            } else if (READ.equals(name) && declared(rt, READ) && !canRead(rt.appContext)) {
                sent.add(Build.VERSION.SDK_INT >= 33 ? IMAGES : READ);
                if (Build.VERSION.SDK_INT >= 33) sent.add(Manifest.permission.READ_MEDIA_VIDEO);
                if (Build.VERSION.SDK_INT >= 34) sent.add(SELECTED);
            }
        }
        if (sent.isEmpty()) {
            Intent data = new Intent(request);
            fill(rt, data, original, new String[0], new int[0]);
            try {
                Object thread = HiddenApi.callStatic("android.app.ActivityThread",
                        "currentActivityThread", new Class<?>[0]);
                if (thread == null) return false;
                HiddenApi.call(thread, null, "sendActivityResult", new Class<?>[]{
                        IBinder.class, String.class, int.class, int.class, Intent.class},
                        token, who, code, Activity.RESULT_OK, data);
                return true;
            } catch (Exception | LinkageError e) {
                Log.w("Container", "Local permission result unavailable", e);
                sent.addAll(Arrays.asList(original));
            }
        }
        // ATMS returns resultWho verbatim to this token/requestCode, even after relaunch.
        // Carry the original order with the result itself, avoiding a process-local FIFO.
        args[index + 3] = who + MARKER + String.join(",", original);
        args[index] = new Intent(request).putExtra(NAMES, sent.toArray(new String[0]));
        return false;
    }

    public static void restore(GuestRuntime rt, Object result) throws Exception {
        if (result == null || !applies(rt)
                || !(HiddenApi.getField(result, "mResultWho") instanceof String who)
                || !who.startsWith(WHO)) return;
        int marker = who.indexOf(MARKER, WHO.length());
        if (marker < 0) return;
        HiddenApi.setField(result, "mResultWho", who.substring(0, marker));
        if (!(HiddenApi.getField(result, "mData") instanceof Intent data)) return;
        String[] names = data.getStringArrayExtra(NAMES);
        int[] results = data.getIntArrayExtra(RESULTS);
        if (names == null || results == null || names.length == 0 || names.length != results.length) {
            data.putExtra(NAMES, new String[0]).putExtra(RESULTS, new int[0]);
            return;
        }
        fill(rt, data, who.substring(marker + MARKER.length()).split(",", -1), names, results);
    }

    private static void fill(GuestRuntime rt, Intent data, String[] original, String[] names,
                             int[] results) {
        int[] out = new int[original.length];
        java.util.List<String> returned = Arrays.asList(names);
        for (int i = 0; i < original.length; i++) {
            String name = original[i];
            int index = returned.indexOf(name);
            out[i] = isLegacy(name) ? check(rt, name)
                    : index < 0 ? PackageManager.PERMISSION_DENIED : results[index];
        }
        data.putExtra(NAMES, original).putExtra(RESULTS, out);
    }
}
