package com.elegy.container.debug;

import android.app.ActivityManager;
import android.app.Application;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.util.Log;

import com.elegy.container.core.RegistryProvider;

import java.io.FileNotFoundException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * P5-REG-1/5：运行在 {@code :hs} 内核进程的 UID 鉴权门户。
 *
 * <p>该 Provider 只在 probe/debug 变体清单中声明，release 合并清单 0 存在。
 * 所有 shell 可调用方法第一行都校验 {@link Binder#getCallingUid()} 只能是
 * root(0) 或 ADB shell(2000)；内部方法再叠加 AMS 进程名与 PID 校验，因此
 * 同 UID 的 u0aXXX 客体、槽位进程和第三方应用都无法调用。API 31–36 上
 * 这里绝不使用 {@code launchedFromUid}，也就不会出现返回 {@code -1} 的路径。</p>
 *
 * <p>能力：
 * <ul>
 *   <li>mintLaunchNonce：shell/root 生成一次性 256-bit 启动 nonce（TTL 30s）；</li>
 *   <li>consumeLaunchNonce：host-main / :locprobe 一次性消费并绑定精确 Activity 类名；</li>
 *   <li>openFile + fetchDiag/clearDiag：shell/root 读取受保护遥测；</li>
 *   <li>appendDiag：host-main / :hs / 已鉴权 :locprobe 写入诊断行。</li>
 * </ul>
 * 受保护遥测按 {@code run_id + scene} 保存在 :hs 内存，不写共享 logd。</p>
 */
public class DiagGateProvider extends ContentProvider {

    public static final String TAG = "Container";
    public static final String AUTHORITY = "com.elegy.container.diag";
    public static final Uri URI = Uri.parse("content://" + AUTHORITY);
    public static final String EXTRA_LAUNCH_NONCE = "_c_diag_nonce";

    public static final String M_MINT_LAUNCH_NONCE = "mintLaunchNonce";
    public static final String M_CONSUME_LAUNCH_NONCE = "consumeLaunchNonce";
    public static final String M_FETCH_DIAG = "fetchDiag";
    public static final String M_CLEAR_DIAG = "clearDiag";
    public static final String M_APPEND_DIAG = "appendDiag";

    private static final long NONCE_TTL_MS = 30_000L;
    private static final long CALLER_GRANT_TTL_MS = 300_000L;
    private static final int MAX_LINES_PER_SCENE = 20_000;
    private static final int MAX_MESSAGE_CHARS = 8192;
    /** P5-PROBE-10：logcat threadtime 的 tag 上限（超长显式拒绝，绝不截断）。 */
    private static final int MAX_TAG_CHARS = 32;
    private static final int MAX_SCENES = 256;
    private static final Pattern RUN_ID =
            Pattern.compile("[A-Za-z0-9_.-]{1,80}");
    private static final Pattern NONCE = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern TARGET = Pattern.compile(
            "com\\.elegy\\.container\\.debug\\.[A-Za-z0-9_]+");

    private static final Set<String> ALLOWED_TARGETS = new HashSet<>(java.util.Arrays.asList(
            "com.elegy.container.debug.DebugActivity",
            "com.elegy.container.debug.ReloadActivity",
            "com.elegy.container.debug.LocationProfileActivity",
            "com.elegy.container.debug.LocationConsistencyActivity",
            "com.elegy.container.debug.LocationProxyProbeActivity"));

    private static final Object sNonceLock = new Object();
    private static final Map<String, NonceRecord> sNonces = new HashMap<>();
    private static final Map<Integer, Long> sTrustedAppendPids = new HashMap<>();

    private static final Object sStoreLock = new Object();
    /** key = run_id + '\u0000' + scene，按首次写入顺序保留，超限淘汰最旧场景。 */
    private static final LinkedHashMap<String, DiagScene> sStore = new LinkedHashMap<>();

    private static final class NonceRecord {
        final String target;
        final long expiresAtMs;

        NonceRecord(String target, long expiresAtMs) {
            this.target = target;
            this.expiresAtMs = expiresAtMs;
        }
    }

    private static final class DiagScene {
        final List<String> lines = new ArrayList<>();
        long nextSeq = 1L;
    }

    private static final class LineSet {
        final String[] lines;
        final int count;

        LineSet(String[] lines, int count) {
            this.lines = lines;
            this.count = count;
        }
    }

    @Override
    public boolean onCreate() {
        Log.i(TAG, "DIAG_GATE_ONCREATE process=" + Application.getProcessName()
                + " pid=" + Process.myPid() + " uid=" + Process.myUid());
        return true;
    }

    @Override
    public void attachInfo(Context context, ProviderInfo info) {
        super.attachInfo(context, info);
        // 该门户只允许由 probe/debug 变体声明；即使被错误合并也不接受非 :hs 进程。
        String proc = Application.getProcessName();
        if (proc == null || !proc.endsWith(":hs")) {
            throw new IllegalStateException("DiagGateProvider must run in :hs, got " + proc);
        }
    }

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        Bundle out = new Bundle();
        try {
            switch (method == null ? "" : method) {
                case M_MINT_LAUNCH_NONCE:
                    requireShellUid("mintLaunchNonce");
                    out.putAll(mintLaunchNonce(extras));
                    break;
                case M_CONSUME_LAUNCH_NONCE:
                    out.putAll(consumeLaunchNonce(arg, extras));
                    break;
                case M_FETCH_DIAG:
                    requireShellUid("fetchDiag");
                    out.putAll(fetchDiag(extras));
                    break;
                case M_CLEAR_DIAG:
                    requireShellUid("clearDiag");
                    out.putAll(clearDiag(extras));
                    break;
                case M_APPEND_DIAG:
                    out.putAll(appendDiag(extras));
                    break;
                default:
                    out.putBoolean("ok", false);
                    out.putString("error", "unknown method: " + method);
            }
        } catch (Throwable t) {
            Log.e(TAG, "DIAG_GATE_FAIL method=" + method, t);
            out.putBoolean("ok", false);
            out.putString("error", t.getClass().getSimpleName() + ": " + t.getMessage());
        }
        return out;
    }

    // ------------------------------------------------------------ 启动 nonce

    private Bundle mintLaunchNonce(Bundle extras) {
        String target = extras != null ? extras.getString("target") : null;
        if (target == null || !TARGET.matcher(target).matches()
                || !ALLOWED_TARGETS.contains(target)) {
            throw new SecurityException("diag target not allowed: " + target);
        }
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        String nonce = hex(raw);
        long now = System.currentTimeMillis();
        synchronized (sNonceLock) {
            purgeExpiredNoncesLocked(now);
            sNonces.put(nonce, new NonceRecord(target, now + NONCE_TTL_MS));
        }
        Bundle out = new Bundle();
        out.putBoolean("ok", true);
        out.putString("nonce", nonce);
        out.putString("target", target);
        out.putLong("expiresAtMs", now + NONCE_TTL_MS);
        out.putLong("ttlMs", NONCE_TTL_MS);
        // 不记录 nonce 本身，避免共享 logd 出现可重放的启动凭据。
        Log.i(TAG, "DIAG_NONCE_MINT target=" + target + " ttlMs=" + NONCE_TTL_MS);
        return out;
    }

    private Bundle consumeLaunchNonce(String arg, Bundle extras) {
        requireInternalCaller("consumeLaunchNonce");
        String target = arg;
        if (target == null && extras != null) {
            target = extras.getString("target");
        }
        String nonce = extras != null ? extras.getString("nonce") : null;
        if (target == null || !ALLOWED_TARGETS.contains(target)
                || nonce == null || !NONCE.matcher(nonce).matches()) {
            throw new SecurityException("diag nonce malformed");
        }
        long now = System.currentTimeMillis();
        synchronized (sNonceLock) {
            purgeExpiredNoncesLocked(now);
            NonceRecord rec = sNonces.get(nonce);
            if (rec == null || !MessageDigest.isEqual(
                    rec.target.getBytes(StandardCharsets.UTF_8),
                    target.getBytes(StandardCharsets.UTF_8))) {
                throw new SecurityException("diag nonce invalid or target mismatch");
            }
            // 一次性原子消费：移除后才允许继续。
            sNonces.remove(nonce);
            sTrustedAppendPids.put(Binder.getCallingPid(), now + CALLER_GRANT_TTL_MS);
        }
        Bundle out = new Bundle();
        out.putBoolean("ok", true);
        out.putString("target", target);
        Log.i(TAG, "DIAG_NONCE_CONSUME target=" + target
                + " pid=" + Binder.getCallingPid());
        return out;
    }

    private static void purgeExpiredNoncesLocked(long now) {
        sNonces.entrySet().removeIf(e -> e.getValue().expiresAtMs < now);
        sTrustedAppendPids.entrySet().removeIf(e -> e.getValue() < now);
    }

    // ------------------------------------------------------------ 受保护遥测

    private Bundle fetchDiag(Bundle extras) {
        String runId = requiredRunId(extras);
        String scene = requiredScene(extras);
        LineSet set = snapshotLines(runId, scene);
        Bundle out = new Bundle();
        out.putBoolean("ok", true);
        out.putString("run_id", runId);
        out.putString("scene", scene);
        out.putInt("count", set.count);
        out.putStringArray("lines", set.lines);
        return out;
    }

    private Bundle clearDiag(Bundle extras) {
        String runId = requiredRunId(extras);
        String scene = requiredScene(extras);
        int removed;
        synchronized (sStoreLock) {
            DiagScene old = sStore.remove(storeKey(runId, scene));
            removed = old != null ? old.lines.size() : 0;
        }
        Bundle out = new Bundle();
        out.putBoolean("ok", true);
        out.putString("run_id", runId);
        out.putString("scene", scene);
        out.putInt("removed", removed);
        return out;
    }

    private Bundle appendDiag(Bundle extras) {
        requireAppendCaller("appendDiag");
        String runId = requiredRunId(extras);
        String scene = requiredScene(extras);
        String message = extras.getString("message");
        String tag = extras.getString("tag");
        if (message == null || message.isEmpty()) {
            throw new IllegalArgumentException("diag message required");
        }
        if (tag == null || tag.isEmpty()) {
            tag = TAG;
        }
        String level = extras.getString("level");
        if (level == null || level.isEmpty()) {
            level = "I";
        }
        level = level.substring(0, 1).toUpperCase(Locale.US);
        char lvl = "VDIWEF".indexOf(level.charAt(0)) >= 0 ? level.charAt(0) : 'I';
        // P5-PROBE-10：超长单行消息必须显式拒绝并返回类型化错误，绝不静默截断
        // 后仍报 ok=true（截断会让解析器把半截行当成完整证据）。
        final String asciiMessage = ascii(message);
        if (asciiMessage.length() > MAX_MESSAGE_CHARS) {
            Bundle tooLong = new Bundle();
            tooLong.putBoolean("ok", false);
            tooLong.putString("error", "ERR_DIAG_LINE_TOO_LONG");
            tooLong.putString("run_id", runId);
            tooLong.putString("scene", scene);
            tooLong.putInt("length", asciiMessage.length());
            tooLong.putInt("limit", MAX_MESSAGE_CHARS);
            Log.w(TAG, "DIAG_APPEND_REJECT code=ERR_DIAG_LINE_TOO_LONG");
            return tooLong;
        }
        // P5-PROBE-10：tag 长度同样是硬容量上限；超长必须显式 typed error 拒绝，
        // 绝不在格式化阶段静默截断成“看起来完整”的证据行。
        final String asciiTag = ascii(tag);
        if (asciiTag.length() > MAX_TAG_CHARS) {
            Bundle tagTooLong = new Bundle();
            tagTooLong.putBoolean("ok", false);
            tagTooLong.putString("error", "ERR_DIAG_TAG_TOO_LONG");
            tagTooLong.putString("run_id", runId);
            tagTooLong.putString("scene", scene);
            tagTooLong.putInt("length", asciiTag.length());
            tagTooLong.putInt("limit", MAX_TAG_CHARS);
            Log.w(TAG, "DIAG_APPEND_REJECT code=ERR_DIAG_TAG_TOO_LONG");
            return tagTooLong;
        }
        synchronized (sStoreLock) {
            final String key = storeKey(runId, scene);
            DiagScene ds = sStore.get(key);
            if (ds == null) {
                // P5-PROBE-10：场景数量上限时拒绝写入并返回类型化容量错误，
                // 绝不静默驱逐已有场景（那会让先写入的场景证据凭空消失）。
                if (sStore.size() >= MAX_SCENES) {
                    Bundle cap = new Bundle();
                    cap.putBoolean("ok", false);
                    cap.putString("error", "ERR_DIAG_SCENE_CAP");
                    cap.putString("run_id", runId);
                    cap.putString("scene", scene);
                    cap.putInt("scenes", sStore.size());
                    cap.putInt("limit", MAX_SCENES);
                    Log.w(TAG, "DIAG_APPEND_REJECT code=ERR_DIAG_SCENE_CAP");
                    return cap;
                }
                ds = new DiagScene();
                sStore.put(key, ds);
            }
            // P5-PROBE-10：单 scene 行数上限必须在递增 nextSeq 之前检查——
            // 被拒绝的写入绝不消耗序号、绝不修改任何状态。
            if (ds.lines.size() >= MAX_LINES_PER_SCENE) {
                Bundle cap = new Bundle();
                cap.putBoolean("ok", false);
                cap.putString("error", "ERR_CAPACITY:diag");
                cap.putString("run_id", runId);
                cap.putString("scene", scene);
                cap.putInt("lines", ds.lines.size());
                cap.putInt("limit", MAX_LINES_PER_SCENE);
                Log.w(TAG, "DIAG_APPEND_REJECT code=ERR_CAPACITY:diag");
                return cap;
            }
            final String line = formatThreadtime(lvl, asciiTag, asciiMessage);
            final long seq = ds.nextSeq++;
            ds.lines.add(line);
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            out.putLong("seq", seq);
            out.putString("run_id", runId);
            out.putString("scene", scene);
            return out;
        }
    }

    private static String formatThreadtime(char level, String tagAscii, String msg) {
        long now = System.currentTimeMillis();
        // P5-PROBE-10：调用方已完成长度校验与 ASCII 折叠；这里绝不再静默截断。
        return String.format(Locale.US, "%s %5d %5d %c %s: %s",
                new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(new Date(now)),
                Process.myPid(), Process.myTid(), level, tagAscii, msg);
    }

    private static String ascii(String s) {
        if (s == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\r' || c == '\n' || c == '\t') {
                sb.append(' ');
            } else if (c >= 0x20 && c <= 0x7e) {
                sb.append(c);
            } else {
                sb.append('?');
            }
        }
        return sb.toString();
    }

    private static LineSet snapshotLines(String runId, String scene) {
        synchronized (sStoreLock) {
            DiagScene ds = sStore.get(storeKey(runId, scene));
            if (ds == null) {
                return new LineSet(new String[0], 0);
            }
            return new LineSet(ds.lines.toArray(new String[0]), ds.lines.size());
        }
    }

    private static String storeKey(String runId, String scene) {
        return runId + '\u0000' + scene;
    }

    private static String requiredRunId(Bundle extras) {
        String v = extras != null ? extras.getString("run_id") : null;
        if (v == null || !RUN_ID.matcher(v).matches()) {
            throw new IllegalArgumentException("valid run_id required");
        }
        return v;
    }

    private static String requiredScene(Bundle extras) {
        String v = extras != null ? extras.getString("scene") : null;
        if (v == null || !RUN_ID.matcher(v).matches()) {
            throw new IllegalArgumentException("valid scene required");
        }
        return v;
    }

    @Override
    public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        requireShellUid("openFile");
        if (mode != null && !"r".equals(mode)) {
            throw new SecurityException("diag provider is read-only");
        }
        final LineSet set = parseDiagUri(uri);
        return openPipeHelper(uri, "text/plain", null, set,
                new PipeDataWriter<LineSet>() {
                    @Override
                    public void writeDataToPipe(ParcelFileDescriptor output, Uri uri,
                                                String mimeType, Bundle opts, LineSet args) {
                        try (OutputStream os =
                                     new ParcelFileDescriptor.AutoCloseOutputStream(output)) {
                            for (String line : args.lines) {
                                os.write(line.getBytes(StandardCharsets.US_ASCII));
                                os.write('\n');
                            }
                        } catch (Throwable t) {
                            Log.w(TAG, "DIAG_PIPE_WRITE_FAIL " + t);
                        }
                    }
                });
    }

    private LineSet parseDiagUri(Uri uri) throws FileNotFoundException {
        if (uri == null) {
            throw new FileNotFoundException("uri required");
        }
        List<String> seg = uri.getPathSegments();
        if (seg.size() != 3 || !"diag".equals(seg.get(0))) {
            throw new FileNotFoundException("expected /diag/<run_id>/<scene>: " + uri);
        }
        String runId = seg.get(1);
        String scene = seg.get(2);
        if (!RUN_ID.matcher(runId).matches() || !RUN_ID.matcher(scene).matches()) {
            throw new FileNotFoundException("invalid diag path: " + uri);
        }
        return snapshotLines(runId, scene);
    }

    // ------------------------------------------------------------ 调用者身份

    /** shell 方法第一行：只信内核 UID，绝不读 launchedFromUid。 */
    private static void requireShellUid(String op) {
        final int uid = Binder.getCallingUid();
        if (uid != 0 && uid != Process.SHELL_UID) {
            throw new SecurityException("diag_uid_denied:" + uid + " op=" + op);
        }
    }

    /** 非槽位宿主进程：host-main 或 :locprobe，且必须同 UID、非 :hs 自身。 */
    private void requireInternalCaller(String op) {
        final int pid = Binder.getCallingPid();
        final int uid = Binder.getCallingUid();
        if (pid <= 0 || uid != Process.myUid() || pid == Process.myPid()) {
            throw new SecurityException(op + " denied uid=" + uid + " pid=" + pid);
        }
        String pkg = getPackageNameFromProcess();
        String proc = amsProcessName(pid);
        if (proc == null) {
            throw new SecurityException(op + " denied: process identity unavailable");
        }
        boolean hostMain = proc.equals(pkg);
        boolean locProbe = proc.equals(pkg + ":locprobe");
        if (!hostMain && !locProbe) {
            throw new SecurityException(op + " denied: process=" + proc);
        }
        if (isSlotPid(pid)) {
            throw new SecurityException(op + " denied: slot pid=" + pid);
        }
    }

    /** append 通道：host-main、:hs 自身、或已消费 nonce 的 :locprobe。 */
    private void requireAppendCaller(String op) {
        final int pid = Binder.getCallingPid();
        final int uid = Binder.getCallingUid();
        if (pid == Process.myPid() && uid == Process.myUid()) {
            return;
        }
        if (pid <= 0 || uid != Process.myUid()) {
            throw new SecurityException(op + " denied uid=" + uid);
        }
        String pkg = getPackageNameFromProcess();
        String proc = amsProcessName(pid);
        if (proc == null) {
            throw new SecurityException(op + " denied: process identity unavailable");
        }
        if (proc.equals(pkg)) {
            return;
        }
        if (!proc.equals(pkg + ":locprobe") || isSlotPid(pid)) {
            throw new SecurityException(op + " denied: process=" + proc);
        }
        long now = System.currentTimeMillis();
        synchronized (sNonceLock) {
            purgeExpiredNoncesLocked(now);
            Long until = sTrustedAppendPids.get(pid);
            if (until == null || until < now) {
                throw new SecurityException(op + " denied: locprobe not nonce-authenticated");
            }
        }
    }

    private static boolean isSlotPid(int pid) {
        try {
            return RegistryProvider.isLiveSlotPid(pid);
        } catch (Throwable t) {
            return true;
        }
    }

    private static String getPackageNameFromProcess() {
        String proc = Application.getProcessName();
        if (proc == null) {
            throw new SecurityException("process name unavailable");
        }
        int idx = proc.indexOf(':');
        return idx > 0 ? proc.substring(0, idx) : proc;
    }

    /**
     * 通过 AMS RunningAppProcessInfo 精确取进程名；查询为空/异常一律返回 null。
     * 绝不读 /proc/pid/cmdline。
     */
    private String amsProcessName(int pid) {
        try {
            Object am = getContext() != null
                    ? getContext().getSystemService(Context.ACTIVITY_SERVICE) : null;
            if (!(am instanceof ActivityManager)) {
                return null;
            }
            List<ActivityManager.RunningAppProcessInfo> list =
                    ((ActivityManager) am).getRunningAppProcesses();
            if (list == null) {
                return null;
            }
            for (ActivityManager.RunningAppProcessInfo p : list) {
                if (p != null && p.pid == pid && p.uid == Process.myUid()) {
                    return p.processName;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "DIAG_AMS_QUERY_FAIL pid=" + pid + " " + t);
        }
        return null;
    }

    // ------------------------------------------------------------ 宿主侧便捷入口

    /** 供 LocationConsistencyActivity 写受保护遥测；失败返回 false，绝不抛到诊断主流程。 */
    public static boolean append(Context ctx, String runId, String scene,
                                 String level, String message) {
        if (ctx == null) {
            return false;
        }
        try {
            Bundle in = new Bundle();
            in.putString("run_id", runId);
            in.putString("scene", scene);
            in.putString("level", level);
            in.putString("tag", TAG);
            in.putString("message", message);
            Bundle out = ctx.getContentResolver().call(
                    URI, M_APPEND_DIAG, null, in);
            return out != null && out.getBoolean("ok");
        } catch (Throwable t) {
            Log.w(TAG, "DIAG_APPEND_FAIL run_id=" + runId + " scene=" + scene + " " + t);
            return false;
        }
    }

    public static boolean consumeLaunchNonce(Context ctx, String target, String nonce) {
        if (ctx == null || target == null || nonce == null) {
            return false;
        }
        try {
            Bundle in = new Bundle();
            in.putString("nonce", nonce);
            Bundle out = ctx.getContentResolver().call(
                    URI, M_CONSUME_LAUNCH_NONCE, target, in);
            return out != null && out.getBoolean("ok");
        } catch (Throwable t) {
            Log.w(TAG, "DIAG_NONCE_CONSUME_FAIL target=" + target + " " + t);
            return false;
        }
    }

    private static String hex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format(Locale.US, "%02x", b));
        }
        return sb.toString();
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection,
                        String[] selectionArgs, String sortOrder) {
        return null;
    }

    @Override
    public String getType(Uri uri) {
        return "text/plain";
    }

    @Override
    public Uri insert(Uri uri, ContentValues values) {
        throw new UnsupportedOperationException("diag provider is read-only");
    }

    @Override
    public int delete(Uri uri, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("diag provider is read-only");
    }

    @Override
    public int update(Uri uri, ContentValues values, String selection, String[] selectionArgs) {
        throw new UnsupportedOperationException("diag provider is read-only");
    }
}
