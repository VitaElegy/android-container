package com.elegy.container.debug;

import android.app.Activity;
import android.os.Bundle;
import android.util.Log;

import com.elegy.container.core.HostControl;
import com.elegy.container.core.RegistryProvider;

import java.io.File;

/** 只做一次「重新装载客体」的入口，用于验证槽位回收后能再次分配。 */
public class ReloadActivity extends Activity {

    private static final String TAG = "Container";
    private static final java.util.regex.Pattern RUN_ID =
            java.util.regex.Pattern.compile("^[A-Za-z0-9._-]+$");

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (!HostControl.requireTrustedActivityIngress(this, "ReloadActivity")) {
            return;
        }
        final String runId = getIntent() != null
                ? getIntent().getStringExtra("run_id") : null;
        if (runId == null || runId.isEmpty() || !RUN_ID.matcher(runId).matches()) {
            Log.e(TAG, "RELOAD rejected run_id=" + runId);
            finish();
            return;
        }
        String gp = getIntent() != null ? getIntent().getStringExtra("guest_apk") : null;
        String sp = getIntent() != null ? getIntent().getStringExtra("split_apk") : null;
        Log.i(TAG, "RELOAD_ENTER run_id=" + runId + " apk=" + gp);
        // P5-REG-5：base 与全部 split 的固定只读快照必须纳入同一个 try/finally：
        // split 校验失败时，已打开的 base snapshot 必须立即关闭；成功交给装载线程后
        // 由线程的 finally 统一关闭。
        StagingValidator.Snapshot guestSnap = null;
        StagingValidator.Snapshot splitSnap = null;
        boolean handedOff = false;
        try {
            guestSnap = StagingValidator.validateSnapshot(this, gp,
                    getIntent() != null
                            ? getIntent().getStringExtra("guest_apk_sha256") : null);
            if (gp == null || guestSnap == null) {
                Log.e(TAG, "RELOAD rejected guest_apk run_id=" + runId);
                finish();
                return;
            }
            splitSnap = StagingValidator.validateSnapshot(this, sp,
                    getIntent() != null
                            ? getIntent().getStringExtra("split_apk_sha256") : null);
            if (sp != null && splitSnap == null) {
                Log.e(TAG, "RELOAD rejected split_apk run_id=" + runId);
                finish();
                return;
            }
            final StagingValidator.Snapshot guestPin = guestSnap;
            final StagingValidator.Snapshot splitPin = splitSnap;
            final String guestApk = guestPin.path;
            final String splitApk = splitPin != null ? splitPin.path : null;
            new Thread(() -> {
                Log.i(TAG, "RELOAD_THREAD start run_id=" + runId);
                try {
                    // 已提供的 split 必须整单有效；任何后续不可读都拒绝，绝不省略后继续装载。
                    if (splitApk != null
                            && (!new File(splitApk).isFile() || !new File(splitApk).canRead())) {
                        Log.e(TAG, "RELOAD rejected split_unreadable run_id=" + runId);
                        return;
                    }
                    Bundle in = new Bundle();
                    in.putString("apk", guestApk);
                    in.putString("pkg", "com.elegy.guestapp");
                    // 连同已验证快照的只读 FD、预期摘要/inode 一起下发；
                    // FD 一直持有到装载端 GuestLoader 装载结束（Binder 调用返回即装载完成）。
                    in.putParcelable("apk_pfd", guestPin.pfd);
                    in.putString("expect_apk_digest", guestPin.sha256);
                    in.putLong("expect_apk_dev", guestPin.dev);
                    in.putLong("expect_apk_ino", guestPin.ino);
                    in.putLong("expect_apk_size", guestPin.size);
                    if (splitApk != null) {
                        in.putStringArray("splits", new String[]{splitApk});
                        in.putParcelable("split_pfd", splitPin.pfd);
                        in.putString("expect_split_digest", splitPin.sha256);
                        in.putLong("expect_split_dev", splitPin.dev);
                        in.putLong("expect_split_ino", splitPin.ino);
                        in.putLong("expect_split_size", splitPin.size);
                    }
                    Bundle b = com.elegy.container.core.HostControl.call(
                            ReloadActivity.this,
                            RegistryProvider.M_LOAD_GUEST_IN_SLOT, in);
                    Log.i(TAG, "RELOAD load_guest=ok="
                            + (b != null && b.getBoolean("ok"))
                            + " slot=" + (b != null ? b.getInt("slot") : -1)
                            + " generation=" + (b != null ? b.getInt("generation") : -1)
                            + " pid=" + (b != null ? b.getInt("pid") : -1)
                            + " err=" + (b != null ? b.getString("error") : "null")
                            + " run_id=" + runId);
                } catch (Throwable t) {
                    Log.e(TAG, "RELOAD failed run_id=" + runId, t);
                } finally {
                    if (guestPin != null) {
                        guestPin.close();
                    }
                    if (splitPin != null) {
                        splitPin.close();
                    }
                    runOnUiThread(this::finish);
                }
            }, "reload").start();
            handedOff = true;
        } finally {
            if (!handedOff) {
                if (guestSnap != null) {
                    guestSnap.close();
                }
                if (splitSnap != null) {
                    splitSnap.close();
                }
            }
        }
    }
}
