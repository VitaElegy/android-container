package com.elegy.container.diag;

import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Process;
import android.system.Os;
import android.system.OsConstants;
import android.util.Log;
import com.elegy.container.BuildConfig;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.UUID;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

public final class DiagRecorder {
    private static final ArrayDeque<DiagBreadcrumb> steps = new ArrayDeque<>();
    private static final LinkedHashMap<String, String> proxies = new LinkedHashMap<>();
    private static volatile String process = "";
    private static String guestPkg = "", guestVersion = "";
    private static int guestSlot = -1, guestGeneration = -1, targetSdk = -1;
    private static long versionCode = -1;
    private static boolean installed;
    private static final java.util.concurrent.ScheduledExecutorService deaths =
            java.util.concurrent.Executors.newScheduledThreadPool(2, r -> new Thread(r, "diag-slot-exit"));

    private DiagRecorder() {}

    public static synchronized void guest(String pkg, int slot, int generation, PackageInfo pi) {
        if (!guestPkg.equals(pkg) || guestGeneration != generation || guestSlot != slot) {
            if (guestSlot >= 0) steps.clear();
            proxies.clear();
            versionCode = -1;
            targetSdk = -1;
            guestVersion = "";
        }
        guestPkg = pkg == null ? "" : pkg;
        guestSlot = slot;
        guestGeneration = generation;
        if (pi != null) {
            guestVersion = pi.versionName;
            versionCode = pi.getLongVersionCode();
            targetSdk = pi.applicationInfo == null ? -1 : pi.applicationInfo.targetSdkVersion;
        }
    }

    public static synchronized void step(DiagStage stage, String event, String detail, boolean ok) {
        if (steps.size() == 80) steps.removeFirst();
        steps.addLast(new DiagBreadcrumb(System.currentTimeMillis(), process, stage, event, detail, ok));
    }

    public static String describe(Throwable error) {
        Throwable root = rootCause(error);
        return root == error ? error.toString() : error + " · " + root;
    }

    private static Throwable rootCause(Throwable failure) {
        Throwable root = failure;
        IdentityHashMap<Throwable, Boolean> seen = new IdentityHashMap<>();
        while (root.getCause() != null && seen.put(root, true) == null) root = root.getCause();
        return root;
    }

    public static synchronized void beginProxyInstall() {
        proxies.clear();
    }

    public static synchronized void recordProxyFailureIfAbsent(String name, String detail) {
        if (!proxies.containsKey(name)) recordProxyStatus(name, false, detail);
    }

    public static synchronized void recordProxyStatus(String name, boolean ok, String error) {
        String status = ok ? "OK" : DiagRedactor.scrub(error);
        proxies.put(name, status);
        step(DiagStage.PROXY_INSTALL, name, status, ok);
    }

    private static final class DiagUncaughtHandler implements Thread.UncaughtExceptionHandler {
        private final Context ctx;
        private final Thread.UncaughtExceptionHandler previous;

        DiagUncaughtHandler(Context ctx, Thread.UncaughtExceptionHandler previous) {
            Context app = ctx != null ? ctx.getApplicationContext() : null;
            this.ctx = app != null ? app : ctx;
            this.previous = previous;
        }

        @Override
        public void uncaughtException(Thread thread, Throwable error) {
            try {
                capture(ctx, DiagStage.RUNTIME_CRASH, "RUNTIME_CRASH", error, null, -1, -1, Process.myPid());
            } finally {
                if (previous != null) previous.uncaughtException(thread, error);
                else {
                    Process.killProcess(Process.myPid());
                    System.exit(10);
                }
            }
        }
    }

    public static synchronized void installUncaughtExceptionHandler(Context ctx, String processName) {
        process = processName;
        if (installed) {
            ensureUncaughtHandlerOnTop(ctx);
            return;
        }
        Thread.UncaughtExceptionHandler previous = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new DiagUncaughtHandler(ctx, previous));
        installed = true;
    }

    /**
     * 客体 SDK（如第三方客体应用 CrashRecoverySDK / Bugly）常在 Application.onCreate 中覆盖全局未捕获异常处理器并直接 System.exit(1)。
     * 在客体初始化后重新置顶本处理器，确保先落盘完整 Java 异常堆栈，再交回客体处理器。
     */
    public static synchronized void ensureUncaughtHandlerOnTop(Context ctx) {
        if (ctx == null) return;
        Thread.UncaughtExceptionHandler current = Thread.getDefaultUncaughtExceptionHandler();
        if (current instanceof DiagUncaughtHandler) return;
        Thread.setDefaultUncaughtExceptionHandler(new DiagUncaughtHandler(ctx, current));
        installed = true;
    }

    private static synchronized JSONObject snapshot(String pkg, int slot, int gen) throws JSONException {
        boolean local = pkg == null || pkg.equals(guestPkg);
        JSONArray timeline = new JSONArray();
        for (DiagBreadcrumb step : steps) timeline.put(step.toJson());
        return new JSONObject().put("guestPkg", pkg == null ? guestPkg : pkg)
                .put("slot", slot >= 0 ? slot : guestSlot).put("generation", gen >= 0 ? gen : guestGeneration)
                .put("guestVersionName", local ? DiagRedactor.scrub(guestVersion) : "")
                .put("guestVersionCode", local ? versionCode : -1)
                .put("guestTargetSdk", local ? targetSdk : -1).put("breadcrumbs", timeline)
                .put("proxyStatus", new JSONObject(proxies));
    }

    public static synchronized void checkpoint(Context host) {
        if (host == null || guestSlot < 0 || guestGeneration <= 0) return;
        try {
            new DiagStore(host).saveCheckpoint(snapshot(null, guestSlot, guestGeneration)
                    .put("pid", Process.myPid()));
        } catch (Exception e) {
            Log.w("Container", "DIAG_CHECKPOINT_FAILED " + e.getClass().getSimpleName());
        }
    }

    public static void slotDied(Context host, String pkg, int slot, int gen, int pid, long boundAt) {
        long deathAt = System.currentTimeMillis();
        IllegalStateException death = new IllegalStateException("槽位 Binder 已死亡 pid=" + pid + " gen=" + gen);
        DiagBreadcrumb[] timeline;
        synchronized (DiagRecorder.class) {
            step(DiagStage.SLOT_DEATH, "FAIL", death.getMessage(), false);
            timeline = steps.toArray(new DiagBreadcrumb[0]);
        }
        deaths.schedule(() -> capture(host, DiagStage.SLOT_DEATH, "SLOT_DEATH", death,
                pkg, slot, gen, pid, boundAt, deathAt, timeline), 350, TimeUnit.MILLISECONDS);
    }

    public static DiagReport capture(Context ctx, DiagStage stage, String code, Throwable failure,
                                     String pkg, int slot, int gen, int pid) {
        return capture(ctx, stage, code, failure, pkg, slot, gen, pid, 0, System.currentTimeMillis(), null);
    }

    private static DiagReport capture(Context ctx, DiagStage stage, String code, Throwable failure,
                                      String pkg, int slot, int gen, int pid, long boundAt, long now,
                                      DiagBreadcrumb[] deathTimeline) {
        Throwable root = rootCause(failure);
        String heading = stage == DiagStage.RUNTIME_CRASH || stage == DiagStage.SLOT_DEATH
                ? stage.label : "未能" + stage.label;
        String summary = heading + " · " + root;
        if (deathTimeline == null) step(stage, "FAIL", root.toString(), false);
        StringWriter trace = new StringWriter();
        failure.printStackTrace(new PrintWriter(trace));
        try {
            JSONObject o;
            if (deathTimeline == null) {
                o = snapshot(pkg, slot, gen);
            } else {
                JSONArray timeline = new JSONArray();
                for (DiagBreadcrumb b : deathTimeline) timeline.put(b.toJson());
                o = new JSONObject().put("guestPkg", pkg).put("slot", slot)
                        .put("generation", gen).put("breadcrumbs", timeline);
            }
            o.put("reportId", UUID.randomUUID().toString())
                    .put("createdAtMs", now).put("stage", stage.name()).put("errorCode", code)
                    .put("summary", summary).put("exceptionClass", root.getClass().getName())
                    .put("exceptionMessage", root.getMessage()).put("stackTrace", trace.toString())
                    .put("processName", process).put("pid", pid)
                    .put("hostVersionName", BuildConfig.VERSION_NAME).put("hostVersionCode", BuildConfig.VERSION_CODE)
                    .put("deviceInfo", device(ctx)).put("recentLogcat", stage == DiagStage.RUNTIME_CRASH
                            ? captureSelfLogcat(160, 16384) : "");
            if (stage == DiagStage.SLOT_DEATH) {
                SlotExitInfo.collect(ctx, slot, pid, boundAt, now, o);
                if (o.has("exitReason")) o.put("summary", slotDeathSummary(heading, o.optString("exitDescription"),
                        o.getString("exitReason"), o.getString("exitStatus"), pid, gen));
                o.put("recentLogcat", captureLogcat(300, 24576, true));
            }
            if (o.optLong("guestVersionCode", -1) < 0 && !o.optString("guestPkg").isEmpty()) {
                try {
                    PackageInfo pi = ctx.getPackageManager().getPackageInfo(o.getString("guestPkg"), 0);
                    o.put("guestVersionName", pi.versionName).put("guestVersionCode", pi.getLongVersionCode())
                            .put("guestTargetSdk", pi.applicationInfo == null ? -1 : pi.applicationInfo.targetSdkVersion);
                } catch (android.content.pm.PackageManager.NameNotFoundException | RuntimeException ignored) {}
            }
            DiagReport report = DiagReport.fromJson(o);
            try {
                DiagStore store = new DiagStore(ctx);
                if (stage == DiagStage.SLOT_DEATH) return store.saveDeath(report);
                store.save(report);
            } catch (Exception e) {
                Log.w("Container", "DIAG_SAVE_FAILED " + e.getClass().getSimpleName());
            }
            return report;
        } catch (JSONException e) {
            throw new IllegalStateException(e);
        }
    }

    static String slotDeathSummary(String heading, String description, String reason, String status,
                                   int pid, int generation) {
        if (description != null && description.startsWith("exit_self_")) heading += " · 客体主动退出";
        return heading + " (" + reason + " / " + status + ") · pid=" + pid + " gen=" + generation;
    }

    private static JSONObject device(Context ctx) throws JSONException {
        JSONObject d = new JSONObject().put("manufacturer", Build.MANUFACTURER).put("brand", Build.BRAND)
                .put("model", Build.MODEL).put("device", Build.DEVICE).put("fingerprint", Build.FINGERPRINT)
                .put("sdkInt", Build.VERSION.SDK_INT).put("release", Build.VERSION.RELEASE)
                .put("abi", String.join(",", Build.SUPPORTED_ABIS))
                .put("pageSize", -1).put("freeMemMb", -1).put("totalMemMb", -1);
        try {
            d.put("pageSize", Os.sysconf(OsConstants._SC_PAGESIZE));
        } catch (Exception | LinkageError ignored) {}
        try {
            ActivityManager.MemoryInfo m = new ActivityManager.MemoryInfo();
            ctx.getSystemService(ActivityManager.class).getMemoryInfo(m);
            d.put("freeMemMb", m.availMem / 1048576).put("totalMemMb", m.totalMem / 1048576);
        } catch (Exception | LinkageError ignored) {}
        for (String key : new String[]{"ro.build.version.oplusrom", "ro.miui.ui.version.name"}) {
            d.put(key, romProperty(key));
        }
        return d;
    }

    private static String romProperty(String key) {
        try {
            return (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                    .invoke(null, key);
        } catch (Exception | LinkageError ignored) {
            // Some ROMs restrict the Java accessor. Query only the named property.
        }
        java.lang.Process prop = null;
        try {
            prop = new ProcessBuilder("/system/bin/getprop", key).start();
            if (!prop.waitFor(200, TimeUnit.MILLISECONDS) || prop.exitValue() != 0) return "";
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                    prop.getInputStream(), StandardCharsets.UTF_8))) {
                String value = in.readLine();
                return value == null ? "" : value;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        } catch (Exception e) {
            return "";
        } finally {
            if (prop != null) prop.destroyForcibly();
        }
    }

    public static String captureSelfLogcat(int maxLines, int maxBytes) {
        return captureLogcat(maxLines, maxBytes, false);
    }

    private static String captureLogcat(int maxLines, int maxBytes, boolean uidWide) {
        int cap = Math.min(uidWide ? 24576 : 16384, maxBytes);
        if (cap <= 0 || maxLines <= 0) return "";
        java.lang.Process child = null;
        try {
            java.util.List<String> cmd = new java.util.ArrayList<>(java.util.Arrays.asList(
                    "/system/bin/logcat", "-d", "-v", "threadtime", "-t",
                    String.valueOf(Math.min(512, maxLines)), "--uid=" + Process.myUid()));
            if (!uidWide) cmd.add("--pid=" + Process.myPid());
            java.util.Collections.addAll(cmd, "AndroidRuntime:E", uidWide ? "Container:I" : "Container:E");
            if (uidWide) java.util.Collections.addAll(cmd, "ContainerNative:W", "libc:F", "DEBUG:F", "linker:E");
            cmd.add("*:S");
            child = new ProcessBuilder(cmd).start();
            final java.lang.Process logcat = child;
            FutureTask<String> tail = new FutureTask<>(() -> {
                ArrayDeque<String> lines = new ArrayDeque<>();
                int size = 0;
                try (BufferedReader in = new BufferedReader(new InputStreamReader(
                        logcat.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        String clean = DiagRedactor.scrubSystemText(line) + "\n";
                        int bytes = clean.getBytes(StandardCharsets.UTF_8).length;
                        if (bytes > cap) continue;
                        while (size + bytes > cap) size -= lines.removeFirst().getBytes(StandardCharsets.UTF_8).length;
                        lines.addLast(clean);
                        size += bytes;
                    }
                }
                return String.join("", lines);
            });
            Thread reader = new Thread(tail, "diag-logcat");
            reader.setDaemon(true);
            reader.start();
            String logs = tail.get(1500, TimeUnit.MILLISECONDS);
            if (uidWide && logs.isEmpty()) {
                if (child.waitFor(50, TimeUnit.MILLISECONDS) && child.exitValue() != 0)
                    return "[logcat 退出码 " + child.exitValue() + "]";
                return "[logcat 无可用的同 UID 诊断行]";
            }
            return logs;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return uidWide ? "[logcat 读取中断]" : "";
        } catch (Exception e) {
            return uidWide ? "[logcat 不可用 · " + e.getClass().getSimpleName() + "]" : "";
        } finally {
            if (child != null) child.destroyForcibly();
        }
    }

    /** Only called after slot authentication. Keep legacy response fields intact. */
    public static Bundle failure(Context ctx, Bundle out, DiagStage stage, Throwable cause,
                                 String pkg, int slot, int generation) {
        if (!out.getBoolean("ok") && !out.containsKey("err_report_id")) {
            String legacy = out.getString("error", out.getString("err", "ERR_INTERNAL:slot"));
            String code = legacy.matches("ERR_[A-Z_]+:[a-zA-Z_]+") ? legacy : stage.name();
            DiagReport r = capture(ctx, stage, code, cause == null ? new IllegalStateException(legacy) : cause,
                    pkg, slot, generation, Process.myPid());
            attach(out, r);
            if (!out.containsKey("err")) out.putString("err", code);
        }
        return out;
    }

    public static void attach(Bundle out, DiagReport r) {
        out.putString("err_report_id", r.reportId);
        out.putString("err_stage", r.stage.name());
        out.putString("err_summary", r.summary);
        out.putString("err_detail", r.exceptionClass + " · " + r.summary);
    }
}
