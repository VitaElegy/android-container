package com.elegy.container.diag;

import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.content.Context;
import android.os.SystemClock;
import android.system.OsConstants;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

public final class SlotExitInfo {
    private static final long RECOVERY_TIMEOUT_MS = 1_200;
    private static final long RECOVERY_POLL_MS = 50;

    private SlotExitInfo() {}

    static void collect(Context host, int slot, int pid, long boundAt, long deathAt, JSONObject out)
            throws JSONException {
        try {
            for (int attempt = 0; pid > 0 && attempt < 3; attempt++) {
                ApplicationExitInfo info = find(host, slot, pid, boundAt, deathAt);
                if (info != null) {
                    int reason = info.getReason();
                    String name = constant(ApplicationExitInfo.class, "REASON_", reason);
                    String status = Integer.toString(info.getStatus());
                    if (reason == ApplicationExitInfo.REASON_SIGNALED
                            || reason == ApplicationExitInfo.REASON_CRASH_NATIVE) {
                        status = signalStatus(info.getStatus());
                    }
                    out.put("exitReason", name.isEmpty() ? "REASON_" + reason : name)
                            .put("exitStatus", status).put("exitStatusRaw", info.getStatus())
                            .put("exitDescription", info.getDescription())
                            .put("exitPssKb", info.getPss()).put("exitRssKb", info.getRss());
                    try (InputStream in = info.getTraceInputStream()) {
                        if (in != null) {
                            ExitTrace trace = ExitTrace.read(in);
                            out.put("exitTrace", trace.text);
                            if (reason == ApplicationExitInfo.REASON_CRASH_NATIVE
                                    && info.getStatus() == 0 && trace.signalNumber > 0) {
                                out.put("exitStatus", signalStatus(trace.signalNumber));
                            }
                        }
                    } catch (IOException | RuntimeException e) {
                        out.put("exitTrace", "读取失败 · " + e.getClass().getSimpleName());
                    }
                    return;
                }
                if (attempt < 2) Thread.sleep(350L << attempt);
            }
            out.put("exitDescription", "系统尚未提供匹配此槽位的退出记录");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            out.put("exitDescription", "查询被中断");
        } catch (RuntimeException e) {
            out.put("exitDescription", "无法读取退出记录 · " + e.getClass().getSimpleName());
        }
    }

    /** Reads Android's own exit history, never guest state or a slot auth credential. */
    public static ApplicationExitInfo find(Context host, int slot, int pid, long boundAt, long deathAt) {
        ActivityManager am = host.getSystemService(ActivityManager.class);
        if (am == null || pid <= 0) return null;
        String pkg = host.getPackageName();
        String process = pkg + ":p" + slot;
        ApplicationExitInfo info = query(am, pkg, pid, 5, pid, process, boundAt, deathAt);
        return info != null ? info : query(am, pkg, 0, 10, pid, process, boundAt, deathAt);
    }

    /** Waits only for the record to appear. The caller must separately verify the reason. */
    public static ApplicationExitInfo findForRecovery(Context host, int slot, int pid,
                                                      long boundAt, long deathAt) {
        try {
            return awaitRecord(() -> find(host, slot, pid, boundAt, deathAt),
                    SystemClock::elapsedRealtime, Thread::sleep);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    static ApplicationExitInfo awaitRecord(Supplier<ApplicationExitInfo> lookup,
                                           LongSupplier elapsed, Sleeper sleeper) throws InterruptedException {
        long deadline = elapsed.getAsLong() + RECOVERY_TIMEOUT_MS;
        do {
            ApplicationExitInfo info = lookup.get();
            if (info != null) return info;
            long remaining = deadline - elapsed.getAsLong();
            if (remaining <= 0) break;
            sleeper.sleep(Math.min(RECOVERY_POLL_MS, remaining));
        } while (elapsed.getAsLong() < deadline);
        return null;
    }

    public static boolean isSelfKill(ApplicationExitInfo info, int uid) {
        return info != null && info.getRealUid() == uid
                && isSelfKill(info.getReason(), info.getStatus(), info.getDescription(), info.getPid(), uid);
    }

    static boolean isSelfKill(int reason, int status, String description, int pid, int uid) {
        // This description is platform-dependent. Unknown formats (including a bare kill -9)
        // must stay on the ordinary recycle path even when the reason and signal agree.
        return reason == ApplicationExitInfo.REASON_SIGNALED && status == OsConstants.SIGKILL
                && ("exit_self_" + pid + "_" + uid).equals(description);
    }

    private static ApplicationExitInfo query(ActivityManager am, String pkg, int filter, int count,
                                             int pid, String process, long boundAt, long deathAt) {
        List<ApplicationExitInfo> records;
        try {
            records = am.getHistoricalProcessExitReasons(pkg, filter, count);
        } catch (RuntimeException e) {
            // Some builds reject the targeted query but allow package-wide history.
            if (filter != 0) return null;
            throw e;
        }
        if (records != null) for (ApplicationExitInfo info : records) {
            if (info.getPid() == pid && process.equals(info.getProcessName())
                    && info.getTimestamp() >= boundAt && info.getTimestamp() <= deathAt + 3000)
                return info;
        }
        return null;
    }

    private static String signalStatus(int number) {
        String name = number > 0 ? constant(OsConstants.class, "SIG", number) : "";
        return name.isEmpty() ? Integer.toString(number) : name + "(" + number + ")";
    }

    private static String constant(Class<?> type, String prefix, int value) {
        // Public SDK constants on the running OS also include reasons added after compileSdk.
        for (Field f : type.getFields()) {
            if (f.getType() != int.class || !f.getName().startsWith(prefix)) continue;
            try {
                if (f.getInt(null) == value) return f.getName();
            } catch (IllegalAccessException ignored) {}
        }
        return "";
    }
}
