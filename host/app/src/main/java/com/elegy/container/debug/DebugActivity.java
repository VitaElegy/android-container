package com.elegy.container.debug;

import android.app.Activity;
import android.app.Application;
import android.content.ContentResolver;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.util.Log;
import android.widget.TextView;

import com.elegy.container.core.HiddenApi;
import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;

import java.io.File;

/**
 * 冒烟入口：adb 启动本 Activity，所有关键结论以 "SMOKE " 前缀写入 logcat。
 * 不依赖 UI 操作，便于脚本化验收。
 */
public class DebugActivity extends Activity {

    private static final String TAG = "Container";

    private final StringBuilder mBuf = new StringBuilder();
    private TextView mText;

    /** 门禁用：--es config_model X 时向 :hs 提交一次非默认配置。 */
    private void setVirtualConfig(String model, String runId) {
        if (model == null) return;
        try {
            Bundle request = new Bundle();
            request.putString("payload", "model=" + model);
            Bundle out = HostControl.call(this, RegistryProvider.M_SET_VIRTUAL_CONFIG, request);
            Log.i(TAG, "CONFIG_SET model=" + model + " version=" + out.getLong("version", -1)
                    + " ok=" + out.getBoolean("ok") + " targets=" + out.getInt("targets")
                    + " run_id=" + runId);
        } catch (RuntimeException t) {
            Log.w(TAG, "CONFIG_SET failed", t);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        if (getIntent() != null && getIntent().getBooleanExtra("seccomp_probe", false)) {
            new Thread(() -> Log.i(TAG, "SECCOMP2 "
                    + com.elegy.container.core.NativeIo.nativeSeccompProbe2())).start();
        }
        super.onCreate(savedInstanceState);
        if (!HostControl.requireTrustedActivityIngress(this, "DebugActivity")) {
            return;
        }
        String configModel = getIntent().getStringExtra("config_model");
        if (configModel != null && !getIntent().hasExtra("guest_apk")) {
            String runId = getIntent().getStringExtra("run_id");
            new Thread(() -> {
                setVirtualConfig(configModel, runId);
                runOnUiThread(this::finish);
            }, "config-set").start();
            return;
        }
        mText = new TextView(this);
        mText.setTextSize(10f);
        mText.setPadding(24, 48, 24, 24);
        setContentView(mText);

        final Req req = Req.from(this, getIntent());
        handleDiagnostics(getIntent());
        if (req.guestApk != null && mSmokeRunning.compareAndSet(false, true)) {
            if (!acceptRun(req)) {
                mSmokeRunning.set(false);
                req.close();
            } else {
                new Thread(() -> {
                    try {
                        setVirtualConfig(configModel, req.runId);
                        runSmoke(req);
                    } finally {
                        mSmokeRunning.set(false);
                    }
                }, "smoke").start();
            }
        } else {
            req.close();
        }
    }



    /* 进程级：多次 Activity 实例共享同一运行锁和 128 项去重表。 */
    private static final java.util.concurrent.atomic.AtomicBoolean mSmokeRunning =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final int MAX_RUN_IDS = 128;
    private static final java.util.LinkedHashMap<String, Boolean> mAcceptedRunIds =
            new java.util.LinkedHashMap<String, Boolean>(16, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<String, Boolean> e) {
                    return size() > MAX_RUN_IDS;
                }
            };

    /** 仅在全部暂存校验通过后才登记 run_id；无效请求绝不占用 ID。 */
    private boolean acceptRun(Req req) {
        if (req == null || !req.accepted()) {
            Log.e(TAG, "SMOKE_REJECT_STAGING run_id="
                    + (req != null ? req.runId : null));
            return false;
        }
        if (req.runId == null) {
            return true;
        }
        synchronized (mAcceptedRunIds) {
            if (mAcceptedRunIds.containsKey(req.runId)) {
                Log.i(TAG, "SMOKE_DUP run_id=" + req.runId);
                return false;
            }
            mAcceptedRunIds.put(req.runId, Boolean.TRUE);
            return true;
        }
    }

    private static final class Req {
        final String guestApk;
        final String guest2Apk;
        final String splitApk;
        final String splitApk2;
        final String guestPkg;
        final String guest2Pkg;
        final boolean loadGuest;
        final boolean decodeTest;
        final boolean launchGuest;
        final boolean invalid;
        final String runId;
        // 已验证只读快照：FD 必须持有到装载结束（runSmoke finally 统一关闭）。
        final StagingValidator.Snapshot guestSnap;
        final StagingValidator.Snapshot guest2Snap;
        final StagingValidator.Snapshot splitSnap;
        final StagingValidator.Snapshot split2Snap;

        private Req(android.content.Intent i, StagingValidator.Snapshot guestSnap,
                    StagingValidator.Snapshot guest2Snap, StagingValidator.Snapshot splitSnap,
                    StagingValidator.Snapshot split2Snap) {
            this.guestSnap = guestSnap;
            this.guest2Snap = guest2Snap;
            this.splitSnap = splitSnap;
            this.split2Snap = split2Snap;
            this.guestApk = guestSnap != null ? guestSnap.path : null;
            this.guest2Apk = guest2Snap != null ? guest2Snap.path : null;
            this.splitApk = splitSnap != null ? splitSnap.path : null;
            this.splitApk2 = split2Snap != null ? split2Snap.path : null;
            this.guestPkg = i != null && i.getStringExtra("guest_pkg") != null
                    ? i.getStringExtra("guest_pkg") : "com.elegy.guestapp";
            this.guest2Pkg = i != null && i.getStringExtra("guest2_pkg") != null
                    ? i.getStringExtra("guest2_pkg") : "com.elegy.guestapp2";
            this.loadGuest = i != null && i.getBooleanExtra("load_guest", false);
            boolean bad = false;
            String[][] reqs = {
                    {"guest_apk", guestApk},
                    {"guest2_apk", guest2Apk},
                    {"split_apk", splitApk},
                    {"split_apk2", splitApk2},
            };
            for (String[] r : reqs) {
                String raw = i != null ? i.getStringExtra(r[0]) : null;
                if (raw != null && r[1] == null) {
                    bad = true;
                    Log.e(TAG, "STAGING_REJECT_EXTRA " + r[0]);
                }
            }
            this.invalid = bad;
            this.decodeTest = i != null && i.getBooleanExtra("decode_test", false);
            this.launchGuest = i != null && i.getBooleanExtra("launch_guest", false);
            this.runId = i != null ? i.getStringExtra("run_id") : null;
        }

        boolean accepted() {
            return !invalid && guestApk != null;
        }

        static Req from(android.content.Context ctx, android.content.Intent i) {
            return new Req(i,
                    StagingValidator.validateSnapshot(ctx, safe(i, "guest_apk"),
                            sha(i, "guest_apk_sha256", "guest_sha256")),
                    StagingValidator.validateSnapshot(ctx, safe(i, "guest2_apk"),
                            sha(i, "guest2_apk_sha256", "guest2_sha256")),
                    StagingValidator.validateSnapshot(ctx, safe(i, "split_apk"),
                            sha(i, "split_apk_sha256", "split_sha256")),
                    StagingValidator.validateSnapshot(ctx, safe(i, "split_apk2"),
                            sha(i, "split_apk2_sha256", "split2_sha256")));
        }

        /** 关闭所有固定只读 FD；多次调用安全。 */
        void close() {
            if (guestSnap != null) guestSnap.close();
            if (guest2Snap != null) guest2Snap.close();
            if (splitSnap != null) splitSnap.close();
            if (split2Snap != null) split2Snap.close();
        }

        private static String sha(android.content.Intent i, String... keys) {
            if (i == null) return null;
            for (String k : keys) {
                String v = i.getStringExtra(k);
                if (v != null) return v;
            }
            return null;
        }

        private static String safe(android.content.Intent i, String key) {
            return i == null ? null : i.getStringExtra(key);
        }
    }

    private void postHostKeepNotification() {
        try {
            android.app.NotificationManager nm =
                    getSystemService(android.app.NotificationManager.class);
            android.app.NotificationChannel ch = new android.app.NotificationChannel(
                    "host_keep", "host", android.app.NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
            android.app.Notification n = new android.app.Notification.Builder(this,
                    "host_keep").setSmallIcon(android.R.drawable.ic_dialog_info)
                    .setContentTitle("host").build();
            nm.notify("host_keep", 1, n);
        } catch (Throwable ignored) {
        }
    }

    private void handleDiagnostics(android.content.Intent intent) {
        postHostKeepNotification();
        if (intent == null) {
            return;
        }
        com.elegy.container.core.HiddenApi.ensureExempt();
        parseAxmlIfRequested(intent);
        if (intent.getBooleanExtra("fortify_negative", false)) {
            new Thread(() -> {
                try {
                    String root = getDataDir() + "/guests/com.elegy.fortify";
                    com.elegy.container.core.NativeIo.nativeInstall(root, "com.elegy.fortify");
                    String r = com.elegy.container.core.NativeIo.nativeFortifyNegative();
                    Log.i(TAG, "FORTIFY_NEG " + r);
                } catch (Throwable t) {
                    Log.e(TAG, "FORTIFY_NEG_FAIL", t);
                }
            }, "fortify-neg").start();
        }
        if (intent.getBooleanExtra("jni_negative", false)) {
            boolean ok = com.elegy.container.core.HiddenApi.nativeOnlyProbe();
            Log.i(TAG, "HIDDEN_API_JNI_DENIED result=" + ok);
        }
    }

    private void parseAxmlIfRequested(android.content.Intent intent) {
        if (intent == null || intent.getStringExtra("parse_axml") == null) {
            return;
        }
        StagingValidator.Snapshot snap = null;
        try {
            // P0-04：UTF-8 AXML 探针只读 StagingValidator 固定的只读 FD
            // （O_NOFOLLOW + fstat，摘要在同一 FD 上已复算），流式读完即关闭，
            // 绝不按路径重开。
            snap = StagingValidator.validateSnapshot(this,
                    intent.getStringExtra("parse_axml"),
                    intent.getStringExtra("parse_axml_sha256"));
            if (snap == null) {
                return;
            }
            byte[] data = StagingValidator.readAllFd(snap.pfd, 4 * 1024 * 1024);
            com.elegy.container.manifest.BinaryManifest.Manifest mf =
                    com.elegy.container.manifest.BinaryManifest.parse(data);
            String act = mf.components.isEmpty() ? "none" : mf.components.get(0).name;
            Log.i(TAG, "MANIFEST_UTF8 pkg=" + mf.packageName
                    + " appLabel=" + mf.applicationLabel + " activity=" + act
                    + " source=fixed-fd");
        } catch (Throwable t) {
            Log.e(TAG, "MANIFEST_UTF8_FAIL", t);
        } finally {
            if (snap != null) {
                snap.close();
            }
        }
    }

    @Override
    protected void onNewIntent(android.content.Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        // P5-REG-2：每次重新投递都必须消费一个新的、绑定本类名的 nonce；
        // 绝不调用 getLaunchedFromUid() 复用首次启动的内核授权。
        if (!HostControl.requireRedeliveryNonce(this, intent)) {
            return;
        }
        final Req req = Req.from(this, intent);
        handleDiagnostics(intent);
        if (req.guestApk != null && mSmokeRunning.compareAndSet(false, true)) {
            if (!acceptRun(req)) {
                mSmokeRunning.set(false);
                req.close();
            } else {
                new Thread(() -> {
                    try {
                        runSmoke(req);
                    } finally {
                        mSmokeRunning.set(false);
                    }
                }, "smoke-repeat").start();
            }
        } else {
            req.close();
        }
    }

    private void runSmoke(Req req) {
        try {
            runSmokeInner(req);
        } finally {
            req.close();
        }
    }

    private void runSmokeInner(Req req) {
        final String guestApk = req.guestApk;
        final String guest2Apk = req.guest2Apk;
        final String splitApk = req.splitApk;
        final String splitApk2 = req.splitApk2;
        if (req.invalid || guestApk == null
                || (req.guest2Apk != null && guest2Apk == null)
                || (req.splitApk != null && splitApk == null)
                || (req.splitApk2 != null && splitApk2 == null)) {
            line("REJECTED invalid staging path");
            return;
        }
        final String loadPkg = req.guestPkg;
        Log.i(TAG, "SMOKE BEGIN run_id=" + req.runId + " sdk="
                + android.os.Build.VERSION.SDK_INT);
        line("run_id=" + req.runId);
        line("process=" + Application.getProcessName()
                + " pid=" + Process.myPid() + " uid=" + Process.myUid());
        line("sdk=" + android.os.Build.VERSION.SDK_INT
                + " release=" + android.os.Build.VERSION.RELEASE
                + " model=" + android.os.Build.MODEL);

        String buildInfo;
        try {
            buildInfo = HiddenApi.nativeBuildInfo();
        } catch (Throwable t) {
            buildInfo = "ERR " + t;
        }
        line("native=" + buildInfo);

        boolean jniProbe;
        try {
            jniProbe = HiddenApi.nativeProbeActivityThread();
        } catch (Throwable t) {
            jniProbe = false;
        }
        line("jni_probe_atm=" + jniProbe);

        long t0 = System.currentTimeMillis();
        boolean exempt = HiddenApi.ensureExempt();
        line("hidden_exempt=" + exempt + " cost=" + (System.currentTimeMillis() - t0) + "ms");

        String atm;
        try {
            Object o = HiddenApi.callStatic("android.app.ActivityThread",
                    "currentActivityThread", new Class<?>[0]);
            atm = o != null ? o.getClass().getName() + "@" + Integer.toHexString(o.hashCode()) : "null";
        } catch (Throwable t) {
            atm = "ERR " + t;
        }
        line("reflect_atm=" + atm);

        ContentResolver cr = getContentResolver();
        String ping;
        try {
            Bundle b = cr.call(RegistryProvider.URI, RegistryProvider.M_PING, null, null);
            ping = b == null ? "null" : ("ok=" + b.getBoolean("ok")
                    + " proc=" + b.getString("hsProcess")
                    + " pid=" + b.getInt("hsPid")
                    + " cost=" + b.getLong("costMs") + "ms");
        } catch (Throwable t) {
            ping = "ERR " + t;
        }
        line("registry_ping=" + ping);

        String meta;
        try {
            Bundle in = new Bundle();
            if (guestApk != null && new File(guestApk).canRead()) {
                in.putString("path", guestApk);
                line("meta_source=archive " + guestApk);
            } else {
                in.putString("pkg", getPackageName());
                line("meta_source=installed " + getPackageName()
                        + " (guest apk not readable: " + guestApk + ")");
            }
            Bundle b = cr.call(RegistryProvider.URI, RegistryProvider.M_PACKAGE_META, null, in);
            if (b == null) {
                meta = "null";
            } else {
                String[] splits = b.getStringArray("splitSourceDirs");
                String json = b.getString("manifestJson");
                meta = "ok=" + b.getBoolean("ok")
                        + " pkg=" + b.getString("packageName")
                        + " ver=" + b.getString("versionName")
                        + " targetSdk=" + b.getInt("targetSdk")
                        + " src=" + b.getString("sourceDir")
                        + " splits=" + (splits == null ? 0 : splits.length)
                        + " jsonLen=" + (json == null ? 0 : json.length())
                        + " cost=" + b.getLong("costMs") + "ms";
            }
        } catch (Throwable t) {
            meta = "ERR " + t;
        }
        line("registry_meta=" + meta);

        if (req.loadGuest) {
            String load;
            try {
                Bundle in = new Bundle();
                in.putString("apk", guestApk);
                in.putString("pkg", loadPkg);

                java.util.ArrayList<String> sl = new java.util.ArrayList<>();
                java.util.ArrayList<android.os.Parcelable> spfds = new java.util.ArrayList<>();
                if (splitApk != null) {
                    sl.add(splitApk);
                    if (req.splitSnap != null) spfds.add(req.splitSnap.pfd);
                }
                if (splitApk2 != null) {
                    sl.add(splitApk2);
                    if (req.split2Snap != null) spfds.add(req.split2Snap.pfd);
                }
                if (!sl.isEmpty()) {
                    in.putStringArray("splits", sl.toArray(new String[0]));
                }
                if (!spfds.isEmpty()) {
                    in.putParcelableArray("split_pfds",
                            spfds.toArray(new android.os.Parcelable[0]));
                }
                // 已验证只读 FD + 完整 (sha256, dev, ino, size)：装载端复核同一对象。
                if (req.guestSnap != null) {
                    in.putParcelable("apk_pfd", req.guestSnap.pfd);
                    in.putString("expect_apk_digest", req.guestSnap.sha256);
                    in.putLong("expect_apk_dev", req.guestSnap.dev);
                    in.putLong("expect_apk_ino", req.guestSnap.ino);
                    in.putLong("expect_apk_size", req.guestSnap.size);
                }
                java.util.ArrayList<StagingValidator.Snapshot> splitSnaps =
                        new java.util.ArrayList<>();
                if (req.splitSnap != null) splitSnaps.add(req.splitSnap);
                if (req.split2Snap != null) splitSnaps.add(req.split2Snap);
                if (splitSnaps.size() == 1) {
                    StagingValidator.Snapshot sp = splitSnaps.get(0);
                    in.putString("expect_split_digest", sp.sha256);
                    in.putLong("expect_split_dev", sp.dev);
                    in.putLong("expect_split_ino", sp.ino);
                    in.putLong("expect_split_size", sp.size);
                } else if (splitSnaps.size() > 1) {
                    String[] d = new String[splitSnaps.size()];
                    long[] dev = new long[splitSnaps.size()];
                    long[] ino = new long[splitSnaps.size()];
                    long[] size = new long[splitSnaps.size()];
                    for (int i = 0; i < splitSnaps.size(); i++) {
                        StagingValidator.Snapshot sp = splitSnaps.get(i);
                        d[i] = sp.sha256;
                        dev[i] = sp.dev;
                        ino[i] = sp.ino;
                        size[i] = sp.size;
                    }
                    in.putStringArray("expect_split_digests", d);
                    in.putLongArray("expect_split_devs", dev);
                    in.putLongArray("expect_split_inos", ino);
                    in.putLongArray("expect_split_sizes", size);
                }
                long t = System.currentTimeMillis();
                Bundle b = com.elegy.container.core.HostControl.call(this,
                        RegistryProvider.M_LOAD_GUEST_IN_SLOT, in);
                String err = b != null ? b.getString("error") : null;
                if (err != null && err.length() > 400) {
                    err = err.substring(0, 400);
                }
                load = b == null ? "null" : ("ok=" + b.getBoolean("ok")
                        + " slot=" + b.getInt("slot")
                        + " pkg=" + b.getString("pkg")
                        + " app=" + b.getString("application")
                        + " ctxPkg=" + b.getString("contextPackage")
                        + " providers=" + b.getInt("providers")
                        + " pid=" + b.getInt("pid")
                        + " dispatch=" + b.getLong("dispatchMs") + "ms"
                        + " total=" + (System.currentTimeMillis() - t) + "ms"
                        + (err == null ? "" : " err=" + err));
            } catch (Throwable t) {
                load = "ERR " + t;
            }
            line("load_guest=" + load);
        }

        if (req.decodeTest) {
            try {
                String stub = getPackageName() + ".stub.slot.P0Standard";
                Intent i = new Intent();
                i.setClassName(getPackageName(), stub);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                startActivity(i);
                line("decode_test=started " + stub);
                Thread.sleep(2500);
                line("decode_test=waited");
            } catch (Throwable t) {
                line("decode_test=ERR " + t);
            }
        }

        if (req.launchGuest) {
            try {
                Bundle in = new Bundle();
                in.putString("pkg", loadPkg);
                Bundle b = cr.call(RegistryProvider.URI,
                        RegistryProvider.M_LAUNCH_GUEST_IN_SLOT, null, in);
                line("launch_guest=ok=" + (b != null && b.getBoolean("ok"))
                        + " slot=" + (b != null ? b.getInt("slot") : -1)
                        + " err=" + (b != null ? b.getString("error") : "null"));
                Thread.sleep(2500);
            } catch (Throwable t) {
                line("launch_guest=ERR " + t);
            }
        }


        if (guest2Apk != null && new File(guest2Apk).canRead()) {
            try {
                Bundle in = new Bundle();
                in.putString("apk", guest2Apk);
                String pkg2 = req.guest2Pkg;
                in.putString("pkg", pkg2);
                if (req.guest2Snap != null) {
                    in.putParcelable("apk_pfd", req.guest2Snap.pfd);
                    in.putString("expect_apk_digest", req.guest2Snap.sha256);
                    in.putLong("expect_apk_dev", req.guest2Snap.dev);
                    in.putLong("expect_apk_ino", req.guest2Snap.ino);
                    in.putLong("expect_apk_size", req.guest2Snap.size);
                }
                Bundle b = com.elegy.container.core.HostControl.call(this,
                        RegistryProvider.M_LOAD_GUEST_IN_SLOT, in);
                line("multi_load=ok=" + (b != null && b.getBoolean("ok"))
                        + " slot=" + (b != null ? b.getInt("slot") : -1)
                        + " pid=" + (b != null ? b.getInt("pid") : -1)
                        + " err=" + (b != null ? b.getString("error") : "null"));
                if (b != null && b.getBoolean("ok")) {
                    Bundle l = cr.call(RegistryProvider.URI,
                            RegistryProvider.M_LAUNCH_GUEST_IN_SLOT, null, in);
                    line("multi_launch=ok=" + (l != null && l.getBoolean("ok"))
                            + " slot=" + (l != null ? l.getInt("slot") : -1));
                }
                Thread.sleep(3000);
                line("multi_slot=done");
            } catch (Throwable t) {
                line("multi_slot=ERR " + t);
            }
        }

        line("SMOKE_DONE");
        Log.i(TAG, "SMOKE END run_id=" + req.runId);
    }

    private void line(String msg) {
        Log.i(TAG, "SMOKE " + msg);
        synchronized (mBuf) {
            mBuf.append(msg).append('\n');
        }
        runOnUiThread(() -> {
            synchronized (mBuf) {
                mText.setText(mBuf.toString());
            }
        });
    }
}
