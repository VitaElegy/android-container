package com.elegy.container.ui;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * Persistence & package metadata helper for user-added apps in the container space.
 * Supports 1-tap cloning from installed apps (preserving Split APKs) and local APK import.
 */
public final class SpaceAppStore {

    private static final String TAG = "ContainerUI";
    private static final String PREF = "container_space_ui";
    private static final String KEY_APPS = "space_apps_v1";

    public static final class SpaceApp {
        public final String pkg;
        public final String label;
        public final String apkPath;
        public final String[] splitPaths;
        public final boolean clonedFromInstalled;
        public final long addedAtMs;

        public SpaceApp(String pkg, String label, String apkPath, String[] splitPaths,
                        boolean clonedFromInstalled, long addedAtMs) {
            this.pkg = pkg;
            this.label = label;
            this.apkPath = apkPath;
            this.splitPaths = splitPaths == null ? new String[0] : splitPaths;
            this.clonedFromInstalled = clonedFromInstalled;
            this.addedAtMs = addedAtMs;
        }
    }

    public static final class InstalledCandidate {
        public final String pkg;
        public final String label;
        public final String apkPath;
        public final String[] splitPaths;
        public final boolean isWorkApp;

        public InstalledCandidate(String pkg, String label, String apkPath,
                                  String[] splitPaths, boolean isWorkApp) {
            this.pkg = pkg;
            this.label = label;
            this.apkPath = apkPath;
            this.splitPaths = splitPaths == null ? new String[0] : splitPaths;
            this.isWorkApp = isWorkApp;
        }
    }

    private SpaceAppStore() {
    }

    public static List<SpaceApp> loadAll(Context ctx) {
        SharedPreferences sp = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE);
        String raw = sp.getString(KEY_APPS, "[]");
        List<SpaceApp> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(raw);
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.getJSONObject(i);
                String pkg = o.optString("pkg", "");
                String label = o.optString("label", pkg);
                String apk = o.optString("apkPath", "");
                if (pkg.isEmpty() || apk.isEmpty()) continue;
                JSONArray sa = o.optJSONArray("splitPaths");
                String[] splits = new String[sa == null ? 0 : sa.length()];
                for (int j = 0; j < splits.length; j++) {
                    splits[j] = sa.optString(j, "");
                }
                out.add(new SpaceApp(
                        pkg, label, apk, splits,
                        o.optBoolean("cloned", true),
                        o.optLong("addedAt", 0L)));
            }
        } catch (Throwable t) {
            Log.w(TAG, "loadAll parse failed", t);
        }
        return out;
    }

    public static void saveAll(Context ctx, List<SpaceApp> apps) {
        JSONArray arr = new JSONArray();
        for (SpaceApp app : apps) {
            try {
                JSONObject o = new JSONObject();
                o.put("pkg", app.pkg);
                o.put("label", app.label);
                o.put("apkPath", app.apkPath);
                JSONArray sa = new JSONArray();
                for (String s : app.splitPaths) {
                    if (s != null && !s.isEmpty()) sa.put(s);
                }
                o.put("splitPaths", sa);
                o.put("cloned", app.clonedFromInstalled);
                o.put("addedAt", app.addedAtMs);
                arr.put(o);
            } catch (Throwable ignored) {
            }
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_APPS, arr.toString())
                .apply();
    }

    public static boolean addOrReplace(Context ctx, SpaceApp app) {
        List<SpaceApp> list = loadAll(ctx);
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).pkg.equals(app.pkg)) {
                list.set(i, app);
                saveAll(ctx, list);
                return false;
            }
        }
        list.add(app);
        saveAll(ctx, list);
        return true;
    }

    public static void remove(Context ctx, String pkg) {
        List<SpaceApp> list = loadAll(ctx);
        for (int i = list.size() - 1; i >= 0; i--) {
            if (list.get(i).pkg.equals(pkg)) {
                SpaceApp removed = list.remove(i);
                if (!removed.clonedFromInstalled && removed.apkPath != null) {
                    try {
                        File f = new File(removed.apkPath);
                        File imports = new File(ctx.getFilesDir(), "imported_apks");
                        if (f.getCanonicalPath().startsWith(imports.getCanonicalPath())) {
                            //noinspection ResultOfMethodCallIgnored
                            f.delete();
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        saveAll(ctx, list);
    }

    /** Refresh apk/split paths for cloned apps in case the host device updated the app. */
    public static SpaceApp resolveFreshPaths(Context ctx, SpaceApp app) {
        if (!app.clonedFromInstalled) {
            return app;
        }
        try {
            ApplicationInfo ai = ctx.getPackageManager().getApplicationInfo(app.pkg, 0);
            if (ai.sourceDir != null && new File(ai.sourceDir).canRead()) {
                return new SpaceApp(
                        app.pkg,
                        app.label,
                        ai.sourceDir,
                        ai.splitSourceDirs != null ? ai.splitSourceDirs : new String[0],
                        true,
                        app.addedAtMs);
            }
        } catch (Throwable ignored) {
        }
        return app;
    }

    /** List user-installed launchable apps on this device, prioritizing common enterprise/work apps. */
    public static List<InstalledCandidate> queryInstalledApps(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        String selfPkg = ctx.getPackageName();
        // getLaunchIntentForPackage checks INFO and LAUNCHER separately per package.
        // Query both categories once and coalesce apps with multiple launcher activities.
        LinkedHashMap<String, ApplicationInfo> installed = new LinkedHashMap<>();
        for (String category : new String[]{Intent.CATEGORY_INFO, Intent.CATEGORY_LAUNCHER}) {
            Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(category);
            for (ResolveInfo resolved : pm.queryIntentActivities(intent, 0)) {
                if (resolved.activityInfo == null) continue;
                ApplicationInfo ai = resolved.activityInfo.applicationInfo;
                if (ai != null) installed.putIfAbsent(ai.packageName, ai);
            }
        }
        List<InstalledCandidate> out = new ArrayList<>();
        for (ApplicationInfo ai : installed.values()) {
            if (Thread.currentThread().isInterrupted()) break;
            if (ai.packageName == null || ai.packageName.equals(selfPkg)) continue;
            if (ai.sourceDir == null || ai.sourceDir.isEmpty()) continue;
            boolean isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                    && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
            if (isSystem) continue;
            CharSequence lbl = pm.getApplicationLabel(ai);
            String label = lbl != null ? lbl.toString().trim() : ai.packageName;
            boolean work = isEnterpriseApp(ai.packageName);
            out.add(new InstalledCandidate(
                    ai.packageName,
                    label,
                    ai.sourceDir,
                    ai.splitSourceDirs != null ? ai.splitSourceDirs : new String[0],
                    work));
        }
        Collections.sort(out, new Comparator<InstalledCandidate>() {
            @Override
            public int compare(InstalledCandidate a, InstalledCandidate b) {
                if (a.isWorkApp != b.isWorkApp) return a.isWorkApp ? -1 : 1;
                return a.label.compareToIgnoreCase(b.label);
            }
        });
        return out;
    }

    private static boolean isEnterpriseApp(String pkg) {
        return pkg.equals("com.example.heavyapp")
                || pkg.equals("com.example.workapp")
                || pkg.equals("com.example.collabapp")
                || pkg.equals("com.example.socialapp")
                || pkg.startsWith("com.elegy.guestapp");
    }

    /** Import an external APK from a SAF content URI into app-private storage. */
    public static SpaceApp importFromUri(Context ctx, Uri uri, LongConsumer copiedBytes) throws Exception {
        File dir = new File(ctx.getFilesDir(), "imported_apks");
        if (!dir.exists() && !dir.mkdirs()) {
            throw new IllegalStateException("无法创建导入目录");
        }
        File tmp = File.createTempFile("import_", ".apk", dir);
        try {
            return copyAndImport(ctx, uri, tmp, copiedBytes);
        } finally {
            if (tmp.exists() && !tmp.delete()) Log.w(TAG, "IMPORT_TEMP_CLEANUP_FAILED");
        }
    }

    private static SpaceApp copyAndImport(Context ctx, Uri uri, File tmp, LongConsumer copiedBytes)
            throws Exception {
        try (InputStream in = ctx.getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(tmp)) {
            if (in == null) {
                throw new IllegalArgumentException("无法读取所选文件");
            }
            byte[] buf = new byte[65536];
            long written = 0;
            long lastUpdate = android.os.SystemClock.elapsedRealtime();
            for (int n; (n = in.read(buf)) != -1;) {
                if (Thread.currentThread().isInterrupted()) throw new java.io.InterruptedIOException();
                out.write(buf, 0, n);
                written += n;
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - lastUpdate >= 500) {
                    copiedBytes.accept(written);
                    lastUpdate = now;
                }
            }
        }
        PackageManager pm = ctx.getPackageManager();
        PackageInfo pi = pm.getPackageArchiveInfo(tmp.getAbsolutePath(), 0);
        if (pi == null || pi.packageName == null || pi.packageName.isEmpty()) {
            throw new IllegalArgumentException("所选文件不是有效的 Android APK");
        }
        String pkg = pi.packageName;
        String label = pkg;
        if (pi.applicationInfo != null) {
            pi.applicationInfo.sourceDir = tmp.getAbsolutePath();
            pi.applicationInfo.publicSourceDir = tmp.getAbsolutePath();
            CharSequence l = pi.applicationInfo.loadLabel(pm);
            if (l != null && l.length() > 0) {
                label = l.toString().trim();
            }
        }
        File dest = new File(tmp.getParentFile(), pkg + ".apk");
        java.nio.file.Files.move(tmp.toPath(), dest.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        return new SpaceApp(pkg, label, dest.getAbsolutePath(), new String[0],
                false, System.currentTimeMillis());
    }

    /** Load a crisp squircle-masked app icon bitmap for a SpaceApp or installed package. */
    static Bitmap loadSquircleIcon(Context ctx, String pkg, String apkPath, int sizePx) {
        PackageManager pm = ctx.getPackageManager();
        Drawable raw = null;
        try {
            raw = pm.getApplicationIcon(pkg);
        } catch (Throwable ignored) {
        }
        if (raw == null && apkPath != null && new File(apkPath).canRead()) {
            try {
                PackageInfo pi = pm.getPackageArchiveInfo(apkPath, 0);
                if (pi != null && pi.applicationInfo != null) {
                    pi.applicationInfo.sourceDir = apkPath;
                    pi.applicationInfo.publicSourceDir = apkPath;
                    raw = pi.applicationInfo.loadIcon(pm);
                }
            } catch (Throwable ignored) {
            }
        }
        Bitmap out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(out);
        Path clip = new Path();
        float r = sizePx * 0.225f;
        clip.addRoundRect(new RectF(0, 0, sizePx, sizePx), r, r, Path.Direction.CW);
        canvas.clipPath(clip);
        if (raw != null) {
            raw.setBounds(0, 0, sizePx, sizePx);
            raw.draw(canvas);
        } else {
            UiTokens t = UiTokens.of(ctx);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
            p.setColor(t.accentSubtle);
            canvas.drawRect(0, 0, sizePx, sizePx, p);
            p.setColor(t.accent);
            p.setTextSize(sizePx * 0.42f);
            p.setTextAlign(Paint.Align.CENTER);
            Paint.FontMetrics fm = p.getFontMetrics();
            String ch = pkg != null && !pkg.isEmpty()
                    ? pkg.substring(pkg.lastIndexOf('.') + 1, Math.min(pkg.length(), pkg.lastIndexOf('.') + 2)).toUpperCase()
                    : "A";
            canvas.drawText(ch, sizePx / 2f, sizePx / 2f - (fm.ascent + fm.descent) / 2f, p);
        }
        return out;
    }
}
