package com.elegy.container.guest;

import android.app.Activity;
import android.content.Context;
import android.content.pm.PackageManager;
import android.util.Log;

import com.elegy.container.proxy.LegacyStoragePermissions;

/** DEX 改写后的存储权限检查入口：只对 targetSdk<=32 客体翻译旧权限。 */
public final class GuestStorageBridge {

    private static final String TAG = "Container";

    private GuestStorageBridge() {
    }

    private static boolean translate(String permission) {
        GuestRuntime rt = GuestRuntime.get();
        if (rt == null || !LegacyStoragePermissions.isLegacy(permission)
                || !LegacyStoragePermissions.applies(rt)) {
            return false;
        }
        return true;
    }

    private static int mapped(Context ctx, String permission) {
        GuestRuntime rt = GuestRuntime.get();
        boolean granted = LegacyStoragePermissions.granted(ctx, permission);
        Log.i(TAG, "STORAGE_BRIDGE check pkg=" + (rt != null ? rt.pkg : "?")
                + " perm=" + permission + " granted=" + granted);
        return granted ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
    }

    public static int checkSelfPermission(Context ctx, String permission) {
        return translate(permission) ? mapped(ctx, permission) : ctx.checkSelfPermission(permission);
    }

    public static int checkCallingOrSelfPermission(Context ctx, String permission) {
        return translate(permission) ? mapped(ctx, permission)
                : ctx.checkCallingOrSelfPermission(permission);
    }

    public static int checkPermission(Context ctx, String permission, int pid, int uid) {
        return translate(permission) ? mapped(ctx, permission)
                : ctx.checkPermission(permission, pid, uid);
    }

    /**
     * 权限请求改写入口：旧存储权限的请求在宿主已持有媒体权限时直接按客体原始
     * 权限名回填结果，避免系统把事务交给 PermissionController 后因权限名不一致
     * 或已授予而无回调。
     */
    public static void requestPermissions(Activity activity, String[] permissions, int requestCode) {
        GuestRuntime rt = GuestRuntime.get();
        boolean legacy = false;
        if (permissions != null) {
            for (String p : permissions) {
                if (LegacyStoragePermissions.isLegacy(p)) {
                    legacy = true;
                    break;
                }
            }
        }
        if (!legacy || rt == null || !LegacyStoragePermissions.applies(rt)) {
            activity.requestPermissions(permissions, requestCode);
            return;
        }
        int[] results = new int[permissions.length];
        boolean allGranted = true;
        for (int i = 0; i < permissions.length; i++) {
            boolean granted = !LegacyStoragePermissions.isLegacy(permissions[i])
                    ? activity.checkSelfPermission(permissions[i])
                            == PackageManager.PERMISSION_GRANTED
                    : LegacyStoragePermissions.granted(activity, permissions[i]);
            results[i] = granted ? PackageManager.PERMISSION_GRANTED
                    : PackageManager.PERMISSION_DENIED;
            allGranted &= granted;
        }
        if (allGranted) {
            Log.i(TAG, "STORAGE_BRIDGE request pkg=" + rt.pkg + " synthetic=1 names="
                    + java.util.Arrays.toString(permissions));
            activity.onRequestPermissionsResult(requestCode, permissions, results);
            return;
        }
        String[] translated = new String[permissions.length + 2];
        int n = 0;
        for (String p : permissions) {
            if (LegacyStoragePermissions.isLegacy(p)) continue;
            translated[n++] = p;
        }
        translated[n++] = android.Manifest.permission.READ_MEDIA_IMAGES;
        translated[n++] = android.Manifest.permission.READ_MEDIA_VIDEO;
        Log.i(TAG, "STORAGE_BRIDGE request pkg=" + rt.pkg + " synthetic=0 names="
                + java.util.Arrays.toString(permissions));
        LegacyStoragePermissions.remember(permissions, java.util.Arrays.copyOf(translated, n));
        activity.requestPermissions(java.util.Arrays.copyOf(translated, n), requestCode);
    }

    /** 只有部分已授予时的翻译对照。 */
    public static void compatRequestPermissions(Activity activity, String[] permissions,
                                                int requestCode) {
        requestPermissions(activity, permissions, requestCode);
    }

    /** ContextCompat.checkSelfPermission(Context, String) 的改写入口。 */
    public static int contextCompatCheck(Context ctx, String permission) {
        return checkSelfPermission(ctx, permission);
    }

    public static int checkPermission(PackageManager pm, String permission, String pkg) {
        if (!translate(permission)) {
            return pm.checkPermission(permission, pkg);
        }
        GuestRuntime rt = GuestRuntime.get();
        Context ctx = rt != null ? rt.appContext : null;
        return ctx != null ? mapped(ctx, permission) : PackageManager.PERMISSION_DENIED;
    }
}
