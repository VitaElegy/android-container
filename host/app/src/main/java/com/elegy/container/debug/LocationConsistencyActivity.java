package com.elegy.container.debug;

import android.app.Activity;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;
import com.elegy.container.location.VirtualLocationProfile;
import com.elegy.container.stub.BaseStubProvider;

import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Phase 5 专用编排入口：仅当 Intent 显式带 {@code scene} 时运行。负责设置两份
 * :hs profile、装载 guestapp/guestapp2、确保 :remote，然后经 :hs 转发到活体槽位
 * 执行 L01–L08 探针。正常 {@code verify_phase12.sh} 不启动该 Activity。
 *
 * <p>P5-REG-1：onCreate 最开头做内核可信启动源校验。</p>
 * <p>P5-REG-5：每个传入 APK 都先经 {@link StagingValidator} 固定
 * {@code (sha256, dev, ino, size)} 与只读 FD，再按 FD-pinned 契约交给
 * {@code M_LOAD_GUEST_IN_SLOT}；未知 action/scene 直接拒绝；finally 清理失败
 * 如实传导到最终 {@code ok}。</p>
 */
public class LocationConsistencyActivity extends Activity {

    private static final String TAG = "Container";
    private static final String PKG1 = "com.elegy.guestapp";
    private static final String PKG2 = "com.elegy.guestapp2";

    private static final Set<String> SCENES = new LinkedHashSet<>(java.util.Arrays.asList(
            "coherent",
            "neg_mock_flag",
            "neg_divergent_provider",
            "neg_jump",
            "neg_bad_nmea_checksum",
            "neg_gnss_cell_mismatch"));

    private final ExecutorService mPool = Executors.newFixedThreadPool(3);
    private final Set<String> mTouched = new LinkedHashSet<>();
    /** P5-PROBE-7：本场景实际装载/确保的每一个 (pkg, slot, pid, gen)。 */
    private final java.util.List<LoadedSlot> mLoaded = new java.util.ArrayList<>();
    private String mRunId = "unknown";
    private String mScene = "coherent";
    private boolean mDiag;
    private boolean mDiagOk = true;

    /** P5-PROBE-7：本场景实际装载/确保的槽位身份，清理必须逐槽覆盖。 */
    private static final class LoadedSlot {
        final String pkg;
        final String role;
        final int slot;
        final int pid;
        final int generation;

        LoadedSlot(String pkg, String role, int slot, int pid, int generation) {
            this.pkg = pkg;
            this.role = role;
            this.slot = slot;
            this.pid = pid;
            this.generation = generation;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!HostControl.requireTrustedActivityIngress(this, "LocationConsistencyActivity")) {
            return;
        }
        new Thread(this::run, "loc-consistency-host").start();
    }

    private void run() {
        boolean ok = false;
        String scene = "coherent";
        try {
            HiddenApi.ensureExempt();
            Bundle in = getIntent() != null ? getIntent().getExtras() : null;
            // P5-PROBE-2：scene 必须显式提供——绝不允许缺省落到需要跨进程比对的
            // coherent 场景，也绝不在设置任何 profile 之前就隐式开启任何模式。
            String sceneArg = optString(in, "scene", null);
            if (sceneArg == null || sceneArg.isEmpty()) {
                throw new IllegalArgumentException("scene required");
            }
            scene = sceneArg;
            if (!SCENES.contains(scene)) {
                throw new IllegalArgumentException("unknown scene: " + scene);
            }
            mScene = scene;
            // P5-PROBE-2：diagLog 缺省必须为 false；只有显式 Boolean true 才开启
            // 诊断遥测（原始测量标量只随诊断流输出）。
            mDiag = optStrictBool(in, "diagLog", false);
            String wantRun = optString(in, "run_id", null);
            if (wantRun != null && !wantRun.matches("[A-Za-z0-9_.-]{1,80}")) {
                throw new IllegalArgumentException("invalid run_id");
            }
            mRunId = (wantRun != null && !wantRun.isEmpty())
                    ? wantRun
                    : (Long.toHexString(System.currentTimeMillis())
                    + Integer.toHexString(new java.util.Random().nextInt(0x10000)));
            // P5-PROBE-2：coherent 需要跨进程/跨客体比对，必须显式 dual=true；
            // 这里在 setProfile 之前就拒绝不合法的组合。
            boolean dual = optBool(in, "dual", false);
            if ("coherent".equals(scene) && !dual) {
                throw new IllegalArgumentException("coherent requires explicit dual=true");
            }
            String fault = optString(in, "fault_mode", faultForScene(scene));
            if (!VirtualLocationProfile.isKnownFaultMode(fault)) {
                throw new IllegalArgumentException("unknown fault_mode: " + fault);
            }
            if (dual && !"coherent".equals(scene)) {
                throw new IllegalArgumentException("dual=true only valid for coherent");
            }
            if (!fault.equals(faultForScene(scene))) {
                throw new IllegalArgumentException("fault_mode does not match scene");
            }
            Log.i(TAG, "LOC_SCENE_START run_id=" + mRunId + " scene=" + scene
                    + " pid=" + android.os.Process.myPid());
            Log.i(TAG, "LOC_SUMMARY_START run_id=" + mRunId + " scene=" + scene
                    + " dual=" + dual + " fault=" + fault);

            // P5-REG-5：任何 :hs 调用/状态修改之前，先把每一个传入 APK 固定为
            // (sha256, dev, ino, size) + 只读 FD；未通过校验绝不进入装载链。
            String apk1 = optString(in, "guest_apk", null);
            String apk2 = optString(in, "guest2_apk", null);
            if (in != null && in.containsKey("guest2_apk")
                    && apk2 != null && apk2.isEmpty()) {
                // P5-PROBE P1：显式空字符串第二 APK 不是“未提供”，直接拒绝。
                throw new IllegalArgumentException("guest2_apk empty");
            }
            boolean hasSecond = apk2 != null && !apk2.isEmpty();
            if (apk1 == null || apk1.isEmpty()) {
                throw new IllegalArgumentException("guest_apk required");
            }
            if (dual && !hasSecond) {
                throw new IllegalArgumentException("guest2_apk required when dual=true");
            }
            if (!dual && hasSecond) {
                // P5-REG-6：第二 APK 一旦传入就必须被完整校验；拒绝比静默跳过安全。
                throw new IllegalArgumentException(
                        "guest2_apk provided while dual=false");
            }
            StagingValidator.Snapshot snap1 = null;
            StagingValidator.Snapshot snap2 = null;
            try {
                snap1 = requireSnapshot("guest_apk", apk1);
                snap2 = hasSecond ? requireSnapshot("guest2_apk", apk2) : null;
                // P5-PROBE P1：全部 APK 校验完成后才写 LOC_HOST_START。
                boolean startDiagOk = diag("LOC_HOST_START run_id=" + mRunId
                        + " scene=" + scene + " dual=" + dual + " fault=" + fault);
                mDiagOk &= startDiagOk;

                VirtualLocationProfile p1 = profile1(fault);
                VirtualLocationProfile p2 = profile2(VirtualLocationProfile.FAULT_NONE);
                if (dual) {
                    setProfile(p2);
                }
                setProfile(p1);

                Bundle mainSlot = load(PKG1, snap1, "main");
                Bundle remoteSlot = dual ? ensureRemote(PKG1) : null;
                Bundle guest2Slot = dual ? load(PKG2, snap2, "guest2") : null;

                Bundle peer = callProbe(BaseStubProvider.M_LOCATION_SNAPSHOT,
                        baseArgs("main", p1, null, mainSlot));
                if (!probeReceiptOk(peer, "main")) {
                    throw new IllegalStateException("main snapshot failed err="
                            + (peer != null ? peer.getString("error") : "null")
                            + " dispatchOk=" + (peer != null
                            && peer.getBoolean("dispatchOk"))
                            + " slotOk=" + (peer != null && peer.getBoolean("slotOk")));
                }
                appendDiagLines(peer);
                diag("LOC_HOST_SNAPSHOT run_id=" + mRunId + " scene=" + scene
                        + " role=main pid=" + mainSlot.getInt("pid")
                        + " slot=" + mainSlot.getInt("slot")
                        + " generation=" + mainSlot.getInt("generation")
                        + " elapsedNanos=" + peer.getLong("elapsedNanos")
                        + " lat=" + String.format(java.util.Locale.US, "%.8f",
                        peer.getDouble("lat"))
                        + " lon=" + String.format(java.util.Locale.US, "%.8f",
                        peer.getDouble("lon"))
                        + " alt=" + String.format(java.util.Locale.US, "%.3f",
                        peer.getDouble("alt"))
                        + " locTimeMs=" + peer.getLong("time")
                        + " acc=" + String.format(java.util.Locale.US, "%.3f",
                        peer.getDouble("accuracy"))
                        + " seq=1 source=snapshot");
                Log.i(TAG, "LOC_SUMMARY_SNAPSHOT run_id=" + mRunId + " scene=" + scene
                        + " role=main pid=" + mainSlot.getInt("pid")
                        + " slot=" + mainSlot.getInt("slot")
                        + " generation=" + mainSlot.getInt("generation") + " ok=true");

                final Bundle mainArgs = baseArgs("main", p1, null, mainSlot);
                final Bundle remoteArgs = remoteSlot != null
                        ? baseArgs("remote", p1, peer, remoteSlot) : null;
                final Bundle guest2Args = guest2Slot != null
                        ? baseArgs("guest2", p2, peer, guest2Slot) : null;

                Future<Bundle> mainF = mPool.submit(() -> callProbe(
                        BaseStubProvider.M_RUN_LOCATION_PROBE, mainArgs));
                Future<Bundle> remoteF = remoteArgs != null
                        ? mPool.submit(() -> callProbe(
                        BaseStubProvider.M_RUN_LOCATION_PROBE, remoteArgs)) : null;
                Future<Bundle> guest2F = guest2Args != null
                        ? mPool.submit(() -> callProbe(
                        BaseStubProvider.M_RUN_LOCATION_PROBE, guest2Args)) : null;

                Bundle mainRes = await(mainF, "main");
                Bundle remoteRes = remoteF != null ? await(remoteF, "remote") : null;
                Bundle guest2Res = guest2F != null ? await(guest2F, "guest2") : null;
                if (!probeReceiptOk(mainRes, "main")) {
                    throw new IllegalStateException("main probe failed");
                }
                if (dual && !probeReceiptOk(remoteRes, "remote")) {
                    throw new IllegalStateException("remote probe failed");
                }
                if (dual && !probeReceiptOk(guest2Res, "guest2")) {
                    throw new IllegalStateException("guest2 probe failed");
                }
                appendDiagLines(mainRes);
                if (dual) {
                    appendDiagLines(remoteRes);
                    appendDiagLines(guest2Res);
                }
                boolean rulesOk = rulesExact(mainRes, scene)
                        && (!dual || (rulesExact(remoteRes, scene)
                        && rulesExact(guest2Res, scene)));
                boolean guestRulesOk = strictBool(mainRes, "guestRulesOk")
                        && (!dual || (strictBool(remoteRes, "guestRulesOk")
                        && strictBool(guest2Res, "guestRulesOk")));
                // P5-PROBE P1-11：单进程场景同样要求 main 的 crossProcessOk 显式为
                // true，绝不以 fail-open 默认 true 放行缺失字段。
                boolean crossOk = strictBool(mainRes, "crossProcessOk")
                        && (!dual || (strictBool(remoteRes, "crossProcessOk")
                        && strictBool(guest2Res, "crossProcessOk")));
                boolean teardownOk = strictBool(mainRes, "teardownOk")
                        && (!dual || (strictBool(remoteRes, "teardownOk")
                        && strictBool(guest2Res, "teardownOk")));
                boolean evidenceOk = !"neg_gnss_cell_mismatch".equals(scene)
                        || strictBool(mainRes, "mismatchEvidence");
                if (!rulesOk || !guestRulesOk) {
                    throw new IllegalStateException("probe rule vector failed");
                }
                if (!crossOk) {
                    throw new IllegalStateException("cross-process assertion failed");
                }
                if (!teardownOk) {
                    throw new IllegalStateException("probe teardown failed");
                }
                if (!evidenceOk) {
                    throw new IllegalStateException("mismatch evidence missing");
                }
                ok = true;
                diag("LOC_HOST_RESULT run_id=" + mRunId + " scene=" + scene
                        + " main=" + summary(mainRes)
                        + " remote=" + summary(remoteRes)
                        + " guest2=" + summary(guest2Res));
                Log.i(TAG, "LOC_SUMMARY_RESULT run_id=" + mRunId + " scene=" + scene
                        + " main=" + summary(mainRes)
                        + " remote=" + summary(remoteRes)
                        + " guest2=" + summary(guest2Res));
            } finally {
                if (snap1 != null) {
                    snap1.close();
                }
                if (snap2 != null) {
                    snap2.close();
                }
            }
        } catch (Throwable t) {
            ok = false;
            Log.e(TAG, "LOC_HOST_FAIL run_id=" + mRunId + " scene=" + scene
                    + " err=" + t.getClass().getSimpleName());
        } finally {
            // 每次场景后清除所有已触达的客体配置；任一清理/遥测失败都传导到最终 ok。
            boolean cleanupOk = clearTouchedProfiles();
            boolean preOk = ok && cleanupOk && mDiagOk;
            boolean doneOk = diag("LOC_HOST_DONE run_id=" + mRunId + " scene=" + scene
                    + " ok=" + preOk + " cleanupOk=" + cleanupOk
                    + " diagOk=" + mDiagOk);
            ok = preOk && doneOk;
            Log.i(TAG, "LOC_SUMMARY_DONE run_id=" + mRunId + " scene=" + scene
                    + " ok=" + ok + " cleanupOk=" + cleanupOk);
            Log.i(TAG, "LOC_SCENE_END run_id=" + mRunId + " scene=" + scene
                    + " ok=" + ok);
            mPool.shutdownNow();
            runOnUiThread(this::finish);
        }
    }

    /**
     * P5-PROBE P1-11：回执成功判定只接受显式类型化的 ok/dispatchOk/slotOk，并且
     * role/scene 必须与本轮调用精确绑定——任何缺失/错误类型/未知角色都直接拒绝，
     * 绝不用 fail-open 默认值。
     */
    private boolean probeReceiptOk(Bundle b, String expectedRole) {
        if (b == null) {
            return false;
        }
        if (!strictBool(b, "ok") || !strictBool(b, "dispatchOk")
                || !strictBool(b, "slotOk")) {
            return false;
        }
        Object role = b.get("role");
        if (!(role instanceof String) || !expectedRole.equals(role)) {
            return false;
        }
        Object scene = b.get("scene");
        return scene instanceof String && mScene.equals(scene);
    }

    /** 影响成功判定的回执字段必须是显式 Boolean；缺失/错误类型即拒绝。 */
    private static boolean strictBool(Bundle b, String key) {
        Object v = b == null ? null : b.get(key);
        if (!(v instanceof Boolean)) {
            throw new IllegalArgumentException("receipt " + key + " must be Boolean");
        }
        return (Boolean) v;
    }

    private static boolean rulesExact(Bundle b, String scene) {
        if (b == null) {
            return false;
        }
        String target = targetRule(scene);
        for (String k : new String[]{"L01", "L02", "L03", "L04",
                "L05", "L06", "L07", "L08"}) {
            String v = b.getString(k);
            if (v == null || "UNKNOWN".equals(v)) {
                return false;
            }
            if (target != null && target.equals(k)) {
                if (!"HIT".equals(v)) {
                    return false;
                }
            } else if (!"CLEAR".equals(v)) {
                return false;
            }
        }
        return true;
    }

    private static String targetRule(String scene) {
        switch (scene) {
            case "neg_mock_flag":
                return "L01";
            case "neg_divergent_provider":
                return "L03";
            case "neg_jump":
                return "L05";
            case "neg_bad_nmea_checksum":
                return "L07";
            case "neg_gnss_cell_mismatch":
                return "L08";
            default:
                return null;
        }
    }

    private void appendDiagLines(Bundle b) {
        // P5-PROBE P1-11：显式开启 diagLog 时，缺失诊断行必须显式判失败，
        // 绝不允许“没有诊断数据”被当成成功路径。
        if (b == null) {
            if (mDiag) {
                mDiagOk = false;
                Log.e(TAG, "LOC_HOST_DIAG_LINES_MISSING run_id=" + mRunId
                        + " scene=" + mScene + " reason=null_bundle");
            }
            return;
        }
        String[] lines = b.getStringArray("diagLines");
        if (lines == null || lines.length == 0) {
            if (mDiag) {
                mDiagOk = false;
                Object roleField = b.get("role");
                Log.e(TAG, "LOC_HOST_DIAG_LINES_MISSING run_id=" + mRunId
                        + " scene=" + mScene + " role="
                        + (roleField instanceof String ? roleField : "unknown"));
            }
            return;
        }
        for (String line : lines) {
            if (line != null && !line.isEmpty()) {
                mDiagOk &= diag(line);
            }
        }
    }

    private Bundle await(Future<Bundle> f, String role) {
        try {
            return f.get(75L, TimeUnit.SECONDS);
        } catch (Throwable t) {
            Log.e(TAG, "LOC_HOST_PROBE_TIMEOUT role=" + role, t);
            return null;
        }
    }

    private String summary(Bundle b) {
        if (b == null) {
            return "null";
        }
        return "ok=" + b.getBoolean("ok")
                + ",L01=" + b.getString("L01")
                + ",L02=" + b.getString("L02")
                + ",L03=" + b.getString("L03")
                + ",L04=" + b.getString("L04")
                + ",L05=" + b.getString("L05")
                + ",L06=" + b.getString("L06")
                + ",L07=" + b.getString("L07")
                + ",L08=" + b.getString("L08");
    }

    // ------------------------------------------------------------ 编排

    private void setProfile(VirtualLocationProfile p) throws Exception {
        // 先记账再下发：即使下发失败，finally 也必须尝试清理。
        mTouched.add(p.pkg());
        Bundle req = new Bundle();
        req.putString("pkg", p.pkg());
        req.putBundle("profile", p.toBundle());
        // P5-GATE-3：把本轮 runId/scene 一起下发，registry 在内存表发布瞬间发射
        // 绑定回执；即使随后槽位推送失败，runner 也能确认本轮发生过该变更。
        req.putString("run_id", mRunId);
        req.putString("scene", mScene);
        Bundle out;
        try {
            out = HostControl.call(this, RegistryProvider.M_SET_LOCATION_PROFILE, req);
        } catch (Throwable t) {
            Log.e(TAG, "LOC_HOST_PROFILE_PUBLISH_FAIL run_id=" + mRunId
                    + " scene=" + mScene + " pkg=" + p.pkg()
                    + " registryVersion=-1 hostPid=" + android.os.Process.myPid());
            throw t;
        }
        boolean ok = out != null && strictBool(out, "ok");
        long version = out != null ? out.getLong("registryVersion", -1L) : -1L;
        int pushed = out != null ? out.getInt("pushed", -1) : -1;
        // P5-GATE-3：成功与失败都必须先发回执（含版本、推送数与宿主 PID）。
        Log.i(TAG, "LOC_HOST_PROFILE_PUBLISH run_id=" + mRunId + " scene=" + mScene
                + " pkg=" + p.pkg() + " ok=" + ok
                + " registryVersion=" + version + " pushed=" + pushed
                + " hostPid=" + android.os.Process.myPid());
        Log.i(TAG, "LOC_HOST_PROFILE pkg=" + p.pkg() + " enabled=" + p.isEnabled()
                + " faultMask=" + p.faultMask() + " profileHash=" + p.profileHash12()
                + " run_id=" + mRunId + " registryVersion=" + version
                + " pushed=" + pushed);
        if (!ok) {
            throw new IllegalStateException("set profile failed: " + p.pkg()
                    + " err=" + (out != null ? out.getString("error") : "null"));
        }
    }

    /** @return true 表示全部清理成功；任一失败都返回 false。 */
    private boolean clearTouchedProfiles() {
        boolean allOk = true;
        for (String pkg : new java.util.ArrayList<>(mTouched)) {
            try {
                final int[] expected = expectedSlots(pkg);
                Bundle req = new Bundle();
                req.putString("pkg", pkg);
                if (expected.length > 0) {
                    req.putIntArray("expected_slots", expected);
                }
                Bundle out = HostControl.call(this,
                        RegistryProvider.M_CLEAR_LOCATION_PROFILE, req);
                boolean ok = verifyCleared(out, pkg, expected);
                allOk &= ok;
                diag("LOC_HOST_CLEANUP run_id=" + mRunId + " scene=" + mScene
                        + " pkg=" + pkg + " ok=" + ok
                        + " targets=" + (out != null ? out.getInt("targets", -1) : -1)
                        + " expected=" + expected.length
                        + " existed=" + (out != null && out.getBoolean("found")));
                Log.i(TAG, "LOC_SUMMARY_CLEANUP run_id=" + mRunId + " scene=" + mScene
                        + " pkg=" + pkg + " ok=" + ok
                        + " targets=" + (out != null ? out.getInt("targets", -1) : -1)
                        + " expected=" + expected.length);
                if (!ok) {
                    Log.e(TAG, "LOC_HOST_CLEANUP_FAIL run_id=" + mRunId
                            + " pkg=" + pkg + " err="
                            + (out != null ? out.getString("error") : "null"));
                }
            } catch (Throwable t) {
                allOk = false;
                Log.e(TAG, "LOC_HOST_CLEANUP_FAIL run_id=" + mRunId + " scene=" + mScene
                        + " pkg=" + pkg, t);
            }
        }
        return allOk;
    }

    /**
     * P0-04：APK 必须先经 StagingValidator 固定只读 FD 与 (sha256, dev, ino, size)，
     * 之后装载端复核同一 inode；绝不让未校验的路径进入装载链。
     */
    private StagingValidator.Snapshot requireSnapshot(String key, String path) {
        if (path == null || path.isEmpty()) {
            throw new IllegalArgumentException(key + " required");
        }
        StagingValidator.Snapshot snap = StagingValidator.validateSnapshot(this, path, null);
        if (snap == null) {
            throw new IllegalArgumentException("staged snapshot rejected: " + key + "=" + path);
        }
        return snap;
    }

    private Bundle load(String pkg, StagingValidator.Snapshot snap, String role)
            throws Exception {
        if (snap == null) {
            throw new IllegalArgumentException("snapshot required for " + role);
        }
        Bundle in = new Bundle();
        in.putString("apk", snap.path);
        in.putString("pkg", pkg);
        // 固定的只读 FD + 期望摘要/inode：装载端必须复核到同一对象。
        in.putParcelable("apk_pfd", snap.pfd);
        in.putString("expect_apk_digest", snap.sha256);
        in.putLong("expect_apk_dev", snap.dev);
        in.putLong("expect_apk_ino", snap.ino);
        in.putLong("expect_apk_size", snap.size);
        Bundle out = HostControl.call(this,
                RegistryProvider.M_LOAD_GUEST_IN_SLOT, in);
        if (out == null || !out.getBoolean("ok")
                || !out.getBoolean("dispatchOk", false)) {
            throw new IllegalStateException("load failed pkg=" + pkg + " role=" + role
                    + " dispatchOk=" + (out != null && out.getBoolean("dispatchOk"))
                    + " err=" + (out != null ? out.getString("error") : "null"));
        }
        logSlot(role, pkg, out);
        rememberLoaded(pkg, role, out);
        return out;
    }

    private Bundle ensureRemote(String pkg) throws Exception {
        Bundle in = new Bundle();
        in.putString("pkg", pkg);
        in.putString("process", pkg + ":remote");
        Bundle out = HostControl.call(this,
                RegistryProvider.M_ENSURE_GUEST_PROCESS, in);
        if (out == null || !out.getBoolean("ok")
                || !out.getBoolean("dispatchOk", false)) {
            throw new IllegalStateException("ensure remote failed pkg=" + pkg
                    + " dispatchOk=" + (out != null && out.getBoolean("dispatchOk"))
                    + " err=" + (out != null ? out.getString("error") : "null"));
        }
        logSlot("remote", pkg, out);
        rememberLoaded(pkg, "remote", out);
        return out;
    }

    private void rememberLoaded(String pkg, String role, Bundle out) {
        if (out == null) {
            return;
        }
        int slot = out.getInt("slot", -1);
        int pid = out.getInt("pid", -1);
        int generation = out.getInt("generation", -1);
        if (slot < 0 || generation <= 0) {
            return;
        }
        synchronized (mLoaded) {
            for (LoadedSlot l : mLoaded) {
                if (l.pkg.equals(pkg) && l.slot == slot
                        && l.generation == generation) {
                    return;
                }
            }
            mLoaded.add(new LoadedSlot(pkg, role, slot, pid, generation));
        }
    }

    /** 本场景为该 pkg 实际装载过的槽位（去重、按槽位排序）。 */
    private int[] expectedSlots(String pkg) {
        java.util.TreeSet<Integer> slots = new java.util.TreeSet<>();
        synchronized (mLoaded) {
            for (LoadedSlot l : mLoaded) {
                if (l.pkg.equals(pkg)) {
                    slots.add(l.slot);
                }
            }
        }
        int[] out = new int[slots.size()];
        int i = 0;
        for (int v : slots) {
            out[i++] = v;
        }
        return out;
    }

    private LoadedSlot loadedFor(String pkg, int slot) {
        synchronized (mLoaded) {
            for (LoadedSlot l : mLoaded) {
                if (l.pkg.equals(pkg) && l.slot == slot) {
                    return l;
                }
            }
        }
        return null;
    }

    /**
     * P5-PROBE-7：清理回执必须逐槽覆盖本场景实际装载的每个活体槽位，并且每个
     * 槽位都返回精确版本、appliedActive=false、teardownOk=true。绝不接受目标数
     * 为 0 或缺漏槽位的聚合 ok=true。
     */
    private boolean verifyCleared(Bundle out, String pkg, int[] expected) {
        if (out == null || !out.getBoolean("ok")) {
            return false;
        }
        final long version = out.getLong("registryVersion", -1L);
        if (expected.length == 0) {
            return true;
        }
        if (version <= 0L || out.getInt("targets", 0) < expected.length) {
            return false;
        }
        android.os.Parcelable[] raw = out.getParcelableArray("clearedSlots");
        if (raw == null) {
            return false;
        }
        for (int slot : expected) {
            final LoadedSlot want = loadedFor(pkg, slot);
            boolean found = false;
            for (android.os.Parcelable p : raw) {
                if (!(p instanceof Bundle)) {
                    continue;
                }
                Bundle e = (Bundle) p;
                if (e.getInt("slot", -1) != slot
                        || !e.getBoolean("ok")
                        || e.getBoolean("appliedActive", true)
                        || !e.getBoolean("teardownOk")
                        || e.getLong("appliedVersion", -2L) != version) {
                    continue;
                }
                if (want != null && want.pid > 0
                        && e.getInt("pid", -1) != want.pid) {
                    continue;
                }
                if (want != null && e.getInt("generation", -1) != want.generation) {
                    continue;
                }
                found = true;
                break;
            }
            if (!found) {
                Log.e(TAG, "LOC_HOST_CLEANUP_COVER_FAIL run_id=" + mRunId
                        + " scene=" + mScene + " pkg=" + pkg + " slot=" + slot);
                return false;
            }
        }
        return true;
    }

    private void logSlot(String role, String pkg, Bundle out) {
        diag("LOC_HOST run_id=" + mRunId + " scene=" + mScene
                + " role=" + role + " pkg=" + pkg
                + " pid=" + out.getInt("pid")
                + " slot=" + out.getInt("slot")
                + " generation=" + out.getInt("generation")
                + " process=" + out.getString("process"));
        Log.i(TAG, "LOC_SUMMARY_SLOT run_id=" + mRunId + " scene=" + mScene
                + " role=" + role + " pkg=" + pkg
                + " pid=" + out.getInt("pid")
                + " slot=" + out.getInt("slot")
                + " generation=" + out.getInt("generation"));
    }

    /** 原始诊断行只在显式 diagLog=true 时进受保护 :hs 遥测。 */
    private boolean diag(String line) {
        if (!mDiag) {
            return true;
        }
        boolean ok = DiagGateProvider.append(this, mRunId, mScene, "I", line);
        if (!ok) {
            mDiagOk = false;
            Log.w(TAG, "LOC_DIAG_STORE_FAIL run_id=" + mRunId + " scene=" + mScene);
        }
        return ok;
    }

    /**
     * 探针调用一律经 :hs 转发：主机令牌+PID -> 活体预留复核 -> 槽位能力令牌。
     * 槽位 Provider 不再接受任何非 :hs 进程的特权 call()。
     */
    private Bundle callProbe(String slotMethod, Bundle args) {
        String registryMethod;
        if (BaseStubProvider.M_LOCATION_SNAPSHOT.equals(slotMethod)) {
            registryMethod = RegistryProvider.M_FORWARD_LOCATION_SNAPSHOT;
        } else if (BaseStubProvider.M_RUN_LOCATION_PROBE.equals(slotMethod)) {
            registryMethod = RegistryProvider.M_FORWARD_LOCATION_PROBE;
        } else {
            Log.e(TAG, "LOC_HOST_CALL_REJECT method=" + slotMethod);
            return null;
        }
        try {
            return HostControl.call(this, registryMethod, args);
        } catch (Throwable t) {
            Log.e(TAG, "LOC_HOST_CALL_FAIL method=" + slotMethod + " role="
                    + (args != null ? args.getString("role") : null), t);
            return null;
        }
    }

    private Bundle baseArgs(String role, VirtualLocationProfile p, Bundle peer,
                            Bundle slotInfo) {
        Bundle b = new Bundle();
        b.putString("run_id", mRunId);
        b.putString("scene", mScene);
        b.putString("role", role);
        b.putString("pkg", p.pkg());
        // P5-REG：探针入口与 loadGuest 相同的四元组（slot/process/generation/pkg），
        // 由槽位控制方法在槽位进程内逐项复核，缺项或错代次直接拒绝。
        int slot = slotInfo.getInt("slot", -1);
        b.putInt("slot", slot);
        b.putInt("generation", slotInfo.getInt("generation", -1));
        // 客体真实进程名（main=pkg、remote=pkg:remote、guest2=pkg2）；
        // 与槽位进程内 Application.getProcessName() 完全一致。
        String proc = slotInfo.getString("process");
        if (proc == null || proc.isEmpty()) {
            proc = p.pkg();
        }
        b.putString("process", proc);
        b.putString("fault_mode", p.faultMode());
        // P5-PROBE-1：只透传入口显式类型化的 diagLog，绝不内部强行置 true。
        b.putBoolean("diagLog", mDiag);
        b.putDouble("expected_lat", p.baseLat());
        b.putDouble("expected_lon", p.baseLon());
        b.putDouble("expected_alt", p.baseAltM());
        b.putInt("expected_mcc", p.mcc());
        b.putInt("expected_mnc", p.mnc());
        b.putInt("expected_tac", p.tac());
        b.putInt("expected_ci", p.ci());
        b.putInt("expected_pci", p.pci());
        b.putInt("expected_rsrp", p.rsrp());
        b.putInt("expected_earfcn", p.earfcn());
        b.putString("expected_ssid", p.wifiSsid());
        b.putString("expected_bssid", p.wifiBssid());
        b.putInt("expected_wifi_freq", p.wifiFreqMhz());
        b.putInt("expected_wifi_rssi", p.wifiRssi());
        int n = p.neighborCount();
        String[] ns = new String[n];
        String[] nb = new String[n];
        int[] nf = new int[n];
        int[] nr = new int[n];
        for (int i = 0; i < n; i++) {
            ns[i] = p.neighborSsid(i);
            nb[i] = p.neighborBssid(i);
            nf[i] = p.neighborFreqMhz(i);
            nr[i] = p.neighborRssi(i);
        }
        b.putStringArray("expected_neighbor_ssid", ns);
        b.putStringArray("expected_neighbor_bssid", nb);
        b.putIntArray("expected_neighbor_freq", nf);
        b.putIntArray("expected_neighbor_rssi", nr);
        // P5-PROBE-2：peer 比对值是跨进程比对的私有输入，与诊断遥测解耦——
        // diagLog=false 时仍必须在内部传递，否则 coherent 永远无法完成比对；
        // 但它们绝不进入诊断流，也绝不写入共享 logd。
        if (peer != null && peer.getBoolean("ok")
                && peer.containsKey("lat") && peer.containsKey("lon")) {
            b.putDouble("peer_lat", peer.getDouble("lat"));
            b.putDouble("peer_lon", peer.getDouble("lon"));
            b.putLong("peer_elapsed_ns", peer.getLong("elapsedNanos"));
        }
        return b;
    }

    // ------------------------------------------------------------ 严格参数解析

    private static String optString(Bundle in, String key, String def) {
        if (in == null || !in.containsKey(key)) {
            return def;
        }
        Object v = in.get(key);
        if (v == null) {
            throw new IllegalArgumentException("extra " + key + " is explicitly null");
        }
        if (!(v instanceof String)) {
            throw new IllegalArgumentException("extra " + key + " must be String");
        }
        return (String) v;
    }

    /** P5-PROBE-1：只接受显式 Boolean，字符串 "true"/"false" 一律拒绝。 */
    private static boolean optStrictBool(Bundle in, String key, boolean def) {
        if (in == null || !in.containsKey(key)) {
            return def;
        }
        Object v = in.get(key);
        if (!(v instanceof Boolean)) {
            throw new IllegalArgumentException("extra " + key + " must be Boolean");
        }
        return (Boolean) v;
    }

    private static boolean optBool(Bundle in, String key, boolean def) {
        if (in == null || !in.containsKey(key)) {
            return def;
        }
        Object v = in.get(key);
        if (v == null) {
            throw new IllegalArgumentException("extra " + key + " is explicitly null");
        }
        if (v instanceof Boolean) {
            return (Boolean) v;
        }
        if (v instanceof String) {
            if ("true".equals(v)) {
                return true;
            }
            if ("false".equals(v)) {
                return false;
            }
        }
        throw new IllegalArgumentException("extra " + key + " must be Boolean");
    }

    // ------------------------------------------------------------ profile

    private VirtualLocationProfile profile1(String fault) {
        return VirtualLocationProfile.beijingPreset(PKG1)
                .anchorWallMs(System.currentTimeMillis())
                .anchorElapsedNanos(SystemClock.elapsedRealtimeNanos())
                .faultMode(fault)
                .build();
    }

    private VirtualLocationProfile profile2(String fault) {
        return VirtualLocationProfile.shanghaiPreset(PKG2)
                .anchorWallMs(System.currentTimeMillis())
                .anchorElapsedNanos(SystemClock.elapsedRealtimeNanos())
                .faultMode(fault)
                .build();
    }

    private static String faultForScene(String scene) {
        if ("neg_mock_flag".equals(scene)) {
            return VirtualLocationProfile.FAULT_MOCK_FLAG;
        }
        if ("neg_divergent_provider".equals(scene)) {
            return VirtualLocationProfile.FAULT_DIVERGENT_PROVIDER;
        }
        if ("neg_jump".equals(scene)) {
            return VirtualLocationProfile.FAULT_JUMP;
        }
        if ("neg_bad_nmea_checksum".equals(scene)) {
            return VirtualLocationProfile.FAULT_BAD_NMEA_CHECKSUM;
        }
        if ("neg_gnss_cell_mismatch".equals(scene)) {
            return VirtualLocationProfile.FAULT_GNSS_CELL_MISMATCH;
        }
        return VirtualLocationProfile.FAULT_NONE;
    }
}
