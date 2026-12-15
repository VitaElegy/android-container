package com.elegy.container.proxy;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;

import com.elegy.container.guest.GuestRuntime;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * targetSdk<=32 客体的旧存储权限翻译。API 33+ 上系统不再授予
 * READ/WRITE_EXTERNAL_STORAGE，而客体仍会请求/检查它们：
 *  - 请求：换成宿主可授予的 READ_MEDIA_*；
 *  - 检查：宿主持有任一媒体权限即视为 READ 已授予；Scoped Storage 下
 *    MediaStore 写入不需要 WRITE，因此对旧客体视为已授予；
 *  - 结果：按客体原始权限名还原 GRANT/DENIED。
 */
public final class LegacyStoragePermissions {

    public static final String READ = Manifest.permission.READ_EXTERNAL_STORAGE;
    public static final String WRITE = Manifest.permission.WRITE_EXTERNAL_STORAGE;
    private static final String ACTION_REQUEST =
            "android.content.pm.action.REQUEST_PERMISSIONS";
    private static final String EXTRA_NAMES =
            "android.content.pm.extra.REQUEST_PERMISSIONS_NAMES";
    private static final String EXTRA_OLD_NAMES = "android.intent.extra.PERMISSIONS";

    private static final String[] MEDIA_READ = {
            Manifest.permission.READ_MEDIA_IMAGES,
            Manifest.permission.READ_MEDIA_VIDEO,
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
    };

    private static final class Pending {
        final String pkg;
        final String[] original;
        final String[] sent;

        Pending(String pkg, String[] original, String[] sent) {
            this.pkg = pkg;
            this.original = original;
            this.sent = sent;
        }
    }

    private static final java.util.ArrayDeque<Pending> sPending = new java.util.ArrayDeque<>();
    private static final int MAX_PENDING = 8;

    private LegacyStoragePermissions() {
    }

    public static boolean isLegacy(String permission) {
        return READ.equals(permission) || WRITE.equals(permission);
    }

    public static boolean applies(GuestRuntime rt) {
        return rt != null && rt.pi != null && rt.pi.applicationInfo != null
                && rt.pi.applicationInfo.targetSdkVersion <= 32;
    }

    /** 宿主实际持有的媒体读权限。 */
    public static boolean hasMediaRead(Context ctx) {
        for (String p : MEDIA_READ) {
            if (ctx.checkPermission(p, android.os.Process.myPid(),
                    android.os.Process.myUid()) == PackageManager.PERMISSION_GRANTED) {
                return true;
            }
        }
        return false;
    }

    public static boolean granted(Context ctx, String permission) {
        if (READ.equals(permission)) return hasMediaRead(ctx);
        if (WRITE.equals(permission)) {
            // API 29+ Scoped Storage：写 MediaStore 不再需要该权限。
            return Build.VERSION.SDK_INT >= 29 || hasMediaRead(ctx);
        }
        return false;
    }

    /** 记录一次请求的原始/翻译对照（供结果回传时还原）。 */
    public static void remember(String[] original, String[] sent) {
        GuestRuntime rt = GuestRuntime.get();
        synchronized (sPending) {
            Pending p = new Pending(rt != null ? rt.pkg : "?", original.clone(), sent.clone());
            sPending.addLast(p);
            while (sPending.size() > MAX_PENDING) sPending.removeFirst();
        }
    }

    /** 改写发给 PermissionController 的权限列表，返回是否发生变化。 */
    public static boolean rewriteRequest(Intent intent) {
        if (intent == null || !ACTION_REQUEST.equals(intent.getAction())) return false;
        String[] names = intent.getStringArrayExtra(EXTRA_NAMES);
        if (names == null) names = intent.getStringArrayExtra(EXTRA_OLD_NAMES);
        if (names == null) return false;
        boolean legacy = false;
        for (String n : names) legacy |= isLegacy(n);
        if (!legacy) return false;
        GuestRuntime rt = GuestRuntime.get();
        if (!applies(rt)) return false;

        List<String> sent = new ArrayList<>();
        boolean wantRead = false;
        for (String n : names) {
            if (READ.equals(n)) {
                wantRead = true;
            } else if (WRITE.equals(n)) {
                wantRead = true; // 写相册同样依赖媒体读权限展示/选择
            } else if (!sent.contains(n)) {
                sent.add(n);
            }
        }
        if (wantRead) {
            if (!sent.contains(Manifest.permission.READ_MEDIA_IMAGES)) {
                sent.add(Manifest.permission.READ_MEDIA_IMAGES);
            }
            if (!sent.contains(Manifest.permission.READ_MEDIA_VIDEO)) {
                sent.add(Manifest.permission.READ_MEDIA_VIDEO);
            }
        }
        String[] translated = sent.toArray(new String[0]);
        synchronized (sPending) {
            sPending.removeIf(old -> old.pkg.equals(rt.pkg) && java.util.Arrays.equals(old.sent, translated));
            Pending p = new Pending(rt.pkg, names.clone(), translated);
            sPending.addLast(p);
            while (sPending.size() > MAX_PENDING) sPending.removeFirst();
        }
        intent.putExtra(EXTRA_NAMES, translated);
        intent.removeExtra(EXTRA_OLD_NAMES);
        return true;
    }

    /** 处理器入口：按发送的权限集合找回原始权限名并映射结果；无映射返回 null。 */
    public static Bundle restore(String[] names, int[] results) {
        if (names == null || results == null) return null;
        GuestRuntime rt = GuestRuntime.get();
        Pending match = null;
        synchronized (sPending) {
            for (Pending p : sPending) {
                if (rt != null && !p.pkg.equals(rt.pkg)) continue;
                if (p.sent.length != names.length) continue;
                boolean same = true;
                for (String n : names) {
                    boolean found = false;
                    for (String s : p.sent) found |= s.equals(n);
                    same &= found;
                }
                if (same) match = p;
            }
            if (match != null) sPending.remove(match);
        }
        if (match == null) return null;
        boolean anyGranted = false;
        for (int r : results) anyGranted |= r == PackageManager.PERMISSION_GRANTED;
        int[] out = new int[match.original.length];
        for (int i = 0; i < match.original.length; i++) {
            out[i] = anyGranted ? PackageManager.PERMISSION_GRANTED
                    : PackageManager.PERMISSION_DENIED;
        }
        Bundle b = new Bundle();
        b.putStringArray("permissions", match.original);
        b.putIntArray("results", out);
        return b;
    }
}
